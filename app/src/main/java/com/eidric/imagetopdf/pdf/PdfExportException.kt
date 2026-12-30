package com.eidric.imagetopdf.pdf

import android.net.Uri
import java.io.File

/**
 * Failure raised by [PdfExporter].
 *
 * Exporting never skips a broken image silently: as soon as one page cannot be
 * produced, the export stops and one of these exceptions is thrown. Temporary
 * PDF files are removed and an existing output file is left untouched.
 */
sealed class PdfExportException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause) {

    /** The caller supplied no images, so no page could be created. */
    class EmptyImageList : PdfExportException(
        "Cannot create a PDF without images."
    )

    /**
     * The output file could not be created or written.
     *
     * @property outputFile absolute file the exporter tried to write.
     */
    class OutputFileFailure(
        val outputFile: File,
        cause: Throwable? = null
    ) : PdfExportException(
        "Unable to write the PDF to ${outputFile.absolutePath}.",
        cause
    )

    /** The process ran out of memory outside a single page operation. */
    class OutOfMemory(
        cause: OutOfMemoryError
    ) : PdfExportException(
        "Not enough memory to create the PDF.",
        cause
    )

    /**
     * PDFBox's scratch directory could not be created or used. Without a usable
     * scratch directory PDFBox would silently fall back to main-memory-only, so
     * the export is stopped instead.
     */
    class ScratchStorageFailure(
        cause: Throwable? = null
    ) : PdfExportException(
        "Unable to create temporary storage for the PDF export.",
        cause
    )

    /**
     * One image could not be turned into a PDF page.
     *
     * @property pageIndex zero-based position in the input list.
     * @property uri image that failed.
     * @property reason machine-readable failure category.
     */
    class PageFailed(
        val pageIndex: Int,
        val uri: Uri,
        val reason: PageFailureReason,
        detail: String,
        cause: Throwable? = null
    ) : PdfExportException(
        "Failed to add page ${pageIndex + 1} ($uri): $detail",
        cause
    ) {
        /** One-based page number suitable for user-facing messages. */
        val pageNumber: Int
            get() = pageIndex + 1
    }

    /** Categories of per-image failures. */
    enum class PageFailureReason {
        /** The URI can no longer be opened (permission lost, file moved or deleted). */
        UNREADABLE,

        /** The provider returned data that the platform cannot decode as an image. */
        DECODE_FAILED,

        /** The decoded image or its page dimensions are not usable. */
        INVALID_IMAGE_SIZE,

        /** Not enough memory to decode or encode this page. */
        OUT_OF_MEMORY,

        /** PDFBox failed while encoding or writing this page. */
        PDF_WRITE_FAILED
    }
}
