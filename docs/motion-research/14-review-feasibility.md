# 14 — Adversarial feasibility review of `launcher-director.md` (plan v2)

Date 2026-12-06. Read-only review: no source changed, nothing run on the phone (disconnected).

Checked against: the decompiled Nothing launcher (`.local-research/nothing-launcher/sources`, paths below are relative to it, line numbers are jadx output lines), the device `framework.jar` (classes decompiled into `.local-research/framework-jadx/`; `bad/` holds the `--show-bad-code` output for `Choreographer.doFrame` and `ViewRootImpl.performTraversals`), `ksu-rackdefocus/patch.py` and `sksl/sf_genie.sksl`, the current module code, and research docs 06 and 09–13.

Evidence labels: **[code]** read in the decompile or module source; **[inf]** inferred (AOSP native behaviour, or a method jadx could not decompile); **[unverified]** needs the phone.

Verdict scale: **holds** / **holds with caveat** / **does not hold** / **unproven**.

## 0. Verdict table

| # | Plan assumption | Verdict |
|---|---|---|
| 1a | Every writer of the task leash can be swallowed at `SurfaceProperties` | **does not hold** |
| 1b | `TaskViewSimulator.getCurrentRect()` is enough to redraw what stock draws | **does not hold** |
| 1c | One record = one window = one leash | **does not hold** (leash changes across transitions; one simulator writes several leashes) |
| 2a | A pre-rendered icon layer without a ViewRootImpl is possible | **holds with caveat** |
| 2b | The patched SF genie works on that layer | **holds with caveat** (uniform scale, tall buffer) |
| 2c | "Drawn once, no not-ready window" | **does not hold** as written |
| 3a | Layered and Behind are pixel-identical at HomeAlpha = 0 or radius = 0 | **holds with caveat** (window must be otherwise empty; a third placement exists) |
| 3b | A permanently alive blur layer | **unproven**, conflicts with the live-tile override unless a third mode is added |
| 4 | The listed home-alpha writers are complete; `y8.e.v()` is a switch | **does not hold** |
| 5 | `CALLBACK_INSETS_ANIMATION` frame driver | **holds with caveat** (Nothing's "bg" gate unknown; "apply directly when not drawing" is unsafe) |
| 6 | Every event source is verified for thread and inlining | **does not hold** (12 rows wrong or incomplete) |
| 7 | Logical end before visual end | **holds with caveat** for closing, **does not apply** to opening |
| 8 | Hand-over at the same rect, 0.5 px assertion | **holds with caveat** |
| 9 | Cards rise through the two stock properties | **holds with caveat** (no redraw, stock writers on the same property, final non-animated `setState`) |
| 10 | Pure-Kotlin core | **holds with caveat** (pure + immutable contradicts zero allocation; pass-through must not be replayed) |
| 11 | Plan consistent with the audits | several contradictions, listed in §11 |

---

## 1. §5.1 "The Window channel is the only writer for the whole record lifetime"

### 1a. Swallowing at `SurfaceProperties` — does not hold

What goes through `SurfaceTransaction$SurfaceProperties` [code]:

- Launch and close spring: `com/android/launcher3/remoteanimations/SpringAnimRunner.java:109,136,142,153`.
- Swipe drag and release to recents / last task / new task: `com/android/quickstep/AbsSwipeUpHandler.java:2847-2871` → `util/TaskViewSimulator.java:354-375` → `util/TransformParams.java:121-150`.
- Swipe-home spring: `SwipeUpAnimationLogic.java:290-292,324,392`, Nothing override `NTLauncherSwipeHandlerV2.java:191-203`.
- Fallback closing without an icon: `QuickstepTransitionManager.java:478-562` (also writes `shadowRadius`).
- Recents card launch: `TaskViewUtils.java:418,478-488`.
- Live tile: `views/RecentsView.java:4357`, `:1376-1380`.

These setters run on the main thread when the transaction is built, so a setter hook sees them before commit. That part of the plan works.

What bypasses `SurfaceProperties` and hits a normal phone app task [code]:

| Path | Evidence | How it writes |
|---|---|---|
| Predictive back drag | `LauncherBackAnimationController.java:269-280` (`applyTransform`), `:264-267` | Private `mTransaction`: matrix, windowCrop, cornerRadius, then `setFrameTimelineVsync` + `apply()` |
| Start transaction of every launch / close remote animation | `LauncherAnimationRunner.java:354-358` → `utils/TransitionSmoothHelper.java:123-142,266-300` | **Binder thread**, `transaction.apply()`: matrix, windowCrop, alpha, cornerRadius from the stored snapshot |
| Start transaction of the recents animation | `RecentsAnimationCallbacks.java:193-197` → same helper | Binder thread, same |
| Finish transaction (back / recents intercept) | `QuickstepTransitionManager.java:200-212` → `TransitionSmoothHelper.java:76-119` | Handed to Shell |
| Leash creation and setup | `com/android/wm/shell/shared/s.java:43-56,177-218`, `t3/s.java:253-262,382` | Binder thread: reparent, position, layer, alpha 0 for opening targets |
| Keyboard quick switch | `AbsSwipeUpHandler.java:2696-2707` | Raw `setPosition` / `setScale` / alpha on `target.leash` |
| PiP swipe home | `util/SwipePipToHomeAnimator.java:322-325,470` | `SyncRtSurfaceTransactionApplier` |
| Split, desktop, cross-display | `split/SplitAnimationController.java:320-865`, `launcher3/desktop/*`, `util/CrossDisplayMove*` | Raw transactions |

Shell (SystemUI process) also writes the leash in its own start and finish transactions; that is outside the launcher and cannot be hooked from this module at all.

Consequences:

- "Sole writer" is achievable only for the per-frame animation writes. The start and finish transactions are other writers by design, and they are required (they create, show and release the leash).
- The binder-thread start transaction matters for the plan's own target seam, see 1c.
- The plan's §5.1 table has no row for the predictive-back drag. Either it stays stock (the record starts at commit, from `createWallpaperOpenAnimations`' start rect and velocity), or `applyTransform` gets its own guard. The plan must say which. The back controller also owns a scrim effect layer with its own blur radius (`:395-400,505-507,527-538`), which is a second blur layer next to the Blur channel.

### 1b. `getCurrentRect()` as the drag input — does not hold

What stock writes per frame (`TaskViewSimulator.java:351-375`) [code]:

- Normal: `setMatrix(mMatrix).setWindowCrop(mTmpCropRect).setAlpha(mAlpha).setCornerRadius(getCurrentCornerRadius())`.
- Launch interrupted by a swipe (`mTransitionData != null`): `mSmoothAnimMatrix`, `mSmoothAnimCropRect`, alpha 1, `mSmoothAnimCornerRadius / mSmoothAnimWindowScale` (`:356`).
- Layer: `prefixOrderIndex − mDesktopTaskIndex`, shifted for `mDrawsBelowRecents` and `mDrawAboveOtherApps`; `setRelativeLayer` for the fallback window (`:358-375`).

What `getCurrentRect()` misses:

1. It reads `mMatrix` only (`:239-249`). During the launch-interrupt blend the drawn values are the lerp in `needAnimation` (`:304-348`). This is exactly the seam the plan wants to own.
2. The drawn crop is `roundOut` of the mapped task rect (`:526-530`); `getCurrentCropRect()` is the unrounded `RectF` (`:233-237`).
3. `getCurrentCornerRadius()` is in leash space (`:220-231`); the on-screen radius is `mMatrix.mapRadius(…)` (`:292`).
4. `getCurrentRect()` pre-concats `preDisplayRotation` (`:246`); the drawn matrix ends with `applyWindowToHomeRotation` (`:171-174,525`).
5. Alpha and layer are not in the rect. Stock sets the simulator's alpha to 0 at gesture end (`AbsSwipeUpHandler.java:1918-1922`) and back to 1 in `TaskViewUtils.java:619`.
6. Validity: the fields are recomputed only inside `apply()` (`:478-535`), which is skipped before the recents targets arrive, when the shift did not change (`AnimatedFloat.java:90`), and once the end target is HOME (`AbsSwipeUpHandler.java:2848,2861`). The method returns a shared mutable `mTempRectF`.

