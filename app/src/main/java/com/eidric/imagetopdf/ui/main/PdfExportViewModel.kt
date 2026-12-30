package com.eidric.imagetopdf.ui.main

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.eidric.imagetopdf.pdf.PdfDestinationWriter
import com.eidric.imagetopdf.pdf.PdfExportCache
import com.eidric.imagetopdf.pdf.PdfExportException
import com.eidric.imagetopdf.pdf.PdfExporter
import com.eidric.imagetopdf.pdf.PdfFileName
import com.eidric.imagetopdf.pdf.PdfPageSource
import com.eidric.imagetopdf.pdf.PdfSaveFailure
import com.eidric.imagetopdf.pdf.PdfSaveResult
import com.eidric.imagetopdf.pdf.indicatesStorageFull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.LocalDateTime

/** The single busy/idle state of the PDF export screen. */
internal sealed interface PdfExportUiState {

    data object Idle : PdfExportUiState

    /** Images are being decoded and the PDF is being written to app cache. */
    data object Generating : PdfExportUiState

    /**
     * The PDF is complete in the app cache and the system document picker must
     * be opened. [token] identifies this export, so a configuration change
     * cannot open the picker twice.
     */
    data class AwaitingDestination(
        val token: Long,
        val suggestedFileName: String
    ) : PdfExportUiState

    /** The staging PDF is being streamed into the user-selected document. */
    data object Saving : PdfExportUiState
}

/**
 * Whether the selected image list may still be changed.
 *
 * Only an idle screen accepts edits: a running export works from a snapshot,
 * and removing or adding entries would release media grants the exporter is
 * still reading or make the visible list disagree with the generated PDF.
 * The state must be re-read at the moment of the change, not captured by an
 * earlier composition.
 */
internal fun PdfExportUiState.allowsImageEdits(): Boolean =
    this is PdfExportUiState.Idle

/** One-shot UI events (snackbars), buffered until a collector is attached. */
internal sealed interface PdfExportMessage {
    data object Saved : PdfExportMessage
    data class Failed(val failure: ExportFailure) : PdfExportMessage
}

/**
 * Owns the whole export/save flow so it survives recomposition and
 * configuration changes.
 *
 * Lifetime rules:
 * - exactly one export may be active; [startExport] ignores clicks while busy;
 * - the staging PDF is written to `cacheDir/exports` and is deleted on cancel,
 *   save completion or save failure; [cancelDestinationWait] deletes it as well
 *   when the system picker never returns a result;
 * - `onCleared` deletes a still-pending staging PDF; if the process is killed
 *   instead, [PdfExportCache.cleanupStaleExportsOnce] removes it on the next
 *   start (once per process);
 * - the pending staging file is kept while the system picker is open, which is
 *   why the picker result is routed through this ViewModel rather than a
 *   composition-local coroutine.
 *
 * The ViewModel intentionally does not use SavedStateHandle: after process
 * death the flow restarts at [PdfExportUiState.Idle] instead of restoring a
 * half-finished export. Together with [cancelDestinationWait], which leaves a
 * picker wait that never receives a result, the UI can never be permanently
 * locked in a busy state.
 */
