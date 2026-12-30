package com.eidric.imagetopdf.scanner.enhancement

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.system.measureNanoTime

/**
 * Device tests for the Android adapter.
 *
 * These verify the `PdfPageSource.Prepared` contract end to end: an independent,
 * fully opaque bitmap whose long edge is capped, a source bitmap that is neither
 * modified nor recycled, explicit colour-space handling and cancellation
 * propagation.
 *
 * They are compiled by `assembleDebugAndroidTest`; they are only executed when
 * an emulator or a dedicated test device is available.
 */
@RunWith(AndroidJUnit4::class)
class ScanEnhancerInstrumentedTest {

    private val enhancer = ScanEnhancer()
    private lateinit var source: Bitmap

    @Before
    fun setUp() {
        source = renderDocument(900, 1200)
    }

    @After
    fun tearDown() {
        if (::source.isInitialized && !source.isRecycled) source.recycle()
    }

    @Test
    fun eachModeProducesAnOpaquePreparedPage() {
        val settingsByMode = mapOf(
            EnhancementMode.AUTO_COLOR to ScanEnhancementSettings(),
            EnhancementMode.GRAYSCALE to ScanEnhancementSettings(
                mode = EnhancementMode.GRAYSCALE
            ),
            EnhancementMode.BLACK_AND_WHITE to ScanEnhancementSettings(
                mode = EnhancementMode.BLACK_AND_WHITE
            )
        )

        for ((mode, settings) in settingsByMode) {
            val page = enhancer.enhance(source, settings)
            try {
                assertEquals("$mode width", 900, page.width)
                assertEquals("$mode height", 1200, page.height)
                assertFalse("$mode must not advertise alpha", page.bitmap.hasAlpha())
                assertTrue("$mode size", page.width > 0 && page.height > 0)

                val pixels = IntArray(page.width * page.height)
                page.bitmap.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
                for (pixel in pixels) {
                    assertEquals("$mode contains a translucent pixel", 255, Color.alpha(pixel))
                }
                assertEquals(mode, page.report.requestedMode)
                assertTrue(page.report.tone.pixelCount == page.width * page.height)
            } finally {
                page.bitmap.recycle()
            }
        }
    }

    @Test
    fun maximumResolutionIsCappedAndStaysOpaque() {
        val large = renderDocument(2560, 1920)
        try {
            var enhanced: EnhancedPage? = null
            val elapsed = measureNanoTime {
                enhanced = enhancer.enhance(
                    large,
                    ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
                )
            }
            assertNotNull("Enhancement must return a page", enhanced)
            val page = enhanced!!
            try {
                assertEquals(2560, maxOf(page.width, page.height))
                assertFalse(page.bitmap.hasAlpha())
                println(
                    "PERF android 2560x1920 elapsedMs=${elapsed / 1_000_000.0} " +
                        "inkFraction=${page.report.binary?.inkFraction}"
                )
            } finally {
                page.bitmap.recycle()
            }
        } finally {
            large.recycle()
        }
    }

    @Test
    fun oversizedPagesAreScaledToTheWorkingEdge() {
        val oversized = renderDocument(3200, 2000)
        try {
            val page = enhancer.enhance(oversized, ScanEnhancementSettings())
            try {
                assertEquals(
                    "The long edge must follow the 2560 px working limit",
                    2560,
                    maxOf(page.width, page.height)
                )
                assertEquals(
                    "The aspect ratio must be preserved",
                    1600,
                    minOf(page.width, page.height)
                )
                assertFalse(page.bitmap.hasAlpha())
            } finally {
                page.bitmap.recycle()
            }
        } finally {
            oversized.recycle()
        }
    }

    @Test
    fun aSmallerWorkingEdgeIsHonoured() {
        val small = ScanEnhancer(maxWorkingEdgePx = 400)
        val page = small.enhance(source, ScanEnhancementSettings())
        try {
            assertEquals(400, maxOf(page.width, page.height))
            assertFalse(page.bitmap.hasAlpha())
        } finally {
            page.bitmap.recycle()
        }
    }

    @Test
    fun wideGamutSourceIsRejectedExplicitly() {
        val p3 = Bitmap.createBitmap(
            64,
            64,
            Bitmap.Config.ARGB_8888,
            true,
            ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        )
        try {
            val exception = assertThrows(ScanEnhancementException::class.java) {
                enhancer.enhance(p3, ScanEnhancementSettings.DEFAULT)
            }
            assertEquals(ScanEnhancementFailure.UNSUPPORTED_COLOR_SPACE, exception.reason)
        } finally {
            p3.recycle()
        }
    }

