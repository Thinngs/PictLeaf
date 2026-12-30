package com.eidric.imagetopdf.scanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Host tests for the pure quad geometry. These cover ordering, convexity,
 * self-intersection, area, angles and boundary handling without Android.
 */
class QuadGeometryTest {

    private val topLeft = ScanPoint(0.2f, 0.1f)
    private val topRight = ScanPoint(0.8f, 0.15f)
    private val bottomRight = ScanPoint(0.85f, 0.9f)
    private val bottomLeft = ScanPoint(0.15f, 0.85f)

    @Test
    fun orderCornersProducesCanonicalOrderFromShuffledInput() {
        val shuffled = listOf(bottomRight, topLeft, bottomLeft, topRight)

        val ordered = QuadGeometry.orderCorners(shuffled)

        assertEquals(topLeft, ordered[0])
        assertEquals(topRight, ordered[1])
        assertEquals(bottomRight, ordered[2])
        assertEquals(bottomLeft, ordered[3])
    }

    @Test
    fun orderCornersWorksForLandscapeDocument() {
        val landscape = listOf(
            ScanPoint(0.05f, 0.25f),
            ScanPoint(0.9f, 0.2f),
            ScanPoint(0.95f, 0.8f),
            ScanPoint(0.1f, 0.85f)
        )

        val ordered = QuadGeometry.orderCorners(landscape.reversed())

        assertEquals(landscape[0], ordered[0])
        assertEquals(landscape[1], ordered[1])
        assertEquals(landscape[2], ordered[2])
        assertEquals(landscape[3], ordered[3])
    }

    @Test
    fun orderCornersKeepsClockwiseScreenOrientationForRotatedQuad() {
        val centerX = 0.5f
        val centerY = 0.5f
        val halfWidth = 0.3f
        val halfHeight = 0.2f
        val angle = Math.toRadians(17.0)
        fun rotated(x: Float, y: Float): ScanPoint {
            val dx = x - centerX
            val dy = y - centerY
            return ScanPoint(
                centerX + (dx * cos(angle) - dy * sin(angle)).toFloat(),
                centerY + (dx * sin(angle) + dy * cos(angle)).toFloat()
            )
        }

        val corners = listOf(
            rotated(centerX - halfWidth, centerY - halfHeight),
            rotated(centerX + halfWidth, centerY - halfHeight),
            rotated(centerX + halfWidth, centerY + halfHeight),
            rotated(centerX - halfWidth, centerY + halfHeight)
        )

        val ordered = QuadGeometry.orderCorners(listOf(corners[2], corners[0], corners[3], corners[1]))

        assertEquals(corners[0], ordered[0])
        assertEquals(corners[1], ordered[1])
        assertEquals(corners[2], ordered[2])
        assertEquals(corners[3], ordered[3])
        assertTrue(QuadGeometry.signedArea(ordered) > 0f)
    }

