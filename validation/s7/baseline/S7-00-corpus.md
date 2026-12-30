# S7-00 corpus record

Status: **generated in S7.0**; device import and photo capture are pending.

## 1. Committed artifacts

| Path | Purpose |
|---|---|
| `tools/generate_fixtures.py` | Deterministic generator (Pillow + NumPy) |
| `tools/requirements.txt` | Generator dependencies |
| `calibration_card_A4.pdf` | Printable A4 card, 300 dpi, 2 pages |
| `manifest.json` | Sample dimensions, measured ink fractions and SHA-256 |
| `quality-methods.md` | ROI, registration, metrics and thresholds |

`generated/` is gitignored. Regenerate with:

```powershell
python validation/s7/tools/generate_fixtures.py --large
```

## 2. Synthetic samples

| Sample | Size | Expected use |
|---|---|---|
| `sparse_005.png` | 1600×2200 | 0.5% ink; B&W paper white, ink ratio error ≤ 0.5 pp |
| `sparse_010.png` | 1600×2200 | 1.0% ink |
| `sparse_020.png` | 1600×2200 | 2.0% ink |
| `sparse_030.png` | 1600×2200 | 3.0% ink |
| `pure_black.png` | 1200×1600 | must not become all white |
| `pure_white.png` | 1200×1600 | must not become all black |
| `pure_gray.png` | 1200×1600 | fallback or safe grayscale, never forged binary |
| `noise.png` | 1600×1200 | fallback, no salt-and-pepper output |
| `shadow_text.png` | 1600×2200 | shadow must not turn black; text continuous |
| `low_contrast_text.png` | 1600×2200 | fallback with warning; content retained |
| `color_document.png` | 1600×2200 | red/blue annotations, yellow highlight, 8 colour patches |
| `pencil_strokes.png` | 1600×2200 | light strokes retained, no all-white |
| `table_borders.png` | 1600×2200 | thin borders not erased |
| `exif_rotated.jpg` | 1600×1200 | EXIF orientation 6; marker appears top-right after correction |
| `transparent.png` | 1000×800 | transparent background composited on white, opaque output |
| `large_50mp.jpg` | 8000×6000 | decode/memory only; never committed |

The measured input ink fraction for each sparse sample is in `manifest.json`.
The scanner's luminance convention (`Y = (77R + 150G + 29B + 128) >> 8`) is used
for the output count, so input and output use the same definition.

## 3. Printable card

- Print `calibration_card_A4.pdf` at **100% / actual size** on A4; do not use
  “fit to page”.
- Photograph it in these conditions:
  1. flat, even light;
  2. slightly tilted;
  3. uneven light;
  4. shadow from one side;
  5. coloured paper or coloured annotations (page 2);
  6. low light.
- Keep the photos local. They are not committed and must not contain personal
  information.
- The card's printed density blocks are visual references; use
  `generated/sparse_*.png` for the numeric sparse-text gate.

## 4. Device import (pending)

Once the phone/tablet is connected, copy the synthetic samples to a local
gallery folder (for example `Pictures/PictLeaf-S7`) and select them through
the app's photo picker. Record the folder name in the device baseline record,
not the device serial.

## 5. Privacy

- No real photographs, account names, serial numbers or IP addresses in this
  directory.
- No screenshots containing personal content.
- Raw ADB logs stay in `baseline/raw/` (gitignored).
