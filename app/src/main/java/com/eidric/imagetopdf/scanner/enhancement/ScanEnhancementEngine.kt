package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.max
import kotlin.math.min

/**
 * Measurements taken while enhancing one page. All values are deterministic
 * functions of the input pixels and the settings.
 *
 * The scanner's ORIGINAL pass-through reuses stored tone and reports NaN
 * for both noise and chroma, because neither measurement runs in that case.
 *
 * @param paperChroma mean `max(R,G,B) - min(R,G,B)` of the paper pixels; only
 *   meaningful for [EnhancementMode.BLACK_AND_WHITE], where it feeds the
 *   "colored background" guard.
 * @param binary details of the binarization attempt, `null` for the other modes.
 */
data class EnhancementReport(
    val requestedMode: EnhancementMode,
    val appliedMode: EnhancementMode,
    val tone: ToneStatistics,
    val noiseSigma: Float,
    val paperChroma: Float,
    val binary: BinaryEnhancementReport?
)

/** Details of one BLACK_AND_WHITE attempt, including a grayscale fallback. */
data class BinaryEnhancementReport(
    val windowRadiusPx: Int,
    val noiseMarginPx: Float,
    val maxThresholdOffsetPx: Float,
    val deepInkLevel: Int,
    val inkFraction: Float,
    val meanInkDepthPx: Float,
    val despeckledPixels: Int,
    val fallbackReason: BinarizationFallbackReason?
)

/**
 * The enhanced pixels plus the report. The array is a fresh buffer owned by the
 * caller; every alpha byte is 255.
 */
class EnhancedFrame(
    val width: Int,
    val height: Int,
    val argb: IntArray,
    val report: EnhancementReport
) {
    init {
        require(width > 0 && height > 0) {
            "Enhanced frame dimensions must be positive, were ${width}x$height."
        }
        require(argb.size == width * height) {
            "Expected ${width * height} pixels, got ${argb.size}."
        }
    }
}

/**
 * Pure Kotlin scanner enhancement core.
 *
 * The engine works on an ARGB array, keeps every intermediate buffer as
 * `ByteArray`/`IntArray`, and never touches an Android Bitmap. That makes the
 * complete algorithm (including the binary noise behaviour) testable on the
 * host JVM; [ScanEnhancer] is the thin Bitmap adapter on top.
 *
 * ### Pipeline
 *
 * ```
 * ARGB --(composite alpha on white, Rec.601 luma, histogram)--> luma plane
 *      --(histogram percentiles)--> tone curve
 *      --(user brightness/contrast, optional)--> effective curve
 *      --(noise estimator)--> background sigma
 *      --(sharpen on luma, optional)--> mode mapper
 * ```
 *
 * The user brightness/contrast layer is [ToneCurve.adjusted]: a monotone lookup
 * table composed on top of the automatic curve. It is applied only in
 * AUTO_COLOR and GRAYSCALE; its neutral value (`0`, the default) returns the
 * automatic curve unchanged, so the S2 default output is bit-identical. The
 * binary black and white path does not use a curve at all, and its grayscale
 * fallback keeps the automatic curve so a hidden control cannot change a black
 * and white page.
 *
 * - ORIGINAL: no enhancement. The decoded pixels are copied (alpha composited
 *   on white so the page stays opaque); no tone curve, no grayscale conversion,
 *   no binarization and no sharpening are applied.
 * - AUTO_COLOR: tone curve on luminance, then a *uniform additive* channel
 *   shift. A uniform shift preserves hue and chroma exactly; the shift is
 *   limited by each pixel's channel headroom, so nothing clips and colors never
 *   become more saturated.
 * - GRAYSCALE: the same tone curve on the same luminance; output is exactly
 *   neutral (`R == G == B`).
 * - BLACK_AND_WHITE: [SauvolaBinarizer]; when its guards reject the input the
 *   engine emits the grayscale scan instead and reports the reason. Sharpening
 *   is skipped for binary output (it would amplify noise before thresholding
 *   and cannot change a two-level result).
 *
 * ### Memory at the 2560 px working edge (e.g. 1920 x 2560 = 4.9 Mpx)
 *
 * | buffer                    | size                     |
 * |---------------------------|--------------------------|
 * | luminance ByteArray       | 4.9 MB                   |
 * | histogram + chroma sums   | 3 KB                     |
 * | binarizer mask (B&W only) | 4.9 MB                   |
 * | sliding window buffers    | ~80 KB                   |
 * | output IntArray           | 19.7 MB                  |
 *
 * The caller-owned source `IntArray` (19.7 MB) is still alive while the output
 * is produced; the engine never allocates a second full-size Long integral
 * image (`N * 8 * 2` = 79 MB at this size). The peak is therefore about
 * 25-50 MB of transient Java heap, depending on the mode.
 *
 * The engine is stateless: repeated calls with the same settings produce
 * identical pixels, and no state is shared between pages.
 */
