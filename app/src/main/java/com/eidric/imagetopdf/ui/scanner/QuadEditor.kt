package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlin.math.roundToInt

/** Touch target radius of a crop corner handle. */
internal val QUAD_HANDLE_TOUCH_RADIUS = 24.dp

/**
 * The crop surface: the EXIF corrected source image plus the four corner crop
 * overlay and the drag interaction.
 *
 * ### What is drawn
 *
 * - the *unrotated, unrectified* source image, fitted into the canvas by
 *   [PreviewLayout] (the user's rotation is a property of the page spec and is
 *   applied to the result, not to this editor view);
 * - a translucent mask outside the crop;
 * - the four crop edges and the four corner handles, the dragged one highlighted.
 *
 * The image, the overlay and the pointer handling all use the same
 * [PreviewLayout] instance, so the drawn corner and its touch target can never
 * drift apart.
 *
 * ### Dragging
 *
 * Only the crop overlay changes while a finger is down: the image is not
 * re-decoded, no perspective transform runs, no detector runs and no tone
 * statistics are re-measured. Every accepted move is reported through
 * [onQuadChange]; a move that would make the quad invalid keeps the last valid
 * quad and reports [onMoveRejected] once so the screen can explain it.
 *
 * The gesture block is *not* keyed on the current quad (only on the layout and
 * the enabled flag): keying it on the quad would restart the pointer handler on
 * every accepted move and abort the drag in progress. The latest quad is read
 * through [rememberUpdatedState] instead.
 */
@Composable
internal fun QuadEditor(
    bitmap: Bitmap,
    quad: ScanQuad,
    enabled: Boolean,
    onQuadChange: (List<ScanPoint>) -> Unit,
    onMoveRejected: () -> Unit,
    modifier: Modifier = Modifier,
    accentColor: Color = MaterialTheme.colorScheme.primary
) {
    val currentQuad by rememberUpdatedState(quad)
    val currentOnQuadChange by rememberUpdatedState(onQuadChange)
    val currentOnRejected by rememberUpdatedState(onMoveRejected)
    var activeCorner by remember { mutableStateOf<QuadCorner?>(null) }
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }

    BoxWithConstraints(modifier = modifier) {
        val canvasWidth = constraints.maxWidth.toFloat()
        val canvasHeight = constraints.maxHeight.toFloat()
        val layout = remember(imageBitmap.width, imageBitmap.height, canvasWidth, canvasHeight) {
            PreviewLayout.of(
                imageWidth = imageBitmap.width,
                imageHeight = imageBitmap.height,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .testTag(ScanEditorTestTags.CROP_CANVAS)
                .pointerInput(layout, enabled) {
                    if (!enabled || !layout.isValid) return@pointerInput
                    val hitRadius = QUAD_HANDLE_TOUCH_RADIUS.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val corner = cornerAt(
                            layout = layout,
                            quad = currentQuad,
                            x = down.position.x,
                            y = down.position.y,
                            radiusPx = hitRadius
                        ) ?: return@awaitEachGesture

                        down.consume()
                        activeCorner = corner
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val normalized = layout.toNormalized(
                                    canvasX = change.position.x,
                                    canvasY = change.position.y
                                )
                                // Re-read the latest quad so a fast sequence of
                                // moves is applied to the newest valid geometry.
                                val result = QuadDraft.of(currentQuad).moveCorner(
                                    corner = corner,
                                    point = normalized,
                                    imageWidth = layout.imageWidth,
                                    imageHeight = layout.imageHeight
                                )
                                if (result.accepted) {
                                    currentOnQuadChange(result.draft.corners)
                                } else {
                                    currentOnRejected()
                                }
                                change.consume()
                            }
                        } finally {
                            activeCorner = null
                        }
                    }
                }
        ) {
            if (!layout.isValid) return@Canvas

            drawImage(
                image = imageBitmap,
                dstOffset = IntOffset(
                    layout.offsetX.roundToInt(),
                    layout.offsetY.roundToInt()
                ),
                dstSize = IntSize(
                    layout.drawWidth.roundToInt(),
                    layout.drawHeight.roundToInt()
                )
            )

            val corners = (0 until 4).map { index ->
                layout.toCanvas(quad.corners[index])
            }
            val outline = Path().apply {
                moveTo(corners[0].x, corners[0].y)
                lineTo(corners[1].x, corners[1].y)
                lineTo(corners[2].x, corners[2].y)
                lineTo(corners[3].x, corners[3].y)
                close()
            }

            // The mask covers the whole drawn image except the crop, so the part
            // that will be cut away is visibly dimmed. EvenOdd fill makes the
            // winding direction of the two sub paths irrelevant.
            val left = layout.offsetX
            val top = layout.offsetY
            val right = layout.offsetX + layout.drawWidth
            val bottom = layout.offsetY + layout.drawHeight
            val mask = Path().apply {
                fillType = PathFillType.EvenOdd
                moveTo(left, top)
                lineTo(right, top)
                lineTo(right, bottom)
                lineTo(left, bottom)
                close()
                addPath(outline)
            }
            drawPath(path = mask, color = Color.Black.copy(alpha = 0.45f))

            drawPath(
                path = outline,
                color = accentColor,
                style = Stroke(width = 2.dp.toPx())
            )

            for (corner in QuadCorner.entries) {
                val drawn = corners[corner.ordinal]
                val selected = corner == activeCorner
                val outerRadius = if (selected) 11.dp.toPx() else 9.dp.toPx()
                drawCircle(
                    color = Color.White,
                    radius = outerRadius,
                    center = Offset(drawn.x, drawn.y)
                )
                drawCircle(
                    color = accentColor,
                    radius = outerRadius,
                    center = Offset(drawn.x, drawn.y),
                    style = Stroke(width = if (selected) 3.dp.toPx() else 2.dp.toPx())
                )
            }
        }
    }
}
