package com.eidric.imagetopdf.scanner.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eidric.imagetopdf.pdf.ImagePreprocessor
import com.eidric.imagetopdf.scanner.detection.DocumentDetectionException
import com.eidric.imagetopdf.scanner.enhancement.AutoTone
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.transform.PerspectiveGeometry
import com.eidric.imagetopdf.scanner.transform.PerspectiveTransformer
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests for the complete scan pipeline.
 *
 * These are the only place where the real `Bitmap`/`Canvas`/`EXIF` behaviour can
 * be verified. They are compiled by `assembleDebugAndroidTest` and executed only
 * on an emulator or a dedicated test device.
 *
 * The detector is replaced by a deterministic fake wherever a specific
 * confidence is needed; the detection scene itself is the one
 * `DocumentDetectorInstrumentedTest` marks as HIGH, so the real end-to-end path
 * is still covered.
 */
@RunWith(AndroidJUnit4::class)
class ScanPipelineInstrumentedTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var photoUri: Uri
    private lateinit var photo: Bitmap

    @Before
    fun setUp() {
        photo = ScannerTestImages.documentPhoto(1600, 1200)
        photoUri = ScannerTestImages.writeImage(context, photo, "s3-document.png")
    }

    @After
    fun tearDown() {
        if (!photo.isRecycled) photo.recycle()
    }

    // ------------------------------------------------------------------
    // Resolution contract
    // ------------------------------------------------------------------

    @Test
    fun resolutionConstantsFollowTheSpecification() {
        assertEquals(2560, SCAN_MAX_EDGE_PX)
        assertEquals(1024, PREVIEW_MAX_EDGE_PX)
        assertEquals(1600, EDITOR_SOURCE_MAX_EDGE_PX)
        assertEquals(512, THUMBNAIL_MAX_EDGE_PX)
    }

    @Test
    fun theEffectiveLimitIsTheSmallerOfTheScannerAndTheCallerLimit() {
        val bigUri = ScannerTestImages.writeImage(
            context,
            ScannerTestImages.documentPhoto(3000, 2000),
            "s3-big.png"
        )
        val spec = spec(bigUri)
        val pipeline = ScanPipeline(context)

        for (requested in listOf(300, 1024, 1800, 3000, 5000)) {
            val page = runBlocking { pipeline.renderPage(spec, requested) }
            try {
                assertEquals(
                    "requested=$requested must be clamped to min(2560, requested)",
                    minOf(SCAN_MAX_EDGE_PX, requested),
                    maxOf(page.width, page.height)
                )
                assertEquals(
                    "The aspect ratio must be preserved for requested=$requested",
                    1.5,
                    page.width.toDouble() / page.height.toDouble(),
                    0.02
                )
            } finally {
                page.recycle()
            }
        }

        val preview = runBlocking { pipeline.renderPreview(spec) }
        try {
            assertEquals(PREVIEW_MAX_EDGE_PX, maxOf(preview.width, preview.height))
        } finally {
            preview.recycle()
        }

        val detection = runBlocking { pipeline.detectAndPreview(9L, bigUri) }
        try {
            assertTrue(
                "The thumbnail must be capped at 512 px",
                maxOf(detection.thumbnail.width, detection.thumbnail.height) <=
                    THUMBNAIL_MAX_EDGE_PX
            )
        } finally {
            detection.thumbnail.recycle()
        }
    }

    @Test
    fun aSmallSourceIsNeverUpscaled() {
        val smallUri = ScannerTestImages.writeImage(
            context,
            ScannerTestImages.documentPhoto(800, 600),
            "s3-small.png"
        )
        val page = runBlocking { ScanPipeline(context).renderPage(spec(smallUri), 1800) }
        try {
            assertEquals(800, page.width)
            assertEquals(600, page.height)
        } finally {
            page.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Detection results
    // ------------------------------------------------------------------

    @Test
    fun aHighConfidenceDetectionIsCroppedAndRectified() {
        // The text free version of the scene is the one
        // DocumentDetectorInstrumentedTest asserts HIGH confidence on.
        val cleanUri = ScannerTestImages.writeImage(
            context,
            ScannerTestImages.documentPhoto(1600, 1200, withText = false),
            "s3-clean.png"
        )
        val detection = runBlocking {
            ScanPipeline(context).detectAndPreview(imageId = 1L, uri = cleanUri)
        }
        try {
            assertEquals(DetectionConfidence.HIGH, detection.spec.confidence)
            assertEquals(QuadOrigin.AUTO, detection.spec.quadOrigin)
            assertEquals(0, detection.spec.quarterTurns)
            assertFalse(detection.spec.reviewConfirmed)
            assertEquals(ReviewStatus.NOT_REQUIRED, detection.spec.reviewStatus)
            assertTrue(
                "The detection result must carry the quad",
                detection.detection.hasQuad
            )
            assertTrue(
                "The spec must record the measured tone statistics",
                detection.spec.autoTone.pixelCount > 0 &&
                    detection.spec.autoTone.paperLevel >
                    detection.spec.autoTone.inkLevel
            )
            assertFalse(detection.thumbnail.hasAlpha())
            assertTrue(
                "The rectified page must not contain the dark table",
                detection.thumbnail.isBright(0.02f, 0.02f) &&
                    detection.thumbnail.isBright(0.98f, 0.02f) &&
                    detection.thumbnail.isBright(0.02f, 0.98f) &&
                    detection.thumbnail.isBright(0.98f, 0.98f)
            )
            val ratio = detection.thumbnail.width.toFloat() / detection.thumbnail.height
            assertTrue(
                "The page must be the rectified document, not the whole photo " +
                    "(aspect ratio was $ratio)",
                abs(ratio - 4f / 3f) > 0.03f
            )
        } finally {
            detection.thumbnail.recycle()
        }
    }

    @Test
    fun aMediumDetectionIsKeptPendingForReview() {
        val stages = ControllableStages(AndroidScanPipelineStages(context))
        stages.detectOverride = { source ->
            ScannerTestImages.detection(
                source = source,
                confidence = DetectionConfidence.MEDIUM,
                quad = ScannerTestImages.crop(0.14f, 0.12f, 0.86f, 0.88f),
                score = 0.55f
            )
        }
        val detection = runBlocking {
            ScanPipeline(stages).detectAndPreview(imageId = 2L, uri = photoUri)
        }
        try {
            assertEquals(DetectionConfidence.MEDIUM, detection.spec.confidence)
            assertEquals(QuadOrigin.AUTO, detection.spec.quadOrigin)
            assertFalse("MEDIUM must start unconfirmed", detection.spec.reviewConfirmed)
            assertEquals(ReviewStatus.PENDING, detection.spec.reviewStatus)
            assertTrue(detection.spec.needsReview)
            assertTrue(maxOf(detection.thumbnail.width, detection.thumbnail.height) <= 512)
        } finally {
            detection.thumbnail.recycle()
        }
    }

    @Test
    fun notFoundFallsBackToTheCompleteImage() {
        val stages = ControllableStages(AndroidScanPipelineStages(context))
        stages.detectOverride = { source -> ScannerTestImages.notFound(source) }

        val detection = runBlocking {
            ScanPipeline(stages).detectAndPreview(imageId = 3L, uri = photoUri)
        }
        try {
            assertEquals(DetectionConfidence.NOT_FOUND, detection.spec.confidence)
            assertEquals(QuadOrigin.FULL_FRAME, detection.spec.quadOrigin)
            assertTrue(ScanPageSpec.isFullFrame(detection.spec.quad))
            assertNull("A NOT_FOUND result must not fabricate a quad", detection.detection.quad)
            assertEquals(ReviewStatus.NOT_REQUIRED, detection.spec.reviewStatus)

            val thumbnail = detection.thumbnail
            assertEquals(
                "The complete image must keep its aspect ratio",
                1600f / 1200f,
                thumbnail.width.toFloat() / thumbnail.height.toFloat(),
                0.02f
            )
            assertTrue(
                "The fallback must keep the complete image, including the dark table",
                thumbnail.isDark(0.01f, 0.01f, 90)
            )
        } finally {
            detection.thumbnail.recycle()
        }
    }

    @Test
    fun aDetectionFailureIsNotTurnedIntoNotFound() {
        val stages = ControllableStages(AndroidScanPipelineStages(context))
        stages.detectOverride = { throw DocumentDetectionException("deliberate detection failure") }

        val error = assertThrows(ScanPipelineException::class.java) {
            runBlocking {
                ScanPipeline(stages).detectAndPreview(imageId = 6L, uri = photoUri)
            }
        }
        assertEquals(ScanPipelineStage.DETECT, error.stage)
        assertEquals(ScanPipelineFailure.DETECTION_FAILED, error.failure)
        assertTrue(
            "The decoded bitmap must be released when detection fails",
            stages.detectedSources.single().isRecycled
        )
    }

    @Test
    fun exifOrientationIsAppliedBeforeDetection() {
        val marked = ScannerTestImages.markedPage(400, 200)
        val file = File(context.cacheDir, "s3-exif.jpg")
        try {
            FileOutputStream(file).use { stream ->
                marked.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            }
            ExifInterface(file.absolutePath).apply {
                setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_ROTATE_90.toString()
                )
                saveAttributes()
            }
        } finally {
            marked.recycle()
        }
        val uri = Uri.fromFile(file)

        val stages = ControllableStages(AndroidScanPipelineStages(context))
        stages.detectOverride = { source ->
            ScannerTestImages.notFound(source)
        }
        val detection = runBlocking {
            ScanPipeline(stages).detectAndPreview(imageId = 4L, uri = uri)
        }
        try {
            // The snapshot is read instead of the bitmap: the pipeline recycles
            // the decoded source once enhancement has produced a new bitmap.
            val seen = stages.detectedSourceSnapshots.single()
            assertEquals("EXIF must swap the dimensions before detection", 200, seen.width)
            assertEquals(400, seen.height)
            assertTrue(
                "The marker must have moved to the top right",
                seen.redTopRight
            )
            assertFalse(seen.redTopLeft)

            assertEquals(200, detection.thumbnail.width)
            assertEquals(400, detection.thumbnail.height)
            assertTrue(detection.thumbnail.isRedDominant(0.9f, 0.1f))
        } finally {
            detection.thumbnail.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Editor source preview
    // ------------------------------------------------------------------

    @Test
    fun theEditorSourcePreviewIsTheExifCorrectedOriginalWithoutDetection() {
        val marked = ScannerTestImages.markedPage(400, 200)
        val file = File(context.cacheDir, "s6-editor-source.jpg")
        try {
            FileOutputStream(file).use { stream ->
                marked.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            }
            ExifInterface(file.absolutePath).apply {
                setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_ROTATE_90.toString()
                )
                saveAttributes()
            }
        } finally {
            marked.recycle()
        }
        val uri = Uri.fromFile(file)

        val stages = ControllableStages(AndroidScanPipelineStages(context))
        stages.detectOverride = {
            throw AssertionError("Opening the editor must not run detection")
        }

        val source = runBlocking { ScanPipeline(stages).renderSourcePreview(uri) }
        try {
            // The crop overlay of the editor is drawn on this bitmap, so it must
            // be in the same EXIF corrected space as ScanPageSpec.quad.
            assertEquals("EXIF must swap the dimensions", 200, source.width)
            assertEquals(400, source.height)
            assertTrue(
                "The marker must have moved to the top right",
                source.isRedDominant(0.9f, 0.1f)
            )
            assertFalse("The editor source must be opaque", source.hasAlpha())
            assertTrue(
                "No detection may run for the editor source",
                stages.detectedSources.isEmpty()
            )
        } finally {
            source.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Editor processed preview report
    // ------------------------------------------------------------------

    @Test
    fun thePreviewReportBelongsToTheSameRender() {
        val uri = ScannerTestImages.writeImage(
            context,
            ScannerTestImages.documentPhoto(800, 600),
            "s6-preview-report.png"
        )
        val spec = spec(
            uri,
            quad = ScannerTestImages.crop(0.2f, 0.2f, 0.8f, 0.8f),
            origin = QuadOrigin.MANUAL,
            enhancement = ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        )
        val pipeline = ScanPipeline(context)

        val withReport = runBlocking { pipeline.renderPreviewWithReport(spec, 384) }
        try {
            assertEquals(EnhancementMode.BLACK_AND_WHITE, withReport.report.requestedMode)

            val plain = runBlocking { pipeline.renderPreview(spec, 384) }
            try {
                assertEquals(plain.width, withReport.bitmap.width)
                assertEquals(plain.height, withReport.bitmap.height)
                assertArrayEquals(
                    "The report render must produce the same pixels as the plain preview",
                    plain.pixels(),
                    withReport.bitmap.pixels()
                )
            } finally {
                plain.recycle()
            }
        } finally {
            withReport.bitmap.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Rotation
    // ------------------------------------------------------------------

    @Test
    fun quarterTurnsRotateClockwise() {
        val uri = ScannerTestImages.writeImage(
            context,
            ScannerTestImages.markedPage(400, 200),
            "s3-rotate.png"
        )
        val base = spec(uri)
        val pipeline = ScanPipeline(context)

        val expectations = listOf(
            Triple(0, 400 to 200, 0.1f to 0.1f),
            Triple(1, 200 to 400, 0.9f to 0.1f),
            Triple(2, 400 to 200, 0.9f to 0.9f),
            Triple(3, 200 to 400, 0.1f to 0.9f)
        )
        for ((turns, size, marker) in expectations) {
            val page = runBlocking { pipeline.renderPage(base.withQuarterTurns(turns), 1024) }
            try {
                assertEquals("turns=$turns width", size.first, page.width)
                assertEquals("turns=$turns height", size.second, page.height)
                assertTrue(
                    "turns=$turns must move the marker to (${marker.first}, ${marker.second})",
                    page.isRedDominant(marker.first, marker.second)
                )
                val opposite = 1f - marker.first to 1f - marker.second
                assertFalse(
                    "turns=$turns must not leave the marker at the opposite corner",
                    page.isRedDominant(opposite.first, opposite.second)
                )
            } finally {
                page.recycle()
            }
        }
    }

    // ------------------------------------------------------------------
    // Rendering contract
    // ------------------------------------------------------------------

    @Test
    fun renderedPagesAreOpaqueArgb8888() {
        val page = runBlocking {
            ScanPipeline(context).renderPage(
                spec(
                    photoUri,
                    quad = ScannerTestImages.crop(0.2f, 0.2f, 0.8f, 0.8f),
                    origin = QuadOrigin.MANUAL
                ),
                768
            )
        }
        try {
            assertEquals(Bitmap.Config.ARGB_8888, page.config)
            assertFalse(page.hasAlpha())
            val pixels = page.pixels()
            for (pixel in pixels) {
                assertEquals("A rendered page must be fully opaque", 255, android.graphics.Color.alpha(pixel))
            }
        } finally {
            page.recycle()
        }
    }

    @Test
    fun theSameSpecRendersIdenticalPixels() {
        val spec = spec(
            photoUri,
            quad = ScannerTestImages.crop(0.2f, 0.2f, 0.8f, 0.8f),
            origin = QuadOrigin.MANUAL
        )
        val pipeline = ScanPipeline(context)

        val first = runBlocking { pipeline.renderPage(spec, 768) }
        val second = runBlocking { pipeline.renderPage(spec, 768) }
        try {
            assertEquals(first.width, second.width)
            assertEquals(first.height, second.height)
            assertArrayEquals(
                "Rendering one spec twice must produce the same pixels",
                first.pixels(),
                second.pixels()
            )
        } finally {
            first.recycle()
            second.recycle()
        }
    }

    @Test
    fun previewAndExportReceiveTheSameStoredStatistics() {
        val delegate = AndroidScanPipelineStages(context)
        val stages = ControllableStages(delegate)
        val tones = mutableListOf<ToneStatistics>()
        val settings = mutableListOf<ScanEnhancementSettings>()
        stages.enhanceOverride = { source, enhancement, tone ->
            tones += tone
            settings += enhancement
            delegate.enhance(source, enhancement, tone)
        }
        val spec = spec(
            photoUri,
            quad = ScannerTestImages.crop(0.2f, 0.2f, 0.8f, 0.8f),
            origin = QuadOrigin.MANUAL
        )
        val pipeline = ScanPipeline(stages)

        val preview = runBlocking { pipeline.renderPreview(spec) }
        val page = runBlocking { pipeline.renderPage(spec, 2048) }
        try {
            assertEquals("Both renders must enhance exactly once", 2, tones.size)
            assertSame(
                "The preview must reuse the stored statistics object",
                spec.autoTone,
                tones[0]
            )
            assertSame(
                "The export must reuse the stored statistics object",
                spec.autoTone,
                tones[1]
            )
            assertSame(spec.enhancement, settings[0])
            assertSame(spec.enhancement, settings[1])
        } finally {
            preview.recycle()
            page.recycle()
        }
    }

    @Test
    fun unsupportedColorSpacesAreRejectedExplicitly() {
        // A normal sRGB page goes through the same call site.
        val srgbPage = runBlocking { ScanPipeline(context).renderPage(spec(photoUri), 512) }
        try {
            assertFalse(srgbPage.isRecycled)
        } finally {
            srgbPage.recycle()
        }

        val p3 = Bitmap.createBitmap(
            64,
            64,
            Bitmap.Config.ARGB_8888,
            true,
            ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        )
        val stages = ControllableStages(AndroidScanPipelineStages(context))
        stages.decodeOverride = { _, _ -> p3 }

        val error = assertThrows(ScanPipelineException::class.java) {
            runBlocking { ScanPipeline(stages).renderPage(spec(photoUri), 512) }
        }
        assertEquals(ScanPipelineFailure.UNSUPPORTED_COLOR_SPACE, error.failure)
        assertEquals(ScanPipelineStage.ENHANCE, error.stage)
        assertTrue("The rejected source must be released", p3.isRecycled)
    }

    @Test
    fun everyEnhancementModeProducesAnOpaquePage() {
        for (mode in EnhancementMode.entries) {
            val page = runBlocking {
                ScanPipeline(context).renderPage(
                    spec(
                        photoUri,
                        quad = ScannerTestImages.crop(0.2f, 0.2f, 0.8f, 0.8f),
                        origin = QuadOrigin.MANUAL,
                        enhancement = ScanEnhancementSettings(mode = mode)
                    ),
                    512
                )
            }
            try {
                assertFalse("$mode must produce an opaque page", page.hasAlpha())
                val pixels = page.pixels()
                for (pixel in pixels) {
                    assertEquals("$mode has a translucent pixel", 255, android.graphics.Color.alpha(pixel))
                }
            } finally {
                page.recycle()
            }
        }
    }

    @Test
    fun aBinarizationFallbackIsReportedAsAWarning() {
        val detection = runBlocking {
            ScanPipeline(context).detectAndPreview(
                imageId = 5L,
                uri = photoUri,
                enhancement = ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
            )
        }
        try {
            val report = detection.enhancementReport
            val fellBack = report.requestedMode != report.appliedMode
            assertEquals(
                "The warning list must describe the report exactly",
                fellBack,
                detection.warnings.contains(ScanWarning.BINARIZATION_FELL_BACK_TO_GRAYSCALE)
            )
        } finally {
            detection.thumbnail.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Tone recomputation
    // ------------------------------------------------------------------

    @Test
    fun autoToneIsOnlyRecomputedForANewGeometry() {
        val uri = ScannerTestImages.writeImage(
            context,
            ScannerTestImages.documentPhoto(1200, 900),
            "s3-recompute.png"
        )
        val pipeline = ScanPipeline(context)
        val spec = spec(uri)

        val unchanged = runBlocking { pipeline.recomputeAutoTone(spec) }
        assertSame("An unchanged quad must not trigger any work", spec, unchanged)

        val newQuad = ScannerTestImages.crop(0.1f, 0.1f, 0.9f, 0.9f)
        val updated = runBlocking { pipeline.recomputeAutoTone(spec, newQuad) }
        assertNotEquals("A new geometry must produce a new spec", spec, updated)
        assertEquals(QuadOrigin.MANUAL, updated.quadOrigin)
        assertEquals(newQuad.corners, updated.quad.corners)
        assertNotEquals(
            "The statistics must be re-measured",
            spec.autoTone,
            updated.autoTone
        )
        val rectified = PerspectiveGeometry.outputSizeFor(
            quad = newQuad,
            sourceWidthPx = 1200,
            sourceHeightPx = 900,
            maxOutputEdgePx = SCAN_MAX_EDGE_PX
        )
        assertEquals(
            "The statistics must be measured on the rectified page",
            rectified.width * rectified.height,
            updated.autoTone.pixelCount
        )
        // The original spec is untouched.
        assertTrue(ScanPageSpec.isFullFrame(spec.quad))
        assertEquals(QuadOrigin.FULL_FRAME, spec.quadOrigin)
        assertEquals(ScannerTestImages.STORED_TONE, spec.autoTone)
    }

    // ------------------------------------------------------------------
    // Full-frame statistics
    // ------------------------------------------------------------------

    @Test
    fun fullFrameRecomputeMeasuresTheCompleteLandscapeImage() {
        assertFullFrameStatistics(width = 1200, height = 900)
    }

    @Test
    fun fullFrameRecomputeMeasuresTheCompletePortraitImage() {
        assertFullFrameStatistics(width = 900, height = 1200)
    }

    @Test
    fun fullFrameRecomputeMeasuresTheCompleteSquareImage() {
        assertFullFrameStatistics(width = 1000, height = 1000)
    }

    /**
     * Verifies the real production path, not a fake:
     *
     * `ScanPipeline.recomputeAutoTone(spec, FULL_FRAME_QUAD)`
     * -> real decode -> real full-frame PerspectiveTransformer -> real AutoTone.
     *
     * The seed spec deliberately uses the same 0.1..0.9 quad as S4's private
     * seed. The image has a dark border and a lighter striped interior, so the
     * full-image statistics differ materially from the central 0.1..0.9 crop.
     */
    private fun assertFullFrameStatistics(width: Int, height: Int) {
        val source = framedImage(width, height)
        val uri = ScannerTestImages.writeImage(
            context,
            source,
            "s3-full-frame-${width}x$height.png"
        )
        source.recycle()

        val decoded = ImagePreprocessor(context, SCAN_MAX_EDGE_PX).process(uri).bitmap
        try {
            val directFull = statisticsOf(decoded)
            val seedQuad = ScannerTestImages.crop(0.1f, 0.1f, 0.9f, 0.9f)
            val seedTone = ToneStatistics(
                pixelCount = 1,
                meanLuma = 0f,
                stdDevLuma = 0f,
                paperLevel = 255,
                inkLevel = 0
            )
            val input = ScanPageSpec(
                imageId = 1L,
                uri = uri,
                quad = seedQuad,
                quadOrigin = QuadOrigin.MANUAL,
                confidence = null,
                reviewConfirmed = false,
                enhancement = ScanEnhancementSettings.DEFAULT,
                quarterTurns = 0,
                autoTone = seedTone
            )

            val updated = runBlocking {
                ScanPipeline(context).recomputeAutoTone(
                    input,
                    ScanPageSpec.FULL_FRAME_QUAD
                )
            }

            val cropBitmap = runBlocking {
                PerspectiveTransformer(SCAN_MAX_EDGE_PX)
                    .transformAsync(decoded, seedQuad)
            }
            val directCrop = try {
                statisticsOf(cropBitmap)
            } finally {
                cropBitmap.recycle()
            }

            assertEquals(
                "The recomputed page must be the complete image",
                ScanPageSpec.FULL_FRAME_QUAD.corners,
                updated.quad.corners
            )
            assertEquals(QuadOrigin.FULL_FRAME, updated.quadOrigin)
            assertEquals(
                "The statistics must cover the complete decoded image",
                decoded.width * decoded.height,
                updated.autoTone.pixelCount
            )
            assertNotEquals(
                "The sentinel seed statistics must not survive",
                seedTone,
                updated.autoTone
            )

            val meanError = abs(updated.autoTone.meanLuma - directFull.meanLuma)
            val stdError = abs(updated.autoTone.stdDevLuma - directFull.stdDevLuma)
            val paperError = abs(updated.autoTone.paperLevel - directFull.paperLevel).toFloat()
            val inkError = abs(updated.autoTone.inkLevel - directFull.inkLevel).toFloat()
            val cropMeanDelta = abs(updated.autoTone.meanLuma - directCrop.meanLuma)

            println(
                "FULLFRAME ${width}x${height} pixels=${updated.autoTone.pixelCount} " +
                    "pipeline=$updated.autoTone directFull=$directFull " +
                    "directCrop=$directCrop meanErr=$meanError stdErr=$stdError " +
                    "paperErr=$paperError inkErr=$inkError cropMeanDelta=$cropMeanDelta"
            )

            assertTrue(
                "Full-frame mean must match the direct full-image measurement " +
                    "(error $meanError)",
                meanError <= MAX_FULL_FRAME_STATISTICS_ERROR
            )
            assertTrue(
                "Full-frame std dev must match the direct full-image measurement " +
                    "(error $stdError)",
                stdError <= MAX_FULL_FRAME_STATISTICS_ERROR
            )
            assertTrue(
                "Full-frame paper level must match the direct full-image measurement " +
                    "(error $paperError)",
                paperError <= MAX_FULL_FRAME_STATISTICS_ERROR
            )
            assertTrue(
                "Full-frame ink level must match the direct full-image measurement " +
                    "(error $inkError)",
                inkError <= MAX_FULL_FRAME_STATISTICS_ERROR
            )
            assertTrue(
                "Full-frame statistics must come from the whole image, not the " +
                    "0.1..0.9 seed crop (mean delta $cropMeanDelta)",
                cropMeanDelta > 20f
            )

            // The input spec is immutable and must not be mutated by the call.
            assertEquals(seedQuad.corners, input.quad.corners)
            assertEquals(QuadOrigin.MANUAL, input.quadOrigin)
            assertEquals(seedTone, input.autoTone)
        } finally {
            decoded.recycle()
        }
    }

    /**
     * Dark border + lighter striped interior.
     *
     * The central 0.1..0.9 crop is almost entirely the light interior, while the
     * full image is roughly one third dark border, so full-image and crop
     * statistics cannot be confused.
     */
    private fun framedImage(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(40, 40, 40))

        val insetX = (width / 10).coerceAtLeast(1)
        val insetY = (height / 10).coerceAtLeast(1)
        canvas.drawRect(
            insetX.toFloat(),
            insetY.toFloat(),
            (width - insetX).toFloat(),
            (height - insetY).toFloat(),
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(220, 220, 220) }
        )

        // Make the interior non-uniform too; a single flat inner color would
        // only prove that the dark border was included, not that the crop and
        // full image have genuinely different distributions.
        val stripe = Paint().apply { color = Color.rgb(60, 60, 60) }
        val stripeHeight = (height * 0.012f).coerceAtLeast(1f)
        var y = insetY + height * 0.12f
        while (y < height - insetY - height * 0.12f) {
            canvas.drawRect(
                width * 0.25f,
                y,
                width * 0.75f,
                y + stripeHeight,
                stripe
            )
            y += height * 0.16f
        }
        return bitmap
    }

    private fun statisticsOf(bitmap: Bitmap): ToneStatistics {
        val width = bitmap.width
        val height = bitmap.height
        val argb = IntArray(width * height)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        return AutoTone.analyzeArgb(
            argb,
            width,
            height,
            ScanEnhancementSettings.DEFAULT.autoTone
        ).statistics
    }

    private fun spec(
        uri: Uri,
        quad: ScanQuad = ScanPageSpec.FULL_FRAME_QUAD,
        origin: QuadOrigin = QuadOrigin.FULL_FRAME,
        confidence: DetectionConfidence? = null,
        quarterTurns: Int = 0,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT,
        autoTone: ToneStatistics = ScannerTestImages.STORED_TONE
    ): ScanPageSpec = ScanPageSpec(
        imageId = 1L,
        uri = uri,
        quad = quad,
        quadOrigin = origin,
        confidence = confidence,
        reviewConfirmed = false,
        enhancement = enhancement,
        quarterTurns = quarterTurns,
        autoTone = autoTone
    )

    private companion object {
        /**
         * Maximum acceptable difference between the full-frame recompute path
         * (which still goes through an identity-sized PerspectiveTransformer)
         * and a direct measurement of the decoded bitmap.
         *
         * Only filtering/anti-aliasing at the image border can differ; 2 luma
         * levels is the acceptance ceiling. If this is exceeded, the full-frame
         * pipeline should get a dedicated direct-measurement entry point.
         */
        const val MAX_FULL_FRAME_STATISTICS_ERROR = 2f
    }
}
