package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests of the crop draft rules.
 *
 * The draft is the only place where a drag becomes a candidate [ScanQuad], so
 * these tests pin down the two properties the editor relies on: corner identity
 * is stable and an invalid move never replaces the last valid quad.
 */
class QuadDraftTest {

    private val squareQuad: ScanQuad = ScanQuad.of(
        ScanPoint(0.1f, 0.1f),
        ScanPoint(0.9f, 0.1f),
        ScanPoint(0.9f, 0.9f),
        ScanPoint(0.1f, 0.9f)
    )

    private val imageWidth = 1000
    private val imageHeight = 1000

    private fun draftOf(quad: ScanQuad = squareQuad): QuadDraft = QuadDraft.of(quad)

    private fun assertCornersEqual(expected: ScanQuad, actual: ScanQuad) {
        for (index in 0 until 4) {
            assertEquals("corner $index x", expected.corners[index].x, actual.corners[index].x, 1e-6f)
            assertEquals("corner $index y", expected.corners[index].y, actual.corners[index].y, 1e-6f)
        }
    }

    // ------------------------------------------------------------------
    // Construction
    // ------------------------------------------------------------------

    @Test
    fun aFullFrameDraftIsTheCompleteImage() {
        val draft = QuadDraft.fullFrame()

        assertTrue(draft.isFullFrame)
        assertCornersEqual(ScanPageSpec.FULL_FRAME_QUAD, draft.quad)
        assertEquals(ScanPoint(0f, 0f), draft.corner(QuadCorner.TOP_LEFT))
        assertEquals(ScanPoint(1f, 1f), draft.corner(QuadCorner.BOTTOM_RIGHT))
    }

    @Test
    fun anAutomaticOrManualCropIsPreservedExactly() {
        val automatic = ScanQuad.of(
            ScanPoint(0.12f, 0.08f),
            ScanPoint(0.94f, 0.11f),
            ScanPoint(0.9f, 0.93f),
            ScanPoint(0.07f, 0.88f)
        )

        val draft = QuadDraft.of(automatic)

        assertCornersEqual(automatic, draft.quad)
        assertFalse(draft.isFullFrame)
    }

    // ------------------------------------------------------------------
    // Accepted moves
    // ------------------------------------------------------------------

    @Test
    fun movingOneCornerKeepsTheOtherThreeFixed() {
        val draft = draftOf()
        val target = ScanPoint(0.2f, 0.15f)

        val result = draft.moveCorner(QuadCorner.TOP_LEFT, target, imageWidth, imageHeight)

        assertTrue(result.accepted)
        assertEquals(target, result.draft.corner(QuadCorner.TOP_LEFT))
        assertEquals(squareQuad.topRight, result.draft.corner(QuadCorner.TOP_RIGHT))
        assertEquals(squareQuad.bottomRight, result.draft.corner(QuadCorner.BOTTOM_RIGHT))
        assertEquals(squareQuad.bottomLeft, result.draft.corner(QuadCorner.BOTTOM_LEFT))
    }

    @Test
    fun cornerIdentityNeverSwapsWhileDragging() {
        var draft = draftOf()

        // Drag the top-left corner around the upper-left quadrant; it must stay
        // corner index 0 and must never be re-ordered with another corner.
        for (step in 0 until 8) {
            val x = 0.1f + step * 0.02f
            val y = 0.1f + step * 0.015f
            val result = draft.moveCorner(
                QuadCorner.TOP_LEFT,
                ScanPoint(x, y),
                imageWidth,
                imageHeight
            )
            assertTrue("move $step should be accepted", result.accepted)
            draft = result.draft
            assertEquals(x, draft.corners[0].x, 1e-6f)
            assertEquals(y, draft.corners[0].y, 1e-6f)
            assertEquals(squareQuad.bottomRight, draft.corners[2])
        }
    }

