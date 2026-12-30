package com.eidric.imagetopdf.scanner.processing

import com.eidric.imagetopdf.scanner.enhancement.AutoToneParams
import com.eidric.imagetopdf.scanner.enhancement.BinarizationGuards
import com.eidric.imagetopdf.scanner.enhancement.BinarizationParams
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.SharpenParams
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the page specification invariants and the derived confirmation
 * state.
 *
 * The model stores an Android `Uri`, which cannot be instantiated in a plain JVM
 * test (the mockable `android.jar` stubs throw). Every rule therefore lives in
 * [ScanPageSpecRules], which is pure Kotlin and is exercised here exhaustively;
 * the instrumented tests construct real [ScanPageSpec] instances to prove that
 * the data class wires the same rules in.
 */
class ScanPageSpecTest {

    private val croppedQuad = ScanQuad.of(
        ScanPoint(0.1f, 0.1f),
        ScanPoint(0.9f, 0.1f),
        ScanPoint(0.9f, 0.9f),
        ScanPoint(0.1f, 0.9f)
    )

    private fun statistics(
        pixelCount: Int = 1_000,
        meanLuma: Float = 180f,
        stdDevLuma: Float = 40f,
        paperLevel: Int = 246,
        inkLevel: Int = 12
    ) = ToneStatistics(pixelCount, meanLuma, stdDevLuma, paperLevel, inkLevel)

    private fun validate(
        quad: ScanQuad = croppedQuad,
        origin: QuadOrigin = QuadOrigin.MANUAL,
        confidence: DetectionConfidence? = null,
        quarterTurns: Int = 0,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT,
        autoTone: ToneStatistics = statistics()
    ) = ScanPageSpecRules.validate(quad, origin, confidence, quarterTurns, enhancement, autoTone)

    // ------------------------------------------------------------------
    // The full frame quad
    // ------------------------------------------------------------------

    @Test
    fun fullFrameQuadIsTheCompleteImage() {
        val corners = ScanPageSpec.FULL_FRAME_QUAD.corners

        assertEquals(0f, corners[0].x, 0f)
        assertEquals(0f, corners[0].y, 0f)
        assertEquals(1f, corners[1].x, 0f)
        assertEquals(0f, corners[1].y, 0f)
        assertEquals(1f, corners[2].x, 0f)
        assertEquals(1f, corners[2].y, 0f)
        assertEquals(0f, corners[3].x, 0f)
        assertEquals(1f, corners[3].y, 0f)
        assertEquals(1f, ScanPageSpec.FULL_FRAME_QUAD.areaNormalized, 1e-6f)
        assertTrue(ScanPageSpec.isFullFrame(ScanPageSpec.FULL_FRAME_QUAD))
        assertFalse(ScanPageSpec.isFullFrame(croppedQuad))
    }

    @Test
    fun fullFrameDetectionToleratesMicroUnitsButNotRealCrops() {
        val microRounded = ScanQuad.of(
            ScanPoint(0f, 0f),
            ScanPoint(1f, 0f),
            ScanPoint(1f, 1f),
            ScanPoint(0f, 1f)
        )
        assertTrue(ScanPageSpec.isFullFrame(microRounded))

        val almostFullFrame = ScanQuad.of(
            ScanPoint(0f, 0f),
            ScanPoint(1f, 0f),
            ScanPoint(1f, 1f),
            ScanPoint(0f, 0.999f)
        )
        assertFalse(
            "A quad that does not cover the complete image must not be FULL_FRAME",
            ScanPageSpec.isFullFrame(almostFullFrame)
        )
    }

    // ------------------------------------------------------------------
    // Invariants
    // ------------------------------------------------------------------

    @Test
    fun autoOriginRequiresHighOrMediumConfidence() {
        validate(origin = QuadOrigin.AUTO, confidence = DetectionConfidence.HIGH)
        validate(origin = QuadOrigin.AUTO, confidence = DetectionConfidence.MEDIUM)

        assertThrows(IllegalArgumentException::class.java) {
            validate(origin = QuadOrigin.AUTO, confidence = DetectionConfidence.NOT_FOUND)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(origin = QuadOrigin.AUTO, confidence = null)
        }
    }

