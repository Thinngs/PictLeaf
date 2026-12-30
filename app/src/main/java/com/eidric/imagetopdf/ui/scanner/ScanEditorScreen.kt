package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.eidric.imagetopdf.R
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

/** Debounce of the interactive effect preview after a slider/crop change. */
private const val PREVIEW_DEBOUNCE_MILLIS: Long = 250L

/** Index of the crop tab and of the effect tab. */
private const val TAB_CROP: Int = 0
private const val TAB_EFFECT: Int = 1

/** Test tags of the single page editor. */
internal object ScanEditorTestTags {
    const val SCREEN: String = "scan_editor_screen"
    const val CROP_CANVAS: String = "scan_editor_crop_canvas"
    const val TAB_CROP: String = "scan_editor_tab_crop"
    const val TAB_EFFECT: String = "scan_editor_tab_effect"
    const val APPLY: String = "scan_editor_apply"
    const val CANCEL: String = "scan_editor_cancel"
    const val USE_FULL_IMAGE: String = "scan_editor_use_full_image"
    const val RESET_CROP: String = "scan_editor_reset_crop"
    const val UNDO_ALL: String = "scan_editor_undo_all"
    const val ROTATE: String = "scan_editor_rotate"
    const val RESET_ENHANCEMENT: String = "scan_editor_reset_enhancement"
    const val PREVIEW: String = "scan_editor_preview"
    const val PREVIEW_LOADING: String = "scan_editor_preview_loading"
    const val PREVIEW_FAILED: String = "scan_editor_preview_failed"
    const val PREVIEW_RETRY: String = "scan_editor_preview_retry"
    const val PREVIEW_UPDATING: String = "scan_editor_preview_updating"
    const val SOURCE: String = "scan_editor_source"
    const val SOURCE_FAILED: String = "scan_editor_source_failed"
    const val APPLY_ERROR: String = "scan_editor_apply_error"
    const val CROP_WARNING: String = "scan_editor_crop_warning"
    const val BW_FALLBACK: String = "scan_editor_bw_fallback"
    const val SLIDER_BRIGHTNESS: String = "scan_editor_slider_brightness"
    const val SLIDER_CONTRAST: String = "scan_editor_slider_contrast"
    const val SLIDER_SHARPNESS: String = "scan_editor_slider_sharpness"
    const val SLIDER_THRESHOLD: String = "scan_editor_slider_threshold"

    /** Test tag of the mode chip of one enhancement mode. */
    fun mode(mode: EnhancementMode): String = "scan_editor_mode_${mode.name.lowercase()}"
}

/** Local load state of the editor source image. */
private sealed interface EditorSourceState {
    data object Loading : EditorSourceState
    data class Ready(val bitmap: Bitmap) : EditorSourceState
    data object Failed : EditorSourceState
}

/**
 * Identity of one editor effect preview request.
 *
 * A preview result may only decide the current UI state when its request key
 * equals the key of the draft that is displayed now. The generation counter
 * alone is not enough: it rejects a *late* publication, but a result that was
 * successfully saved earlier is still in the state after the draft changed.
 * Two different drafts can also request the same enhancement mode, so comparing
 * the mode would not identify the request either.
 *
 * [retryToken] distinguishes two requests with identical draft values (a manual
 * preview retry), so a failure/retry cannot resurrect the previous result.
 */
private data class PreviewRequestKey(
    val pageId: Long,
    val corners: List<ScanPoint>,
    val enhancement: ScanEnhancementSettings,
    val quarterTurns: Int,
    val fullFrameRequested: Boolean,
    val retryToken: Int
)

/**
 * The last completed preview request of the editor.
 *
 * [Success] is the only state that may drive the BLACK_AND_WHITE fallback
 * conclusion and the threshold slider. [Failed] keeps the previous bitmap only
 * so the failure card can be drawn over it; it never reuses the previous
 * applied mode.
 */
private sealed interface PreviewState {
    val request: PreviewRequestKey

    data class Success(
        override val request: PreviewRequestKey,
        val preview: EditorPreview
    ) : PreviewState

    data class Failed(
        override val request: PreviewRequestKey,
        val lastImage: Bitmap?
    ) : PreviewState
}

