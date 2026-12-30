package com.eidric.imagetopdf.scanner.transform

import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure geometry for the perspective correction step.
 *
 * Keeping the size arithmetic here (instead of inside the Android renderer)
 * makes it testable on the host JVM: the output pixel size, landscape/portrait
 * behaviour and the 3000 px cap can all be verified without a device.
 *
 * The output size is derived from the **longest** of each pair of opposite
 * sides. Using the longest side never drops source pixels at the far edge of a
 * perspective-distorted page; the extra few pixels are filled by interpolation
 * and, where the bilinear filter reads outside the quad, by the white canvas
 * background.
 */
object PerspectiveGeometry {

    /** Default maximum length of the output's longer edge. */
    const val DEFAULT_MAX_OUTPUT_EDGE_PX: Int = 3000

    /** Smallest accepted maximum output edge. */
    const val MIN_MAX_OUTPUT_EDGE_PX: Int = 64

    /**
     * Below this source edge length (in pixels) the perspective matrix is not
     * numerically meaningful and the transformer refuses to render.
     */
    const val MIN_SOURCE_EDGE_PX: Float = 1f

    /** Below this source area (in square pixels) the transform is refused. */
    const val MIN_SOURCE_AREA_PX: Float = 2f

    data class OutputSize(val width: Int, val height: Int) {
        init {
            require(width > 0) { "Output width must be positive, was $width." }
            require(height > 0) { "Output height must be positive, was $height." }
        }

        val longEdge: Int get() = max(width, height)
        val aspectRatio: Double get() = width.toDouble() / height.toDouble()
        val isLandscape: Boolean get() = width > height
        val isPortrait: Boolean get() = height > width
    }

    /**
     * Computes the pixel size of the corrected page.
     *
     * No aspect ratio is assumed: the result comes only from the detected quad's
     * side lengths, so a square, A4, receipt or wide panorama document all keep
     * their own proportion. The longer edge is capped at [maxOutputEdgePx].
     */
    fun outputSizeFor(
        quad: ScanQuad,
        sourceWidthPx: Int,
        sourceHeightPx: Int,
        maxOutputEdgePx: Int = DEFAULT_MAX_OUTPUT_EDGE_PX
    ): OutputSize {
        require(sourceWidthPx > 0 && sourceHeightPx > 0) {
            "Source dimensions must be positive, were ${sourceWidthPx}x$sourceHeightPx."
        }
        require(maxOutputEdgePx >= MIN_MAX_OUTPUT_EDGE_PX) {
            "Maximum output edge must be at least $MIN_MAX_OUTPUT_EDGE_PX, was $maxOutputEdgePx."
        }

        val edges = quad.edgeLengthsPx(sourceWidthPx, sourceHeightPx)
        // Edges are ordered top, right, bottom, left.
        val width = ceil(max(edges[0], edges[2])).toInt().coerceAtLeast(1)
        val height = ceil(max(edges[1], edges[3])).toInt().coerceAtLeast(1)
        return capToMaximum(width, height, maxOutputEdgePx)
    }

    /** Source corners as the flat `[x0, y0, x1, y1, ...]` array Matrix expects. */
    fun sourcePointArray(
        quad: ScanQuad,
        sourceWidthPx: Int,
        sourceHeightPx: Int
    ): FloatArray {
        val corners = quad.toPixelCorners(sourceWidthPx, sourceHeightPx)
        return flatPoints(corners)
    }

    /** Destination corners of the corrected rectangle. */
    fun destinationPointArray(size: OutputSize): FloatArray = floatArrayOf(
        0f, 0f,
        size.width.toFloat(), 0f,
        size.width.toFloat(), size.height.toFloat(),
        0f, size.height.toFloat()
    )

    /** Shortest source side in pixels; used to reject degenerate transforms. */
    fun shortestSourceEdgePx(
        quad: ScanQuad,
        sourceWidthPx: Int,
        sourceHeightPx: Int
    ): Float = quad.minEdgeLengthPx(sourceWidthPx, sourceHeightPx)

    /** Source quad area in square pixels. */
    fun sourceAreaPx(
        quad: ScanQuad,
        sourceWidthPx: Int,
        sourceHeightPx: Int
    ): Float = quad.areaPx(sourceWidthPx, sourceHeightPx)

    private fun capToMaximum(width: Int, height: Int, maxEdge: Int): OutputSize {
        if (width <= maxEdge && height <= maxEdge) {
            return OutputSize(width, height)
        }
        return if (width >= height) {
            val scaledHeight = max(
                1,
                (height.toDouble() * maxEdge.toDouble() / width.toDouble()).roundToInt()
            )
            OutputSize(maxEdge, scaledHeight)
        } else {
            val scaledWidth = max(
                1,
                (width.toDouble() * maxEdge.toDouble() / height.toDouble()).roundToInt()
            )
            OutputSize(scaledWidth, maxEdge)
        }
    }

    private fun flatPoints(points: List<ScanPoint>): FloatArray {
        val result = FloatArray(points.size * 2)
        points.forEachIndexed { index, point ->
            result[index * 2] = point.x
            result[index * 2 + 1] = point.y
        }
        return result
    }
}
