package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.QuadRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the scoring rules. These pin down the explainable thresholds so
 * a future tuning change cannot silently accept a full-frame quad or a
 * texture-only candidate.
 */
class DetectionScoringTest {

    private fun metrics(
        area: Float = 0.45f,
        coverage: Float = 0.55f,
        support: List<Float> = listOf(0.98f, 0.97f, 0.98f, 0.96f),
        continuity: List<Float> = listOf(0.98f, 0.97f, 0.98f, 0.96f),
        interiorDensity: Float = 0.02f,
        angles: List<Float> = listOf(89f, 91f, 90f, 90f),
        minEdgeFraction: Float = 0.35f,
        ratio: Float = 1.25f
    ) = QuadMetrics(
        areaFraction = area,
        frameCoverage = coverage,
        edgeSupport = support,
        edgeContinuity = continuity,
        interiorEdgeDensity = interiorDensity,
        interiorAnglesDeg = angles,
        minEdgeLengthFraction = minEdgeFraction,
        edgeLengthRatio = ratio
    )

    @Test
    fun cleanDocumentScoresHigh() {
        val evaluation = DetectionScoring.evaluate(metrics(), candidateGap = 1f)

        assertNull(evaluation.rejection)
        assertTrue(evaluation.totalScore >= DetectionScoring.HIGH_SCORE_THRESHOLD)
        assertEquals(
            DetectionConfidence.HIGH,
            DetectionScoring.confidenceFor(evaluation.totalScore)
        )
        assertTrue(evaluation.edgeScore > 0.95f)
        assertTrue(evaluation.areaScore > 0.99f)
    }

    @Test
    fun areaTooSmallIsRejected() {
        val evaluation = DetectionScoring.evaluate(metrics(area = 0.03f, coverage = 0.05f))

        assertEquals(QuadRejectionReason.AREA_TOO_SMALL, evaluation.rejection)
    }

    @Test
    fun wholeFrameQuadIsRejectedEvenWithPerfectEdges() {
        val evaluation = DetectionScoring.evaluate(
            metrics(area = 0.995f, coverage = 0.999f)
        )

        assertEquals(QuadRejectionReason.FULL_FRAME, evaluation.rejection)
    }

    @Test
    fun tightlyFramedPageIsNotMistakenForTheWholeFrame() {
        val evaluation = DetectionScoring.evaluate(
            metrics(area = 0.96f, coverage = 0.99f)
        )

        assertNull(evaluation.rejection)
        assertTrue(evaluation.totalScore >= DetectionScoring.MEDIUM_SCORE_THRESHOLD)
    }

    @Test
    fun shortEdgeIsRejected() {
        val evaluation = DetectionScoring.evaluate(
            metrics(minEdgeFraction = 0.01f)
        )

        assertEquals(QuadRejectionReason.EDGE_TOO_SHORT, evaluation.rejection)
    }

    @Test
    fun unsupportedSideIsRejected() {
        val evaluation = DetectionScoring.evaluate(
            metrics(support = listOf(0.98f, 0.98f, 0.40f, 0.97f))
        )

        assertEquals(QuadRejectionReason.EDGE_UNSUPPORTED, evaluation.rejection)
    }

    @Test
    fun scatteredSupportIsRejectedAsDiscontinuous() {
        val evaluation = DetectionScoring.evaluate(
            metrics(continuity = listOf(0.98f, 0.98f, 0.10f, 0.97f))
        )

        assertEquals(QuadRejectionReason.EDGE_DISCONTINUOUS, evaluation.rejection)
    }

    @Test
    fun implausiblePerspectiveAngleIsRejected() {
        val evaluation = DetectionScoring.evaluate(
            metrics(angles = listOf(89f, 91f, 10f, 90f))
        )

        assertEquals(QuadRejectionReason.ANGLE_OUT_OF_RANGE, evaluation.rejection)
    }

