package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.QuadGeometry
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One quad candidate together with the evidence measured for it. */
internal class QuadCandidate(
    val quad: ScanQuad,
    val metrics: QuadMetrics
)

/**
 * Result of one candidate search.
 *
 * [componentCount] is the number of connected components large enough to be
 * considered at all, which lets the detector distinguish "nothing looked like an
 * outline" from "an outline was found but no valid quad could be fitted".
 */
internal class CandidateSearchResult(
    val candidates: List<QuadCandidate>,
    val componentCount: Int
)

/**
 * Finds quadrilateral document outlines in an edge map.
 *
 * Approach and why it handles the hard cases:
 *
 * - **Edge breaks**: connected-component labelling runs on a slightly dilated
 *   mask, so small gaps between edge fragments are bridged. The hull itself is
 *   computed from the *original* (undilated) edge pixels, so dilation does not
 *   systematically move the corners outwards.
 * - **Noise and texture**: only components with enough edge pixels are
 *   considered, and each candidate must later pass gradient-support,
 *   continuity, shape and interior-sparsity scoring.
 * - **Perspective**: the hull is reduced to its four dominant corners with a
 *   Visvalingam-style area criterion. Nothing assumes axis alignment, A4 aspect
 *   ratio or 90° corners. A final total-least-squares line fit along each side
 *   refines the corner intersections when the evidence is good enough, and is
 *   skipped (falling back to the hull corners) when it is not.
 */
internal object QuadCandidateFinder {

    /**
     * Bridging radius, in analysis pixels. Two edge fragments separated by up
     * to `2 * radius` pixels are merged into one component. A real photograph
     * downsample scales an occlusion of a few source pixels down to roughly this
     * size.
     */
    const val DILATION_RADIUS: Int = 2

    /** Components smaller than this can never be a document outline. */
    const val MIN_COMPONENT_FRACTION: Float = 0.0003f

    /** Absolute floor for [MIN_COMPONENT_FRACTION] on small images. */
    const val MIN_COMPONENT_PIXELS: Int = 48

    /** Only the largest few components are examined; this bounds the work. */
    const val MAX_COMPONENTS: Int = 6

    /** Half-width of the band used to fit a line along one side. */
    private const val REFINE_BAND_PX: Float = 3f

    /** Minimum number of edge pixels before a side line is trusted. */
    private const val MIN_LINE_FIT_POINTS: Int = 24

    /** Maximum RMS distance of supporting pixels from a fitted side line. */
    private const val MAX_LINE_FIT_RMS_PX: Float = 2.0f

    /** A refined corner may not move further than this from the hull corner. */
    private const val MAX_REFINE_SHIFT_FRACTION: Float = 0.03f

    /** Refinement must preserve the candidate's area to within this ratio. */
    private const val MIN_REFINE_AREA_RATIO: Float = 0.85f
    private const val MAX_REFINE_AREA_RATIO: Float = 1.18f

    /** Number of samples per side used for gradient evidence. */
    private const val SUPPORT_SAMPLES: Int = 64

    /** Window radius used to look for a supporting edge pixel. */
    private const val SUPPORT_SEARCH_RADIUS: Int = 2

    /** Fraction skipped at both ends of a side to avoid corners. */
    private const val SIDE_END_MARGIN: Float = 0.04f

    /** Corners closer than this (relative to the image diagonal) are duplicates. */
    private const val DUPLICATE_DISTANCE_FRACTION: Float = 0.015f

    /**
     * Upper bound for the hull size used by the maximum-area quad search. Larger
     * hulls are Douglas-Peucker simplified first; the cap keeps the O(n^4)
     * search cheap even on a very noisy outline.
     */
    private const val MAX_QUAD_SEARCH_VERTICES: Int = 64

