package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.persistence.PersistedScanSession
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.scanner.processing.ScanWarning

/**
 * The single restore barrier of the scanner session.
 *
 * There is exactly one value with this meaning. The UI must not keep a second
 * `restoreDone` flag: while this is [Loading] no scan work may start and no PDF
 * may be exported, because the page map is not authoritative yet.
 */
internal sealed interface ScannerRestoreState {

    /** The session is being restored, or a [RestoreRequest] waits for the UI. */
    data object Loading : ScannerRestoreState

    /** The page map is authoritative and the scanner may work on it. */
    data object Ready : ScannerRestoreState
}

/**
 * User visible confirmation state of one page.
 *
 * This is *derived* from [ScanPageSpec]; it is never stored separately. The only
 * stored fact is [ScanPageSpec.reviewConfirmed].
 *
 * A MEDIUM automatic detection needs a confirmation. A manual or full frame
 * crop never does: the user already made the decision that caused the crop.
 */
internal enum class ReviewState {
    NOT_REQUIRED,
    PENDING,
    CONFIRMED
}

/**
 * Derives [ReviewState] from the three facts that decide it.
 *
 * The separate overload is deliberately free of Android types so the complete
 * rule table is host-testable without constructing a [ScanPageSpec] (which
 * needs an Android `Uri`).
 *
 * Note that a `null` confidence is *not* [DetectionConfidence.NOT_FOUND]: it
 * means detection never ran or did not finish. Neither value ever requires a
 * confirmation.
 */
internal fun reviewStateOf(
    confidence: DetectionConfidence?,
    quadOrigin: QuadOrigin,
    reviewConfirmed: Boolean
): ReviewState = when {
    confidence == DetectionConfidence.MEDIUM &&
        quadOrigin == QuadOrigin.AUTO &&
        !reviewConfirmed -> ReviewState.PENDING

    confidence == DetectionConfidence.MEDIUM &&
        quadOrigin == QuadOrigin.AUTO -> ReviewState.CONFIRMED

    else -> ReviewState.NOT_REQUIRED
}

/** [reviewStateOf] for a committed page specification. */
internal fun reviewStateOf(spec: ScanPageSpec): ReviewState =
    reviewStateOf(
        confidence = spec.confidence,
        quadOrigin = spec.quadOrigin,
        reviewConfirmed = spec.reviewConfirmed
    )

/**
 * Machine readable reason a page can no longer be produced.
 *
 * The identity of the page is never lost: a failed page stays in the session
 * map with this code so the UI can offer retry / use original / remove.
 */
internal enum class ScanFailureCode {
    OUT_OF_MEMORY,
    SOURCE_UNREADABLE,
    COLOR_SPACE_UNSUPPORTED,
    DECODE_FAILED,
    INVALID_IMAGE_SIZE,
    DETECTION_FAILED,
    TRANSFORM_FAILED,
    ENHANCEMENT_FAILED,
    INVALID_OUTPUT,
    UNEXPECTED
}

/**
 * State of one scanned page.
 *
 * The complete state machine is:
 *
 * ```
 * Unscanned -> Queued -> Processing -> Ready | Failed
 *                    ^                     |
 *                    +------- retry -------+
 * ```
 *
 * [Ready] intentionally holds only the immutable [ScanPageSpec], the published
 * thumbnail and the non fatal warnings. The review state is derived from the
 * spec through [Ready.review]; there is no second copy that could disagree.
 */
internal sealed interface ScanPageState {

    /** The page has never been scanned; the work queue owns it. */
    data object Unscanned : ScanPageState

    /** The page waits in the single sequential work queue. */
    data object Queued : ScanPageState

    /** The page is being decoded, detected or enhanced right now. */
    data object Processing : ScanPageState

    /**
     * The page has a committed spec and (usually) a preview.
     *
     * @property thumbnail a *published* bitmap. The ViewModel never recycles it;
     *   removing or replacing the state only drops the reference, because a
     *   Compose render node may still be drawing it. A `null` thumbnail is a
     *   normal memory pressure state and is rebuilt with
     *   `ScanPipeline.renderPreview`, never by re-running the detector.
     * @property warnings non fatal enhancement observations.
     */
    data class Ready(
        val spec: ScanPageSpec,
        val thumbnail: Bitmap?,
        val warnings: Set<ScanWarning>
    ) : ScanPageState {

        /** Confirmation state derived from [spec]; never stored twice. */
        val review: ReviewState
            get() = reviewStateOf(spec)
    }

    /** The page could not be produced; the identity and failure code are kept. */
    data class Failed(val code: ScanFailureCode) : ScanPageState
}

/**
 * Why a PDF cannot be built from the current session.
 *
 * The values are returned in a fixed priority order by [exportBlockOf], so two
 * simultaneous reasons always produce the same, deterministic answer.
 */
internal sealed interface ExportBlock {

    /** The restore barrier is still closed. */
    data object Restoring : ExportBlock

