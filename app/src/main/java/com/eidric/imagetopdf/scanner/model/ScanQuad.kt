package com.eidric.imagetopdf.scanner.model

/**
 * A document quadrilateral in **normalized image coordinates**.
 *
 * The corners are always stored in the canonical order
 * `topLeft -> topRight -> bottomRight -> bottomLeft`, which is clockwise on
 * screen. Construction rejects shapes that cannot be a document outline:
 *
 * - coordinates outside the analysed image,
 * - zero/near-zero area (degenerate),
 * - concave corners (including collinear corners),
 * - self-intersecting ("bow-tie") corner orders.
 *
 * The class is pure Kotlin, so all of those rules are covered by host tests.
 * Resolution-specific rules (minimum physical area, gradient support, ...) are
 * deliberately *not* part of this class; they belong to detection scoring.
 *
 * Normalized coordinates are resolution independent: the same quad describes a
 * document in a 1024 px analysis copy and in the 4000 px source image. Use
 * [toPixelCorners] with the dimensions of the image whose pixels are actually
 * being transformed.
 */
class ScanQuad private constructor(
    val topLeft: ScanPoint,
    val topRight: ScanPoint,
    val bottomRight: ScanPoint,
    val bottomLeft: ScanPoint
) {

    /** Corners in canonical order. */
    val corners: List<ScanPoint>
        get() = listOf(topLeft, topRight, bottomRight, bottomLeft)

    init {
        val points = corners
        for (point in points) {
            require(point.x in -COORDINATE_EPSILON..(1f + COORDINATE_EPSILON)) {
                "Quad corner x=${point.x} is outside the normalized range [0, 1]."
            }
            require(point.y in -COORDINATE_EPSILON..(1f + COORDINATE_EPSILON)) {
                "Quad corner y=${point.y} is outside the normalized range [0, 1]."
            }
        }
        require(QuadGeometry.area(points) >= QuadGeometry.MIN_NORMALIZED_AREA) {
            "Quad is degenerate: normalized area ${QuadGeometry.area(points)} is too small."
        }
        require(QuadGeometry.isConvex(points)) {
            "Quad is not strictly convex (a corner is collinear or turns inwards)."
        }
        require(!QuadGeometry.isSelfIntersecting(points)) {
            "Quad edges cross each other (self-intersecting corner order)."
        }
    }

    val areaNormalized: Float
        get() = QuadGeometry.area(corners)

    /** Axis-aligned bounds in normalized coordinates. */
    val bounds: QuadBounds
        get() = QuadGeometry.bounds(corners)

    /** The document area as a fraction of the analysed image. */
    val areaFraction: Float
        get() = areaNormalized

    /** Quad area in square pixels of an image of the given size. */
    fun areaPx(widthPx: Int, heightPx: Int): Float {
        requirePositiveSize(widthPx, heightPx)
        return areaNormalized * widthPx.toFloat() * heightPx.toFloat()
    }

    /** Edge lengths in pixels, in the order top, right, bottom, left. */
    fun edgeLengthsPx(widthPx: Int, heightPx: Int): List<Float> {
        requirePositiveSize(widthPx, heightPx)
        return QuadGeometry.edgeLengths(toPixelCorners(widthPx, heightPx))
    }

    fun minEdgeLengthPx(widthPx: Int, heightPx: Int): Float =
        edgeLengthsPx(widthPx, heightPx).min()

    fun maxEdgeLengthPx(widthPx: Int, heightPx: Int): Float =
        edgeLengthsPx(widthPx, heightPx).max()

    /** Interior angles in degrees at the four corners, in canonical order. */
    fun interiorAnglesDegrees(widthPx: Int, heightPx: Int): List<Float> {
        requirePositiveSize(widthPx, heightPx)
        return QuadGeometry.interiorAnglesDegrees(toPixelCorners(widthPx, heightPx))
    }

    /** True when the quad is wider than it is tall in the given image. */
    fun isLandscape(widthPx: Int, heightPx: Int): Boolean {
        requirePositiveSize(widthPx, heightPx)
        val bounds = bounds
        return bounds.width * widthPx > bounds.height * heightPx
    }

    /** True when the quad is taller than it is wide in the given image. */
    fun isPortrait(widthPx: Int, heightPx: Int): Boolean {
        requirePositiveSize(widthPx, heightPx)
        val bounds = bounds
        return bounds.height * heightPx > bounds.width * widthPx
    }

    /** Converts the corners into pixel coordinates of a `widthPx x heightPx` image. */
    fun toPixelCorners(widthPx: Int, heightPx: Int): List<ScanPoint> {
        requirePositiveSize(widthPx, heightPx)
        val width = widthPx.toFloat()
        val height = heightPx.toFloat()
        return corners.map { point -> ScanPoint(point.x * width, point.y * height) }
    }

    /** Point-in-quad test in normalized coordinates (used by tests and previews). */
    fun containsNormalized(point: ScanPoint): Boolean =
        QuadGeometry.containsConvexPoint(corners, point)

    override fun toString(): String =
        "ScanQuad(TL=$topLeft, TR=$topRight, BR=$bottomRight, BL=$bottomLeft)"

    companion object {

        /**
         * Numerical tolerance for coordinates that are a hair outside `[0, 1]`
         * because of float rounding. Corners are clamped into the unit square.
         */
        const val COORDINATE_EPSILON: Float = 1e-4f

        /**
         * Creates a quad from corners that are **already** in canonical
         * top-left, top-right, bottom-right, bottom-left order.
         *
         * The order is trusted; the geometry is validated. Use [fromUnordered]
         * when the corner order is not known in advance.
         */
        fun of(
            topLeft: ScanPoint,
            topRight: ScanPoint,
            bottomRight: ScanPoint,
            bottomLeft: ScanPoint
        ): ScanQuad {
            val clamped = listOf(topLeft, topRight, bottomRight, bottomLeft)
                .map(::clampNormalized)
            return ScanQuad(clamped[0], clamped[1], clamped[2], clamped[3])
        }

        /**
         * Creates a quad from four corners in any order.
         *
         * The corners are re-ordered as top-left, top-right, bottom-right,
         * bottom-left, then validated. This is the entry point used by
         * detection.
         */
        fun fromUnordered(points: List<ScanPoint>): ScanQuad {
            require(points.size == 4) {
                "A quad needs exactly four corners, had ${points.size}."
            }
            val clamped = points.map(::clampNormalized)
            val ordered = QuadGeometry.orderCorners(clamped)
            return ScanQuad(ordered[0], ordered[1], ordered[2], ordered[3])
        }

        /**
         * Creates a quad from corners in pixel coordinates of a `widthPx x
         * heightPx` image, in any order.
         */
        fun fromPixelCorners(
            points: List<ScanPoint>,
            widthPx: Int,
            heightPx: Int
        ): ScanQuad {
            requirePositiveSize(widthPx, heightPx)
            require(points.size == 4) {
                "A quad needs exactly four corners, had ${points.size}."
            }
            val width = widthPx.toFloat()
            val height = heightPx.toFloat()
            val normalized = points.map { point ->
                require(point.x in -COORDINATE_EPSILON..(width + COORDINATE_EPSILON)) {
                    "Corner x=${point.x} is outside the image width $widthPx."
                }
                require(point.y in -COORDINATE_EPSILON..(height + COORDINATE_EPSILON)) {
                    "Corner y=${point.y} is outside the image height $heightPx."
                }
                ScanPoint(
                    (point.x / width).coerceIn(0f, 1f),
                    (point.y / height).coerceIn(0f, 1f)
                )
            }
            return fromUnordered(normalized)
        }

        private fun clampNormalized(point: ScanPoint): ScanPoint {
            require(point.x in -COORDINATE_EPSILON..(1f + COORDINATE_EPSILON)) {
                "Corners must be normalized into [0, 1], but x=${point.x} is not."
            }
            require(point.y in -COORDINATE_EPSILON..(1f + COORDINATE_EPSILON)) {
                "Corners must be normalized into [0, 1], but y=${point.y} is not."
            }
            return ScanPoint(
                point.x.coerceIn(0f, 1f),
                point.y.coerceIn(0f, 1f)
            )
        }

        private fun requirePositiveSize(widthPx: Int, heightPx: Int) {
            require(widthPx > 0) { "Image width must be positive, was $widthPx." }
            require(heightPx > 0) { "Image height must be positive, was $heightPx." }
        }
    }
}
