package com.eidric.imagetopdf.scanner.persistence

import com.eidric.imagetopdf.scanner.processing.ScanPageRecord
import com.eidric.imagetopdf.scanner.processing.ScanPageSpecCodec

/**
 * One page identity in a persisted scan session.
 *
 * The URI is kept as a [String] on purpose: the complete container model stays
 * pure Kotlin, so every limit and every corrupt-input path is host-testable
 * without an Android `Uri`. [ScanPageSpecCodec] is used unchanged for [spec];
 * this model only adds the page identity that the codec container cannot
 * preserve (order and pages that were never scanned).
 *
 * [spec] is `null` for a page that was picked but not successfully scanned. Such
 * a page is restored as `Unscanned`; it is never dropped just because it has no
 * specification yet.
 */
internal data class PersistedScanPage(
    val imageId: Long,
    val uri: String,
    val spec: ScanPageRecord?
)

/**
 * Result of encoding a session, including everything the caller must keep
 * visible as a persistence problem.
 *
 * @property text the complete container text that was (or can be) written.
 * @property omittedImageIds pages that could not be represented at all because
 *   the page-count or total-length limit was exceeded. They are therefore not
 *   part of [text].
 * @property omittedSpecImageIds pages whose identity is in [text] but whose
 *   specification was dropped (single record too large, or the total length
 *   limit only allowed the identity). On restore they come back as `Unscanned`.
 */
internal data class PersistedScanSessionEncoding(
    val text: String,
    val persistedPageCount: Int,
    val persistedSpecCount: Int,
    val omittedImageIds: List<Long>,
    val omittedSpecImageIds: List<Long>
)

/**
 * The ordered, local snapshot of a scanner session.
 *
 * ### Format (version v1)
 *
 * ```
 * v1
 * <imageId>;<percentEscapedUri>
 * ...
 * --specs--
 * v33;...        (an unchanged ScanPageSpecCodec record, one per line)
 * ```
 *
 * The page section is always present, even when there are no specifications.
 * A spec record contains no raw newline (the codec escapes the URI), so the
 * line based container is safe. Specs are matched to pages by imageId, never by
 * URI: two selected images may point at the same URI.
 *
 * ### Limits
 *
 * The S3 codec limits are inherited unchanged:
 *
 * - at most [MAX_PERSISTED_PAGES] pages,
 * - at most [MAX_TOTAL_CHARS] characters for the complete container.
 *
 * A session that exceeds a limit is never returned as a success. Pages that
 * cannot be represented are listed in
 * [PersistedScanSessionEncoding.omittedImageIds]; specifications that cannot be
 * represented are listed in `omittedSpecImageIds`. A single corrupt spec line
 * only drops that specification; every other page is still restored.
 *
 * ### Decoding safety
 *
 * [decode] never throws. Unknown headers, impossible lengths, malformed page
 * lines and corrupt spec records are either skipped (one record) or reject the
 * containing text as a whole (header / total length / page count), because
 * silently accepting a truncated session would be worse than reporting it.
 */
