package com.eidric.imagetopdf.scanner.detection

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Binary edge map plus the gradient orientation at every edge pixel.
 *
 * [gradientSector] encodes the gradient direction into four sectors (0 = 0°,
 * 1 = 45°, 2 = 90°, 3 = 135°, axial i.e. opposite directions share a sector).
 * Scoring uses it to check that an edge runs *across* a side of a quad instead
 * of merely being nearby.
 */
internal class EdgeMap(
    val width: Int,
    val height: Int,
    val mask: ByteArray,
    val gradientSector: ByteArray,
    val threshold: Float,
    val peakGradient: Float,
    val edgePixelCount: Int
) {
    init {
        require(width > 0 && height > 0)
        require(mask.size == width * height)
        require(gradientSector.size == width * height)
        require(edgePixelCount >= 0)
    }

    val density: Float
        get() = edgePixelCount.toFloat() / (width * height).toFloat()

    val diagonalPx: Float
        get() = hypot(width.toFloat(), height.toFloat())

    fun isEdge(x: Int, y: Int): Boolean = mask[y * width + x].toInt() != 0

    fun sectorAt(x: Int, y: Int): Int = gradientSector[y * width + x].toInt()

    companion object {
        fun empty(width: Int, height: Int, threshold: Float, peakGradient: Float): EdgeMap =
            EdgeMap(
                width = width,
                height = height,
                mask = ByteArray(width * height),
                gradientSector = ByteArray(width * height),
                threshold = threshold,
                peakGradient = peakGradient,
                edgePixelCount = 0
            )
    }
}

/**
 * Lightweight edge extraction built for document outlines.
 *
 * The pipeline is a deliberately reduced Canny:
 *
 * 1. **Gaussian smoothing** (separable 1-4-6-4-1 kernel twice, sigma ~1) removes
 *    sensor noise and paper texture without destroying the page boundary.
 * 2. **Sobel gradients** give magnitude and a coarse direction.
 * 3. **Non-maximum suppression** thins thick Sobel ridges to a one-pixel edge.
 *    This matters for contour tracing: a thick edge produces a hull that is
 *    offset outwards by several pixels.
 * 4. **Otsu thresholding** on the NMS magnitudes adapts to contrast instead of
 *    using a fixed threshold. A density guard raises the threshold when a
 *    textured scene produces too many edges, and a lower retry handles a very
 *    clean, low-energy boundary.
 *
 * Edge breaks are *not* repaired here. Bridging small gaps is the job of the
 * candidate finder, which dilates the mask only for connected-component
 * labelling and then measures the hull of the original, undilated edge pixels.
 *
 * Memory: at a 1024x1024 analysis size the extractor holds four float buffers
 * (luminance, blurred, magnitude, NMS), two byte buffers (direction, mask) and a
 * 256-bin histogram, i.e. roughly 18 MB plus the caller's luminance image. No
 * full-resolution bitmap is ever allocated. The float buffers die when this
 * function returns, before the component/hull stage allocates its label arrays.
 */
internal object EdgeExtractor {

    /** `tan(22.5°)`, the boundary between the four gradient sectors. */
    private const val TAN_22_5 = 0.41421356f

    private const val HISTOGRAM_BINS = 256

    /** Below this peak gradient the image has no usable contrast. */
    const val MIN_PEAK_GRADIENT: Float = 20f

    /** Thresholds below this magnitude are only noise, even for low contrast. */
    const val MIN_ABSOLUTE_THRESHOLD: Float = 6f

    /** Above this edge density, Otsu is ignored in favour of a stricter quantile. */
    const val MAX_EDGE_DENSITY: Float = 0.20f

    /** Densities used when the initial threshold produces a cluttered mask. */
    private const val DENSITY_CAP_FIRST_TARGET = 0.06f
    private const val DENSITY_CAP_SECOND_TARGET = 0.03f

    /** Minimum number of edge pixels for a meaningful outline. */
    const val MIN_EDGE_PIXELS: Int = 96