The matrix composition (`:498-525`) is thumbnail position matrix → task rect → task and grid translations → carousel scale → scroll → `recentsViewScale` about a pivot → recents translations → window offset and display rotation. On a portrait phone with one task it reduces to scale + translate, so a rebuilt matrix can match to within the crop rounding. It cannot be pixel-identical in general.

**What the plan must change:** in `track` mode do not rebuild the matrix. Let the stock values through and post-compose the hand-over offset onto them in the hook (stock matrix × offset transform, crop and radius untouched). With a zero offset the output is stock's, bit for bit, including rotation, split and the Nothing blend. See D-1.

### 1c. One record, one leash — does not hold

- **The leash changes when a transition is replaced.** A launch is a remote transition with leash L1. A swipe that interrupts it starts a recents transition with new targets and a new leash L2; `TransitionSmoothHelper` exists precisely to carry the last transform across (`LauncherAnimationRunner.java:354-358`, `RecentsAnimationCallbacks.java:193-197`). The first frame of L2 is drawn by the binder-thread start transaction from the stored snapshot, before `onRecentsAnimationStart` reaches the main thread (`RecentsAnimationCallbacks.java:237-283` posts it).
  - The snapshot format is matrix + crop + radius. It cannot carry the stretch effect or the "cover the envelope" matrix. So the first frame of L2 shows a plain rectangle: audit 09 D-8 survives the rewrite unless `buildStartTransaction` itself is hooked to add the genie. That hook runs on a binder thread, while the plan's core is main-thread only (R1). The plan needs a thread-safe "last published output per record" that this hook can read.
  - The plan's contract row "`TransitionSmoothHelper` 的快照描述屏幕上真实的样子" names the problem but not this consequence.
- **One simulator writes several leashes.** In the fullscreen case each handle's target set is the full set (`RemoteTargetGluer.java:243-244`), and `createSurfaceParams` applies the simulator's proxy to every app whose mode matches (`TransformParams.java:127-137`).
- **Split and desktop use several simulators**, one per handle (`RemoteTargetGluer.java:73-81,159-218`), applied in a loop each frame (`AbsSwipeUpHandler.java:2856-2870`). The plan falls back to stock for these, which is right, but the fallback must be decided per gesture, not per record: both halves must fall back together.
- **`mRemoteTargetHandles` is replaced** in `onRecentsAnimationStart` (`AbsSwipeUpHandler.java:3292,3296`). Never cache it.
- **Leash identity** must be compared with `SurfaceControl.isSameSurface` (`framework-jadx/SurfaceControl.java:1074-1076`), not Java identity: targets are re-parcelled per callback.

### 1d. Phases missing from the §5.1 table

The table lists launch, drag, interrupted launch, release home, button / back close and reverse. It has no row for:

- Release to RECENTS, LAST_TASK or NEW_TASK (the record exists since `AppSwipeStart`; when does it end, and with what offset left?).
- The live tile after overview is reached. Its writers are `RecentsView.dispatchDraw` (`:2959-2962`), dismiss code, scroll and state animations. The record must be closed and the guard released before that phase.
- `RecentsLaunch` (the kind exists in §2.3, the mode does not). It runs the simulator with thumbnail-to-fullscreen crop insets (`TaskViewUtils.java:488`).
- Gesture cancel (`onGestureCancelled`), and quick switch.

Recommendation: leave all of these stock (D-2). Then the record lifetime is "launch flight" or "close flight" plus the one seam between them, and the guard is small.

---

## 2. §5.2 Pre-rendered icon layer

### 2a. Creating and filling the layer — holds with caveat

- `SurfaceControl.Builder().setParent(vri.getSurfaceControl()).setName(…).build()` needs no permission in process; `ViewRootImpl` itself builds a BLAST layer and a container child this way (`framework-jadx/ViewRootImpl.java:6612-6625,1950-1956`) [code]. The builder defaults to hidden (`SurfaceControl.java:796`).
- Simplest pixel path: `Transaction.setBuffer(sc, HardwareBuffer)` (`SurfaceControl.java:2665`, public since API 33) with the buffer of a `HARDWARE` bitmap. No `Surface`, no `BLASTBufferQueue`, no second render thread.
- `new Surface(SurfaceControl)` + `lockHardwareCanvas` exists (`framework-jadx/Surface.java:158-372`) but posts its buffer asynchronously to your transaction. Do not use it.
- `BLASTBufferQueue(name, sc, w, h, format)` does **not** exist on this build; only `(String, boolean)` + `update(…)` (`framework-jadx/BLASTBufferQueue.java:60-101`).
- `setStretchEffect(SurfaceControl, float × 10)` is present with the signature the module already reflects (`SurfaceControl.java:2327-2331`).

Caveats:

- **Lifetime.** `ViewRootImpl.mSurfaceControl` is one Java object whose native layer is swapped (`ViewRootImpl.java:6628-6657`). On stop the surface is destroyed (`:1874-1893,2022-2035`). The launcher is stopped whenever an app covers it. A child built against the old layer becomes an off-screen orphan while its Java object still reports `isValid()`. The layer must be created per record, or re-parented on every surface change. `BaseDepthControllerImpl.setBaseSurface` (`:208`) is already called on each change and is the right tap.
- **R9's clean-up clause cannot be implemented.** A new launcher process has no API to enumerate layers of its previous incarnation. It is also unnecessary: the layers die with the old client's handles.

### 2b. The genie on a small layer — holds with caveat

From `ksu-rackdefocus/patch.py` and `sksl/sf_genie.sksl` [code]:

- `createSkShader` passes only **one** scale (`positionTransform m[0][0]`) plus tx, ty (`patch.py:250-280`). The shader maps layer coordinates to display px with `p = c * sc + t` (`sf_genie.sksl:46-48,81-82`). A non-uniform scale, rotation or skew cannot be represented.
- The shader colours only pixels inside the layer's own drawn bounds (buffer size × matrix, intersected with the crop). Today the icon layer is a full-window `SurfaceControlViewHost` at (0, 0), so any rect fits (`LaunchIconLift.kt:240-242,265-270`).
- Patch 7 (child inherit, `patch.py:282-310`) is not needed when the stretch is set on the buffer layer itself. Patch 8 (buffer-only check removed, `:312-328`) is irrelevant for a buffer layer.

So for a small buffer:

1. The matrix scale must be the same on both axes: s = rect width / buffer width.
2. The buffer must be tall enough that buffer height × s covers the genie rect for the whole flight, or the repeated bottom row is clipped. That means a buffer with roughly the screen's aspect ratio, icon square at the top, transparent below. The plan's "可见方形加底行延伸" must state this.
3. Do not set a corner radius or a tight crop on the layer; the shader rounds by itself (`sf_genie.sksl:57-58,73-78`).
4. Limits stay: rect right and bottom < 4096 px, radius ≤ 255 px, top-row width fraction ≠ 0.

### 2c. "Drawn once", "no not-ready window" — does not hold as written