    @Test
    fun missingConfidenceRequiresManualOrFullFrame() {
        validate(origin = QuadOrigin.MANUAL, confidence = null)
        validate(
            quad = ScanPageSpec.FULL_FRAME_QUAD,
            origin = QuadOrigin.FULL_FRAME,
            confidence = null
        )

        assertThrows(IllegalArgumentException::class.java) {
            validate(origin = QuadOrigin.AUTO, confidence = null)
        }
    }

    @Test
    fun fullFrameOriginRequiresTheCompleteQuad() {
        validate(
            quad = ScanPageSpec.FULL_FRAME_QUAD,
            origin = QuadOrigin.FULL_FRAME,
            confidence = DetectionConfidence.NOT_FOUND
        )

        assertThrows(IllegalArgumentException::class.java) {
            validate(
                quad = croppedQuad,
                origin = QuadOrigin.FULL_FRAME,
                confidence = DetectionConfidence.NOT_FOUND
            )
        }
    }

    @Test
    fun notFoundDetectionIsNotADetectionFailure() {
        // "Nothing found, whole image" and "nothing found, manual crop" are both
        // legal and keep the detector verdict.
        validate(
            quad = ScanPageSpec.FULL_FRAME_QUAD,
            origin = QuadOrigin.FULL_FRAME,
            confidence = DetectionConfidence.NOT_FOUND
        )
        validate(
            quad = croppedQuad,
            origin = QuadOrigin.MANUAL,
            confidence = DetectionConfidence.NOT_FOUND
        )
        // A failed detection is a *different* legal state: no verdict at all.
        validate(
            quad = ScanPageSpec.FULL_FRAME_QUAD,
            origin = QuadOrigin.FULL_FRAME,
            confidence = null
        )
        validate(quad = croppedQuad, origin = QuadOrigin.MANUAL, confidence = null)
        // ... but neither of them can masquerade as an automatic detection.
        assertThrows(IllegalArgumentException::class.java) {
            validate(origin = QuadOrigin.AUTO, confidence = DetectionConfidence.NOT_FOUND)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(origin = QuadOrigin.AUTO, confidence = null)
        }
    }

    @Test
    fun quarterTurnsAreLimitedToThreeClockwiseTurns() {
        for (turns in 0..3) {
            validate(quarterTurns = turns)
        }
        assertThrows(IllegalArgumentException::class.java) { validate(quarterTurns = -1) }
        assertThrows(IllegalArgumentException::class.java) { validate(quarterTurns = 4) }
        assertThrows(IllegalArgumentException::class.java) {
            validate(quarterTurns = Int.MAX_VALUE)
        }
    }

