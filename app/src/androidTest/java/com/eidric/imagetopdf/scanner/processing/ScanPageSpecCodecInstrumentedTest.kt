package com.eidric.imagetopdf.scanner.processing

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.scanner.enhancement.AutoToneParams
import com.eidric.imagetopdf.scanner.enhancement.BinarizationParams
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.SharpenParams
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests for the Android facing part of the page specification codec.
 *
 * The pure wire format is covered exhaustively by the host test
 * `ScanPageSpecCodecTest`; this test only proves the thin [Uri] adapter and that
 * real [ScanPageSpec] instances enforce the same invariants the host test
 * checks on [ScanPageSpecRules].
 */
@RunWith(AndroidJUnit4::class)
class ScanPageSpecCodecInstrumentedTest {

    private val trickyUri: Uri = Uri.parse(
        "content://com.eidric.imagetopdf.test/中文 文件名 (1).jpg?x=1&y=2;a=b#frag%20ment"
    )

    private fun statistics(
        pixelCount: Int = 4_915_200,
        meanLuma: Float = 216.875f,
        stdDevLuma: Float = 63.25f,
        paperLevel: Int = 251,
        inkLevel: Int = 3
    ) = ToneStatistics(pixelCount, meanLuma, stdDevLuma, paperLevel, inkLevel)

    private fun spec(
        imageId: Long = 7L,
        uri: Uri = trickyUri,
        confidence: DetectionConfidence? = DetectionConfidence.HIGH,
        quadOrigin: QuadOrigin = QuadOrigin.AUTO,
        reviewConfirmed: Boolean = false,
        quarterTurns: Int = 2,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings(
            mode = EnhancementMode.BLACK_AND_WHITE,
            autoTone = AutoToneParams(strength = 0.8f),
            sharpen = SharpenParams(amount = 0.3f),
            binarization = BinarizationParams(k = 0.25f)
        ),
        autoTone: ToneStatistics = statistics()
    ): ScanPageSpec = ScanPageSpec(
        imageId = imageId,
        uri = uri,
        quad = if (quadOrigin == QuadOrigin.FULL_FRAME) {
            ScanPageSpec.FULL_FRAME_QUAD
        } else {
            ScanQuad.of(
                ScanPoint(0.12f, 0.09f),
                ScanPoint(0.88f, 0.11f),
                ScanPoint(0.91f, 0.93f),
                ScanPoint(0.09f, 0.9f)
            )
        },
        quadOrigin = quadOrigin,
        confidence = confidence,
        reviewConfirmed = reviewConfirmed,
        enhancement = enhancement,
        quarterTurns = quarterTurns,
        autoTone = autoTone
    )

    @Test
    fun aRealSpecWithATrickyUriRoundTrips() {
        val original = spec()
        val decoded = ScanPageSpecCodec.decode(ScanPageSpecCodec.encode(original))

        assertNotNull("The encoded spec must decode", decoded)
        val restored = requireNotNull(decoded)
        assertEquals("Uri equality must survive escaping", original.uri, restored.uri)
        assertEquals(original, restored)
        assertEquals(ScanPageSpecCodec.encode(original), ScanPageSpecCodec.encode(restored))
    }

    @Test
    fun everyLegalConfidenceAndOriginCombinationBuildsARealSpec() {
        val autoHigh = spec(confidence = DetectionConfidence.HIGH, quadOrigin = QuadOrigin.AUTO)
        val autoMedium = spec(
            confidence = DetectionConfidence.MEDIUM,
            quadOrigin = QuadOrigin.AUTO,
            reviewConfirmed = true
        )
        val notFound = spec(
            confidence = DetectionConfidence.NOT_FOUND,
            quadOrigin = QuadOrigin.FULL_FRAME
        )
        val failed = spec(confidence = null, quadOrigin = QuadOrigin.FULL_FRAME)

        for (candidate in listOf(autoHigh, autoMedium, notFound, failed)) {
            val restored = ScanPageSpecCodec.decode(ScanPageSpecCodec.encode(candidate))
            assertEquals(candidate, restored)
        }
    }

    @Test
    fun aRealSpecEnforcesTheModelInvariants() {
        // AUTO with NOT_FOUND is rejected by the data class itself.
        assertThrows(IllegalArgumentException::class.java) {
            spec(confidence = DetectionConfidence.NOT_FOUND, quadOrigin = QuadOrigin.AUTO)
        }
        // FULL_FRAME with a cropped quad is rejected.
        assertThrows(IllegalArgumentException::class.java) {
            ScanPageSpec(
                imageId = 1L,
                uri = trickyUri,
                quad = ScannerTestImages.crop(0.1f, 0.1f, 0.9f, 0.9f),
                quadOrigin = QuadOrigin.FULL_FRAME,
                confidence = DetectionConfidence.NOT_FOUND,
                reviewConfirmed = false,
                enhancement = ScanEnhancementSettings.DEFAULT,
                quarterTurns = 0,
                autoTone = statistics()
            )
        }
        // Quarter turns outside 0..3 are rejected.
        assertThrows(IllegalArgumentException::class.java) { spec(quarterTurns = 4) }
    }

