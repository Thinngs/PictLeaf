package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the local adaptive binarizer.
 *
 * Every assertion compares the result with the scene's ground-truth ink mask:
 * text must stay black, paper must stay white, and inputs that fail the
 * document assumption must fall back to grayscale instead of being inverted.
 */
class SauvolaBinarizerTest {

    private val binarizer = SauvolaBinarizer()

    // ------------------------------------------------------------------
    // Window and margin arithmetic
    // ------------------------------------------------------------------

    @Test
    fun windowRadiusFollowsTheImageSizeAndTheExplicitOverride() {
        assertEquals(3, binarizer.windowRadiusPx(100, 100))
        assertEquals(6, binarizer.windowRadiusPx(600, 600))
        assertEquals(19, binarizer.windowRadiusPx(1920, 2560))
        assertEquals(64, binarizer.windowRadiusPx(8000, 8000))
        assertEquals(11, SauvolaBinarizer(BinarizationParams(windowRadiusPx = 11))
            .windowRadiusPx(600, 600))
    }

    @Test
    fun noiseMarginScalesWithSigmaAndIsCapped() {
        assertEquals(8f, binarizer.noiseMargin(0f), 0.001f)
        assertEquals(23f, binarizer.noiseMargin(6f), 0.001f)
        assertEquals(64f, binarizer.noiseMargin(1000f), 0.001f)
        assertEquals(18f, binarizer.maxThresholdOffset(0f), 0.001f)
        assertEquals(23f, binarizer.maxThresholdOffset(6f), 0.001f)
    }

    @Test
    fun deepInkLevelFollowsThePaperLevel() {
        assertEquals(71, binarizer.deepInkLevel(235))
        assertEquals(48, binarizer.deepInkLevel(120))
    }

    @Test
    fun assessRejectsInputsThatAreNotWhitePaperDocuments() {
        assertEquals(
            BinarizationFallbackReason.TOO_DARK,
            binarizer.assess(paperLevel = 80, inkLevel = 40, noiseSigma = 0f, paperChroma = 0f)
        )
        assertEquals(
            BinarizationFallbackReason.COLORED_BACKGROUND,
            binarizer.assess(paperLevel = 233, inkLevel = 200, noiseSigma = 0f, paperChroma = 50f)
        )
        assertEquals(
            BinarizationFallbackReason.TOO_LOW_CONTRAST,
            binarizer.assess(paperLevel = 200, inkLevel = 190, noiseSigma = 0f, paperChroma = 0f)
        )
        assertNull(
            binarizer.assess(paperLevel = 235, inkLevel = 45, noiseSigma = 0f, paperChroma = 2f)
        )
    }

