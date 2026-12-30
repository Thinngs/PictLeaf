package com.eidric.imagetopdf.pdf

import androidx.core.graphics.createBitmap
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.eidric.imagetopdf.image.ImageUriAccess
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns one image URI into a bitmap that is ready to be embedded in a PDF page.
 *
 * Processing is intentionally sequential and self-contained:
 * - image bounds are read without allocating pixels,
 * - the bitmap is decoded with a power-of-two sample size close to the target,
 * - EXIF orientation (rotation and mirroring) is baked into the pixels,
 * - the image is scaled so its long edge does not exceed the configured limit,
 * - transparent pixels are composited on white, because JPEG has no alpha.
 *
 * The returned bitmap is owned by the caller and must be recycled.
 */
internal class ImagePreprocessor(
    private val context: Context,
    private val maxImageEdgePx: Int
) {

    init {
        require(maxImageEdgePx > 0) {
            "Maximum image edge must be positive, was $maxImageEdgePx."
        }
    }

    /** A decoded, orientation-corrected and white-composited bitmap. */
    class ProcessedImage(val bitmap: Bitmap) {
        val width: Int get() = bitmap.width
        val height: Int get() = bitmap.height
    }

    fun process(uri: Uri): ProcessedImage {
        // Readability is checked again right before reading, because the grant
        // may have been revoked or the file moved since the image was picked.
        // The check is only a hint: using the content resolver below can still
        // fail and those failures are reported as well.
        if (!ImageUriAccess.isReadable(context, uri)) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "The image is no longer readable (permission revoked, or the file was deleted or moved)."
            )
        }

        val orientation = readOrientation(uri)
        val sourceSize = readSize(uri)
        if (sourceSize.width > MAX_SOURCE_DIMENSION || sourceSize.height > MAX_SOURCE_DIMENSION) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE,
                "The image dimensions are implausibly large (${sourceSize.width}x${sourceSize.height})."
            )
        }

        val targetSize = calculateTargetSize(sourceSize.width, sourceSize.height)
        val sampleSize = calculateSampleSize(
            sourceWidth = sourceSize.width,
            sourceHeight = sourceSize.height,
            targetWidth = targetSize.width,
            targetHeight = targetSize.height
        )

        val decoded = decode(uri, sampleSize)
        // Transfer ownership directly when no orientation, scaling or compositing is needed.
        if (orientation == ExifInterface.ORIENTATION_NORMAL && !decoded.hasAlpha() &&
            decoded.config == Bitmap.Config.ARGB_8888 && decoded.colorSpace?.isSrgb == true &&
            decoded.width == targetSize.width && decoded.height == targetSize.height
        ) {
            return ProcessedImage(decoded)
        }
        var rendered: Bitmap? = null
        try {
            val result = render(decoded, orientation, targetSize.width, targetSize.height)
            rendered = result
            return ProcessedImage(result)
        } finally {
            // The source is no longer needed once the transformed copy exists.
            // render() never returns the source itself, but the identity check
            // keeps this safe if that optimisation is added later.
            if (rendered !== decoded && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private fun readOrientation(uri: Uri): Int {
        val stream = openStream(uri)
        return try {
            stream.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        } catch (e: IOException) {
            // Not every image/container carries EXIF data. Missing metadata is
            // not an export failure; the image is treated as already upright.
            Log.d(TAG, "No usable EXIF orientation; assuming normal orientation.")
            ExifInterface.ORIENTATION_NORMAL
        } catch (e: SecurityException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "Read permission for the image was lost while reading EXIF data.",
                e
            )
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Malformed EXIF data; assuming normal orientation.")
            ExifInterface.ORIENTATION_NORMAL
        } catch (e: OutOfMemoryError) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.OUT_OF_MEMORY,
                "Not enough memory to read the image orientation.",
                e
            )
        }
    }

    private fun readSize(uri: Uri): ImageSize {
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inScaled = false
        }
        val stream = openStream(uri)
        try {
            stream.use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }
        } catch (e: IOException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.DECODE_FAILED,
                "Unable to read the image data.",
                e
            )
        } catch (e: SecurityException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "Read permission for the image was lost while reading its size.",
                e
            )
        } catch (e: IllegalArgumentException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.DECODE_FAILED,
                "The image data is not valid.",
                e
            )
        } catch (e: OutOfMemoryError) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.OUT_OF_MEMORY,
                "Not enough memory to read the image size.",
                e
            )
        }

        if (options.outWidth <= 0 || options.outHeight <= 0) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.DECODE_FAILED,
                "The image format is not supported or the file is corrupt."
            )
        }
        return ImageSize(options.outWidth, options.outHeight)
    }

    private fun decode(uri: Uri, sampleSize: Int): Bitmap {
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val bitmap = try {
            val stream = openStream(uri)
            stream.use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }
        } catch (e: ImageProcessingException) {
            throw e
        } catch (e: IOException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.DECODE_FAILED,
                "Unable to read the image data.",
                e
            )
        } catch (e: SecurityException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "Read permission for the image was lost while decoding it.",
                e
            )
        } catch (e: IllegalArgumentException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.DECODE_FAILED,
                "The image data is not valid.",
                e
            )
        } catch (e: OutOfMemoryError) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.OUT_OF_MEMORY,
                "Not enough memory to decode the image.",
                e
            )
        }

        return bitmap ?: throw ImageProcessingException(
            PdfExportException.PageFailureReason.DECODE_FAILED,
            "The image format is not supported by this device or the file is corrupt."
        )
    }

    /**
     * Scale factor that bounds the long edge without ever upscaling the source.
     */
    private fun calculateTargetSize(width: Int, height: Int): ImageSize {
        val longEdge = max(width, height)
        if (longEdge <= maxImageEdgePx) {
            return ImageSize(width, height)
        }
        val scale = maxImageEdgePx.toDouble() / longEdge.toDouble()
        return ImageSize(
            max(1, (width * scale).roundToInt()),
            max(1, (height * scale).roundToInt())
        )
    }

    /**
     * Picks a power-of-two sample size so that decoding does not allocate a
     * full-resolution bitmap first.
     *
     * The first loop keeps the decoded bitmap at or above the target size, which
     * preserves detail. The second loop caps the decode allocation for very large
     * images; those may be sampled slightly below the target and scaled back up,
     * which is still far cheaper than decoding the original resolution.
     */
    private fun calculateSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Int {
        var sampleSize = 1
        while (sampleSize < MAX_SAMPLE_SIZE &&
            sourceWidth / (sampleSize * 2L) >= targetWidth &&
            sourceHeight / (sampleSize * 2L) >= targetHeight
        ) {
            sampleSize *= 2
        }
        while (sampleSize < MAX_SAMPLE_SIZE &&
            estimatedDecodedBytes(sourceWidth, sourceHeight, sampleSize) > MAX_DECODE_BYTES
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun estimatedDecodedBytes(width: Int, height: Int, sampleSize: Int): Long {
        val sampledWidth = max(1L, width.toLong() / sampleSize)
        val sampledHeight = max(1L, height.toLong() / sampleSize)
        return sampledWidth * sampledHeight * BYTES_PER_PIXEL
    }

    /**
     * Applies EXIF rotation/mirroring and scales the image into [targetWidth] x
     * [targetHeight], compositing it on a white background in one pass.
     *
     * The output is always a new bitmap; the source is left untouched.
     */
    private fun render(
        source: Bitmap,
        orientation: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val dimensionsSwapped = orientationSwapsDimensions(orientation)
        val outputWidth = if (dimensionsSwapped) targetHeight else targetWidth
        val outputHeight = if (dimensionsSwapped) targetWidth else targetHeight
        if (outputWidth <= 0 || outputHeight <= 0) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE,
                "The image produced an invalid page size."
            )
        }

        val matrix = buildTransform(
            orientation = orientation,
            sourceWidth = source.width,
            sourceHeight = source.height,
            outputWidth = outputWidth,
            outputHeight = outputHeight
        )

        val output = createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
        var success = false
        try {
            val canvas = Canvas(output)
            // JPEG cannot store alpha. Painting white first guarantees that
            // transparent pixels become white instead of black.
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
            // The canvas is completely covered by the opaque white background
            // before the source is drawn, so every output pixel is opaque. The
            // explicit flag stops PdfBox-Android's JPEGFactory from generating
            // an unnecessary (and memory-expensive) /SMask for every page.
            output.setHasAlpha(false)
            success = true
            return output
        } finally {
            if (!success) {
                output.recycle()
            }
        }
    }

    private fun buildTransform(
        orientation: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        outputWidth: Int,
        outputHeight: Int
    ): Matrix {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            // ORIENTATION_NORMAL, ORIENTATION_UNDEFINED and unknown values are
            // treated as an upright image.
            else -> Unit
        }

        val sourceBounds = RectF(0f, 0f, sourceWidth.toFloat(), sourceHeight.toFloat())
        val transformedBounds = RectF()
        matrix.mapRect(transformedBounds, sourceBounds)

        // Rotations and mirroring can move the image into negative coordinates.
        matrix.postTranslate(-transformedBounds.left, -transformedBounds.top)

        val orientedWidth = transformedBounds.width()
        val orientedHeight = transformedBounds.height()
        if (orientedWidth <= 0f || orientedHeight <= 0f) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE,
                "The image orientation produced an invalid size."
            )
        }

        matrix.postScale(outputWidth / orientedWidth, outputHeight / orientedHeight)
        return matrix
    }

    private fun orientationSwapsDimensions(orientation: Int): Boolean =
        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270

    private fun openStream(uri: Uri): InputStream {
        return try {
            context.contentResolver.openInputStream(uri)
                ?: throw ImageProcessingException(
                    PdfExportException.PageFailureReason.UNREADABLE,
                    "The image could not be opened."
                )
        } catch (e: IOException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "The image could not be opened.",
                e
            )
        } catch (e: SecurityException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "Read permission for the image is missing.",
                e
            )
        } catch (e: IllegalArgumentException) {
            throw ImageProcessingException(
                PdfExportException.PageFailureReason.UNREADABLE,
                "The image URI is not supported.",
                e
            )
        }
    }

    private data class ImageSize(val width: Int, val height: Int)

    private companion object {
        const val TAG = "ImagePreprocessor"

        /** Rejects clearly bogus image headers before attempting to decode them. */
        const val MAX_SOURCE_DIMENSION = 100_000

        /** Upper bound for the power-of-two sampling factor. */
        const val MAX_SAMPLE_SIZE = 1 shl 20

        /** Upper bound for one decoded bitmap, in bytes (ARGB_8888). */
        const val MAX_DECODE_BYTES = 64L * 1024L * 1024L

        const val BYTES_PER_PIXEL = 4L
    }
}

/**
 * Internal failure used by [ImagePreprocessor]. The exporter converts it into a
 * public [PdfExportException.PageFailed] with the page index attached.
 */
internal class ImageProcessingException(
    val reason: PdfExportException.PageFailureReason,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
