package com.eidric.imagetopdf.scanner.processing

import androidx.core.net.toUri
import android.net.Uri
import com.eidric.imagetopdf.scanner.enhancement.AutoToneParams
import com.eidric.imagetopdf.scanner.enhancement.BinarizationGuards
import com.eidric.imagetopdf.scanner.enhancement.BinarizationParams
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.enhancement.SharpenParams
import com.eidric.imagetopdf.scanner.enhancement.ToneStatistics
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import kotlin.math.roundToLong

/**
 * The wire representation of one [ScanPageSpec].
 *
 * The URI is kept as a [String] here on purpose: it makes the complete codec pure
 * Kotlin, so the encoding, the escaping, the bounds and every error path are
 * host-testable without an Android [Uri]. [ScanPageSpecCodec.encode] /
 * [ScanPageSpecCodec.decode] are the two thin [Uri] adapters on top.
 *
 * [corners] are the canonical top-left, top-right, bottom-right, bottom-left
 * corners of the crop.
 */
internal data class ScanPageRecord(
    val imageId: Long,
    val uri: String,
    val corners: List<ScanPoint>,
    val quadOrigin: QuadOrigin,
    val confidence: DetectionConfidence?,
    val reviewConfirmed: Boolean,
    val enhancement: ScanEnhancementSettings,
    val quarterTurns: Int,
    val autoTone: ToneStatistics
)

/**
 * Versioned, locale independent codec for scan page specifications.
 *
 * ### Format (version v33)
 *
 * One page is one line: a version token followed by `key=value` fields separated
 * by `;`. Multiple pages are separated by `\n`. Field order is fixed and the
 * writer is deterministic: encoding the same spec always produces the same
 * string, and `encode(decode(text)) == text` for every text this codec produced.
 *
 * ```
 * v33;id=42;uri=content://media/external/images/media/42;q=0,0,1000000,0,...
 * ```
 *
 * ### Numeric encoding
 *
 * No floating point text is ever written: a `Locale` with a comma decimal
 * separator (or any other locale) cannot corrupt the record.
 *
 * | value                                   | scale        | resolution |
 * |-----------------------------------------|--------------|------------|
 * | quad corners                            | 1_000_000    | 1e-6       |
 * | tone `strength`, both percentiles       | 10_000       | 1e-4       |
 * | `minInkEvidence`                        | 10_000       | 1e-4       |
 * | every other floating point parameter    | 1_000        | 1e-3       |
 * | integer parameters, quarter turns, ids  | 1            | 1          |
 *
 * The two high resolution groups are the values where a per-mille rounding would
 * change the meaning (`inkPercentile = 0.0015` would collapse onto `0.002`, and
 * the default `minInkEvidence = 0.0002` would become `0`). The same table holds
 * for the automatic tone statistics (`mean`/`std` use per-mille, the reference
 * levels are integers).
 *
 * ### URI encoding
 *
 * The URI is percent-escaped byte by byte (UTF-8) for every byte that is not a
 * printable ASCII character, and for `%` and `;`. Records therefore survive
 * spaces, `=`, `&`, `?`, `#`, `,`, `/`, `:`, Unicode and every separator the
 * format itself uses, and the line based multi page container cannot be broken by
 * a URI that contains a newline.
 *
 * ### Defensive rules
 *
 * - at most [MAX_PAGES] pages per container,
 * - at most [MAX_SERIALIZED_LENGTH] characters in total,
 * - an unknown version, a missing/duplicate field, a malformed number, an unknown
 *   enum value or an invalid quad rejects **that record** (the decoder returns
 *   `null`), never an exception and never a crash,
 * - a quantitative value outside its legal interval is clamped onto the interval
 *   (the result is always a legal parameter object),
 * - a structural value (quarter turns, window radius, pixel count) outside its
 *   legal set rejects the record,
 * - a relational violation that clamping cannot repair (ink level above paper
 *   level) rejects the record.
 *
 * ### Version migration
 *
 * [VERSION] is 33. It adds exactly two fields, the independent user tone
 * adjustments `ub` (brightness) and `uc` (contrast), both in `-1..1` and both
 * neutral at `0`. v32 records do not contain them; the decoder accepts a `v32`
 * header and reads a missing user tone field as the neutral `0`, so every session
 * written before this field pair existed keeps decoding with its stored crop,
 * origin, confirmation flag, enhancement parameters, tone statistics and
 * rotation intact.
 *
 * The v33 writer always emits both fields, and a `v33` record **without** them is
 * rejected (a new record is either complete or corrupt). There is no downgrade
 * path by design: a v32 build cannot read a v33 record, which is why the version
 * token is bumped instead of silently adding keys to the frozen v32 layout.
 * Downgrade compatibility is out of scope for this project.
 *
 * No other field, order or meaning changed, and v32 remains readable by this
 * decoder.
 *
 * This codec does not touch storage. SharedPreferences, `SavedStateHandle` and
 * session persistence belong to S4; they only need [encodePages] / [decodePages].
 */
