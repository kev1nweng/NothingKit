# 11 — Audit: `LauncherAnimExpoHook` and friends, and the authoritative events for a director

Date 2026-12-06. Read-only audit; no source changed. Scope: `LauncherAnimExpoHook.kt` (1109 lines), `DrawerBackHook.kt`, `LauncherGestureLeanHook.kt`, `LauncherTrace.kt`, the launcher entries of `DexQueries.kt`, and the decompiled Nothing launcher in `.local-research/nothing-launcher/sources` (paths below are relative to it; line numbers are jadx output lines).

Abbreviations: **Expo** = `LauncherAnimExpoHook.kt`; **fluid** = `LAUNCHER_FLUID_WINDOW` on (`FluidWindowHook.active`).

Evidence labels:
- **[V]** read by me in the module source or the decompiled launcher.
- **[A]** reported by a research sub-agent from the decompiled launcher, not re-read by me.
- **[INF]** inferred (usually from AOSP, where jadx failed).

jadx failed on these methods, so claims about their bodies are [INF]: `RecentsView.updatePageOffsets`, `AbsSwipeUpHandler.maybeUpdateRecentsAttachedState(boolean,boolean,boolean)`, `AbsSwipeUpHandler.onLauncherStart`, `NTQuickstepTransitionManager.configLaunchSpringAnim`, `QuickstepTransitionManager.createWallpaperOpenAnimations`, `FloatingIconView.update` (7-arg), `InputConsumerUtils.newBaseConsumer`, `TouchInteractionHandler.onInputEvent`. There is no resources directory, so every `R.dimen` value (fling threshold, pause speeds, stock stiffness) is unknown from these sources.

## 0. Findings that change the plan

1. **The "cards rise on entering recents" effect is removed by our own hook on the main path.** In stock, the only vertical rise on the from-app paths is `OvershootInterpolator(1.2)` on the gesture shift (`AbsSwipeUpHandler.java:1472`, [V]): the shift runs past 1, which drives the resistance half of the window and RecentsView controllers (cards shrink and move up, then return). `hookSwipeRelease` (Expo:806-830) replaces that interpolator for every end target. `SpringCurve` and `ReleaseSpring` are both built never to exceed 1 (`SpringCurve.kt` raises ω when the release rate exceeds it), so with the module on, a release from an app to RECENTS and the recents key from an app **never** rise. What the owner still sees comes from three unhooked or partly hooked places (§2). "Does not always play" is the sum of those, not a race in one hook.
2. **With fluid on, about a third of Expo is dead.** The three `RectFSpringAnim` springs are never started (`FluidWindowHook.kt:195-198`), so every window `Slot`, the `rates` computation in the `start` hook, `WINDOW_FOLLOW`, `SoftExpo`, `EaseOutExpo` for windows, the `ReleaseSpring` rebase path and the `Timed` non-`ios` branch are unreachable for windows. `hookAsyncSprings` is dead in both modes (`q9.a.f30356b` is constant false).
3. **`alphaAtRelease` is ignored in fluid mode.** `newTimed` returns the `ios` `Timed` before it looks at `slot.fade` / `slot.from` (Expo:329-334), and that `Timed` starts from the spring's own `mValue`, which Nothing set before our `view.alpha = released` write (Expo:594-595). The view gets the released alpha for at most one frame, then the spring writes its own start value. I did not run this on the phone; it follows from the code order and should be confirmed with a trace.
4. **The feature toggles are coupled but not declared so.** `HomePeek`, `LaunchHandoff`, `WindowModeTip`, `LaunchWindowFade`, `WindowVelocity`, `WallpaperZoomFollow` and `HomeScalePresenter` are all installed from `LauncherAnimExpoHook.install` (Expo:373-388, 603-604). With `LAUNCHER_ANIM_EXPO` off and fluid on, none of them exists and `FluidWindowHook` falls back to its no-recording path. The director should own installation; the toggle question in `launcher-director.md` §6.1 is really "one feature or two".
5. **`finishController`'s first argument is "to the launcher", not "to home".** It is true for HOME and for RECENTS ([A], `RecentsAnimationController.java`; Nothing's log label says `toHome`). The launch gate (Expo:963) therefore also arms after a finish to overview. A director event must read `GestureState.mEndTarget` to tell them apart.
6. **`StateManager.createAtomicAnimation` captures the duration before `prepareForAtomicAnimation`** (`StateManager.java:285-286`, [V]). On the two paths that use it for recents entry, hook (a)'s duration is silently ignored.

## 1. The table

Columns: what it does · why it exists · evidence for its numbers · is the reasoning right · verdict under the director. Verdicts: **KEEP** (Nothing contract), **MOVE → channel**, **REPLACE** (by a principled mechanism), **DROP**, **RE-MEASURE**.

### 1.1 Curves, constants and the `Timed` driver

| Item (Expo line) | What it does | Why it exists | Evidence for numbers | Reasoning correct? | Verdict |
|---|---|---|---|---|---|
| `DURATION_MS = 500` (78) | Length of every easeOutExpo tween | d1fccf5: one curve for all launcher transitions | Taste; copied into six SystemUI hooks as separate constants | As a taste choice, yes. As a system constant, no: nothing ties it to distance or speed | DROP with the non-fluid mode; in fluid mode it survives only as `LaunchHandoff`'s blend length and `LauncherBlurGate`'s crossfade base, which should take their time from the phase |
| `easeOutExpo`, `EaseOutExpo` (80-84) | The curve | same | — | — | DROP in the launcher if non-fluid mode goes; `DrawerBackHook` has its own copy (46) |
| `softExpo`, `SOFT_RAMP = 0.08` (93-107) | 40 ms linear speed ramp in front of easeOutExpo for starts from rest | 6c33e38: launch start hiccups (120 Hz switch, late first frame) landed on the curve's largest steps | "40 ms" is not measured against anything; the hiccup itself was observed, not timed | Symptom treatment. The cause is a curve with maximum speed at t = 0; a spring from rest does not have the problem | DROP (dead with fluid). Allocates a `Pair` per frame when live |
| `Timed` (114-209) | Replaces a spring's physics with a clock: expo, soft expo, crossfade, `ReleaseSpring`, or an analytic `Spring` | Grew by accretion: d1fccf5 → 6c33e38 (`soft`, `lead`) → 75f38dd (`release`) → ce6d7b5 (`fade`) → ff9910c (`ios`) | — | Five curve kinds in one class selected by flags is the "infer the phase from flags" problem in miniature | REPLACE by channel springs. Only the `ios` branch is live with fluid |
| `Timed.lead`, `MAX_LEAD_MS = 17` (155, 175, 247) | Shows launcher-drawn values one frame ahead | 6c33e38: launcher buffers reach the screen a frame after the window's transactions | The one-frame offset is asserted, not measured per path. `02-nothing-pipeline-map.md` §4 says `SurfaceTransactionApplier` merges the window transform into the launcher's own frame (`mergeWithNextTransaction`), which contradicts "a frame after" for the applier path | Doubtful. If the director writes surfaces with `applyTransactionOnDraw` (design §3.4) both land in one SF transaction and the lead becomes an error of one frame the other way | RE-MEASURE once (frame-accurate capture of window edge vs icon scale), then either DROP or make it a property of the output stage, not of each curve |
| `MAX_STEP_MS = 20` (174, 244) | A long frame advances the curve by at most 20 ms | A ≈60 ms stall on the frame after a release made the curve jump 540 px (CLAUDE.md) | The stall was observed; 20 is "a bit over two 120 Hz frames". `UnlockZoomHook` uses 50 for a different stall | Trade-off, not a fix: it turns a position jump into a time stretch. Not applied on the `ios` branch (154 adds raw `dt`), so fluid mode already behaves differently | MOVE → FrameLoop as one documented policy (clamp dt, same value for every channel). Also find the stall: `LauncherGestureLeanHook` suggests where to look |
| Rebase rule (165-170): retarget moved more than half the distance → restart from here with `ReleaseSpring(velocity / distance)` | Tells a real retarget (`reverseToOpen`) from the icon tracking the workspace | 67e00ad | The 0.5 threshold is arbitrary | Heuristic stand-in for an event the director gets directly (`RectFSpringAnim.reverseToOpen`, `onTargetPositionChanged`) | DROP (dead with fluid; the `ios` branch retargets on any change above 1e-4) |
| `TEN_LN2`, `EXPO_RATE` (211, 250) | Derivative constants | — | Exact | Yes | DROP with expo |
| `IOS_SYSTEM = SpringCurve.SYSTEM` (220) = ζ 1.0, response 0.336 × 0.8 | Pace of shift releases, home → recents, drawer, reflow in fluid mode | ff9910c | 0.336 is iOS 26.1's non-gesture close (`01-ios26-spec.md`). The × 0.8 (`FluidWindowHook.SPEED`) is taste. iOS uses different values for the switcher (0.845 / 0.531 quick switch) | Borrowing the button-close spring for five unrelated transitions is a simplification, not a measurement | RE-MEASURE per transition against the spec table; keep as the default |
| `IOS_LAUNCH = (1.0, 0.295)` (221) | Recents card → app | ff9910c | 0.295 is the fitted opening *scale* response of the icon launch (CLAUDE.md). iOS's switcher-to-app is 1.0 / 0.336 in the plan table | Inconsistent with our own spec table | RE-MEASURE |
| `IOS_HOME_ALPHA = 0.95` (226) | Home screen opacity behind an app | iOS `SBHomeScreenViewController` | From the decompiled spec | Yes | MOVE → HomeAlpha as a phase target |
| `CROSSFADE_PART = 0.7` (232) | Home fade runs a smoothstep over 350 ms | ce6d7b5: on the window's expo the icons were half in after ≈50 ms | Taste | Fine as a number; wrong as a place (three files read it) | MOVE → HomeAlpha; dead in `Timed` with fluid, still read by `LauncherBlurGate:250` |
| `frameMs()` (239-241) | Reflective `Choreographer.getFrameIntervalNanos` | For back-dating and lead | — | Reflection per call; called once per spring start | MOVE → FrameLoop (it has the frame interval) |
| `WINDOW_FOLLOW = 0.37` (253) | Window speed as a share of the finger's when no recording exists | 75f38dd | One measurement of the window centre in one swipe. CLAUDE.md also says Nothing's tracking moves the window "at up to 0.9× the finger" | The two numbers disagree, which is expected: the ratio depends on scale and position along the drag. A single constant cannot be right | DROP (fallback of a dead path). The director should make "no velocity recording" impossible by owning the recording |
| `HomeKind.FADE (1.0, 0.23)`, `DEPTH (0.776, 0.574)` (321-324) | iOS home-screen opacity and blur springs | iOS 26.1 spec | From the decompiled spec, then × `SPEED` 0.8 | The source is good. The × 0.8 on a perceptual fade is unverified | MOVE → HomeAlpha / Blur as phase curves |

