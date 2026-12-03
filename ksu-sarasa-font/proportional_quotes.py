"""Gives Sarasa Gothic proportional curly quotes and middle dot, taken from Sarasa UI.

python3 proportional_quotes.py ui_dir SarasaGothicSC-*.ttf

Sarasa Gothic sets ‘ ’ “ ” and · • ‧ (East Asian ambiguous width) full-width, as CJK text sets them;
as the default font that left a CJK-wide gap after every apostrophe in English (I’ ve). Stock
Android draws them from Roboto, proportional. Sarasa UI has proportional ones but also tabular
digits and other spacing, so only these glyphs are copied into Gothic, in place (same glyph names in
both; vertical text maps them to separate glyphs through `vert`, which stay full-width). Dashes and
the ellipsis stay full-width: Chinese uses them in pairs (——, ……).

Each glyph comes from the UI file of the same style. Its hinting is dropped: its instructions refer
to the UI font's cvt / fpgm.
"""
import os
import sys

from fontTools.ttLib import TTFont
from fontTools.ttLib.tables import ttProgram

GLYPHS = ["quoteleft", "quoteright", "quotedblleft", "quotedblright", "periodcentered"]

ui_dir = sys.argv[1]
for path in sys.argv[2:]:
    ui_path = os.path.join(ui_dir, os.path.basename(path).replace("SarasaGothicSC-", "SarasaUiSC-"))
    font = TTFont(path, recalcBBoxes=False, recalcTimestamp=False)
    ui = TTFont(ui_path, lazy=True)
    glyf, hmtx, ui_glyf, ui_hmtx = font["glyf"], font["hmtx"], ui["glyf"], ui["hmtx"]
    widths = []
    for name in GLYPHS:
        glyph = ui_glyf[name]
        assert not glyph.isComposite(), f"{ui_path}: {name} is composite"
        glyph.expand(ui_glyf)
        glyph.program = ttProgram.Program()
        glyph.program.fromBytecode(b"")
        glyph.recalcBounds(ui_glyf)
        glyf[name] = glyph
        hmtx[name] = (ui_hmtx[name][0], glyph.xMin if glyph.numberOfContours else 0)
        widths.append(f"{name}={ui_hmtx[name][0]}")
    font.save(path)
    print(f"{path}: {' '.join(widths)}")
