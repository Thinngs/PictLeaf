package com.eidric.imagetopdf.scanner.model

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * A point in a two dimensional coordinate space.
 *
 * The scanner uses two deliberately separate spaces:
 *
 * - **normalized space**: `x` and `y` are in `[0, 1]` relative to the image that
 *   was analysed. A coordinate of `1` means the right/bottom image edge. This is
 *   what [ScanQuad] stores, so a detection result is independent of the
 *   resolution used for detection.
 * - **pixel space**: `x` is in `[0, widthPx]` and `y` is in `[0, heightPx]`,
 *   where pixel `(i, j)` covers the continuous square
 *   `[i, i + 1) x [j, j + 1)`. A pixel centre therefore has the coordinate
 *   `i + 0.5`.
 *
 * Pixel space is what `android.graphics.Matrix` expects, and it is what
 * [ScanQuad.toPixelCorners] produces.
 */
data class ScanPoint(val x: Float, val y: Float) {
    init {
        require(x.isFinite() && y.isFinite()) {
            "A scan point must have finite coordinates, was ($x, $y)."
        }
    }

    fun distanceTo(other: ScanPoint): Float = hypot(x - other.x, y - other.y)
}

/** Axis-aligned bounds of a quad in the same space as the quad corners. */
data class QuadBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
            "Quad bounds must be finite."
        }
        require(right >= left) { "Right bound must not be smaller than left bound." }
        require(bottom >= top) { "Bottom bound must not be smaller than top bound." }
    }

    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val area: Float get() = width * height

    val center: ScanPoint get() = ScanPoint((left + right) / 2f, (top + bottom) / 2f)
}

/**
 * Geometry helpers for document quads.
 *
 * Everything in this object is pure Kotlin. It has no Android dependency, which
 * keeps the ordering, validation and measurement rules testable on the host JVM.
 *
 * Angles are measured in a screen coordinate system: `x` grows to the right and
 * `y` grows downwards. A quad in the canonical order
 * `top-left -> top-right -> bottom-right -> bottom-left` therefore walks
 * clockwise on screen and has a positive [signedArea].
 */
object QuadGeometry {

    /**
     * Minimal sine of the turn angle at a polygon vertex for the vertex to count
     * as a "clearly convex" corner. `sin(0.57 degree)`; a vertex that turns by
     * less than this is treated as collinear (degenerate) rather than convex.
     *
     * Using a ratio instead of a raw cross product keeps the check independent
     * of the coordinate scale: the same physical quad passes whether it is
     * expressed in normalized units or in pixels.
     */
    const val TURN_SINE_EPSILON: Float = 0.01f

    /** Relative tolerance used when deciding which side of a line a point is on. */
    const val SIDE_EPSILON: Float = 1e-6f

    /** Normalized area below which a quad is considered degenerate. */
    const val MIN_NORMALIZED_AREA: Float = 1e-6f

    /**
     * Orders four corners as top-left, top-right, bottom-right, bottom-left.
     *
     * The corners are first sorted by their angle around the centroid, which
     * always produces a simple (non self-intersecting) cyclic polygon. The cycle
     * is then rotated so that it starts at the corner with the smallest
     * `x + y` (the conventional top-left corner) while keeping the clockwise
     * orientation.
     *
     * The result is deterministic. Degenerate input (duplicate points, all
     * points on one line) still produces four points, but such a "quad" is
     * rejected later by [isConvex] / a positive area check.
     */
    fun orderCorners(points: List<ScanPoint>): List<ScanPoint> {
        require(points.size == 4) { "A quad needs exactly four corners, had ${points.size}." }

        val center = centroid(points)
        val sorted = points.sortedBy { point ->
            atan2(
                (point.y - center.y).toDouble(),
                (point.x - center.x).toDouble()
            )
        }

        // Start at the top-left-most corner. x + y alone is ambiguous for a
        // strongly rotated quad, so y and x break ties deterministically.
        var start = 0
        for (index in 1 until sorted.size) {
            if (topLeftComparison(sorted[index], sorted[start]) < 0) {
                start = index
            }
        }

        val rotated = List(4) { offset -> sorted[(start + offset) % 4] }
        return if (signedArea(rotated) >= 0f) {
            rotated
        } else {
            // Defensive: reverse the walk but keep the chosen first corner.
            listOf(rotated[0], rotated[3], rotated[2], rotated[1])
        }
    }

