package com.eidric.imagetopdf.ui.scanner

import androidx.core.net.toUri
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.eidric.imagetopdf.pdf.PdfPageSource
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.persistence.PersistedScanPage
import com.eidric.imagetopdf.scanner.persistence.PersistedScanSession
import com.eidric.imagetopdf.scanner.persistence.ScanSessionStore
import com.eidric.imagetopdf.scanner.persistence.ScanSessionWriteResult
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.EDITOR_SOURCE_MAX_EDGE_PX
import com.eidric.imagetopdf.scanner.processing.PREVIEW_MAX_EDGE_PX
import com.eidric.imagetopdf.scanner.processing.ScanPageRecord
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.scanner.processing.ScanPageSpecCodec
import com.eidric.imagetopdf.scanner.processing.ScanPipeline
import com.eidric.imagetopdf.scanner.processing.ScanPipelineException
import com.eidric.imagetopdf.scanner.processing.ScanPipelineFailure
import com.eidric.imagetopdf.scanner.processing.ScanWarning
import com.eidric.imagetopdf.scanner.processing.THUMBNAIL_MAX_EDGE_PX
import com.eidric.imagetopdf.ui.main.SelectedImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "ScannerViewModel"

/** Debounce used for state changes that may arrive in bursts (page bind, scans). */
private const val FLUSH_DEBOUNCE_MILLIS: Long = 400L

/**
 * A valid, deliberately non-full-frame quad used only as a seed for
 * [ScanPageProcessor.recomputeAutoTone].
 *
 * [com.eidric.imagetopdf.scanner.processing.ScanPipeline.recomputeAutoTone]
 * short-circuits when the requested quad equals the seed quad, so the seed must
 * differ from [ScanPageSpec.FULL_FRAME_QUAD]. It is never published.
 */
private val UNMEASURED_SEED_QUAD: ScanQuad = ScanQuad.of(
    ScanPoint(0.1f, 0.1f),
    ScanPoint(0.9f, 0.1f),
    ScanPoint(0.9f, 0.9f),
    ScanPoint(0.1f, 0.9f)
)

/**
 * Sentinel statistics of [UNMEASURED_SEED_QUAD].
 *
 * They only satisfy [ScanPageSpec]'s constructor invariants so the seed can reach
 * the S3 re-measurement call. `recomputeAutoTone` replaces them with the real
 * measurement before the spec is published.
 */
private val UNMEASURED_SEED_TONE: ToneStatistics = ToneStatistics(
    pixelCount = 1,
    meanLuma = 0f,
    stdDevLuma = 0f,
    paperLevel = 255,
    inkLevel = 0
)

/**
 * Owns the complete scanner session: page states, the sequential work queue,
 * MEDIUM confirmations, the edit draft, persistence and the export snapshot.
 *
 * ### Threading
 *
 * Every state mutation and every bookkeeping map is confined to the main
 * dispatcher. `viewModelScope` is used for all coroutines; image work is handed
 * to [ScanPageProcessor], which switches to `Dispatchers.Default`/`IO`
 * internally. No `runBlocking` is used.
 *
 * ### Bitmap ownership
 *
 * There are three kinds of bitmap:
 *
 * 1. pipeline temporary bitmaps -- owned and recycled by [ScanPipeline];
 * 2. published preview bitmaps -- owned by [ScannerUiState] and **never**
 *    recycled by this class, not on delete/replace/trimMemory/onCleared
 *    (`Bitmap.asImageBitmap()` does not copy pixels, so a render node may still
 *    hold one);
 * 3. export bitmaps -- produced by [buildExportPages] renderers and owned and
 *    recycled by `PdfExporter`.
 *
 * Only a bitmap that was never published is recycled here (a late result whose
 * generation no longer matches).
 *
 * ### Persistence
 *
 * Two layers, as required by the scanner architecture:
 *
 * - [SavedStateHandle] for system state restoration / process recreation;
 * - [ScanSessionStore] for a local lightweight session snapshot.
 *
 * Memory is the only source of truth for export. A failed flush never blocks
 * [buildExportPages]; it only leaves the session dirty and records the failure.
 */