### 1.2 Cross-module globals

| Item | What it does | Why | Reasoning correct? | Verdict |
|---|---|---|---|---|
| `releasing` (260, 832, 844) | Finger velocity, valid only while `animateToProgressInternal` runs, read by the `RectFSpringAnim.start` hook | Nothing starts the swipe-home springs with `new PointF()` | Correct observation ([A]: `AbsSwipeUpHandler` passes zero velocity). Call-stack-scoped global; `FluidWindowHook.release` (401-408) duplicates it with a second hook on the same method | REPLACE: `GestureRelease(endTarget, velocity)` event; one hook |
| `momentumUntil`, `MOMENTUM_WINDOW_MS = 200` (311-313, 666, 701, 779, 871) | "A window spring started with speed within the last 200 ms, so background springs started now belong to that release" | 6c33e38 / 75f38dd: the home-side springs start from a different call than the window's | A wall-clock guess at a causal link. It fails silently if the main thread stalls 200 ms between the two starts, and it mislabels an unrelated launch started inside the window. With fluid it still decides the `doAnimationFrame` back-dating for FADE/DEPTH (714) and `homeReleaseRate()` | DROP. The phase (`ReturningHome`, with its release velocity) is the link |
| `releaseRate` / `homeReleaseRate()` (281-285) | Window's shrink rate, handed to the home-screen springs | 53e20ff | Only consumer is `WallpaperZoomFollow.startHome` (non-iOS branch). Set to `EXPO_RATE` for any moving start (665), a second meaning for the same variable | DROP (non-fluid only) |
| `alphaAtRelease` (277, 834-840, 593-595) | Workspace / hotseat alpha at release, written back after Nothing's fade call | ce6d7b5 / edf4d0d: Nothing sets NORMAL (alpha 1) and then fades from 0.5 *because* alpha is 1 | Root cause is right ([A]: `y8.l.g` picks its start value from the current alpha when it differs from the target). The patch is a write-back after the fact, and in fluid mode it is overridden a frame later (finding 3) | REPLACE: HomeAlpha is the only writer; `y8.w.c` is neutralised, so there is nothing to write back |
| `fadeSprings`, `cancelFade` (266-271) | Lets `HomePeek` cancel Nothing's alpha springs | dbca977 | Reflection `getMethod("cancel")` per call; exists only because two writers share the alpha | DROP with the single writer |
| `LauncherBlurGate.depthTweened = true` (627) | Tells the blur gate the depth falls on our curve | cfcc8cc | A flag describing which hook happened to install | DROP (M2) |
| `LauncherBlurGate.iconsHiddenAtRelease` (838): `alpha < 0.5` | Decides whether the blur clears on the icon crossfade | cfcc8cc | Reads a view's alpha to infer what the gesture did. 0.5 is arbitrary | REPLACE: the HomeAlpha channel knows its value |
| `driven` map (354) | Which androidx springs we drive | — | `Collections.synchronizedMap(WeakHashMap)`; looked up twice per spring per frame for **every** androidx spring in the process | DROP with the per-frame hook (below) |

### 1.3 Hooks on Nothing's and androidx's code

| Item (Expo line) | What it does | Why | Reasoning correct? | Verdict |
|---|---|---|---|---|
| `RectFSpringAnim.start` hook (658-705) | Registers the three springs as window slots; computes per-axis release rates from `WindowVelocity` | 75f38dd, 43ed562 ("never grow before shrinking": scale rate clamped ≥ 0) | Sound for the non-fluid mode. With fluid the springs never run: the block still executes on every flight (reflection, `WindowVelocity.velocity()`, three list allocations) and its only live output is `releaseRate` / `momentumUntil` | DROP. `FlightStart` is a director event raised by the factory method that built the anim (§3.9), not by sniffing spring velocity |
| `DynamicAnimation.doAnimationFrame` hook (710-719) | Back-dates `mLastFrameTime` one frame so a released spring moves on its first frame | CLAUDE.md: androidx's first frame only stamps the time | Correct about androidx. Hooking a method every androidx animation in the launcher calls every frame, to fix the first frame of three springs, is the wrong granularity | DROP: channels evaluated from a start timestamp have no first-frame hole. ColorOS does the same thing explicitly (`setCurrentPlayTime(one frame)`, `04-coloros-oxygenos.md`) |
| `SpringAnimation.updateValueAndVelocity` replacement (721-749) | Per frame: steps our curve, writes `mValue` / `mVelocity`, returns "finished" | d1fccf5: keep Nothing's objects, end listeners and state machine, change only the motion | It works, and it keeps contracts for free. Cost: a global per-frame hook, about ten reflective field operations per driven spring per frame, boxing of the `long` argument and the `Boolean` result, and the motion is still expressed as "a spring's value" that Nothing's code owns | REPLACE. With fluid, the live users are: `y8.w` alpha (×2 views), `y8.j` depth, reflow springs. HomeAlpha and Blur should cancel Nothing's spring and write the property; reflow is a Cards concern (below) |
| `endRequested` → hand back to physics (724-727) | `skipToEnd` works | b843530 | Yes | Goes away with the replacement |
| `hookAsyncSprings`, `asyncHolders` (370, 752-794), `DexQueries.SPRING_HOLDER` | Same treatment for Nothing's async engine `z8.j` / `z8.m` | 0-day coverage | The engine is dead: `q9.a.f30356b` is a constant false ([A], and both earlier reports). The query still runs in the start-up analysis and can fail the grid on an OS update for no benefit | DROP now, independent of the rewrite. Also the only user of the boxing `Timed.step` |
| `hookWorkspaceZoom` fade hook (591-601), `DexQueries.ZOOM` | Marks `y8.w`'s alpha spring as a driven slot | beea1e7, ce6d7b5 | See `alphaAtRelease`. The 0.5 → 0.95 retarget is done per frame at 736 by rewriting the target | MOVE → HomeAlpha: intercept `y8.w.c` (alpha) and return without starting the spring; record "Nothing wants the home screen dimmed / restored" as input |
| `hookWorkspaceZoom` scale hook (607-617) | Skips `y8.w.l`, forwards the target to `WallpaperZoomFollow` | a4e52a1: one writer for the scale | Correct, and already the shape the design wants. On failure it falls back to `chain.proceed()`, which re-creates the second writer | KEEP the interception, MOVE the forwarding → HomeScale input. No fallback to the stock writer |
| `hookDepthSpring` (624-633), `DexQueries.DEPTH_SPRING` | Marks `y8.j`'s spring as a driven slot | beea1e7 | Same pattern as the fade. Note `DepthController.setState` skips its own write while this spring runs toward 0 (`y8.e.w()`, [A]); if the director stops the spring from running, that guard changes meaning | MOVE → Blur: intercept `y8.j.c(from, to)`, do not start it, and check the `w()` / `i()` callers |
| `hookSwipeRelease`: duration and interpolator (806-830) | 500 ms expo for all targets; `SpringCurve` / `ReleaseSpring` at the finger's rate for RECENTS / LAST_TASK / NEW_TASK | d1fccf5, b1b1c4e, ff9910c | The rate maths is right (`-vy / dragLength` is shift per ms). Three problems: (1) it deletes the stock overshoot that *is* the card rise (finding 1); (2) for HOME and REJECT_HOME it still passes 500 ms / expo, whose consumers (`createHomeAnimationFactory(duration)`, the parallel anim, `mCurrentShift` for REJECT_HOME) nobody has checked in fluid mode; (3) it overrides the stock rule that raises a RECENTS duration to the page scroller's (`AbsSwipeUpHandler.java:1500-1519`, [A]) | MOVE → Window (shift as a channel) and Cards. RE-MEASURE (2). The Cards channel must re-create the rise deliberately (§2.3) |
| `onGestureStarted` hook (850-857) | `WindowVelocity.begin()`, `HomePeek.begin()` | 75f38dd, edf4d0d | Fine. Fires after touch slop, or at once for a continued gesture ([A]) | KEEP as the `GestureStart` forwarder |
| `onGestureEnded` hook (859-864) | `WindowVelocity.end()` | 75f38dd | Fine; `animateToProgressInternal` calls `end()` again (833) | Merge into `GestureRelease` |
| `createWindowAnimationToHome` hook (869-874) | Opens the 200 ms momentum window | 6c33e38 | See `momentumUntil` | DROP |
| `hookChangedLaunchTarget` (886-924), `DexQueries.REMOTE_TRANSITION_WRAP` | An OPEN transition whose only fullscreen standard task is a CHANGE with `FLAG_MOVED_TO_TOP` is marked TO_FRONT; its leash is hidden in the start transaction | f1e0902: tap in the ≈20 ms between the launcher's finish and WM's commit | The diagnosis is documented with a reproduction loop. Risks: the leash is set to alpha 0 and nothing in this hook guarantees a later alpha 1 if the runner then plays no animation (animators off, detached view → `setAnimation(null)`); "exactly one moved task" silently skips other shapes; the constants are hidden-API values copied by hand | KEEP as a Contract, behind the gate below. Its log line (919) is the evidence: if it never fires once the gate is in, it is only a fallback. Add an alpha-1 guarantee on the null-animation branch |
| `hookLaunchAfterHomeFinish` (926-998), `HOME_FINISH_WAIT_MS = 300` | From `finishController(true, …)` until Shell's result runs `mPendingFinishCallbacks`, `Launcher.startActivitySafely` returns an empty `RunnableList` and re-issues the launch one frame later | d77eafb: the CHANGE fix repaired the motion but the wallpaper stayed black | Correct and well shaped: it waits on the authoritative signal ([A]: `RecentsAnimationController$1.send` → main → `executeAllAndDestroy`). The 300 ms is a watchdog with no measurement behind it; ColorOS uses 300 / 500 ms debounces and a 1500 ms finish timeout for the same class of problem. It also arms after a finish to overview (finding 5), harmlessly. Nothing has no cover here: `y8.e` has already reset by then | KEEP, expressed as a phase rule: `LaunchRequested` while `ReturningHome` and finish sent but not committed → queue until `RecentsFinishCommitted` + 1 frame; watchdog stays. The "+1 frame" (955) is asserted ("Shell reports before WM applied it everywhere"); RE-MEASURE whether it is needed |
| `hookRecentsLaunch` (1008-1027) | `composeRecentsLaunchAnimator`: duration and interpolator of the whole set | d1fccf5, ff9910c | Sets one interpolator on an `AnimatorSet`, flattening the per-property timing AOSP builds inside it. `IOS_LAUNCH` value questioned above | MOVE → Cards / Window (`Launching` from `Overview`). RE-MEASURE the value |
| `hookRecentsReflow` + `settledReflow` + `buildingReflow` (364-367, 1029-1068, 744) | Each reflow spring goes straight to the chain's final translation on its own curve; a settled spring ignores its leader; `speedUpSpringsToEnd` hands springs back | 1b65279 (chasing compounds into a soft start), b843530 (rapid dismisses), ff45968 (double end → `SpringSet` count negative → cards one slot off, wrong task dismissed) | Each fix is correct for the bug it names, and ff45968 is a correctness bug we introduced by ending springs early. The mechanism costs two **global** hooks (`SpringAnimation.animateToFinalPosition`, `setSpring`) for one screen, plus identification of "reflow springs" by "any spring given a force while this method is on the stack" | REPLACE in M6: the Cards channel animates the card translations itself and calls the set's end once. Until then KEEP exactly as is: this is the one place where a regression dismisses the wrong task |
| `hookHomeToOverview`: `CARD_SLIDE` bypass (1075), `DexQueries.CARD_SLIDE` | `y8.s.a` returns its input | 44378a9: Nothing's PathInterpolator made most of the slide happen in a few frames | Stronger justification than the commit gives: `y8.s`'s enable flag is a static that is set true on every NORMAL / HINT → OVERVIEW prepare and false only on some overview → home runs, never reset per transition ([A], `y8/s.java`, `RecentsAtomicAnimationFactory.java:105,190`). Stock therefore shapes the from-app attach slide or not depending on history | KEEP the bypass (it removes a stock inconsistency); MOVE ownership → Cards |
| `hookHomeToOverview`: config rewrite (1087-1107) | For NORMAL / HINT / HINT_TWO_BUTTON → OVERVIEW: duration, and every non-instant slot gets one curve | 44378a9, ff9910c | Partly effective: duration is ignored on `createAtomicAnimation` paths (finding 6); from-states other than the three are not covered; the "instant" test (`getInterpolation(0.01) < 0.99`) is a probe, not an identity check; null slots keep their defaults. On gesture nav this transition has no vertical card motion to shape at all (§2) | REPLACE by the Cards channel keyed on `EnteringOverview` |
| `hookDrawer`, `DragFilter`, `MAX_DRAG_SPEED = 1/150`, `ATOMIC_OPEN_MS = 400`, `ATOMIC_CLOSE_MS = 300`, `FILTER_DRAWER_CLOSE = false` (399-578) | Drag rate limit; release on the finger's rate; fades spread over the whole progress; atomic durations | dbddc28, d1ef33f, e24f37b, b3aae1f | The slice-spreading is a real fix for a stock defect (blur 0–0.3, fade 0.3–0.8 pop on fast swipes). `MAX_DRAG_SPEED` deliberately breaks 1:1 finger tracking for "extreme flicks"; the threshold is unmeasured and `DragFilter` uses `System.nanoTime()` for its first frame and the Choreographer time afterwards (430, 439). The close half is dead code behind a constant. It deoptimizes every declared method of three classes (574-577), which is broad | Keep **separate** from the director for now (design §6.2 is right): it shares no property with the window flights except depth. Two conditions: the drawer must raise `StateChange` events so the Blur channel knows about ALL_APPS, and `ANIM_DEPTH` must be written through the Blur channel, not by Nothing's `DepthController` animator. DROP `FILTER_DRAWER_CLOSE` and the `open = false` branch. RE-MEASURE `MAX_DRAG_SPEED` (is the jump it hides still there?) |
| `install` (372-393) | Installs eleven sub-hooks and five other objects | — | `LaunchHandoff.install` is called twice (378, 384); it guards itself, so the second call is dead. `LauncherTrace.install` first | Director owns installation |