object ScanPageSpecCodec {

    /** The record version this codec writes. */
    const val VERSION: Int = 33

    /** Maximum number of pages one container may hold. */
    const val MAX_PAGES: Int = 256

    /** Maximum length of one encoded container, in characters. */
    const val MAX_SERIALIZED_LENGTH: Int = 128 * 1024

    private const val VERSION_TOKEN = "v33"

    /** The only older version this decoder still reads (user tone = neutral). */
    private const val LEGACY_VERSION_TOKEN = "v32"

    /** Numeric value of [LEGACY_VERSION_TOKEN]; used for the read branch. */
    private const val LEGACY_VERSION = 32

    private const val NULL_CONFIDENCE = "NULL"
    private const val FIELD_SEPARATOR = ';'
    private const val VALUE_SEPARATOR = ','
    private const val RECORD_SEPARATOR = '\n'
    private const val CORNER_COORDINATE_COUNT = 8

    private const val MICRO_UNITS = 1_000_000L
    private const val PER_MILLE = 1_000L
    private const val PER_TEN_THOUSAND = 10_000L

    /**
     * Field keys; constants keep the writer and the reader in sync.
     *
     * The names are short on purpose: a page record carries 40 fields, and the
     * 128 KB container limit has to hold 256 of them. Long descriptive names
     * would make a full session unrepresentable.
     */
    private object Keys {
        const val IMAGE_ID = "id"
        const val URI = "uri"
        const val QUAD = "q"
        const val ORIGIN = "org"
        const val CONFIDENCE = "conf"
        const val REVIEW = "rev"
        const val MODE = "mode"
        const val AUTO_STRENGTH = "at.s"
        const val AUTO_INK = "at.i"
        const val AUTO_PAPER = "at.p"
        const val AUTO_TARGET = "at.t"
        const val AUTO_GAIN = "at.g"
        const val SHARPEN = "sk"
        const val BIN_RADIUS = "bn.r"
        const val BIN_RADIUS_FRACTION = "bn.rf"
        const val BIN_K = "bn.k"
        const val BIN_DYNAMIC_RANGE = "bn.dr"
        const val BIN_NOISE_BASE = "bn.nb"
        const val BIN_NOISE_SIGMA_SCALE = "bn.ns"
        const val BIN_NOISE_CAP = "bn.nc"
        const val BIN_MAX_OFFSET = "bn.mo"
        const val BIN_DEEP_INK_RATIO = "bn.ir"
        const val BIN_DEEP_INK_MIN = "bn.il"
        const val BIN_DESPECKLE = "bn.ds"
        const val BIN_DESPECKLE_SIGMA = "bn.sg"
        const val GUARD_MIN_PAPER = "gd.mp"
        const val GUARD_MIN_CONTRAST = "gd.mc"
        const val GUARD_CONTRAST_SAFETY = "gd.cs"
        const val GUARD_MAX_CHROMA = "gd.ch"
        const val GUARD_MIN_INK_EVIDENCE = "gd.ie"
        const val GUARD_MAX_INK_FRACTION = "gd.if"
        const val GUARD_BLANK_NOISE = "gd.bn"
        const val QUARTER_TURNS = "turn"
        const val STATS_PIXELS = "st.px"
        const val STATS_MEAN = "st.m"
        const val STATS_STD = "st.d"
        const val STATS_PAPER = "st.pp"
        const val STATS_INK = "st.ik"

