package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.QuadRejectionReason

/**
 * Measurements about one quad candidate, computed on the analysis image.
 *
 * The values are deliberately raw and unitless: scoring can therefore be
 * reviewed and unit tested without a bitmap. All fractions are in `[0, 1]`.
 */
data class QuadMetrics(
    /** Quad area divided by the image area. */
    val areaFraction: Float,
    /** Axis-aligned bounding box area divided by the image area. */
    val frameCoverage: Float,
    /** Four values: how many samples on each side touch a strong edge (0..1). */
    val edgeSupport: List<Float>,
    /** Four values: longest continuous supported run on each side (0..1). */
    val edgeContinuity: List<Float>,
    /** Fraction of the quad interior covered by edge pixels (text, tables, texture). */
    val interiorEdgeDensity: Float,
    /** Four perspective-distorted interior angles in degrees. */
    val interiorAnglesDeg: List<Float>,
    /** Shortest side divided by the image diagonal. */
    val minEdgeLengthFraction: Float,
    /** Longest side divided by the shortest side; always >= 1. */
    val edgeLengthRatio: Float
) {
    init {
        require(areaFraction.isFinite() && areaFraction in 0f..1f) {
            "Area fraction must be in [0, 1], was $areaFraction."
        }
        require(frameCoverage.isFinite() && frameCoverage in 0f..1f) {
            "Frame coverage must be in [0, 1], was $frameCoverage."
        }
        require(edgeSupport.size == 4) { "Exactly four edge support values are required." }
        require(edgeContinuity.size == 4) { "Exactly four edge continuity values are required." }
        require(interiorAnglesDeg.size == 4) { "Exactly four interior angles are required." }
        require(edgeSupport.all { it in 0f..1f }) { "Edge support must be in [0, 1]." }
        require(edgeContinuity.all { it in 0f..1f }) { "Edge continuity must be in [0, 1]." }
        require(interiorEdgeDensity.isFinite() && interiorEdgeDensity >= 0f) {
            "Interior edge density must be finite and non-negative."
        }
        require(interiorAnglesDeg.all { it.isFinite() && it in 0f..180f }) {
            "Interior angles must be in [0, 180] degrees."
        }
        require(minEdgeLengthFraction.isFinite() && minEdgeLengthFraction >= 0f) {
            "Minimum edge fraction must be finite and non-negative."
        }
        require(edgeLengthRatio.isFinite() && edgeLengthRatio >= 1f) {
            "Edge length ratio must be finite and at least 1."
        }
    }
}

/**
 * The individual (and final) scores of a candidate.
 *
 * [rejection] is non-null when a hard geometric gate failed. In that case the
 * candidate must not be used, but the component scores are still retained so the
 * failure can be explained.
 */
data class QuadEvaluation(
    val rejection: QuadRejectionReason?,
    val areaScore: Float,
    val edgeScore: Float,
    val shapeScore: Float,
    val interiorScore: Float,
    val uniquenessScore: Float,
    /**
     * Score without the uniqueness term. Used to rank candidates before the gap
     * between the best and the runner-up is known.
     */
    val baseScore: Float,
    /** Final score including the candidate-gap term. */
    val totalScore: Float
) {
    init {
        require(areaScore in 0f..1f)
        require(edgeScore in 0f..1f)
        require(shapeScore in 0f..1f)
        require(interiorScore in 0f..1f)
        require(uniquenessScore in 0f..1f)
        require(baseScore in 0f..1f)
        require(totalScore in 0f..1f)
    }
}

/**
 * Explainable, deterministic scoring for document quads.
 *
 * The rules are intentionally simple enough to reason about:
 *
 * 1. **Hard gates** reject shapes that cannot be a useful document outline,
 *    regardless of how nice the rest of the evidence looks.
 * 2. **Area** prefers a document that covers a meaningful part of the frame but
 *    is not the frame itself.
 * 3. **Edge evidence** is the strongest signal: proximity to a strong gradient
 *    *and* continuity along the side. A scattered texture produces many nearby
 *    edges but never a long continuous run.
 * 4. **Shape** rewards roughly rectangular interior angles and rejects extreme
 *    side-length imbalance, while still allowing genuine perspective (no A4
 *    aspect-ratio assumption anywhere).
 * 5. **Interior emptiness** prefers a page over a textured background. Printed
 *    text lowers this term but does not fail the candidate.
 * 6. **Uniqueness** rewards a clear winner over the runner-up.
 *
 * Weights sum to one: area 0.18, edge 0.38, shape 0.18, interior 0.12,
 * uniqueness 0.14. The total is the weighted sum with the uniqueness term
 * computed from the final candidate gap.
 */