    @Test
    fun theReviewStatusIsDerivedOnARealSpec() {
        assertEquals(
            ReviewStatus.NOT_REQUIRED,
            spec(confidence = DetectionConfidence.HIGH).reviewStatus
        )
        val pending = spec(confidence = DetectionConfidence.MEDIUM, reviewConfirmed = false)
        assertEquals(ReviewStatus.PENDING, pending.reviewStatus)
        assertTrue(pending.needsReview)
        assertEquals(
            ReviewStatus.CONFIRMED,
            pending.withReviewConfirmed(true).reviewStatus
        )
        assertEquals(
            ReviewStatus.NOT_REQUIRED,
            spec(confidence = DetectionConfidence.NOT_FOUND, quadOrigin = QuadOrigin.FULL_FRAME)
                .reviewStatus
        )
        assertEquals(
            ReviewStatus.NOT_REQUIRED,
            spec(confidence = null, quadOrigin = QuadOrigin.FULL_FRAME).reviewStatus
        )
    }

    @Test
    fun withQuarterTurnsKeepsEveryOtherField() {
        val original = spec(quarterTurns = 0)
        val rotated = original.withQuarterTurns(3)

        assertEquals(3, rotated.quarterTurns)
        assertEquals(original.uri, rotated.uri)
        assertEquals(original.quad.corners, rotated.quad.corners)
        assertEquals(original.autoTone, rotated.autoTone)
        assertEquals(0, original.quarterTurns)
    }

    @Test
    fun aTwoPageSessionRoundTrips() {
        val first = spec(imageId = 11L)
        val second = spec(
            imageId = 12L,
            confidence = null,
            quadOrigin = QuadOrigin.FULL_FRAME,
            reviewConfirmed = false
        )

        val text = ScanPageSpecCodec.encodePages(listOf(first, second))
        val decoded = ScanPageSpecCodec.decodePages(text)

        assertEquals(2, decoded.size)
        assertEquals(first, decoded[0])
        assertEquals(second, decoded[1])
        assertEquals(first.uri, decoded[0].uri)
    }

    @Test
    fun invalidAndUnknownRecordsDecodeToNullWithoutThrowing() {
        assertNull(ScanPageSpecCodec.decode(""))
        assertNull(ScanPageSpecCodec.decode("v31;id=1"))
        assertNull(ScanPageSpecCodec.decode("v32;id=not-a-number"))

        val valid = ScanPageSpecCodec.encode(spec())
        assertNull(ScanPageSpecCodec.decode(valid.replace(";id=7", ";id=seven")))
        assertTrue(ScanPageSpecCodec.decodePages("v31;garbage").isEmpty())
    }

    @Test
    fun theEnhancementSettingsSurviveInsideTheSpec() {
        val enhancement = ScanEnhancementSettings(
            mode = EnhancementMode.BLACK_AND_WHITE,
            brightness = 0.4f,
            contrast = -0.25f,
            autoTone = AutoToneParams(
                strength = 0.65f,
                inkPercentile = 0.0025f,
                paperPercentile = 0.93f,
                targetPaperLevel = 250,
                maxGain = 2.25f
            ),
            sharpen = SharpenParams(amount = 0.85f),
            binarization = BinarizationParams(windowRadiusPx = 17, k = 0.27f)
        )
        val restored = requireNotNull(
            ScanPageSpecCodec.decode(ScanPageSpecCodec.encode(spec(enhancement = enhancement)))
        )

        assertEquals(EnhancementMode.BLACK_AND_WHITE, restored.enhancement.mode)
        assertEquals(0.4f, restored.enhancement.brightness, 0.001f)
        assertEquals(-0.25f, restored.enhancement.contrast, 0.001f)
        assertEquals(0.65f, restored.enhancement.autoTone.strength, 0.001f)
        assertEquals(0.0025f, restored.enhancement.autoTone.inkPercentile, 0.001f)
        assertEquals(250, restored.enhancement.autoTone.targetPaperLevel)
        assertEquals(17, restored.enhancement.binarization.windowRadiusPx)
        assertEquals(0.27f, restored.enhancement.binarization.k, 0.001f)
        assertEquals(0.85f, restored.enhancement.sharpen.amount, 0.001f)
    }
}
