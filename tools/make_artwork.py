#!/usr/bin/env python3
"""Regenerates the provisional launcher icon, in-app logo and TV banner.

Run from the repository root:
    uv run --with pillow --with matplotlib tools/make_artwork.py
"""
from pathlib import Path

import matplotlib
from PIL import Image, ImageDraw, ImageFont

RES = Path(__file__).resolve().parent.parent / "android/app/src/main/res"
TOP, BOTTOM, ACCENT = (0x0C, 0x0B, 0x11), (0x1A, 0x17, 0x3E), (0x7B, 0x5B, 0xF5)
# DejaVu (free licence) ships with matplotlib.
FONT = Path(matplotlib.get_data_path()) / "fonts/ttf/DejaVuSans-Bold.ttf"
SCALE = 4  # drawn larger and scaled down for smooth edges


def background(width, height):
    ramp = Image.linear_gradient("L").resize((width, height))
    return Image.composite(
        Image.new("RGB", (width, height), BOTTOM), Image.new("RGB", (width, height), TOP), ramp
    )


def mark(draw, cx, cy, radius):
    """An open ring, the season coming round, with a play triangle inside."""
    box = (cx - radius, cy - radius, cx + radius, cy + radius)
    draw.arc(box, start=-50, end=250, fill=ACCENT, width=round(radius * 0.22))
    side = radius * 0.46
    draw.polygon(
        [(cx - side * 0.6, cy - side), (cx - side * 0.6, cy + side), (cx + side, cy)], fill=ACCENT
    )


def icon(size):
    big = size * SCALE
    image = background(big, big)
    mark(ImageDraw.Draw(image), big / 2, big / 2, big * 0.34)
    return image.resize((size, size), Image.LANCZOS)


def banner(width, height):
    image = background(width * SCALE, height * SCALE)
    draw = ImageDraw.Draw(image)
    mark(draw, width * SCALE / 2, height * SCALE * 0.38, height * SCALE * 0.23)
    draw.text(
        (width * SCALE / 2, height * SCALE * 0.78),
        "Offseason",
        font=ImageFont.truetype(str(FONT), 34 * SCALE),
        fill="#ffffff",
        anchor="mm",
    )
    return image.resize((width, height), Image.LANCZOS)


icon(192).save(RES / "mipmap-xhdpi/ic_launcher.png", optimize=True)
icon(96).save(RES / "drawable-nodpi/ic_logo.png", optimize=True)
icon(96).save(RES.parent / "assets/panel/logo.png", optimize=True)
banner(320, 180).save(RES / "drawable-nodpi/tv_banner.png", optimize=True)
