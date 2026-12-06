# iOS 26 system animation spec (research agent report, 2026-12-05)

Primary source: Hex-Rays pseudocode of iOS 26.1 SpringBoard (iPhone18,3, 23B85): github.com/EthanArbuckle/iPhone18-3_26.1_23B85_Restore (System/Library/PrivateFrameworks/<fw>.framework/<fw>/*.mm). Cross-checked: iOS 18.2 (EthanArbuckle/iPhone17-1_18.2_22C152_Restore), iOS 26.0 Hopper disassembly (samhenrigold/SpringBoard_Disassembly-26.0_23A343). Sparse checkout (not durable): /private/tmp/claude-501/s/717965892256/scratchpad/r26/.

Units: (dampingRatio, response), mass 1; Android stiffness = (2π/response)². SBFFluidBehaviorSettings defaults: ζ 0.845, response 0.531, tracking ζ 0.86 / 0.15, deceleration 0.998; critically damped defaults 1.0 / 0.336.

## 1. Launch from icon
- SBFullScreenToHomeIconZoomSwitcherModifier.layoutSettingsForTargetCenter: home-gesture phone with genie (default) uses genieFullScreenCenterRow / EdgeRowZoomUpSettings, lerped by icon distance from screen centre to edge. Genie off: homeGesture Center/EdgeRowZoomUp. Home-button: zoomUp 1.0 / 0.336.
- homeGesture zoom-up: centre ζ 1.1 / 0.30 (from 26.0), edge 1.1 / 0.34; retargetImpulse 0 (18.2: 0.016).
- genieFullScreen zoom-up: ζ 1.0 iPhone (1.05 iPad); response in unresolved table dbl_21F8A5770/…5780 — INFERRED ≈0.30 centre / 0.34 edge.
- Genie mesh warp (new in 26; SBSwitcherGenieEffectView, SBSwitcherGenieAttributes): √N×√N mesh, each vertex x/y spring with layout ζ, response = layoutResponse × lerp(1+m·g, 1−m·g, u), u = vertex normalised position eased by √t or 1−√(1−t) (by sign of g); m 0.5 icons, 0.25 widgets. iPhone: vertical only; g = 2·(iconY − windowTop)/windowHeight − 1, clamped ±1, negatives ×0.75; window position projected 0.15 s ahead with current velocity. Rows near the icon ≈0.5× response, far rows ≈1.5× → window "pours" into the icon. Off for PiP, Dynamic Island, camera.
- Corner radius: genie phone resets radius 0.06 s into launch, 0.12 s into close (genieCornerRadiusToApp/ToHomeResetDelay). Without genie: homeScreenIconCornerRadius × window scale.
- Close glass highlight: SDF key fill + rim (_SBSDFView) 0.125 s after close starts, icon lightDirection/lightIntensity; only Icon Composer icons in default appearance.
- Home screen behind (home-gesture devices):

| Property | In app | In switcher | Spring ζ / response |
|---|---|---|---|
| Icons + dock scale | 0.88 | 0.95 | 0.88 / 0.70 |
| Opacity | 0.95 | 0.6 | 1.0 / 0.23 |
| Blur (normalised) | 1.0 | 0.6 | 0.776 / 0.574 |
| Dimming alpha | 0.5 | 0.25 | — |
| Wallpaper scale | 1.0 | 1.1 | 1.3 / 0.75 (retarget 0.028) |

  Status bar fade in 1.0 / 0.6, out 1.0 / 0.4. Frame rate 80–120 Hz. Press: beta 6 ≈150 ms faster than iOS 18 (9to5mac 2025/08/11, 2025/08/14).

## 2. Swipe-up close
- Tracking (SBHomeGestureSwitcherModifier): p = −ty / (0.7·H); scale = 1 − p; centre rises p·0.2·H → bottom edge stays under the finger (inferred). Scale rubber-banded below 0.4 and above 1. x follows finger (factor 1.0). Tracking springs ζ 0.577 / 0.145, retarget 0.008.
- Release (SBGestureInitiatedIconZoomAnimationAttributesSwitcherModifier), lerped top row → bottom row by icon row:

| Spring | Top row | Bottom row |
|---|---|---|
| layout (size/bounds) | 1.1 / 0.425 | 1.1 / 0.375 |
| position | 0.8 / 0.45 | 0.86 / 0.55 |
| scale | 0.84 / 0.55 | 0.84 / 0.55 |

  Widgets: small layout 1.1 / 0.425, position 0.88 / 0.45, scale 0.96 / 0.54, brief scale overshoot for |vy| 3000–5000. Flick: layout response × lerp(1 → 0.7) over vy 3000–5000 pt/s; |vx| 1000–4000 → position response × lerp(1 → 1.2). Genie also on close. Same rows in 18.2.
- Velocity injection (SBHomeGestureSettings.setLatchDefaults): position vx 100%, vy 30% (phone); scale velocity = 1.4·vy/H, cap 10. Non-gesture close: iconZoomDown 1.0 / 0.336.
- Home screen returns from in-app values: scale 0.88 / 0.70, opacity 1.0 / 0.23.
- Thresholds: hysteresis 10, min Y 10, unconditional-home velocity −204, min home −51, pause for switcher 51 (definite 27), arc swipe vx 208, x 17/37, max Y 9/21 (unit probably pt/s).

## 3. Interruptions
- All springs retargetable, carry presentation velocity (currentVelocityValueForVisibleAppLayout), retargetImpulse (arcSwipe 0.018, appToSwitcher radius 0.018, gesture app→switcher ζ 0.94 retarget 0.018).
- Taps ignored 0.25 s after a morph from an in-app view starts. Home-button acceleration disallowed after 60%.
- Quick switch arcSwipe 0.845 / 0.531; glancing 1.0 / 0.55. Cards fly in response 0.3 after 0.1 s delay (acceleration dip 2000 over ≥4 samples).
- No separate reverse animation (inferred): retarget same springs.

## 4. Switcher
- Deck page scale 0.7, exp coefficients −28 / 8.5, depth padding 0.123, deceleration 0.993, centre Y −1% H, spacing 24 pt. Toggle / launch from switcher 1.0 / 0.336. appSelectionSquish 0.975 / 0.35, 0.96 pulse 1.0 / 0.358 with 0.07 s second stage. Swipe-kill opacity 1.0 / 0.25.

## 5. Folders / others
- SBHFolderOpen/CloseSettings: m 1, k 341.51, c 36.96 (critical, ≈0.34). Open fades outer 0.4 s, inner 0.3 s after 0.1 s; close outer 0.3 s after 0.15 s, inner 0.2 s.
- Cover sheet fly-in: scale 1.24 → 1 spring 0.8 / 0.6, blur 3.33 at 1.0 / 0.3, opacity 1.0 / 0.2. Banner unfurl 1.0 / 0.4.

## 6. Liquid Glass
- WWDC25 219 qualitative only. UIKit _UILiquidLensView variant spec liftSpring/unLiftSpring (values in unresolved Swift).
- Third party: OpenGlass (mi11ione/openglass) velocity squash/stretch; jamesrandolph.me/tg-contest-2025 stretch spring targeting drag velocity, x·s, y/s.

## Stiffness equivalents
0.30 → 439 · 0.336 → 350 · 0.34 → 342 · 0.375 → 281 · 0.425 → 219 · 0.45 → 195 · 0.55 → 130 · 0.70 → 81 · 0.75 → 70.

## Not found
genieFullScreen response, switcher→home response (const 0x21F8A5740–0x21F8A5780 of 23B85 SpringBoard), mesh vertex count, Liquid Glass lift values, frame-accurate timings.