    fun find(edgeMap: EdgeMap): CandidateSearchResult {
        val width = edgeMap.width
        val height = edgeMap.height
        if (edgeMap.edgePixelCount < EdgeExtractor.MIN_EDGE_PIXELS) {
            return CandidateSearchResult(emptyList(), 0)
        }

        val dilated = dilate(edgeMap.mask, width, height, DILATION_RADIUS)
        val labels = labelComponents(dilated, width, height)
        val labelCounts = IntArray(labels.maxOrNull()?.plus(1) ?: 1)
        for (index in edgeMap.mask.indices) {
            if (edgeMap.mask[index].toInt() == 0) continue
            val label = labels[index]
            if (label > 0) labelCounts[label]++
        }

        val minimumPixels = max(
            MIN_COMPONENT_PIXELS,
            (width.toFloat() * height.toFloat() * MIN_COMPONENT_FRACTION).toInt()
        )
        val qualifyingLabels = (1 until labelCounts.size)
            .filter { labelCounts[it] >= minimumPixels }
            .sortedByDescending { labelCounts[it] }
        if (qualifyingLabels.isEmpty()) {
            return CandidateSearchResult(emptyList(), 0)
        }
        val selectedLabels = qualifyingLabels.take(MAX_COMPONENTS)

        // Pack the original edge pixels of every component once. Packing into a
        // Long (x in the high word, y in the low word) makes the hull input
        // sortable with a single primitive sort.
        val offsets = IntArray(labelCounts.size + 1)
        var running = 0
        for (label in 1 until labelCounts.size) {
            offsets[label] = running
            running += labelCounts[label]
        }
        offsets[labelCounts.size] = running
        val packedPoints = LongArray(running)
        val cursor = offsets.copyOf()
        for (index in edgeMap.mask.indices) {
            if (edgeMap.mask[index].toInt() == 0) continue
            val label = labels[index]
            if (label <= 0) continue
            val x = index % width
            val y = index / width
            packedPoints[cursor[label]++] = pack(x, y)
        }

        val diagonal = edgeMap.diagonalPx
        val candidates = ArrayList<QuadCandidate>()
        for (label in selectedLabels) {
            val start = offsets[label]
            val end = offsets[label] + labelCounts[label]
            val hull = convexHull(packedPoints, start, end)
            val hullCorners = reduceHullToQuad(hull) ?: continue
            val quad = quadFromHull(hullCorners, edgeMap, diagonal) ?: continue
            val metrics = measure(quad, edgeMap)
            candidates += QuadCandidate(quad, metrics)
        }

        return CandidateSearchResult(deduplicate(candidates), qualifyingLabels.size)
    }