internal class ScannerViewModel @JvmOverloads constructor(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
    private val processor: ScanPageProcessor = PipelineScanPageProcessor(ScanPipeline(application)),
    private val sessionStore: ScanSessionStore = ScanSessionStore(application),
    private val nowMillis: () -> Long = System::currentTimeMillis
) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(ScannerUiState())
    val state: StateFlow<ScannerUiState> = _state.asStateFlow()

    private val _restoreRequest = MutableStateFlow<RestoreRequest?>(null)

    /**
     * The local session that still has to be seeded into `SelectedImagesState`.
     *
     * It survives UI destruction until [confirmImagesBound] is called. While it
     * is non-null the restore barrier is [ScannerRestoreState.Loading] and no
     * scan work, no cleanup and no export may run.
     */
    val restoreRequest: StateFlow<RestoreRequest?> = _restoreRequest.asStateFlow()

    /** URIs of the selected images, keyed by [SelectedImage.id]. */
    private val pageUris = LinkedHashMap<Long, Uri>()

    /**
     * The last enhancement settings of a page.
     *
     * A failed or re-detected page keeps its settings across the retry even
     * though its committed spec is temporarily dropped.
     */
    private val pageEnhancements = LinkedHashMap<Long, ScanEnhancementSettings>()

    /**
     * Per page generation. Every commit that changes the identity of a page
     * invalidates older asynchronous results.
     */
    private val generations = LinkedHashMap<Long, Long>()

    /** At most one queued work item per page; insertion order is the queue order. */
    private val pendingWork = LinkedHashMap<Long, WorkItem>()

    /** Manual full-image / draft operations, so delete and retry can cancel them. */
    private val activeJobs = LinkedHashMap<Long, Job>()

    private var workerJob: Job? = null
    private var pageJob: Job? = null
    private var pageJobId: Long? = null
    private var draftJob: Job? = null

    /** Queue and manual retries share a slot. Editor preview/apply have one separate slot. */
    private val imageWorkMutex = Mutex()
    private val editorMutex = Mutex()
    private var draftResolver = DraftSpecResolver(processor)

    private val flushMutex = Mutex()
    private var flushJob: Job? = null
    private var immediateFlushPending = false

    /** Monotonic revision of the persisted representation (dirty tracking). */
    private var revision: Long = 0L
    private var cleared: Boolean = false

    init {
        val savedText = try {
            savedStateHandle.get<String>(SAVED_SESSION_KEY)
        } catch (e: ClassCastException) {
            // A foreign value under our key must not crash the scanner.
            Log.w(TAG, "The saved scanner session has an unexpected type.")
            null
        }
        val savedSession = PersistedScanSession.decode(savedText)
        if (savedSession != null && savedSession.hasSpecs) {
            installSession(savedSession, idRemap = emptyMap(), needsPersist = false)
        } else {
            viewModelScope.launch { restoreFromLocalStore() }
        }
    }

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    /**
     * Activates or deactivates the scanner mode.
     *
     * Activating starts the sequential queue for unscanned/queued pages and
     * rebuilds missing previews. Deactivating stops the queue without dropping
     * any page state or published bitmap; a page that was processing is put back
     * into [ScanPageState.Queued] so activation resumes it.
     *
     * Ordinary PDF mode is therefore never charged for scanner decoding,
     * detection or enhancement.
     */
    fun setActive(active: Boolean) {
        val current = _state.value
        if (current.active == active) {
            if (active) startQueue()
            return
        }

        _state.value = current.copy(active = active)
        if (active) {
            startQueue()
        } else {
            stopQueue()
        }
        // A mode switch is an explicit flush point.
        flushImmediately()
    }

    /**
     * Confirms that the UI bound the restored session to `SelectedImagesState`
     * and supplies the old imageId -> new imageId mapping.
     *
     * Idempotent: a second call, or a call without a pending [restoreRequest],
     * does nothing. Duplicate URIs are preserved because the mapping is keyed by
     * imageId, never by URI.
     */
    fun confirmImagesBound(idRemap: Map<Long, Long>) {
        val request = _restoreRequest.value ?: return
        if (_state.value.restore != ScannerRestoreState.Loading) return

        installSession(request.session, idRemap = idRemap, needsPersist = true)
        _restoreRequest.value = null
        if (_state.value.active) startQueue()
    }

    /**
     * Rejects the pending [restoreRequest] without installing its pages.
     *
     * This is the explicit counterpart of [confirmImagesBound]: passing an empty
     * mapping to `confirmImagesBound` is *not* a rejection, because it still
     * installs the persisted pages (with their old ids) and can therefore trigger
     * a scan and a write-back of the stale session.
     *
     * Idempotent: it only acts while the restore barrier is
     * [ScannerRestoreState.Loading] and a request exists. Calling it again, or
     * calling it after a confirmation, does nothing.
     *
     * Effects:
     * - the pending request is consumed and the barrier becomes
     *   [ScannerRestoreState.Ready];
     * - the in-memory page map is replaced by the empty session, so no old page
     *   can be scanned and no old spec can be exported;
     * - the empty session is persisted immediately, replacing the stale snapshot
     *   in both [SavedStateHandle] and [ScanSessionStore]. A failed cleanup is
     *   recorded in [ScannerUiState.persistence] instead of being reported as
     *   success.
     *
     * The authoritative image list (`SelectedImagesState`) is not touched: the
     * UI rebinds the real list right after the barrier opens.
     */
    fun rejectRestore() {
        if (_restoreRequest.value == null) return
        if (_state.value.restore != ScannerRestoreState.Loading) return

        // The barrier should have kept all workers idle; cancelling anything that
        // exists is defensive and guarantees no old page survives the reject.
        workerJob?.cancel()
        workerJob = null
        pageJob?.cancel()
        pageJob = null
        pageJobId = null
        cancelDraft()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        pendingWork.clear()
        pageUris.clear()
        pageEnhancements.clear()
        generations.clear()

        _restoreRequest.value = null
        revision++
        _state.value = ScannerUiState(
            restore = ScannerRestoreState.Ready,
            active = _state.value.active,
            pageOrder = emptyList(),
            pages = emptyMap(),
            editor = null,
            persistence = _state.value.persistence.copy(
                dirty = true,
                omittedImageIds = emptySet(),
                lastFailure = null
            )
        )

        // Replace the stale snapshot with the (currently empty) real session.
        // The UI rebinding the real list immediately afterwards schedules the
        // next flush; persistence failures are never swallowed.
        flushImmediately()
    }

    /**
     * Synchronizes the page map with the authoritative image list.
     *
     * This is the **single** synchronization entry point for S5. It is
     * idempotent and preserves:
     *
     * - list order (only [ScannerUiState.pageOrder] changes);
     * - duplicate URIs (each keeps its own imageId);
     * - completed pages (their spec and preview are not touched);
     * - processing pages (their task keeps running unless the page disappears).
     *
     * New pages become [ScanPageState.Unscanned]. Removed pages lose their state
     * and their queued/active work is cancelled. A failed page is never retried
     * automatically by a repeated bind.
     */
    fun bindImages(entries: List<SelectedImage>) {
        if (_state.value.restore != ScannerRestoreState.Ready) {
            // A pending restore is the only authority; binding now could clear
            // the session that is still waiting to be seeded.
            return
        }

        val current = _state.value
        val requestedIds = HashSet<Long>(entries.size)
        for (entry in entries) requestedIds += entry.id

        val removed = current.pages.keys.filter { it !in requestedIds }
        for (id in removed) {
            cancelWorkFor(id)
            generations.remove(id)
            pageUris.remove(id)
            pageEnhancements.remove(id)
        }

        val pages = LinkedHashMap<Long, ScanPageState>(entries.size)
        val order = ArrayList<Long>(entries.size)
        val seen = HashSet<Long>(entries.size)

        var replaced = false
        var changed = removed.isNotEmpty()

        for (entry in entries) {
            if (!seen.add(entry.id)) {
                // SelectedImagesState never produces duplicate ids. Ignoring the
                // duplicate is safer than merging two independent pages.
                changed = true
                continue
            }
            order += entry.id

            val existingState = current.pages[entry.id]
            val existingUri = pageUris[entry.id]
            when {
                existingState == null || existingUri == null -> {
                    pages[entry.id] = ScanPageState.Unscanned
                    pageUris[entry.id] = entry.uri
                    pageEnhancements[entry.id] = ScanEnhancementSettings.DEFAULT
                    generations[entry.id] = (generations[entry.id] ?: 0L) + 1L
                    changed = true
                }

                existingUri != entry.uri -> {
                    // The same id now points at different pixels; this is a new
                    // page identity even though the number is reused.
                    replaced = true
                    cancelWorkFor(entry.id)
                    pages[entry.id] = ScanPageState.Unscanned
                    pageUris[entry.id] = entry.uri
                    pageEnhancements[entry.id] = ScanEnhancementSettings.DEFAULT
                    generations[entry.id] = (generations[entry.id] ?: 0L) + 1L
                    changed = true
                }

                else -> pages[entry.id] = existingState
            }
        }

        var editor = current.editor
        if (editor != null) {
            val editorPage = pages[editor.pageId]
            if (editorPage !is ScanPageState.Ready) {
                cancelDraft()
                editor = null
            }
        }

        if (changed || order != current.pageOrder) {
            _state.value = current.copy(
                pageOrder = order,
                pages = pages,
                editor = editor
            )
            revision++
            markDirty()
            if (removed.isNotEmpty() || replaced) {
                // Partial deletions and URI replacements also invalidate the local snapshot.
                flushImmediately()
            } else {
                scheduleFlush()
            }
        } else if (_state.value.persistence.dirty && flushJob?.isActive != true) {
            // The page map did not change, but the persisted snapshot is still
            // dirty. This is the restored-empty handshake path: rejecting the old
            // session marks the session dirty and the immediate clear may have
            // been replaced by this bind. An already empty session is flushed
            // immediately so a repeated empty bind cannot cancel the in-flight
            // clear and re-introduce the debounce window.
            if (order.isEmpty()) {
                flushImmediately()
            } else {
                scheduleFlush()
            }
        }

        if (_state.value.active) {
            enqueuePendingWork()
            ensureWorker()
        }
    }

    /**
     * Re-runs detection for one page.
     *
     * The old spec (and therefore the old confirmation) is discarded. A MEDIUM
     * result of the new detection requires confirmation again.
     */
    fun retry(id: Long) {
        if (_state.value.pages[id] == null) return

        cancelWorkFor(id)
        generations[id] = (generations[id] ?: 0L) + 1L
        pendingWork.remove(id)

        var editor = _state.value.editor
        if (editor?.pageId == id) {
            cancelDraft()
            editor = null
        }

        _state.value = _state.value.copy(
            pages = _state.value.pages + (id to ScanPageState.Queued),
            editor = editor
        )
        revision++
        markDirty()
        flushImmediately()

        if (_state.value.active) {
            enqueue(WorkItem.Scan(id))
            ensureWorker()
        }
    }

    /**
     * Rebuilds one page from the complete original image.
     *
     * The AUTO quad is never reused: the committed spec becomes a
     * [QuadOrigin.FULL_FRAME] page with [ScanPageSpec.FULL_FRAME_QUAD] and
     * `reviewConfirmed = true`. The automatic tone statistics are re-measured
     * through the S3 pipeline so the tone curve matches the full frame.
     *
     * S3 has no public "full frame spec" factory and [ScanPipeline.recomputeAutoTone]
     * requires an existing spec. For a page whose spec was already lost, a
     * private seed spec is built with a non-full-frame quad and sentinel
     * statistics only to bypass `recomputeAutoTone`'s equal-geometry
     * short-circuit. The call itself always passes
     * [ScanPageSpec.FULL_FRAME_QUAD]; the pipeline decodes the original,
     * rectifies that requested full-frame quad, measures the **real** full-frame
     * tone statistics and returns a real spec. The seed quad is never measured,
     * the sentinel statistics are never read by the tone measurement, and
     * neither is ever published or persisted. No AutoTone algorithm is
     * duplicated here. The minimal S3 API gap (a `forceFullFrame` flag /
     * full-frame spec factory) is reported in the task report.
     */
    fun retryAsFullImage(id: Long) {
        val page = _state.value.pages[id] ?: return
        if (page is ScanPageState.Processing && activeJobs.containsKey(id)) return
        val uri = pageUris[id] ?: return
        val existingSpec = (page as? ScanPageState.Ready)?.spec
        val enhancement = pageEnhancements[id]
            ?: existingSpec?.enhancement
            ?: ScanEnhancementSettings.DEFAULT

        cancelWorkFor(id)
        if (_state.value.editor?.pageId == id) {
            cancelDraft()
        }
        val generation = (generations[id] ?: 0L) + 1L
        generations[id] = generation

        _state.value = _state.value.copy(
            pages = _state.value.pages + (id to ScanPageState.Processing),
            editor = _state.value.editor?.takeIf { it.pageId != id }
        )
        revision++
        markDirty()
        flushImmediately()

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            var owned: Bitmap? = null
            try {
                imageWorkMutex.withLock {
                    val seed = existingSpec?.copy(enhancement = enhancement)
                        ?: unmeasuredFullFrameSeed(id, uri, enhancement)
                    val spec = fullFrameSpec(
                        processor.recomputeAutoTone(seed, ScanPageSpec.FULL_FRAME_QUAD)
                    )
                    owned = processor.renderPreview(spec, THUMBNAIL_MAX_EDGE_PX)
                    publishReady(
                        id = id,
                        generation = generation,
                        spec = spec,
                        thumbnail = owned!!,
                        warnings = emptySet()
                    )
                    owned = null
                }
                flushImmediately()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                publishFailure(id, generation, ScanFailureCode.OUT_OF_MEMORY)
            } catch (e: Exception) {
                publishFailure(id, generation, failureCodeOf(e))
            } finally {
                recycleUnpublished(owned)
                if (activeJobs[id] === self) activeJobs.remove(id)
            }
        }
        registerManualJob(id, job)
    }

    /**
     * Accepts the current automatic crop of a MEDIUM page.
     *
     * Only a MEDIUM + AUTO, not yet confirmed page is affected. The automatic
     * quad is kept unchanged; only the single fact
     * [ScanPageSpec.reviewConfirmed] is set.
     */
    fun acceptAutoCrop(id: Long) {
        val ready = _state.value.pages[id] as? ScanPageState.Ready ?: return
        val spec = ready.spec
        if (spec.confidence != DetectionConfidence.MEDIUM) return
        if (spec.quadOrigin != QuadOrigin.AUTO || spec.reviewConfirmed) return

        val confirmedSpec = spec.withReviewConfirmed(true)
        // A preview render may have captured the old spec; its generation must
        // not be allowed to overwrite the confirmed spec.
        generations[id] = (generations[id] ?: 0L) + 1L
        _state.value = _state.value.copy(
            pages = _state.value.pages + (id to ready.copy(spec = confirmedSpec))
        )
        revision++
        markDirty()
        flushImmediately()

        if (ready.thumbnail == null && _state.value.active) {
            enqueue(WorkItem.Preview(id))
            ensureWorker()
        }
    }

    // ---------------------------------------------------------------------
    // Editor session
    // ---------------------------------------------------------------------

    /** Opens an edit draft for a committed page. */
    fun openEditor(id: Long) {
        val ready = _state.value.pages[id] as? ScanPageState.Ready ?: return
        if (_state.value.editor?.pageId == id) return
        cancelDraft()
        draftResolver = DraftSpecResolver(processor)
        _state.value = _state.value.copy(editor = ScanEditorDraft.of(ready.spec))
    }

    /**
     * Closes the editor without touching the committed spec.
     *
     * The cancelled apply cannot publish even if the processor returns late.
     */
    fun closeEditor() {
        val editor = _state.value.editor ?: return
        cancelDraft()
        _state.value = _state.value.copy(editor = null)
        val page = _state.value.pages[editor.pageId] as? ScanPageState.Ready
        if (_state.value.active && page != null && page.thumbnail == null) {
            enqueue(WorkItem.Preview(editor.pageId))
            ensureWorker()
        }
        flushImmediately()
    }

    /**
     * Updates the draft crop from a corner drag.
     *
     * Invalid corner sets are ignored, never thrown. A manual corner move is an
     * explicit manual decision, so it clears a previously requested
     * [ScanEditorDraft.fullFrameRequested] intent.
     */
    fun updateDraftQuad(points: List<ScanPoint>) {
        val editor = _state.value.editor ?: return
        if (editor.applying || points.size != 4) return
        val quad = try {
            ScanQuad.of(points[0], points[1], points[2], points[3])
        } catch (e: IllegalArgumentException) {
            return
        }
        _state.value = _state.value.copy(
            editor = editor.copy(
                quad = quad,
                fullFrameRequested = false,
                error = null
            )
        )
    }

    /**
     * Updates the draft enhancement settings.
     *
     * Only the draft changes: no image is rendered and nothing is persisted. The
     * pipeline runs once when [applyDraft] is called.
     */
    fun setDraftEnhancement(settings: ScanEnhancementSettings) {
        val editor = _state.value.editor ?: return
        if (editor.applying) return
        _state.value = _state.value.copy(
            editor = editor.copy(enhancement = settings, error = null)
        )
    }

    /** Rotates the draft clockwise by 90 degrees; committed state is untouched. */
    fun rotateDraft() {
        val editor = _state.value.editor ?: return
        if (editor.applying) return
        _state.value = _state.value.copy(
            editor = editor.copy(
                quarterTurns = (editor.quarterTurns + 1) % 4,
                error = null
            )
        )
    }

    /**
     * Sets the draft crop to the complete image.
     *
     * This is the "use the whole image" operation of the editor. The draft quad
     * becomes [ScanPageSpec.FULL_FRAME_QUAD] and the draft records the explicit
     * [ScanEditorDraft.fullFrameRequested] intent, because the quad alone cannot
     * express it: the committed page may already cover the complete image while
     * its origin is [QuadOrigin.AUTO] (a detection that filled the frame) or
     * [QuadOrigin.MANUAL] (an old record).
     *
     * [applyDraft] then commits origin [QuadOrigin.FULL_FRAME] and
     * `reviewConfirmed = true` whenever the committed origin is not already
     * [QuadOrigin.FULL_FRAME]; with the origin already FULL_FRAME there is
     * nothing to change and the operation is a no-op.
     *
     * It is deliberately *not* the same operation as [resetDraft] (discard every
     * uncommitted change) or as restoring the default enhancement parameters.
     */
    fun useFullFrameDraft() {
        val editor = _state.value.editor ?: return
        if (editor.applying) return
        _state.value = _state.value.copy(
            editor = editor.copy(
                quad = ScanPageSpec.FULL_FRAME_QUAD,
                fullFrameRequested = true,
                error = null
            )
        )
    }

    /**
     * Commits the draft.
     *
     * When the crop changed, the S3 AutoTone re-measurement entry point is called
     * before the new spec is assembled, so the stored statistics always describe
     * the new page geometry (S3 review P2-2). The committed spec is only
     * replaced atomically after the new preview exists; a failure keeps the old
     * committed page and reports the error on the draft.
     */
    fun applyDraft() {
        val editor = _state.value.editor ?: return
        if (editor.applying) return
        val id = editor.pageId
        val ready = _state.value.pages[id] as? ScanPageState.Ready ?: run {
            cancelDraft()
            _state.value = _state.value.copy(editor = null)
            return
        }
        if (ready.spec != editor.baseSpec) {
            // The page changed underneath the draft (retry / another apply).
            cancelDraft()
            _state.value = _state.value.copy(editor = ScanEditorDraft.of(ready.spec))
            return
        }
        if (!editor.changed) {
            // Nothing to commit: an unchanged apply must not re-render or
            // invalidate a perfectly valid preview.
            closeEditor()
            return
        }

        val generation = (generations[id] ?: 0L) + 1L
        generations[id] = generation
        _state.value = _state.value.copy(editor = editor.copy(applying = true, error = null))

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            var owned: Bitmap? = null
            try {
                editorMutex.withLock {
                    val spec = draftResolver.resolve(editor)
                    currentCoroutineContext().ensureActive()
                    owned = processor.renderPreview(spec, THUMBNAIL_MAX_EDGE_PX)
                    val published = publishReady(
                        id = id,
                        generation = generation,
                        spec = spec,
                        thumbnail = owned!!,
                        warnings = emptySet(),
                        closeEditor = true
                    )
                    owned = null
                    if (published) {
                        // Applying the draft is an explicit flush point.
                        flushImmediately()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                failDraft(id, generation, ScanFailureCode.OUT_OF_MEMORY)
            } catch (e: Exception) {
                failDraft(id, generation, failureCodeOf(e))
            } finally {
                recycleUnpublished(owned)
                if (activeJobs[id] === self) activeJobs.remove(id)
                if (draftJob === self) draftJob = null
            }
        }
        draftJob = job
        activeJobs[id] = job
        job.start()
    }

    /** Restores the draft from the committed page; the committed spec is kept. */
    fun resetDraft() {
        val editor = _state.value.editor ?: return
        if (editor.applying) return
        _state.value = _state.value.copy(editor = editor.reset())
    }

    /**
     * Decodes the editor source image of the open draft.
     *
     * Returns `null` when the draft is gone, so a caller whose editor was closed
     * (or whose page was replaced) can simply drop the result instead of
     * publishing a source image for a page that is no longer being edited.
     *
     * The bitmap is owned by the caller and is displayed by the editor; it is
     * never recycled by this class because a Compose render node may still be
     * drawing it.
     */
    suspend fun loadEditorSource(pageId: Long, uri: Uri): Bitmap? {
        val editor = _state.value.editor
        if (editor == null || editor.pageId != pageId || editor.baseSpec.uri != uri) return null
        val session = draftResolver
        val bitmap = processor.renderSourcePreview(uri, EDITOR_SOURCE_MAX_EDGE_PX)
        if (!currentCoroutineContext().isActive || session !== draftResolver ||
            _state.value.editor?.baseSpec !== editor.baseSpec
        ) {
            recycleUnpublished(bitmap)
            return null
        }
        return bitmap
    }

    /**
     * Renders the processed preview of the given draft values.
     *
     * The spec is built by [DraftSpecResolver.resolve], i.e. by exactly the same code that
     * [applyDraft] commits, so the preview and the committed page cannot drift
     * apart. A changed crop intent re-measures the automatic tone statistics
     * first; filter and rotation changes reuse the stored statistics.
     *
     * The returned [EditorPreview] carries the applied enhancement mode of the
     * *same* request, which is what lets the editor tell a real BLACK_AND_WHITE
     * page from a page that fell back to grayscale.
     *
     * Preview and apply share one slot, independent of the sequential scan queue.
     *
     * Returns `null` when the draft disappeared while the request was waiting, so
     * a late result is never handed to a closed editor.
     */
    suspend fun renderEditorPreview(
        pageId: Long,
        quad: ScanQuad,
        enhancement: ScanEnhancementSettings,
        quarterTurns: Int,
        fullFrameRequested: Boolean
    ): EditorPreview? {
        val editor = _state.value.editor ?: return null
        val session = draftResolver
        fun matchesRequest(): Boolean {
            val current = _state.value.editor ?: return false
            return session === draftResolver && current.pageId == pageId &&
                current.baseSpec === editor.baseSpec &&
                current.quad.corners == quad.corners && current.enhancement == enhancement &&
                current.quarterTurns == quarterTurns && current.fullFrameRequested == fullFrameRequested
        }
        if (!matchesRequest()) return null

        return editorMutex.withLock {
            if (!matchesRequest()) return@withLock null
            val spec = session.resolve(editor)
            currentCoroutineContext().ensureActive()
            if (!matchesRequest()) return@withLock null
            val preview = processor.renderPreviewWithReport(spec, PREVIEW_MAX_EDGE_PX)
            if (!currentCoroutineContext().isActive || !matchesRequest()) {
                recycleUnpublished(preview.bitmap)
                return@withLock null
            }
            EditorPreview(
                bitmap = preview.bitmap,
                requestedMode = preview.report.requestedMode,
                appliedMode = preview.report.appliedMode
            )
        }
    }

    // ---------------------------------------------------------------------
    // Export
    // ---------------------------------------------------------------------

    /**
     * Builds an immutable export snapshot, or returns null when export is
     * blocked.
     *
     * [order] is the only page order authority. Every renderer captures its own
     * immutable [ScanPageSpec] and renders a **fresh** full resolution bitmap
     * through [ScanPageProcessor.renderPage]; UI thumbnails and editor previews
     * are never reused. The returned bitmap belongs to `PdfExporter`, which
     * recycles it.
     *
     * The order list must describe the complete page map: a subset or an
     * unsynchronized list returns null instead of producing a partial document.
     */
    fun buildExportPages(order: List<SelectedImage>): List<PdfPageSource>? {
        val current = _state.value
        if (current.restore != ScannerRestoreState.Ready) return null
        if (order.isEmpty()) return null
        if (order.size != current.pages.size) return null

        val seen = HashSet<Long>(order.size)
        val pages = ArrayList<PdfPageSource>(order.size)
        // Capture the processor locally so the renderer handed to the exporter
        // does not retain the whole ViewModel (and its published bitmaps).
        val pageProcessor = processor
        for (entry in order) {
            if (!seen.add(entry.id)) return null
            val page = current.pages[entry.id] as? ScanPageState.Ready ?: return null
            if (reviewStateOf(page.spec) == ReviewState.PENDING) return null
            if (page.spec.imageId != entry.id) return null
            if (page.spec.uri != entry.uri) return null
            val spec = page.spec
            pages += PdfPageSource.Prepared(entry.uri) { maxEdgePx ->
                pageProcessor.renderPage(spec, maxEdgePx)
            }
        }
        return pages
    }

    // ---------------------------------------------------------------------
    // Memory
    // ---------------------------------------------------------------------

    /**
     * Drops the preview bitmaps of all non-editor pages.
     *
     * The specs are untouched and no detector is run again. A dropped preview is
     * later rebuilt with `ScanPipeline.renderPreview` when the scanner becomes
     * active again (S5 calls [setActive] when the grid is shown).
     *
     * Published bitmaps are **never** recycled here.
     */
    fun trimMemory() {
        val current = _state.value
        if (current.pages.isEmpty()) return
        val editorPageId = current.editor?.pageId

        var changed = false
        val pages = LinkedHashMap<Long, ScanPageState>(current.pages.size)
        for ((id, page) in current.pages) {
            if (page is ScanPageState.Ready && page.thumbnail != null && id != editorPageId) {
                pages[id] = page.copy(thumbnail = null)
                changed = true

                // Under memory pressure a queued or running preview rebuild for
                // this page would immediately repopulate the dropped bitmap.
                // Only preview work is affected; a scan of a different page is
                // never cancelled here.
                if (pendingWork[id] is WorkItem.Preview) pendingWork.remove(id)
                if (pageJobId == id) {
                    pageJob?.cancel()
                }
            } else {
                pages[id] = page
            }
        }
        if (!changed) return
        _state.value = current.copy(pages = pages)
    }

    // ---------------------------------------------------------------------
    // Persistence
    // ---------------------------------------------------------------------

    /**
     * Flushes the current in-memory session to [SavedStateHandle] and
     * [ScanSessionStore].
     *
     * @return true only when the complete current session was persisted and no
     *   state change happened during the write. A false result keeps the session
     *   dirty and never changes the in-memory pages, so the in-memory state
     *   remains the export authority.
     *
     * Returns false while the restore barrier is loading; it is never allowed to
     * clear or replace a session that is still waiting for the UI handshake.
     *
     * A snapshot that is no longer current when the write lock is acquired is
     * skipped instead of overwriting the newer state that scheduled its own
     * flush.
     */
    suspend fun flushNow(): Boolean {
        val snapshot = withContext(Dispatchers.Main.immediate) {
            if (cleared || _state.value.restore != ScannerRestoreState.Ready) {
                return@withContext null
            }
            FlushSnapshot(
                session = captureSession(),
                revision = revision,
                dirty = _state.value.persistence.dirty
            )
        } ?: return false

        if (!snapshot.dirty) return true

        return flushMutex.withLock {
            // A newer state change (for example the user clearing the list while
            // this flush was queued) must never be overwritten by this older
            // snapshot. The newer change already scheduled its own flush, so the
            // stale write is skipped instead of resurrecting removed pages.
            val stillCurrent = withContext(Dispatchers.Main.immediate) {
                !cleared && revision == snapshot.revision
            }
            if (!stillCurrent) return@withLock false

            if (snapshot.session.pages.isEmpty()) {
                flushEmptySession(snapshot)
            } else {
                flushSession(snapshot)
            }
        }
    }

    private suspend fun flushEmptySession(snapshot: FlushSnapshot): Boolean {
        val clearedStore = sessionStore.clear()
        return withContext(Dispatchers.Main.immediate) {
            if (cleared || revision != snapshot.revision) return@withContext false
            if (clearedStore) {
                savedStateHandle.remove<String>(SAVED_SESSION_KEY)
                _state.value = _state.value.copy(
                    persistence = _state.value.persistence.copy(
                        dirty = false,
                        omittedImageIds = emptySet(),
                        lastFailure = null,
                        lastSavedAtMillis = nowMillis()
                    )
                )
                true
            } else {
                _state.value = _state.value.copy(
                    persistence = _state.value.persistence.copy(
                        dirty = true,
                        lastFailure = ScanPersistenceFailure.StorageWriteFailed
                    )
                )
                Log.w(TAG, "The empty scan session could not be cleared.")
                false
            }
        }
    }

    private suspend fun flushSession(snapshot: FlushSnapshot): Boolean {
        val result = sessionStore.save(snapshot.session)
        return withContext(Dispatchers.Main.immediate) {
            if (cleared || revision != snapshot.revision) return@withContext false
            when (result) {
                is ScanSessionWriteResult.Written -> {
                    savedStateHandle[SAVED_SESSION_KEY] = result.text
                    val omitted = (
                        result.omittedImageIds + result.omittedSpecImageIds
                        ).toSet()
                    val fullySaved = omitted.isEmpty()
                    _state.value = _state.value.copy(
                        persistence = _state.value.persistence.copy(
                            dirty = !fullySaved,
                            omittedImageIds = omitted,
                            lastFailure = if (omitted.isEmpty()) {
                                null
                            } else {
                                ScanPersistenceFailure.Incomplete(omitted)
                            },
                            lastSavedAtMillis = nowMillis()
                        )
                    )
                    if (!fullySaved) {
                        Log.w(
                            TAG,
                            "The scan session exceeded its persistence limits; " +
                                "${omitted.size} page(s) were not fully saved."
                        )
                    }
                    fullySaved
                }

                is ScanSessionWriteResult.Failed -> {
                    // The local preferences layer failed. The encoded snapshot
                    // can still protect the session through SavedStateHandle,
                    // but the session stays dirty because the local layer did
                    // not persist it and export must never depend on this.
                    result.text?.let { savedStateHandle[SAVED_SESSION_KEY] = it }
                    _state.value = _state.value.copy(
                        persistence = _state.value.persistence.copy(
                            dirty = true,
                            lastFailure = ScanPersistenceFailure.StorageWriteFailed
                        )
                    )
                    Log.w(
                        TAG,
                        "The scan session could not be written: " +
                            (result.cause?.javaClass?.simpleName ?: "unknown")
                    )
                    false
                }
            }
        }
    }

    private data class FlushSnapshot(
        val session: PersistedScanSession,
        val revision: Long,
        val dirty: Boolean
    )

    private fun captureSession(): PersistedScanSession {
        val current = _state.value
        val pages = ArrayList<PersistedScanPage>(current.pageOrder.size)
        for (id in current.pageOrder) {
            val uri = pageUris[id] ?: continue
            val spec = (current.pages[id] as? ScanPageState.Ready)?.spec
            pages += PersistedScanPage(
                imageId = id,
                uri = uri.toString(),
                spec = spec?.let { ScanPageSpecCodec.recordOf(it) }
            )
        }
        return PersistedScanSession(pages = pages)
    }

    private fun markDirty() {
        val persistence = _state.value.persistence
        if (!persistence.dirty) {
            _state.value = _state.value.copy(
                persistence = persistence.copy(dirty = true)
            )
        }
    }

    private fun scheduleFlush() {
        markDirty()
        // Do not let a scan finishing just after a deletion reintroduce the debounce.
        if (immediateFlushPending && flushJob?.isActive == true) {
            flushImmediately()
            return
        }
        flushJob?.cancel()
        immediateFlushPending = false
        flushJob = viewModelScope.launch {
            delay(FLUSH_DEBOUNCE_MILLIS)
            flushNow()
        }
    }

    private fun flushImmediately() {
        flushJob?.cancel()
        immediateFlushPending = true
        flushJob = viewModelScope.launch { flushNow() }
    }

    // ---------------------------------------------------------------------
    // Restore
    // ---------------------------------------------------------------------

    private suspend fun restoreFromLocalStore() {
        val session = try {
            sessionStore.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The local scan session could not be read: ${e.javaClass.simpleName}")
            null
        }
        if (cleared) return

        if (session == null || session.pages.isEmpty()) {
            _state.value = _state.value.copy(restore = ScannerRestoreState.Ready)
            return
        }

        // A local session always needs the UI to seed SelectedImagesState; the
        // stable ids of the local snapshot are not necessarily the ids the image
        // list will assign. Keep the restore barrier closed until confirmed.
        _restoreRequest.value = RestoreRequest(session)
        _state.value = _state.value.copy(restore = ScannerRestoreState.Loading)
    }

    /**
     * Installs a session into the page map.
     *
     * @param idRemap old imageId -> newly assigned imageId. Empty for a
     *   SavedStateHandle restore, whose ids already match the restored image
     *   list. The mapping must be one-to-one; an invalid entry drops only the
     *   affected page, never the whole session.
     * @param needsPersist true after the UI handshake, because the remapped ids
     *   no longer match the previously written snapshot.
     */
    private fun installSession(
        session: PersistedScanSession,
        idRemap: Map<Long, Long>,
        needsPersist: Boolean
    ) {
        // Installing a session replaces the whole page map. Any leftover work
        // from an earlier (incomplete) state must not survive it.
        workerJob?.cancel()
        workerJob = null
        pageJob?.cancel()
        pageJob = null
        pageJobId = null
        cancelDraft()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        pendingWork.clear()
        pageUris.clear()
        pageEnhancements.clear()
        generations.clear()

        val pages = LinkedHashMap<Long, ScanPageState>(session.pages.size)
        val order = ArrayList<Long>(session.pages.size)
        val usedIds = HashSet<Long>(session.pages.size)

        for (page in session.pages) {
            val requested = idRemap[page.imageId] ?: page.imageId
            val newId = when {
                requested > 0L && usedIds.add(requested) -> requested
                page.imageId > 0L && usedIds.add(page.imageId) -> page.imageId
                else -> {
                    Log.w(TAG, "Dropping a restored scan page with an invalid id mapping.")
                    continue
                }
            }

            order += newId
            pageUris[newId] = page.uri.toUri()
            generations[newId] = 1L

            val spec = page.spec?.let(::decodeSpec)
            if (spec != null && spec.uri.toString() == page.uri) {
                val remappedSpec = try {
                    spec.copy(imageId = newId)
                } catch (e: IllegalArgumentException) {
                    // A structurally invalid spec only affects its own page.
                    null
                }
                if (remappedSpec != null) {
                    pages[newId] = ScanPageState.Ready(
                        spec = remappedSpec,
                        thumbnail = null,
                        warnings = emptySet()
                    )
                    pageEnhancements[newId] = remappedSpec.enhancement
                } else {
                    pages[newId] = ScanPageState.Unscanned
                    pageEnhancements[newId] = ScanEnhancementSettings.DEFAULT
                }
            } else {
                // A corrupt spec (or a spec for another URI) falls back to an
                // unscanned page. The rest of the session is unaffected.
                pages[newId] = ScanPageState.Unscanned
                pageEnhancements[newId] = ScanEnhancementSettings.DEFAULT
            }
        }

        _state.value = ScannerUiState(
            restore = ScannerRestoreState.Ready,
            active = _state.value.active,
            pageOrder = order,
            pages = pages,
            editor = null,
            persistence = _state.value.persistence.copy(
                dirty = needsPersist,
                omittedImageIds = emptySet(),
                lastFailure = null
            )
        )

        if (needsPersist) {
            revision++
            markDirty()
            flushImmediately()
        }
    }

    private fun decodeSpec(record: ScanPageRecord): ScanPageSpec? = try {
        with(ScanPageSpecCodec) { record.toScanPageSpec() }
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------------
    // Work queue
    // ---------------------------------------------------------------------

    private sealed interface WorkItem {
        val imageId: Long

        data class Scan(override val imageId: Long) : WorkItem
        data class Preview(override val imageId: Long) : WorkItem
    }

    private fun startQueue() {
        if (_state.value.restore != ScannerRestoreState.Ready) return
        if (!_state.value.active) return
        enqueuePendingWork()
        ensureWorker()
    }

    /**
     * Moves unscanned pages to [ScanPageState.Queued] and queues:
     *
     * 1. every unscanned/queued page (scan), then
     * 2. every ready page whose preview was dropped (rebuild).
     */
    private fun enqueuePendingWork() {
        val current = _state.value
        if (current.pages.isEmpty()) return

        val ids = LinkedHashSet(current.pageOrder)
        ids += current.pages.keys

        var changed = false
        val pages = LinkedHashMap<Long, ScanPageState>(current.pages.size)
        for ((id, page) in current.pages) pages[id] = page

        for (id in ids) {
            when (val page = pages[id]) {
                ScanPageState.Unscanned -> {
                    pages[id] = ScanPageState.Queued
                    changed = true
                    enqueue(WorkItem.Scan(id))
                }

                ScanPageState.Queued -> enqueue(WorkItem.Scan(id))

                is ScanPageState.Ready -> {
                    if (page.thumbnail == null) enqueue(WorkItem.Preview(id))
                }

                else -> Unit
            }
        }

        if (changed) _state.value = current.copy(pages = pages)
    }

    private fun enqueue(item: WorkItem) {
        // A newer item for the same page replaces the older one (e.g. retry
        // replaces a queued preview rebuild).
        pendingWork[item.imageId] = item
    }

    private fun ensureWorker() {
        if (!_state.value.active) return
        if (workerJob?.isActive == true) return
        if (pendingWork.isEmpty()) return

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                while (isActive && _state.value.active) {
                    val next = pendingWork.entries.firstOrNull() ?: break
                    pendingWork.remove(next.key)
                    runQueuedWork(next.value)
                }
            } finally {
                if (workerJob === self) workerJob = null
            }
        }
        workerJob = job
        job.start()
    }

    private suspend fun runQueuedWork(item: WorkItem) = coroutineScope {
        val id = item.imageId
        val job = launch {
            when (item) {
                is WorkItem.Scan -> processScan(id)
                is WorkItem.Preview -> processPreviewRebuild(id)
            }
        }
        pageJob = job
        pageJobId = id
        try {
            job.join()
        } finally {
            if (pageJob === job) {
                pageJob = null
                pageJobId = null
            }
        }
    }

    private suspend fun processScan(id: Long) {
        val generation = generations[id] ?: return
        val uri = pageUris[id] ?: return
        val page = _state.value.pages[id] ?: return
        if (page !is ScanPageState.Unscanned && page !is ScanPageState.Queued) return

        publishPageState(id, generation, ScanPageState.Processing)
        val enhancement = pageEnhancements[id] ?: ScanEnhancementSettings.DEFAULT

        var owned: Bitmap? = null
        try {
            imageWorkMutex.withLock {
                val result = processor.scan(id, uri, enhancement)
                owned = result.thumbnail
                publishReady(
                    id = id,
                    generation = generation,
                    spec = result.spec,
                    thumbnail = result.thumbnail,
                    warnings = result.warnings
                )
                // publishReady always consumes the bitmap (publish or recycle).
                owned = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            publishFailure(id, generation, ScanFailureCode.OUT_OF_MEMORY)
        } catch (e: Exception) {
            publishFailure(id, generation, failureCodeOf(e))
        } finally {
            recycleUnpublished(owned)
        }
    }

    private suspend fun processPreviewRebuild(id: Long) {
        val generation = generations[id] ?: return
        val page = _state.value.pages[id] as? ScanPageState.Ready ?: return
        if (page.thumbnail != null) return
        // Apply already invalidated earlier preview generations and renders its own thumbnail.
        // Never start another rebuild with the old spec under the new generation.
        val editor = _state.value.editor
        if (editor?.pageId == id && editor.applying) return
        val spec = page.spec
        val warnings = page.warnings

        var owned: Bitmap? = null
        try {
            imageWorkMutex.withLock {
                owned = processor.renderPreview(spec, THUMBNAIL_MAX_EDGE_PX)
                publishReady(
                    id = id,
                    generation = generation,
                    spec = spec,
                    thumbnail = owned!!,
                    warnings = warnings,
                    persistenceChanged = false
                )
                owned = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            publishFailure(id, generation, ScanFailureCode.OUT_OF_MEMORY)
        } catch (e: Exception) {
            publishFailure(id, generation, failureCodeOf(e))
        } finally {
            recycleUnpublished(owned)
        }
    }

    private fun publishPageState(id: Long, generation: Long, page: ScanPageState) {
        if (generations[id] != generation) return
        if (_state.value.pages[id] == null) return
        _state.value = _state.value.copy(
            pages = _state.value.pages + (id to page)
        )
    }

    /**
     * Publishes a ready page, or recycles [thumbnail] when the result is stale.
     *
     * Called from viewModelScope on Main. Cancellation may race a processor that
     * ignores it. Check the original Job before publishing, without suspending
     * between ownership transfer and the caller clearing its local reference.
     */
    private suspend fun publishReady(
        id: Long,
        generation: Long,
        spec: ScanPageSpec,
        thumbnail: Bitmap,
        warnings: Set<ScanWarning>,
        closeEditor: Boolean = false,
        persistenceChanged: Boolean = true
    ): Boolean {
        return if (currentCoroutineContext().isActive && !cleared &&
            generations[id] == generation && _state.value.pages.containsKey(id)
        ) {
            val current = _state.value
            val editor = if (closeEditor && current.editor?.pageId == id) {
                null
            } else {
                current.editor
            }
            _state.value = current.copy(
                pages = current.pages + (
                    id to ScanPageState.Ready(
                        spec = spec,
                        thumbnail = thumbnail,
                        warnings = warnings
                    )
                    ),
                editor = editor
            )
            pageEnhancements[id] = spec.enhancement
            if (persistenceChanged) {
                revision++
                markDirty()
                scheduleFlush()
            }
            true
        } else {
            // Never published: safe to recycle.
            recycleUnpublished(thumbnail)
            false
        }
    }

    private suspend fun publishFailure(id: Long, generation: Long, code: ScanFailureCode) {
        if (currentCoroutineContext().isActive) {
            if (cleared || generations[id] != generation) return
            val current = _state.value
            if (current.pages[id] == null) return

            val wasReady = current.pages[id] is ScanPageState.Ready
            if (current.editor?.pageId == id) {
                // A failed page cannot keep an editor draft based on its spec.
                cancelDraft()
            }
            _state.value = current.copy(
                pages = current.pages + (id to ScanPageState.Failed(code)),
                editor = current.editor?.takeIf { it.pageId != id }
            )
            if (wasReady) {
                // A restored spec that can no longer be rendered must not be
                // restored as Ready again after process death.
                revision++
                markDirty()
                scheduleFlush()
            }
        }
    }

    private suspend fun failDraft(id: Long, generation: Long, code: ScanFailureCode) {
        if (currentCoroutineContext().isActive) {
            if (cleared || generations[id] != generation) return
            val current = _state.value
            val editor = current.editor
            if (editor != null && editor.pageId == id) {
                _state.value = current.copy(
                    editor = editor.copy(applying = false, error = code)
                )
            }
        }
    }

    /**
     * A full-frame spec built from an already re-measured specification.
     *
     * The quad is deliberately *not* overwritten here: the statistics must
     * already have been measured on exactly this full frame geometry. Overwriting
     * the quad at this point would pair a full-frame crop with statistics of a
     * different crop, which is exactly the S3 P2-2 failure mode.
     */
    private fun fullFrameSpec(spec: ScanPageSpec): ScanPageSpec {
        check(ScanPageSpec.isFullFrame(spec.quad)) {
            "A full frame page requires full frame tone statistics."
        }
        return spec.copy(
            quadOrigin = QuadOrigin.FULL_FRAME,
            reviewConfirmed = true
        )
    }

    /**
     * Builds the private seed spec used when the page has no committed spec.
     *
     * Neither the seed quad nor the sentinel statistics are ever exposed to the
     * UI or to persistence: the very next call re-measures the real full-frame
     * page and returns the spec that is published.
     */
    private fun unmeasuredFullFrameSeed(
        id: Long,
        uri: Uri,
        enhancement: ScanEnhancementSettings
    ): ScanPageSpec = ScanPageSpec(
        imageId = id,
        uri = uri,
        quad = UNMEASURED_SEED_QUAD,
        quadOrigin = QuadOrigin.MANUAL,
        confidence = null,
        reviewConfirmed = false,
        enhancement = enhancement,
        quarterTurns = 0,
        autoTone = UNMEASURED_SEED_TONE
    )

    // ---------------------------------------------------------------------
    // Cancellation and ownership helpers
    // ---------------------------------------------------------------------

    private fun stopQueue() {
        workerJob?.cancel()
        workerJob = null
        pageJob?.cancel()
        pageJob = null
        pageJobId = null
        pendingWork.clear()

        // A page whose scan was interrupted goes back to Queued so activation
        // resumes it. Manual full-image work owns its own lifecycle and is not
        // reset here.
        val current = _state.value
        val manualIds = activeJobs.keys
        var changed = false
        val pages = LinkedHashMap<Long, ScanPageState>(current.pages.size)
        for ((id, page) in current.pages) {
            if (page is ScanPageState.Processing && id !in manualIds) {
                pages[id] = ScanPageState.Queued
                changed = true
            } else {
                pages[id] = page
            }
        }
        if (changed) _state.value = current.copy(pages = pages)
    }

    private fun cancelWorkFor(id: Long) {
        if (pageJobId == id) {
            pageJob?.cancel()
            pageJob = null
            pageJobId = null
        }
        activeJobs.remove(id)?.cancel()
        pendingWork.remove(id)
    }

    private fun cancelDraft() {
        draftJob?.cancel()
        draftJob = null
    }

    private fun registerManualJob(id: Long, job: Job) {
        activeJobs[id] = job
        job.start()
    }

    /**
     * Recycles a bitmap that was never published to [ScannerUiState].
     *
     * Never call this with a bitmap that is (or was) in a [ScanPageState.Ready]:
     * published previews are only ever dropped by reference.
     */
    private fun recycleUnpublished(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }

    private fun failureCodeOf(error: Throwable): ScanFailureCode = when (error) {
        is ScanPipelineException -> when (error.failure) {
            ScanPipelineFailure.UNREADABLE -> ScanFailureCode.SOURCE_UNREADABLE
            ScanPipelineFailure.DECODE_FAILED -> ScanFailureCode.DECODE_FAILED
            ScanPipelineFailure.INVALID_IMAGE_SIZE -> ScanFailureCode.INVALID_IMAGE_SIZE
            ScanPipelineFailure.OUT_OF_MEMORY -> ScanFailureCode.OUT_OF_MEMORY
            ScanPipelineFailure.DETECTION_FAILED -> ScanFailureCode.DETECTION_FAILED
            ScanPipelineFailure.UNSUPPORTED_COLOR_SPACE ->
                ScanFailureCode.COLOR_SPACE_UNSUPPORTED
            ScanPipelineFailure.TRANSFORM_FAILED -> ScanFailureCode.TRANSFORM_FAILED
            ScanPipelineFailure.ENHANCEMENT_FAILED -> ScanFailureCode.ENHANCEMENT_FAILED
            ScanPipelineFailure.INVALID_OUTPUT -> ScanFailureCode.INVALID_OUTPUT
            ScanPipelineFailure.UNEXPECTED -> ScanFailureCode.UNEXPECTED
        }

        is OutOfMemoryError -> ScanFailureCode.OUT_OF_MEMORY
        is SecurityException -> ScanFailureCode.SOURCE_UNREADABLE
        else -> ScanFailureCode.UNEXPECTED
    }

    override fun onCleared() {
        cleared = true
        workerJob?.cancel()
        workerJob = null
        pageJob?.cancel()
        pageJob = null
        pageJobId = null
        cancelDraft()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        pendingWork.clear()
        flushJob?.cancel()
        flushJob = null
        _restoreRequest.value = null

        // Drop every reference. Published bitmaps are deliberately not recycled:
        // a Compose render node may still own the pixels.
        _state.value = _state.value.copy(
            active = false,
            pageOrder = emptyList(),
            pages = emptyMap(),
            editor = null
        )
        pageUris.clear()
        pageEnhancements.clear()
        generations.clear()

        super.onCleared()
    }

    companion object {
        /**
         * SavedStateHandle key of the session container.
         *
         * The same [PersistedScanSession] format as the local store is used, so
         * both restore layers share one decoder and one set of limits.
         */
        const val SAVED_SESSION_KEY: String = "scanner_session_v1"
    }
}
