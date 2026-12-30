package com.eidric.imagetopdf.ui.main

import com.eidric.imagetopdf.R
import com.eidric.imagetopdf.pdf.PdfExportException
import com.eidric.imagetopdf.pdf.PdfSaveFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.IOException

class ExportFailureTest {

    @Test
    fun emptyImageListIsMapped() {
        assertEquals(
            ExportFailure.EmptyImageList,
            PdfExportException.EmptyImageList().toExportFailure()
        )
    }

    @Test
    fun outputFileFailureIsMapped() {
        assertEquals(
            ExportFailure.OutputFileFailure,
            PdfExportException.OutputFileFailure(File("out.pdf")).toExportFailure()
        )
    }

    @Test
    fun outputFileFailureCausedByFullStorageIsMappedToStorageFull() {
        val error = PdfExportException.OutputFileFailure(
            File("out.pdf"),
            IOException("No space left on device")
        )

        assertEquals(ExportFailure.StorageFull, error.toExportFailure())
    }

    @Test
    fun scratchStorageFailureIsMapped() {
        assertEquals(
            ExportFailure.ScratchStorageFailure,
            PdfExportException.ScratchStorageFailure(IOException("denied")).toExportFailure()
        )
    }

    @Test
    fun scratchStorageFailureCausedByFullStorageIsMappedToStorageFull() {
        assertEquals(
            ExportFailure.StorageFull,
            PdfExportException.ScratchStorageFailure(IOException("ENOSPC")).toExportFailure()
        )
    }

    @Test
    fun outOfMemoryIsMapped() {
        assertEquals(
            ExportFailure.OutOfMemory,
            PdfExportException.OutOfMemory(OutOfMemoryError()).toExportFailure()
        )
    }

    @Test
    fun everySaveFailureIsMapped() {
        assertEquals(
            ExportFailure.TempFileMissing,
            PdfSaveFailure.TEMP_FILE_MISSING.toExportFailure()
        )
        assertEquals(
            ExportFailure.DestinationUnavailable,
            PdfSaveFailure.DESTINATION_UNAVAILABLE.toExportFailure()
        )
        assertEquals(ExportFailure.CopyFailed, PdfSaveFailure.COPY_FAILED.toExportFailure())
        assertEquals(ExportFailure.StorageFull, PdfSaveFailure.STORAGE_FULL.toExportFailure())
        assertEquals(ExportFailure.OutOfMemory, PdfSaveFailure.OUT_OF_MEMORY.toExportFailure())
    }

    @Test
    fun everyPageFailureReasonHasItsOwnMessage() {
        val resources = PdfExportException.PageFailureReason.values()
            .map { it.userMessageRes() }

        assertEquals(resources.size, resources.toSet().size)
        assertEquals(
            R.string.pdf_error_page_unreadable,
            PdfExportException.PageFailureReason.UNREADABLE.userMessageRes()
        )
        assertEquals(
            R.string.pdf_error_page_decode,
            PdfExportException.PageFailureReason.DECODE_FAILED.userMessageRes()
        )
        assertEquals(
            R.string.pdf_error_page_invalid_size,
            PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE.userMessageRes()
        )
        assertEquals(
            R.string.pdf_error_page_out_of_memory,
            PdfExportException.PageFailureReason.OUT_OF_MEMORY.userMessageRes()
        )
        assertEquals(
            R.string.pdf_error_page_write,
            PdfExportException.PageFailureReason.PDF_WRITE_FAILED.userMessageRes()
        )
    }
}
