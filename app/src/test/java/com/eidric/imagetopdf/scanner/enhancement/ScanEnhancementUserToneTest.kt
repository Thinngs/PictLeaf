package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Host tests of the independent **user** brightness/contrast layer.
 *
 * These are pixel/LUT tests, not parameter tests: the defect they guard against
 * is a slider whose [ScanEnhancementSettings] value changes while the rendered
 * pixels (or the tone LUT) stay identical.
 *
 * The engine is fed explicit [ToneStatistics] so every paper level is covered
 * deterministically, including the bright pages on which the automatic tone
 * curve is the identity and the old `targetPaperLevel`/`maxGain` mapping was a
 * no-op.
 */
class ScanEnhancementUserToneTest {

    /** Paper levels the automatic curve has to cope with (90th percentile). */
    private val paperLevels = intArrayOf(255, 250, 230, 180, 140)

    /** Intermediate grays: never only pure black/white, never saturated. */
    private val graySteps = intArrayOf(16, 32, 64, 96, 128, 160, 192, 224, 240)

    private fun statistics(paperLevel: Int, inkLevel: Int = 12): ToneStatistics =
        ToneStatistics(
            pixelCount = 1_000,
            meanLuma = (paperLevel + inkLevel) / 2f,
            stdDevLuma = 40f,
            paperLevel = paperLevel,
            inkLevel = inkLevel
        )

    private fun grayPixels(levels: IntArray): IntArray = IntArray(levels.size) { index ->
        val level = levels[index]
        0xFF000000.toInt() or (level shl 16) or (level shl 8) or level
    }

    private fun settings(
        mode: EnhancementMode = EnhancementMode.AUTO_COLOR,
        brightness: Float = 0f,
        contrast: Float = 0f
    ): ScanEnhancementSettings = ScanEnhancementSettings(
        mode = mode,
        brightness = brightness,
        contrast = contrast
    )

    private fun render(
        pixels: IntArray,
        settings: ScanEnhancementSettings,
        tone: ToneStatistics,
        width: Int = pixels.size,
        height: Int = 1
    ): IntArray = ScanEnhancementEngine.enhance(
        argb = pixels,
        width = width,
        height = height,
        settings = settings,
        toneStatistics = tone
    ).argb

    private fun luminance(pixel: Int): Int = EnhancementMetrics.luminance(pixel)

    // ------------------------------------------------------------------
    // Neutral default: the S2 output must not change
    // ------------------------------------------------------------------

    @Test
    fun neutralUserToneKeepsTheExistingOutputForEveryPaperLevel() {
        for (paper in paperLevels) {
            val pixels = grayPixels(graySteps)
            val baseline = render(pixels, ScanEnhancementSettings(), statistics(paper))
            val explicit = render(pixels, settings(brightness = 0f, contrast = 0f), statistics(paper))

            assertArrayEquals("paper=$paper must be unchanged at neutral", baseline, explicit)
        }
    }

    @Test
    fun neutralUserToneIsBitIdenticalInGrayscaleAndOriginalToo() {
        val pixels = grayPixels(graySteps) + intArrayOf(0xFFFF0000.toInt(), 0xFF0040FF.toInt())
        for (mode in listOf(
            EnhancementMode.GRAYSCALE,
            EnhancementMode.ORIGINAL,
            EnhancementMode.BLACK_AND_WHITE
        )) {
            val baseline = render(pixels, ScanEnhancementSettings(mode = mode), statistics(230))
            val explicit = render(pixels, settings(mode = mode), statistics(230))
            assertArrayEquals("mode=$mode must be unchanged at neutral", baseline, explicit)
        }
    }

    // ------------------------------------------------------------------
    // Brightness really moves intermediate grays in both directions
    // ------------------------------------------------------------------

    @Test
    fun brightnessDarkensAndBrightensIntermediateGraysForEveryPaperLevel() {
        for (paper in paperLevels) {
            val pixels = grayPixels(intArrayOf(128))
            val base = luminance(render(pixels, settings(), statistics(paper))[0])

            val darker = luminance(
                render(pixels, settings(brightness = -1f), statistics(paper))[0]
            )
            val brighter = luminance(
                render(pixels, settings(brightness = 1f), statistics(paper))[0]
            )

            assertTrue("paper=$paper: -1 must darken ($darker vs $base)", darker < base)
            assertTrue("paper=$paper: +1 must brighten ($brighter vs $base)", brighter > base)
        }
    }