        /** User brightness (`-1..1`, neutral 0); added in v33. */
        const val USER_BRIGHTNESS = "ub"

        /** User contrast (`-1..1`, neutral 0); added in v33. */
        const val USER_CONTRAST = "uc"

        /**
         * Every field a v32 or v33 record may contain.
         *
         * An unknown field rejects the record instead of being ignored. The two
         * user tone fields exist only in v33 records; the decoder reads them as
         * neutral `0` when a v32 record does not carry them.
         */
        val ALL: Set<String> = setOf(
            IMAGE_ID,
            URI,
            QUAD,
            ORIGIN,
            CONFIDENCE,
            REVIEW,
            MODE,
            AUTO_STRENGTH,
            AUTO_INK,
            AUTO_PAPER,
            AUTO_TARGET,
            AUTO_GAIN,
            SHARPEN,
            BIN_RADIUS,
            BIN_RADIUS_FRACTION,
            BIN_K,
            BIN_DYNAMIC_RANGE,
            BIN_NOISE_BASE,
            BIN_NOISE_SIGMA_SCALE,
            BIN_NOISE_CAP,
            BIN_MAX_OFFSET,
            BIN_DEEP_INK_RATIO,
            BIN_DEEP_INK_MIN,
            BIN_DESPECKLE,
            BIN_DESPECKLE_SIGMA,
            GUARD_MIN_PAPER,
            GUARD_MIN_CONTRAST,
            GUARD_CONTRAST_SAFETY,
            GUARD_MAX_CHROMA,
            GUARD_MIN_INK_EVIDENCE,
            GUARD_MAX_INK_FRACTION,
            GUARD_BLANK_NOISE,
            QUARTER_TURNS,
            STATS_PIXELS,
            STATS_MEAN,
            STATS_STD,
            STATS_PAPER,
            STATS_INK,
            USER_BRIGHTNESS,
            USER_CONTRAST
        )
    }

    // ---------------------------------------------------------------------
    // Public Android facing API
    // ---------------------------------------------------------------------

    /** Encodes one page specification, including its URI. */
    fun encode(spec: ScanPageSpec): String = encodeRecord(recordOf(spec))

    /**
     * Decodes one page specification.
     *
     * @return the spec, or `null` when the record is invalid, unknown, or longer
     *   than [MAX_SERIALIZED_LENGTH]. Never throws.
     */
    fun decode(record: String): ScanPageSpec? = decodeRecord(record)?.toScanPageSpec()

    /**
     * Encodes a whole session.
     *
     * @throws IllegalArgumentException when there are more than [MAX_PAGES] pages
     *   or the result exceeds [MAX_SERIALIZED_LENGTH].
     */
    fun encodePages(specs: List<ScanPageSpec>): String =
        encodeRecordList(specs.map(::recordOf))

    /**
     * Decodes a whole session.
     *
     * Invalid records are skipped; a container that violates the page count or
     * the total length is refused as a whole (an empty list), because silently
     * dropping the tail of a persisted session would be worse than reporting it.
     */
    fun decodePages(text: String): List<ScanPageSpec> =
        decodeRecordList(text).mapNotNull { it.toScanPageSpec() }

    // ---------------------------------------------------------------------
    // Pure record layer (host JVM testable)
    // ---------------------------------------------------------------------

    internal fun recordOf(spec: ScanPageSpec): ScanPageRecord = ScanPageRecord(
        imageId = spec.imageId,
        uri = spec.uri.toString(),
        corners = spec.quad.corners,
        quadOrigin = spec.quadOrigin,
        confidence = spec.confidence,
        reviewConfirmed = spec.reviewConfirmed,
        enhancement = spec.enhancement,
        quarterTurns = spec.quarterTurns,
        autoTone = spec.autoTone
    )

    internal fun ScanPageRecord.toScanPageSpec(): ScanPageSpec? = try {
        ScanPageSpec(
            imageId = imageId,
            uri = uri.toUri(),
            quad = ScanQuad.of(corners[0], corners[1], corners[2], corners[3]),
            quadOrigin = quadOrigin,
            confidence = confidence,
            reviewConfirmed = reviewConfirmed,
            enhancement = enhancement,
            quarterTurns = quarterTurns,
            autoTone = autoTone
        )
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: IndexOutOfBoundsException) {
        // Defensive: [corners] always holds four points after decoding.
        null
    }

