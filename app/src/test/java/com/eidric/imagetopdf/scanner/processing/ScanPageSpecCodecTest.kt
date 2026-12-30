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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the v33 page specification codec.
 *
 * These exercise the complete wire format: escaping, numeric scaling, clamping,
 * rejection rules, container limits and determinism, plus the v32 read branch
 * that defaults the user tone fields to neutral. They deliberately use
 * [ScanPageRecord] (URI as a String) instead of [ScanPageSpec] because Android
 * `Uri` cannot be instantiated in a JVM test; the instrumented
 * `ScanPageSpecCodecInstrumentedTest` covers the thin `Uri` adapter.
 */
class ScanPageSpecCodecTest {

    private val croppedCorners = listOf(
        ScanPoint(0.1f, 0.1f),
        ScanPoint(0.9f, 0.1f),
        ScanPoint(0.9f, 0.9f),
        ScanPoint(0.1f, 0.9f)
    )

    private fun statistics(
        pixelCount: Int = 1_000,
        meanLuma: Float = 180.123f,
        stdDevLuma: Float = 41.5f,
        paperLevel: Int = 246,
        inkLevel: Int = 12
    ) = ToneStatistics(pixelCount, meanLuma, stdDevLuma, paperLevel, inkLevel)

    private fun record(
        imageId: Long = 42L,
        uri: String = "content://media/external/images/media/42",
        corners: List<ScanPoint> = croppedCorners,
        quadOrigin: QuadOrigin = QuadOrigin.AUTO,
        confidence: DetectionConfidence? = DetectionConfidence.HIGH,
        reviewConfirmed: Boolean = false,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT,
        quarterTurns: Int = 0,
        autoTone: ToneStatistics = statistics()
    ) = ScanPageRecord(
        imageId = imageId,
        uri = uri,
        corners = corners,
        quadOrigin = quadOrigin,
        confidence = confidence,
        reviewConfirmed = reviewConfirmed,
        enhancement = enhancement,
        quarterTurns = quarterTurns,
        autoTone = autoTone
    )

    private fun encode(record: ScanPageRecord): String = ScanPageSpecCodec.encodeRecord(record)

    private fun decode(encoded: String): ScanPageRecord? = ScanPageSpecCodec.decodeRecord(encoded)

    /**
     * Rewrites a current record as a v32 record: no version token bump fields and
     * no user tone fields, exactly what a build before v33 wrote.
     */
    private fun legacyV32Text(record: ScanPageRecord): String {
        val body = encode(record)
            .substringAfter(';')
            .split(';')
            .filterNot { it.startsWith("ub=") || it.startsWith("uc=") }
            .joinToString(";")
        return "v32;$body"
    }

    private fun requireRoundTrip(record: ScanPageRecord): ScanPageRecord {
        val encoded = encode(record)
        val decoded = decode(encoded)
        assertNotNull("The record must decode: $encoded", decoded)
        return requireNotNull(decoded)
    }

    // ------------------------------------------------------------------
    // Round trips
    // ------------------------------------------------------------------

    @Test
    fun aCompleteRecordRoundTrips() {
        val original = record(
            imageId = 7_654_321L,
            uri = "content://com.example.scanner/document/abc?page=3",
            quadOrigin = QuadOrigin.MANUAL,
            confidence = DetectionConfidence.MEDIUM,
            reviewConfirmed = true,
            quarterTurns = 3,
            autoTone = statistics(pixelCount = 1_234_567)
        )
        val decoded = requireRoundTrip(original)

        assertRecordsEqual(original, decoded)
        assertEquals(encode(original), encode(decoded))
        assertEquals(
            ReviewStatus.CONFIRMED,
            ScanPageSpecRules.reviewStatus(decoded.confidence, decoded.reviewConfirmed)
        )
    }

    @Test
    fun encodingIsDeterministic() {
        val original = record()
        assertEquals(encode(original), encode(original))
    }

