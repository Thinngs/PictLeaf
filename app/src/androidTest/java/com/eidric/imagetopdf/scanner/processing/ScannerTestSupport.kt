package com.eidric.imagetopdf.scanner.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import com.eidric.imagetopdf.scanner.detection.AnalysisImageSize
import com.eidric.imagetopdf.scanner.enhancement.AutoToneParams
import com.eidric.imagetopdf.scanner.enhancement.EnhancedPage
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.EnhancementReport
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.DetectionDiagnostics
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import java.io.File
import java.io.FileOutputStream

/**
 * Immutable copy of the pixels a test needs from one bitmap handed to
 * [ControllableStages.detect].
 *
 * The pipeline recycles the decoded source as soon as a later stage replaces it,
 * so by the time `detectAndPreview` returns the bitmap in
 * [ControllableStages.detectedSources] may already be recycled and every read on
 * it would throw. The values are therefore sampled while the bitmap is still
 * alive and kept here as plain, immutable values.
 *
 * [redTopRight] and [redTopLeft] are the same checks [isRedDominant] performs,
 * evaluated at the top right and the top left corner of the source.
 */
internal data class DetectedSourceSnapshot(
    val width: Int,
    val height: Int,
    val redTopRight: Boolean,
    val redTopLeft: Boolean
)

/**
 * Shared fixtures for the S3 instrumented tests.
 *
 * The stages remain the production implementation unless a test installs an
 * override, so a test can replace exactly one step (a detector that returns
 * MEDIUM, a transformer that throws) without faking the rest of the pipeline.
 */
internal class ControllableStages(
    private val delegate: ScanPipelineStages
) : ScanPipelineStages {

    var decodeOverride: (suspend (Uri, Int) -> Bitmap)? = null
    var detectOverride: (suspend (Bitmap) -> DocumentDetectionResult)? = null
    var transformOverride: (suspend (Bitmap, ScanQuad, Int) -> Bitmap)? = null
    var measureToneOverride: (suspend (Bitmap, AutoToneParams) -> ToneStatistics)? = null
    var enhanceOverride:
        (suspend (Bitmap, ScanEnhancementSettings, ToneStatistics) -> EnhancedPage)? = null
    var rotateOverride: ((Bitmap, Int) -> Bitmap)? = null
    var scaleOverride: ((Bitmap, Int) -> Bitmap)? = null

    /** Every bitmap handed to [detect], in call order. */
    val detectedSources = mutableListOf<Bitmap>()

    /**
     * The immutable state of every bitmap in [detectedSources], in call order.
     *
     * Sampled before the detector runs, because the pipeline may recycle the
     * bitmap as soon as detection returns. Tests that must assert on the
     * detection input read this instead of the bitmap.
     */
    val detectedSourceSnapshots = mutableListOf<DetectedSourceSnapshot>()

    override suspend fun decode(uri: Uri, maxEdgePx: Int): Bitmap =
        decodeOverride?.invoke(uri, maxEdgePx) ?: delegate.decode(uri, maxEdgePx)

    override suspend fun detect(source: Bitmap): DocumentDetectionResult {
        detectedSources += source
        // Sampled before any detector runs: the pipeline owns `source` and may
        // release it right after this stage, so its pixels must be read now.
        detectedSourceSnapshots += source.snapshotForDetection()
        return detectOverride?.invoke(source) ?: delegate.detect(source)
    }

    override suspend fun transform(
        source: Bitmap,
        quad: ScanQuad,
        maxOutputEdgePx: Int
    ): Bitmap = transformOverride?.invoke(source, quad, maxOutputEdgePx)
        ?: delegate.transform(source, quad, maxOutputEdgePx)

    override suspend fun measureTone(source: Bitmap, params: AutoToneParams): ToneStatistics =
        measureToneOverride?.invoke(source, params) ?: delegate.measureTone(source, params)

    override suspend fun enhance(
        source: Bitmap,
        settings: ScanEnhancementSettings,
        tone: ToneStatistics
    ): EnhancedPage = enhanceOverride?.invoke(source, settings, tone)
        ?: delegate.enhance(source, settings, tone)

    override fun rotate(source: Bitmap, quarterTurns: Int): Bitmap =
        rotateOverride?.invoke(source, quarterTurns) ?: delegate.rotate(source, quarterTurns)

    override fun scale(source: Bitmap, maxEdgePx: Int): Bitmap =
        scaleOverride?.invoke(source, maxEdgePx) ?: delegate.scale(source, maxEdgePx)
}

