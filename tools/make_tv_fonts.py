#!/usr/bin/env python3
"""Builds the TV screen's fonts from the ones the panel ships.

Android needs TTF files in res/font, and API 24 has no variable fonts, so each weight is
cut from the variable WOFF2 files and the two character sets are merged. Plus Jakarta Sans
is under the SIL Open Font License; assets/panel/OFL.txt covers these copies too.

Run from the repository root:

    uv run --with 'fonttools[woff]' tools/make_tv_fonts.py
"""
import tempfile
from pathlib import Path

from fontTools.merge import Merger
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont

MAIN = Path(__file__).resolve().parent.parent / "android/app/src/main"
SOURCES = ("jakarta-latin.woff2", "jakarta-latin-ext.woff2")

for name, weight in (("jakarta_regular", 500), ("jakarta_bold", 700)):
    with tempfile.TemporaryDirectory() as temp:
        parts = []
        for source in SOURCES:
            font = TTFont(MAIN / "assets/panel" / source, recalcTimestamp=False)
            static = instantiateVariableFont(font, {"wght": weight})
            static.flavor = None
            # The merger cannot combine these, and a static font does not need them.
            for table in ("STAT", "MVAR", "HVAR"):
                if table in static:
                    del static[table]
            parts.append(str(Path(temp) / (source + ".ttf")))
            static.save(parts[-1])
        merged = Merger().merge(parts)
        merged.recalcTimestamp = False
        merged["head"].created = merged["head"].modified = 0
        merged.save(MAIN / "res/font" / (name + ".ttf"))
