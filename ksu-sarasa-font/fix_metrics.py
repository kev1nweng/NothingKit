"""Shrinks the font bounding box Android reads as Paint.FontMetrics top/bottom.

Sarasa's head bbox (yMax 1.808em, yMin -1.048em, from tall CJK/stacked-mark glyphs) is Noto CJK's,
which apps never see because Noto is only a fallback. As the default font it becomes the primary
font's top/bottom, and TextView's includeFontPadding (on by default) pads every first/last line by
top - ascent: ~0.84em above and ~0.8em below. Wrap-content views grow, fixed-height ones (list
subtitles, badges) push the text down and clip it. Use Roboto's proportions instead.
"""
import sys
from fontTools.ttLib import TTFont

Y_MAX, Y_MIN = 1.056, -0.271  # Roboto: 2163 / -555 at 2048 upm

for path in sys.argv[1:]:
    font = TTFont(path, recalcBBoxes=False, recalcTimestamp=False)
    head = font["head"]
    upm = head.unitsPerEm
    head.yMax, head.yMin = round(Y_MAX * upm), round(Y_MIN * upm)
    font.save(path)
    print(f"{path}: yMax={head.yMax} yMin={head.yMin}")