internal data class PersistedScanSession(
    val pages: List<PersistedScanPage> = emptyList()
) {

    val isEmpty: Boolean
        get() = pages.isEmpty()

    /** True when at least one page carries a committed specification. */
    val hasSpecs: Boolean
        get() = pages.any { it.spec != null }

    /**
     * Encodes this session and trims it until it fits the S3 limits.
     *
     * Trimming is deterministic: specifications are dropped from the end first
     * (the page identities stay), then whole pages are dropped from the end only
     * if their identity lines still exceed the total limit.
     */
    fun encode(): PersistedScanSessionEncoding {
        val omittedImageIds = LinkedHashSet<Long>()
        val omittedSpecImageIds = LinkedHashSet<Long>()

        val kept = ArrayList<EncodedPage>(minOf(pages.size, MAX_PERSISTED_PAGES))
        val seenIds = HashSet<Long>(minOf(pages.size, MAX_PERSISTED_PAGES))
        for (page in pages) {
            if (kept.size >= MAX_PERSISTED_PAGES) {
                omittedImageIds += page.imageId
                continue
            }
            if (!seenIds.add(page.imageId)) {
                // The image list is supposed to assign unique ids. A duplicate
                // must not silently replace an earlier page; report it instead.
                omittedImageIds += page.imageId
                continue
            }
            val specText = page.spec?.let { record ->
                try {
                    ScanPageSpecCodec.encodeRecord(record)
                } catch (e: IllegalArgumentException) {
                    // One oversized/invalid record must not destroy the session.
                    omittedSpecImageIds += page.imageId
                    null
                }
            }
            kept += EncodedPage(page, specText)
        }

        while (true) {
            val text = render(kept, omittedSpecImageIds)
            if (text.length <= MAX_TOTAL_CHARS) {
                val specCount = kept.count {
                    it.specText != null && it.page.imageId !in omittedSpecImageIds
                }
                return PersistedScanSessionEncoding(
                    text = text,
                    persistedPageCount = kept.size,
                    persistedSpecCount = specCount,
                    omittedImageIds = omittedImageIds.toList(),
                    omittedSpecImageIds = omittedSpecImageIds.toList()
                )
            }

            // Prefer keeping page identities and dropping specs from the tail.
            val specIndex = kept.indexOfLast {
                it.specText != null && it.page.imageId !in omittedSpecImageIds
            }
            if (specIndex >= 0) {
                omittedSpecImageIds += kept[specIndex].page.imageId
                continue
            }

            if (kept.isEmpty()) {
                // The header alone always fits; this is only a defensive exit.
                return PersistedScanSessionEncoding(
                    text = HEADER,
                    persistedPageCount = 0,
                    persistedSpecCount = 0,
                    omittedImageIds = omittedImageIds.toList(),
                    omittedSpecImageIds = omittedSpecImageIds.toList()
                )
            }

            val dropped = kept.removeAt(kept.lastIndex)
            omittedImageIds += dropped.page.imageId
            if (dropped.specText != null) {
                omittedSpecImageIds += dropped.page.imageId
            }
        }
    }

    private fun render(
        pages: List<EncodedPage>,
        omittedSpecImageIds: Set<Long>
    ): String = buildString {
        append(HEADER)
        for (page in pages) {
            append(LINE_SEPARATOR)
            append(page.page.imageId)
            append(FIELD_SEPARATOR)
            append(escape(page.page.uri))
        }

        val specs = pages.filter {
            it.specText != null && it.page.imageId !in omittedSpecImageIds
        }
        if (specs.isNotEmpty()) {
            append(LINE_SEPARATOR)
            append(SPEC_SECTION)
            for (page in specs) {
                append(LINE_SEPARATOR)
                append(page.specText)
            }
        }
    }

    private data class EncodedPage(
        val page: PersistedScanPage,
        val specText: String?
    )

    companion object {

        /** Container version. The page record itself uses S3's v33. */
        const val VERSION: Int = 1

        /** Maximum number of page identities in one container. */
        const val MAX_PERSISTED_PAGES: Int = ScanPageSpecCodec.MAX_PAGES

        /** Maximum length of one container, inherited from the S3 codec. */
        const val MAX_TOTAL_CHARS: Int = ScanPageSpecCodec.MAX_SERIALIZED_LENGTH

        private const val HEADER = "v1"
        private const val SPEC_SECTION = "--specs--"
        private const val LINE_SEPARATOR = '\n'
        private const val FIELD_SEPARATOR = ';'

        /**
         * Decodes a container.
         *
         * @return the session, or `null` when [text] is null, empty, longer than
         *   [MAX_TOTAL_CHARS], has an unknown header, or declares too many pages.
         *   Individual malformed records are skipped, never thrown.
         */
        fun decode(text: String?): PersistedScanSession? {
            if (text.isNullOrEmpty()) return null
            if (text.length > MAX_TOTAL_CHARS) return null

            val lines = text.split(LINE_SEPARATOR)
            if (lines.isEmpty() || lines[0] != HEADER) return null

            val specSection = lines.indexOf(SPEC_SECTION)
            if (specSection == 0) return null

            val pageLines = if (specSection >= 0) {
                lines.subList(1, specSection)
            } else {
                lines.subList(1, lines.size)
            }
            if (pageLines.count { it.isNotBlank() } > MAX_PERSISTED_PAGES) return null

            val specs = HashMap<Long, ScanPageRecord>()
            if (specSection >= 0) {
                for (index in specSection + 1 until lines.size) {
                    val line = lines[index].trim()
                    if (line.isEmpty()) continue
                    val record = decodeSpec(line) ?: continue
                    // The first valid record wins; a duplicated id is corrupt.
                    if (record.imageId !in specs) specs[record.imageId] = record
                }
            }

            val pages = ArrayList<PersistedScanPage>(pageLines.size)
            val seenIds = HashSet<Long>(pageLines.size)
            for (line in pageLines) {
                val page = parsePage(line.trim()) ?: continue
                if (!seenIds.add(page.imageId)) continue
                // A record for a different URI must never be attached to this
                // page: that would render the wrong image under the right id.
                val spec = specs[page.imageId]?.takeIf { it.uri == page.uri }
                pages += page.copy(spec = spec)
            }
            return PersistedScanSession(pages = pages)
        }

        private fun decodeSpec(line: String): ScanPageRecord? = try {
            ScanPageSpecCodec.decodeRecord(line)
        } catch (e: Exception) {
            null
        }

        private fun parsePage(line: String): PersistedScanPage? {
            if (line.isEmpty()) return null
            val separator = line.indexOf(FIELD_SEPARATOR)
            if (separator <= 0 || separator == line.lastIndex) return null

            val imageId = line.substring(0, separator).toLongOrNull() ?: return null
            if (imageId <= 0L) return null

            val uri = unescape(line.substring(separator + 1)) ?: return null
            if (uri.isEmpty()) return null

            return PersistedScanPage(imageId = imageId, uri = uri, spec = null)
        }

        private const val HEX_DIGITS = "0123456789ABCDEF"

        /**
         * Escapes everything outside printable ASCII, plus `%` (the escape
         * character) and `;` (the field separator). This is the same contract as
         * the S3 codec URI field, so a URI can never break the container.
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

        /** Reverses [escape]; returns null for malformed input. */
        private fun unescape(value: String): String? {
            val bytes = ByteArray(value.length)
            var count = 0
            var index = 0
            while (index < value.length) {
                val character = value[index]
                if (character == '%') {
                    if (index + 2 >= value.length) return null
                    val high = hexValue(value[index + 1])
                    val low = hexValue(value[index + 2])
                    if (high < 0 || low < 0) return null
                    bytes[count++] = ((high shl 4) or low).toByte()
                    index += 3
                } else {
                    val code = character.code
                    if (code < 0x21 || code > 0x7E) return null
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
    }
}
