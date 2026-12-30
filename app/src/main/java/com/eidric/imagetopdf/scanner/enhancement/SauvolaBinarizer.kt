package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Why BLACK_AND_WHITE gave up and returned a grayscale page instead.
 *
 * Every reason is a *document assumption* failure. The binarizer never guesses
 * a polarity and never invents content: when the page is not a bright sheet
 * with dark ink, the grayscale scan keeps every bit of the original.
 */
enum class BinarizationFallbackReason {
    /** The paper reference is too dark: a night photo, a screen, an all-black page. */
    TOO_DARK,

    /** The bright pixels are strongly tinted: a colored background, not white paper. */
    COLORED_BACKGROUND,

    /** Paper and ink are closer than the noise allows a reliable threshold. */
    TOO_LOW_CONTRAST,

    /** The result is majority black: a dark image or an inverted sheet. */
    TOO_MUCH_INK,

    /** There is no ink above the noise, only texture or a blank page. */
    NO_INK_FOUND
}

/**
 * Outcome of one binarization attempt.
 *
 * @param mask one byte per pixel: `1` = ink (black), `0` = paper (white).
 *   `null` when [fallbackReason] is set.
 * @param inkFraction share of black pixels in the result.
 * @param meanInkDepthPx mean distance below the local mean for the ink pixels;
 *   a small value means the "ink" barely separated from the paper.
 */
class BinarizationOutcome(
    val mask: ByteArray?,
    val fallbackReason: BinarizationFallbackReason?,
    val windowRadiusPx: Int,
    val noiseMarginPx: Float,
    val maxThresholdOffsetPx: Float,
    val deepInkLevel: Int,
    val inkFraction: Float,
    val meanInkDepthPx: Float,
    val despeckledPixels: Int
) {
    val applied: Boolean get() = mask != null
}

/**
 * Local adaptive binarization derived from Sauvola, with three scanner-specific
 * safeguards. The threshold is an offset below the local mean:
 *
 * ```
 * m(x, y) = mean of the (2r+1) x (2r+1) window
 * s(x, y) = standard deviation of the same window
 * d_raw  = k * m * (1 - s / R)              // Sauvola threshold deficit
 * d      = clamp(d_raw, d_noise, d_max)     // bounded offset
 * T      = m - d
 * ink    = y < T  or  y < deepInkLevel      // "below threshold is black"
 * ```
 *
 * ### Why the offset is bounded
 *
 * Classical Sauvola on a white page (m = 235, k = 0.2) puts T at ~188, i.e. a
 * 47-level offset. Any 20-40 level pencil stroke on that page is brighter than
 * 188 and would be *erased*. The lower bound `d_noise` keeps the threshold
 * outside the measured background noise; the upper bound `d_max` keeps it
 * inside light-ink contrast. Both bounds are page measurements, not magic
 * constants: `d_noise = base + sigma_scale * sigma_bg`, capped by
 * [BinarizationParams.noiseMarginCapPx]; `d_max = max(d_noise,
 * maxThresholdOffsetPx)`.
 *
 * ### Why the local standard deviation still matters
 *
 * The `s / R` term shrinks the offset in high-variance windows (dense text,
 * mixed ink and paper). There the local mean is already pulled down by the
 * strokes, so a smaller offset keeps strokes connected; the `d_noise` floor
 * stops it from collapsing onto the mean in a noisy window.
 *
 * ### Why a deep-ink floor exists
 *
 * A stamp or a thick dark bar can be larger than the window. Then the local
 * mean itself is dark, the local offset is applied to a dark reference and the
 * area would turn white. Pixels darker than
 * `max(deepInkMinimumLevel, paperLevel * deepInkRatio)` are unconditionally
 * ink. The floor is far below any plausible page shadow, so shadows are not
 * affected.
 *
 * ### Memory
 *
 * The window statistics use a sliding column-sum pair (`LongArray(width)` each)
 * and a per-row prefix pair, i.e. ~80 KB at 2560 px, plus the 1 byte/px mask.
 * Two full-size `Long` integral images would need `N * 8 * 2 = 105 MB` for a
 * 2560 x 2560 page; the sliding version needs ~6.6 MB. Every row is scanned
 * once in the vertical pass and once per output row for the horizontal prefix.
 *
 * Not used here (documented in the task): a global threshold, an automatic
 * polarity inversion, or a 4x4 block-standard-deviation noise gate.
 */
