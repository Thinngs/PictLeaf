package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.DetectionDiagnostics
import com.eidric.imagetopdf.scanner.model.DetectionNote
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import com.eidric.imagetopdf.scanner.model.QuadRejectionReason

/**
 * Pure-Kotlin document outline detector.
 *
 * Input is a single-channel analysis image (long edge already capped by the
 * caller). Output is a [DocumentDetectionResult] with normalized corners, a
 * confidence level and fully populated diagnostics.
 *
 * The detector is deliberately conservative:
 *
 * - a failed run returns [DetectionConfidence.NOT_FOUND] with `quad == null`;
 *   it never falls back to "the whole image";
 * - an ambiguous run returns [DetectionConfidence.MEDIUM] so the UI can ask the
 *   user instead of cropping silently;
 * - a HIGH result requires geometric gates to pass *and* a score well above the
 *   runner-up (or a single, very clean candidate).
 *
 * No Android class is used here, which is what makes the synthetic-image
 * accuracy tests possible on the host JVM.
 */
class DocumentGeometryDetector {

    /**
     * @param sourceWidth width of the full-resolution image the caller passed
     * in. Defaults to the analysis width; the value only affects the reported
     * diagnostics and [DocumentDetectionResult.quadInSourcePixels].
     */
    fun detect(
        image: GrayImage,
        sourceWidth: Int = image.width,
        sourceHeight: Int = image.height
    ): DocumentDetectionResult {
        require(sourceWidth > 0) { "Source width must be positive, was $sourceWidth." }
        require(sourceHeight > 0) { "Source height must be positive, was $sourceHeight." }

        if (minOf(image.width, image.height) < MIN_ANALYSIS_DIMENSION) {
            return notFound(
                image = image,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                notes = listOf(DetectionNote.IMAGE_TOO_SMALL)
            )
        }

        val edgeMap = EdgeExtractor.extract(image)
        if (edgeMap.peakGradient < EdgeExtractor.MIN_PEAK_GRADIENT) {
            return notFound(
                image = image,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                edgeMap = edgeMap,
                notes = listOf(DetectionNote.LOW_GRADIENT)
            )
        }
        if (edgeMap.edgePixelCount < EdgeExtractor.MIN_EDGE_PIXELS) {
            return notFound(
                image = image,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                edgeMap = edgeMap,
                notes = listOf(DetectionNote.INSUFFICIENT_EDGE_PIXELS)
            )
        }

        val search = QuadCandidateFinder.find(edgeMap)
        if (search.candidates.isEmpty()) {
            val note = if (search.componentCount == 0) {
                DetectionNote.NO_EDGE_COMPONENTS
            } else {
                DetectionNote.NO_VALID_QUAD
            }
            return notFound(
                image = image,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                edgeMap = edgeMap,
                componentCount = search.componentCount,
                notes = listOf(note)
            )
        }

        val ranked = search.candidates
            .map { candidate -> candidate to DetectionScoring.evaluate(candidate.metrics) }
            .sortedByDescending { (_, evaluation) -> evaluation.baseScore }

        val rejectedReasons = ranked
            .mapNotNull { (_, evaluation) -> evaluation.rejection }
        val accepted = ranked.filter { (_, evaluation) -> evaluation.rejection == null }

        if (accepted.isEmpty()) {
            return notFound(
                image = image,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                edgeMap = edgeMap,
                componentCount = search.componentCount,
                rejectedReasons = rejectedReasons,
                candidateCount = ranked.size,
                notes = listOf(DetectionNote.NO_VALID_QUAD)
            )
        }

        val best = accepted.first()
        val candidateGap = if (accepted.size >= 2) {
            (best.second.baseScore - accepted[1].second.baseScore).coerceAtLeast(0f)
        } else {
            1f
        }
        val evaluation = DetectionScoring.evaluate(
            metrics = best.first.metrics,
            candidateGap = candidateGap,
            candidateCount = accepted.size
        )
        val confidence = DetectionScoring.confidenceFor(evaluation)

        val notes = buildList {
            if (accepted.size == 1) add(DetectionNote.NO_COMPETING_CANDIDATE)
            if (confidence == DetectionConfidence.NOT_FOUND) add(DetectionNote.LOW_CONFIDENCE)
        }

        val diagnostics = diagnosticsFor(
            edgeMap = edgeMap,
            componentCount = search.componentCount,
            candidateCount = accepted.size,
            evaluation = evaluation,
            metrics = best.first.metrics,
            rejectedReasons = rejectedReasons,
            notes = notes
        )

        return DocumentDetectionResult(
            confidence = confidence,
            quad = if (confidence == DetectionConfidence.NOT_FOUND) null else best.first.quad,
            score = evaluation.totalScore,
            analysisWidth = image.width,
            analysisHeight = image.height,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            diagnostics = diagnostics
        )
    }

    private fun notFound(
        image: GrayImage,
        sourceWidth: Int,
        sourceHeight: Int,
        edgeMap: EdgeMap? = null,
        componentCount: Int = 0,
        rejectedReasons: List<QuadRejectionReason> = emptyList(),
        candidateCount: Int = 0,
        notes: List<DetectionNote>
    ): DocumentDetectionResult {
        val diagnostics = DetectionDiagnostics(
            edgeThreshold = edgeMap?.threshold ?: 0f,
            edgeDensity = edgeMap?.density ?: 0f,
            edgePixelCount = edgeMap?.edgePixelCount ?: 0,
            componentCount = componentCount,
            candidateCount = candidateCount,
            rejectedCandidateReasons = rejectedReasons,
            notes = notes
        )
        return DocumentDetectionResult(
            confidence = DetectionConfidence.NOT_FOUND,
            quad = null,
            score = 0f,
            analysisWidth = image.width,
            analysisHeight = image.height,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            diagnostics = diagnostics
        )
    }

    private fun diagnosticsFor(
        edgeMap: EdgeMap,
        componentCount: Int,
        candidateCount: Int,
        evaluation: QuadEvaluation,
        metrics: QuadMetrics,
        rejectedReasons: List<QuadRejectionReason>,
        notes: List<DetectionNote>
    ): DetectionDiagnostics = DetectionDiagnostics(
        edgeThreshold = edgeMap.threshold,
        edgeDensity = edgeMap.density,
        edgePixelCount = edgeMap.edgePixelCount,
        componentCount = componentCount,
        candidateCount = candidateCount,
        bestBaseScore = evaluation.baseScore,
        bestTotalScore = evaluation.totalScore,
        bestAreaScore = evaluation.areaScore,
        bestEdgeScore = evaluation.edgeScore,
        bestShapeScore = evaluation.shapeScore,
        bestInteriorScore = evaluation.interiorScore,
        bestUniquenessScore = evaluation.uniquenessScore,
        bestEdgeSupport = metrics.edgeSupport,
        bestEdgeContinuity = metrics.edgeContinuity,
        bestInteriorEdgeDensity = metrics.interiorEdgeDensity,
        rejectedCandidateReasons = rejectedReasons,
        notes = notes
    )

    private companion object {
        /** Analysis images smaller than this cannot contain a useful outline. */
        const val MIN_ANALYSIS_DIMENSION = 32
    }
}
