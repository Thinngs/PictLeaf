#!/usr/bin/env python3
"""Generate the public S7.0 calibration corpus for PictLeaf.

The generated files contain only synthetic content. Real photographs and
device data must never be written into this directory.

Usage (from the repository root):
    python validation/s7/tools/generate_fixtures.py --large

Outputs:
    validation/s7/calibration_card_A4.pdf   printable, A4, 300 dpi, 2 pages
    validation/s7/generated/*.png|jpg       synthetic pixel-quality samples
    validation/s7/manifest.json             sample metadata and checksums

Requires Pillow and NumPy (see requirements.txt).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import random
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

S7_DIR = Path(__file__).resolve().parents[1]
DEFAULT_OUT = S7_DIR / "generated"
DEFAULT_CARD = S7_DIR / "calibration_card_A4.pdf"
DEFAULT_MANIFEST = S7_DIR / "manifest.json"

A4_300_DPI = (2480, 3508)
PAGE_BG = 255


# ---------------------------------------------------------------------------
# Fonts
# ---------------------------------------------------------------------------

def load_font(size: int, bold: bool = False) -> ImageFont.FreeTypeFont:
    """Load a font that is available on Windows, macOS or Linux."""
    candidates = []
    if bold:
        candidates += [
            r"C:\Windows\Fonts\msyhbd.ttc",
            r"C:\Windows\Fonts\arialbd.ttf",
            "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
        ]
    candidates += [
        r"C:\Windows\Fonts\msyh.ttc",
        r"C:\Windows\Fonts\arial.ttf",
        "/System/Library/Fonts/Supplemental/Arial.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
    ]
    for path in candidates:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, size)
            except OSError:
                continue
    return ImageFont.load_default(size=size)


def mono_font(size: int) -> ImageFont.FreeTypeFont:
    for path in [
        r"C:\Windows\Fonts\consola.ttf",
        "/System/Library/Fonts/Supplemental/Courier New.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
    ]:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, size)
            except OSError:
                continue
    return load_font(size)


# ---------------------------------------------------------------------------
# Small drawing helpers
# ---------------------------------------------------------------------------

def text_size(draw: ImageDraw.ImageDraw, text: str, font) -> tuple[int, int]:
    box = draw.textbbox((0, 0), text, font=font)
    return box[2] - box[0], box[3] - box[1]


def draw_centered(draw, box, text, font, fill=0, anchor="mm"):
    draw.text(((box[0] + box[2]) / 2, (box[1] + box[3]) / 2), text,
              font=font, fill=fill, anchor=anchor)


def draw_paragraph(draw, xy, text, font, fill=0, max_width=2000, line_gap=1.25):
    """Draw left-aligned wrapped text and return the y after the last line."""
    x, y = xy
    line_height = int(font.size * line_gap)
    words = text.split()
    line = ""
    for word in words:
        candidate = word if not line else f"{line} {word}"
        if draw.textlength(candidate, font=font) <= max_width:
            line = candidate
        else:
            draw.text((x, y), line, font=font, fill=fill)
            y += line_height
            line = word
    if line:
        draw.text((x, y), line, font=font, fill=fill)
        y += line_height
    return y


def ink_fraction(image: Image.Image, threshold: int = 128) -> float:
    gray = np.asarray(image.convert("L"), dtype=np.uint8)
    return float((gray < threshold).mean())


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


# ---------------------------------------------------------------------------
# Printable calibration card
# ---------------------------------------------------------------------------

def build_calibration_card() -> tuple[Image.Image, Image.Image]:
    page = Image.new("RGB", A4_300_DPI, "white")
    draw = ImageDraw.Draw(page)
    width, height = page.size

    f_title = load_font(64, bold=True)
    f_h2 = load_font(40, bold=True)
    f_body = load_font(34)
    f_small = load_font(28)
    f_tiny = load_font(24)
    f_label = load_font(26)
    f_mono = mono_font(26)

    left = 140
    right = width - 140
    y = 120

    draw.text((left, y), "ImageToPDF — S7 Calibration Card", font=f_title, fill=0)
    y += 90
    draw.text(
        (left, y),
        "A4 · 300 dpi · print at 100% / actual size · do not scale to fit",
        font=f_body,
        fill=(40, 40, 40),
    )
    y += 60
    draw.text(
        (left, y),
        "Page 1: geometry, tone, colour, thin lines, sparse text",
        font=f_small,
        fill=(80, 80, 80),
    )
    y += 55
    draw.line([(left, y), (right, y)], fill=(180, 180, 180), width=3)
    y += 40

    # Dense text block ------------------------------------------------------
    draw.text((left, y), "1. Dense text (readability)", font=f_h2, fill=0)
    y += 55
    dense = (
        "The quick brown fox jumps over the lazy dog. 0123456789. "
        "Document scanning should preserve small text, punctuation and thin "
        "strokes. This paragraph is intentionally dense so that downscaling, "
        "tone mapping and binarization can be judged on a real layout. "
    ) * 4
    y = draw_paragraph(draw, (left, y), dense, f_body, 0, right - left, 1.25)
    y += 55

    # Sparse text blocks ----------------------------------------------------
    # The full-page generated/*.png files carry the exact 0.5/1/2/3% samples.
    # The printed blocks are visual references; their measured coverage is
    # printed below each block instead of pretending to hit a target exactly.
    draw.text((left, y), "2. Text density reference (printed)", font=f_h2, fill=0)
    y += 80
    block_w = (right - left - 3 * 30) // 4
    block_h = 430
    line_counts = [2, 4, 8, 12]
    sparse_labels = []
    for index, line_count in enumerate(line_counts):
        bx = left + index * (block_w + 30)
        by = y
        block = Image.new("L", (block_w, block_h), 255)
        bdraw = ImageDraw.Draw(block)
        rng = random.Random(1000 + index)
        lines = [
            "Pack my box with five dozen liquor jugs.",
            "Sphinx of black quartz, judge my vow.",
            "How vexingly quick daft zebras jump!",
            "The five boxing wizards jump quickly.",
            "Jived fox nymph grabs quick waltz.",
        ]
        for line_index in range(line_count):
            bdraw.text((10, 12 + line_index * 34), rng.choice(lines), font=f_tiny, fill=0)
        measured = ink_fraction(block)
        page.paste(block, (bx, by))
        draw.rectangle([bx, by, bx + block_w, by + block_h], outline=(170, 170, 170), width=2)
        draw.text((bx, by - 38), f"reference {index + 1}", font=f_label, fill=0)
        draw.text((bx, by + block_h + 6), f"ink {measured * 100:.2f}%",
                  font=f_label, fill=(60, 60, 60))
        sparse_labels.append((line_count, measured))
    y += block_h + 60

    # Grayscale ramp --------------------------------------------------------
    draw.text((left, y), "3. Grayscale ramp (21 steps, 0–255)", font=f_h2, fill=0)
    y += 55
    steps = 21
    patch_w = (right - left) // steps
    for i in range(steps):
        level = round(i * 255 / (steps - 1))
        px = left + i * patch_w
        draw.rectangle([px, y, px + patch_w - 2, y + 120],
                       fill=(level, level, level), outline=(120, 120, 120))
        draw.text((px + 4, y + 126), str(level), font=f_tiny, fill=0)
    y += 175

    # Colour patches --------------------------------------------------------
    draw.text((left, y), "4. Colour patches (sRGB)", font=f_h2, fill=0)
    y += 55
    colors = [
        ("R", (230, 30, 30)), ("G", (30, 170, 60)), ("B", (30, 60, 220)),
        ("C", (0, 180, 200)), ("M", (210, 40, 160)), ("Y", (245, 220, 30)),
        ("orange", (240, 130, 30)), ("skin", (235, 190, 160)),
        ("light", (235, 235, 235)), ("mid", (128, 128, 128)),
        ("dark", (45, 45, 45)), ("white", (255, 255, 255)),
    ]
    patch_w = (right - left) // 6
    for i, (name, rgb) in enumerate(colors):
        px = left + (i % 6) * patch_w
        py = y + (i // 6) * 170
        draw.rectangle([px, py, px + patch_w - 12, py + 130], fill=rgb, outline=(80, 80, 80))
        draw.text((px + 4, py + 136), name, font=f_tiny, fill=0)
    y += 2 * 170 + 20

    # Thin lines and table --------------------------------------------------
    draw.text((left, y), "5. Thin lines and table borders", font=f_h2, fill=0)
    y += 55
    for i, line_w in enumerate([1, 2, 3, 4, 6, 8]):
        ly = y + i * 34
        draw.line([(left, ly), (left + 900, ly)], fill=0, width=line_w)
        draw.text((left + 930, ly - 12), f"{line_w} px", font=f_label, fill=0)
    # table on the right
    tx0, ty0 = left + 1200, y
    tx1, ty1 = right, y + 210
    draw.rectangle([tx0, ty0, tx1, ty1], outline=0, width=3)
    for i in range(1, 5):
        xx = tx0 + (tx1 - tx0) * i // 5
        draw.line([(xx, ty0), (xx, ty1)], fill=0, width=3)
    for i in range(1, 4):
        yy = ty0 + (ty1 - ty0) * i // 4
        draw.line([(tx0, yy), (tx1, yy)], fill=0, width=3)
    draw.text((tx0 + 10, ty0 + 10), "Table 3 px", font=f_small, fill=0)
    y += 250

    # Shadow and low contrast ----------------------------------------------
    draw.text((left, y), "6. Shadow gradient and low-contrast text", font=f_h2, fill=0)
    y += 55
    sw, sh = 1000, 240
    gradient = np.tile(np.linspace(250, 115, sw, dtype=np.uint8), (sh, 1))
    shadow = Image.fromarray(gradient, "L").convert("RGB")
    sdraw = ImageDraw.Draw(shadow)
    sdraw.text((30, 40), "Shadowed text: 0123456789", font=f_body, fill=0)
    sdraw.text((30, 110), "Shadowed text: ABCDEFGHIJ", font=f_body, fill=0)
    page.paste(shadow, (left, y))

    low = Image.new("RGB", (1000, 160), (235, 235, 235))
    ldraw = ImageDraw.Draw(low)
    ldraw.text((30, 30), "Low contrast text (paper 235, ink 205)", font=f_body, fill=(205, 205, 205))
    ldraw.text((30, 90), "Low contrast text —0123456789", font=f_body, fill=(205, 205, 205))
    page.paste(low, (left, y + sh + 20))

    # Pure blocks -----------------------------------------------------------
    bw = 220
    bx = right - bw - 20
    draw.rectangle([bx, y, bx + bw, y + bw], fill=(0, 0, 0))
    draw.rectangle([bx - bw - 30, y, bx - 30, y + bw],
                   fill=(255, 255, 255), outline=(0, 0, 0), width=3)
    draw.text((bx, y + bw + 8), "black", font=f_label, fill=0)
    draw.text((bx - bw - 30, y + bw + 8), "white", font=f_label, fill=0)
    y += sh + 20 + 160 + 50

    draw.text(
        (left, y),
        "Synthetic full-page samples (generated/*.png) are used for pixel metrics; this card is for print/photo review.",
        font=f_small,
        fill=(80, 80, 80),
    )

    # Page 2: document simulation ------------------------------------------
    page2 = Image.new("RGB", A4_300_DPI, "white")
    d2 = ImageDraw.Draw(page2)
    y2 = 150
    d2.text((140, y2), "S7 Document Simulation — Page 2", font=f_title, fill=0)
    y2 += 90
    d2.text((140, y2), "Mixed content: headings, body text, table, colour annotations, highlight, stamp",
            font=f_small, fill=(60, 60, 60))
    y2 += 55
    d2.line([(140, y2), (width - 140, y2)], fill=(180, 180, 180), width=3)
    y2 += 45

    d2.text((140, y2), "1. Executive summary", font=f_h2, fill=0)
    y2 += 55
    summary = (
        "This page simulates a scanned report. The scanner must keep the page "
        "edges, correct perspective, preserve small print and avoid turning "
        "coloured annotations into black blobs. The text below is long enough "
        "to fill a realistic page. "
    ) * 3
    y2 = draw_paragraph(d2, (140, y2), summary, f_body, 0, width - 280, 1.3)
    y2 += 30

    d2.text((140, y2), "2. Table", font=f_h2, fill=0)
    y2 += 55
    rows, cols = 5, 4
    tw, th = width - 280, 380
    for r in range(rows + 1):
        yy = y2 + r * th // rows
        d2.line([(140, yy), (140 + tw, yy)], fill=0, width=3)
    for c in range(cols + 1):
        xx = 140 + c * tw // cols
        d2.line([(xx, y2), (xx, y2 + th)], fill=0, width=3)
    d2.text((160, y2 + 12), "Item", font=f_body, fill=0)
    d2.text((160 + tw // cols, y2 + 12), "Qty", font=f_body, fill=0)
    d2.text((160 + 2 * tw // cols, y2 + 12), "Price", font=f_body, fill=0)
    d2.text((160 + 3 * tw // cols, y2 + 12), "Note", font=f_body, fill=0)
    for r in range(1, rows):
        d2.text((160, y2 + r * th // rows + 10), f"Row {r}", font=f_small, fill=0)
        d2.text((160 + tw // cols, y2 + r * th // rows + 10), str(r * 3), font=f_small, fill=0)
        d2.text((160 + 2 * tw // cols, y2 + r * th // rows + 10), f"{(r * 12.5):.2f}", font=f_small, fill=0)
    y2 += th + 50

    d2.text((140, y2), "3. Colour annotations", font=f_h2, fill=0)
    y2 += 55
    d2.text((140, y2), "Red annotation: approve before Friday.", font=f_body, fill=(200, 20, 20))
    y2 += 55
    d2.text((140, y2), "Blue annotation: check the totals again.", font=f_body, fill=(20, 60, 200))
    y2 += 55
    highlight = "Yellow highlight: this sentence must remain readable."
    hb = d2.textbbox((140, y2), highlight, font=f_body)
    d2.rectangle([hb[0] - 4, hb[1] - 6, hb[2] + 4, hb[3] + 8], fill=(250, 235, 60))
    d2.text((140, y2), highlight, font=f_body, fill=0)
    y2 += 70
    d2.text((140, y2), "Small print: 6 pt equivalent 0123456789 —ABCDEFGHIJKLMNOPQRSTUVWXYZ",
            font=f_small, fill=0)
    y2 += 55

    # stamp
    sx, sy, sr = width - 420, height - 520, 150
    d2.ellipse([sx - sr, sy - sr, sx + sr, sy + sr], outline=(200, 30, 30), width=8)
    d2.text((sx, sy - 20), "APPROVED", font=f_h2, fill=(200, 30, 30), anchor="mm")
    d2.text((sx, sy + 40), "S7 SAMPLE", font=f_small, fill=(200, 30, 30), anchor="mm")

    d2.text((140, height - 180), "Synthetic sample —no personal data.", font=f_small, fill=(100, 100, 100))

    return page, page2


# ---------------------------------------------------------------------------
# Synthetic pixel-quality samples
# ---------------------------------------------------------------------------

def make_sparse_text(target: float, seed: int) -> tuple[Image.Image, float]:
    image = Image.new("RGB", (1600, 2200), "white")
    draw = ImageDraw.Draw(image)
    font = load_font(30)
    rng = random.Random(seed)
    lines = [
        "The quick brown fox jumps over the lazy dog.",
        "Pack my box with five dozen liquor jugs.",
        "Sphinx of black quartz, judge my vow.",
        "How vexingly quick daft zebras jump!",
        "The five boxing wizards jump quickly.",
        "Jived fox nymph grabs quick waltz.",
    ]
    y = 120
    while y < 2050:
        draw.text((120, y), rng.choice(lines), font=font, fill=0)
        y += 52
        if ink_fraction(image) >= target:
            break
    return image, ink_fraction(image)


def make_shadow_text() -> Image.Image:
    width, height = 1600, 2200
    x = np.linspace(252, 110, width, dtype=np.uint8)
    gradient = np.tile(x, (height, 1))
    image = Image.fromarray(gradient, "L").convert("RGB")
    draw = ImageDraw.Draw(image)
    font = load_font(38)
    for i in range(18):
        draw.text((120, 180 + i * 105), "Shadowed document text 0123456789", font=font, fill=0)
    return image


def make_low_contrast_text() -> Image.Image:
    image = Image.new("RGB", (1600, 2200), (235, 235, 235))
    draw = ImageDraw.Draw(image)
    font = load_font(36)
    for i in range(24):
        draw.text((120, 160 + i * 80), "Low contrast text 0123456789", font=font, fill=(205, 205, 205))
    return image


def make_color_document() -> Image.Image:
    image = Image.new("RGB", (1600, 2200), "white")
    draw = ImageDraw.Draw(image)
    f_title = load_font(72, bold=True)
    f_body = load_font(38)
    draw.text((120, 120), "Colour Document Sample", font=f_title, fill=0)
    draw.text((120, 260), "Red annotation: approve.", font=f_body, fill=(200, 25, 25))
    draw.text((120, 330), "Blue annotation: verify.", font=f_body, fill=(25, 60, 200))
    hb = draw.textbbox((120, 400), "Yellow highlight: keep this readable.", font=f_body)
    draw.rectangle([hb[0] - 5, hb[1] - 6, hb[2] + 5, hb[3] + 8], fill=(250, 235, 60))
    draw.text((120, 400), "Yellow highlight: keep this readable.", font=f_body, fill=0)
    patches = [
        (230, 30, 30), (30, 170, 60), (30, 60, 220), (0, 180, 200),
        (210, 40, 160), (245, 220, 30), (240, 130, 30), (235, 190, 160),
    ]
    for i, rgb in enumerate(patches):
        px = 120 + (i % 4) * 330
        py = 520 + (i // 4) * 220
        draw.rectangle([px, py, px + 260, py + 160], fill=rgb, outline=0, width=3)
    draw.text((120, 1000), "Colour text follows the patches.", font=f_body, fill=(120, 60, 20))
    return image


def make_pencil_strokes() -> Image.Image:
    image = Image.new("RGB", (1600, 2200), (240, 240, 240))
    draw = ImageDraw.Draw(image)
    font = load_font(34)
    rng = random.Random(7)
    for i in range(22):
        y = 160 + i * 85 + rng.randint(-10, 10)
        draw.text((140, y), "Pencil-like light strokes 0123456789", font=font, fill=(210, 210, 210))
        draw.line([(140, y + 48), (1450, y + 48)], fill=(205, 205, 205), width=3)
    return image


def make_table_borders() -> Image.Image:
    image = Image.new("RGB", (1600, 2200), "white")
    draw = ImageDraw.Draw(image)
    font = load_font(30)
    x0, y0, x1, y1 = 120, 160, 1480, 1800
    rows, cols = 8, 5
    for r in range(rows + 1):
        yy = y0 + (y1 - y0) * r // rows
        draw.line([(x0, yy), (x1, yy)], fill=0, width=5)
    for c in range(cols + 1):
        xx = x0 + (x1 - x0) * c // cols
        draw.line([(xx, y0), (xx, y1)], fill=0, width=5)
    for r in range(rows):
        for c in range(cols):
            if (r + c) % 3 == 0:
                draw.rectangle([
                    x0 + (x1 - x0) * c // cols + 8,
                    y0 + (y1 - y0) * r // rows + 8,
                    x0 + (x1 - x0) * (c + 1) // cols - 8,
                    y0 + (y1 - y0) * (r + 1) // rows - 8,
                ], fill=(235, 235, 235))
            draw.text((x0 + (x1 - x0) * c // cols + 12,
                       y0 + (y1 - y0) * r // rows + 12),
                      f"{r},{c}", font=font, fill=0)
    return image


def make_noise() -> Image.Image:
    rng = np.random.default_rng(20261120)
    data = rng.integers(0, 256, size=(1200, 1600, 3), dtype=np.uint8)
    return Image.fromarray(data, "RGB")


def make_exif_rotated(path: Path) -> None:
    image = Image.new("RGB", (1600, 1200), "white")
    draw = ImageDraw.Draw(image)
    draw.rectangle([100, 100, 430, 430], fill=(220, 30, 30))
    draw.text((120, 460), "TOP-LEFT", font=load_font(60, bold=True), fill=0)
    draw.text((120, 560), "EXIF orientation 6 sample", font=load_font(40), fill=0)
    exif = Image.Exif()
    exif[0x0112] = 6
    image.save(path, format="JPEG", quality=95, exif=exif)


def make_transparent(path: Path) -> None:
    image = Image.new("RGBA", (1000, 800), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rectangle([200, 180, 800, 620], fill=(30, 90, 220, 255))
    draw.text((260, 300), "TRANSPARENT PNG", font=load_font(54, bold=True), fill=(255, 255, 255, 255))
    image.save(path, format="PNG")


def make_large(path: Path) -> None:
    width, height = 8000, 6000
    x = np.linspace(30, 240, width, dtype=np.uint8)
    gradient = np.tile(x, (height, 1))
    rgb = np.stack([gradient, gradient, gradient], axis=2)
    image = Image.fromarray(rgb, "RGB")
    draw = ImageDraw.Draw(image)
    draw.text((300, 300), "50MP SYNTHETIC SAMPLE", font=load_font(180, bold=True), fill=0)
    draw.text((300, 520), "For decode / memory testing only", font=load_font(90), fill=0)
    image.save(path, format="JPEG", quality=90)


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--card", type=Path, default=DEFAULT_CARD)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--large", action="store_true", help="also generate the 50MP sample")
    args = parser.parse_args()

    args.out.mkdir(parents=True, exist_ok=True)
    args.card.parent.mkdir(parents=True, exist_ok=True)

    records = []

    # Calibration card ------------------------------------------------------
    page1, page2 = build_calibration_card()
    page1.save(args.card, "PDF", resolution=300.0, save_all=True, append_images=[page2])
    records.append({
        "path": str(args.card.relative_to(S7_DIR)).replace("\\", "/"),
        "kind": "printable_calibration_card",
        "pages": 2,
        "dpi": 300,
        "sha256": sha256_file(args.card),
        "notes": "Synthetic card; print at 100% / actual size.",
    })

    # Sparse full-page samples ---------------------------------------------
    for target, name in [(0.005, "sparse_005"), (0.01, "sparse_010"),
                         (0.02, "sparse_020"), (0.03, "sparse_030")]:
        image, measured = make_sparse_text(target, seed=int(target * 10000))
        path = args.out / f"{name}.png"
        image.save(path)
        records.append({
            "path": str(path.relative_to(S7_DIR)).replace("\\", "/"),
            "kind": "sparse_text",
            "target_ink_fraction": target,
            "measured_ink_fraction": round(measured, 6),
            "width": image.width,
            "height": image.height,
            "sha256": sha256_file(path),
        })

    # Pure tone / noise -----------------------------------------------------
    for name, value in [("pure_black", 0), ("pure_white", 255), ("pure_gray", 128)]:
        image = Image.new("RGB", (1200, 1600), (value, value, value))
        path = args.out / f"{name}.png"
        image.save(path)
        records.append({
            "path": str(path.relative_to(S7_DIR)).replace("\\", "/"),
            "kind": name,
            "width": image.width,
            "height": image.height,
            "sha256": sha256_file(path),
        })

    noise = make_noise()
    path = args.out / "noise.png"
    noise.save(path)
    records.append({
        "path": str(path.relative_to(S7_DIR)).replace("\\", "/"),
        "kind": "noise",
        "width": noise.width,
        "height": noise.height,
        "sha256": sha256_file(path),
    })

    # Structured scenes -----------------------------------------------------
    scenes = [
        ("shadow_text", make_shadow_text()),
        ("low_contrast_text", make_low_contrast_text()),
        ("color_document", make_color_document()),
        ("pencil_strokes", make_pencil_strokes()),
        ("table_borders", make_table_borders()),
    ]
    for name, image in scenes:
        path = args.out / f"{name}.png"
        image.save(path)
        records.append({
            "path": str(path.relative_to(S7_DIR)).replace("\\", "/"),
            "kind": name,
            "width": image.width,
            "height": image.height,
            "sha256": sha256_file(path),
        })

    # EXIF and alpha --------------------------------------------------------
    exif_path = args.out / "exif_rotated.jpg"
    make_exif_rotated(exif_path)
    records.append({
        "path": str(exif_path.relative_to(S7_DIR)).replace("\\", "/"),
        "kind": "exif_rotated",
        "width": 1600,
        "height": 1200,
        "exif_orientation": 6,
        "expected_display_rotation_deg": 90,
        "sha256": sha256_file(exif_path),
    })

    transparent_path = args.out / "transparent.png"
    make_transparent(transparent_path)
    records.append({
        "path": str(transparent_path.relative_to(S7_DIR)).replace("\\", "/"),
        "kind": "transparent_png",
        "width": 1000,
        "height": 800,
        "expected": "transparent pixels composited on white",
        "sha256": sha256_file(transparent_path),
    })

    # Optional large sample -------------------------------------------------
    if args.large:
        large_path = args.out / "large_50mp.jpg"
        make_large(large_path)
        records.append({
            "path": str(large_path.relative_to(S7_DIR)).replace("\\", "/"),
            "kind": "large_50mp",
            "width": 8000,
            "height": 6000,
            "notes": "Synthetic; do not commit. Use for decode / memory tests.",
            "sha256": sha256_file(large_path),
        })

    manifest = {
        "version": 1,
        "stage": "S7.0",
        "generator": "validation/s7/tools/generate_fixtures.py",
        "notes": [
            "All files are synthetic and contain no personal data.",
            "generated/ is gitignored; regenerate with the command in README.md.",
            "The calibration card is intended for print/photo review.",
        ],
        "files": records,
    }
    args.manifest.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n",
                             encoding="utf-8")

    print(f"card     : {args.card}")
    print(f"output   : {args.out}")
    print(f"manifest : {args.manifest}")
    print(f"files    : {len(records)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
