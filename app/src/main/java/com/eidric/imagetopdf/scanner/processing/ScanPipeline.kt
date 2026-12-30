package com.eidric.imagetopdf.scanner.processing

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.eidric.imagetopdf.pdf.ImageProcessingException
import com.eidric.imagetopdf.pdf.PdfExportException
import com.eidric.imagetopdf.scanner.detection.DocumentDetectionException
import com.eidric.imagetopdf.scanner.enhancement.EnhancementReport
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementException
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementFailure
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.transform.PerspectiveTransformException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Long edge limit of the scanner working image.
 *
 * A 2560 px long edge gives an A4 aspect page about 4.6 megapixels.
 * The scanner never exceeds it, whatever the caller asks for: the effective
 * limit is `min(SCAN_MAX_EDGE_PX, callerMaxEdgePx)`.
 */
const val SCAN_MAX_EDGE_PX: Int = 2560

/** Long edge limit of an interactive preview bitmap. */
const val PREVIEW_MAX_EDGE_PX: Int = 1024

/**
 * Long edge limit of the image shown in the crop editor.
 *
 * The editor needs more detail than a preview but must not decode the 2560 px
 * working image for every drag event.
 */
const val EDITOR_SOURCE_MAX_EDGE_PX: Int = 1600

/** Long edge limit of a session thumbnail. */
const val THUMBNAIL_MAX_EDGE_PX: Int = 512

/**
 * Smallest edge limit the pipeline accepts.
 *
 * Below this neither the detector nor the perspective transformer can produce a
 * meaningful page, so the request is rejected instead of silently producing a
 * 1 px image.
 */
internal const val MIN_PIPELINE_EDGE_PX: Int = 64

/** One step of [ScanPipeline]. Used to add context to a failure. */
internal enum class ScanPipelineStage {
    DECODE,
    DETECT,
    TRANSFORM,
    MEASURE_TONE,
    ENHANCE,
    ROTATE,
    SCALE
}

/** Machine readable category of a [ScanPipelineException]. */
internal enum class ScanPipelineFailure {
    /** The image URI can no longer be opened. */
    UNREADABLE,

    /** The bytes could not be decoded into a bitmap. */
    DECODE_FAILED,

    /** The decoded image or the requested page size is not usable. */
    INVALID_IMAGE_SIZE,

    /** Not enough memory for a decode, a transform, an enhancement or an output. */
    OUT_OF_MEMORY,

    /** The detector could not analyse the image. */
    DETECTION_FAILED,

    /** The page is not sRGB; the scanner cannot interpret its colors. */
    UNSUPPORTED_COLOR_SPACE,

    /** The perspective correction rejected the quad or could not render it. */
    TRANSFORM_FAILED,

    /** The enhancement core rejected the page or produced an invalid result. */
    ENHANCEMENT_FAILED,

    /** The enhancement produced a page that violates the prepared page contract. */
    INVALID_OUTPUT,

    /** Anything the pipeline did not classify. */
    UNEXPECTED
}

/**
 * Raised when one scan page cannot be produced.
 *
 * The original failure is always kept as [cause]. A cancellation is *not* wrapped
 * (it propagates unchanged), and neither is [OutOfMemoryError]: those two are
 * control flow, not page failures.
 */
