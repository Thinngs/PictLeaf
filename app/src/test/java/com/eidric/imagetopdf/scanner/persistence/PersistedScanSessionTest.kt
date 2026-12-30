package com.eidric.imagetopdf.scanner.persistence

import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.SharpenParams
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageRecord
import com.eidric.imagetopdf.scanner.processing.ScanPageSpecCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the v1 local session container.
 *
 * The model deliberately works on [ScanPageRecord] (URI as a String), so the
 * complete format, all limits and every corrupt-input path are testable without
 * an Android `Uri`. The production ViewModel converts records to/from
 * `ScanPageSpec` through the unchanged S3 codec.
 */
class PersistedScanSessionTest {

    private val cropCorners = listOf(
        ScanPoint(0.1f, 0.1f),
        ScanPoint(0.9f, 0.1f),
        ScanPoint(0.9f, 0.9f),
        ScanPoint(0.1f, 0.9f)
    )

    private val tone = ToneStatistics(
        pixelCount = 1_000,
        meanLuma = 180.123f,
        stdDevLuma = 41.5f,
        paperLevel = 246,
        inkLevel = 12
    )

    private fun record(
        imageId: Long = 1L,
        uri: String = "content://media/external/images/media/$imageId",
        corners: List<ScanPoint> = cropCorners,
        quadOrigin: QuadOrigin = QuadOrigin.AUTO,
        confidence: DetectionConfidence? = DetectionConfidence.HIGH,
        reviewConfirmed: Boolean = false,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT,
        quarterTurns: Int = 0
    ) = ScanPageRecord(
        imageId = imageId,
        uri = uri,
        corners = corners,
        quadOrigin = quadOrigin,
        confidence = confidence,
        reviewConfirmed = reviewConfirmed,
        enhancement = enhancement,
        quarterTurns = quarterTurns,
        autoTone = tone
    )

    private fun page(
        imageId: Long = 1L,
        uri: String = "content://media/external/images/media/$imageId",
        spec: ScanPageRecord? = record(imageId = imageId, uri = uri)
    ) = PersistedScanPage(imageId = imageId, uri = uri, spec = spec)

    private fun roundTrip(session: PersistedScanSession): PersistedScanSession {
        val encoding = session.encode()
        assertTrue(
            "The encoded container must respect the total limit",
            encoding.text.length <= PersistedScanSession.MAX_TOTAL_CHARS
        )
        val decoded = PersistedScanSession.decode(encoding.text)
        assertNotNull("The encoded container must decode", decoded)
        return requireNotNull(decoded)
    }

    // ------------------------------------------------------------------
    // Round trips
    // ------------------------------------------------------------------

    @Test
    fun aCompleteSpecRoundTrips() {
        val original = PersistedScanSession(listOf(page()))
        val decoded = roundTrip(original)

        assertEquals(1, decoded.pages.size)
        assertEquals(1L, decoded.pages[0].imageId)
        assertEquals(original.pages[0].uri, decoded.pages[0].uri)
        assertEquals(original.pages[0].spec, decoded.pages[0].spec)
        assertTrue(decoded.hasSpecs)
    }

    @Test
    fun multiplePagesKeepTheirOrder() {
        val original = PersistedScanSession(
            listOf(page(3L), page(1L), page(2L))
        )
        val decoded = roundTrip(original)

        assertEquals(listOf(3L, 1L, 2L), decoded.pages.map { it.imageId })
        assertEquals(original.pages.map { it.spec }, decoded.pages.map { it.spec })
    }

    @Test
    fun duplicateUrisRemainIndependentPages() {
        val uri = "content://media/external/images/media/same"
        val original = PersistedScanSession(
            listOf(
                page(imageId = 1L, uri = uri),
                page(imageId = 2L, uri = uri)
            )
        )
        val decoded = roundTrip(original)

        assertEquals(2, decoded.pages.size)
        assertEquals(uri, decoded.pages[0].uri)
        assertEquals(uri, decoded.pages[1].uri)
        assertEquals(1L, decoded.pages[0].imageId)
        assertEquals(2L, decoded.pages[1].imageId)
    }

