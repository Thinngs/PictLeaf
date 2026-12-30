package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Unsharp mask behaviour: off is bit-identical, on raises edge contrast without
 * destroying thin lines or shifting the overall exposure.
 */
class SharpenFilterTest {

    @Test
    fun zeroAmountIsBitIdenticalToTheInput() {
        val scene = EnhancementScenes.document(
            width = 120,
            height = 120,
            coverage = 0.1f,
            paperLevel = 220,
            inkLevel = 60,
            softness = 1
        )
        val luma = LumaFixtures.luma(scene)

        val sharpened = SharpenFilter.apply(luma, scene.width, scene.height, 0f)

        assertArrayEquals(luma, sharpened)
    }

    @Test
    fun theInputPlaneIsNeverModified() {
        val scene = EnhancementScenes.document(
            width = 96,
            height = 96,
            coverage = 0.2f,
            paperLevel = 220,
            inkLevel = 60,
            softness = 1
        )
        val luma = LumaFixtures.luma(scene)
        val before = luma.copyOf()

        SharpenFilter.apply(luma, scene.width, scene.height, 0.8f)

        assertArrayEquals("The source plane must stay read-only", before, luma)
    }

    @Test
    fun sharpeningRaisesEdgeEnergy() {
        val scene = EnhancementScenes.document(
            width = 160,
            height = 160,
            coverage = 0.2f,
            paperLevel = 220,
            inkLevel = 60,
            softness = 1
        )
        val luma = LumaFixtures.luma(scene)
        val before = meanNeighbourDifference(luma, scene.width, scene.height)
        val sharpened = SharpenFilter.apply(luma, scene.width, scene.height, 0.8f)
        val after = meanNeighbourDifference(sharpened, scene.width, scene.height)

        println("SHARPEN energy before=$before after=$after")
        assertTrue(
            "Sharpening must raise edge energy, was $before -> $after",
            after > before * 1.05
        )
    }

    @Test
    fun strongSharpeningStillRaisesEdgeEnergy() {
        val scene = EnhancementScenes.document(
            width = 160,
            height = 160,
            coverage = 0.2f,
            paperLevel = 220,
            inkLevel = 60,
            softness = 1
        )
        val luma = LumaFixtures.luma(scene)
        val weak = SharpenFilter.apply(luma, scene.width, scene.height, 0.4f)
        val strong = SharpenFilter.apply(luma, scene.width, scene.height, 1.2f)

        val weakEnergy = meanNeighbourDifference(weak, scene.width, scene.height)
        val strongEnergy = meanNeighbourDifference(strong, scene.width, scene.height)
        println("SHARPEN weak=$weakEnergy strong=$strongEnergy")
        assertTrue(
            "More amount must mean more edge energy, was $weakEnergy vs $strongEnergy",
            strongEnergy > weakEnergy
        )
    }

    @Test
    fun meanLuminanceIsPreserved() {
        // A page that is not already near white, so the unsharp mask does not
        // clamp its highlights; the 1-2-1 kernel has zero sum.
        val scene = EnhancementScenes.document(
            width = 128,
            height = 128,
            coverage = 0.15f,
            paperLevel = 200,
            inkLevel = 60,
            softness = 1
        )
        val luma = LumaFixtures.luma(scene)
        val before = mean(luma)
        val sharpened = SharpenFilter.apply(luma, scene.width, scene.height, 1f)
        val after = mean(sharpened)

        println("SHARPEN mean before=$before after=$after")
        assertTrue(
            "The unsharp mask must not shift the exposure, was $before -> $after",
            abs(after - before) < 1.5
        )
    }

    @Test
    fun onePixelThinLinesStayDark() {
        val scene = EnhancementScenes.thinLines(
            width = 200,
            height = 200,
            coverage = 0.02f,
            paperLevel = 235,
            inkLevel = 60
        )
        val luma = LumaFixtures.luma(scene)
        val sharpened = SharpenFilter.apply(luma, scene.width, scene.height, 1f)

        var inkTotal = 0
        var inkDark = 0
        for (index in sharpened.indices) {
            if (!scene.inkMask[index]) continue
            inkTotal++
            if ((sharpened[index].toInt() and 0xFF) < 140) inkDark++
        }
        println("SHARPEN thinLine dark=$inkDark/$inkTotal")
        assertTrue("Thin lines must stay dark", inkDark.toFloat() / inkTotal > 0.95f)
    }

    @Test
    fun tinyImagesAreReturnedUnchanged() {
        val tiny = byteArrayOf(10, 20, 30, 40)
        assertArrayEquals(tiny, SharpenFilter.apply(tiny, 2, 2, 1f))
        assertArrayEquals(tiny, SharpenFilter.apply(tiny, 4, 1, 1f))
    }

    @Test
    fun rejectsInvalidArguments() {
        val plane = ByteArray(16)
        assertThrows(IllegalArgumentException::class.java) {
            SharpenFilter.apply(plane, 4, 4, -0.1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SharpenFilter.apply(plane, 4, 4, 1.6f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SharpenFilter.apply(plane, 5, 5, 0.5f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SharpenFilter.apply(plane, 0, 4, 0.5f)
        }
    }

    private fun mean(values: ByteArray): Double {
        var sum = 0L
        for (value in values) sum += (value.toInt() and 0xFF).toLong()
        return sum.toDouble() / values.size
    }

    private fun meanNeighbourDifference(values: ByteArray, width: Int, height: Int): Double {
        var sum = 0.0
        var count = 0L
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width - 1) {
                sum += abs(
                    (values[row + x + 1].toInt() and 0xFF) - (values[row + x].toInt() and 0xFF)
                )
                count++
            }
        }
        for (y in 0 until height - 1) {
            val row = y * width
            for (x in 0 until width) {
                sum += abs(
                    (values[row + width + x].toInt() and 0xFF) -
                        (values[row + x].toInt() and 0xFF)
                )
                count++
            }
        }
        return if (count == 0L) 0.0 else sum / count
    }
}
