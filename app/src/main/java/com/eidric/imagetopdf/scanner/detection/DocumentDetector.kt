package com.eidric.imagetopdf.scanner.detection

import androidx.core.graphics.scale
import android.graphics.Bitmap
import android.os.Looper
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Raised when a bitmap cannot be analysed for a document outline. */
class DocumentDetectionException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Android entry point for automatic document detection.
 *
 * The detector never looks at the full-resolution pixels:
 *
 * 1. the bitmap is downscaled so that its long edge is at most
 *    [maxAnalysisEdgePx] (default 1024) with a filtered bitmap scale,
 * 2. ARGB pixels are converted to luminance once,
 * 3. the pure Kotlin [DocumentGeometryDetector] performs edge extraction,
 *    candidate search and scoring.
 *
 * The returned quad is normalized to the **analysis** image and also applies to
 * the source image, because the scale factor is uniform. [DocumentDetectionResult.quadInSourcePixels]
 * maps it to the full-resolution bitmap for the perspective step.
 *
 * Threading: [detect] must be called from a background thread and enforces this;
 * [detectAsync] dispatches to [Dispatchers.Default].
 *
 * Ownership: the source bitmap is neither modified nor recycled. All temporary
 * analysis bitmaps and pixel arrays are released before the method returns.
 */
class DocumentDetector(
    private val maxAnalysisEdgePx: Int = AnalysisImageSize.DEFAULT_MAX_EDGE_PX,
    private val geometryDetector: DocumentGeometryDetector = DocumentGeometryDetector()
) {

    init {
        require(maxAnalysisEdgePx >= MIN_ANALYSIS_EDGE_PX) {
            "Maximum analysis edge must be at least $MIN_ANALYSIS_EDGE_PX, " +
                "was $maxAnalysisEdgePx."
        }
    }

    /**
     * Detects the document outline in [bitmap].
     *
     * The bitmap must already have its EXIF orientation applied; the scanner
     * coordinate contract is defined on the pixels as supplied. The existing PDF
     * pipeline's EXIF handling is intentionally not refactored in this prototype.
     */
    fun detect(bitmap: Bitmap): DocumentDetectionResult {
        check(!isMainThread()) {
            "Document detection must not run on the main thread. Use detectAsync()."
        }
        if (bitmap.isRecycled) {
            throw DocumentDetectionException("The bitmap has already been recycled.")
        }
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            throw DocumentDetectionException(
                "The bitmap has invalid dimensions ${bitmap.width}x${bitmap.height}."
            )
        }

        val analysisSize = AnalysisImageSize.forImage(
            width = bitmap.width,
            height = bitmap.height,
            maxEdgePx = maxAnalysisEdgePx
        )
        var analysisBitmap: Bitmap? = null
        try {
            val scaled = if (analysisSize.width == bitmap.width &&
                analysisSize.height == bitmap.height
            ) {
                // Never recycle a bitmap we did not create.
                bitmap
            } else {
                bitmap.scale(analysisSize.width, analysisSize.height, true)
            }
            analysisBitmap = scaled
            val grayImage = toGrayImage(scaled)
            return geometryDetector.detect(
                image = grayImage,
                sourceWidth = bitmap.width,
                sourceHeight = bitmap.height
            )
        } catch (e: OutOfMemoryError) {
            throw DocumentDetectionException(
                "Not enough memory to analyse a ${bitmap.width}x${bitmap.height} image.",
                e
            )
        } catch (e: IllegalArgumentException) {
            throw DocumentDetectionException(
                "The bitmap could not be analysed (invalid image data).",
                e
            )
        } finally {
            if (analysisBitmap !== bitmap &&
                analysisBitmap != null &&
                !analysisBitmap.isRecycled
            ) {
                analysisBitmap.recycle()
            }
        }
    }

    /** Suspending, background-dispatched variant of [detect]. */
    suspend fun detectAsync(bitmap: Bitmap): DocumentDetectionResult =
        withContext(Dispatchers.Default) { detect(bitmap) }

    /**
     * Converts one analysis bitmap into luminance. Keeping the ARGB array in a
     * separate function makes it unreachable before edge extraction starts, so
     * it can be collected while the gradient buffers are allocated.
     */
    private fun toGrayImage(bitmap: Bitmap): GrayImage {
        val width = bitmap.width
        val height = bitmap.height
        val argb = IntArray(width * height)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        return GrayImage.fromArgb(width, height, argb)
    }

    private fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private companion object {
        /** A smaller analysis image cannot contain a usable document outline. */
        const val MIN_ANALYSIS_EDGE_PX = 64
    }
}
