"""Makes the printable Memap AR markers.

Writes:
  markers/Memap-markers.pdf                      one marker per US Letter page, print at 100%
  app/src/main/assets/markers/marker_NN.png      the same patterns, for the app's marker tracking

The patterns are seeded, so running this again gives identical markers. Printed markers and
the app's copies must match, so don't change a pattern once it has been printed and used.

Run from the repository root:  python3 tools/make_markers.py
"""
import math
import os
import random

from PIL import Image, ImageDraw, ImageFont

COUNT = 8
DPI = 300
PAGE = (int(8.5 * DPI), int(11 * DPI))   # US Letter
PATTERN_IN = 7.5                          # printed pattern width, inches (190.5 mm)
SIZE = int(PATTERN_IN * DPI)
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
FONT_REG = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"


def pattern(n: int) -> Image.Image:
    """A unique, high-contrast, non-repeating pattern: AR image tracking needs lots of
    distinct corners and edges, and no symmetry or repeated tiles."""
    rng = random.Random(7919 * n)
    im = Image.new("L", (SIZE, SIZE), 255)
    d = ImageDraw.Draw(im)
    lo, hi = 0, SIZE
    for i in range(110):
        scale = 1.0 if i < 40 else (0.55 if i < 80 else 0.3)
        r = rng.uniform(70, 380) * scale
        cx = rng.uniform(lo, hi)
        cy = rng.uniform(lo, hi)
        fill = 0 if rng.random() < 0.6 else 255
        kind = rng.random()
        if kind < 0.25:
            d.ellipse([cx - r, cy - r * rng.uniform(0.5, 1), cx + r, cy + r * rng.uniform(0.5, 1)], fill=fill)
        else:
            sides = 3 if kind < 0.55 else (4 if kind < 0.8 else rng.randint(5, 7))
            a0 = rng.uniform(0, math.tau)
            pts = []
            for k in range(sides):
                a = a0 + k * math.tau / sides + rng.uniform(-0.35, 0.35)
                rr = r * rng.uniform(0.55, 1.0)
                pts.append((cx + rr * math.cos(a), cy + rr * math.sin(a)))
            d.polygon(pts, fill=fill)
    # Thick frame, then the marker number in a corner chosen per marker (breaks any symmetry).
    border = 60
    d.rectangle([0, 0, SIZE - 1, SIZE - 1], outline=0, width=border)
    font = ImageFont.truetype(FONT, 300)
    label = str(n)
    box = 470
    corner = rng.randrange(4)
    x = border + 40 if corner in (0, 3) else SIZE - border - 40 - box
    y = border + 40 if corner in (0, 1) else SIZE - border - 40 - box
    d.rectangle([x, y, x + box, y + box], fill=255, outline=0, width=24)
    tw, th = d.textbbox((0, 0), label, font=font)[2:]
    d.text((x + (box - tw) / 2, y + (box - th) / 2 - 30), label, font=font, fill=0)
    return im


def page(n: int, pat: Image.Image) -> Image.Image:
    im = Image.new("L", PAGE, 255)
    d = ImageDraw.Draw(im)
    left = (PAGE[0] - SIZE) // 2
    top = int(0.85 * DPI)
    d.text((left, int(0.45 * DPI)), f"Memap marker {n}", font=ImageFont.truetype(FONT, 70), fill=0)
    im.paste(pat, (left, top))
    small = ImageFont.truetype(FONT_REG, 40)
    lines = [
        "Print at 100% (\"Actual size\"), not \"Fit to page\". The pattern must measure 7.5 in (190.5 mm) wide.",
        "Tape it flat (any height or angle) where both neighbouring scans can see it, e.g. on a wall seen from the doorway.",
        f"No measuring needed. Use each number once per site and don't move it until all scans are done.",
    ]
    y = top + SIZE + int(0.2 * DPI)
    for line in lines:
        d.text((left, y), line, font=small, fill=0)
        y += 60
    return im


def main():
    os.makedirs("markers", exist_ok=True)
    os.makedirs("app/src/main/assets/markers", exist_ok=True)
    pages = []
    for n in range(1, COUNT + 1):
        pat = pattern(n)
        pat.resize((1024, 1024), Image.LANCZOS).save(f"app/src/main/assets/markers/marker_{n:02d}.png", optimize=True)
        pages.append(page(n, pat).convert("RGB"))
    pages[0].save("markers/Memap-markers.pdf", save_all=True, append_images=pages[1:], resolution=DPI)
    print(f"wrote {COUNT} markers")


if __name__ == "__main__":
    main()
