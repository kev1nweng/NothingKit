# Audit 10 — home-screen side (icon scale / alpha, blur, wallpaper, tip)

Scope: `LauncherBlurGate.kt` (incl. `OneLayerBlur`), `HomePeek.kt`, `WallpaperZoomFollow.kt`,
`HomeScalePresenter.kt`, `WindowModeTip.kt`, `AppTransitionBlurHook.kt`, and their call sites in
`LauncherAnimExpoHook.kt` (`hookWorkspaceZoom`, `hookDepthSpring`, `hookSwipeRelease`) and
`FluidWindowHook.kt` (`followIcon` / `onIcon`). Read-only audit, 2026-12-06, against HEAD `de1afa4`.

Checked against the jadx output in `.local-research/nothing-launcher/sources`
(`BaseDepthControllerImpl`, `DepthController`, `LauncherDepthController`, `BackgroundAppState`,
`OverviewState`, `WorkspaceStateTransitionAnimation`, `MultiScalePropertyFactory`, `y8.l / y8.w / y8.j / y8.e`,
`AbsSwipeUpHandler`, `NTLauncher.setTipsViewState`, `quickstep/views/BlurUtils`). Nothing was run on
the device: every "likely bug" below is from reading code and is marked with my confidence.

Evidence legend for numbers: **iOS** = decompiled iOS 26.1 constant (`01-ios26-spec.md`);
**NT** = Nothing constant verified in the decompiled launcher; **fit** = fitted to a capture;
**meas** = measured on device (per commit message / comment); **feel** = tuned by feel;
**arb** = arbitrary / no stated basis; **derived** = follows mathematically from other numbers (I re-derived it).

Verdict legend: **KEEP** (a Nothing contract), **MOVE→X** (into channel X), **REPLACE** (by the
named mechanism), **DROP** (root cause disappears), **RE-MEASURE**.

---

## 0. Headline findings

1. **The one-layer blur is the single largest source of patches on the home side.** It inverts
   the default ("everything drawn in the launcher window is blurred unless excluded"), and every
   exclusion is a heuristic: arrange states, folder depth 0.5, `recentsShown` by view alpha, tip
   visibility, `holdsOneLayer`, `homeRelease` + 2 s timeout, the never-removed pre-draw, the
   `setBaseSurfaceOverride` interception, the 150 ms verdict debounce, the tip's 400 ms start
   delay, and all of `LaunchIconLift`'s blur-driven on/off. Its only visual benefit over AOSP's
   design (wallpaper blurred behind the window + `RenderEffect` on workspace / hotseat) is that
   icons get the *same kernel* as the wallpaper — which matters only with `ksu-rackdefocus`
   installed. See §1.1 for alternatives and a recommendation (latch the mode per phase, at moments
   when the app window covers the screen; never swap while blur is visible).
2. **Blur radius should be its own channel, not a function of Nothing's depth.** `mapDepthToBlur`
   currently carries five rewrites keyed on `falling`, `depthTweened`, `iconsHiddenAtRelease`,
   `applyingFromOverview`, `applyingArrange`. With the fluid window the depth runs an underdamped
   spring (ζ 0.776), which breaks the monotonic assumption behind `falling` (§D-4).
3. **Nothing hides the home screen through 7 distinct writers** (listed in §1.4); `HomePeek`
   overrides all of them on every pre-draw. Nothing itself already has an "do not hide home in
   BACKGROUND_APP" switch (`y8.e.v()`), used in three state getters — intercepting those getters is
   cleaner than rewriting each frame. One writer (`onMotionPauseDetected → y8.l.e()`) is not
   covered by the existing `updateContainerContentAlpha` hook, and one hidden element (the page
   indicator) is not restored by `HomePeek` at all.
4. **The home-scale "spring + exponential tail" hybrid is reproducible by one overdamped spring**
   (response 0.48 s, ζ 1.12: 55 % at 153 ms, 95 % at 433 ms, tail rate exactly 8 /s) — same shape
   within ≈2 %, one closed form, exact retarget and prediction, no `Tail` state machine (§1.3).
5. **iOS's in-app home values are only partly implemented.** Scale 0.88: yes. Opacity 0.95: only on
   the launch path, not under a swipe (1.0 there). Dimming 0.5 / 0.25: not implemented at all.
   Switcher scale 0.95 is applied while the icons are fading to 0, so it is nearly invisible.
   Wallpaper zoom is forced to 0 for *every* caller in the process, including the widget picker,
   folders, the drawer and overview.
