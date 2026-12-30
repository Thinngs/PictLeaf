package com.eidric.imagetopdf.scanner.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementException
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementFailure
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.transform.PerspectiveTransformException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests for the bitmap ownership rules of [ScanPipeline].
 *
 * Every test installs fake stages that return exactly the bitmaps the scenario
 * needs (a new bitmap, the input bitmap, a bitmap allocated and then thrown
 * away), so `Bitmap.isRecycled` proves who released what:
 *
 * - a stage returning a new bitmap hands ownership over, and the previous bitmap
 *   must be recycled by the pipeline,
 * - a stage returning its input must never cause that bitmap to be recycled,
 * - a failure at any point must release exactly the bitmaps the pipeline owns,
 * - the bitmap returned to the caller must never be recycled by the pipeline,
 * - OOM propagates and cancellation propagates, both after the cleanup.
 */
@RunWith(AndroidJUnit4::class)
class BitmapOwnershipInstrumentedTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val uri: Uri = Uri.parse("content://com.eidric.imagetopdf.test/page")

    // ------------------------------------------------------------------
    // Returning a new bitmap
    // ------------------------------------------------------------------

    @Test
    fun originalReusesOpaqueSoftwarePageWithoutRunningNoiseOrChromaPasses() {
        val source = whiteBitmap().apply { setHasAlpha(false) }
        val result = runBlocking {
            AndroidScanPipelineStages(context).enhance(
                source,
                ScanEnhancementSettings(mode = EnhancementMode.ORIGINAL),
                ScannerTestImages.STORED_TONE
            )
        }
        try {
            assertSame(source, result.bitmap)
            assertFalse(source.isRecycled)
            assertTrue(result.report.noiseSigma.isNaN())
            assertTrue(result.report.paperChroma.isNaN())
            assertSame(ScannerTestImages.STORED_TONE, result.report.tone)
        } finally {
            if (result.bitmap !== source) result.bitmap.recycle()
            source.recycle()
        }
    }

    @Test
    fun cancelledSourcePreviewReleasesBitmapProducedBeforeDispatchBack() {
        val decoded = whiteBitmap()
        val stages = fakeStages(decoded).apply {
            decodeOverride = { _, _ ->
                currentCoroutineContext().cancel()
                decoded
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { ScanPipeline(stages).renderSourcePreview(uri) }
        }
        assertTrue(decoded.isRecycled)
    }

    @Test
    fun restoringFullFrameMeasuresDecodedPixelsWithoutResampling() {
        val decoded = whiteBitmap()
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> error("Identity transform must be skipped") }
            measureToneOverride = { input, _ ->
                assertSame(decoded, input)
                ScannerTestImages.STORED_TONE
            }
        }
        val restored = runBlocking {
            ScanPipeline(stages).recomputeAutoTone(spec(), ScanPageSpec.FULL_FRAME_QUAD)
        }
        assertTrue(restored.isFullFrame)
        assertTrue(decoded.isRecycled)
    }

    @Test
    fun aTransformThatReturnsANewBitmapReleasesTheDecodedOne() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { source, _, tone ->
                ScannerTestImages.enhancedPage(source, tone = tone)
            }
            rotateOverride = { source, _ -> source }
            scaleOverride = { source, _ -> source }
        }

        val result = runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        try {
            assertTrue("The decoded bitmap must be released", decoded.isRecycled)
            assertFalse("The transform output is now owned", transformed.isRecycled)
            assertSame("No later stage allocated anything new", transformed, result)
        } finally {
            if (!result.isRecycled) result.recycle()
        }
    }

    @Test
    fun anEnhanceThatReturnsANewBitmapReleasesTheTransformOutput() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val enhanced = darkGrayBitmap()
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ -> ScannerTestImages.enhancedPage(enhanced) }
            rotateOverride = { source, _ -> source }
            scaleOverride = { source, _ -> source }
        }

        val result = runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        try {
            assertTrue(decoded.isRecycled)
            assertTrue("The transform output must be released", transformed.isRecycled)
            assertFalse(enhanced.isRecycled)
            assertSame(enhanced, result)
        } finally {
            if (!result.isRecycled) result.recycle()
        }
    }

    @Test
    fun aRotationThatReturnsANewBitmapReleasesTheEnhancedOne() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val enhanced = darkGrayBitmap()
        val rotated = whiteBitmap(width = 48, height = 64)
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ -> ScannerTestImages.enhancedPage(enhanced) }
            rotateOverride = { _, _ -> rotated }
            scaleOverride = { source, _ -> source }
        }

        val result = runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        try {
            assertTrue(decoded.isRecycled)
            assertTrue(transformed.isRecycled)
            assertTrue("The enhanced bitmap must be released", enhanced.isRecycled)
            assertFalse(rotated.isRecycled)
            assertSame(rotated, result)
        } finally {
            if (!result.isRecycled) result.recycle()
        }
    }

    @Test
    fun aScaleThatReturnsANewBitmapReleasesTheRotatedOne() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val enhanced = darkGrayBitmap()
        val rotated = whiteBitmap(width = 48, height = 64)
        val thumbnail = whiteBitmap(width = 32, height = 24)
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ -> ScannerTestImages.enhancedPage(enhanced) }
            rotateOverride = { _, _ -> rotated }
            scaleOverride = { _, _ -> thumbnail }
        }

        val result = runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        try {
            assertTrue(decoded.isRecycled)
            assertTrue(transformed.isRecycled)
            assertTrue(enhanced.isRecycled)
            assertTrue("The rotated bitmap must be released", rotated.isRecycled)
            assertFalse(thumbnail.isRecycled)
            assertSame(thumbnail, result)
        } finally {
            if (!result.isRecycled) result.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Aliasing stages
    // ------------------------------------------------------------------

    @Test
    fun aChainOfAliasingStagesNeverRecyclesTheBitmapItStillOwns() {
        // Every stage returns the bitmap it was given, exactly like
        // rotate(0) and scale() of an already small page do.
        val decoded = whiteBitmap(width = 400, height = 300)
        val stages = fakeStages(decoded).apply {
            transformOverride = { source, _, _ -> source }
            enhanceOverride = { source, _, tone ->
                ScannerTestImages.enhancedPage(source, tone = tone)
            }
            rotateOverride = { source, _ -> source }
            scaleOverride = { source, _ -> source }
        }

        val result = runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        try {
            assertFalse("An aliased bitmap must never be recycled", decoded.isRecycled)
            assertSame(decoded, result)
            assertFalse(result.isRecycled)
            assertEquals(400, result.width)
            assertEquals(300, result.height)
            // Still readable: a recycled bitmap would throw here.
            assertEquals(Color.WHITE, result.getPixel(0, 0))
        } finally {
            if (!result.isRecycled) result.recycle()
        }
    }

    @Test
    fun onlyTheEnhanceAliasKeepsTheTransformOutputAlive() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { source, _, tone ->
                ScannerTestImages.enhancedPage(source, tone = tone)
            }
            rotateOverride = { source, _ -> source }
            scaleOverride = { source, _ -> source }
        }

        val result = runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        try {
            assertTrue(decoded.isRecycled)
            assertFalse(transformed.isRecycled)
            assertSame(transformed, result)
        } finally {
            if (!result.isRecycled) result.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Failures
    // ------------------------------------------------------------------

    @Test
    fun aTransformFailureReleasesTheDecodedBitmapAndKeepsTheOriginalCause() {
        val decoded = whiteBitmap()
        val cause = PerspectiveTransformException("deliberate transform failure")
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> throw cause }
        }

        val error = assertThrows(ScanPipelineException::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        }
        assertEquals(ScanPipelineStage.TRANSFORM, error.stage)
        assertEquals(ScanPipelineFailure.TRANSFORM_FAILED, error.failure)
        assertSame("The original failure must be kept as the cause", cause, error.cause)
        assertTrue(decoded.isRecycled)
    }

    @Test
    fun anEnhanceFailureReleasesTheTransformOutput() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val cause = ScanEnhancementException(
            ScanEnhancementFailure.INVALID_OUTPUT,
            "deliberate enhancement failure"
        )
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ -> throw cause }
        }

        val error = assertThrows(ScanPipelineException::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        }
        assertEquals(ScanPipelineStage.ENHANCE, error.stage)
        assertEquals(ScanPipelineFailure.INVALID_OUTPUT, error.failure)
        assertSame(cause, error.cause)
        assertTrue(decoded.isRecycled)
        assertTrue(transformed.isRecycled)
    }

    @Test
    fun aScaleFailureReleasesTheRotatedBitmap() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val enhanced = darkGrayBitmap()
        val rotated = whiteBitmap(width = 48, height = 64)
        val cause = IllegalStateException("deliberate scale failure")
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ -> ScannerTestImages.enhancedPage(enhanced) }
            rotateOverride = { _, _ -> rotated }
            scaleOverride = { _, _ -> throw cause }
        }

        val error = assertThrows(ScanPipelineException::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        }
        assertEquals(ScanPipelineStage.SCALE, error.stage)
        assertEquals(ScanPipelineFailure.UNEXPECTED, error.failure)
        assertSame(cause, error.cause)
        assertTrue(decoded.isRecycled)
        assertTrue(transformed.isRecycled)
        assertTrue(enhanced.isRecycled)
        assertTrue(rotated.isRecycled)
    }

    @Test
    fun aStageThatAllocatesAndThenThrowsLeavesNothingBehind() {
        val decoded = whiteBitmap()
        var abandoned: Bitmap? = null
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ ->
                // The stage owns what it allocates: it must release it itself
                // because the pipeline never sees it.
                abandoned = whiteBitmap(width = 32, height = 32).also { it.recycle() }
                throw IllegalStateException("deliberate failure after allocating")
            }
        }

        assertThrows(ScanPipelineException::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        }
        assertTrue(decoded.isRecycled)
        assertTrue("The stage must release its own allocation", abandoned!!.isRecycled)
    }

    @Test
    fun outOfMemoryIsPropagatedAfterReleasingTheOwnedBitmaps() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ -> throw OutOfMemoryError("deliberate") }
        }

        assertThrows(OutOfMemoryError::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        }
        assertTrue("The decoded bitmap must be released", decoded.isRecycled)
        assertTrue("The transform output must be released", transformed.isRecycled)
    }

    @Test
    fun cancellationIsPropagatedUnchangedAndReleasesTheOwnedBitmaps() {
        val decoded = whiteBitmap()
        val transformed = grayBitmap()
        val unusedEnhanced = darkGrayBitmap()
        val stages = fakeStages(decoded).apply {
            transformOverride = { _, _, _ -> transformed }
            enhanceOverride = { _, _, _ ->
                ScannerTestImages.enhancedPage(unusedEnhanced).also {
                    currentCoroutineContext().cancel()
                }
            }
        }

        assertThrows(CancellationException::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(), 512) }
        }
        assertTrue(decoded.isRecycled)
        assertTrue("The transform output must be released", transformed.isRecycled)
        assertTrue("The bitmap produced by the cancelled stage must be released",
            unusedEnhanced.isRecycled)
    }

    @Test
    fun aCancelledCallTouchesNoBitmapAtAll() {
        val decoded = whiteBitmap()
        val stages = fakeStages(decoded)
        val cancelled = Job().apply { cancel() }

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withContext(cancelled) {
                    ScanPipeline(stages).renderPage(spec(), 512)
                }
            }
        }
        assertFalse(
            "A cancelled call must not adopt (and later recycle) any bitmap",
            decoded.isRecycled
        )
        decoded.recycle()
    }

    // ------------------------------------------------------------------
    // The production stages' own identity behaviour
    // ------------------------------------------------------------------

    @Test
    fun theProductionStagesReturnTheirInputWhenNothingChanges() {
        val stages = AndroidScanPipelineStages(context)
        val page = whiteBitmap(width = 400, height = 300)
        try {
            assertSame("rotate(0) must not allocate", page, stages.rotate(page, 0))
            assertSame(
                "A page below the limit must not be scaled",
                page,
                stages.scale(page, THUMBNAIL_MAX_EDGE_PX)
            )
            assertFalse(page.isRecycled)

            val rotated = stages.rotate(page, 1)
            try {
                assertNotSame(page, rotated)
                assertEquals(300, rotated.width)
                assertEquals(400, rotated.height)
                assertFalse(rotated.hasAlpha())
            } finally {
                rotated.recycle()
            }

            val scaled = stages.scale(page, 200)
            try {
                assertNotSame(page, scaled)
                assertEquals(200, scaled.width)
                assertEquals(150, scaled.height)
            } finally {
                scaled.recycle()
            }
            assertFalse("The source must never be recycled", page.isRecycled)
        } finally {
            if (!page.isRecycled) page.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun fakeStages(decoded: Bitmap): ControllableStages =
        ControllableStages(AndroidScanPipelineStages(context)).apply {
            decodeOverride = { _, _ -> decoded }
            measureToneOverride = { _, _ -> ScannerTestImages.STORED_TONE }
            detectOverride = { source -> ScannerTestImages.notFound(source) }
        }

    private fun spec(): ScanPageSpec = ScanPageSpec(
        imageId = 1L,
        uri = uri,
        quad = ScannerTestImages.crop(0.1f, 0.1f, 0.9f, 0.9f),
        quadOrigin = QuadOrigin.MANUAL,
        confidence = null,
        reviewConfirmed = false,
        enhancement = ScanEnhancementSettings.DEFAULT,
        quarterTurns = 0,
        autoTone = ScannerTestImages.STORED_TONE
    )

    private fun whiteBitmap(width: Int = 64, height: Int = 48): Bitmap =
        flatBitmap(width, height, Color.WHITE)

    private fun grayBitmap(width: Int = 64, height: Int = 48): Bitmap =
        flatBitmap(width, height, Color.GRAY)

    private fun darkGrayBitmap(width: Int = 64, height: Int = 48): Bitmap =
        flatBitmap(width, height, Color.DKGRAY)

    private fun flatBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return bitmap
    }
}
