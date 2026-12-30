package com.eidric.imagetopdf.scanner.enhancement

/**
 * Immutable scanner enhancement configuration.
 *
 * One instance is meant to be shared by the preview and by the final PDF export
 * so both see exactly the same pixels: hold it in scanner state, never rebuild
 * per-frame defaults. All parameters validate themselves on construction and
 * fail fast with [IllegalArgumentException]; no algorithm silently clamps a
 * user-supplied value. Derived/internal values (histogram indices, LUT entries)
 * are clamped where the result is not user visible.
 *
 * The default is [EnhancementMode.AUTO_COLOR] with no sharpening for both
 * preview and export.
 *
 * ### Automatic versus user tone
 *
 * [autoTone] describes how the *page* is measured and lifted; it is not a user
 * brightness/contrast control. [brightness] and [contrast] are the user
 * adjustments: they are applied as a deterministic lookup table on top of the
 * automatic curve ([ToneCurve.adjusted]) and are neutral at `0`, so the default
 * output of every existing setting is bit-identical to S2.
 *
 * [EnhancementMode.ORIGINAL] disables every parameter in this object: the page is
 * emitted without a tone curve, grayscale conversion, binarization or
 * sharpening. The parameters are still carried (and persisted) unchanged so
 * switching back to an enhancing mode restores the previous settings and a
 * preview/export pair keeps rendering identical pixels.
 */
data class ScanEnhancementSettings(
    val mode: EnhancementMode = EnhancementMode.AUTO_COLOR,
    val autoTone: AutoToneParams = AutoToneParams.DEFAULT,
    val sharpen: SharpenParams = SharpenParams.DEFAULT,
    val binarization: BinarizationParams = BinarizationParams.DEFAULT,
    val binarizationGuards: BinarizationGuards = BinarizationGuards.DEFAULT,
    /**
     * User brightness adjustment in `-1..1`, applied on top of the automatic
     * tone curve (0 = no adjustment).
     *
     * This is a *user* control, not the automatic paper target
     * ([AutoToneParams.targetPaperLevel]). It cannot be implemented by the
     * automatic parameters: the automatic curve only lifts a dim page towards
     * the target and never darkens (its gain is clamped to `>= 1`), so a user
     * "brighter/darker" control has to be a separate, deterministic mapping.
     * See [ToneCurve.adjusted].
     */
    val brightness: Float = 0f,
    /**
     * User contrast adjustment in `-1..1`, applied around mid gray after
     * [brightness] (0 = no adjustment).
     *
     * This is a *user* control, not the automatic gain cap
     * ([AutoToneParams.maxGain]): the cap only matters when the automatic lift
     * would exceed it, so increasing it usually changes nothing.
     */
    val contrast: Float = 0f
) {

    init {
        require(brightness in -1f..1f) {
            "User brightness must be in -1..1, was $brightness."
        }
        require(contrast in -1f..1f) {
            "User contrast must be in -1..1, was $contrast."
        }
    }

    companion object {
        /**
         * Long-edge limit of the scanner working image.
         *
         * A 2560 px long edge keeps a 300 dpi A4 page at ~2.1 megapixels, which
         * is enough for OCR and print, while bounding every pixel buffer used by
         * the enhancement pipeline.
         */
        const val MAX_WORKING_EDGE_PX: Int = 2560

        /** AUTO_COLOR, no sharpening. */
        val DEFAULT: ScanEnhancementSettings = ScanEnhancementSettings()
    }
}

/**
 * Automatic tone mapping parameters (used by AUTO_COLOR and GRAYSCALE).
 *
 * The curve is derived from the luminance histogram of the page:
 *
 * - [inkPercentile]: fraction of the darkest pixels treated as the ink floor.
 *   0.1 % also works for very sparse pages (0.5 % ink coverage), while a single
 *   stray dark pixel only shifts the anchor slightly.
 * - [paperPercentile]: fraction of pixels below the paper reference. 90 % is
 *   robust against dark stamps, photos and dense text areas.
 * - [targetPaperLevel]: paper level the curve aims for. Values below 255 keep
 *   the curve monotone and avoid clipping highlight detail.
 * - [maxGain]: hard cap on the slope between ink and paper, so a dim photo is
 *   lifted but not stretched to a full 0..255 range.
 * - [strength]: blends the curve with the identity curve (0 = no change).
 *
 * Legal ranges are enforced in [init].
 */