    internal fun encodeRecord(record: ScanPageRecord): String {
        require(record.corners.size == 4) {
            "A page record needs exactly four corners, had ${record.corners.size}."
        }
        val autoTone = record.enhancement.autoTone
        val binarization = record.enhancement.binarization
        val guards = record.enhancement.binarizationGuards
        val statistics = record.autoTone
        val text = buildString(768) {
            append(VERSION_TOKEN)
            field(Keys.IMAGE_ID, record.imageId.toString())
            field(Keys.URI, escape(record.uri))
            field(
                Keys.QUAD,
                record.corners.joinToString(VALUE_SEPARATOR.toString()) { point ->
                    "${micro(point.x)},${micro(point.y)}"
                }
            )
            field(Keys.ORIGIN, record.quadOrigin.name)
            field(Keys.CONFIDENCE, record.confidence?.name ?: NULL_CONFIDENCE)
            field(Keys.REVIEW, if (record.reviewConfirmed) "1" else "0")
            field(Keys.MODE, record.enhancement.mode.name)
            field(Keys.AUTO_STRENGTH, scaled(autoTone.strength, PER_TEN_THOUSAND))
            field(Keys.AUTO_INK, scaled(autoTone.inkPercentile, PER_TEN_THOUSAND))
            field(Keys.AUTO_PAPER, scaled(autoTone.paperPercentile, PER_TEN_THOUSAND))
            field(Keys.AUTO_TARGET, autoTone.targetPaperLevel.toString())
            field(Keys.AUTO_GAIN, scaled(autoTone.maxGain, PER_MILLE))
            field(Keys.SHARPEN, scaled(record.enhancement.sharpen.amount, PER_MILLE))
            field(Keys.BIN_RADIUS, binarization.windowRadiusPx.toString())
            field(Keys.BIN_RADIUS_FRACTION, scaled(binarization.windowRadiusFraction, PER_MILLE))
            field(Keys.BIN_K, scaled(binarization.k, PER_MILLE))
            field(Keys.BIN_DYNAMIC_RANGE, scaled(binarization.dynamicRange, PER_MILLE))
            field(Keys.BIN_NOISE_BASE, binarization.noiseMarginBasePx.toString())
            field(Keys.BIN_NOISE_SIGMA_SCALE, scaled(binarization.noiseMarginSigmaScale, PER_MILLE))
            field(Keys.BIN_NOISE_CAP, binarization.noiseMarginCapPx.toString())
            field(Keys.BIN_MAX_OFFSET, binarization.maxThresholdOffsetPx.toString())
            field(Keys.BIN_DEEP_INK_RATIO, scaled(binarization.deepInkRatio, PER_MILLE))
            field(Keys.BIN_DEEP_INK_MIN, binarization.deepInkMinimumLevel.toString())
            field(Keys.BIN_DESPECKLE, if (binarization.despeckle) "1" else "0")
            field(
                Keys.BIN_DESPECKLE_SIGMA,
                scaled(binarization.despeckleMinNoiseSigma, PER_MILLE)
            )
            field(Keys.GUARD_MIN_PAPER, guards.minPaperLevel.toString())
            field(Keys.GUARD_MIN_CONTRAST, guards.minContrast.toString())
            field(Keys.GUARD_CONTRAST_SAFETY, guards.contrastSafetyPx.toString())
            field(Keys.GUARD_MAX_CHROMA, scaled(guards.maxPaperChroma, PER_MILLE))
            field(
                Keys.GUARD_MIN_INK_EVIDENCE,
                scaled(guards.minInkEvidence, PER_TEN_THOUSAND)
            )
            field(Keys.GUARD_MAX_INK_FRACTION, scaled(guards.maxInkFraction, PER_MILLE))
            field(Keys.GUARD_BLANK_NOISE, scaled(guards.blankNoiseSigma, PER_MILLE))
            field(Keys.QUARTER_TURNS, record.quarterTurns.toString())
            field(Keys.STATS_PIXELS, statistics.pixelCount.toString())
            field(Keys.STATS_MEAN, scaled(statistics.meanLuma, PER_MILLE))
            field(Keys.STATS_STD, scaled(statistics.stdDevLuma, PER_MILLE))
            field(Keys.STATS_PAPER, statistics.paperLevel.toString())
            field(Keys.STATS_INK, statistics.inkLevel.toString())
            // v33 adds the independent user tone adjustments at the end so the
            // v32 field prefix stays byte-identical.
            field(
                Keys.USER_BRIGHTNESS,
                scaled(record.enhancement.brightness, PER_MILLE)
            )
            field(
                Keys.USER_CONTRAST,
                scaled(record.enhancement.contrast, PER_MILLE)
            )
        }
        require(text.length <= MAX_SERIALIZED_LENGTH) {
            "An encoded page record must not exceed $MAX_SERIALIZED_LENGTH characters, " +
                "was ${text.length}."
        }
        return text
    }

