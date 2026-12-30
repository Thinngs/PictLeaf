package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import kotlin.math.min

/**
 * Identity of one crop corner.
 *
 * The order is the canonical [ScanQuad] order and must never change: corner
 * identity is what makes a drag edit exactly one corner instead of re-ordering
 * the polygon. The index of a corner in this enum equals its index in
 * [ScanQuad.corners].
 */
internal enum class QuadCorner {
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_RIGHT,
    BOTTOM_LEFT
}

/**
 * Outcome of one corner drag.
 *
 * [accepted] is `false` when the candidate quad violates a model constraint or
 * the minimum edge protection; [draft] is then the unchanged draft, i.e. the
 * last valid quad is kept instead of being replaced by a broken one.
 */
internal data class QuadMoveResult(val draft: QuadDraft, val accepted: Boolean)

/**
 * The interactive crop draft of one page.
 *
 * It always holds a **valid** [ScanQuad]; the last valid value is the only value
 * it ever stores. A move that would produce a self-intersecting, concave,
 * degenerate or too small quad is rejected ([QuadMoveResult.accepted] `false`)
 * and the caller keeps drawing the previous quad.
 *
 * ### Corner order
 *
 * [QuadCorner] is the only way a corner is addressed, so the four corners keep
 * their identity while dragging. The candidate is built with
 * [ScanQuad.of] (ordered construction, *not* `fromUnordered`): a drag never
 * silently re-orders the polygon to "fix" an invalid shape, which would move
 * three other corners under the user's finger.
 *
 * ### Model and UI rules
 *
 * [ScanQuad] already rejects out-of-range coordinates, zero area, concave
 * corners (including collinear ones) and self-intersection. On top of that the
 * editor refuses a quad whose shortest edge is below
 * [MIN_EDGE_FRACTION] of the smaller image dimension: a 2 % strip is not a
 * usable document and the user cannot aim it precisely. The UI rule is strictly
 * stronger than the model rule, so the two can never disagree about accepting a
 * move.
 *
 * Pure Kotlin: every rule above is covered by host JVM tests.
 */
internal class QuadDraft private constructor(val quad: ScanQuad) {

    /** The four corners in canonical order. */
    val corners: List<ScanPoint>
        get() = quad.corners

    /** The current position of one corner. */
    fun corner(corner: QuadCorner): ScanPoint = corners[corner.ordinal]

    /** True when this draft already covers the complete image. */
    val isFullFrame: Boolean
        get() = ScanPageSpec.isFullFrame(quad)

    /**
     * Moves exactly one corner.
     *
     * @param corner identity of the corner to move; the other three are copied
     *   unchanged.
     * @param point target position in normalized image coordinates (S2).
     * @param imageWidth width of the image the coordinates are normalized
     *   against; only used by the minimum edge protection.
     * @param imageHeight height of the same image.
     * @return the accepted draft, or this draft with `accepted = false`.
     */
    fun moveCorner(
        corner: QuadCorner,
        point: ScanPoint,
        imageWidth: Int,
        imageHeight: Int
    ): QuadMoveResult {
        if (!point.x.isFinite() || !point.y.isFinite()) return QuadMoveResult(this, false)

        val points = corners.toMutableList()
        points[corner.ordinal] = point

        val candidate = try {
            ScanQuad.of(points[0], points[1], points[2], points[3])
        } catch (e: IllegalArgumentException) {
            // Self-intersecting, concave, degenerate or outside the image: keep
            // the last valid quad.
            return QuadMoveResult(this, false)
        }

        if (!hasMinimumEdge(candidate, imageWidth, imageHeight)) {
            return QuadMoveResult(this, false)
        }
        return QuadMoveResult(QuadDraft(candidate), true)
    }

    override fun toString(): String = "QuadDraft(${quad.corners})"

    companion object {

        /**
         * Shortest accepted edge, as a fraction of `min(imageWidth, imageHeight)`.
         *
         * The v3.2 reference value for the editor; the model itself only rejects
         * a much smaller (degenerate) shape.
         */
        const val MIN_EDGE_FRACTION: Float = 0.02f

        /** Wraps an already valid quad (the committed crop, a full frame, ...). */
        fun of(quad: ScanQuad): QuadDraft = QuadDraft(quad)

        /** The complete image as a draft; the "use the whole image" seed. */
        fun fullFrame(): QuadDraft = QuadDraft(ScanPageSpec.FULL_FRAME_QUAD)

        /**
         * True when every edge is at least [MIN_EDGE_FRACTION] of the smaller
         * image dimension. An unknown (non-positive) image size skips the rule
         * instead of rejecting every move.
         */
        fun hasMinimumEdge(quad: ScanQuad, imageWidth: Int, imageHeight: Int): Boolean {
            if (imageWidth <= 0 || imageHeight <= 0) return true
            val minEdge = quad.minEdgeLengthPx(imageWidth, imageHeight)
            val reference = min(imageWidth, imageHeight).toFloat()
            return minEdge >= MIN_EDGE_FRACTION * reference
        }
    }
}