    @Test
    fun rejectsInvalidCallArguments() {
        assertThrows(IllegalArgumentException::class.java) {
            binarizer.windowRadiusPx(0, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            binarizer.noiseMargin(-1f)
        }
        val scene = EnhancementScenes.blank(width = 20, height = 20, level = 200)
        assertThrows(IllegalArgumentException::class.java) {
            binarizer.binarize(
                luma = LumaFixtures.luma(scene),
                width = scene.width + 1,
                height = scene.height,
                statistics = LumaFixtures.statistics(scene),
                paperChroma = 0f,
                noiseSigma = 0f
            )
        }
    }

    // ------------------------------------------------------------------
    // Sparse text: the noiseFloor regression scenario
    // ------------------------------------------------------------------

    @Test
    fun sparseTextIsBinarizedWithoutFallback() {
        for (coverage in listOf(0.005f, 0.01f, 0.05f)) {
            val scene = EnhancementScenes.document(
                width = 600,
                height = 600,
                coverage = coverage,
                paperLevel = 235,
                inkLevel = 45
            )
            val outcome = LumaFixtures.binarize(scene)
            val mask = outcome.mask
            assertNotNull(
                "Coverage $coverage must stay binary, fell back to " +
                    "${outcome.fallbackReason}",
                mask
            )
            val output = binaryPixels(mask!!)
            val retention = EnhancementMetrics.binaryInkRetention(scene, output)
            val whiteRate = EnhancementMetrics.binaryBackgroundWhiteRate(scene, output)
            val blackRate = EnhancementMetrics.binaryBackgroundBlackRate(scene, output)

            println(
                "BIN sparse coverage=$coverage retained=$retention " +
                    "backgroundWhite=$whiteRate backgroundBlack=$blackRate " +
                    "inkFraction=${outcome.inkFraction} margin=${outcome.noiseMarginPx}"
            )
            assertTrue("Text at $coverage was lost (retention $retention)", retention > 0.98f)
            assertTrue("Paper at $coverage turned black ($blackRate)", blackRate < 0.001f)
            assertTrue("Paper at $coverage must be white ($whiteRate)", whiteRate > 0.99f)
            assertTrue(
                "Ink fraction ${outcome.inkFraction} should be near $coverage",
                outcome.inkFraction in (coverage * 0.5f)..(coverage * 1.6f)
            )
        }
    }

    @Test
    fun noiseAloneNeverCreatesInkOnACleanPage() {
        val scene = EnhancementScenes.blank(
            width = 400,
            height = 400,
            level = 235,
            noise = EnhancementScenes.NoiseType.GAUSSIAN,
            noiseAmplitude = 4f
        )
        val outcome = LumaFixtures.binarize(scene)

        assertTrue(
            "A noisy blank page should fall back to grayscale, reason " +
                "${outcome.fallbackReason}",
            outcome.fallbackReason != null
        )
    }

    // ------------------------------------------------------------------
    // Uneven illumination and shadows
    // ------------------------------------------------------------------

    @Test
    fun unevenLightingIsFlattened() {
        val cases = listOf(
            "left-to-right" to EnhancementScenes.document(
                width = 500,
                height = 400,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 45,
                lighting = EnhancementScenes.Lighting.LEFT_TO_RIGHT,
                lightingAmplitude = 25f
            ),
            "top-to-bottom" to EnhancementScenes.document(
                width = 500,
                height = 400,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 45,
                lighting = EnhancementScenes.Lighting.TOP_TO_BOTTOM,
                lightingAmplitude = 25f
            ),
            "vignette" to EnhancementScenes.document(
                width = 500,
                height = 400,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 45,
                lighting = EnhancementScenes.Lighting.VIGNETTE,
                lightingAmplitude = 30f
            ),
            "diagonal-gradient" to EnhancementScenes.document(
                width = 500,
                height = 400,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 45,
                lighting = EnhancementScenes.Lighting.DIAGONAL,
                lightingAmplitude = 20f
            )
        )

        for ((label, scene) in cases) {
            val outcome = LumaFixtures.binarize(scene)
            val mask = outcome.mask
            assertNotNull("$label must stay binary (${outcome.fallbackReason})", mask)
            val output = binaryPixels(mask!!)
            val whiteRate = EnhancementMetrics.binaryBackgroundWhiteRate(scene, output)
            val retention = EnhancementMetrics.binaryInkRetention(scene, output)
            println("BIN lighting=$label white=$whiteRate retention=$retention")
            assertTrue("$label paper was not white ($whiteRate)", whiteRate > 0.97f)
            assertTrue("$label text was lost ($retention)", retention > 0.95f)
        }
    }

    @Test
    fun aDeepShadowBandStaysWhite() {
        val scene = EnhancementScenes.document(
            width = 500,
            height = 500,
            coverage = 0.02f,
            paperLevel = 235,
            inkLevel = 45,
            shadowDepth = 0.45f,
            shadowCenter = 0.7f,
            shadowWidthFraction = 0.3f
        )
        val outcome = LumaFixtures.binarize(scene)
        val mask = outcome.mask
        assertNotNull("A shadow must not force a fallback (${outcome.fallbackReason})", mask)

        val output = binaryPixels(mask!!)
        val whiteRate = EnhancementMetrics.binaryBackgroundWhiteRate(scene, output)
        val retention = EnhancementMetrics.binaryInkRetention(scene, output)
        println("BIN shadow white=$whiteRate retention=$retention")
        assertTrue("The shadow band turned black ($whiteRate)", whiteRate > 0.95f)
        assertTrue("Text in the shadow was lost ($retention)", retention > 0.9f)
    }

    // ------------------------------------------------------------------
    // Light ink
    // ------------------------------------------------------------------

    @Test
    fun lightPencilStrokesSurvive() {
        val scene = EnhancementScenes.document(
            width = 500,
            height = 500,
            coverage = 0.02f,
            paperLevel = 235,
            inkLevel = 205
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull("Light pencil must stay binary, not fall back", outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val retention = EnhancementMetrics.binaryInkRetention(scene, output)
        println("BIN pencil retention=$retention")
        assertTrue("Pencil strokes were erased (retention $retention)", retention > 0.9f)
    }

    @Test
    fun lightColouredPenMarksAreKept() {
        val marks = mapOf(
            "light blue" to EnhancementScenes.opaqueRgb(120, 160, 230),
            "light red" to EnhancementScenes.opaqueRgb(230, 150, 150)
        )
        for ((label, color) in marks) {
            val scene = EnhancementScenes.document(
                width = 500,
                height = 500,
                coverage = 0.02f,
                paperLevel = 235,
                inkLevel = 200,
                inkColor = color
            )
            val outcome = LumaFixtures.binarize(scene)
            assertNull("$label must stay binary", outcome.fallbackReason)
            val output = binaryPixels(outcome.mask!!)
            val retention = EnhancementMetrics.binaryInkRetention(scene, output)
            println("BIN pen=$label retention=$retention")
            assertTrue("$label was erased (retention $retention)", retention > 0.85f)
        }
    }

    @Test
    fun onePixelThinLinesAreKept() {
        val scene = EnhancementScenes.thinLines(
            width = 600,
            height = 600,
            coverage = 0.01f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.GAUSSIAN,
            noiseAmplitude = 2f
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull("Thin lines must stay binary", outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val retention = EnhancementMetrics.binaryInkRetention(scene, output)
        println("BIN thinLines retention=$retention")
        assertTrue("Thin lines were deleted (retention $retention)", retention > 0.85f)
    }

    // ------------------------------------------------------------------
    // Noise and texture
    // ------------------------------------------------------------------

    @Test
    fun gaussianNoiseIsNotTurnedIntoInk() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.GAUSSIAN,
            noiseAmplitude = 6f
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull("A noisy but valid page must stay binary", outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val blackRate = EnhancementMetrics.binaryBackgroundBlackRate(scene, output)
        val retention = EnhancementMetrics.binaryInkRetention(scene, output)
        println("BIN gaussian6 blackRate=$blackRate retention=$retention")
        assertTrue("Noise became black dots ($blackRate)", blackRate < 0.002f)
        assertTrue("Text was lost in the noise ($retention)", retention > 0.95f)
    }

    @Test
    fun uniformNoiseIsNotTurnedIntoInk() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.UNIFORM,
            noiseAmplitude = 12f
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull(outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val blackRate = EnhancementMetrics.binaryBackgroundBlackRate(scene, output)
        println("BIN uniform12 blackRate=$blackRate")
        assertTrue("Uniform noise became black dots ($blackRate)", blackRate < 0.002f)
    }

    @Test
    fun paperTextureIsNotTurnedIntoInk() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.PAPER_TEXTURE,
            noiseAmplitude = 8f
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull("Paper texture must not force a fallback", outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val blackRate = EnhancementMetrics.binaryBackgroundBlackRate(scene, output)
        println("BIN texture blackRate=$blackRate")
        assertTrue("Paper grain became black ($blackRate)", blackRate < 0.01f)
    }

    @Test
    fun jpegArtifactsAreNotTurnedIntoInk() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.JPEG_LIKE,
            noiseAmplitude = 8f
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull(outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val blackRate = EnhancementMetrics.binaryBackgroundBlackRate(scene, output)
        println("BIN jpegLike blackRate=$blackRate")
        assertTrue("Blocking became black ($blackRate)", blackRate < 0.02f)
    }

    @Test
    fun isolatedSpecksAreRemovedAndBecomeANoInkFallback() {
        val scene = EnhancementScenes.speckled(
            width = 400,
            height = 400,
            density = 0.001f,
            paperLevel = 235,
            inkLevel = 60,
            noiseAmplitude = 2f
        )
        val outcome = LumaFixtures.binarize(scene)

        println("BIN specks fallback=${outcome.fallbackReason}")
        assertEquals(
            "Isolated dust must be treated as noise, not ink",
            BinarizationFallbackReason.NO_INK_FOUND,
            outcome.fallbackReason
        )
    }

    // ------------------------------------------------------------------
    // Document assumption failures
    // ------------------------------------------------------------------

    @Test
    fun allBlackPageFallsBackToGrayscale() {
        val scene = EnhancementScenes.blank(width = 200, height = 200, level = 8)
        val outcome = LumaFixtures.binarize(scene)

        assertEquals(BinarizationFallbackReason.TOO_DARK, outcome.fallbackReason)
        assertNull(outcome.mask)
    }

    @Test
    fun darkPageFallsBackToGrayscale() {
        val scene = EnhancementScenes.blank(width = 200, height = 200, level = 70)
        val outcome = LumaFixtures.binarize(scene)

        assertEquals(BinarizationFallbackReason.TOO_DARK, outcome.fallbackReason)
    }

    @Test
    fun aLowContrastPhotoFallsBackInsteadOfHardThresholding() {
        val scene = EnhancementScenes.document(
            width = 300,
            height = 300,
            coverage = 0.05f,
            paperLevel = 140,
            inkLevel = 120
        )
        val outcome = LumaFixtures.binarize(scene)

        assertEquals(
            "A 20-level paper/ink separation is below the noise margin",
            BinarizationFallbackReason.TOO_LOW_CONTRAST,
            outcome.fallbackReason
        )
    }

    @Test
    fun colouredBackgroundFallsBackToGrayscale() {        val scene = EnhancementScenes.coloredPage(
            width = 300,
            height = 300,
            color = EnhancementScenes.opaqueRgb(250, 230, 200)
        )
        val outcome = LumaFixtures.binarize(scene)

        assertEquals(BinarizationFallbackReason.COLORED_BACKGROUND, outcome.fallbackReason)
    }

    @Test
    fun darkBluePageDoesNotBecomeWhiteTextOnBlack() {
        val scene = EnhancementScenes.coloredPage(
            width = 300,
            height = 300,
            color = EnhancementScenes.opaqueRgb(40, 70, 200)
        )
        val outcome = LumaFixtures.binarize(scene)

        assertNotNull("A blue page is not a white-paper document", outcome.fallbackReason)
        assertTrue(
            "It must be rejected as too dark, not inverted, was ${outcome.fallbackReason}",
            outcome.fallbackReason == BinarizationFallbackReason.TOO_DARK ||
                outcome.fallbackReason == BinarizationFallbackReason.COLORED_BACKGROUND
        )
    }

    @Test
    fun majorityInkPageFallsBackInsteadOfInverting() {
        val scene = EnhancementScenes.block(
            width = 300,
            height = 300,
            areaFraction = 0.6f,
            blockColor = EnhancementScenes.opaque(45),
            paperLevel = 235
        )
        val outcome = LumaFixtures.binarize(scene)

        assertEquals(BinarizationFallbackReason.TOO_MUCH_INK, outcome.fallbackReason)
    }

    @Test
    fun aColouredStampIsInkNotPaper() {
        val scene = EnhancementScenes.block(
            width = 480,
            height = 640,
            areaFraction = 0.05f,
            blockColor = EnhancementScenes.opaqueRgb(170, 20, 20),
            paperLevel = 235
        )
        val outcome = LumaFixtures.binarize(scene)
        assertNull("A stamp on white paper is a valid document", outcome.fallbackReason)

        val output = binaryPixels(outcome.mask!!)
        val retention = EnhancementMetrics.binaryRetentionOf(scene.inkMask, output)
        val whiteRate = EnhancementMetrics.binaryBackgroundWhiteRate(scene, output)
        println("BIN stamp retention=$retention white=$whiteRate")
        assertTrue("The stamp disappeared (retention $retention)", retention > 0.98f)
        assertTrue("The paper around the stamp turned black ($whiteRate)", whiteRate > 0.98f)
    }

    private fun binaryPixels(mask: ByteArray): IntArray {
        val output = IntArray(mask.size)
        for (index in mask.indices) {
            output[index] = if (mask[index].toInt() != 0) {
                EnhancementScenes.opaque(0)
            } else {
                EnhancementScenes.opaque(255)
            }
        }
        return output
    }
}