internal class ScanPipelineException(
    val stage: ScanPipelineStage,
    val failure: ScanPipelineFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** Non fatal observations about a produced scan page. */
internal enum class ScanWarning {
    /**
     * BLACK_AND_WHITE was requested but the page did not satisfy the white
     * paper / dark ink assumptions, so the grayscale scan was kept instead.
     */
    BINARIZATION_FELL_BACK_TO_GRAYSCALE
}

/**
 * The result of [ScanPipeline.detectAndPreview].
 *
 * Ownership: [thumbnail] belongs to the caller after the call returns; the
 * pipeline never recycles it. Every other bitmap created on the way has been
 * released by the time this object exists.
 */
internal class ScanDetection(
    /** The page specification describing exactly what [thumbnail] shows. */
    val spec: ScanPageSpec,

    /** The raw detector result, including why a detection failed. */
    val detection: DocumentDetectionResult,

    /** Processed page thumbnail, long edge <= 512 px and <= the requested limit. */
    val thumbnail: Bitmap,

    /** Enhancement problems worth surfacing to the user. */
    val warnings: List<ScanWarning>,

    /** Measurements of the enhancement pass. */
    val enhancementReport: EnhancementReport
)

/**
 * One rendered page bitmap plus the enhancement report that produced it.
 *
 * Added for the manual crop editor: it must know whether BLACK_AND_WHITE really
 * binarized the page or fell back to grayscale, and that fact has to come from
 * the *same* render request as the bitmap (never from an older committed page).
 *
 * Ownership follows [ScanPipeline.renderPreview]: [bitmap] is a new opaque
 * bitmap owned by the caller, [report] is an immutable value.
 */
internal class ScanPreview(
    val bitmap: Bitmap,
    val report: EnhancementReport
)

/**
 * The complete local scan image pipeline.
 *
 * ```
 * URI
 *  -> ImagePreprocessor (decode, EXIF, <= effective edge)
 *  -> DocumentDetector (on the unenhanced image)
 *  -> ScanPageSpec
 *  -> PerspectiveTransformer
 *  -> AutoTone statistics (measured once)
 *  -> ScanEnhancer (with the stored statistics)
 *  -> rotation
 *  -> Processed Bitmap
 * ```
 *
 * ### Resolution
 *
 * Every entry point computes `effectiveMaxEdgePx = min(SCAN_MAX_EDGE_PX,
 * maxEdgePx)` and applies it to the decoded source *and* to the produced page.
 * A caller that asks for 1800 px gets 1800 px, not 2560 px; the scanner default
 * can never raise an external limit.
 *
 * ### Determinism
 *
 * The automatic tone statistics are measured once, stored in [ScanPageSpec] and
 * reused by every render. [renderPreview] and [renderPage] therefore apply the
 * same tone curve to the same crop, and rendering the same spec twice produces
 * the same pixels.
 *
 * ### Bitmap ownership
 *
 * Each step is called with the currently owned bitmap and may return either that
 * same bitmap (nothing new was allocated) or a new one. A single `owned` variable
 * tracks the bitmap the pipeline currently owns:
 *
 * - a step that returns a *new* bitmap hands ownership to the pipeline; the
 *   bitmap that was owned before is recycled right then,
 * - a step that returns the *same* bitmap keeps ownership where it is; it is
 *   never recycled twice,
 * - if a step or a later step throws, the `finally` block recycles whatever the
 *   pipeline still owns,
 * - on the successful path the returned bitmap is removed from `owned` *before*
 *   the function returns, so it is never recycled by the pipeline.
 *
 * A step that allocates a bitmap and then fails before returning it must recycle
 * that bitmap itself; it never becomes `owned`, so the pipeline cannot see it.
 * [PerspectiveTransformer]/[ScanEnhancer]/[ImagePreprocessor] already follow
 * that contract, and the instrumented tests pin it down for the pipeline.
 *
 * ### Threading
 *
 * Every method switches to [Dispatchers.Default] and is safe to call from the
 * main thread; `runBlocking` is never used. Cancellation is checked between
 * stages; the enhancement core also polls the coroutine inside its row loops.
 */
internal class ScanPipeline(
    private val stages: ScanPipelineStages
) {

    /** Production entry point. */
    constructor(context: Context) : this(AndroidScanPipelineStages(context))

    /**
     * Decodes [uri], detects the document, rectifies it, measures the automatic
     * tone statistics, enhances it and returns a thumbnail of the result.
     *
     * The page is not returned at full resolution: the caller gets a spec that
     * can be rendered again later with [renderPreview] or [renderPage].
     *
     * @param maxEdgePx requested long edge limit; clamped to [SCAN_MAX_EDGE_PX].
     * @param enhancement enhancement settings to store in the spec.
     * @throws ScanPipelineException when the page cannot be produced.
     * @throws kotlinx.coroutines.CancellationException when the caller cancels.
     * @throws OutOfMemoryError after the pipeline has released its bitmaps.
     */
    suspend fun detectAndPreview(
        imageId: Long,
        uri: Uri,
        maxEdgePx: Int = SCAN_MAX_EDGE_PX,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT
    ): ScanDetection {
        val effectiveMaxEdgePx = effectiveMaxEdgePx(maxEdgePx)
        return dispatchBitmap(Dispatchers.Default, ScanDetection::thumbnail) {
            var owned: Bitmap? = null
            try {
                owned = stage(ScanPipelineStage.DECODE) {
                    stages.decode(uri, effectiveMaxEdgePx)
                }
                ensureActive()

                val detection = stage(ScanPipelineStage.DETECT) { stages.detect(owned!!) }
                ensureActive()

                val crop = cropFor(detection)
                if (crop.quadOrigin != QuadOrigin.FULL_FRAME) {
                    owned = stage(ScanPipelineStage.TRANSFORM) {
                        adopt(owned, stages.transform(owned!!, crop.quad, effectiveMaxEdgePx))
                    }
                    ensureActive()
                }

                val autoTone = stage(ScanPipelineStage.MEASURE_TONE) {
                    stages.measureTone(owned!!, enhancement.autoTone)
                }

                val spec = ScanPageSpec(
                    imageId = imageId,
                    uri = uri,
                    quad = crop.quad,
                    quadOrigin = crop.quadOrigin,
                    confidence = crop.confidence,
                    reviewConfirmed = false,
                    enhancement = enhancement,
                    quarterTurns = 0,
                    autoTone = autoTone
                )

                val enhanced = stage(ScanPipelineStage.ENHANCE) {
                    stages.enhance(owned!!, spec.enhancement, spec.autoTone)
                }
                owned = adopt(owned, enhanced.bitmap)
                ensureActive()

                owned = stage(ScanPipelineStage.ROTATE) {
                    adopt(owned, stages.rotate(owned!!, spec.quarterTurns))
                }

                val thumbnailMaxEdgePx = minOf(THUMBNAIL_MAX_EDGE_PX, effectiveMaxEdgePx)
                owned = stage(ScanPipelineStage.SCALE) {
                    adopt(owned, stages.scale(owned!!, thumbnailMaxEdgePx))
                }
                ensureActive()

                val thumbnail = requireNotNull(owned) {
                    "The scan pipeline lost the page bitmap."
                }
                ScanDetection(
                    spec = spec,
                    detection = detection,
                    thumbnail = thumbnail,
                    warnings = warningsFor(enhanced.report),
                    enhancementReport = enhanced.report
                ).also { owned = null }
            } finally {
                recycle(owned)
            }
        }
    }

    /**
     * Renders an interactive preview of [spec].
     *
     * Identical to [renderPage] apart from the default resolution: preview and
     * export must not use different tone mapping or enhancement settings.
     */
    suspend fun renderPreview(
        spec: ScanPageSpec,
        maxEdgePx: Int = PREVIEW_MAX_EDGE_PX
    ): Bitmap = render(spec, maxEdgePx).bitmap

    /**
     * Renders an interactive preview together with its enhancement report.
     *
     * The bitmap is produced by exactly the same [render] call as
     * [renderPreview], so the pixels are identical; the report only tells the
     * editor which mode was actually applied. The manual crop editor needs this
     * to disable a BLACK_AND_WHITE threshold control that cannot change anything
     * because the page fell back to grayscale.
     *
     * The bitmap is owned by the caller. The report belongs to the same request
     * and must never be combined with a bitmap from another generation.
     */
    suspend fun renderPreviewWithReport(
        spec: ScanPageSpec,
        maxEdgePx: Int = PREVIEW_MAX_EDGE_PX
    ): ScanPreview = render(spec, maxEdgePx)

    /**
     * Decodes the source image for the manual crop editor.
     *
     * The result is the **EXIF corrected** original image, i.e. exactly the
     * coordinate space [ScanPageSpec.quad] is normalized against. It is
     * deliberately not the rectified or enhanced page: the editor draws the crop
     * overlay on the complete source so the user sees what is being cut away.
     *
     * No detection, no transform and no enhancement run here, so opening the
     * editor cannot trigger a second document detection and cannot change any
     * committed page.
     *
     * The returned bitmap is a new opaque ARGB_8888 bitmap owned by the caller.
     * Its long edge never exceeds `min(SCAN_MAX_EDGE_PX, maxEdgePx)`; the editor
     * default is [EDITOR_SOURCE_MAX_EDGE_PX].
     *
     * @throws ScanPipelineException when the image cannot be decoded.
     * @throws kotlinx.coroutines.CancellationException when the caller cancels.
     * @throws OutOfMemoryError when even the downscaled decode does not fit.
     */
    suspend fun renderSourcePreview(
        uri: Uri,
        maxEdgePx: Int = EDITOR_SOURCE_MAX_EDGE_PX
    ): Bitmap {
        val effectiveMaxEdgePx = effectiveMaxEdgePx(maxEdgePx)
        return dispatchBitmap(Dispatchers.Default, { it }) {
            stage(ScanPipelineStage.DECODE) { stages.decode(uri, effectiveMaxEdgePx) }
        }
    }

    /**
     * Renders the final page for [spec].
     *
     * This is the method S4/S5 will hand to `PdfPageSource.Prepared`: it replays
     * the stored crop, enhancement settings, tone statistics and rotation
     * deterministically at the requested resolution.
     *
     * The returned bitmap is a new opaque ARGB_8888 bitmap owned by the caller.
     * Its long edge never exceeds `min(SCAN_MAX_EDGE_PX, maxEdgePx)`.
     */
    suspend fun renderPage(
        spec: ScanPageSpec,
        maxEdgePx: Int = SCAN_MAX_EDGE_PX
    ): Bitmap = render(spec, maxEdgePx).bitmap

    /**
     * Re-measures the automatic tone statistics after the page geometry changed.
     *
     * This is the only place where statistics are recomputed: the manual crop
     * editor (S5) changes the quad, and the tone curve must follow the new page
     * content. Preview and export never recompute anything, they reuse
     * [ScanPageSpec.autoTone].
     *
     * The original spec is never modified. When [newQuad] describes the same
     * geometry as [spec] the spec is returned as is (no decode, no allocation).
     * The returned origin is [QuadOrigin.FULL_FRAME] when [newQuad] is the
     * complete image and [QuadOrigin.MANUAL] otherwise, so the returned spec is
     * already consistent with its geometry.
     *
     * @throws ScanPipelineException when the new crop cannot be rendered.
     */
    suspend fun recomputeAutoTone(
        spec: ScanPageSpec,
        newQuad: ScanQuad = spec.quad,
        maxEdgePx: Int = SCAN_MAX_EDGE_PX
    ): ScanPageSpec {
        if (newQuad.corners == spec.quad.corners) return spec
        val effectiveMaxEdgePx = effectiveMaxEdgePx(maxEdgePx)
        val autoTone = withContext(Dispatchers.Default) {
            var owned: Bitmap? = null
            try {
                owned = stage(ScanPipelineStage.DECODE) {
                    stages.decode(spec.uri, effectiveMaxEdgePx)
                }
                ensureActive()
                if (!ScanPageSpec.isFullFrame(newQuad)) {
                    owned = stage(ScanPipelineStage.TRANSFORM) {
                        adopt(owned, stages.transform(owned!!, newQuad, effectiveMaxEdgePx))
                    }
                    ensureActive()
                }
                stage(ScanPipelineStage.MEASURE_TONE) {
                    stages.measureTone(owned!!, spec.enhancement.autoTone)
                }
            } finally {
                recycle(owned)
            }
        }
        return spec.copy(
            quad = newQuad,
            quadOrigin = if (ScanPageSpec.isFullFrame(newQuad)) {
                QuadOrigin.FULL_FRAME
            } else {
                QuadOrigin.MANUAL
            },
            autoTone = autoTone
        )
    }

    private suspend fun render(spec: ScanPageSpec, maxEdgePx: Int): ScanPreview {
        val effectiveMaxEdgePx = effectiveMaxEdgePx(maxEdgePx)
        return dispatchBitmap(Dispatchers.Default, ScanPreview::bitmap) {
            var owned: Bitmap? = null
            try {
                owned = stage(ScanPipelineStage.DECODE) {
                    stages.decode(spec.uri, effectiveMaxEdgePx)
                }
                ensureActive()

                // The full frame quad is the identity; resampling the complete
                // image would only lose quality. This is also what makes the
                // NOT_FOUND fallback return the real original image.
                if (spec.quadOrigin != QuadOrigin.FULL_FRAME) {
                    owned = stage(ScanPipelineStage.TRANSFORM) {
                        adopt(owned, stages.transform(owned!!, spec.quad, effectiveMaxEdgePx))
                    }
                    ensureActive()
                }

                // The stored statistics are used verbatim: no re-measurement, so a
                // preview and an export at different resolutions share one curve.
                val enhanced = stage(ScanPipelineStage.ENHANCE) {
                    stages.enhance(owned!!, spec.enhancement, spec.autoTone)
                }
                owned = adopt(owned, enhanced.bitmap)
                ensureActive()

                owned = stage(ScanPipelineStage.ROTATE) {
                    adopt(owned, stages.rotate(owned!!, spec.quarterTurns))
                }

                // Guarantees the documented cap even for a page that was not
                // produced by the perspective transformer (the FULL_FRAME path).
                owned = stage(ScanPipelineStage.SCALE) {
                    adopt(owned, stages.scale(owned!!, effectiveMaxEdgePx))
                }
                ensureActive()

                val page = requireNotNull(owned) { "The scan pipeline lost the page bitmap." }
                ScanPreview(bitmap = page, report = enhanced.report).also { owned = null }
            } finally {
                recycle(owned)
            }
        }
    }

    /** Clamps a caller supplied limit to the scanner limit and the hard floor. */
    private fun effectiveMaxEdgePx(requestedMaxEdgePx: Int): Int {
        require(requestedMaxEdgePx >= MIN_PIPELINE_EDGE_PX) {
            "The maximum edge must be at least $MIN_PIPELINE_EDGE_PX px, " +
                "was $requestedMaxEdgePx."
        }
        return minOf(SCAN_MAX_EDGE_PX, requestedMaxEdgePx)
    }

    /**
     * Takes over [next] and releases [previous] when it is a different bitmap.
     *
     * A stage may legitimately return its input (nothing to change), and that
     * aliased bitmap must not be recycled here.
     */
    private fun adopt(previous: Bitmap?, next: Bitmap): Bitmap {
        if (previous != null && next !== previous && !previous.isRecycled) {
            previous.recycle()
        }
        return next
    }

    private fun recycle(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }

    private fun cropFor(detection: DocumentDetectionResult): DetectionCrop =
        when (detection.confidence) {
            DetectionConfidence.HIGH,
            DetectionConfidence.MEDIUM -> DetectionCrop(
                quad = requireNotNull(detection.quad) {
                    "A ${detection.confidence} detection must carry a quad."
                },
                quadOrigin = QuadOrigin.AUTO,
                confidence = detection.confidence
            )
            // A failed detection keeps its own result (quad == null) and the page
            // falls back to the complete image. The full frame quad is recorded as
            // FULL_FRAME, never as a fabricated AUTO detection.
            DetectionConfidence.NOT_FOUND -> DetectionCrop(
                quad = ScanPageSpec.FULL_FRAME_QUAD,
                quadOrigin = QuadOrigin.FULL_FRAME,
                confidence = DetectionConfidence.NOT_FOUND
            )
        }

    private fun warningsFor(report: EnhancementReport): List<ScanWarning> =
        buildList {
            if (report.requestedMode != report.appliedMode) {
                add(ScanWarning.BINARIZATION_FELL_BACK_TO_GRAYSCALE)
            }
        }

    /**
     * Runs one stage and maps its failures onto [ScanPipelineException].
     *
     * Cancellation and [OutOfMemoryError] are deliberately re-thrown unchanged:
     * they are not page failures. The `finally` of the calling function releases
     * the bitmaps the pipeline still owns while the exception propagates, so
     * those two never leak an image either.
     */
    private suspend fun <T> stage(
        stage: ScanPipelineStage,
        block: suspend () -> T
    ): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: OutOfMemoryError) {
        throw e
    } catch (e: ImageProcessingException) {
        throw ScanPipelineException(stage, failureOf(e.reason), messageOf(stage), e)
    } catch (e: PerspectiveTransformException) {
        throw ScanPipelineException(
            stage,
            ScanPipelineFailure.TRANSFORM_FAILED,
            messageOf(stage),
            e
        )
    } catch (e: ScanEnhancementException) {
        throw ScanPipelineException(stage, failureOf(e.reason), messageOf(stage), e)
    } catch (e: DocumentDetectionException) {
        throw ScanPipelineException(
            stage,
            ScanPipelineFailure.DETECTION_FAILED,
            messageOf(stage),
            e
        )
    } catch (e: Exception) {
        throw ScanPipelineException(stage, ScanPipelineFailure.UNEXPECTED, messageOf(stage), e)
    }

    private fun messageOf(stage: ScanPipelineStage): String =
        "The scan pipeline failed during the ${stage.name} stage."

    private fun failureOf(reason: PdfExportException.PageFailureReason): ScanPipelineFailure =
        when (reason) {
            PdfExportException.PageFailureReason.UNREADABLE -> ScanPipelineFailure.UNREADABLE
            PdfExportException.PageFailureReason.DECODE_FAILED -> ScanPipelineFailure.DECODE_FAILED
            PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE ->
                ScanPipelineFailure.INVALID_IMAGE_SIZE
            PdfExportException.PageFailureReason.OUT_OF_MEMORY -> ScanPipelineFailure.OUT_OF_MEMORY
            // The export writer is never reached from here.
            PdfExportException.PageFailureReason.PDF_WRITE_FAILED -> ScanPipelineFailure.UNEXPECTED
        }

    private fun failureOf(reason: ScanEnhancementFailure): ScanPipelineFailure = when (reason) {
        ScanEnhancementFailure.INVALID_SOURCE -> ScanPipelineFailure.INVALID_IMAGE_SIZE
        ScanEnhancementFailure.UNSUPPORTED_COLOR_SPACE -> ScanPipelineFailure.UNSUPPORTED_COLOR_SPACE
        ScanEnhancementFailure.OUT_OF_MEMORY -> ScanPipelineFailure.OUT_OF_MEMORY
        ScanEnhancementFailure.INVALID_OUTPUT -> ScanPipelineFailure.INVALID_OUTPUT
    }

    /** Crop decision for one detector result. */
    private data class DetectionCrop(
        val quad: ScanQuad,
        val quadOrigin: QuadOrigin,
        val confidence: DetectionConfidence?
    )
}
