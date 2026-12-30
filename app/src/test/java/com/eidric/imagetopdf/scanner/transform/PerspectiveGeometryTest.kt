package com.eidric.imagetopdf.scanner.transform

import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the pure perspective output geometry: output size from real
 * side lengths, the 3000 px cap and the Matrix point arrays.
 */
class PerspectiveGeometryTest {

    private fun quad(
        topLeft: ScanPoint,
        topRight: ScanPoint,
        bottomRight: ScanPoint,
        bottomLeft: ScanPoint
    ): ScanQuad = ScanQuad.of(topLeft, topRight, bottomRight, bottomLeft)

    @Test
    fun axisAlignedRectangleProducesOutputSizedByItsSides() {
        val quad = quad(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.6f),
            ScanPoint(0.2f, 0.6f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 1000, 1000)

        assertEquals(600, size.width)
        assertEquals(400, size.height)
        assertTrue(size.isLandscape)
        assertFalse(size.isPortrait)
    }

    @Test
    fun perspectiveTrapezoidUsesTheLongesterOfEachOppositePair() {
        val quad = quad(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.9f, 0.8f),
            ScanPoint(0.1f, 0.8f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 1000, 1000)

        assertEquals(800, size.width)
        assertEquals(609, size.height)
    }

    @Test
    fun portraitPageProducesPortraitOutput() {
        val quad = quad(
            ScanPoint(0.3f, 0.1f),
            ScanPoint(0.7f, 0.1f),
            ScanPoint(0.7f, 0.9f),
            ScanPoint(0.3f, 0.9f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 1000, 1000)

        assertEquals(400, size.width)
        assertEquals(800, size.height)
        assertTrue(size.isPortrait)
    }

    @Test
    fun nonSquarePixelsAreRespected() {
        val quad = quad(
            ScanPoint(0.1f, 0.1f),
            ScanPoint(0.9f, 0.1f),
            ScanPoint(0.9f, 0.9f),
            ScanPoint(0.1f, 0.9f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 2000, 1000)

        assertEquals(1600, size.width)
        assertEquals(800, size.height)
    }

    @Test
    fun outputLongEdgeIsCappedAtThreeThousandPixels() {
        val quad = quad(
            ScanPoint(0.05f, 0.05f),
            ScanPoint(0.95f, 0.05f),
            ScanPoint(0.95f, 0.95f),
            ScanPoint(0.05f, 0.95f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 4000, 3000)

        assertEquals(3000, size.width)
        assertEquals(2250, size.height)
        assertEquals(3000, size.longEdge)
    }

    @Test
    fun smallDocumentIsNotUpscaled() {
        val quad = quad(
            ScanPoint(0.4f, 0.4f),
            ScanPoint(0.5f, 0.4f),
            ScanPoint(0.5f, 0.5f),
            ScanPoint(0.4f, 0.5f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 1000, 1000)

        assertEquals(100, size.width)
        assertEquals(100, size.height)
    }

    @Test
    fun customCapIsApplied() {
        val quad = quad(
            ScanPoint(0.1f, 0.1f),
            ScanPoint(0.9f, 0.1f),
            ScanPoint(0.9f, 0.9f),
            ScanPoint(0.1f, 0.9f)
        )

        val size = PerspectiveGeometry.outputSizeFor(quad, 2000, 2000, maxOutputEdgePx = 400)

        assertEquals(400, size.width)
        assertEquals(400, size.height)
    }

    @Test
    fun sourceAndDestinationArraysMatchTheMatrixContract() {
        val quad = quad(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.6f),
            ScanPoint(0.2f, 0.6f)
        )

        val source = PerspectiveGeometry.sourcePointArray(quad, 1000, 500)

        assertEquals(8, source.size)
        assertEquals(200f, source[0], 0.001f)
        assertEquals(100f, source[1], 0.001f)
        assertEquals(800f, source[2], 0.001f)
        assertEquals(100f, source[3], 0.001f)
        assertEquals(800f, source[4], 0.001f)
        assertEquals(300f, source[5], 0.001f)
        assertEquals(200f, source[6], 0.001f)
        assertEquals(300f, source[7], 0.001f)

        val destination = PerspectiveGeometry.destinationPointArray(
            PerspectiveGeometry.OutputSize(600, 400)
        )
        assertEquals(
            listOf(0f, 0f, 600f, 0f, 600f, 400f, 0f, 400f),
            destination.toList()
        )
    }

    @Test
    fun sourceMeasurementsAreReportedInPixels() {
        val quad = quad(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.6f),
            ScanPoint(0.2f, 0.6f)
        )

        assertEquals(400f, PerspectiveGeometry.shortestSourceEdgePx(quad, 1000, 1000), 0.001f)
        assertEquals(240_000f, PerspectiveGeometry.sourceAreaPx(quad, 1000, 1000), 1f)
    }

    @Test
    fun invalidInputsAreRejected() {
        val quad = quad(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.6f),
            ScanPoint(0.2f, 0.6f)
        )

        assertThrows(IllegalArgumentException::class.java) {
            PerspectiveGeometry.outputSizeFor(quad, 0, 1000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PerspectiveGeometry.outputSizeFor(quad, 1000, -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PerspectiveGeometry.outputSizeFor(quad, 1000, 1000, maxOutputEdgePx = 1)
        }
    }

    @Test
    fun outputSizeRejectsNonPositiveDimensions() {
        assertThrows(IllegalArgumentException::class.java) {
            PerspectiveGeometry.OutputSize(0, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PerspectiveGeometry.OutputSize(100, -5)
        }
    }
}