    internal fun decodeRecord(record: String): ScanPageRecord? {
        if (record.length > MAX_SERIALIZED_LENGTH) return null
        return try {
            parseRecord(record)
        } catch (e: InvalidRecordException) {
            null
        } catch (e: IllegalArgumentException) {
            // ScanQuad / ScanEnhancementSettings / ToneStatistics validation.
            null
        }
    }

    internal fun encodeRecordList(records: List<ScanPageRecord>): String {
        require(records.size <= MAX_PAGES) {
            "At most $MAX_PAGES pages can be encoded, was ${records.size}."
        }
        val text = records.joinToString(RECORD_SEPARATOR.toString()) { encodeRecord(it) }
        require(text.length <= MAX_SERIALIZED_LENGTH) {
            "The encoded session must not exceed $MAX_SERIALIZED_LENGTH characters, " +
                "was ${text.length}."
        }
        return text
    }

    internal fun decodeRecordList(text: String): List<ScanPageRecord> {
        if (text.isEmpty()) return emptyList()
        if (text.length > MAX_SERIALIZED_LENGTH) return emptyList()
        val lines = text.split(RECORD_SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.size > MAX_PAGES) return emptyList()
        return lines.mapNotNull { decodeRecord(it) }
    }

    // ---------------------------------------------------------------------
    // Parsing
    // ---------------------------------------------------------------------

    private fun parseRecord(record: String): ScanPageRecord {
        val parsed = parseFields(record.trim())
        val fields = parsed.values
        val enhancement = ScanEnhancementSettings(
            mode = fields.enumValue<EnhancementMode>(Keys.MODE),
            autoTone = AutoToneParams(
                strength = fields.scaled(Keys.AUTO_STRENGTH, PER_TEN_THOUSAND, 0L, PER_TEN_THOUSAND),
                inkPercentile = fields.scaled(Keys.AUTO_INK, PER_TEN_THOUSAND, 1L, 2_499L),
                paperPercentile = fields.scaled(
                    Keys.AUTO_PAPER,
                    PER_TEN_THOUSAND,
                    5_001L,
                    9_999L
                ),
                targetPaperLevel = fields.intValue(Keys.AUTO_TARGET, 128, 254),
                maxGain = fields.scaled(Keys.AUTO_GAIN, PER_MILLE, PER_MILLE, 3 * PER_MILLE)
            ),
            sharpen = SharpenParams(
                amount = fields.scaled(
                    Keys.SHARPEN,
                    PER_MILLE,
                    0L,
                    (SharpenParams.MAX_AMOUNT * PER_MILLE).roundToLong()
                )
            ),
            binarization = parseBinarization(fields),
            binarizationGuards = parseGuards(fields),
            brightness = fields.userToneValue(
                Keys.USER_BRIGHTNESS,
                PER_MILLE,
                parsed.version
            ),
            contrast = fields.userToneValue(
                Keys.USER_CONTRAST,
                PER_MILLE,
                parsed.version
            )
        )
        val autoTone = parseStatistics(fields)
        return ScanPageRecord(
            imageId = fields.longValue(Keys.IMAGE_ID),
            uri = unescape(fields.required(Keys.URI)),
            corners = fields.quadValue(Keys.QUAD).corners,
            quadOrigin = fields.enumValue<QuadOrigin>(Keys.ORIGIN),
            confidence = fields.confidenceValue(),
            reviewConfirmed = fields.booleanValue(Keys.REVIEW),
            enhancement = enhancement,
            quarterTurns = fields.strictInt(
                Keys.QUARTER_TURNS,
                ScanPageSpecRules.MIN_QUARTER_TURNS,
                ScanPageSpecRules.MAX_QUARTER_TURNS
            ),
            autoTone = autoTone
        )
    }

