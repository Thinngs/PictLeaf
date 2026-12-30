package com.eidric.imagetopdf.scanner.enhancement

import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageRecord
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.scanner.processing.ScanPageSpecCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests of [EnhancementMode.ORIGINAL].
 *
 * ORIGINAL means "no enhancement, but keep the scanner's other guarantees":
 * pixels of an opaque page are copied unchanged, translucent input is composited
 * on white (the PDF page must stay opaque), and the mode survives the page codec.
 */
class ScanEnhancementOriginalModeTest {

    private val sample: IntArray = intArrayOf(
        0xFF102030.toInt(),
        0xFFEEDDCC.toInt(),
        0xFF00FF00.toInt(),
        0xFFFF0000.toInt(),
        0xFF0000FF.toInt(),
        0xFF123456.toInt()
    )

    private fun originalSettings(): ScanEnhancementSettings =
        ScanEnhancementSettings(mode = EnhancementMode.ORIGINAL)

    @Test
    fun originalCopiesEveryOpaquePixelUnchanged() {
        val frame = ScanEnhancementEngine.enhance(
            argb = sample,
            width = 3,
            height = 2,
            settings = originalSettings()
        )

        assertArrayEquals("ORIGINAL must not change a single channel", sample, frame.argb)
        assertEquals(EnhancementMode.ORIGINAL, frame.report.requestedMode)
        assertEquals(EnhancementMode.ORIGINAL, frame.report.appliedMode)
        assertTrue(frame.report.binary == null)
    }

    @Test
    fun originalIgnoresEveryEnhancementParameter() {
        val tuned = ScanEnhancementSettings(
            mode = EnhancementMode.ORIGINAL,
            autoTone = AutoToneParams(strength = 0.2f, targetPaperLevel = 200, maxGain = 2.8f),
            sharpen = SharpenParams(amount = 1.4f),
            binarization = BinarizationParams(k = 0.45f, maxThresholdOffsetPx = 40),
            brightness = -1f,
            contrast = 1f
        )

        val plain = ScanEnhancementEngine.enhance(sample, 3, 2, originalSettings())
        val noisy = ScanEnhancementEngine.enhance(sample, 3, 2, tuned)

        assertArrayEquals(
            "ORIGINAL must not apply tone, sharpening or binarization",
            plain.argb,
            noisy.argb
        )
    }

    @Test
    fun originalCompositesTranslucentPixelsOnWhite() {
        val input = intArrayOf(
            0x00000000, // fully transparent -> paper white
            0x80FF0000.toInt() // half transparent red
        )

        val frame = ScanEnhancementEngine.enhance(
            argb = input,
            width = 2,
            height = 1,
            settings = originalSettings()
        )

        assertEquals(0xFFFFFFFF.toInt(), frame.argb[0])
        assertEquals(0xFFFF7F7F.toInt(), frame.argb[1])
        for (pixel in frame.argb) {
            assertEquals("ORIGINAL output must be opaque", 0xFF, (pixel ushr 24) and 0xFF)
        }
    }

    @Test
    fun originalKeepsColorsThatGrayscaleRemoves() {
        val color = ScanEnhancementEngine.enhance(sample, 3, 2, originalSettings())
        val gray = ScanEnhancementEngine.enhance(
            sample,
            3,
            2,
            ScanEnhancementSettings(mode = EnhancementMode.GRAYSCALE)
        )

        // The pure red pixel keeps its red channel in ORIGINAL and becomes
        // neutral in GRAYSCALE.
        val originalRed = color.argb[3]
        assertEquals(0xFF, (originalRed ushr 16) and 0xFF)
        assertEquals(0x00, (originalRed ushr 8) and 0xFF)
        val grayRed = gray.argb[3]
        assertEquals((grayRed ushr 16) and 0xFF, (grayRed ushr 8) and 0xFF)
        assertNotEquals(originalRed, grayRed)
    }

    @Test
    fun originalModeRoundTripsThroughTheV32Codec() {
        val record = ScanPageRecord(
            imageId = 7L,
            uri = "content://scanner/test/7",
            corners = ScanPageSpec.FULL_FRAME_QUAD.corners,
            quadOrigin = QuadOrigin.FULL_FRAME,
            confidence = DetectionConfidence.NOT_FOUND,
            reviewConfirmed = true,
            enhancement = originalSettings(),
            quarterTurns = 0,
            autoTone = ToneStatistics(
                pixelCount = 1_000,
                meanLuma = 200f,
                stdDevLuma = 25f,
                paperLevel = 246,
                inkLevel = 12
            )
        )

        val text = ScanPageSpecCodec.encodeRecord(record)
        val decoded = requireNotNull(ScanPageSpecCodec.decodeRecord(text)) {
            "The ORIGINAL mode must survive the page codec"
        }

        assertEquals(EnhancementMode.ORIGINAL, decoded.enhancement.mode)
        assertEquals("Encoding must stay deterministic", text, ScanPageSpecCodec.encodeRecord(decoded))
    }

    @Test
    fun aSessionWrittenBeforeOriginalStillDecodes() {
        // The mode is persisted by name; the three original names are unchanged,
        // so a record written by an older build keeps decoding.
        for (mode in listOf(
            EnhancementMode.AUTO_COLOR,
            EnhancementMode.GRAYSCALE,
            EnhancementMode.BLACK_AND_WHITE
        )) {
            val record = ScanPageRecord(
                imageId = 1L,
                uri = "content://scanner/test/1",
                corners = ScanPageSpec.FULL_FRAME_QUAD.corners,
                quadOrigin = QuadOrigin.FULL_FRAME,
                confidence = DetectionConfidence.NOT_FOUND,
                reviewConfirmed = true,
                enhancement = ScanEnhancementSettings(mode = mode),
                quarterTurns = 0,
                autoTone = ToneStatistics(
                    pixelCount = 10,
                    meanLuma = 180f,
                    stdDevLuma = 10f,
                    paperLevel = 240,
                    inkLevel = 20
                )
            )
            val decoded = ScanPageSpecCodec.decodeRecord(ScanPageSpecCodec.encodeRecord(record))
            assertNotNull("Mode $mode must stay readable", decoded)
            assertEquals(mode, decoded!!.enhancement.mode)
        }
    }
}