/** Synthetic images and URIs used by the pipeline tests. */
internal object ScannerTestImages {

    /** The tone statistics stored in a test spec; deliberately not the measured ones. */
    val STORED_TONE: ToneStatistics = ToneStatistics(
        pixelCount = 1_000,
        meanLuma = 180f,
        stdDevLuma = 40f,
        paperLevel = 246,
        inkLevel = 12
    )

    /**
     * A photograph of a white page on a dark table, with printed text lines.
     *
     * This is the scene `DocumentDetectorInstrumentedTest` asserts HIGH confidence
     * on, so the end-to-end test exercises a real detection rather than a fake.
     */
    fun documentPhoto(width: Int, height: Int, withText: Boolean = true): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(38, 40, 45))

        val paper = listOf(
            ScanPoint(0.14f, 0.12f),
            ScanPoint(0.86f, 0.12f),
            ScanPoint(0.86f, 0.88f),
            ScanPoint(0.14f, 0.88f)
        )
        val path = Path().apply {
            moveTo(paper[0].x * width, paper[0].y * height)
            lineTo(paper[1].x * width, paper[1].y * height)
            lineTo(paper[2].x * width, paper[2].y * height)
            lineTo(paper[3].x * width, paper[3].y * height)
            close()
        }
        canvas.drawPath(
            path,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(247, 246, 242) }
        )

        if (!withText) return bitmap

        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 40, 44) }
        val left = 0.22f * width
        val right = 0.78f * width
        val lineHeight = (height * 0.012f).coerceAtLeast(1f)
        var y = 0.20f * height
        while (y < 0.80f * height) {
            canvas.drawRect(left, y, right, y + lineHeight, ink)
            y += lineHeight * 3.5f
        }
        return bitmap
    }

    /**
     * A white page with one saturated red square in the top-left quarter.
     *
     * The marker makes the orientation of every render checkable without relying
     * on the enhancement output being exactly preserved.
     */
    fun markedPage(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(245, 245, 242))
        canvas.drawRect(
            0f,
            0f,
            width * 0.25f,
            height * 0.25f,
            Paint().apply { color = Color.rgb(205, 25, 25) }
        )
        return bitmap
    }

    /** Writes [bitmap] into the app cache and returns a `file://` URI for it. */
    fun writeImage(
        context: Context,
        bitmap: Bitmap,
        name: String,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
        quality: Int = 100
    ): Uri {
        val file = File(context.cacheDir, name)
        FileOutputStream(file).use { stream -> bitmap.compress(format, quality, stream) }
        return Uri.fromFile(file)
    }

    /** A NOT_FOUND result: no quad, never a fabricated one. */
    fun notFound(source: Bitmap): DocumentDetectionResult = detection(
        source = source,
        confidence = DetectionConfidence.NOT_FOUND,
        quad = null,
        score = 0f
    )

    /** A HIGH/MEDIUM result carrying [quad]. */
    fun detection(
        source: Bitmap,
        confidence: DetectionConfidence,
        quad: ScanQuad?,
        score: Float = 0.9f
    ): DocumentDetectionResult = DocumentDetectionResult(
        confidence = confidence,
        quad = quad,
        score = score,
        analysisWidth = minOf(source.width, 1024).coerceAtLeast(1),
        analysisHeight = minOf(source.height, 1024).coerceAtLeast(1),
        sourceWidth = source.width,
        sourceHeight = source.height,
        diagnostics = DetectionDiagnostics()
    )

    /** The canonical crop used by fake detections. */
    fun crop(left: Float, top: Float, right: Float, bottom: Float): ScanQuad = ScanQuad.of(
        ScanPoint(left, top),
        ScanPoint(right, top),
        ScanPoint(right, bottom),
        ScanPoint(left, bottom)
    )

    /** An enhanced page wrapper around a bitmap, with a report matching it. */
    fun enhancedPage(
        bitmap: Bitmap,
        requestedMode: EnhancementMode = EnhancementMode.AUTO_COLOR,
        appliedMode: EnhancementMode = requestedMode,
        tone: ToneStatistics = STORED_TONE
    ): EnhancedPage = EnhancedPage(
        bitmap,
        EnhancementReport(
            requestedMode = requestedMode,
            appliedMode = appliedMode,
            tone = tone,
            noiseSigma = 0f,
            paperChroma = 0f,
            binary = null
        )
    )

    /** What the production stages do: downscale, never upscale, keep the input if it fits. */
    fun scaleToFit(source: Bitmap, maxEdgePx: Int): Bitmap {
        val target = AnalysisImageSize.forImage(source.width, source.height, maxEdgePx)
        if (target.width == source.width && target.height == source.height) return source
        return Bitmap.createScaledBitmap(source, target.width, target.height, true)
    }
}