    @Test
    fun toneStatisticsMustBeFiniteAndOrdered() {
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(pixelCount = 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(meanLuma = Float.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(meanLuma = Float.POSITIVE_INFINITY))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(stdDevLuma = Float.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(meanLuma = -1f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(meanLuma = 256f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(paperLevel = 246, inkLevel = 247))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validate(autoTone = statistics(paperLevel = 300))
        }

        // Boundaries are legal.
        validate(autoTone = statistics(meanLuma = 0f, stdDevLuma = 0f, inkLevel = 0, paperLevel = 0))
        validate(
            autoTone = statistics(meanLuma = 255f, stdDevLuma = 255f, inkLevel = 255, paperLevel = 255)
        )
    }

    @Test
    fun enhancementParametersAreValidatedByTheS2Types() {
        // Invariant 6: a spec can only be built from an already valid settings
        // object, and S2 rejects NaN / out of range values on construction.
        assertThrows(IllegalArgumentException::class.java) { AutoToneParams(strength = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) {
            AutoToneParams(maxGain = Float.POSITIVE_INFINITY)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SharpenParams(amount = Float.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) { BinarizationParams(k = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) {
            BinarizationGuards(maxPaperChroma = Float.NaN)
        }

        // Every legal mode and every parameter group is accepted.
        for (mode in EnhancementMode.entries) {
            validate(
                enhancement = ScanEnhancementSettings(
                    mode = mode,
                    autoTone = AutoToneParams(targetPaperLevel = 250),
                    sharpen = SharpenParams(amount = 0.5f),
                    binarization = BinarizationParams(k = 0.3f),
                    binarizationGuards = BinarizationGuards(minPaperLevel = 120)
                )
            )
        }
    }

    // ------------------------------------------------------------------
    // Review status
    // ------------------------------------------------------------------

    @Test
    fun reviewStatusHasExactlyOneStoredFact() {
        val rules = ScanPageSpecRules
        assertEquals(
            ReviewStatus.NOT_REQUIRED,
            rules.reviewStatus(DetectionConfidence.HIGH, false)
        )
        assertEquals(
            "HIGH confidence never requires a confirmation",
            ReviewStatus.NOT_REQUIRED,
            rules.reviewStatus(DetectionConfidence.HIGH, true)
        )
        assertEquals(ReviewStatus.PENDING, rules.reviewStatus(DetectionConfidence.MEDIUM, false))
        assertEquals(ReviewStatus.CONFIRMED, rules.reviewStatus(DetectionConfidence.MEDIUM, true))
        assertEquals(
            "NOT_FOUND never requires a confirmation",
            ReviewStatus.NOT_REQUIRED,
            rules.reviewStatus(DetectionConfidence.NOT_FOUND, false)
        )
        assertEquals(
            ReviewStatus.NOT_REQUIRED,
            rules.reviewStatus(DetectionConfidence.NOT_FOUND, true)
        )
        assertEquals(
            "A failed detection never requires a confirmation",
            ReviewStatus.NOT_REQUIRED,
            rules.reviewStatus(null, false)
        )
        assertEquals(ReviewStatus.NOT_REQUIRED, rules.reviewStatus(null, true))
    }

    @Test
    fun everyScenarioFromTheSpecificationIsLegal() {
        data class Scenario(
            val quad: ScanQuad,
            val origin: QuadOrigin,
            val confidence: DetectionConfidence?,
            val reviewConfirmed: Boolean,
            val expectedStatus: ReviewStatus
        )

        val scenarios = listOf(
            Scenario(
                croppedQuad,
                QuadOrigin.AUTO,
                DetectionConfidence.HIGH,
                false,
                ReviewStatus.NOT_REQUIRED
            ),
            Scenario(
                croppedQuad,
                QuadOrigin.AUTO,
                DetectionConfidence.MEDIUM,
                false,
                ReviewStatus.PENDING
            ),
            Scenario(
                croppedQuad,
                QuadOrigin.AUTO,
                DetectionConfidence.MEDIUM,
                true,
                ReviewStatus.CONFIRMED
            ),
            Scenario(
                ScanPageSpec.FULL_FRAME_QUAD,
                QuadOrigin.FULL_FRAME,
                DetectionConfidence.NOT_FOUND,
                false,
                ReviewStatus.NOT_REQUIRED
            ),
            Scenario(
                croppedQuad,
                QuadOrigin.MANUAL,
                DetectionConfidence.NOT_FOUND,
                false,
                ReviewStatus.NOT_REQUIRED
            ),
            Scenario(
                ScanPageSpec.FULL_FRAME_QUAD,
                QuadOrigin.FULL_FRAME,
                null,
                false,
                ReviewStatus.NOT_REQUIRED
            ),
            Scenario(
                croppedQuad,
                QuadOrigin.MANUAL,
                null,
                false,
                ReviewStatus.NOT_REQUIRED
            )
        )

        for (scenario in scenarios) {
            ScanPageSpecRules.validate(
                quad = scenario.quad,
                quadOrigin = scenario.origin,
                confidence = scenario.confidence,
                quarterTurns = 0,
                enhancement = ScanEnhancementSettings.DEFAULT,
                autoTone = statistics()
            )
            assertEquals(
                "Wrong status for ${scenario.origin}/${scenario.confidence}/" +
                    "${scenario.reviewConfirmed}",
                scenario.expectedStatus,
                ScanPageSpecRules.reviewStatus(scenario.confidence, scenario.reviewConfirmed)
            )
        }
    }
}
