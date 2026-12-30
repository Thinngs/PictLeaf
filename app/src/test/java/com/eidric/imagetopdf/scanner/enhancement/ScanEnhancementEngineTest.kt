package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end behaviour of the pure enhancement engine.
 *
 * The assertions are numeric and use the synthetic scene's ground truth:
 * background whiteness, ink retention, chroma change and edge energy. The engine
 * is tested on the JVM, so the Android adapter only has to own bitmaps.
 */
class ScanEnhancementEngineTest {

    // ------------------------------------------------------------------
    // AUTO_COLOR
    // ------------------------------------------------------------------

    @Test
    fun defaultSettingsUseAutoColor() {
        val scene = EnhancementScenes.document(width = 120, height = 120, coverage = 0.05f)
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height
        )

        assertEquals(EnhancementMode.AUTO_COLOR, frame.report.requestedMode)
        assertEquals(EnhancementMode.AUTO_COLOR, frame.report.appliedMode)
        assertNull(frame.report.binary)
    }

    @Test
    fun autoColorLiftsAGrayPageAndKeepsInkDark() {
        val scene = EnhancementScenes.document(
            width = 320,
            height = 400,
            coverage = 0.03f,
            paperLevel = 195,
            inkLevel = 50
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings.DEFAULT
        )
        val paper = EnhancementMetrics.meanPaperLuminance(scene, frame.argb)
        val ink = EnhancementMetrics.meanInkLuminance(scene, frame.argb)

        println("AUTO_COLOR paper=$paper ink=$ink")
        assertTrue("Paper should be near white, was $paper", paper > 238f)
        assertTrue("Ink must stay dark, was $ink", ink < 65f)
    }

    @Test
    fun autoColorKeepsTheInkHueAndChroma() {
        val scene = EnhancementScenes.document(
            width = 320,
            height = 320,
            coverage = 0.05f,
            paperLevel = 235,
            inkLevel = 45,
            inkColor = EnhancementScenes.opaqueRgb(200, 40, 40)
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings.DEFAULT
        )
        val chromaChange = EnhancementMetrics.meanInkChromaChange(scene, frame.argb)
        val chroma = EnhancementMetrics.meanInkChroma(scene, frame.argb)
        val redDominant = (0 until scene.pixelCount).all { index ->
            if (!scene.inkMask[index]) return@all true
            val pixel = frame.argb[index]
            val red = (pixel ushr 16) and 0xFF
            val green = (pixel ushr 8) and 0xFF
            red > green + 80
        }

        println("AUTO_COLOR chroma=$chroma change=$chromaChange")
        assertTrue("Chroma must be preserved, changed by $chromaChange", chromaChange < 2f)
        assertTrue("The red stamp must stay red, chroma was $chroma", chroma > 150f)
        assertTrue("Red must stay dominant", redDominant)
    }

    @Test
    fun autoColorDoesNotPushHighlightsBeyondWhite() {
        val scene = EnhancementScenes.document(
            width = 200,
            height = 200,
            coverage = 0.02f,
            paperLevel = 245,
            inkLevel = 40
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings.DEFAULT
        )

        for (pixel in frame.argb) {
            val red = (pixel ushr 16) and 0xFF
            val green = (pixel ushr 8) and 0xFF
            val blue = pixel and 0xFF
            assertTrue("Channels must stay in range", red in 0..255 && green in 0..255)
            assertTrue(
                "No channel may wrap around",
                red <= 255 && green <= 255 && blue <= 255
            )
        }
    }

    // ------------------------------------------------------------------
    // GRAYSCALE
    // ------------------------------------------------------------------

    @Test
    fun grayscaleOutputIsNeutralAndContrastImproved() {
        val scene = EnhancementScenes.document(
            width = 320,
            height = 400,
            coverage = 0.03f,
            paperLevel = 200,
            inkLevel = 50
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
        )
        val paper = EnhancementMetrics.meanPaperLuminance(scene, frame.argb)
        val ink = EnhancementMetrics.meanInkLuminance(scene, frame.argb)

        println("GRAY paper=$paper ink=$ink")
        for (pixel in frame.argb) {
            val red = (pixel ushr 16) and 0xFF
            val green = (pixel ushr 8) and 0xFF
            val blue = pixel and 0xFF
            assertEquals("Grayscale must be neutral (red)", green, red)
            assertEquals("Grayscale must be neutral (blue)", green, blue)
        }
        assertTrue("Paper should be lifted, was $paper", paper > 235f)
        assertTrue("Ink must stay dark, was $ink", ink < 65f)
        assertEquals(EnhancementMode.GRAYSCALE, frame.report.appliedMode)
    }

    @Test
    fun grayscaleKeepsLightPencilContrast() {
        val scene = EnhancementScenes.document(
            width = 320,
            height = 320,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 205
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
        )
        val paper = EnhancementMetrics.meanPaperLuminance(scene, frame.argb)
        val ink = EnhancementMetrics.meanInkLuminance(scene, frame.argb)

        println("GRAY pencil paper=$paper ink=$ink")
        assertTrue("The pencil must stay visibly darker, was $paper vs $ink", paper - ink > 30f)
        assertTrue("Paper must stay white", paper > 238f)
        assertTrue("The pencil must not be erased, was $ink", ink < 215f)
    }

    // ------------------------------------------------------------------
    // BLACK_AND_WHITE
    // ------------------------------------------------------------------

    @Test
    fun blackAndWhiteSeparatesSparseTextAtHalfOneAndFivePercent() {
        for (coverage in listOf(0.005f, 0.01f, 0.05f)) {
            val scene = EnhancementScenes.document(
                width = 600,
                height = 600,
                coverage = coverage,
                paperLevel = 235,
                inkLevel = 45
            )
            val frame = ScanEnhancementEngine.enhance(
                scene.pixels,
                scene.width,
                scene.height,
                ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
            )
            val report = frame.report
            assertEquals(EnhancementMode.BLACK_AND_WHITE, report.appliedMode)
            assertNotNull(report.binary)
            assertNull(
                "Coverage $coverage must not fall back: ${report.binary?.fallbackReason}",
                report.binary?.fallbackReason
            )

            val retention = EnhancementMetrics.binaryInkRetention(scene, frame.argb)
            val whiteRate = EnhancementMetrics.binaryBackgroundWhiteRate(scene, frame.argb)
            val blackRate = EnhancementMetrics.binaryBackgroundBlackRate(scene, frame.argb)
            println(
                "ENGINE bw coverage=$coverage retention=$retention white=$whiteRate " +
                    "black=$blackRate inkFraction=${report.binary?.inkFraction} " +
                    "noise=${report.noiseSigma}"
            )
            assertTrue("Text at $coverage was lost ($retention)", retention > 0.98f)
            assertTrue("Paper at $coverage turned black ($blackRate)", blackRate < 0.001f)
            assertTrue("Paper at $coverage must be white ($whiteRate)", whiteRate > 0.99f)
            for (pixel in frame.argb) {
                val level = EnhancementMetrics.luminance(pixel)
                assertTrue("Binary output must be two-level, saw $level", level == 0 || level == 255)
            }
        }
    }

    @Test
    fun blackAndWhiteNeverInvertsAWhitePage() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.02f,
            paperLevel = 235,
            inkLevel = 45
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )

        val mean = EnhancementMetrics.meanLuminance(frame.argb)
        val whiteRate = EnhancementMetrics.binaryBackgroundWhiteRate(scene, frame.argb)
        println("ENGINE bw meanLuma=$mean white=$whiteRate")
        assertTrue("A page cannot be mostly black ($mean)", mean > 200f)
        assertTrue("The background must be white ($whiteRate)", whiteRate > 0.98f)
    }

    @Test
    fun blackAndWhiteKeepsLightPencilAndColouredMarks() {
        val scenes = mapOf(
            "pencil" to EnhancementScenes.document(
                width = 400,
                height = 400,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 205
            ),
            "light blue pen" to EnhancementScenes.document(
                width = 400,
                height = 400,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 200,
                inkColor = EnhancementScenes.opaqueRgb(120, 160, 230)
            )
        )
        for ((label, scene) in scenes) {
            val frame = ScanEnhancementEngine.enhance(
                scene.pixels,
                scene.width,
                scene.height,
                ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
            )
            assertNull(
                "$label must stay binary (${frame.report.binary?.fallbackReason})",
                frame.report.binary?.fallbackReason
            )
            val retention = EnhancementMetrics.binaryInkRetention(scene, frame.argb)
            println("ENGINE bw $label retention=$retention")
            assertTrue("$label was erased (retention $retention)", retention > 0.9f)
        }
    }

    @Test
    fun blackAndWhiteFallsBackOnAColouredPage() {
        val scene = EnhancementScenes.coloredPage(
            width = 200,
            height = 200,
            color = EnhancementScenes.opaqueRgb(250, 230, 200)
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )

        assertEquals(EnhancementMode.GRAYSCALE, frame.report.appliedMode)
        assertEquals(
            BinarizationFallbackReason.COLORED_BACKGROUND,
            frame.report.binary?.fallbackReason
        )
        val mean = EnhancementMetrics.meanLuminance(frame.argb)
        assertTrue("The colored page must stay light, was $mean", mean > 180f)
    }

    @Test
    fun blackAndWhiteFallsBackOnALowContrastPhotoWithoutLosingText() {
        val scene = EnhancementScenes.document(
            width = 300,
            height = 300,
            coverage = 0.05f,
            paperLevel = 140,
            inkLevel = 120
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )

        assertEquals(EnhancementMode.GRAYSCALE, frame.report.appliedMode)
        assertEquals(
            BinarizationFallbackReason.TOO_LOW_CONTRAST,
            frame.report.binary?.fallbackReason
        )
        val paper = EnhancementMetrics.meanPaperLuminance(scene, frame.argb)
        val ink = EnhancementMetrics.meanInkLuminance(scene, frame.argb)
        println("ENGINE lowContrast paper=$paper ink=$ink")
        assertTrue("The fallback must keep the text visible, was $paper vs $ink", paper - ink > 15f)
    }

    @Test
    fun blackAndWhiteFallsBackOnADarkPage() {        val scene = EnhancementScenes.blank(width = 200, height = 200, level = 40)
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )

        assertEquals(EnhancementMode.GRAYSCALE, frame.report.appliedMode)
        assertEquals(
            BinarizationFallbackReason.TOO_DARK,
            frame.report.binary?.fallbackReason
        )
        val mean = EnhancementMetrics.meanLuminance(frame.argb)
        assertTrue("A dark page must not be inverted, was $mean", mean < 60f)
    }

    @Test
    fun blackAndWhiteIgnoresSharpening() {
        val scene = EnhancementScenes.document(
            width = 200,
            height = 200,
            coverage = 0.05f,
            paperLevel = 235,
            inkLevel = 45
        )
        val plain = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(
                mode = EnhancementMode.BLACK_AND_WHITE,
                sharpen = SharpenParams(amount = 0f)
            )
        )
        val sharpened = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(
                mode = EnhancementMode.BLACK_AND_WHITE,
                sharpen = SharpenParams(amount = 1.5f)
            )
        )

        assertArrayEquals(
            "Sharpening must not change a two-level result",
            plain.argb,
            sharpened.argb
        )
    }

    // ------------------------------------------------------------------
    // SHARPEN as a composable post-process
    // ------------------------------------------------------------------

    @Test
    fun sharpeningRaisesEdgeEnergyInAutoColor() {
        val scene = EnhancementScenes.document(
            width = 200,
            height = 200,
            coverage = 0.15f,
            paperLevel = 220,
            inkLevel = 60,
            softness = 1
        )
        val plain = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings.DEFAULT
        )
        val sharpened = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(sharpen = SharpenParams(amount = 1f))
        )

        val plainEnergy = EnhancementMetrics.meanAbsoluteNeighbourDifference(
            plain.argb,
            scene.width,
            scene.height
        )
        val sharpenedEnergy = EnhancementMetrics.meanAbsoluteNeighbourDifference(
            sharpened.argb,
            scene.width,
            scene.height
        )
        println("ENGINE sharpen plain=$plainEnergy sharpened=$sharpenedEnergy")
        assertTrue(
            "Sharpening must raise edge energy, was $plainEnergy -> $sharpenedEnergy",
            sharpenedEnergy > plainEnergy * 1.02
        )
    }

    @Test
    fun sharpeningDoesNotChangeACleanFlatPage() {
        val scene = EnhancementScenes.blank(width = 120, height = 120, level = 250)
        val plain = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings.DEFAULT
        )
        val sharpened = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(sharpen = SharpenParams(amount = 1.5f))
        )

        assertArrayEquals(plain.argb, sharpened.argb)
    }

    // ------------------------------------------------------------------
    // Ownership, determinism, opacity
    // ------------------------------------------------------------------

    @Test
    fun inputPixelsAreNotModifiedAndTheResultIsDeterministic() {
        val scene = EnhancementScenes.document(
            width = 160,
            height = 160,
            coverage = 0.05f,
            paperLevel = 210,
            inkLevel = 50,
            inkColor = EnhancementScenes.opaqueRgb(180, 60, 60)
        )
        val pixels = scene.pixels.copyOf()
        val settings = ScanEnhancementSettings(
            sharpen = SharpenParams(amount = 0.5f)
        )

        val first = ScanEnhancementEngine.enhance(pixels, scene.width, scene.height, settings)
        val second = ScanEnhancementEngine.enhance(pixels, scene.width, scene.height, settings)

        assertArrayEquals("The source array is read-only", scene.pixels, pixels)
        assertArrayEquals("Enhancement must be deterministic", first.argb, second.argb)
        assertTrue("Every output pixel must be opaque", EnhancementMetrics.allOpaque(first.argb))
    }

    @Test
    fun translucentPixelsAreCompositedOnWhite() {
        val width = 64
        val height = 64
        val pixels = IntArray(width * height) { 0x00000000 }

        for (mode in EnhancementMode.entries) {
            val frame = ScanEnhancementEngine.enhance(
                pixels,
                width,
                height,
                ScanEnhancementSettings(mode = mode)
            )
            assertTrue("Mode $mode must be opaque", EnhancementMetrics.allOpaque(frame.argb))
            for (pixel in frame.argb) {
                assertEquals(
                    "Transparent input becomes white paper in $mode",
                    255,
                    EnhancementMetrics.luminance(pixel)
                )
            }
        }
    }

    @Test
    fun checkpointExceptionsPropagateUnchanged() {
        val scene = EnhancementScenes.document(width = 64, height = 64, coverage = 0.1f)
        val pixels = scene.pixels.copyOf()
        var calls = 0

        assertThrows(IllegalStateException::class.java) {
            ScanEnhancementEngine.enhance(
                argb = pixels,
                width = scene.width,
                height = scene.height,
                settings = ScanEnhancementSettings.DEFAULT,
                checkpoint = {
                    calls++
                    if (calls >= 2) throw IllegalStateException("cancelled")
                }
            )
        }
        assertTrue("The checkpoint must have been called", calls >= 2)
        assertArrayEquals("A cancelled run must not modify the input", scene.pixels, pixels)
    }

    @Test
    fun rejectsInvalidInput() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementEngine.enhance(IntArray(4), 0, 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementEngine.enhance(IntArray(4), 3, 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanEnhancementEngine.enhance(IntArray(0), 2, 2)
        }
    }

    // ------------------------------------------------------------------
    // Special pages must not crash and must not invert
    // ------------------------------------------------------------------

    @Test
    fun pureWhitePageStaysWhiteInEveryMode() {
        val scene = EnhancementScenes.blank(width = 120, height = 120, level = 255)
        for (mode in EnhancementMode.entries) {
            val frame = ScanEnhancementEngine.enhance(
                scene.pixels,
                scene.width,
                scene.height,
                ScanEnhancementSettings(mode = mode)
            )
            val mean = EnhancementMetrics.meanLuminance(frame.argb)
            println("ENGINE white mode=$mode mean=$mean fallback=${frame.report.binary?.fallbackReason}")
            assertTrue("Mode $mode turned a white page dark ($mean)", mean > 250f)
        }
    }

    @Test
    fun nearWhiteNoisyPageStaysWhite() {
        val scene = EnhancementScenes.blank(
            width = 160,
            height = 160,
            level = 252,
            noise = EnhancementScenes.NoiseType.GAUSSIAN,
            noiseAmplitude = 2f
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )
        val mean = EnhancementMetrics.meanLuminance(frame.argb)
        println("ENGINE nearWhite mean=$mean fallback=${frame.report.binary?.fallbackReason}")
        assertTrue("A near-white page must stay white ($mean)", mean > 240f)
        for (pixel in frame.argb) {
            assertTrue(
                "No black speck may appear on a near-white page",
                EnhancementMetrics.luminance(pixel) > 200
            )
        }
    }

    @Test
    fun allBlackPageStaysBlack() {
        val scene = EnhancementScenes.blank(width = 100, height = 100, level = 0)
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )
        assertEquals(EnhancementMode.GRAYSCALE, frame.report.appliedMode)
        assertEquals(EnhancementMetrics.meanLuminance(frame.argb), 0f, 0.001f)
    }

    @Test
    fun reportCarriesTheMeasurements() {
        val scene = EnhancementScenes.document(
            width = 200,
            height = 200,
            coverage = 0.02f,
            paperLevel = 235,
            inkLevel = 45
        )
        val frame = ScanEnhancementEngine.enhance(
            scene.pixels,
            scene.width,
            scene.height,
            ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )
        val report = frame.report

        assertEquals(235, report.tone.paperLevel)
        assertEquals(45, report.tone.inkLevel)
        assertEquals(190, report.tone.contrast)
        assertTrue("Noise sigma should be zero on a clean page", report.noiseSigma < 1f)
        assertTrue("Ink fraction should be about 2 %", report.binary!!.inkFraction in 0.01f..0.04f)
        assertTrue("The window must be reported", report.binary!!.windowRadiusPx > 0)
        assertTrue(
            "The deep ink floor must sit well below the paper level, was " +
                "${report.binary!!.deepInkLevel}",
            report.binary!!.deepInkLevel in 48..80
        )
    }
}