object DetectionScoring {

    /** Total score at or above this value is reported as HIGH. */
    const val HIGH_SCORE_THRESHOLD: Float = 0.82f

    /** Total score at or above this value (but below HIGH) is reported as MEDIUM. */
    const val MEDIUM_SCORE_THRESHOLD: Float = 0.58f

    /** A document must cover at least this fraction of the frame. */
    const val MIN_AREA_FRACTION: Float = 0.05f

    /**
     * Bounding-box coverage above which a candidate is treated as the whole
     * frame. It must be essentially the image border: a page photographed with a
     * small margin is still a real page and should not be discarded.
     */
    const val FULL_FRAME_COVERAGE: Float = 0.995f

    /** Quad area that, together with a full-frame bounding box, means "no detection". */
    const val FULL_FRAME_AREA: Float = 0.985f

    /** Shortest side, relative to the image diagonal. */
    const val MIN_EDGE_LENGTH_FRACTION: Float = 0.035f

    /** Minimum fraction of an edge that must touch gradient evidence. */
    const val MIN_EDGE_SUPPORT: Float = 0.50f

    /** Minimum longest continuous supported run on an edge. */
    const val MIN_EDGE_CONTINUITY: Float = 0.25f

    /** Reject corners sharper or flatter than these limits. */
    const val MIN_ANGLE_DEGREES: Float = 22f
    const val MAX_ANGLE_DEGREES: Float = 158f

    private const val SINGLE_CANDIDATE_UNIQUENESS = 0.85f
    private const val AREA_WEIGHT = 0.18f
    private const val EDGE_WEIGHT = 0.38f
    private const val SHAPE_WEIGHT = 0.18f
    private const val INTERIOR_WEIGHT = 0.12f
    private const val UNIQUENESS_WEIGHT = 0.14f
    private const val NON_UNIQUENESS_WEIGHT =
        AREA_WEIGHT + EDGE_WEIGHT + SHAPE_WEIGHT + INTERIOR_WEIGHT

    /**
     * Evaluates one candidate.
     *
     * @param candidateGap difference between this candidate's base score and the
     * runner-up's base score. Pass `1f` when ranking a candidate in isolation.
     * @param candidateCount number of distinct candidates in the run.
     */
    fun evaluate(
        metrics: QuadMetrics,
        candidateGap: Float = 1f,
        candidateCount: Int = 1
    ): QuadEvaluation {
        require(candidateGap.isFinite() && candidateGap >= 0f) {
            "Candidate gap must be finite and non-negative, was $candidateGap."
        }
        require(candidateCount >= 0) { "Candidate count must not be negative." }

        val rejection = firstRejection(metrics)
        val areaScore = areaScore(metrics.areaFraction)
        val edgeScore = edgeScore(metrics)
        val shapeScore = shapeScore(metrics)
        val interiorScore = interiorScore(metrics.interiorEdgeDensity)
        val uniquenessScore = uniquenessScore(candidateGap, candidateCount)

        val baseScore = (
            AREA_WEIGHT * areaScore +
                EDGE_WEIGHT * edgeScore +
                SHAPE_WEIGHT * shapeScore +
                INTERIOR_WEIGHT * interiorScore
            ) / NON_UNIQUENESS_WEIGHT
        val totalScore = NON_UNIQUENESS_WEIGHT * baseScore +
            UNIQUENESS_WEIGHT * uniquenessScore

        return QuadEvaluation(
            rejection = rejection,
            areaScore = areaScore.coerceIn(0f, 1f),
            edgeScore = edgeScore.coerceIn(0f, 1f),
            shapeScore = shapeScore.coerceIn(0f, 1f),
            interiorScore = interiorScore.coerceIn(0f, 1f),
            uniquenessScore = uniquenessScore.coerceIn(0f, 1f),
            baseScore = baseScore.coerceIn(0f, 1f),
            totalScore = totalScore.coerceIn(0f, 1f)
        )
    }

