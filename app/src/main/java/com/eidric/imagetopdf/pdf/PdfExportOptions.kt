package com.eidric.imagetopdf.pdf

/**
 * Tuning parameters for [PdfExporter].
 *
 * The defaults are the values required for the normal export flow: JPEG quality
 * 85, images limited to a 3000 px long edge and PDF page dimensions based on
 * 150 DPI.
 *
 * @property jpegQuality Quality passed to the JPEG encoder, in the inclusive
 * range 0..1. This is an encoder setting, not a target file size.
 * @property maxImageEdgePx Maximum length of the long edge of a processed image.
 * Smaller images are never upscaled.
 * @property referenceDpi Resolution used to translate processed pixels into PDF
 * points. It does not resize the image.
 */
data class PdfExportOptions(
    val jpegQuality: Float = DEFAULT_JPEG_QUALITY,
    val maxImageEdgePx: Int = DEFAULT_MAX_IMAGE_EDGE_PX,
    val referenceDpi: Int = PageGeometry.DEFAULT_REFERENCE_DPI
) {
    init {
        require(jpegQuality.isFinite() && jpegQuality in 0f..1f) {
            "JPEG quality must be within 0..1, was $jpegQuality."
        }
        require(maxImageEdgePx > 0) {
            "Maximum image edge must be positive, was $maxImageEdgePx."
        }
        require(referenceDpi > 0) {
            "Reference DPI must be positive, was $referenceDpi."
        }
    }

    companion object {
        /** JPEG quality 85, as required by the product specification. */
        const val DEFAULT_JPEG_QUALITY: Float = 0.85f

        /** Long-edge limit for decoded images (approximately 3000 px). */
        const val DEFAULT_MAX_IMAGE_EDGE_PX: Int = 3000
    }
}