### 1.4 `DrawerBackHook.kt`

| Item (line) | What it does | Why | Evidence | Verdict |
|---|---|---|---|---|
| `onBackProgressed` → null (55) | No predictive shrink of the drawer | 9e36bb9: the close started from a shrunken drawer | Behavioural choice; drops predictive back feedback entirely | KEEP separate; it is a product decision, restate it in the feature summary |
| `PULLBACK_SCALE = 0.96` on easeOutExpo (36, 77-83) | Lighter rubber band on swipe-home from the drawer | 7b9b8ad | Taste. Identifies the animated float by "the object `getAllAppScale()` returned while `initCurrentAnimation` is on the stack" (62-92) | KEEP separate. The stack-scoped flags (`inHomePullback`, `inBack`) are the same pattern as `releasing`; acceptable here because both are synchronous and single-threaded |
| `CLOSE_MS = 300`, slot rewrite inside `onBackInvoked` only (35, 98-134) | Back from the drawer gets expo with spread fades | 9e36bb9: the config is still flagged user-controlled, so Nothing applies drag interpolators to a timed animation | Root cause documented and plausible; not re-verified here | KEEP separate. In fluid mode this still uses easeOutExpo while the drawer's other transitions use `IOS_SYSTEM`: inconsistent, pick one |
| Overlap with `hookDrawer(open = false)` | Both rewrite `applyAllAppsToNormalConfig` | — | Only one is live (`FILTER_DRAWER_CLOSE` false) | Delete the dead one |

### 1.5 `LauncherGestureLeanHook.kt`

| Item (line) | What it does | Why | Evidence | Verdict |
|---|---|---|---|---|
| `getTrimmedStackTrace` → tag (28-30) | Skips a full stack format per state change | e43fa62: simpleperf, ≈4 % of gesture input handling | Measured, method documented in CLAUDE.md | KEEP, independent of the director |
| `getWindowCornerRadius` cache (40-60) | Caches by display id and `Configuration.hashCode()` | same, ≈4 % | Measured | KEEP. Two notes: `Configuration.hashCode()` can collide, and an overlay change that alters the radius without changing the configuration would serve a stale value; the hook is on a framework static, so it applies to every caller in the launcher process |

### 1.6 `LauncherTrace.kt`

| Item | Verdict |
|---|---|
| Compile-time `ENABLED = false` | Agree with design §6.3: make it a debug pref. |
| Hooks 30-odd methods and deoptimizes each when on | Changes timing and inlining of exactly the code under test; say so in the trace header. |
| `setDepth` hook builds a `Throwable` and maps its stack on every depth write | Fine for a debug aid; never ship enabled. |
| Under the director | Most of its targets become director events. The trace should log `Director.on(event)` and channel outputs from one place; the per-method hooks can go, except the `setDepth` caller signature, which is the tool for finding stray writers. |

### 1.7 `DexQueries` used by the launcher hooks

| Query | Target | Robustness | Verdict |
|---|---|---|---|
| `BLUR_GATE` | `q9.a.c()` | By call sites in two unrenamed classes | KEEP |
| `ZOOM` | `y8.w` fade / scale + spring fields | By a Kotlin cast string | KEEP; the director needs both methods as interception points |
| `DEPTH_SPRING` | `y8.j.c(from, to)` + spring | By shape (two floats, `animateToFinalPosition`, a `DepthController` field) | KEEP |
| `CARD_SLIDE` | `y8.s.a` | By signature among `RecentsView.updatePageOffsets`' invokes | KEEP |
| `REMOTE_TRANSITION_WRAP` | `t3.s$a.startAnimation` | By log string | KEEP |
| `SPRING_HOLDER` | `z8.m` | By string | DROP (dead engine) |
| Missing | `y8.e` (AppAnimationController), `y8.l` (`e`, `f`, `g`, `h`) | Both have stable log strings (`"AppAnimationController"`, `"LauncherContentAnimManager"`, per-method logs; §3.11) | ADD for the director |

## 2. Entering recents: paths, what moves the cards, what we cover

Hooks today: **(a)** `prepareForAtomicAnimation` config rewrite, **(b)** `animateToProgressInternal`, **(c)** `y8.s.a` bypass, **(d)** `composeRecentsLaunchAnimator` (an exit, listed for completeness).

