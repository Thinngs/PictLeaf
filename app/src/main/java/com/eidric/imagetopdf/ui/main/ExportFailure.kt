package com.eidric.imagetopdf.ui.main

import android.content.Context
import androidx.annotation.StringRes
import com.eidric.imagetopdf.R
import com.eidric.imagetopdf.pdf.PdfExportException
import com.eidric.imagetopdf.pdf.PdfSaveFailure
import com.eidric.imagetopdf.pdf.indicatesStorageFull

/**
 * User-facing failure categories for the PDF export/save flow.
 *
 * Keeping this separate from the exception types makes the Chinese message
 * mapping deterministic and keeps technical details (URIs, stack traces) out of
 * the UI.
 */
internal sealed interface ExportFailure {

    data object EmptyImageList : ExportFailure

    data class PageFailed(
        val pageNumber: Int,
        val reason: PdfExportException.PageFailureReason
    ) : ExportFailure

    data object OutputFileFailure : ExportFailure

    data object OutOfMemory : ExportFailure

    data object ScratchStorageFailure : ExportFailure

    data object StorageFull : ExportFailure

    data object DestinationUnavailable : ExportFailure

    data object CopyFailed : ExportFailure

    /**
     * The copy failed and the newly created destination document could not be
     * removed, so an incomplete file may remain.
     */
    data class CopyFailedWithPartialFile(
        val storageFull: Boolean
    ) : ExportFailure

    data object TempFileMissing : ExportFailure

    data object Unexpected : ExportFailure
}

internal fun PdfExportException.toExportFailure(): ExportFailure = when (this) {
    is PdfExportException.EmptyImageList -> ExportFailure.EmptyImageList
    is PdfExportException.PageFailed -> ExportFailure.PageFailed(pageNumber, reason)
    is PdfExportException.OutputFileFailure ->
        if (indicatesStorageFull()) ExportFailure.StorageFull else ExportFailure.OutputFileFailure
    is PdfExportException.OutOfMemory -> ExportFailure.OutOfMemory
    is PdfExportException.ScratchStorageFailure ->
        if (indicatesStorageFull()) ExportFailure.StorageFull else ExportFailure.ScratchStorageFailure
}

internal fun PdfSaveFailure.toExportFailure(): ExportFailure = when (this) {
    PdfSaveFailure.TEMP_FILE_MISSING -> ExportFailure.TempFileMissing
    PdfSaveFailure.DESTINATION_UNAVAILABLE -> ExportFailure.DestinationUnavailable
    PdfSaveFailure.COPY_FAILED -> ExportFailure.CopyFailed
    PdfSaveFailure.STORAGE_FULL -> ExportFailure.StorageFull
    PdfSaveFailure.OUT_OF_MEMORY -> ExportFailure.OutOfMemory
}

/** Resolves the localized, user-facing message for [this] failure. */
internal fun ExportFailure.userMessage(context: Context): String = when (this) {
    ExportFailure.EmptyImageList -> context.getString(R.string.pdf_error_empty)
    is ExportFailure.PageFailed -> context.getString(
        R.string.pdf_error_page_failed,
        pageNumber,
        context.getString(reason.userMessageRes())
    )
    ExportFailure.OutputFileFailure -> context.getString(R.string.pdf_error_output)
    ExportFailure.OutOfMemory -> context.getString(R.string.pdf_error_out_of_memory)
    ExportFailure.ScratchStorageFailure -> context.getString(R.string.pdf_error_scratch)
    ExportFailure.StorageFull -> context.getString(R.string.pdf_error_storage_full)
    ExportFailure.DestinationUnavailable -> context.getString(R.string.pdf_error_destination)
    ExportFailure.CopyFailed -> context.getString(R.string.pdf_error_copy)
    is ExportFailure.CopyFailedWithPartialFile -> context.getString(
        if (storageFull) {
            R.string.pdf_error_storage_full_partial
        } else {
            R.string.pdf_error_copy_partial
        }
    )
    ExportFailure.TempFileMissing -> context.getString(R.string.pdf_error_temp_missing)
    ExportFailure.Unexpected -> context.getString(R.string.pdf_error_unexpected)
}

@StringRes
internal fun PdfExportException.PageFailureReason.userMessageRes(): Int = when (this) {
    PdfExportException.PageFailureReason.UNREADABLE -> R.string.pdf_error_page_unreadable
    PdfExportException.PageFailureReason.DECODE_FAILED -> R.string.pdf_error_page_decode
    PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE -> R.string.pdf_error_page_invalid_size
    PdfExportException.PageFailureReason.OUT_OF_MEMORY -> R.string.pdf_error_page_out_of_memory
    PdfExportException.PageFailureReason.PDF_WRITE_FAILED -> R.string.pdf_error_page_write
}
