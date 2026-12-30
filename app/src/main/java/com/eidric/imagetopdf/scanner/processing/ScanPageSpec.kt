package com.eidric.imagetopdf.scanner.processing

import android.net.Uri
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlin.math.abs

/**
 * Where the crop of a [ScanPageSpec] came from.
 *
 * The origin is deliberately separate from [DetectionConfidence]: the confidence
 * describes what the *detector* measured, while the origin describes what the
 * *user interface* currently shows. Mixing the two would make "no document was
 * found" indistinguishable from "the detector was never asked", which is exactly
 * the confusion this model is meant to prevent.
 */
enum class QuadOrigin {
    /** The quad was produced by [com.eidric.imagetopdf.scanner.detection.DocumentDetector]. */
    AUTO,

    /** The user moved the crop corners (or drew a crop by hand). */
    MANUAL,

    /**
     * The page is the complete image. The quad must be [ScanPageSpec.FULL_FRAME_QUAD];
     * this is the fallback used when detection found nothing and the user did not
     * crop by hand.
     */
    FULL_FRAME
}

/**
 * User facing confirmation state of a page, derived from
 * [ScanPageSpec.confidence] and [ScanPageSpec.reviewConfirmed].
 *
 * It is a *derived* value on purpose: [ScanPageSpec.reviewConfirmed] is the only
 * stored fact, so the state can never be internally inconsistent.
 */
enum class ReviewStatus {
    /** HIGH confidence, NOT_FOUND, or no detection at all: nobody has to confirm. */
    NOT_REQUIRED,

    /** MEDIUM confidence that the user has not confirmed yet. */
    PENDING,

    /** MEDIUM confidence that the user confirmed. */
    CONFIRMED
}

/**
 * The complete, immutable description of one scanned page.
 *
 * This is the single source of truth the scanner session works with:
 *
 * - the original image ([imageId], [uri]),
 * - the normalized crop ([quad]) and where it came from ([quadOrigin]),
 * - the detector result ([confidence]) and its confirmation state
 *   ([reviewConfirmed], [reviewStatus]),
 * - the enhancement settings ([enhancement]) and the automatic tone statistics
 *   measured once on the rectified page ([autoTone]),
 * - the clockwise rotation ([quarterTurns]).
 *
 * Rendering the same spec twice must produce the same pixels; that is why the
 * automatic tone statistics are *stored* instead of being recomputed whenever a
 * preview or a PDF page is rendered. The methods that change the spec only ever
 * return a new instance.
 *
 * ### Invariants
 *
 * The constructor rejects an inconsistent spec with [IllegalArgumentException]:
 *
 * 1. [QuadOrigin.AUTO] requires a [DetectionConfidence.HIGH] or
 *    [DetectionConfidence.MEDIUM] confidence.
 * 2. A `null` [confidence] is never combined with [QuadOrigin.AUTO].
 * 3. [QuadOrigin.FULL_FRAME] requires [ScanPageSpec.FULL_FRAME_QUAD] (within
 *    [ScanPageSpec.FULL_FRAME_TOLERANCE]).
 * 4. [DetectionConfidence.NOT_FOUND] does *not* force
 *    [QuadOrigin.FULL_FRAME]; a hand drawn crop keeps its real quad.
 * 5. [quarterTurns] is in `0..3`.
 * 6. All parameter groups of [ScanEnhancementSettings] have already passed the
 *    S2 range validation when the value was constructed.
 * 7. Every floating point value is finite ([ToneStatistics] is validated here,
 *    the enhancement settings are validated by S2).
 *
 * The legal detection scenarios are:
 *
 * | scenario                        | confidence | quadOrigin |
 * |---------------------------------|------------|------------|
 * | automatic detection succeeded   | HIGH       | AUTO       |
 * | automatic detection, unsure     | MEDIUM     | AUTO       |
 * | nothing found, whole image      | NOT_FOUND  | FULL_FRAME |
 * | nothing found, manual crop      | NOT_FOUND  | MANUAL     |
 * | detection failed, whole image   | null       | FULL_FRAME |
 * | detection failed, manual crop   | null       | MANUAL     |
 */