    @Test
    fun quadCoordinatesSurviveWithMicroUnitPrecision() {
        val corners = listOf(
            ScanPoint(0.123456f, 0.234567f),
            ScanPoint(0.876543f, 0.111111f),
            ScanPoint(0.987654f, 0.876543f),
            ScanPoint(0.234567f, 0.987654f)
        )
        val original = record(corners = corners)
        val decoded = requireRoundTrip(original)

        for (index in corners.indices) {
            assertEquals("corner $index x", corners[index].x, decoded.corners[index].x, 1e-6f)
            assertEquals("corner $index y", corners[index].y, decoded.corners[index].y, 1e-6f)
        }
        assertEquals(encode(original), encode(decoded))
    }

    @Test
    fun everyLegalOriginAndConfidenceCombinationRoundTrips() {
        val combinations = listOf(
            Triple(croppedCorners, QuadOrigin.AUTO, DetectionConfidence.HIGH),
            Triple(croppedCorners, QuadOrigin.AUTO, DetectionConfidence.MEDIUM),
            Triple(
                ScanPageSpec.FULL_FRAME_QUAD.corners,
                QuadOrigin.FULL_FRAME,
                DetectionConfidence.NOT_FOUND
            ),
            Triple(croppedCorners, QuadOrigin.MANUAL, DetectionConfidence.NOT_FOUND),
            Triple(
                ScanPageSpec.FULL_FRAME_QUAD.corners,
                QuadOrigin.FULL_FRAME,
                null
            ),
            Triple(croppedCorners, QuadOrigin.MANUAL, null)
        )

        for ((corners, origin, confidence) in combinations) {
            val original = record(
                corners = corners,
                quadOrigin = origin,
                confidence = confidence
            )
            val decoded = requireRoundTrip(original)
            assertEquals(origin, decoded.quadOrigin)
            assertEquals(confidence, decoded.confidence)
            assertEquals(encode(original), encode(decoded))
        }
    }

    @Test
    fun nullConfidenceUsesAnExplicitMarker() {
        val encoded = encode(record(confidence = null, quadOrigin = QuadOrigin.MANUAL))

        assertTrue("Expected an explicit null marker in $encoded", encoded.contains("conf=NULL"))
        assertNull(requireRoundTrip(record(confidence = null, quadOrigin = QuadOrigin.MANUAL)).confidence)
    }

    @Test
    fun theMediumConfirmationFlagRoundTrips() {
        for (confirmed in listOf(false, true)) {
            val decoded = requireRoundTrip(
                record(
                    confidence = DetectionConfidence.MEDIUM,
                    reviewConfirmed = confirmed
                )
            )
            assertEquals(confirmed, decoded.reviewConfirmed)
            assertEquals(DetectionConfidence.MEDIUM, decoded.confidence)
            assertEquals(
                if (confirmed) ReviewStatus.CONFIRMED else ReviewStatus.PENDING,
                ScanPageSpecRules.reviewStatus(decoded.confidence, decoded.reviewConfirmed)
            )
        }
    }

    @Test
    fun everyEnhancementModeRoundTrips() {
        for (mode in EnhancementMode.entries) {
            val original = record(enhancement = ScanEnhancementSettings(mode = mode))
            val decoded = requireRoundTrip(original)
            assertEquals(mode, decoded.enhancement.mode)
            assertEquals(encode(original), encode(decoded))
        }
    }

