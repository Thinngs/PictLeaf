package com.eidric.imagetopdf.pdf

import android.graphics.Bitmap
import android.net.Uri

/**
 * One page supplied to [PdfExporter.exportPages].
 *
 * A source is either a URI that the existing image pipeline can decode, or a
 * prepared page whose bitmap is produced lazily by the caller. The prepared
 * variant is the seam used by the scanner: the scanner owns the page spec and
 * can render it at the requested resolution without exposing scanner types to
 * the PDF package.
 *
 * Ownership contract for [Prepared]:
 * - The renderer must return a bitmap owned by the caller.
 * - The renderer must not recycle the returned bitmap on success.
 * - If the renderer allocates a bitmap and then fails before returning, the
 *   renderer is responsible for recycling that bitmap.
 * - [PdfExporter] recycles every bitmap returned by [Prepared.render] exactly
 *   once, in the page's `finally` block, including on failure or cancellation.
 *
 * Rendering contract for [Prepared]:
 * - The long edge of the returned bitmap must not exceed the `maxEdgePx` passed
 *   to the renderer. The exporter validates the actual bitmap and fails the
 *   page with [PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE] when
 *   the limit is exceeded; it never resizes or copies an oversized bitmap.
 * - The returned bitmap must be fully opaque and must not advertise an alpha
 *   channel (`Bitmap.hasAlpha()` must return false). JPEG cannot store alpha
 *   and the exporter does not composite a background for prepared pages, so a
 *   renderer whose pixels may be transparent must composite them (normally on
 *   white) into a new opaque bitmap itself. Calling `Bitmap.setHasAlpha(false)`
 *   on a bitmap that still contains transparent pixels does not satisfy this
 *   contract.
 */
internal sealed interface PdfPageSource {

    /** Stable URI used for diagnostics and for [PdfExportException.PageFailed]. */
    val uri: Uri

    /** A page decoded by the existing [ImagePreprocessor] path. */
    data class FromUri(override val uri: Uri) : PdfPageSource

    /**
     * A page rendered by the caller.
     *
     * [renderer] is invoked once per export, with the long-edge limit from
     * [PdfExportOptions.maxImageEdgePx]. It may switch dispatchers internally;
     * the exporter calls it from the export coroutine at the point where the
     * page bitmap is needed.
     */
    class Prepared(
        override val uri: Uri,
        private val renderer: suspend (maxEdgePx: Int) -> Bitmap
    ) : PdfPageSource {

        suspend fun render(maxEdgePx: Int): Bitmap = renderer(maxEdgePx)
    }
}
