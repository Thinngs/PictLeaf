package com.eidric.imagetopdf.ui.main

import androidx.core.net.toUri
import android.content.Context
import android.util.Log
import androidx.activity.compose.BackHandler
import com.eidric.imagetopdf.image.ImageUriAccess
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.eidric.imagetopdf.R
import com.eidric.imagetopdf.ui.scanner.ExportBlock
import com.eidric.imagetopdf.ui.scanner.ReviewState
import com.eidric.imagetopdf.ui.scanner.ScanEditorScreen
import com.eidric.imagetopdf.ui.scanner.ScanPageState
import com.eidric.imagetopdf.ui.scanner.ScannerFailureDialog
import com.eidric.imagetopdf.ui.scanner.ScannerGrid
import com.eidric.imagetopdf.ui.scanner.ScannerRestoreDecision
import com.eidric.imagetopdf.ui.scanner.ScannerRestoreState
import com.eidric.imagetopdf.ui.scanner.ScannerReviewDialog
import com.eidric.imagetopdf.ui.scanner.ScannerStatusPanel
import com.eidric.imagetopdf.ui.scanner.ScannerUiState
import com.eidric.imagetopdf.ui.scanner.ScannerViewModel
import com.eidric.imagetopdf.ui.scanner.canBuildScannerExport
import com.eidric.imagetopdf.ui.scanner.decideScannerRestore
import com.eidric.imagetopdf.ui.scanner.seededPageIdRemap
import com.eidric.imagetopdf.ui.scanner.shouldReleaseUnreferencedGrants
import com.eidric.imagetopdf.ui.theme.ImageToPDFTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_IMAGES_PER_PICK = 99

private const val TAG = "MainScreen"

/** Upper bound of the best-effort persistence attempt before a scanner export. */
private const val EXPORT_FLUSH_TIMEOUT_MILLIS: Long = 2_000L

/** The two workflows of the single main screen. */
internal enum class MainMode {
    PDF,
    SCANNER
}

/** Test tags of the top level screen controls. */
internal object MainScreenTestTags {
    const val MODE_PDF: String = "main_mode_pdf"
    const val MODE_SCANNER: String = "main_mode_scanner"
    const val EXPORT_BUTTON: String = "main_export_button"
}

/**
 * Outcome of one restore handshake attempt.
 *
 * [handled] is false when there was nothing safely resolvable (no pending
 * request, or the barrier already opened). The caller must not show a message in
 * that case; another composition/effect run owns the request.
 */
internal data class ScannerRestoreResolution(
    val handled: Boolean,
    val rejected: Boolean,
    val unreadableCount: Int
)

/**
 * Resolves the pending scanner restore request against the authoritative image
 * list.
 *
 * This is the only place that mutates `SelectedImagesState` during restore. It
 * is a suspend function only because URI readability is checked off the main
 * thread; the actual `addAll` + `confirmImagesBound` pair is one synchronous
 * block with no suspension point between them, so a partially seeded list can
 * never be confirmed.
 *
 * Must be called on the main thread.
 */
internal suspend fun resolveScannerRestore(
    imagesState: SelectedImagesState,
    scannerViewModel: ScannerViewModel,
    context: Context
): ScannerRestoreResolution {
    val request = scannerViewModel.restoreRequest.value
        ?: return ScannerRestoreResolution(handled = false, rejected = false, unreadableCount = 0)
    if (scannerViewModel.state.value.restore != ScannerRestoreState.Loading) {
        return ScannerRestoreResolution(handled = false, rejected = false, unreadableCount = 0)
    }

    val current = imagesState.images.toList()
    val decision = decideScannerRestore(
        currentImageIds = current.map { it.id },
        currentUris = current.map { it.uri.toString() },
        isRestored = imagesState.isRestored,
        session = request.session
    )

    when (decision) {
        ScannerRestoreDecision.Reject -> {
            scannerViewModel.rejectRestore()
            return ScannerRestoreResolution(handled = true, rejected = true, unreadableCount = 0)
        }

        is ScannerRestoreDecision.Confirm -> {
            scannerViewModel.confirmImagesBound(decision.idRemap)
            return ScannerRestoreResolution(handled = true, rejected = false, unreadableCount = 0)
        }

        ScannerRestoreDecision.Seed -> Unit
    }

    // Fresh-empty seeding. Readability is checked with the existing lightweight
    // grant probe, off the main thread. The result is reported to the user but
    // never used to skip a page: dropping one page here would break the
    // one-to-one id mapping and the persisted order. An unreadable page still
    // fails with an explicit SOURCE_UNREADABLE state when it is scanned.
    val unreadableCount = withContext(Dispatchers.IO) {
        request.session.pages.count { page ->
            !ImageUriAccess.isReadable(context, page.uri.toUri())
        }
    }

    // The probe above is the only suspension. Re-check that nothing changed
    // while it ran; merging a new picker result with the old session would be
    // exactly the corruption the handshake is meant to prevent.
    if (scannerViewModel.restoreRequest.value !== request ||
        scannerViewModel.state.value.restore != ScannerRestoreState.Loading
    ) {
        return ScannerRestoreResolution(handled = false, rejected = false, unreadableCount = 0)
    }
    if (imagesState.images.isNotEmpty() || imagesState.isRestored) {
        scannerViewModel.rejectRestore()
        return ScannerRestoreResolution(handled = true, rejected = true, unreadableCount)
    }

    val beforeSize = imagesState.images.size
    imagesState.addAll(request.session.pages.map { it.uri.toUri() })
    val added = imagesState.images.drop(beforeSize)
    val remap = seededPageIdRemap(
        pages = request.session.pages,
        seededIds = added.map { it.id },
        seededUris = added.map { it.uri.toString() }
    )

    if (remap == null) {
        // Defensive rollback of the just appended entries; never confirm a
        // partial mapping.
        imagesState.removeByIds(added.mapTo(mutableSetOf()) { it.id })
        scannerViewModel.rejectRestore()
        return ScannerRestoreResolution(handled = true, rejected = true, unreadableCount)
    }

    scannerViewModel.confirmImagesBound(remap)
    return ScannerRestoreResolution(handled = true, rejected = false, unreadableCount)
}

