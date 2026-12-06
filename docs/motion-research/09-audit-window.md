# 09 — Skeptical audit: the WINDOW / FLIGHT side

Scope: `FluidWindowHook.kt` (FWH), `motion/WindowMotion.kt` (WM), `motion/Spring.kt`, `motion/SpringCurve.kt`, `util/ReleaseSpring.kt`, `LaunchIconLift.kt` (LIL), `LaunchWindowFade.kt` (LWF), `WindowVelocity.kt` (WV), `LaunchHandoff.kt` (LH). Read-only audit, no source changed, nothing run on the device.

Checked against the decompiled launcher in `.local-research/nothing-launcher/sources` (`RectFSpringAnim`, `SpringAnimRunner`, `SwipeUpAnimationLogic$SpringAnimationRunner`, `ClipIconView`, `FloatingIconView`, `SurfaceTransactionApplier`, `NTQuickstepTransitionManager`, `QuickstepTransitionManager`, `TaskViewSimulator`, `TransitionSmoothHelper`), the research notes 00–03, `docs/launcher-director.md`, and `git log` of each file.

History that matters for evidence quality: the whole fluid window was written on 2026-12-05/06 (`f10fd01` → `f603d79`, 9 commits on FWH, 6 on WM). Every "fix" commit after `f10fd01` patches a symptom seen on the device within hours; none was followed by a regression pass. Treat every number introduced in those commits as provisional.

