package com.eidric.imagetopdf.scanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for [ScanQuad]: normalization, pixel conversion, the canonical
 * corner order and the geometric rejection rules.
 */
class ScanQuadTest {

    private val topLeft = ScanPoint(0.2f, 0.1f)
    private val topRight = ScanPoint(0.8f, 0.1f)
    private val bottomRight = ScanPoint(0.8f, 0.9f)
    private val bottomLeft = ScanPoint(0.2f, 0.9f)

    private fun quad(): ScanQuad = ScanQuad.of(topLeft, topRight, bottomRight, bottomLeft)

    @Test
    fun fromUnorderedOrdersCornersIntoTopLeftTopRightBottomRightBottomLeft() {
        val quad = ScanQuad.fromUnordered(
            listOf(bottomLeft, topRight, topLeft, bottomRight)
        )

        assertEquals(topLeft, quad.topLeft)
        assertEquals(topRight, quad.topRight)
        assertEquals(bottomRight, quad.bottomRight)
        assertEquals(bottomLeft, quad.bottomLeft)
        assertEquals(listOf(topLeft, topRight, bottomRight, bottomLeft), quad.corners)
    }

    @Test
    fun portraitAndLandscapeQuadsKeepTheirOrientationSemantics() {
        val portrait = ScanQuad.of(
            ScanPoint(0.3f, 0.1f),
            ScanPoint(0.7f, 0.1f),
            ScanPoint(0.7f, 0.9f),
            ScanPoint(0.3f, 0.9f)
        )
        val landscape = ScanQuad.of(
            ScanPoint(0.05f, 0.3f),
            ScanPoint(0.95f, 0.3f),
            ScanPoint(0.95f, 0.7f),
            ScanPoint(0.05f, 0.7f)
        )

        assertTrue(portrait.isPortrait(1000, 1000))
        assertFalse(portrait.isLandscape(1000, 1000))
        assertTrue(landscape.isLandscape(1000, 1000))
        assertFalse(landscape.isPortrait(1000, 1000))
    }

    @Test
    fun axisAlignedQuadHasRightAnglesInPixelSpace() {
        val quad = quad()

        val angles = quad.interiorAnglesDegrees(widthPx = 1000, heightPx = 1000)

        angles.forEach { angle -> assertEquals(90f, angle, 0.01f) }
    }

    @Test
    fun normalizationAndPixelConversionRoundTrip() {
        val quad = quad()

        val pixels = quad.toPixelCorners(widthPx = 2000, heightPx = 1000)

        assertEquals(400f, pixels[0].x, 0.001f)
        assertEquals(100f, pixels[0].y, 0.001f)
        assertEquals(1600f, pixels[2].x, 0.001f)
        assertEquals(900f, pixels[2].y, 0.001f)

        val roundTripped = ScanQuad.fromPixelCorners(pixels, 2000, 1000)
        roundTripped.corners.forEachIndexed { index, corner ->
            assertEquals(quad.corners[index].x, corner.x, 1e-6f)
            assertEquals(quad.corners[index].y, corner.y, 1e-6f)
        }
    }

    @Test
    fun areaInPixelsScalesWithBothImageDimensions() {
        val quad = quad()

        assertEquals(0.48f, quad.areaNormalized, 1e-6f)
        assertEquals(0.48f * 2000f * 1000f, quad.areaPx(2000, 1000), 1f)
    }

    @Test
    fun edgeLengthsReflectPixelAspectRatio() {
        val quad = quad()

        val edges = quad.edgeLengthsPx(widthPx = 2000, heightPx = 1000)

        assertEquals(1200f, edges[0], 0.001f)
        assertEquals(800f, edges[1], 0.001f)
        assertEquals(1200f, edges[2], 0.001f)
        assertEquals(800f, edges[3], 0.001f)
        assertEquals(800f, quad.minEdgeLengthPx(2000, 1000), 0.001f)
        assertEquals(1200f, quad.maxEdgeLengthPx(2000, 1000), 0.001f)
    }

    @Test
    fun boundsAndContainmentWorkInNormalizedSpace() {
        val quad = quad()

        assertEquals(0.2f, quad.bounds.left, 1e-6f)
        assertEquals(0.1f, quad.bounds.top, 1e-6f)
        assertEquals(0.8f, quad.bounds.right, 1e-6f)
        assertEquals(0.9f, quad.bounds.bottom, 1e-6f)
        assertTrue(quad.containsNormalized(ScanPoint(0.5f, 0.5f)))
        assertFalse(quad.containsNormalized(ScanPoint(0.1f, 0.5f)))
    }