    fun extract(image: GrayImage): EdgeMap {
        val width = image.width
        val height = image.height
        if (width < 4 || height < 4) {
            return EdgeMap.empty(width, height, 0f, 0f)
        }

        val blurred = gaussianBlur(image)
        val magnitude = FloatArray(width * height)
        val sector = ByteArray(width * height)
        computeSobel(blurred, width, height, magnitude, sector)
        val nms = nonMaximumSuppression(magnitude, sector, width, height)
        magnitude.fill(0f)

        var peak = 0f
        for (value in nms) {
            if (value > peak) peak = value
        }
        if (peak < MIN_PEAK_GRADIENT) {
            return EdgeMap.empty(width, height, 0f, peak)
        }

        val histogram = histogram(nms, peak)
        val total = width.toLong() * height.toLong()
        // Zero magnitudes are not part of the edge distribution; excluding them
        // from Otsu avoids a split that treats "slightly non-zero noise" as the
        // foreground class.
        val nonZeroTotal = histogram.sum()
        var threshold = max(
            MIN_ABSOLUTE_THRESHOLD,
            binToThreshold(otsuBin(histogram, nonZeroTotal), peak)
        )
        var count = countAbove(nms, threshold)

        var density = count.toFloat() / total
        if (density > MAX_EDGE_DENSITY) {
            threshold = max(
                threshold,
                quantileThreshold(histogram, total, DENSITY_CAP_FIRST_TARGET, peak)
            )
            count = countAbove(nms, threshold)
            density = count.toFloat() / total
        }
        if (density > MAX_EDGE_DENSITY) {
            threshold = max(
                threshold,
                quantileThreshold(histogram, total, DENSITY_CAP_SECOND_TARGET, peak)
            )
            count = countAbove(nms, threshold)
        }

        if (count < MIN_EDGE_PIXELS) {
            // A very soft but otherwise clean page boundary may sit just under
            // the Otsu split. Retry once with half the threshold; never lower
            // below the absolute noise floor.
            threshold = max(MIN_ABSOLUTE_THRESHOLD * 0.5f, threshold * 0.5f)
            count = countAbove(nms, threshold)
        }

        if (count <= 0) {
            return EdgeMap.empty(width, height, threshold, peak)
        }

        val mask = ByteArray(width * height)
        for (index in nms.indices) {
            if (nms[index] > threshold) mask[index] = 1
        }
        // The direction array must stay aligned with the mask, so keep the
        // sectors computed for every pixel; only mask lookups are gated.
        return EdgeMap(
            width = width,
            height = height,
            mask = mask,
            gradientSector = sector,
            threshold = threshold,
            peakGradient = peak,
            edgePixelCount = count
        )
    }

