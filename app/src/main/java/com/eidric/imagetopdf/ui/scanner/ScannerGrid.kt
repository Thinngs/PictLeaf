package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.eidric.imagetopdf.R
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.ui.main.CloseGlyph
import com.eidric.imagetopdf.ui.main.ImageThumbnail
import com.eidric.imagetopdf.ui.main.PhotoGlyph
import com.eidric.imagetopdf.ui.main.SelectedImage

/** Test tags of the scanner grid, its status panel and its dialogs. */
internal object ScannerGridTestTags {
    const val GRID: String = "scanner_grid"
    const val STATUS: String = "scanner_status"
    const val REVIEW_DIALOG: String = "scanner_review_dialog"
    const val FAILURE_DIALOG: String = "scanner_failure_dialog"
    const val REVIEW_PREVIEW_PLACEHOLDER: String = "scanner_review_preview_placeholder"

    fun page(imageId: Long): String = "scanner_page_$imageId"

    fun edit(imageId: Long): String = "scanner_edit_$imageId"
}

/**
 * Pure UI projection of the session for the status header.
 *
 * This is deliberately a projection only: it never changes a page state and it
 * counts in the authoritative image order. Pages that are not bound yet count as
 * waiting instead of disappearing from the total.
 */
internal data class ScannerProgress(
    val total: Int,
    val ready: Int,
    val processing: Int,
    val pendingReview: Int,
    val failed: Int,
    val waiting: Int
)

internal fun scannerProgressOf(
    images: List<SelectedImage>,
    state: ScannerUiState
): ScannerProgress {
    var ready = 0
    var processing = 0
    var pendingReview = 0
    var failed = 0
    var waiting = 0

    for (image in images) {
        when (val page = state.pages[image.id]) {
            null, ScanPageState.Unscanned -> waiting++
            ScanPageState.Queued, ScanPageState.Processing -> processing++
            is ScanPageState.Failed -> failed++
            is ScanPageState.Ready -> {
                ready++
                if (page.review == ReviewState.PENDING) pendingReview++
            }
        }
    }

    return ScannerProgress(
        total = images.size,
        ready = ready,
        processing = processing,
        pendingReview = pendingReview,
        failed = failed,
        waiting = waiting
    )
}

/**
 * Mirrors the preconditions of [ScannerViewModel.buildExportPages] for the UI.
 *
 * The export button must never look enabled for a list that the ViewModel would
 * refuse to snapshot. Using the same facts (complete map, matching ids and URIs,
 * no pending MEDIUM review) keeps the button and the click consistent.
 */
internal fun canBuildScannerExport(
    images: List<SelectedImage>,
    state: ScannerUiState
): Boolean {
    if (state.restore != ScannerRestoreState.Ready) return false
    if (images.isEmpty() || images.size != state.pages.size) return false

    val seen = HashSet<Long>(images.size)
    for (image in images) {
        if (!seen.add(image.id)) return false
        val page = state.pages[image.id] as? ScanPageState.Ready ?: return false
        if (page.review == ReviewState.PENDING) return false
        if (page.spec.imageId != image.id) return false
        if (page.spec.uri != image.uri) return false
    }
    return true
}

/**
 * Header of the scanner mode: selected count, scan progress, blocking reason and
 * the non-blocking persistence warning.
 */
