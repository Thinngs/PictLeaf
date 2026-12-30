package com.eidric.imagetopdf.scanner.enhancement

import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import android.graphics.Bitmap
import android.os.Looper
import com.eidric.imagetopdf.scanner.detection.AnalysisImageSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Classification of a scanner enhancement failure. */
enum class ScanEnhancementFailure {
    /** The source bitmap is recycled, empty, or not a readable software bitmap. */
    INVALID_SOURCE,

    /** The source is not sRGB; the scanner cannot interpret its pixels yet. */
    UNSUPPORTED_COLOR_SPACE,

    /** Not enough memory to build the working buffers or the output bitmap. */
    OUT_OF_MEMORY,

    /** Internal invariant violated: the produced page was not fully opaque. */
    INVALID_OUTPUT
}

/** Raised when a page cannot be enhanced. Never thrown for quality reasons. */
class ScanEnhancementException(
    val reason: ScanEnhancementFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * One enhanced scan page.
 *
 * Ownership: [bitmap] belongs to the caller after the call returns. The
 * enhancer never recycles it. The source bitmap is never modified nor recycled.
 *
 * The bitmap always satisfies the `PdfPageSource.Prepared` contract:
 * - width and height are positive,
 * - the long edge does not exceed
 *   [ScanEnhancementSettings.MAX_WORKING_EDGE_PX],
 * - every pixel has alpha 255 and [Bitmap.hasAlpha] is false, because the
 *   pixels are written as opaque ARGB and verified before being handed out.
 */
class EnhancedPage(
    val bitmap: Bitmap,
    val report: EnhancementReport
) {
    val width: Int get() = bitmap.width
    val height: Int get() = bitmap.height
}

/**
 * Android adapter for [ScanEnhancementEngine].
 *
 * ### Input
 *
 * - The bitmap must be a readable software bitmap with sRGB pixels (or no
 *   declared color space, which Android treats as sRGB). Wide-gamut input is
 *   rejected with [ScanEnhancementFailure.UNSUPPORTED_COLOR_SPACE] instead of
 *   being silently re-interpreted; scanner sRGB normalization is a later
 *   integration step, and guessing here would shift every color.
 * - The bitmap is scaled down (filtered) when its long edge exceeds
 *   [maxWorkingEdgePx]; it is never upscaled.
 * - Translucent pixels are composited on white, because JPEG cannot store
 *   alpha and the PDF page must stay opaque.
 *
 * ### Threading
 *
 * [enhance] enforces that it does not run on the main thread, like the detector
 * and the perspective transformer. [enhanceAsync] dispatches to
 * [Dispatchers.Default] and checks for cancellation between pipeline stages and
 * periodically inside the row loops; `CancellationException` propagates
 * unchanged (nothing here catches `Throwable`).
 *
 * ### Output
 *
 * The returned bitmap is a fresh opaque ARGB_8888 bitmap owned by the caller.
 * Its density follows the source so a later display step does not rescale it.
 */
class ScanEnhancer(
    private val maxWorkingEdgePx: Int = ScanEnhancementSettings.MAX_WORKING_EDGE_PX
) {

    init {
        require(maxWorkingEdgePx in MIN_WORKING_EDGE_PX..ScanEnhancementSettings.MAX_WORKING_EDGE_PX) {
            "Maximum working edge must be in $MIN_WORKING_EDGE_PX.." +
                "${ScanEnhancementSettings.MAX_WORKING_EDGE_PX}, was $maxWorkingEdgePx."
        }
    }

    /**
     * Enhances [source] on the calling background thread.
     *
     * @param toneStatistics automatic tone statistics measured earlier on the
     *   same page, or `null` to measure them on [source]. The scanner passes the
     *   statistics stored in its page spec so a preview and an export at
     *   different resolutions apply exactly the same tone curve.
     * @throws ScanEnhancementException when the source is unusable or the
     * output cannot be allocated.
     */
    fun enhance(
        source: Bitmap,
        settings: ScanEnhancementSettings,
        toneStatistics: ToneStatistics? = null
    ): EnhancedPage = enhanceInternal(source, settings, toneStatistics, checkpoint = null)

    /** Suspending, background-dispatched variant of [enhance]. */
    suspend fun enhanceAsync(
        source: Bitmap,
        settings: ScanEnhancementSettings,
        toneStatistics: ToneStatistics? = null
    ): EnhancedPage = withContext(Dispatchers.Default) {
        val context = currentCoroutineContext()
        enhanceInternal(source, settings, toneStatistics) { context.ensureActive() }
    }

    private fun enhanceInternal(
        source: Bitmap,
        settings: ScanEnhancementSettings,
        toneStatistics: ToneStatistics?,
        checkpoint: (() -> Unit)?
    ): EnhancedPage {
        check(!isMainThread()) {
            "Scan enhancement must not run on the main thread. Use enhanceAsync()."
        }
        if (source.isRecycled) {
            throw ScanEnhancementException(
                ScanEnhancementFailure.INVALID_SOURCE,
                "The source bitmap has already been recycled."
            )
        }
        if (source.width <= 0 || source.height <= 0) {
            throw ScanEnhancementException(
                ScanEnhancementFailure.INVALID_SOURCE,
                "The source bitmap has invalid dimensions ${source.width}x${source.height}."
            )
        }
        val colorSpace = source.colorSpace
        if (colorSpace != null && !colorSpace.isSrgb) {
            throw ScanEnhancementException(
                ScanEnhancementFailure.UNSUPPORTED_COLOR_SPACE,
                "The source bitmap uses ${colorSpace.name}; the scanner enhancement " +
                    "core only accepts sRGB input."
            )
        }
        if (source.config == Bitmap.Config.HARDWARE) {
            throw ScanEnhancementException(
                ScanEnhancementFailure.INVALID_SOURCE,
                "Hardware bitmaps cannot be read by the scanner; copy the page into " +
                    "a software bitmap first."
            )
        }

        val working = scaleForEnhancement(source)
        var outputBitmap: Bitmap? = null
        try {
            val width = working.width
            val height = working.height
            val pixels = try {
                IntArray(width * height)
            } catch (e: OutOfMemoryError) {
                throw ScanEnhancementException(
                    ScanEnhancementFailure.OUT_OF_MEMORY,
                    "Not enough memory to read a ${width}x$height page.",
                    e
                )
            }
            working.getPixels(pixels, 0, width, 0, 0, width, height)
            checkpoint?.invoke()

            val frame = try {
                ScanEnhancementEngine.enhance(
                    argb = pixels,
                    width = width,
                    height = height,
                    settings = settings,
                    checkpoint = checkpoint,
                    toneStatistics = toneStatistics
                )
            } catch (e: OutOfMemoryError) {
                throw ScanEnhancementException(
                    ScanEnhancementFailure.OUT_OF_MEMORY,
                    "Not enough memory to enhance a ${width}x$height page.",
                    e
                )
            }
            checkpoint?.invoke()
            requireOpaque(frame.argb)

            val bitmap = try {
                createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                throw ScanEnhancementException(
                    ScanEnhancementFailure.OUT_OF_MEMORY,
                    "Not enough memory to allocate the ${frame.width}x${frame.height} page.",
                    e
                )
            }
            outputBitmap = bitmap
            bitmap.setDensity(source.density)
            bitmap.setPixels(frame.argb, 0, frame.width, 0, 0, frame.width, frame.height)
            // The pixels are verified opaque above, so this flag is a truthful
            // description of the bitmap rather than a request to ignore alpha.
            bitmap.setHasAlpha(false)

            val page = EnhancedPage(bitmap, frame.report)
            outputBitmap = null
            return page
        } finally {
            outputBitmap?.recycle()
            if (working !== source && !working.isRecycled) {
                working.recycle()
            }
        }
    }

    /**
     * Downscales the source to the working resolution. The returned bitmap is
     * either [source] itself (not owned) or a new bitmap that this class must
     * recycle.
     */
    private fun scaleForEnhancement(source: Bitmap): Bitmap {
        val target = AnalysisImageSize.forImage(
            width = source.width,
            height = source.height,
            maxEdgePx = maxWorkingEdgePx
        )
        if (target.width == source.width && target.height == source.height) {
            return source
        }
        return try {
            source.scale(target.width, target.height, true)
        } catch (e: OutOfMemoryError) {
            throw ScanEnhancementException(
                ScanEnhancementFailure.OUT_OF_MEMORY,
                "Not enough memory to scale the page to ${target.width}x${target.height}.",
                e
            )
        } catch (e: IllegalArgumentException) {
            throw ScanEnhancementException(
                ScanEnhancementFailure.INVALID_SOURCE,
                "The page could not be scaled to ${target.width}x${target.height}.",
                e
            )
        }
    }

    /**
     * Verifies the (already guaranteed) opacity of the engine output before the
     * pixels reach a bitmap. `setHasAlpha(false)` alone does not make a bitmap
     * opaque, so the claim is checked, not assumed.
     */
    private fun requireOpaque(pixels: IntArray) {
        for (pixel in pixels) {
            if ((pixel ushr 24) != 0xFF) {
                throw ScanEnhancementException(
                    ScanEnhancementFailure.INVALID_OUTPUT,
                    "The enhanced page contains a translucent pixel " +
                        "(alpha ${(pixel ushr 24) and 0xFF})."
                )
            }
        }
    }

    private fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private companion object {
        /** Below this the page is too small to analyse meaningfully. */
        const val MIN_WORKING_EDGE_PX = 32
    }
}
