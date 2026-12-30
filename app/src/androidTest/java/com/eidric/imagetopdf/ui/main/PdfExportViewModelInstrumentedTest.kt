package com.eidric.imagetopdf.ui.main

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eidric.imagetopdf.pdf.PdfExportCache
import com.eidric.imagetopdf.pdf.PdfExportException
import com.eidric.imagetopdf.pdf.PdfPageSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * Device tests for the export/save state machine, without opening the system
 * document picker. They require an emulator or a physical device.
 *
 * Everything that touches the ViewModel is marshalled to the Android main
 * thread, because its state and its public API are main-thread confined. The
 * test only collects the [PdfExportUiState] StateFlow from its own thread,
 * which is explicitly thread safe.
 */
@RunWith(AndroidJUnit4::class)
class PdfExportViewModelInstrumentedTest {

    private lateinit var application: Application
    private lateinit var viewModel: PdfExportViewModel
    private lateinit var workDir: File

    private val exportsDir: File
        get() = File(application.cacheDir, PdfExportCache.EXPORTS_DIRECTORY_NAME)

    @Before
    fun setUp() {
        application = InstrumentationRegistry.getInstrumentation()
            .targetContext
            .applicationContext as Application
        workDir = File(application.cacheDir, "vm-tests-${System.nanoTime()}").apply {
            assertTrue(mkdirs())
        }
        exportsDir.deleteRecursively()
        viewModel = PdfExportViewModel(application)
    }

    @After
    fun tearDown() {
        onMainThread { viewModel.onDestinationResult(null) }
        onMainThread { viewModel.viewModelScope.cancel() }
        workDir.deleteRecursively()
        exportsDir.deleteRecursively()
    }

