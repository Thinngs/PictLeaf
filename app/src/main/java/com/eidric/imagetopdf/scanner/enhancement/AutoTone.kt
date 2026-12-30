package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Robust description of a page's tone distribution, derived from a 256-bin
 * luminance histogram. All values are in 0..255.
 */
data class ToneStatistics(
    val pixelCount: Int,
    val meanLuma: Float,
    val stdDevLuma: Float,
    /** Bright reference: the luminance at [AutoToneParams.paperPercentile]. */
    val paperLevel: Int,
    /** Dark reference: the luminance at [AutoToneParams.inkPercentile]. */
    val inkLevel: Int
) {
    /** Paper-to-ink separation; never negative because paperPercentile > inkPercentile. */
    val contrast: Int get() = paperLevel - inkLevel
}

/**
 * Everything the pixel mapper needs for automatic tone mapping: the measured
 * statistics, the derived curve and the parameters that produced it.
 */
class ToneMappingContext(
    val statistics: ToneStatistics,
    val curve: ToneCurve,
    val params: AutoToneParams
)

/**
 * Histogram based automatic tone analysis.
 *
 * The analysis is deliberately percentile based instead of mean/standard
 * deviation based: a small stamp, a photo on the page or a dark scanner border
 * must not decide the tone curve. The 90th percentile tracks the paper even
 * when a page is half covered by an illustration, and the 0.1th percentile
 * tracks the ink even for 0.5 % ink coverage.
 */
object AutoTone {

    /**
     * Analyses [histogram] (256 bins, sum == [pixelCount]) and derives the tone
     * curve. Pure arithmetic, no bitmap involved.
     */
    fun analyze(
        histogram: IntArray,
        pixelCount: Int,
        params: AutoToneParams = AutoToneParams.DEFAULT
    ): ToneMappingContext {
        require(histogram.size == ToneCurve.LEVELS) {
            "Expected a ${ToneCurve.LEVELS}-bin histogram, got ${histogram.size} bins."
        }
        require(pixelCount > 0) { "The image must contain at least one pixel." }
        var counted = 0L
        for (bin in histogram) counted += bin
        require(counted == pixelCount.toLong()) {
            "The histogram holds $counted pixels but $pixelCount were declared."
        }

        val paperLevel = percentile(histogram, pixelCount, params.paperPercentile)
        val inkLevel = percentile(histogram, pixelCount, params.inkPercentile)

        var sum = 0.0
        var sumOfSquares = 0.0
        for (level in 0 until ToneCurve.LEVELS) {
            val count = histogram[level]
            if (count == 0) continue
            sum += level.toDouble() * count
            sumOfSquares += level.toDouble() * level * count
        }
        val mean = sum / pixelCount
        val variance = (sumOfSquares / pixelCount - mean * mean).coerceAtLeast(0.0)

        val statistics = ToneStatistics(
            pixelCount = pixelCount,
            meanLuma = mean.toFloat(),
            stdDevLuma = sqrt(variance).toFloat(),
            paperLevel = paperLevel,
            inkLevel = inkLevel
        )
        return contextFor(statistics, params)
    }

    /**
     * Rebinds already measured [statistics] to [params].
     *
     * The tone curve depends only on the stored reference levels
     * (`inkLevel`/`paperLevel`) and the parameters, never on the resolution of
     * the image it was measured on. Rebuilding the context from a stored
     * [ToneStatistics] is therefore exactly equivalent to re-running [analyze] on
     * the original pixels, and it is how the scanner keeps the preview and the
     * PDF export on the same tone mapping (S3): the statistics are measured once,
     * stored in the page spec, and reused for every render.
     */
    fun contextFor(
        statistics: ToneStatistics,
        params: AutoToneParams = AutoToneParams.DEFAULT
    ): ToneMappingContext {
        require(statistics.pixelCount > 0) {
            "Tone statistics need at least one pixel, had ${statistics.pixelCount}."
        }
        require(statistics.inkLevel in 0..255 && statistics.paperLevel in 0..255) {
            "Tone reference levels must be in 0..255, were ink=${statistics.inkLevel} " +
                "and paper=${statistics.paperLevel}."
        }
        require(statistics.inkLevel <= statistics.paperLevel) {
            "The ink level (${statistics.inkLevel}) must not exceed the paper level " +
                "(${statistics.paperLevel})."
        }
        val curve = ToneCurve.build(
            inkLevel = statistics.inkLevel,
            paperLevel = statistics.paperLevel,
            targetPaperLevel = params.targetPaperLevel,
            maxGain = params.maxGain,
            strength = params.strength
        )
        return ToneMappingContext(statistics, curve, params)
    }

