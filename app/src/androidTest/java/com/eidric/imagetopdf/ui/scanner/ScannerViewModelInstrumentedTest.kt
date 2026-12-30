package com.eidric.imagetopdf.ui.scanner

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.pdf.PdfPageSource
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.scanner.processing.ScanPipelineException
import com.eidric.imagetopdf.scanner.processing.ScanPipelineFailure
import com.eidric.imagetopdf.scanner.processing.ScanPipelineStage
import com.eidric.imagetopdf.ui.main.SelectedImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests for [ScannerViewModel].
 *
 * The fake processor makes the session deterministic: scans are sequential,
 * bitmaps are tiny and every failure is injectable. These tests cover the page
 * queue, generation invalidation, MEDIUM review, export gating, the immutable
 * export snapshot, restore handshakes, persistence failures and trimMemory.
 */
@RunWith(AndroidJUnit4::class)
class ScannerViewModelInstrumentedTest {

    private fun image(id: Long, uri: String = "content://scanner/test/$id"): SelectedImage =
        SelectedImage(id, Uri.parse(uri))

    private fun ScannerUiState.ready(id: Long): ScanPageState.Ready {
        val page = pages[id]
        assertTrue("Page $id should be Ready but was $page", page is ScanPageState.Ready)
        return page as ScanPageState.Ready
    }

    private fun ScannerUiState.failure(id: Long): ScanPageState.Failed {
        val page = pages[id]
        assertTrue("Page $id should be Failed but was $page", page is ScanPageState.Failed)
        return page as ScanPageState.Failed
    }

    /** A hand drawn crop used by the editor tests. */
    private val editedQuad: ScanQuad = ScanQuad.of(
        ScanPoint(0.2f, 0.2f),
        ScanPoint(0.8f, 0.2f),
        ScanPoint(0.8f, 0.8f),
        ScanPoint(0.2f, 0.8f)
    )

    // ------------------------------------------------------------------
    // Queue and page synchronization
    // ------------------------------------------------------------------

