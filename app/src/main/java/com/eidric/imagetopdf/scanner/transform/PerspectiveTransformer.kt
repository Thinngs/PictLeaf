package com.eidric.imagetopdf.scanner.transform

import androidx.core.graphics.createBitmap
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Looper
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Raised when a perspective correction cannot be performed safely. */
class PerspectiveTransformException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Rectifies a photographed document with [Matrix.setPolyToPoly] and a Canvas.
 *
 * The implementation deliberately stays on the native graphics API:
 *
 * - the four detected corners are mapped to a rectangle derived from the real
 *   side lengths (no A4 assumption),
 * - the longer output edge is capped at [maxOutputEdgePx] (3000 by default),
 * - the output is drawn on an opaque white background, so bilinear sampling at
 *   the border produces white fringes rather than transparent/black wedges,
 * - the output bitmap is marked opaque so PdfBox-Android does not create an
 *   unnecessary `/SMask` later,
 * - the source bitmap is never modified or recycled; the returned bitmap is
 *   owned by the caller.
 *
 * Density handling: [Canvas.drawBitmap] with a [Matrix] works in raw bitmap
 * pixels and does not apply density scaling, so the geometry is exact. The
 * output's density is nevertheless set explicitly to the source's density so a
 * later display or encoder does not apply an implicit density scale of its own.
 */
class PerspectiveTransformer(
    private val maxOutputEdgePx: Int = PerspectiveGeometry.DEFAULT_MAX_OUTPUT_EDGE_PX
) {

    init {
        require(maxOutputEdgePx >= PerspectiveGeometry.MIN_MAX_OUTPUT_EDGE_PX) {
            "Maximum output edge must be at least " +
                "${PerspectiveGeometry.MIN_MAX_OUTPUT_EDGE_PX}, was $maxOutputEdgePx."
        }
    }

    /**
     * Renders the part of [source] enclosed by [quad] into an upright bitmap.
     *
     * Must be called from a background thread. The returned bitmap is not
     * recycled by this class; the caller must manage its lifetime.
     *
     * @throws PerspectiveTransformException when the source is unusable, the
     * quad is degenerate, or the perspective matrix cannot be built. No partial
     * bitmap is returned in that case.
     */
    fun transform(source: Bitmap, quad: ScanQuad): Bitmap {
        check(!isMainThread()) {
            "Perspective correction must not run on the main thread."
        }
        if (source.isRecycled) {
            throw PerspectiveTransformException("The source bitmap has already been recycled.")
        }
        val sourceWidth = source.width
        val sourceHeight = source.height
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            throw PerspectiveTransformException(
                "The source bitmap has invalid dimensions ${sourceWidth}x$sourceHeight."
            )
        }

        val shortestEdge = PerspectiveGeometry.shortestSourceEdgePx(quad, sourceWidth, sourceHeight)
        if (shortestEdge < PerspectiveGeometry.MIN_SOURCE_EDGE_PX) {
            throw PerspectiveTransformException(
                "The quad has a degenerate source edge of $shortestEdge px."
            )
        }
        val sourceArea = PerspectiveGeometry.sourceAreaPx(quad, sourceWidth, sourceHeight)
        if (sourceArea < PerspectiveGeometry.MIN_SOURCE_AREA_PX) {
            throw PerspectiveTransformException(
                "The quad covers a degenerate source area of $sourceArea px^2."
            )
        }

        val outputSize = PerspectiveGeometry.outputSizeFor(
            quad = quad,
            sourceWidthPx = sourceWidth,
            sourceHeightPx = sourceHeight,
            maxOutputEdgePx = maxOutputEdgePx
        )
        val sourcePoints = PerspectiveGeometry.sourcePointArray(quad, sourceWidth, sourceHeight)
        if (sourcePoints.any { !it.isFinite() }) {
            throw PerspectiveTransformException("The quad produced non-finite source points.")
        }
        val destinationPoints = PerspectiveGeometry.destinationPointArray(outputSize)

        val matrix = Matrix()
        val built = matrix.setPolyToPoly(sourcePoints, 0, destinationPoints, 0, 4)
        if (!built) {
            throw PerspectiveTransformException(
                "Matrix.setPolyToPoly() rejected the quad; the corners are degenerate."
            )
        }
        val matrixValues = FloatArray(9)
        matrix.getValues(matrixValues)
        if (matrixValues.any { !it.isFinite() }) {
            throw PerspectiveTransformException(
                "The perspective matrix contains non-finite values."
            )
        }
        val determinant = matrixValues[0] * matrixValues[4] -
            matrixValues[1] * matrixValues[3]
        if (abs(determinant) < MIN_MATRIX_DETERMINANT) {
            throw PerspectiveTransformException(
                "The perspective matrix is singular (determinant $determinant)."
            )
        }

        return render(source, matrix, outputSize)
    }

    /** Suspending, background-dispatched variant of [transform]. */
    suspend fun transformAsync(source: Bitmap, quad: ScanQuad): Bitmap =
        withContext(Dispatchers.Default) { transform(source, quad) }

    private fun render(
        source: Bitmap,
        matrix: Matrix,
        outputSize: PerspectiveGeometry.OutputSize
    ): Bitmap {
        val output = try {
            createBitmap(
                outputSize.width,
                outputSize.height,
                Bitmap.Config.ARGB_8888
            )
        } catch (e: OutOfMemoryError) {
            throw PerspectiveTransformException(
                "Not enough memory to allocate a ${outputSize.width}x${outputSize.height} page.",
                e
            )
        }

        var success = false
        try {
            output.setDensity(source.density)
            val canvas = Canvas(output)
            // JPEG cannot store alpha. Painting white first guarantees that the
            // filtered border and any uncovered sliver become white instead of
            // transparent black, and keeps every output pixel opaque.
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                isFilterBitmap = true
                isDither = true
            }
            canvas.drawBitmap(source, matrix, paint)
            output.setHasAlpha(false)
            success = true
            return output
        } catch (e: OutOfMemoryError) {
            throw PerspectiveTransformException(
                "Not enough memory to render the corrected page.",
                e
            )
        } finally {
            if (!success) output.recycle()
        }
    }

    private fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private companion object {
        /**
         * A valid document mapping has a determinant far from zero. This is only
         * a sanity check; the source area/edge validation already rejects the
         * overwhelmingly degenerate cases.
         */
        const val MIN_MATRIX_DETERMINANT = 1e-6f
    }
}