    private fun topLeftComparison(first: ScanPoint, second: ScanPoint): Int {
        val firstSum = first.x + first.y
        val secondSum = second.x + second.y
        if (firstSum != secondSum) return firstSum.compareTo(secondSum)
        if (first.y != second.y) return first.y.compareTo(second.y)
        return first.x.compareTo(second.x)
    }

    /** Twice the signed area, i.e. the shoelace sum without the factor 1/2. */
    fun signedDoubleArea(points: List<ScanPoint>): Float {
        var sum = 0f
        for (index in points.indices) {
            val current = points[index]
            val next = points[(index + 1) % points.size]
            sum += current.x * next.y - next.x * current.y
        }
        return sum
    }

    /** Signed area; positive for the canonical clockwise-on-screen corner order. */
    fun signedArea(points: List<ScanPoint>): Float = signedDoubleArea(points) / 2f

    /** Absolute area of the polygon through [points]. */
    fun area(points: List<ScanPoint>): Float = abs(signedArea(points))

    fun centroid(points: List<ScanPoint>): ScanPoint {
        require(points.isNotEmpty()) { "A centroid needs at least one point." }
        var sumX = 0f
        var sumY = 0f
        for (point in points) {
            sumX += point.x
            sumY += point.y
        }
        val count = points.size.toFloat()
        return ScanPoint(sumX / count, sumY / count)
    }

    /**
     * Checks that the corners form a strictly convex quad.
     *
     * A quad is rejected when it has no area, when an edge has zero length, or
     * when any vertex turns by less than [TURN_SINE_EPSILON] (including a
     * vertex that turns the wrong way, which makes the quad concave). The turn
     * is measured as the sine of the angle between the two adjacent edges, so
     * the rule is independent of image resolution and aspect ratio.
     */
    fun isConvex(points: List<ScanPoint>, sineEpsilon: Float = TURN_SINE_EPSILON): Boolean {
        if (points.size != 4) return false
        val area = signedArea(points)
        if (abs(area) <= MIN_NORMALIZED_AREA) return false
        val orientation = if (area > 0f) 1f else -1f

        for (index in points.indices) {
            val previous = points[(index + 3) % 4]
            val current = points[index]
            val next = points[(index + 1) % 4]
            val incomingX = current.x - previous.x
            val incomingY = current.y - previous.y
            val outgoingX = next.x - current.x
            val outgoingY = next.y - current.y
            val incomingLength = hypot(incomingX, incomingY)
            val outgoingLength = hypot(outgoingX, outgoingY)
            if (incomingLength <= 0f || outgoingLength <= 0f) return false

            val cross = incomingX * outgoingY - incomingY * outgoingX
            val sineOfTurn = cross * orientation / (incomingLength * outgoingLength)
            if (sineOfTurn < sineEpsilon) return false
        }
        return true
    }

    /**
     * Reports whether two opposite edges properly cross each other, which is
     * exactly the "bow-tie" failure mode of an ordered quad.
     *
     * Adjacent edges share a corner by definition, so only the two pairs of
     * opposite edges are tested.
     */
    fun isSelfIntersecting(points: List<ScanPoint>): Boolean {
        if (points.size != 4) return false
        val firstPair = segmentsProperlyIntersect(
            points[0], points[1], points[2], points[3]
        )
        val secondPair = segmentsProperlyIntersect(
            points[1], points[2], points[3], points[0]
        )
        return firstPair || secondPair
    }

    /**
     * Proper segment intersection: the segments cross at a point that is
     * strictly interior to both. Touching endpoints (the normal quad case) is
     * not an intersection.
     */
    fun segmentsProperlyIntersect(
        firstStart: ScanPoint,
        firstEnd: ScanPoint,
        secondStart: ScanPoint,
        secondEnd: ScanPoint
    ): Boolean {
        val firstSideStart = sideOfLine(firstStart, firstEnd, secondStart)
        val firstSideEnd = sideOfLine(firstStart, firstEnd, secondEnd)
        val secondSideStart = sideOfLine(secondStart, secondEnd, firstStart)
        val secondSideEnd = sideOfLine(secondStart, secondEnd, firstEnd)

        val firstCrosses = firstSideStart * firstSideEnd < 0f
        val secondCrosses = secondSideStart * secondSideEnd < 0f
        return firstCrosses && secondCrosses
    }

