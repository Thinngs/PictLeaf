package com.eidric.imagetopdf.scanner.detection

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Host tests for luminance conversion and the analysis-image size rule.
 */
class GrayImageTest {

    @Test
    fun whiteAndBlackConvertToExpectedLuminance() {
        val white = GrayImage.fromArgb(1, 1, intArrayOf(0xFFFFFFFF.toInt()))
        val black = GrayImage.fromArgb(1, 1, intArrayOf(0xFF000000.toInt()))

        assertEquals(255f, white[0, 0], 0.001f)
        assertEquals(0f, black[0, 0], 0.001f)
    }

    @Test
    fun channelWeightsUseTheClassicLumaCoefficients() {
        val red = GrayImage.fromArgb(1, 1, intArrayOf(0xFFFF0000.toInt()))[0, 0]
        val green = GrayImage.fromArgb(1, 1, intArrayOf(0xFF00FF00.toInt()))[0, 0]
        val blue = GrayImage.fromArgb(1, 1, intArrayOf(0xFF0000FF.toInt()))[0, 0]

        assertEquals(0.299f * 255f, red, 0.01f)
        assertEquals(0.587f * 255f, green, 0.01f)
        assertEquals(0.114f * 255f, blue, 0.01f)
    }

    @Test
    fun transparentPixelsAreCompositedOnWhite() {
        // Fully transparent red is invisible; the page behind it is white.
        val transparent = GrayImage.fromArgb(1, 1, intArrayOf(0x00FF0000))[0, 0]
        assertEquals(255f, transparent, 0.001f)
    }

    @Test
    fun halfTransparentPixelIsBlendedWithWhite() {
        val halfRed = GrayImage.fromArgb(1, 1, intArrayOf(0x80FF0000.toInt()))[0, 0]

        // Red stays 255, green and blue become 127 after compositing on white.
        val expected = 0.299f * 255f + 0.587f * 127f + 0.114f * 127f
        assertEquals(expected, halfRed, 0.5f)
    }

    @Test
    fun luminanceArrayWrapsWithOrWithoutCopying() {
        val source = floatArrayOf(1f, 2f, 3f, 4f)
        val copied = GrayImage.fromLuminance(2, 2, source)
        source[0] = 99f
        assertEquals(1f, copied[0, 0], 0f)

        val ownedValues = floatArrayOf(5f, 6f, 7f, 8f)
        val owned = GrayImage.fromLuminance(2, 2, ownedValues, takeOwnership = true)
        ownedValues[0] = 42f
        assertEquals(42f, owned[0, 0], 0f)
    }

    @Test
    fun invalidDimensionsAndArraySizesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            GrayImage.fromArgb(0, 10, IntArray(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            GrayImage.fromArgb(2, 2, IntArray(3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            GrayImage(2, 2, FloatArray(3))
        }
    }

    @Test
    fun analysisImageIsOnlyDownscaledWhenNecessary() {
        val unchanged = AnalysisImageSize.forImage(800, 600, maxEdgePx = 1024)
        assertEquals(800, unchanged.width)
        assertEquals(600, unchanged.height)

        val portrait = AnalysisImageSize.forImage(3000, 4000, maxEdgePx = 1024)
        assertEquals(1024, portrait.longEdge)
        assertEquals(768, portrait.width)

        val landscape = AnalysisImageSize.forImage(4000, 3000, maxEdgePx = 1024)
        assertEquals(1024, landscape.longEdge)
        assertEquals(768, landscape.height)
    }

    @Test
    fun extremeAspectRatioKeepsAtLeastOnePixel() {
        val panorama = AnalysisImageSize.forImage(20_000, 10, maxEdgePx = 1024)

        assertEquals(1024, panorama.width)
        assertEquals(1, panorama.height)
    }

    @Test
    fun analysisImageSizeRejectsInvalidInput() {
        assertThrows(IllegalArgumentException::class.java) {
            AnalysisImageSize.forImage(0, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AnalysisImageSize.forImage(100, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AnalysisImageSize.forImage(100, 100, maxEdgePx = 0)
        }
    }

    @Test
    fun imageSizeRequiresPositiveDimensions() {
        assertThrows(IllegalArgumentException::class.java) { ImageSize(0, 10) }
        assertThrows(IllegalArgumentException::class.java) { ImageSize(10, -1) }
        assertEquals(10, ImageSize(10, 4).longEdge)
        assertEquals(10, ImageSize(4, 10).longEdge)
    }

    @Test
    fun diagonalIsTheHypotenuseOfTheImageSize() {
        val image = GrayImage(3, 4, FloatArray(12))
        assertEquals(5f, image.diagonalPx, 0.001f)
        assertArrayEquals(FloatArray(12), image.luminance, 0f)
    }
}