6. **Three independent toggles (blur / expo / fluid) share global state**, so fluid-window
   behaviour silently depends on the blur feature (`LaunchIconLift.install` and the "icon stays
   opaque" rule live inside `OneLayerBlur`'s init).
7. **Leaks / stuck states**: `HomeScalePresenter.presented` is a `WeakHashMap` whose values hold
   their keys strongly (never collected); `HomePeek` has no cancel path; a hold that never ends
   pins the home screen's scale for every other scale index (folder, widget picker, unfold).

---

## 1. Item-by-item table

### 1.1 `LauncherBlurGate.kt` / `OneLayerBlur`

| Item (file:line) | What it does | Why it exists | Number evidence | Reasoning correct? | Director verdict |
|---|---|---|---|---|---|
| `BLUR_GATE` hook → false (`:127-128`) | Opens Nothing's constant blur gate `q9.a.c()` | Nothing compiles blur off (`ed6c6f2`) | — | Yes: `applyDepthAndBlur` checks `!q9.a.c() && supportsBlursOnWindows()` | **KEEP** (contract) |
| Deoptimize every method of `BaseDepthControllerImpl`, `LauncherDepthController`, **`QuickstepLauncher`** (`:131-133`) | Stops inlining of the gate / `shouldBlur` | dexopt inlines small getters | — | Needed for the gate's callers only; deoptimizing all of `QuickstepLauncher` (hundreds of methods) is heavy-handed | **REPLACE** by `DexEnv.callersOf(gate)` + `ctx.deoptimizeCallers`, as CLAUDE.md prescribes |
| `shouldBlur` hook (`:155-158`) | Blur only for transitions, or for the drawer while in the drawer | Two features share one gate | — | Yes. Note `shouldBlur()` is also false when `mCrossWindowBlursEnabled` is false (thermal ≥ 3) or the scrim is opaque | **MOVE→Blur** (channel input `blurAvailable`) |
| `drawerCheck` / `stableOf` / `statesOf` (`:143-153`) | Reads state / target / stable state by reflection per apply | Phase inferred from the state manager | — | Correct but it is exactly "phase inferred from side signals" | **DROP** (Director phase) |
| `FULL_BLUR_DEPTH = 0.7` (`:38`) | Depth that maps to full blur outside the drawer | AOSP maps 0–0.3; blur saturated in the first part of the transition | **NT** (BACKGROUND_APP / OVERVIEW depth 0.7 verified) | Yes | **DROP** if Blur owns the radius; else KEEP |
| `CLEAR_BY_DEPTH = 0.35` (`:41`, used `:254`) | Falling depth clears blur by half depth | "AOSP-style" early clear (`ea087af`) | **arb** (analogy with `ScalingWorkspaceRevealAnim`) | Dead whenever `LAUNCHER_ANIM_EXPO` is installed (`depthTweened`); only a fallback path | **DROP** |
| `depthTweened` (`:44`, set `LauncherAnimExpoHook:627`) | Tells the gate the depth runs our curve | Cross-module flag | — | Set **before** the hook is installed; if `ctx.module.hook` throws, the flag is wrong. Also a build-time fact stored as a runtime global | **DROP** |
| `iconsHiddenAtRelease` (`:47`, set `LauncherAnimExpoHook:838`, `< 0.5f`) | Blur clears on the icons' crossfade instead of the depth | Depth's easeOutExpo cleared blur before icons showed (`cfcc8cc`) | 0.5 threshold **arb** | Logic right for its case, but the flag is only written at a HOME release and never reset, so it is stale for every later fall (§D-4) | **DROP** (HomeAlpha and Blur both read the phase) |
| `lastDepth` / `falling` / `fallStart` / `fallFrom` (`:50-59`, `:240-246`) | Detects "going home" from depth samples | No phase information | — | Assumes a monotonic depth. With the fluid window the depth is an underdamped spring: it overshoots 0.7 on every launch (→ a "fall") | **DROP** |
| Smoothstep clear over `CROSSFADE_PART × DURATION_MS` = 350 ms (`:247-252`) | Blur as a function of *time since the fall started* | See `cfcc8cc`; capped by "Nothing's spring stops ≈350 ms in" | **feel**, bounded by a **meas** constraint | Mixes clocks (`uptimeMillis` here, frame time elsewhere); the 350 ms cap is an artefact of blur being derived from Nothing's spring | **REPLACE**: Blur spring (iOS 0.776 / 0.574) retargeted by phase |
| `applyingFromOverview` → clear over the whole fall (`:210`, `:254`) | Overview → home is a ≈180 ms linear tween | `cba4b7f` | 180 ms **meas** | Yes | **DROP** (phase `Overview→Home` gives the target) |
| `ARRANGE_STATES` + `ARRANGE_DEPTH 0.15` (`:90-101`, `:235-238`) | Arranging states get only blur above their own depth | Dragging an icon blurred home (`b6785c6`); zeroing flashed sharp (`c21d55f`) | **NT** (SpringLoaded / EditMode 0.15, Hint 0.05 verified) | Partly: folder states use the same branch, so an open folder (depth 0.5) gets (0.5−0.15)/0.55 = **64 % wallpaper blur** with sharp icons. Looks unintended (see §D-9) | **REPLACE**: phases Arranging / Folder have blur target 0; leftover blur decays on the Blur spring |
| `FOLDER_STATES` + `FOLDER_DEPTH 0.5` (`:108-109`, `:212-213`) | Folder's own depth is not a "leftover" | Open folder got blurred by the one layer (`a35e09f`) | **NT** (`rd.b.getDepthUnchecked` = 0.5 verified) | Fixes the symptom for the one-layer switch only; launching *from* a folder still crosses 0.5 mid-launch (§D-8) | **DROP** |
| `clearNow` + `finishController(false)` hook (`:183-200`) | Immediate transaction: radius 0 before the shell raises the app | Blurred app for one frame ending a reversed close (`f1e0902`) | — | Yes. Side effect: `mCurrentBlur` stays > 0 while the surface is at 0 (controller state desync; harmless because the launcher stops) | **KEEP** as a Contract action: `Blur.commitZeroNow()` on `RecentsAnimFinish(toApp)` |
| `clearNow` in the `finally` of every apply (`:223-227`) | Same, whenever blur reaches 0 | Same | — | Applies outside `SurfaceTransactionApplier`, i.e. possibly **before** the frame whose content matches (icons still drawn for blur). Needed only when the launcher draws no more frames | **REPLACE**: only on the contract event above |
| `applyDepthAndBlur` intercept (`:201-229`) | Decides one-layer on / off per depth change, sets dynamic-scope flags for the static `mapDepthToBlur` | `mapDepthToBlur` is static and has no controller | — | Works, but mode decisions happen only when the depth moves — hence the extra pre-draw watcher | **MOVE→Blur** |
| `shouldBlurWorkspace` hook (`:260-263`) | Icons get `RenderEffect` in every non-arrange state unless the one layer is on | AOSP's default returns `target == ALL_APPS` only | — | Verified against `LauncherState.shouldBlurWorkspace` and `LauncherDepthController.blurWorkspaceDepthTargets` (reads `mCurrentBlur`) | **MOVE→Blur** (mode output) |
| **One-layer construction** (`:275-515`): empty anchor child of the window surface at `Int.MAX_VALUE`, set as `mBaseSurfaceOverride`, so AOSP's "Overview Blur" surface sits just under it and blurs window buffer + wallpaper | Icons and wallpaper blurred "as one picture" (`4d33093`); later justified by RackDefocus's look (`e20ac5d`) | — | Matches `setupBlurSurface` (verified: blur surface is reparented to `mBaseSurface`, relative layer `override − 1`, and `mBaseSurface` radius set to 0). Every toggle makes AOSP **create or remove** the "Overview Blur" surface | See the comparison below |
| `setBaseSurfaceOverride(null)` interception (`:296-300`) | Keeps our anchor when overview's live-tile code clears the override | `quickstep/views/BlurUtils.updateBlurLayer` calls it with the top task leash or null (verified) | — | Yes for null. When AOSP sets its *own* leash, ours is replaced and `active` stays true until the next `update()` (§D-11) | **DROP** with the override trick, or KEEP if one-layer survives |
| `call(…, layer == null)` (`:481-493`) | Removing the override goes with the next frame | Sharp icons for one frame (`2ce6fe3`) | — | Verified: `z11 = old != null && new == null && !z10` → immediate apply; passing true avoids it | **KEEP** only if one-layer survives |
| `anchorFor` by `base.toString()` (`:496-514`), `stale` | Re-creates the anchor when ViewRootImpl swaps its layer | `7c0523f` | — | Fragile (identity by name string); the old anchor is released only on the next ON | **REPLACE**: listen to `setBaseSurface` (DepthController already calls it on every surface change) |
| `recentsShown` = `visibility == VISIBLE && alpha > 0` or tip visible (`:434-443`) | Leave the one layer when cards or the tip show | Cards / tip are drawn in the same window | — | Heuristic; a human-speed swipe keeps RecentsView at alpha > 0 during the close (`dc1bd37`), hence `homeRelease` | **DROP** (mode from phase) |
| `tipShown` via `getIdentifier("overview_tip")` (`:453-463`) | Same for the tip | Tip was blurred | — | Duplicates `NTLauncher.mOverviewTip`, which `WindowModeTip` already reads | **DROP** |
| `watch()` — pre-draw listener on the decor view, **never removed** (`:471-479`) | Catches cards showing without a depth change (quick switch) | Mode decisions are otherwise depth-driven | — | Correct patch for the inference gap; the static `watched` also pins the last decor view (activity) | **DROP** |
| `HomePeek.holdsOneLayer` / `homeReleaseDone()` use (`:393-395`) | Keeps the one layer while icons are shown / fading, and through a home release | Mode swap flashed (`e20ac5d`, `dc1bd37`) | — | Right idea (never swap while visible), implemented as a flag pair across two objects | **REPLACE**: Blur mode latch (below) |
| `crossfadeLaunchIcon` (`:315-355`): `openAlpha = 0` on `getFloatingIconView`, alpha `1 − openAlpha`, fluid → alpha 1, `lift()` per `update` | The floating icon is under the one layer | `ce0382e`, `a4cbb26`, `6170932` | — | These are **IconLayer** rules living in the blur object: with `APP_TRANSITION_BLUR` off the fluid window loses the lift (so the genie on the icon) and the "icon stays opaque" rule | **MOVE→IconLayer**, unconditional on blur |
| `lift()` → `LaunchIconLift.follow / stop` by `active` (`:361-365`) | Lifts only while the one layer is on | — | — | Leaving the one layer mid-flight drops the icon's layer and its genie mask (`dc1bd37`) | **MOVE→IconLayer**: lift for the whole flight, independent of blur mode |

**One-layer blur vs alternatives.**

| Option | What it is | Launcher-window content that must be excluded | Kernel match icons ↔ wallpaper | Cost | Notes |
|---|---|---|---|---|---|
| A. Current one-layer | Blur layer above the window buffer | Everything: flying icon (→ `LaunchIconLift`), folder, cards, tip, drawer, drag layer, popups | Exact (SF blurs the composite) | 1 SF blur; surface create / remove per toggle; up to 3 full-window icon layers | The exclusion list is open-ended |
| B. AOSP default: `setBackgroundBlurRadius` on the window + `RenderEffect` on depth-blur targets | Wallpaper blurred by SF, workspace / hotseat by HWUI | None — only the targets blur | Same kernel only without RackDefocus. Mathematically blur(icons over wall) ≠ blur(icons) over blur(wall), but the difference is a second-order edge term | 1 SF blur + 1 HWUI blur on the launcher's RenderThread, re-rendered per radius change | What the drawer / overview already use |
| C. Dedicated blur layer between wallpaper and window | Wallpaper only | — | n/a (icons sharp) | 1 SF blur | Not iOS-like: iOS blurs the icons |
| D. Cross-fade A ↔ B instead of swapping | Both for a few frames | as A during the fade | — | 2 blurs during the fade | Needs a per-layer blur alpha; whether SF's layer alpha fades a `backgroundBlurRadius` on this build is **unverified** |
| E. **Latch the mode per phase at covered moments** | A for phases where nothing else in the window is visible, B otherwise; switch only when radius is 0 or the app window covers the screen | Flying icon only (already lifted for the genie) | Exact in A phases | as A or B | Recommended |

What others do: iOS blurs the whole home-screen layer (icons + wallpaper) with one material and
draws the transitioning icon above it — i.e. option A *with the flying icon in its own layer*.
ColorOS draws icons in their own `SurfaceControl` (`IconLayerUpdater`, `IconSurfaceSession`,
`04-coloros-oxygenos.md`). Nothing's own `FloatingIconSurface` (`a9.c`) is the same idea, compiled
off. So lifting the flying icon is industry practice and should be kept **as an IconLayer feature**;
what is not justified is letting blur heuristics switch it on and off.

Recommendation (E): the Blur channel has `mode ∈ {NONE, ONE_LAYER, PER_VIEW}` chosen from the
phase and *latched while radius > 0 and home is visible*:

- `Launching` from Home, `ReturningHome` by button: ONE_LAYER (nothing else is in the window).
- `GestureStart` from InApp: the app window covers the screen, so a switch is invisible — pick
  PER_VIEW for the whole gesture and its release. Cards and the tip are then never blurred, so
  `recentsShown`, `tipShown`, `holdsOneLayer`, `homeRelease`, the pre-draw watcher, the tip's
  start delay and the blur half of the 150 ms debounce all disappear. Cost: with RackDefocus
  installed, icons under a swipe get a Gaussian while the wallpaper gets RackDefocus — the look
  `e20ac5d` rejected. If that is unacceptable, keep ONE_LAYER under the gesture and switch only
  when HomeAlpha has reached 0 (an explicit rule in one place, replacing the flag pair).
- `Drawer`, `Arranging`, `Folder`, `Overview`: PER_VIEW (as today).
- Blur unavailable (thermal, reduce transparency): NONE — today the one-layer machinery and the
  icon lift still run with radius 0.

Also keep both surfaces alive instead of letting AOSP create / remove "Overview Blur" on each
toggle (a SurfaceFlinger layer creation on the main thread at transition start).

### 1.2 `HomePeek.kt`

| Item (file:line) | What it does | Why it exists | Number evidence | Reasoning correct? | Director verdict |
|---|---|---|---|---|---|
| Pre-draw `step()` writes alpha / visibility / translationY / per-page container alpha every frame (`:88-91`, `:196-234`) | Overrides Nothing's hides during a gesture | "Rather than chase each writer" (`edf4d0d`) | — | Works for workspace + hotseat; **misses the page indicator** (hidden by visible-element bit 32, a separate view); scans every page's children with a `simpleName` string compare per frame; leaves view state inconsistent for Nothing's readers between frames (`y8.l.e()` early-outs on alpha == 0, `y8.l.g` picks its start from the live alpha) | **REPLACE**: intercept at the source (§1.4) + HomeAlpha channel; keep a cheap assertion that logs when it has to correct |
| `FADE_MS = 250`, smoothstep of a linear phase (`:28`, `:202-203`) | Fade for a verdict change | 180 ms linear "read as a flash" → 320 → 250 (`53e20ff`, `e20ac5d`) | **feel** (three values in two days) | A reversal mid-fade flips the slope instantly (C0 only) | **REPLACE**: iOS opacity spring 1.0 / 0.23 (95 % ≈ 175 ms), retargeted with velocity |
| `AWAY_SETTLE_MS = 150` (`:145`, `:181-186`) | "Away" verdicts act after 150 ms; "home" at once | Verdicts flipped within frames near a threshold (`dc1bd37`) | **meas** from one observation ("cards attached for ≈120 ms") | Root cause verified: `updateWindowModeProgress` compares `mCurrentShift` to a bare threshold (no hysteresis) and only while the finger is slower than the fling threshold; `attached` comes from motion pause. A time debounce delays every legitimate verdict by 150 ms | **REPLACE**: hysteresis on the input (shift ± δ; iOS uses 10 pt) in the Director's `VerdictChanged`, plus retargetable springs (a short flip then moves alpha by a few %). **RE-MEASURE** whether any time debounce is still needed once blur mode no longer follows the verdict |
| `attached` from `onAttachedToWindowStateUpdated` (`:94-102`) | Recents verdict | Authoritative event | — | Verified: the method only stores `mIsAttachedToWindow`; safe to hook | **KEEP** as a Director event |
| `setTip` (`:131-135`) | Tip verdict | — | — | Fed from `setTipsViewState`, called only on change (`setWindowModeTipsState` dedups) — `launcher-director.md` §1.2 says "recomputed on every move"; the recompute is in `updateWindowModeProgress`, the call is not repeated | **KEEP** as a Director event |
| `holdsOneLayer`, `homeRelease`, `HOME_RELEASE_MAX_MS = 2000`, `homeReleaseDone` (`:52-72`, `:148`) | Keep the one layer through fades and the close | `e20ac5d`, `dc1bd37` | 2000 **arb** | Flag + timeout fallback = no authoritative end | **DROP** |
| `outInMs()` (`:75-81`) | Tells the tip how long until icons are out | Tip must not appear on the one layer | **derived** (150 + 250) | Makes the tip appear ≥ 400 ms late (§D-12) | **DROP** with mode E / PER_VIEW under gestures |
| `outFramed` extra frame (`:179`, `:207-210`) | One more frame so the pre-draw watcher can leave the one layer | Listener-order artefact | — | — | **DROP** |
| `begin()` (`:106-128`): `cancelFade`, `follow(AWAY_SCALE)`, `shown = min alpha` | Starts the override | — | — | Hooked **before** `onGestureStarted` proceeds; relies on BACKGROUND_APP already applied so alpha is 0 and the scale spring snaps (hidden-view rule). Also runs for quick switch (§D-13) | **MOVE→Director** (`GestureStart`) |
| `AWAY_SCALE = 0.95` (`:250`) | Sentinel "any target < 1" passed through `follow()` | API reuse | **arb** | Value is never used as a scale | **DROP** |
| `release()` (`:158-177`) | HOME: stop, `homeRelease`, `restForLanding`; else fade out then stop | — | — | No path for a gesture that never reaches `animateToProgressInternal` (§D-5) | **MOVE→Director** (`GestureRelease`, plus `RecentsAnimFinish` / cancel) |
| Target alpha 1 under a swipe | Icons fully opaque | — | — | iOS in-app opacity is 0.95, and the launch path already uses 0.95 (`IOS_HOME_ALPHA`): inconsistent | **MOVE→HomeAlpha**: 0.95 in every in-app phase |

### 1.3 `HomeScalePresenter.kt` and `WallpaperZoomFollow.kt`

| Item (file:line) | What it does | Why it exists | Number evidence | Reasoning correct? | Director verdict |
|---|---|---|---|---|---|
| `MultiScalePropertyFactory.apply` hook + deopt of `setValue` (`Presenter:254-272`) | Records the aggregated state scale; single writer of the drawn scale | Two writers alternated on index 2 every frame (`a4e52a1`) | — | Verified: indices in use are 1 (unfold), 2 (state, `y8.l`, `ScalingWorkspaceRevealAnim`), 3 (`WorkspaceRevealAnim`), 4 (widget picker), 5 (folder spring); `apply` gets the bounded product. Note `MultiScaleProperty.get()` returns **`view.getScaleX()`**, so any animator that reads its start value gets our spring's value | **KEEP** as the HomeScale executor's input tap |
| State tracking spring `RESPONSE 0.1`, ζ 1 (`:38-39`) | Low-passes every state write (lag 2/ω ≈ 32 ms, **derived** ✓) | Smooth hand-overs between writers | **feel** | It filters *all* state scale motion at all times (hint drag, spring-loaded, edit mode, overview, unfold, folder), changing curves nobody asked to change | **REPLACE**: outside Director phases pass the state through unfiltered; at a hand-over add a residual `offset = channel − state` that decays to 0 on a spring (C1, Nothing's curve preserved) |
| "Between frames the view carries the target" (`:28-31`, `hold` `:236`, `release` `:250`, apply hook `:268`) | Lets Nothing read a rest scale right after a change | The landing rect is read from the icon view | — | Only true until the next pre-draw: after `onPreDraw` the view carries the spring value. It is a time-of-read hack | **DROP** with `restForLanding` (below) |
| Hidden-view snap `alpha == 0 \|\| !isShown` (`:120-122`) | No animation while invisible | Avoids a visible zoom-out at gesture start | — | Correct, and load-bearing: it depends on pre-draw listener order vs `HomePeek` | **MOVE→HomeScale** rule "snap while HomeAlpha == 0" |
| `Tail`, `TAIL_SWITCH 8`, `TAIL_RATE 8`, `TAIL_RAMP 0.06`, `TAIL_EPSILON 3e-4` (`:50-76`) | Hands the spring over to an exponential decay | Owner asked for an "outExpo settle"; ζ 0.88 crosses the target with finite speed ("near-linear stop") (`1617000`, `9866d76`) | **feel** (two versions in one day: 6.9→16 /s, then 8 / 8). I re-derived the claims: hand-over at 153 ms / 53 %, 95 % at 433 ms, 99 % at 634 ms ✓; settles (3e-4) at ≈ 0.81 s | C1 only (acceleration jumps at the hand-over). `TAIL_RAMP` is vestigial now that switch = rate. Needs a stepping loop to predict | **REPLACE** by one overdamped spring: poles 8 /s and 21.4 /s ⇒ response 0.48 s, ζ 1.12 gives 55 % at 153 ms, 95 % at 433 ms and an exact e^(−8t) tail. `Spring.evaluate` already implements ζ > 1. One curve family, C∞, closed-form `predict` |
| `EPSILON 1e-4` (`:41`) | Settle threshold | — | **derived** (sub-pixel) | Fine | KEEP |
| `predict()` 4 ms stepping (`:189-208`) | Where the scale will be, for `followIcon` | Tail hand-over has no closed form | — | Correct but allocates (`copy`, `Pair`) each frame | **DROP** with the single spring |
| Pivot save / restore (`:102-104`, `:166-173`, `:227-234`) | Scale about the display centre | Icons must zoom about the same point as the window's landing maths | — | Pivot is computed once per follow from layout positions; stale if layout changes while held. AOSP's `setWorkspaceProperty` also calls `setPivotToScaleWithSelf(hotseat)` on every state apply — currently equivalent (it copies the workspace's pivot), but pivot ownership is shared | **MOVE→HomeScale**: set once per phase, recompute on layout change |
| `onSettled` posted callback (`:157`) | Ends following when home | — | — | OK | **DROP** (phase end is a Director condition) |
| `WeakHashMap<View, Presented>` (`:176`) | Per-view state | — | — | **Leak**: `Presented.view` references the key (§D-1) | Fix regardless |
| `setWallpaperZoomOut` hook, forced 0 with the fluid window (`Follow:121-135`) | No wallpaper zoom | iOS doesn't zoom the wallpaper in app; "always" because it jumped when following ended (`f10fd01`, comment) | iOS in-app wallpaper scale 1.0 **iOS** | Hooks `WallpaperManager` for the whole process: also zeroes the widget picker's zoom (`QuickstepWidgetPickerActivity`), the folder zoom (`mWallpaperZoomOnly`), drawer and overview, and feeds their values to `onZoom`. Still sends a binder call per depth frame with an unchanged 0 | **MOVE→Blur** (owns wallpaper zoom): 0 in app phases, pass-through for drawer / folder / picker; skip the call when unchanged; hook `BaseDepthControllerImpl` rather than `WallpaperManager` |
| iOS switcher wallpaper 1.1 | Not implemented | — | **iOS** | Android can only zoom *out* from the home scale (1.1 → 1.0 here), so iOS's zoom-in is not reachable without lowering the home baseline for everyone | Decide; default: none |
| `IOS_ICON_SCALE 0.88`, `IOS_SWITCHER_SCALE 0.95`, `IOS_RESPONSE 0.7`, `IOS_DAMPING 0.88` (`:66-77`) | iOS targets and spring | `e583eec` | **iOS**; "95 % ≈ 433 ms" **derived** ✓ | Correct values. 0.95 is applied while the icons fade to 0, so at most ≈2 % of scale is ever seen | 0.88 + spring: **KEEP** as HomeScale constants. 0.95: **DROP** unless home stays visible behind the cards (product decision) |
| `HOME_RESPONSE 0.58` (`:84`) | Faster start for the tail hybrid | `9866d76` | **feel** / derived to keep 95 % at 433 ms | — | **REPLACE** (single spring above) — or iOS's 0.70 / 0.88 verbatim if "iOS exact" wins over "expo settle"; pick one |
| `setSwitcher` (`:355-360`) | Retargets to 0.95 on a verdict | — | — | See above | **DROP** |
| `restForLanding` (`:198-211`), `landing` flag | Puts the view at scale 1 so Nothing reads the icon's rest rect | The window's landing rect comes from the icon view (`edf4d0d`) | — | Mutating a view so a later getter reads a convenient value. `landing` is dead in the iOS branch | **REPLACE**: Window channel computes rest = centre + (drawn − centre) / HomeScale (the inverse of what `onIcon` already does) |
| `onZoom` iOS branch: `zoomedOut`, `peakZoom`, `FALL_START 0.1`, `goHome` (`:239-266`, `:285-295`) | Detects "overview → home" and "launcher stopped" from the zoom | State changes that skip Nothing's zoom (`de1afa4`, `cd66577`) | 0.1 **arb** | Verified `setActivityStarted(false)` → `resetWallpaperZoomOut()` → zoom 0, so "launcher stop" does look like "home"; hence the `!HomePeek.active` guard | **DROP** (`StateChange`, `LauncherStop` events) |
| `onDragStart` hook → `end()` (`:138-149`) | A state drag takes the scale back | Depth can't tell a swipe up from home (`c21d55f`) | — | Correct event, used as a patch | **MOVE→Director** (`StateChange` / drag start) |
| Legacy branch: `ICON_DEPTH 2`, `HOME_STRETCH 1.3`, `startHome`, `HANDOFF_MIN_ZOOM 0.02`, `scaleFor`, `minScale / maxScale` (`:45-51`, `:98-118`, `:159-237`, `:267-282`) | Non-fluid zoom following the depth | `4d33093`, `6cd5e2e`, `53e20ff` | **feel** / **arb**; wallpaper scale maths **NT**/AOSP | Coherent on its own, but it is a second implementation | **DROP** if `launcher-director.md` Q1 is accepted |
| `iconScale()` / `iconScaleAt()` via `targets.keys.firstOrNull()` (`:348-352`) | Scale for the window's landing | — | — | `HashMap` order: may return a stale view (§D-2) | **MOVE→HomeScale** (one value, not per view) |

### 1.4 Nothing's writers of home visibility (verified list)

| # | Writer | Writes | When | Covered today by |
|---|---|---|---|---|
| W1 | `WorkspaceStateTransitionAnimation.setWorkspaceProperty` | workspace `VIEW_ALPHA`, hotseat `setViewAlpha` (→ INVISIBLE at 0) from visible-element bit 1; **skipped when `y8.e.v()` and state == BACKGROUND_APP** | every state apply | pre-draw rewrite |
| W2 | same → `applyChildState` | each page's `getShortcutsAndWidgets()` alpha from `PageAlphaProvider` (0 in OVERVIEW / BACKGROUND_APP, default when `y8.e.v()`) | every state apply | pre-draw rewrite |
| W3 | same | workspace translation X / Y, hotseat translationY, **page indicator alpha (bit 32) and translationY**, state scale on index 2 (`OverviewState`: task width / cell width ≈ 0.72; 1 when `y8.e.v()`) | every state apply | translationY only; page indicator **not** restored; scale via presenter hold |
| W4 | `y8.l.e()` | workspace + hotseat alpha 0, cancels fade springs | `updateContainerContentAlpha` (every `updateDisplacement` past the tip shift) **and** `MotionPauseDetector.onMotionPauseDetected` | first caller hooked in `WindowModeTip`; second only by the pre-draw rewrite |
| W5 | `y8.l.g(open)` → `y8.w.c` | sets alpha to the start value at once, springs to 0.5 / 1, hardware layer while running | launch, going home | `fade` hook (`hookWorkspaceZoom`) |
| W6 | `y8.l.f()` (resetViews) | alpha 1, index-2 scale 1, cancels springs, `depthController.setState(state)`; no-op in BACKGROUND_APP | end of a launch (`y8.e.c0 → f0`) | nothing (pre-draw only if a gesture is active) |
| W7 | `y8.l.h()` | atomic BACKGROUND_APP → NORMAL, duration 0 (W1–W3 with NORMAL values: alpha 1 at once), then `g(false)` which fades from 0.5 because alpha is 1 | release home | `alphaAtRelease` write-back |
| W8 | AOSP `WorkspaceRevealAnim` / `ScalingWorkspaceRevealAnim` | alpha + index 2 / 3 | when `y8.e.K()` is false | not checked |

`y8.e.v()` is true in states OPEN, REVERSE_OPEN, MULTI_OPEN: Nothing's own "home stays as it is
under BACKGROUND_APP" mode, read by `BackgroundAppState.getWorkspacePageAlphaProvider`,
`getWorkspaceScaleAndTranslation` and the W1 skip.

Intercepting at the source is cleaner, and smaller than it looks:

- Hook the three unobfuscated `BackgroundAppState` getters (`getVisibleElements` keeps bits 1 and
  32; page alpha → default; scale / translation → identity) while the Director owns home. That
  removes W1–W3 and the page-indicator gap in one place, the same way Nothing does for launches.
- Hook `y8.l.e()` itself (one choke point for both callers) instead of
  `updateContainerContentAlpha`; make it report `VerdictChanged` and write nothing.
- `y8.w.c` (already found by `DexQueries.ZOOM`): skip, report target as input. `y8.l.f()`: keep
  only its `depthController.setState` part.
- Keep a debug assertion in the frame loop ("HomeAlpha had to correct view X") so a new writer
  after an OS update fails loudly instead of silently flickering.

### 1.5 `WindowModeTip.kt`

| Item (file:line) | What it does | Why it exists | Number evidence | Reasoning correct? | Director verdict |
|---|---|---|---|---|---|
| `updateContainerContentAlpha` hook (`:50-53`) | `y8.l.e()` only with the finger down and the tip shown, never with HomePeek | Icons vanished during a release (`ce6d7b5`) | — | Verified (`mCurrentShift.value >= mWindowModeTipShowShift` runs on every displacement, including release animation). Misses the motion-pause caller | **REPLACE**: hook `y8.l.e()` (§1.4) |
| `dragging` from `onGestureStarted` / `onGestureEnded` (`:54-63`) | Finger-down flag | — | — | Third install of hooks on the same two methods | **DROP** (Director phase `Dragging`) |
| `setTipsViewState` hook (`:67-84`) | Replaces the visibility toggle by a fly-in / out; forwards to `HomePeek.setTip` | Tip popped (`ce6d7b5`) | — | Verified: bit 1 = shown, bit 2 = activated (haptic). The hook proceeds first, so `setActivated` is kept | **MOVE→Tip** channel; event to Director |
| `IN_MS 450`, `OUT_MS 300`, `FLY 0.8`, `SCALE_FROM 0.9`, beziers (0.16, 1, 0.3, 1) / (0.4, 0, 1, 1) (`:26-34`) | Fly-in / out shape | — | all **feel** / **arb** | A `ValueAnimator` (honours animator scale; the rest of the home side does not) restarted on each flip | **REPLACE**: one spring on `shown` (system spring 1.0 / 0.336), retargeted; **RE-MEASURE** distance and scale |
| `startDelay = HomePeek.outInMs()` (`:77`) | Tip waits until icons are out | Tip would be on the one layer | **derived** | Up to 400 ms late; the "activated" state (release → small window) can be reached before the tip is visible | **DROP** with PER_VIEW under gestures |
| `apply(tip, 1f)` after hide (`:110`) | Restores Nothing's own view state | Defensive | — | OK | KEEP |

### 1.6 Call sites in `LauncherAnimExpoHook.kt` / `FluidWindowHook.kt`

| Item (file:line) | What it does | Why it exists | Number evidence | Reasoning correct? | Director verdict |
|---|---|---|---|---|---|
| `fade` hook: `alphaAtRelease` write-back, `Slot(fade, HomeKind.FADE)` (`Expo:592-601`) | Fades from the alpha at release, not from 0.5 | W7 (`ce6d7b5`, `edf4d0d`) | — | Verified against `y8.l.h` / `g` | **DROP** (HomeAlpha never lets W7 land) |
| `scale` hook: cancel Nothing's spring, `WallpaperZoomFollow.follow(view, target)` (`:607-618`) | Nothing's zoom call becomes a "toward 0.95 / toward 1" signal | `a4e52a1` | — | Uses Nothing's target only as a boolean | **MOVE→Director** (`LaunchStart` / `ReturningHome`) |
| `hookDepthSpring`: `Slot(background, HomeKind.DEPTH)` (`:624-632`) | Drives `y8.j` on our curve | `4d33093` | — | Blur and (legacy) zoom ride on Nothing's spring object, so they stop when it stops (the 350 ms cap) | **REPLACE**: skip `y8.j.c`, Blur channel writes |
| `HomeKind.FADE 1.0 / 0.23`, `DEPTH 0.776 / 0.574`, × `FluidWindowHook.SPEED 0.8` (`:321-324`, `:330-332`) | iOS opacity and blur springs, sped up | `f10fd01` | values **iOS**; 0.8 **feel** ("felt slow and soft here") | The 0.8 is applied to these but **not** to the home scale spring (0.70 / 0.58), so home channels run on different time bases | One global speed factor in the Director, applied to all or none; **RE-MEASURE** |
| `IOS_HOME_ALPHA 0.95` (`:226`, `:736`) | Fade target behind an app | iOS | **iOS** | Only on the launch path | **MOVE→HomeAlpha** |
| `CROSSFADE_PART 0.7` (`:232`) | 350 ms smoothstep for the home fade | Icons popped in on easeOutExpo | **feel** | Legacy path | **DROP** with the legacy path |
| `cancelFade` / `fadeSprings` (`:265-271`) | Cancels Nothing's fade springs for HomePeek | Two alpha writers | — | `WeakHashMap<View, SpringAnimation>`: the value holds the view (same leak pattern as §D-1) | **DROP** |
| `homeReleaseRate()` / `momentumUntil` 200 ms (`:284-285`, `:311-313`) | Lets home springs inherit the window's release rate inside a time window | No shared transition object | 200 **arb** | Time-window coupling | **DROP** (channels read the phase's release velocity) |
| `hookSwipeRelease`: `HomePeek.release`, `iconsHiddenAtRelease`, `alphaAtRelease` (`:834-846`) | Hands the gesture's end to three modules through globals | — | 0.5 **arb** | — | **MOVE→Director** (`GestureRelease`) |
| `onGestureStarted` hook → `HomePeek.begin` (`:850-857`) | — | — | — | Same method is hooked again in `WindowModeTip` | **MOVE→Director** |
| `followIcon` (`Fluid:556-575`): size follows the home spring predicted `response/π` ahead, centre stays on the rest slot; `leadShare`, `LEAD_FADE 0.25` | Window lands on the icon as drawn | iOS lands small and the icon grows with home (`66e241a`, `6eb9927`, `4c11f36`…) | lead = 2/ω **derived** ✓; "≈11 px past, back over ≈190 ms" **meas** on iOS; 0.25 **feel** | Sound. Depends on `iconScaleAt` (stepping predictor) and on the home spring being deterministic | **MOVE→Window**, reading HomeScale's closed-form prediction |
| `onIcon`, `ON_ICON_PX 0.6` (`:581-597`) | Flight ends only when within 0.6 px of the drawn icon | Hand-over jump | **feel** | The flight's end is gated on another channel settling (≈0.8 s with the tail) → `MAX_FLIGHT_NANOS` 1.2 s is the real backstop | **MOVE→Director** phase-end condition (`FlightEnd + home settled`); **RE-MEASURE** tolerance |

---

## A. Root causes

| Root cause | Patches it explains |
|---|---|
| **A1. Phase inferred from the depth value** (rising / falling / peak / zero) | `falling`, `fallStart`, `fallFrom`, `CLEAR_BY_DEPTH`, `applyingFromOverview`, `depthTweened`, `iconsHiddenAtRelease`, smoothstep-by-time blur, `zoomedOut`, `peakZoom`, `FALL_START`, `HANDOFF_MIN_ZOOM`, `landing`, `towardHome`, `!HomePeek.active` guards, `ARRANGE_DEPTH` / `FOLDER_DEPTH` "leftover" |
| **A2. Two blur implementations swapped by visibility heuristics** | `recentsShown`, `tipShown`, the permanent pre-draw watcher, `holdsOneLayer`, `homeRelease` + 2 s, `homeReleaseDone`, `outFramed`, `outInMs` + tip delay, `setOverride(null)` interception, `call(…, true)`, half of `AWAY_SETTLE_MS`, blur-driven `lift()` / `stop()`, `ARRANGE_STATES` exclusion from `shouldBlurWorkspace` |
| **A3. Nothing hides home at several levels** (W1–W7) | `HomePeek`'s per-frame rewrite, `cancelFade`, `alphaAtRelease`, the `updateContainerContentAlpha` hook, `dragging`, the hidden-view snap |
| **A4. Home values ride on Nothing's spring objects** (`y8.j`, `y8.w`) | 350 ms cap, `Slot` / `Timed` for background, `momentumUntil`, `homeReleaseRate`, `lead` frame, `SPEED` applied unevenly |
| **A5. Landing geometry read from live views** | `restForLanding`, "view carries the target between frames", `followIcon` prediction, `onIcon` |
| **A6. Verdicts without hysteresis** | `AWAY_SETTLE_MS`, `applyAway`, tip fly restarts |
| **A7. Three feature toggles sharing globals** | IconLayer rules inside `OneLayerBlur`, `depthTweened`, legacy vs iOS branches in `WallpaperZoomFollow`, drawer behaviour depending on `DrawerBlurHook` |
| **A8. No lifetime owner for holds / listeners** | `HOME_RELEASE_MAX_MS`, missing cancel path, stuck holds, leaks |

---

## B. What the channels must own

Springs are (ζ / response s). iOS values from `01-ios26-spec.md`; "NT" marks a deviation forced by
Nothing's overview design (cards are in the launcher window and home is hidden behind them).
Decide once whether the global 0.8 speed factor applies to *all* of these.

| Phase | HomeScale | HomeAlpha | Blur radius (× `max_depth_blur_radius_enhanced`) | Blur mode | Dim (new) | Wallpaper zoom | Tip |
|---|---|---|---|---|---|---|---|
| Home | 1 | 1 | 0 | NONE | 0 | 0 | 0 |
| Launching | → 0.88, 0.88 / 0.70 | → 0.95, 1.0 / 0.23 | → 1, 0.776 / 0.574 | ONE_LAYER | → 0.5 with the blur spring | 0 | 0 |
| InApp (covered) | 0.88 (snap) | 0.95 (snap) | 1 (snap) | free to switch | 0.5 | 0 | 0 |
| Dragging, verdict home | 0.88 | 0.95 | 1 | latched at `GestureStart` (PER_VIEW recommended) | 0.5 | 0 | 0 |
| Dragging, verdict recents | 0.88 (iOS 0.95 only if home stays visible) | → 0 (NT; iOS 0.6), 1.0 / 0.23 | 1 (iOS 0.6) | unchanged | 0.25 | 0 | 0 |
| Dragging, verdict small window | as recents | → 0 | 1 | unchanged | 0.25 | 0 | → 1, 1.0 / 0.336 |
| ReturningHome (gesture or button) | → 1, one spring: iOS 0.88 / 0.70 **or** overdamped 1.12 / 0.48 (expo settle) | → 1, 1.0 / 0.23 | → 0, 0.776 / 0.574 | latched until radius 0 | → 0 | 0 | → 0 |
| EnteringOverview / Overview | state pass-through (hidden) | 0 | state's (0.7 depth = full) | PER_VIEW | Nothing's scrim | 0 or state's — decide | 0 |
| Overview → Home | → 1, same spring, from the current value | → 1 | → 0 | PER_VIEW | — | → 0 | 0 |
| Drawer / Arranging / Folder / widget picker | state pass-through + decaying residual | state | Drawer: state's; Arranging / Folder: 0 (leftover decays) | PER_VIEW | — | pass-through | 0 |

Inputs each channel may read: the phase and its event payload; `blurAvailable`
(`mCrossWindowBlursEnabled`, scrim opacity); animator scale; for HomeScale the state's aggregated
scale (from the `apply` tap); for Blur the state's depth in pass-through phases; for Window the
HomeScale value and its closed-form prediction. Nothing else — in particular no view alpha, no
view visibility, no depth direction.

Rules that replace today's flags:

- Blur mode changes only when radius == 0, or home is not visible (HomeAlpha == 0 or the app
  window covers the screen).
- HomeScale snaps while HomeAlpha == 0.
- A phase owns its holds; leaving the phase releases them (no timeouts).
- The blur radius 0 is committed immediately on `RecentsAnimFinish(toApp)` (contract).

---

## C. Numbers to keep vs re-derive

| Keep (sourced) | Value | Source |
|---|---|---|
| Home scale in app / spring | 0.88; 0.88 / 0.70 | iOS |
| Home opacity in app / spring | 0.95; 1.0 / 0.23 | iOS |
| Blur spring | 0.776 / 0.574 | iOS |
| Dimming in app / switcher | 0.5 / 0.25 | iOS (not yet implemented) |
| BACKGROUND_APP / OVERVIEW depth | 0.7 | Nothing, verified |
| Spring-loaded / edit 0.15, hint 0.05, folder 0.5, drawer 0.6 (0 with reduced blur) | — | Nothing, verified |
| `followIcon` lead = 2/ω | response / π | derived |
| Max blur radius | `max_depth_blur_radius_enhanced` (30 dp) | Nothing; the 40 px cap was tried and reverted (`799ae08` / `73f1c84`) for a GPU-deadline miss; the revert gives no reason — **RE-MEASURE** |

| Re-derive or re-measure | Today | Why |
|---|---|---|
| Global speed factor | `SPEED 0.8`, applied to window, opacity, blur but not home scale | by feel; uneven |
| Home scale going home | 0.58 / 0.88 + tail 8 / 8 / 0.06 | by feel, two iterations in a day; replace by one spring and compare against the 60 fps iPhone recording already used |
| Verdict debounce | 150 ms, time-based | one observation; prefer input hysteresis |
| Verdict fade | 250 ms smoothstep | by feel; iOS spring exists |
| Home fade going home (legacy) | 350 ms smoothstep (`CROSSFADE_PART`) | by feel; goes with the legacy path |
| Tip | 450 / 300 ms, 0.8 height, 0.9 scale, two beziers | by feel |
| `ON_ICON_PX` 0.6, `LEAD_FADE` 0.25 | — | by feel |
| `iconsHiddenAtRelease` threshold 0.5, `FALL_START` 0.1, `HANDOFF_MIN_ZOOM` 0.02, `MOMENTUM_WINDOW_MS` 200, `HOME_RELEASE_MAX_MS` 2000, `CLEAR_BY_DEPTH` 0.35 | — | arbitrary; all disappear with the Director |
| Legacy `ICON_DEPTH` 2, `HOME_STRETCH` 1.3 | — | by feel; disappear with the legacy path |
| Presenter state spring 0.1 s | — | by feel; replaced by the residual mechanism |

---

## D. Likely bugs still present

Confidence: **H** = follows directly from the code; **M** = plausible, needs a device check;
**L** = possible, depends on behaviour I could not verify.

1. **Leak across launcher activity recreation (H).** `HomeScalePresenter.presented` is a
   `WeakHashMap<View, Presented>` and `Presented.view` references the key, so entries are never
   collected; each recreate (rotation, dark mode, font, display size) pins the old Workspace /
   Hotseat and with them the Activity. Same pattern: `LauncherAnimExpoHook.fadeSprings`
   (`SpringAnimation` holds its target view) and the static `OneLayerBlur.watched` decor view.
2. **Stale view in `WallpaperZoomFollow.targets` after a recreate (M).** If the activity is
   recreated while a hold is pending, the old views never draw again, never settle, and stay in
   `targets`. `iconScale()` / `iconScaleAt()` take `targets.keys.firstOrNull()` from a `HashMap`,
   so they may return the dead view's frozen value; `onIcon` then never matches and closes run to
   the 1.2 s flight cap.
3. **A hold that never ends pins the scale for every index (H as a mechanism, M that it
   occurs).** While `held != null` the folder spring (index 5), widget picker (4), unfold (1) and
   state animations are recorded but not shown. Nothing bounds a hold's lifetime; any missed
   `end()` (see 2 and 5) leaves the home screen stuck at 0.88.
4. **`falling` + stale `iconsHiddenAtRelease` with the fluid window (M).** The depth spring is
   ζ 0.776: on every launch it overshoots 0.7 by ≈2 % (0.7148 after 1/256 quantisation) and comes
   back, which the gate reads as a fall. If the last HOME release had hidden icons, the
   time-smoothstep branch then clears the blur over 350 ms behind the opening app. It is hidden
   by the app and resets when `y8.l.f()` sets the depth back to 0, so it is probably invisible —
   but it shows the inference is wrong by construction. Going home, the same spring crosses 0 at
   ≈285 ms with non-zero slope and is clamped, so the blur ends with a small kink.
5. **`HomePeek` has no cancel path (M).** It starts in `onGestureStarted` and ends only through
   `animateToProgressInternal` or the next `begin()`. A recents animation cancelled by the system
   (`onRecentsAnimationCanceled`, handler invalidated) leaves it active: icons forced to alpha 1 /
   VISIBLE on every pre-draw, `holdsOneLayer` true, so the next overview would be blurred by the
   one layer and show home icons through the cards.
6. **Fluid window depends on the blur toggle (H).** `LaunchIconLift.install`, the icon alpha rule
   for the fluid window and `openAlpha` reset are inside `OneLayerBlur`'s init. With
   `APP_TRANSITION_BLUR` off (or `OneLayerBlur` failing to construct), the fluid window has no
   lifted icon layer, hence no genie on the icon.
7. **`depthTweened` set before its hook installs (H, low impact).** If the hook throws, the blur
   mapping still assumes a tweened depth.
8. **Launch from an open folder (M).** State FOLDER_STATE has depth 0.5; the launch raises it to
   0.7, so `leftover` turns true as soon as depth > 0.501 and the one layer switches on
   mid-launch: the open folder becomes blurred and the flying icon is lifted mid-flight. This is
   the "mode swap while visible" class. Not in scenario S9 (which only opens the folder).
9. **Open folder = 64 % wallpaper blur (H that it happens, L that it is unwanted).** The arrange
   branch subtracts 0.15, not the folder's 0.5.
10. **Launch from the drawer behaves differently depending on `DrawerBlurHook` (H).** With it,
    `applyingDrawer` keeps AOSP's mapping and PER_VIEW. Without it, the drawer's depth is 0 on
    this build, `applyingDrawer` is false, and the launch turns the one layer on over the app
    list.
11. **AOSP's live-tile override replacing ours (M).** `BlurUtils.updateBlurLayer` sets the top
    task leash as override; `active` stays true until the next `update()` (depth change), so
    `shouldBlurWorkspace` returns false meanwhile. Also the `overview !in states` test misses
    `OVERVIEW_MODAL_TASK`, `OVERVIEW_SPLIT_SELECT` and `QUICK_SWITCH_FROM_HOME`; only the
    alpha heuristic protects them, and `holdsOneLayer` bypasses it.
12. **Tip appears ≥ 400 ms late (H).** `startDelay = 150 + 250`, then a 450 ms fly-in, while
    Nothing's "activated" state and haptic follow the finger immediately.
13. **Quick switch shows home icons (M).** `HomePeek.begin` runs for every gesture, including a
    sideways swipe on the handle; icons stay for at least 150 ms + fade between the two cards.
14. **Page indicator missing under a swipe (M).** Hidden by W3 (bit 32), not restored by
    `HomePeek.show`; it should pop in at the release.
15. **Widgets (L).** `lift()` is wired to `FloatingIconView` only; a widget launch's
    `FloatingWidgetView` stays in the window under the one layer (the original "haloed" problem).
16. **Wallpaper zoom zeroed for unrelated screens (H).** Widget picker, folder zoom, drawer and
    overview lose their zoom with the fluid window, and their values pollute `zoom` / `peakZoom`.
17. **Thermal status ≥ 3 / blur disabled (H).** `shouldBlur()` is false, radius is 0, but the
    override, the icon lift and (non-fluid) the `1 − openAlpha` icon crossfade still run. A change
    mid-transition cuts the blur to 0 at once. The design also assumes blur hides the sharp home
    screen under a swipe; without it home is shown sharp at 0.88, which is acceptable but untested.
18. **Animator scale ≠ 1 / animations off (H).** `WindowModeTip` and the legacy `startHome` are
    `ValueAnimator`s (scaled, instant at 0); `HomePeek`, the presenter springs and `Timed` run in
    real time; Nothing's own springs divide stiffness by the scale (`v9.k.b`). With animations
    removed the tip pops while home still animates. The Director needs one policy.
19. **Rotation / layout change while held (L).** The pivot is computed once per follow; a layout
    change mid-hold leaves it stale until the scale is back at exactly 1 with no hold.
20. **Not checked on device:** lockscreen → app → swipe home, minus-one screen, edit mode entered
    during a close, split-screen pairs, desktop mode (`areDesktopTasksVisible()` makes
    BACKGROUND_APP's depth 0, so "in app" has no blur), launcher process restart mid-gesture.

Suggested additions to the scenario list in `launcher-director.md` §4: launch from an open
folder; launch from the drawer with and without `DrawerBlurHook`; quick switch; widget launch;
a cancelled recents animation; rotation with the launcher in the background; thermal override
(`cmd thermalservice override-status 3`); animator scale 0 and 2.

---

## E. Performance hot spots

| Where | Cost per frame | Fix under the Director |
|---|---|---|
| `applyDepthAndBlur` intercept | 3 reflective `invoke`s + a `List` + lambda `any` (`statesOf`), 2 reflective `getInt`, 1 `getFloat`, a `Trace` section, `recentsShown` (reflective `get`, view reads), `WeakReference` allocation | Phase lookup; radius written by the channel |
| `mapDepthToBlur` intercept | boxed `Float` in / out, `uptimeMillis` | gone |
| `setWallpaperZoomOut` hook | a synchronous binder call into WindowManager per depth frame, even though the value is always 0 — on the main thread at transition start, when WM is busiest | send only on change |
| One-layer toggle | AOSP creates / removes the "Overview Blur" surface each time; `anchorFor` builds a layer and applies an immediate transaction | keep surfaces; switch at covered moments |
| `clearNow` | new `Transaction` + immediate apply on every blur → 0 | only on the contract event |
| Permanent decor pre-draw (`watch`) | runs on every launcher frame forever (scrolling, drawer, …) | removed |
| `HomePeek.step` | walks all workspace pages and their children with `javaClass.simpleName` compares; 3 property checks per view | no per-frame rewrite |
| `HomeScalePresenter` | `apply` hook on every scale write (reflection + boxing, callers deoptimized); two `setScaleX/Y` passes per frame (state write, then pre-draw); `Pair` per `Tail.at`; `predict` copies a `Spring` and steps 4 ms at a time | one closed-form spring, one write per frame in the frame loop |
| `FluidWindowHook.followIcon` / `onIcon` | `RectF` allocations per frame, `predict` loop | closed-form prediction, reused rects |
| `LaunchIconLift` (context) | each lifted icon is a **full-window** transparent `SurfaceControlViewHost` layer redrawn every frame, up to 3 | icon-sized layer positioned by transaction (ColorOS `IconLayerUpdater` style) — other audit's scope |
| Whole-class deoptimization of `QuickstepLauncher` | every method of the launcher activity runs unoptimized | deoptimize the gate's callers only |
| Clocks | `uptimeMillis` (blur fall, HomePeek, momentum window), `currentAnimationTimeMillis` (presenter), `ValueAnimator` (tip, legacy home), androidx spring frame time (`Timed`) | one `frameTimeNanos` |
| Listeners | three pre-draw listeners (HomePeek, one per `Presented`, `watch`) whose relative order is load-bearing | one frame callback, fixed channel order |