    private fun parseBinarization(fields: Map<String, String>): BinarizationParams {
        val radius = fields.longValue(Keys.BIN_RADIUS)
        if (radius != 0L && radius !in
            BinarizationParams.MIN_WINDOW_RADIUS_PX.toLong()..
                BinarizationParams.MAX_WINDOW_RADIUS_PX.toLong()
        ) {
            throw InvalidRecordException(
                "Field '${Keys.BIN_RADIUS}' must be 0 or in " +
                    "${BinarizationParams.MIN_WINDOW_RADIUS_PX}.." +
                    "${BinarizationParams.MAX_WINDOW_RADIUS_PX}, was $radius."
            )
        }
        val noiseBase = fields.intValue(Keys.BIN_NOISE_BASE, 1, 64)
        return BinarizationParams(
            windowRadiusPx = radius.toInt(),
            windowRadiusFraction = fields.scaled(
                Keys.BIN_RADIUS_FRACTION,
                PER_MILLE,
                1L,
                50L
            ),
            k = fields.scaled(Keys.BIN_K, PER_MILLE, 10L, 500L),
            dynamicRange = fields.scaled(
                Keys.BIN_DYNAMIC_RANGE,
                PER_MILLE,
                32 * PER_MILLE,
                255 * PER_MILLE
            ),
            noiseMarginBasePx = noiseBase,
            noiseMarginSigmaScale = fields.scaled(
                Keys.BIN_NOISE_SIGMA_SCALE,
                PER_MILLE,
                0L,
                8 * PER_MILLE
            ),
            noiseMarginCapPx = fields.intValue(Keys.BIN_NOISE_CAP, noiseBase, 255),
            maxThresholdOffsetPx = fields.intValue(Keys.BIN_MAX_OFFSET, noiseBase, 255),
            deepInkRatio = fields.scaled(Keys.BIN_DEEP_INK_RATIO, PER_MILLE, 50L, 600L),
            deepInkMinimumLevel = fields.intValue(Keys.BIN_DEEP_INK_MIN, 0, 128),
            despeckle = fields.booleanValue(Keys.BIN_DESPECKLE),
            despeckleMinNoiseSigma = fields.scaled(
                Keys.BIN_DESPECKLE_SIGMA,
                PER_MILLE,
                0L,
                64 * PER_MILLE
            )
        )
    }

    private fun parseGuards(fields: Map<String, String>): BinarizationGuards = BinarizationGuards(
        minPaperLevel = fields.intValue(Keys.GUARD_MIN_PAPER, 32, 200),
        minContrast = fields.intValue(Keys.GUARD_MIN_CONTRAST, 1, 128),
        contrastSafetyPx = fields.intValue(Keys.GUARD_CONTRAST_SAFETY, 0, 64),
        maxPaperChroma = fields.scaled(
            Keys.GUARD_MAX_CHROMA,
            PER_MILLE,
            0L,
            128 * PER_MILLE
        ),
        minInkEvidence = fields.scaled(
            Keys.GUARD_MIN_INK_EVIDENCE,
            PER_TEN_THOUSAND,
            0L,
            1_000L
        ),
        maxInkFraction = fields.scaled(Keys.GUARD_MAX_INK_FRACTION, PER_MILLE, 50L, 950L),
        blankNoiseSigma = fields.scaled(Keys.GUARD_BLANK_NOISE, PER_MILLE, 0L, 64 * PER_MILLE)
    )