/**
 * The complete single page editor.
 *
 * ### Structure
 *
 * - header: cancel, page position and the apply action;
 * - crop / effect switch;
 * - the preview area: the EXIF corrected **source** image with the crop overlay
 *   on the crop tab, the enhanced **result** on the effect tab;
 * - scrollable controls: crop actions, enhancement mode and sliders, rotation.
 *
 * ### State ownership
 *
 * This composable owns **no** page state. The uncommitted draft lives in
 * [ScannerUiState.editor] and is changed only through the callbacks below; the
 * committed [com.eidric.imagetopdf.scanner.processing.ScanPageSpec] is never
 * touched here. Closing or cancelling therefore cannot change what is exported.
 *
 * The only state owned here is presentational: which tab is open, the decoded
 * source bitmap, the latest processed preview and the transient "the move was
 * rejected" warning. Bitmaps held here are published to Compose and are
 * deliberately never recycled; closing the editor only drops the references.
 *
 * ### Async freshness
 *
 * The preview effect is keyed by a [PreviewRequestKey] (page, quad corners,
 * enhancement, rotation, the explicit full-frame intent and the retry token).
 * Every new request bumps a local generation, and a result whose generation is
 * no longer current is discarded instead of overwriting a newer preview.
 *
 * The generation counter only rejects *late* publications. The saved preview is
 * keyed as well: as soon as the draft (or the retry token) changes, the stored
 * result belongs to a different request and is treated as stale. The UI keeps
 * its bitmap (to avoid flicker) but marks it as updating and never reads its
 * applied mode.
 *
 * ### Black and white fallback
 *
 * Only a successful preview whose [PreviewRequestKey] equals the current draft
 * may decide the fallback state. When the draft asks for BLACK_AND_WHITE but that
 * current preview fell back to grayscale, the threshold slider is disabled and
 * explained. A stale, in-flight or failed request means "unknown": no old
 * conclusion is shown and the slider stays enabled.
 *
 * ### Preview failures
 *
 * A failed request is kept as [PreviewState.Failed] and always shows its failure
 * card with a retry action, even when the previous bitmap is retained as a
 * dimmed backdrop. A retry changes the request key, which immediately clears the
 * failure state and starts a new render.
 *
 * ### Rotation
 *
 * The crop tab always shows the unrotated source, because [ScanQuad] is defined
 * in the unrotated image space. Rotation is applied to the effect preview and to
 * the exported page through [ScanPageSpec.quarterTurns].
 */