object ScanEnhancementEngine {

    /** Width of the paper-level band used by the chroma guard, in levels. */
    private const val PAPER_CHROMA_BAND = 8

    /** Rec.601 luma weight of red, in thousandths. */
    private const val LUMA_RED = 299

    /** Rec.601 luma weight of green, in thousandths. */
    private const val LUMA_GREEN = 587

    /** Rec.601 luma weight of blue, in thousandths. */
    private const val LUMA_BLUE = 114

    /**
     * Enhances one page.
     *
     * @param argb source pixels in non-premultiplied ARGB; not modified.
     * @param checkpoint optional cancellation hook, called every few rows.
     *   Exceptions (including `CancellationException`) propagate unchanged.
     * @param toneStatistics automatic tone statistics measured earlier on the
     *   same page, or `null` to derive them from [argb]. Supplying the stored
     *   statistics is what makes the preview and the final page identical even
     *   when they are rendered at different resolutions: the curve is rebuilt
     *   from the stored reference levels instead of being re-measured on a
     *   differently scaled image. The reference implementation is
     *   [AutoTone.contextFor]; a supplied value is not modified.
     * @return a new array with every alpha byte set to 255, plus the report.
     */
    fun enhance(
        argb: IntArray,
        width: Int,
        height: Int,
        settings: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT,
        checkpoint: (() -> Unit)? = null,
        toneStatistics: ToneStatistics? = null
    ): EnhancedFrame {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, were ${width}x$height."
        }
        require(argb.size == width * height) {
            "Expected ${width * height} pixels, got ${argb.size}."
        }

        val pixelCount = width * height
        val luma = ByteArray(pixelCount)
        val histogram = IntArray(ToneCurve.LEVELS)
        val chromaByLevel = LongArray(ToneCurve.LEVELS)
        fillLuminance(argb, luma, histogram, chromaByLevel, width, height, checkpoint)
        checkpoint?.invoke()

        val tone = if (toneStatistics == null) {
            AutoTone.analyze(histogram, pixelCount, settings.autoTone)
        } else {
            AutoTone.contextFor(toneStatistics, settings.autoTone)
        }
        val noise = NoiseEstimator.estimate(luma, width, height)
        val measuredPaperChroma = paperChroma(
            chromaByLevel = chromaByLevel,
            histogram = histogram,
            paperLevel = tone.statistics.paperLevel
        )

        // The user brightness/contrast layer is a tone mapping on top of the
        // automatic curve. It is applied in the two curve-based modes only: the
        // black and white binary path does not use a curve at all, and its
        // grayscale fallback deliberately keeps the automatic curve (the editor
        // exposes brightness/contrast for the color/grayscale modes only, so a
        // hidden slider must not change a black and white page).
        val effectiveCurve = when (settings.mode) {
            EnhancementMode.AUTO_COLOR,
            EnhancementMode.GRAYSCALE ->
                tone.curve.adjusted(settings.brightness, settings.contrast)

            EnhancementMode.BLACK_AND_WHITE,
            EnhancementMode.ORIGINAL -> tone.curve
        }

