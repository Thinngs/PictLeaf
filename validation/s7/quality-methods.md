# S7 quality measurement methods

Status: **defined before measurement (S7.0)**. This file is the reference for
S7.3. Changing a method or a hard gate requires a new revision of this file and
a note in the S7 final report.

The goal is to keep the v3.2 quality requirements intact while making every
number reproducible. Nothing here relaxes a v3.2 threshold; where v3.2 has no
numeric threshold (colour), the method says so explicitly and the value is
recorded before a budget is agreed.

## 1. Measurement surface

- Metrics are computed on the **pipeline-rendered page bitmap** (the same
  `ScanPageSpec` path used by export), at the requested resolution (normally
  2560 px long edge), in sRGB, opaque, 8-bit per channel.
- The PDF is used for **visual review and page-level consistency**, not for
  pixel thresholds: PDFBox encodes JPEG q85, so a paper pixel is not expected
  to remain exactly 255 after PDF encoding.
- Screen captures are not a measurement surface. Phone and tablet displays have
  different colour profiles; subjective scores are recorded separately per
  device.
- S7.3 will add a **test-only** probe that renders fixture URIs through the real
  `ScanPipeline` and writes PNGs. No production code is changed for this.

## 2. Coordinate space and ROI

All ROIs are normalized rectangles `(x, y, w, h)` in `[0, 1]` of the rectified
page, with the origin at the top-left.

- **Synthetic samples** are pixel-aligned with the generator; no registration is
  needed.
- **Real photos / printed card** use the scanner's own rectified output as the
  registration target. The source photo is not warped a second time.
- Exclude a **2% border** from every real-photo ROI to avoid crop/resampling
  edges.
- If the rectified card is visibly misaligned by more than 2% of the page, the
  sample is marked invalid and retaken. The ROI is not silently moved to make a
  result pass.

### 2.1 Synthetic ROI table

| Sample | ROI | Use |
|---|---|---|
| `sparse_005.png` | whole page | input/output ink fraction |
| `sparse_010.png` | whole page | input/output ink fraction |
| `sparse_020.png` | whole page | input/output ink fraction |
| `sparse_030.png` | whole page | input/output ink fraction |
| `pure_black.png` | whole page | no forged white |
| `pure_white.png` | whole page | no forged black |
| `pure_gray.png` | whole page | fallback / no forged binary |
| `noise.png` | whole page | fallback / no salt-and-pepper |
| `shadow_text.png` | whole page; paper check on `x 0.05–0.25, y 0.05–0.95` | no black shadow, text continuity |
| `low_contrast_text.png` | whole page | expected fallback, content retained |
| `color_document.png` | 8 patch ROIs, 10 px inset (see 2.2) | hue/chroma/RGB |
| `pencil_strokes.png` | whole page | light strokes retained |
| `table_borders.png` | whole page; line continuity visual | thin lines not erased |
| `exif_rotated.jpg` | top-left marker region | orientation only |
| `transparent.png` | whole page | alpha composited on white |

### 2.2 Colour patch ROIs (`color_document.png`, 1600×2200)

The generator draws eight 260×160 patches at `x = 120 + 330·(i mod 4)`,
`y = 520 + 220·(i div 4)`. Use a 10 px inset, then normalize:

| # | Colour | Normalized ROI `(x, y, w, h)` |
|---|---|---|
| 1 | red | `(0.08125, 0.24091, 0.15000, 0.06364)` |
| 2 | green | `(0.28750, 0.24091, 0.15000, 0.06364)` |
| 3 | blue | `(0.49375, 0.24091, 0.15000, 0.06364)` |
| 4 | cyan | `(0.70000, 0.24091, 0.15000, 0.06364)` |
| 5 | magenta | `(0.08125, 0.34091, 0.15000, 0.06364)` |
| 6 | yellow | `(0.28750, 0.34091, 0.15000, 0.06364)` |
| 7 | orange | `(0.49375, 0.34091, 0.15000, 0.06364)` |
| 8 | skin | `(0.70000, 0.34091, 0.15000, 0.06364)` |