    @Test
    fun everyEnhancementParameterGroupRoundTrips() {
        val settings = ScanEnhancementSettings(
            mode = EnhancementMode.BLACK_AND_WHITE,
            brightness = 0.375f,
            contrast = -0.625f,
            autoTone = AutoToneParams(
                strength = 0.65f,
                inkPercentile = 0.0025f,
                paperPercentile = 0.93f,
                targetPaperLevel = 250,
                maxGain = 2.25f
            ),
            sharpen = SharpenParams(amount = 0.85f),
            binarization = BinarizationParams(
                windowRadiusPx = 17,
                windowRadiusFraction = 0.0125f,
                k = 0.27f,
                dynamicRange = 96f,
                noiseMarginBasePx = 12,
                noiseMarginSigmaScale = 3.25f,
                noiseMarginCapPx = 70,
                maxThresholdOffsetPx = 22,
                deepInkRatio = 0.42f,
                deepInkMinimumLevel = 64,
                despeckle = false,
                despeckleMinNoiseSigma = 2.75f
            ),
            binarizationGuards = BinarizationGuards(
                minPaperLevel = 140,
                minContrast = 30,
                contrastSafetyPx = 20,
                maxPaperChroma = 55.5f,
                minInkEvidence = 0.0125f,
                maxInkFraction = 0.65f,
                blankNoiseSigma = 3.25f
            )
        )
        val original = record(enhancement = settings)
        val decoded = requireRoundTrip(original)

        assertSettingsEqual(settings, decoded.enhancement)
        assertEquals(encode(original), encode(decoded))
    }

    @Test
    fun everyToneStatisticRoundTrips() {
        val original = record(
            autoTone = statistics(
                pixelCount = 4_915_200,
                meanLuma = 216.875f,
                stdDevLuma = 63.25f,
                paperLevel = 251,
                inkLevel = 3
            )
        )
        val decoded = requireRoundTrip(original)

        assertEquals(original.autoTone.pixelCount, decoded.autoTone.pixelCount)
        assertEquals(original.autoTone.meanLuma, decoded.autoTone.meanLuma, FLOAT_DELTA)
        assertEquals(original.autoTone.stdDevLuma, decoded.autoTone.stdDevLuma, FLOAT_DELTA)
        assertEquals(original.autoTone.paperLevel, decoded.autoTone.paperLevel)
        assertEquals(original.autoTone.inkLevel, decoded.autoTone.inkLevel)
    }

    @Test
    fun quarterTurnsRoundTrip() {
        for (turns in 0..3) {
            assertEquals(turns, requireRoundTrip(record(quarterTurns = turns)).quarterTurns)
        }
    }

    // ------------------------------------------------------------------
    // URIs
    // ------------------------------------------------------------------

    @Test
    fun uriSpecialCharactersSurviveTheRoundTrip() {
        val uris = listOf(
            "content://media/external/images/media/42",
            "content://com.example.provider/document/with%20percent?x=1&y=2#frag",
            "content://com.example/中文 文件名 (1).jpg",
            "file:///storage/emulated/0/DCIM/a;b=c,d+é.png",
            "content://x/line\nbreak\ttab\rcarriage",
            "content://x/emoji/📄",
            "content://x/semicolons;everywhere;=and=equals",
            ""
        )

        for (uri in uris) {
            val encoded = encode(record(uri = uri))
            assertFalse("The record must stay single line: $encoded", encoded.contains('\n'))
            val decoded = decode(encoded)
            assertNotNull("The record must decode: $encoded", decoded)
            assertEquals("URI '$uri' did not survive", uri, requireNotNull(decoded).uri)
            assertEquals(encoded, encode(requireNotNull(decoded)))
        }
    }

    @Test
    fun aUriSeparatorCannotBreakTheRecordStructure() {
        val uri = "content://x/a;id=999;conf=HIGH"
        val decoded = requireNotNull(decode(encode(record(uri = uri, imageId = 1L))))

        assertEquals(uri, decoded.uri)
        assertEquals(1L, decoded.imageId)
        assertEquals(DetectionConfidence.HIGH, decoded.confidence)
    }

    // ------------------------------------------------------------------
    // Rejections
    // ------------------------------------------------------------------

    @Test
    fun unknownVersionsAreRejectedSafely() {
        val valid = encode(record())
        val body = valid.substringAfter(';')

        for (header in listOf("v31", "v34", "3.2", "v3.2", "V33", "", "v33x")) {
            assertNull("Header '$header' must be rejected", decode("$header;$body"))
        }
        assertNull(decode(""))
        assertNull(decode("   "))
    }

