package com.eidric.imagetopdf.ui.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the export gate and the page ordering helpers of
 * [ScannerUiState].
 *
 * The gate is exercised through [exportBlockOf] so every branch, including the
 * review branches that would need an Android `ScanPageSpec`, is testable.
 */
class ScannerUiStateTest {

    @Test
    fun aLoadingRestoreAlwaysBlocksExport() {
        assertEquals(
            ExportBlock.Restoring,
            exportBlockOf(ScannerRestoreState.Loading, listOf(ExportPageStatus.READY))
        )
        assertEquals(
            ExportBlock.Restoring,
            ScannerUiState(restore = ScannerRestoreState.Loading).exportBlock
        )
    }

    @Test
    fun anEmptySessionIsNoImages() {
        assertEquals(
            ExportBlock.NoImages,
            exportBlockOf(ScannerRestoreState.Ready, emptyList())
        )
        assertEquals(
            ExportBlock.NoImages,
            ScannerUiState(restore = ScannerRestoreState.Ready).exportBlock
        )
    }

    @Test
    fun unscannedQueuedAndProcessingAllBlockAsProcessing() {
        assertEquals(
            ExportBlock.Processing,
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.READY, ExportPageStatus.UNSCANNED)
            )
        )
        assertEquals(
            ExportBlock.Processing,
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.READY, ExportPageStatus.QUEUED)
            )
        )
        assertEquals(
            ExportBlock.Processing,
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.READY, ExportPageStatus.PROCESSING)
            )
        )
    }

    @Test
    fun failedPagesBlockWithTheirCount() {
        assertEquals(
            ExportBlock.Failed(1),
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.READY, ExportPageStatus.FAILED)
            )
        )
        assertEquals(
            ExportBlock.Failed(2),
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.FAILED, ExportPageStatus.FAILED)
            )
        )
    }

    @Test
    fun pendingReviewsBlockWithTheirCount() {
        assertEquals(
            ExportBlock.PendingReview(1),
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.READY, ExportPageStatus.PENDING_REVIEW)
            )
        )
        assertEquals(
            ExportBlock.PendingReview(2),
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.PENDING_REVIEW, ExportPageStatus.PENDING_REVIEW)
            )
        )
    }

    @Test
    fun processingWinsOverFailedAndPendingReview() {
        assertEquals(
            ExportBlock.Processing,
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(
                    ExportPageStatus.FAILED,
                    ExportPageStatus.PENDING_REVIEW,
                    ExportPageStatus.PROCESSING
                )
            )
        )
    }

    @Test
    fun failedWinsOverPendingReview() {
        assertEquals(
            ExportBlock.Failed(1),
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(
                    ExportPageStatus.PENDING_REVIEW,
                    ExportPageStatus.FAILED
                )
            )
        )
    }

    @Test
    fun allReadyPagesAllowExport() {
        assertEquals(
            ExportBlock.None,
            exportBlockOf(
                ScannerRestoreState.Ready,
                listOf(ExportPageStatus.READY, ExportPageStatus.READY)
            )
        )
    }

    @Test
    fun theGatePriorityIsIndependentOfStatusOrder() {
        val processingFirst = exportBlockOf(
            ScannerRestoreState.Ready,
            listOf(ExportPageStatus.PROCESSING, ExportPageStatus.FAILED)
        )
        val processingLast = exportBlockOf(
            ScannerRestoreState.Ready,
            listOf(ExportPageStatus.FAILED, ExportPageStatus.PROCESSING)
        )
        assertEquals(processingFirst, processingLast)
        assertEquals(ExportBlock.Processing, processingFirst)
    }

    // ------------------------------------------------------------------
    // Page ordering helpers
    // ------------------------------------------------------------------

    @Test
    fun pagesInOrderFollowsTheImageListOrderAndAppendsUnknownEntries() {
        val state = ScannerUiState(
            restore = ScannerRestoreState.Ready,
            pageOrder = listOf(2L, 1L),
            pages = mapOf(
                1L to ScanPageState.Unscanned,
                2L to ScanPageState.Queued,
                3L to ScanPageState.Failed(ScanFailureCode.UNEXPECTED)
            )
        )

        val ordered = state.pagesInOrder()
        assertEquals(3, ordered.size)
        assertSame(ScanPageState.Queued, ordered[0])
        assertSame(ScanPageState.Unscanned, ordered[1])
        assertTrue(ordered[2] is ScanPageState.Failed)
    }

    @Test
    fun pagesInOrderIgnoresMissingIds() {
        val state = ScannerUiState(
            restore = ScannerRestoreState.Ready,
            pageOrder = listOf(7L, 8L),
            pages = mapOf(8L to ScanPageState.Unscanned)
        )
        assertEquals(listOf(ScanPageState.Unscanned), state.pagesInOrder())
    }

    @Test
    fun aMissingPageIsVisibleToTheGateThroughTheMapFallback() {
        val state = ScannerUiState(
            restore = ScannerRestoreState.Ready,
            pageOrder = listOf(1L),
            pages = mapOf(
                1L to ScanPageState.Unscanned,
                2L to ScanPageState.Processing
            )
        )
        assertEquals(ExportBlock.Processing, state.exportBlock)
    }

    @Test
    fun persistenceStartsCleanAndDirtyTrackingIsExplicit() {
        val state = ScannerUiState()
        assertFalse(state.persistence.dirty)
        assertTrue(state.persistence.omittedImageIds.isEmpty())
        assertEquals(null, state.persistence.lastFailure)
        assertEquals(0L, state.persistence.lastSavedAtMillis)
    }

    @Test
    fun pageOrderAndPagesDefaultToEmpty() {
        val state = ScannerUiState()
        assertTrue(state.pageOrder.isEmpty())
        assertTrue(state.pages.isEmpty())
        assertEquals(null, state.editor)
    }
}
