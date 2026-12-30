package com.eidric.imagetopdf.pdf

import kotlin.math.abs
import kotlin.math.max

/**
 * Converts processed image dimensions into PDF page dimensions.
 *
 * PDF coordinates are expressed in points (1 point = 1/72 inch). Page sizes are
 * derived from a fixed reference resolution, so the physical page size is
 * meaningful while the aspect ratio of the processed image is preserved exactly.
 *
 * This object has no Android dependencies and can therefore be tested on the
 * host JVM.
 */
object PageGeometry {

    /** Number of PDF points in one inch. */
    const val PDF_POINTS_PER_INCH: Double = 72.0

    /**
     * Reference resolution used to translate pixels into PDF points. It only
     * defines the physical page size; it never causes an additional image
     * resize.
     */
    const val DEFAULT_REFERENCE_DPI: Int = 150

    /**
     * Relative tolerance used when comparing two aspect ratios. Float rounding
     * of page dimensions and integer rounding of pixel dimensions make an exact
     * comparison unreliable.
     */
    const val ASPECT_RATIO_TOLERANCE: Double = 0.001

    /**
     * Size of a PDF page in points. Both dimensions are guaranteed to be finite
     * and strictly positive so a page can never be created with a zero or
     * negative MediaBox.
     */
    data class PageSize(
        val widthPoints: Float,
        val heightPoints: Float
    ) {
        init {
            require(widthPoints.isFinite() && widthPoints > 0f) {
                "Page width must be positive and finite, was $widthPoints."
            }
            require(heightPoints.isFinite() && heightPoints > 0f) {
                "Page height must be positive and finite, was $heightPoints."
            }
        }

        val aspectRatio: Double
            get() = widthPoints.toDouble() / heightPoints.toDouble()

        val isLandscape: Boolean
            get() = widthPoints > heightPoints

        val isPortrait: Boolean
            get() = widthPoints < heightPoints
    }

    /**
     * Computes the page size for an image of [imageWidthPx] x [imageHeightPx]
     * pixels.
     *
     * The returned aspect ratio always follows the supplied pixel dimensions.
     * An image that is wider than it is tall produces a landscape page, a taller
     * image produces a portrait page and a square image produces a square page.
     *
     * @throws IllegalArgumentException if a dimension is not strictly positive
     * or [referenceDpi] is not strictly positive.
     */
    fun pageSizeFor(
        imageWidthPx: Int,
        imageHeightPx: Int,
        referenceDpi: Int = DEFAULT_REFERENCE_DPI
    ): PageSize {
        require(imageWidthPx > 0) {
            "Image width must be positive, was $imageWidthPx."
        }
        require(imageHeightPx > 0) {
            "Image height must be positive, was $imageHeightPx."
        }
        require(referenceDpi > 0) {
            "Reference DPI must be positive, was $referenceDpi."
        }

        val pointsPerPixel = PDF_POINTS_PER_INCH / referenceDpi.toDouble()
        val width = imageWidthPx * pointsPerPixel
        val height = imageHeightPx * pointsPerPixel
        return PageSize(width.toFloat(), height.toFloat())
    }

    /**
     * Checks that [size] describes the same aspect ratio as an image of
     * [imageWidthPx] x [imageHeightPx] pixels.
     *
     * [tolerance] is relative to the expected aspect ratio (with an absolute
     * floor of 0.001 for ratios below 1), so very wide or very tall images are
     * not rejected because of float rounding in the page dimensions.
     */
    fun matchesImageAspect(
        size: PageSize,
        imageWidthPx: Int,
        imageHeightPx: Int,
        tolerance: Double = ASPECT_RATIO_TOLERANCE
    ): Boolean {
        require(imageWidthPx > 0 && imageHeightPx > 0) {
            "Image dimensions must be positive, were ${imageWidthPx}x$imageHeightPx."
        }
        require(tolerance >= 0.0) { "Tolerance must not be negative, was $tolerance." }

        val imageAspectRatio = imageWidthPx.toDouble() / imageHeightPx.toDouble()
        val allowedDifference = tolerance * max(1.0, abs(imageAspectRatio))
        return abs(size.aspectRatio - imageAspectRatio) <= allowedDifference
    }
}
