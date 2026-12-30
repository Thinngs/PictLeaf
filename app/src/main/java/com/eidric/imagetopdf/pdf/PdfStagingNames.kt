package com.eidric.imagetopdf.pdf

/**
 * File-system names used by the PDF export staging flow.
 *
 * Kept free of Android and PDFBox types so the cache and naming logic can be
 * verified on a plain JVM.
 */
internal object PdfStagingNames {

    /** Directory directly below the app cache directory. */
    const val EXPORTS_DIRECTORY_NAME = "exports"

    /** Prefix of a unique PDF path reserved for one export. */
    const val EXPORT_FILE_PREFIX = "imagetopdf-"

    /** Suffix of a unique PDF path reserved for one export. */
    const val EXPORT_FILE_SUFFIX = ".pdf"

    /** Suffix of the partial file written by [PdfExporter] before it commits. */
    const val EXPORTER_TEMP_SUFFIX = ".part"
}