- **Resolution.** In the fluid design the icon stays opaque under the app, which fades in over progress 0.15–0.75. The icon is therefore visible while stretched to a large part of the screen width. A buffer at icon size (≈236 px) is magnified 2–4× with linear filtering and is visibly soft. ColorOS gets away with a view-size buffer (`DragShadowBuilder`, doc 12 §3) because its icon alpha is binary and the window covers it early. The plan must pick a render size (for example 512 px wide).
- **Source and timing.** `FloatingIconView` loads a full-resolution drawable asynchronously (`views/FloatingIconView.java:127-138,276-278`, `IconLoadResult`), because doing it on the main thread at tap time is slow. Two options, both differ from the plan's claim in R8:
  - Draw synchronously from the `BubbleTextView`'s bitmap drawable: ready at once, low resolution.
  - Reuse `IconLoadResult`: sharp, but not ready on the first frames.
  - Workable combination: sync low-resolution buffer first, swap the buffer in a later transaction when the sharp one is ready (same geometry, no visible step other than sharpness).
- **What a static buffer loses versus `FloatingIconView`:**
  - Stock `ClipIconView` re-lays out the adaptive foreground and background each frame so the background colour fills the window shape. The fluid design already replaced that look (width-fit square, repeated last row), so nothing is lost there.
  - Animated icons (clock, calendar) freeze for the flight: not visible in ≈400 ms.
  - Themed / monochrome icons: fine if the same drawable as the `BubbleTextView` is rendered.
  - Notification dots: hidden during the flight in stock as well (`setForceHideDot`); the dot pops back at the hand-over in both.
  - Folder icons and widgets take other paths in stock (`FloatingWidgetView`, `QuickstepTransitionManager.java:985`). The plan excludes widgets and PiP; folder icons need an explicit rule (render the `FolderIcon` view itself, no inset).
- **ColorOS details the plan did not copy** (doc 12 §3): the layer gets the workspace scroll offset every frame; it is hidden and the real icon shown when the icon scrolls off screen; a changed view id mid-flight triggers a fade. The plan has no equivalent for the period after the logical end, see §7.

---

## 3. §5.5 Blur: Layered vs Behind

### 3a. "Pixel-identical at HomeAlpha = 0 or radius = 0" — holds with caveat

How the two are composited [code]:

- Behind: `setBackgroundBlurRadius` on `mBaseSurface`, the launcher window's surface (`quickstep/util/BaseDepthControllerImpl.java:286-299`). SurfaceFlinger blurs what is behind the window, then draws the window buffer.
- Layered: the "Overview Blur" effect layer, reparented to `mBaseSurface` and placed just below the override anchor (`:156-163`); the module's anchor sits at the top of the window's children, so the window buffer is part of the blurred backdrop.
- Both paths also call `setOpaque(…)` and the same early-wakeup toggle on whichever surface carries the radius (`:299-304`).

With radius 0 the two are trivially equal. With HomeAlpha = 0 they are equal only if **nothing else** in the launcher window buffer is visible in that frame. What else can be in the buffer:

| Content | Covered by "HomeAlpha"? | Risk |
|---|---|---|
| Widgets | Yes (children of the page containers) | none |
| Hotseat QSB / search bar | Yes if inside the hotseat; the hotseat's inner containers also have their own `MultiValueAlpha` channels (`Hotseat.java:406-416`) | low |
| Page indicator | Only if the plan really takes it over. It is written by `setWorkspaceProperty` **without** the `v()` gate (`WorkspaceStateTransitionAnimation.java:128`) | medium |
| Workspace scrim, sysui scrim gradients (`y8.y` spring, `y8/y.java:49-73`) | No | A uniform scrim commutes with blur. A gradient does not exactly: not pixel-identical, but sub-perceptual |
| RecentsView cards | No | This is what the rule exists for, see below |
| Small-window tip | No (Tip channel) | gated by the plan |
| `FloatingIconView` | Invisible by design | none |
| Folders, popups, drag views, all-apps | PassThrough states | out of scope of the rule |

So "HomeAlpha = 0" is necessary, not sufficient. The invariant the core can test (§8.1 item 5) is not the property that matters on the phone.

Two cases where Nothing shows cards or moves the window without asking the Cards channel:

1. **Adjacent cards attach during the drag.** `setRecentsAttachedToAppWindow` starts its own state-element animations (attach fade, adjacent-offset spring, `RecentsAtomicAnimationFactory.java:130`). They must be held until the mode is Behind. That is a HostGuard the plan does not list.
2. **The live tile drops below the launcher at gesture end.** With a RECENTS end target, `RecentsView.java:4004-4009` calls `setDrawLiveTileBelowRecents(true)`, which also moves the blur surface (`views/BlurUtils.java:40-98` → `setBaseSurfaceOverride(leash, …)`). If the mode is still Layered then (a release within the ≈150 ms the icons need to fade), the app window is under the blur layer and is blurred. The running app's "card" is the leash itself; a "Cards may show" flag does not gate it.

The plan also dropped a condition that audit 10 had: "or the app window covers the screen". Without it, the recents key from an app (P2) starts in Away with the mode latched from the launch and cannot switch until the icons have faded, on every press.

### 3b. A third placement exists — the two-mode model is incomplete

