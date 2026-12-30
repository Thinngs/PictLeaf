package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Host tests for the single confirmation-state derivation rule.
 *
 * The pure overload is used instead of a [com.eidric.imagetopdf.scanner.processing.ScanPageSpec]
 * because constructing a spec needs an Android `Uri`; the rule itself is
 * deliberately free of Android types.
 */
class ReviewStateTest {

    @Test
    fun highConfidenceNeverRequiresConfirmation() {
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(DetectionConfidence.HIGH, QuadOrigin.AUTO, reviewConfirmed = false)
        )
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(DetectionConfidence.HIGH, QuadOrigin.AUTO, reviewConfirmed = true)
        )
    }

    @Test
    fun mediumAutomaticCropIsPendingUntilConfirmed() {
        assertEquals(
            ReviewState.PENDING,
            reviewStateOf(DetectionConfidence.MEDIUM, QuadOrigin.AUTO, reviewConfirmed = false)
        )
        assertEquals(
            ReviewState.CONFIRMED,
            reviewStateOf(DetectionConfidence.MEDIUM, QuadOrigin.AUTO, reviewConfirmed = true)
        )
    }

    @Test
    fun notFoundNeverRequiresConfirmation() {
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(
                DetectionConfidence.NOT_FOUND,
                QuadOrigin.FULL_FRAME,
                reviewConfirmed = false
            )
        )
    }

    @Test
    fun notFoundWithManualCropIsLegalAndNeedsNoConfirmation() {
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(
                DetectionConfidence.NOT_FOUND,
                QuadOrigin.MANUAL,
                reviewConfirmed = false
            )
        )
    }

    @Test
    fun missingConfidenceDoesNotMeanNotFoundAndNeedsNoConfirmation() {
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(null, QuadOrigin.FULL_FRAME, reviewConfirmed = false)
        )
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(null, QuadOrigin.MANUAL, reviewConfirmed = false)
        )
    }

    @Test
    fun aManualCropIsNeverPendingEvenAtMediumConfidence() {
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(DetectionConfidence.MEDIUM, QuadOrigin.MANUAL, reviewConfirmed = false)
        )
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(DetectionConfidence.MEDIUM, QuadOrigin.MANUAL, reviewConfirmed = true)
        )
    }

    @Test
    fun aFullFrameCropIsNeverPendingEvenAtMediumConfidence() {
        assertEquals(
            ReviewState.NOT_REQUIRED,
            reviewStateOf(
                DetectionConfidence.MEDIUM,
                QuadOrigin.FULL_FRAME,
                reviewConfirmed = false
            )
        )
    }

    @Test
    fun pendingAndConfirmedAreDistinctStates() {
        assertNotEquals(ReviewState.PENDING, ReviewState.CONFIRMED)
        assertNotEquals(ReviewState.PENDING, ReviewState.NOT_REQUIRED)
    }

    // ------------------------------------------------------------------
    // Export status projection (states that need no Android Bitmap)
    // ------------------------------------------------------------------

    @Test
    fun pageStatesProjectOntoExportStatuses() {
        assertEquals(ExportPageStatus.UNSCANNED, ScanPageState.Unscanned.exportStatus())
        assertEquals(ExportPageStatus.QUEUED, ScanPageState.Queued.exportStatus())
        assertEquals(ExportPageStatus.PROCESSING, ScanPageState.Processing.exportStatus())
        assertEquals(
            ExportPageStatus.FAILED,
            ScanPageState.Failed(ScanFailureCode.DECODE_FAILED).exportStatus()
        )
    }
}