@Composable
internal fun ScanEditorScreen(
    pageId: Long,
    pageNumber: Int,
    pageCount: Int,
    uri: Uri,
    draft: ScanEditorDraft,
    enabled: Boolean,
    onCancel: () -> Unit,
    onQuadChange: (List<ScanPoint>) -> Unit,
    onEnhancementChange: (ScanEnhancementSettings) -> Unit,
    onRotate: () -> Unit,
    onReset: () -> Unit,
    onUseFullFrame: () -> Unit,
    onApply: () -> Unit,
    loadSource: suspend (Long, Uri) -> Bitmap?,
    renderPreview: suspend (Long, ScanQuad, ScanEnhancementSettings, Int, Boolean) -> EditorPreview?,
    modifier: Modifier = Modifier
) {
    val applying = draft.applying
    val editable = enabled && !applying

    var tabIndex by rememberSaveable(pageId) { mutableIntStateOf(TAB_CROP) }
    var sourceRetry by remember(pageId) { mutableIntStateOf(0) }
    var sourceState by remember(pageId) {
        mutableStateOf<EditorSourceState>(EditorSourceState.Loading)
    }
    var previewState by remember(pageId) { mutableStateOf<PreviewState?>(null) }
    var previewGenerating by remember(pageId) { mutableStateOf(false) }
    var previewRetry by remember(pageId) { mutableIntStateOf(0) }
    var previewGeneration by remember(pageId) { mutableIntStateOf(0) }
    var cropWarning by remember(pageId) { mutableStateOf(false) }

    // The request identity of the draft that is displayed right now. It changes
    // as soon as the draft changes (or a retry is requested), which makes every
    // previously completed preview stale immediately, before the new render
    // even starts.
    val currentRequest = PreviewRequestKey(
        pageId = pageId,
        corners = draft.quad.corners,
        enhancement = draft.enhancement,
        quarterTurns = draft.quarterTurns,
        fullFrameRequested = draft.fullFrameRequested,
        retryToken = previewRetry
    )
    val validSuccess = (previewState as? PreviewState.Success)
        ?.takeIf { it.request == currentRequest && !previewGenerating }
    val currentFailure = (previewState as? PreviewState.Failed)
        ?.takeIf { it.request == currentRequest && !previewGenerating }
    val previewImage = when (val state = previewState) {
        is PreviewState.Success -> state.preview.bitmap
        is PreviewState.Failed -> state.lastImage
        null -> null
    }

    // The fallback conclusion may only come from a successful preview of the
    // current request. A stale result, a request in flight or a failed request
    // all mean "unknown", which keeps the threshold slider enabled.
    val blackAndWhiteFallback = validSuccess?.preview?.fellBackToGrayscale == true
    val previewFailed = currentFailure != null
    val previewUpdating = previewImage != null &&
        !previewFailed &&
        (previewGenerating || validSuccess == null)

    LaunchedEffect(pageId, uri, sourceRetry) {
        sourceState = EditorSourceState.Loading
        sourceState = try {
            val bitmap = loadSource(pageId, uri)
            if (bitmap != null) EditorSourceState.Ready(bitmap) else EditorSourceState.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            EditorSourceState.Failed
        } catch (e: Exception) {
            EditorSourceState.Failed
        }
    }

    LaunchedEffect(pageId, tabIndex, currentRequest) {
        if (tabIndex != TAB_EFFECT) return@LaunchedEffect
        val request = currentRequest
        previewGeneration += 1
        val generation = previewGeneration
        previewGenerating = true
        delay(PREVIEW_DEBOUNCE_MILLIS)
        val rendered = try {
            val requestQuad = ScanQuad.of(
                request.corners[0],
                request.corners[1],
                request.corners[2],
                request.corners[3]
            )
            renderPreview(
                request.pageId,
                requestQuad,
                request.enhancement,
                request.quarterTurns,
                request.fullFrameRequested
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
        // A late result must never replace a newer one. The generation check is
        // what makes that true even when the coroutine was cancelled between the
        // render returning and this line.
        coroutineContext.ensureActive()
        if (previewGeneration != generation) return@LaunchedEffect
        previewGenerating = false
        if (rendered != null) {
            previewState = PreviewState.Success(request, rendered)
        } else {
            // Keep the last bitmap only as a dimmed backdrop for the failure
            // card. The previous applied mode is deliberately dropped: a failed
            // request has no conclusion.
            val lastImage = when (val state = previewState) {
                is PreviewState.Success -> state.preview.bitmap
                is PreviewState.Failed -> state.lastImage
                null -> null
            }
            previewState = PreviewState.Failed(request, lastImage)
        }
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag(ScanEditorTestTags.SCREEN),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            EditorHeader(
                pageNumber = pageNumber,
                pageCount = pageCount,
                applying = applying,
                canApply = editable && draft.changed,
                onCancel = onCancel,
                onApply = onApply
            )

            draft.error?.let { code ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag(ScanEditorTestTags.APPLY_ERROR)
                ) {
                    Text(
                        text = stringResource(R.string.scan_editor_apply_failed) + " " +
                            stringResource(scanFailureMessageRes(code)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            EditorWorkspace(
                activeTab = tabIndex,
                tabs = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = tabIndex == TAB_CROP,
                            onClick = { tabIndex = TAB_CROP },
                            enabled = !applying,
                            label = { Text(text = stringResource(R.string.scan_editor_tab_crop)) },
                            modifier = Modifier.testTag(ScanEditorTestTags.TAB_CROP)
                        )
                        FilterChip(
                            selected = tabIndex == TAB_EFFECT,
                            onClick = { tabIndex = TAB_EFFECT },
                            enabled = !applying,
                            label = { Text(text = stringResource(R.string.scan_editor_tab_effect)) },
                            modifier = Modifier.testTag(ScanEditorTestTags.TAB_EFFECT)
                        )
                    }
                },
                preview = {
                    if (tabIndex == TAB_CROP) {
                        CropPanel(
                            sourceState = sourceState,
                            quad = draft.quad,
                            editable = editable,
                            onQuadChange = { points ->
                                cropWarning = false
                                onQuadChange(points)
                            },
                            onMoveRejected = { cropWarning = true },
                            onRetrySource = { sourceRetry += 1 }
                        )
                    } else {
                        EffectPanel(
                            image = previewImage,
                            generating = previewGenerating,
                            failed = previewFailed,
                            updating = previewUpdating,
                            onRetry = { previewRetry += 1 }
                        )
                    }
                },
                controls = {
                    if (tabIndex == TAB_CROP) {
                        CropControls(
                            origin = cropOriginOf(draft),
                            editable = editable,
                            warning = cropWarning,
                            onResetCrop = { onQuadChange(draft.baseSpec.quad.corners) },
                            onUseFullFrame = onUseFullFrame,
                            onUndoAll = onReset
                        )
                    } else {
                        EnhancementControls(
                            enhancement = draft.enhancement,
                            editable = editable,
                            blackAndWhiteFallback = blackAndWhiteFallback,
                            onEnhancementChange = onEnhancementChange
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    RotationControls(
                        quarterTurns = draft.quarterTurns,
                        editable = editable,
                        onRotate = onRotate
                    )
                }
            )
        }
    }
}

@Composable
private fun EditorHeader(
    pageNumber: Int,
    pageCount: Int,
    applying: Boolean,
    canApply: Boolean,
    onCancel: () -> Unit,
    onApply: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(
            onClick = onCancel,
            // Cancelling while the commit is running would leave an ambiguous
            // "applied or not" state, so the cancel action is locked until the
            // apply has finished (success closes the editor, failure returns
            // here with a message).
            enabled = !applying,
            modifier = Modifier.testTag(ScanEditorTestTags.CANCEL)
        ) {
            Text(text = stringResource(R.string.scan_editor_cancel))
        }
        Text(
            text = stringResource(R.string.scan_editor_title, pageNumber, pageCount),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        Button(
            onClick = onApply,
            enabled = canApply,
            modifier = Modifier.testTag(ScanEditorTestTags.APPLY)
        ) {
            Text(
                text = stringResource(
                    if (applying) R.string.scan_editor_applying else R.string.scan_editor_apply
                )
            )
        }
    }
}

@Composable
private fun CropPanel(
    sourceState: EditorSourceState,
    quad: ScanQuad,
    editable: Boolean,
    onQuadChange: (List<ScanPoint>) -> Unit,
    onMoveRejected: () -> Unit,
    onRetrySource: () -> Unit
) {
    when (sourceState) {
        EditorSourceState.Loading -> EditorPlaceholder(
            message = stringResource(R.string.scan_editor_source_loading),
            showProgress = true
        )

        EditorSourceState.Failed -> EditorPlaceholder(
            message = stringResource(R.string.scan_editor_source_failed),
            showProgress = false,
            actionLabel = stringResource(R.string.scan_editor_source_retry),
            onAction = onRetrySource,
            testTag = ScanEditorTestTags.SOURCE_FAILED
        )

        is EditorSourceState.Ready -> Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .testTag(ScanEditorTestTags.SOURCE)
                // A selected corner extends 12.5 dp beyond the image at full frame.
                .padding(14.dp)
        ) {
            QuadEditor(
                bitmap = sourceState.bitmap,
                quad = quad,
                enabled = editable,
                onQuadChange = onQuadChange,
                onMoveRejected = onMoveRejected,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun EffectPanel(
    image: Bitmap?,
    generating: Boolean,
    failed: Boolean,
    updating: Boolean,
    onRetry: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        if (image != null) {
            val imageBitmap = remember(image) { image.asImageBitmap() }
            Image(
                bitmap = imageBitmap,
                contentDescription = stringResource(R.string.scan_editor_preview_description),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(if (failed) 0.35f else 1f)
                    .testTag(ScanEditorTestTags.PREVIEW)
            )
        }

        // The failure card is drawn above the (dimmed) last bitmap and is
        // deliberately independent of `image != null`: a failed request must
        // always remain visible and retryable.
        if (failed) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(16.dp)
                    .testTag(ScanEditorTestTags.PREVIEW_FAILED)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp)
                ) {
                    Text(
                        text = stringResource(R.string.scan_editor_preview_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag(ScanEditorTestTags.PREVIEW_RETRY)
                    ) {
                        Text(text = stringResource(R.string.scan_editor_preview_retry))
                    }
                }
            }
        } else if (image == null) {
            EditorPlaceholder(
                message = stringResource(R.string.scan_editor_preview_loading),
                showProgress = generating,
                testTag = ScanEditorTestTags.PREVIEW_LOADING
            )
        }

        // While a new request runs (or the retained bitmap is already known to
        // be stale) the image is explicitly marked as not representing the
        // current draft.
        if (updating && image != null) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .testTag(ScanEditorTestTags.PREVIEW_UPDATING)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.scan_editor_preview_updating),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
}

@Composable
private fun CropControls(
    origin: QuadOrigin,
    editable: Boolean,
    warning: Boolean,
    onResetCrop: () -> Unit,
    onUseFullFrame: () -> Unit,
    onUndoAll: () -> Unit
) {
    Text(
        text = stringResource(cropOriginLabelRes(origin)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(6.dp))
    Text(
        text = stringResource(R.string.scan_editor_crop_hint),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Text(
        text = stringResource(R.string.scan_editor_crop_rotation_note),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(8.dp))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = onResetCrop,
            enabled = editable,
            modifier = Modifier.testTag(ScanEditorTestTags.RESET_CROP)
        ) {
            Text(text = stringResource(R.string.scan_editor_crop_reset))
        }
        OutlinedButton(
            onClick = onUseFullFrame,
            enabled = editable,
            modifier = Modifier.testTag(ScanEditorTestTags.USE_FULL_IMAGE)
        ) {
            Text(text = stringResource(R.string.scan_editor_use_full_image))
        }
    }
    TextButton(
        onClick = onUndoAll,
        enabled = editable,
        modifier = Modifier.testTag(ScanEditorTestTags.UNDO_ALL)
    ) {
        Text(text = stringResource(R.string.scan_editor_undo_all))
    }
    if (warning) {
        Text(
            text = stringResource(R.string.scan_editor_crop_invalid),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag(ScanEditorTestTags.CROP_WARNING)
        )
    }
}

@Composable
private fun EnhancementControls(
    enhancement: ScanEnhancementSettings,
    editable: Boolean,
    blackAndWhiteFallback: Boolean,
    onEnhancementChange: (ScanEnhancementSettings) -> Unit
) {
    Text(
        text = stringResource(R.string.scan_editor_enhancement),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(modifier = Modifier.height(4.dp))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (mode in EnhancementAdjustments.MODES_IN_DISPLAY_ORDER) {
            FilterChip(
                selected = enhancement.mode == mode,
                onClick = { onEnhancementChange(enhancement.copy(mode = mode)) },
                enabled = editable,
                label = { Text(text = stringResource(enhancementModeLabelRes(mode))) },
                modifier = Modifier.testTag(ScanEditorTestTags.mode(mode))
            )
        }
    }

    val available = EnhancementAdjustments.availableParameters(enhancement.mode)
    if (available.isEmpty()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.scan_editor_original_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (EnhancementParameter.BRIGHTNESS in available) {
        AdjustmentSlider(
            label = stringResource(R.string.scan_editor_brightness),
            value = EnhancementAdjustments.brightnessOf(enhancement),
            range = -1f..1f,
            enabled = editable,
            testTag = ScanEditorTestTags.SLIDER_BRIGHTNESS,
            onValueChange = { value ->
                onEnhancementChange(EnhancementAdjustments.withBrightness(enhancement, value))
            }
        )
    }
    if (EnhancementParameter.CONTRAST in available) {
        AdjustmentSlider(
            label = stringResource(R.string.scan_editor_contrast),
            value = EnhancementAdjustments.contrastOf(enhancement),
            range = -1f..1f,
            enabled = editable,
            testTag = ScanEditorTestTags.SLIDER_CONTRAST,
            onValueChange = { value ->
                onEnhancementChange(EnhancementAdjustments.withContrast(enhancement, value))
            }
        )
    }
    if (EnhancementParameter.SHARPNESS in available) {
        AdjustmentSlider(
            label = stringResource(R.string.scan_editor_sharpness),
            value = EnhancementAdjustments.sharpnessOf(enhancement),
            range = 0f..EnhancementAdjustments.SHARPNESS_MAX,
            enabled = editable,
            testTag = ScanEditorTestTags.SLIDER_SHARPNESS,
            onValueChange = { value ->
                onEnhancementChange(EnhancementAdjustments.withSharpness(enhancement, value))
            }
        )
    }
    if (EnhancementParameter.THRESHOLD_BIAS in available) {
        AdjustmentSlider(
            label = stringResource(R.string.scan_editor_threshold),
            value = EnhancementAdjustments.thresholdBiasOf(enhancement),
            range = -1f..1f,
            // A page that fell back to grayscale never runs the binarizer, so the
            // threshold offset cannot change one pixel. Disabling it is the only
            // honest state; the note below explains why.
            enabled = editable && !blackAndWhiteFallback,
            testTag = ScanEditorTestTags.SLIDER_THRESHOLD,
            onValueChange = { value ->
                onEnhancementChange(EnhancementAdjustments.withThresholdBias(enhancement, value))
            }
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.scan_editor_bw_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (blackAndWhiteFallback) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.scan_editor_bw_fallback),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(ScanEditorTestTags.BW_FALLBACK)
            )
        }
    }

    TextButton(
        onClick = {
            onEnhancementChange(
                EnhancementAdjustments.defaultSettingsFor(enhancement.mode)
            )
        },
        enabled = editable,
        modifier = Modifier.testTag(ScanEditorTestTags.RESET_ENHANCEMENT)
    ) {
        Text(text = stringResource(R.string.scan_editor_enhancement_reset))
    }
}

@Composable
private fun AdjustmentSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    testTag: String,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, style = MaterialTheme.typography.bodySmall)
            Text(
                text = percentLabel(value),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            enabled = enabled,
            modifier = Modifier
                .testTag(testTag)
                .semantics {
                    contentDescription = label
                    stateDescription = percentLabel(value)
                }
        )
    }
}