### 2.1 Mechanisms ([A] unless marked)

- **Shift overshoot** [V]: `handleNormalGestureEnd` picks `OvershootInterpolator(1.2)` when the end target is RECENTS (`AbsSwipeUpHandler.java:1472`; grid layouts get AccelerateDecelerate, keyboard focus its own). `mCurrentShift` above 1 feeds the *resistance* half of two `AnimatorControllerWithResistance` objects: the window's and RecentsView's (`RECENTS_SCALE_PROPERTY` down, `TASK_SECONDARY_TRANSLATION` up; params `FROM_APP(0.75, 0.5, 1.0)`). Amplitude is proportional to (1 − shift at release); released at or above shift 1 there is none, or the cards dip.
- **State animation, gesture navigation** [V for the branch]: NORMAL / HINT → OVERVIEW animates only `ADJACENT_PAGE_HORIZONTAL_OFFSET` 1 → 0 (slot 7, Nothing: LINEAR + `y8.s`). Scale target and start are both 1, secondary translation both 0. Slots 6 and 8 carry `OvershootInterpolator(1.2)` but have nothing to animate unless a previous resistance left a non-zero value. `OverviewState.getTransitionDuration` is 500 ms with gestures.
- **State animation, three-button**: `RECENTS_SCALE_PROPERTY` is preset to 1.33 and animated to 1 with overshoot, 250 ms: a real bounce.
- **Finger-driven resistance after a home hold**: `NoButtonNavbarToOverviewTouchController` builds `mOverviewResistYAnim` only in the *success* callback of `goToState(OVERVIEW)`. After that, further upward finger travel scales the cards toward 0.75 and moves them up; sideways or downward travel sets `translationX/Y × 0.25`. Release settles with a `ViewPropertyAnimator` (AccelerateDecelerate, `max(80, dp / 0.8)` ms) plus `createAtomicAnimation(OVERVIEW, OVERVIEW)`.
- **Attach spring**: adjacent cards slide in through state-element animation 1, a spring with ζ 0.8 / stiffness 250 over 300 ms (`RecentsAtomicAnimationFactory.java:130`), started by `setRecentsAttachedToAppWindow`. It is horizontal and under-damped.
- **Launcher-side playback controller**: `createBackgroundToOverviewAnim` (scale `maxScaleForFullScreen` → 1, fullscreen progress 1 → 0, LINEAR in the shift). At the end its end action calls `goToState(OVERVIEW, false)`: non-animated, and it cancels all state-element animations.

### 2.2 Paths

| # | Path | Chain | What moves the cards | Rise in stock | Hooks reached | With the module |
|---|---|---|---|---|---|---|
| P1 | Swipe from an app, release to RECENTS | `handleNormalGestureEnd` → `animateToProgressInternal` → shift → resistance controllers → `goToState(OVERVIEW, false)` | shift s₀ → 1, ≤ 350 ms, overshoot 1.2 | Yes, ∝ (1 − s₀) | (b); (c) on the attach spring | **Rise removed** (curve cannot exceed 1) |
| P1a | Adjacent cards attach (inside P1 / P2 / P7) | `maybeUpdateRecentsAttachedState` → `setRecentsAttachedToAppWindow` | offset → 0, spring ζ 0.8 k 250 | Horizontal overshoot | (c) only | Unhooked timing; snaps if the final `goToState` cuts it, which a shorter (b) makes more likely |
| P2 | Recents key with an app in front | `OverviewCommandHelper.startRecentsTransitionWithEndTarget` → synthetic `onGestureEnded(0, …)` → P1 | shift 0 → 1, 350 ms, overshoot | Yes, the largest (≈5 % of the travel) | (b) | **Rise removed** |
| P3a | Recents key on home, gesture nav | `switchToRecentsIfVisible` → `goToStateAnimated(NORMAL → OVERVIEW)` | offset 1 → 0 | No | (a), (c) | Covered; nothing to rise |
| P3b | Same, three-button | same | scale 1.33 → 1, overshoot, 250 ms | Scale bounce | (a) | Bounce replaced by our curve |
| P3c | Recents key from ALL_APPS, edit, folder states | same; no `prepare` branch | LINEAR defaults, 500 ms | No | none | Miss |
| P4 | Swipe up and hold from home | `onMotionPauseDetected` → `goToState(OVERVIEW, true)` from HINT_STATE | offset 1 → 0, 500 ms | No | (a), (c) | Covered |
| P4b | Finger keeps moving after P4 succeeded | `mOverviewResistYAnim.setPlayFraction` | finger-driven scale down + translation up | Only if still dragging after the animation's success | none | **Conditional**: depends on (a)'s duration and on the finger |
| P4c | Release after P4b | `animate().translation(0)` + `createAtomicAnimation(OVERVIEW, OVERVIEW)` | settle, LINEAR, ≥ 80 ms | No overshoot | none | Miss |
| P5 | Quick switch from home, then pause | `createAtomicAnimation(NORMAL, OVERVIEW, 300 ms)` | scale → 1 and secondary translation → 0 with overshoot from the resisted values | Yes | (a), interpolators only | Duration stays 300 (captured before `prepare`) |
| P6 | BACKGROUND_APP → OVERVIEW | playback controller + non-animated `goToState` | scale as a function of the shift | Only via P1 | none | (a) never sees BACKGROUND_APP; the check for it would be dead code |
| P7 | Quick switch ending in RECENTS | P1 with a continued gesture; adds the page scroller | as P1 | As P1 | (b) | As P1 |
| P8 | OVERVIEW_MODAL_TASK / SPLIT_SELECT → OVERVIEW | `goToState(OVERVIEW)`, no branch | LINEAR defaults | No | none | Miss (not a real entry) |
| P9 | Swipe interrupting a launch | `mOpenSmoothToRecents`, then P1 | linear blend, then shift | As P1 | (b), `LaunchHandoff` | As P1 |

No Nothing-specific card animator with translationY or scale exists at overview entry ([A]: searched `RecentsView`, `y8.s`, `y8.r`, `y8.t`).

### 2.3 Why the owner sees it "sometimes", and what the Cards channel should do

With the module on, a vertical rise can only come from P4b (needs the finger still moving up after the state animation succeeded), P5, and P3b. It never comes from P1, P2 or P7, which are the common ones. So the effect is path- and finger-dependent by construction.

Other conditions that drop it even in stock ([A]): release at shift ≥ 1; a touch during the settle (the input-proxy callback ends the running animations); `mLauncherTransitionController` null (launcher not drawn yet: the window overshoots, RecentsView does not); cards already attached during the drag; `hasTaskViews()` false at `prepare` time (slot 9 becomes a fade); `StartAnimRunnable` dropped because another animation became current in the posted message; animators disabled; launcher not started.

