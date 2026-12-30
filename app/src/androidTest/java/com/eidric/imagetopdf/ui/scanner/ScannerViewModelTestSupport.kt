package com.eidric.imagetopdf.ui.scanner

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.app.InstrumentationRegistry
import com.eidric.imagetopdf.scanner.enhancement.BinarizationFallbackReason
import com.eidric.imagetopdf.scanner.enhancement.BinaryEnhancementReport
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.EnhancementReport
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.persistence.PersistedScanPage
import com.eidric.imagetopdf.scanner.persistence.PersistedScanSession
import com.eidric.imagetopdf.scanner.persistence.ScanSessionStorage
import com.eidric.imagetopdf.scanner.persistence.ScanSessionStore
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageRecord
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.scanner.processing.ScanPageSpecCodec
import com.eidric.imagetopdf.scanner.processing.ScanPreview
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

/**
 * Shared device-test fixtures for the scanner session.
 *
 * The fake processor replaces exactly the S3 pipeline seam, so the ViewModel's
 * queue, generation and bitmap ownership can be observed deterministically
 * without decoding a real image. Bitmaps are tiny, opaque ARGB_8888 images.
 */
internal class FakeScanPageProcessor : ScanPageProcessor {

    /** Scans in call order; the worker is sequential, so order is meaningful. */
    val scanCalls = mutableListOf<Long>()

    val renderPreviewSpecs = mutableListOf<ScanPageSpec>()
    val renderPageSpecs = mutableListOf<ScanPageSpec>()
    val renderSourceUris = mutableListOf<Uri>()
    val recomputedSpecs = mutableListOf<ScanPageSpec>()
    val recomputedQuads = mutableListOf<ScanQuad>()

    /**
     * Statistics returned by [recomputeAutoTone]. It is deliberately a real,
     * non-sentinel value so a ViewModel test can prove the published spec uses
     * the processor result rather than S4's private seed sentinel.
     */
    @Volatile
    var recomputeStatistics: ToneStatistics = TEST_TONE

    /** Every bitmap returned from renderPage, so tests can assert exporter ownership. */
    val renderedExportBitmaps = mutableListOf<Bitmap>()

    /** The bitmap returned by the most recent scan, including late/abandoned ones. */
    @Volatile
    var lastScanThumbnail: Bitmap? = null

    @Volatile
    var scanDelayMillis: Long = 0L

    /**
     * When set, [scan] waits for it under [NonCancellable]. This models a task
     * that completes after its page was deleted: the ViewModel must discard and
     * recycle the result instead of publishing it.
     */
    @Volatile
    var nonCancellableScanGate: CompletableDeferred<Unit>? = null

    /** The bitmap returned by the most recent preview render (including late ones). */
    @Volatile
    var lastPreviewThumbnail: Bitmap? = null

    /**
     * When set, [renderPreview] waits for it under [NonCancellable]. This models
     * an apply that finishes after its page was deleted.
     */
    @Volatile
    var nonCancellablePreviewGate: CompletableDeferred<Unit>? = null

    @Volatile
    var scanFailure: Throwable? = null

    @Volatile
    var renderPreviewFailure: Throwable? = null

    @Volatile
    var renderSourceFailure: Throwable? = null

    @Volatile
    var recomputeFailure: Throwable? = null

    @Volatile
    var confidence: DetectionConfidence = DetectionConfidence.NOT_FOUND

    @Volatile
    var quadOrigin: QuadOrigin = QuadOrigin.FULL_FRAME

    @Volatile
    var reviewConfirmed: Boolean = false

    /**
     * When set, overrides the quad of the next scans.
     *
     * Needed for the states the origin alone cannot express, e.g. an AUTO page
     * whose detected quad is exactly the complete image.
     */
    @Volatile
    var scanQuad: ScanQuad? = null

    /**
     * When true, [renderPreviewWithReport] reports a BLACK_AND_WHITE request as
     * applied GRAYSCALE, like the engine does when its binarization guards
     * reject the page.
     */
    @Volatile
    var previewFallsBackToGrayscale: Boolean = false

    @Volatile
    var lastScanEnhancement: ScanEnhancementSettings? = null

    override suspend fun scan(
        imageId: Long,
        uri: Uri,
        enhancement: ScanEnhancementSettings
    ): ScannedPage {
        scanCalls += imageId
        lastScanEnhancement = enhancement

        val gate = nonCancellableScanGate
        if (gate != null) {
            withContext(NonCancellable) { withTimeout(5_000L) { gate.await() } }
            return produceScan(imageId, uri, enhancement)
        }

        if (scanDelayMillis > 0L) delay(scanDelayMillis)
        scanFailure?.let { throw it }
        return produceScan(imageId, uri, enhancement)
    }