    /**
     * Separable binomial blur. A 5-tap kernel applied twice on each axis is a
     * good approximation of a small Gaussian and is cheap in pure Kotlin.
     */
    private fun gaussianBlur(image: GrayImage): FloatArray {
        val width = image.width
        val height = image.height
        val source = image.luminance
        val horizontal = FloatArray(width * height)

        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val x0 = (x - 2).coerceAtLeast(0)
                val x1 = (x - 1).coerceAtLeast(0)
                val x3 = (x + 1).coerceAtMost(width - 1)
                val x4 = (x + 2).coerceAtMost(width - 1)
                horizontal[row + x] = (
                    source[row + x0] +
                        4f * source[row + x1] +
                        6f * source[row + x] +
                        4f * source[row + x3] +
                        source[row + x4]
                    ) * 0.0625f
            }
        }

        val output = FloatArray(width * height)
        for (y in 0 until height) {
            val y0 = (y - 2).coerceAtLeast(0)
            val y1 = (y - 1).coerceAtLeast(0)
            val y3 = (y + 1).coerceAtMost(height - 1)
            val y4 = (y + 2).coerceAtMost(height - 1)
            val row0 = y0 * width
            val row1 = y1 * width
            val row = y * width
            val row3 = y3 * width
            val row4 = y4 * width
            for (x in 0 until width) {
                output[row + x] = (
                    horizontal[row0 + x] +
                        4f * horizontal[row1 + x] +
                        6f * horizontal[row + x] +
                        4f * horizontal[row3 + x] +
                        horizontal[row4 + x]
                    ) * 0.0625f
            }
        }
        return output
    }

    private fun computeSobel(
        blurred: FloatArray,
        width: Int,
        height: Int,
        magnitude: FloatArray,
        sector: ByteArray
    ) {
        for (y in 1 until height - 1) {
            val previousRow = (y - 1) * width
            val row = y * width
            val nextRow = (y + 1) * width
            for (x in 1 until width - 1) {
                val index = row + x
                val topLeft = blurred[previousRow + x - 1]
                val topCenter = blurred[previousRow + x]
                val topRight = blurred[previousRow + x + 1]
                val middleLeft = blurred[row + x - 1]
                val middleRight = blurred[row + x + 1]
                val bottomLeft = blurred[nextRow + x - 1]
                val bottomCenter = blurred[nextRow + x]
                val bottomRight = blurred[nextRow + x + 1]

                val gradientX = (topRight + 2f * middleRight + bottomRight) -
                    (topLeft + 2f * middleLeft + bottomLeft)
                val gradientY = (bottomLeft + 2f * bottomCenter + bottomRight) -
                    (topLeft + 2f * topCenter + topRight)

                magnitude[index] = hypot(gradientX, gradientY)
                sector[index] = sectorOf(gradientX, gradientY).toByte()
            }
        }
    }

    /**
     * Quantizes a gradient direction into the four axial sectors used by NMS and
     * by edge support scoring.
     */
    fun sectorOf(gradientX: Float, gradientY: Float): Int {
        val absoluteX = abs(gradientX)
        val absoluteY = abs(gradientY)
        if (absoluteX == 0f && absoluteY == 0f) return 0
        return when {
            absoluteY <= absoluteX * TAN_22_5 -> 0
            absoluteY >= absoluteX / TAN_22_5 -> 2
            (gradientX > 0f) == (gradientY > 0f) -> 1
            else -> 3
        }
    }

    private fun nonMaximumSuppression(
        magnitude: FloatArray,
        sector: ByteArray,
        width: Int,
        height: Int
    ): FloatArray {
        val nms = FloatArray(width * height)
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val index = row + x
                val value = magnitude[index]
                if (value <= 0f) continue
                val keep = when (sector[index].toInt()) {
                    // Gradient points horizontally: compare left/right.
                    0 -> value >= magnitude[index - 1] && value >= magnitude[index + 1]
                    // 45°: compare bottom-right / top-left.
                    1 -> value >= magnitude[index + width + 1] &&
                        value >= magnitude[index - width - 1]
                    // Vertical.
                    2 -> value >= magnitude[index - width] &&
                        value >= magnitude[index + width]
                    // 135°: compare bottom-left / top-right.
                    else -> value >= magnitude[index + width - 1] &&
                        value >= magnitude[index - width + 1]
                }
                if (keep) nms[index] = value
            }
        }
        return nms
    }

    private fun histogram(values: FloatArray, peak: Float): LongArray {
        val histogram = LongArray(HISTOGRAM_BINS)
        val scale = HISTOGRAM_BINS / peak
        for (value in values) {
            if (value <= 0f) continue
            val bin = (value * scale).toInt().coerceIn(0, HISTOGRAM_BINS - 1)
            histogram[bin]++
        }
        return histogram
    }

    /**
     * Standard Otsu split of the NMS magnitudes. Unlike a percentile rule it
     * adapts to the actual edge/noise distribution of the image.
     */
    private fun otsuBin(histogram: LongArray, total: Long): Int {
        var sum = 0.0
        for (bin in histogram.indices) {
            sum += bin.toDouble() * histogram[bin]
        }
        var sumBackground = 0.0
        var backgroundWeight = 0L
        var bestBin = 0
        var bestVariance = -1.0
        for (bin in histogram.indices) {
            backgroundWeight += histogram[bin]
            if (backgroundWeight == 0L) continue
            val foregroundWeight = total - backgroundWeight
            if (foregroundWeight == 0L) break
            sumBackground += bin.toDouble() * histogram[bin]
            val backgroundMean = sumBackground / backgroundWeight
            val foregroundMean = (sum - sumBackground) / foregroundWeight
            val difference = backgroundMean - foregroundMean
            val variance = backgroundWeight.toDouble() * foregroundWeight * difference * difference
            if (variance > bestVariance) {
                bestVariance = variance
                bestBin = bin
            }
        }
        return bestBin
    }

    private fun binToThreshold(bin: Int, peak: Float): Float =
        (bin + 0.5f) * peak / HISTOGRAM_BINS

    /**
     * Threshold that keeps roughly [targetDensity] of all pixels above it.
     * Used only as a safety cap for cluttered scenes.
     */
    private fun quantileThreshold(
        histogram: LongArray,
        total: Long,
        targetDensity: Float,
        peak: Float
    ): Float {
        val allowed = max(1L, (total * targetDensity).toLong())
        var accumulated = 0L
        for (bin in histogram.indices.reversed()) {
            accumulated += histogram[bin]
            if (accumulated >= allowed) {
                return (bin + 1f) * peak / HISTOGRAM_BINS
            }
        }
        return 0f
    }

    private fun countAbove(values: FloatArray, threshold: Float): Int {
        var count = 0
        for (value in values) {
            if (value > threshold) count++
        }
        return count
    }
}