For the Cards channel:
1. Define the rise as a channel output on entering `EnteringOverview`, driven through the two properties stock already uses (`TASK_SECONDARY_TRANSLATION`, `RECENTS_SCALE_PROPERTY`, both with the simulator's mirror for the live window), not as an interpolator that overshoots a progress value. Then it does not depend on s₀ or on which path ran.
2. Neutralise the stock sources so they do not add to it: the overshoot at `AbsSwipeUpHandler.java:1472` (already replaced by (b)), slots 6 and 8 in `prepareForAtomicAnimation`, and the P4c settle.
3. Decide explicitly what P4b is: either keep it as finger-following resistance (then the channel's rise must compose with it), or drop it.
4. The end of P1 is a non-animated `goToState(OVERVIEW, false)` that writes scale 1 / offset 0 / translation 0 and cancels state-element animations. A channel still running at that moment will be overwritten once; intercept `RecentsViewStateController.setState` for the three properties or re-apply after it.
5. For the atomic paths the director cannot rely on `StateAnimationConfig.duration`; hook `StateManager.createAtomicAnimation` and `goToStateAnimated` and take over the three RecentsView properties with flag 2 (`SKIP_OVERVIEW`).

## 3. Authoritative events

All on the launcher main thread unless stated. "Tiny" means a likely inlining target after `speed-profile`: hook a caller or deoptimize its callers. Details behind each line are [A]; items I checked are marked [V].

### 3.1 Gesture start

- Input arrives on main through `InputMonitorCompat` with the main Choreographer. `TouchInteractionHandler.onDispatchInputEvent` holds navigation events while `y8.e.g()` is false (less than 300 ms since an icon click) and replays them later.
- `OtherActivityInputConsumer.startTouchTrackingForWindowAnimation(long)` (private, two callers): creates the handler (`NTLauncherSwipeHandlerV2` when `y8.e.N()`, else `LauncherSwipeHandlerV2`) and starts or continues the recents animation. Returns early while `y8.e.n()` (OPEN_WAITING): a new swipe is refused.
- **`AbsSwipeUpHandler.onGestureStarted(boolean isLikelyToStartNewTask)`** (`@UiThread`, about 12 statements, safe to hook): fires after touch slop, or immediately for a continued gesture. It can precede or follow `onRecentsAnimationStart`; check `mRecentsAnimationTargets != null`.
- **App or home?** `AbsSwipeUpHandler` is created only for a swipe that starts over an app (and synthetically for the recents key). With the launcher focused, `LauncherInputConsumer` proxies touches to the drag layer, and the swipe is handled by touch controllers: `NoButtonQuickSwitchTouchController`, `NavBarToHomeTouchController`, `NoButtonNavbarToOverviewTouchController` (NORMAL → HINT_STATE → OVERVIEW), `PortraitStatesTouchController` (drawer). Authoritative from-home hooks: `AbstractStateChangeTouchController.onDragStart(boolean, float)` / `onDragEnd(float)` and the two `NoButton…` controllers' overrides, plus `StateManager` events. Inside a handler, `mGestureState.getRunningTask().isHomeTask()` is true only for the synthetic recents-key case.
- Design consequence: `launcher-director.md` §3.1 lists one `GestureStart` from `onGestureStarted`. It needs a second source for home-origin swipes; today's `WallpaperZoomFollow` already hooks `AbstractStateChangeTouchController.onDragStart` for that reason.

### 3.2 Moves

- Per MOVE (past the window-move slop): `setCurrentVelocityPxPerMs(v)` → **`AbsSwipeUpHandler.updateDisplacement(float)`** (virtual, three lines, hookable) → `SwipeUpAnimationLogic.updateDisplacement` → `mCurrentShift.updateValue` → `onCurrentShiftUpdated()` → `applyScrollAndTransform()` + `updateLauncherTransitionProgress()`.
- `onCurrentShiftUpdated` also runs for every frame of the release animation, so it is "shift changed", not "finger moved".
- Velocity: the tracker is private to `OtherActivityInputConsumer`; the handler keeps only `mCurrentVelocityPxPerMs` (one axis, px/ms). Read the field. The window's on-screen velocity is not available anywhere; `WindowVelocity`'s recording of `setMatrix` × `setWindowCrop` remains the only source until the director writes the window itself.
- Readable fields during a move: `mCurrentShift.value`, `mCurrentDisplacement`, `mTransitionDragLength`, `mDragLengthFactor`, `mIsMotionPaused`, `mHasMotionEverBeenPaused`, `mIsLikelyToStartNewTask`, `mCanSlowSwipeGoHome`, `mWindowModeTipsState`.

### 3.3 Verdict during the drag

- **Motion pause**: `MotionPauseDetector` → listener `AbsSwipeUpHandler$2`: `onMotionPauseDetected()` (first pause only; also calls `y8.l.e()`, hiding the icons) and `onMotionPauseChanged(boolean)`. Constants: forced pause after 300 ms without movement; rapid-deceleration factor 0.6; speed thresholds are dimens (unknown). Unpausing requires two samples above the "fast" dimen: that is the only hysteresis in the system.
- **Recents attached**: `BaseContainerInterface$AnimationFactory.setRecentsAttachedToAppWindow(boolean attached, boolean animate, boolean updateRunningTaskAlpha)` is the hookable point. `DefaultAnimationFactory.onAttachedToWindowStateUpdated(boolean)` is two field writes called from an anonymous listener: tiny. `HomePeek` and `LauncherTrace` hook it today; that is fragile under `speed-profile` unless its caller is deoptimized.
- **Small-window tip**: `updateWindowModeProgress()` runs every move; `setWindowModeTipsState(int)` fires on change only → **`NTLauncher.setTipsViewState(int)`** (public, one caller; bit 1 = shown at shift ≥ 0.22 × screen height / drag length, bit 2 = activated at 0.30). It is shown only while the gesture is paused or slower than the fling threshold.
- **End target**: computed only at release, in `private AbsSwipeUpHandler.calculateEndTarget(PointF, float, boolean isFlingY, boolean isCancel, boolean horizontalSlopPassed)` (one caller, likely inlined). Rules: atomic event → its target; cancel → LAST_TASK; fling up → HOME (or NEW_TASK when scrolling to another task and |vx| > |v|); fling down → LAST_TASK / NEW_TASK; no fling → paused ? (`canEnterWindowMode` ? HOME : RECENTS) : scrolling ? NEW_TASK : (moving up and `mCanSlowSwipeGoHome`) ? HOME : LAST_TASK.
- **There is no hysteresis and no live verdict.** `MIN_PROGRESS_FOR_OVERVIEW = 0.7` is declared but unused; a paused release goes to RECENTS at any shift. During the drag the launcher knows only "paused / not paused", "likely new task" and the tip state. A `VerdictChanged` event therefore has to be *derived* by the director from those three inputs with the same rules; debouncing is the director's to add, as the design says.

### 3.4 Release

Order on UP: `OtherActivityInputConsumer.finishTouchTracking` → `resetWindowModeTipsState()` → last `updateDisplacement` → **`AbsSwipeUpHandler.onGestureEnded(float endVelocityPxPerMs, PointF velocityPxPerMs, boolean horizontalTouchSlopPassed)`** → (`runOnPageScrollsInitialized`, usually synchronous) → `handleNormalGestureEnd(float, boolean isFling, PointF, boolean isCancel, boolean)` → `calculateEndTarget` → **`GestureState.setEndTarget(GestureEndTarget, boolean)`** → `runOnRecentsAnimationStart(…)` → `animateGestureEnd` → **`animateToProgressInternal(float start, float end, long duration, Interpolator, GestureEndTarget, PointF velocityPxPerMs)`** (private, large; the only overload).

- `animateToProgressInternal` can be **deferred** until `onRecentsAnimationStart` when the targets are not there yet. A director that treats it as "release" sees the release late in that case; `onGestureEnded` plus `setEndTarget` is the release, `animateToProgressInternal` is "release animation starts".
- HOME: `createWindowAnimationToHome(float, HomeAnimationFactory, boolean)` → `new RectFSpringAnim` → `start(context, dp, new PointF())` (zero velocity) → `y8.e.K(…)`, which when true skips AOSP's `playAtomicAnimation`.
- Others: `mCurrentShift.animateToValue(start, end)` in an `AnimatorSet` with `RecentsView.onPrepareGestureEndAnimation`.
- Cancel: `onGestureCancelled()` → `handleNormalGestureEnd(0, false, new PointF(), true, false)`.
- **The end target can change after release**: Nothing calls `setEndTarget(LAST_TASK, false)` on a reverse (`NTLauncherSwipeHandlerV2`, `AbsSwipeUpHandler`). Hook `GestureState.setEndTarget` and accept repeats.
- Settled: `onSettledOnEndTarget()` at `END_TARGET_ANIMATION_FINISHED | RECENTS_SCROLLING_FINISHED`; then per target `finishCurrentTransitionToHome()` / `finishCurrentTransitionToRecents()` / `resumeLastTask()` / `startNewTask()`; finally `reset()` → `invalidateHandler()`.
- Interruption by a new gesture or tap: `onConsumerAboutToBeSwitched()`.

### 3.5 Recents animation

- Start: `TaskAnimationManager.startRecentsAnimation(GestureState, Intent, RecentsAnimationListener)` on main; the binder call runs on `START_ACTIVITY_EXECUTOR`. `continueRecentsAnimation(GestureState)` for a continued gesture.
- `RecentsAnimationCallbacks.onAnimationStart` is on a **binder thread** and posts to main → **`AbsSwipeUpHandler.onRecentsAnimationStart(RecentsAnimationController, RecentsAnimationTargets, TransitionInfo)`**.
- Cancel: `onRecentsAnimationCanceled(HashMap)`; timeout (3000 ms): `onRecentsAnimationStartTimedOut()`.
- **Finish request**: `RecentsAnimationController.finishController(boolean toRecents, Runnable callback, boolean sendUserLeaveHint, boolean forceFinish, CompoundString reason)` (`@UiThread`). Argument 1 is "finish to the launcher" (HOME *and* RECENTS). The binder call goes out on `UI_HELPER_EXECUTOR` unless forced. The short overloads are one-line wrappers; hook the five-argument one, as Expo does.
- **Finish committed**: Shell's result → `RecentsAnimationController$1.send` (binder) → main → `mPendingFinishCallbacks.executeAllAndDestroy()`. Adding a runnable to that list, as Expo:969 does, is the cleanest way to observe it.
- `onRecentsAnimationFinished(RecentsAnimationController)` is **posted** at the finish request; it does not mean Shell has committed.
- Nothing can **withhold** the finish to home: `y8.e.f(Runnable)` returns false in MULTI_OPEN / OPEN_WAITING and stores the runnable; when it runs later the animation finishes back to the app (LAST_TASK), not home.

### 3.6 Launcher state

- All `goToState` overloads end in `private StateManager.goToState(S, boolean animated, long delay, AnimatorListener)`. Non-animated transitions run start, `setState` on each handler and end synchronously. Animated ones build in `goToStateAnimated(S, S from, AnimatorListener, Animator)` and **post** the start.
- **`StateManager.onStateTransitionStart(S)`** and **`onStateTransitionEnd(S)`** are public and not tiny. A module can also register its own `StateListener` proxy.
- Start without End is normal: a cancelled animation never reports End. Nothing additionally suppresses End in arrange mode. The director must not wait for End to leave a phase.
- Invisible to listeners: `createAtomicAnimation(from, to, config)` (used by `y8.l.h`, `ScalingWorkspaceRevealAnim`, P4c, P5) and `setCurrentUserControlledAnimation` / `createAnimationToNewWorkspace` (drags). Hook them directly.
- `StartAnimRunnable` drops a posted animation when another became current, except when the state is OVERVIEW (a Nothing edit).
- States and ordinals: NORMAL 0, SPRING_LOADED 1, OVERVIEW 2, OVERVIEW_MODAL_TASK 3, QUICK_SWITCH_FROM_HOME 4, ALL_APPS 5, BACKGROUND_APP 6, HINT_STATE 7, HINT_STATE_TWO_BUTTON 8, OVERVIEW_SPLIT_SELECT 9, EDIT_MODE 10, DESKTOP_DRAG_MODE 11, FOLDER_STATE 12 (`rd.b`), FOLDER_SPRING_LOADED 13 (`rd.a`).

### 3.7 App launch

1. `ItemClickHandler` → `y8.e.k(view)` may consume the click as a reverse of the closing app.
2. **`Launcher.startActivitySafely(View, Intent, ItemInfo)`**: a 150 ms same-view guard; if not resumed, the launch is parked on `EVENT_RESUMED` and an empty `RunnableList` is returned (the precedent our gate copies).
3. **`QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)`**: builds the runner and the remote transition; its last line is `y8.e.D(view, abortAction)`. This is the authoritative "launch requested with a view" (icons, widgets, recents cards).
4. Shell → `LauncherAnimationRunner.onAnimationStart` on a **binder thread**, posted to the **front** of the main queue → **`NTQuickstepTransitionManager$NTAppLaunchAnimationRunner.onAnimationStart(int, RemoteAnimationTarget[], RemoteAnimationTarget[], RemoteAnimationTarget[], AnimationResult)`**. Branches: recents card → `composeRecentsLaunchAnimator` (no `RectFSpringAnim`, no `y8.e.d`); detached view or skipped widget → null animation; icon / widget → `y8.e.d(anim, result)` → `composeIconAndWidgetLaunchSpringAnimator` → `getOpeningWindowSpringAnim` → `configLaunchSpringAnim`.
5. The placeholder: `animatorSet.play(ValueAnimator.ofFloat(0, 1).setDuration(500L))`; the set's `onAnimationStart` calls `rectFSpringAnim.start(launcher, dp, new PointF())`.
6. **Launch end** = max(placeholder end, spring end): `AnimationResult.setAnimation(AnimatorSet, Context, Runnable, boolean, RectFSpringAnim)` waits for the set, then for the spring if it started, then `AnimationResult.finish()` (private). `y8.e` resets on the set's end.
7. **No icon view** (`view == null`: some shortcuts, notifications): default activity options, no launcher runner, no `y8.e.D`, **no launcher callback at all**. The director sees only lifecycle (`onPause` / `onStop`) and the move to BACKGROUND_APP / rest state. It needs a phase rule for "launcher stopped without a `LaunchStart`".
8. Multi-open (tap on another icon during a swipe home): `NTLauncherSwipeHandlerV2.onTasksAppeared` → `NTQuickstepTransitionManager.startOpenAppAnim(RemoteAnimationTarget[])`: its own `AnimatorSet`, no `AnimationResult`; the end comes through `y8.e`.
9. Interception by a swipe or back: `LauncherAnimationRunner.onRecentAnimationStartIntercept` / `onBackAnimationStartIntercept` cancel the set (→ spring `cancel()`), after `TransitionSmoothHelper` stored the window's last transform.

### 3.8 Non-gesture close

- Home key, app finishing, back without predictive back: `QuickstepTransitionManager$WallpaperOpenLauncherAnimationRunner.onAnimationStart(…)` (posted from binder) → **`createWallpaperOpenAnimations(RemoteAnimationTarget[] ×3, RectF startRect, float cornerRadius, boolean fromPredictiveBack)`** (public, two callers; body not decompiled) → **`getClosingWindowAnimators(AnimatorSet, RemoteAnimationTarget[], View launcherView, PointF velocityPxPerS, RectF, float)`**, which constructs the `RectFSpringAnim` (`DefaultSpringConfig`, direction CLOSE) and starts it from the set's `onAnimationStart` *with* the given velocity.
- Placeholder: `tryPlayNTContentCloseAnimation` adds a 350 ms `ValueAnimator` and calls `y8.e.b(animatorSet)` (state CLOSE) and `y8.e.K(null)` (icons come home). Private, single caller inside an undecompiled method: hook `y8.e.b`.
- Predictive back to home: `LauncherBackAnimationController`. During the drag it writes the leash itself (`applyTransform`: matrix, crop, radius; 1 → 0.75), a scrim layer with its own blur, `stateDepth`, `setLauncherScale(0.9)` (raw `setScaleX/Y`, bypassing the scale factory), and hides the target icon. On commit, `startTransition()` → `createWallpaperOpenAnimations(…, fromPredictiveBack = true)`, so the flight is the same `RectFSpringAnim`; end in `finishAnimation()`. No `AnimationResult` on this path.
- The design's phase list has no predictive-back phase. It needs one (`BackDragging` → `ReturningHome`), because the drag writes scale, depth and blur.

### 3.9 `RectFSpringAnim`

- One constructor, `RectFSpringAnim(SpringConfig)`. `mAnimDirection` (−1 close, 1 open) exists but is never read, and its value on the live launch path is unverified.
- **Open or close is authoritative by constructing site**: `SwipeUpAnimationLogic.getWindowAnimationToHomeInternal` (swipe home), `QuickstepTransitionManager.getClosingWindowAnimators` (button close, predictive-back commit), `NTQuickstepTransitionManager.configLaunchSpringAnim` (launch, also multi-open), `SwipePipToHomeAnimator` (PiP, a subclass). Hook the factory methods and tag the returned object; this replaces the rect-area test in `FluidWindowHook` and the "moving at start" test in Expo.
- API: `start(Context, DeviceProfile, PointF velocityPxPerMs)`, `end()`, `cancel()`, `reverseToOpen(RectF)` (Nothing; calls `y8.e.C()`), `onTargetPositionChanged()`, `addOnUpdateListener`, `addAnimatorListener`. The `Animator` passed to listeners is a shared dummy, not the anim.
- Private `onUpdate()` is called from each spring's setter (up to three times a frame). `isEnded()`, `maybeOnEnd()`, `isAnimStarted()`, `isReverse()` are tiny: read the fields.

### 3.10 Lifecycle and configuration

- `QuickstepLauncher.onActivityFlagsChanged(int changeBits)` is a single hook for started / resumed / transition-active changes (flags: STARTED 1, RESUMED 2, DEFERRED_RESUMED 4, WINDOW_FOCUSED 8, TRANSITION_ACTIVE 64).
- `Launcher.onNewIntent(Intent)`: home pressed → `goToState(NORMAL, shouldAnimateStateChange())` unless already NORMAL / FOLDER_STATE. CLAUDE.md notes it arrives ≈150 ms after the system's home transition.
- `StatefulActivity.onStop()` → `moveToRestState()` unless changing configurations.
- `NTLauncher.handleConfigurationChanged` skips landscape entirely. `QuickstepLauncher.onDisplayInfoChanged(info, flags)`: bit 16 (navigation mode) recreates the touch controllers and calls `y8.e.Q(navMode)`; `y8.e`'s state machine is inert outside full gesture navigation.
- `Launcher.onIdpChanged` → `onHandleConfigurationChanged()` rebuilds the device profile: every cached rect or pivot in a channel is stale after it.

### 3.11 Nothing's interruption controller, `y8.e`

Singleton `y8.e.f35018t` (typed as the no-op base `y8.h`; a real `y8.e` only with `NTF_SMOOTH_INTERRUPT_LAUNCHER_FEATURE`). Locate by the strings `"AppAnimationController"` and the per-method logs. All calls on main.

States: NONE, OPEN, DRAWER_OPEN, MULTI_OPEN, REVERSE_OPEN, HOME_CLOSE, OPEN_WAITING, TOUCH_WAITING, CLOSE.

| Method (log) | Meaning | Caller |
|---|---|---|
| `c(RectFSpringAnim, pkg)` (`appHomeAnimation`) | Swipe-home flight registered → HOME_CLOSE | `NTLauncherSwipeHandlerV2.createSpringAnimationRunner` |
| `b(Animator)` | Button close → CLOSE | `tryPlayNTContentCloseAnimation` |
| `D(View, Runnable abort)` (`setClickAppView:`) | Icon clicked; in HOME_CLOSE → OPEN_WAITING and arms a **1000 ms** manual abort | `getActivityLaunchOptions` |
| `d(Animator, AnimationResult)` (`appLaunchAnimStart:`) | Launch animation started → OPEN / DRAWER_OPEN / MULTI_OPEN; sets "open anim running" until the `AnimatorSet` ends | launch runner |
| `e(AnimatorSet, RectFSpringAnim)` | Multi-launch started → MULTI_OPEN | `startOpenAppAnim` |
| `C()` (`revertHomeAnimation`) | → REVERSE_OPEN | `RectFSpringAnim.reverseToOpen` |
| `B()` (`onStartAppAbort`) | Launch aborted; runs the held finish, resets | abort callback |
| `f(Runnable)` (`canFinishRecentAnim:`) | False while MULTI_OPEN / OPEN_WAITING; **holds the recents finish** | swipe-home success listener |
| `f0()` (`reset:`) | → NONE; runs `y8.l.f()` (alpha 1, scale 1, depth to the state's) | many |
| `O(boolean)` (`touchOtherView:`) | `end()` on the closing flight (snap) | workspace, folder icon, drag layer touches |
| `o()` (`forbidTouch`) | OPEN_WAITING, or open anim running, or recents start pending → `NTDragLayer` swallows **all** launcher touches | `NTDragLayer.onInterceptTouchEvent` |
| `g()` | `uptime − lastClick > 300` → navigation input is held for **300 ms** after an icon click | `onDispatchInputEvent` |
| `n()` | OPEN_WAITING → a new swipe is refused | `OtherActivityInputConsumer` |
| `v()` | OPEN / REVERSE_OPEN / MULTI_OPEN → stock skips its BACKGROUND_APP writes of alpha, scale, depth | state handlers |
| `K(Runnable)` (`supportNewContentAnim:`) | Starts `y8.l.h()` (home) or `y8.l.a()` (away); true means AOSP's content animator is skipped; false in FOLDER_STATE | four callers |
| `E(boolean)`, `y()` | interrupt-from-recents flag | `onConsumerAboutToBeSwitched` |

Timers: 1000 ms abort (`D`), 300 ms input hold (`g`), 400 ms `TransitionSmoothHelper.updateDuration` after a reverse ended interrupted, 150 ms double-click guard, 500 / 350 ms placeholders, 3000 ms recents start timeout.

Consequences for the director:
- `o()` is tied to the launch `AnimatorSet`'s length. `FluidWindowHook` stretches the 500 ms placeholder to the flight, which also stretches the period in which every launcher touch is swallowed. Any change to placeholder length is a change to input behaviour: treat the placeholder as a Contract with two effects (finish gate, touch gate).
- `f0()` → `y8.l.f()` writes alpha 1 / scale 1 / depth at times chosen by Nothing's state machine (after a launch ends, after a close ends, on aborts). It is the main "stray writer" to intercept and convert into an input.
- `v()` changes what stock writes for BACKGROUND_APP. A HomeAlpha channel that intercepts state writes must not assume BACKGROUND_APP always means alpha 0.
- The rule "`LaunchRequested` during `ReturningHome` before the finish → wait" already exists in Nothing as OPEN_WAITING + `f(Runnable)`. Our gate covers only the interval *after* the finish was sent, which `y8.e` does not. The two do not overlap; keep both, and model them as two sub-states of `ReturningHome` (`finishHeldByNothing`, `finishSent`).

## 4. Writers to neutralise, per channel

From the writers survey ([A]); file references are in the survey and abbreviated here. One non-animated call writes almost everything at gesture start: `DefaultAnimationFactory.initBackgroundStateUI` → `goToState(BACKGROUND_APP, false)` (from `LauncherActivityInterface.prepareRecentsUI`).

### HomeAlpha (workspace, pages, hotseat, visibility)

1. `WorkspaceStateTransitionAnimation.setWorkspaceProperty` (`:126-155`) and `applyChildState` (`:191-197`): workspace alpha by visible-elements bit 1, each `ShortcutAndWidgetContainer`'s alpha by the state's page-alpha provider, hotseat alpha through `setViewAlpha` (which also flips INVISIBLE / VISIBLE via `AlphaUpdateListener.updateVisibility`), page indicator. This is the source of every BACKGROUND_APP hide `HomePeek` rewrites each pre-draw. Narrowest fix: override what BACKGROUND_APP reports (`getVisibleElements`, `getWorkspacePageAlphaProvider`) or intercept these two methods.
2. `y8.l.e()`: alpha 0 on workspace and hotseat. Called from `AbsSwipeUpHandler.updateContainerContentAlpha` (every move past the tip threshold) and from `onMotionPauseDetected`.
3. `y8.w.c(from, to, prop)`: the alpha spring (launch 1 → 0.5, home 0.5 → 1), via `y8.l.a()` / `h()` → `g()`.
4. `y8.l.f()`: reset to alpha 1 (from `y8.e.f0()`).
5. `y8.l.h()`: instant atomic BACKGROUND_APP → NORMAL (flags 14) before the springs.
6. `ScalingWorkspaceRevealAnim` (alpha 0.5 → 1 over 57 % of 350 ms; used when `y8.e.K` is false: folder state, window mode, `handleGestureContract`) and `WorkspaceRevealAnim` (0 → 1, 350 ms; `OverviewToHomeAnim`, quick switch from home).
7. Minor: `Workspace.updatePageAlphaValues` (page scroll), Nothing's edit / folder customisation UIs (`i9.c`, `FolderCustomisationView`), `Hotseat.setIconsAlpha` (taskbar; inert on phones).

`Workspace.setAlpha` is overridden only to notify the card host, so it is a possible last-resort choke point; the per-page containers have none.

### HomeScale

1. `MultiScalePropertyFactory.apply` is the choke point for indices 1–5 (1 unfold, 2 state and `y8.l`, 3 reveal anim, 4 widget sheet, 5 Nothing's folder). `HomeScalePresenter` already sits here.
2. `y8.w.l` (scale spring 1 ↔ 0.95, stiffness 600): already skipped.
3. Writers that **bypass** the factory with raw `setScaleX/Y`, leaving its cached aggregate stale: `LauncherBackAnimationController.setLauncherScale` (0.9 / 1.0), `QuickstepAtomicAnimationFactory.applyOverviewToHomeAnimConfig` (presets 0.92 when hidden), `QuickstepTransitionManager`'s `SCALE_PROPERTY` animator when `y8.e.K` is false, `Workspace.resetTransitionTransform` / `setFinalTransitionTransform` (drag and drop).
4. Pivot: `Workspace.setPivotToScaleWithSelf(hotseat)` is called by state changes and reveal anims; `y8.l` relies on whatever the last state change left. A channel that scales about the display centre must own both pivots.
5. State scales to expect as inputs: HINT 0.92, OVERVIEW and BACKGROUND_APP `taskWidth / cellLayoutWidth` (1 while `y8.e.v()`), QUICK_SWITCH 0.9, FOLDER_STATE 0.9, spring-loaded its own.

### Home translation (no channel in the design yet)

- `WorkspaceStateTransitionAnimation.setWorkspaceProperty` writes workspace and hotseat `translationY` per state. OVERVIEW and BACKGROUND_APP use `−getDefaultSwipeHeight × 0.5` (computed: all-apps cell height − text size − bottom inset). This is the "112 px" `HomePeek` undoes every frame.
- Add translation to HomeScale or HomeAlpha's remit; otherwise it stays a per-frame rewrite.

### Blur (depth, radius, method, wallpaper zoom, scrims)

1. `BaseDepthControllerImpl.setDepth` is the choke point for all depth; `applyDepthAndBlur` for zoom and radius. Stock never blurs: `q9.a.c()` is constant true.
2. `stateDepth` writers: `DepthController.setState` (skipped while `y8.e.v()`, or while the depth spring runs toward 0) and `setStateWithAnimation` (slot 13); `y8.j.c` (spring, stiffness 111); `createBackgroundToOverviewAnim` (both ends 0.7, a no-op unless they differ); `ScalingWorkspaceRevealAnim` and `WorkspaceRevealAnim`; `TaskViewUtils.createRecentsWindowAnimator` and `RecentsView.createTaskLaunchAnimation` (launch from a card); `LauncherBackAnimationController.onBackStarted`; `y8.l.f()`.
3. `widgetDepth` (widget sheet) and `folderZoom` (wallpaper zoom only) are separate inputs.
4. `pauseBlursOnWindows`: predictive back, `ScalingWorkspaceRevealAnim`, splash-screen exit.
5. Method: `setBaseSurfaceOverride` (only caller `BlurUtils.updateBlurLayer`, with the top live-tile leash) → `setupBlurSurface` ("Overview Blur"); the workspace / hotseat `RenderEffect` in `LauncherDepthController.blurWorkspaceDepthTargets`, gated by `LauncherState.shouldBlurWorkspace`.
6. Depth per state: NORMAL 0; HINT 0.05; SPRING_LOADED and EDIT_MODE 0.15; DESKTOP_DRAG_MODE 0; FOLDER_* 0.5; ALL_APPS 0.6 (0 with `reduce_workspace_blur_usage`); OVERVIEW family and BACKGROUND_APP 0.7. Note FOLDER_* is 0.5 here; CLAUDE.md groups it with the "arranging" states capped at 0.15, which is our cap, not the state's value.
7. Scrims: `WorkspaceStateTransitionAnimation.setScrim` (three writes per state change), `y8.y.b` (sysui scrim spring, stiffness 300), touch-controller colour animators.

### IconLayer / Window

- `FloatingIconView.update` (7-arg) is the single per-frame entry for launch, button close and swipe home; `ClipIconView.update` is only called from it.
- Lifetime: `getFloatingIconView(…)` (via `FloatingIconViewHelper` for close, `LauncherSwipeHandlerV2.createIconHomeAnimationFactory` for swipe home, inside `configLaunchSpringAnim` for launch); end through `mEndRunnable` (shows the original icon via `updateViewsVisibility(true)`, then the private `finish`), or `fastFinish()` (a touch outside, cancel).
- Original icon visibility: `FloatingIconViewCompanion.setPropertiesVisible` → `setIconVisible`, `setForceHideDot`; predictive back uses `setLauncherTargetViewVisible`.

### Cards

- `RecentsViewStateController.setState` / `setStateWithAnimation` (scale, adjacent offset, secondary translation, content alpha; skipped with flag 2).
- `AnimatorControllerWithResistance.createRecentsResistanceAnim` (both origins), `RecentsView.setTaskViewsResistanceTranslation`, the `RECENTS_SCALE_PROPERTY` setter.
- `NoButtonNavbarToOverviewTouchController.onDrag` (`setTranslationX/Y × 0.25`) and its release `animate()`.
- State-element animations 0 / 1 / 2 (attach fade, adjacent offset spring, running-task alpha).
- `y8.s.a` (bypassed).

## 5. Root causes behind today's patches

| Root cause | Patches it produced | Principled replacement |
|---|---|---|
| **R1. Nothing starts the swipe-home springs at rest** (`start(…, new PointF())`) | `releasing`, the `rates` block, `WindowVelocity`, `WINDOW_FOLLOW`, the `doAnimationFrame` back-date, `momentumUntil`, `releaseRate`, `createWindowAnimationToHome` hook, `FluidWindowHook.release` | The director owns the window from `GestureStart`, so it has position and velocity by construction |
| **R2. The home-side springs start from a different call, with no link to the window** | `momentumUntil` (200 ms), `homeReleaseRate`, `Timed.lead`, `HomeKind`, `depthTweened` | One phase, one clock; channels read the phase's release velocity |
| **R3. Nothing picks animation start values by reading the view** (`y8.l.g`: "if alpha ≠ target, start from alpha, else from the default") combined with setting NORMAL first | `alphaAtRelease`, `fadeSprings` / `cancelFade`, `iconsHiddenAtRelease`, `HomePeek`'s pre-draw rewrites, the `updateContainerContentAlpha` skip | Single writer; Nothing's calls are inputs |
| **R4. A curve whose top speed is at t = 0** (easeOutExpo) | `softExpo`, `SOFT_RAMP`, `CROSSFADE_PART`, the drawer's spread fades in atomic mode, the home → overview slot flattening ("compounds into a ~100 ms snap") | Springs from rest. In fluid mode R4 is already gone; its patches are dead code |
| **R5. Keeping androidx / Nothing objects and replacing their physics** | The global `updateValueAndVelocity` and `doAnimationFrame` hooks, `endRequested` hand-back, `settledReflow`, `buildingReflow`, `speedUpSpringsToEnd` hand-back, the rebase heuristic | Cancel Nothing's spring and write the property; keep only end callbacks as Contracts |
| **R6. Shell / WM timing around the recents finish** | `hookLaunchAfterHomeFinish`, `hookChangedLaunchTarget`, the immediate blur clear in `LauncherBlurGate` | Phase rule on `RecentsFinishSent` / `RecentsFinishCommitted`; the CHANGE fix as a logged fallback |
| **R7. Nothing compresses or reshapes progress into slices** | Drawer slot rewrite, `DrawerBackHook` slot rewrite, `CARD_SLIDE` bypass | Keep; these are config rewrites at well-defined seams, not per-frame patches |
| **R8. Recents entry has five mechanisms and we hooked two** | Config rewrite, shift interpolator, and the open question about the rise | Cards channel keyed on the phase (§2.3) |
| **R9. Main-thread stalls at gesture start and release** | `MAX_STEP_MS`, `LauncherGestureLeanHook`, the 50 ms cap in `UnlockZoomHook` | One dt policy in the FrameLoop; keep profiling the stall itself |

## 6. Likely bugs still present

Ordered by how confident I am that each is real.

1. **Card rise absent on P1 / P2 / P7** by construction (§0.1, §2). Confirmed in code: Expo:816-829 and `SpringCurve.kt` (ω raised so the curve cannot pass 1) against `AbsSwipeUpHandler.java:1472`.
2. **`alphaAtRelease` has no lasting effect in fluid mode** (§0.3). From code order; confirm with a trace of `View.setAlpha` on the workspace across a release home after `HomePeek` showed the icons.
3. **Hook (a)'s duration is ignored on `createAtomicAnimation` paths** (P5; P4c never matches anyway). Confirmed at `StateManager.java:285-286`. In P5 the hook also mutates `cfg.duration` *after* it was captured, and the caller then passes the mutated value to `createAnimationToNewWorkspace(OVERVIEW, cfg.duration, 1)`, so the bookkeeping animation and the visible one have different lengths.
4. **The launch gate arms after a finish to overview as well as to home** (Expo:963 tests argument 1, which means "to the launcher"). Probably harmless, since card launches do not go through `Launcher.startActivitySafely(View, Intent, ItemInfo)` [INF], but a workspace-icon launch cannot happen from overview either; the comment and the variable names (`homeFinishPending`) are wrong.
5. **`hookChangedLaunchTarget` can leave a leash at alpha 0** if the launch runner then plays no animation (animators disabled, view detached, skipped widget: `setAnimation(null, …)`). Nothing in the hook restores it; whether Shell's finish transaction does was not verified.
6. **`momentumUntil` misattributes** a launch or close that starts within 200 ms of a moving window start, and misses the link when the main thread stalls longer than 200 ms between the window start and the home-side spring start. In fluid mode the visible effect is limited to the first-frame back-date of the fade and depth springs.
7. **`hookSwipeRelease` forces 500 ms / easeOutExpo for HOME and REJECT_HOME in fluid mode too** (Expo:808-809 run before the target check). REJECT_HOME animates `mCurrentShift` with them, so it does not carry the finger's speed and does not use the fluid springs; for HOME the duration goes to `createHomeAnimationFactory` and the parallel animation, consumers nobody has checked.
8. **`LaunchHandoff.install` is called twice** (Expo:378, 384). Guarded; dead line.
9. **`DragFilter` mixes clocks**: `System.nanoTime()` when posting (430), `frameTimeNanos` afterwards (439). The first step's dt is "now → next vsync", clamped to 1–32 ms; small error, wrong in principle.
10. **`onAttachedToWindowStateUpdated`** (hooked by `HomePeek` / `LauncherTrace`, outside this file) is a two-line method called from one anonymous listener: a candidate to stop firing after background dexopt. Use `setRecentsAttachedToAppWindow` instead.
11. **`settledReflow` relies on GC** to forget springs (weak map). Correct as long as Nothing never reuses a spring object across chains; if a future build pools them, a settled spring would ignore every later `animateToFinalPosition`.
12. **`LauncherGestureLeanHook`'s radius cache** keys on `Configuration.hashCode()`; a resource-overlay change that alters the corner radius without a configuration change returns the old value until the cache rolls over.
13. **Feature coupling**: fluid on with `LAUNCHER_ANIM_EXPO` off silently loses `WindowVelocity`, `HomePeek`, `LaunchHandoff`, `LaunchWindowFade`, `WindowModeTip`, `WallpaperZoomFollow` and `HomeScalePresenter`.

## 7. Performance hot spots in this file

| Where | Cost | Scope | Fix |
|---|---|---|---|
| `updateValueAndVelocity` hook (721-749) | Hook dispatch + boxed `long` argument and `Boolean` result + a synchronized weak-map lookup for **every** androidx spring step in the process; for driven springs a further ~10 reflective field reads / writes and, when `finalField` is null, two reflective method calls | Per spring per frame | Remove with R5. Interim: `MethodHandle` / `VarHandle`, and install the hook only while `driven` is non-empty |
| `doAnimationFrame` hook (710-719) | Hook dispatch + boxing + map lookup for every androidx animation frame; useful work on one frame per spring | Per spring per frame | Remove (first-frame back-date belongs to the start, not to every frame) |
| `animateToFinalPosition` hook (1058-1061) | Global; a synchronized map lookup on every call. Nothing's reflow chain calls it from each leader on every frame, and `FluidWindowHook` deoptimizes the method | Per call, many per frame during reflow | Remove with the Cards channel |
| `setSpring` hook (1063-1067) | Global; one field read per spring construction | Per spring creation | Remove with the Cards channel |
| `RectFSpringAnim.start` hook (658-705) | Reflection, `WindowVelocity.velocity()`, several lists and lambdas, all discarded in fluid mode | Per flight | Delete the block when non-fluid mode goes |
| `softExpo` (93-100, 197) | A `Pair<Float, Float>` per frame per soft slot | Per frame, non-fluid only | Dead with fluid |
| `Timed.step` (137-140) | A `Pair` per call | Async path only: dead | Delete |
| `cancelFade` (269-271) | `getMethod("cancel")` lookup per view per call | Per gesture start | Cache the method, or remove with the single writer |
| `frameMs()` (239-241) | Reflective invoke | Per spring start | Take from the FrameLoop |
| `hookSwipeRelease` (806-847) | `args.toTypedArray()`, two reflective getters, a map | Per release | Negligible |
| `hookChangedLaunchTarget` (899-923) | ~10 reflective calls per change in the transition | Per launcher remote transition | Negligible |
| `hookDrawer` `updateProgress` (486-493) | Three reflective field reads, a weak-map lookup and a reflective call per touch move | Per move in a drawer drag | Acceptable; cache the filter on drag start |
| `hookDrawer` deoptimization (574-577) | Every declared method of `AllAppsSwipeController`, `PortraitStatesTouchController`, `RecentsAtomicAnimationFactory` interpreted | Permanent | Deoptimize only the callers of the hooked config methods |
| `LauncherTrace` when enabled | Deoptimizes ~30 methods; a `Throwable` per depth write | Debug only | Keep off by default |

The commit d07e263 measured launcher main-thread time in hook code at 6.5 % for a scripted open / swipe-home loop after its optimisations. The two global androidx hooks are the largest part of that which this file owns, and both disappear with R5.

## 8. Recommendations for `launcher-director.md`

1. **Decide §6.1 as "fluid only".** The non-fluid window path is dead whenever fluid is on, and it is the source of `Timed`'s five modes, `softExpo`, `momentumUntil`, `WINDOW_FOLLOW` and the `rates` block. Deleting it removes roughly 350 of Expo's 1109 lines before any redesign. `hookAsyncSprings` and `DexQueries.SPRING_HOLDER` can go today.
2. **Add events the table in §3.1 lacks**: a home-origin gesture start (`AbstractStateChangeTouchController.onDragStart`); `RecentsFinishSent` and `RecentsFinishCommitted` as two events; `EndTargetChanged` (it can change after release); `LaunchRequested` separate from `LaunchStart` (they are a binder round trip apart, and `y8.e` changes state in between); predictive back (`LauncherBackAnimationController.onBackStarted` / `startTransition` / `finishAnimation`); `createAtomicAnimation` (invisible to state listeners); "launcher stopped without a launch" for view-less launches.
3. **`VerdictChanged` cannot be forwarded; it must be derived.** The launcher computes the end target once, at release, with no hysteresis. During the drag there are three inputs: motion pause, likely-new-task, tip state.
4. **`FlightStart` should carry its kind from the factory method** that built the `RectFSpringAnim`, not from rect areas or spring velocity.
5. **Add a translation output** (workspace / hotseat `translationY` for BACKGROUND_APP and OVERVIEW) to a channel, or `HomePeek`'s per-frame undo survives the rewrite.
6. **Treat the launch placeholder as a Contract with two effects**: Shell's finish and `y8.e.o()`'s touch block.
7. **Cards channel**: specify the rise as its own output (§2.3) and list P4b as an explicit decision.
8. **Keep the drawer hooks outside the director**, but route `ANIM_DEPTH` through the Blur channel and raise `StateChange` for ALL_APPS. Remove `FILTER_DRAWER_CLOSE` and its branch.
9. **Order of work**: the two zero-risk deletions (async springs, duplicate `LaunchHandoff.install`) and the `finishController` naming fix first; then M1's shadow mode should log, next to each director phase, whether hooks (a)–(d) fired, which gives the S8 baseline for the card rise directly.