    private fun produceScan(
        imageId: Long,
        uri: Uri,
        enhancement: ScanEnhancementSettings
    ): ScannedPage {
        scanFailure?.let { throw it }
        val spec = testSpec(
            imageId = imageId,
            uri = uri,
            confidence = confidence,
            quadOrigin = quadOrigin,
            reviewConfirmed = reviewConfirmed,
            enhancement = enhancement,
            quad = scanQuad
        )
        val thumbnail = newThumbnail()
        lastScanThumbnail = thumbnail
        return ScannedPage(spec, thumbnail, emptySet())
    }

    override suspend fun renderPreview(spec: ScanPageSpec, maxEdgePx: Int): Bitmap {
        renderPreviewSpecs += spec
        val gate = nonCancellablePreviewGate
        if (gate != null) {
            // Models a render that completes after its page was deleted: the
            // ViewModel must see the generation/page mismatch and recycle it.
            withContext(NonCancellable) { withTimeout(5_000L) { gate.await() } }
        } else {
            delay(1)
        }
        renderPreviewFailure?.let { throw it }
        val bitmap = newThumbnail()
        lastPreviewThumbnail = bitmap
        return bitmap
    }

    override suspend fun renderSourcePreview(uri: Uri, maxEdgePx: Int): Bitmap {
        renderSourceUris += uri
        delay(1)
        renderSourceFailure?.let { throw it }
        return newThumbnail(width = 120, height = 90)
    }

    override suspend fun renderPreviewWithReport(
        spec: ScanPageSpec,
        maxEdgePx: Int
    ): ScanPreview {
        val bitmap = renderPreview(spec, maxEdgePx)
        val requested = spec.enhancement.mode
        val applied = if (
            previewFallsBackToGrayscale && requested == EnhancementMode.BLACK_AND_WHITE
        ) {
            EnhancementMode.GRAYSCALE
        } else {
            requested
        }
        return ScanPreview(
            bitmap = bitmap,
            report = EnhancementReport(
                requestedMode = requested,
                appliedMode = applied,
                tone = TEST_TONE,
                noiseSigma = 0f,
                paperChroma = 0f,
                binary = if (applied == requested) {
                    null
                } else {
                    BinaryEnhancementReport(
                        windowRadiusPx = 9,
                        noiseMarginPx = 8f,
                        maxThresholdOffsetPx = 18f,
                        deepInkLevel = 64,
                        inkFraction = 0f,
                        meanInkDepthPx = 0f,
                        despeckledPixels = 0,
                        fallbackReason = BinarizationFallbackReason.TOO_LOW_CONTRAST
                    )
                }
            )
        )
    }

    override suspend fun renderPage(spec: ScanPageSpec, maxEdgePx: Int): Bitmap {
        renderPageSpecs += spec
        delay(1)
        val bitmap = newThumbnail()
        renderedExportBitmaps += bitmap
        return bitmap
    }

    override suspend fun recomputeAutoTone(
        spec: ScanPageSpec,
        quad: ScanQuad
    ): ScanPageSpec {
        delay(1)
        recomputeFailure?.let { throw it }
        recomputedSpecs += spec
        recomputedQuads += quad
        return spec.copy(
            quad = quad,
            quadOrigin = QuadOrigin.MANUAL,
            autoTone = recomputeStatistics
        )
    }
}

/** An in-memory [ScanSessionStorage] with controllable failures. */
internal class FakeScanSessionStorage : ScanSessionStorage {

    @Volatile
    var text: String? = null

    @Volatile
    var failReads: Boolean = false

    @Volatile
    var failWrites: Boolean = false

    @Volatile
    var failClears: Boolean = false

    @Volatile
    var readCount: Int = 0

    @Volatile
    var writeCount: Int = 0

    /** Completes after the first write attempt, success or failure. */
    val firstWriteCompleted = CompletableDeferred<Unit>()

    /** Completes after the first clear attempt, success or failure. */
    val firstClearCompleted = CompletableDeferred<Unit>()

    /**
     * Optional gate for [write], used to hold an old flush inside the storage
     * write while a newer clear is requested.
     */
    @Volatile
    var writeGate: CompletableDeferred<Unit>? = null

    /** Completes as soon as [write] is entered, before [writeGate] is awaited. */
    @Volatile
    var writeEntered: CompletableDeferred<Unit>? = null

    override suspend fun read(): String? {
        readCount++
        if (failReads) throw IOException("deliberate read failure")
        return text
    }

    override suspend fun write(text: String): Boolean {
        writeCount++
        writeEntered?.complete(Unit)
        writeGate?.let { withTimeout(5_000L) { it.await() } }
        val written = if (failWrites) {
            false
        } else {
            this.text = text
            true
        }
        firstWriteCompleted.complete(Unit)
        return written
    }