@Composable
internal fun ScannerStatusPanel(
    images: List<SelectedImage>,
    state: ScannerUiState,
    modifier: Modifier = Modifier
) {
    val progress = scannerProgressOf(images, state)
    val pendingText = if (progress.pendingReview > 0) {
        stringResource(R.string.scan_pending_count, progress.pendingReview)
    } else {
        null
    }
    val failedText = if (progress.failed > 0) {
        stringResource(R.string.scan_failed_count, progress.failed)
    } else {
        null
    }
    val processingText = if (progress.processing > 0) {
        stringResource(R.string.scan_processing_count, progress.processing)
    } else {
        null
    }
    val details = listOfNotNull(pendingText, failedText, processingText)

    val canExport = canBuildScannerExport(images, state)
    val blockText = exportBlockMessage(state, canExport)

    val failure = state.persistence.lastFailure
    val persistenceText = when (failure) {
        null -> null
        is ScanPersistenceFailure.Incomplete ->
            stringResource(R.string.scan_persistence_incomplete, failure.omittedImageIds.size)
        ScanPersistenceFailure.StorageWriteFailed,
        ScanPersistenceFailure.Unexpected ->
            stringResource(R.string.scan_persistence_failed)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .testTag(ScannerGridTestTags.STATUS)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.selected_count, images.size),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.scan_progress, progress.ready, progress.total),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (details.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = details.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = blockText,
            style = MaterialTheme.typography.labelMedium,
            color = if (state.exportBlock == ExportBlock.None) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.primary
            }
        )

        if (persistenceText != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = persistenceText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun exportBlockMessage(state: ScannerUiState, canExport: Boolean): String =
    when (val block = state.exportBlock) {
        ExportBlock.Restoring -> stringResource(R.string.scan_restoring)
        ExportBlock.NoImages -> stringResource(R.string.scan_no_images_hint)
        ExportBlock.Processing -> stringResource(R.string.scan_processing_hint)
        is ExportBlock.Failed -> stringResource(R.string.scan_failed_hint, block.count)
        is ExportBlock.PendingReview -> stringResource(R.string.scan_pending_hint, block.count)
        ExportBlock.None -> if (canExport) {
            stringResource(R.string.scan_ready_to_export)
        } else {
            stringResource(R.string.scan_syncing)
        }
    }

/**
 * The scanner mode page list.
 *
 * [images] is the single ordering authority (owned by `SelectedImagesState`);
 * [pages] is only a lookup by image id, never iterated for layout. The stable
 * Compose key is the image id, so duplicate URIs stay independent pages.
 *
 * Every [ScanPageState.Ready] tile carries an explicit "edit" entry, because the
 * manual crop editor must be discoverable for HIGH, MEDIUM (pending or
 * confirmed), NOT_FOUND and already edited pages alike. The tile body keeps its
 * existing meaning (open the confirmation panel of a pending page, the failure
 * panel of a failed page), so adding the editor did not overload it.
 */
@Composable
internal fun ScannerGrid(
    images: List<SelectedImage>,
    pages: Map<Long, ScanPageState>,
    enabled: Boolean,
    onRemoveImage: (Long) -> Unit,
    onOpenPage: (Long) -> Unit,
    onEditPage: (Long) -> Unit,
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(144.dp),
        modifier = modifier.testTag(ScannerGridTestTags.GRID),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Long warnings must scroll with the pages on short landscape windows.
        if (header != null) {
            item(span = { GridItemSpan(maxLineSpan) }) { header() }
        }
        itemsIndexed(
            items = images,
            key = { _, image -> image.id }
        ) { index, image ->
            val page = pages[image.id] ?: ScanPageState.Unscanned
            ScannerPageTile(
                image = image,
                pageNumber = index + 1,
                state = page,
                enabled = enabled,
                onRemove = { onRemoveImage(image.id) },
                onOpen = { onOpenPage(image.id) },
                onEdit = { onEditPage(image.id) }
            )
        }
    }
}

