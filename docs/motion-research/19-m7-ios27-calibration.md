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

## Correction: the close springs

With the genie taken out of the way the close springs are not exact either: fitted jointly with
the mesh they want scale response × 0.91 and ζ 0.75 (shipped 0.84), position × 1.04, for 27.4 →
23.6 px. Small next to the genie's error; kept as shipped.

## Shipped model (M7)

Mesh chasing the window (rows on their own springs following the window's rows) fits opening
best (27.8 px, rows 0.12 s, m 0.61; window position 0.188, scale 0.220, layout 0.216 s), but
cannot make closing rows *lead* the window: on a close it wants no genie at all (27.7 vs 27.8),
while iOS's dock close plainly narrows the icon's rows first. Independent rows do both, closed
form: every row is a whole window on the three groups with responses × f(v),
f(v) = lerp(1 + m·g, 1 − m·g, e(v)), e = √v (g ≥ 0) or 1 − √(1 − v).

| direction | rows take f on | m | window springs | rms px |
|---|---|---|---|---|
| open | all springs | 0.231 | position 0.255, scale 0.288, layout 0.248 (ζ 1) | 29.0 |
| open, chase (not shipped) | — | 0.61 | 0.188 / 0.220 / 0.216 | 27.8 |
| close | center x and width only | 0.45 | shipped swipe-home | 27.8 |
| close, no genie | — | 0 | shipped | 29.3 |
| close, shipped model | — | 0.6 | shipped | 38.8 |

Opening on all springs and closing across only: f on a close's vertical springs (m 0.3: 39 px)
makes the icon-side edge run into the icon, the error the old model had. Linear e(v) instead of
iOS's √ is within 1 px both ways; kept √. The two-row shader form loses nothing against the mesh
itself (open chase: 27.8 through the shader form vs 28.0 free). Per frame the end rows and the
blend are least-squared onto 9 rows.

So under the shipped structure iOS 27's opening springs are close to the iOS 26 fit (position
0.25 → 0.255, scale 0.295 → 0.288) except layout (0.15 → 0.248); the faster values above belong to
the chase model.

Closing far rows capped at f ≤ 1 (they keep the window's pace): the fit scored row widths only
while the shape was taller than 600 px, so it never saw the tail, where far rows on f up to 1.45
(position ζ ≈ 0.84) landed ≈300 ms after the window and left the icon lopsided. With the cap the
fit is unchanged (27.8 px); on the phone (Chrome, dock) the top row at 310 ms is 0.96 of the
window's width with offset −0.01 (was 0.90 / −0.05).

## Home screen dimming

Mean luma of the home screen outside the window (12 px margin, status bar excluded) over the same
pixels at rest, dock recording: 0.49 under the full-screen app (a black layer at ≈0.51 blended in
the encoded space). It follows the window's width progress p (icon 0 → screen 1): a close (the drag
and the flight) dims by min(1, 1.25 p) (p 0.54 → 0.66, 0.29 → 0.37, 0.12 → 0.16), an open by ≈p^1.5
(0.52 → 0.38, 0.74 → 0.58). Shipped as `HomeDim`; on the phone (Chrome) the dim drops 0.51 → 0.24
while the drag shrinks the window and clears ≈300 ms after the release home.