    @Test
    fun recycledSourceIsRejected() {
        val recycled = renderDocument(64, 64)
        recycled.recycle()

        val exception = assertThrows(ScanEnhancementException::class.java) {
            enhancer.enhance(recycled, ScanEnhancementSettings.DEFAULT)
        }
        assertEquals(ScanEnhancementFailure.INVALID_SOURCE, exception.reason)
    }

    @Test
    fun mainThreadInvocationIsRejected() {
        var thrown: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                enhancer.enhance(source, ScanEnhancementSettings.DEFAULT)
            } catch (error: Throwable) {
                thrown = error
            }
        }

        assertNotNull("Enhancement on the main thread must fail", thrown)
        assertTrue(
            "Expected an IllegalStateException, was $thrown",
            thrown is IllegalStateException
        )
    }

    @Test
    fun sourceBitmapIsNeitherRecycledNorModified() {
        val before = IntArray(source.width * source.height)
        source.getPixels(before, 0, source.width, 0, 0, source.width, source.height)

        val page = enhancer.enhance(source, ScanEnhancementSettings())
        try {
            assertFalse("The source must not be recycled", source.isRecycled)
            assertTrue("The output must be a new bitmap", page.bitmap !== source)
            assertFalse(page.bitmap.hasAlpha())
        } finally {
            page.bitmap.recycle()
        }

        val after = IntArray(source.width * source.height)
        source.getPixels(after, 0, source.width, 0, 0, source.width, source.height)
        assertArrayEquals("The source pixels must not change", before, after)
    }

    @Test
    fun transparentSourceIsCompositedIntoOpaqueWhitePaper() {
        val transparent = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        try {
            // A fully transparent bitmap is white paper once composited.
            val page = enhancer.enhance(transparent, ScanEnhancementSettings())
            try {
                assertFalse(page.bitmap.hasAlpha())
                val pixels = IntArray(page.width * page.height)
                page.bitmap.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
                for (pixel in pixels) {
                    assertEquals(255, Color.alpha(pixel))
                    assertTrue(
                        "Transparent input must become white, was ${Color.red(pixel)}",
                        Color.red(pixel) > 200 && Color.green(pixel) > 200 &&
                            Color.blue(pixel) > 200
                    )
                }
            } finally {
                page.bitmap.recycle()
            }
        } finally {
            transparent.recycle()
        }
    }

    @Test
    fun densityIsInheritedFromTheSource() {
        source.setDensity(320)
        val page = enhancer.enhance(source, ScanEnhancementSettings())
        try {
            assertEquals(320, page.bitmap.density)
        } finally {
            page.bitmap.recycle()
        }
    }

    @Test
    fun cancellationPropagatesAndKeepsTheSourceAlive() {
        val cancelledJob = Job()
        cancelledJob.cancel()
        val scope = CoroutineScope(Dispatchers.Default + cancelledJob)

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withContext(scope.coroutineContext) {
                    enhancer.enhanceAsync(source, ScanEnhancementSettings.DEFAULT)
                }
            }
        }
        assertFalse("Cancellation must not recycle the source", source.isRecycled)
    }

    @Test
    fun enhanceAsyncCompletesOnTheDefaultDispatcher() {
        val page = runBlocking {
            enhancer.enhanceAsync(source, ScanEnhancementSettings())
        }
        try {
            assertFalse(page.bitmap.hasAlpha())
            assertSame(EnhancementMode.AUTO_COLOR, page.report.appliedMode)
        } finally {
            page.bitmap.recycle()
        }
    }

    /** Draws a paper page with printed text bars and one red stamp. */
    private fun renderDocument(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(232, 231, 226))

        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(38, 38, 42) }
        val lineHeight = (height / 42f).coerceAtLeast(2f)
        val margin = width * 0.1f
        var y = height * 0.12f
        while (y < height * 0.88f) {
            val segments = 3
            val available = (width - 2 * margin) / segments
            for (segment in 0 until segments) {
                val left = margin + segment * available + available * 0.05f
                canvas.drawRect(
                    left,
                    y,
                    left + available * 0.7f,
                    y + lineHeight,
                    ink
                )
            }
            y += lineHeight * 2.2f
        }

        val stamp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(170, 25, 25) }
        canvas.drawCircle(width * 0.75f, height * 0.82f, width * 0.08f, stamp)
        return bitmap
    }
}
