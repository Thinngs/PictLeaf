package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.SharpenParams
import kotlin.math.roundToInt

/** One user adjustable enhancement parameter of the S2 model. */
internal enum class EnhancementParameter {
    /** Independent user brightness (`-1..1`, neutral 0). */
    BRIGHTNESS,

    /** Independent user contrast (`-1..1`, neutral 0). */
    CONTRAST,

    /** Unsharp mask amount. */
    SHARPNESS,

    /** Shallower/deeper BLACK_AND_WHITE threshold offset. */
    THRESHOLD_BIAS
}

/**
 * The mapping between the editor sliders and the validated enhancement model.
 *
 * ### User tone versus automatic tone
 *
 * The editor's brightness and contrast are **user** controls. They map to the
 * independent [ScanEnhancementSettings.brightness] and
 * [ScanEnhancementSettings.contrast] fields, which the engine applies as a
 * deterministic lookup table on top of the automatic curve
 * ([com.eidric.imagetopdf.scanner.enhancement.ToneCurve.adjusted]).
 *
 * They deliberately do **not** map to
 * [com.eidric.imagetopdf.scanner.enhancement.AutoToneParams.targetPaperLevel] /
 * [com.eidric.imagetopdf.scanner.enhancement.AutoToneParams.maxGain]: those are
 * automatic-tone parameters. The automatic curve only lifts a dim page towards
 * its target and clamps its gain to `>= 1`, so a slider built on them changes
 * nothing on a bright page (S6-R1-02/03). The automatic parameters are still
 * carried untouched, and moving a user slider never rewrites them.
 *
 * | slider | field | effect |
 * |---|---|---|
 * | brightness | `brightness` | `±64` levels offset before contrast |
 * | contrast | `contrast` | gain `1 + contrast` around mid gray 128 |
 * | sharpness | [SharpenParams.amount] | unsharp mask amount |
 * | threshold bias | [com.eidric.imagetopdf.scanner.enhancement.BinarizationParams.maxThresholdOffsetPx] | BLACK_AND_WHITE threshold depth |
 *
 * Sharpness and the threshold bias stay on the S2 fields they always used; they
 * genuinely affect the pixels in their modes.
 *
 * ### Why not every slider in every mode
 *
 * The S2 engine applies the tone curve only in [EnhancementMode.AUTO_COLOR] and
 * [EnhancementMode.GRAYSCALE], skips sharpening for
 * [EnhancementMode.BLACK_AND_WHITE] and bypasses everything in
 * [EnhancementMode.ORIGINAL]. Showing a slider that cannot change a single pixel
 * would be a fake control, so [availableParameters] is the single answer to "is
 * this slider real here?" and the editor hides the rest.
 */
internal object EnhancementAdjustments {

    /** Sharpness slider maximum; the model allows up to 1.5. */
    const val SHARPNESS_MAX: Float = 1f

    /** Threshold offset the binarizer recommends. */
    const val THRESHOLD_DEFAULT: Int = 18

    /** Deepest accepted threshold offset; below this the model forbids it. */
    const val THRESHOLD_MAX: Int = 40

    /** Modes in the order the editor offers them, least processing first. */
    val MODES_IN_DISPLAY_ORDER: List<EnhancementMode> = listOf(
        EnhancementMode.ORIGINAL,
        EnhancementMode.AUTO_COLOR,
        EnhancementMode.GRAYSCALE,
        EnhancementMode.BLACK_AND_WHITE
    )

    /** The parameters that actually change pixels in [mode]. */
    fun availableParameters(mode: EnhancementMode): Set<EnhancementParameter> = when (mode) {
        EnhancementMode.ORIGINAL -> emptySet()
        EnhancementMode.AUTO_COLOR,
        EnhancementMode.GRAYSCALE -> setOf(
            EnhancementParameter.BRIGHTNESS,
            EnhancementParameter.CONTRAST,
            EnhancementParameter.SHARPNESS
        )

        EnhancementMode.BLACK_AND_WHITE -> setOf(EnhancementParameter.THRESHOLD_BIAS)
    }

    /** True when moving this slider changes the rendered page. */
    fun isAvailable(
        mode: EnhancementMode,
        parameter: EnhancementParameter
    ): Boolean = parameter in availableParameters(mode)

    /** Brightness slider position (`-1..1`) of these settings. */
    fun brightnessOf(settings: ScanEnhancementSettings): Float =
        settings.brightness.coerceIn(-1f, 1f)