Legend for the evidence column: **iOS-const** (decompiled SpringBoard constant), **capture-fit** (fitted to an iOS screen recording), **device** (measured on the test phone), **stock** (Nothing/AOSP's own value), **feel** (tuned by eye), **arbitrary** (no stated source).
Legend for the verdict: **KEEP-CONTRACT**, **MOVE→channel**, **REPLACE** (by the named mechanism), **DROP**, **RE-MEASURE**.

---

## 1. Item-by-item tables

### 1.1 FluidWindowHook.kt

| Item (line) | What it does | Why it exists | Evidence | Is the reasoning correct? | Verdict |
|---|---|---|---|---|---|
| `SpringAnimation.start` skipped for our flights (193–198) | Nothing's three androidx springs are built but never run, so `end()/skipToEnd()/animateToFinalPosition()` stay callable | Clock seam chosen in 00-plan ("原构造照常，弹簧不再启动") | n/a | Correct. `animateToFinalPosition` on a non-running spring calls `start()`, which is why it is deoptimized at 416. Cost: a hook on every `SpringAnimation.start` in the process (reflective `mTarget` read each time) | KEEP-CONTRACT, but key it on a field set by the director instead of a synchronized `WeakHashMap` lookup |
| `flights` synchronized `WeakHashMap` (76) + `running` list (77) + `posted` (78) | Flight registry and own frame loop | Own Choreographer callback | n/a | Works on the main thread. "read from any thread" is only needed because the spring hook is process-wide | REPLACE by the director's FrameLoop and one flight record per transition |
| `Flight.opening` from rect areas (444) | Larger target area ⇒ opening | No event says which kind of flight this is | arbitrary | Fragile: `mAnimDirection` is not usable (decompiled: only the dead async path passes `DIRECTION_OPEN`; `QuickstepTransitionManager:963` and the launch config use the default −1), so the kind must come from the creator. Area fails for widget flights and the no-icon fallback rect (iconSize/4 square at ⅓ height, `SwipeUpAnimationLogic:102`) only by luck | DROP: `LaunchStart` / `GestureRelease(HOME)` / button close events carry the kind |
| `release` global PointF (152, 400–410) | Finger velocity stashed around `animateToProgressInternal(HOME)` so `start()` can see it | Nothing starts swipe-home springs with `new PointF()` (`AbsSwipeUpHandler:826`, confirmed) | n/a | Correct diagnosis. Global side channel between two hooks | MOVE→Director event `GestureRelease(target, fingerVelocity)` |
| `RectFSpringAnim.start` hook ignores the `PointF` argument (295–314) | Only `release` is used | — | — | **Wrong for one caller**: `getClosingWindowAnimators` passes a real velocity (`QuickstepTransitionManager:1047`, predictive-back / button close). It is dropped; such closes start at rest | REPLACE: the Window channel takes `start()`'s velocity when there is no gesture record |
| Subclass exclusion `self.javaClass != anim` (299) | PiP (`SwipePipToHomeAnimator`) keeps its own motion | PiP has its own rect logic | n/a | Correct | KEEP-CONTRACT |
| `onUpdate()` interception (317–324) | `end()`'s final `onUpdate()` dispatches our rect instead of Nothing's rect-from-progress | Nothing rebuilds the rect from `mCurrentScaleProgress` | n/a | Correct, but note what `end()` then shows: the **last evaluated mid-flight rect** with `mCurrentScaleProgress` forced to 1 (unless intercepted) and the genie still on (`ending` is false). Stock also does not snap x/y in `end()`, so position is on par, but alpha/radius jump to their end values over a mid-flight genie | KEEP-CONTRACT (end must stay synchronous); the director decides explicitly what an early `end()` draws |
| `end()` hook → `running.remove`, `clearLeftovers` (326–333) | Stops driving, clears stray genies | `f10fd01` "stale genie from a deferred transaction" | n/a | See D-3: the immediate clear can be overtaken by the frame's deferred transaction | REPLACE: one transaction per frame owned by the Window channel |
| `reverseToOpen` hook + `Flight.reverse*` (59–62, 337–362) | Turnaround: carry progress, new params, flip genie | Nothing re-bases progress on the app rect; ours must not jump | n/a | Continuity of width/center is handled; continuity of the **vertical edges is not** (WM switches from the closing formula to the opening formula in the same frame, see WM table) | REPLACE: retarget of one model; progress no longer drives visuals |
| `onTargetPositionChanged` hook (365–377) | Follows a moved icon (page settling) | Nothing retargets x/y springs | n/a | Correct. Resets `restTarget`/`targetScale` | KEEP-CONTRACT as an input event `TargetMoved(rect)` |
| Placeholder lengthening (379–398): `duration == 500` → `max(500, settle + 32)` | Keeps the launch `AnimatorSet` alive as long as the flight | When the set ends the shell puts the window on final bounds and cuts the spring | 500 stock; `+32` arbitrary | Diagnosis correct (`NTQuickstepTransitionManager:545`). Two flaws: identified by duration value; and `max(500, …)` never **shortens** it, although an opening flight settles in ≈0.45 s. 00-plan asked to shorten it (shell finish and `y8.e` touch lock wait for it). The **350 ms close placeholder** (`tryPlayNTContentCloseAnimation`, `QuickstepTransitionManager:748`) is not touched at all | KEEP-CONTRACT in `Contracts`: find the animator by identity at creation, end it from `FlightEnd`; handle the 350 ms one too |
| `settleMillis` pre-simulation (500–508), 8 ms steps | Predicts flight length for the placeholder | above | arbitrary step | Builds a second `Flight` and evaluates ≤150 × 19 springs at launch time. Unneeded if the director ends the placeholder itself | DROP |
| `now()` = `currentAnimationTimeMillis()·1e6` (424) | Event time | Same clock as frame time while a frame is drawn | n/a | Only true **inside** a frame. Outside (ACTION_UP, binder callbacks) it is `uptimeMillis`, ms-truncated, and can be later than the next frame's `frameTimeNanos` | REPLACE: director clock = last frame's `frameTimeNanos`; events are stamped with it |
| Back-dating a release by one frame interval (452–455, `frameInterval` 426–433) | First release frame moves instead of repeating the release rect | `d10c284` | 8.33 ms fallback arbitrary | Symptom fix. The exact statement is "the release state was shown at the last presented frame T₋₁, so t₀ = T₋₁". `now() − interval` equals that only when the release is processed inside a frame; for an UP delivered between frames it is off by up to one frame either way (first frame advances 1–2 intervals) | REPLACE: t₀ = frame time of the last frame that drew the gesture (the director knows it) |
| Measured release velocity (467–479) | Center and width velocity from `WindowVelocity` | 30 % of finger vy "stopped a flick dead" because Nothing's tracking moves the window up to 0.9× the finger | device (one observation) | Sound principle: C¹ continuity of what was on screen is more defensible than iOS's 30 %/1.4, which are tuned to iOS's own tracking law. The source (transaction sniffing) is the problem, not the idea | KEEP principle, REPLACE source (see WV) |
| Fallback velocity: vx 100 %, vy 30 %, scale `1.4·vy/H` clamp ±10 (480–484) | iOS latch defaults | No recording | iOS-const | Constants match 01-spec. They belong to iOS's tracking; with Nothing's tracking they were already shown wrong (d10c284) | DROP once the authoritative source exists (no fallback needed) |
| Width-velocity cap `ω_scale·Δw` (485–488) | "No faster than the scale spring's own pace" | Full push overshot the icon width, then swelled back | derived heuristic | ω·x₀ is the no-overshoot bound for ζ = 1; scale is ζ 0.84, so it is only approximately that. Reasonable, undocumented as a rule | RE-MEASURE; if kept, state it as "initial speed ≤ ω·distance" in the channel |
| `screen()` (653–656) | Display rect from `Resources.getSystem().displayMetrics` | Genie geometry, g, rows | n/a | Allocates a `RectF` per call (several per frame). Not the launcher's source of truth: `SpringAnimRunner` uses `DeviceProfile.widthPx/heightPx` and a per-target coordinate transfer. May differ under 3-button nav / display cutout modes | REPLACE by DeviceProfile size cached per configuration |
| `step()` loop (510–541) | Evaluate, settle test, write fields, dispatch, finish | Frame loop | n/a | Order within a frame vs. Nothing's own animators is undefined (both `CALLBACK_ANIMATION`) | MOVE→FrameLoop |
| NaN guard `broken` (522) | Ends a flight whose rect is NaN | Safety | n/a | Fine | KEEP as an invariant check in the channel |
| `MAX_FLIGHT_NANOS` 1.2 s (800) | Hard stop | "A stuck spring never holds the shell" | arbitrary | It exists because the end condition can fail to become true (`onIcon`, see below). With a well-defined end it is only a watchdog | KEEP as watchdog, log when it fires (it is a bug signal) |
| `followIcon` (556–576) | Closing: target **size** follows the home screen's predicted scale; center stays on the rest slot; `mTargetRect` rewritten each frame | `66e241a` → `11684f0`: land on the icon while the home screen zooms | capture-fit, one clip ("YouTube close", glyph ≈11 px past, ≈190 ms back) | Internally inconsistent, see A-3 and D-1: target is the rest rect scaled about **its own** center, the end test compares with the rest rect scaled about the **display** center | REPLACE: flight computed in home-rest coordinates, HomeScale composed on top (or re-measure which iOS does) |
| lead = `position.response/π` (566) | Aim 2/ω ahead so the chasing spring rides on the moving target | `66e241a` | derived | Formula is the steady-state lag of a critically damped spring on a **ramp** (2ζ/ω). Since `11684f0` only the **size** follows, which runs on the **scale** spring (ζ 0.84, different response), and the target is not a ramp. Numerically close by coincidence (0.115–0.14 s vs 0.118 s) | DROP (no chasing after composition) |
| `LEAD_FADE` 0.25 + `leadShare` smoothstep (600–611) | Fades the lead out near the icon | `4c11f36`: with full lead the hand-over was "a few px off" | feel | Patch on a patch. A plausible real cause of "a few px off" is D-2 (`ClipIconView` never scales below 1) | DROP |
| `ON_ICON_PX` 0.6 + `onIcon` (582–597) | A closing flight may end only when the window is on the icon as drawn now | `11684f0` | feel | Makes `FlightEnd` wait for the home zoom, see D-1 | REPLACE: split "contract end" from "icon merged" |
| `Flight.restTarget` / `targetScale` (68–71) | State for `followIcon` | above | — | — | DROP |
| `writeState` (614–619) | Writes `mCurrentCenterX/mCurrentY/mCurrentScaleProgress` | `end()`, `reverseToOpen` read them | n/a | `mCurrentY` gets the **center** y although Nothing's field is the tracked edge (top/center/bottom by `mTracking`). Harmless today because our `onUpdate` replaces the only reader, but `reverseToOpen` copies `mCurrentRect`, not this | KEEP-CONTRACT, write the tracked edge |
| `progress()` (626–651) | Fakes `mCurrentScaleProgress`: opening `min(width, center)` share; closing width share only; after a turnaround the old value × what is left | Nothing derives window alpha, corner radius, `mHomeAnim.setPlayFraction`, `FloatingIconView.update` morph and `ListenerView` from it | — | This is the central proxy. Three different definitions already (commits `f10fd01`, `f603d79`), each chosen to bend Nothing's alpha curve. With `followIcon` the denominator changes every frame | REPLACE: the Window channel writes alpha and radius itself; progress becomes a monotone bookkeeping value (see B) |
| `dispatch` (659–694) | Calls each `OnUpdateListener` with rect + progress, with genie globals set around it | Reuse Nothing's runners | n/a | Re-entrancy: a listener that calls `end()` nests a dispatch whose `finally` clears `genieActive/dispatching` for the rest of the outer one | REPLACE: runners become inputs only; channel emits its own transaction |
| `genieActive = !ending \|\| !opening` (676) | Genie stays on a close's last frame | `4c11f36`: icon showed 8 % smaller, then as a bare square for a frame | n/a | Symptom of two owners of the icon drawing | DROP with IconLayer |
| `genieSign` by icon side (679–680) | Row blend leans to the icon side in both directions | Turnaround must not flip the curve | n/a | Correct | MOVE→Window (shape parameter) |
| `SurfaceProperties.setMatrix` hook, genie branch (214–238) | Replaces Nothing's matrix with "cover the envelope, top anchored" | Nothing caps the scale at 1 and crops; iOS masks | n/a | The "flying window" is detected as "matrix is not identity-scale". **A rotated matrix also matches** and is replaced by an unrotated one (WV explicitly skips skewed matrices, this hook does not). Assumes leash coordinates = display coordinates, ignoring `RemoteAnimationCoordinateTransfer` | REPLACE: channel knows its leash by identity and applies the target's coordinate transfer |
| `setMatrix` hook, DEFORM branch (239–257), `deform/deformed/deforming/deformLogged`, `DEFORM = false` (84–86, 791–797) | Affine stretch | First attempt before the SF genie | — | Dead since `f10fd01` | DROP |
| `undeformed` static (147–149) | Lets LH record Nothing's matrix instead of ours | LH sniffs `Transaction.setMatrix` | n/a | Non-volatile static read from any thread by LH's process-wide hook | DROP with LH |
| `setWindowCrop` hook (260–272) | Full-size crop for the genie surface | "The genie shows the whole window squeezed" | n/a | Allocates a `Rect` + `RectF` per frame | MOVE→Window |
| `setCornerRadius` hook (273–281) | Converts Nothing's radius to our layer scale, then `applyGenie` | Relies on radius being set last in every runner | stock order | Verified for `SpringAnimRunner.onUpdate` (matrix, crop, alpha, radius, show), `SwipeUpAnimationLogic:324` and `TaskViewSimulator:354`. An ordering dependency on three callers; `runCatching` + boxing per call; runs for every surface on any thread and mutates `stretched`/`setThisFrame` | REPLACE: channel sets radius and stretch itself |
| `applyGenie` / `putGenie` / `clearGenie` (705–751, 784–786) | Packs the shape into `setStretchEffect`'s 10 floats (+10 offset, −k / +1000 / 2000 / 3000 codes, radius × 4096 in `right`) | Carry a genie through an existing SF channel | protocol with `sf_genie.sksl` | Works. Limits: radius 0–255 px, rect < 4096 px. The doc comment at 696–704 describes an older packing (2 px radius steps, AA width in `bottom`) and contradicts 730–737 | KEEP as the SF contract, isolate in one encoder with the protocol documented once |
| `stretched` / `setThisFrame` / `clearLeftovers` / `clearStretch` (137–140, 813–829) | Track which surfaces carry a genie; clear later in order | Deferred transaction can land after an immediate clear | device | Correct diagnosis of an ordering problem that exists only because writes go through two paths (applier's RT-callback transaction and an immediate `apply()`) | DROP: single transaction path |
| `sfGenie` gate via `debug.nothingkit.sf_genie` (211) | Feature detection of the patched SF | — | n/a | Correct | KEEP-CONTRACT |
| `iconInset` global, default `9/236` (104–110), `visibleIcon` | Flight's icon end = visible part of the adaptive icon | `6170932`: the 236 px rect left a larger icon that snapped to 218 px | device, one icon size | Device/grid specific default; refreshed from the **previous** flight's icon (LWF 111) and read in `newFlight` before this flight's icon has been seen. Applied to every flight when `sfGenie`, including widgets, folder icons and the no-icon fallback rect | REPLACE: per-flight value read from the icon at `LaunchStart`; none for non-icon targets |
| `flightIcon` map + `dispatching` (120–121, 768) | Associates a flight with the floating view updated during its dispatch | Nobody tells us which icon belongs to which flight | n/a | Inference that the director's `LaunchStart(icon, task)` makes unnecessary | DROP |
| `squareLaunchIcon` (759–779) | Lays the floating icon out as a square at the top of the rect | `6170932`: iOS draws the icon width-fit at the top and extends its last row | capture-fit (visual) | See D-2: `ClipIconView.update` clamps the view scale to ≥ 1, so a rect smaller than the icon's layout size is not honoured | REPLACE: IconLayer draws the icon itself |
| `iconUnderGenie` (117) | Square/mask only while the lifted layer alone draws the icon | First frames showed the unmasked square | n/a | Couples the genie icon to the blur feature: the lift only exists while `LauncherBlurGate` is active | DROP with IconLayer |
| Deoptimize lists (285–293, 412–416) | Keep inlined callers hitting the hooks | dexopt inlining | device | Needed for every hook on a small method | KEEP-CONTRACT (fewer hooks ⇒ shorter list) |
| `SPEED = 0.8` (835) | Every close response × 0.8 | "iOS's values felt slow and soft here" | feel | Not defensible as stated, see C-1 | RE-MEASURE, then DROP or make it one global user-facing pace |
| `BUTTON_CLOSE` 1.0 / 0.336 × SPEED (837–839) | Non-gesture close | 01-spec `iconZoomDown` | iOS-const × feel | Constant is right; 0.336 × 0.8 = 0.269 gives 95 % at 203 ms, i.e. the module's old 500 ms easeOutExpo pace (216 ms) | RE-MEASURE |
| `openParams` 0.25 / 0.295 / 0.15, ζ 1, no SPEED (846–848) | Opening | `f10fd01`: fitted to a capture, 9 px rms | capture-fit, one clip (dock icon) | Differs from the decompiled 0.30–0.34 (itself "inferred"). Unused parameters; no dependence on icon row although iOS lerps center → edge | RE-MEASURE with ≥3 icon positions |
| `swipeHomeParams` (851–860) | iOS gesture zoom-down by row and flick speed | 01-spec | iOS-const × SPEED | Constants and flick/sideways ranges match the spec; px→dp conversion is right (pt ≈ dp) | KEEP constants, RE-MEASURE SPEED |
| Row mapping `(y/H − 0.12)/0.78` (852) | Icon y → row 0…1 | iOS lerps by icon row | arbitrary | Guessed grid extent. The launcher knows the real row (`cellY`, row count, hotseat) | REPLACE by the item's grid row |
| Genie g from the **screen** rect (446–449, 494) | "iOS measures against the screen, not the window" | — | unverified claim | 01-spec says g uses the window's top/height with the position projected 0.15 s ahead. The projection is not implemented; the comment's claim has no source | RE-MEASURE |

### 1.2 WindowMotion.kt

| Item (line) | What it does | Why | Evidence | Correct? | Verdict |
|---|---|---|---|---|---|
| Three groups: position (cx, cy), scale (width), layout (aspect ratio) (36–78) | iOS's layout/position/scale split | 01-spec | iOS-const (structure) | Reasonable reading: width on the scale spring, h/w on the layout spring. ζ 1.1 handled by the overdamped branch | KEEP |
| Four `Row`s: `mid`, `plain`, `topRow`, `bottomRow` (81–84) | `mid` is the window; the other three are all-layout rects used only for their differences | Genie approximation "A" from 00-plan | — | 16 springs to produce 2 edge offsets. `plain`/`topRow`/`bottomRow` get the window's release velocity injected into layout springs, which iOS does not do | REPLACE by one model (see A-4) |
| `rowFactor` closing: `(1 + 0.6g − 1.2g·u)` clamped to [0.25, 1] (442–445), `GENIE_STRENGTH` 0.6 (422) | Fast side × down to 0.4, far side never slowed | iOS m = 0.5 both ways; far side slowed "kept the window tall … icon crossfaded as a tall oval" | feel | The reason given is the icon being drawn into the envelope rect (two owners of the icon). 0.6 vs iOS's 0.5 has no stated source | RE-MEASURE with iOS's m = 0.5 once the icon no longer follows the envelope |
| `rowFactor` opening: `1 + 1.6·max(0, g(1 − 2u))`, `OPEN_SLOW` 1.6 (432, 443) | Icon side × up to 2.6 | Fitted to one capture | capture-fit, one clip | iOS's slow factor is 1.5. 2.6 compensates for the model below | RE-MEASURE |
| `updateClosing` / `ahead()` (272–299) | Edge = window edge + (row − plain), clamped at the target | `f603d79`: the ratio form diverged at the landing | derived | Sound: linear in spring states, zero at both ends, overshoot passes through. The clamp makes a C⁰ kink, which is the intended "edge snaps to the icon first" | KEEP as the one model |
| Opening `update` / `lead()` ratio, `SLOW_CAP` 3.0 (204–261, 340–344, 433) | Edge = target + window's remainder × (row remainder / plain remainder), capped | Original model from `f10fd01` | capture-fit + arbitrary cap | The same ratio-of-two-decays pathology that `f603d79` removed from closing is still used for opening: the ratio runs to the cap, then the edge is exactly cap × the window's remainder, with a slope break where the cap engages | REPLACE by the difference form |
| Top-edge special case: cap 1 when the top trails (232), `between(gt, top0, topT)` (236) | Top edge keeps the window's pace | `59a4bff`: the app "sat low, then slid up" | device | A patch for the ratio model's behaviour on the edge the content hangs from | DROP with the ratio model; if content anchoring matters, state it as a rule |
| `trailW` / `trailCx`, `TRAIL_SIZE` 0.55, `trailFactor` (308–314, 436) | Trailing row's width/center on their own slower scale/position springs | "iOS's does (measured: ω ≈ 14 from the icon's width)" | capture-fit, one clip | A third mechanism inside one shape. **Not included in `settled()` or `snap()`**, see D-4 | REPLACE (rows as layout springs in the difference form) or keep as explicit row springs in both directions |
| `between` clamps on row width/center (225–228, 316) | Keep trailing rows between start and target | "the near row narrowed below the icon, to a point" | device | Patch for the ratio model overshooting its domain | DROP with the ratio model |
| `past()` + `winCx0/winCy0/winW0` (242–251, 319–325) | Re-adds the window's overshoot that `between` clamped away | `27094b3` | derived | Patch for the previous patch. Opening is critically damped, so it only acts after a turnaround | DROP |
| `w0/cx0/top0` reset in `setGenie` (154–175) | Turnaround starts the trailing row from the row as last drawn | "snapped the genie to a rectangle" | device | Width/center continuity only; `opening` flips the vertical-edge formula in the same frame | REPLACE: one model needs no turnaround code beyond `retarget` |
| Finite-difference edge speeds `tWv…` (186–192, 328–332) | Velocity for the turnaround | Edges are clamped nonlinear functions, no analytic velocity | n/a | Needed only because of the clamps | DROP with a linear model |
| `strain`, `strainAngle`, `STRAIN_*`, `deformation()` (99–100, 194–201, 368–377, 411–414) | Speed-proportional stretch | Stage 5 of 00-plan | — | Dead (`DEFORM = false`) yet `hypot`, `atan2`, a retarget and an evaluate run every frame | DROP |
| `EPS_PX` 0.5, `EPS_RATIO` 2e-3, `NEAR_PX` 1.0, `isSettled` (384–395, 407–409) | End of motion | `bc6511f`: a 2–4 px snap was visible | device | Two criteria OR-ed; the `near` one ignores velocity and the trail springs | KEEP thresholds, define settle on every spring that is drawn |
| `rect` vs `window` (87–90) | Envelope vs undeformed window | Nothing maps window and icon onto one rect | n/a | Exists because Nothing's runner needs a single rect | MOVE→Window: channel outputs matrix, crop, shape directly |
| `genie()` (451–455) | iOS g with ±1 clamp and × 0.75 for negatives | 01-spec | iOS-const | Matches | KEEP |
| `rows()` allocates an array per call (404) | — | — | — | 2–3 arrays per frame per flight | fix in rewrite |

### 1.3 Spring.kt / SpringCurve.kt / ReleaseSpring.kt

| Item | What it does | Evidence | Correct? | Verdict |
|---|---|---|---|---|
| `Spring` closed form, three branches, `retarget`, energy `isSettled` | Engine core | math (03-spring-engine-math) | Checked against the reference formulas: under-, critically- and over-damped solutions and velocities are right; retarget is exact because the ODE is linear; t clamped ≥ t₀; allocation-free | KEEP unchanged |
| `SpringCurve` (spring as `Interpolator`) | Adapter for Animator paths | math | Correct; raises ω when the release rate exceeds it (no overshoot for ζ ≥ 1); duration found by 4 ms stepping; normalised to reach 1 | KEEP as adapter only (Cards / state animators / SystemUI). Not part of the Window channel |
| `SpringCurve.SYSTEM = (1.0, 0.336 * 0.8)` (50) | "System pace" used by both processes | iOS-const × feel | The `0.8` is a literal copy of `FluidWindowHook.SPEED`, not a reference | fix: one constant |
| `ReleaseSpring` (fit to 500 ms easeOutExpo) | Critically damped release with ω solved so 95 % matches easeOutExpo | derived from a legacy curve | Math verified: λ = 13.86 /s, T95 = 216 ms, ω(u = 0) = 1.584 λ, 90 % at 177 ms, 99 % at 302 ms, Newton step is right. But its **premise** is "match the module's old tween", which the fluid design abandons | DROP when the non-fluid mode goes (director question 1). Remaining users are `LaunchHandoff` (replaced), `LauncherAnimExpoHook`'s `Timed` path and `WallpaperZoomFollow`'s non-iOS branch. CLAUDE.md still says SystemUI shares it; the code there already uses `SpringCurve.SYSTEM` |

### 1.4 LaunchIconLift.kt

| Item (line) | What it does | Why | Evidence | Correct? | Verdict |
|---|---|---|---|---|---|
| One full-window `SurfaceControlViewHost` layer per floating icon, redrawn every frame from `fiv.draw(canvas)` (26–33, 324–354) | Icon above the one-layer blur | `a4cbb26` | n/a | Works, at a price: a full-screen translucent buffer per icon, the icon's RenderNodes drawn in two render trees, two ViewRootImpls whose frames are not synchronised (see D-6) | REPLACE: IconLayer = a small buffer layer holding the icon bitmap, moved only by the Window channel's transaction |
| Pool, `MAX_LIFTS` 3, `created`, `idle` (54–59, 275–322) | Several icons in flight; avoid WM round trips | `c21d55f`: one shared layer was re-created twice a frame | 3 arbitrary | A 4th icon silently falls back to Nothing's drawing (blurred, unmasked, with the inset mismatch) | MOVE→IconLayer (one layer per flight record; pool is an implementation detail) |
| `ready` / `drawing` flags + `dispatchDraw` skip (39–43, 90–93, 342–350) | The launcher window stops drawing the icon once the layer has | Avoid a gap or a double image | n/a | Correct for the chosen design; one frame of double drawing by construction | DROP: the floating view is never drawn during a flight |
| Show with `proxy.rootSurfaceControl.applyTransactionOnDraw` (252–261) | Layer becomes visible with its first frame | A reused layer may hold the last icon | n/a | Correct | MOVE→IconLayer |
| `FloatingIconView.finish` deferral via `land()` (95–106, 132–149) | Hide the layer with the launcher's next frame, remove the view after SF committed | `2e34a59`: ≈1 in 5 closes lost the icon for a frame | device | Correct mechanism for a real race | KEEP-CONTRACT: "`finish` only after the home icon's frame is on screen" |
| `LAND_TIMEOUT_MS` 100 (147, 215, 357) | Fallback when no frame is drawn | Launcher may not draw | arbitrary | On timeout the hide transaction stays queued on the launcher's ViewRootImpl and the layer goes back to the pool at once (`finishNow` → `release`), not guarded by `hiding` as `stop()` is. A later reuse can be hidden by the stale transaction (rare) | REPLACE: apply directly when the window is not drawing; never leave a queued transaction behind |
| `hiding` flag (50–51, 211–215) | A layer is not reused until its hide is committed | Reuse showed it first | device | Correct for `stop()`; missing for `land()`'s timeout path | fix in rewrite |
| `stop()` (all) called from `LauncherBlurGate.lift` whenever blur is inactive (188–190, BlurGate 364) | Icons go back to the launcher window | Lift is tied to the blur's anchor | n/a | Any icon's update while the blur is off stops **every** lift | REPLACE: IconLayer lifetime = flight lifetime, independent of Blur |
| `reanchor` / `place` (155–185, 266–272) | Follow the blur anchor when it is re-created | `7c0523f` | n/a | Immediate `apply()` outside the frame transaction | MOVE→IconLayer, z-order decided by phase |
| Detach listener (81–86) | Stop when the view leaves the window | Safety | n/a | Fine | KEEP |
| Token / size checks in `obtain` (277–290) | Drop layers of an old window, relayout on size change | Activity recreation | n/a | Fine | KEEP |
| `INPUT_FEATURE_NO_INPUT_CHANNEL` (303–306, 360) | Layer never takes touches | Full-window layer | n/a | Correct and necessary | KEEP (a small layer makes it less critical) |
| `isLifted`, `surfaceOf`, `drawnByLayer` (62–71) | Queries for FWH | Cross-module globals | — | `isLifted` allocates an iterator per call | DROP |
| Unused: `Lift.context`, `release(hidden)` parameter | — | — | — | dead | DROP |

### 1.5 LaunchWindowFade.kt

| Item (line) | What it does | Why | Evidence | Correct? | Verdict |
|---|---|---|---|---|---|
| `getWindowAlpha` hook for mode 0 (55–61) | Replaces the opening fade | Stock fades in over progress 0–0.15 (verified: `ALPHA_END_PROGRESS_OPENING`) | stock | Diagnosis correct | REPLACE: Window channel owns alpha |
| Fluid curve `(p − 0.15)/0.6` (70) | Half in at half the flight, opaque by ≈0.7 | "iOS (measured)" | capture-fit, coarse | A function of the faked progress `min(width, center)`, so its timing changes whenever `progress()` is redefined | RE-MEASURE as a function of time (or its own spring) |
| Non-fluid curve: closing curve backwards, `CLOSE_FADE_END` 0.85, `AccelerateInterpolator(1.5)` (38–43, 71–74) | Mirror of stock closing | `819b64c` | stock | Correct mirror | DROP with the non-fluid mode |
| `openAlpha` global (46) | Last alpha for `LauncherBlurGate`'s icon crossfade | Cross-module | — | Unused in fluid mode (icon alpha forced to 1) | DROP |
| Closing alpha: stock 0–0.85 accelerate, fed by width progress | Not in this file; consequence of `progress()` | — | stock × faked input | Arbitrary combination | REPLACE: channel-owned alpha |
| `clipOpeningIcon`, genie branch (104–123) | Square clip path, `mTaskCornerRadius = 0`, `invalidateOutline` every frame, writes `iconInset` | `6170932` | device | Fights `ClipIconView`'s own reveal morph each frame; only for adaptive icons (`mIsAdaptiveIcon`), while FWH's square layout applies to all | DROP with IconLayer |
| `clipOpeningIcon`, non-genie branch, `OPEN_FADE_START` (125–142) | Opening icon clipped to the window's rounded rect | `3dc6918` | derived from stock | Correct for the non-fluid mode | DROP with the non-fluid mode |

### 1.6 WindowVelocity.kt

| Item (line) | What it does | Why | Evidence | Correct? | Verdict |
|---|---|---|---|---|---|
| Hooks on `SurfaceControl.Transaction.setMatrix` / `setWindowCrop` (56–103) | Record each layer's screen rect during a gesture | `75f38dd`: release at the window's own speed | n/a | Process-wide hooks on hot framework methods, on any thread; state (`tracks`, `values`, `recording`) is unsynchronised although the header says "Main thread" | REPLACE: sample `TaskViewSimulator.getCurrentRect()` / `getCurrentMatrix()` (public, decompiled lines 233–243) once per frame in the director tick |
| Timestamps from `System.nanoTime()` at call time (83) | Sample time | — | — | The rect belongs to the frame's vsync time, not to when the main thread reached the call; jitter of a few ms on 8.3 ms spacing goes straight into the slope | REPLACE: stamp with `frameTimeNanos` |
| `SAME_FRAME_NS` 2 ms (29) | Each frame sets the layer twice | `43ed562` | device | Symptom of sniffing; a per-frame sample has no duplicates | DROP |
| `WINDOW_MS` 50, `SAMPLES` 8, ≥3 frames (25–26, 125) | Fit window | "like VelocityTracker" | arbitrary | Reasonable (≈6 frames at 120 Hz). Linear fit under-reads a decelerating finger; `LaunchHandoff` uses a parabola for the same job | KEEP the idea, one shared estimator |
| "Layer updated last" selection, `MAX_LAYERS` 16 (31, 122–130) | Pick the dragged window | Position match failed (release rect ≈80 px past the last sample) | device | A guess; with split screen both flights get one layer's velocity | DROP: the source is the simulator of the flight's own task |
| Skew / non-uniform scale filter (65) | Ignore rotated layers | — | — | Correct, and absent from FWH's genie branch | — |
| `begin()` / `end()` from `onGestureStarted` / `onGestureEnded` (106–114) | Recording window | — | n/a | Correct events | MOVE→Director (`GestureStart` / `GestureRelease`) |

### 1.7 LaunchHandoff.kt

| Item (line) | What it does | Why | Evidence | Correct? | Verdict |
|---|---|---|---|---|---|
| Always-on `Transaction.setMatrix` / `setWindowCrop` recording (135–178) | Launch window velocity for an interrupting swipe | `b1b1c4e`: Nothing's linear lerp from a frozen snapshot | n/a | Under the fluid window the launch **is** a `WindowMotion`: its velocity is known analytically. The sniffing is redundant there | DROP |
| `putData` hook + `launchVelocity` match (`STALE_MS` 60, `MATCH_PX` 40, scale 0.05) (81–94, 184–195) | Tie a snapshot to the sniffed layer | No link between snapshot and layer | arbitrary | Guards for a guess | DROP |
| Parabola least-squares slope, `SAMPLES` 6, `FIT_MS` 50 (202–229) | Velocity at the newest sample | A line read a braking spring ≈2× too fast | device | Math is right (normal equations, Cramer) | DROP (analytic velocity) |
| `getDuration` hook → 500 ms constant (97) | Blend runs on our clock | Nothing's "half the launch's remaining time" | legacy | Overrides `TransitionSmoothHelper.getDuration` for **every** caller, and `updateDuration(400)` becomes meaningless | REPLACE |
| `needAnimation` hook: snapshot + v·(1 − e^{−ωt})/ω, blend = `ReleaseSpring(0).progress` (99–132) | Carry the launch's motion, blend toward the gesture | above | derived, legacy pace | The decay rate is the release spring's ω for no physical reason; crop edges truncated with `toInt()`; `handoffs` entries are removed only at f ≥ 1 (a cancelled blend leaks one) | REPLACE: Window channel stays alive from Launching into Dragging and chases the simulator's rect on a tracking spring (iOS 0.577 / 0.145); `needAnimation` is told the blend is done |
| Snapshot content under the genie | `putData` stores Nothing's matrix of the **envelope**, not what was on screen (cover matrix + stretch) | — | — | The hand-over pops from the genie shape to a plain rect (see D-8) | fixed by the above |

---

## A. Root causes

**A-1. Nothing's runners are kept as the renderers, so everything is faked through their inputs.** The engine produces a shape, but output goes through `OnUpdateListener.onUpdate(rect, progress)`. Hence: the envelope `rect` vs `window`; `progress()` and its three definitions; the `getWindowAlpha` hook; the three `SurfaceProperties` hooks that rewrite what the runner just computed; the "radius is set last" dependency; `nothingScale`/`genieScale` conversion; deoptimizing four runner methods. Patches in this group: `f603d79` (fade by size), `LaunchWindowFade` both curves, `reverseProgress`, `genieActive` global.

**A-2. Two owners of the icon drawing.** `FloatingIconView`/`ClipIconView` still lay out, clip, morph and scale the icon from (rect, progress); the module then overrides the rect (square), the clip path, the outline radius, the alpha, the draw target (lifted layer) and the end (`finish`). Patches: `squareLaunchIcon`, `clipOpeningIcon` (both branches), `iconInset`, `visibleIcon`, `iconUnderGenie`, `flightIcon`, `genieActive = !ending || !opening`, `clearStretch` in the hide transaction, the far-side genie not slowed ("tall oval"), `ready`/`drawing`, `LEAD_FADE` probably (D-2).

**A-3. A target that moves while a spring chases it.** The icon's drawn rect depends on the home screen scale, which runs on another spring. Patches: `followIcon`, lead = response/π, `LEAD_FADE`, `onIcon`/`ON_ICON_PX`, `restTarget`, `targetScale`, per-frame rewrite of `mTargetRect`, `HomeScalePresenter.predict`, `MAX_FLIGHT_NANOS` as the real terminator, commit `6eb9927` (a close that never settled). The principled form is composition: compute the flight in home-rest coordinates and apply the HomeScale value on top, or decide from a measurement that iOS does not compose position (C-4).

**A-4. Two (three) genie models.** Closing uses a linear difference of springs; opening uses a ratio of remainders with caps plus separate trail springs plus clamps plus `past()`. Each later commit patches the ratio model's behaviour outside its fitted case (`59a4bff`, `27094b3`, `f603d79` for closing only). A turnaround switches models in one frame.

**A-5. Progress used as a proxy for phase and time.** Window alpha, corner radius, home animation fraction and icon morph are functions of a geometric share, not of the phase or of time. iOS's own rules are time-based (radius resets 0.06 s into a launch and 0.12 s into a close; opacity has its own spring).

**A-6. No authoritative kinematic state across phases.** Velocity is reconstructed by sniffing transactions (`WindowVelocity`, `LaunchHandoff`), matched to flights by "updated last" and tolerance checks. The states exist: `TaskViewSimulator.getCurrentRect()` during a drag, `WindowMotion` during a flight.

**A-7. Several clocks.** `frameTimeNanos` in `step`, ms-truncated `currentAnimationTimeMillis` for events, `System.nanoTime()` in both sniffers, `uptime` in `HomeScalePresenter.predict`. Patches: back-dating a frame, `SAME_FRAME_NS`, "from the snapshot's frame" in LH.

**A-8. Two transaction paths.** Per-frame writes ride the applier's RT-callback transaction; clears, re-anchoring and hides use immediate `apply()` or another ViewRootImpl's `applyTransactionOnDraw`. Patches: `stretched`, `setThisFrame`, `clearLeftovers`, `hiding`, `land()`, commit listeners, 100 ms timeouts.

**A-9. Feature coupling.** The genie icon needs the lifted layer, which needs the one-layer blur to be active. Fluid window without `APP_TRANSITION_BLUR` gets the inset and the genie window but Nothing's icon.

---

## B. What the new Window + IconLayer channels must own

### Window channel

1. **State**: one record per flying task: center, width, aspect on position / scale / layout springs; two edge rows in the difference form; alpha; corner radius. All on the director clock, all retargetable with velocity.
2. **Kind and parameters from the event**, never from geometry: `LaunchStart` → open; `GestureRelease(HOME, v)` → gesture close; button/back close (with `start()`'s `PointF`) → 1.0/0.336; `reverseToOpen` → retarget to the open target with open parameters.
3. **Continuity across phases**: Launching → Dragging → ReturningHome is one record. During Dragging the target is `TaskViewSimulator`'s rect (sampled per frame), so an interrupted launch needs no snapshot blend and a release needs no velocity estimate from outside.
4. **Output, one writer**: matrix, crop, alpha, corner radius, stretch effect for the task leash, in the frame's single transaction. Nothing's runner writes for that leash are swallowed (intercept `SurfaceProperties` setters by leash identity, or replace the listener). Coordinate transfer per target (`RemoteAnimationCoordinateTransfer`) and rotation are applied here; a rotated or split target that the channel cannot map falls back to Nothing's drawing for the whole flight.
5. **Alpha and radius are channel values**, defined in time (or as springs), not derived from `mCurrentScaleProgress`.
6. **End conditions, two of them**: `ContractEnd` (the app surface is invisible or on its final bounds: release Nothing and the shell) and `VisualEnd` (every drawn spring settled). `MAX_FLIGHT` stays only as a logged watchdog.
7. **Target geometry**: closing target in home-rest coordinates plus the HomeScale channel's value this frame (read upstream), per the outcome of C-4.

### IconLayer channel

1. Owns the flying icon from `LaunchStart`/`GestureRelease(HOME)` to `VisualEnd`: its own small layer with the icon rendered once (visible square + extended last row, or whatever C-4 shows), positioned, scaled, cropped and masked by the same transaction as the window. No per-frame view redraw.
2. Exists whenever a flight exists; z-order (above the one-layer blur or not) is a phase decision read from the Blur channel, not a precondition.
3. Per-flight icon metrics (visible inset, shape, adaptive or not, widget, folder) read from the source view at the start. Non-icon targets get no inset and no square.
4. Hand-over: the home icon becomes visible in the launcher frame that hides the layer; Nothing's `FloatingIconView.finish` runs after that frame is committed.
5. The floating view itself stays attached and invisible for the whole flight (Nothing's bookkeeping), so `ready`/`drawing`/`dispatchDraw` logic disappears.

### Minimal Nothing contracts to honour (the `Contracts` module)

| Contract | Why |
|---|---|
| `RectFSpringAnim`: `mAnimsStarted`, the three ended flags, `maybeOnEnd()` exactly once, `end()`/`cancel()` synchronous, `onCancel` to listeners | drives `AnimationResult`, `y8.e`, recents finish |
| `mCurrentCenterX`, `mCurrentY` (tracked edge), `mCurrentScaleProgress`, `mCurrentRect` hold plausible values | `reverseToOpen` copies `mCurrentRect`; `end()` writes progress |
| `reverseToOpen` side effects (`mIsReverse`, `mRevertRect`, `y8.e.C()`) and `onTargetPositionChanged` | Nothing's interrupt state machine |
| Launch placeholder (500 ms) and close placeholder (350 ms) end with `ContractEnd` | shell finish, touch lock |
| `OnUpdateListener.onUpdate(rect, progress)` still called once per frame with a monotone progress | `mHomeAnim.setPlayFraction`, `ListenerView.setUpdateProgress`, `TaskView.setAnimateToIconAlpha` (their visual effect is intercepted by the HomeAlpha / IconLayer channels) |
| `FloatingIconView.finish` after the home icon is visible | icon never missing for a frame |
| `TransitionSmoothHelper.putData` / `needAnimation` / `setTransitionData(null)` | `buildStartTransaction` uses the snapshot for the next transition's first frame; it must describe what is on screen |
| PiP subclass and widget flights untouched unless explicitly supported | their own geometry |
| `setStretchEffect` protocol with the patched SF, gated by `debug.nothingkit.sf_genie` | the genie |
| Deoptimized callers of every hooked small method | dexopt inlining |

---

## C. Numbers: keep vs re-derive

**C-1. `SPEED = 0.8` — not defensible in its current form.**
- The stated reason ("iOS's tracking shrinks the window less, so the flight home is longer") does not hold for a linear spring: the time to cover a given fraction is independent of the distance.
- It is applied to gesture closes, button closes and the home alpha/depth springs (`LauncherAnimExpoHook:331`), **not** to opening (capture-fitted in real time) and **not** to the home scale spring (0.7/0.88, verified against a capture in real time, then modified to 0.58 + tail for the home direction). So within one close the window, the home fade and the home zoom run on three different time bases, and the iOS phase relation ("zoom lands ≈180 ms after the window") is not reproduced.
- 0.336 × 0.8 lands 95 % at 203 ms, next to the legacy 500 ms easeOutExpo's 216 ms. The value is the module's old house pace, not an iOS measurement. `SpringCurve.SYSTEM` repeats it as a literal.
- The only real-time evidence available says iOS responses are at or below the decompiled values for opening (0.25–0.295 fitted vs 0.30–0.34 inferred). No such fit exists for closing.
- Action: fit a closing flight on an iOS capture the way opening was fitted (per-frame edges, per group), for a dock icon, a middle icon and a top-row icon, at one flick speed and one slow release. Then either use the fitted responses without a multiplier, or keep one global pace factor that multiplies **every** spring of every channel from one constant.

**C-2. Keep (decompiled, structure verified):** swipe-home ζ/response pairs and their row lerp; flick 3000–5000 → × 0.7; sideways 1000–4000 → × 1.2; button close 1.0/0.336; `genie()` with ±1 clamp and × 0.75; home targets 0.88 / 0.95; thresholds in dp ≈ pt.

**C-3. Re-derive or re-measure:**

| Number | Now | Issue | How |
|---|---|---|---|
| open 0.25 / 0.295 / 0.15 | one capture, dock icon, 9 px rms | no row dependence; iOS has center→edge lerp | 3 icon positions |
| `OPEN_SLOW` 1.6, `SLOW_CAP` 3, `TRAIL_SIZE` 0.55 | fitted to the same clip through the ratio model | parameters of a model to be replaced | refit in the difference form; start from iOS's 0.5 / 1.5 |
| `GENIE_STRENGTH` 0.6 (iOS 0.5), far side not slowed | feel | reason was A-2 | retry iOS's values after IconLayer |
| genie g against the screen, no 0.15 s projection | unverified | contradicts 01-spec | implement the spec, compare |
| row mapping 0.12 / 0.78 | guess | — | real grid row |
| window alpha: open `(p − 0.15)/0.6`; close stock 0–0.85 accelerate on width progress | coarse capture / stock | progress proxy | time-based fit of app opacity from the capture |
| corner radius: stock lerp by progress, capped at half the narrow row | stock | iOS: reset after 0.06 s (open) / 0.12 s (close) | implement the time rule |
| release velocity: measured; fallback 100 % / 30 % / 1.4 | device / iOS-const | fallback already shown wrong here | single authoritative source |
| width-velocity cap ω·Δw | heuristic | ζ ≠ 1 | check against captures of fast flicks |
| `ON_ICON_PX` 0.6, `LEAD_FADE` 0.25, lead response/π | feel | A-3 | disappear with composition |
| `NEAR_PX` 1, `EPS_PX` 0.5, `EPS_RATIO` 2e-3 | device | fine | keep |
| `MAX_FLIGHT_NANOS` 1.2 s | arbitrary | watchdog | keep, log |
| placeholder `+32 ms`, `max(500, …)` | arbitrary | never shortens | end by event |
| back-date one frame; 8.33 ms fallback | symptom | A-7 | t₀ = last drawn frame |
| `iconInset` 9/236 | one device, one icon size | global | per-flight |
| WV 50 ms / 8 / 2 ms / 16; LH 6 / 50 / 60 / 40 px | arbitrary | sniffing | one estimator on frame samples, or none |
| `LAND_TIMEOUT_MS` 100, `MAX_LIFTS` 3 | arbitrary | — | timeout only as watchdog; pool size by need |
| `ReleaseSpring` T95 fit | exact math on a legacy premise | — | drop with the non-fluid mode |

**C-4. One measurement decides the landing design.** The current evidence is two statements from one clip: the window "lands a few percent small and grows with the home screen" (size composed with the home scale) and "the glyph goes ≈11 px past its final place and back over ≈190 ms" (position not composed). A rigid home view cannot do both. Track, on the iOS capture, the closing icon's glyph **and a neighbouring icon** per frame: if their offset is constant after the hand-over, iOS composes position too and the overshoot is in home coordinates; if not, the icon is outside the scaled view until the zoom ends. The `followIcon` family should be rebuilt only after this is known.

---

## D. Likely bugs still present

Ordered by how confident the reading of the code is. None was reproduced on the device in this audit.

**D-1. A closing flight cannot end before the home zoom has finished (certain from the code; impact to verify).** `followIcon` targets the rest rect scaled about its own center; `onIcon` requires the window within 0.6 px of the rest rect scaled about the **display** center by the current scale. For an icon d px from the display center these differ by (1 − s)·d, so the flight ends only when 1 − s < 0.6/d: for d = 800 px the home spring must be 99.4 % settled (its documented 99 % point is ≈630 ms), or the 1.2 s watchdog fires. Until then Nothing's `maybeOnEnd` has not run: the recents transition is not finished, `y8.e` treats taps as "during a close", the launch gate in `LauncherAnimExpoHook` stays armed. Meanwhile the landed icon sits on its rest slot while its neighbours are still up to (1 − s)·d inward. Check with `LauncherTrace`: time from release to `finishController`.

**D-2. `ClipIconView.update` never scales the floating view below 1 (certain; visual effect to verify).** Decompiled: `max = Math.max(1.0f, Math.min(rect.width()/min, rect.height()/min))`. `squareLaunchIcon` hands it a square of side `r.width()/(1 − 2·inset)`; when the flight rect is the visible icon scaled by s < 1 (the "lands a few percent small" design) the side is below the layout size, the view stays at scale 1 and is translated to the square's top-left. The icon content is then (1 − s) too large and off-center by about half of (1 − s)·236 px, cropped by the SF mask. A likely origin of the "few px off at the hand-over" that `LEAD_FADE` and `ON_ICON_PX` were added for.

**D-3. `end()` on an opening flight leaves a genie that a later transaction may re-apply (race).** `end()` → Nothing's `onUpdate()` → `dispatch` with `ending == false`, so the frame's transaction (scheduled on the next draw) carries the genie; `clearLeftovers` then clears with an immediate `apply()`. If no later frame sets that surface's radius (a launch ended by `cancel()` with nothing following), the deferred transaction lands last and the app stays clipped to the old shape. The code comment acknowledges the ordering and relies on "the next frame that sets the radius".

**D-4. Trail springs are outside `settled()` and `snap()` (certain).** `isSettled` checks the four `Row`s or `near(rect) && near(window)`; the trailing row's `trailW`/`trailCx` (response × up to 1.55) are in neither, and `snap()` does not snap them. For a dock icon the bottom row is still ≈1.5 % of the width difference short (≈12 px total on a 1080 px screen) when the flight ends, then the last frame drops the genie: a small pop, mostly hidden by the display's rounded corners.

**D-5. Rotated and non-uniformly scaled targets get the genie matrix (certain from the condition; impact to verify).** The genie branch treats any matrix that is not identity-scale as the flying window and replaces it with `setScale(sc, sc)` + translate in display coordinates. Affected: a landscape app closed while the launcher is portrait (rotation in the matrix), the swipe into Nothing's small-window mode (`mTargetTaskView != null`: `setRectToRect(…, FILL)` onto the task view rect, not onto the flight rect), any target whose coordinates need `RemoteAnimationCoordinateTransfer`.

**D-6. Icon layer and window are not frame-synchronised.** The window transform and the genie mask of the icon layer ride the launcher ViewRootImpl's next-draw transaction; the icon's pixels are a buffer of the `SurfaceControlViewHost`'s own ViewRootImpl. Nothing ties the two frames together (no `SurfaceSyncGroup`). When one of them misses a vsync the icon content and its mask are one frame apart.

**D-7. Split screen.** `createWindowAnimationToHome` returns one `RectFSpringAnim` per target with the same target rect. Both become flights; each takes `WindowVelocity`'s single "layer updated last"; each leash is laid out by the genie to cover the whole envelope from the full screen size, so the two halves are drawn over each other.

**D-8. Interrupting a launch pops the genie.** `putData` stores `SpringAnimRunner`'s own matrix and crop (the plain layout of the envelope). The screen showed the cover matrix plus the stretch. The first gesture frame clears the stretch and blends from the stored snapshot: the shape jumps from the genie to a rectangle, and the content's scale jumps with it.

**D-9. Non-adaptive and non-icon sources.** `visibleIcon` and the square layout apply to every flight when the SF genie is on; the square clip only to adaptive icons. Folder icons (launch from / return to a closed folder), legacy icons, widgets (`FloatingWidgetView` is not hooked at all, the start rect is still inset by 3.8 % per side, and the widget is drawn in the blurred launcher window), and the no-icon fallback rect are all treated as a 236/218 adaptive icon. `followIcon` also scales the fallback rect with the home screen.

**D-10. Predictive back / button close velocity dropped.** See 1.1: `start()`'s `PointF` is ignored.

**D-11. Fluid window without the transition blur.** No lift ⇒ `iconUnderGenie` false ⇒ Nothing draws the icon into the envelope rect, while the flight ends on the inset "visible icon" rect: the 8 % size snap that `6170932` fixed for the lifted case returns.

**D-12. Turnaround shape jump.** `setGenie(opening = true)` switches `update()` from the difference formula to the ratio formula in one frame; only the trailing row's width and center are carried over.

**D-13. More than three icons in flight** fall back to Nothing's drawing (same symptoms as D-11 plus blur).

**D-14. Stale hide after a `land()` timeout** (1.4): the queued launcher-side hide can apply after the layer was reused and shown.

**D-15. Thread safety.**
- `WindowVelocity`: `tracks` (`IdentityHashMap`), `values`, `recording` are touched from whatever thread calls `Transaction.setMatrix/setWindowCrop` during a gesture; no lock.
- `FluidWindowHook.undeformed`: plain static written on the main thread, read by `LaunchHandoff`'s hook on any thread; a concurrent `setMatrix` elsewhere records the wrong matrix.
- `setCornerRadius` hook → `applyGenie` else-branch mutates `stretched` / `setThisFrame` on the calling thread.
- `LaunchHandoff` is correctly locked; `handoffs` leaks an entry per cancelled blend.
- Everything else is main-thread by construction (Choreographer, `RectFSpringAnim`, view hooks, commit listeners on `mainExecutor`).

**D-16. Launcher restart mid-flight.** Lift layers and `stretched` die with the process; the stretch effect is on the transition leash, which the shell releases, so nothing should stay bent. Not verified for a recents animation whose leash outlives the launcher's death briefly.

**Not affected (checked):** PiP (`SwipePipToHomeAnimator` is a subclass, excluded), quick switch (no `RectFSpringAnim`; `release` is HOME only), notification launches (SystemUI). Three-button navigation uses the button-close path; the only open point there is `screen()`'s height (1.1).

---

## E. Performance hot spots (per frame, per flight, 120 Hz, main thread)

**Hook dispatch on framework methods**
- `SurfaceControl.Transaction.setMatrix` and `setWindowCrop` carry **two interceptors each** (`WindowVelocity`, `LaunchHandoff`), for every layer of every transaction in the launcher process, flight or not. `LaunchHandoff`'s take a lock, a `WeakHashMap` lookup and `Matrix.getValues` every time.
- `SurfaceProperties.setMatrix / setWindowCrop / setCornerRadius`: one interceptor each, for every surface, plus the two above underneath ⇒ a window matrix passes three interceptors.
- `FloatingIconView.update`: **three interceptors** (FWH, LWF, `LauncherBlurGate`), each copying the argument array.
- `SpringAnimation.start`, `SpringAnimRunner.getWindowAlpha`, `TaskViewSimulator.needAnimation`: one each.

**Reflection per frame**
- `step`: `endedFlags.all { getBoolean }` twice (6 reads), `targetRect.get` ×3–4, `startRect.get`, `currentRect.get`, `listeners.get`, 3 `setFloat`, `Method.invoke` per listener with a boxed `Float` and an argument array.
- Genie: `propsSurface.get` ×3, `propsOuter.get` + `outerTransaction.get`, `setStretch.invoke` with 10 boxed floats, twice per flight (window + icon).
- Icon: `isOpening`, `clipOf`, `adaptive`, `start`, `clipPath.set`, `radius.setFloat`, `pathOf.invoke`, `mode.getInt`.

**Allocations per frame**
- `running.toTypedArray()`, `list.toTypedArray()`, `rows()` arrays (2–3), `screen()` `RectF` (setMatrix hook, setWindowCrop hook, `onIcon`), `Rect` in the crop hook, 2–3 `RectF` in `followIcon`/`onIcon`/`visibleIcon`, a `RectF` and an args array in `squareLaunchIcon`, `arrayOf(genieMatrix)` etc. per proceed, `runCatching` results, `h.matrix.copyOf()` in the handoff, iterators from `lifts.values.any` and `targets.keys.firstOrNull()`.
- Stock, unchanged: `new SurfaceTransaction()` per runner per frame.

**Computation**
- 19 spring evaluations per flight per frame (16 row springs, 2 trail, 1 strain); cheap, but 12 of them exist only for two differences, and `strain` (retarget + evaluate + `hypot` + `atan2`) is dead.
- `followIcon` → `HomeScalePresenter.predict`: copies a spring and steps it in 4 ms increments up to the lead (≈30 evaluations) every frame, then retargets all 18 springs every frame the scale changed.
- `settleMillis` at each launch: up to 150 full evaluations of a throw-away flight.

**Rendering**
- Each lifted icon is a **full-window** translucent layer, redrawn by its own ViewRootImpl every frame (`fiv.draw` re-records the icon), plus `invalidateOutline` + `invalidate` on the clip view. Up to three such layers.
- The stretch effect puts the app layer and each icon layer through a runtime shader in SurfaceFlinger (GPU composition for those layers).
- Two ViewRootImpl traversals per frame instead of one.

A channel that writes one transaction per frame through cached handles, holds the icon as a small pre-rendered layer, and samples the simulator directly removes all the framework-method interceptors, almost all reflection in the frame, the per-frame view redraw and the full-screen layers.

---

## F. Dead code to delete in the rewrite

- FWH: `DEFORM`, `deforming`, `deform`, `deformed`, `deformLogged`, the DEFORM branch of the `setMatrix` hook; `genieCrop` (only its emptiness is read); unused parameters of `openParams`; the stale packing description at 696–704.
- WM: `strain`, `strainAngle`, `STRAIN_*`, `deformation()`.
- LWF: the non-fluid alpha curve and non-genie clip branch, `openAlpha` (with the non-fluid mode).
- LIL: `Lift.context`, `release`'s `hidden` parameter.
- `ReleaseSpring`, `LaunchHandoff`, `WindowVelocity` as modules.
- `LauncherAnimExpoHook.install` calls `LaunchHandoff.install` twice (harmless, guarded).