In overview with a live tile below the launcher, AOSP puts the blur **below the top live-tile leash** (`BlurUtils.updateBlurLayer`, `setRelativeLayer(mBaseSurfaceOverride, -1)`, `BaseDepthControllerImpl.java:163`). "Behind" (blur on the window's background) would blur the live app, because the app is behind the launcher there. So the Blur channel needs three placements:

- above the window buffer (Layered),
- below the window buffer (Behind),
- below the live-tile leash (AOSP's override, PassThrough in the OVERVIEW family).

### 3c. Keeping the blur layer permanently alive (§7.2) — unproven

- `setupBlurSurface` removes "Overview Blur" whenever the override is null (`:144-152`). Keeping it alive means the override is never null: the module's anchor is always set, and AOSP's own calls are rewritten.
- "Behind" would then be the same layer at a negative relative z under the window's surface, with radius 0 on the base surface. Whether SurfaceFlinger draws a background-blur effect layer with negative z below its parent's buffer the same way as `setBackgroundBlurRadius` on the parent is **[unverified]**. If it does, the two modes differ by one `setRelativeLayer` and the "identical at alpha 0" claim becomes true by construction, which is better than the plan's own argument.
- When overview sets its leash as the override, the module must let that through and restore its anchor afterwards. Today's interception only handles null (audit 10 §1.1, D-11).
- `setBaseSurfaceOverride(null, false)` applies immediately (`z11 = old != null && new == null && !z10`, `:216-222`); audit 10 marked the `true` workaround KEEP. The plan's R6 allows immediate applies in two places only; this path must stay deferred.

---

## 4. §5.4 Source interception for home alpha

### 4a. `y8.e.v()` is not a switch — does not hold

- `v()` is live animation state: true while the state is OPEN, REVERSE_OPEN or MULTI_OPEN (`y8/e.java:680-683`). The base `y8.h.v()` is constant false (`y8/h.java:190`); a real `y8.e` exists only with `NTF_SMOOTH_INTERRUPT_LAUNCHER_FEATURE` (`y8/e.java:266-268`).
- Only **two** `BackgroundAppState` getters consult it: `getWorkspacePageAlphaProvider` (`uioverrides/states/BackgroundAppState.java:71`) and `getWorkspaceScaleAndTranslation` (`:76`). The other two consumers are `WorkspaceStateTransitionAnimation.setWorkspaceProperty` (`:131`) and `LauncherActivityInterface$1.createBackgroundToOverviewAnim` (`LauncherActivityInterface.java:283`, where it skips the depth animation).
- `getVisibleElements` does **not** consult it (`BackgroundAppState.java:66`): the hotseat bit and the page-indicator bit stay clear.

Forcing `v()` true would leave the hotseat and page indicator hidden and kill the background-to-overview depth animation. Do not hook `v()`.

### 4b. Writers missing from the plan's list

| Writer | Evidence | Note |
|---|---|---|
| `y8.l.a()` → `g(true)`: alpha → 0.5, scale → 0.95, depth, sysui scrim | `y8/l.java:89-121` | The launch fade. The plan lists `e`, `f`, `h` only. Hook `g(boolean)` |
| `ScalingWorkspaceRevealAnim` end lambda: `setAlpha(1)` twice, layer type NONE | `ScalingWorkspaceRevealAnim.java:121-196` | jadx failed; read from the instruction dump |
| Hotseat `MultiValueAlpha` channels on the inner containers, with `setUpdateVisibility(true)` | `Hotseat.java:315,355,406-416`; callers in `TaskbarLauncherStateController.java:384,676` write 1 on phones | Probably inert, not proven |
| Hotseat and page-indicator **visibility** | `AlphaUpdateListener.java:36-46` via `PropertySetter.setViewAlpha` | Never written directly. A takeover that sets alpha by another route must also restore `VISIBLE` |
| `Workspace.updatePageAlphaValues` | `Workspace.java:1535-1548` | Vertical-bar layout only |
| `LauncherBackAnimationController.setLauncherScale` (raw `setScaleX/Y`) | `LauncherBackAnimationController.java:403-408` | Scale, bypasses the factory; the plan lists it under HomeScale |
| `NTLauncher` drag-layer visibility GONE / VISIBLE | `NTLauncher.java:351,514,797` | First load only |

jadx failed on `QuickstepTransitionManager.createWallpaperOpenAnimations` (`:820`), `NTQuickstepTransitionManager.configLaunchSpringAnim` (`:565`), `TaskbarLauncherStateController.onStateChangeApplied` (`:371`) and `Launcher.dispatchTouchEvent` (`:1150`). Writers inside them cannot be ruled out from the Java output. The plan's run-time single-writer check (§6.1) is therefore not optional; it is the only evidence for completeness.

### 4c. Where to intercept

- The `BackgroundAppState` getters are unobfuscated but tiny and virtual. Hooking them needs `setWorkspaceProperty` and `applyChildState` deoptimized, and their values feed other readers (below).
- Narrower: intercept `WorkspaceStateTransitionAnimation.setWorkspaceProperty` (`:126-155`) and `applyChildState` (`:191-197`). Both are unobfuscated and not tiny, and they are the single funnel for workspace alpha, hotseat alpha + visibility, page indicator, `translationY` and page-container alpha. Add `y8.l.g`, `y8.l.e`, `y8.l.f`, `y8.w.c` and the two reveal animations.

### 4d. What reads the hidden state

If the getters report "visible", or if the views simply hold other values than Nothing expects:

| Reader | Evidence | Effect |
|---|---|---|
| `QuickstepLauncher.onStateOrResumeChanging` (`areElementsVisible(…, 1)`) | `uioverrides/QuickstepLauncher.java:470` | A hotseat-height keep-clear area is sent to SystemUI in BACKGROUND_APP if bit 1 is added |
| Hotseat accessibility | BACKGROUND_APP has no HOTSEAT_INACCESSIBLE flag; the hotseat is hidden only through INVISIBLE | The hotseat becomes focusable for accessibility under an app |
| `RecentsViewStateController`, `AllAppsTransitionController`, search bar margin | `RecentsViewStateController.java:76-84`, `AllAppsTransitionController.java:129,225`, `LauncherState.java:185` | A getter hook may only OR in bits 1 and 32 |
| `y8.l.e()` short-circuit on alpha == 0 | `y8/l.java:134` | With alpha held above 0 it cancels the springs and writes 0 on every move past the tip threshold (intercepted, so cost only) |
| `y8.l.g()` start values from the view | `y8/l.java:106-111` | Starts from whatever the channel left |
| `y8.l.f()` no-op in BACKGROUND_APP | `y8/l.java:145` | Never restores while the state is BACKGROUND_APP |
| `QuickstepAtomicAnimationFactory` reads visibility and alpha, presets scale 0.92 if hidden | `QuickstepAtomicAnimationFactory.java:30-45` | Overview → home changes behaviour once the views stay visible |
| `ScalingWorkspaceRevealAnim` uses 0.9 if `scaleX == 1` | `ScalingWorkspaceRevealAnim.java:319` | Start value depends on the channel's state |

Unchanged (flag-based, not view-based): workspace accessibility (`Workspace.java:3657-3666`), interactivity (`StatefulActivity.java:36`, `StateManager.java:583`), force-invisible flags, widget listening. Touch dispatch could not be checked (`Launcher.dispatchTouchEvent` not decompiled).

### 4e. DexKit anchoring

| Target | Anchor | Size |
|---|---|---|
| class `y8.e` | `"AppAnimationController"`, `"NTF_SMOOTH_INTERRUPT_LAUNCHER_FEATURE"` | — |
| class `y8.l` | `"LauncherContentAnimManager"`; return type of `NTLauncher.getLauncherContentAnimManager()` | — |
| `l.f()` | `"resetViews workspace.alpha="` | medium |
| `l.g(boolean)` | private `(Z)V`, constants 0.95 and 0.5, calls `LauncherState.getDepth` | large |
| `l.e()` | **no string**; `()V` invoked from `AbsSwipeUpHandler.updateContainerContentAlpha` | small; deoptimize both callers |
| `l.h()` | **no string**; `()V` calling `forceFinishScroller` and `createAtomicAnimation` | large |
| `l.a()` | **no string**, one call | tiny; hook `g` instead |
| `w.c` / `w.l` | same signature; `c` has 285.0 and 0.002 and calls `View.setAlpha`, `l` has 600.0 | medium (query exists: `ZOOM`) |
| `y8.j.c` | existing `DEPTH_SPRING` | medium |
| `y8.y.b` | ctor `(SysUiScrim)`, `"sysUiScrim"`, constant 300.0 | medium |
| `e.v()` | **no string**; call sites invoke the base `y8.h.v()` | tiny; a hook on `h.v` does not fire for `e.v` |

`DexQueries.kt` has no query for `y8.e`, `y8.l` or `y8.y` today. Every call site reaches `y8.e` through the static type `y8.h`; hooks must be placed on `y8.e`'s declared methods.

---

## 5. §2.5 Frame driver

### 5a. `CALLBACK_INSETS_ANIMATION` — holds with caveat

From the device `framework.jar` [code]:

- Constants: INPUT 0, ANIMATION 1, INSETS_ANIMATION 2, TRAVERSAL 3, COMMIT 4; no vendor types (`framework-jadx/Choreographer.java:28-33,311`).
- `postCallback(int, Runnable, Object)` exists and is public in the dex (`:303`); hidden in the SDK.
- Framework `AnimationHandler` and the launcher's androidx `AnimationHandler` both use `postFrameCallback`, i.e. type 1 (`framework-jadx/AnimationHandler.java:37,197,342`; `androidx/dynamicanimation/animation/AnimationHandler.java:110-111`).
- The due check uses the wall clock when each phase starts (`Choreographer.java:546-550`). So:
  - a type-2 callback posted from a type-1 callback runs in the same frame;
  - a callback that re-posts its own type runs next frame, every frame;
  - `scheduleTraversals()` during phases 0–2 is executed by this frame's traversal (`ViewRootImpl.java:2132-2141`). A view invalidated in the driver is drawn in the same frame.
- The only other user of type 2 is the insets controller (`ViewRootInsetsControllerHost.java:102-103`); it is idle in the launcher unless the IME animates.

So "after all animators, before the traversal, same frame as View writes" holds.

Caveats:

- **Nothing's "bg" gate.** `doFrame` skips phases 1 and 2 when `mIsMain && mChoreographerFrameInsert.getBgStatus()` and feature 140 is off (`bad/Choreographer.java:791-802`); `doTraversal` skips `performTraversals` when `mNtViewRootImpl.getBgStatus()` (`ViewRootImpl.java:2153-2160`). The implementation is not in `framework.jar`, so when it is true is **[unverified]**. If it is ever true for the launcher under a foreground app, the driver and stock animators both stall at gesture start.
- **Vendor frame-time adjustment** (`adjustFrameTimeNanos`, `getAnimationFrameTimeNanos`, `bad/Choreographer.java:629,714`) can alter the frame time the driver reads.
- **Input runs before the driver.** Finger moves arrive in phase 0, the simulator applies there, the driver reads in phase 2: same frame. Good.
- **Writes between frames.** Posted main-thread messages (`onAnimationStart` at the front of the queue, `StartAnimRunnable`, lifecycle) run outside any frame. A guard that swallows such a write and replays it "next frame" leaves the view stale until then, and the driver may be unregistered (the plan idles it). See §10.

### 5b. `applyTransactionOnDraw` and "apply directly when not drawing" — the rule is unsafe

`applyTransactionOnDraw` (`ViewRootImpl.java:9653-9665`) [code]:

- applies immediately only if the root is removed or hardware rendering is off;
- otherwise merges into `mPendingTransaction` and waits. It does **not** schedule a traversal and does not check `mStopped`, `mAppVisible` or surface validity.

The queue is flushed by the next `performTraversals` (synced with the buffer if something was dirty, `:3430-3447`; otherwise in order through `applyTransactionInOrder`, `:3518-3552,3570-3583`) or by `doDie` (`:7308-7309`). With no traversal it stays queued indefinitely.

Stock's `SurfaceTransactionApplier.scheduleApply` does not detect a draw; it forces one: `registerRtFrameCallback` + `view.invalidate()` (`quickstep/util/SurfaceTransactionApplier.java:94-99`), and it **drops** the transaction when the view root is null (`:85-88`).

Problems with the plan's rule (§2.5, R7):

1. "Will this ViewRootImpl draw this frame" cannot be known in phase 1 or 2. `mTraversalScheduled` means a traversal will run, not that a buffer will be produced.
2. A plain `apply()` uses a different apply token than the BLAST queue. It can reach SurfaceFlinger before an older, still pending frame-synced transaction, or a frame before the buffer of the same `doFrame` [inf]. Switching between the two modes can therefore show a one-frame stall, a skipped step, or a one-frame backward step; for one-shot state (hide a layer, clear a stretch) the stale value wins until the next write. CLAUDE.md already records this failure ("a genie cleared in its own transaction can be overtaken").

**What the plan must change:**

- While the launcher surface is valid: always `invalidate()` + `applyTransactionOnDraw` (one launcher redraw per frame, as stock does). No detection.
- While it is stopped or its surface is invalid: `ViewRootImpl.applyTransactionInOrder(t)` (`:9632-9641`, hidden), which goes through the same queue and cannot overtake earlier synced transactions [inf]; plain `apply()` only when there is no renderer.
- R6's "立即 apply 只用于契约里列出的两处" should name `applyTransactionInOrder` for both.

### 5c. The motion clock

- A clamped clock (`min(dt, 32 ms)`) is fine for springs. It is wrong for `track`: finger samples arrive in real time. A velocity estimated as Δx over clamped dt is too high after a long frame, and that velocity then seeds the release spring. `track` must estimate velocity against real event time and convert at the seam.
- Doc 06 §3.3 recommends closed-form evaluation in absolute frame time and calls the dt cap "a conscious, per-channel choice". The plan makes it global; say so explicitly.

---

## 6. §2.2 Event sources

The plan says each source was "确认过线程和是否会被内联". That is not true for the rows below. All listed method bodies run on the main thread; none is obfuscated except `y8.e`.

| Source | Evidence | Problem |
|---|---|---|
| `AbsSwipeUpHandler.onGestureStarted(boolean)` | `AbsSwipeUpHandler.java:3245` | Fine. Also fired synthetically by `OverviewCommandHelper` (`:713,722`) for the recents key |
| `AbstractStateChangeTouchController.onDragStart` | `touch/AbstractStateChangeTouchController.java:228` | Base of every state drag (drawer, quick switch, two-button…); filter by class. Called again mid-animation |
| `…onDragEnd(float)` | `:219` | **jadx failed** (516 instructions). `NoButtonNavbarToOverviewTouchController.onDragEnd` skips `super` when `mStartedOverview` (`:203`), so a base hook misses those ends |
| `NoButtonQuickSwitchTouchController` | `:365`, `:279` | Not a subclass; signatures are `onDragStart(boolean)` / `onDragEnd(PointF)` |
| `NavBarToHomeTouchController` | `:59-64` | Never intercepts from NORMAL: not a home-swipe source |
| `updateDisplacement(float)` | `AbsSwipeUpHandler.java:3675`, `SwipeUpAnimationLogic.java:589` | 3 statements, **tiny**. Also called with 0 from `onGestureCancelled` (`:3216`) |
| `getCurrentRect()` | `TaskViewSimulator.java:243` | See §1b |
| pause listener | anonymous `AbsSwipeUpHandler$2`, `:2920,2932` | Numbered anonymous class; the index can shift between builds |
| `setRecentsAttachedToAppWindow` | `BaseContainerInterface.java:86` | An interface **default** method that no class overrides. ART gives implementers copied methods; whether a hook on the interface method fires is **[unverified]**. Its caller `maybeUpdateRecentsAttachedState` did not decompile |
| `onGestureEnded` | `:3222` | Finger up only. The end target is computed in `lambda$onGestureEnded$14`, **deferred** through `runOnPageScrollsInitialized` (`:3236`) |
| `GestureState.setEndTarget` | `GestureState.java:342,397` | The 1-arg overload is 1 statement and will inline; hook the 2-arg. Called up to three times per gesture (`AbsSwipeUpHandler.java:1450,352-354,494`; `NTLauncherSwipeHandlerV2.java:286,295`) |
| `onRecentsAnimationStartTimedOut` | `:3398` | Exists; 2 statements, tiny. `cleanUpOnFailedRecentsAnimation(String)` is the better single hook |
| `finishController` (5 args) | `RecentsAnimationController.java:219` | Fine. The real finish runs on `UI_HELPER_EXECUTOR` (`:87`) |
| `getActivityLaunchOptions(View, ItemInfo)` | `QuickstepTransitionManager.java:837` | Options construction, not a launch. Called **twice** per `SystemShortcut` click (`:192-193`), for widgets, cards, installer sessions, and for launches that never animate |
| launch runner `onAnimationStart` | `NTQuickstepTransitionManager.java:91` | Only `NTAppLaunchAnimationRunner` has it. Several early exits call `setAnimation(null, …)` |
| `AnimationResult.finish` / `setAnimation` | `LauncherAnimationRunner.java:82,167-188` | `finish` is private with 3 call sites (inline risk). The 4-arg `setAnimation` drops its `Runnable`; hook the 5-arg |
| `getClosingWindowAnimators` | `QuickstepTransitionManager.java:888` | Fine. Its only caller did not decompile |
| `getWindowAnimationToHomeInternal` | `SwipeUpAnimationLogic.java:457` | Private; called once per target handle (`:619-628`) |
| `LauncherBackAnimationController.*` | `:52` | Every controller method is private. The real names are `initBackMotion`, `tryStartBackAnimation` (entered up to twice), `updateBackProgress`, `startTransition`, `onCancelFinished`, `finishAnimation`. Callbacks arrive on a binder thread and are posted to the main looper (`:158-190`) |
| `StateManager.*` | `statemanager/StateManager.java:280,349,397,424,580` | One generic class shared by `Launcher`, `RecentsActivity` and `RecentsWindowManager`: filter on the container. End is skipped on cancel and in arrange mode (`:219-234,401-406`) |
| `RectFSpringAnim.*` | `util/RectFSpringAnim.java:217,239,313,323,373,396,411` | `isEnded()` tiny; `maybeOnEnd()` private with 4 call sites. `cancel()` never delivers `onAnimationCancel`: every success listener reports success |
| `QuickstepLauncher.onActivityFlagsChanged(int)` | `uioverrides/QuickstepLauncher.java:1134` | The argument is the mask of **changed** bits, not the flags; read `getActivityFlags()` |
| `Launcher.onIdpChanged` | `Launcher.java:1857` | Tiny; hook the `NTLauncher` override (`NTLauncher.java:1309`) |
| `y8.e` | `y8/e.java:28` | Obfuscated; **no DexKit query today**. `b(Animator)`, `i()`, `Q(…)` and the boolean getters have no string |

Consequences for the plan:

- **R2 is too optimistic.** Release, `setEndTarget` and `RectFSpringAnim.start` are not guaranteed to fall in one frame: the verdict is deferred, and `animateToProgressInternal` can wait for `onRecentsAnimationStart`. The table must accept `SwipeRelease` without a target, followed later by `EndTargetChanged`.
- **R3 needs an abort event.** A pending record is created at `LaunchRequested`, which fires for launches that never animate. Without `LaunchAborted` (from `y8.e.B()` "onStartAppAbort" and the runner's null-animation exits) pending records leak, and rule 4 of §2.1 forbids removing them by timer.
- **R12 contradicts the table.** "Only hook methods the audit confirmed as not small" does not match `updateDisplacement`, the 1-arg `setEndTarget`, `onRecentsAnimationStartTimedOut`, `onIdpChanged`, or anything on `y8.h`.
- Lambda names (`lambda$onDragEnd$1`, `lambda$handleNormalGestureEnd$19`, `lambda$onGestureEnded$14`, the back stub's lambdas) change between builds; none may be hooked by name.

---

## 7. §6.2 Contracts: logical end before visual end

What runs at `maybeOnEnd()` (`RectFSpringAnim.java:239`) [code]: every animator listener gets `onAnimationEnd`, once per `start()`. The listeners are:

- `AnimationResult` (`LauncherAnimationRunner.java:70`): `finish()` → Shell finishes the transition.
- `AbsSwipeUpHandler$8` (`:818`): the recents finish path, after asking `y8.e.f(…)`.
- `AbsSwipeUpHandler$12` (`:3695`): `resetTaskVisuals`, `onSwipeUpToHomeComplete`.
- `FloatingIconView` (`QuickstepTransitionManager.java:965`, `LauncherSwipeHandlerV2.java:266`, `NTLauncherSwipeHandlerV2.java:119`): `mEndRunnable` → shows the original icon, then `finish`.
- `y8.e$d` (`y8/e.java:491`): `f0()` → `y8.l.f()`.
- `AnimatorBackState`, the CUJ listener, the listener-view remover.

### Closing — holds with caveat

- After the finish, Shell hides the app task and releases the leash. The closing window cannot be drawn any more. So "logically done" for a close must mean **app alpha is exactly 0**, not "close to the target with low speed" as §3 defines `isLogicallyDone`. Audit 09 B-6 had this right ("the app surface is invisible or on its final bounds"); the plan's channel interface lost it.
- The icon layer is a child of the launcher window, not of the leash. It survives the finish and can keep flying. The stretch on the leash dies with the leash; the icon layer carries its own.
- The split therefore works for closing if the app opacity curve reaches 0 before the contract ends. A spring on a bounded value never reaches 0; the channel needs a threshold and a `jump` to 0.
- The `FloatingIconView` listener must be separated from the rest: the others run at the logical end, its `mEndRunnable` only at the visual end. The plan says this in words ("Nothing 无论何时调显示，都被转成输入"); the hook point is `FloatingIconViewCompanion.setPropertiesVisible` (`views/FloatingIconView.java:541-544`) plus the private `finish` (`:234`).

Gaps after the logical end, which the plan does not cover:

1. **Input is open.** `y8.e` has reset and the launcher takes touches while the icon layer still flies and HomeScale still settles. The user can scroll the page, long-press the hidden icon, open a folder. `onTargetPositionChanged` no longer fires (the `RectFSpringAnim` has ended). The plan needs a rule: any touch-down on the launcher during the visual tail forces the visual end, or the adapter feeds the slot position every frame. ColorOS does both (scroll offset per frame, hide when off screen).
2. **`FloatingIconView` is recycled.** A new launch from the same or another icon obtains a floating view (`:276-399`) while the old flight's deferred `finish` is pending. The deferred call must be keyed to the record generation.
3. **`y8.e.O()`** ("touchOtherView", `y8/e.java:416`) calls `end()` on the closing flight. That is the stock snap; the plan handles it as `FlightEndRequested`.

### Opening — the split does not apply

- After `AnimationResult.finish()` the Shell finish transaction puts the app at its final bounds and removes the leash, with our matrix, crop, radius and stretch. Any remaining offset is a pop.
- So for an opening flight the logical end **is** the window's visual end: rect within ε of full screen, both genie rows settled, radius at the window's, app alpha 1. Only HomeScale and Blur can tail, and they are covered by the app.
- What the plan gains for opening is only a shorter placeholder (today `max(500, settle + 32)` never shortens it), i.e. input opens ≈50–150 ms earlier. That is worth having, but it is not "logical before visual".
- The 4-arg `setAnimation` drops its completion runnable (`LauncherAnimationRunner.java:184`), and `finish` runs part of its work on `UI_HELPER_EXECUTOR` (`:113`). End the placeholder animator; do not call `finish` directly.

The plan's §6.3 already says the earlier touch release is a behaviour change. It also shortens `y8.e.o()`'s touch swallow for launches, which interacts with the 300 ms navigation hold (`g()`) and the 1000 ms abort (`D`). Test "tap, then swipe at once".

---

## 8. §5.3 / §5.1 Size follows HomeScale; hand-over at the same rect

- Audit 09 D-2 (`ClipIconView.update` clamps the view scale to ≥ 1) is moot once the module's own layer draws the icon. Agreed.
- Doc 13 is one clip, one icon. Its own conclusion asks for a dock icon and a far-corner icon. The plan builds the closing target on it; mark it provisional.
- Is the hand-over rect exact?
  - The real icon is drawn by the `BubbleTextView` at integer view coordinates, under the workspace scale. HomeScale settles to within 1e-4, which is ≤ 0.1 px at 800 px from the centre. The position spring settles to within 0.5 px, so the last frame needs a `jump` of up to 0.5 px. A 0.5 px assertion is realistic **if the slot is read from the view at the hand-over**, not cached from record creation: the page can scroll and the layout can change during the tail (§7).
  - `getLocationBoundsForView` did not decompile (`views/FloatingIconView.java:755-827`); it calls `getIconBounds` (`:794`). The 9/236 inset the module uses today was measured on one grid size. Read the inset per record, as the plan says.
  - What is drawn must match too: the layer shows the visible square at the size the `BubbleTextView` draws (bitmap drawable incl. its normalisation), not the full-bleed adaptive icon. If the layer is rendered from a different drawable than the real icon (full-resolution adaptive vs. the cached bitmap), edges and shadow differ by a pixel or two at the swap. Render the final-size appearance from the same drawable as the view, or accept a visible but tiny swap.
  - The label is not hidden in stock (only the icon drawable and the dot are, `setIconVisible` / `setForceHideDot`), so there is no label fade to align. The dot reappears at the swap.
- "Size = slot size × HomeScale this frame" is a product, as the plan says. But the HomeScale pivot is the display centre, and the layer's centre stays on the rest slot: the layer and the home icon differ in position by (1 − s)·d until s = 1. That is doc 13's reading of iOS. It also means the assertion can only be checked at the very end.

---

## 9. §5.6 Cards

- **The setters propagate but do not redraw.** `RECENTS_SCALE_PROPERTY` sets `scaleX/Y`, writes `recentsViewScale` into each simulator, and ends in `updatePageOffsets()` (`views/RecentsView.java:655-669`). `TASK_SECONDARY_TRANSLATION` → `setTaskViewsResistanceTranslation` writes each `TaskView` and `recentsViewSecondaryTranslation` (`:593-595,4910-4925`). Neither calls `redrawLiveTile()`. `updatePageOffsets` did not decompile (`:2479-2484`); in AOSP it redraws the running task only while `mEnableDrawingLiveTile`.
  - During the release animation the shift animator redraws every frame (`applyScrollAndTransform`). After it ends, a rise that is still moving leaves the live window behind the card unless the channel calls `redrawLiveTile()` itself.
- **Stock writes the same properties in the same frames.** `createBackgroundToOverviewAnim` drives the scale as a function of the shift; `AnimatorControllerWithResistance` drives scale and translation above shift 1. `RECENTS_SCALE_PROPERTY` is a plain `FloatProperty`, not a multi-property. A second writer fights. The channel must hook the property's `setValue` and compose (find the class through the static field's run-time type; it is a numbered anonymous class).
- **The end of P1 overwrites.** A non-animated `goToState(OVERVIEW, false)` writes scale 1, offset 0, translation 0 and cancels state-element animations (audit 11 §2.3 point 4). A rise still running then is cut. Intercept `RecentsViewStateController.setState` for these properties.
- **P4b** (finger-driven resistance after a home hold) writes the same two properties from the finger. The plan does not say whether the rise composes with it.
- Audit 11 marks the `CARD_SLIDE` bypass **KEEP** (it removes a stock inconsistency: a static flag that is never reset per transition). M6's "删除各入口补丁" must not delete it.

Verdict: feasible, but "写在原生已有的两个属性上" understates it. It is three guards (property setter, state controller, P4c settle) plus an explicit redraw.

---

## 10. §2.1 Pure core

Realistic in outline. Android-typed data reduces to plain numbers: rects as four floats, the coordinate transform as scale + translate, views and leashes as opaque integer handles, time as a long.

Problems:

1. **Pure + immutable vs. zero allocation.** `step(state, event) → state'` with immutable data allocates per event; `SwipeMove` arrives 120–240 times a second. §7.2 promises a zero-allocation hot path. Pick one: a deterministic mutable core (same inputs, same outputs, replayable) is enough for every test in §8.1.
2. **"The transition table is total, checked by the compiler."** Kotlin checks exhaustiveness of one `when` over one sealed type. It does not check pairs. With three orthogonal regions, write one table per region; the product of A × B × N records × ≈40 events is not a table anyone can review.
3. **Pass-through must not be swallow-and-replay.** If a guard swallows Nothing's write and the core emits it at the next `frame(t)`:
   - writes made between frames (posted messages) land a frame late, or never if the driver is idle;
   - Nothing's code that reads the value back at once sees a stale view (§4d lists five such readers).
   In PassThrough the guard should call through and only observe. At the boundary into a take-over phase the adapter reports the current value in the event payload.
4. **The derived verdict needs the same rules as Nothing's** (`calculateEndTarget`, private, likely inlined). A mismatch between the derived verdict and the released target shows as home content doing one thing and the window another. The plan accepts this; the shadow mode in M1 must measure the disagreement rate.
5. **Build.** A source set without `android.*` in an AGP 9.5 app module with built-in Kotlin means a separate JVM Gradle module with the `kotlin-jvm` plugin (CLAUDE.md forbids only `org.jetbrains.kotlin.android`). The project has no tests today; M1 adds the first test infrastructure.
6. **Identity by "component + user + slot".** Whether a tap during a close is a reverse or a new launch is decided by Nothing (`y8.e.k(view)`, `reverseToOpen`), by its own matching. The core must take that decision as an event and not re-derive it from the key, or the two disagree for shortcuts and trampoline activities.

---

## 11. Contradictions, wrong numbers, deletions that remove something needed

### Contradictions with the research or the code

| Plan | Fact |
|---|---|
| §5.4: `y8.e.v()` is Nothing's "do not hide home" switch, "三个 getter 在用" | Animation state; two getters; `getVisibleElements` ignores it (§4a). The error comes from audit 10 headline 3 and was copied |
| §2.2: every source confirmed for thread and inlining | §6: twelve rows wrong or incomplete |
| §5.5: mode changes only at HomeAlpha = 0 or radius = 0 | Audit 10 §B also allows "the app window covers the screen". Without it the recents key and view-less launches cannot switch while covered |
| §5.5: two modes | Three placements exist (§3b) |
| §7.1 R9: clean up leftover layers by name prefix in the new process | Not possible, not needed (§2a) |
| §7.1 R8: "没有内容还没画好的窗口期" | Only with a low-resolution synchronous render (§2c) |
| §7.1 R12: only non-small methods are hooked | §6 |
| §2.5 / R7: `apply()` when the launcher does not draw | Reorders against frame-synced transactions (§5b) |
| §3: `isLogicallyDone` = near the target, low speed | Closing needs app alpha = 0; opening needs the full visual end (§7) |
| §5.3: one overdamped spring differs from today's curve by "最大相差 4%" (§10.5: "≤ 4%") | Audit 10 headline 4 says "within ≈2 %". The other figures check out: ζ 1.12, response 0.48 s gives roots 8.06 /s and 21.3 /s, 95 % at 431 ms |
| §2.4 / §5.4: Peek alpha 1, Away alpha 0.95 | Audit 10 §B: "Dragging, verdict home" 0.95. §5.3 gives no HomeScale target for Peek at all |
| §5.1 table | No rows for release to recents / last task / new task, live tile, recents-card launch, cancel, back drag (§1d) |

### Migration order

- **M2 cannot precede M3 and part of M6.** The Blur mode rule reads HomeAlpha, which the core does not own until M3; until then the only source is a view's alpha, which is what M2 deletes (`recentsShown`, `holdsOneLayer`). Card gating reads the mode, but Cards arrive in M6 and the attach animation is not guarded before that. Either move the mode switch to M3 and the card gate to a small guard in M3, or keep `holdsOneLayer` / `recentsShown` alive until M6.
- **M5 deletes `LaunchIconLift` and the window part of `LauncherAnimExpoHook`**, but:

### Deletions in §9 that remove something still needed

| Deleted | Still needed by | Evidence |
|---|---|---|
| `Timed` "及全部非 Fluid 路径", and the two global androidx hooks (§7.2) | The recents reflow patch (`settledReflow`), which §5.6 keeps "原样" until Cards replace it. Reflow springs are driven through `driven[…] = Slot(fixedTarget…)` and `Timed` | `LauncherAnimExpoHook.kt:1038,1065,723-738` |
| `ReleaseSpring` together with "the non-fluid paths" | The drawer hooks (kept outside the director, §10.8) use `SpringCurve` in fluid mode and `ReleaseSpring` in their non-fluid branch; that branch must be deleted in the same step, not left dangling. They do not use `Timed` | `LauncherAnimExpoHook.kt:517-524,561` |
| "各入口补丁" in M6 | `CARD_SLIDE` bypass, audit 11 verdict KEEP | audit 11 §1.3 |
| `LaunchIconLift` pool and `ready` / `drawing` | Fine, but its two KEEP items must be re-implemented: the `finish` deferral until SurfaceFlinger committed the hide (audit 09 §1.4, ≈1 in 5 closes lost the icon without it), and the re-anchor on a window-surface change | `LaunchIconLift.kt:95-149,277-290` |
| `ReleaseSpring` | Safe for SystemUI: it is referenced only by `LaunchHandoff`, `LauncherAnimExpoHook`, `WallpaperZoomFollow` and a comment in `SpringCurve`. CLAUDE.md's statement that SystemUI releases share it is stale | grep of `xposed/` |
| `holdsOneLayer` / `setBaseSurfaceOverride(null)` handling | `call(…, layer == null)` (deferred removal) is KEEP "if one-layer survives" in audit 10; Layered survives | audit 10 §1.1 |
| `HomePeek` per-frame rewrite | Fine only after §4b's missing writers are guarded; otherwise the home screen flashes hidden for a frame | §4 |

---

## A. Blocking problems (change the plan before coding)

1. **Window channel scope.** "Sole writer by swallowing at `SurfaceProperties`" is false for the start / finish transactions, predictive back and several other paths (§1a), and `getCurrentRect()` cannot reproduce stock (§1b). Redefine: in `track` mode the channel modifies stock's values (post-composed offset) and never rebuilds them; the channel replaces values only during its own flights; everything in §1d stays stock.
2. **Leash change at the launch → swipe seam.** The first frame of the new leash is drawn on a binder thread from a snapshot that cannot carry the genie (§1c). The plan needs a hook in `TransitionSmoothHelper.buildStartTransaction` fed from a thread-safe published output, or it keeps audit 09 D-8.
3. **Commit rule.** Replace "detect whether the launcher draws, else `apply()`" by "always invalidate + `applyTransactionOnDraw` while the surface is valid; `applyTransactionInOrder` otherwise" (§5b).
4. **End conditions per kind.** Closing: contract end at app alpha = 0. Opening: contract end = window visual end. Define what happens to the icon tail when the user touches the launcher (§7).
5. **Blur model.** Three placements, the "covered" condition restored, the live-tile z change and the attach animation gated explicitly (§3). "Identical at HomeAlpha = 0" must become "identical when the window buffer is otherwise empty".
6. **HomeAlpha interception points.** Drop `v()` and the getters; use `setWorkspaceProperty` / `applyChildState`, `y8.l.g/e/f`, `y8.w.c`, the two reveal animations including the un-decompiled end lambda; restore visibility explicitly (§4).
7. **Event table.** Fix the twelve rows of §6; add `LaunchAborted`; allow a release without a target; add DexKit queries for `y8.e`, `y8.l`, `y8.y` before M1's shadow mode.
8. **Migration order and deletions.** M2 depends on M3 and on a card gate; `Timed` and the androidx hooks cannot go before the reflow springs' user is replaced (§11).
9. **Pass-through semantics.** Call through and observe; never swallow-and-replay outside take-over phases (§10).

## B. Non-blocking risks

- Nothing's `getBgStatus()` gates in `Choreographer` and `ViewRootImpl` (§5a).
- Hooks on interface default methods and on numbered anonymous classes (§6).
- jadx failures hide four methods that may write home views or the leash (§4b).
- Icon buffer resolution and the async full-resolution drawable (§2c).
- The child layer is orphaned on every launcher stop (§2a).
- The derived verdict can disagree with `calculateEndTarget` (§10).
- Predictive back keeps its own scrim blur layer next to the Blur channel (§1a).
- Velocity estimated on a clamped clock (§5c).
- Earlier end of the launch placeholder changes `y8.e`'s touch and navigation gating (§7).
- `Hotseat` inner `MultiValueAlpha` channels and the keep-clear area (§4).
- Doc 13 is one clip; the closing target design rests on it (§8).
- Inertialization on bounded properties (alpha, radius) clamps, which makes the offset's decay non-smooth at the bounds.
- Hot hook on every `SurfaceProperties` setter for every surface in the process; prefer one hook on `SurfaceTransaction.forSurface`.

## C. Experiments that need the phone (schedule first in M0 / M1)

1. `getBgStatus()`: log both gates for the launcher at gesture start under a foreground app, and during a launch tail.
2. `postCallback(CALLBACK_INSETS_ANIMATION, …)` from the module: runs every frame, after androidx springs, and a view invalidated in it is drawn in the same frame (compare `Choreographer.getVsyncId()` with the frame's).
3. Commit ordering: alternate `applyTransactionOnDraw` and `applyTransactionInOrder` / `apply()` on a test layer moved 1 px per frame; look for repeats and backward steps in a 120 fps capture or in `dumpsys SurfaceFlinger --frametimeline`.
4. Icon layer prototype: child `SurfaceControl` + `setBuffer(HardwareBuffer)`, uniform scale, tall buffer, `setStretchEffect` directly on it. Check: the genie renders, the repeated row is not clipped, softness at 2–4× magnification, memory.
5. Layer survival: stop and restart the launcher (open an app, go home) and check whether the child is still on screen; confirm `isSameSurface` detects the swap.
6. Blur placement: one effect layer under the launcher surface at relative z −1 vs. `setBackgroundBlurRadius` on the base surface, screenshot diff with icons at alpha 0. Then the same layer at the top: diff again with icons at alpha 0 and each of: page indicator, sysui scrim, an attached card.
7. Live tile under Layered: release to recents within 100 ms of a pause and capture whether the app is blurred for a few frames.
8. Interface default hook: does a libxposed hook on `BaseContainerInterface$AnimationFactory.setRecentsAttachedToAppWindow` fire through `DefaultAnimationFactory`? Repeat after `cmd package compile -m speed-profile -f`.
9. Tiny methods after `speed-profile`: `updateDisplacement`, 2-arg `setEndTarget`, `onActivityFlagsChanged`, the `y8.e` methods. Count hits per gesture in shadow mode.
10. Start-transaction seam: log the thread and time of `TransitionSmoothHelper.buildStartTransaction` against `onRecentsAnimationStart` for a swipe that interrupts a launch; confirm the first frame of the new leash has no stretch.
11. Hand-over: log the layer's rect and the real icon's `getIconBounds` on screen at the swap for a dock icon, a top-row icon and a folder icon; high-speed capture of the swap frame.
12. Closing after the finish: confirm the icon layer keeps drawing after `finishController` and that the app surface is gone in the same SurfaceFlinger frame.
13. Opening: end the placeholder when the window is within 1 px and look for a pop at the Shell finish.
14. Derived verdict vs. `GestureState.mEndTarget`: disagreement rate over 100 recorded swipes.
15. Cards: write `TASK_SECONDARY_TRANSLATION` from outside during and after the release animation; check that the live window follows only with `redrawLiveTile()`.
16. A second iOS capture (dock icon, far corner) for doc 13.

## D. Simpler alternatives where the plan is over-engineered

1. **Window `track` mode = stock + offset.** Keep stock's matrix, crop, radius, alpha and layer; multiply the matrix by the decaying hand-over offset in the hook. No simulator reading, no coordinate-transform model, exact when the offset is zero, and it rides stock's own transaction.
2. **Narrow the Window channel to flights.** Open, close (gesture, button, back commit) and the launch → swipe seam. Leave release to recents / last task / new task, live tile, recents-card launch, quick switch, back drag, split, desktop and PiP stock. That is where the visible defects were; the rest has none recorded in the audits.
3. **One hook on `SurfaceTransaction.forSurface`** that returns a scratch `SurfaceProperties` for a guarded leash, instead of hooks on five setters for every surface.
4. **No draw detection.** Always invalidate while active.
5. **HomeAlpha through two unobfuscated funnels** (`setWorkspaceProperty`, `applyChildState`) plus four `y8` methods, instead of state getters whose values other code reads.
6. **Blur as one layer with three z positions**, if experiment 6 passes. Otherwise keep the audit's option E with the "covered" condition.
7. **Inertialization only where a representation changes**: the Window seam and the HomeScale pass-through boundary. A generic `handover` on every channel, with clamping rules for bounded values, is machinery for cases that do not exist.
8. **A deterministic mutable core** with per-region tables and a seeded random-sequence test, instead of pure functions over immutable state and a total product table.
9. **Icon layer per record, created at record start, released at record end.** No pool, no re-anchoring logic beyond one surface-change tap.
10. **Opening keeps a single end.** Drop the logical / visual split for opening; just end the placeholder at the window's settle.