For a printed-card photo, use the same relative positions within the rectified
card content area; verify each patch centre at 2× zoom before measuring.

## 3. Metrics and error calculation

### 3.1 B&W

- `paper_white_fraction = count(pixel == 255) / count(ROI)`.
- `ink_fraction = count(Y < 128) / count(ROI)`, with
  `Y = (77·R + 150·G + 29·B + 128) >> 8` (the same Rec.601 convention used by
  the scanner).
- `sparse_error_pp = |output_ink_fraction − input_ink_fraction| × 100`.
  The input fraction is the `measured_ink_fraction` in `manifest.json`.
- A fallback is `appliedMode != BLACK_AND_WHITE`. It must be accompanied by a
  visible warning; the page must remain grayscale, not inverted and not blank.

### 3.2 Colour

For each patch ROI, compute mean sRGB, then HSV:

- `hue_error_deg = min(|h1 − h2|, 360 − |h1 − h2|)`;
- `chroma = max(R,G,B) − min(R,G,B)`;
- `rgb_mae = mean(|R1−R2| + |G1−G2| + |B1−B2|) / 3`.

Report mean, p50, p95, min and max over the eight patches. Do not claim that HSV
hue is invariant: v3.2 explicitly allows a small hue change when luminance
changes.

### 3.3 Preview vs export

- Render the same `ScanPageSpec` at 1024 and 2560 px.
- Downscale the 2560 image to the preview size with bilinear resampling.
- Exclude the outer 5% border (resampling/crop edge).
- Compute per-channel `MAE` and a histogram comparison; record the values.
- Require no visible tone, colour, crop or rotation drift. Pixel equality is
  **not** required because local window radii scale with resolution (v3.2).

### 3.4 Page and geometry checks

- Orientation: the top-left marker of `exif_rotated.jpg` appears top-right after
  EXIF correction.
- Transparent PNG: all output pixels are opaque; transparent background becomes
  white (255,255,255), not black.
- Crop boundary: the exported page contains no visible wedge or missing edge;
  the four corners of the page are inside the image.
- MEDIUM gate: an unconfirmed MEDIUM page cannot be exported.

## 4. Thresholds

### 4.1 Hard gates (v3.2 + S7 real-photo proposal)

| Check | Hard gate |
|---|---|
| Synthetic B&W paper block | 100% of paper ROI is exactly 255 |
| Sparse text 0.5/1/2/3% | `sparse_error_pp ≤ 0.5` |
| Pure black / white / gray / noise | no forged all-white or all-black output |
| Low contrast / pencil / shadow | binarize correctly or fall back to grayscale with warning |
| Real-photo B&W paper ROI (when B&W is applied) | ≥ 99.5% exactly 255 (2% border excluded) [^real-paper] |
| Real-photo B&W | no polarity inversion; text remains continuous |
| B&W fallback | warning visible; threshold control disabled |
| Preview vs export | no visible tone/colour/crop/rotation drift |
| MEDIUM | unconfirmed page blocks export |

[^real-paper]: v3.2 specifies 100% only for synthetic paper blocks. The 99.5%
real-photo value is an S7.0 proposal that allows for lens/print noise and ROI
selection; it is not a relaxation of the synthetic gate. The developer confirms
it before S7.3 enforcement.

### 4.2 Recorded-before-budget

v3.2 does not define numeric colour thresholds. For AUTO_COLOR the following are
**recorded metrics**, not pass/fail gates until the S7 baseline is reviewed:

- hue error p95 per patch;
- chroma retention vs the source patch;
- RGB MAE;
- subjective readability 1–5 on phone and tablet.

The developer confirms the colour budget after seeing the first baseline. A
budget is never made looser than the recorded baseline without a written reason
in the final report.

## 5. Reporting

Every measurement row records:

`sample | mode | device | resolution | ROI | metric | value | unit | pass/record | note`

Percentages are reported in **percentage points (pp)**, not relative percent.
Counts use integer pixels. A failed or invalid sample is reported as such; it is
not silently dropped.