    /**
     * Signed, length-normalized side of the directed line `start -> end`. The
     * value is the sine of the angle at [point]; its sign says whether the point
     * is to the left (positive) or right (negative) of the line, and its
     * magnitude is scale-free.
     */
    fun sideOfLine(start: ScanPoint, end: ScanPoint, point: ScanPoint): Float {
        val lineX = end.x - start.x
        val lineY = end.y - start.y
        val lineLength = hypot(lineX, lineY)
        if (lineLength <= 0f) return 0f
        val pointLength = hypot(point.x - start.x, point.y - start.y)
        if (pointLength <= 0f) return 0f
        val cross = lineX * (point.y - start.y) - lineY * (point.x - start.x)
        return cross / (lineLength * pointLength)
    }

    /** Axis-aligned bounds of an arbitrary point list. */
    fun bounds(points: List<ScanPoint>): QuadBounds {
        require(points.isNotEmpty()) { "Bounds need at least one point." }
        var left = points[0].x
        var top = points[0].y
        var right = points[0].x
        var bottom = points[0].y
        for (point in points) {
            left = min(left, point.x)
            top = min(top, point.y)
            right = max(right, point.x)
            bottom = max(bottom, point.y)
        }
        return QuadBounds(left, top, right, bottom)
    }

    /** Euclidean edge lengths in the order they appear in [points]. */
    fun edgeLengths(points: List<ScanPoint>): List<Float> {
        require(points.size >= 2) { "Edge lengths need at least two points." }
        return List(points.size) { index ->
            points[index].distanceTo(points[(index + 1) % points.size])
        }
    }

    /**
     * Interior angles at every vertex, in degrees, in the order of [points].
     *
     * The corners must already be expressed in a space where both axes use the
     * same unit (pixel space), otherwise the angles are distorted by the image
     * aspect ratio.
     */
    fun interiorAnglesDegrees(points: List<ScanPoint>): List<Float> {
        require(points.size >= 3) { "Interior angles need at least three points." }
        return List(points.size) { index ->
            val previous = points[(index + points.size - 1) % points.size]
            val current = points[index]
            val next = points[(index + 1) % points.size]
            val firstX = previous.x - current.x
            val firstY = previous.y - current.y
            val secondX = next.x - current.x
            val secondY = next.y - current.y
            val firstLength = hypot(firstX, firstY)
            val secondLength = hypot(secondX, secondY)
            if (firstLength <= 0f || secondLength <= 0f) {
                0f
            } else {
                val cosine = ((firstX * secondX + firstY * secondY) /
                    (firstLength * secondLength)).coerceIn(-1f, 1f)
                Math.toDegrees(acos(cosine.toDouble())).toFloat()
            }
        }
    }

    /**
     * True when [point] lies inside the convex quad [corners] (or on its
     * boundary). The check uses the sign of the normalized side-of-line value at
     * every edge, so it tolerates points that are exactly on an edge.
     */
    fun containsConvexPoint(corners: List<ScanPoint>, point: ScanPoint): Boolean {
        if (corners.size != 4) return false
        val area = signedArea(corners)
        if (abs(area) <= MIN_NORMALIZED_AREA) return false
        val orientation = if (area > 0f) 1f else -1f
        for (index in corners.indices) {
            val start = corners[index]
            val end = corners[(index + 1) % 4]
            val side = sideOfLine(start, end, point) * orientation
            if (side < -SIDE_EPSILON) return false
        }
        return true
    }

    /**
     * Intersects two infinite lines, each given by a point and a direction.
     *
     * Returns `null` for parallel or numerically indistinguishable lines, which
     * callers treat as a failed corner refinement rather than as a corner at
     * infinity.
     */
    fun intersectLines(
        firstPoint: ScanPoint,
        firstDirection: ScanPoint,
        secondPoint: ScanPoint,
        secondDirection: ScanPoint
    ): ScanPoint? {
        val determinant = firstDirection.x * secondDirection.y -
            firstDirection.y * secondDirection.x
        if (abs(determinant) <= 1e-6f) return null
        val deltaX = secondPoint.x - firstPoint.x
        val deltaY = secondPoint.y - firstPoint.y
        val parameter = (deltaX * secondDirection.y - deltaY * secondDirection.x) /
            determinant
        if (!parameter.isFinite()) return null
        val result = ScanPoint(
            firstPoint.x + firstDirection.x * parameter,
            firstPoint.y + firstDirection.y * parameter
        )
        return if (result.x.isFinite() && result.y.isFinite()) result else null
    }
}