data class AutoToneParams(
    val strength: Float = 1f,
    val inkPercentile: Float = 0.001f,
    val paperPercentile: Float = 0.90f,
    val targetPaperLevel: Int = 246,
    val maxGain: Float = 1.5f
) {
    init {
        require(strength in 0f..1f) {
            "Auto tone strength must be in 0..1, was $strength."
        }
        require(inkPercentile > 0f && inkPercentile < 0.25f) {
            "Ink percentile must be in (0, 0.25), was $inkPercentile."
        }
        require(paperPercentile > 0.5f && paperPercentile < 1f) {
            "Paper percentile must be in (0.5, 1), was $paperPercentile."
        }
        require(inkPercentile < paperPercentile) {
            "Ink percentile ($inkPercentile) must be below paper percentile " +
                "($paperPercentile)."
        }
        require(targetPaperLevel in 128..254) {
            "Target paper level must be in 128..254, was $targetPaperLevel."
        }
        require(maxGain in 1f..3f) {
            "Maximum tone gain must be in 1..3, was $maxGain."
        }
    }

    companion object {
        val DEFAULT: AutoToneParams = AutoToneParams()
    }
}

/**
 * Lightweight unsharp mask applied to luminance only.
 *
 * `out = y + amount * (y - blur(y))`, where `blur` is a separable 1-2-1
 * binomial blur (radius 1 px, sigma ~ 0.7 px). Luminance-only sharpening
 * avoids colored fringes around text.
 *
 * [amount] = 0 disables the filter completely: the pixels are not even copied,
 * so a disabled sharpen is guaranteed to leave the image bit-identical.
 * Legal range: 0..[MAX_AMOUNT].
 */
data class SharpenParams(
    val amount: Float = 0f
) {
    init {
        require(amount in 0f..MAX_AMOUNT) {
            "Sharpen amount must be in 0..$MAX_AMOUNT, was $amount."
        }
    }

    val enabled: Boolean get() = amount > 0f

    companion object {
        /** Above ~1.5 the halos and JPEG noise become visible. */
        const val MAX_AMOUNT: Float = 1.5f

        val DEFAULT: SharpenParams = SharpenParams()
    }
}

/**
 * Parameters of the local adaptive (Sauvola-derived) binarizer.
 *
 * The threshold is expressed as an *offset below the local mean*:
 *
 * `T(x, y) = m(x, y) - d(x, y)`, with
 * `d = clamp(k * m * (1 - s / R), noiseMargin, maxThresholdOffset)`.
 *
 * `m` is the local mean and `s` the local standard deviation over a
 * (2r+1) x (2r+1) window. The clamp is the part that makes the algorithm work
 * for scanner pages: classical Sauvola on bright paper offsets the threshold by
 * `k*m` (~47 levels at m = 235), which erases 20-40 level pencil strokes. The
 * lower bound is the measured background noise, the upper bound is the deepest
 * offset that still keeps light ink.
 *
 * Window radius: [windowRadiusPx] = 0 derives it from
 * `min(width, height) * windowRadiusFraction`, clamped to
 * [MIN_WINDOW_RADIUS_PX]..[MAX_WINDOW_RADIUS_PX].
 *
 * [deepInkRatio]/[deepInkMinimumLevel] add an absolute ink floor: pixels darker
 * than `max(deepInkMinimumLevel, paperLevel * deepInkRatio)` are always ink.
 * This keeps stamps and thick dark areas that are larger than the local window
 * (where the local mean itself is dark) from turning white.
 */