    /**
     * Builds a quad from reduced hull corners, optionally refining it with a
     * line fit. Returns `null` when the hull does not describe a valid,
     * sufficiently large quadrilateral.
     */
    private fun quadFromHull(
        hullCorners: List<ScanPoint>,
        edgeMap: EdgeMap,
        diagonal: Float
    ): ScanQuad? {
        val width = edgeMap.width
        val height = edgeMap.height
        val rawQuad = try {
            ScanQuad.fromPixelCorners(hullCorners, width, height)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (rawQuad.areaFraction < DetectionScoring.MIN_AREA_FRACTION * 0.5f) return null

        val refined = refineCorners(rawQuad, edgeMap, diagonal) ?: return rawQuad
        return try {
            ScanQuad.fromPixelCorners(refined, width, height)
        } catch (e: IllegalArgumentException) {
            rawQuad
        }
    }

    /**
     * Fits a line to the original edge pixels along every side and intersects
     * adjacent lines. Returns `null` when any side has too little support or
     * when the refined shape disagrees with the hull.
     */
    private fun refineCorners(
        quad: ScanQuad,
        edgeMap: EdgeMap,
        diagonal: Float
    ): List<ScanPoint>? {
        val corners = quad.toPixelCorners(edgeMap.width, edgeMap.height)
        val lines = ArrayList<FittedLine>(4)
        for (index in 0 until 4) {
            val start = corners[index]
            val end = corners[(index + 1) % 4]
            val line = fitLine(edgeMap, start, end) ?: return null
            lines += line
        }

        val maximumShift = max(3f, diagonal * MAX_REFINE_SHIFT_FRACTION)
        val refined = ArrayList<ScanPoint>(4)
        for (index in 0 until 4) {
            val previous = lines[(index + 3) % 4]
            val current = lines[index]
            val intersection = QuadGeometry.intersectLines(
                previous.point,
                previous.direction,
                current.point,
                current.direction
            ) ?: return null
            if (intersection.distanceTo(corners[index]) > maximumShift) return null
            if (intersection.x < 0f || intersection.y < 0f ||
                intersection.x > edgeMap.width.toFloat() ||
                intersection.y > edgeMap.height.toFloat()
            ) {
                return null
            }
            refined += intersection
        }

        val originalArea = QuadGeometry.area(corners)
        val refinedArea = QuadGeometry.area(refined)
        if (originalArea <= 0f) return null
        val areaRatio = refinedArea / originalArea
        if (areaRatio !in MIN_REFINE_AREA_RATIO..MAX_REFINE_AREA_RATIO) return null
        return refined
    }

    private data class FittedLine(val point: ScanPoint, val direction: ScanPoint)

    private fun fitLine(
        edgeMap: EdgeMap,
        start: ScanPoint,
        end: ScanPoint
    ): FittedLine? {
        val deltaX = end.x - start.x
        val deltaY = end.y - start.y
        val length = hypot(deltaX, deltaY)
        if (length < 8f) return null
        val width = edgeMap.width
        val height = edgeMap.height
        val left = floor(min(start.x, end.x) - REFINE_BAND_PX).toInt().coerceAtLeast(0)
        val right = ceil(max(start.x, end.x) + REFINE_BAND_PX).toInt().coerceAtMost(width - 1)
        val top = floor(min(start.y, end.y) - REFINE_BAND_PX).toInt().coerceAtLeast(0)
        val bottom = ceil(max(start.y, end.y) + REFINE_BAND_PX).toInt().coerceAtMost(height - 1)
        if (left > right || top > bottom) return null

        val lengthSquared = length * length
        var count = 0
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumYY = 0.0
        var sumXY = 0.0
        for (y in top..bottom) {
            val row = y * width
            for (x in left..right) {
                if (edgeMap.mask[row + x].toInt() == 0) continue
                val pointX = x + 0.5f
                val pointY = y + 0.5f
                val offsetX = pointX - start.x
                val offsetY = pointY - start.y
                val projection = (offsetX * deltaX + offsetY * deltaY) / lengthSquared
                if (projection < SIDE_END_MARGIN || projection > 1f - SIDE_END_MARGIN) continue
                val distance = abs(deltaX * offsetY - deltaY * offsetX) / length
                if (distance > REFINE_BAND_PX) continue
                count++
                sumX += pointX
                sumY += pointY
                sumXX += pointX.toDouble() * pointX
                sumYY += pointY.toDouble() * pointY
                sumXY += pointX.toDouble() * pointY
            }
        }
        if (count < MIN_LINE_FIT_POINTS) return null

        val meanX = sumX / count
        val meanY = sumY / count
        val covarianceXX = sumXX / count - meanX * meanX
        val covarianceYY = sumYY / count - meanY * meanY
        val covarianceXY = sumXY / count - meanX * meanY
        val trace = covarianceXX + covarianceYY
        if (trace <= 1e-6) return null
        val discriminant = sqrt(
            (covarianceXX - covarianceYY) * (covarianceXX - covarianceYY) +
                4.0 * covarianceXY * covarianceXY
        )
        val smallestEigenvalue = (trace - discriminant) / 2.0
        if (smallestEigenvalue < 0.0 || sqrt(max(0.0, smallestEigenvalue)) > MAX_LINE_FIT_RMS_PX) {
            return null
        }

        val angle = 0.5 * atan2(2.0 * covarianceXY, covarianceXX - covarianceYY)
        return FittedLine(
            point = ScanPoint(meanX.toFloat(), meanY.toFloat()),
            direction = ScanPoint(cos(angle).toFloat(), sin(angle).toFloat())
        )
    }

    private fun measure(quad: ScanQuad, edgeMap: EdgeMap): QuadMetrics {
        val width = edgeMap.width
        val height = edgeMap.height
        val diagonal = edgeMap.diagonalPx
        val corners = quad.toPixelCorners(width, height)
        val support = FloatArray(4)
        val continuity = FloatArray(4)

        for (side in 0 until 4) {
            val start = corners[side]
            val end = corners[(side + 1) % 4]
            val tangentX = end.x - start.x
            val tangentY = end.y - start.y
            val length = hypot(tangentX, tangentY)
            if (length < 1f) continue
            // The gradient across a document edge is parallel to the side
            // normal; rotating the tangent by 90° gives that normal sector.
            val normalSector = EdgeExtractor.sectorOf(-tangentY, tangentX)
            val supported = BooleanArray(SUPPORT_SAMPLES)
            val span = 1f - 2f * SIDE_END_MARGIN
            for (sample in 0 until SUPPORT_SAMPLES) {
                val fraction = SIDE_END_MARGIN +
                    span * (sample + 0.5f) / SUPPORT_SAMPLES
                val pointX = start.x + tangentX * fraction
                val pointY = start.y + tangentY * fraction
                supported[sample] = hasSupportingEdge(
                    edgeMap,
                    pointX,
                    pointY,
                    normalSector
                )
            }
            support[side] = supported.count { it }.toFloat() / SUPPORT_SAMPLES
            continuity[side] = longestRun(supported).toFloat() / SUPPORT_SAMPLES
        }

        val edgeLengths = quad.edgeLengthsPx(width, height)
        val minimumEdge = edgeLengths.min()
        val maximumEdge = edgeLengths.max()
        val ratio = if (minimumEdge <= 0f) Float.MAX_VALUE else maximumEdge / minimumEdge

        return QuadMetrics(
            areaFraction = quad.areaFraction,
            frameCoverage = quad.bounds.area,
            edgeSupport = support.toList(),
            edgeContinuity = continuity.toList(),
            interiorEdgeDensity = interiorEdgeDensity(edgeMap, corners),
            interiorAnglesDeg = quad.interiorAnglesDegrees(width, height),
            minEdgeLengthFraction = minimumEdge / diagonal,
            edgeLengthRatio = ratio.coerceAtLeast(1f)
        )
    }

    /**
     * A sample is supported when an edge pixel within the search window has a
     * gradient direction compatible with the side normal. Requiring agreement
     * with the normal stops a busy texture from "supporting" arbitrary lines
     * just because it contains many edges.
     */
    private fun hasSupportingEdge(
        edgeMap: EdgeMap,
        pointX: Float,
        pointY: Float,
        normalSector: Int
    ): Boolean {
        val centerX = pointX.toInt()
        val centerY = pointY.toInt()
        val width = edgeMap.width
        val height = edgeMap.height
        for (offsetY in -SUPPORT_SEARCH_RADIUS..SUPPORT_SEARCH_RADIUS) {
            val y = centerY + offsetY
            if (y !in 0 until height) continue
            for (offsetX in -SUPPORT_SEARCH_RADIUS..SUPPORT_SEARCH_RADIUS) {
                val x = centerX + offsetX
                if (x !in 0 until width) continue
                if (!edgeMap.isEdge(x, y)) continue
                val sector = edgeMap.sectorAt(x, y)
                if (sector == normalSector) return true
            }
        }
        return false
    }

    private fun interiorEdgeDensity(
        edgeMap: EdgeMap,
        corners: List<ScanPoint>
    ): Float {
        val width = edgeMap.width
        val height = edgeMap.height
        val bounds = QuadGeometry.bounds(corners)
        val left = floor(bounds.left).toInt().coerceIn(0, width - 1)
        val right = ceil(bounds.right).toInt().coerceIn(0, width)
        val top = floor(bounds.top).toInt().coerceIn(0, height - 1)
        val bottom = ceil(bounds.bottom).toInt().coerceIn(0, height)
        if (left >= right || top >= bottom) return 0f

        val orientation = if (QuadGeometry.signedArea(corners) > 0f) 1f else -1f
        // Precompute unnormalized edge functions: positive means "inside".
        val edgeNormalX = FloatArray(4)
        val edgeNormalY = FloatArray(4)
        val edgeOffset = FloatArray(4)
        for (index in 0 until 4) {
            val start = corners[index]
            val end = corners[(index + 1) % 4]
            val normalX = -(end.y - start.y) * orientation
            val normalY = (end.x - start.x) * orientation
            edgeNormalX[index] = normalX
            edgeNormalY[index] = normalY
            edgeOffset[index] = normalX * start.x + normalY * start.y
        }

        var insidePixels = 0
        var edgePixels = 0
        for (y in top until bottom) {
            val row = y * width
            val pointY = y + 0.5f
            for (x in left until right) {
                val pointX = x + 0.5f
                var inside = true
                for (edge in 0 until 4) {
                    val value = edgeNormalX[edge] * pointX +
                        edgeNormalY[edge] * pointY - edgeOffset[edge]
                    if (value < 0f) {
                        inside = false
                        break
                    }
                }
                if (!inside) continue
                insidePixels++
                if (edgeMap.mask[row + x].toInt() != 0) edgePixels++
            }
        }
        if (insidePixels == 0) return 0f
        return edgePixels.toFloat() / insidePixels.toFloat()
    }

    private fun deduplicate(candidates: List<QuadCandidate>): List<QuadCandidate> {
        if (candidates.size <= 1) return candidates
        val kept = ArrayList<QuadCandidate>(candidates.size)
        for (candidate in candidates) {
            val isDuplicate = kept.any { existing ->
                cornersMatch(existing.quad, candidate.quad, DUPLICATE_DISTANCE_FRACTION)
            }
            if (!isDuplicate) kept += candidate
        }
        return kept
    }

    private fun cornersMatch(
        first: ScanQuad,
        second: ScanQuad,
        maximumNormalizedDistance: Float
    ): Boolean {
        val firstCorners = first.corners
        val secondCorners = second.corners
        for (index in 0 until 4) {
            if (firstCorners[index].distanceTo(secondCorners[index]) >
                maximumNormalizedDistance
            ) {
                return false
            }
        }
        return true
    }

    private fun dilate(mask: ByteArray, width: Int, height: Int, radius: Int): ByteArray {
        if (radius <= 0) return mask.copyOf()
        val horizontal = ByteArray(mask.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val start = (x - radius).coerceAtLeast(0)
                val end = (x + radius).coerceAtMost(width - 1)
                for (neighbor in start..end) {
                    if (mask[row + neighbor].toInt() != 0) {
                        horizontal[row + x] = 1
                        break
                    }
                }
            }
        }
        val output = ByteArray(mask.size)
        for (y in 0 until height) {
            val start = (y - radius).coerceAtLeast(0)
            val end = (y + radius).coerceAtMost(height - 1)
            val row = y * width
            for (x in 0 until width) {
                for (neighbor in start..end) {
                    if (horizontal[neighbor * width + x].toInt() != 0) {
                        output[row + x] = 1
                        break
                    }
                }
            }
        }
        return output
    }