    @Test
    fun aV33RecordWithoutTheUserToneFieldsIsRejected() {
        // A v33 record is either complete or corrupt; only v32 may omit the new
        // fields (they default to neutral there).
        val v32Body = legacyV32Text(record()).substringAfter(';')
        assertNull(decode("v33;$v32Body"))
    }

    @Test
    fun aV32RecordStillDecodesWithNeutralUserTone() {
        val legacy = legacyV32Text(
            record(
                enhancement = ScanEnhancementSettings(
                    mode = EnhancementMode.GRAYSCALE,
                    brightness = 0.5f,
                    contrast = -0.5f
                )
            )
        )

        val decoded = requireNotNull(decode(legacy))

        assertEquals(0f, decoded.enhancement.brightness, 0f)
        assertEquals(0f, decoded.enhancement.contrast, 0f)
        assertEquals(EnhancementMode.GRAYSCALE, decoded.enhancement.mode)
        assertEquals(QuadOrigin.AUTO, decoded.quadOrigin)
        assertEquals(DetectionConfidence.HIGH, decoded.confidence)
    }

    @Test
    fun theUserToneFieldsRoundTripAndAreClamped() {
        val original = record(
            enhancement = ScanEnhancementSettings(
                mode = EnhancementMode.AUTO_COLOR,
                brightness = 0.4f,
                contrast = -0.25f
            )
        )
        val decoded = requireRoundTrip(original)

        assertEquals(0.4f, decoded.enhancement.brightness, 0f)
        assertEquals(-0.25f, decoded.enhancement.contrast, 0f)
        assertEquals(encode(original), encode(decoded))
    }

    @Test
    fun userToneValuesOutsideTheRangeAreClampedAndGarbageRejects() {
        val valid = encode(record())

        val clampedHigh = requireNotNull(decode(valid.withField("ub", "5000")))
        assertEquals(1f, clampedHigh.enhancement.brightness, 0f)
        val clampedLow = requireNotNull(decode(valid.withField("uc", "-5000")))
        assertEquals(-1f, clampedLow.enhancement.contrast, 0f)

        assertNull(decode(valid.withField("ub", "north")))
        assertNull(decode(valid.withField("uc", "")))
    }

    @Test
    fun illegalRecordsAreRejected() {
        val valid = encode(record())

        val broken = listOf(
            "v32",
            "v32;",
            valid.withoutField("id"),
            valid.withoutField("uri"),
            valid.withoutField("q"),
            valid.withoutField("st.px"),
            valid.withoutField("ub"),
            valid.withoutField("uc"),
            valid.withoutField("conf"),
            valid.withField("id", "not-a-number"),
            valid.withField("id", "9999999999999999999999"),
            valid.withField("q", "1,2,3"),
            valid.withField("q", "0,0,0,0,0,0,0,0"),
            valid.withField("q", "0,0,1000000,0,1000000,1000000,0,0,?"),
            valid.withField("org", "MAGIC"),
            valid.withField("conf", "MAYBE"),
            valid.withField("mode", "SEPIA"),
            valid.withField("rev", "2"),
            valid.withField("bn.ds", "yes"),
            valid.withField("uri", "%ZZ"),
            valid.withField("uri", "%4"),
            valid.withField("uri", "a b"),
            valid + ";future=1",
            valid + ";id=1"
        )

        for (record in broken) {
            assertNull("Record must be rejected: $record", decode(record))
        }
    }

    @Test
    fun unknownFieldsRejectTheRecord() {
        assertNull(decode(encode(record()) + ";v33field=1"))
    }

    @Test
    fun structuralOutOfRangeValuesRejectTheRecord() {
        val valid = encode(record())

        // Quarter turns: an enum-like value, never repaired behind the caller's back.
        assertNull(decode(valid.withField("turn", "4")))
        assertNull(decode(valid.withField("turn", "-1")))
        // Window radius: 0 (auto) or 3..64.
        assertNull(decode(valid.withField("bn.r", "1")))
        assertNull(decode(valid.withField("bn.r", "65")))
        // A statistics object needs at least one pixel.
        assertNull(decode(valid.withField("st.px", "0")))
        assertNull(decode(valid.withField("st.px", "-5")))
        // A relational violation clamping cannot repair.
        assertNull(decode(valid.withField("st.pp", "10").withField("st.ik", "200")))
    }