    @Test
    fun aPageWithoutSpecificationIsStillPersisted() {
        val original = PersistedScanSession(listOf(page(spec = null)))
        val decoded = roundTrip(original)

        assertEquals(1, decoded.pages.size)
        assertNull(decoded.pages[0].spec)
        assertFalse(decoded.hasSpecs)
    }

    @Test
    fun anEmptySessionEncodesToTheHeaderOnly() {
        val encoding = PersistedScanSession().encode()
        assertEquals("v1", encoding.text)
        assertEquals(0, encoding.persistedPageCount)
        assertEquals(0, encoding.persistedSpecCount)
        assertTrue(encoding.omittedImageIds.isEmpty())

        val decoded = PersistedScanSession.decode(encoding.text)
        assertNotNull(decoded)
        assertTrue(requireNotNull(decoded).isEmpty)
    }

    @Test
    fun mediumConfirmationSurvivesTheRoundTrip() {
        val spec = record(
            imageId = 5L,
            quadOrigin = QuadOrigin.AUTO,
            confidence = DetectionConfidence.MEDIUM,
            reviewConfirmed = true
        )
        val decoded = roundTrip(PersistedScanSession(listOf(page(5L, spec = spec))))
        val restored = requireNotNull(decoded.pages[0].spec)

        assertEquals(DetectionConfidence.MEDIUM, restored.confidence)
        assertEquals(QuadOrigin.AUTO, restored.quadOrigin)
        assertTrue(restored.reviewConfirmed)
    }

    @Test
    fun enhancementParametersAndRotationSurviveTheRoundTrip() {
        val enhancement = ScanEnhancementSettings(
            mode = EnhancementMode.GRAYSCALE,
            sharpen = SharpenParams(0.75f)
        )
        val spec = record(
            imageId = 9L,
            uri = "content://test/page%20nine",
            enhancement = enhancement,
            quarterTurns = 3
        )
        val decoded = roundTrip(PersistedScanSession(listOf(page(9L, spec.uri, spec))))
        val restored = requireNotNull(decoded.pages[0].spec)

        assertEquals(enhancement, restored.enhancement)
        assertEquals(3, restored.quarterTurns)
        assertEquals("content://test/page%20nine", restored.uri)
    }

    @Test
    fun urisWithSpacesAndSeparatorsSurvive() {
        val uri = "content://test/a b;c%d=e&f?g#h"
        val spec = record(imageId = 4L, uri = uri)
        val decoded = roundTrip(
            PersistedScanSession(listOf(page(4L, uri = uri, spec = spec)))
        )

        assertEquals(uri, decoded.pages[0].uri)
        assertEquals(uri, requireNotNull(decoded.pages[0].spec).uri)
    }

    // ------------------------------------------------------------------
    // Corrupt input
    // ------------------------------------------------------------------

    @Test
    fun nullEmptyAndUnknownHeadersAreRejected() {
        assertNull(PersistedScanSession.decode(null))
        assertNull(PersistedScanSession.decode(""))
        assertNull(PersistedScanSession.decode("v2\n1;content://test/1"))
        assertNull(PersistedScanSession.decode("--specs--"))
    }

    @Test
    fun aMalformedPageLineIsSkippedWithoutLosingOtherPages() {
        val text = buildString {
            append("v1\n")
            append("1;content://test/1\n")
            append("not-a-page\n")
            append("2;content://test/2")
        }
        val decoded = requireNotNull(PersistedScanSession.decode(text))

        assertEquals(listOf(1L, 2L), decoded.pages.map { it.imageId })
        assertTrue(decoded.pages.all { it.spec == null })
    }

    @Test
    fun aCorruptSpecLineOnlyDropsThatSpecification() {
        val good = ScanPageSpecCodec.encodeRecord(record(imageId = 1L))
        val text = buildString {
            append("v1\n")
            append("1;content://media/external/images/media/1\n")
            append("2;content://media/external/images/media/2\n")
            append("--specs--\n")
            append(good)
            append("\n")
            append("v32;this=is;not;a;valid;record")
        }
        val decoded = requireNotNull(PersistedScanSession.decode(text))

        assertEquals(2, decoded.pages.size)
        assertNotNull("The valid spec must survive", decoded.pages[0].spec)
        assertNull("The corrupt spec only affects its own page", decoded.pages[1].spec)
    }

