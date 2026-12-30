package com.eidric.imagetopdf.scanner.detection

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A single-channel image used by the detector.
 *
 * Values are luminance in the `0..255` range. Keeping detection input as a plain
 * `FloatArray` means the complete algorithm can run, and be tested, on the host
 * JVM; the Android layer only has to provide the pixels.
 */
class GrayImage(
    val width: Int,
    val height: Int,
    val luminance: FloatArray
) {
    init {
        require(width > 0) { "Image width must be positive, was $width." }
        require(height > 0) { "Image height must be positive, was $height." }
        require(luminance.size == width * height) {
            "Expected ${width * height} luminance values, got ${luminance.size}."
        }
    }

    val pixelCount: Int get() = width * height
    val diagonalPx: Float get() = kotlin.math.hypot(width.toFloat(), height.toFloat())

    operator fun get(x: Int, y: Int): Float = luminance[y * width + x]

    companion object {
        /**
         * Converts non-premultiplied ARGB pixels into luminance.
         *
         * Transparent pixels are composited on white first, matching the PDF
         * pipeline, so a transparent PNG is analysed the way it will be printed
         * instead of looking black.
         */
        fun fromArgb(width: Int, height: Int, argb: IntArray): GrayImage {
            require(width > 0 && height > 0) {
                "Image dimensions must be positive, were ${width}x$height."
            }
            require(argb.size == width * height) {
                "Expected ${width * height} ARGB pixels, got ${argb.size}."
            }
            val luminance = FloatArray(argb.size)
            for (index in argb.indices) {
                val color = argb[index]
                var red = (color ushr 16) and 0xFF
                var green = (color ushr 8) and 0xFF
                var blue = color and 0xFF
                val alpha = (color ushr 24) and 0xFF
                if (alpha != 255) {
                    // Composite on white: channel = channel * a + 255 * (1 - a).
                    red = (red * alpha + 255 * (255 - alpha) + 127) / 255
                    green = (green * alpha + 255 * (255 - alpha) + 127) / 255
                    blue = (blue * alpha + 255 * (255 - alpha) + 127) / 255
                }
                luminance[index] = 0.299f * red + 0.587f * green + 0.114f * blue
            }
            return GrayImage(width, height, luminance)
        }

        /** Wraps luminance values, copying them unless ownership is explicit. */
        fun fromLuminance(
            width: Int,
            height: Int,
            values: FloatArray,
            takeOwnership: Boolean = false
        ): GrayImage {
            val array = if (takeOwnership) values else values.copyOf()
            return GrayImage(width, height, array)
        }
    }
}

/** Integer image dimensions; both values are guaranteed to be positive. */
data class ImageSize(val width: Int, val height: Int) {
    init {
        require(width > 0) { "Image width must be positive, was $width." }
        require(height > 0) { "Image height must be positive, was $height." }
    }

    val longEdge: Int get() = max(width, height)
}

/**
 * Pure arithmetic for the analysis image size.
 *
 * Detection never inspects the full resolution: the long edge is capped at
 * [maxEdgePx] so a 48 MP photo does not turn into 48 million gradient
 * computations. The scale factor is uniform, so normalized coordinates remain
 * valid for the full-resolution image.
 */
object AnalysisImageSize {

    /** Default long-edge limit of the analysis image. */
    const val DEFAULT_MAX_EDGE_PX: Int = 1024

    fun forImage(
        width: Int,
        height: Int,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX
    ): ImageSize {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(maxEdgePx > 0) { "Maximum edge must be positive, was $maxEdgePx." }
        val longEdge = max(width, height)
        if (longEdge <= maxEdgePx) return ImageSize(width, height)

        val scale = maxEdgePx.toDouble() / longEdge.toDouble()
        return ImageSize(
            width = max(1, (width * scale).roundToInt()),
            height = max(1, (height * scale).roundToInt())
        )
    }
}