    @Test
    fun quantitativeOutOfRangeValuesAreClampedIntoALegalValue() {
        val valid = encode(record())

        val strength = requireNotNull(decode(valid.withField("at.s", "15000")))
        assertEquals(1f, strength.enhancement.autoTone.strength, 0f)

        val k = requireNotNull(decode(valid.withField("bn.k", "600")))
        assertEquals(0.5f, k.enhancement.binarization.k, 0f)

        val deepInk = requireNotNull(decode(valid.withField("bn.ir", "-400")))
        assertEquals(0.05f, deepInk.enhancement.binarization.deepInkRatio, 0f)

        val inkPercentile = requireNotNull(decode(valid.withField("at.i", "0")))
        assertEquals(0.0001f, inkPercentile.enhancement.autoTone.inkPercentile, 0f)

        val paperPercentile = requireNotNull(decode(valid.withField("at.p", "4000")))
        assertEquals(0.5001f, paperPercentile.enhancement.autoTone.paperPercentile, 0f)

        val mean = requireNotNull(decode(valid.withField("st.m", "-1000")))
        assertEquals(0f, mean.autoTone.meanLuma, 0f)

        val cap = requireNotNull(
            decode(valid.withField("bn.nb", "40").withField("bn.nc", "10"))
        )
        assertEquals(40, cap.enhancement.binarization.noiseMarginBasePx)
        assertEquals(
            "The cap must be clamped up to the base",
            40,
            cap.enhancement.binarization.noiseMarginCapPx
        )

        // Every clamped result is still a legal spec component.
        ScanPageSpecRules.validate(
            quad = toQuad(strength),
            quadOrigin = strength.quadOrigin,
            confidence = strength.confidence,
            quarterTurns = strength.quarterTurns,
            enhancement = strength.enhancement,
            autoTone = strength.autoTone
        )
    }

    @Test
    fun outOfRangeQuadCoordinatesAreClampedIntoTheImage() {
        val fullFrame = ScanPageSpec.FULL_FRAME_QUAD.corners
        val encoded = encode(record(corners = fullFrame, quadOrigin = QuadOrigin.FULL_FRAME, confidence = DetectionConfidence.NOT_FOUND))

        val below = requireNotNull(
            decode(encoded.withField("q", "-500000,0,1000000,0,1000000,1000000,0,1000000"))
        )
        assertEquals(0f, below.corners[0].x, 0f)

        val above = requireNotNull(
            decode(encoded.withField("q", "0,0,1500000,0,1000000,1000000,0,1000000"))
        )
        assertEquals(1f, above.corners[1].x, 0f)

        assertTrue(ScanPageSpec.isFullFrame(toQuad(above)))
    }

    // ------------------------------------------------------------------
    // Container limits
    // ------------------------------------------------------------------

    @Test
    fun twoHundredFiftySixPagesFitInOneContainer() {
        val records = List(ScanPageSpecCodec.MAX_PAGES) { index ->
            record(imageId = index.toLong(), uri = "")
        }
        val text = ScanPageSpecCodec.encodeRecordList(records)

        assertTrue(
            "256 pages must fit in ${ScanPageSpecCodec.MAX_SERIALIZED_LENGTH} characters, " +
                "the container was ${text.length}.",
            text.length <= ScanPageSpecCodec.MAX_SERIALIZED_LENGTH
        )
        val decoded = ScanPageSpecCodec.decodeRecordList(text)
        assertEquals(ScanPageSpecCodec.MAX_PAGES, decoded.size)
        assertEquals(encode(records.first()), encode(decoded.first()))
        assertEquals(encode(records.last()), encode(decoded.last()))
    }

