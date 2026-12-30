package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.roundToInt

/**
 * Lightweight unsharp mask on a single luminance plane.
 *
 * `out(x, y) = clamp(y + amount * (y - blur(y)))`
 *
 * where `blur` is the separable 1-2-1 binomial kernel:
 *
 * `blur = Bx * By`, `B = [1, 2, 1] / 4`
 *
 * The kernel has a radius of one pixel and a standard deviation of ~0.7 px,
 * which sharpens text edges without the wide bright/dark halos of a large
 * Gaussian unsharp mask. Sharpening only the luminance channel avoids colored
 * fringes on JPEG-compressed text.
 *
 * The input plane is never modified: the result is a new array. With
 * `amount == 0` the copy is bit-identical to the input, so a disabled sharpen
 * cannot change a single pixel (verified by a test).
 *
 * Memory: one `ByteArray` (1 byte/px) plus three horizontal row buffers
 * (30 KB at 2560 px). Rows are written only when visited and the horizontal
 * pass reads the untouched input plane, so the output is exact.
 */
object SharpenFilter {

    /**
     * @param luma source luminance plane, read only.
     * @param amount strength in 0..[SharpenParams.MAX_AMOUNT].
     * @return a new plane with the unsharp mask applied.
     */
    fun apply(
        luma: ByteArray,
        width: Int,
        height: Int,
        amount: Float,
        checkpoint: (() -> Unit)? = null
    ): ByteArray {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(luma.size == width * height) {
            "Expected ${width * height} luminance samples, got ${luma.size}."
        }
        require(amount in 0f..SharpenParams.MAX_AMOUNT) {
            "Sharpen amount must be in 0..${SharpenParams.MAX_AMOUNT}, was $amount."
        }
        val output = luma.copyOf()
        if (amount == 0f) return output
        if (width < 3 || height < 3) return output

        // Horizontal 1-2-1 passes for the rows above, at and below the current
        // row. The buffers are rotated instead of reallocated.
        var above = IntArray(width)
        var centre = IntArray(width)
        var below = IntArray(width)
        horizontalRow(luma, 0, width, above)
        horizontalRow(luma, 0, width, centre)
        horizontalRow(luma, minOf(1, height - 1) * width, width, below)

        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x3F) == 0) checkpoint()
            val row = y * width
            for (x in 0 until width) {
                val original = luma[row + x].toInt() and 0xFF
                // `above`, `centre` and `below` are already horizontally
                // blurred, so the vertical 1-2-1 combination divides by 4.
                val blurred = (above[x] + 2 * centre[x] + below[x] + 2) shr 2
                val sharpened = original + ((original - blurred) * amount).roundToInt()
                output[row + x] = sharpened.coerceIn(0, 255).toByte()
            }
            if (y == height - 1) break
            val recycled = above
            above = centre
            centre = below
            below = recycled
            horizontalRow(luma, minOf(y + 2, height - 1) * width, width, below)
        }
        return output
    }

    /** `[1, 2, 1] / 4` horizontal pass for one row, with edge clamping. */
    private fun horizontalRow(
        luma: ByteArray,
        offset: Int,
        width: Int,
        output: IntArray
    ) {
        if (width == 1) {
            output[0] = luma[offset].toInt() and 0xFF
            return
        }
        val first = luma[offset].toInt() and 0xFF
        val second = luma[offset + 1].toInt() and 0xFF
        output[0] = (3 * first + second + 2) shr 2
        for (x in 1 until width - 1) {
            val left = luma[offset + x - 1].toInt() and 0xFF
            val centre = luma[offset + x].toInt() and 0xFF
            val right = luma[offset + x + 1].toInt() and 0xFF
            output[x] = (left + 2 * centre + right + 2) shr 2
        }
        val beforeLast = luma[offset + width - 2].toInt() and 0xFF
        val last = luma[offset + width - 1].toInt() and 0xFF
        output[width - 1] = (beforeLast + 3 * last + 2) shr 2
    }
}
