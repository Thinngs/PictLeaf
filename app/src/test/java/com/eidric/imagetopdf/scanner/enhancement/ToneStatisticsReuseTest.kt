package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Host tests for the "measure the tone statistics once" extension of S2.
 *
 * The scanner stores [ToneStatistics] in the page spec and feeds them back into
 * [ScanEnhancementEngine.enhance] whenever the page is rendered. These tests pin
 * down the three properties that makes safe on the JVM (the engine is pure
 * Kotlin, so no device is needed):
 *
 * 1. [AutoTone.analyzeArgb] measures exactly what the engine measures.
 * 2. Supplying statistics does not change the pixels when they describe the same
 *    page, so the feature is a no-op for the existing call sites.
 * 3. Supplying statistics from another page *does* change the pixels, i.e. the
 *    stored curve is really used instead of being silently re-measured.
 */
class ToneStatisticsReuseTest {

    private val firstScene = EnhancementScenes.document(
        width = 320,
        height = 240,
        coverage = 0.08f,
        paperLevel = 228,
        inkLevel = 52,
        lighting = EnhancementScenes.Lighting.LEFT_TO_RIGHT,
        lightingAmplitude = 18f,
        seed = 31
    )

    private val secondScene = EnhancementScenes.document(
        width = 200,
        height = 150,
        coverage = 0.12f,
        paperLevel = 205,
        inkLevel = 70,
        shadowDepth = 0.2f,
        seed = 47
    )

    @Test
    fun analyzeArgbMeasuresExactlyWhatTheEngineMeasures() {
        val measured = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height
        )
        val frame = ScanEnhancementEngine.enhance(
            firstScene.pixels,
            firstScene.width,
            firstScene.height
        )

        assertEquals(
            "The one-shot measurement and the engine must agree on every statistic",
            measured.statistics,
            frame.report.tone
        )
        assertEquals(firstScene.pixelCount, frame.report.tone.pixelCount)
    }

    @Test
    fun suppliedStatisticsDoNotChangeThePixelsWhenTheyDescribeTheSamePage() {
        val settings = ScanEnhancementSettings(mode = EnhancementMode.AUTO_COLOR)
        val measured = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height,
            settings.autoTone
        ).statistics

        val plain = ScanEnhancementEngine.enhance(
            argb = firstScene.pixels,
            width = firstScene.width,
            height = firstScene.height,
            settings = settings
        )
        val reused = ScanEnhancementEngine.enhance(
            argb = firstScene.pixels,
            width = firstScene.width,
            height = firstScene.height,
            settings = settings,
            toneStatistics = measured
        )

        assertArrayEquals(
            "Re-using statistics of the same page must be pixel identical",
            plain.argb,
            reused.argb
        )
        assertSame(
            "The report must carry the supplied statistics object",
            measured,
            reused.report.tone
        )
    }

    @Test
    fun theStoredStatisticsReallyReplaceTheMeasurement() {
        val settings = ScanEnhancementSettings(mode = EnhancementMode.AUTO_COLOR)
        val firstStatistics = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height,
            settings.autoTone
        ).statistics

        val ownMeasurement = ScanEnhancementEngine.enhance(
            argb = secondScene.pixels,
            width = secondScene.width,
            height = secondScene.height,
            settings = settings
        )
        val reused = ScanEnhancementEngine.enhance(
            argb = secondScene.pixels,
            width = secondScene.width,
            height = secondScene.height,
            settings = settings,
            toneStatistics = firstStatistics
        )

        assertNotEquals(
            "Precondition: the two pages must have different tone statistics",
            firstStatistics,
            ownMeasurement.report.tone
        )
        assertFalse(
            "A stored curve from another page must change the pixels",
            ownMeasurement.argb.contentEquals(reused.argb)
        )
        assertSame(firstStatistics, reused.report.tone)
    }

    @Test
    fun renderingWithStoredStatisticsIsDeterministic() {
        val settings = ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
        val stored = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height,
            settings.autoTone
        ).statistics

        val first = ScanEnhancementEngine.enhance(
            argb = secondScene.pixels,
            width = secondScene.width,
            height = secondScene.height,
            settings = settings,
            toneStatistics = stored
        )
        val second = ScanEnhancementEngine.enhance(
            argb = secondScene.pixels,
            width = secondScene.width,
            height = secondScene.height,
            settings = settings,
            toneStatistics = stored
        )

        assertArrayEquals("Two renders of one stored spec must be identical", first.argb, second.argb)
    }

    @Test
    fun reportingKeepsTheStoredPixelCount() {
        // The statistics belong to the page they were measured on, not to the
        // resolution a render happens to use. A 320x240 measurement therefore
        // stays 76800 even when it is applied to a 200x150 page.
        val stored = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height
        ).statistics

        val frame = ScanEnhancementEngine.enhance(
            argb = secondScene.pixels,
            width = secondScene.width,
            height = secondScene.height,
            toneStatistics = stored
        )

        assertEquals(firstScene.pixelCount, frame.report.tone.pixelCount)
        assertNotEquals(secondScene.pixelCount, frame.report.tone.pixelCount)
    }

    @Test
    fun contextForRebuildsTheSameCurve() {
        val analyzed = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height
        )
        val rebuilt = AutoTone.contextFor(analyzed.statistics)

        assertEquals(analyzed.curve, rebuilt.curve)
        assertEquals(analyzed.statistics, rebuilt.statistics)

        val tuned = AutoToneParams(strength = 0.4f, targetPaperLevel = 240)
        val analyzedWithParams = AutoTone.analyzeArgb(
            firstScene.pixels,
            firstScene.width,
            firstScene.height,
            tuned
        )
        assertEquals(analyzedWithParams.curve, AutoTone.contextFor(analyzedWithParams.statistics, tuned).curve)
    }

    @Test
    fun lumaOfMatchesTheEngineConversion() {
        val colors = intArrayOf(
            0xFF000000.toInt(),
            0xFFFFFFFF.toInt(),
            0x7F336699,
            0x00112233,
            0xFFC81E1E.toInt(),
            0x804080C0.toInt(),
            0xFF00FF00.toInt()
        )

        for (color in colors) {
            val statistics = AutoTone.analyzeArgb(intArrayOf(color), 1, 1).statistics
            assertEquals(
                "A single pixel image must report its own luma (color=${Integer.toHexString(color)})",
                AutoTone.lumaOf(color),
                statistics.inkLevel
            )
            assertEquals(AutoTone.lumaOf(color), statistics.paperLevel)
            assertEquals(1, statistics.pixelCount)
        }
    }
}