    @Test
    fun moreThanTheMaximumPageCountIsRefused() {
        val records = List(ScanPageSpecCodec.MAX_PAGES + 1) {
            record(imageId = it.toLong(), uri = "")
        }

        assertThrows(IllegalArgumentException::class.java) {
            ScanPageSpecCodec.encodeRecordList(records)
        }

        // The decoder sees the same limit, before it decodes anything.
        val text = records.joinToString("\n") { encode(it) }
        assertTrue(
            "Precondition: the too-many-pages container must stay under the length limit, " +
                "was ${text.length}.",
            text.length <= ScanPageSpecCodec.MAX_SERIALIZED_LENGTH
        )
        assertEquals(emptyList<ScanPageRecord>(), ScanPageSpecCodec.decodeRecordList(text))
    }

    @Test
    fun oneOversizedRecordIsRefused() {
        val hugeUri = "content://x/" + "a".repeat(ScanPageSpecCodec.MAX_SERIALIZED_LENGTH)

        assertThrows(IllegalArgumentException::class.java) {
            encode(record(uri = hugeUri))
        }
    }

    @Test
    fun overwrittenContainerLengthIsRefused() {
        val oversized = "v33;" + "a".repeat(ScanPageSpecCodec.MAX_SERIALIZED_LENGTH)

        assertEquals(emptyList<ScanPageRecord>(), ScanPageSpecCodec.decodeRecordList(oversized))
        assertNull(decode(oversized))
    }

    @Test
    fun invalidRecordsAreSkippedButTheContainerStillDecodes() {
        val first = record(imageId = 1L, uri = "")
        val second = record(imageId = 2L, uri = "")
        val text = listOf(
            encode(first),
            "v99;garbage=1",
            encode(second)
        ).joinToString("\n")

        val decoded = ScanPageSpecCodec.decodeRecordList(text)
        assertEquals(2, decoded.size)
        assertEquals(1L, decoded[0].imageId)
        assertEquals(2L, decoded[1].imageId)
    }

