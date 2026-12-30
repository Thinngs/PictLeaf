package com.eidric.imagetopdf.ui.main

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The image list may only change while nothing is being exported. A running
 * export reads a snapshot and must keep every media grant until it finishes.
 */
class PdfExportUiStateTest {

    @Test
    fun onlyIdleAllowsImageListChanges() {
        assertTrue(PdfExportUiState.Idle.allowsImageEdits())
        assertFalse(PdfExportUiState.Generating.allowsImageEdits())
        assertFalse(PdfExportUiState.Saving.allowsImageEdits())
        assertFalse(
            PdfExportUiState.AwaitingDestination(
                token = 1L,
                suggestedFileName = "ImageToPDF_test.pdf"
            ).allowsImageEdits()
        )
    }
}
