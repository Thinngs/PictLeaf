package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Histogram analysis and its percentile anchors.
 *
 * The tests use the synthetic pages (with their exact ink coverage) rather than
 * hand-built histograms wherever the behaviour matters, because the point of
 * the analysis is to survive real page content.
 */
class AutoToneTest {

    private val defaultParams = AutoToneParams.DEFAULT

    @Test
    fun stripMeasurementMatchesFullArgbIncludingAlphaAndShortFinalStrip() {
        val width = 157
        for (height in listOf(1, 64, 65, 129)) {
            val pixels = IntArray(width * height) { it * 0x1234567 }
            val expected = AutoTone.analyzeArgb(pixels, width, height).statistics
            var nextRow = 0
            val actual = AutoTone.measureStrips(width, height, defaultParams) { buffer, y, count ->
                assertEquals(nextRow, y)
                assertTrue(buffer.size <= width * 64)
                pixels.copyInto(buffer, 0, y * width, (y + count) * width)
                nextRow += count
            }
            assertEquals(height, nextRow)
            assertEquals(expected, actual)
        }
    }

    @Test
    fun percentileUsesTheNearestRankDefinition() {
        val histogram = IntArray(ToneCurve.LEVELS)
        histogram[10] = 80
        histogram[200] = 20

        // 80 of 100 pixels are at level 10, so the 80th smallest value is 10.
        assertEquals(10, AutoTone.percentile(histogram, 100, 0.79f))
        assertEquals(10, AutoTone.percentile(histogram, 100, 0.80f))
        assertEquals(200, AutoTone.percentile(histogram, 100, 0.81f))
        assertEquals(200, AutoTone.percentile(histogram, 100, 0.90f))
        assertEquals(200, AutoTone.percentile(histogram, 100, 1f))
        assertEquals(10, AutoTone.percentile(histogram, 100, 0.001f))
    }

    @Test
    fun meanAndStandardDeviationComeFromTheHistogram() {
        val histogram = IntArray(ToneCurve.LEVELS)
        histogram[10] = 80
        histogram[200] = 20

        val statistics = AutoTone.analyze(histogram, 100, defaultParams).statistics

        assertEquals(48f, statistics.meanLuma, 0.001f)
        assertEquals(76f, statistics.stdDevLuma, 0.001f)
    }

    @Test
    fun findsPaperAndInkAnchorsOnAGrayPage() {
        val scene = EnhancementScenes.document(
            width = 320,
            height = 400,
            coverage = 0.02f,
            paperLevel = 200,
            inkLevel = 50
        )
        val statistics = LumaFixtures.statistics(scene)

        assertEquals(200, statistics.paperLevel)
        assertEquals(50, statistics.inkLevel)
        assertEquals(150, statistics.contrast)
    }

    @Test
    fun findsTheInkAnchorForHalfPercentCoverage() {
        val scene = EnhancementScenes.document(
            width = 600,
            height = 600,
            coverage = 0.005f,
            paperLevel = 235,
            inkLevel = 45
        )
        val statistics = LumaFixtures.statistics(scene)

        assertEquals("Ink anchor must survive 0.5 % coverage", 45, statistics.inkLevel)
        assertEquals(235, statistics.paperLevel)
    }

    @Test
    fun curveLiftsAGrayPageTowardsTheTarget() {
        val scene = EnhancementScenes.document(
            width = 320,
            height = 400,
            coverage = 0.03f,
            paperLevel = 195,
            inkLevel = 50
        )
        val plane = LumaFixtures.luma(scene)
        val histogram = AutoTone.histogramOf(plane, scene.width, scene.height)
        val context = AutoTone.analyze(histogram, scene.pixelCount, defaultParams)

        assertTrue(
            "Paper should be lifted, was ${context.curve[195]}",
            context.curve[195] >= 240
        )
        assertEquals("Ink must stay dark", 50, context.curve[50])
    }

    @Test
    fun curveLeavesAWellLitPageUntouched() {
        val scene = EnhancementScenes.document(
            width = 200,
            height = 200,
            coverage = 0.02f,
            paperLevel = 255,
            inkLevel = 0
        )
        val plane = LumaFixtures.luma(scene)
        val histogram = AutoTone.histogramOf(plane, scene.width, scene.height)
        val context = AutoTone.analyze(histogram, scene.pixelCount, defaultParams)

        assertTrue(context.curve.isIdentity)
    }

    @Test
    fun histogramOfCountsEveryPixel() {
        val plane = byteArrayOf(0, 10, 10, 255.toByte())
        val histogram = AutoTone.histogramOf(plane, 2, 2)

        assertEquals(1, histogram[0])
        assertEquals(2, histogram[10])
        assertEquals(1, histogram[255])
        assertEquals(4, histogram.sum())
    }

    @Test
    fun rejectsInconsistentInput() {
        val histogram = IntArray(ToneCurve.LEVELS)
        histogram[10] = 5

        assertThrows(IllegalArgumentException::class.java) {
            AutoTone.analyze(histogram, 6, defaultParams)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AutoTone.analyze(IntArray(4), 4, defaultParams)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AutoTone.analyze(IntArray(ToneCurve.LEVELS), 0, defaultParams)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AutoTone.percentile(histogram, 0, 0.5f)
        }
    }

    @Test
    fun statisticsReportTheDeclaredPixelCount() {
        val scene = EnhancementScenes.blank(width = 40, height = 30, level = 210)
        val statistics = LumaFixtures.statistics(scene)

        assertEquals(1200, statistics.pixelCount)
        assertEquals(210f, statistics.meanLuma, 0.001f)
        assertEquals(0f, statistics.stdDevLuma, 0.001f)
        assertEquals(0, statistics.contrast)
    }
}
