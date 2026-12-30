package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests of the fit layout that connects the editor image, its crop overlay
 * and the pointer input.
 *
 * Every coordinate space the editor touches is pure Kotlin, so the whole
 * transformation is pinned down here instead of relying on a device test.
 */
class PreviewLayoutTest {

    private fun quad(
        topLeft: ScanPoint,
        topRight: ScanPoint,
        bottomRight: ScanPoint,
        bottomLeft: ScanPoint
    ): ScanQuad = ScanQuad.of(topLeft, topRight, bottomRight, bottomLeft)

    // ------------------------------------------------------------------
    // Fit / aspect ratio handling
    // ------------------------------------------------------------------

    @Test
    fun aLandscapeImageInAPortraitCanvasIsLetterboxed() {
        val layout = PreviewLayout.of(
            imageWidth = 4000,
            imageHeight = 3000,
            canvasWidth = 1000f,
            canvasHeight = 1000f
        )

        assertTrue(layout.isValid)
        assertEquals(1000f, layout.drawWidth, 1e-3f)
        assertEquals(750f, layout.drawHeight, 1e-3f)
        assertEquals(0f, layout.offsetX, 1e-3f)
        assertEquals(125f, layout.offsetY, 1e-3f)
        assertEquals(0.25f, layout.scale, 1e-6f)
    }

    @Test
    fun aPortraitImageInALandscapeCanvasIsPillarboxed() {
        val layout = PreviewLayout.of(
            imageWidth = 3000,
            imageHeight = 4000,
            canvasWidth = 1000f,
            canvasHeight = 1000f
        )

        assertTrue(layout.isValid)
        assertEquals(750f, layout.drawWidth, 1e-3f)
        assertEquals(1000f, layout.drawHeight, 1e-3f)
        assertEquals(125f, layout.offsetX, 1e-3f)
        assertEquals(0f, layout.offsetY, 1e-3f)
    }

    @Test
    fun aSquareImageInASquareCanvasFillsItExactly() {
        val layout = PreviewLayout.of(800, 800, 600f, 600f)

        assertTrue(layout.isValid)
        assertEquals(600f, layout.drawWidth, 1e-3f)
        assertEquals(600f, layout.drawHeight, 1e-3f)
        assertEquals(0f, layout.offsetX, 1e-3f)
        assertEquals(0f, layout.offsetY, 1e-3f)
    }

    @Test
    fun aLandscapeImageInASquareCanvasKeepsItsAspectRatio() {
        val layout = PreviewLayout.of(2000, 1000, 500f, 900f)

        assertTrue(layout.isValid)
        assertEquals(500f, layout.drawWidth, 1e-3f)
        assertEquals(250f, layout.drawHeight, 1e-3f)
        assertEquals(0f, layout.offsetX, 1e-3f)
        assertEquals(325f, layout.offsetY, 1e-3f)
    }

    // ------------------------------------------------------------------
    // Invalid sizes
    // ------------------------------------------------------------------

    @Test
    fun zeroCanvasSizeIsInvalidAndNeverDividesByZero() {
        val layout = PreviewLayout.of(1000, 1000, 0f, 0f)

        assertFalse(layout.isValid)
        assertEquals(0f, layout.normalizedXOf(10f), 0f)
        assertEquals(0f, layout.normalizedYOf(10f), 0f)
        assertEquals(0f, layout.canvasXOf(0.5f), 0f)
        assertEquals(0f, layout.canvasYOf(0.5f), 0f)
        assertEquals(0f, layout.scale, 0f)
    }

    @Test
    fun invalidImageSizesAreRejected() {
        assertFalse(PreviewLayout.of(0, 1000, 500f, 500f).isValid)
        assertFalse(PreviewLayout.of(1000, 0, 500f, 500f).isValid)
        assertFalse(PreviewLayout.of(-10, 1000, 500f, 500f).isValid)
        assertFalse(PreviewLayout.of(1000, -10, 500f, 500f).isValid)
    }

    @Test
    fun nonFiniteCanvasSizesAreRejected() {
        assertFalse(PreviewLayout.of(1000, 1000, Float.NaN, 500f).isValid)
        assertFalse(PreviewLayout.of(1000, 1000, 500f, Float.NaN).isValid)
        assertFalse(PreviewLayout.of(1000, 1000, Float.POSITIVE_INFINITY, 500f).isValid)
        assertFalse(PreviewLayout.of(1000, 1000, 500f, Float.NEGATIVE_INFINITY).isValid)
    }

    @Test
    fun anInvalidLayoutReturnsFiniteClampedCoordinates() {
        val layout = PreviewLayout.INVALID
        val point = layout.toNormalized(Float.NaN, Float.NaN)

        assertTrue(point.x.isFinite())
        assertTrue(point.y.isFinite())
        assertEquals(0f, point.x, 0f)
        assertEquals(0f, point.y, 0f)
    }

    // ------------------------------------------------------------------
    // Round trips
    // ------------------------------------------------------------------