@Composable
private fun ScannerPageTile(
    image: SelectedImage,
    pageNumber: Int,
    state: ScanPageState,
    enabled: Boolean,
    onRemove: () -> Unit,
    onOpen: () -> Unit,
    onEdit: () -> Unit
) {
    val statusRes = statusLabelRes(state)
    val hintRes = when {
        state is ScanPageState.Failed -> R.string.scan_tap_to_fix
        state is ScanPageState.Ready && state.review == ReviewState.PENDING ->
            R.string.scan_tap_to_confirm
        else -> null
    }
    val statusText = if (hintRes != null) {
        stringResource(statusRes) + " · " + stringResource(hintRes)
    } else {
        stringResource(statusRes)
    }
    val openable = hintRes != null
    val readyThumbnail = (state as? ScanPageState.Ready)?.thumbnail

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled && openable, onClick = onOpen)
            .testTag(ScannerGridTestTags.page(image.id))
    ) {
        when {
            readyThumbnail != null -> {
                val imageBitmap = remember(readyThumbnail) { readyThumbnail.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = stringResource(
                        R.string.scan_page_image_description,
                        pageNumber
                    ),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }

            state is ScanPageState.Ready -> ScannerPreviewPlaceholder()

            else -> {
                ImageThumbnail(
                    uri = image.uri,
                    contentDescription = stringResource(
                        R.string.scan_page_image_description,
                        pageNumber
                    ),
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (state is ScanPageState.Processing) 0.55f else 1f)
                )
            }
        }

        if (state is ScanPageState.Processing) {
            CircularProgressIndicator(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(26.dp),
                strokeWidth = 2.5.dp
            )
        }

        // A pending MEDIUM crop and a failed page get an explicit, colored badge
        // so the state is visible even when the page preview is dark.
        val badgeLabelRes = when {
            state is ScanPageState.Ready && state.review == ReviewState.PENDING ->
                R.string.scan_status_pending_review

            state is ScanPageState.Failed -> R.string.scan_status_failed

            else -> null
        }
        if (badgeLabelRes != null) {
            val isFailure = state is ScanPageState.Failed
            Surface(
                color = if (isFailure) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.tertiaryContainer
                },
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
            ) {
                Text(
                    text = stringResource(badgeLabelRes),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isFailure) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    },
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }

        ScannerDeleteButton(
            contentDescription = stringResource(R.string.scan_delete_page, pageNumber),
            enabled = enabled,
            onClick = onRemove,
            modifier = Modifier.align(Alignment.TopEnd)
        )

        if (state is ScanPageState.Ready) {
            ScannerEditButton(
                label = stringResource(R.string.scan_editor_edit),
                contentDescription = stringResource(
                    R.string.scan_editor_edit_page_description,
                    pageNumber
                ),
                enabled = enabled,
                onClick = onEdit,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .testTag(ScannerGridTestTags.edit(image.id))
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                // Keep the bottom-end corner free for the edit entry so the
                // status chip can never cover it.
                .padding(start = 8.dp, end = 60.dp, bottom = 8.dp)
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.55f),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = statusText,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Surface(
                color = Color.Black.copy(alpha = 0.55f),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = pageNumber.toString(),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun ScannerEditButton(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ScannerPreviewPlaceholder() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            PhotoGlyph(
                modifier = Modifier.size(32.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.scan_thumbnail_placeholder),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ScannerDeleteButton(
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.semantics { this.contentDescription = contentDescription }
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .alpha(if (enabled) 1f else 0.38f)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center
        ) {
            CloseGlyph(
                modifier = Modifier.size(12.dp),
                color = Color.White
            )
        }
    }
}

@StringRes
private fun statusLabelRes(state: ScanPageState): Int = when (state) {
    ScanPageState.Unscanned -> R.string.scan_status_waiting
    ScanPageState.Queued -> R.string.scan_status_queued
    ScanPageState.Processing -> R.string.scan_status_processing
    is ScanPageState.Failed -> R.string.scan_status_failed
    is ScanPageState.Ready -> when {
        state.review == ReviewState.PENDING -> R.string.scan_status_pending_review
        state.review == ReviewState.CONFIRMED -> R.string.scan_status_confirmed
        state.spec.quadOrigin == QuadOrigin.FULL_FRAME -> R.string.scan_status_full_image
        else -> R.string.scan_status_ready
    }
}

/** Reason shown to the user for a failed page; never the raw exception. */
@StringRes
internal fun scanFailureMessageRes(code: ScanFailureCode): Int = when (code) {
    ScanFailureCode.OUT_OF_MEMORY -> R.string.scan_failure_out_of_memory
    ScanFailureCode.SOURCE_UNREADABLE -> R.string.scan_failure_source_unreadable
    ScanFailureCode.COLOR_SPACE_UNSUPPORTED -> R.string.scan_failure_color_space
    ScanFailureCode.DECODE_FAILED -> R.string.scan_failure_decode
    ScanFailureCode.INVALID_IMAGE_SIZE -> R.string.scan_failure_invalid_size
    ScanFailureCode.DETECTION_FAILED -> R.string.scan_failure_detection
    ScanFailureCode.TRANSFORM_FAILED -> R.string.scan_failure_transform
    ScanFailureCode.ENHANCEMENT_FAILED -> R.string.scan_failure_enhancement
    ScanFailureCode.INVALID_OUTPUT -> R.string.scan_failure_invalid_output
    ScanFailureCode.UNEXPECTED -> R.string.scan_failure_unexpected
}

/**
 * Per page confirmation of a MEDIUM automatic crop.
 *
 * Accepting the automatic crop keeps it unchanged; "adjust crop manually" opens
 * the single page editor, where a valid manual crop (or the full image) clears
 * the pending confirmation by committing `quadOrigin = MANUAL`/`FULL_FRAME` with
 * `reviewConfirmed = true`.
 */
@Composable
internal fun ScannerReviewDialog(
    image: SelectedImage,
    pageNumber: Int,
    page: ScanPageState.Ready,
    onDismiss: () -> Unit,
    onAccept: () -> Unit,
    onUseFullImage: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    onEditCrop: (() -> Unit)? = null
) {
    val secondaryActions = listOfNotNull(
        onEditCrop?.let { action -> R.string.scan_editor_edit_crop to action },
        R.string.scan_use_full_image to onUseFullImage,
        R.string.scan_retry to onRetry
    )
    ScannerActionDialog(
        tag = ScannerGridTestTags.REVIEW_DIALOG,
        title = stringResource(R.string.scan_review_title, pageNumber),
        image = image,
        thumbnail = page.thumbnail,
        pageNumber = pageNumber,
        message = stringResource(R.string.scan_review_message, pageNumber),
        details = listOf(
            stringResource(R.string.scan_confidence_medium),
            stringResource(
                if (page.review == ReviewState.CONFIRMED) {
                    R.string.scan_review_status_confirmed
                } else {
                    R.string.scan_review_status_pending
                }
            )
        ),
        showOriginalWhenMissing = false,
        primaryActionEnabled = page.thumbnail != null,
        primaryLabelRes = R.string.scan_accept_auto_crop,
        onPrimary = onAccept,
        secondaryActions = secondaryActions,
        destructiveLabelRes = R.string.scan_remove_page,
        onDestructive = onRemove,
        onDismiss = onDismiss
    )
}

/** Failure details and recovery actions of one page. */
@Composable
internal fun ScannerFailureDialog(
    image: SelectedImage,
    pageNumber: Int,
    page: ScanPageState.Failed,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onUseFullImage: () -> Unit,
    onRemove: () -> Unit
) {
    ScannerActionDialog(
        tag = ScannerGridTestTags.FAILURE_DIALOG,
        title = stringResource(R.string.scan_failure_title, pageNumber),
        image = image,
        thumbnail = null,
        pageNumber = pageNumber,
        message = stringResource(scanFailureMessageRes(page.code)),
        details = emptyList(),
        showOriginalWhenMissing = true,
        primaryLabelRes = R.string.scan_retry,
        onPrimary = onRetry,
        secondaryActions = listOf(
            R.string.scan_use_full_image to onUseFullImage
        ),
        destructiveLabelRes = R.string.scan_remove_page,
        onDestructive = onRemove,
        onDismiss = onDismiss
    )
}

@Composable
private fun ScannerActionDialog(
    tag: String,
    title: String,
    image: SelectedImage,
    thumbnail: Bitmap?,
    pageNumber: Int,
    message: String,
    details: List<String>,
    showOriginalWhenMissing: Boolean,
    @StringRes primaryLabelRes: Int,
    primaryActionEnabled: Boolean = true,
    onPrimary: () -> Unit,
    secondaryActions: List<Pair<Int, () -> Unit>>,
    @StringRes destructiveLabelRes: Int,
    onDestructive: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 6.dp,
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .heightIn(max = 600.dp)
                    .testTag(tag)
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        when {
                            thumbnail != null -> {
                                val imageBitmap = remember(thumbnail) {
                                    thumbnail.asImageBitmap()
                                }
                                Image(
                                    bitmap = imageBitmap,
                                    contentDescription = stringResource(
                                        R.string.scan_page_image_description,
                                        pageNumber
                                    ),
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }

                            showOriginalWhenMissing -> {
                                ImageThumbnail(
                                    uri = image.uri,
                                    contentDescription = stringResource(
                                        R.string.scan_page_image_description,
                                        pageNumber
                                    ),
                                    modifier = Modifier.fillMaxSize()
                                )
                            }

                            else -> ScannerReviewPreviewPlaceholder()
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    for (detail in details) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = onPrimary,
                        enabled = primaryActionEnabled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(primaryLabelRes),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    for ((labelRes, action) in secondaryActions) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = action,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(text = stringResource(labelRes))
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(
                        onClick = onDestructive,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(destructiveLabelRes),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = stringResource(R.string.scan_close))
                    }
                }
            }
        }
    }
}

/**
 * Shown instead of the original image while a MEDIUM page has no committed crop
 * preview. Accepting the automatic crop stays disabled until the real preview is
 * published, so the user never confirms a crop they have not seen.
 */
@Composable
private fun ScannerReviewPreviewPlaceholder() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag(ScannerGridTestTags.REVIEW_PREVIEW_PLACEHOLDER),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.5.dp
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.scan_review_preview_pending),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}
