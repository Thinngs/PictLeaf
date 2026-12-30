package com.eidric.imagetopdf.scanner.processing

import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import com.eidric.imagetopdf.pdf.ImagePreprocessor
import com.eidric.imagetopdf.scanner.detection.AnalysisImageSize
import com.eidric.imagetopdf.scanner.detection.DocumentDetector
import com.eidric.imagetopdf.scanner.enhancement.AutoTone
import com.eidric.imagetopdf.scanner.enhancement.AutoToneParams
import com.eidric.imagetopdf.scanner.enhancement.EnhancedPage
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.EnhancementReport
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancer
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.transform.PerspectiveTransformer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * The seven Android operations [ScanPipeline] is built from.
 *
 * The pipeline itself only owns geometry, ordering, resolution limits and bitmap
 * ownership; everything that needs a Bitmap or a Context sits behind this seam.
 * That keeps the ownership and failure rules testable with fake stages (a stage
 * that returns the bitmap it was given, a stage that throws after allocating, a
 * stage that fails with [OutOfMemoryError]) without mocking Android classes.
 *
 * Contract for every implementation:
 *
 * - a stage never modifies the bitmap it is given,
 * - a stage may return the *same* bitmap when it decides nothing has to change
 *   (`rotate(0)`, `scale` of an image that is already small enough); the
 *   pipeline then keeps ownership where it is,
 * - a stage that allocates a bitmap and fails before returning it must recycle
 *   that bitmap; the pipeline never sees it,
 * - a stage never recycles its input.
 */
internal interface ScanPipelineStages {

    /** Decodes [uri], applies EXIF orientation, composites on white and caps the long edge. */
    suspend fun decode(uri: Uri, maxEdgePx: Int): Bitmap

    /** Detects the document outline on the unenhanced, EXIF-corrected image. */
    suspend fun detect(source: Bitmap): DocumentDetectionResult

    /** Rectifies the crop [quad]; the long edge of the result is capped at [maxOutputEdgePx]. */
    suspend fun transform(source: Bitmap, quad: ScanQuad, maxOutputEdgePx: Int): Bitmap

    /** Measures the automatic tone statistics of the rectified page, once. */
    suspend fun measureTone(source: Bitmap, params: AutoToneParams): ToneStatistics

    /** Enhances the rectified page with the given settings and stored statistics. */
    suspend fun enhance(
        source: Bitmap,
        settings: ScanEnhancementSettings,
        tone: ToneStatistics
    ): EnhancedPage

    /** Rotates clockwise by `quarterTurns * 90` degrees; identity for 0. */
    fun rotate(source: Bitmap, quarterTurns: Int): Bitmap

    /** Scales down so the long edge is at most [maxEdgePx]; identity when already smaller. */
    fun scale(source: Bitmap, maxEdgePx: Int): Bitmap
}

/**
 * Production implementation: delegates to the existing S1/S2 components.
 *
 * Nothing here reimplements an algorithm. Decoding is [ImagePreprocessor],
 * detection is [DocumentDetector], rectification is [PerspectiveTransformer],
 * tone measurement is [AutoTone] and enhancement is [ScanEnhancer].
 */
internal class AndroidScanPipelineStages(
    context: Context,
    private val detector: DocumentDetector = DocumentDetector(),
    private val enhancer: ScanEnhancer = ScanEnhancer(SCAN_MAX_EDGE_PX)
) : ScanPipelineStages {

    private val appContext: Context = context.applicationContext ?: context

    override suspend fun decode(uri: Uri, maxEdgePx: Int): Bitmap =
        dispatchBitmap(Dispatchers.IO, { it }) {
            ImagePreprocessor(appContext, maxEdgePx).process(uri).bitmap
        }

    override suspend fun detect(source: Bitmap): DocumentDetectionResult =
        detector.detectAsync(source)

    override suspend fun transform(
        source: Bitmap,
        quad: ScanQuad,
        maxOutputEdgePx: Int
    ): Bitmap =
        // The transformer takes its output limit at construction time; it is
        // stateless, so creating one per call is free.
        PerspectiveTransformer(maxOutputEdgePx).transformAsync(source, quad)

    override suspend fun measureTone(source: Bitmap, params: AutoToneParams): ToneStatistics =
        withContext(Dispatchers.Default) {
            val width = source.width
            AutoTone.measureStrips(width, source.height, params) { buffer, y, count ->
                ensureActive()
                source.getPixels(buffer, 0, width, 0, y, width, count)
            }
        }

    override suspend fun enhance(
        source: Bitmap,
        settings: ScanEnhancementSettings,
        tone: ToneStatistics
    ): EnhancedPage {
        // The pipeline already owns an opaque software page. Returning it is
        // safe under the same aliasing contract as rotate(0) and scale().
        if (settings.mode == EnhancementMode.ORIGINAL && !source.hasAlpha() &&
            source.config == Bitmap.Config.ARGB_8888 && source.colorSpace?.isSrgb == true &&
            maxOf(source.width, source.height) <= SCAN_MAX_EDGE_PX
        ) {
            return EnhancedPage(
                source,
                EnhancementReport(
                    requestedMode = settings.mode,
                    appliedMode = settings.mode,
                    tone = tone,
                    noiseSigma = Float.NaN,
                    paperChroma = Float.NaN,
                    binary = null
                )
            )
        }
        return enhancer.enhanceAsync(source, settings, tone)
    }

    override fun rotate(source: Bitmap, quarterTurns: Int): Bitmap {
        if (quarterTurns == 0) return source
        require(quarterTurns in 1..3) { "Quarter turns must be in 0..3, were $quarterTurns." }

        val matrix = Matrix().apply { postRotate(90f * quarterTurns) }
        val bounds = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
        matrix.mapRect(bounds)
        matrix.postTranslate(-bounds.left, -bounds.top)

        val width = bounds.width().roundToInt().coerceAtLeast(1)
        val height = bounds.height().roundToInt().coerceAtLeast(1)
        val output = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var success = false
        try {
            output.setDensity(source.density)
            val canvas = Canvas(output)
            // The page is opaque; painting white first keeps the (filtered) edge
            // pixels opaque instead of letting a transparent fringe appear.
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
            output.setHasAlpha(false)
            success = true
            return output
        } finally {
            if (!success) output.recycle()
        }
    }

    override fun scale(source: Bitmap, maxEdgePx: Int): Bitmap {
        val target = AnalysisImageSize.forImage(
            width = source.width,
            height = source.height,
            maxEdgePx = maxEdgePx
        )
        if (target.width == source.width && target.height == source.height) {
            return source
        }
        val scaled = source.scale(target.width, target.height, true)
        if (scaled !== source) {
            scaled.setDensity(source.density)
            // The source is already opaque, so this is a description, not a wish.
            scaled.setHasAlpha(false)
        }
        return scaled
    }
}

/**
 * withContext can discard a completed result when dispatching back to a
 * cancelled caller. Retain ownership across that last suspension point.
 */
internal suspend fun <T> dispatchBitmap(
    dispatcher: CoroutineDispatcher,
    bitmapOf: (T) -> Bitmap,
    produce: suspend CoroutineScope.() -> T
): T {
    var pending: Bitmap? = null
    try {
        val result = withContext(dispatcher) {
            produce().also { pending = bitmapOf(it) }
        }
        pending = null
        return result
    } finally {
        pending?.recycle()
    }
}