    @Test
    fun theFourCornersRoundTrip() {
        val layout = PreviewLayout.of(4032, 3024, 1080f, 1920f)
        val corners = listOf(
            ScanPoint(0f, 0f),
            ScanPoint(1f, 0f),
            ScanPoint(1f, 1f),
            ScanPoint(0f, 1f)
        )

        for (corner in corners) {
            val canvas = layout.toCanvas(corner)
            val back = layout.toNormalized(canvas.x, canvas.y)
            assertEquals(corner.x, back.x, 1e-3f)
            assertEquals(corner.y, back.y, 1e-3f)
        }
    }

    @Test
    fun twentyInteriorPointsRoundTrip() {
        val layout = PreviewLayout.of(1600, 1200, 977f, 1591f)
        val points = ArrayList<ScanPoint>(20)
        for (row in 0 until 4) {
            for (column in 0 until 5) {
                points += ScanPoint(
                    x = 0.05f + column * 0.2f,
                    y = 0.08f + row * 0.24f
                )
            }
        }
        assertEquals(20, points.size)

        for (point in points) {
            val canvas = layout.toCanvas(point)
            assertTrue("drawing must stay inside the canvas", canvas.x in 0f..977f)
            assertTrue("drawing must stay inside the canvas", canvas.y in 0f..1591f)
            val back = layout.toNormalized(canvas.x, canvas.y)
            assertEquals("x of $point", point.x, back.x, 1e-3f)
            assertEquals("y of $point", point.y, back.y, 1e-3f)
        }
    }

    @Test
    fun touchesOutsideTheImageAreClampedOntoItsEdge() {
        val layout = PreviewLayout.of(4000, 3000, 1000f, 1000f)

        val above = layout.toNormalized(500f, -200f)
        assertEquals(0.5f, above.x, 1e-3f)
        assertEquals(0f, above.y, 1e-3f)

        val beyondRight = layout.toNormalized(5000f, 500f)
        assertEquals(1f, beyondRight.x, 1e-3f)
        assertEquals(0.5f, beyondRight.y, 1e-3f)

        val below = layout.toNormalized(500f, 5000f)
        assertEquals(1f, below.y, 1e-3f)

        val left = layout.toNormalized(-500f, 500f)
        assertEquals(0f, left.x, 1e-3f)
    }

    // ------------------------------------------------------------------
    // Corner hit testing
    // ------------------------------------------------------------------

    @Test
    fun aCornerIsHitWithinTheTouchRadiusOnly() {
        val layout = PreviewLayout.of(1000, 1000, 500f, 500f)
        val quad = quad(
            ScanPoint(0.1f, 0.1f),
            ScanPoint(0.9f, 0.1f),
            ScanPoint(0.9f, 0.9f),
            ScanPoint(0.1f, 0.9f)
        )
        val topLeft = layout.toCanvas(quad.topLeft)

        assertEquals(
            QuadCorner.TOP_LEFT,
            cornerAt(layout, quad, topLeft.x, topLeft.y, radiusPx = 24f)
        )
        assertEquals(
            QuadCorner.TOP_LEFT,
            cornerAt(layout, quad, topLeft.x + 20f, topLeft.y + 10f, radiusPx = 24f)
        )
        assertNull(
            "A miss must not start a drag",
            cornerAt(layout, quad, topLeft.x + 40f, topLeft.y + 40f, radiusPx = 24f)
        )
        assertNull(
            "The centre of the quad is not a handle",
            cornerAt(layout, quad, 250f, 250f, radiusPx = 24f)
        )
    }

    @Test
    fun theNearestCornerWinsWhenTwoHandlesAreClose() {
        val layout = PreviewLayout.of(1000, 1000, 500f, 500f)
        val quad = quad(
            ScanPoint(0.1f, 0.1f),
            ScanPoint(0.14f, 0.1f),
            ScanPoint(0.14f, 0.14f),
            ScanPoint(0.1f, 0.14f)
        )
        val topRight = layout.toCanvas(quad.topRight)

        assertEquals(
            QuadCorner.TOP_RIGHT,
            cornerAt(layout, quad, topRight.x, topRight.y, radiusPx = 40f)
        )
        // Exactly between the two handles keeps the deterministic enum order.
        val topLeft = layout.toCanvas(quad.topLeft)
        assertEquals(
            QuadCorner.TOP_LEFT,
            cornerAt(
                layout,
                quad,
                (topLeft.x + topRight.x) / 2f,
                (topLeft.y + topRight.y) / 2f,
                radiusPx = 40f
            )
        )
    }

    @Test
    fun hitTestingRequiresAUsableLayout() {
        val quad = ScanPageSpec.FULL_FRAME_QUAD
        assertNull(cornerAt(PreviewLayout.INVALID, quad, 0f, 0f, radiusPx = 24f))
        val layout = PreviewLayout.of(1000, 1000, 500f, 500f)
        assertNull(cornerAt(layout, quad, 0f, 0f, radiusPx = 0f))
        assertNull(cornerAt(layout, quad, Float.NaN, 0f, radiusPx = 24f))
        assertNotNull(cornerAt(layout, quad, 0f, 0f, radiusPx = 24f))
    }
}