    private fun labelComponents(mask: ByteArray, width: Int, height: Int): IntArray {
        val labels = IntArray(mask.size) { -1 }
        val stack = IntArray(mask.size)
        var nextLabel = 0
        for (start in mask.indices) {
            if (labels[start] != -1 || mask[start].toInt() == 0) continue
            nextLabel++
            labels[start] = nextLabel
            var stackSize = 0
            stack[stackSize++] = start
            while (stackSize > 0) {
                val index = stack[--stackSize]
                val x = index % width
                val y = index / width
                for (offsetY in -1..1) {
                    val neighborY = y + offsetY
                    if (neighborY !in 0 until height) continue
                    for (offsetX in -1..1) {
                        if (offsetX == 0 && offsetY == 0) continue
                        val neighborX = x + offsetX
                        if (neighborX !in 0 until width) continue
                        val neighbor = neighborY * width + neighborX
                        if (mask[neighbor].toInt() == 0 || labels[neighbor] != -1) continue
                        labels[neighbor] = nextLabel
                        stack[stackSize++] = neighbor
                    }
                }
            }
        }
        return labels
    }

    private fun pack(x: Int, y: Int): Long =
        (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)

    private fun unpackX(packed: Long): Int = (packed ushr 32).toInt()

    private fun unpackY(packed: Long): Int = packed.toInt()

