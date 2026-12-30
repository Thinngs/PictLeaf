package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import android.net.Uri
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.SCAN_MAX_EDGE_PX
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.scanner.processing.ScanPipeline
import com.eidric.imagetopdf.scanner.processing.ScanPreview
import com.eidric.imagetopdf.scanner.processing.ScanWarning

/** One successfully produced page. Ownership of [thumbnail] moves to the caller. */
internal class ScannedPage(
    val spec: ScanPageSpec,
    val thumbnail: Bitmap,
    val warnings: Set<ScanWarning>
)

/**
 * The seam between the scanner session and the S3 image pipeline.
 *
 * Production is [PipelineScanPageProcessor], a thin adapter over
 * [ScanPipeline]. Tests replace exactly this interface, so the ViewModel's
 * queue, generation and bitmap ownership rules can be verified without decoding
 * real images.
 *
 * Ownership contract:
 * - [scan] and [renderPreview] return a bitmap owned by the caller;
 * - the caller publishes it or recycles it, exactly once;
 * - [renderPage] is used only by the PDF exporter, which owns and recycles the
 *   returned bitmap.
 */
internal interface ScanPageProcessor {

    suspend fun scan(
        imageId: Long,
        uri: Uri,
        enhancement: ScanEnhancementSettings
    ): ScannedPage

    suspend fun renderPreview(spec: ScanPageSpec, maxEdgePx: Int): Bitmap

    /**
     * Renders a preview together with the enhancement report of the same request.
     *
     * Ownership: the bitmap inside the result belongs to the caller.
     */
    suspend fun renderPreviewWithReport(spec: ScanPageSpec, maxEdgePx: Int): ScanPreview

    /**
     * Decodes the EXIF corrected source image for the manual crop editor.
     *
     * Ownership: the returned bitmap belongs to the caller.
     */
    suspend fun renderSourcePreview(uri: Uri, maxEdgePx: Int): Bitmap

    suspend fun renderPage(spec: ScanPageSpec, maxEdgePx: Int): Bitmap

    /** Re-measures the automatic tone statistics after the crop changed. */
    suspend fun recomputeAutoTone(spec: ScanPageSpec, quad: ScanQuad): ScanPageSpec
}

/** Production adapter; contains no scanner algorithm of its own. */
internal class PipelineScanPageProcessor(
    private val pipeline: ScanPipeline
) : ScanPageProcessor {

    override suspend fun scan(
        imageId: Long,
        uri: Uri,
        enhancement: ScanEnhancementSettings
    ): ScannedPage {
        val detection = pipeline.detectAndPreview(
            imageId = imageId,
            uri = uri,
            maxEdgePx = SCAN_MAX_EDGE_PX,
            enhancement = enhancement
        )
        return ScannedPage(
            spec = detection.spec,
            thumbnail = detection.thumbnail,
            warnings = detection.warnings.toSet()
        )
    }

    override suspend fun renderPreview(spec: ScanPageSpec, maxEdgePx: Int): Bitmap =
        pipeline.renderPreview(spec, maxEdgePx)

    override suspend fun renderPreviewWithReport(
        spec: ScanPageSpec,
        maxEdgePx: Int
    ): ScanPreview = pipeline.renderPreviewWithReport(spec, maxEdgePx)

    override suspend fun renderSourcePreview(uri: Uri, maxEdgePx: Int): Bitmap =
        pipeline.renderSourcePreview(uri, maxEdgePx)

    override suspend fun renderPage(spec: ScanPageSpec, maxEdgePx: Int): Bitmap =
        pipeline.renderPage(spec, maxEdgePx)

    override suspend fun recomputeAutoTone(spec: ScanPageSpec, quad: ScanQuad): ScanPageSpec =
        pipeline.recomputeAutoTone(spec, quad)
}