    override suspend fun clear(): Boolean {
        val cleared = if (failClears) {
            false
        } else {
            text = null
            true
        }
        firstClearCompleted.complete(Unit)
        return cleared
    }
}

/** The tone statistics used by the fake specs. */
internal val TEST_TONE = ToneStatistics(
    pixelCount = 1_000,
    meanLuma = 180f,
    stdDevLuma = 40f,
    paperLevel = 246,
    inkLevel = 12
)

/** A valid non-full-frame crop. */
internal val TEST_CROP_QUAD: ScanQuad = ScanQuad.of(
    ScanPoint(0.1f, 0.1f),
    ScanPoint(0.9f, 0.1f),
    ScanPoint(0.9f, 0.9f),
    ScanPoint(0.1f, 0.9f)
)

/**
 * Builds a valid spec for the fake processor.
 *
 * The caller is responsible for a legal (confidence, quadOrigin) pair:
 * AUTO needs HIGH/MEDIUM, FULL_FRAME needs the full frame quad.
 *
 * [quad] overrides the origin-derived quad. It exists to model the states the
 * origin alone cannot express, e.g. `AUTO` detection whose quad is exactly the
 * complete image; `MANUAL` with a full frame quad is legal as well.
 */
internal fun testSpec(
    imageId: Long,
    uri: Uri,
    confidence: DetectionConfidence = DetectionConfidence.NOT_FOUND,
    quadOrigin: QuadOrigin = QuadOrigin.FULL_FRAME,
    reviewConfirmed: Boolean = false,
    enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT,
    quarterTurns: Int = 0,
    quad: ScanQuad? = null
): ScanPageSpec {
    val effectiveQuad = quad ?: when (quadOrigin) {
        QuadOrigin.FULL_FRAME -> ScanPageSpec.FULL_FRAME_QUAD
        QuadOrigin.AUTO, QuadOrigin.MANUAL -> TEST_CROP_QUAD
    }
    return ScanPageSpec(
        imageId = imageId,
        uri = uri,
        quad = effectiveQuad,
        quadOrigin = quadOrigin,
        confidence = confidence,
        reviewConfirmed = reviewConfirmed,
        enhancement = enhancement,
        quarterTurns = quarterTurns,
        autoTone = TEST_TONE
    )
}

/** A tiny opaque preview/export bitmap. */
internal fun newThumbnail(width: Int = 64, height: Int = 48): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.WHITE)
    bitmap.setHasAlpha(false)
    return bitmap
}

/** Serializes [specs] into the exact local session format used by the ViewModel. */
internal fun sessionOf(vararg specs: ScanPageSpec): PersistedScanSession =
    PersistedScanSession(
        pages = specs.map { spec ->
            PersistedScanPage(
                imageId = spec.imageId,
                uri = spec.uri.toString(),
                spec = ScanPageSpecCodec.recordOf(spec)
            )
        }
    )

/** A session page record built directly, for store-level tests. */
internal fun persistedPage(
    imageId: Long,
    uri: String = "content://test/$imageId"
): PersistedScanPage = PersistedScanPage(
    imageId = imageId,
    uri = uri,
    spec = ScanPageRecord(
        imageId = imageId,
        uri = uri,
        corners = TEST_CROP_QUAD.corners,
        quadOrigin = QuadOrigin.AUTO,
        confidence = DetectionConfidence.HIGH,
        reviewConfirmed = false,
        enhancement = ScanEnhancementSettings.DEFAULT,
        quarterTurns = 0,
        autoTone = TEST_TONE
    )
)

internal fun targetApplication(): Application =
    InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

internal fun targetContext() = InstrumentationRegistry.getInstrumentation().targetContext

/** Creates a ViewModel with the fake processor and an in-memory store. */
internal fun newScannerViewModel(
    processor: ScanPageProcessor = FakeScanPageProcessor(),
    storage: FakeScanSessionStorage = FakeScanSessionStorage(),
    savedStateHandle: SavedStateHandle = SavedStateHandle()
): ScannerViewModel = ScannerViewModel(
    application = targetApplication(),
    savedStateHandle = savedStateHandle,
    processor = processor,
    sessionStore = ScanSessionStore(storage),
    nowMillis = { 1_000L }
)

/** Runs [block] on the main looper, where the ViewModel state lives. */
internal fun onMain(block: () -> Unit) {
    InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
}

/** Waits for a state matching [predicate], with a device friendly timeout. */
internal fun ScannerViewModel.awaitState(
    timeoutMillis: Long = 5_000L,
    predicate: (ScannerUiState) -> Boolean
): ScannerUiState = runBlocking {
    withTimeout(timeoutMillis) { state.first(predicate) }
}

internal fun ScannerViewModel.awaitRestoreReady(): ScannerUiState =
    awaitState { it.restore == ScannerRestoreState.Ready }