    /**
     * Andrew's monotone chain. Returns the hull in cyclic order. Collinear
     * points are removed, which already removes most staircase artifacts along
     * an axis-aligned side.
     */
    private fun convexHull(points: LongArray, fromIndex: Int, toIndex: Int): LongArray {
        val count = toIndex - fromIndex
        if (count < 4) return LongArray(0)
        val sorted = points.copyOfRange(fromIndex, toIndex)
        sorted.sort()
        val hull = LongArray(count * 2)
        var size = 0

        for (index in 0 until count) {
            val point = sorted[index]
            while (size >= 2 && cross(hull[size - 2], hull[size - 1], point) <= 0L) {
                size--
            }
            hull[size++] = point
        }
        val lowerSize = size + 1
        for (index in count - 2 downTo 0) {
            val point = sorted[index]
            while (size >= lowerSize && cross(hull[size - 2], hull[size - 1], point) <= 0L) {
                size--
            }
            hull[size++] = point
        }
        if (size <= 1) return LongArray(0)
        return hull.copyOf(size - 1)
    }

    private fun cross(origin: Long, first: Long, second: Long): Long {
        val originX = unpackX(origin).toLong()
        val originY = unpackY(origin).toLong()
        val firstX = unpackX(first).toLong() - originX
        val firstY = unpackY(first).toLong() - originY
        val secondX = unpackX(second).toLong() - originX
        val secondY = unpackY(second).toLong() - originY
        return firstX * secondY - firstY * secondX
    }

