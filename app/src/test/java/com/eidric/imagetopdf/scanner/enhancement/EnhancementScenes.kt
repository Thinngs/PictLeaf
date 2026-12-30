package com.eidric.imagetopdf.scanner.enhancement

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Deterministic synthetic scan scenes for the enhancement tests.
 *
 * The generator is deliberately explicit about the ground truth: every scene
 * carries the exact ink mask, so a test can measure "was the text kept?" and
 * "did paper turn black?" instead of judging a bitmap by eye.
 *
 * Text is drawn as dashed horizontal strokes with a fixed thickness. That makes
 * the ink coverage exact:
 *
 * `coverage = thickness / (2 * period)`
 *
 * because each stroke row covers half of its pixels (dash 50 %). The lines are
 * separated, so the local window of the binarizer sees real paper between them.
 * Scenes are plain Kotlin and run on the JVM.
 */
internal object EnhancementScenes {

    enum class Lighting { NONE, LEFT_TO_RIGHT, TOP_TO_BOTTOM, VIGNETTE, DIAGONAL }

    enum class NoiseType { NONE, GAUSSIAN, UNIFORM, PAPER_TEXTURE, JPEG_LIKE }

    /**
     * A page with dashed text strokes.
     *
     * @param coverage requested ink share of all pixels.
     * @param inkLevel luminance of the ink.
     * @param inkColor when set, ink pixels use this RGB instead of neutral gray.
     * @param lighting illumination pattern; [lightingAmplitude] is in levels.
     * @param shadowDepth 0 = none, 0.45 = the paper keeps 55 % of its level.
     * @param softness number of 1-2-1 blur passes over the luminance (defocused
     *   scan). Colour scenes keep hard colour edges.
     */
    fun document(
        width: Int,
        height: Int,
        coverage: Float,
        paperLevel: Int = 235,
        inkLevel: Int = 45,
        inkColor: Int? = null,
        lighting: Lighting = Lighting.NONE,
        lightingAmplitude: Float = 0f,
        shadowDepth: Float = 0f,
        shadowCenter: Float = 0.7f,
        shadowWidthFraction: Float = 0.3f,
        noise: NoiseType = NoiseType.NONE,
        noiseAmplitude: Float = 0f,
        softness: Int = 0,
        strokeThickness: Int = 2,
        dashLength: Int = 6,
        seed: Int = 11
    ): Scene {
        require(width > 1 && height > 1) { "Scene must be at least 2x2." }
        require(coverage > 0f && coverage < 0.9f) {
            "Coverage must be in (0, 0.9), was $coverage."
        }
        require(strokeThickness >= 1) { "Stroke thickness must be positive." }
        require(dashLength >= 2) { "Dash length must be at least 2." }

        val period = max(
            strokeThickness + 1,
            (strokeThickness / (2f * coverage)).roundToInt()
        )
        val mask = BooleanArray(width * height)
        var lineTop = period / 2
        while (lineTop < height) {
            for (offset in 0 until strokeThickness) {
                val y = lineTop + offset
                if (y >= height) break
                val row = y * width
                for (x in 0 until width) {
                    if ((x / dashLength) % 2 == 0) mask[row + x] = true
                }
            }
            lineTop += period
        }

        val luma = FloatArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            val shadow = shadowFactor(y, height, shadowDepth, shadowCenter, shadowWidthFraction)
            for (x in 0 until width) {
                val index = row + x
                val offset = lightingOffset(lighting, x, y, width, height, lightingAmplitude)
                val base = if (mask[index]) inkLevel.toFloat() else paperLevel.toFloat()
                luma[index] = ((base + offset) * shadow).coerceIn(0f, 255f)
            }
        }

        val random = Random(seed.toLong())
        addNoise(luma, width, height, noise, noiseAmplitude, random)
        var finalLuma = luma
        repeat(softness) { finalLuma = blur(finalLuma, width, height) }

