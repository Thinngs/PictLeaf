package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.ScanPoint
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Deterministic synthetic document photographs for the host detector tests.
 *
 * The scenes are rendered from a continuous luminance function with 2x2
 * supersampling, which gives anti-aliased paper edges instead of a blocky
 * polygon. That matters: an anti-aliased boundary produces the same kind of
 * gradient profile as a real photograph after downsampling.
 *
 * This is a *test utility*. It is intentionally not part of the production
 * scanner package.
 */
internal object SyntheticScenes {

    /** A break in the paper edge, expressed in the paper's local side frame. */
    data class EdgeGap(
        val sideIndex: Int,
        val centerFraction: Float,
        val lengthPx: Float,
        val depthPx: Float
    )

    /**
     * Builds a scene. [paperCorners] are normalized and in canonical order; when
     * `null` the scene contains only the background.
     */
    fun render(
        width: Int,
        height: Int,
        paperCorners: List<ScanPoint>?,
        backgroundBase: Float = 42f,
        backgroundLighting: Float = 0f,
        backgroundNoise: Float = 2f,
        texturedBackground: Boolean = false,
        paperValue: Float = 236f,
        paperGradient: Float = 8f,
        gaps: List<EdgeGap> = emptyList(),
        drawTextLines: Boolean = false,
        shadowWidthPx: Float = 0f,
        blurPasses: Int = 0,
        seed: Int = 7
    ): SyntheticScene {
        require(paperCorners == null || paperCorners.size == 4)
        val background = FloatArray(width * height)
        val random = Random(seed.toLong())

        for (y in 0 until height) {
            for (x in 0 until width) {
                val normalizedX = x.toFloat() / width
                val normalizedY = y.toFloat() / height
                val lighting = backgroundLighting *
                    (0.6f * (normalizedX - 0.5f) + 0.4f * (normalizedY - 0.5f))
                val noise = noiseAt(x, y, seed) * backgroundNoise
                background[y * width + x] = (backgroundBase + lighting + noise)
                    .coerceIn(0f, 255f)
            }
        }

        if (texturedBackground) {
            drawTexture(background, width, height, random)
        }

        var luminance = background.copyOf()
        if (paperCorners != null) {
            val pixelCorners = paperCorners.map {
                ScanPoint(it.x * width, it.y * height)
            }
            val paperNoise = FloatArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    paperNoise[y * width + x] = noiseAt(x + 17, y + 29, seed + 1)
                }
            }
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    var covered = 0
                    if (containsPoint(pixelCorners, x + 0.25f, y + 0.25f)) covered++
                    if (containsPoint(pixelCorners, x + 0.75f, y + 0.25f)) covered++
                    if (containsPoint(pixelCorners, x + 0.25f, y + 0.75f)) covered++
                    if (containsPoint(pixelCorners, x + 0.75f, y + 0.75f)) covered++
                    if (covered == 0) continue
                    val coverage = covered / 4f
                    val paperLuminance = (
                        paperValue +
                            paperGradient * (x.toFloat() / width - 0.5f) * 2f +
                            1.5f * paperNoise[row + x]
                        ).coerceIn(0f, 255f)
                    val index = row + x
                    luminance[index] =
                        coverage * paperLuminance + (1f - coverage) * background[index]
                }
            }
            if (gaps.isNotEmpty()) {
                for (gap in gaps) {
                    eraseGap(
                        luminance = luminance,
                        background = background,
                        width = width,
                        height = height,
                        corners = pixelCorners,
                        gap = gap
                    )
                }
            }
            if (drawTextLines) {
                drawTextLines(luminance, width, height, pixelCorners)
            }
            if (shadowWidthPx > 0f) {
                drawShadow(luminance, width, height, pixelCorners, shadowWidthPx)
            }
        }

        if (blurPasses > 0) {
            repeat(blurPasses) {
                luminance = blur(luminance, width, height)
            }
        }

        return SyntheticScene(
            width = width,
            height = height,
            luminance = luminance,
            expectedQuad = paperCorners
        )
    }

    /**
     * Area-average downscale that approximates the filtered downscale performed
     * by `Bitmap.createScaledBitmap` before detection. The expected quad is in
     * normalized coordinates, so it stays valid.
     */
    fun downscale(scene: SyntheticScene, maxEdgePx: Int): SyntheticScene {
        val target = AnalysisImageSize.forImage(scene.width, scene.height, maxEdgePx)
        val sums = FloatArray(target.width * target.height)
        val counts = IntArray(target.width * target.height)
        for (y in 0 until scene.height) {
            val targetY = y * target.height / scene.height
            for (x in 0 until scene.width) {
                val targetX = x * target.width / scene.width
                val index = targetY * target.width + targetX
                sums[index] += scene.luminance[y * scene.width + x]
                counts[index]++
            }
        }
        val output = FloatArray(sums.size) { index ->
            if (counts[index] == 0) 0f else sums[index] / counts[index]
        }
        return SyntheticScene(target.width, target.height, output, scene.expectedQuad)
    }

    /** Rectangle rotated around its centre; angles are in degrees. */
    fun rotatedQuad(
        width: Int,
        height: Int,
        centerX: Float,
        centerY: Float,
        halfWidth: Float,
        halfHeight: Float,
        degrees: Float
    ): List<ScanPoint> {
        val radians = Math.toRadians(degrees.toDouble())
        val cosine = cos(radians).toFloat()
        val sine = sin(radians).toFloat()
        fun corner(offsetX: Float, offsetY: Float): ScanPoint {
            val rotatedX = offsetX * cosine - offsetY * sine
            val rotatedY = offsetX * sine + offsetY * cosine
            return ScanPoint(
                (centerX + rotatedX) / width,
                (centerY + rotatedY) / height
            )
        }
        return listOf(
            corner(-halfWidth, -halfHeight),
            corner(halfWidth, -halfHeight),
            corner(halfWidth, halfHeight),
            corner(-halfWidth, halfHeight)
        )
    }

    private fun drawTexture(
        luminance: FloatArray,
        width: Int,
        height: Int,
        random: Random
    ) {
        repeat(48) {
            val rectangleWidth = (width * (0.01f + random.nextFloat() * 0.05f)).toInt()
            val rectangleHeight = (height * (0.01f + random.nextFloat() * 0.05f)).toInt()
            val left = random.nextInt(max(1, width - rectangleWidth))
            val top = random.nextInt(max(1, height - rectangleHeight))
            val delta = (random.nextFloat() * 2f - 1f) * 26f
            for (y in top until min(height, top + rectangleHeight)) {
                for (x in left until min(width, left + rectangleWidth)) {
                    val index = y * width + x
                    luminance[index] = (luminance[index] + delta).coerceIn(0f, 255f)
                }
            }
        }
        repeat(18) {
            val startX = random.nextFloat() * width
            val startY = random.nextFloat() * height
            val angle = random.nextFloat() * Math.PI.toFloat() * 2f
            val length = 20f + random.nextFloat() * (min(width, height) * 0.35f)
            val delta = (random.nextFloat() * 2f - 1f) * 34f
            val stepX = cos(angle)
            val stepY = sin(angle)
            var distance = 0f
            while (distance < length) {
                val x = (startX + stepX * distance).roundToInt()
                val y = (startY + stepY * distance).roundToInt()
                if (x in 1 until width - 1 && y in 1 until height - 1) {
                    for (offsetY in -1..1) {
                        for (offsetX in -1..1) {
                            val index = (y + offsetY) * width + (x + offsetX)
                            luminance[index] = (luminance[index] + delta).coerceIn(0f, 255f)
                        }
                    }
                }
                distance += 1f
            }
        }
    }

    private fun eraseGap(
        luminance: FloatArray,
        background: FloatArray,
        width: Int,
        height: Int,
        corners: List<ScanPoint>,
        gap: EdgeGap
    ) {
        val side = gap.sideIndex.coerceIn(0, 3)
        val start = corners[side]
        val end = corners[(side + 1) % 4]
        val tangentX = end.x - start.x
        val tangentY = end.y - start.y
        val length = max(1f, kotlin.math.hypot(tangentX, tangentY))
        val unitX = tangentX / length
        val unitY = tangentY / length
        val centerX = start.x + tangentX * gap.centerFraction
        val centerY = start.y + tangentY * gap.centerFraction
        val normalX = -unitY
        val normalY = unitX
        val halfLength = gap.lengthPx / 2f
        val halfDepth = gap.depthPx / 2f
        val left = (centerX - halfLength - halfDepth).toInt().coerceAtLeast(1)
        val right = (centerX + halfLength + halfDepth).toInt().coerceAtMost(width - 2)
        val top = (centerY - halfLength - halfDepth).toInt().coerceAtLeast(1)
        val bottom = (centerY + halfLength + halfDepth).toInt().coerceAtMost(height - 2)
        for (y in top..bottom) {
            for (x in left..right) {
                val offsetX = x + 0.5f - centerX
                val offsetY = y + 0.5f - centerY
                val along = offsetX * unitX + offsetY * unitY
                val perpendicular = offsetX * normalX + offsetY * normalY
                if (abs(along) <= halfLength && abs(perpendicular) <= halfDepth) {
                    luminance[y * width + x] = background[y * width + x]
                }
            }
        }
    }

    private fun containsPoint(corners: List<ScanPoint>, x: Float, y: Float): Boolean {
        val area = signedArea(corners)
        if (abs(area) < 1e-6f) return false
        val orientation = if (area > 0f) 1f else -1f
        for (index in 0 until 4) {
            val start = corners[index]
            val end = corners[(index + 1) % 4]
            val cross = (end.x - start.x) * (y - start.y) -
                (end.y - start.y) * (x - start.x)
            if (cross * orientation < 0f) return false
        }
        return true
    }

    /** Draws dark horizontal bars inside the page to imitate printed text. */
    private fun drawTextLines(
        values: FloatArray,
        width: Int,
        height: Int,
        corners: List<ScanPoint>
    ) {
        val leftBound = corners.minOf { it.x }
        val rightBound = corners.maxOf { it.x }
        val topBound = corners.minOf { it.y }
        val bottomBound = corners.maxOf { it.y }
        val spanX = rightBound - leftBound
        val spanY = bottomBound - topBound
        val lineSpacing = max(8f, spanY * 0.055f)
        val thickness = max(1f, spanY * 0.004f)
        val fromX = leftBound + spanX * 0.15f
        val toX = rightBound - spanX * 0.15f
        var lineY = topBound + spanY * 0.16f
        var lineIndex = 0
        while (lineY < bottomBound - spanY * 0.10f) {
            val startY = lineY.toInt()
            val endY = (lineY + thickness).toInt()
            for (y in startY..endY) {
                if (y !in 0 until height) continue
                for (x in fromX.toInt() until toX.toInt()) {
                    if (x !in 0 until width) continue
                    if (!containsPoint(corners, x + 0.5f, y + 0.5f)) continue
                    val ink = 72f + (lineIndex % 4) * 6f
                    val index = y * width + x
                    values[index] = min(values[index], ink)
                }
            }
            lineY += lineSpacing
            lineIndex++
        }
    }

    /**
     * Darkens a soft band just outside the page, imitating the shadow a sheet of
     * paper casts on a desk. The paper boundary keeps its strong contrast step,
     * but the shadow adds a second, soft gradient outside it.
     */
    private fun drawShadow(
        values: FloatArray,
        width: Int,
        height: Int,
        corners: List<ScanPoint>,
        shadowWidth: Float
    ) {
        val left = (corners.minOf { it.x } - shadowWidth).toInt().coerceAtLeast(0)
        val right = (corners.maxOf { it.x } + shadowWidth).toInt().coerceAtMost(width - 1)
        val top = (corners.minOf { it.y } - shadowWidth).toInt().coerceAtLeast(0)
        val bottom = (corners.maxOf { it.y } + shadowWidth).toInt().coerceAtMost(height - 1)
        val orientation = if (signedArea(corners) > 0f) 1f else -1f
        val edgeLengths = FloatArray(4)
        for (index in 0 until 4) {
            val start = corners[index]
            val end = corners[(index + 1) % 4]
            edgeLengths[index] = max(1f, kotlin.math.hypot(end.x - start.x, end.y - start.y))
        }
        for (y in top..bottom) {
            for (x in left..right) {
                val pointX = x + 0.5f
                val pointY = y + 0.5f
                var minimumSide = Float.MAX_VALUE
                for (index in 0 until 4) {
                    val start = corners[index]
                    val end = corners[(index + 1) % 4]
                    val cross = (end.x - start.x) * (pointY - start.y) -
                        (end.y - start.y) * (pointX - start.x)
                    val distance = cross * orientation / edgeLengths[index]
                    if (distance < minimumSide) minimumSide = distance
                }
                if (minimumSide >= 0f) continue
                val outsideDistance = -minimumSide
                if (outsideDistance > shadowWidth) continue
                val strength = 1f - outsideDistance / shadowWidth
                val factor = 1f - 0.55f * strength * strength
                val index = y * width + x
                values[index] = (values[index] * factor).coerceIn(0f, 255f)
            }
        }
    }
    private fun signedArea(corners: List<ScanPoint>): Float {
        var sum = 0f
        for (index in 0 until 4) {
            val current = corners[index]
            val next = corners[(index + 1) % 4]
            sum += current.x * next.y - next.x * current.y
        }
        return sum / 2f
    }

    private fun noiseAt(x: Int, y: Int, seed: Int): Float {
        var value = x * 374761393 + y * 668265263 + seed * 144269504
        value = (value xor (value ushr 13)) * 1274126177
        value = value xor (value ushr 16)
        return ((value and 0x7FFF) / 16383.5f) - 1f
    }

    /** Separable 1-2-1 blur, used to give a scene a soft (out-of-focus) edge. */
    private fun blur(values: FloatArray, width: Int, height: Int): FloatArray {
        val horizontal = FloatArray(values.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val left = values[row + (x - 1).coerceAtLeast(0)]
                val centre = values[row + x]
                val right = values[row + (x + 1).coerceAtMost(width - 1)]
                horizontal[row + x] = (left + 2f * centre + right) * 0.25f
            }
        }
        val output = FloatArray(values.size)
        for (y in 0 until height) {
            val top = (y - 1).coerceAtLeast(0) * width
            val row = y * width
            val bottom = (y + 1).coerceAtMost(height - 1) * width
            for (x in 0 until width) {
                output[row + x] = (
                    horizontal[top + x] +
                        2f * horizontal[row + x] +
                        horizontal[bottom + x]
                    ) * 0.25f
            }
        }
        return output
    }
}

/** Rendered luminance image plus the ground-truth paper corners. */
internal class SyntheticScene(
    val width: Int,
    val height: Int,
    val luminance: FloatArray,
    val expectedQuad: List<ScanPoint>?
) {
    fun toGrayImage(): GrayImage =
        GrayImage.fromLuminance(width, height, luminance, takeOwnership = false)
}