/** True when the pixel area around ([fx], [fy]) is red dominant. */
internal fun Bitmap.isRedDominant(fx: Float, fy: Float): Boolean {
    val centreX = (fx * width).toInt().coerceIn(0, width - 1)
    val centreY = (fy * height).toInt().coerceIn(0, height - 1)
    var red = 0L
    var green = 0L
    var blue = 0L
    var count = 0
    for (y in (centreY - 2)..(centreY + 2)) {
        if (y !in 0 until height) continue
        for (x in (centreX - 2)..(centreX + 2)) {
            if (x !in 0 until width) continue
            val pixel = getPixel(x, y)
            red += Color.red(pixel)
            green += Color.green(pixel)
            blue += Color.blue(pixel)
            count++
        }
    }
    if (count == 0) return false
    val meanRed = red / count
    val meanGreen = green / count
    val meanBlue = blue / count
    return meanRed > meanGreen + 40 && meanRed > meanBlue + 40
}

/**
 * Copies the size and the orientation marker probes of [this] into an immutable
 * [DetectedSourceSnapshot].
 *
 * The probes are the top right and the top left corner: [ScannerTestImages.markedPage]
 * puts its red square in the top left, so an EXIF rotation by 90 degrees must be
 * visible as "red at the top right, none at the top left".
 */
internal fun Bitmap.snapshotForDetection(): DetectedSourceSnapshot = DetectedSourceSnapshot(
    width = width,
    height = height,
    redTopRight = isRedDominant(0.9f, 0.1f),
    redTopLeft = isRedDominant(0.1f, 0.1f)
)

/** True when the pixel area around ([fx], [fy]) is bright paper. */
internal fun Bitmap.isBright(fx: Float, fy: Float, minimumLevel: Int = 170): Boolean {
    val x = (fx * width).toInt().coerceIn(0, width - 1)
    val y = (fy * height).toInt().coerceIn(0, height - 1)
    val pixel = getPixel(x, y)
    return Color.red(pixel) >= minimumLevel &&
        Color.green(pixel) >= minimumLevel &&
        Color.blue(pixel) >= minimumLevel
}

/** True when the pixel area around ([fx], [fy]) is dark background. */
internal fun Bitmap.isDark(fx: Float, fy: Float, maximumLevel: Int = 90): Boolean {
    val x = (fx * width).toInt().coerceIn(0, width - 1)
    val y = (fy * height).toInt().coerceIn(0, height - 1)
    val pixel = getPixel(x, y)
    return Color.red(pixel) <= maximumLevel &&
        Color.green(pixel) <= maximumLevel &&
        Color.blue(pixel) <= maximumLevel
}

/** All pixels of [bitmap] as an ARGB array. */
internal fun Bitmap.pixels(): IntArray {
    val pixels = IntArray(width * height)
    getPixels(pixels, 0, width, 0, 0, width, height)
    return pixels
}