data class ScanPageSpec(
    /** Stable id of the picked image, assigned by the session. */
    val imageId: Long,

    /** URI of the original image; carries the read grant for re-decoding. */
    val uri: Uri,

    /** Crop in normalized coordinates of the EXIF-corrected original image. */
    val quad: ScanQuad,

    /** Origin of [quad]. */
    val quadOrigin: QuadOrigin,

    /** Detector verdict, or `null` when detection was never run / failed. */
    val confidence: DetectionConfidence?,

    /** The only stored confirmation fact; interpreted by [reviewStatus]. */
    val reviewConfirmed: Boolean,

    /** Enhancement parameters, validated by S2. */
    val enhancement: ScanEnhancementSettings,

    /** Clockwise quarter turns applied after enhancement, in `0..3`. */
    val quarterTurns: Int,

    /**
     * Automatic tone statistics measured once on the rectified, unenhanced page.
     *
     * Preview and export both use exactly these statistics, so the tone mapping
     * cannot drift with the rendering resolution.
     */
    val autoTone: ToneStatistics
) {

    init {
        ScanPageSpecRules.validate(
            quad = quad,
            quadOrigin = quadOrigin,
            confidence = confidence,
            quarterTurns = quarterTurns,
            enhancement = enhancement,
            autoTone = autoTone
        )
    }

    /** Derived confirmation state; see [ReviewStatus]. */
    val reviewStatus: ReviewStatus
        get() = ScanPageSpecRules.reviewStatus(confidence, reviewConfirmed)

    /** True when the user still has to confirm the automatic crop. */
    val needsReview: Boolean
        get() = reviewStatus == ReviewStatus.PENDING

    /** True when the page is rendered from the complete original image. */
    val isFullFrame: Boolean
        get() = quadOrigin == QuadOrigin.FULL_FRAME

    /** Same rotation as this spec, turned clockwise [turns] times (0..3). */
    fun withQuarterTurns(turns: Int): ScanPageSpec = copy(quarterTurns = turns)

    /** Same page with a new confirmation flag; never touches any other field. */
    fun withReviewConfirmed(confirmed: Boolean): ScanPageSpec =
        copy(reviewConfirmed = confirmed)

    /**
     * Structural equality.
     *
     * [ScanQuad] does not implement `equals` (it is a regular class in the read
     * only model package), so the corners are compared by value here. Without
     * this, two specs decoded from the same record would never be equal.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScanPageSpec) return false
        return imageId == other.imageId &&
            uri == other.uri &&
            quad.corners == other.quad.corners &&
            quadOrigin == other.quadOrigin &&
            confidence == other.confidence &&
            reviewConfirmed == other.reviewConfirmed &&
            enhancement == other.enhancement &&
            quarterTurns == other.quarterTurns &&
            autoTone == other.autoTone
    }

    override fun hashCode(): Int {
        var result = imageId.hashCode()
        result = 31 * result + uri.hashCode()
        result = 31 * result + quad.corners.hashCode()
        result = 31 * result + quadOrigin.hashCode()
        result = 31 * result + (confidence?.hashCode() ?: 0)
        result = 31 * result + reviewConfirmed.hashCode()
        result = 31 * result + enhancement.hashCode()
        result = 31 * result + quarterTurns
        result = 31 * result + autoTone.hashCode()
        return result
    }

    companion object {

        /** The complete image as a normalized quad, in canonical corner order. */
        val FULL_FRAME_QUAD: ScanQuad = ScanQuad.of(
            ScanPoint(0f, 0f),
            ScanPoint(1f, 0f),
            ScanPoint(1f, 1f),
            ScanPoint(0f, 1f)
        )

        /**
         * Tolerance of the full frame comparison.
         *
         * One micro unit: the codec stores corners in 1/1_000_000 units, so a
         * full frame quad survives a persist/restore round trip exactly, while a
         * real (detected or hand drawn) crop cannot sneak into [QuadOrigin.FULL_FRAME].
         */
        const val FULL_FRAME_TOLERANCE: Float = 1e-6f

        /** True when [quad] covers the complete image. */
        fun isFullFrame(quad: ScanQuad): Boolean {
            val expected = FULL_FRAME_QUAD.corners
            val actual = quad.corners
            for (index in expected.indices) {
                if (abs(expected[index].x - actual[index].x) > FULL_FRAME_TOLERANCE) return false
                if (abs(expected[index].y - actual[index].y) > FULL_FRAME_TOLERANCE) return false
            }
            return true
        }
    }
}