    /** No page exists at all. */
    data object NoImages : ExportBlock

    /** At least one page is unscanned, queued or processing. */
    data object Processing : ExportBlock

    /** At least one page failed; [count] is the number of failed pages. */
    data class Failed(val count: Int) : ExportBlock

    /** At least one MEDIUM automatic crop still waits for confirmation. */
    data class PendingReview(val count: Int) : ExportBlock

    /** Every page is ready and confirmed; export may start. */
    data object None : ExportBlock
}

/**
 * The export relevant projection of a [ScanPageState].
 *
 * Keeping this small enum makes [exportBlockOf] a pure host-testable function
 * and keeps the block priority in exactly one place.
 */
internal enum class ExportPageStatus {
    UNSCANNED,
    QUEUED,
    PROCESSING,
    FAILED,
    PENDING_REVIEW,
    READY
}

/** Projects one page onto its export status. */
internal fun ScanPageState.exportStatus(): ExportPageStatus = when (this) {
    ScanPageState.Unscanned -> ExportPageStatus.UNSCANNED
    ScanPageState.Queued -> ExportPageStatus.QUEUED
    ScanPageState.Processing -> ExportPageStatus.PROCESSING
    is ScanPageState.Failed -> ExportPageStatus.FAILED
    is ScanPageState.Ready ->
        if (review == ReviewState.PENDING) {
            ExportPageStatus.PENDING_REVIEW
        } else {
            ExportPageStatus.READY
        }
}

/**
 * Computes the export block from already projected page statuses.
 *
 * Priority, fixed on purpose:
 *
 * 1. restore not ready -> [ExportBlock.Restoring]
 * 2. no pages -> [ExportBlock.NoImages]
 * 3. any unscanned / queued / processing -> [ExportBlock.Processing]
 * 4. any failed -> [ExportBlock.Failed]
 * 5. any pending MEDIUM review -> [ExportBlock.PendingReview]
 * 6. otherwise -> [ExportBlock.None]
 */
internal fun exportBlockOf(
    restore: ScannerRestoreState,
    statuses: List<ExportPageStatus>
): ExportBlock {
    if (restore != ScannerRestoreState.Ready) return ExportBlock.Restoring
    if (statuses.isEmpty()) return ExportBlock.NoImages

    if (statuses.any {
            it == ExportPageStatus.UNSCANNED ||
                it == ExportPageStatus.QUEUED ||
                it == ExportPageStatus.PROCESSING
        }
    ) {
        return ExportBlock.Processing
    }

    val failed = statuses.count { it == ExportPageStatus.FAILED }
    if (failed > 0) return ExportBlock.Failed(failed)

    val pending = statuses.count { it == ExportPageStatus.PENDING_REVIEW }
    if (pending > 0) return ExportBlock.PendingReview(pending)

    return ExportBlock.None
}

/**
 * The local session snapshot that still waits for the UI to seed
 * `SelectedImagesState`.
 *
 * The request is kept in the ViewModel until [ScannerViewModel.confirmImagesBound]
 * is called, so a UI that is destroyed and recreated can collect it again.
 * Nothing may be scanned while it is pending.
 */
internal data class RestoreRequest(val session: PersistedScanSession)

/** Why the last session write did not persist everything. */
internal sealed interface ScanPersistenceFailure {

    /** The local preferences write failed. */
    data object StorageWriteFailed : ScanPersistenceFailure

    /** The session exceeded the S3 codec limits; some pages/specs were dropped. */
    data class Incomplete(val omittedImageIds: Set<Long>) : ScanPersistenceFailure

    /** An unexpected failure while preparing the snapshot. */
    data object Unexpected : ScanPersistenceFailure
}

/**
 * Persistence bookkeeping of the session.
 *
 * This is *not* a restore barrier; it only says whether the last write covered
 * the whole current session and which pages it could not store.
 */
internal data class ScanPersistenceStatus(
    val dirty: Boolean = false,
    val omittedImageIds: Set<Long> = emptySet(),
    val lastFailure: ScanPersistenceFailure? = null,
    val lastSavedAtMillis: Long = 0L
)

/**
 * The uncommitted edit draft of one page.
 *
 * [baseSpec] is the committed page. Slider/quad changes only mutate this draft;
 * the committed spec is never touched until [applyDraft] succeeds. The draft is
 * deliberately not persisted: after process death only [baseSpec] is restored.
 *
 * ### Crop intent
 *
 * The crop the user chose is not fully described by the corner coordinates:
 * *the same quad* can mean different origins ("the detector found the complete
 * image" vs "the user explicitly chose the complete image"). [fullFrameRequested]
 * records that decision independently of [quad], so "use the whole image" stays
 * an effective change even when the four corners already equal
 * [ScanPageSpec.FULL_FRAME_QUAD], and a later manual drag clears the intent
 * again.
 *
 * The three change facts are deliberately separate:
 *
 * - [geometryChanged]: the corner coordinates differ from the committed page;
 * - [cropIntentChanged]: the crop the user chose (or the render path it
 *   implies) differs from the committed one, even if the quad is identical;
 * - [changed]: something has to be committed, which also covers the enhancement
 *   and rotation.
 */
