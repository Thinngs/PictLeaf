package com.eidric.imagetopdf.scanner.enhancement

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A monotone 8-bit tone curve stored as a 256-entry lookup table.
 *
 * The curve is built from three monotone pieces:
 *
 * 1. `0 .. inkLevel` -> identity. Shadow detail and dark ink are never crushed.
 * 2. `inkLevel .. paperLevel` -> linear with slope `gain`. The gain is derived
 *    from the requested paper target and capped by [AutoToneParams.maxGain], so
 *    a dim page is lifted but never stretched to the full 0..255 range.
 * 3. `paperLevel .. 255` -> a linear shoulder from the paper target to 255.
 *    Above the paper point the slope is below one, so highlights are compressed
 *    instead of clipped.
 *
 * Rounding cannot break monotonicity, but a final cumulative-max pass makes the
 * property explicit and testable.
 *
 * [adjusted] adds the user brightness/contrast layer on top of this automatic
 * curve; its neutral parameters (`0`, which is also the default) return the same
 * curve unchanged.
 */
class ToneCurve private constructor(val lut: IntArray) {

    init {
        require(lut.size == LEVELS) {
            "A tone curve must have $LEVELS entries, had ${lut.size}."
        }
        for (level in 1 until lut.size) {
            require(lut[level] >= lut[level - 1]) {
                "The tone curve must be monotone, but entry $level " +
                    "(${lut[level]}) is below entry ${level - 1} (${lut[level - 1]})."
            }
        }
    }

    /** Maps one 0..255 level through the curve. */
    operator fun get(level: Int): Int = lut[level]

    /** True when the curve leaves every level unchanged. */
    val isIdentity: Boolean get() = (0 until LEVELS).all { lut[it] == it }

    /**
     * Returns this curve with the **user** brightness/contrast adjustment applied
     * on top of it.
     *
     * ### Why a separate mapping
     *
     * The automatic parameters cannot express a user brightness/contrast control:
     * [build] only ever lifts a dim page towards
     * [AutoToneParams.targetPaperLevel] and clamps the ink-to-paper gain to
     * `[1, maxGain]`. Lowering the target below the measured paper (or raising
     * `maxGain` above the required lift) therefore produces the *same* curve —
     * the exact defect a "brightness/contrast" slider must not have. This
     * function adds an explicit, monotone 256-entry mapping that always changes
     * every non-saturated level.
     *
     * ### Definition
     *
     * For every level `v` of this curve (the automatic result):
     *
     * ```
     * brightened = auto(v) + b * BRIGHTNESS_SPAN
     * contrasted = MID_LEVEL + (brightened - MID_LEVEL) * (1 + c)
     * out(v)     = round(contrasted) clamped to 0..255
     * ```
     *
     * with `b` = [brightness], `c` = [contrast], `MID_LEVEL = 128` and
     * `BRIGHTNESS_SPAN = 64` levels. The order is brightness first, then
     * contrast, matching the editor's slider order. A final cumulative-max pass
     * keeps the curve explicitly monotone (both steps are monotone on their own:
     * `1 + c` is in `0..2`, i.e. never negative).
     *
     * ### Properties
     *
     * - `b = 0, c = 0` returns **this** curve, so every existing setting keeps its
     *   exact S2 output (bit-identical, no rounding pass);
     * - `b < 0` darkens and `b > 0` brightens every level that is not saturated;
     * - `c < 0` compresses the difference between two levels and `c > 0` expands
     *   it;
     * - levels already at `0` (with `b < 0`) and at `255` (with `b > 0`) cannot
     *   move further: clamping is intentional, a pure black/white page has no
     *   room left. Intermediate grays always change;
     * - the result is bounded to `0..255`, deterministic and monotone.
     *
     * @throws IllegalArgumentException when a parameter is outside `-1..1`.
     */
    fun adjusted(brightness: Float, contrast: Float): ToneCurve {
        require(brightness in -1f..1f) {
            "User brightness must be in -1..1, was $brightness."
        }
        require(contrast in -1f..1f) {
            "User contrast must be in -1..1, was $contrast."
        }
        if (brightness == 0f && contrast == 0f) return this

        val offset = brightness * BRIGHTNESS_SPAN
        val gain = 1f + contrast
        val mapped = IntArray(LEVELS) { level ->
            val brightened = this[level] + offset
            val contrasted = MID_LEVEL + (brightened - MID_LEVEL) * gain
            contrasted.roundToInt().coerceIn(0, LEVELS - 1)
        }
        return ToneCurve(monotone(mapped))
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is ToneCurve && lut.contentEquals(other.lut))

    override fun hashCode(): Int = lut.contentHashCode()

    override fun toString(): String =
        "ToneCurve(black=${lut[0]}, mid=${lut[128]}, white=${lut[255]})"

    companion object {
        const val LEVELS: Int = 256

        /** Neutral mid point the user contrast gain expands/compresses around. */
        private const val MID_LEVEL: Float = 128f

        /** Luminance offset of `brightness = ±1`, in levels. */
        private const val BRIGHTNESS_SPAN: Float = 64f

        /** The curve that maps every level to itself. */
        val IDENTITY: ToneCurve = ToneCurve(IntArray(LEVELS) { it })

        /**
         * Builds the curve for one analysed page.
         *
         * @param inkLevel dark anchor of the page (histogram ink percentile).
         * @param paperLevel bright anchor of the page (histogram paper
         *   percentile).
         * @param targetPaperLevel where [paperLevel] is mapped to.
         * @param maxGain upper bound of the ink-to-paper slope.
         * @param strength 0 keeps the input, 1 applies the curve fully.
         */
        fun build(
            inkLevel: Int,
            paperLevel: Int,
            targetPaperLevel: Int,
            maxGain: Float,
            strength: Float
        ): ToneCurve {
            require(maxGain >= 1f) { "Maximum gain must be at least 1, was $maxGain." }
            require(strength in 0f..1f) { "Strength must be in 0..1, was $strength." }

            val ink = inkLevel.coerceIn(0, LEVELS - 1)
            val paper = paperLevel.coerceIn(ink, LEVELS - 1)
            val span = paper - ink
            val target = targetPaperLevel.coerceIn(0, LEVELS - 1)

            val gain = if (span == 0) {
                1f
            } else {
                val needed = (target - ink).toFloat() / span.toFloat()
                needed.coerceIn(1f, maxGain)
            }
            // Both segments must meet exactly at the paper point.
            val paperOut = if (span == 0) paper else ink + (span * gain).roundToInt()
            val shoulderSlope = if (paper >= LEVELS - 1) {
                0f
            } else {
                (LEVELS - 1 - paperOut).toFloat() / (LEVELS - 1 - paper).toFloat()
            }

            val mapped = IntArray(LEVELS)
            for (level in 0 until LEVELS) {
                val value = when {
                    level <= ink -> level
                    level <= paper -> ink + ((level - ink) * gain).roundToInt()
                    else -> paperOut + ((level - paper) * shoulderSlope).roundToInt()
                }
                mapped[level] = value.coerceIn(0, LEVELS - 1)
            }

            if (strength >= 1f) {
                return ToneCurve(monotone(mapped))
            }
            if (strength <= 0f) {
                return IDENTITY
            }
            val blended = IntArray(LEVELS) { level ->
                (level + strength * (mapped[level] - level)).roundToInt()
            }
            return ToneCurve(monotone(blended))
        }

        private fun monotone(values: IntArray): IntArray {
            val output = IntArray(values.size)
            var previous = 0
            for (index in values.indices) {
                previous = max(values[index], previous)
                output[index] = previous
            }
            return output
        }
    }
}