        return when (settings.mode) {
            EnhancementMode.ORIGINAL -> {
                val output = IntArray(pixelCount)
                copyOpaque(argb, output, width, height, checkpoint)
                EnhancedFrame(
                    width = width,
                    height = height,
                    argb = output,
                    report = baseReport(
                        settings,
                        EnhancementMode.ORIGINAL,
                        tone,
                        noise,
                        measuredPaperChroma
                    )
                )
            }

            EnhancementMode.AUTO_COLOR -> {
                val workingLuma = sharpenOrSame(luma, width, height, settings, checkpoint)
                val output = IntArray(pixelCount)
                mapColor(argb, luma, workingLuma, output, effectiveCurve, width, height, checkpoint)
                EnhancedFrame(
                    width = width,
                    height = height,
                    argb = output,
                    report = baseReport(
                        settings,
                        EnhancementMode.AUTO_COLOR,
                        tone,
                        noise,
                        measuredPaperChroma
                    )
                )
            }

            EnhancementMode.GRAYSCALE -> {
                val workingLuma = sharpenOrSame(luma, width, height, settings, checkpoint)
                val output = IntArray(pixelCount)
                mapGray(workingLuma, output, effectiveCurve, width, height, checkpoint)
                EnhancedFrame(
                    width = width,
                    height = height,
                    argb = output,
                    report = baseReport(
                        settings,
                        EnhancementMode.GRAYSCALE,
                        tone,
                        noise,
                        measuredPaperChroma
                    )
                )
            }

            EnhancementMode.BLACK_AND_WHITE -> enhanceBlackAndWhite(
                luma = luma,
                width = width,
                height = height,
                settings = settings,
                tone = tone,
                noiseSigma = noise.sigma,
                paperChroma = measuredPaperChroma,
                checkpoint = checkpoint
            )
        }
    }

    /**
     * ORIGINAL: copy the decoded pixels and only guarantee opaqueness.
     *
     * The scanner pipeline works on pages that are already composited on white,
     * but the enhancement engine is also used directly (tests, custom callers),
     * so translucent input is composited here exactly like the luminance pass
     * does. An opaque pixel is copied bit for bit, which is what makes ORIGINAL
     * "no enhancement": no tone curve, no channel change, no sharpening.
     */
    private fun copyOpaque(
        source: IntArray,
        output: IntArray,
        width: Int,
        height: Int,
        checkpoint: (() -> Unit)?
    ) {
        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x3F) == 0) checkpoint()
            val row = y * width
            for (x in 0 until width) {
                val color = source[row + x]
                val alpha = (color ushr 24) and 0xFF
                output[row + x] = if (alpha == 255) {
                    color
                } else {
                    composeOpaque(
                        compositeOnWhite((color ushr 16) and 0xFF, alpha),
                        compositeOnWhite((color ushr 8) and 0xFF, alpha),
                        compositeOnWhite(color and 0xFF, alpha)
                    )
                }
            }
        }
    }

    /** Alpha composites one channel on white, with the pipeline's rounding. */
    private fun compositeOnWhite(channel: Int, alpha: Int): Int =
        (channel * alpha + 255 * (255 - alpha) + 127) / 255

    /**
     * Sharpens for the non-binary modes. Black and white deliberately does not
     * sharpen before thresholding: the unsharp mask raises local contrast and
     * would amplify JPEG ringing into extra black pixels, while a two-level
     * result cannot show any post-sharpening detail.
     */
    private fun sharpenOrSame(
        luma: ByteArray,
        width: Int,
        height: Int,
        settings: ScanEnhancementSettings,
        checkpoint: (() -> Unit)?
    ): ByteArray = if (settings.sharpen.enabled) {
        SharpenFilter.apply(luma, width, height, settings.sharpen.amount, checkpoint)
    } else {
        luma
    }

    private fun enhanceBlackAndWhite(
        luma: ByteArray,
        width: Int,
        height: Int,
        settings: ScanEnhancementSettings,
        tone: ToneMappingContext,
        noiseSigma: Float,
        paperChroma: Float,
        checkpoint: (() -> Unit)?
    ): EnhancedFrame {
        val binarizer = SauvolaBinarizer(settings.binarization, settings.binarizationGuards)
        val outcome = binarizer.binarize(
            luma = luma,
            width = width,
            height = height,
            statistics = tone.statistics,
            paperChroma = paperChroma,
            noiseSigma = noiseSigma,
            checkpoint = checkpoint
        )
        val binaryReport = BinaryEnhancementReport(
            windowRadiusPx = outcome.windowRadiusPx,
            noiseMarginPx = outcome.noiseMarginPx,
            maxThresholdOffsetPx = outcome.maxThresholdOffsetPx,
            deepInkLevel = outcome.deepInkLevel,
            inkFraction = outcome.inkFraction,
            meanInkDepthPx = outcome.meanInkDepthPx,
            despeckledPixels = outcome.despeckledPixels,
            fallbackReason = outcome.fallbackReason
        )

        val mask = outcome.mask
        if (mask == null) {
            // The input does not satisfy the white-paper/black-ink assumption.
            // Keep every level: emit the grayscale scan instead.
            val workingLuma = sharpenOrSame(luma, width, height, settings, checkpoint)
            val output = IntArray(width * height)
            mapGray(workingLuma, output, tone.curve, width, height, checkpoint)
            return EnhancedFrame(
                width = width,
                height = height,
                argb = output,
                report = EnhancementReport(
                    requestedMode = settings.mode,
                    appliedMode = EnhancementMode.GRAYSCALE,
                    tone = tone.statistics,
                    noiseSigma = noiseSigma,
                    paperChroma = paperChroma,
                    binary = binaryReport
                )
            )
        }

        val pixelCount = width * height
        val output = IntArray(pixelCount)
        for (index in 0 until pixelCount) {
            output[index] = if (mask[index].toInt() != 0) OPAQUE_BLACK else OPAQUE_WHITE
        }
        return EnhancedFrame(
            width = width,
            height = height,
            argb = output,
            report = EnhancementReport(
                requestedMode = settings.mode,
                appliedMode = EnhancementMode.BLACK_AND_WHITE,
                tone = tone.statistics,
                noiseSigma = noiseSigma,
                paperChroma = paperChroma,
                binary = binaryReport
            )
        )
    }

    private fun baseReport(
        settings: ScanEnhancementSettings,
        appliedMode: EnhancementMode,
        tone: ToneMappingContext,
        noise: NoiseEstimate,
        paperChroma: Float
    ): EnhancementReport = EnhancementReport(
        requestedMode = settings.mode,
        appliedMode = appliedMode,
        tone = tone.statistics,
        noiseSigma = noise.sigma,
        paperChroma = paperChroma,
        binary = null
    )

    /**
     * Composites transparent pixels on white, converts to Rec.601 luma and
     * accumulates the histogram and the per-level chroma sums.
     *
     * `Y = (299 R + 587 G + 114 B + 500) / 1000` on gamma-encoded sRGB,
     * i.e. exactly the luma used by `GrayImage.fromArgb` in the detection
     * package (0.299 / 0.587 / 0.114). One definition for the whole scanner.
     */
    private fun fillLuminance(
        argb: IntArray,
        luma: ByteArray,
        histogram: IntArray,
        chromaByLevel: LongArray,
        width: Int,
        height: Int,
        checkpoint: (() -> Unit)?
    ) {
        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x3F) == 0) checkpoint()
            val row = y * width
            for (x in 0 until width) {
                val index = row + x
                val color = argb[index]
                var red = (color ushr 16) and 0xFF
                var green = (color ushr 8) and 0xFF
                var blue = color and 0xFF
                val alpha = (color ushr 24) and 0xFF
                if (alpha != 255) {
                    red = (red * alpha + 255 * (255 - alpha) + 127) / 255
                    green = (green * alpha + 255 * (255 - alpha) + 127) / 255
                    blue = (blue * alpha + 255 * (255 - alpha) + 127) / 255
                }
                val luminance = (LUMA_RED * red + LUMA_GREEN * green + LUMA_BLUE * blue + 500) / 1000
                luma[index] = luminance.toByte()
                histogram[luminance]++
                val maximum = max(red, max(green, blue))
                val minimum = min(red, min(green, blue))
                chromaByLevel[luminance] += (maximum - minimum).toLong()
            }
        }
    }

    /**
     * Mean chroma of the paper pixels, i.e. of the luminance levels in a narrow
     * band below the paper reference. A tinted page reports a high value; a
     * red stamp on white paper does not, because only bright pixels count.
     */
    private fun paperChroma(
        chromaByLevel: LongArray,
        histogram: IntArray,
        paperLevel: Int
    ): Float {
        val from = max(0, paperLevel - PAPER_CHROMA_BAND)
        var chromaSum = 0L
        var count = 0L
        for (level in from..paperLevel) {
            chromaSum += chromaByLevel[level]
            count += histogram[level]
        }
        return if (count == 0L) 0f else chromaSum.toFloat() / count
    }

    /**
     * AUTO_COLOR: tone-map the luminance and move every channel by the same
     * amount.
     *
     * The shift is `curve(sharpenedLuma) - originalLuma`, so it contains both
     * the tone lift and the optional unsharp delta. The uniform shift is the
     * color-fidelity guarantee: chroma (`c - Y`) and hue ratios are unchanged,
     * so a stamp or a blue pen keeps its color, and no pixel becomes more
     * saturated. The shift is clipped per pixel to the channel headroom, so paper
     * is lifted to the target without clipping highlights.
     */
    private fun mapColor(
        source: IntArray,
        luma: ByteArray,
        workingLuma: ByteArray,
        output: IntArray,
        curve: ToneCurve,
        width: Int,
        height: Int,
        checkpoint: (() -> Unit)?
    ) {
        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x3F) == 0) checkpoint()
            val row = y * width
            for (x in 0 until width) {
                val index = row + x
                val color = source[index]
                var red = (color ushr 16) and 0xFF
                var green = (color ushr 8) and 0xFF
                var blue = color and 0xFF
                val alpha = (color ushr 24) and 0xFF
                if (alpha != 255) {
                    red = (red * alpha + 255 * (255 - alpha) + 127) / 255
                    green = (green * alpha + 255 * (255 - alpha) + 127) / 255
                    blue = (blue * alpha + 255 * (255 - alpha) + 127) / 255
                }
                val original = luma[index].toInt() and 0xFF
                val target = curve[workingLuma[index].toInt() and 0xFF]
                var shift = target - original
                if (shift > 0) {
                    // Never clip: limit the lift by the brightest channel.
                    val headroom = 255 - max(red, max(green, blue))
                    if (shift > headroom) shift = headroom
                } else if (shift < 0) {
                    val floor = min(red, min(green, blue))
                    if (-shift > floor) shift = -floor
                }
                output[index] = composeOpaque(
                    red + shift,
                    green + shift,
                    blue + shift
                )
            }
        }
    }

    /**
     * GRAYSCALE: tone-map the luminance and write it to all three channels.
     * `R == G == B`, so the output is neutral by construction.
     */
    private fun mapGray(
        luma: ByteArray,
        output: IntArray,
        curve: ToneCurve,
        width: Int,
        height: Int,
        checkpoint: (() -> Unit)?
    ) {
        for (y in 0 until height) {
            if (checkpoint != null && (y and 0x3F) == 0) checkpoint()
            val row = y * width
            for (x in 0 until width) {
                val index = row + x
                val value = curve[luma[index].toInt() and 0xFF]
                output[index] = OPAQUE_BLACK or (value shl 16) or (value shl 8) or value
            }
        }
    }

    private fun composeOpaque(red: Int, green: Int, blue: Int): Int =
        OPAQUE_BLACK or
            (red.coerceIn(0, 255) shl 16) or
            (green.coerceIn(0, 255) shl 8) or
            blue.coerceIn(0, 255)

    private const val OPAQUE_BLACK: Int = -0x1000000
    private const val OPAQUE_WHITE: Int = -0x1
}