    @Test
    fun concaveQuadIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.of(
                ScanPoint(0.2f, 0.2f),
                ScanPoint(0.8f, 0.2f),
                ScanPoint(0.5f, 0.4f),
                ScanPoint(0.2f, 0.8f)
            )
        }
    }

    @Test
    fun bowTieIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.of(
                ScanPoint(0.2f, 0.2f),
                ScanPoint(0.8f, 0.8f),
                ScanPoint(0.8f, 0.2f),
                ScanPoint(0.2f, 0.8f)
            )
        }
    }

    @Test
    fun degenerateQuadIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.of(
                ScanPoint(0.1f, 0.5f),
                ScanPoint(0.4f, 0.5f),
                ScanPoint(0.7f, 0.5f),
                ScanPoint(0.9f, 0.5f)
            )
        }
    }

    @Test
    fun zeroAreaQuadIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.of(
                ScanPoint(0.3f, 0.3f),
                ScanPoint(0.7f, 0.7f),
                ScanPoint(0.7f, 0.7f),
                ScanPoint(0.3f, 0.3f)
            )
        }
    }

    @Test
    fun quadBelowTheMinimumMeaningfulAreaIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.of(
                ScanPoint(0.5f, 0.5f),
                ScanPoint(0.5005f, 0.5f),
                ScanPoint(0.5005f, 0.5005f),
                ScanPoint(0.5f, 0.5005f)
            )
        }
    }

    @Test
    fun cornersOutsideTheUnitSquareAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.of(
                ScanPoint(-0.01f, 0.1f),
                ScanPoint(0.8f, 0.1f),
                ScanPoint(0.8f, 0.9f),
                ScanPoint(0.2f, 0.9f)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.fromUnordered(
                listOf(
                    ScanPoint(0.2f, 0.1f),
                    ScanPoint(1.01f, 0.1f),
                    ScanPoint(0.8f, 0.9f),
                    ScanPoint(0.2f, 0.9f)
                )
            )
        }
    }

    @Test
    fun cornersExactlyOnTheImageEdgeAreAccepted() {
        val quad = ScanQuad.of(
            ScanPoint(0f, 0f),
            ScanPoint(1f, 0f),
            ScanPoint(1f, 1f),
            ScanPoint(0f, 1f)
        )

        assertEquals(1f, quad.areaNormalized, 1e-6f)
        assertEquals(0f, quad.topLeft.x, 0f)
        assertEquals(1f, quad.bottomRight.y, 0f)
    }

    @Test
    fun floatNoiseOutsideTheUnitSquareIsClamped() {
        val quad = ScanQuad.of(
            ScanPoint(-0.00001f, 0.1f),
            ScanPoint(1.00001f, 0.1f),
            ScanPoint(0.8f, 0.9f),
            ScanPoint(0.2f, 0.9f)
        )

        assertEquals(0f, quad.topLeft.x, 0f)
        assertEquals(1f, quad.topRight.x, 0f)
    }

    @Test
    fun pixelCornersOutsideTheImageAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQuad.fromPixelCorners(
                listOf(
                    ScanPoint(10f, 10f),
                    ScanPoint(1100f, 10f),
                    ScanPoint(900f, 900f),
                    ScanPoint(20f, 900f)
                ),
                widthPx = 1000,
                heightPx = 1000
            )
        }
    }

    @Test
    fun nonFiniteCoordinateIsRejectedAtPointConstruction() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanPoint(Float.NaN, 0.5f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanPoint(0.5f, Float.POSITIVE_INFINITY)
        }
    }

    @Test
    fun invalidImageDimensionsAreRejected() {
        val quad = quad()

        assertThrows(IllegalArgumentException::class.java) {
            quad.toPixelCorners(0, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            quad.areaPx(100, -1)
        }
    }

    @Test
    fun landscapeAndPortraitDependOnImageAspectRatio() {
        val squareNormalized = quad()

        assertTrue(squareNormalized.isLandscape(4000, 1000))
        assertTrue(squareNormalized.isPortrait(1000, 4000))
    }
}
