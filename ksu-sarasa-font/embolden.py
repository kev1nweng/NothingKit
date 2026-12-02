"""Derives heavier weights of Geist Serif, which ships only a Regular.

fontforge -lang=py -script embolden.py GeistSerif-Regular.ttf out_dir

Each weight grows every outline by an elliptical nib: wide horizontally, short vertically, so vertical
stems thicken much more than the horizontal hairlines and serifs, keeping the serif's contrast as a
designed bold does (stems roughly ×1.6 at Bold, hairlines ×1.25). Growing also pushes every edge
outward, so y is then mapped back piecewise between the font's zones (descender, baseline, x-height,
cap height, ascender): baselines, x-heights and cap heights stay where Regular has them. Glyphs
widen by the stem gain, so counters keep their width.
"""
import os
import sys

import fontforge
import psMat

# usWeightClass: (horizontal growth per side, vertical growth per side), in font units (1000 upm).
# Regular's stems are ~84-94, hairlines ~33-35.
WEIGHTS = {
    500: (9, 2),
    600: (19, 4),
    700: (29, 6),
}
NAMES = {500: "Medium", 600: "SemiBold", 700: "Bold"}


def remap(y, dy, zones):
    """Maps a grown outline's y back so that edges pushed past a zone by dy land on the zone again."""
    knots = sorted(set([(z - dy, z) for z in zones if z <= 0] + [(z + dy, z) for z in zones if z > 0]))
    if y <= knots[0][0]:
        return y + (knots[0][1] - knots[0][0])
    for (a, fa), (b, fb) in zip(knots, knots[1:]):
        if y <= b:
            return fa + (y - a) * (fb - fa) / (b - a)
    return y + (knots[-1][1] - knots[-1][0])


def build(src, out_dir, weight, dx, dy):
    font = fontforge.open(src)
    font.is_quadratic = False
    os2 = font.os2_version
    zones = [font.descent * -1, 0, font.xHeight, font.capHeight, font.ascent]
    for g in font.glyphs():
        if g.references:
            g.unlinkRef()
    for g in font.glyphs():
        layer = g.foreground
        if layer.isEmpty():
            continue
        width = g.width
        original = layer.dup()
        g.stroke("elliptical", 2 * dx, 2 * dy, 0, "round", "round")
        stroked = g.foreground
        stroked += original
        g.foreground = stroked
        g.removeOverlap()
        layer = g.foreground
        for contour in layer:
            for point in contour:
                point.y = remap(point.y, dy, zones)
        g.foreground = layer
        g.transform(psMat.translate(dx, 0))
        g.width = width + 2 * dx
        g.addExtrema()
        g.round()
    name = NAMES[weight]
    font.fontname = "GeistSerif-" + name
    font.fullname = "Geist Serif " + name
    font.weight = name
    font.os2_weight = weight
    font.appendSFNTName("English (US)", "SubFamily", name)
    font.is_quadratic = True
    path = os.path.join(out_dir, f"GeistSerif-{name}.ttf")
    font.generate(path, flags=("opentype", "omit-instructions"))
    # fontforge.open returns an already open font: close it, or the next weight grows this one.
    font.close()
    print(path)


if __name__ == "__main__":
    src, out = sys.argv[1], sys.argv[2]
    for w, (dx, dy) in WEIGHTS.items():
        build(src, out, w, dx, dy)
