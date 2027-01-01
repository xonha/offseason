#!/usr/bin/env python3
"""Regenerates android/app/src/main/assets/season-clip.mp4.

Run from the repository root:
    uv run --with pillow --with imageio-ffmpeg --with matplotlib tools/make_season_clip.py
"""
import subprocess
import tempfile
from pathlib import Path

import imageio_ffmpeg
import matplotlib
from PIL import Image, ImageDraw, ImageFont

ASSETS = Path(__file__).resolve().parent.parent / "android/app/src/main/assets"
SETTINGS = "in Settings (/settings)"


def lines(title, body, footer):
    return [(title, 60, "#8ab4f8"), (body, 38, "#e8eaed"), (footer, 32, "#9aa0a6")]


CLIPS = {
    "season-clip.mp4": lines(
        "Season download started",
        "You can go back: episodes keep downloading to the drive",
        f"Follow progress on your phone {SETTINGS}",
    ),
    "follow-clip.mp4": lines(
        "Following this series",
        "New episodes will download to the drive as they come out",
        f"See what you follow on your phone {SETTINGS}",
    ),
    "unfollow-clip.mp4": lines(
        "Stopped following this series",
        "Episodes already on the drive are kept",
        f"See what you follow on your phone {SETTINGS}",
    ),
}
SECONDS = 600
# DejaVu (free licence) ships with matplotlib.
FONT = Path(matplotlib.get_data_path()) / "fonts/ttf/DejaVuSans.ttf"

for name, text_lines in CLIPS.items():
    out = ASSETS / name
    card = Image.new("RGB", (1280, 720), "#0f1115")
    draw = ImageDraw.Draw(card)
    for (text, size, color), y in zip(text_lines, (270, 380, 460)):
        draw.text((640, y), text, font=ImageFont.truetype(FONT, size), fill=color, anchor="mm")

    with tempfile.TemporaryDirectory() as tmp:
        png = Path(tmp) / "card.png"
        card.save(png)
        subprocess.run(
            [
                imageio_ffmpeg.get_ffmpeg_exe(), "-y", "-loglevel", "error",
                "-loop", "1", "-framerate", "1", "-i", str(png),
                "-f", "lavfi", "-i", "anullsrc=r=22050:cl=mono",
                "-t", str(SECONDS),
                "-c:v", "libx264", "-profile:v", "baseline", "-level", "3.1", "-pix_fmt", "yuv420p",
                "-tune", "stillimage", "-preset", "veryslow", "-crf", "30", "-g", "60",
                "-c:a", "aac", "-b:a", "8k",
                "-movflags", "+faststart", "-map_metadata", "-1",
                str(out),
            ],
            check=True,
        )
    print(out, out.stat().st_size, "bytes")
