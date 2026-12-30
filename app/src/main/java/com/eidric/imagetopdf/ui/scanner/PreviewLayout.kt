package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlin.math.hypot
import kotlin.math.min

/** A point in Compose Canvas / pointer coordinates. */
internal data class CanvasPoint(val x: Float, val y: Float)

/**
 * The fit (`ContentScale.Fit`) placement of one image inside one canvas.
 *
 * ### Coordinate spaces
 *
 * | space | meaning |
 * |---|---|
 * | S1 | pixels of the EXIF corrected editor source image |
 * | S2 | normalized crop coordinates used by [ScanQuad], both in `[0, 1]` |
 * | S4 | Compose Canvas pixels |
 * | S5 | pointer input pixels (the same space as S4) |
 *
 * This class is the single place where S1/S2 and S4/S5 are converted into each
 * other, so the image drawing, the crop overlay and the touch handling cannot
 * disagree. It is pure Kotlin: no Android or Compose type is needed, which keeps
 * every rule below host-testable.
 *
 * ```
 * scale     = min(canvasW / imageW, canvasH / imageH)
 * drawW     = imageW * scale
 * drawH     = imageH * scale
 * offsetX   = (canvasW - drawW) / 2      // letterbox / pillarbox
 * offsetY   = (canvasH - drawH) / 2
 *
 * canvasX   = offsetX + normalizedX * drawW
 * normalizedX = clamp((canvasX - offsetX) / drawW, 0, 1)
 * ```
 *
 * ### Invalid input
 *
 * A zero/negative image or canvas size, or a non-finite value, produces an
 * [isValid] `false` layout whose mappings return finite, clamped values. The
 * editor renders a placeholder in that state instead of computing `NaN`,
 * `Infinity` or dividing by zero.
 *
 * The layout never rounds on its own: offsets and sizes are kept as floats and
 * rounded exactly once, by the drawing code that needs integer pixels. Two
 * independent roundings would let the overlay drift from the image.
 */
internal data class PreviewLayout(
    val imageWidth: Int,
    val imageHeight: Int,
    val canvasWidth: Float,
    val canvasHeight: Float,
    val drawWidth: Float,
    val drawHeight: Float,
    val offsetX: Float,
    val offsetY: Float,
    val isValid: Boolean
) {

    /** Canvas pixels per image pixel; `0` for an invalid layout. */
    val scale: Float
        get() = if (isValid && imageWidth > 0) drawWidth / imageWidth.toFloat() else 0f

    /** S2 -> S4 horizontally. A non-finite input maps to the left edge. */
    fun canvasXOf(normalizedX: Float): Float {
        if (!normalizedX.isFinite()) return offsetX
        return offsetX + normalizedX.coerceIn(0f, 1f) * drawWidth
    }

    /** S2 -> S4 vertically. A non-finite input maps to the top edge. */
    fun canvasYOf(normalizedY: Float): Float {
        if (!normalizedY.isFinite()) return offsetY
        return offsetY + normalizedY.coerceIn(0f, 1f) * drawHeight
    }

    /** S4 -> S2 horizontally; clamped into the image. */
    fun normalizedXOf(canvasX: Float): Float {
        if (!isValid || drawWidth <= 0f) return 0f
        if (!canvasX.isFinite()) return 0f
        return ((canvasX - offsetX) / drawWidth).coerceIn(0f, 1f)
    }

    /** S4 -> S2 vertically; clamped into the image. */
    fun normalizedYOf(canvasY: Float): Float {
        if (!isValid || drawHeight <= 0f) return 0f
        if (!canvasY.isFinite()) return 0f
        return ((canvasY - offsetY) / drawHeight).coerceIn(0f, 1f)
    }

    /** S4/S5 -> S2. A touch outside the image is clamped onto its nearest edge. */
    fun toNormalized(canvasX: Float, canvasY: Float): ScanPoint =
        ScanPoint(normalizedXOf(canvasX), normalizedYOf(canvasY))

    /** S2 -> S4. */
    fun toCanvas(normalized: ScanPoint): CanvasPoint =
        CanvasPoint(canvasXOf(normalized.x), canvasYOf(normalized.y))

    companion object {

        /** The safe placeholder layout used for invalid sizes. */
        val INVALID: PreviewLayout = PreviewLayout(
            imageWidth = 0,
            imageHeight = 0,
            canvasWidth = 0f,
            canvasHeight = 0f,
            drawWidth = 0f,
            drawHeight = 0f,
            offsetX = 0f,
            offsetY = 0f,
            isValid = false
        )

        /** Builds the fit layout of a `imageWidth x imageHeight` image in a canvas. */
        fun of(
            imageWidth: Int,
            imageHeight: Int,
            canvasWidth: Float,
            canvasHeight: Float
        ): PreviewLayout {
            if (imageWidth <= 0 || imageHeight <= 0) return INVALID
            if (!canvasWidth.isFinite() || !canvasHeight.isFinite()) return INVALID
            if (canvasWidth <= 0f || canvasHeight <= 0f) return INVALID

            val scale = min(
                canvasWidth / imageWidth.toFloat(),
                canvasHeight / imageHeight.toFloat()
            )
            if (!scale.isFinite() || scale <= 0f) return INVALID

            val drawWidth = imageWidth.toFloat() * scale
            val drawHeight = imageHeight.toFloat() * scale
            if (!drawWidth.isFinite() || !drawHeight.isFinite()) return INVALID
            if (drawWidth <= 0f || drawHeight <= 0f) return INVALID

            return PreviewLayout(
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
                drawWidth = drawWidth,
                drawHeight = drawHeight,
                offsetX = (canvasWidth - drawWidth) / 2f,
                offsetY = (canvasHeight - drawHeight) / 2f,
                isValid = true
            )
        }
    }
}

/**
 * Finds the crop corner within [radiusPx] of a touch position.
 *
 * The distance is measured in Canvas space between the touch and the *drawn*
 * corner, so a fixed dp radius gives the same physical target on a low density
 * and a high density screen. When two corners are closer than the radius (a very
 * small crop), the nearest one wins; an exact tie keeps the first corner in
 * [QuadCorner] order, which makes the behaviour deterministic instead of
 * dependent on iteration order of a map.
 *
 * @return the corner to drag, or `null` when the touch did not hit a handle. A
 *   miss must never start a drag.
 */
internal fun cornerAt(
    layout: PreviewLayout,
    quad: ScanQuad,
    x: Float,
    y: Float,
    radiusPx: Float
): QuadCorner? {
    if (!layout.isValid || radiusPx <= 0f) return null
    if (!x.isFinite() || !y.isFinite()) return null

    var nearest: QuadCorner? = null
    var nearestDistance = Float.MAX_VALUE
    for (corner in QuadCorner.entries) {
        val drawn = layout.toCanvas(quad.corners[corner.ordinal])
        val distance = hypot(x - drawn.x, y - drawn.y)
        if (!distance.isFinite()) continue
        if (distance <= radiusPx && distance < nearestDistance) {
            nearestDistance = distance
            nearest = corner
        }
    }
    return nearest
}