@Composable
internal fun MainScreen(
    exportViewModel: PdfExportViewModel,
    scannerViewModel: ScannerViewModel,
    modifier: Modifier = Modifier,
    selectedImages: SelectedImagesState = rememberSelectedImagesState()
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val exportState by exportViewModel.state.collectAsState()
    val scannerState by scannerViewModel.state.collectAsState()
    val restoreRequest by scannerViewModel.restoreRequest.collectAsState()
    val restoreState = scannerState.restore
    val isBusy = exportState !is PdfExportUiState.Idle

    // A short lived UI lock covering the asynchronous snapshot/flush step before
    // the real PdfExportViewModel state becomes Generating. It never replaces
    // that state machine; it only prevents a second click from capturing a
    // second snapshot during the flush window. It also disables image edits in
    // that window, because a deleted page could release a media grant the
    // captured Prepared snapshot still needs.
    var exportStartPending by remember { mutableStateOf(false) }

    var modeIndex by rememberSaveable { mutableIntStateOf(MainMode.PDF.ordinal) }
    val mode = MainMode.entries.getOrElse(modeIndex) { MainMode.PDF }

    // Restore handshake. The scanner state's own restore barrier is the only
    // gate; there is deliberately no second "restore done" flag in the UI.
    LaunchedEffect(scannerViewModel, restoreRequest, restoreState) {
        if (restoreState != ScannerRestoreState.Loading) return@LaunchedEffect
        if (restoreRequest == null) return@LaunchedEffect

        val resolution = resolveScannerRestore(
            imagesState = selectedImages,
            scannerViewModel = scannerViewModel,
            context = context
        )
        if (!resolution.handled) return@LaunchedEffect

        // These messages are fired from the composition scope: resolving the
        // request changes the effect keys and would cancel a suspending
        // showSnackbar owned by this effect.
        if (resolution.rejected) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    message = resources.getString(R.string.scan_restore_rejected),
                    duration = SnackbarDuration.Long
                )
            }
        }
        if (resolution.unreadableCount > 0) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    message = resources.getString(
                        R.string.scan_restore_unreadable,
                        resolution.unreadableCount
                    ),
                    duration = SnackbarDuration.Long
                )
            }
        }
    }

    // The single image-list synchronization channel. It starts only after the
    // restore barrier is Ready, so the first emission is always the complete
    // authoritative list (including an empty one). Observing id+URI pairs makes
    // the content comparison explicit: a reordered or replaced list emits, an
    // unchanged list does not.
    LaunchedEffect(scannerViewModel, restoreState) {
        if (restoreState != ScannerRestoreState.Ready) return@LaunchedEffect

        snapshotFlow {
            selectedImages.images.map { image -> image.id to image.uri }
        }.collect { entries ->
            scannerViewModel.bindImages(
                entries.map { entry -> SelectedImage(entry.first, entry.second) }
            )
        }
    }

    // Mode activation waits for the restore handshake. While Loading no queue is
    // started at all; the retained ViewModel keeps its state across config
    // changes and mode switches.
    LaunchedEffect(scannerViewModel, mode, restoreState) {
        if (restoreState != ScannerRestoreState.Ready) return@LaunchedEffect
        scannerViewModel.setActive(mode == MainMode.SCANNER)
    }

    // A dropped preview (trimMemory) is rebuilt through the existing queue, never
    // by re-running detection. Activating an already active scanner is an
    // idempotent "queue missing previews" request, so this converges as soon as
    // every Ready page has a thumbnail again.
    LaunchedEffect(scannerViewModel, scannerState) {
        if (scannerState.restore != ScannerRestoreState.Ready) return@LaunchedEffect
        if (!scannerState.active) return@LaunchedEffect
        val missingPreview = scannerState.pages.values.any { page ->
            page is ScanPageState.Ready && page.thumbnail == null
        }
        if (missingPreview) {
            scannerViewModel.setActive(true)
        }
    }

    // Releasing persistable grants is only allowed once the restore barrier is
    // open and the list is definitively empty. Before that the local session may
    // still be about to seed this very list.
    val listIsEmpty = selectedImages.images.isEmpty()
    LaunchedEffect(selectedImages, restoreState, listIsEmpty) {
        if (!shouldReleaseUnreferencedGrants(restoreState, listIsEmpty)) {
            return@LaunchedEffect
        }
        if (selectedImages.images.isEmpty()) ImageUriAccess.releaseAll(context)
    }

    // Restored URIs may no longer be readable (process death, temporary grant
    // expiry, deleted file). Validate them off the main thread and drop the
    // broken entries with an explicit message. Waiting for the scanner barrier
    // keeps the cleanup from racing the restore handshake.
    //
    // exportState is a key so that a validation cut short by a starting export
    // is repeated once the screen is idle again instead of being dropped.
    LaunchedEffect(selectedImages, exportState, restoreState) {
        if (restoreState != ScannerRestoreState.Ready) return@LaunchedEffect
        if (selectedImages.images.isEmpty() || !selectedImages.isRestored) {
            return@LaunchedEffect
        }

        val restored = selectedImages.images.toList()
        val unreadableIds = withContext(Dispatchers.IO) {
            restored
                .filterNot { ImageUriAccess.isReadable(context, it.uri) }
                .mapTo(mutableSetOf()) { it.id }
        }
        if (unreadableIds.isEmpty()) return@LaunchedEffect

        // Re-check right before mutating: an export may have started while the
        // URIs were validated, and it must keep every media grant it reads.
        if (!exportViewModel.state.value.allowsImageEdits()) return@LaunchedEffect

        val removed = selectedImages.removeByIds(unreadableIds)
        if (removed.isEmpty()) return@LaunchedEffect

        // Broken entries usually have no persistable grant; still clean up as a
        // best effort, but keep grants that are shared by a duplicate entry.
        val toRelease = removed.map { it.uri }
            .distinct()
            .filterNot { selectedImages.hasUri(it) }
        if (toRelease.isNotEmpty()) {
            ImageUriAccess.release(context, toRelease)
        }

        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = resources.getString(R.string.images_unavailable, removed.size),
            duration = SnackbarDuration.Long
        )
    }

    // Results of the export are one-shot snackbars. The channel used by the
    // ViewModel buffers them until this collector is attached again.
    LaunchedEffect(exportViewModel) {
        exportViewModel.messages.collect { message ->
            val text = when (message) {
                PdfExportMessage.Saved -> resources.getString(R.string.pdf_saved)
                is PdfExportMessage.Failed -> message.failure.userMessage(context)
            }
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = text,
                duration = if (message is PdfExportMessage.Failed) {
                    SnackbarDuration.Long
                } else {
                    SnackbarDuration.Short
                }
            )
        }
    }

    // Token of the export that launched the system picker. It survives a
    // configuration change, so a result that arrives after the activity was
    // recreated is still attributed to the export that requested it. 0 means
    // that this screen has not launched a picker yet.
    var destinationRequestToken by rememberSaveable { mutableStateOf(0L) }

    // Remember the contract: rememberLauncherForActivityResult uses it as a
    // DisposableEffect key, and the contract has no value equality worth keeping.
    val createPdfDocumentContract = remember {
        ActivityResultContracts.CreateDocument("application/pdf")
    }
    val createPdfDocument = rememberLauncherForActivityResult(
        contract = createPdfDocumentContract
    ) { destinationUri ->
        // Route the result with the token of the export that opened the
        // picker. If that export has been abandoned in the meantime, the
        // ViewModel drops the result instead of applying it to a newer one.
        exportViewModel.onDestinationResult(
            uri = destinationUri,
            requestToken = destinationRequestToken.takeIf { it != 0L }
        )
    }

    // Open the system picker exactly once per completed export, and only while
    // the activity is resumed. Launching a file picker from the background can
    // be blocked by the platform, which would leave the screen busy with no
    // picker; waiting for RESUMED avoids that. The ViewModel remembers that the
    // prompt was requested, so rotating the activity while the picker is open
    // does not open a second one.
    val lifecycleOwner = context as? LifecycleOwner
    LaunchedEffect(exportState, lifecycleOwner) {
        val awaiting = exportState as? PdfExportUiState.AwaitingDestination
            ?: return@LaunchedEffect
        if (lifecycleOwner == null) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!exportViewModel.onDestinationPromptRequested(awaiting.token)) {
                return@repeatOnLifecycle
            }
            destinationRequestToken = awaiting.token
            try {
                createPdfDocument.launch(awaiting.suggestedFileName)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to launch the document picker: ${e.javaClass.simpleName}")
                exportViewModel.onDestinationLaunchFailed()
            }
        }
    }

    // Remember the contract: rememberLauncherForActivityResult uses it as a
    // DisposableEffect key, and PickMultipleVisualMedia has no equals().
    val pickImageContract = remember {
        ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES_PER_PICK)
    }
    val pickImages = rememberLauncherForActivityResult(contract = pickImageContract) { pickedUris ->
        // Cancelled picker: keep the current list untouched.
        if (pickedUris.isEmpty()) return@rememberLauncherForActivityResult

        scope.launch {
            // MIME detection may hit the provider; keep it off the main thread.
            val imageUris = withContext(Dispatchers.IO) {
                pickedUris.filter { ImageUriAccess.isImageType(context, it) }
            }
            val skippedNonImage = pickedUris.size - imageUris.size

            // The picker result is processed asynchronously. Re-check at the
            // moment of mutation: an export may have started while the MIME
            // types were resolved. Adding images now would change the list
            // under a running export (and could release grants it is using),
            // so the whole result is dropped instead.
            if (!exportViewModel.state.value.allowsImageEdits() || exportStartPending) {
                Log.w(TAG, "Ignoring picked images because an export is in progress.")
                return@launch
            }

            val accepted = selectedImages.appendPicked(imageUris)
            val overflow = imageUris.size - accepted.size
            if (accepted.isNotEmpty()) {
                // Best effort: providers without persistable grants keep the
                // temporary grant for this session.
                ImageUriAccess.persist(context, accepted)
            }

            val messages = buildList {
                if (overflow > 0) {
                    add(
                        resources.getString(
                            R.string.pick_limit_exceeded,
                            MAX_IMAGES_PER_PICK,
                            MAX_SELECTED_PAGES,
                            overflow
                        )
                    )
                }
                if (skippedNonImage > 0) {
                    add(resources.getString(R.string.pick_non_image_skipped, skippedNonImage))
                }
            }
            if (messages.isNotEmpty()) {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    message = messages.joinToString("\n"),
                    duration = SnackbarDuration.Long
                )
            }
        }
    }

    val removeImage: (Long) -> Unit = { id ->
        if (exportViewModel.state.value.allowsImageEdits()) {
            selectedImages.removeById(id)?.let { removed ->
                // A URI may be present several times; release the persisted
                // grant only when the last entry pointing at it is gone.
                if (!selectedImages.hasUri(removed.uri)) {
                    ImageUriAccess.release(context, listOf(removed.uri))
                }
            }
        }
    }

    val busyLabelRes: Int? = when (exportState) {
        PdfExportUiState.Idle -> null
        PdfExportUiState.Generating -> R.string.pdf_generating
        PdfExportUiState.Saving -> R.string.pdf_saving
        is PdfExportUiState.AwaitingDestination -> R.string.pdf_waiting_destination
    }

    // Streaming to an external provider is not transactional. Allow cancellation
    // while the app still owns the complete output.
    val onCancelExport: (() -> Unit)? = when (exportState) {
        PdfExportUiState.Generating -> exportViewModel::cancelGeneration
        is PdfExportUiState.AwaitingDestination -> exportViewModel::cancelDestinationWait
        else -> null
    }

    // Per page dialog. A page id of 0 means "no dialog"; SelectedImagesState
    // starts its ids at 1.
    var reviewPageId by rememberSaveable { mutableStateOf(0L) }
    var failedPageId by rememberSaveable { mutableStateOf(0L) }

    LaunchedEffect(scannerState, mode, reviewPageId) {
        if (reviewPageId == 0L) return@LaunchedEffect
        val page = scannerState.pages[reviewPageId]
        if (mode != MainMode.SCANNER ||
            page !is ScanPageState.Ready ||
            page.review != ReviewState.PENDING
        ) {
            reviewPageId = 0L
        }
    }
    LaunchedEffect(scannerState, mode, failedPageId) {
        if (failedPageId == 0L) return@LaunchedEffect
        val page = scannerState.pages[failedPageId]
        if (mode != MainMode.SCANNER || page !is ScanPageState.Failed) {
            failedPageId = 0L
        }
    }
    LaunchedEffect(isBusy) {
        if (isBusy) {
            reviewPageId = 0L
            failedPageId = 0L
        }
    }

    // The scanner snapshot/flush step runs before PdfExportViewModel becomes
    // busy. Edits must already be locked during that window, otherwise a deleted
    // page could release a media grant the captured Prepared snapshot still
    // needs.
    val editsEnabled = !isBusy && !exportStartPending

    val scannerExportReady = mode == MainMode.SCANNER &&
        restoreState == ScannerRestoreState.Ready &&
        scannerState.exportBlock == ExportBlock.None &&
        canBuildScannerExport(selectedImages.images, scannerState)
    val exportEnabled = if (mode == MainMode.SCANNER) {
        scannerExportReady && !isBusy && !exportStartPending
    } else {
        selectedImages.images.isNotEmpty() && !isBusy && !exportStartPending
    }

    val openPage: (Long) -> Unit = { id ->
        when (val page = scannerState.pages[id]) {
            is ScanPageState.Ready -> {
                if (page.review == ReviewState.PENDING) reviewPageId = id
            }

            is ScanPageState.Failed -> failedPageId = id
            else -> Unit
        }
    }

    // The manual crop/enhancement editor is opened for any committed page, not
    // only for pages that still need a confirmation. The draft lives in the
    // ViewModel, so opening the editor never changes the committed spec and the
    // editor is rebuilt from the same state after a configuration change.
    val editPage: (Long) -> Unit = { id ->
        if (editsEnabled && exportViewModel.state.value.allowsImageEdits()) {
            if (scannerState.pages[id] is ScanPageState.Ready) {
                reviewPageId = 0L
                failedPageId = 0L
                scannerViewModel.openEditor(id)
            }
        }
    }

    val onGeneratePdf: () -> Unit = {
        if (mode == MainMode.SCANNER) {
            if (!scannerExportReady || exportStartPending) {
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(
                        message = resources.getString(R.string.scan_export_state_changed),
                        duration = SnackbarDuration.Long
                    )
                }
            } else {
                // Fix the order at the moment of the click. Duplicate URIs stay
                // independent entries because the snapshot uses this list as is.
                val orderSnapshot = selectedImages.images.toList()
                exportStartPending = true
                scope.launch {
                    try {
                        val pages = scannerViewModel.buildExportPages(orderSnapshot)
                        if (pages == null) {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                message = resources.getString(R.string.scan_export_state_changed),
                                duration = SnackbarDuration.Long
                            )
                            return@launch
                        }

                        // Memory is the export authority. The flush only makes
                        // the same snapshot restartable; a failure is reported
                        // but never blocks the export.
                        val flushed = try {
                            withTimeoutOrNull(EXPORT_FLUSH_TIMEOUT_MILLIS) {
                                scannerViewModel.flushNow()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(
                                TAG,
                                "Scanner flush before export failed: ${e.javaClass.simpleName}"
                            )
                            false
                        }
                        if (flushed != true) {
                            scope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(
                                    message = resources.getString(
                                        R.string.scan_flush_failed_export
                                    ),
                                    duration = SnackbarDuration.Long
                                )
                            }
                        }

                        exportViewModel.startExportPages(pages)
                    } finally {
                        exportStartPending = false
                    }
                }
            }
        } else {
            // Ordinary PDF mode: unchanged order, unchanged state machine, no
            // scanner decoding involved.
            val snapshot = selectedImages.images.map { it.uri }
            exportViewModel.startExport(snapshot)
        }
    }

    MainScreenContent(
        mode = mode,
        images = selectedImages.images,
        scannerState = scannerState,
        snackbarHostState = snackbarHostState,
        isBusy = isBusy,
        busyLabelRes = busyLabelRes,
        exportEnabled = exportEnabled,
        editsEnabled = editsEnabled,
        onModeChange = { newMode ->
            if (editsEnabled && exportViewModel.state.value.allowsImageEdits()) {
                modeIndex = newMode.ordinal
            }
        },
        onAddImages = {
            // Re-read the state instead of trusting the `isBusy` captured by
            // this composition: an export may have started since.
            if (editsEnabled && exportViewModel.state.value.allowsImageEdits()) {
                pickImages.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }
        },
        onMoveImage = { id, destinationId ->
            if (!exportStartPending && exportViewModel.state.value.allowsImageEdits()) {
                selectedImages.moveToPage(id, destinationId)
            }
        },
        onRemoveImage = removeImage,
        onOpenPage = openPage,
        onEditPage = editPage,
        onGeneratePdf = onGeneratePdf,
        onCancelExport = onCancelExport,
        modifier = modifier
    )

    // Full screen single page editor. It is a Dialog window so the grid below
    // cannot be touched (a plain overlay Surface would not consume pointer input)
    // and the system back gesture gets one well defined meaning: cancel the
    // draft. The editor is shown only while the ViewModel owns a draft and the
    // page still exists in the authoritative image list; deleting the page during
    // an edit therefore closes the editor instead of leaving a dangling session.
    val editorDraft = scannerState.editor
    val editorImage = editorDraft?.let { draft ->
        selectedImages.images.firstOrNull { it.id == draft.pageId }
    }
    if (mode == MainMode.SCANNER && editorDraft != null && editorImage != null) {
        Dialog(
            onDismissRequest = {
                if (!editorDraft.applying) scannerViewModel.closeEditor()
            },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnClickOutside = false,
                dismissOnBackPress = !editorDraft.applying
            )
        ) {
            ScanEditorScreen(
                pageId = editorDraft.pageId,
                pageNumber = selectedImages.images.indexOfFirst {
                    it.id == editorDraft.pageId
                } + 1,
                pageCount = selectedImages.images.size,
                uri = editorImage.uri,
                draft = editorDraft,
                enabled = editsEnabled,
                onCancel = { scannerViewModel.closeEditor() },
                onQuadChange = { points -> scannerViewModel.updateDraftQuad(points) },
                onEnhancementChange = { settings ->
                    scannerViewModel.setDraftEnhancement(settings)
                },
                onRotate = { scannerViewModel.rotateDraft() },
                onReset = { scannerViewModel.resetDraft() },
                onUseFullFrame = { scannerViewModel.useFullFrameDraft() },
                onApply = { scannerViewModel.applyDraft() },
                loadSource = { pageId, uri -> scannerViewModel.loadEditorSource(pageId, uri) },
                renderPreview = { pageId, quad, enhancement, quarterTurns, fullFrameRequested ->
                    scannerViewModel.renderEditorPreview(
                        pageId = pageId,
                        quad = quad,
                        enhancement = enhancement,
                        quarterTurns = quarterTurns,
                        fullFrameRequested = fullFrameRequested
                    )
                }
            )
        }
    }

    val reviewImage = if (reviewPageId != 0L) {
        selectedImages.images.firstOrNull { it.id == reviewPageId }
    } else {
        null
    }
    val reviewPage = reviewImage?.let { scannerState.pages[it.id] as? ScanPageState.Ready }
    if (mode == MainMode.SCANNER && reviewImage != null && reviewPage != null) {
        val pageNumber = selectedImages.images.indexOfFirst { it.id == reviewImage.id } + 1
        ScannerReviewDialog(
            image = reviewImage,
            pageNumber = pageNumber,
            page = reviewPage,
            onDismiss = { reviewPageId = 0L },
            onAccept = {
                if (exportViewModel.state.value.allowsImageEdits()) {
                    scannerViewModel.acceptAutoCrop(reviewImage.id)
                }
            },
            onUseFullImage = {
                if (exportViewModel.state.value.allowsImageEdits()) {
                    scannerViewModel.retryAsFullImage(reviewImage.id)
                }
            },
            onRetry = {
                if (exportViewModel.state.value.allowsImageEdits()) {
                    scannerViewModel.retry(reviewImage.id)
                }
            },
            onRemove = { removeImage(reviewImage.id) },
            onEditCrop = { editPage(reviewImage.id) }
        )
    }

    val failedImage = if (failedPageId != 0L) {
        selectedImages.images.firstOrNull { it.id == failedPageId }
    } else {
        null
    }
    val failedPage = failedImage?.let { scannerState.pages[it.id] as? ScanPageState.Failed }
    if (mode == MainMode.SCANNER && failedImage != null && failedPage != null) {
        val pageNumber = selectedImages.images.indexOfFirst { it.id == failedImage.id } + 1
        ScannerFailureDialog(
            image = failedImage,
            pageNumber = pageNumber,
            page = failedPage,
            onDismiss = { failedPageId = 0L },
            onRetry = {
                if (exportViewModel.state.value.allowsImageEdits()) {
                    scannerViewModel.retry(failedImage.id)
                }
            },
            onUseFullImage = {
                if (exportViewModel.state.value.allowsImageEdits()) {
                    scannerViewModel.retryAsFullImage(failedImage.id)
                }
            },
            onRemove = { removeImage(failedImage.id) }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreenContent(
    mode: MainMode,
    images: List<SelectedImage>,
    scannerState: ScannerUiState,
    snackbarHostState: SnackbarHostState,
    isBusy: Boolean,
    @StringRes busyLabelRes: Int?,
    exportEnabled: Boolean,
    editsEnabled: Boolean,
    onModeChange: (MainMode) -> Unit,
    onAddImages: () -> Unit,
    onRemoveImage: (Long) -> Unit,
    onMoveImage: (Long, Long) -> Unit,
    onOpenPage: (Long) -> Unit,
    onEditPage: (Long) -> Unit,
    onGeneratePdf: () -> Unit,
    modifier: Modifier = Modifier,
    onCancelExport: (() -> Unit)? = null
) {
    val hasImages = images.isNotEmpty()
    val canReorder = images.size > 1 && editsEnabled && scannerState.restore == ScannerRestoreState.Ready
    var ordering by rememberSaveable(hasImages) { mutableStateOf(false) }
    val showOrder = ordering && canReorder
    BackHandler(enabled = showOrder) { ordering = false }
    val exportLabelRes = if (mode == MainMode.SCANNER) {
        R.string.scan_export_pdf
    } else {
        R.string.generate_pdf
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.app_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    if (canReorder) {
                        TextButton(onClick = { ordering = !showOrder }) {
                            Text(stringResource(if (showOrder) R.string.order_done else R.string.order_pages))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(snackbarData = data)
            }
        },
        bottomBar = {
            if (hasImages && !showOrder) BottomActionBar(
                exportEnabled = exportEnabled,
                editsEnabled = editsEnabled,
                exportLabelRes = exportLabelRes,
                onAddImages = onAddImages,
                onGeneratePdf = onGeneratePdf
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (showOrder) {
                PageOrderGrid(images, onMoveImage)
            } else Column(modifier = Modifier.fillMaxSize()) {
                ModeSelector(
                    mode = mode,
                    enabled = editsEnabled,
                    onModeChange = onModeChange
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    if (hasImages) {
                        if (mode == MainMode.PDF) {
                            ImagesGrid(
                                images = images,
                                enabled = editsEnabled,
                                onRemoveImage = onRemoveImage,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            ScannerGrid(
                                images = images,
                                pages = scannerState.pages,
                                enabled = editsEnabled,
                                onRemoveImage = onRemoveImage,
                                onOpenPage = onOpenPage,
                                onEditPage = onEditPage,
                                modifier = Modifier.fillMaxSize(),
                                header = { ScannerStatusPanel(images, scannerState) }
                            )
                        }
                    } else {
                        EmptyState(
                            enabled = editsEnabled,
                            onSelectImages = onAddImages,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            if (isBusy && busyLabelRes != null) {
                BusyOverlay(
                    labelRes = busyLabelRes,
                    onCancelExport = onCancelExport,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModeSelector(
    mode: MainMode,
    enabled: Boolean,
    onModeChange: (MainMode) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = mode == MainMode.PDF,
            onClick = { onModeChange(MainMode.PDF) },
            enabled = enabled,
            label = { Text(text = stringResource(R.string.mode_pdf)) },
            modifier = Modifier.testTag(MainScreenTestTags.MODE_PDF)
        )
        FilterChip(
            selected = mode == MainMode.SCANNER,
            onClick = { onModeChange(MainMode.SCANNER) },
            enabled = enabled,
            label = { Text(text = stringResource(R.string.mode_scanner)) },
            modifier = Modifier.testTag(MainScreenTestTags.MODE_SCANNER)
        )
    }
}

/** Two taps move a page any distance without requiring a long drag or precise gestures. */
@Composable
private fun PageOrderGrid(images: List<SelectedImage>, onMove: (Long, Long) -> Unit) {
    var selected by rememberSaveable { mutableStateOf<Long?>(null) }
    val source = images.indexOfFirst { it.id == selected }
    Column(Modifier.fillMaxSize()) {
        Text(
            text = if (source < 0) {
                stringResource(R.string.order_choose_source)
            } else {
                stringResource(R.string.order_choose_destination, source + 1)
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium
        )
        LazyVerticalGrid(
            columns = GridCells.Adaptive(108.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(images, key = { _, image -> image.id }) { index, image ->
                val active = image.id == selected
                val outline = if (active) {
                    Modifier.border(4.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
                } else Modifier
                ImageTile(
                    image = image,
                    index = index,
                    enabled = true,
                    onRemove = null,
                    modifier = outline.selectable(selected = active) {
                        val id = selected
                        if (source < 0 || id == null) {
                            selected = image.id
                        } else {
                            if (id != image.id) onMove(id, image.id)
                            selected = null
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun ImagesGrid(
    images: List<SelectedImage>,
    enabled: Boolean,
    onRemoveImage: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.selected_count, images.size),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.delete_hint),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(108.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(
                items = images,
                key = { _, image -> image.id }
            ) { index, image ->
                ImageTile(
                    image = image,
                    index = index,
                    enabled = enabled,
                    onRemove = { onRemoveImage(image.id) }
                )
            }
        }
    }
}

@Composable
private fun ImageTile(
    image: SelectedImage,
    index: Int,
    enabled: Boolean,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        val description = stringResource(R.string.image_description, index + 1)
        ImageThumbnail(
            uri = image.uri,
            contentDescription = null,
            modifier = Modifier.fillMaxSize().semantics { contentDescription = description }
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                text = (index + 1).toString(),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium
            )
        }

        if (onRemove != null) DeleteButton(
            contentDescription = stringResource(R.string.delete_image, index + 1),
            enabled = enabled,
            onClick = onRemove,
            modifier = Modifier.align(Alignment.TopEnd)
        )
    }
}

@Composable
private fun DeleteButton(
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.semantics { this.contentDescription = contentDescription }
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .alpha(if (enabled) 1f else 0.38f)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center
        ) {
            CloseGlyph(
                modifier = Modifier.size(12.dp),
                color = Color.White
            )
        }
    }
}

@Composable
private fun BottomActionBar(
    exportEnabled: Boolean,
    editsEnabled: Boolean,
    @StringRes exportLabelRes: Int,
    onAddImages: () -> Unit,
    onGeneratePdf: () -> Unit
) {
    Surface(tonalElevation = 3.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onAddImages,
                enabled = editsEnabled,
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                AddGlyph(modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.add_images),
                    fontWeight = FontWeight.Medium
                )
            }

            Button(
                onClick = onGeneratePdf,
                enabled = exportEnabled,
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    .testTag(MainScreenTestTags.EXPORT_BUTTON),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    text = stringResource(exportLabelRes),
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/**
 * Non-blocking-looking progress card over a dimmed background. The actual
 * controls are disabled by [BottomActionBar] and the grids; this overlay also
 * makes the running state obvious.
 */
@Composable
private fun BusyOverlay(
    @StringRes labelRes: Int,
    onCancelExport: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 3.dp
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (onCancelExport != null) {
                    Spacer(modifier = Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onCancelExport,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.pdf_cancel_save),
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(
    enabled: Boolean,
    onSelectImages: () -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val viewportHeight = maxHeight

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = viewportHeight)
                .padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(contentAlignment = Alignment.Center) {
                Box(
                    modifier = Modifier
                        .size(120.dp)
                        .clip(RoundedCornerShape(32.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    PhotoGlyph(
                        modifier = Modifier.size(52.dp),
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 6.dp, y = 6.dp)
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    AddGlyph(
                        modifier = Modifier.size(18.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }

            Spacer(modifier = Modifier.height(28.dp))
            Text(
                text = stringResource(R.string.empty_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.empty_description, MAX_IMAGES_PER_PICK),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = onSelectImages,
                enabled = enabled,
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp)
            ) {
                AddGlyph(modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.select_images),
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Preview(name = "Empty", showBackground = true, widthDp = 400, heightDp = 800)
@Composable
private fun MainScreenEmptyPreview() {
    ImageToPDFTheme {
        MainScreenContent(
            mode = MainMode.PDF,
            images = emptyList(),
            scannerState = ScannerUiState(restore = ScannerRestoreState.Ready),
            snackbarHostState = remember { SnackbarHostState() },
            isBusy = false,
            busyLabelRes = null,
            exportEnabled = false,
            editsEnabled = true,
            onModeChange = {},
            onAddImages = {},
            onRemoveImage = {},
            onMoveImage = { _, _ -> },
            onOpenPage = {},
            onEditPage = {},
            onGeneratePdf = {}
        )
    }
}

@Preview(name = "With images", showBackground = true, widthDp = 400, heightDp = 800)
@Composable
private fun MainScreenImagesPreview() {
    val previewImages = remember {
        List(6) { index ->
            SelectedImage(
                id = index.toLong() + 1L,
                uri = "content://preview/image/$index".toUri()
            )
        }
    }
    val previewState = remember(previewImages) {
        ScannerUiState(
            restore = ScannerRestoreState.Ready,
            active = true,
            pageOrder = previewImages.map { it.id },
            pages = previewImages.associate { it.id to ScanPageState.Unscanned }
        )
    }
    ImageToPDFTheme {
        MainScreenContent(
            mode = MainMode.PDF,
            images = previewImages,
            scannerState = previewState,
            snackbarHostState = remember { SnackbarHostState() },
            isBusy = false,
            busyLabelRes = null,
            exportEnabled = true,
            editsEnabled = true,
            onModeChange = {},
            onAddImages = {},
            onRemoveImage = {},
            onMoveImage = { _, _ -> },
            onOpenPage = {},
            onEditPage = {},
            onGeneratePdf = {}
        )
    }
}