    @Test
    fun consecutiveMovesAccumulate() {
        var draft = draftOf()

        for (step in 0 until 10) {
            val result = draft.moveCorner(
                QuadCorner.BOTTOM_RIGHT,
                ScanPoint(0.9f - step * 0.02f, 0.9f - step * 0.02f),
                imageWidth,
                imageHeight
            )
            assertTrue(result.accepted)
            draft = result.draft
        }

        assertEquals(0.72f, draft.corners[2].x, 1e-5f)
        assertEquals(0.72f, draft.corners[2].y, 1e-5f)
    }

    @Test
    fun anEdgeOfExactlyTwoPercentIsAccepted() {
        // Top edge: 0.1 -> 0.12 is 20 px on a 1000 px image, i.e. exactly the
        // documented minimum.
        val result = draftOf().moveCorner(
            QuadCorner.TOP_RIGHT,
            ScanPoint(0.12f, 0.1f),
            imageWidth,
            imageHeight
        )

        assertTrue(result.accepted)
        assertEquals(0.12f, result.draft.corners[1].x, 1e-6f)
    }

    // ------------------------------------------------------------------
    // Rejected moves
    // ------------------------------------------------------------------

    @Test
    fun aSelfIntersectingMoveIsRejected() {
        // Pull the top-left corner below the bottom edge: the top edge would
        // cross the bottom edge.
        val result = draftOf().moveCorner(
            QuadCorner.TOP_LEFT,
            ScanPoint(0.2f, 0.95f),
            imageWidth,
            imageHeight
        )

        assertFalse(result.accepted)
        assertCornersEqual(squareQuad, result.draft.quad)
    }

    @Test
    fun aConcaveMoveIsRejected() {
        // Push the top-right corner inward so the outline turns inwards.
        val result = draftOf().moveCorner(
            QuadCorner.TOP_RIGHT,
            ScanPoint(0.5f, 0.6f),
            imageWidth,
            imageHeight
        )

        assertFalse(result.accepted)
        assertCornersEqual(squareQuad, result.draft.quad)
    }

    @Test
    fun aDegenerateMoveIsRejected() {
        val result = draftOf().moveCorner(
            QuadCorner.TOP_LEFT,
            ScanPoint(0.9f, 0.1f),
            imageWidth,
            imageHeight
        )

        assertFalse(result.accepted)
    }

    @Test
    fun aTooSmallQuadIsRejectedByTheUiProtection() {
        // 0.005 of a 1000 px image is 5 px, far below the 2 % minimum, while the
        // shape itself is still convex (only the UI rule rejects it).
        val result = draftOf().moveCorner(
            QuadCorner.TOP_RIGHT,
            ScanPoint(0.105f, 0.1f),
            imageWidth,
            imageHeight
        )

        assertFalse(result.accepted)
        assertEquals(QuadDraft.MIN_EDGE_FRACTION, 0.02f, 0f)
    }

    @Test
    fun aTouchOutsideTheNormalizedImageIsRejected() {
        val result = draftOf().moveCorner(
            QuadCorner.TOP_LEFT,
            ScanPoint(1.4f, 0.2f),
            imageWidth,
            imageHeight
        )

        assertFalse(result.accepted)
        assertCornersEqual(squareQuad, result.draft.quad)
    }

    @Test
    fun aRejectedMoveKeepsTheLastValidQuad() {
        val accepted = draftOf().moveCorner(
            QuadCorner.TOP_LEFT,
            ScanPoint(0.2f, 0.2f),
            imageWidth,
            imageHeight
        ).draft

        val rejected = accepted.moveCorner(
            QuadCorner.TOP_LEFT,
            ScanPoint(0.95f, 0.99f),
            imageWidth,
            imageHeight
        )

        assertFalse(rejected.accepted)
        assertSame("The rejected result must be the unchanged draft", accepted, rejected.draft)
        assertCornersEqual(accepted.quad, rejected.draft.quad)
    }

    @Test
    fun anUnknownImageSizeSkipsOnlyTheMinimumEdgeRule() {
        val result = draftOf().moveCorner(
            QuadCorner.TOP_RIGHT,
            ScanPoint(0.105f, 0.1f),
            imageWidth = 0,
            imageHeight = 0
        )

        assertTrue("The model rules still apply, but no pixel size is known", result.accepted)
    }
}