    @Test
    fun legacyThumbnailBoundsProbeStillProducesScaledPixels() {
        val source = solidPng("legacy.png", 120, 60)
        val bitmap = decodeLegacyThumbnail(application, Uri.fromFile(source), 48)
        try {
            assertEquals(48, bitmap.width)
            assertEquals(24, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun emptyListIsRejectedWithoutStartingWork() = runBlocking {
        onMainThread { viewModel.startExport(emptyList()) }

        val message = withTimeout(5_000) { viewModel.messages.first() }

        assertEquals(
            PdfExportMessage.Failed(ExportFailure.EmptyImageList),
            message
        )
        assertEquals(PdfExportUiState.Idle, currentState())
    }

    @Test
    fun emptyPreparedPageListIsRejectedWithoutStartingWork() = runBlocking {
        onMainThread { viewModel.startExportPages(emptyList()) }

        val message = withTimeout(5_000) { viewModel.messages.first() }

        assertEquals(
            PdfExportMessage.Failed(ExportFailure.EmptyImageList),
            message
        )
        assertEquals(PdfExportUiState.Idle, currentState())
    }

    @Test
    fun cancelDuringRenderingClosesTheExportBeforeUnlockingEdits() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val page = PdfPageSource.Prepared(Uri.parse("content://test/pending")) {
            entered.complete(Unit)
            awaitCancellation()
        }
        onMainThread { viewModel.startExportPages(listOf(page)) }
        withTimeout(5_000) { entered.await() }
        onMainThread { viewModel.cancelGeneration() }
        withTimeout(5_000) { viewModel.state.first { it == PdfExportUiState.Idle } }
        assertEquals(0, stagingPdfCount())
        assertTrue(exportsDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun startExportPagesUsesTheSharedStateMachineAndRecyclesPreparedBitmap() = runBlocking {
        val bitmap = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(Color.CYAN)
        bitmap.setHasAlpha(false)

        onMainThread {
            viewModel.startExportPages(
                listOf(
                    PdfPageSource.Prepared(Uri.parse("content://test/prepared-vm")) { bitmap }
                )
            )
        }
        val awaiting = awaitAwaitingDestination()

        assertEquals("A staging PDF must exist while the picker is open", 1, stagingPdfCount())
        assertTrue("The exporter must recycle the prepared bitmap", bitmap.isRecycled)

        onMainThread { viewModel.onDestinationResult(null, awaiting.token) }

        assertEquals(PdfExportUiState.Idle, currentState())
        assertEquals("Cancelling the picker must delete the staging PDF", 0, stagingPdfCount())
    }

    @Test
    fun exportReachesTheDestinationAndIsFullyCleanedUpOnCancel() = runBlocking {
        val image = solidPng("one.png", 120, 90)

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(image))) }
        val awaiting = awaitAwaitingDestination()

        assertTrue(awaiting.suggestedFileName.startsWith("ImageToPDF_"))
        assertTrue(awaiting.suggestedFileName.endsWith(".pdf"))
        assertEquals("A staging PDF must exist while the picker is open", 1, stagingPdfCount())

        // The normal SAF cancel path still deletes the staging PDF.
        onMainThread { viewModel.onDestinationResult(null, awaiting.token) }

        assertEquals(PdfExportUiState.Idle, currentState())
        assertEquals("Cancelling the picker must delete the staging PDF", 0, stagingPdfCount())
    }

    @Test
    fun duplicateClicksDoNotStartASecondExport() = runBlocking {
        val image = solidPng("two.png", 80, 80)

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(image))) }
        onMainThread { viewModel.startExport(listOf(Uri.fromFile(image))) }

        awaitAwaitingDestination()

        // Exactly one staging PDF exists; a rejected second click cannot have
        // started a second export.
        assertEquals(1, stagingPdfCount())

        onMainThread { viewModel.onDestinationResult(null) }
    }

    @Test
    fun unreadableImageRestoresIdleStateAndReportsThePage() = runBlocking {
        val missing = File(workDir, "missing.png")

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(missing))) }
        val message = withTimeout(30_000) { viewModel.messages.first() }

        assertTrue(message is PdfExportMessage.Failed)
        assertEquals(
            ExportFailure.PageFailed(
                pageNumber = 1,
                reason = PdfExportException.PageFailureReason.UNREADABLE
            ),
            (message as PdfExportMessage.Failed).failure
        )
        assertEquals(PdfExportUiState.Idle, currentState())
        assertEquals("A failed export must not leave a staging PDF", 0, stagingPdfCount())
    }

    @Test
    fun cancellingTheDestinationWaitDeletesTheStagingFileAndReturnsToIdle() = runBlocking {
        val image = solidPng("cancel-wait.png", 100, 100)

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(image))) }
        awaitAwaitingDestination()
        assertEquals(1, stagingPdfCount())

        onMainThread { viewModel.cancelDestinationWait() }

        assertEquals("Cancelling the wait must end the busy state", PdfExportUiState.Idle, currentState())
        assertEquals("The private staging PDF must be deleted", 0, stagingPdfCount())
    }

    @Test
    fun aLateResultAfterCancellingTheWaitIsIgnored() = runBlocking {
        val image = solidPng("late-result.png", 100, 100)

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(image))) }
        val awaiting = awaitAwaitingDestination()
        onMainThread { viewModel.cancelDestinationWait() }

        // A picker that disappeared can still deliver a result. It must not
        // resurrect the cancelled export or delete anything.
        onMainThread { viewModel.onDestinationResult(null, awaiting.token) }
        assertEquals(PdfExportUiState.Idle, currentState())

        onMainThread {
            viewModel.onDestinationResult(
                Uri.parse("content://com.eidric.imagetopdf.stale/after-cancel"),
                awaiting.token
            )
        }
        assertEquals(PdfExportUiState.Idle, currentState())
    }

    @Test
    fun aStaleResultCannotFinishANewExport() = runBlocking {
        val first = solidPng("stale-first.png", 100, 100)
        val second = solidPng("stale-second.png", 120, 120)

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(first))) }
        val firstAwaiting = awaitAwaitingDestination()
        onMainThread { viewModel.cancelDestinationWait() }

        onMainThread { viewModel.startExport(listOf(Uri.fromFile(second))) }
        val secondAwaiting = awaitAwaitingDestination()
        assertNotEquals(
            "Every export must receive its own destination token",
            firstAwaiting.token,
            secondAwaiting.token
        )

        // The new export is waiting with its own staging PDF in place.
        val secondStaging = stagingPdfs().single()

        // The old picker now returns a URI for the already cancelled export.
        // Using it would either save the new PDF to the old target or fail and
        // end the new export.
        onMainThread {
            viewModel.onDestinationResult(
                Uri.parse("content://com.eidric.imagetopdf.stale/old-picker"),
                firstAwaiting.token
            )
        }

        assertEquals(
            "The new export must still be waiting for its own picker",
            secondAwaiting,
            currentState()
        )
        assertTrue("The new staging PDF must survive", secondStaging.isFile)

        onMainThread { viewModel.onDestinationResult(null, secondAwaiting.token) }
        assertEquals(PdfExportUiState.Idle, currentState())
    }

    private fun currentState(): PdfExportUiState = onMainThread { viewModel.state.value }

    private suspend fun awaitAwaitingDestination(): PdfExportUiState.AwaitingDestination =
        withTimeout(30_000) {
            viewModel.state.first { it is PdfExportUiState.AwaitingDestination }
        } as PdfExportUiState.AwaitingDestination

    private fun stagingPdfs(): List<File> =
        exportsDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".pdf") }

    private fun stagingPdfCount(): Int = stagingPdfs().size

    /**
     * Runs [block] on the Android main thread and returns its result.
     * `runOnMainSync` blocks until the block has finished, so the value is
     * visible to the test thread afterwards.
     */
    private fun <T> onMainThread(block: () -> T): T {
        val result = AtomicReference<T>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result.set(block())
        }
        return result.get()
    }

    private fun solidPng(name: String, width: Int, height: Int): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawColor(Color.GREEN)
            val file = File(workDir, name)
            FileOutputStream(file).use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
            return file
        } finally {
            bitmap.recycle()
        }
    }
}