    private fun parseStatistics(fields: Map<String, String>): ToneStatistics {
        val statistics = ToneStatistics(
            pixelCount = fields.strictInt(Keys.STATS_PIXELS, 1, Int.MAX_VALUE),
            meanLuma = fields.scaled(Keys.STATS_MEAN, PER_MILLE, 0L, 255 * PER_MILLE),
            stdDevLuma = fields.scaled(Keys.STATS_STD, PER_MILLE, 0L, 255 * PER_MILLE),
            paperLevel = fields.intValue(Keys.STATS_PAPER, 0, 255),
            inkLevel = fields.intValue(Keys.STATS_INK, 0, 255)
        )
        if (statistics.inkLevel > statistics.paperLevel) {
            throw InvalidRecordException(
                "The stored ink level (${statistics.inkLevel}) exceeds the paper level " +
                    "(${statistics.paperLevel})."
            )
        }
        return statistics
    }

    private fun parseFields(text: String): ParsedFields {
        if (text.isEmpty()) throw InvalidRecordException("The record is empty.")
        val parts = text.split(FIELD_SEPARATOR)
        val version = when (parts[0]) {
            VERSION_TOKEN -> VERSION
            LEGACY_VERSION_TOKEN -> LEGACY_VERSION
            else -> throw InvalidRecordException("Unsupported record version '${parts[0]}'.")
        }
        val fields = LinkedHashMap<String, String>(parts.size)
        for (index in 1 until parts.size) {
            val part = parts[index]
            if (part.isEmpty()) continue
            val separator = part.indexOf('=')
            if (separator <= 0) {
                throw InvalidRecordException("Malformed field '$part'.")
            }
            val key = part.substring(0, separator)
            val value = part.substring(separator + 1)
            if (key !in Keys.ALL) {
                throw InvalidRecordException("Unknown field '$key'.")
            }
            if (fields.put(key, value) != null) {
                throw InvalidRecordException("Duplicate field '$key'.")
            }
        }
        return ParsedFields(version = version, values = fields)
    }

    /** A parsed record header plus its fields. */
    private class ParsedFields(
        val version: Int,
        val values: Map<String, String>
    )

    private fun Map<String, String>.required(key: String): String =
        this[key] ?: throw InvalidRecordException("Missing field '$key'.")

    private fun Map<String, String>.longValue(key: String): Long {
        val text = required(key)
        return text.toLongOrNull()
            ?: throw InvalidRecordException("Field '$key' is not an integer: '$text'.")
    }

    /** Reads a clamped, scaled floating point value. */
    private fun Map<String, String>.scaled(
        key: String,
        scale: Long,
        minimum: Long,
        maximum: Long
    ): Float {
        val raw = longValue(key).coerceIn(minimum, maximum)
        return raw.toFloat() / scale.toFloat()
    }

    /**
     * Reads a v33 user tone value (`-1..1`).
     *
     * A v32 record predates the field and means the neutral `0`; a v33 record
     * without the field is incomplete and rejected. Values outside `-1..1` are
     * clamped, like every other quantitative field.
     */
    private fun Map<String, String>.userToneValue(
        key: String,
        scale: Long,
        version: Int
    ): Float {
        val text = this[key]
        if (text == null) {
            if (version >= VERSION) throw InvalidRecordException("Missing field '$key'.")
            return 0f
        }
        val raw = text.toLongOrNull()
            ?: throw InvalidRecordException("Field '$key' is not an integer: '$text'.")
        return raw.coerceIn(-scale, scale).toFloat() / scale.toFloat()
    }

    /** Reads a clamped integer value. */
    private fun Map<String, String>.intValue(key: String, minimum: Int, maximum: Int): Int =
        longValue(key).coerceIn(minimum.toLong(), maximum.toLong()).toInt()

    /** Reads an integer value that must be inside the range; otherwise rejects. */
    private fun Map<String, String>.strictInt(key: String, minimum: Int, maximum: Int): Int {
        val value = longValue(key)
        if (value < minimum || value > maximum) {
            throw InvalidRecordException("Field '$key' is out of range: $value.")
        }
        return value.toInt()
    }

    private inline fun <reified T : Enum<T>> Map<String, String>.enumValue(key: String): T {
        val text = required(key)
        for (value in enumValues<T>()) {
            if (value.name == text) return value
        }
        throw InvalidRecordException("Field '$key' has an unknown value '$text'.")
    }

