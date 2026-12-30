package com.eidric.imagetopdf.scanner.model

/**
 * How much the detector trusts its best quad.
 *
 * The distinction is deliberate and user visible:
 *
 * - [HIGH]: the quad passed all geometric gates and its score is well above the
 *   competition. A caller may suggest an automatic crop.
 * - [MEDIUM]: a plausible quad exists, but the evidence is not strong enough
 *   for an unattended crop. The caller must show it for confirmation.
 * - [NOT_FOUND]: no trustworthy document outline was found. Callers must keep
 *   the complete original image. In particular, this state never carries a
 *   fabricated "whole image" quad.
 */
enum class DetectionConfidence {
    HIGH,
    MEDIUM,
    NOT_FOUND
}

/**
 * Machine readable reason why a quad candidate was discarded.
 *
 * The detector keeps these in [DetectionDiagnostics] so a failure can be
 * explained in tests and in the final report instead of silently degrading.
 */
enum class QuadRejectionReason {
    /** The quad covers too little of the image to be a useful document. */
    AREA_TOO_SMALL,

    /** The quad is essentially the whole image; it is not evidence of a document. */
    FULL_FRAME,

    /** At least one edge is too short relative to the image diagonal. */
    EDGE_TOO_SHORT,

    /** Too few samples along at least one edge touch a strong gradient. */
    EDGE_UNSUPPORTED,

    /** The supporting gradient pixels along an edge are scattered, not continuous. */
    EDGE_DISCONTINUOUS,

    /** A perspective-distorted corner is implausibly acute or obtuse. */
    ANGLE_OUT_OF_RANGE,

    /** Two corners coincide / three corners are collinear. */
    DEGENERATE,

    /** The ordered corners form a bow-tie. */
    SELF_INTERSECTING,

    /** A corner falls outside the analysed image. */
    OUT_OF_BOUNDS,

    /** Another candidate describes the same quad with a better score. */
    DUPLICATE
}

/**
 * Non-fatal observations about a detection run.
 *
 * These are mostly useful when [DetectionConfidence.NOT_FOUND] is returned: they
 * say *why* the detector stopped instead of guessing.
 */
enum class DetectionNote {
    /** No usable image was supplied (too small). */
    IMAGE_TOO_SMALL,

    /** The image has almost no gradient energy (blank or extremely soft). */
    LOW_GRADIENT,

    /** Too few edge pixels survived thresholding. */
    INSUFFICIENT_EDGE_PIXELS,

    /** Edge pixels existed, but no component was large enough to be an outline. */
    NO_EDGE_COMPONENTS,

    /** Components existed, but no valid quadrilateral could be fitted. */
    NO_VALID_QUAD,

    /** A valid quad existed, but its score was below the medium threshold. */
    LOW_CONFIDENCE,

    /** Only one candidate was found; there was no competitor to compare against. */
    NO_COMPETING_CANDIDATE
}

/**
 * Explainable measurements and scores from one detection run.
 *
 * Every field is a plain value so the complete result can be logged in a bug
 * report or asserted in a test without touching Android.
 */
data class DetectionDiagnostics(
    val edgeThreshold: Float = 0f,
    val edgeDensity: Float = 0f,
    val edgePixelCount: Int = 0,
    val componentCount: Int = 0,
    val candidateCount: Int = 0,
    val bestBaseScore: Float = 0f,
    val bestTotalScore: Float = 0f,
    val bestAreaScore: Float = 0f,
    val bestEdgeScore: Float = 0f,
    val bestShapeScore: Float = 0f,
    val bestInteriorScore: Float = 0f,
    val bestUniquenessScore: Float = 0f,
    val bestEdgeSupport: List<Float> = emptyList(),
    val bestEdgeContinuity: List<Float> = emptyList(),
    val bestInteriorEdgeDensity: Float = 0f,
    val rejectedCandidateReasons: List<QuadRejectionReason> = emptyList(),
    val notes: List<DetectionNote> = emptyList()
) {
    init {
        require(edgeThreshold.isFinite()) { "Edge threshold must be finite." }
        require(edgeDensity.isFinite() && edgeDensity >= 0f) {
            "Edge density must be finite and non-negative, was $edgeDensity."
        }
        require(edgePixelCount >= 0) { "Edge pixel count must not be negative." }
        require(componentCount >= 0) { "Component count must not be negative." }
        require(candidateCount >= 0) { "Candidate count must not be negative." }
        require(bestEdgeSupport.all { it.isFinite() && it in 0f..1f }) {
            "Edge support values must be finite fractions in [0, 1]."
        }
        require(bestEdgeContinuity.all { it.isFinite() && it in 0f..1f }) {
            "Edge continuity values must be finite fractions in [0, 1]."
        }
    }
}

/**
 * Result of one automatic document detection run.
 *
 * [quad] is expressed in normalized coordinates of the **analysis image**, and
 * is `null` exactly when [confidence] is [DetectionConfidence.NOT_FOUND]. This
 * invariant is enforced by the constructor, so a caller can never receive a
 * fabricated fallback quad for a failed detection.
 *
 * [analysisWidth] / [analysisHeight] describe the downscaled image that was
 * actually inspected; [sourceWidth] / [sourceHeight] describe the full image the
 * caller passed in. Normalized coordinates apply to both.
 */
data class DocumentDetectionResult(
    val confidence: DetectionConfidence,
    val quad: ScanQuad?,
    val score: Float,
    val analysisWidth: Int,
    val analysisHeight: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val diagnostics: DetectionDiagnostics
) {
    init {
        require(analysisWidth > 0 && analysisHeight > 0) {
            "Analysis dimensions must be positive, were ${analysisWidth}x$analysisHeight."
        }
        require(sourceWidth > 0 && sourceHeight > 0) {
            "Source dimensions must be positive, were ${sourceWidth}x$sourceHeight."
        }
        require(score.isFinite() && score in 0f..1f) {
            "Detection score must be a finite fraction in [0, 1], was $score."
        }
        require(confidence == DetectionConfidence.NOT_FOUND || quad != null) {
            "A ${confidence.name} result must carry a quad."
        }
        require(confidence != DetectionConfidence.NOT_FOUND || quad == null) {
            "A NOT_FOUND result must not carry a quad."
        }
    }

    /** Quad corners in pixels of the full source image, or `null` when not found. */
    fun quadInSourcePixels(): List<ScanPoint>? = quad?.toPixelCorners(sourceWidth, sourceHeight)

    /** Quad corners in pixels of the downscaled analysis image. */
    fun quadInAnalysisPixels(): List<ScanPoint>? = quad?.toPixelCorners(analysisWidth, analysisHeight)

    val hasQuad: Boolean get() = quad != null
}