class SauvolaBinarizer(
    private val params: BinarizationParams = BinarizationParams.DEFAULT,
    private val guards: BinarizationGuards = BinarizationGuards.DEFAULT
) {

    /** Window radius in pixels for an image of this size. */
    fun windowRadiusPx(width: Int, height: Int): Int {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        if (params.windowRadiusPx > 0) return params.windowRadiusPx
        val derived = (min(width, height) * params.windowRadiusFraction).roundToInt()
        return derived.coerceIn(
            BinarizationParams.MIN_WINDOW_RADIUS_PX,
            BinarizationParams.MAX_WINDOW_RADIUS_PX
        )
    }

    /** `d_noise`: the minimum offset needed to stay outside the background noise. */
    fun noiseMargin(noiseSigma: Float): Float {
        require(noiseSigma >= 0f) { "Noise sigma must not be negative, was $noiseSigma." }
        val raw = params.noiseMarginBasePx + params.noiseMarginSigmaScale * noiseSigma
        return raw.coerceIn(
            params.noiseMarginBasePx.toFloat(),
            params.noiseMarginCapPx.toFloat()
        )
    }

    /** `d_max`: the deepest offset that still preserves light ink. */
    fun maxThresholdOffset(noiseSigma: Float): Float =
        max(noiseMargin(noiseSigma), params.maxThresholdOffsetPx.toFloat())

    /** Absolute ink floor, derived from the page's paper level. */
    fun deepInkLevel(paperLevel: Int): Int =
        max(params.deepInkMinimumLevel, (paperLevel * params.deepInkRatio).roundToInt())

    /**
     * Checks the document assumption *before* the expensive pass.
     *
     * @param paperChroma mean `max(R,G,B) - min(R,G,B)` of the paper pixels.
     */
    fun assess(
        paperLevel: Int,
        inkLevel: Int,
        noiseSigma: Float,
        paperChroma: Float
    ): BinarizationFallbackReason? {
        if (paperLevel < guards.minPaperLevel) return BinarizationFallbackReason.TOO_DARK
        if (paperChroma > guards.maxPaperChroma) {
            return BinarizationFallbackReason.COLORED_BACKGROUND
        }
        val margin = noiseMargin(noiseSigma)
        val requiredContrast = max(
            guards.minContrast.toFloat(),
            margin + guards.contrastSafetyPx
        )
        if (paperLevel - inkLevel < requiredContrast) {
            return BinarizationFallbackReason.TOO_LOW_CONTRAST
        }
        return null
    }

    /**
     * Binarizes one luminance plane.
     *
     * @param statistics histogram analysis of the same plane (paper/ink levels).
     * @param paperChroma mean chroma of the paper pixels, from the ARGB pass.
     * @param noiseSigma result of [NoiseEstimator.estimate] on the same plane.
     * @param checkpoint optional cancellation hook, called between rows.
     */
    fun binarize(
        luma: ByteArray,
        width: Int,
        height: Int,
        statistics: ToneStatistics,
        paperChroma: Float,
        noiseSigma: Float,
        checkpoint: (() -> Unit)? = null
    ): BinarizationOutcome {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(luma.size == width * height) {
            "Expected ${width * height} luminance samples, got ${luma.size}."
        }
        require(paperChroma >= 0f) { "Paper chroma must not be negative, was $paperChroma." }

        val radius = windowRadiusPx(width, height)
        val margin = noiseMargin(noiseSigma)
        val maxOffset = maxThresholdOffset(noiseSigma)
        val deepInk = deepInkLevel(statistics.paperLevel)

        fun fallback(reason: BinarizationFallbackReason) = BinarizationOutcome(
            mask = null,
            fallbackReason = reason,
            windowRadiusPx = radius,
            noiseMarginPx = margin,
            maxThresholdOffsetPx = maxOffset,
            deepInkLevel = deepInk,
            inkFraction = 0f,
            meanInkDepthPx = 0f,
            despeckledPixels = 0
        )

        assess(
            paperLevel = statistics.paperLevel,
            inkLevel = statistics.inkLevel,
            noiseSigma = noiseSigma,
            paperChroma = paperChroma
        )?.let { return fallback(it) }

        val mask = ByteArray(width * height)
        val columnSum = LongArray(width)
        val columnSquareSum = LongArray(width)
        val prefixSum = LongArray(width + 1)
        val prefixSquareSum = LongArray(width + 1)

        var inkPixels = 0
        var depthSum = 0.0

        fun addRow(y: Int) {
            val row = y * width
            for (x in 0 until width) {
                val value = luma[row + x].toInt() and 0xFF
                columnSum[x] += value.toLong()
                columnSquareSum[x] += value.toLong() * value
            }
        }

        fun removeRow(y: Int) {
            val row = y * width
            for (x in 0 until width) {
                val value = luma[row + x].toInt() and 0xFF
                columnSum[x] -= value.toLong()
                columnSquareSum[x] -= value.toLong() * value
            }
        }

        for (y in 0..min(radius, height - 1)) addRow(y)

        val deepLevel = deepInk.toFloat()
        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x1F) == 0) checkpoint()
            val from = max(0, y - radius)
            val to = min(height - 1, y + radius)
            val windowHeight = to - from + 1

            prefixSum[0] = 0L
            prefixSquareSum[0] = 0L
            for (x in 0 until width) {
                prefixSum[x + 1] = prefixSum[x] + columnSum[x]
                prefixSquareSum[x + 1] = prefixSquareSum[x] + columnSquareSum[x]
            }

            val row = y * width
            for (x in 0 until width) {
                val xFrom = max(0, x - radius)
                val xTo = min(width - 1, x + radius)
                val count = windowHeight * (xTo - xFrom + 1)
                val mean = (prefixSum[xTo + 1] - prefixSum[xFrom]).toFloat() / count
                val squareSum = prefixSquareSum[xTo + 1] - prefixSquareSum[xFrom]
                val variance = (squareSum.toDouble() / count -
                    mean.toDouble() * mean).coerceAtLeast(0.0)
                val stdDev = sqrt(variance).toFloat()
                val sauvolaOffset = params.k * mean * (1f - stdDev / params.dynamicRange)
                val offset = sauvolaOffset.coerceIn(margin, maxOffset)
                val threshold = max(mean - offset, deepLevel)

                val value = (luma[row + x].toInt() and 0xFF).toFloat()
                if (value < threshold) {
                    mask[row + x] = 1
                    inkPixels++
                    depthSum += max(0f, mean - value).toDouble()
                }
            }

            if (y - radius >= 0) removeRow(y - radius)
            if (y + radius + 1 < height) addRow(y + radius + 1)
        }

        var inkFraction = inkPixels.toFloat() / (width.toLong() * height)
        var meanInkDepth = if (inkPixels == 0) 0f else (depthSum / inkPixels).toFloat()

        if (inkFraction > guards.maxInkFraction) {
            return fallback(BinarizationFallbackReason.TOO_MUCH_INK)
        }
        if (inkFraction < guards.minInkEvidence && noiseSigma > guards.blankNoiseSigma) {
            return fallback(BinarizationFallbackReason.NO_INK_FOUND)
        }

        var despeckled = 0
        if (params.despeckle && noiseSigma >= params.despeckleMinNoiseSigma) {
            despeckled = removeIsolatedInk(mask, width, height, checkpoint)
            inkPixels -= despeckled
            inkFraction = inkPixels.toFloat() / (width.toLong() * height)
            if (inkFraction < guards.minInkEvidence && noiseSigma > guards.blankNoiseSigma) {
                return fallback(BinarizationFallbackReason.NO_INK_FOUND)
            }
        }
        if (inkPixels == 0) meanInkDepth = 0f

        return BinarizationOutcome(
            mask = mask,
            fallbackReason = null,
            windowRadiusPx = radius,
            noiseMarginPx = margin,
            maxThresholdOffsetPx = maxOffset,
            deepInkLevel = deepInk,
            inkFraction = inkFraction,
            meanInkDepthPx = meanInkDepth,
            despeckledPixels = despeckled
        )
    }

    /**
     * Removes ink pixels that have no ink neighbour at all. Real strokes are
     * connected, so an isolated pixel is either sensor noise or a JPEG artifact.
     * Single-pixel details with a neighbour (dots, thin lines) survive.
     *
     * The neighbour count is taken from the *original* mask rows held in three
     * rolling buffers, so removals never cascade.
     */
    private fun removeIsolatedInk(
        mask: ByteArray,
        width: Int,
        height: Int,
        checkpoint: (() -> Unit)?
    ): Int {
        if (width < 2 || height < 2) return 0
        var removed = 0
        var above = ByteArray(width)
        var centre = ByteArray(width)
        var below = ByteArray(width)
        mask.copyInto(centre, 0, 0, width)
        mask.copyInto(below, 0, width, 2 * width)

        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x1F) == 0) checkpoint()
            val row = y * width
            for (x in 0 until width) {
                if (centre[x].toInt() == 0) continue
                var neighbours = 0
                val xFrom = max(0, x - 1)
                val xTo = min(width - 1, x + 1)
                if (y > 0) {
                    for (nx in xFrom..xTo) {
                        if (above[nx].toInt() != 0) neighbours++
                    }
                }
                if (y + 1 < height) {
                    for (nx in xFrom..xTo) {
                        if (below[nx].toInt() != 0) neighbours++
                    }
                }
                for (nx in xFrom..xTo) {
                    if (nx != x && centre[nx].toInt() != 0) neighbours++
                }
                if (neighbours == 0) {
                    mask[row + x] = 0
                    removed++
                }
            }
            if (y == height - 1) break
            val recycled = above
            above = centre
            centre = below
            below = recycled
            val nextRow = min(y + 2, height - 1)
            mask.copyInto(below, 0, nextRow * width, (nextRow + 1) * width)
        }
        return removed
    }
}