internal class PdfExportViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val cacheDir: File = application.cacheDir

    private val _state = MutableStateFlow<PdfExportUiState>(PdfExportUiState.Idle)
    val state: StateFlow<PdfExportUiState> = _state.asStateFlow()

    private val messageChannel = Channel<PdfExportMessage>(capacity = Channel.BUFFERED)
    val messages: Flow<PdfExportMessage> = messageChannel.receiveAsFlow()

    private data class PendingExport(val token: Long, val tempFile: File)

    private var generationJob: Job? = null
    private var pending: PendingExport? = null
    private var savingTempFile: File? = null
    private var nextToken = 0L
    private var destinationPrompted = false

    /**
     * Whether this ViewModel has already driven an export. A destination result
     * that arrives with no pending export is either a duplicate callback (ignore)
     * or the system picker returning after process death (the staging file is
     * gone, so the newly created empty document is removed and the user is told
     * to try again).
     */
    private var exportAttempted = false

    /**
     * Removes leftovers from earlier processes before the first export creates
     * a new staging file. `join()` in [startExport] prevents this cleanup from
     * racing with a newly created file.
     *
     * The cleanup itself is a process-wide one-shot: only the first ViewModel
     * of the process deletes anything, so a second ViewModel can never remove
     * the staging file another one is still using. A failed attempt releases
     * the guard so a later ViewModel can retry.
     */
    private val cleanupJob = viewModelScope.launch(Dispatchers.IO) {
        try {
            PdfExportCache.cleanupStaleExportsOnce(cacheDir)
        } catch (e: Exception) {
            Log.w(TAG, "Stale PDF staging cleanup failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Starts exactly one export for [imageUris], in the given order.
     *
     * This is the existing PDF-mode entry point. It maps every URI to a
     * [PdfPageSource.FromUri] and delegates to [startExportPages], so both
     * modes use exactly the same state machine and the same exporter.
     */
    fun startExport(imageUris: List<Uri>) {
        startExportPages(imageUris.map { PdfPageSource.FromUri(it) })
    }

    /**
     * Starts exactly one export for [pages], in the given order.
     *
     * The list is copied immediately; later additions or removals in the UI
     * cannot change the page count or order of the running export. Duplicate
     * pages are preserved as separate pages. A [PdfPageSource.Prepared] page
     * is rendered lazily by the exporter and its bitmap is recycled by the
     * exporter after the page has been written.
     */
    fun startExportPages(pages: List<PdfPageSource>) {
        if (_state.value !is PdfExportUiState.Idle) return

        val snapshot = pages.toList()
        if (snapshot.isEmpty()) {
            messageChannel.trySend(PdfExportMessage.Failed(ExportFailure.EmptyImageList))
            return
        }

        exportAttempted = true
        _state.value = PdfExportUiState.Generating

        generationJob = viewModelScope.launch {
            var stagingFile: File? = null
            try {
                cleanupJob.join()
                val file = withContext(Dispatchers.IO) {
                    PdfExportCache.newExportFile(cacheDir).also { stagingFile = it }
                }

                val result = PdfExporter.exportPages(appContext, snapshot, file)

                val token = ++nextToken
                pending = PendingExport(token, result.outputFile)
                destinationPrompted = false
                _state.value = PdfExportUiState.AwaitingDestination(
                    token = token,
                    suggestedFileName = PdfFileName.defaultName(LocalDateTime.now())
                )
            } catch (e: CancellationException) {
                deleteQuietly(stagingFile)
                _state.value = PdfExportUiState.Idle
                throw e
            } catch (e: PdfExportException) {
                deleteQuietly(stagingFile)
                _state.value = PdfExportUiState.Idle
                logExportFailure(e)
                messageChannel.trySend(PdfExportMessage.Failed(e.toExportFailure()))
            } catch (e: IOException) {
                deleteQuietly(stagingFile)
                _state.value = PdfExportUiState.Idle
                Log.w(TAG, "PDF staging file could not be created: ${e.javaClass.simpleName}")
                val failure = if (e.indicatesStorageFull()) {
                    ExportFailure.StorageFull
                } else {
                    ExportFailure.OutputFileFailure
                }
                messageChannel.trySend(PdfExportMessage.Failed(failure))
            } catch (e: SecurityException) {
                deleteQuietly(stagingFile)
                _state.value = PdfExportUiState.Idle
                Log.w(TAG, "PDF staging file could not be created: ${e.javaClass.simpleName}")
                messageChannel.trySend(
                    PdfExportMessage.Failed(ExportFailure.OutputFileFailure)
                )
            } catch (e: OutOfMemoryError) {
                deleteQuietly(stagingFile)
                _state.value = PdfExportUiState.Idle
                Log.w(TAG, "Out of memory while exporting the PDF")
                messageChannel.trySend(PdfExportMessage.Failed(ExportFailure.OutOfMemory))
            } catch (e: Exception) {
                deleteQuietly(stagingFile)
                _state.value = PdfExportUiState.Idle
                Log.w(TAG, "Unexpected PDF export failure: ${e.javaClass.simpleName}")
                messageChannel.trySend(PdfExportMessage.Failed(ExportFailure.Unexpected))
            }
        }
    }

    /**
     * Called by the screen before opening the system document picker.
     *
     * @return true only for the first request of [token]; a recomposition or a
     * configuration change therefore cannot open a second picker.
     */
    fun onDestinationPromptRequested(token: Long): Boolean {
        val awaiting = _state.value as? PdfExportUiState.AwaitingDestination ?: return false
        if (awaiting.token != token) return false
        if (destinationPrompted) return false
        destinationPrompted = true
        return true
    }

    /** Stay busy until the exporter has closed PDFBox and removed its staging file. */
    fun cancelGeneration() {
        if (_state.value == PdfExportUiState.Generating) generationJob?.cancel()
    }

    /**
     * Abandons a pending destination prompt and returns to [PdfExportUiState.Idle].
     *
     * This is the recovery entry for a system picker that disappeared without
     * delivering a result. The app-private staging PDF is deleted, the
     * "prompt already shown" flag is reset, and no picker is opened again: the
     * user simply sees the idle screen and can start a new export.
     *
     * A result that still arrives for the abandoned prompt is ignored by
     * [onDestinationResult], because it is routed with the token of the export
     * that launched the picker and no longer matches the current state.
     */
    fun cancelDestinationWait() {
        val awaiting = _state.value as? PdfExportUiState.AwaitingDestination ?: return
        val temp = pending?.takeIf { it.token == awaiting.token }?.tempFile
        pending = null
        destinationPrompted = false
        deleteQuietly(temp)
        _state.value = PdfExportUiState.Idle
    }

    /** Called when the system picker could not be launched at all. */
    fun onDestinationLaunchFailed() {
        if (_state.value !is PdfExportUiState.AwaitingDestination) return
        val temp = pending?.tempFile
        pending = null
        destinationPrompted = false
        deleteQuietly(temp)
        _state.value = PdfExportUiState.Idle
        messageChannel.trySend(
            PdfExportMessage.Failed(ExportFailure.DestinationUnavailable)
        )
    }

    /**
     * Receives the result of `ActivityResultContracts.CreateDocument`.
     *
     * A null URI means the user cancelled: the staging PDF is deleted and the
     * UI becomes idle without an error message. A non-null URI is copied on
     * [Dispatchers.IO]; success is reported only after the output stream has
     * been closed successfully.
     *
     * @param requestToken the [PdfExportUiState.AwaitingDestination.token] that
     *   was current when the screen launched the picker, or null when the
     *   caller only knows the legacy one-argument result. When it is present,
     *   the result is applied only if that exact export is still waiting. This
     *   is what makes a late result harmless after [cancelDestinationWait]:
     *   a picker that returns for an abandoned or already finished export can
     *   never save, delete or end whatever export is running now.
     *
     * A cancellation result is delivered by the platform before the activity
     * becomes interactive again, so a result that belongs to an abandoned
     * prompt is always routed with its old token before a new picker can be
     * launched. A prompt that never delivers a result cannot interfere later
     * either, because there is no callback left to run.
     */
    fun onDestinationResult(uri: Uri?, requestToken: Long? = null) {
        val awaiting = _state.value as? PdfExportUiState.AwaitingDestination
        val current = pending

        if (requestToken != null && awaiting?.token != requestToken) {
            // The picker belongs to an export that was cancelled, replaced or
            // already finished. Never touch the current export or its files.
            if (exportAttempted) {
                Log.w(TAG, "Ignoring a destination result for an obsolete export.")
            } else {
                // No export of this instance ever ran, so the picker returns
                // after process death: the staging PDF is gone and the empty
                // document it created should not be left behind.
                handleUnrequestedDestinationResult(uri)
            }
            return
        }

        if (awaiting == null || current == null) {
            if (awaiting != null) {
                // Recover from an inconsistent state instead of staying busy.
                _state.value = PdfExportUiState.Idle
            }
            handleUnrequestedDestinationResult(uri)
            return
        }

        // Consume the pending export before suspending so a stray duplicate
        // callback cannot start a second copy.
        pending = null
        destinationPrompted = false

        if (uri == null) {
            deleteQuietly(current.tempFile)
            _state.value = PdfExportUiState.Idle
            return
        }

        if (!current.tempFile.isFile) {
            _state.value = PdfExportUiState.Idle
            deleteDestinationQuietly(uri)
            messageChannel.trySend(
                PdfExportMessage.Failed(ExportFailure.TempFileMissing)
            )
            return
        }

        savingTempFile = current.tempFile
        _state.value = PdfExportUiState.Saving

        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    PdfDestinationWriter.write(appContext, current.tempFile, uri)
                }
            } catch (e: CancellationException) {
                savingTempFile = null
                deleteQuietly(current.tempFile)
                throw e
            } catch (e: OutOfMemoryError) {
                PdfSaveResult.Failure(
                    failure = PdfSaveFailure.OUT_OF_MEMORY,
                    bytesWritten = 0,
                    outputOpened = false,
                    cause = e
                )
            } catch (e: Exception) {
                PdfSaveResult.Failure(
                    failure = PdfSaveFailure.COPY_FAILED,
                    bytesWritten = 0,
                    outputOpened = false,
                    cause = e
                )
            }

            savingTempFile = null
            deleteQuietly(current.tempFile)
            when (result) {
                PdfSaveResult.Success -> {
                    messageChannel.trySend(PdfExportMessage.Saved)
                }

                is PdfSaveResult.Failure -> {
                    Log.w(
                        TAG,
                        "Saving the PDF failed: ${result.failure} " +
                            "bytes=${result.bytesWritten}"
                    )
                    var failure = result.failure.toExportFailure()

                    if (result.outputOpened) {
                        val deleted = withContext(Dispatchers.IO) {
                            PdfDestinationWriter.deleteDocument(appContext, uri)
                        }
                        if (!deleted) {
                            failure = ExportFailure.CopyFailedWithPartialFile(
                                storageFull = result.failure == PdfSaveFailure.STORAGE_FULL
                            )
                        }
                    }
                    messageChannel.trySend(PdfExportMessage.Failed(failure))
                }
            }
            _state.value = PdfExportUiState.Idle
        }
    }

    /**
     * Handles a picker result that does not belong to a pending export in this
     * ViewModel instance. After process death the staging PDF has already been
     * removed by the startup cleanup, so the only safe action is to remove the
     * newly created empty document and ask the user to export again.
     */
    private fun handleUnrequestedDestinationResult(uri: Uri?) {
        if (uri == null) return
        if (exportAttempted) {
            // Duplicate or stale callback for a flow this instance already
            // finished. Never delete a document in this case.
            Log.w(TAG, "Ignoring an unrequested document result.")
            return
        }

        exportAttempted = true
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                PdfDestinationWriter.deleteDocument(appContext, uri)
            }
            messageChannel.trySend(
                PdfExportMessage.Failed(ExportFailure.TempFileMissing)
            )
        }
    }

    private fun deleteDestinationQuietly(uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                PdfDestinationWriter.deleteDocument(appContext, uri)
            }
        }
    }

    private fun logExportFailure(e: PdfExportException) {
        val detail = when (e) {
            is PdfExportException.PageFailed ->
                "page=${e.pageNumber} reason=${e.reason}"
            else -> e.javaClass.simpleName
        }
        // Do not log the exception message: PageFailed includes the media URI.
        Log.w(TAG, "PDF export failed: $detail")
    }

    private fun deleteQuietly(file: File?) {
        if (file == null) return
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete a PDF staging file.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to delete a PDF staging file: ${e.javaClass.simpleName}")
        }
    }

    override fun onCleared() {
        // Best effort for an activity that goes away while the picker is open
        // or while the copy is finishing. A killed process is handled by the
        // startup cleanup instead.
        deleteQuietly(pending?.tempFile)
        deleteQuietly(savingTempFile)
        pending = null
        savingTempFile = null
        super.onCleared()
    }

    private companion object {
        const val TAG = "PdfExportViewModel"
    }
}
