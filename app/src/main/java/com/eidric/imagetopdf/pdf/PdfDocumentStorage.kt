package com.eidric.imagetopdf.pdf

import com.tom_roush.pdfbox.io.MemoryUsageSetting
import java.io.File
import java.util.UUID

/**
 * PDFBox storage configuration for one export.
 *
 * PDFBox keeps the PDF object graph and all embedded streams in scratch
 * storage. The default [com.tom_roush.pdfbox.pdmodel.PDDocument] constructor
 * uses unlimited main memory, so a document with many images retains every
 * JPEG byte stream until it is closed. Mixed mode caps the main-memory part and
 * spills the remaining pages to an app-private scratch file.
 *
 * This object is deliberately free of Android dependencies so the configuration
 * can be verified by host unit tests.
 */
internal object PdfDocumentStorage {

    /** Main-memory ceiling passed to PDFBox; excess PDF pages go to disk. */
    const val MAIN_MEMORY_LIMIT_BYTES: Long = 32L * 1024L * 1024L

    /** Prefix of the per-export scratch directory created under `cacheDir`. */
    const val SCRATCH_DIR_PREFIX: String = "pdfbox-scratch-"

    /**
     * Creates a unique, not yet created scratch directory below [cacheDir].
     * The caller is responsible for creating it before constructing
     * [com.tom_roush.pdfbox.pdmodel.PDDocument].
     */
    fun newScratchDirectory(cacheDir: File): File =
        File(cacheDir, "$SCRATCH_DIR_PREFIX${UUID.randomUUID()}")

    /**
     * PDFBox must use mixed memory/disk mode and must put scratch files in
     * [scratchDir]. The directory must exist and be writable before this setting
     * is passed to PDDocument; otherwise PDFBox falls back to main-memory-only.
     */
    fun memorySetting(scratchDir: File): MemoryUsageSetting =
        MemoryUsageSetting
            .setupMixed(MAIN_MEMORY_LIMIT_BYTES)
            .setTempDir(scratchDir)
}