data class BinarizationParams(
    val windowRadiusPx: Int = 0,
    val windowRadiusFraction: Float = 0.010f,
    val k: Float = 0.20f,
    val dynamicRange: Float = 128f,
    val noiseMarginBasePx: Int = 8,
    val noiseMarginSigmaScale: Float = 2.5f,
    val noiseMarginCapPx: Int = 64,
    val maxThresholdOffsetPx: Int = 18,
    val deepInkRatio: Float = 0.30f,
    val deepInkMinimumLevel: Int = 48,
    val despeckle: Boolean = true,
    val despeckleMinNoiseSigma: Float = 1.5f
) {
    init {
        require(windowRadiusPx == 0 || windowRadiusPx in MIN_WINDOW_RADIUS_PX..MAX_WINDOW_RADIUS_PX) {
            "Window radius must be 0 (auto) or in " +
                "$MIN_WINDOW_RADIUS_PX..$MAX_WINDOW_RADIUS_PX, was $windowRadiusPx."
        }
        require(windowRadiusFraction > 0f && windowRadiusFraction <= 0.05f) {
            "Window radius fraction must be in (0, 0.05], was $windowRadiusFraction."
        }
        require(k in 0.01f..0.5f) { "Sauvola k must be in 0.01..0.5, was $k." }
        require(dynamicRange in 32f..255f) {
            "Sauvola dynamic range must be in 32..255, was $dynamicRange."
        }
        require(noiseMarginBasePx in 1..64) {
            "Noise margin base must be in 1..64, was $noiseMarginBasePx."
        }
        require(noiseMarginSigmaScale in 0f..8f) {
            "Noise margin sigma scale must be in 0..8, was $noiseMarginSigmaScale."
        }
        require(noiseMarginCapPx in noiseMarginBasePx..255) {
            "Noise margin cap must be at least the base ($noiseMarginBasePx), " +
                "was $noiseMarginCapPx."
        }
        require(maxThresholdOffsetPx in noiseMarginBasePx..255) {
            "Maximum threshold offset must be at least the base ($noiseMarginBasePx), " +
                "was $maxThresholdOffsetPx."
        }
        require(deepInkRatio in 0.05f..0.6f) {
            "Deep ink ratio must be in 0.05..0.6, was $deepInkRatio."
        }
        require(deepInkMinimumLevel in 0..128) {
            "Deep ink minimum level must be in 0..128, was $deepInkMinimumLevel."
        }
        require(despeckleMinNoiseSigma in 0f..64f) {
            "Despeckle noise threshold must be in 0..64, was $despeckleMinNoiseSigma."
        }
    }

    companion object {
        const val MIN_WINDOW_RADIUS_PX: Int = 3
        const val MAX_WINDOW_RADIUS_PX: Int = 64

        val DEFAULT: BinarizationParams = BinarizationParams()
    }
}

/**
 * Reliability policy for BLACK_AND_WHITE.
 *
 * These guards decide when the document assumption (bright, neutral paper, dark
 * ink) does not hold. A guard failure returns the grayscale scan instead of a
 * binary image, which is always the conservative choice: no polarity inversion,
 * no salt, no erased pencil strokes.
 *
 * - [minPaperLevel]: paper darker than this is not a white-paper document.
 * - [minContrast]: the paper/ink contrast floor from the histogram.
 * - [contrastSafetyPx]: extra contrast required on top of the measured noise
 *   margin, so the threshold cannot sit inside the noise band.
 * - [maxPaperChroma]: the "paper" pixels must be close to neutral; a strongly
 *   tinted page is not binarized.
 * - [minInkEvidence]: less ink than this (and more noise than
 *   [blankNoiseSigma]) means the dark pixels are noise, not text.
 * - [maxInkFraction]: a majority-black result indicates a dark image or the
 *   wrong polarity; keep the grayscale page instead of inverting.
 * - [blankNoiseSigma]: noise level above which an almost ink-free page is
 *   treated as a noise texture rather than a blank document.
 */
data class BinarizationGuards(
    val minPaperLevel: Int = 110,
    val minContrast: Int = 18,
    val contrastSafetyPx: Int = 14,
    val maxPaperChroma: Float = 40f,
    val minInkEvidence: Float = 0.0002f,
    val maxInkFraction: Float = 0.45f,
    val blankNoiseSigma: Float = 1.5f
) {
    init {
        require(minPaperLevel in 32..200) {
            "Minimum paper level must be in 32..200, was $minPaperLevel."
        }
        require(minContrast in 1..128) {
            "Minimum contrast must be in 1..128, was $minContrast."
        }
        require(contrastSafetyPx in 0..64) {
            "Contrast safety margin must be in 0..64, was $contrastSafetyPx."
        }
        require(maxPaperChroma in 0f..128f) {
            "Maximum paper chroma must be in 0..128, was $maxPaperChroma."
        }
        require(minInkEvidence in 0f..0.1f) {
            "Minimum ink evidence must be in 0..0.1, was $minInkEvidence."
        }
        require(maxInkFraction in 0.05f..0.95f) {
            "Maximum ink fraction must be in 0.05..0.95, was $maxInkFraction."
        }
        require(blankNoiseSigma in 0f..64f) {
            "Blank noise sigma must be in 0..64, was $blankNoiseSigma."
        }
    }

    companion object {
        val DEFAULT: BinarizationGuards = BinarizationGuards()
    }
}