/**
 * Pure validation and derivation rules of [ScanPageSpec].
 *
 * Kept as a separate object (instead of putting the logic straight into the data
 * class) so the complete rule table can be exercised by host JVM tests without
 * constructing an Android [Uri].
 */
internal object ScanPageSpecRules {

    /** Highest luminance level a statistics value may use. */
    private const val MAX_LEVEL = 255f

    /** Smallest / largest legal clockwise quarter turn count. */
    const val MIN_QUARTER_TURNS: Int = 0
    const val MAX_QUARTER_TURNS: Int = 3

    /**
     * Enforces every invariant of [ScanPageSpec].
     *
     * @throws IllegalArgumentException when the combination is not consistent.
     */
    @Suppress("UNUSED_PARAMETER")
    fun validate(
        quad: ScanQuad,
        quadOrigin: QuadOrigin,
        confidence: DetectionConfidence?,
        quarterTurns: Int,
        enhancement: ScanEnhancementSettings,
        autoTone: ToneStatistics
    ) {
        if (quadOrigin == QuadOrigin.AUTO) {
            require(
                confidence == DetectionConfidence.HIGH ||
                    confidence == DetectionConfidence.MEDIUM
            ) {
                "An AUTO quad requires HIGH or MEDIUM detection confidence, was $confidence."
            }
        }
        if (confidence == null) {
            require(quadOrigin != QuadOrigin.AUTO) {
                "A missing detection confidence cannot be combined with an AUTO quad."
            }
        }
        if (quadOrigin == QuadOrigin.FULL_FRAME) {
            require(ScanPageSpec.isFullFrame(quad)) {
                "A FULL_FRAME page requires the complete image quad, was $quad."
            }
        }
        require(quarterTurns in MIN_QUARTER_TURNS..MAX_QUARTER_TURNS) {
            "Quarter turns must be in $MIN_QUARTER_TURNS..$MAX_QUARTER_TURNS, were $quarterTurns."
        }
        // [enhancement] was validated by ScanEnhancementSettings and its nested
        // parameter types on construction (every range check also rejects NaN,
        // because `NaN in a..b` is false), so the value itself is the proof. The
        // parameter stays in the signature as part of the documented contract and
        // as the place a future cross-field rule would live.
        validateStatistics(autoTone)
    }

    /**
     * Derives the confirmation state.
     *
     * HIGH, NOT_FOUND and "never detected" never require a confirmation;
     * only a MEDIUM detection does, until [reviewConfirmed] becomes true.
     */
    fun reviewStatus(
        confidence: DetectionConfidence?,
        reviewConfirmed: Boolean
    ): ReviewStatus = when (confidence) {
        DetectionConfidence.MEDIUM ->
            if (reviewConfirmed) ReviewStatus.CONFIRMED else ReviewStatus.PENDING
        DetectionConfidence.HIGH,
        DetectionConfidence.NOT_FOUND,
        null -> ReviewStatus.NOT_REQUIRED
    }

    /** Validates the stored automatic tone statistics. */
    private fun validateStatistics(autoTone: ToneStatistics) {
        require(autoTone.pixelCount > 0) {
            "Tone statistics need at least one pixel, had ${autoTone.pixelCount}."
        }
        require(autoTone.meanLuma.isFinite() && autoTone.meanLuma in 0f..MAX_LEVEL) {
            "Mean luminance must be finite and in 0..$MAX_LEVEL, was ${autoTone.meanLuma}."
        }
        require(autoTone.stdDevLuma.isFinite() && autoTone.stdDevLuma in 0f..MAX_LEVEL) {
            "Luminance deviation must be finite and in 0..$MAX_LEVEL, was ${autoTone.stdDevLuma}."
        }
        require(autoTone.paperLevel in 0..255 && autoTone.inkLevel in 0..255) {
            "Tone reference levels must be in 0..255, were ink=${autoTone.inkLevel} " +
                "and paper=${autoTone.paperLevel}."
        }
        require(autoTone.inkLevel <= autoTone.paperLevel) {
            "The ink level (${autoTone.inkLevel}) must not exceed the paper level " +
                "(${autoTone.paperLevel})."
        }
    }
}