    /**
     * Two equally good pages can each score 0.93 even with a zero gap.
     * Keep the raw score for diagnostics, but require review when uniqueness
     * is weaker than the evidence of a single accepted candidate.
     */
    internal fun confidenceFor(evaluation: QuadEvaluation): DetectionConfidence {
        val confidence = confidenceFor(evaluation.totalScore)
        return if (confidence == DetectionConfidence.HIGH &&
            evaluation.uniquenessScore < SINGLE_CANDIDATE_UNIQUENESS
        ) DetectionConfidence.MEDIUM else confidence
    }

    fun confidenceFor(totalScore: Float): DetectionConfidence {
        require(totalScore.isFinite()) { "Score must be finite." }
        return when {
            totalScore >= HIGH_SCORE_THRESHOLD -> DetectionConfidence.HIGH
            totalScore >= MEDIUM_SCORE_THRESHOLD -> DetectionConfidence.MEDIUM
            else -> DetectionConfidence.NOT_FOUND
        }
    }

    private fun firstRejection(metrics: QuadMetrics): QuadRejectionReason? {
        if (metrics.areaFraction < MIN_AREA_FRACTION) {
            return QuadRejectionReason.AREA_TOO_SMALL
        }
        if (metrics.frameCoverage >= FULL_FRAME_COVERAGE &&
            metrics.areaFraction >= FULL_FRAME_AREA
        ) {
            return QuadRejectionReason.FULL_FRAME
        }
        if (metrics.minEdgeLengthFraction < MIN_EDGE_LENGTH_FRACTION) {
            return QuadRejectionReason.EDGE_TOO_SHORT
        }
        if (metrics.interiorAnglesDeg.any {
                it < MIN_ANGLE_DEGREES || it > MAX_ANGLE_DEGREES
            }
        ) {
            return QuadRejectionReason.ANGLE_OUT_OF_RANGE
        }
        if (metrics.edgeSupport.any { it < MIN_EDGE_SUPPORT }) {
            return QuadRejectionReason.EDGE_UNSUPPORTED
        }
        if (metrics.edgeContinuity.any { it < MIN_EDGE_CONTINUITY }) {
            return QuadRejectionReason.EDGE_DISCONTINUOUS
        }
        return null
    }

    private fun areaScore(areaFraction: Float): Float = when {
        areaFraction < MIN_AREA_FRACTION -> 0f
        areaFraction < 0.12f -> (areaFraction - MIN_AREA_FRACTION) / (0.12f - MIN_AREA_FRACTION)
        areaFraction <= 0.85f -> 1f
        areaFraction <= FULL_FRAME_COVERAGE ->
            1f - 0.55f * (areaFraction - 0.85f) / (FULL_FRAME_COVERAGE - 0.85f)
        else -> 0.2f
    }

    private fun edgeScore(metrics: QuadMetrics): Float {
        val sideQuality = List(4) { index ->
            0.72f * metrics.edgeSupport[index] + 0.28f * metrics.edgeContinuity[index]
        }
        val mean = sideQuality.average().toFloat()
        val worst = sideQuality.min()
        return 0.60f * mean + 0.40f * worst
    }

    private fun shapeScore(metrics: QuadMetrics): Float {
        val angleScore = metrics.interiorAnglesDeg
            .map { angle -> 1f - (kotlin.math.abs(angle - 90f) / 65f).coerceIn(0f, 1f) }
            .average()
            .toFloat()
        // 1.6:1 is considered a perfectly normal page side ratio (allowing for
        // perspective). The score falls linearly and reaches zero at 8:1, which
        // would be a sliver rather than a page.
        val sideBalance = 1f - ((metrics.edgeLengthRatio - 1.6f) / 6.4f).coerceIn(0f, 1f)
        return 0.65f * angleScore + 0.35f * sideBalance
    }

    private fun interiorScore(interiorEdgeDensity: Float): Float =
        1f - (interiorEdgeDensity / 0.30f).coerceIn(0f, 1f)

    private fun uniquenessScore(candidateGap: Float, candidateCount: Int): Float {
        // A single candidate gets a good but not perfect uniqueness score: no
        // competitor means no evidence of ambiguity, but also no confirmation.
        if (candidateCount <= 1) return SINGLE_CANDIDATE_UNIQUENESS
        return 0.5f + 0.5f * (candidateGap / 0.10f).coerceIn(0f, 1f)
    }
}