    private fun Map<String, String>.booleanValue(key: String): Boolean =
        when (required(key)) {
            "1" -> true
            "0" -> false
            else -> throw InvalidRecordException("Field '$key' must be 0 or 1.")
        }

    private fun Map<String, String>.confidenceValue(): DetectionConfidence? {
        val text = required(Keys.CONFIDENCE)
        if (text == NULL_CONFIDENCE) return null
        for (value in DetectionConfidence.entries) {
            if (value.name == text) return value
        }
        throw InvalidRecordException("Field '${Keys.CONFIDENCE}' has an unknown value '$text'.")
    }

    private fun Map<String, String>.quadValue(key: String): ScanQuad {
        val parts = required(key).split(VALUE_SEPARATOR)
        if (parts.size != CORNER_COORDINATE_COUNT) {
            throw InvalidRecordException(
                "Field '$key' must hold $CORNER_COORDINATE_COUNT coordinates, " +
                    "had ${parts.size}."
            )
        }
        val coordinates = FloatArray(parts.size)
        for (index in parts.indices) {
            val raw = parts[index].toLongOrNull()
                ?: throw InvalidRecordException(
                    "Field '$key' coordinate '$parts[index]' is not an integer."
                )
            coordinates[index] = raw.coerceIn(0L, MICRO_UNITS).toFloat() / MICRO_UNITS.toFloat()
        }
        return try {
            ScanQuad.of(
                ScanPoint(coordinates[0], coordinates[1]),
                ScanPoint(coordinates[2], coordinates[3]),
                ScanPoint(coordinates[4], coordinates[5]),
                ScanPoint(coordinates[6], coordinates[7])
            )
        } catch (e: IllegalArgumentException) {
            throw InvalidRecordException("Field '$key' is not a valid document quad.", e)
        }
    }

    // ---------------------------------------------------------------------
    // Text helpers
    // ---------------------------------------------------------------------

    private fun StringBuilder.field(key: String, value: String) {
        append(FIELD_SEPARATOR)
        append(key)
        append('=')
        append(value)
    }

    private fun micro(value: Float): Long = (value.toDouble() * MICRO_UNITS).roundToLong()

    private fun scaled(value: Float, scale: Long): String =
        (value.toDouble() * scale.toDouble()).roundToLong().toString()

    private const val HEX_DIGITS = "0123456789ABCDEF"

    /**
     * Escapes everything that is not printable ASCII, plus `%` (the escape
     * character) and `;` (the field separator).
     */
    private fun escape(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val builder = StringBuilder(bytes.size + 8)
        for (byte in bytes) {
            val code = byte.toInt() and 0xFF
            if (code in 0x21..0x7E && code != '%'.code && code != ';'.code) {
                builder.append(code.toChar())
            } else {
                builder.append('%')
                builder.append(HEX_DIGITS[code ushr 4])
                builder.append(HEX_DIGITS[code and 0x0F])
            }
        }
        return builder.toString()
    }

    /** Reverses [escape]; rejects malformed or non canonical input. */
    private fun unescape(value: String): String {
        val bytes = ByteArray(value.length)
        var count = 0
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character == '%') {
                if (index + 2 >= value.length) {
                    throw InvalidRecordException("Truncated escape sequence in the URI.")
                }
                val high = hexValue(value[index + 1])
                val low = hexValue(value[index + 2])
                if (high < 0 || low < 0) {
                    throw InvalidRecordException("Malformed escape sequence in the URI.")
                }
                bytes[count++] = ((high shl 4) or low).toByte()
                index += 3
            } else {
                val code = character.code
                if (code < 0x21 || code > 0x7E) {
                    throw InvalidRecordException(
                        "The URI contains an unescaped character (code $code)."
                    )
                }
                bytes[count++] = code.toByte()
                index++
            }
        }
        return String(bytes, 0, count, Charsets.UTF_8)
    }

    private fun hexValue(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in 'A'..'F' -> character - 'A' + 10
        in 'a'..'f' -> character - 'a' + 10
        else -> -1
    }

    /** Internal signal; never leaves this object. */
    private class InvalidRecordException(
        message: String,
        cause: Throwable? = null
    ) : Exception(message, cause)
}