    @Test
    fun blankLinesAreIgnored() {
        val encoded = encode(record())
        val decoded = ScanPageSpecCodec.decodeRecordList("\n\n$encoded\r\n\n")

        assertEquals(1, decoded.size)
        assertEquals(encode(record()), encode(decoded.first()))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun toQuad(record: ScanPageRecord) = ScanQuad.of(
        record.corners[0],
        record.corners[1],
        record.corners[2],
        record.corners[3]
    )

    private fun String.withField(key: String, value: String): String {
        val parts = split(';').toMutableList()
        val index = parts.indexOfFirst { it.startsWith("$key=") }
        require(index >= 0) { "The record has no field '$key'." }
        parts[index] = "$key=$value"
        return parts.joinToString(";")
    }

    private fun String.withoutField(key: String): String =
        split(';').filterNot { it.startsWith("$key=") }.joinToString(";")

    private fun assertRecordsEqual(
        expected: ScanPageRecord,
        actual: ScanPageRecord
    ) {
        assertEquals(expected.imageId, actual.imageId)
        assertEquals(expected.uri, actual.uri)
        assertEquals(expected.corners.size, actual.corners.size)
        for (index in expected.corners.indices) {
            assertEquals(expected.corners[index].x, actual.corners[index].x, QUAD_DELTA)
            assertEquals(expected.corners[index].y, actual.corners[index].y, QUAD_DELTA)
        }
        assertEquals(expected.quadOrigin, actual.quadOrigin)
        assertEquals(expected.confidence, actual.confidence)
        assertEquals(expected.reviewConfirmed, actual.reviewConfirmed)
        assertSettingsEqual(expected.enhancement, actual.enhancement)
        assertEquals(expected.quarterTurns, actual.quarterTurns)
        assertEquals(expected.autoTone.pixelCount, actual.autoTone.pixelCount)
        assertEquals(expected.autoTone.meanLuma, actual.autoTone.meanLuma, FLOAT_DELTA)
        assertEquals(expected.autoTone.stdDevLuma, actual.autoTone.stdDevLuma, FLOAT_DELTA)
        assertEquals(expected.autoTone.paperLevel, actual.autoTone.paperLevel)
        assertEquals(expected.autoTone.inkLevel, actual.autoTone.inkLevel)
    }

    private fun assertSettingsEqual(
        expected: ScanEnhancementSettings,
        actual: ScanEnhancementSettings
    ) {
        assertEquals(expected.mode, actual.mode)
        assertEquals(expected.brightness, actual.brightness, FLOAT_DELTA)
        assertEquals(expected.contrast, actual.contrast, FLOAT_DELTA)
        assertEquals(expected.autoTone.strength, actual.autoTone.strength, FLOAT_DELTA)
        assertEquals(
            expected.autoTone.inkPercentile,
            actual.autoTone.inkPercentile,
            FLOAT_DELTA
        )
        assertEquals(
            expected.autoTone.paperPercentile,
            actual.autoTone.paperPercentile,
            FLOAT_DELTA
        )
        assertEquals(expected.autoTone.targetPaperLevel, actual.autoTone.targetPaperLevel)
        assertEquals(expected.autoTone.maxGain, actual.autoTone.maxGain, FLOAT_DELTA)

        assertEquals(expected.sharpen.amount, actual.sharpen.amount, FLOAT_DELTA)

        assertEquals(
            expected.binarization.windowRadiusPx,
            actual.binarization.windowRadiusPx
        )
        assertEquals(
            expected.binarization.windowRadiusFraction,
            actual.binarization.windowRadiusFraction,
            FLOAT_DELTA
        )
        assertEquals(expected.binarization.k, actual.binarization.k, FLOAT_DELTA)
        assertEquals(
            expected.binarization.dynamicRange,
            actual.binarization.dynamicRange,
            FLOAT_DELTA
        )
        assertEquals(
            expected.binarization.noiseMarginBasePx,
            actual.binarization.noiseMarginBasePx
        )
        assertEquals(
            expected.binarization.noiseMarginSigmaScale,
            actual.binarization.noiseMarginSigmaScale,
            FLOAT_DELTA
        )
        assertEquals(
            expected.binarization.noiseMarginCapPx,
            actual.binarization.noiseMarginCapPx
        )
        assertEquals(
            expected.binarization.maxThresholdOffsetPx,
            actual.binarization.maxThresholdOffsetPx
        )
        assertEquals(
            expected.binarization.deepInkRatio,
            actual.binarization.deepInkRatio,
            FLOAT_DELTA
        )
        assertEquals(
            expected.binarization.deepInkMinimumLevel,
            actual.binarization.deepInkMinimumLevel
        )
        assertEquals(expected.binarization.despeckle, actual.binarization.despeckle)
        assertEquals(
            expected.binarization.despeckleMinNoiseSigma,
            actual.binarization.despeckleMinNoiseSigma,
            FLOAT_DELTA
        )

        assertEquals(
            expected.binarizationGuards.minPaperLevel,
            actual.binarizationGuards.minPaperLevel
        )
        assertEquals(
            expected.binarizationGuards.minContrast,
            actual.binarizationGuards.minContrast
        )
        assertEquals(
            expected.binarizationGuards.contrastSafetyPx,
            actual.binarizationGuards.contrastSafetyPx
        )
        assertEquals(
            expected.binarizationGuards.maxPaperChroma,
            actual.binarizationGuards.maxPaperChroma,
            FLOAT_DELTA
        )
        assertEquals(
            expected.binarizationGuards.minInkEvidence,
            actual.binarizationGuards.minInkEvidence,
            FLOAT_DELTA
        )
        assertEquals(
            expected.binarizationGuards.maxInkFraction,
            actual.binarizationGuards.maxInkFraction,
            FLOAT_DELTA
        )
        assertEquals(
            expected.binarizationGuards.blankNoiseSigma,
            actual.binarizationGuards.blankNoiseSigma,
            FLOAT_DELTA
        )
    }

    private companion object {
        /** One micro unit of the quad encoding. */
        const val QUAD_DELTA = 1e-6f

        /** The largest error a per-mille quantised float can have, plus slack. */
        const val FLOAT_DELTA = 6e-4f
    }
}