    @Test
    fun aSpecForAnotherUriIsNotAttachedToThePage() {
        val spec = record(imageId = 1L, uri = "content://test/other")
        val text = buildString {
            append("v1\n")
            append("1;content://test/page\n")
            append("--specs--\n")
            append(ScanPageSpecCodec.encodeRecord(spec))
        }
        val decoded = requireNotNull(PersistedScanSession.decode(text))

        assertEquals(1, decoded.pages.size)
        assertNull(decoded.pages[0].spec)
    }

    @Test
    fun aDuplicateImageIdKeepsTheFirstPage() {
        val text = buildString {
            append("v1\n")
            append("1;content://test/first\n")
            append("1;content://test/second")
        }
        val decoded = requireNotNull(PersistedScanSession.decode(text))

        assertEquals(1, decoded.pages.size)
        assertEquals("content://test/first", decoded.pages[0].uri)
    }

    @Test
    fun anOversizedContainerIsRejectedAsAWhole() {
        val text = "v1\n" + "x".repeat(PersistedScanSession.MAX_TOTAL_CHARS)
        assertNull(PersistedScanSession.decode(text))
    }

    @Test
    fun morePageLinesThanTheLimitAreRejected() {
        val text = buildString {
            append("v1")
            for (id in 1..PersistedScanSession.MAX_PERSISTED_PAGES + 1) {
                append("\n")
                append(id)
                append(";content://test/")
                append(id)
            }
        }
        assertNull(PersistedScanSession.decode(text))
    }

    // ------------------------------------------------------------------
    // Limits
    // ------------------------------------------------------------------

    @Test
    fun morePagesThanTheLimitAreTruncatedAndReported() {
        val total = PersistedScanSession.MAX_PERSISTED_PAGES + 44
        val session = PersistedScanSession(
            (1..total).map { id -> page(id.toLong()) }
        )

        val encoding = session.encode()
        assertEquals(PersistedScanSession.MAX_PERSISTED_PAGES, encoding.persistedPageCount)
        assertEquals(44, encoding.omittedImageIds.size)
        assertTrue(encoding.omittedImageIds.contains(total.toLong()))

        val decoded = requireNotNull(PersistedScanSession.decode(encoding.text))
        assertEquals(PersistedScanSession.MAX_PERSISTED_PAGES, decoded.pages.size)
    }

    @Test
    fun aSessionAboveTheCharacterLimitIsTrimmedInsteadOfCrashing() {
        // Short page identities, but long URIs, so the page section itself is
        // large and specifications must be dropped before pages.
        val longUri = "content://test/" + "a".repeat(900)
        val session = PersistedScanSession(
            (1..200).map { id ->
                val imageId = id.toLong()
                PersistedScanPage(
                    imageId = imageId,
                    uri = longUri,
                    spec = record(imageId, longUri)
                )
            }
        )

        val encoding = session.encode()
        assertTrue(
            "The encoded text must fit the limit",
            encoding.text.length <= PersistedScanSession.MAX_TOTAL_CHARS
        )
        assertTrue(
            "At least one item (spec or page) must be reported as omitted",
            encoding.omittedSpecImageIds.isNotEmpty() || encoding.omittedImageIds.isNotEmpty()
        )

        val decoded = requireNotNull(PersistedScanSession.decode(encoding.text))
        assertTrue(decoded.pages.isNotEmpty())
        assertTrue(decoded.pages.size <= PersistedScanSession.MAX_PERSISTED_PAGES)
    }

    @Test
    fun aSingleOversizedSpecIsDroppedWithoutDroppingItsPage() {
        val longUri = "content://test/" + "a".repeat(200_000)
        val session = PersistedScanSession(
            listOf(
                PersistedScanPage(
                    imageId = 1L,
                    uri = "content://test/short",
                    spec = record(imageId = 1L, uri = longUri)
                )
            )
        )

        val encoding = session.encode()
        assertEquals(1, encoding.persistedPageCount)
        assertTrue(encoding.omittedSpecImageIds.contains(1L))

        val decoded = requireNotNull(PersistedScanSession.decode(encoding.text))
        assertEquals(1, decoded.pages.size)
        assertEquals("content://test/short", decoded.pages[0].uri)
        assertNull(decoded.pages[0].spec)
    }
}
