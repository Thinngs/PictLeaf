package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Result of [NoiseEstimator.estimate].
 *
 * @param sigma estimated standard deviation of the background noise, in
 *   luminance levels.
 * @param medianAbsDifference median absolute difference between neighbouring
 *   pixels (the raw statistic; 0..255).
 * @param sampleCount number of neighbour pairs that were inspected.
 */
data class NoiseEstimate(
    val sigma: Float,
    val medianAbsDifference: Int,
    val sampleCount: Long
)

/**
 * Estimates the background noise level from high-frequency residuals.
 *
 * The architecture review rejected the earlier "median of 4x4 region
 * standard deviations" estimator: a 4x4 block that contains a single stroke has
 * a huge standard deviation, and a page with 1 % ink already has a *global*
 * luminance standard deviation of `255 * sqrt(0.01 * 0.99) ~= 25`, which says
 * nothing about sensor noise. Any statistic that averages squared deviations
 * mixes "there is text here" with "the sensor is noisy".
 *
 * This estimator instead uses the **median absolute difference between
 * neighbouring pixels**:
 *
 * `sigma = median(|I(p) - I(q)|) / (0.6745 * sqrt(2))`
 *
 * For i.i.d. noise the difference of two neighbours is Gaussian with standard
 * deviation `sqrt(2) * sigma`, and the median of `|N(0, sd)|` is
 * `0.6745 * sd`; solving gives the formula above. The estimator is robust
 * because:
 *
 * - a *uniform* stroke contributes two large differences (its two edges) and
 *   many zero differences (its interior); only the edges enter the statistic,
 * - text of any coverage below ~50 % of neighbour pairs cannot move a median,
 *   so a page with 0.5 %, 1 % or 5 % ink keeps its true noise estimate,
 * - slow illumination gradients produce differences of only a few levels, so
 *   uneven lighting is not mistaken for noise,
 * - paper texture is *reported* as noise, which is the desired behaviour: the
 *   binarizer must not amplify it into black dots.
 *
 * The estimator is O(pixels), allocation-free, and scans horizontally and
 * vertically so that it does not depend on the text orientation.
 */
object NoiseEstimator {

    /** Median of |N(0, 1)|. */
    private const val MEDIAN_OF_ABSOLUTE_NORMAL = 0.6745

    /** Neighbour differences are differences of two noise samples. */
    private const val DIFFERENCE_SCALE = 1.4142135623730951 // sqrt(2.0)

    fun estimate(luma: ByteArray, width: Int, height: Int): NoiseEstimate {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(luma.size == width * height) {
            "Expected ${width * height} luminance samples, got ${luma.size}."
        }

        // 0..255 is enough: a larger difference is an edge, not noise.
        val differences = IntArray(ToneCurve.LEVELS)
        var samples = 0L

        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width - 1) {
                val left = luma[row + x].toInt() and 0xFF
                val right = luma[row + x + 1].toInt() and 0xFF
                differences[abs(right - left)]++
                samples++
            }
        }
        for (y in 0 until height - 1) {
            val row = y * width
            for (x in 0 until width) {
                val top = luma[row + x].toInt() and 0xFF
                val bottom = luma[row + width + x].toInt() and 0xFF
                differences[abs(bottom - top)]++
                samples++
            }
        }

        if (samples == 0L) {
            return NoiseEstimate(sigma = 0f, medianAbsDifference = 0, sampleCount = 0L)
        }

        val median = medianOf(differences, samples)
        val sigma = (median / (MEDIAN_OF_ABSOLUTE_NORMAL * DIFFERENCE_SCALE)).toFloat()
        return NoiseEstimate(
            sigma = sigma,
            medianAbsDifference = median,
            sampleCount = samples
        )
    }

    private fun medianOf(histogram: IntArray, sampleCount: Long): Int {
        val target = (sampleCount + 1L) / 2L
        var cumulative = 0L
        for (value in histogram.indices) {
            cumulative += histogram[value]
            if (cumulative >= target) return value
        }
        return histogram.size - 1
    }
}