    @Test
    fun brightnessMovesTheWholeGrayRampWithoutInvertingIt() {
        val pixels = grayPixels(graySteps)
        val darker = render(pixels, settings(brightness = -0.5f), statistics(250))
        val brighter = render(pixels, settings(brightness = 0.5f), statistics(250))

        var previousDark = -1
        var previousBright = -1
        for (index in graySteps.indices) {
            val dark = luminance(darker[index])
            val bright = luminance(brighter[index])
            assertTrue("The ramp must stay ordered", dark >= previousDark)
            assertTrue("The ramp must stay ordered", bright >= previousBright)
            assertTrue("A darker setting cannot be brighter: $dark >= $bright", dark <= bright)
            previousDark = dark
            previousBright = bright
        }
        assertTrue("At least one level must stay below its source", luminance(darker[0]) < 16)
        assertTrue("At least one level must be lifted", luminance(brighter.last()) > 240)
    }

    // ------------------------------------------------------------------
    // Contrast really changes the distance between mid tones
    // ------------------------------------------------------------------

    @Test
    fun contrastCompressesAndExpandsTheDistanceBetweenMidTones() {
        for (paper in paperLevels) {
            val pixels = grayPixels(intArrayOf(64, 192))
            val base = render(pixels, settings(), statistics(paper))
            val baseDistance = abs(luminance(base[1]) - luminance(base[0]))

            val compressed = render(pixels, settings(contrast = -1f), statistics(paper))
            val expanded = render(pixels, settings(contrast = 1f), statistics(paper))

            val compressedDistance = abs(luminance(compressed[1]) - luminance(compressed[0]))
            val expandedDistance = abs(luminance(expanded[1]) - luminance(expanded[0]))

            assertTrue(
                "paper=$paper: -1 must compress ($compressedDistance vs $baseDistance)",
                compressedDistance < baseDistance
            )
            assertTrue(
                "paper=$paper: +1 must expand ($expandedDistance vs $baseDistance)",
                expandedDistance > baseDistance
            )
        }
    }

    // ------------------------------------------------------------------
    // Saturation, colour and modes
    // ------------------------------------------------------------------

    @Test
    fun saturatedBlackAndWhiteCannotMoveFurther() {
        val black = render(
            grayPixels(intArrayOf(0)),
            settings(brightness = -1f, contrast = 1f),
            statistics(230)
        )
        val white = render(
            grayPixels(intArrayOf(255)),
            settings(brightness = 1f, contrast = 1f),
            statistics(230)
        )

        assertEquals(0, luminance(black[0]))
        assertEquals(255, luminance(white[0]))
    }

    @Test
    fun autoColorKeepsTheChannelDifferencesWhenNoChannelClips() {
        // (140, 90, 60): mid tones, no channel near 0 or 255.
        val pixel = 0xFF8C5A3C.toInt()
        for (paper in paperLevels) {
            val base = render(intArrayOf(pixel), settings(), statistics(paper))[0]
            val moved = render(intArrayOf(pixel), settings(brightness = -0.2f), statistics(paper))[0]

            assertEquals(
                "paper=$paper: the red/green difference must be preserved",
                red(base) - green(base),
                red(moved) - green(moved)
            )
            assertEquals(
                "paper=$paper: the green/blue difference must be preserved",
                green(base) - blue(base),
                green(moved) - blue(moved)
            )
        }
    }

    @Test
    fun grayscaleStaysNeutralWithUserTone() {
        val pixels = intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt())
        val output = render(pixels, settings(EnhancementMode.GRAYSCALE, 0.5f, -0.5f), statistics(230))