@Composable
private fun RotationControls(
    quarterTurns: Int,
    editable: Boolean,
    onRotate: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedButton(
            onClick = onRotate,
            enabled = editable,
            modifier = Modifier.testTag(ScanEditorTestTags.ROTATE)
        ) {
            Text(text = stringResource(R.string.scan_editor_rotate))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = stringResource(
                R.string.scan_editor_rotation_value,
                (quarterTurns % 4) * 90
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun EditorPlaceholder(
    message: String,
    showProgress: Boolean,
    testTag: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (showProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.5.dp
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (actionLabel != null && onAction != null) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = onAction) {
                    Text(text = actionLabel)
                }
            }
        }
    }
}

/** Integer percent of a normalized slider value; locale independent on purpose. */
private fun percentLabel(value: Float): String {
    val percent = (value * 100f).roundToInt()
    return if (percent > 0) "+$percent%" else "$percent%"
}

/**
 * Where the *draft* crop currently comes from, for the label under the preview.
 *
 * The label follows the crop **intent**, not the corner coordinates: an AUTO page
 * whose detected quad already equals the complete image keeps showing "automatic"
 * until the user explicitly asks for the whole image. A manual corner move, or a
 * requested full frame whose committed origin differs, is a decision of its own.
 */
private fun cropOriginOf(draft: ScanEditorDraft): QuadOrigin = when {
    !draft.cropIntentChanged -> draft.baseSpec.quadOrigin
    ScanPageSpec.isFullFrame(draft.quad) -> QuadOrigin.FULL_FRAME
    else -> QuadOrigin.MANUAL
}

@StringRes
private fun cropOriginLabelRes(origin: QuadOrigin): Int = when (origin) {
    QuadOrigin.AUTO -> R.string.scan_editor_crop_origin_auto
    QuadOrigin.MANUAL -> R.string.scan_editor_crop_origin_manual
    QuadOrigin.FULL_FRAME -> R.string.scan_editor_crop_origin_full
}

@StringRes
private fun enhancementModeLabelRes(mode: EnhancementMode): Int = when (mode) {
    EnhancementMode.ORIGINAL -> R.string.scan_editor_mode_original
    EnhancementMode.AUTO_COLOR -> R.string.scan_editor_mode_auto_color
    EnhancementMode.GRAYSCALE -> R.string.scan_editor_mode_grayscale
    EnhancementMode.BLACK_AND_WHITE -> R.string.scan_editor_mode_black_and_white
}