        val color = inkColor
        val pixels = IntArray(width * height)
        for (index in pixels.indices) {
            val value = finalLuma[index].roundToInt().coerceIn(0, 255)
            pixels[index] = if (mask[index] && color != null) {
                coloredPixel(color, value - inkLevel)
            } else {
                opaque(value)
            }
        }
        return Scene(width, height, pixels, mask)
    }

    /** A one-pixel-thin stroke page, for the "thin line" preservation cases. */
    fun thinLines(
        width: Int,
        height: Int,
        coverage: Float,
        paperLevel: Int = 235,
        inkLevel: Int = 45,
        noise: NoiseType = NoiseType.NONE,
        noiseAmplitude: Float = 0f
    ): Scene = document(
        width = width,
        height = height,
        coverage = coverage,
        paperLevel = paperLevel,
        inkLevel = inkLevel,
        noise = noise,
        noiseAmplitude = noiseAmplitude,
        strokeThickness = 1,
        dashLength = 4
    )

    /** A uniform page (white, near-white, gray, or black). */
    fun blank(
        width: Int,
        height: Int,
        level: Int = 255,
        noise: NoiseType = NoiseType.NONE,
        noiseAmplitude: Float = 0f,
        seed: Int = 5
    ): Scene {
        require(width > 0 && height > 0)
        val luma = FloatArray(width * height) { level.toFloat() }
        addNoise(luma, width, height, noise, noiseAmplitude, Random(seed.toLong()))
        val pixels = IntArray(width * height) {
            opaque(luma[it].roundToInt().coerceIn(0, 255))
        }
        return Scene(width, height, pixels, BooleanArray(width * height))
    }

    /** A page covered with isolated single-pixel dark specks (sensor dust). */
    fun speckled(
        width: Int,
        height: Int,
        density: Float,
        paperLevel: Int = 235,
        inkLevel: Int = 60,
        noiseAmplitude: Float = 2f,
        seed: Int = 21
    ): Scene {
        require(density > 0f && density < 0.5f)
        val random = Random(seed.toLong())
        val mask = BooleanArray(width * height)
        val target = (density * width * height).roundToInt().coerceAtLeast(1)
        var placed = 0
        while (placed < target) {
            val index = random.nextInt(width * height)
            if (!mask[index]) {
                mask[index] = true
                placed++
            }
        }
        val luma = FloatArray(width * height) { index ->
            if (mask[index]) inkLevel.toFloat() else paperLevel.toFloat()
        }
        addNoise(luma, width, height, NoiseType.GAUSSIAN, noiseAmplitude, random)
        val pixels = IntArray(width * height) {
            opaque(luma[it].roundToInt().coerceIn(0, 255))
        }
        return Scene(width, height, pixels, mask)
    }

    /** A paper page with one large solid block, e.g. a pasted photo or a stamp. */
    fun block(
        width: Int,
        height: Int,
        areaFraction: Float,
        blockColor: Int,
        paperLevel: Int = 235
    ): Scene {
        require(areaFraction > 0f && areaFraction < 0.95f)
        val blockWidth = (width * kotlin.math.sqrt(areaFraction.toDouble())).roundToInt()
            .coerceIn(1, width)
        val blockHeight = (width * height * areaFraction / blockWidth).roundToInt()
            .coerceIn(1, height)
        val left = (width - blockWidth) / 2
        val top = (height - blockHeight) / 2
        val mask = BooleanArray(width * height)
        val pixels = IntArray(width * height) { opaque(paperLevel) }
        val red = (blockColor ushr 16) and 0xFF
        val green = (blockColor ushr 8) and 0xFF
        val blue = blockColor and 0xFF
        for (y in top until top + blockHeight) {
            if (y !in 0 until height) continue
            val row = y * width
            for (x in left until left + blockWidth) {
                if (x !in 0 until width) continue
                mask[row + x] = true
                pixels[row + x] = opaqueRgb(red, green, blue)
            }
        }
        return Scene(width, height, pixels, mask)
    }

    /** A page whose "paper" is a solid colour, e.g. a coloured folder. */
    fun coloredPage(width: Int, height: Int, color: Int): Scene {
        val pixels = IntArray(width * height) { color }
        return Scene(width, height, pixels, BooleanArray(width * height))
    }

    // ------------------------------------------------------------------
    // Luminance helpers
    // ------------------------------------------------------------------

    private fun lightingOffset(
        lighting: Lighting,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        amplitude: Float
    ): Float {
        if (lighting == Lighting.NONE || amplitude == 0f) return 0f
        val fx = x.toFloat() / max(1, width - 1)
        val fy = y.toFloat() / max(1, height - 1)
        return when (lighting) {
            Lighting.NONE -> 0f
            Lighting.LEFT_TO_RIGHT -> amplitude * (1f - 2f * fx)
            Lighting.TOP_TO_BOTTOM -> amplitude * (1f - 2f * fy)
            Lighting.DIAGONAL -> amplitude * (1f - fx - fy)
            Lighting.VIGNETTE -> {
                val dx = 2f * fx - 1f
                val dy = 2f * fy - 1f
                val radiusSquared = (dx * dx + dy * dy) / 2f
                amplitude * (1f - radiusSquared)
            }
        }
    }

    private fun shadowFactor(
        y: Int,
        height: Int,
        depth: Float,
        center: Float,
        widthFraction: Float
    ): Float {
        if (depth <= 0f) return 1f
        val half = (widthFraction / 2f).coerceAtLeast(0.01f)
        val t = abs(y.toFloat() / height - center) / half
        if (t >= 1f) return 1f
        val falloff = 0.5f * (1f + cos(PI * t).toFloat())
        return 1f - depth * falloff
    }

    private fun addNoise(
        luma: FloatArray,
        width: Int,
        height: Int,
        noise: NoiseType,
        amplitude: Float,
        random: Random
    ) {
        if (noise == NoiseType.NONE || amplitude <= 0f) return
        when (noise) {
            NoiseType.NONE -> return
            NoiseType.GAUSSIAN -> {
                for (index in luma.indices) {
                    luma[index] += random.nextGaussian().toFloat() * amplitude
                }
            }
            NoiseType.UNIFORM -> {
                for (index in luma.indices) {
                    luma[index] += (random.nextFloat() * 2f - 1f) * amplitude
                }
            }
            NoiseType.PAPER_TEXTURE -> addPaperTexture(luma, width, height, amplitude, random)
            NoiseType.JPEG_LIKE -> addJpegLikeNoise(luma, width, height, amplitude, random)
        }
        for (index in luma.indices) {
            luma[index] = luma[index].coerceIn(0f, 255f)
        }
    }

    /** Smooth low-frequency mottling plus fine grain. */
    private fun addPaperTexture(
        luma: FloatArray,
        width: Int,
        height: Int,
        amplitude: Float,
        random: Random
    ) {
        val cell = 12
        val gridWidth = width / cell + 2
        val gridHeight = height / cell + 2
        val grid = FloatArray(gridWidth * gridHeight) {
            (random.nextFloat() * 2f - 1f) * amplitude
        }
        for (y in 0 until height) {
            val row = y * width
            val gy = y.toFloat() / cell
            val y0 = gy.toInt().coerceIn(0, gridHeight - 2)
            val ty = gy - y0
            for (x in 0 until width) {
                val gx = x.toFloat() / cell
                val x0 = gx.toInt().coerceIn(0, gridWidth - 2)
                val tx = gx - x0
                val top = grid[y0 * gridWidth + x0] * (1f - tx) +
                    grid[y0 * gridWidth + x0 + 1] * tx
                val bottom = grid[(y0 + 1) * gridWidth + x0] * (1f - tx) +
                    grid[(y0 + 1) * gridWidth + x0 + 1] * tx
                val smooth = top * (1f - ty) + bottom * ty
                luma[row + x] += smooth + (random.nextFloat() * 2f - 1f) * amplitude * 0.3f
            }
        }
    }

    /**
     * 8x8 block offsets, coarse quantisation and a per-block checkerboard
     * ripple, which together reproduce the visible JPEG footprint: flat blocks,
     * steps at block borders and high-frequency ringing.
     */
    private fun addJpegLikeNoise(
        luma: FloatArray,
        width: Int,
        height: Int,
        amplitude: Float,
        random: Random
    ) {
        val block = 8
        val blocksX = (width + block - 1) / block
        val blocksY = (height + block - 1) / block
        val offsets = FloatArray(blocksX * blocksY) {
            (random.nextFloat() * 2f - 1f) * amplitude * 0.3f
        }
        val ringing = FloatArray(blocksX * blocksY) {
            (random.nextFloat() * 2f - 1f) * amplitude * 0.4f
        }
        val step = (amplitude / 2f).coerceAtLeast(1f)
        for (y in 0 until height) {
            val row = y * width
            val blockRow = (y / block) * blocksX
            for (x in 0 until width) {
                val index = row + x
                val blockIndex = blockRow + x / block
                val value = luma[index] + offsets[blockIndex]
                val quantized = (value / step).roundToInt() * step
                val sign = if (((x + y) and 1) == 0) 1f else -1f
                luma[index] = quantized + sign * ringing[blockIndex]
            }
        }
    }

    /** Separable 1-2-1 blur, used to imitate a slightly defocused scan. */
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

    private fun coloredPixel(color: Int, delta: Int): Int {
        val red = ((color ushr 16) and 0xFF) + delta
        val green = ((color ushr 8) and 0xFF) + delta
        val blue = (color and 0xFF) + delta
        return opaqueRgb(red, green, blue)
    }

    fun opaque(level: Int): Int {
        val value = level.coerceIn(0, 255)
        return opaqueRgb(value, value, value)
    }

    fun opaqueRgb(red: Int, green: Int, blue: Int): Int =
        OPAQUE_BLACK or
            (red.coerceIn(0, 255) shl 16) or
            (green.coerceIn(0, 255) shl 8) or
            blue.coerceIn(0, 255)

    private const val OPAQUE_BLACK: Int = -0x1000000
}

/**
 * One synthetic scene: opaque ARGB pixels plus the exact ink mask.
 */
internal class Scene(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    val inkMask: BooleanArray
) {
    init {
        require(pixels.size == width * height) {
            "Expected ${width * height} pixels, got ${pixels.size}."
        }
        require(inkMask.size == width * height) {
            "Expected ${width * height} mask entries, got ${inkMask.size}."
        }
    }

    val pixelCount: Int get() = width * height

    val inkCoverage: Float
        get() {
            var count = 0
            for (ink in inkMask) if (ink) count++
            return count.toFloat() / pixelCount
        }

    fun luminanceAt(index: Int): Int = EnhancementMetrics.luminance(pixels[index])
}