    @Test
    fun moderateEvidenceScoresMediumNotHigh() {
        val evaluation = DetectionScoring.evaluate(
            metrics(
                area = 0.25f,
                coverage = 0.4f,
                support = listOf(0.74f, 0.72f, 0.70f, 0.75f),
                continuity = listOf(0.68f, 0.64f, 0.66f, 0.70f),
                interiorDensity = 0.12f,
                angles = listOf(78f, 102f, 82f, 98f),
                ratio = 1.8f
            ),
            candidateGap = 0.02f,
            candidateCount = 3
        )

        assertNull(evaluation.rejection)
        assertEquals(
            DetectionConfidence.MEDIUM,
            DetectionScoring.confidenceFor(evaluation.totalScore)
        )
    }

    @Test
    fun weakEvidenceIsNotFound() {
        val evaluation = DetectionScoring.evaluate(
            metrics(
                area = 0.08f,
                coverage = 0.25f,
                support = listOf(0.55f, 0.52f, 0.56f, 0.54f),
                continuity = listOf(0.30f, 0.28f, 0.31f, 0.29f),
                interiorDensity = 0.28f,
                angles = listOf(65f, 115f, 70f, 110f),
                ratio = 3.4f
            ),
            candidateGap = 0.01f,
            candidateCount = 4
        )

        assertNull(evaluation.rejection)
        assertEquals(
            DetectionConfidence.NOT_FOUND,
            DetectionScoring.confidenceFor(evaluation.totalScore)
        )
    }

    @Test
    fun candidateGapAffectsOnlyTheUniquenessTerm() {
        val noGap = DetectionScoring.evaluate(metrics(), candidateGap = 0f, candidateCount = 3)
        val clearGap = DetectionScoring.evaluate(metrics(), candidateGap = 0.2f, candidateCount = 3)

        assertEquals(noGap.baseScore, clearGap.baseScore, 1e-6f)
        assertEquals(0.5f, noGap.uniquenessScore, 1e-6f)
        assertEquals(1f, clearGap.uniquenessScore, 1e-6f)
        assertTrue(clearGap.totalScore > noGap.totalScore)
    }

    @Test
    fun singleCandidateGetsAStableUniquenessScore() {
        val evaluation = DetectionScoring.evaluate(metrics(), candidateGap = 1f, candidateCount = 1)

        assertEquals(0.85f, evaluation.uniquenessScore, 1e-6f)
    }

    @Test
    fun confidenceThresholdsAreExplicit() {
        assertEquals(
            DetectionConfidence.HIGH,
            DetectionScoring.confidenceFor(DetectionScoring.HIGH_SCORE_THRESHOLD)
        )
        assertEquals(
            DetectionConfidence.MEDIUM,
            DetectionScoring.confidenceFor(DetectionScoring.HIGH_SCORE_THRESHOLD - 0.001f)
        )
        assertEquals(
            DetectionConfidence.MEDIUM,
            DetectionScoring.confidenceFor(DetectionScoring.MEDIUM_SCORE_THRESHOLD)
        )
        assertEquals(
            DetectionConfidence.NOT_FOUND,
            DetectionScoring.confidenceFor(DetectionScoring.MEDIUM_SCORE_THRESHOLD - 0.001f)
        )
    }

    @Test
    fun texturedInteriorLowersTheInteriorScore() {
        val blank = DetectionScoring.evaluate(metrics(interiorDensity = 0.01f))
        val textPage = DetectionScoring.evaluate(metrics(interiorDensity = 0.15f))
        val texture = DetectionScoring.evaluate(metrics(interiorDensity = 0.45f))

        assertTrue(blank.interiorScore > textPage.interiorScore)
        assertTrue(textPage.interiorScore > texture.interiorScore)
        assertNotNull(texture.totalScore)
    }

    @Test
    fun metricsValidationRejectsMalformedEvidence() {
        assertThrows(IllegalArgumentException::class.java) {
            metrics(area = 1.2f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            metrics(support = listOf(1f, 1f, 1f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            metrics(angles = listOf(90f, 90f, 90f, Float.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            metrics(ratio = 0.5f)
        }
    }
}