    /**
     * Measures an ARGB page without enhancing it.
     *
     * This is the "measure once" entry point of the scanner: the pipeline calls
     * it on the rectified page, stores the resulting [ToneStatistics] in the page
     * spec, and every later preview/export render feeds those statistics back
     * into the engine. The luminance conversion is identical to
     * `ScanEnhancementEngine.fillLuminance`; `ToneStatisticsReuseTest` asserts
     * that both paths report the same statistics for the same pixels.
     */
    internal fun measureStrips(
        width: Int,
        height: Int,
        params: AutoToneParams,
        read: (buffer: IntArray, firstRow: Int, rowCount: Int) -> Unit
    ): ToneStatistics {
        // Keep one 64-row buffer even when measuring a 2560 px square page.
        require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE)
        val rows = minOf(64, height)
        val buffer = IntArray(width * rows)
        val histogram = IntArray(ToneCurve.LEVELS)
        for (y in 0 until height step rows) {
            val count = minOf(rows, height - y)
            read(buffer, y, count)
            for (i in 0 until count * width) histogram[lumaOf(buffer[i])]++
        }
        return analyze(histogram, width * height, params).statistics
    }

    fun analyzeArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        params: AutoToneParams = AutoToneParams.DEFAULT
    ): ToneMappingContext {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(argb.size == width * height) {
            "Expected ${width * height} pixels, got ${argb.size}."
        }
        val histogram = IntArray(ToneCurve.LEVELS)
        for (color in argb) {
            histogram[lumaOf(color)]++
        }
        return analyze(histogram, argb.size, params)
    }

    /**
     * Rec.601 luma of one non-premultiplied ARGB pixel, composited on white
     * first so transparent pixels are lifted like paper instead of turning black.
     *
     * `Y = (299 R + 587 G + 114 B + 500) / 1000` on gamma encoded sRGB: exactly
     * the integer formula `ScanEnhancementEngine.fillLuminance` uses, so a
     * measurement taken here and one taken inside the engine agree bit for bit.
     */
    fun lumaOf(color: Int): Int {
        var red = (color ushr 16) and 0xFF
        var green = (color ushr 8) and 0xFF
        var blue = color and 0xFF
        val alpha = (color ushr 24) and 0xFF
        if (alpha != 255) {
            red = (red * alpha + 255 * (255 - alpha) + 127) / 255
            green = (green * alpha + 255 * (255 - alpha) + 127) / 255
            blue = (blue * alpha + 255 * (255 - alpha) + 127) / 255
        }
        return (299 * red + 587 * green + 114 * blue + 500) / 1000
    }

    /**
     * The luminance level at [fraction] of the pixel population (nearest-rank
     * percentile). `fraction` is clamped into (0, 1).
     */
    fun percentile(histogram: IntArray, pixelCount: Int, fraction: Float): Int {
        require(histogram.size == ToneCurve.LEVELS) {
            "Expected a ${ToneCurve.LEVELS}-bin histogram, got ${histogram.size} bins."
        }
        require(pixelCount > 0) { "The image must contain at least one pixel." }
        val target = ceil(fraction.coerceIn(0f, 1f) * pixelCount).toInt()
            .coerceIn(1, pixelCount)
        var cumulative = 0
        for (level in 0 until ToneCurve.LEVELS) {
            cumulative += histogram[level]
            if (cumulative >= target) return level
        }
        return ToneCurve.LEVELS - 1
    }

    /**
     * Builds the histogram of a luminance plane. The production engine fills the
     * histogram while converting ARGB, so this helper is mainly used by tests
     * and by other callers that already hold a luminance plane.
     */
    fun histogramOf(luma: ByteArray, width: Int, height: Int): IntArray {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(luma.size == width * height) {
            "Expected ${width * height} luminance samples, got ${luma.size}."
        }
        val histogram = IntArray(ToneCurve.LEVELS)
        for (value in luma) {
            histogram[value.toInt() and 0xFF]++
        }
        return histogram
    }
}
