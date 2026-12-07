# M7: window deformation against iOS 27 (simulator)

Source: iPhone 17 Pro simulator, iOS 27.0, `simctl io recordVideo` (≈60 fps, variable frame
timing: stamps jitter by a few ms and a frame is sometimes stamped 7 ms after a much older one).
A full-screen magenta app (`dev.nk.magenta1`) is opened from six slots (top-left, top-right,
middle, bottom-left, bottom-right, dock) among gray filler icons, then closed with a slow drag
(500 pt/s, released at 0.27 screen heights) and a fast flick (≈3500 pt/s). The mask of every frame
gives the shape's top / bottom and each row's left / right edge (`.local-research/ios-ref`:
`silhouette.py`, `metrics.py`; models `wm.py` = a port of `WindowMotion.kt`, `fit*.py`).
Compared per frame: top, bottom, and the width / center of the rows at 15 %, 50 %, 85 % of the
shape's height (rows near the ends only while the shape is taller than 600 px: corners).

## Home screen scale (checked, matches)

The filler icons' spread gives iOS's home-screen scale during a close: 0.945 at 193 ms after the
release, 0.990 at 392 ms, 1 at ≈620 ms, about a point near the screen's center. Our
`homeScreenScaleSettings` spring (response 0.7, ζ 0.88, from 0.88 at the release) gives 0.947 /
0.991. The dock does not scale. The closing window lands on the icon's rest slot (its center does
not follow the zoom), as `FluidWindowHook.followIcon` already does.

## Close (checked: springs match, genie too strong)

`WindowMotion` with our swipe-home springs (iOS's values × `SPEED` 0.8), the release rect and
velocity taken from the recording, size × the home scale: rms over all closes

| `GENIE_STRENGTH` | 0.0 | 0.2 | 0.4 | 0.6 (shipped) |
|---|---|---|---|---|
| rms px | 29.3 | 31.1 | 34.3 | 38.8 |

A common factor on all three responses fits best at 1.06: the curves are right. The shipped
genie is the error: our icon-side edge runs into the icon (dock icon: the bottom edge 400 px
ahead at 70 ms), while iOS's keeps the window's own motion (it first carries on upward with the
release, then lands last). iOS's genie is in the rows' widths: the icon-side rows narrow sooner
(dock, 50 ms: 552 px at the top row, 462 px at the bottom).

## Open (springs ≈ 20 % slower than iOS 27, genie wrong in y)

Shipped (position 0.25 s, scale 0.295 s, layout 0.15 s; `OPEN_SLOW` 1.6, `SLOW_CAP` 3,
`TRAIL_SIZE` 0.55): rms 57. Refitting only those constants: 40 (2.37 / 1.39 / 0.14). The rest is
structure: iOS's icon-side edge moves *away* from its target first (top-left icon: the top edge
dips from 270 to 420 px before rising; dock: the bottom rises 190 px), i.e. it follows the
undeformed window, and `WindowMotion` clamps the trailing edge so it never backs away.

The mechanism iOS documents (mesh rows chasing the window's rows, each on a layout spring with
response × lerp(1 + m·g, 1 − m·g, √v)) fits better:

| model | window springs | rms |
|---|---|---|
| shipped | shipped | 57 |
| shipped, constants refit | shipped | 40 |
| mesh chase (rows 0.19 s, m 0.47, ζ 0.57) | shipped | 37 |
| mesh chase (rows 0.12 s, m 0.58, ζ 1.07) | position 0.187, scale 0.221, layout 0.215 | 28 |

So iOS 27's opening moves faster than the springs we kept from the iOS 26 capture (position and
scale ≈ 25 % shorter responses, layout slower). Close, mesh chase with the shipped springs: 27.7
(its rows barely lag: rR 0.03, m 0.92).

Row profile between the top and bottom rows (median of frames with a clear width difference):
opening is close to linear (0.48–0.53 at mid-height where linear is 0.50, √ 0.62, 1 − √(1 − u)
0.38); the dock close is between linear and 1 − √(1 − u) (0.33–0.35).
