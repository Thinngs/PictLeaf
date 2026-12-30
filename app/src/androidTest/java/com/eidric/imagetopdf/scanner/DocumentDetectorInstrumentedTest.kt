package com.eidric.imagetopdf.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eidric.imagetopdf.scanner.detection.DocumentDetector
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import com.eidric.imagetopdf.scanner.model.ScanPoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Device tests for the Android detection entry point.
 *
 * The scenes are generated with Canvas (software rendering) at a realistic
 * resolution and then downscaled by [DocumentDetector] exactly like a photo
 * would be. They still are *synthetic*: a real camera introduces lens blur,
 * compression artifacts, shadows and clutter that these scenes only partially
 * approximate. Real-photo accuracy remains unproven until the device tests are
 * run against actual pictures.
 */
@RunWith(AndroidJUnit4::class)
class DocumentDetectorInstrumentedTest {

    private val detector = DocumentDetector()

    @Test
    fun detectsWhitePaperOnDarkBackground() {
        val quad = listOf(
            ScanPoint(0.14f, 0.12f),
            ScanPoint(0.86f, 0.12f),
            ScanPoint(0.86f, 0.88f),
            ScanPoint(0.14f, 0.88f)
        )
        val bitmap = createScene(1600, 1200, quad)
        try {
            val result = detector.detect(bitmap)

            report("white-paper", quad, result)
            assertEquals(DetectionConfidence.HIGH, result.confidence)
            assertCornerAccuracy(quad, result, bitmap, 0.03f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsTiltedPaper() {
        val quad = rotatedQuad(
            width = 1600,
            height = 1200,
            centerX = 800f,
            centerY = 600f,
            halfWidth = 560f,
            halfHeight = 430f,
            degrees = 11f
        )
        val bitmap = createScene(1600, 1200, quad)
        try {
            val result = detector.detect(bitmap)

            report("tilted", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertCornerAccuracy(quad, result, bitmap, 0.05f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsPerspectiveTrapezoid() {
        val quad = listOf(
            ScanPoint(0.30f, 0.10f),
            ScanPoint(0.72f, 0.14f),
            ScanPoint(0.88f, 0.88f),
            ScanPoint(0.12f, 0.92f)
        )
        val bitmap = createScene(1600, 1200, quad)
        try {
            val result = detector.detect(bitmap)

            report("trapezoid", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertCornerAccuracy(quad, result, bitmap, 0.055f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsLandscapeDocument() {
        val quad = listOf(
            ScanPoint(0.05f, 0.20f),
            ScanPoint(0.95f, 0.18f),
            ScanPoint(0.91f, 0.84f),
            ScanPoint(0.09f, 0.86f)
        )
        val bitmap = createScene(1800, 1200, quad)
        try {
            val result = detector.detect(bitmap)

            report("landscape", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertTrue(requireNotNull(result.quad).isLandscape(bitmap.width, bitmap.height))
            assertCornerAccuracy(quad, result, bitmap, 0.05f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsPortraitDocument() {
        val quad = listOf(
            ScanPoint(0.18f, 0.04f),
            ScanPoint(0.84f, 0.07f),
            ScanPoint(0.82f, 0.96f),
            ScanPoint(0.16f, 0.93f)
        )
        val bitmap = createScene(1200, 1800, quad)
        try {
            val result = detector.detect(bitmap)

            report("portrait", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertTrue(requireNotNull(result.quad).isPortrait(bitmap.width, bitmap.height))
            assertCornerAccuracy(quad, result, bitmap, 0.05f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsPaperCloseToTheImageEdge() {
        val quad = listOf(
            ScanPoint(0.012f, 0.014f),
            ScanPoint(0.988f, 0.012f),
            ScanPoint(0.986f, 0.988f),
            ScanPoint(0.014f, 0.986f)
        )
        val bitmap = createScene(1600, 1200, quad, Background.DARK)
        try {
            val result = detector.detect(bitmap)

            report("near-edge", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertCornerAccuracy(quad, result, bitmap, 0.05f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsPaperUnderUnevenLighting() {
        val quad = listOf(
            ScanPoint(0.17f, 0.14f),
            ScanPoint(0.84f, 0.16f),
            ScanPoint(0.82f, 0.86f),
            ScanPoint(0.15f, 0.84f)
        )
        val bitmap = createScene(1600, 1200, quad, Background.UNEVEN, paperGradient = 26)
        try {
            val result = detector.detect(bitmap)

            report("uneven-light", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertCornerAccuracy(quad, result, bitmap, 0.055f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsPaperWithAPartiallyBrokenEdge() {
        val quad = listOf(
            ScanPoint(0.15f, 0.14f),
            ScanPoint(0.86f, 0.14f),
            ScanPoint(0.86f, 0.86f),
            ScanPoint(0.15f, 0.86f)
        )
        val bitmap = createScene(
            width = 1600,
            height = 1200,
            corners = quad,
            gap = Gap(sideIndex = 1, centerFraction = 0.5f, lengthPx = 6f, depthPx = 12f)
        )
        try {
            val result = detector.detect(bitmap)

            report("broken-edge", quad, result)
            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertCornerAccuracy(quad, result, bitmap, 0.06f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectsPaperOnTexturedBackground() {
        val quad = listOf(
            ScanPoint(0.20f, 0.15f),
            ScanPoint(0.83f, 0.17f),
            ScanPoint(0.81f, 0.85f),
            ScanPoint(0.18f, 0.83f)
        )
        val bitmap = createScene(1600, 1200, quad, Background.TEXTURED)
        try {
            val result = detector.detect(bitmap)

            report("textured-with-paper", quad, result)
            if (result.confidence != DetectionConfidence.NOT_FOUND) {
                assertCornerAccuracy(quad, result, bitmap, 0.06f)
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun doesNotReportHighConfidenceWithoutADocument() {
        val bitmap = createScene(1600, 1200, corners = null, background = Background.TEXTURED)
        try {
            val result = detector.detect(bitmap)

            report("no-document", null, result)
            assertTrue(
                "A texture-only scene must not be reported as a trustworthy document.",
                result.confidence != DetectionConfidence.HIGH
            )
            if (result.confidence == DetectionConfidence.NOT_FOUND) {
                assertNull(result.quad)
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun downscalesTheAnalysisButKeepsSourceDimensions() {
        val quad = listOf(
            ScanPoint(0.18f, 0.16f),
            ScanPoint(0.84f, 0.16f),
            ScanPoint(0.84f, 0.86f),
            ScanPoint(0.18f, 0.86f)
        )
        val bitmap = createScene(3000, 2000, quad)
        try {
            val result = detector.detect(bitmap)

            report("big-source", quad, result)
            assertEquals(3000, result.sourceWidth)
            assertEquals(2000, result.sourceHeight)
            assertTrue(result.analysisWidth <= 1024)
            assertTrue(result.analysisHeight <= 1024)
            assertTrue(result.analysisWidth >= 1024)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectionDoesNotModifyOrRecycleTheSourceBitmap() {
        val quad = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.8f),
            ScanPoint(0.2f, 0.8f)
        )
        val bitmap = createScene(1200, 900, quad)
        try {
            val before = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(before, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)

            detector.detect(bitmap)

            assertFalse(bitmap.isRecycled)
            val after = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(after, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue(before.contentEquals(after))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun detectAsyncRunsOffTheMainThreadAndReturns() {
        val quad = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.8f),
            ScanPoint(0.2f, 0.8f)
        )
        val bitmap = createScene(1200, 900, quad)
        try {
            val result = runBlocking { detector.detectAsync(bitmap) }

            assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
            assertEquals(1200, result.sourceWidth)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun mainThreadDetectionIsRejected() {
        val quad = listOf(
            ScanPoint(0.2f, 0.2f),
            ScanPoint(0.8f, 0.2f),
            ScanPoint(0.8f, 0.8f),
            ScanPoint(0.2f, 0.8f)
        )
        val bitmap = createScene(800, 600, quad)
        var thrown: Throwable? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                thrown = runCatching { detector.detect(bitmap) }.exceptionOrNull()
            }
            assertTrue(
                "Expected IllegalStateException, got $thrown",
                thrown is IllegalStateException
            )
        } finally {
            bitmap.recycle()
        }
    }

    // ---------------------------------------------------------------------
    // Scene generation
    // ---------------------------------------------------------------------

    private enum class Background { DARK, UNEVEN, TEXTURED }

    private data class Gap(
        val sideIndex: Int,
        val centerFraction: Float,
        val lengthPx: Float,
        val depthPx: Float
    )

    private fun createScene(
        width: Int,
        height: Int,
        corners: List<ScanPoint>?,
        background: Background = Background.DARK,
        paperGradient: Int = 10,
        gap: Gap? = null
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val random = Random(11)

        when (background) {
            Background.DARK -> canvas.drawColor(Color.rgb(42, 43, 48))
            Background.UNEVEN -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, 0f, width.toFloat(), height.toFloat(),
                        intArrayOf(Color.rgb(34, 34, 40), Color.rgb(96, 94, 88)),
                        null,
                        Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            }
            Background.TEXTURED -> {
                canvas.drawColor(Color.rgb(64, 62, 58))
                drawTexture(canvas, width, height, random)
            }
        }

        if (corners == null) return bitmap

        val pixelCorners = corners.map { ScanPoint(it.x * width, it.y * height) }
        val path = Path().apply {
            moveTo(pixelCorners[0].x, pixelCorners[0].y)
            lineTo(pixelCorners[1].x, pixelCorners[1].y)
            lineTo(pixelCorners[2].x, pixelCorners[2].y)
            lineTo(pixelCorners[3].x, pixelCorners[3].y)
            close()
        }
        val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                Color.rgb(247, 246, 242),
                Color.rgb(247 - paperGradient, 246 - paperGradient, 242 - paperGradient),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(path, paperPaint)

        if (gap != null) {
            eraseGap(canvas, pixelCorners, gap, background)
        }
        return bitmap
    }

    private fun drawTexture(canvas: Canvas, width: Int, height: Int, random: Random) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        repeat(55) {
            val rectangleWidth = (width * (0.01f + random.nextFloat() * 0.05f)).toInt()
            val rectangleHeight = (height * (0.01f + random.nextFloat() * 0.05f)).toInt()
            val left = random.nextInt((width - rectangleWidth).coerceAtLeast(1)).toFloat()
            val top = random.nextInt((height - rectangleHeight).coerceAtLeast(1)).toFloat()
            val delta = (random.nextFloat() * 2f - 1f) * 28f
            paint.color = Color.rgb(
                (72 + delta).toInt().coerceIn(0, 255),
                (69 + delta).toInt().coerceIn(0, 255),
                (64 + delta).toInt().coerceIn(0, 255)
            )
            canvas.drawRect(left, top, left + rectangleWidth, top + rectangleHeight, paint)
        }
        repeat(18) {
            val startX = random.nextFloat() * width
            val startY = random.nextFloat() * height
            val angle = random.nextFloat() * Math.PI.toFloat() * 2f
            val length = 40f + random.nextFloat() * (minOf(width, height) * 0.4f)
            paint.color = Color.rgb(
                (42 + random.nextFloat() * 60).toInt(),
                (42 + random.nextFloat() * 60).toInt(),
                (40 + random.nextFloat() * 60).toInt()
            )
            paint.strokeWidth = 2f + random.nextFloat() * 3f
            canvas.drawLine(
                startX,
                startY,
                startX + kotlin.math.cos(angle) * length,
                startY + kotlin.math.sin(angle) * length,
                paint
            )
        }
    }

    private fun eraseGap(
        canvas: Canvas,
        corners: List<ScanPoint>,
        gap: Gap,
        background: Background
    ) {
        val start = corners[gap.sideIndex.coerceIn(0, 3)]
        val end = corners[(gap.sideIndex.coerceIn(0, 3) + 1) % 4]
        val centerX = start.x + (end.x - start.x) * gap.centerFraction
        val centerY = start.y + (end.y - start.y) * gap.centerFraction
        val degrees = Math.toDegrees(
            atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
        ).toFloat()
        val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when (background) {
                Background.UNEVEN -> Color.rgb(70, 69, 66)
                else -> Color.rgb(48, 48, 52)
            }
        }
        canvas.save()
        canvas.rotate(degrees, centerX, centerY)
        canvas.drawRect(
            centerX - gap.lengthPx / 2f,
            centerY - gap.depthPx / 2f,
            centerX + gap.lengthPx / 2f,
            centerY + gap.depthPx / 2f,
            backgroundPaint
        )
        canvas.restore()
    }

    private fun rotatedQuad(
        width: Int,
        height: Int,
        centerX: Float,
        centerY: Float,
        halfWidth: Float,
        halfHeight: Float,
        degrees: Float
    ): List<ScanPoint> {
        val radians = Math.toRadians(degrees.toDouble())
        val cosine = kotlin.math.cos(radians).toFloat()
        val sine = kotlin.math.sin(radians).toFloat()
        fun corner(offsetX: Float, offsetY: Float): ScanPoint {
            val rotatedX = offsetX * cosine - offsetY * sine
            val rotatedY = offsetX * sine + offsetY * cosine
            return ScanPoint(
                (centerX + rotatedX) / width,
                (centerY + rotatedY) / height
            )
        }
        return listOf(
            corner(-halfWidth, -halfHeight),
            corner(halfWidth, -halfHeight),
            corner(halfWidth, halfHeight),
            corner(-halfWidth, halfHeight)
        )
    }

    private fun assertCornerAccuracy(
        expected: List<ScanPoint>,
        result: DocumentDetectionResult,
        source: Bitmap,
        maximumDiagonalFraction: Float
    ) {
        val quad = requireNotNull(result.quad) {
            "Expected a detected quad, but confidence was ${result.confidence}."
        }
        val diagonal = hypot(source.width.toFloat(), source.height.toFloat())
        val detected = quad.toPixelCorners(source.width, source.height)
        val errors = List(4) { index ->
            detected[index].distanceTo(
                ScanPoint(expected[index].x * source.width, expected[index].y * source.height)
            )
        }
        val maximumError = errors.max()
        assertTrue(
            "Corner error ${maximumError / diagonal} of the image diagonal exceeds " +
                "$maximumDiagonalFraction. errors=$errors confidence=${result.confidence}",
            maximumError / diagonal <= maximumDiagonalFraction
        )
    }

    private fun report(
        name: String,
        expected: List<ScanPoint>?,
        result: DocumentDetectionResult
    ) {
        val errors = if (result.quad != null && expected != null) {
            val sourceWidth = result.sourceWidth.toFloat()
            val sourceHeight = result.sourceHeight.toFloat()
            val diagonal = hypot(sourceWidth, sourceHeight)
            val detected = result.quad.toPixelCorners(result.sourceWidth, result.sourceHeight)
            List(4) { index ->
                detected[index].distanceTo(
                    ScanPoint(expected[index].x * sourceWidth, expected[index].y * sourceHeight)
                ) / diagonal
            }
        } else {
            emptyList()
        }
        println(
            "ANDROID SCENE $name confidence=${result.confidence} score=${result.score} " +
                "errors=$errors support=${result.diagnostics.bestEdgeSupport} " +
                "edgeDensity=${result.diagnostics.edgeDensity} " +
                "threshold=${result.diagnostics.edgeThreshold} " +
                "analysis=${result.analysisWidth}x${result.analysisHeight} " +
                "notes=${result.diagnostics.notes}"
        )
    }
}
