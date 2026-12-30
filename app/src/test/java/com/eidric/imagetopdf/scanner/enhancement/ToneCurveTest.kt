package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract of the tone curve: identity where nothing has to change, monotone
 * everywhere, a capped lift and no highlight clipping.
 */
class ToneCurveTest {

    @Test
    fun flatHistogramProducesTheIdentityCurve() {
        val curve = ToneCurve.build(
            inkLevel = 235,
            paperLevel = 235,
            targetPaperLevel = 246,
            maxGain = 1.5f,
            strength = 1f
        )

        assertTrue("A flat page must not be remapped", curve.isIdentity)
    }

    @Test
    fun fullWellLitRangeIsAlsoIdentity() {
        val curve = ToneCurve.build(
            inkLevel = 0,
            paperLevel = 255,
            targetPaperLevel = 246,
            maxGain = 1.5f,
            strength = 1f
        )

        assertTrue(curve.isIdentity)
    }

    @Test
    fun liftsGrayPaperToTheTargetLevel() {
        val curve = ToneCurve.build(
            inkLevel = 40,
            paperLevel = 200,
            targetPaperLevel = 246,
            maxGain = 1.5f,
            strength = 1f
        )

        assertEquals("Ink must not be crushed", 40, curve[40])
        assertEquals("Black must stay black", 0, curve[0])
        assertEquals("Paper must reach the target", 246, curve[200])
        assertEquals("White must stay white", 255, curve[255])
    }

    @Test
    fun capsTheGainOnAVeryDimPage() {
        val curve = ToneCurve.build(
            inkLevel = 40,
            paperLevel = 170,
            targetPaperLevel = 246,
            maxGain = 1.5f,
            strength = 1f
        )

        // Needed gain would be 206/130 = 1.58; the cap allows only 1.5.
        assertEquals(235, curve[170])
        assertTrue("The cap must leave the paper below the target", curve[170] < 246)
        assertEquals(255, curve[255])
    }

    @Test
    fun doesNotCrushShadowDetail() {
        val curve = ToneCurve.build(
            inkLevel = 60,
            paperLevel = 220,
            targetPaperLevel = 246,
            maxGain = 2f,
            strength = 1f
        )

        for (level in 0..60) {
            assertEquals("Shadow level $level must be preserved", level, curve[level])
        }
    }

    @Test
    fun compressesHighlightsInsteadOfClippingThem() {
        val curve = ToneCurve.build(
            inkLevel = 40,
            paperLevel = 200,
            targetPaperLevel = 246,
            maxGain = 1.5f,
            strength = 1f
        )

        assertEquals(255, curve[255])
        assertTrue("A level below 255 must not be pushed to 255", curve[250] < 255)
        assertTrue("Highlight detail must survive", curve[250] > curve[200])
    }

    @Test
    fun isMonotoneForEveryLevel() {
        val cases = listOf(
            ToneCurve.build(0, 255, 246, 1.5f, 1f),
            ToneCurve.build(40, 200, 246, 1.5f, 1f),
            ToneCurve.build(10, 60, 246, 1.5f, 1f),
            ToneCurve.build(120, 190, 250, 3f, 0.7f),
            ToneCurve.build(0, 100, 128, 1.2f, 0.35f)
        )

        for (curve in cases) {
            for (level in 1 until ToneCurve.LEVELS) {
                assertTrue(
                    "Curve $curve is not monotone at $level: " +
                        "${curve[level - 1]} -> ${curve[level]}",
                    curve[level] >= curve[level - 1]
                )
            }
            assertTrue(curve[255] in 0..255)
        }
    }

    @Test
    fun strengthBlendsTowardsTheIdentityCurve() {
        val full = ToneCurve.build(40, 200, 246, 1.5f, 1f)
        val half = ToneCurve.build(40, 200, 246, 1.5f, 0.5f)
        val none = ToneCurve.build(40, 200, 246, 1.5f, 0f)

        assertEquals(246, full[200])
        assertEquals(223, half[200])
        assertTrue(none.isIdentity)
        for (level in 0 until ToneCurve.LEVELS) {
            val low = minOf(none[level], full[level])
            val high = maxOf(none[level], full[level])
            assertTrue(
                "Blended level $level (${half[level]}) left $low..$high",
                half[level] in low..high
            )
        }
    }

    @Test
    fun rejectsInvalidBuildArguments() {
        assertThrows(IllegalArgumentException::class.java) {
            ToneCurve.build(40, 200, 246, 0.9f, 1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToneCurve.build(40, 200, 246, 1.5f, 1.1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToneCurve.build(40, 200, 246, 1.5f, -0.1f)
        }
    }

    @Test
    fun curvesWithTheSamePointsAreEqual() {
        val first = ToneCurve.build(40, 200, 246, 1.5f, 1f)
        val second = ToneCurve.build(40, 200, 246, 1.5f, 1f)
        val different = ToneCurve.build(40, 210, 246, 1.5f, 1f)

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertNotEquals(first, different)
    }

    @Test
    fun identityConstantMapsEveryLevelToItself() {
        for (level in 0 until ToneCurve.LEVELS) {
            assertEquals(level, ToneCurve.IDENTITY[level])
        }
        assertTrue(ToneCurve.IDENTITY.isIdentity)
    }
}