    @Test
    fun squareIsConvexAndHasFourRightAngles() {
        val square = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.8f),
            ScanPoint(0.2f, 0.8f)
        )

        assertTrue(QuadGeometry.isConvex(square))
        assertFalse(QuadGeometry.isSelfIntersecting(square))
        // Angles are measured in normalized space here; a square in normalized
        // space is still square, so all angles are 90 degrees.
        QuadGeometry.interiorAnglesDegrees(square).forEach { angle ->
            assertEquals(90f, angle, 0.01f)
        }
    }

    @Test
    fun concaveQuadIsRejected() {
        val concave = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.5f, 0.4f),
            ScanPoint(0.2f, 0.8f)
        )

        assertFalse(QuadGeometry.isConvex(concave))
    }

    @Test
    fun collinearCornersAreNotConvex() {
        val collinear = listOf(
            ScanPoint(0.1f, 0.1f),
            ScanPoint(0.4f, 0.1f),
            ScanPoint(0.7f, 0.1f),
            ScanPoint(0.9f, 0.1f)
        )

        assertFalse(QuadGeometry.isConvex(collinear))
        assertEquals(0f, QuadGeometry.area(collinear), 1e-6f)
    }

    @Test
    fun bowTieIsSelfIntersecting() {
        val bowTie = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.8f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.2f, 0.8f)
        )

        assertTrue(QuadGeometry.isSelfIntersecting(bowTie))
        assertFalse(QuadGeometry.isConvex(bowTie))
    }

    @Test
    fun simpleQuadIsNotSelfIntersecting() {
        val quad = listOf(topLeft, topRight, bottomRight, bottomLeft)

        assertFalse(QuadGeometry.isSelfIntersecting(quad))
    }

    @Test
    fun touchedCornersAreNotAProperIntersection() {
        val shared = ScanPoint(0.5f, 0.5f)

        assertFalse(
            QuadGeometry.segmentsProperlyIntersect(
                ScanPoint(0.1f, 0.1f),
                shared,
                shared,
                ScanPoint(0.9f, 0.9f)
            )
        )
    }

    @Test
    fun areaUsesShoelaceAndIsSigned() {
        val rectangle = listOf(
            ScanPoint(0.1f, 0.1f),
            ScanPoint(0.6f, 0.1f),
            ScanPoint(0.6f, 0.35f),
            ScanPoint(0.1f, 0.35f)
        )

        assertEquals(0.125f, QuadGeometry.area(rectangle), 1e-6f)
        assertEquals(0.125f, QuadGeometry.signedArea(rectangle), 1e-6f)
        assertEquals(-0.125f, QuadGeometry.signedArea(rectangle.reversed()), 1e-6f)
    }

    @Test
    fun interiorAnglesOfTrapezoidSumToThreeHundredSixtyDegrees() {
        val trapezoid = listOf(
            ScanPoint(0.3f, 0.2f),
            ScanPoint(0.7f, 0.2f),
            ScanPoint(0.9f, 0.8f),
            ScanPoint(0.1f, 0.8f)
        )

        val angles = QuadGeometry.interiorAnglesDegrees(trapezoid)

        assertEquals(360f, angles.sum(), 0.01f)
        assertTrue(angles.all { it in 0f..180f })
        assertTrue(angles[0] > 90f)
        assertTrue(angles[1] > 90f)
        assertTrue(angles[2] < 90f)
        assertTrue(angles[3] < 90f)
    }

    @Test
    fun boundsAndEdgeLengthsMatchTheCorners() {
        val quad = listOf(topLeft, topRight, bottomRight, bottomLeft)

        val bounds = QuadGeometry.bounds(quad)
        assertEquals(0.15f, bounds.left, 1e-6f)
        assertEquals(0.1f, bounds.top, 1e-6f)
        assertEquals(0.85f, bounds.right, 1e-6f)
        assertEquals(0.9f, bounds.bottom, 1e-6f)
        assertEquals(0.7f, bounds.width, 1e-6f)
        assertEquals(0.8f, bounds.height, 1e-6f)

        val edges = QuadGeometry.edgeLengths(quad)
        assertEquals(4, edges.size)
        assertEquals(topLeft.distanceTo(topRight), edges[0], 1e-6f)
        assertEquals(topRight.distanceTo(bottomRight), edges[1], 1e-6f)
        assertEquals(bottomRight.distanceTo(bottomLeft), edges[2], 1e-6f)
        assertEquals(bottomLeft.distanceTo(topLeft), edges[3], 1e-6f)
    }

    @Test
    fun centroidIsTheAverageOfTheCorners() {
        val centroid = QuadGeometry.centroid(listOf(topLeft, topRight, bottomRight, bottomLeft))

        assertEquals(0.5f, centroid.x, 1e-6f)
        assertEquals(0.5f, centroid.y, 1e-6f)
    }

    @Test
    fun pointContainmentAcceptsInsideAndRejectsOutside() {
        val square = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.8f),
            ScanPoint(0.2f, 0.8f)
        )

        assertTrue(QuadGeometry.containsConvexPoint(square, ScanPoint(0.5f, 0.5f)))
        assertTrue(QuadGeometry.containsConvexPoint(square, ScanPoint(0.2f, 0.5f)))
        assertFalse(QuadGeometry.containsConvexPoint(square, ScanPoint(0.1f, 0.5f)))
        assertFalse(QuadGeometry.containsConvexPoint(square, ScanPoint(0.5f, 0.9f)))
    }

    @Test
    fun lineIntersectionFindsTheCrossingAndRejectsParallelLines() {
        val intersection = QuadGeometry.intersectLines(
            ScanPoint(0f, 0.5f),
            ScanPoint(1f, 0f),
            ScanPoint(0.5f, 0f),
            ScanPoint(0f, 1f)
        )

        assertNotNull(intersection)
        assertEquals(0.5f, intersection!!.x, 1e-6f)
        assertEquals(0.5f, intersection.y, 1e-6f)

        assertNull(
            QuadGeometry.intersectLines(
                ScanPoint(0f, 0f),
                ScanPoint(1f, 0f),
                ScanPoint(0f, 0.5f),
                ScanPoint(1f, 0f)
            )
        )
    }

    @Test
    fun sideOfLineIsPositiveOnOneSideAndNegativeOnTheOther() {
        val start = ScanPoint(0f, 0f)
        val end = ScanPoint(1f, 0f)

        assertTrue(QuadGeometry.sideOfLine(start, end, ScanPoint(0.5f, 0.5f)) > 0f)
        assertTrue(QuadGeometry.sideOfLine(start, end, ScanPoint(0.5f, -0.5f)) < 0f)
        assertEquals(0f, QuadGeometry.sideOfLine(start, end, ScanPoint(0.5f, 0f)), 1e-6f)
    }

    @Test
    fun orderingIsStableForDuplicatePointsButGeometryRejectsThem() {
        val duplicate = ScanPoint(0.5f, 0.5f)
        val ordered = QuadGeometry.orderCorners(
            listOf(duplicate, duplicate, ScanPoint(0.9f, 0.9f), ScanPoint(0.1f, 0.9f))
        )

        assertEquals(4, ordered.size)
        assertFalse(QuadGeometry.isConvex(ordered))
        assertEquals(ordered.count { it == duplicate }, 2)
    }

    @Test
    fun nearlyCollinearQuadHasNoMeaningfulConvexity() {
        val almostALine = listOf(
            ScanPoint(0.1f, 0.5f),
            ScanPoint(0.4f, 0.5f),
            ScanPoint(0.7f, 0.5f),
            ScanPoint(0.9f, 0.50002f)
        )

        // The turn at the vertices is essentially zero, so the shape is a line
        // rather than a quad even though its shoelace area is not exactly zero.
        assertFalse(QuadGeometry.isConvex(almostALine))
    }

    @Test
    fun constructorStyleRejectsNonQuadInput() {
        val threePoints = listOf(topLeft, topRight, bottomRight)

        val failure = runCatching { QuadGeometry.orderCorners(threePoints) }
        assertTrue(failure.isFailure)
    }
}
