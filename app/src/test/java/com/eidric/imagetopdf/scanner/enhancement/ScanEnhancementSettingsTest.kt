package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Parameter contract of the enhancement settings: defaults, legal ranges and
 * fail-fast validation. Silent clamping of user values is not allowed, so every
 * out-of-range value must throw.
 */
class ScanEnhancementSettingsTest {

    @Test
    fun defaultModeIsAutoColorWithoutSharpening() {
        val settings = ScanEnhancementSettings.DEFAULT

        assertEquals(EnhancementMode.AUTO_COLOR, settings.mode)
        assertFalse(settings.sharpen.enabled)
        assertEquals(0f, settings.sharpen.amount, 0f)
        assertEquals(
            ScanEnhancementSettings.MAX_WORKING_EDGE_PX,
            2560
        )
    }

    @Test
    fun everyModeIsAvailable() {
        assertEquals(
            listOf(
                EnhancementMode.ORIGINAL,
                EnhancementMode.AUTO_COLOR,
                EnhancementMode.GRAYSCALE,
                EnhancementMode.BLACK_AND_WHITE
            ),
            EnhancementMode.entries.toList()
        )
    }

    @Test
    fun userToneDefaultsToNeutralAndRejectsOutOfRangeValues() {
        val defaults = ScanEnhancementSettings.DEFAULT
        assertEquals(0f, defaults.brightness, 0f)
        assertEquals(0f, defaults.contrast, 0f)

        assertEquals(-1f, ScanEnhancementSettings(brightness = -1f).brightness, 0f)
        assertEquals(1f, ScanEnhancementSettings(brightness = 1f).brightness, 0f)
        assertEquals(-1f, ScanEnhancementSettings(contrast = -1f).contrast, 0f)
        assertEquals(1f, ScanEnhancementSettings(contrast = 1f).contrast, 0f)

        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementSettings(brightness = -1.01f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementSettings(brightness = 1.01f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementSettings(brightness = Float.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementSettings(contrast = -1.01f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementSettings(contrast = 1.01f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementSettings(contrast = Float.NaN)
        }
    }

    @Test
    fun autoToneRejectsOutOfRangeValues() {
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(strength = -0.01f) }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(strength = 1.01f) }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(inkPercentile = 0f) }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(inkPercentile = 0.3f) }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(paperPercentile = 0.5f) }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(paperPercentile = 1f) }
        assertThrows(IllegalArgumentException::class.java) {
            AutoToneParams(inkPercentile = 0.2f, paperPercentile = 0.1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AutoToneParams(targetPaperLevel = 127)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AutoToneParams(targetPaperLevel = 255)
        }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(maxGain = 0.9f) }
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(maxGain = 3.1f) }
    }

    @Test
    fun autoToneAcceptsItsBoundaries() {
        AutoToneParams(strength = 0f)
        AutoToneParams(strength = 1f)
        AutoToneParams(targetPaperLevel = 128)
        AutoToneParams(targetPaperLevel = 254)
        AutoToneParams(maxGain = 1f)
        AutoToneParams(maxGain = 3f)
        AutoToneParams(paperPercentile = 0.51f)
        AutoToneParams(paperPercentile = 0.999f)
    }

    @Test
    fun sharpenRejectsOutOfRangeAmounts() {
        assertThrows(IllegalArgumentException::class.java) { SharpenParams(amount = -0.01f) }
        assertThrows(IllegalArgumentException::class.java) { SharpenParams(amount = 1.51f) }
        SharpenParams(amount = 0f)
        SharpenParams(amount = SharpenParams.MAX_AMOUNT)
        assertTrue(SharpenParams(amount = 0.2f).enabled)
    }

    @Test
    fun binarizationRejectsOutOfRangeValues() {
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(windowRadiusPx = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(windowRadiusPx = 65)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(windowRadiusFraction = 0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(windowRadiusFraction = 0.06f)
        }
        assertThrows(IllegalArgumentException::class.java) { BinarizationParams(k = 0.005f) }
        assertThrows(IllegalArgumentException::class.java) { BinarizationParams(k = 0.6f) }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(dynamicRange = 16f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(noiseMarginBasePx = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(noiseMarginSigmaScale = -1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(noiseMarginCapPx = 7)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(maxThresholdOffsetPx = 7)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(deepInkRatio = 0.01f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(deepInkMinimumLevel = 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationParams(despeckleMinNoiseSigma = -1f)
        }
    }

    @Test
    fun binarizationAcceptsItsBoundaries() {
        BinarizationParams(windowRadiusPx = 0)
        BinarizationParams(windowRadiusPx = BinarizationParams.MIN_WINDOW_RADIUS_PX)
        BinarizationParams(windowRadiusPx = BinarizationParams.MAX_WINDOW_RADIUS_PX)
        BinarizationParams(windowRadiusFraction = 0.05f)
        BinarizationParams(k = 0.01f)
        BinarizationParams(k = 0.5f)
        BinarizationParams(dynamicRange = 32f)
        BinarizationParams(dynamicRange = 255f)
        BinarizationParams(noiseMarginBasePx = 1)
        BinarizationParams(noiseMarginSigmaScale = 0f)
        BinarizationParams(noiseMarginSigmaScale = 8f)
        BinarizationParams(noiseMarginBasePx = 8, noiseMarginCapPx = 8)
        BinarizationParams(noiseMarginBasePx = 8, maxThresholdOffsetPx = 8)
        BinarizationParams(deepInkRatio = 0.05f)
        BinarizationParams(deepInkRatio = 0.6f)
        BinarizationParams(deepInkMinimumLevel = 0)
        BinarizationParams(deepInkMinimumLevel = 128)
        BinarizationParams(despeckleMinNoiseSigma = 0f)
        BinarizationParams(despeckleMinNoiseSigma = 64f)
    }

    @Test
    fun guardsRejectOutOfRangeValues() {
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(minPaperLevel = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(minPaperLevel = 201)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(minContrast = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(contrastSafetyPx = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(maxPaperChroma = -1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(minInkEvidence = 0.2f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(maxInkFraction = 0.01f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(blankNoiseSigma = -1f)
        }
    }

    @Test
    fun guardsAcceptTheirBoundaries() {
        BinarizationGuards(minPaperLevel = 32)
        BinarizationGuards(minPaperLevel = 200)
        BinarizationGuards(minContrast = 1)
        BinarizationGuards(minContrast = 128)
        BinarizationGuards(contrastSafetyPx = 0)
        BinarizationGuards(contrastSafetyPx = 64)
        BinarizationGuards(maxPaperChroma = 0f)
        BinarizationGuards(maxPaperChroma = 128f)
        BinarizationGuards(minInkEvidence = 0f)
        BinarizationGuards(minInkEvidence = 0.1f)
        BinarizationGuards(maxInkFraction = 0.05f)
        BinarizationGuards(maxInkFraction = 0.95f)
        BinarizationGuards(blankNoiseSigma = 0f)
        BinarizationGuards(blankNoiseSigma = 64f)
    }

    @Test
    fun settingsCarryAllParameterGroups() {
        val settings = ScanEnhancementSettings(
            mode = EnhancementMode.BLACK_AND_WHITE,
            autoTone = AutoToneParams(targetPaperLevel = 250),
            sharpen = SharpenParams(amount = 0.4f),
            binarization = BinarizationParams(k = 0.3f),
            binarizationGuards = BinarizationGuards(minPaperLevel = 120)
        )

        assertEquals(EnhancementMode.BLACK_AND_WHITE, settings.mode)
        assertEquals(250, settings.autoTone.targetPaperLevel)
        assertEquals(0.4f, settings.sharpen.amount, 0f)
        assertEquals(0.3f, settings.binarization.k, 0f)
        assertEquals(120, settings.binarizationGuards.minPaperLevel)
    }

    @Test
    fun defaultConstructorsAreReusableInstances() {
        // The defaults are immutable data classes; sharing them between the
        // preview and the export is the point of a single settings object.
        assertTrue(ScanEnhancementSettings.DEFAULT.mode == EnhancementMode.AUTO_COLOR)
        assertEquals(AutoToneParams.DEFAULT, AutoToneParams())
        assertEquals(SharpenParams.DEFAULT, SharpenParams())
        assertEquals(BinarizationParams.DEFAULT, BinarizationParams())
        assertEquals(BinarizationGuards.DEFAULT, BinarizationGuards())
    }
}