    /**
     * Reduces a convex hull to exactly four vertices by choosing the
     * quadrilateral with the largest area whose corners are hull vertices.
     *
     * This is the geometric definition of "the document corners" for a convex
     * outline: a page's four corners are the four points of its outline that
     * enclose the largest area. It is also robust against the staircase noise
     * that anti-aliased edges produce, because staircase vertices can never
     * increase the enclosed area.
     *
     * The search is O(n^4) in the number of hull vertices, so a noisy hull is
     * first simplified with Douglas-Peucker until at most
     * [MAX_QUAD_SEARCH_VERTICES] vertices remain. Real document outlines
     * typically have a few dozen hull vertices and need no simplification.
     */
    private fun reduceHullToQuad(hull: LongArray): List<ScanPoint>? {
        if (hull.size < 4) return null
        if (hull.size == 4) {
            return hull.map { packed ->
                ScanPoint(unpackX(packed).toFloat(), unpackY(packed).toFloat())
            }
        }

        var candidates = hull
        var epsilon = 1.5f
        while (candidates.size > MAX_QUAD_SEARCH_VERTICES && epsilon <= 48f) {
            candidates = simplifyClosedPolygon(hull, epsilon)
            epsilon *= 2f
        }
        if (candidates.size > MAX_QUAD_SEARCH_VERTICES || candidates.size < 4) return null

        val count = candidates.size
        val xs = DoubleArray(count) { unpackX(candidates[it]).toDouble() }
        val ys = DoubleArray(count) { unpackY(candidates[it]).toDouble() }
        var bestArea = -1.0
        var bestFirst = 0
        var bestSecond = 1
        var bestThird = 2
        var bestFourth = 3

        for (first in 0 until count - 3) {
            for (second in first + 1 until count - 2) {
                for (third in second + 1 until count - 1) {
                    // Quad area = triangle(first, second, third) +
                    // triangle(first, third, fourth). The first triangle is
                    // constant inside this loop, so only the second is scanned.
                    val firstTriangle = abs(
                        (xs[second] - xs[first]) * (ys[third] - ys[first]) -
                            (ys[second] - ys[first]) * (xs[third] - xs[first])
                    ) / 2.0
                    if (firstTriangle <= 0.0) continue
                    for (fourth in third + 1 until count) {
                        val secondTriangle = abs(
                            (xs[third] - xs[first]) * (ys[fourth] - ys[first]) -
                                (ys[third] - ys[first]) * (xs[fourth] - xs[first])
                        ) / 2.0
                        val area = firstTriangle + secondTriangle
                        if (area > bestArea) {
                            bestArea = area
                            bestFirst = first
                            bestSecond = second
                            bestThird = third
                            bestFourth = fourth
                        }
                    }
                }
            }
        }
        if (bestArea <= 0.0) return null
        return listOf(bestFirst, bestSecond, bestThird, bestFourth).map { index ->
            ScanPoint(xs[index].toFloat(), ys[index].toFloat())
        }
    }

