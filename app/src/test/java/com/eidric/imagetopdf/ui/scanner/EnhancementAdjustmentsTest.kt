package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.enhancement.AutoToneParams
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests of the slider <-> S2 parameter mapping.
 *
 * The editor must never show a slider that cannot change the rendered page, so
 * the availability table and the round trip of every slider are pinned down
 * here, including the neutral position of the defaults.
 */
class EnhancementAdjustmentsTest {

    private fun settings(mode: EnhancementMode = EnhancementMode.AUTO_COLOR) =
        ScanEnhancementSettings(mode = mode)

    @Test
    fun autoColorExposesBrightnessContrastAndSharpness() {
        assertEquals(
            setOf(
                EnhancementParameter.BRIGHTNESS,
                EnhancementParameter.CONTRAST,
                EnhancementParameter.SHARPNESS
            ),
            EnhancementAdjustments.availableParameters(EnhancementMode.AUTO_COLOR)
        )
    }

    @Test
    fun grayscaleExposesTheSameToneSlidersAsAutoColor() {
        assertEquals(
            EnhancementAdjustments.availableParameters(EnhancementMode.AUTO_COLOR),
            EnhancementAdjustments.availableParameters(EnhancementMode.GRAYSCALE)
        )
    }

    @Test
    fun blackAndWhiteExposesOnlyTheThresholdBias() {
        // The S2 black and white path does not apply the tone curve and skips
        // sharpening, so the other three sliders would be fake controls.
        assertEquals(
            setOf(EnhancementParameter.THRESHOLD_BIAS),
            EnhancementAdjustments.availableParameters(EnhancementMode.BLACK_AND_WHITE)
        )
        assertFalse(
            EnhancementAdjustments.isAvailable(
                EnhancementMode.BLACK_AND_WHITE,
                EnhancementParameter.SHARPNESS
            )
        )
    }

    @Test
    fun originalDisablesEveryParameter() {
        assertTrue(EnhancementAdjustments.availableParameters(EnhancementMode.ORIGINAL).isEmpty())
        for (parameter in EnhancementParameter.entries) {
            assertFalse(
                EnhancementAdjustments.isAvailable(EnhancementMode.ORIGINAL, parameter)
            )
        }
    }

    @Test
    fun theDefaultSettingsSitAtEveryNeutralPosition() {
        val defaults = ScanEnhancementSettings.DEFAULT

        assertEquals(0f, EnhancementAdjustments.brightnessOf(defaults), 1e-6f)
        assertEquals(0f, EnhancementAdjustments.contrastOf(defaults), 1e-6f)
        assertEquals(0f, EnhancementAdjustments.sharpnessOf(defaults), 1e-6f)
        assertEquals(0f, EnhancementAdjustments.thresholdBiasOf(defaults), 1e-6f)
    }

    @Test
    fun brightnessMapsToTheIndependentUserParameterAndRoundTrips() {
        val moved = EnhancementAdjustments.withBrightness(settings(), 0.5f)

        assertEquals(0.5f, moved.brightness, 0f)
        assertEquals(0.5f, EnhancementAdjustments.brightnessOf(moved), 0f)
        // The automatic paper target is a *different* parameter and must not be
        // rewritten by a user slider.
        assertEquals(
            "The automatic paper target must stay untouched",
            AutoToneParams.DEFAULT.targetPaperLevel,
            moved.autoTone.targetPaperLevel
        )

        assertEquals(-1f, EnhancementAdjustments.withBrightness(settings(), -3f).brightness, 0f)
        assertEquals(1f, EnhancementAdjustments.withBrightness(settings(), 3f).brightness, 0f)
        assertEquals(0f, EnhancementAdjustments.withBrightness(moved, 0f).brightness, 0f)
    }

    @Test
    fun contrastMapsToTheIndependentUserParameterAndRoundTrips() {
        val moved = EnhancementAdjustments.withContrast(settings(), -0.4f)

        assertEquals(-0.4f, moved.contrast, 0f)
        assertEquals(-0.4f, EnhancementAdjustments.contrastOf(moved), 0f)
        // The automatic gain cap is a different parameter and must not be
        // rewritten by a user slider.
        assertEquals(
            "The automatic gain cap must stay untouched",
            AutoToneParams.DEFAULT.maxGain,
            moved.autoTone.maxGain,
            0f
        )

        assertEquals(-1f, EnhancementAdjustments.withContrast(settings(), -3f).contrast, 0f)
        assertEquals(1f, EnhancementAdjustments.withContrast(settings(), 3f).contrast, 0f)
    }

