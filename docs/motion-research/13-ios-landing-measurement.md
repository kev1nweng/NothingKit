# iOS 26 close landing: where the icon lands (measurement, 2026-12-06)

Source: the user's screen recording of youtube.com/shorts/UqCxoKjui4Q (kept at
`.local-research/ios-ref/ios26-app-animations.mov`, 1022×1426, ≈52 fps; phone screen ≈548 px wide in
it, so ×2.15 to iPhone px). Clip: the YouTube close at 4.15 s. Tracked per frame: the centroid and
area of the YouTube play glyph (closing icon) and of two neighbours that are part of the home
screen (Snapchat, CommBank), each against the settled frame. `s_pos` = distance to the screen
centre over its settled value, `s_area` = √(area ratio).

| frame | neighbours (home screen) | closing icon |
|---|---|---|
| 31 | CommBank Δ(−11.9, +6.3), s_pos 0.947 | Δ(−3.6, +7.9), s_area 1.10 (still shrinking) |
| 33 | Snapchat Δ(−4.4, +9.1) 0.968 · CommBank Δ(−8.5, +5.8) 0.959 | Δ(+0.4, +1.3), s_area 1.03 |
| 35 | Δ(−1.5, +7.3) 0.976 · Δ(−5.3, +3.9) 0.973 | Δ(+2.1, −1.6) **past its place**, s_area 0.963 |
| 38 | Δ(−0.1, +4.8) 0.985 · Δ(−2.3, +1.5) 0.989 | Δ(+2.0, −1.7), s_area 0.952 |
| 42 | Δ(0, +1.8) 0.994 · Δ(−0.8, +0.8) 0.995 | Δ(+1.3, −1.1), s_area 0.970 |
| 45 | ≈0, 0.999 | 0, 1.000 |

Reading:

- The home screen is still zooming in while the icon lands (0.95 → 1 over frames 31–45, ≈270 ms),
  and the neighbours sit inside their final places by (1 − s)·(distance from the screen centre).
- The closing icon does **not** sit at its zoomed slot. A rigid part of the home screen at s = 0.976
  would be at Δ(−4.6, +7.5); it is at Δ(+2.1, −1.6): on the rest slot, a little past it along its
  travel, coming back slowly (≈2.8 px here ≈ 6 px on the phone, earlier estimate 5 px / 11 px with a
  different settled frame).
- Its **size** does follow the home screen: it undershoots to ≈0.95–0.96 and grows back with the
  neighbours' scale.

Conclusion for the Window channel: centre → the icon's rest slot (spring, overshoot allowed);
size → the icon's size as the home screen draws it now. This is what commit 11684f0 does. The
landing icon and its neighbours therefore differ in position by up to (1 − s)·d for ≈200 ms, exactly
as on iOS. One clip only; re-check on a dock icon and a far-corner icon when a second capture is
available.