    /**
     * Douglas-Peucker simplification of a closed polygon. The cycle is split at
     * the two farthest-apart vertices and both halves are simplified
     * independently, which preserves the four document corners.
     */
    private fun simplifyClosedPolygon(hull: LongArray, epsilon: Float): LongArray {
        val count = hull.size
        if (count <= 4) return hull
        val xs = IntArray(count) { unpackX(hull[it]) }
        val ys = IntArray(count) { unpackY(hull[it]) }
        val keep = BooleanArray(count)
        keep[0] = true

        var farthest = 1
        var farthestDistance = -1.0
        for (index in 1 until count) {
            val deltaX = (xs[index] - xs[0]).toDouble()
            val deltaY = (ys[index] - ys[0]).toDouble()
            val distance = deltaX * deltaX + deltaY * deltaY
            if (distance > farthestDistance) {
                farthestDistance = distance
                farthest = index
            }
        }
        if (farthest <= 0 || farthestDistance <= 0.0) return hull
        keep[farthest] = true

        simplifySegment(xs, ys, count, 0, farthest, epsilon, keep)
        simplifySegment(xs, ys, count, farthest, count, epsilon, keep)

        val kept = ArrayList<Long>(count)
        for (index in 0 until count) {
            if (keep[index]) kept += hull[index]
        }
        return kept.toLongArray()
    }

    /**
     * Simplifies the cyclic segment from [start] to [end]; [end] may equal
     * [count], which means vertex 0 again. Endpoints are always kept.
     */
    private fun simplifySegment(
        xs: IntArray,
        ys: IntArray,
        count: Int,
        start: Int,
        end: Int,
        epsilon: Float,
        keep: BooleanArray
    ) {
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(start, end))
        while (stack.isNotEmpty()) {
            val segment = stack.removeLast()
            val segmentStart = segment[0]
            val segmentEnd = segment[1]
            val steps = ((segmentEnd - segmentStart) % count + count) % count
            if (steps <= 1) continue

            val startIndex = segmentStart % count
            val endIndex = segmentEnd % count
            val chordX = (xs[endIndex] - xs[startIndex]).toDouble()
            val chordY = (ys[endIndex] - ys[startIndex]).toDouble()
            val chordLength = hypot(chordX, chordY)
            if (chordLength <= 0.0) continue

            var farthest = -1
            var maximumDistance = 0.0
            var index = (segmentStart + 1) % count
            repeat(steps - 1) {
                val distance = abs(
                    chordX * (ys[index] - ys[startIndex]) -
                        chordY * (xs[index] - xs[startIndex])
                ) / chordLength
                if (distance > maximumDistance) {
                    maximumDistance = distance
                    farthest = index
                }
                index = (index + 1) % count
            }
            if (farthest >= 0 && maximumDistance > epsilon) {
                keep[farthest] = true
                val farthestAbsolute = segmentStart +
                    ((farthest - segmentStart) % count + count) % count
                stack.addLast(intArrayOf(segmentStart, farthestAbsolute))
                stack.addLast(intArrayOf(farthestAbsolute, segmentEnd))
            }
        }
    }

    private fun longestRun(values: BooleanArray): Int {
        var best = 0
        var current = 0
        for (value in values) {
            if (value) {
                current++
                if (current > best) best = current
            } else {
                current = 0
            }
        }
        return best
    }
}