    /** Settings with a new brightness slider position (`-1..1`). */
    fun withBrightness(
        settings: ScanEnhancementSettings,
        value: Float
    ): ScanEnhancementSettings = settings.copy(brightness = normalized(value))

    /** Contrast slider position (`-1..1`) of these settings. */
    fun contrastOf(settings: ScanEnhancementSettings): Float =
        settings.contrast.coerceIn(-1f, 1f)

    /** Settings with a new contrast slider position (`-1..1`). */
    fun withContrast(
        settings: ScanEnhancementSettings,
        value: Float
    ): ScanEnhancementSettings = settings.copy(contrast = normalized(value))

    /** Sharpness slider position (`0..1`) of these settings. */
    fun sharpnessOf(settings: ScanEnhancementSettings): Float =
        settings.sharpen.amount.coerceIn(0f, SHARPNESS_MAX)

    /** Settings with a new sharpness slider position (`0..1`). */
    fun withSharpness(
        settings: ScanEnhancementSettings,
        value: Float
    ): ScanEnhancementSettings = settings.copy(
        sharpen = SharpenParams(amount = normalized(value).coerceIn(0f, SHARPNESS_MAX))
    )

    /** Threshold bias slider position (`-1..1`) of these settings. */
    fun thresholdBiasOf(settings: ScanEnhancementSettings): Float {
        val bounds = thresholdBounds(settings)
        return normalizedOf(
            value = settings.binarization.maxThresholdOffsetPx.toFloat(),
            anchor = bounds.anchor,
            minimum = bounds.minimum,
            maximum = bounds.maximum
        )
    }

    /** Settings with a new threshold bias slider position (`-1..1`). */
    fun withThresholdBias(
        settings: ScanEnhancementSettings,
        value: Float
    ): ScanEnhancementSettings {
        val bounds = thresholdBounds(settings)
        val offset = valueOf(
            value = value,
            anchor = bounds.anchor,
            minimum = bounds.minimum,
            maximum = bounds.maximum
        ).roundToInt().coerceIn(bounds.minimum.toInt(), bounds.maximum.toInt())
        return settings.copy(
            binarization = settings.binarization.copy(maxThresholdOffsetPx = offset)
        )
    }

    /**
     * The S2 defaults for [mode], i.e. "restore the recommended enhancement".
     *
     * The mode is kept because it is the user's color decision, not a parameter.
     * The user brightness/contrast return to their neutral `0`.
     */
    fun defaultSettingsFor(mode: EnhancementMode): ScanEnhancementSettings =
        ScanEnhancementSettings(mode = mode)

    /**
     * Clamps a slider value into `-1..1`; a non-finite value becomes the neutral
     * `0` instead of reaching a constructor that would reject it.
     */
    private fun normalized(value: Float): Float =
        if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f

    /**
     * The threshold offset bounds of one page.
     *
     * `min` is the model's own lower bound ([BinarizationParams.noiseMarginBasePx]);
     * a restored page may carry a base above the editor default, so the anchor is
     * clamped into the interval instead of assuming the default is legal.
     */
    private fun thresholdBounds(
        settings: ScanEnhancementSettings
    ): ThresholdBounds {
        val minimum = settings.binarization.noiseMarginBasePx.toFloat()
        val maximum = maxOf(THRESHOLD_MAX.toFloat(), minimum)
        val anchor = THRESHOLD_DEFAULT.toFloat().coerceIn(minimum, maximum)
        return ThresholdBounds(anchor = anchor, minimum = minimum, maximum = maximum)
    }

    private data class ThresholdBounds(
        val anchor: Float,
        val minimum: Float,
        val maximum: Float
    )

    /** Maps a parameter value onto a slider position anchored at [anchor]. */
    private fun normalizedOf(
        value: Float,
        anchor: Float,
        minimum: Float,
        maximum: Float
    ): Float = when {
        value >= anchor ->
            if (maximum > anchor) ((value - anchor) / (maximum - anchor)).coerceIn(0f, 1f) else 0f

        else ->
            if (anchor > minimum) ((value - anchor) / (anchor - minimum)).coerceIn(-1f, 0f) else 0f
    }

    /** Maps a slider position back onto a parameter value anchored at [anchor]. */
    private fun valueOf(
        value: Float,
        anchor: Float,
        minimum: Float,
        maximum: Float
    ): Float {
        val clamped = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        return if (clamped >= 0f) {
            anchor + clamped * (maximum - anchor)
        } else {
            anchor + clamped * (anchor - minimum)
        }
    }
}