        for (pixel in output) {
            assertEquals("GRAYSCALE must stay neutral", red(pixel), green(pixel))
            assertEquals("GRAYSCALE must stay neutral", green(pixel), blue(pixel))
        }
    }

    @Test
    fun originalIgnoresTheUserToneCompletely() {
        val pixels = grayPixels(graySteps)
        val plain = render(pixels, settings(EnhancementMode.ORIGINAL), statistics(230))
        val tuned = render(pixels, settings(EnhancementMode.ORIGINAL, -1f, 1f), statistics(230))

        assertArrayEquals("ORIGINAL must not apply a user tone", plain, tuned)
    }

    @Test
    fun theBinaryPathIgnoresTheHiddenUserTone() {
        val scene = EnhancementScenes.document(
            width = 600,
            height = 600,
            coverage = 0.05f,
            paperLevel = 235,
            inkLevel = 45
        )
        val plain = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )
        val tuned = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            settings(EnhancementMode.BLACK_AND_WHITE, -1f, 1f)
        )

        assertEquals("Precondition: this scene must binarize", EnhancementMode.BLACK_AND_WHITE, plain.report.appliedMode)
        assertArrayEquals(plain.argb, tuned.argb)
    }

    @Test
    fun theGrayscaleFallbackOfBlackAndWhiteIgnoresTheHiddenUserTone() {
        // A uniform mid page fails the paper/ink contrast guard, so the engine
        // emits grayscale. Brightness is hidden in this mode and must not change
        // the fallback output.
        val pixels = grayPixels(intArrayOf(120))
        val plain = ScanEnhancementEngine.enhance(
            pixels,
            1,
            1,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE),
            toneStatistics = statistics(120, inkLevel = 120)
        )
        val tuned = ScanEnhancementEngine.enhance(
            pixels,
            1,
            1,
            settings(EnhancementMode.BLACK_AND_WHITE, -1f, 1f),
            toneStatistics = statistics(120, inkLevel = 120)
        )

        assertEquals(EnhancementMode.GRAYSCALE, plain.report.appliedMode)
        assertEquals(EnhancementMode.GRAYSCALE, tuned.report.appliedMode)
        assertArrayEquals(plain.argb, tuned.argb)
    }

    // ------------------------------------------------------------------
    // LUT properties: monotone, bounded, deterministic, effective
    // ------------------------------------------------------------------

    @Test
    fun theUserToneCurveStaysMonotoneAndBoundedForEveryPaperLevel() {
        for (paper in paperLevels) {
            val base = ToneCurve.build(
                inkLevel = 12,
                paperLevel = paper,
                targetPaperLevel = 246,
                maxGain = 1.5f,
                strength = 1f
            )
            for (brightness in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
                for (contrast in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
                    val curve = base.adjusted(brightness, contrast)
                    var previous = -1
                    for (level in 0 until ToneCurve.LEVELS) {
                        val value = curve[level]
                        assertTrue("LUT value out of range: $value", value in 0..255)
                        assertTrue("LUT must be monotone at $level", value >= previous)
                        previous = value
                    }
                }
            }
            // Neutral is the exact base curve, not a re-rounded copy.
            assertEquals(base.lut.toList(), base.adjusted(0f, 0f).lut.toList())
        }
    }

    @Test
    fun theUserToneCurveIsDeterministic() {
        val base = ToneCurve.build(12, 250, 246, 1.5f, 1f)
        val first = base.adjusted(-0.3f, 0.4f)
        val second = base.adjusted(-0.3f, 0.4f)
        assertEquals(first.lut.toList(), second.lut.toList())
        assertEquals(first, second)
    }

    @Test
    fun theUserToneCurveAlwaysChangesABrightPageRegressionGuard() {
        // The S6-R1-02/03 defect: on a page whose automatic curve is the identity
        // (paper 255) the old mapping changed nothing. The user LUT must change.
        for (paper in paperLevels) {
            val base = ToneCurve.build(12, paper, 246, 1.5f, 1f)
            assertNotEquals(
                "paper=$paper: -0.5 brightness must change the LUT",
                base.lut.toList(),
                base.adjusted(-0.5f, 0f).lut.toList()
            )
            assertNotEquals(
                "paper=$paper: +0.5 contrast must change the LUT",
                base.lut.toList(),
                base.adjusted(0f, 0.5f).lut.toList()
            )
        }
    }

    @Test
    fun theUserToneCurveRejectsOutOfRangeValues() {
        val base = ToneCurve.IDENTITY
        for (value in listOf(-1.01f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrowsIllegalArgument { base.adjusted(value, 0f) }
            assertThrowsIllegalArgument { base.adjusted(0f, value) }
        }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected IllegalArgumentException")
    }

    private fun red(pixel: Int): Int = (pixel ushr 16) and 0xFF
    private fun green(pixel: Int): Int = (pixel ushr 8) and 0xFF
    private fun blue(pixel: Int): Int = pixel and 0xFF
}
