package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Quantitative image metrics used by the enhancement tests.
 *
 * Every metric is defined against the scene's ground-truth ink mask, so the
 * assertions measure the algorithm and not the test's expectation of it.
 */
internal object EnhancementMetrics {

    /** A pixel is "black" below this luminance. */
    const val BLACK_LEVEL: Int = 8

    /** A pixel is "white paper" above this luminance. */
    const val WHITE_LEVEL: Int = 247

    /** Pixels this close to ink are excluded from background statistics. */
    const val DEFAULT_HALO: Int = 2

    /** Rec.601 luma of an ARGB pixel, the scanner's single luminance definition. */
    fun luminance(pixel: Int): Int {
        val red = (pixel ushr 16) and 0xFF
        val green = (pixel ushr 8) and 0xFF
        val blue = pixel and 0xFF
        return (299 * red + 587 * green + 114 * blue + 500) / 1000
    }

    fun chroma(pixel: Int): Int {
        val red = (pixel ushr 16) and 0xFF
        val green = (pixel ushr 8) and 0xFF
        val blue = pixel and 0xFF
        return max(red, max(green, blue)) - min(red, min(green, blue))
    }

    fun isBlack(pixel: Int): Boolean = luminance(pixel) <= BLACK_LEVEL

    fun isWhite(pixel: Int): Boolean = luminance(pixel) >= WHITE_LEVEL

    fun allOpaque(pixels: IntArray): Boolean {
        for (pixel in pixels) {
            if ((pixel ushr 24) != 0xFF) return false
        }
        return true
    }

    /** Ink mask dilated by [radius], so edge ringing is not counted as paper. */
    fun dilatedInk(scene: Scene, radius: Int = DEFAULT_HALO): BooleanArray {
        val width = scene.width
        val height = scene.height
        val dilated = BooleanArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!scene.inkMask[y * width + x]) continue
                val fromY = max(0, y - radius)
                val toY = min(height - 1, y + radius)
                val fromX = max(0, x - radius)
                val toX = min(width - 1, x + radius)
                for (ny in fromY..toY) {
                    for (nx in fromX..toX) {
                        dilated[ny * width + nx] = true
                    }
                }
            }
        }
        return dilated
    }

    /** Share of ground-truth ink pixels that came out black. */
    fun binaryInkRetention(scene: Scene, output: IntArray): Float {
        var total = 0
        var kept = 0
        for (index in output.indices) {
            if (!scene.inkMask[index]) continue
            total++
            if (isBlack(output[index])) kept++
        }
        return if (total == 0) 1f else kept.toFloat() / total
    }

    /** Share of ground-truth ink pixels that came out black, for an arbitrary mask. */
    fun binaryRetentionOf(mask: BooleanArray, output: IntArray): Float {
        var total = 0
        var kept = 0
        for (index in output.indices) {
            if (!mask[index]) continue
            total++
            if (isBlack(output[index])) kept++
        }
        return if (total == 0) 1f else kept.toFloat() / total
    }

    /** Share of paper pixels (outside the ink halo) that stayed white. */
    fun binaryBackgroundWhiteRate(
        scene: Scene,
        output: IntArray,
        halo: Int = DEFAULT_HALO
    ): Float = backgroundRate(scene, output, halo, wantBlack = false)

    /** Share of paper pixels (outside the ink halo) that turned black. */
    fun binaryBackgroundBlackRate(
        scene: Scene,
        output: IntArray,
        halo: Int = DEFAULT_HALO
    ): Float = backgroundRate(scene, output, halo, wantBlack = true)

    private fun backgroundRate(
        scene: Scene,
        output: IntArray,
        halo: Int,
        wantBlack: Boolean
    ): Float {
        val dilated = dilatedInk(scene, halo)
        var total = 0
        var matching = 0
        for (index in output.indices) {
            if (scene.inkMask[index] || dilated[index]) continue
            total++
            val black = isBlack(output[index])
            if (black == wantBlack) matching++
        }
        return if (total == 0) 0f else matching.toFloat() / total
    }

    /** Mean luminance of the paper pixels of the output. */
    fun meanPaperLuminance(
        scene: Scene,
        output: IntArray,
        halo: Int = DEFAULT_HALO
    ): Float {
        val dilated = dilatedInk(scene, halo)
        var sum = 0L
        var total = 0
        for (index in output.indices) {
            if (scene.inkMask[index] || dilated[index]) continue
            sum += luminance(output[index])
            total++
        }
        return if (total == 0) 0f else sum.toFloat() / total
    }

    /** Mean luminance of the ground-truth ink pixels of the output. */
    fun meanInkLuminance(scene: Scene, output: IntArray): Float {
        var sum = 0L
        var total = 0
        for (index in output.indices) {
            if (!scene.inkMask[index]) continue
            sum += luminance(output[index])
            total++
        }
        return if (total == 0) 0f else sum.toFloat() / total
    }

    /** Mean absolute chroma change of the ink pixels, in chroma units. */
    fun meanInkChromaChange(scene: Scene, output: IntArray): Float {
        var sum = 0L
        var total = 0
        for (index in output.indices) {
            if (!scene.inkMask[index]) continue
            sum += abs(chroma(scene.pixels[index]) - chroma(output[index])).toLong()
            total++
        }
        return if (total == 0) 0f else sum.toFloat() / total
    }

    /** Mean chroma of the ink pixels of the output. */
    fun meanInkChroma(scene: Scene, output: IntArray): Float {
        var sum = 0L
        var total = 0
        for (index in output.indices) {
            if (!scene.inkMask[index]) continue
            sum += chroma(output[index]).toLong()
            total++
        }
        return if (total == 0) 0f else sum.toFloat() / total
    }

    /** Mean absolute luminance step between horizontal and vertical neighbours. */
    fun meanAbsoluteNeighbourDifference(pixels: IntArray, width: Int, height: Int): Double {
        var sum = 0.0
        var count = 0L
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width - 1) {
                sum += abs(luminance(pixels[row + x + 1]) - luminance(pixels[row + x]))
                count++
            }
        }
        for (y in 0 until height - 1) {
            val row = y * width
            for (x in 0 until width) {
                sum += abs(luminance(pixels[row + width + x]) - luminance(pixels[row + x]))
                count++
            }
        }
        return if (count == 0L) 0.0 else sum / count
    }

    fun meanLuminance(pixels: IntArray): Float {
        var sum = 0L
        for (pixel in pixels) sum += luminance(pixel)
        return sum.toFloat() / pixels.size
    }

    /** Maximum absolute neighbour difference; a cheap "edge contrast" probe. */
    fun maxAbsoluteNeighbourDifference(pixels: IntArray, width: Int, height: Int): Int {
        var maximum = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width - 1) {
                val difference = abs(luminance(pixels[row + x + 1]) - luminance(pixels[row + x]))
                if (difference > maximum) maximum = difference
            }
        }
        for (y in 0 until height - 1) {
            val row = y * width
            for (x in 0 until width) {
                val difference =
                    abs(luminance(pixels[row + width + x]) - luminance(pixels[row + x]))
                if (difference > maximum) maximum = difference
            }
        }
        return maximum
    }
}