internal data class ScanEditorDraft(
    val pageId: Long,
    val baseSpec: ScanPageSpec,
    val quad: ScanQuad,
    val enhancement: ScanEnhancementSettings,
    val quarterTurns: Int,
    /**
     * True when the user explicitly chose the complete image.
     *
     * Cleared by a manual corner move, by [reset] and by [of]; a request that
     * does not change the committed origin (the committed page already is
     * [QuadOrigin.FULL_FRAME]) is not an effective change.
     */
    val fullFrameRequested: Boolean = false,
    val applying: Boolean = false,
    val error: ScanFailureCode? = null
) {

    /** The actual four corners differ from the committed page. */
    val geometryChanged: Boolean
        get() = quad.corners != baseSpec.quad.corners

    /**
     * The crop decision differs from the committed page.
     *
     * This is `true` for a corner move *and* for an explicit "use the whole
     * image" request whose committed origin is not already
     * [QuadOrigin.FULL_FRAME] (the coordinates may be identical in that case).
     */
    val cropIntentChanged: Boolean
        get() = geometryChanged ||
            (fullFrameRequested && baseSpec.quadOrigin != QuadOrigin.FULL_FRAME)

    val enhancementChanged: Boolean
        get() = enhancement != baseSpec.enhancement

    val rotationChanged: Boolean
        get() = quarterTurns != baseSpec.quarterTurns

    /** True when applying the draft would change the committed page. */
    val changed: Boolean
        get() = cropIntentChanged || enhancementChanged || rotationChanged

    /** Drops every uncommitted change, keeping the page and the error reset. */
    fun reset(): ScanEditorDraft = copy(
        quad = baseSpec.quad,
        enhancement = baseSpec.enhancement,
        quarterTurns = baseSpec.quarterTurns,
        fullFrameRequested = false,
        error = null
    )

    companion object {
        fun of(spec: ScanPageSpec): ScanEditorDraft = ScanEditorDraft(
            pageId = spec.imageId,
            baseSpec = spec,
            quad = spec.quad,
            enhancement = spec.enhancement,
            quarterTurns = spec.quarterTurns,
            fullFrameRequested = false
        )
    }
}

/**
 * A rendered editor effect preview.
 *
 * [bitmap] and the two modes belong to the same render request; the editor must
 * never pair a bitmap with the modes of another request (the generation guard in
 * `ScanEditorScreen` is what enforces that).
 *
 * [requestedMode] is the mode of the draft that was rendered, [appliedMode] is
 * the mode the enhancement engine actually produced. They differ only for
 * [EnhancementMode.BLACK_AND_WHITE] pages that fell back to grayscale.
 */
internal data class EditorPreview(
    val bitmap: Bitmap,
    val requestedMode: EnhancementMode,
    val appliedMode: EnhancementMode
) {
    /**
     * True when the preview asked for black and white but the page was emitted
     * as grayscale. In that state the threshold control cannot change a pixel
     * and must not be presented as effective.
     */
    val fellBackToGrayscale: Boolean
        get() = requestedMode == EnhancementMode.BLACK_AND_WHITE &&
            appliedMode != EnhancementMode.BLACK_AND_WHITE
}


/**
 * The complete scanner screen state.
 *
 * There is one state flow for the whole session: page states, the editor draft
 * and persistence bookkeeping cannot drift into independent flows.
 *
 * [pageOrder] is the image list order owned by `SelectedImagesState`. [pages] is
 * a lookup map only and must never be iterated to define the PDF page order.
 */
internal data class ScannerUiState(
    val restore: ScannerRestoreState = ScannerRestoreState.Loading,
    val active: Boolean = false,
    val pageOrder: List<Long> = emptyList(),
    val pages: Map<Long, ScanPageState> = emptyMap(),
    val editor: ScanEditorDraft? = null,
    val persistence: ScanPersistenceStatus = ScanPersistenceStatus()
) {

    /** The current export block; see [exportBlockOf] for the fixed priority. */
    val exportBlock: ExportBlock
        get() = exportBlockOf(restore, pagesInOrder().map { it.exportStatus() })

    /**
     * Pages in list order, followed by any map entry that is not in
     * [pageOrder] (a transient inconsistency must not hide a running page from
     * the export block).
     */
    fun pagesInOrder(): List<ScanPageState> {
        val ordered = ArrayList<ScanPageState>(pages.size)
        val seen = HashSet<Long>(pages.size)
        for (id in pageOrder) {
            val page = pages[id] ?: continue
            if (seen.add(id)) ordered += page
        }
        for ((id, page) in pages) {
            if (seen.add(id)) ordered += page
        }
        return ordered
    }
}
