package com.eidric.imagetopdf.scanner.enhancement

/**
 * Requested scan enhancement for one page.
 *
 * The mode selects the *color* treatment only; sharpening is a separate,
 * composable parameter ([SharpenParams]) and is never a fourth mode.
 *
 * - [ORIGINAL] applies no enhancement at all: the rectified page keeps its
 *   decoded pixels (EXIF corrected, sRGB, composited on white and still
 *   opaque). No tone curve, no grayscale conversion, no binarization and no
 *   sharpening. The confirmed crop and the user rotation are still applied,
 *   because both are geometry, not enhancement.
 * - [AUTO_COLOR] is the product default: clean paper, natural colors.
 * - [GRAYSCALE] produces a neutral single-channel scan.
 * - [BLACK_AND_WHITE] produces a two-level page, falling back to grayscale when
 *   the input does not satisfy the white-paper/black-ink document assumption.
 *
 * The enum is persisted by *name* in the page codec, so adding a value is
 * backward compatible: a session written before this mode existed still decodes
 * (none of its stored names disappeared) and a session written with [ORIGINAL]
 * decodes on a build that knows it.
 */
enum class EnhancementMode {
    ORIGINAL,
    AUTO_COLOR,
    GRAYSCALE,
    BLACK_AND_WHITE
}