    @Test
    fun theUserSlidersNeverRewriteTheAutomaticToneParameters() {
        val tuned = settings().copy(
            autoTone = AutoToneParams(
                strength = 0.6f,
                inkPercentile = 0.002f,
                paperPercentile = 0.92f,
                targetPaperLevel = 250,
                maxGain = 2.2f
            )
        )

        val moved = EnhancementAdjustments.withContrast(
            EnhancementAdjustments.withBrightness(tuned, -0.4f),
            0.7f
        )

        assertEquals(tuned.autoTone, moved.autoTone)
        assertEquals(-0.4f, moved.brightness, 0f)
        assertEquals(0.7f, moved.contrast, 0f)
    }

    @Test
    fun aRestoredPageWithNonDefaultAutomaticParametersKeepsNeutralUserSliders() {
        // An older session may carry tuned automatic parameters; it has no user
        // tone, so both user sliders must sit at their neutral position.
        val restored = settings().copy(
            autoTone = AutoToneParams(targetPaperLevel = 200, maxGain = 2.8f)
        )

        assertEquals(0f, EnhancementAdjustments.brightnessOf(restored), 0f)
        assertEquals(0f, EnhancementAdjustments.contrastOf(restored), 0f)
    }

    @Test
    fun sharpnessIsClampedToTheSliderRange() {
        assertEquals(1f, EnhancementAdjustments.sharpnessOf(
            EnhancementAdjustments.withSharpness(settings(), 2f)
        ), 0f)
        assertEquals(0f, EnhancementAdjustments.sharpnessOf(
            EnhancementAdjustments.withSharpness(settings(), -2f)
        ), 0f)
        assertTrue(
            EnhancementAdjustments.withSharpness(settings(), 0.35f).sharpen.enabled
        )
    }

    @Test
    fun thresholdBiasMapsToTheBinarizationOffsetAndRoundTrips() {
        val base = settings(EnhancementMode.BLACK_AND_WHITE)

        assertEquals(
            base.binarization.noiseMarginBasePx,
            EnhancementAdjustments.withThresholdBias(base, -1f)
                .binarization.maxThresholdOffsetPx
        )
        assertEquals(
            EnhancementAdjustments.THRESHOLD_MAX,
            EnhancementAdjustments.withThresholdBias(base, 1f)
                .binarization.maxThresholdOffsetPx
        )

        val moved = EnhancementAdjustments.withThresholdBias(base, 0.5f)
        assertTrue(moved.binarization.maxThresholdOffsetPx > EnhancementAdjustments.THRESHOLD_DEFAULT)
        assertEquals(0.5f, EnhancementAdjustments.thresholdBiasOf(moved), 0.05f)

        // The result must always satisfy the BinarizationParams invariant.
        assertTrue(
            moved.binarization.maxThresholdOffsetPx >= moved.binarization.noiseMarginBasePx
        )
    }

    @Test
    fun thresholdBiasRespectsARestoredHigherNoiseBase() {
        val restored = settings(EnhancementMode.BLACK_AND_WHITE).copy(
            binarization = ScanEnhancementSettings.DEFAULT.binarization.copy(
                noiseMarginBasePx = 30,
                maxThresholdOffsetPx = 30
            )
        )

        val lowest = EnhancementAdjustments.withThresholdBias(restored, -1f)
        assertEquals(30, lowest.binarization.maxThresholdOffsetPx)
        assertEquals(
            0f,
            EnhancementAdjustments.thresholdBiasOf(restored),
            0.05f
        )
    }

    @Test
    fun aNonFiniteSliderValueFallsBackToTheNeutralPosition() {
        val moved = EnhancementAdjustments.withBrightness(settings(), Float.NaN)
        assertEquals(0f, moved.brightness, 0f)
        assertEquals(0f, EnhancementAdjustments.brightnessOf(moved), 0f)

        val contrasted = EnhancementAdjustments.withContrast(settings(), Float.NEGATIVE_INFINITY)
        assertEquals(0f, contrasted.contrast, 0f)
    }

    @Test
    fun restoringTheDefaultsKeepsTheSelectedMode() {
        for (mode in EnhancementMode.entries) {
            val restored = EnhancementAdjustments.defaultSettingsFor(mode)
            assertEquals(mode, restored.mode)
            assertEquals(
                ScanEnhancementSettings.DEFAULT.autoTone,
                restored.autoTone
            )
            assertEquals(
                ScanEnhancementSettings.DEFAULT.sharpen,
                restored.sharpen
            )
            assertEquals(0f, restored.brightness, 0f)
            assertEquals(0f, restored.contrast, 0f)
        }
    }

    @Test
    fun theEditorOffersEveryModeOnceInADeterministicOrder() {
        assertEquals(
            EnhancementMode.entries.toSet(),
            EnhancementAdjustments.MODES_IN_DISPLAY_ORDER.toSet()
        )
        assertEquals(
            EnhancementAdjustments.MODES_IN_DISPLAY_ORDER.size,
            EnhancementAdjustments.MODES_IN_DISPLAY_ORDER.toSet().size
        )
        assertEquals(EnhancementMode.ORIGINAL, EnhancementAdjustments.MODES_IN_DISPLAY_ORDER.first())
    }
}