    @Test
    fun aSinglePageIsScannedToReady() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val uri = Uri.parse("content://scanner/test/1")
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(SelectedImage(1L, uri)))
        }

        val state = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val ready = state.ready(1L)

        assertEquals(1L, ready.spec.imageId)
        assertEquals(uri, ready.spec.uri)
        assertNotNull(ready.thumbnail)
        assertEquals(ReviewState.NOT_REQUIRED, ready.review)
        assertEquals(ExportBlock.None, state.exportBlock)
        assertEquals(listOf(1L), processor.scanCalls)
    }

    @Test
    fun multiplePagesAreScannedInListOrder() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(3L), image(1L), image(2L)))
        }

        val state = viewModel.awaitState {
            it.pages.size == 3 && it.pages.values.all { page -> page is ScanPageState.Ready }
        }

        assertEquals(listOf(3L, 1L, 2L), state.pageOrder)
        assertEquals(listOf(3L, 1L, 2L), processor.scanCalls)
    }

    @Test
    fun addingAPageDoesNotRescanReadyPages() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val first = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val firstThumbnail = first.ready(1L).thumbnail

        onMain { viewModel.bindImages(listOf(image(1L), image(2L))) }
        viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready &&
                it.pages[2L] is ScanPageState.Ready
        }

        assertSame(firstThumbnail, viewModel.state.value.ready(1L).thumbnail)
        assertEquals(listOf(1L, 2L), processor.scanCalls)
    }

    @Test
    fun removingAPageRemovesOnlyItsState() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L), image(2L)))
        }
        viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }

        onMain { viewModel.bindImages(listOf(image(2L))) }
        val state = viewModel.awaitState { it.pages[1L] == null }

        assertEquals(listOf(2L), state.pageOrder)
        assertEquals(setOf(2L), state.pages.keys)
        assertTrue(state.pages[2L] is ScanPageState.Ready)
    }

    @Test
    fun reorderingPreservesReadyStateAndDoesNotRescan() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L), image(2L)))
        }
        val before = viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }
        val firstThumbnail = before.ready(1L).thumbnail
        val scanCount = processor.scanCalls.size

        onMain { viewModel.bindImages(listOf(image(2L), image(1L))) }
        val reordered = viewModel.awaitState { it.pageOrder == listOf(2L, 1L) }

        assertSame(firstThumbnail, reordered.ready(1L).thumbnail)
        assertEquals(scanCount, processor.scanCalls.size)
    }

    @Test
    fun repeatedIdenticalBindingsAreIdempotent() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val entries = listOf(image(1L), image(2L))
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(entries)
        }
        viewModel.awaitState {
            it.pages.values.all { page -> page is ScanPageState.Ready } && it.pages.size == 2
        }

        onMain {
            viewModel.bindImages(entries)
            viewModel.bindImages(entries)
        }
        Thread.sleep(100)

        assertEquals(listOf(1L, 2L), processor.scanCalls)
        assertEquals(2, viewModel.state.value.pages.size)
    }

    @Test
    fun duplicateUrisRemainIndependentPages() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val shared = Uri.parse("content://scanner/test/shared")
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(
                listOf(
                    SelectedImage(1L, shared),
                    SelectedImage(2L, shared)
                )
            )
        }

        val state = viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }
        assertEquals(shared, state.ready(1L).spec.uri)
        assertEquals(shared, state.ready(2L).spec.uri)
        assertNotSame(state.ready(1L).spec, state.ready(2L).spec)
        assertEquals(listOf(1L, 2L), processor.scanCalls)
    }

    @Test
    fun aFailedPageIsNotAutomaticallyRetriedByBindingAgain() {
        val processor = FakeScanPageProcessor()
        processor.scanFailure = ScanPipelineException(
            ScanPipelineStage.DECODE,
            ScanPipelineFailure.UNREADABLE,
            "deliberate unreadable source"
        )
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Failed }

        onMain {
            viewModel.bindImages(listOf(image(1L)))
            viewModel.bindImages(listOf(image(1L)))
        }
        Thread.sleep(100)

        assertEquals(1, processor.scanCalls.size)
        assertEquals(ScanFailureCode.SOURCE_UNREADABLE, viewModel.state.value.failure(1L).code)
    }

    // ------------------------------------------------------------------
    // Cancellation, late results and retry
    // ------------------------------------------------------------------

    @Test
    fun deletingAProcessingPageCancelsItAndDropsItsResult() {
        val processor = FakeScanPageProcessor()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        processor.nonCancellableScanGate = gate
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] == ScanPageState.Processing }

        onMain { viewModel.bindImages(emptyList()) }
        assertTrue(viewModel.state.value.pages.isEmpty())

        gate.complete(Unit)
        awaitTrue("The abandoned scan bitmap must be recycled") {
            processor.lastScanThumbnail?.isRecycled == true
        }
        assertTrue("A late result must not recreate the deleted page", viewModel.state.value.pages.isEmpty())
    }

    @Test
    fun aLateResultForADeletedPageIsDiscarded() {
        val processor = FakeScanPageProcessor()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        processor.nonCancellableScanGate = gate
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(7L)))
        }
        viewModel.awaitState { it.pages[7L] == ScanPageState.Processing }

        // Remove the page, then let the task finish as if it had ignored
        // cancellation. The ViewModel must see the generation/page mismatch.
        onMain { viewModel.bindImages(emptyList()) }
        gate.complete(Unit)

        awaitTrue("The stale preview must never be published") {
            processor.lastScanThumbnail?.isRecycled == true
        }
        assertEquals(null, viewModel.state.value.pages[7L])
    }

    @Test
    fun deactivatingTheScannerQueuesTheInterruptedPageWithoutFailingIt() {
        val processor = FakeScanPageProcessor()
        processor.scanDelayMillis = 5_000L
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] == ScanPageState.Processing }

        onMain { viewModel.setActive(false) }
        val queued = viewModel.awaitState { it.pages[1L] == ScanPageState.Queued }
        assertFalse(queued.pages[1L] is ScanPageState.Failed)

        processor.scanDelayMillis = 0L
        onMain { viewModel.setActive(true) }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
    }

    @Test
    fun retryReDetectsThePageAndDoesNotRecycleTheOldPreview() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val first = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val oldThumbnail = first.ready(1L).thumbnail

        onMain { viewModel.retry(1L) }
        val rescanned = viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && processor.scanCalls.size >= 2
        }
        val newThumbnail = rescanned.ready(1L).thumbnail

        assertFalse("A published preview must never be recycled", oldThumbnail!!.isRecycled)
        assertNotSame(oldThumbnail, newThumbnail)
        assertEquals(2, processor.scanCalls.size)
    }

    @Test
    fun retryAsFullImageUsesAFullFrameSpecAndRemindsTheToneStatistics() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.retryAsFullImage(1L) }
        val state = viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready &&
                (it.pages[1L] as ScanPageState.Ready).spec.quadOrigin == QuadOrigin.FULL_FRAME
        }
        val spec = state.ready(1L).spec

        assertTrue(ScanPageSpec.isFullFrame(spec.quad))
        assertEquals(QuadOrigin.FULL_FRAME, spec.quadOrigin)
        assertTrue(spec.reviewConfirmed)
        assertEquals(ReviewState.NOT_REQUIRED, state.ready(1L).review)
        assertTrue("The existing spec geometry must be re-measured", processor.recomputedSpecs.isNotEmpty())
    }

    @Test
    fun retryAsFullImageDoesNotDetectAgainWhenThePageHasNoSpec() {
        val processor = FakeScanPageProcessor()
        processor.scanFailure = ScanPipelineException(
            ScanPipelineStage.DETECT,
            ScanPipelineFailure.DETECTION_FAILED,
            "deliberate detection failure"
        )
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Failed }

        processor.scanFailure = null
        onMain { viewModel.retryAsFullImage(1L) }
        val state = viewModel.awaitState {
            (it.pages[1L] as? ScanPageState.Ready)?.spec?.quadOrigin == QuadOrigin.FULL_FRAME
        }

        assertEquals("Use-full-image must not run detection", 1, processor.scanCalls.size)
        assertEquals(1, processor.recomputedSpecs.size)
        assertTrue(ScanPageSpec.isFullFrame(state.ready(1L).spec.quad))
        assertTrue(state.ready(1L).spec.reviewConfirmed)
    }

    @Test
    fun fullImageRetryPassesFullFrameQuadAndPublishesMeasuredStatistics() {
        val processor = FakeScanPageProcessor()
        val measured = ToneStatistics(
            pixelCount = 4_096,
            meanLuma = 123.5f,
            stdDevLuma = 45.25f,
            paperLevel = 230,
            inkLevel = 20
        )
        processor.recomputeStatistics = measured
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        // Inactive bind: the page stays Unscanned and no detection runs. The
        // full-image action is the only work performed.
        onMain { viewModel.bindImages(listOf(image(1L))) }
        onMain { viewModel.retryAsFullImage(1L) }

        val state = viewModel.awaitState {
            (it.pages[1L] as? ScanPageState.Ready)?.spec?.quadOrigin == QuadOrigin.FULL_FRAME
        }
        val ready = state.ready(1L)

        assertEquals(
            "The full-image action must ask the processor for the complete image",
            ScanPageSpec.FULL_FRAME_QUAD.corners,
            processor.recomputedQuads.single().corners
        )
        assertEquals(measured, ready.spec.autoTone)
        assertEquals(QuadOrigin.FULL_FRAME, ready.spec.quadOrigin)
        assertTrue(ScanPageSpec.isFullFrame(ready.spec.quad))
        assertTrue(ready.spec.reviewConfirmed)
        assertEquals(ReviewState.NOT_REQUIRED, ready.review)
        assertNotEquals(
            "The seed sentinel must not reach the Ready state",
            ToneStatistics(1, 0f, 0f, 255, 0),
            ready.spec.autoTone
        )
        assertFalse(
            "The private seed quad must not be full-frame",
            ScanPageSpec.isFullFrame(processor.recomputedSpecs.single().quad)
        )
        assertTrue("Use-full-image must not detect", processor.scanCalls.isEmpty())
    }

    @Test
    fun outOfMemoryIsMappedToTheFailureCodeAndRetryCanRecover() {
        val processor = FakeScanPageProcessor()
        processor.scanFailure = OutOfMemoryError("deliberate")
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val failed = viewModel.awaitState { it.pages[1L] is ScanPageState.Failed }
        assertEquals(ScanFailureCode.OUT_OF_MEMORY, failed.failure(1L).code)

        processor.scanFailure = null
        onMain { viewModel.retry(1L) }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
    }

    // ------------------------------------------------------------------
    // MEDIUM review
    // ------------------------------------------------------------------

    @Test
    fun mediumPagesAreConfirmedOneByOne() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val order = listOf(image(1L), image(2L))
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(order)
        }
        val initial = viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }
        assertEquals(ReviewState.PENDING, initial.ready(1L).review)
        assertEquals(ReviewState.PENDING, initial.ready(2L).review)
        assertEquals(ExportBlock.PendingReview(2), initial.exportBlock)
        assertNull(viewModel.buildExportPages(order))

        onMain { viewModel.acceptAutoCrop(1L) }
        val oneAccepted = viewModel.awaitState {
            (it.pages[1L] as? ScanPageState.Ready)?.review == ReviewState.CONFIRMED
        }
        assertEquals(ReviewState.CONFIRMED, oneAccepted.ready(1L).review)
        assertEquals(ReviewState.PENDING, oneAccepted.ready(2L).review)
        assertEquals(ExportBlock.PendingReview(1), oneAccepted.exportBlock)

        onMain { viewModel.acceptAutoCrop(2L) }
        viewModel.awaitState { it.exportBlock == ExportBlock.None }
        assertNotNull(viewModel.buildExportPages(order))
    }

    @Test
    fun acceptingANonMediumPageDoesNothing() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val before = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val spec = before.ready(1L).spec

        onMain { viewModel.acceptAutoCrop(1L) }

        assertSame(spec, viewModel.state.value.ready(1L).spec)
        assertEquals(ReviewState.NOT_REQUIRED, viewModel.state.value.ready(1L).review)
    }

    // ------------------------------------------------------------------
    // Export gate and snapshot
    // ------------------------------------------------------------------

    @Test
    fun exportIsBlockedByEveryIncompleteState() {
        val processor = FakeScanPageProcessor()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        processor.nonCancellableScanGate = gate
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        assertEquals(null, viewModel.buildExportPages(emptyList()))

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] == ScanPageState.Processing }
        assertNull(viewModel.buildExportPages(listOf(image(1L))))

        gate.complete(Unit)
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        assertNotNull(viewModel.buildExportPages(listOf(image(1L))))

        // A subset of the page map must never produce a partial document.
        onMain { viewModel.bindImages(listOf(image(1L), image(2L))) }
        viewModel.awaitState { it.pages.size == 2 && it.pages[2L] is ScanPageState.Ready }
        assertNull(viewModel.buildExportPages(listOf(image(1L))))
    }

    @Test
    fun exportIsBlockedWhileRestoringAndForMediumPendingReviews() {
        val store = FakeScanSessionStorage()
        val spec = testSpec(
            imageId = 1L,
            uri = Uri.parse("content://scanner/test/1"),
            confidence = DetectionConfidence.MEDIUM,
            quadOrigin = QuadOrigin.AUTO
        )
        store.text = sessionOf(spec).encode().text

        val viewModel = newScannerViewModel(storage = store)
        val request = runBlocking {
            kotlinx.coroutines.withTimeout(5_000) { viewModel.restoreRequest.first { it != null } }
        }
        assertNotNull(request)
        assertEquals(ScannerRestoreState.Loading, viewModel.state.value.restore)
        assertNull(viewModel.buildExportPages(listOf(image(1L))))

        onMain { viewModel.confirmImagesBound(mapOf(1L to 1L)) }
        val restored = viewModel.awaitState { it.restore == ScannerRestoreState.Ready }
        assertEquals(ReviewState.PENDING, restored.ready(1L).review)
        assertNull(viewModel.buildExportPages(listOf(image(1L))))

        onMain { viewModel.acceptAutoCrop(1L) }
        viewModel.awaitState { it.exportBlock == ExportBlock.None }
        assertNotNull(viewModel.buildExportPages(listOf(image(1L))))
    }

    @Test
    fun exportPagesFollowTheSuppliedOrderAndKeepDuplicateUris() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val shared = Uri.parse("content://scanner/test/shared")
        val entries = listOf(
            SelectedImage(1L, shared),
            SelectedImage(2L, shared)
        )
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(entries)
        }
        viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }

        // Reverse order: the session map must never define the PDF order.
        val pages = viewModel.buildExportPages(listOf(entries[1], entries[0]))
        assertNotNull(pages)
        val snapshot = requireNotNull(pages)
        assertEquals(shared, snapshot[0].uri)
        assertEquals(shared, snapshot[1].uri)

        val rendered = runBlocking {
            snapshot.map { (it as PdfPageSource.Prepared).render(512) }
        }
        try {
            assertEquals(
                "The renderer order follows the supplied list",
                listOf(2L, 1L),
                processor.renderPageSpecs.map { it.imageId }
            )
        } finally {
            rendered.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test
    fun theExportSnapshotKeepsTheSpecThatExistedAtBuildTime() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val order = listOf(image(1L))
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(order)
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        val pages = viewModel.buildExportPages(order)
        assertNotNull(pages)
        val snapshot = requireNotNull(pages)

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.rotateDraft() }
        onMain { viewModel.applyDraft() }
        viewModel.awaitState {
            it.editor == null && (it.pages[1L] as? ScanPageState.Ready)?.spec?.quarterTurns == 1
        }

        val rendered = runBlocking {
            (snapshot[0] as PdfPageSource.Prepared).render(512)
        }
        try {
            assertEquals(
                "The renderer captured the spec from build time",
                0,
                processor.renderPageSpecs.last().quarterTurns
            )
        } finally {
            rendered.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Editor
    // ------------------------------------------------------------------

    @Test
    fun applyingAGeometryChangeRemindsTheToneStatistics() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        val newQuad = com.eidric.imagetopdf.scanner.model.ScanQuad.of(
            com.eidric.imagetopdf.scanner.model.ScanPoint(0.2f, 0.2f),
            com.eidric.imagetopdf.scanner.model.ScanPoint(0.8f, 0.2f),
            com.eidric.imagetopdf.scanner.model.ScanPoint(0.8f, 0.8f),
            com.eidric.imagetopdf.scanner.model.ScanPoint(0.2f, 0.8f)
        )
        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.updateDraftQuad(
                listOf(
                    com.eidric.imagetopdf.scanner.model.ScanPoint(0.2f, 0.2f),
                    com.eidric.imagetopdf.scanner.model.ScanPoint(0.8f, 0.2f),
                    com.eidric.imagetopdf.scanner.model.ScanPoint(0.8f, 0.8f),
                    com.eidric.imagetopdf.scanner.model.ScanPoint(0.2f, 0.8f)
                )
            )
        }
        onMain { viewModel.applyDraft() }

        val state = viewModel.awaitState {
            it.editor == null &&
                (it.pages[1L] as? ScanPageState.Ready)?.spec?.quad?.corners == newQuad.corners
        }
        val spec = state.ready(1L).spec
        assertEquals(newQuad.corners, spec.quad.corners)
        assertEquals(QuadOrigin.MANUAL, spec.quadOrigin)
        assertEquals(1, processor.recomputedSpecs.size)
    }

    @Test
    fun closingTheEditorLeavesTheCommittedSpecUntouched() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val committed = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
            .ready(1L).spec

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.rotateDraft() }
        onMain { viewModel.closeEditor() }

        assertEquals(committed, viewModel.state.value.ready(1L).spec)
        assertEquals(null, viewModel.state.value.editor)
        assertEquals(committed.quarterTurns, viewModel.state.value.ready(1L).spec.quarterTurns)
    }

    @Test
    fun aManualCropClearsThePendingMediumReview() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        processor.reviewConfirmed = false
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val pending = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        assertEquals(ReviewState.PENDING, pending.ready(1L).review)
        assertEquals(ExportBlock.PendingReview(1), pending.exportBlock)

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.updateDraftQuad(editedQuad.corners) }
        onMain { viewModel.applyDraft() }

        val applied = viewModel.awaitState { state ->
            state.editor == null &&
                (state.pages[1L] as? ScanPageState.Ready)?.spec?.quadOrigin == QuadOrigin.MANUAL
        }
        val spec = applied.ready(1L).spec
        assertEquals(editedQuad.corners, spec.quad.corners)
        assertTrue("A hand drawn crop is a review decision", spec.reviewConfirmed)
        assertEquals(ReviewState.NOT_REQUIRED, applied.ready(1L).review)
        assertEquals(ExportBlock.None, applied.exportBlock)
        assertNotNull(viewModel.buildExportPages(listOf(image(1L))))
    }

    @Test
    fun anEnhancementOnlyEditKeepsTheMediumPendingGate() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        processor.reviewConfirmed = false
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
            )
        }
        onMain { viewModel.applyDraft() }

        val state = viewModel.awaitState { current ->
            current.editor == null &&
                (current.pages[1L] as? ScanPageState.Ready)?.spec?.enhancement?.mode ==
                EnhancementMode.GRAYSCALE
        }
        val page = state.ready(1L)
        assertEquals(ReviewState.PENDING, page.review)
        assertFalse("An enhancement edit must not confirm the crop", page.spec.reviewConfirmed)
        assertEquals(QuadOrigin.AUTO, page.spec.quadOrigin)
        assertEquals(ExportBlock.PendingReview(1), state.exportBlock)
        assertNull(viewModel.buildExportPages(listOf(image(1L))))
        assertTrue(
            "An unchanged crop must not re-measure the tone statistics",
            processor.recomputedSpecs.isEmpty()
        )
    }

    @Test
    fun useFullFrameDraftCommitsAFullFramePage() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.useFullFrameDraft() }
        onMain { viewModel.applyDraft() }

        val state = viewModel.awaitState { current ->
            (current.pages[1L] as? ScanPageState.Ready)?.spec?.quadOrigin == QuadOrigin.FULL_FRAME
        }
        val spec = state.ready(1L).spec
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, spec.quad.corners)
        assertTrue(spec.reviewConfirmed)
        assertEquals(1, processor.recomputedSpecs.size)
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, processor.recomputedQuads.last().corners)
        assertEquals(ReviewState.NOT_REQUIRED, state.ready(1L).review)
    }

    @Test
    fun resetDraftDropsEveryUncommittedChangeWithoutRendering() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        val base = requireNotNull(viewModel.state.value.editor).baseSpec

        onMain {
            viewModel.updateDraftQuad(editedQuad.corners)
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
            )
            viewModel.rotateDraft()
        }
        assertTrue(requireNotNull(viewModel.state.value.editor).changed)

        val previewsBefore = processor.renderPreviewSpecs.size
        onMain { viewModel.resetDraft() }

        val reset = requireNotNull(viewModel.state.value.editor)
        assertFalse(reset.changed)
        assertEquals(base.quad.corners, reset.quad.corners)
        assertEquals(base.enhancement, reset.enhancement)
        assertEquals(base.quarterTurns, reset.quarterTurns)
        assertEquals(previewsBefore, processor.renderPreviewSpecs.size)

        // Applying an unchanged draft only closes the editor.
        onMain { viewModel.applyDraft() }
        assertNull(viewModel.state.value.editor)
        assertEquals(previewsBefore, processor.renderPreviewSpecs.size)
        assertEquals(base, viewModel.state.value.ready(1L).spec)
    }

    @Test
    fun deletingTheEditedPageClosesTheEditorWithoutPublishing() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L), image(2L)))
        }
        viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.rotateDraft() }
        onMain { viewModel.bindImages(listOf(image(2L))) }

        val state = viewModel.awaitState { it.pages.size == 1 }
        assertNull("A deleted page must not keep an editor session", state.editor)
        assertNull(state.pages[1L])

        // A late apply cannot resurrect the deleted page.
        onMain { viewModel.applyDraft() }
        assertNull(viewModel.state.value.editor)
        assertNull(viewModel.state.value.pages[1L])
    }

    @Test
    fun closingEditorDuringApplyDiscardsLateThumbnailAndKeepsTheCommittedPage() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val original = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }.ready(1L)
        val gate = CompletableDeferred<Unit>()
        processor.nonCancellablePreviewGate = gate
        try {
            onMain {
                viewModel.openEditor(1L)
                viewModel.rotateDraft()
                viewModel.applyDraft()
            }
            assertEquals(1, processor.renderPreviewSpecs.size)
            onMain { viewModel.closeEditor() }
        } finally {
            gate.complete(Unit)
        }
        awaitTrue("A cancelled apply must release its unpublished bitmap") {
            processor.lastPreviewThumbnail?.isRecycled == true
        }
        assertSame(original, viewModel.state.value.ready(1L))
        assertNull(viewModel.state.value.editor)
    }

    @Test
    fun editorPreviewDoesNotWaitForAnUnrelatedScan() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val gate = CompletableDeferred<Unit>()
        processor.nonCancellableScanGate = gate
        try {
            onMain {
                viewModel.bindImages(listOf(image(1L), image(2L)))
                viewModel.openEditor(1L)
            }
            val state = viewModel.awaitState { it.pages[2L] == ScanPageState.Processing }
            val draft = requireNotNull(state.editor)
            val preview = runBlocking {
                withTimeout(2_000L) {
                    viewModel.renderEditorPreview(1L, draft.quad, draft.enhancement, 0, false)
                }
            }
            requireNotNull(preview).bitmap.recycle()
            assertEquals(ScanPageState.Processing, viewModel.state.value.pages[2L])
        } finally {
            gate.complete(Unit)
        }
        viewModel.awaitState { it.pages[2L] is ScanPageState.Ready }
    }

    @Test
    fun deactivationDiscardsALateScanEvenWhenThePageStillExists() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()
        val gate = CompletableDeferred<Unit>()
        processor.nonCancellableScanGate = gate
        try {
            onMain {
                viewModel.setActive(true)
                viewModel.bindImages(listOf(image(1L)))
            }
            viewModel.awaitState { it.pages[1L] == ScanPageState.Processing }
            onMain { viewModel.setActive(false) }
        } finally {
            gate.complete(Unit)
        }
        awaitTrue("The interrupted scan must discard its bitmap") {
            processor.lastScanThumbnail?.isRecycled == true
        }
        assertEquals(ScanPageState.Queued, viewModel.state.value.pages[1L])
    }

    @Test
    fun aLateApplyResultForADeletedPageIsDiscardedAndReleased() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L), image(2L)))
        }
        viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }

        val second = viewModel.state.value.ready(2L).spec
        val gate = CompletableDeferred<Unit>()
        processor.nonCancellablePreviewGate = gate

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.rotateDraft() }
        onMain { viewModel.applyDraft() }

        // The page is deleted while its apply is still rendering.
        onMain { viewModel.bindImages(listOf(image(2L))) }
        gate.complete(Unit)

        awaitTrue("The late apply result must be released") {
            processor.lastPreviewThumbnail?.isRecycled == true
        }
        assertNull("The deleted page must not be revived", viewModel.state.value.pages[1L])
        assertNull(viewModel.state.value.editor)
        assertEquals(second, viewModel.state.value.ready(2L).spec)
        processor.nonCancellablePreviewGate = null
    }

    @Test
    fun duplicateUrisKeepIndependentEditorDrafts() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val shared = "content://scanner/test/shared"
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L, shared), image(2L, shared)))
        }
        viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && it.pages[2L] is ScanPageState.Ready
        }

        onMain { viewModel.openEditor(2L) }
        onMain { viewModel.rotateDraft() }
        onMain { viewModel.applyDraft() }

        val state = viewModel.awaitState { current ->
            current.editor == null &&
                (current.pages[2L] as? ScanPageState.Ready)?.spec?.quarterTurns == 1
        }
        assertEquals("The other page with the same URI is untouched", 0, state.ready(1L).spec.quarterTurns)
        assertEquals(2L, state.ready(2L).spec.imageId)
    }

    // ------------------------------------------------------------------
    // Crop intent: same quad, different origin
    // ------------------------------------------------------------------

    @Test
    fun aFullFrameRequestOnAnAutoFullFramePageIsAnEffectiveChange() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        processor.scanQuad = ScanPageSpec.FULL_FRAME_QUAD
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val scanned = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val page = scanned.ready(1L)
        // The committed state is exactly the one that used to lose the intent:
        // AUTO origin, the complete image as the quad, MEDIUM and pending.
        assertEquals(QuadOrigin.AUTO, page.spec.quadOrigin)
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, page.spec.quad.corners)
        assertEquals(ReviewState.PENDING, page.review)
        assertEquals(ExportBlock.PendingReview(1), scanned.exportBlock)

        onMain { viewModel.openEditor(1L) }
        assertFalse("Opening the editor alone is not a change", requireNotNull(viewModel.state.value.editor).changed)

        onMain { viewModel.useFullFrameDraft() }
        val requested = requireNotNull(viewModel.state.value.editor)
        assertTrue(requested.fullFrameRequested)
        assertTrue(requested.cropIntentChanged)
        assertTrue(requested.changed)
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, requested.quad.corners)

        onMain { viewModel.applyDraft() }
        val applied = viewModel.awaitState { current ->
            current.editor == null &&
                (current.pages[1L] as? ScanPageState.Ready)?.spec?.quadOrigin ==
                QuadOrigin.FULL_FRAME
        }
        val spec = applied.ready(1L).spec

        assertEquals(QuadOrigin.FULL_FRAME, spec.quadOrigin)
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, spec.quad.corners)
        assertTrue(spec.reviewConfirmed)
        assertEquals(ReviewState.NOT_REQUIRED, applied.ready(1L).review)
        assertEquals(ExportBlock.None, applied.exportBlock)
        assertNotNull(viewModel.buildExportPages(listOf(image(1L))))
    }

    @Test
    fun aManualFullFramePageKeepsManualWhenOnlyTheEnhancementChanges() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.NOT_FOUND
        processor.quadOrigin = QuadOrigin.MANUAL
        processor.scanQuad = ScanPageSpec.FULL_FRAME_QUAD
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        assertEquals(
            QuadOrigin.MANUAL,
            viewModel.state.value.ready(1L).spec.quadOrigin
        )

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
            )
        }
        onMain { viewModel.applyDraft() }

        val state = viewModel.awaitState { current ->
            current.editor == null &&
                (current.pages[1L] as? ScanPageState.Ready)?.spec?.enhancement?.mode ==
                EnhancementMode.GRAYSCALE
        }
        val spec = state.ready(1L).spec
        assertEquals("Only the enhancement changed", QuadOrigin.MANUAL, spec.quadOrigin)
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, spec.quad.corners)
        assertTrue("The committed confirmation is preserved", !spec.reviewConfirmed)
    }

    @Test
    fun draggingACornerAfterChoosingTheWholeImageRestoresTheManualIntent() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        processor.scanQuad = ScanPageSpec.FULL_FRAME_QUAD
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.useFullFrameDraft() }
        assertTrue(requireNotNull(viewModel.state.value.editor).fullFrameRequested)

        onMain { viewModel.updateDraftQuad(editedQuad.corners) }
        val dragged = requireNotNull(viewModel.state.value.editor)
        assertFalse("A manual drag clears the full-frame intent", dragged.fullFrameRequested)
        assertTrue(dragged.geometryChanged)
        assertTrue(dragged.changed)

        onMain { viewModel.applyDraft() }
        val state = viewModel.awaitState { current ->
            current.editor == null &&
                (current.pages[1L] as? ScanPageState.Ready)?.spec?.quadOrigin ==
                QuadOrigin.MANUAL
        }
        assertEquals(editedQuad.corners, state.ready(1L).spec.quad.corners)
    }

    @Test
    fun resetDraftClearsTheFullFrameIntent() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        processor.scanQuad = ScanPageSpec.FULL_FRAME_QUAD
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.useFullFrameDraft() }
        assertTrue(requireNotNull(viewModel.state.value.editor).changed)

        onMain { viewModel.resetDraft() }
        val reset = requireNotNull(viewModel.state.value.editor)
        assertFalse(reset.fullFrameRequested)
        assertFalse(reset.changed)
        assertEquals(QuadOrigin.AUTO, reset.baseSpec.quadOrigin)
        assertEquals(ScanPageSpec.FULL_FRAME_QUAD.corners, reset.quad.corners)
    }

    @Test
    fun anApplyFailureKeepsTheCommittedSpecAndReportsTheError() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val committed = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
            .ready(1L).spec

        processor.renderPreviewFailure = ScanPipelineException(
            ScanPipelineStage.DECODE,
            ScanPipelineFailure.DECODE_FAILED,
            "deliberate apply render failure"
        )

        onMain { viewModel.openEditor(1L) }
        onMain { viewModel.rotateDraft() }
        onMain { viewModel.applyDraft() }

        val state = viewModel.awaitState { current ->
            val editor = current.editor
            editor != null && !editor.applying && editor.error != null
        }
        val editor = requireNotNull(state.editor)

        assertEquals(ScanFailureCode.DECODE_FAILED, editor.error)
        assertNotNull("The draft must stay open for a retry", state.editor)
        assertEquals("The committed spec must be untouched", committed, state.ready(1L).spec)
        assertEquals(committed.quarterTurns, state.ready(1L).spec.quarterTurns)
        assertEquals(
            "An unchanged committed page stays exportable",
            ExportBlock.None,
            state.exportBlock
        )
    }

    @Test
    fun theEditorPreviewReportsTheAppliedModeOfTheSameRequest() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        processor.previewFallsBackToGrayscale = true
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
            )
        }
        val draft = requireNotNull(viewModel.state.value.editor)

        val preview = runBlocking {
            viewModel.renderEditorPreview(
                pageId = 1L,
                quad = draft.quad,
                enhancement = draft.enhancement,
                quarterTurns = draft.quarterTurns,
                fullFrameRequested = draft.fullFrameRequested
            )
        }
        val result = requireNotNull(preview) { "The preview must be rendered for an open draft" }
        try {
            assertEquals(EnhancementMode.BLACK_AND_WHITE, result.requestedMode)
            assertEquals(EnhancementMode.GRAYSCALE, result.appliedMode)
            assertTrue(result.fellBackToGrayscale)
        } finally {
            result.bitmap.recycle()
        }
    }

    @Test
    fun userToneValuesSurviveApplyCloseAndReopen() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(brightness = 0.35f, contrast = -0.2f)
            )
        }
        onMain { viewModel.applyDraft() }
        val applied = viewModel.awaitState { current ->
            current.editor == null &&
                (current.pages[1L] as? ScanPageState.Ready)?.spec?.enhancement?.brightness ==
                0.35f
        }
        val spec = applied.ready(1L).spec
        assertEquals(0.35f, spec.enhancement.brightness, 0f)
        assertEquals(-0.2f, spec.enhancement.contrast, 0f)

        onMain { viewModel.openEditor(1L) }
        val reopened = requireNotNull(viewModel.state.value.editor)
        assertEquals(0.35f, reopened.enhancement.brightness, 0f)
        assertEquals(-0.2f, reopened.enhancement.contrast, 0f)
        assertFalse("Reopening must not create a change", reopened.changed)
    }

    @Test
    fun userToneValuesSurviveProcessRecreation() {
        val handle = SavedStateHandle()
        val processorA = FakeScanPageProcessor()
        processorA.confidence = DetectionConfidence.HIGH
        processorA.quadOrigin = QuadOrigin.AUTO
        val viewModelA = newScannerViewModel(processorA, savedStateHandle = handle)
        viewModelA.awaitRestoreReady()

        onMain {
            viewModelA.setActive(true)
            viewModelA.bindImages(listOf(image(1L)))
        }
        viewModelA.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModelA.openEditor(1L) }
        onMain {
            viewModelA.setDraftEnhancement(
                ScanEnhancementSettings(brightness = -0.25f, contrast = 0.4f)
            )
        }
        onMain { viewModelA.applyDraft() }
        viewModelA.awaitState {
            it.editor == null &&
                (it.pages[1L] as? ScanPageState.Ready)?.spec?.enhancement?.brightness == -0.25f
        }
        assertTrue(runBlocking { viewModelA.flushNow() })

        val processorB = FakeScanPageProcessor()
        val viewModelB = newScannerViewModel(processorB, savedStateHandle = handle)
        assertEquals(ScannerRestoreState.Ready, viewModelB.state.value.restore)

        val restored = viewModelB.state.value.ready(1L).spec
        assertEquals(-0.25f, restored.enhancement.brightness, 0f)
        assertEquals(0.4f, restored.enhancement.contrast, 0f)

        onMain { viewModelB.openEditor(1L) }
        val reopened = requireNotNull(viewModelB.state.value.editor)
        assertEquals(-0.25f, reopened.enhancement.brightness, 0f)
        assertEquals(0.4f, reopened.enhancement.contrast, 0f)
        assertFalse(reopened.changed)
    }

    @Test
    fun theEditorPreviewUsesTheSameSpecThatApplyCommits() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.updateDraftQuad(editedQuad.corners)
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
            )
            viewModel.rotateDraft()
        }
        val draft = requireNotNull(viewModel.state.value.editor)

        val preview = runBlocking {
            viewModel.renderEditorPreview(
                pageId = 1L,
                quad = draft.quad,
                enhancement = draft.enhancement,
                quarterTurns = draft.quarterTurns,
                fullFrameRequested = draft.fullFrameRequested
            )
        }
        assertNotNull(preview)
        val previewSpec = processor.renderPreviewSpecs.last()
        preview?.bitmap?.recycle()

        onMain { viewModel.applyDraft() }
        val committed = viewModel.awaitState { it.editor == null }.ready(1L).spec

        assertEquals(
            "The preview and the committed page must describe the same page",
            committed,
            previewSpec
        )
        assertEquals(EnhancementMode.GRAYSCALE, committed.enhancement.mode)
        assertEquals(1, committed.quarterTurns)
        assertEquals(editedQuad.corners, committed.quad.corners)
        assertEquals("A preview followed by Apply measures the crop once", 1, processor.recomputedQuads.size)
    }

    @Test
    fun uncommittedDraftChangesNeverReachTheExportSnapshot() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val committed = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
            .ready(1L).spec

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.updateDraftQuad(editedQuad.corners)
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
            )
            viewModel.rotateDraft()
        }
        assertTrue(requireNotNull(viewModel.state.value.editor).changed)

        val pages = viewModel.buildExportPages(listOf(image(1L)))
        assertNotNull("An open draft must not block the export", pages)
        val rendered = runBlocking {
            (requireNotNull(pages)[0] as PdfPageSource.Prepared).render(512)
        }
        try {
            assertEquals(
                "The export must replay the committed spec, not the draft",
                committed,
                processor.renderPageSpecs.last()
            )
        } finally {
            rendered.recycle()
        }
        assertEquals(committed, viewModel.state.value.ready(1L).spec)
    }

    @Test
    fun theCommittedEditDrivesThePreparedExportPage() {
        val processor = FakeScanPageProcessor()
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        onMain { viewModel.openEditor(1L) }
        onMain {
            viewModel.updateDraftQuad(editedQuad.corners)
            viewModel.setDraftEnhancement(
                ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
            )
            viewModel.rotateDraft()
        }
        onMain { viewModel.applyDraft() }
        viewModel.awaitState { it.editor == null && it.exportBlock == ExportBlock.None }

        val pages = viewModel.buildExportPages(listOf(image(1L)))
        assertNotNull(pages)
        val rendered = runBlocking {
            (requireNotNull(pages)[0] as PdfPageSource.Prepared).render(512)
        }
        try {
            val spec = processor.renderPageSpecs.last()
            assertEquals("The export must use the committed manual crop", editedQuad.corners, spec.quad.corners)
            assertEquals(QuadOrigin.MANUAL, spec.quadOrigin)
            assertEquals(EnhancementMode.GRAYSCALE, spec.enhancement.mode)
            assertEquals(1, spec.quarterTurns)
            assertTrue(spec.reviewConfirmed)
        } finally {
            rendered.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Restore, SavedStateHandle and persistence
    // ------------------------------------------------------------------

    @Test
    fun aViewModelSurvivesProcessRecreationThroughSavedStateHandle() {
        val processorA = FakeScanPageProcessor()
        processorA.confidence = DetectionConfidence.MEDIUM
        processorA.quadOrigin = QuadOrigin.AUTO
        val handle = SavedStateHandle()
        val viewModelA = newScannerViewModel(processorA, savedStateHandle = handle)
        viewModelA.awaitRestoreReady()

        val order = listOf(image(1L))
        onMain {
            viewModelA.setActive(true)
            viewModelA.bindImages(order)
        }
        viewModelA.awaitState { it.pages[1L] is ScanPageState.Ready }
        onMain { viewModelA.acceptAutoCrop(1L) }
        viewModelA.awaitState { it.exportBlock == ExportBlock.None }

        assertTrue(runBlocking { viewModelA.flushNow() })

        // A new ViewModel with the same SavedStateHandle models process
        // recreation: no store session is needed and nothing is detected again.
        val processorB = FakeScanPageProcessor()
        val viewModelB = newScannerViewModel(processorB, savedStateHandle = handle)

        assertEquals(ScannerRestoreState.Ready, viewModelB.state.value.restore)
        val restored = viewModelB.state.value.ready(1L)
        assertEquals(ReviewState.CONFIRMED, restored.review)
        assertTrue(restored.spec.reviewConfirmed)
        assertNull(restored.thumbnail)

        onMain { viewModelB.setActive(true) }
        viewModelB.awaitState {
            (it.pages[1L] as? ScanPageState.Ready)?.thumbnail != null
        }
        assertTrue("Restore must not re-run detection", processorB.scanCalls.isEmpty())
        assertTrue(processorB.renderPreviewSpecs.isNotEmpty())
    }

    @Test
    fun theRestoreHandshakeSeedsTheUiAndRemapsIdsWithoutMergingDuplicateUris() {
        val shared = "content://scanner/test/shared"
        val first = testSpec(1L, Uri.parse(shared))
        val second = testSpec(2L, Uri.parse(shared))
        val storage = FakeScanSessionStorage()
        storage.text = sessionOf(first, second).encode().text

        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor, storage)

        val request = runBlocking {
            kotlinx.coroutines.withTimeout(5_000) {
                viewModel.restoreRequest.first { it != null }
            }
        }
        assertNotNull(request)
        assertEquals(2, request!!.session.pages.size)
        assertEquals(ScannerRestoreState.Loading, viewModel.state.value.restore)
        assertTrue(viewModel.state.value.pages.isEmpty())

        // Binding while the restore barrier is closed must be ignored.
        onMain { viewModel.bindImages(listOf(image(100L))) }
        assertTrue(viewModel.state.value.pages.isEmpty())

        onMain { viewModel.confirmImagesBound(mapOf(1L to 101L, 2L to 102L)) }
        val restored = viewModel.awaitState { it.restore == ScannerRestoreState.Ready }

        assertEquals(listOf(101L, 102L), restored.pageOrder)
        assertEquals(shared, restored.ready(101L).spec.uri.toString())
        assertEquals(shared, restored.ready(102L).spec.uri.toString())
        assertEquals(101L, restored.ready(101L).spec.imageId)
        assertEquals(102L, restored.ready(102L).spec.imageId)
        assertNull(viewModel.restoreRequest.value)

        onMain { viewModel.setActive(true) }
        viewModel.awaitState {
            (it.pages[101L] as? ScanPageState.Ready)?.thumbnail != null &&
                (it.pages[102L] as? ScanPageState.Ready)?.thumbnail != null
        }
        assertTrue("A restored session must not detect again", processor.scanCalls.isEmpty())
    }

    @Test
    fun theRestoreHandshakeIsIdempotent() {
        val spec = testSpec(1L, Uri.parse("content://scanner/test/1"))
        val storage = FakeScanSessionStorage()
        storage.text = sessionOf(spec).encode().text
        val viewModel = newScannerViewModel(storage = storage)
        runBlocking { withTimeout(5_000L) { viewModel.restoreRequest.first { it != null } } }

        onMain { viewModel.confirmImagesBound(mapOf(1L to 5L)) }
        viewModel.awaitState { it.restore == ScannerRestoreState.Ready }
        val once = viewModel.state.value

        onMain { viewModel.confirmImagesBound(mapOf(1L to 9L)) }

        assertEquals(once.pageOrder, viewModel.state.value.pageOrder)
        assertEquals(once.pages, viewModel.state.value.pages)
        assertNull(viewModel.restoreRequest.value)
    }

    @Test
    fun aCorruptStoredSpecFallsBackToAnUnscannedPage() {
        val text = buildString {
            append("v1\n")
            append("1;content://scanner/test/1\n")
            append("2;content://scanner/test/2\n")
            append("--specs--\n")
            // A deliberately corrupt spec line: the decoder must skip it and
            // keep both page identities.
            append("v32;this=is;not;a;valid;record")
        }
        val storage = FakeScanSessionStorage()
        storage.text = text
        val viewModel = newScannerViewModel(storage = storage)

        runBlocking { withTimeout(5_000L) { viewModel.restoreRequest.first { it != null } } }
        onMain { viewModel.confirmImagesBound(emptyMap()) }

        val restored = viewModel.awaitState { it.restore == ScannerRestoreState.Ready }
        assertEquals(2, restored.pages.size)
        assertTrue(restored.pages.values.all { it is ScanPageState.Unscanned })
    }

    @Test
    fun preferencesPersistenceWritesTheCompleteSession() {
        val processor = FakeScanPageProcessor()
        val storage = FakeScanSessionStorage()
        val viewModel = newScannerViewModel(processor, storage)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        assertTrue(runBlocking { viewModel.flushNow() })
        assertFalse(viewModel.state.value.persistence.dirty)
        assertEquals(1_000L, viewModel.state.value.persistence.lastSavedAtMillis)

        val text = storage.text
        assertNotNull(text)
        val session = com.eidric.imagetopdf.scanner.persistence.PersistedScanSession.decode(text)
        assertNotNull(session)
        assertEquals(1, requireNotNull(session).pages.size)
        assertEquals(1L, session.pages[0].spec?.imageId)
    }

    @Test
    fun aFailedFlushKeepsTheSessionDirtyButDoesNotBlockExport() {
        val processor = FakeScanPageProcessor()
        val storage = FakeScanSessionStorage().apply { failWrites = true }
        val viewModel = newScannerViewModel(processor, storage)
        viewModel.awaitRestoreReady()

        val order = listOf(image(1L))
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(order)
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        assertFalse(runBlocking { viewModel.flushNow() })
        val failed = viewModel.state.value
        assertTrue(failed.persistence.dirty)
        assertEquals(
            ScanPersistenceFailure.StorageWriteFailed,
            failed.persistence.lastFailure
        )
        // The in-memory state remains the export authority.
        assertNotNull(viewModel.buildExportPages(order))

        storage.failWrites = false
        assertTrue(runBlocking { viewModel.flushNow() })
        assertFalse(viewModel.state.value.persistence.dirty)
        assertNull(viewModel.state.value.persistence.lastFailure)
    }

    // ------------------------------------------------------------------
    // Memory and factory compatibility
    // ------------------------------------------------------------------

    @Test
    fun anUnreadableUriDuringPreviewRestoreBecomesFailed() {
        val spec = testSpec(1L, Uri.parse("content://scanner/test/1"))
        val storage = FakeScanSessionStorage()
        storage.text = sessionOf(spec).encode().text
        val processor = FakeScanPageProcessor().apply {
            renderPreviewFailure = ScanPipelineException(
                ScanPipelineStage.DECODE,
                ScanPipelineFailure.UNREADABLE,
                "deliberate unreadable source"
            )
        }
        val viewModel = newScannerViewModel(processor, storage)

        runBlocking { withTimeout(5_000L) { viewModel.restoreRequest.first { it != null } } }
        onMain { viewModel.confirmImagesBound(emptyMap()) }
        viewModel.awaitState { it.restore == ScannerRestoreState.Ready }

        onMain { viewModel.setActive(true) }
        val failed = viewModel.awaitState { it.pages[1L] is ScanPageState.Failed }

        assertEquals(ScanFailureCode.SOURCE_UNREADABLE, failed.failure(1L).code)
        assertTrue("Restore must not detect again", processor.scanCalls.isEmpty())
    }

    @Test
    fun trimMemoryDropsOnlyTheThumbnailReferences() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val before = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val original = before.ready(1L)
        val thumbnail = original.thumbnail
        assertNotNull(thumbnail)

        onMain { viewModel.trimMemory() }
        val trimmed = viewModel.state.value.ready(1L)

        assertNull(trimmed.thumbnail)
        assertEquals(original.spec, trimmed.spec)
        assertFalse("A published bitmap must never be recycled", thumbnail!!.isRecycled)

        onMain { viewModel.setActive(true) }
        viewModel.awaitState {
            (it.pages[1L] as? ScanPageState.Ready)?.thumbnail != null
        }
        assertEquals(1, processor.scanCalls.size)
        assertTrue(processor.renderPreviewSpecs.isNotEmpty())
    }

    @Test
    fun theAndroidViewModelFactoryContractIsAvailable() {
        val constructor = ScannerViewModel::class.java.getConstructor(
            Application::class.java,
            SavedStateHandle::class.java
        )
        val viewModel = constructor.newInstance(targetApplication(), SavedStateHandle())
        assertTrue(viewModel is ScannerViewModel)
    }

    @Test
    fun aUriThatCannotBeReadIsReportedWithTheRealFailureCode() {
        val processor = FakeScanPageProcessor()
        processor.scanFailure = ScanPipelineException(
            ScanPipelineStage.DECODE,
            ScanPipelineFailure.UNREADABLE,
            "deliberate unreadable source"
        )
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val failed = viewModel.awaitState { it.pages[1L] is ScanPageState.Failed }
        assertEquals(ScanFailureCode.SOURCE_UNREADABLE, failed.failure(1L).code)
    }

    private fun awaitTrue(
        message: String,
        timeoutMillis: Long = 5_000L,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10L)
        }
        assertTrue(message, condition())
    }
}
