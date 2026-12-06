# 15 — Pre-mortem review of `launcher-director.md` (plan v2)

Date 2026-12-06. Adversarial review; no source changed.

Premise: the plan was implemented exactly as written; three months later the owner still sees rare flickers, one-frame jumps and stuck states. This report says how.

Inputs read: `docs/launcher-director.md` (all), reports 09 (A–D), 10 (§0, A, B, D), 11 (all), 12 (§2–5, §9), 13, 08 (rules, risks), 06 (§1.4, §1.10, §3), CLAUDE.md. **Not read:** the module source and the decompiled launcher. Every statement about Nothing's behaviour is taken from the audits and carries their uncertainty.

Labels: **[P]** the plan says it; **[A]** an audit says it; **[I]** my inference from those; **[calc]** computed here from the plan's own numbers. Screen numbers assume about 1080 × 2400 px.

References: `§n` is a section of the plan; `B1`, `S3`, `N2` are items in the ranked list at the end.

## 0. Verdict

The architecture is right: pure core, regions, pull-based channels, one applier. I would not change the shape. The plan fails at its edges, in five places:

1. **Leash lifetime is not modelled.** A record has one `leash` field and "one transaction per frame". A leash is born inside a Shell start transaction, dies at Shell's finish, and is replaced whenever a transition is cancelled, merged or continued. Most one-frame jumps will come from this (B1, B2).
2. **Events are processed at frame start, but several contracts and all guards must act inside the caller's stack** (B3).
3. **HomeDemand is not total.** It has no row for a released gesture, quick switch, back drag, home-origin swipe or window mode. As written, a release to recents or back to the app fades the icons *in* (B4).
4. **Swallowed host writes have no owner.** Each guard that swallows a restoring write (show icon, alpha 1, scale 1, depth 0) creates a debt. Nothing audits the debts, so a missed release is a permanent stuck state (B5).
5. **The blur-mode rule has holes**: dimming, other content in the launcher window, a third "native" mode, asymptotic alpha, thermal cut-off. The stated cost ("cards about 150 ms later") is wrong by the plan's own spring (B6).

The remaining findings are specification gaps. Each is cheap to close now and costs a rare flicker later.

---

## 1. Event interleavings traced through the model

For each: what the plan's regions, records and channels do, what the user sees, whether the plan defines it, and the rule I propose.

### (a) Tap icon A, swipe up 80 ms later, release home

Facts [A 11 §3.1, §3.11]:
- `y8.e.g()` holds navigation input for 300 ms after an icon click and replays it later.
- Launcher touches are swallowed (`o()`) only once the launch animation runs.
- A swipe over the opening app starts a recents transition. Shell asks the playing launch remote to merge, and the launcher does a legacy cancel: `onAnimationCancelled` + finish [A 06 §1.10].

Two sub-cases.

**(a1) `LaunchStarted` arrives before the replay (normal).**

| t | Event | Plan's model | Screen |
|---|---|---|---|
| 0 | `LaunchRequested(A)` | pending record, generation g [P R3] | nothing |
| ~40 ms | `LaunchStarted` | record Open; HomeDemand Away | window grows from the icon |
| 80–300 ms | finger down and moving, input held by `g()` | no event | launch continues, about 80 % open at 300 ms |
| 300 ms | replay in one main-loop pass: `AppSwipeStart`, N × `SwipeMove`, possibly `SwipeRelease(HOME)` | all in one `frame()` | see below |
| +1–3 frames | merge → `FlightCanceled`, `LaunchEnded`; then `RecentsAnimStart` with a **new leash** | not defined | see below |

Defects:

1. **Burst velocity.** `track(value, t)` is called N times with the same frame `t`. A velocity estimator over arrival time divides by zero, or produces a spike. If the finger lifted during the hold, the whole gesture including the release is in that one batch. The release spring then starts with a garbage velocity: the window shoots off or stops dead.
   *Rule:* `SwipeMove` carries the MotionEvent's own event time. Velocity is estimated only in event time. A last sample older than 40 ms means velocity 0 (the VelocityTracker convention).
2. **When the hand-over happens is not defined.** §5.1 says "first frame". Between `AppSwipeStart` and `RecentsAnimStart` the only valid leash is the launch's. Stock keeps playing the launch there.
   *Rule:* the record stays in Open spring mode until `RecentsAnimStart`. The hand-over to `track` happens on that event, in the recents **start transaction** (B1).
3. **`FlightCanceled` has no visual meaning in the plan.** If it means "jump to end", the window snaps to full screen before the drag. If it means "hold", it works only when a successor leash arrives.
   *Rule:* see B2.
4. **Nothing's own blend re-enters through the input.** After an interrupted launch, `TaskViewSimulator` blends linearly from the `TransitionSmoothHelper` snapshot to the gesture transform (`mOpenSmoothToRecents`, `needAnimation(f)`) [A 11 P9, CLAUDE.md]. The plan takes `getCurrentRect()` as the `track` input, so the linear blend is tracked faithfully. That is the "stopped dead, then constant speed" bug `LaunchHandoff` fixed, returning.
   *Rule:* the snapshot contract in §6.2 gets a second half: after the start transaction the blend is disabled (`needAnimation` false), so the simulator's rect is the pure finger rect. Inertialization is ours alone.
5. **The genie does not transfer.** The snapshot carries matrix and crop. The stretch effect is on the old leash [A 09 D-8].
   *Rule:* the Window channel writes the complete first-frame state, stretch included, into the new leash's start transaction.

**(a2) The swipe is delivered before `LaunchStarted` (cold start, slow binder).** The launcher is still on top, so the swipe is a home-origin swipe: `HomeSwipeStart`, region A → HINT_STATE. Then `LaunchStarted` arrives mid-drag and `o()` starts swallowing launcher touches. Whether `onDragEnd` fires after that is unknown [I].

- The plan does not say whether HINT_STATE is in the "NORMAL or BACKGROUND family", nor what HomeDemand is with B = home swipe and a live Open record.
- If `HomeSwipeEnd` never comes, region B is stuck. The plan lists no other exit.

*Rules:*
- Enumerate all 14 launcher states into families in the plan text (S16).
- Region B has a complete exit list and a watchdog (B4).
- `LaunchStarted` forces B(home swipe) → None.

**Pending records.** `getActivityLaunchOptions` is also called for launches that never produce a runner callback: aborts, widget PendingIntents, launches parked on `EVENT_RESUMED` [A 11 §3.7]. The plan has no `LaunchAborted` event. `y8.e.B()` (`onStartAppAbort`) exists but is not in §2.2.

*Rule:* a pending record owns nothing visible: no layer, no hide claim, no HomeDemand effect. It expires on `LaunchAborted`, on a newer `LaunchRequested`, or after 1 s.

### (b) Swipe home from A, tap A's icon mid-flight (reverse), swipe up again before it finishes opening

| Step | Nothing [A] | Plan | Gap |
|---|---|---|---|
| release | `c()` → HOME_CLOSE | record CloseGesture, B → None, Home | fine |
| tap A's slot | `k(view)` consumes the click → `reverseToOpen` → `C()` REVERSE_OPEN; `setEndTarget(LAST_TASK)` | `FlightReversed` → same record, kind Open, values kept; `EndTargetChanged` | HomeDemand flips Home → Away through "unsettled Open record": correct, continuous |
| swipe again | recents animation still running → continued gesture; old handler gets `onConsumerAboutToBeSwitched` → `cancelCurrentAnimation` (end target is LAST_TASK) → `FlightCanceled`; `onGestureStarted` fires at once | `AppSwipeStart(continued)`, same leash | `FlightCanceled` arrives in the same pass as the start; its meaning is undefined |

What the user sees if `FlightCanceled` = hold and hand-over: the window is at, say, 45 % size heading to full. The simulator's rect at shift 0 is full screen. The hand-over offset is about 0.55 × width and several hundred px of centre, decaying while the finger moves. This is what ColorOS does with `GESTURE_TO_DRAG` (400 / 1.0) [A 12 §5]. It is acceptable, provided the offset carries velocity and the decay rate is stated (§5 below).

Further gaps:
- The tap hits the icon *view* at the slot. The user sees the window flying somewhere else. A tap on the flying window lands on whatever is under it → `O(true)` → `end()` on the closing flight [A]. The plan's contract says `end()` completes synchronously. It does not say what the picture does.
  *Rule:* `FlightEndRequested` completes the contract and changes nothing visually. That is the point of separating the logical and the visual end.
- The `progress` contract ("monotone") is undefined across a reversal.
  *Rule:* monotone per (record, kind epoch). On a reversal Nothing gets the complement, as `reverseToOpen` expects.

### (c) Swipe home from A, tap B 100 ms later, swipe home from B while A's icon layer is alive, then tap A

Nothing [A 11 §3.11]:
- Tap B in HOME_CLOSE → OPEN_WAITING, 1000 ms abort timer. `f(Runnable)` holds the recents finish. `o()` swallows launcher touches. `n()` refuses swipes.
- B's task arrives through the recents merge → `onTasksAppeared` → `startOpenAppAnim` → `e()` MULTI_OPEN.

Defects:

1. **`LaunchStarted` has no source on this path.** §2.2 takes it from the launch runner's `onAnimationStart`. Multi-open does not go through the runner and has no `AnimationResult` [A 11 §3.7 item 8]. B's pending record never activates, so Nothing draws B's window with no guards while the director owns the home side. ColorOS-grade parallelism is the goal, and its core path has no event.
   *Rule:* add `LaunchStarted` from `startOpenAppAnim` / `y8.e.e`, and `LaunchEnded` from `y8.e`'s reset. Make both required for the Window channel.
2. **HomeDemand with A closing and B opening** gives Away, since the Open rule is listed first. Home scale retargets from about 0.93 back to 0.88, and blur rises again. This matches ColorOS, whose content springs retarget from the current value toward "away" on MULTI_OPEN [A 12 §4]. iOS probably does the same; this is not measured in the reports.
3. **A's landing geometry breaks.** §5.1 says "centre → the icon's rest slot (fixed point), size → slot × HomeScale now". That equals the icon's drawn rect only when HomeScale converges to 1. With HomeScale settled at 0.88:
   - A's layer sits on the rest slot. The real icon is drawn at the slot scaled about the screen centre, up to (1 − 0.88) × d ≈ 100 px away for a far icon [calc].
   - "Visual end = window springs at rest and HomeScale at rest" becomes true at 0.88. The hand-over swaps layer and icon 100 px apart.
   - It is covered if B is opaque by then. It is not covered if B's flight is interrupted, which is exactly this scenario.

   *Rule:* centre target = the slot mapped through HomeScale's **target** (the reference scale): `pivot + (slotRest − pivot) × S_ref`.
   - Owned phases: `S_ref` = the channel's target. With target 1 this is the plan's rule and matches [13].
   - PassThrough: `S_ref` = the passed value.
   - A change of `S_ref` is an `animTo` on the centre spring.
   - The hand-over assertion becomes "layer rect = icon's drawn rect ± 0.5 px", not "slot × 1".
4. **Finish order.** The held finish runs when B's set ends (the plan ends the placeholder at B's logical arrival). Shell's finish then releases A's leash. If A's window is still visible, it pops.
   *Rule:* a close record's logical arrival requires app-surface alpha = 0. An open record's requires an opaque full-screen window. Then nothing visible is on a leash Shell is about to take.
5. **Swipe home from B.** B's leash belongs to A's recents transition, as an appeared target. The gesture is a continued one, and the simulator now follows a different task.
   *Rule:* the coordinate transform is per leash, not per record. The hand-over is done in screen space.
6. **Tap A while A's layer is alive.** The key matches and the record is reused, but A's leash is long gone. The new one arrives with `LaunchStarted`, probably through multi-open again.
   *Rule:* `LaunchRequested` never changes an existing record's motion. The takeover happens at `LaunchStarted`: the icon layer continues from its state, and the window state starts at the layer's rect with alpha 0, in the start transaction.
7. **The icon layer pops from blurred to sharp.** B's icon is tapped while A lands. Blur radius is at, say, 30 %, mode Layered, so B's real icon is drawn *blurred*. §5.2 creates a layer "above or below the blur, decided by the Blur mode". If above, the icon turns sharp in one frame.
   *Rule:* the layer's z is fixed at creation and never changes while the layer is visible and the radius is above 0. Above the blur if radius = 0 at creation; below it otherwise, where it blurs with its neighbours until the window covers it.
8. **The layer pops in alpha.** The same holds for alpha: tap an icon at HomeAlpha 0.3 (case g).
   *Rule:* the layer starts as the icon is drawn now: alpha = HomeAlpha, scale = HomeScale × the drawable's press scale.

`y8.e`'s 1000 ms abort, firing while B has not started: `B()` runs the held finish and resets. A's record has been visually finished for a second with its contract open. This is consistent with the plan only if the icon hand-over does not wait for the contract.

*Rule:* state it: the hand-over depends on the visual end only.

The input lock (`o()`, `n()`) for up to 1 s is Nothing's and stays. It is below the ColorOS bar and should be listed as a known limit.

### (d) Hold near the recents / tip thresholds with jitter; release home, release recents, drag sideways

1. **Hysteresis cannot be added to `tipBits`.** It is already a thresholded boolean computed by Nothing (0.22, and speed below the fling threshold). The tip state also decides the outcome: a paused release with `canEnterWindowMode` gives target HOME, meaning *enter window mode* [A 11 §3.3]. A hysteresised display can show the tip while a release goes to recents. That is worse than flicker.
   *Rule:* either make the hysteresis authoritative (guard `setWindowModeTipsState` so Nothing's state follows ours), or use none for the tip. The shown verdict must equal what a release now would do.
2. **`SwipeRelease(HOME)` does not mean "going home".** It also covers window mode.
   *Rule:* the event carries `windowMode`. HomeDemand gets a row for it.
3. **Verdict → HomeDemand has no quick-switch row** (`likelyNewTask`). Audit 10 D-13 already lists "quick switch shows home icons".
   *Rule:* quick switch → Switcher (icons hidden). No Cards gate, since the neighbours are the content.
4. **After the release the table is wrong.** B returns to None at `SwipeRelease`. Region A stays BACKGROUND_APP until the non-animated `goToState(OVERVIEW, false)` at the *end* of the shift animation [A 11 §2.1]. For about 300 ms HomeDemand evaluates "only Close records, or none → Home".
   - Release to RECENTS: the icons fade in, then vanish when A flips.
   - Release to LAST_TASK: the icons zoom in while the app grows back.

   *Rule:* B has a sub-state `Released(endTarget)` that lasts until the target settles. Rows:
   - HOME → Home
   - RECENTS → Switcher
   - NEW_TASK → Switcher
   - LAST_TASK / REJECT_HOME → Away
   - window mode → Home
5. **`TipState(0)` arrives before the release event.** `resetWindowModeTipsState()` runs before `onGestureEnded` in the same pass [A 11 §3.4]. For zero frames the derived verdict flips from small window to recents or home.
   *Rule:* channel targets and "may show" latches are evaluated once per frame, after all queued events. Never per event.
6. **Blur sequencing under jitter.** Icons (Layered) and cards / tip (Behind) are mutually exclusive, with "nothing" between. Each flip costs a fade-out, a switch and a fade-in, in sequence.
   *Rule:* write it as an explicit three-state machine `HomeContent = Icons | Empty | Cards`. Transitions go only through Empty, with a minimum dwell. Test that Empty time is bounded under jitter.
7. **Window against the card frame.** Released to RECENTS or NEW_TASK, or during quick switch, the window must stay registered with its TaskView in the launcher window. §5.1 has no row for these targets. "Sole writer" then requires the channel to follow `mCurrentShift` and the page scroller.
   *Rule:* for non-HOME targets the window stays in `track` on the simulator. The shift is its own channel (audit 11 says "MOVE → Window, shift as a channel") with the release spring. A hand-over offset must be below 0.5 px before Cards may show, or the same offset is applied to RecentsView.

### (e) Sources: folder, drawer, widget, recents card, notification

| Source | Plan | Problem | Rule |
|---|---|---|---|
| Open folder (FOLDER_STATE, depth 0.5, `K()` false) | A ≠ NORMAL → PassThrough wins over the Open record | PassThrough of *animated* host writes is undefined. The plan cancels Nothing's springs, so there is nothing to pass. The workspace behind the folder is blurred by the native per-icon `RenderEffect`: a third mode outside §5.5 [A 10 D-8]. | PassThrough = the host's animators run and write. The guard records and lets through, synchronously. Mode `Native` is a third value. `Native ↔ Layered / Behind` only under cover or at radius 0. |
| Close into a closed folder | key = component + user + slot. The launch slot (inside the folder) ≠ the close slot (the folder icon). | Identity mismatch. The folder icon is not a square adaptive icon. | Window identity = task id. Icon identity = slot. Record = window part + icon part (B7). Metrics: folder icon, no square. |
| Drawer (ALL_APPS) | PassThrough | The close goes to the workspace icon, or to none. "Centre → slot" has no slot. | A record without an icon: target = Nothing's `mTargetRect` taken as input, no layer, alpha fade. State it. |
| Widget | "not taken over" | The record must still exist for HomeDemand. `FloatingWidgetView` is drawn in the launcher window, so Layered blurs it [A 10 D-15]. | Kind `Unmanaged`: no guards on its leash, logical arrival = `LaunchEnded`. Decide: Behind for the whole record with a fast icon fade, or accept a blurred widget. |
| Recents card | kind `RecentsLaunch` exists; §5.1 has no row | Who writes the leash? M5 deletes `hookRecentsLaunch`. | Unmanaged window until M6. Keep the curve hook until then. |
| Notification (no callback) | "launcher stopped and no record → jump to Away" | The same predicate is true for screen off, a full-screen activity from the launcher's own UI, and an occluding keyguard. The jump shows on return (case h). | The predicate needs the reason. See (h). |
| Swipe home afterwards | no record exists | The plan never says the gesture creates a record. The kind enum has no "dragging, undecided". The icon is known only at release, but §5.2 draws the layer "at record creation". | `AppSwipeStart` or `RecentsAnimStart` creates a record of kind `Gesture`. The icon part attaches at `SwipeRelease(HOME)`. The layer is drawn from the drawable, not from the view's current, hidden, state. |

### (f) Predictive back: cancelled drag, then committed

Facts [A 11 §3.8]: `LauncherBackAnimationController` writes the leash itself during the drag (matrix, crop, radius), a scrim layer with its own blur, `stateDepth`, raw `setLauncherScale(0.9)`, and hides the target icon.

- The plan lists the four events and puts the raw scale write into HostGuards.
- **HomeDemand has no row for B = back drag.**
- The leash writes do not go through `SurfaceProperties` [I: AOSP uses its own `Transaction`]. The §5.1 guard does not cover them, so there are two writers.
- The scrim's blur is a blur writer outside the Blur channel.
- There is no event for "cancel animation finished".

*Rules:*
- B = BackDrag → Peek-like demand (home visible behind the shrinking window).
- `BackCancel` → the record springs to full screen, Away once covered; the record ends on arrival.
- A second `BackDragStart` on the same task takes the record over.
- Add `applyTransform` and the scrim to the guard list, or declare predictive back `Unmanaged` until a later step. Unmanaged is the safer first cut.

### (g) Recents key from an app, dismiss the last card, tap an icon at once

- The recents key is a synthetic gesture [A 11 P2]: start and `SwipeRelease(RECENTS)` in one pass, with no moves.
- Home is parked at Away (alpha 0.95, Layered). By §5.5 the cards must wait for HomeAlpha = 0, about 280 ms [calc, §2 below]. The key is expected to be instant.
  *Rule:* the destination is known while the app still covers the screen (shift 0, opaque). Apply HomeAlpha → 0 and mode → Behind by `jump` on that frame. Generally, **decisions that arrive while covered are applied by jump**, and "covered" is a defined predicate (S16).
- Dismissing the last card → `OverviewToHomeAnim` (raw scale preset 0.92, `WorkspaceRevealAnim`) [A]. Region A flips at `StateTransition` Start. Fine, with a hand-over.
- Tap at alpha 0.3: see (c) item 8.

### (h) Screen off mid-flight; unlock into the app; unlock to home

Not defined by the plan. Failure chain:

1. Frames stop with the display. Contracts are evaluated in `frame()`. The 1.5 s watchdog is not said to be real time. If it lives in `frame()`, Shell's track stays blocked until the next frame.
2. On wake the motion clock advances at most 50 ms. The flight resumes mid-air after the unlock.
3. Launcher stopped by the keyguard and no record → jump to Away. Unlock to home → the rule says Home → HomeScale animates 0.88 → 1 and blur clears, on top of `UnlockZoomHook`'s own zoom. Nobody asked for a second zoom at unlock.

*Rules:*
- Add `ScreenOff` (display state) and a keyguard state to the events.
- `ScreenOff` → every record jumps to its end and completes its contract. All channels jump to their targets.
- Watchdogs run on a `Handler` in real time.
- While the launcher is not started, HomeDemand changes are applied by jump.
- On `STARTED` with no record: hold the covered values until `CloseStarted` (→ animate Home), or until resumed with `TRANSITION_ACTIVE` clear (→ jump Home). A home-key close must still animate; an unlock must not. Without the transition flag the two are indistinguishable. This cell needs information the events do not carry.

### (i) Launcher killed mid-flight, Shell transition still running

- R9's "clean up leftover layers with our prefix in the new process" is not possible, since a new process has no handles to the old layers. It is also not needed: the layers die with the client's handles [I]. Cut it.
- The real gap is the new process's **initial state**. The core starts with A = NORMAL, no records and Home, while an app may be on top or the launcher may be restored into OVERVIEW or ALL_APPS. The same holds after an activity recreate.
- *Rule:* an `Init(snapshot)` event built once by the adapter (activity flags, `StateManager.getState()`, recents animation running or not). Channels `jump` to it. Until `Init`, every channel is in PassThrough.

### (j) Rotation or a configuration change mid-flight

- R10 jumps the records to their end. That is acceptable under the rotation screenshot.
- Font scale and dark mode recreate the activity: every View reference in the sinks is stale → `Init` again (case i).
- A navigation-mode change makes `y8.e` inert [A].
  *Rule:* state that the director is active in gesture navigation only. Three-button gets the home-side channels only.
- A finger held down through a rotation.
  *Rule:* `ConfigChanged` forces B → None.

### (k) A second gesture while the first release is animating

AOSP routes the touch to the launcher when the previous gesture is animating to the launcher [A 06 §1.4]. It becomes a home-origin swipe during a close flight: HINT_STATE, then the drawer or overview.

- HomeDemand → PassThrough while a Close record flies. The landing target needs `S_ref` = the passed value ((c) item 3).
- If the workspace fades or translates (drawer, overview), the layer lands on a slot whose icon is leaving.
  *Rule:* in states where the workspace is not the content, the layer's alpha is multiplied by the workspace's and its position follows the workspace's translation. The claim is released under alpha 0. ColorOS has the same special cases [A 12 §3].
- A cancelled gesture, `onGestureCancelled()`, goes straight to `handleNormalGestureEnd(isCancel)`, **not** through `onGestureEnded` [A 11 §3.4]. The plan's `SwipeRelease` source never fires. Region B is stuck in "app swipe", HomeDemand stays Peek or Switcher, and icons can stay hidden. This is `HomePeek`'s missing cancel path rebuilt inside the director. §5.4 claims B "returns to none" without naming the event.
  *Rule:* B4.

### (l) The app crashes or finishes itself during its opening flight

Shell cancels the launch and the leash is released. The finish transaction shows the task's true state. A return-home transition then brings `CloseStarted` with a new leash, 1–3 frames later.

- As written ("reverse = same record, value and velocity kept") the sequence on screen is: mid-air → full screen (Shell, during the gap) → **mid-air again** (our resumed state) → icon. The plan creates this flicker.
- *Rule:* B2. When a leash is lost without a successor in the same pass, the window state is re-based to the kind's end state by `jump(reason = "leash lost")`. The next transition starts from what Shell showed.

### (m) Shell merges or aborts; CHANGE instead of OPEN

- `start activity abort` → `y8.e.B()`. No event (case a).
- CHANGE: `LaunchStarted` arrives with no opening target. The record has no leash.
  *Rule:* a record without a leash is `Unmanaged`. Keep the TO_FRONT fallback with its alpha-1 guarantee.
- The early logical end puts more taps into the window between finish sent and finish committed. The existing gate covers it. Keep it required, with its watchdog.
- **A new race from the early contract.** The plan sends the finish in the frame of logical arrival. That frame's surface values ride an on-draw transaction that has not been committed. Shell's finish can land first. Later writes go to a released `SurfaceControl`, which throws on the launcher's main thread [I].
  *Rule:* the contract finish is issued from the committed listener of the transaction carrying the record's final leash state, with a two-frame timeout. The sink checks `isValid()` on every leash and turns a failure into a `LeashInvalid` event.

### (n) Animator scale 0 and 5; thermal blur toggling

- **Scale 0:** `animTo` becomes `jump` [P]. Fine.
- **Scale 5:**
  - R13 says the clock is "multiplied" by the scale. It must be divided.
  - The watchdogs are real time: the 1.5 s one, `y8.e`'s 1000 ms, the 300 ms gate. A 400 ms flight lasts 2 s and trips the watchdog on every transition.
    *Rule:* watchdog = max(base, expected settle × scale + margin).
  - Finger velocity is in real time and springs are in motion time.
    *Rule:* convert at `track → animTo`. Test C1 in **real** time.
- **Thermal:** SurfaceFlinger drops the blur on its own schedule, so blurred icons turn sharp in one frame. We cannot prevent it.
  *Rule:* `BlurAvailability(false)` → `jump` the radius to 0 (logged).
- **The mode rule breaks when blur is off.** "Radius is always 0, dimming still applies" [P] makes "radius = 0" true on every frame, so the mode may switch on any frame. Layered dims icons and wallpaper; Behind dims the wallpaper only. Icons would flash between dim and bright.
  *Rule:* B6.

### (o) `y8.e` timers in the middle of the above

| Timer | Where it bites | Plan | Rule |
|---|---|---|---|
| 300 ms input hold (`g`) | (a): replay burst; (b)/(c): a swipe right after a tap is late and compressed | not mentioned | event-time samples; a test with the whole gesture in one frame |
| 1000 ms abort (`D`) | (c): `B()` fires; held finish runs; `f0()` → `y8.l.f()` (alpha 1, scale 1, depth) | `y8.l.f()` guarded [P]; no event for the abort | `LaunchAborted`; treat `f0()` as a `HostReset` event that also updates the debt ledger (B5) |
| 150 ms double-click guard | a deferred launch re-issued by the gate can be dropped [I] | not mentioned | verify in M1 shadow mode |
| 400 ms `TransitionSmoothHelper.updateDuration` | (a), (b): the linear blend in the simulator's input | contract lists the snapshot only | disable the blend (case a item 4) |
| 500 / 350 ms placeholders | ended at logical arrival [P] | for an **open** the gain is nil, see below | state it |
| 3000 ms recents start timeout | B stuck if no handler reset event | `StartTimedOut` exists | route to B → None and re-base the record |

**The early release of an opening flight is nil [calc].** Logical arrival of an open must be sub-pixel on every edge, or Shell's finish transaction cuts the tail with a visible snap. With the plan's scale response 0.295 s, critically damped, 0.5 px of 2400 px is reached at ωt ≈ 11, about 516 ms. Position (0.25 s) takes about 437 ms. The 500 ms placeholder is not shortened. §6.3's claim ("ending the placeholder at logical arrival shortens the touch lock") holds for closes only.

---

## 2. HomeDemand (§2.4) and the blur mode (§5.5)

### 2.1 Opposite pulls

| State | iOS / ColorOS | Plan as written | Fix |
|---|---|---|---|
| A closing + B opening | home goes away again (ColorOS [A 12 §4]; iOS assumed) | Away. Correct, but A lands on the wrong rect ((c) item 3). | `S_ref` composition |
| Close flying + home-origin swipe (drawer, overview) | AOSP sends the touch to the launcher | PassThrough; the layer lands on a leaving icon | layer follows workspace alpha and translation |
| Released to RECENTS, before A = OVERVIEW | cards | **Home (icons fade in)** | `Released(endTarget)` rows |
| Released to LAST_TASK | app returns | **Home (icons zoom in)** | same |
| Back drag | home visible at 0.9 | undefined | row |
| Quick switch | no icons | undefined; icons at Peek | row |
| Close in its visual tail + overview entered | — | icon layer over the cards | release the claim on leaving the NORMAL family |
| Launcher started by an unlock, no record | no zoom | Home, animated from Away | jump while not started |

The rule order in §2.4 is itself a statement and needs to be written as a priority list. Today it is a code block whose `B = app swipe` branch has no `else`.

### 2.2 The blur-mode rule: where it is violated or costs more than stated

**The cost is understated [calc].** HomeAlpha's spring is 1.0 / 0.23, ζ = 1, ω = 27.3 /s. "HomeAlpha = 0" is never reached by a spring.

| Remaining alpha | Time | With `SPEED` 0.8 |
|---|---|---|
| 5 % | 174 ms | 139 ms |
| 2 % | 213 ms | 171 ms |
| 1/255 | 282 ms | 226 ms |

§10 item 2 says "about 150 ms": that is the 5 % point. Switching at 5 % turns 5 %-opaque icons from blurred to sharp. The plan needs a threshold, a snap to 0 below it, and a statement of which number the owner is agreeing to.

**The common recents gesture hits the worst case.** A swipe up that decelerates and lifts: the pause is detected by rapid deceleration (factor 0.6 [A]) tens of milliseconds before the lift. Cards are needed about 50 ms after the verdict flips. With the rule as written the adjacent cards appear 200 ms or more late, on the most common path into recents.

**Is a delay acceptable there?** Yes, under these conditions:
1. It is at most about 100 ms.
2. The gate *starts* the cards' entrance. The attach slide begins from its off-screen offset when the gate opens. A binary visibility gate over an animation already in progress is a pop.
3. The live window, which is the main card, is not delayed.

Proposal:

1. The Switcher fade is a **duration-bound** fade: smoothstep or critically damped to ε = 0.02 in at most 100 ms, then `jump(0, "below ε under blur")`. iOS's 0.23 s spring has no claim here: iOS keeps the icons at 0.6 in the switcher and Nothing's layout forces 0 [A 10 B]. Report 08 already says deadline-bound effects may need timed dynamics.
2. The gate triggers the entrance clock of Cards and Tip.
3. Optional: render the **Tip** in its own small `SurfaceControl` above the blur layer. It is two static bitmaps, the same technique as the icon layer. It then needs no gate and follows Nothing's haptic at once. Today it is 400 ms late or more [A 10 D-12]; under the plan it would be about 200 ms late.
4. Rejected:
   - Lifting the cards above the blur: they are live Views.
   - A blur layer between the workspace and RecentsView: one window, one surface.
   - Behind plus per-icon Gaussian: the owner already refused it.

**Holes in "the two modes are pixel-identical at HomeAlpha = 0 or radius = 0":**

| Hole | Why | Fix |
|---|---|---|
| Dimming | Layered dims the icons, Behind does not. At radius 0 with dim > 0 and icons visible the modes differ. With thermal blur off this is every frame. | Dim is its own layer at a fixed z, independent of the mode. Or: switch only at `HomeAlpha = 0 ∨ (radius = 0 ∧ dim = 0)`. |
| Other launcher-window content | HomeAlpha covers the workspace, hotseat and indicator. Cards, the tip, scrims, `FloatingWidgetView`, drawer content and frosted (Lucent) widget regions are also under the Layered blur. | Predicate: `launcherContentVisible = ∅ ∨ (radius = 0 ∧ dim = 0)`. Going *back* to Layered requires Cards = 0 and Tip = 0 first. |
| Third mode | PassThrough states keep the native per-icon blur (§10 item 3). | `Native` is a value of the mode. Same switching predicate, plus "covered by an opaque app". |
| "Icons visible and blurred → Layered" | Not always reachable. Release HOME from the Switcher (Behind, icons at 0) fades the icons in sharp. A tap during that return goes Away with alpha 0.95 and radius rising. The switch is illegal until the app covers. | `desired` and `actual` mode. Actual follows desired at the first legal frame. "Covered" is a legal frame. Document that release-home from the Switcher shows sharp icons (the behaviour of commit de1afa4). |
| Thermal | SurfaceFlinger cuts the blur on its own schedule. | `jump`, logged. A known, accepted visible event. |
| Underdamped radius spring (ζ 0.776 / 0.574) | It crosses 0 with slope and is clamped [A 10 D-4]. The kink remains. Above 1 it clamps too. | ζ = 1 for bounded properties, or define the clamp as part of the curve. |
| Wallpaper zoom | "0 while owned, pass-through otherwise" [P]. At the boundary the zoom steps by up to 0.1 × depth (5 % at folder depth 0.5), through a binder call that lands at least one frame late [A 06 §3.2]. | Wallpaper zoom is a channel with `handover`. Accept and document its one-frame lag. |

**M2 acceptance test for the central claim.** Capture a screenshot in each mode at HomeAlpha = 0 with a non-zero radius, and at radius 0 with icons visible. Diff the pixels. If the diff is not empty the rule is void and must be re-derived before anything depends on it.

---

## 3. Logical end vs visual end, and the icon hide claim (§5.2)

### 3.1 How long the claim lasts [calc]

Visual end needs "HomeScale at rest" tight enough for a 0.5 px hand-over: (1 − S) × d < 0.5 px.

- With d = 1000 px, 1 − S < 5 × 10⁻⁴.
- The overdamped spring (0.48 / 1.12, tail 8 /s, 95 % at 433 ms) reaches that at about **745 ms** after the release (d = 500 px: about 660 ms).

For roughly 0.7 s after every close the real icon is hidden and a surface that takes no input stands in for it. Every hazard below lives in that window.

### 3.2 Proposal: shorten the window with a derived counter-translation

After the window part has landed (centre spring within 0.5 px, app alpha 0), hand over **at once**:

- Show the real icon and hide the layer in the same launcher frame.
- Give the real icon view a per-view translation `(slotRest − pivot) × (1/S − 1)` in parent coordinates, through its own translation index. The icon is then drawn exactly where the layer was: on the rest slot, at size slot × S.
- The term is a derived quantity: no spring, zero when S = 1, recomputed each frame from HomeScale.

Effects:
- The picture is identical to the plan's (and to [13]).
- The claim lasts about 300 ms instead of about 700 ms.
- "Release the claim now" becomes free at any moment after landing.
- The icon is a real, touchable, scrolling View while its neighbours still zoom.

### 3.3 Ownership and release in every case

Definitions (replacing "the IconLayer holds a hide claim"):

- A **claim** is keyed by slot identity (container, screen, cell, item id), never by View object. The View is resolved at use.
- It is reference-counted by the icon parts of records. A slot has at most one layer.
- The claim is state of the core, not a callback. A generation bump moves it to the new generation. A dropped continuation can never drop a release.
- Nothing's show and hide calls are guarded and recorded as host truth (B5): `setIconVisible`, `setForceHideDot`, `setLauncherTargetViewVisible`, `mEndRunnable`.

| Event during the claim | Plan | What goes wrong | Rule |
|---|---|---|---|
| Tap the slot | same key → takeover | fine; the best case | keep. The layer continues; press feedback is not shown. |
| Long-press / drag | — | a `DragView` appears while the layer still stands: two icons | `DragStart` on a claimed slot → hand over now |
| The icon is a folder; tap opens it | — | the folder animation starts from a hidden icon | leaving the NORMAL family → hand over now |
| Page scroll | slot = "fixed point" | the layer floats over the next page for up to 0.7 s. Common: the user pages right after going home. | `PageScroll(offset)` input. The layer centre adds the scroll rigidly. Off screen → hand over. With §3.2 the window is short. |
| Item removed (uninstall) | — | the layer lands on an empty cell, then vanishes | `SlotGone` → fade the layer over 100 ms, drop the claim |
| Workspace rebind (new View objects) | — | the new view is visible *and* the layer is: a double image up to (1 − S) × d apart | `Rebound` → re-resolve the view by item id and re-apply the claim, or hand over now |
| Badge / dot / icon change | drawn once | the dot pops at the hand-over | the layer never contains the dot; the dot fades in after the hand-over. State it. |
| Drawer / edit / overview | PassThrough | layer over other content | layer alpha × workspace alpha; follow translation; release under alpha 0 |
| A second flight to the same slot, same task | takeover | fine | — |
| Same slot, **different task** (two instances of one component) | key equal → takeover | the second window inherits the first record's state and jumps | window identity = task id; one icon part per slot, shared |
| Same task, **different slot** (two shortcuts; drawer launch, workspace close) | key differs → two records on one task | two writers for one window | the window part moves to the new record; the old record keeps its icon part only |
| Record evicted by the N cap, `LauncherDestroyed`, `ConfigChanged`, `ScreenOff` | "jump to end" | the claim release is not stated | every record end path releases through one function |
| Predictive back hides the target icon | — | on cancel Nothing's show is swallowed | the claim follows the BackDrag record; cancel releases |

### 3.4 Where a permanent leak can happen, and how to detect it

A leak needs both a guard that swallows Nothing's show and a release of ours that never runs. Paths:
- an exception inside `step` or the sink after the claim was taken;
- a record end path that skips the release;
- a claim taken on View V and released on V′ after a rebind, if the claim is implemented on Views;
- a region stuck active, so quiescence never comes.

Detection and repair: the **quiescence audit** of B5. At quiescence every guarded property is set to the host's last requested value and the guards are disarmed. A hidden icon cannot survive that. Each repair is logged with the record's history. In addition a claim older than 2 s of real time is force-released and logged.

Add invariant 4′ to §8.1: at quiescence, claims = 0, layers = 0, armed guards = 0, FrameDriver unregistered.

---

## 4. The motion clock and the frame driver

### 4.1 Where a frame can show a stale value

| # | Mechanism | Stale frame | Plan | Fix |
|---|---|---|---|---|
| 1 | Events only processed at frame start. `CloseStarted` and Nothing's instant `y8.l.h()` (BACKGROUND_APP → NORMAL, alpha 1) happen in one call stack; the guard arms next frame. | icons at alpha 1 for one frame | §2.5 step 1 | B3: `step` at arrival |
| 2 | PassThrough values queued as `HostWrite` and applied next frame, while unguarded properties of the same state change apply now | one frame of mixed state at every non-animated `goToState` | "pass through" (timing unstated) | PassThrough is synchronous: the write goes through, the guard records |
| 3 | A host write after our slot, inside the traversal (layout or pre-draw callbacks) | that frame draws their value | R5; check "before the next frame's evaluation" | read back in `CALLBACK_COMMIT` of the same frame, so traversal-time writers are distinguished from between-frame writers |
| 4 | On-draw and immediate transactions for one layer in consecutive frames | frame N's on-draw lands after frame N+1's immediate: old value last | R6 / R7: "if not drawing, apply directly" | never mix for a layer without a flush. Switch path only after the last on-draw transaction's committed callback. |
| 5 | `applyTransactionOnDraw` on a frame that does not draw because the launcher is stopping | the transaction waits and applies at the **next** draw, minutes later: a stale matrix, alpha, layer show or blur radius on the next return home | R7 says "the FrameDriver judges whether the frame will draw". Not knowable at the insets-animation slot. | on `ActivityFlags(!STARTED)` or surface loss, discard pending on-draw transactions (keep a handle; merge into an immediate apply in order). Journal every transaction with a sequence number and its commit. |
| 6 | Finish sent in the frame of logical arrival | Shell's finish races our last on-draw transaction | — | finish from the committed listener (case m) |
| 7 | Frames where only surfaces change | on-draw needs a draw | "merge into the frame" | the driver owns a 1 × 1 tick view and invalidates it; never the root |
| 8 | Leash writes after Shell reparented or released | no-op at best, exception at worst | — | `isValid()`, `LeashInvalid`, safe mode on an exception |
| 9 | Wallpaper zoom through binder | at least one frame late, always | — | accept; never use it as a cover |
| 10 | The launch runner posts to the **front** of the main queue [A] | `LaunchStarted` overtakes earlier-posted messages; event order ≠ causal order | R2 covers same-frame order only | property test: front-posted events reordered across earlier queued ones |

### 4.2 The capped clock

- **The cap is in milliseconds.** At 60 Hz one dropped frame is 33.3 ms, above the 32 ms cap. The idle timers drop to 60 Hz after a 3 s still finger, and battery saver does too.
  *Rule:* cap = 2.5 × the current frame interval, taken from the Choreographer's frame data.
- **Debt is unbounded.** Ten 100 ms frames during a cold start leave the motion clock 680 ms behind. Real-time deadlines still run: the watchdog, `y8.e`'s 1000 ms, Shell.
  *Rule:* the lag is capped at about 100 ms. Beyond that the clock catches up at up to 1.25×, or the record is declared late and its contract completes while the picture continues.
- **Two time domains.** Touch samples are in real time. Springs, offsets and `t₀` are in motion time. "t₀ = the last sample's time" [P] needs a mapping.
  *Rule:* `motion(sample) = motionNow − (frameReal − eventReal)`, clamped to the previous frame's motion time. One function, tested.
- **Contradiction.** §3 says the response is "linearly cross-faded for a short time" on a retarget. §2.5 says springs are "always closed form, `f(t − t₀)`". A spring with time-varying ω has no closed form.
  *Rule:* cut it, or define it as a cross-fade between two closed-form trajectories. I would cut it until a measured acceleration step shows.
- Report 06 §3.3 recommends absolute time: a late frame shows the later position. The plan chose the cap. That is a legitimate choice, but it is the owner's, and the consequence (flights last longer in real time after stalls) should be shown to him with the lag bound.

### 4.3 The on-device invariant

The plan's self-check covers View properties in debug builds. Add:

1. **Always on, cheap:** the read-back of about six floats per frame, in release builds too, with a counter. K violations → demote the channel (§7).
2. **An independent oracle for surfaces:** a SurfaceFlinger layer trace (perfetto `android.surfaceflinger.layers`, or winscope) recorded during scenario runs, joined to the journal by vsync id. Assert per frame that "layer matrix / alpha / crop as composited = journal output for that vsync". This is the only check that sees transaction order, Shell's writes and the stuck on-draw transaction. The screen-recording detector stays as the third line.
3. Every transaction gets a sequence number per layer. A committed callback out of order is logged.

---

## 5. Inertialized hand-overs

Worst-case offsets on a 1080 × 2400 px screen. The decay rate is not specified in the plan. I assume critical damping at ω ≈ 20–25 /s (ColorOS uses 400 / 1.0, ω = 20 /s, 95 % in about 240 ms).

| # | Hand-over | Worst-case offset | Verdict |
|---|---|---|---|
| 1 | Launch spring → finger tracking | centre about 1000 px, width about 0.8 × screen, alpha up to 0.7, plus genie row deltas. With 5000 px/s of spring velocity the offset grows a further v/(eω) ≈ 90 px before decaying [calc]. | Acceptable; it reads as momentum. Conditions: velocity term on unbounded components only; ω stated; Nothing's linear blend disabled; applied in the start transaction. |
| 2 | Reverse-open → tracking (case b) | about 0.55 × width | as 1 |
| 3 | Tracking → release spring | none by construction. The risk is the velocity estimate (bursts, stale samples, resampling). | event-time estimator, 40 ms staleness rule |
| 4 | Record takeover, same leash (reverse) | none | fine |
| 5 | Record takeover, **new leash** | none if written in the start transaction; **the whole window** for one frame if not | must be a start-transaction write; a `jump` to Shell's state when the leash was lost |
| 6 | PassThrough ↔ owned, HomeScale | 0.05–0.12 of scale; at d = 1000 px that is 50–120 px of icon motion | visible icons: decaying offset. Icons at alpha 0 or covered: **hard jump**, since a decaying offset would still be running when the icons reappear. |
| 7 | PassThrough ↔ owned, **pivot** | changing the pivot at scale s moves content by (1 − s) × Δpivot: tens to hundreds of px | not addressed. "The channel owns the pivot, screen centre" conflicts with states that scale about their own pivot. Change the pivot only at s = 1 or alpha 0; otherwise fold the equivalent translation into the offset. |
| 8 | PassThrough ↔ owned, HomeAlpha / blur radius / dim | up to 1.0, position only | fine as a fade when visible; jump under cover |
| 9 | Icon layer → real icon | 0 by the assertion; (1 − S) × d if HomeScale's target is not 1 (case c); a 10 % size pop at creation from the press scale; a dot / label pop | `S_ref` composition; start the layer at the drawn scale and alpha; render the layer 1:1 at rest size through the same draw path; §3.2 |
| 10 | Blur mode | no numeric offset | hard switch on an invisible frame only (B6) |
| 11 | Icon layer z (above / below blur) | sharp ↔ blurred icon | never while visible with radius > 0 |
| 12 | Wallpaper zoom, owned ↔ PassThrough | up to 5 % wallpaper scale | channel with a hand-over |
| 13 | Coordinate space on a leash swap | 0 if right; the whole window if the root offset is wrong | hand over in screen space; device test with split roots |
| 14 | Cards: `goToState(OVERVIEW, false)` overwrites three properties once [A 11 §2.3] | up to the rise amplitude | guard `RecentsViewStateController.setState` |

**Where "rubbery" is a real risk:** offsets larger than about 10 % of the remaining travel that decay *slower* than the base motion. Rows 1 and 2 are safe, because the finger dominates. Row 6 is the dangerous one: a slow residual on the home screen's scale reads as drift when the user is not touching anything. Decay it fast (ω ≥ 25 /s) or jump under cover.

**R14's budget needs numbers in the plan.** Suggested bounds per type: row 1 unbounded but logged; rows 4, 9, 13 ≤ 0.5 px; row 6 ≤ 0.12 scale; any other offset above 2 px is a test failure.

---

## 6. The "total transition table" claim

### 6.1 Counting

§2.2 names **34** event types. Add about 4 internal ones (logical done, visual end, watchdog, the synthetic "stopped without a record").

Region states as the plan defines them:
- A: 14 launcher states.
- B: 4.
- C: 5 kinds × 5 contract states × 3 visual states = 75 per record.

Cells if the regions are treated independently: 34 × (14 + 4 + 75) = **3162**.

With the states this review shows are needed:
- A with a "transition in flight" flag: 28.
- B with verdicts and `Released(target)`: about 14.
- C with kinds Gesture and Unmanaged, a pending state and a leash state: about 420.
- About 50 events.

That gives about **23 000** cells.

`sealed` + `when` proves coverage of *one* region's state against the event type. It proves nothing about guards that read another region: HomeDemand reads all three, and the record lookup reads every record. The joint space for one record is 14 × 4 × 75 × 34 ≈ 143 000. A single `else ->` voids the claim silently.

*Change to the plan:*
- Forbid `else` in `step` with a lint.
- Generate the table as a file: one row per cell, with `transition | ignore + log | impossible`. The owner reviews it and a test counts it.
- Say plainly that totality is per region, and that cross-region behaviour is covered by the property tests.

### 6.2 Cells whose right answer is unclear

1. `LaunchStarted` with B = home swipe in progress (a2).
2. `SwipeRelease(HOME)` on a record whose finish Nothing holds (OPEN_WAITING).
3. `StateTransition(→ OVERVIEW / ALL_APPS / EDIT)` with a Close record in its visual tail.
4. `FlightEndRequested` on an Open record mid-air (`finishExistingAnimation`).
5. `RecentsAnimCanceled` on a flying CloseGesture record. Who took the screen? The event does not say.
6. `ActivityFlags(started, not resumed)`: a translucent activity or the assistant over home.
7. `EndTargetChanged(LAST_TASK)` after the finish to home was already sent.
8. `HostWrite(scale, index 1 / 4 / 5)` (unfold, widget sheet, folder) during an owned phase. Which index wins when the phase ends?
9. `ConfigChanged` with a finger down.
10. `LauncherDestroyed` with a launch queued behind the finish gate. The launch is lost.
11. `BlurAvailability(false)` in Layered with icons visible.
12. `LaunchRequested` for a key whose record is pending (double tap inside the 150 ms guard).
13. `TipState` with B = None (the reset before the release).
14. `BackCommit` for a back that does not go home.
15. `CloseStarted` with no record and a launcher that was just started (home key vs unlock).

### 6.3 Information the events do not carry

- The close's target slot. Which icon did Nothing pick, or none?
- `windowMode` on `SwipeRelease(HOME)`.
- The task id on every record event. The key (component + user + slot) collides for two tasks of one component.
- Leash identity and a leash generation on `RecentsAnimStart`, `LaunchStarted`, `CloseStarted`.
- Whether a `StateTransition` is user-controlled (progress-driven) or timed.
- Why the launcher stopped (screen off, covered, keyguard).
- The MotionEvent time on `SwipeMove`.
- Page scroll, slot removal, rebind, drag start, touch-down on home.
- Abort (`y8.e.B`), multi-open start (`y8.e.e`), gesture cancel, handler invalidated, consumer switched.
- "Transaction committed" for the frame that carries a record's final state.

### 6.4 Invariants missing from §8.1

9. **Leash safety.** No write to a leash before its start-transaction write or after its release. Every record with a leash wrote its first state in the start transaction.
10. **Debt conservation.** At quiescence, claims, layers, armed guards and swallowed-but-unapplied host values are all zero, and the driver is unregistered.
11. **Real-time liveness.** Every contract completes within W ms of real time for any frame delivery, including none.
12. **PassThrough fidelity.** In PassThrough, output = the last host value + a residual whose magnitude never grows and is zero after T.
13. **Time-split invariance.** Evaluating one frame of dt, or two of dt/2, with no events gives the same values. This catches hidden per-frame state.
14. **Rate independence.** One event trace sampled at 60, 90 and 120 Hz gives equal values at common timestamps.
15. **Rigid relations.** Each frame: icon layer rect = f(window rect); icon size = slot × HomeScale; centre target = slot mapped by `S_ref`.
16. **Jumps only when invisible.** Every `jump` happens on a frame where a visibility model (covered, alpha 0, radius 0) says the property cannot be seen, or carries a reason from a short whitelist (leash lost, thermal, screen off, config).
17. **Mode exclusion.** Layered ⇒ Cards = 0 ∧ Tip = 0 ∧ no in-window floater. Icon layer z is constant while visible with radius > 0.
18. **No orphan gesture.** B ≠ None ⇒ a pointer is down or a release is animating. B returns to None within T of the last input.
19. **Velocity continuity in real time**, at animator scales 0.5, 1, 5 and across `track → animTo`.
20. **Bounded clock lag.** Motion-clock lag ≤ L.
21. **Numeric safety.** No NaN or infinity for dt = 0, equal sample times, zero-size rects or scale 0.
22. **Replay determinism.** Replaying a journal reproduces every output bit for bit: no wall clock, no hash-order iteration.
23. **Hand-over budget** per type (R14, which is not in the §8.1 list).
24. **Per-frame order independence.** Not only the final state (item 8 of the plan) but each frame's output is equal for same-frame permutations.

The generator needs shrinking (a property-testing library, not hand-rolled random loops). Otherwise a 400-event counterexample is useless.

### 6.5 Generator scenarios most likely to expose bugs

1. Tap A; `LaunchStarted` delayed 0–60 frames; the whole gesture (start, N moves, release) delivered in one frame.
2. Close A; at a random time tap A (reverse); at a random time swipe again; random end target; five rounds. Tests offset stacking and progress monotonicity.
3. Close A; tap B; B starts through multi-open, or never (the abort at 1000 ms); held finish.
4. Verdict jitter: pause / tip / attached toggled every 1–3 frames for 2 s; release on any frame, to any target, including window mode.
5. Leash loss: `FlightCanceled` with no successor; with a successor after 0–3 frames; with a different root offset.
6. Frame starvation for 0.1–10 s at a random moment (screen off), then a burst.
7. `LauncherDestroyed` + `Init(snapshot)` at a random moment, with a random reality (app on top, home, overview, drawer).
8. Slot mutations during the tail: removed, moved, rebound, page scrolled, folder opened, drag started.
9. One component with two tasks; one task with two slots; a close to slot X while slot Y of the same app is tapped.
10. Six launches and closes of different apps within 300 ms (record cap, layer cap).
11. `StateTransition` Start without End; End without Start; a state change to ALL_APPS / EDIT / OVERVIEW during flights.
12. Animator scale changing among {0, 0.5, 1, 5, 10} mid-flight; `BlurAvailability` toggled every k frames.
13. Back: start → progress → cancel → start → commit, with `CloseStarted` missing or doubled.
14. Every continuation event replayed 1–2 s late with its old generation.
15. dt pathologies: 0, 1 s, alternating 4 / 40 ms, a 120 → 60 Hz switch, a frame time that moves backwards.
16. `RecentsAnimCanceled` or `StartTimedOut` at any point after `AppSwipeStart`, including before the first move.
17. Gesture cancel (`onGestureCancelled`) with no `SwipeRelease`.
18. Notification launch (flags only), then a swipe with an unknown task and no icon at release.

---

## 7. Adapter robustness

### 7.1 What a silently dead hook looks like

| Source | Visible failure when it stops firing | Would R12 / §6.1 catch it? |
|---|---|---|
| `SwipeMove` (`updateDisplacement`, three lines: an inlining candidate) | the Window guard swallows Nothing's writes and the channel has no input: **the window freezes under the finger** | No. R12 is a long-term zero count and the failure is immediate. |
| `SwipeRelease` / `setEndTarget` | B stuck; the home screen stuck in Peek or Switcher (icons hidden) | No. Not a write conflict. |
| `AppSwipeStart` | home stays at Away under the drag; no Peek | only by eye |
| `LaunchStarted` | Nothing draws the window; home stays sharp at scale 1, then jumps under cover | counter, eventually |
| `CloseStarted` | home stuck at 0.88, blurred and dimmed, until the "no record" rule fires at resume | self-heals late, if the flags hook is alive |
| `ActivityFlags` | "covered" is stale: Away forever, or Home behind an app | no |
| `StateTransition` | A stale: owned values written over the drawer or overview. Persistent and catastrophic. | the read-back shows nothing, since we are the only writer |
| A HostGuard | two writers: alternating values every frame | debug builds only [P] |
| `RecentsFinishCommitted` | launches queued forever | the 300 ms watchdog exists |
| A DexKit miss on `y8.e` / `y8.l` / `y8.w` / `y8.j` | home-side guards absent: two writers on alpha, depth, scale | loud at install if treated as required |
| A semantic change with the same signature | anything | nothing but scenarios |

"A source at zero for a long time" detects none of the immediate failures.

### 7.2 Design rules that make a dead hook harmless

1. **Fail open: tap and guard are the same hook wherever possible.** For tracking, the input is the value the guard swallowed (the matrix Nothing computed for that leash), not a separate `SwipeMove` tap. If the hook dies, Nothing's write goes through and the result is stock behaviour. A frozen window is impossible.
2. **Prefer framework listeners to hooks** where one exists. They cannot be inlined or renamed:
   - `ActivityLifecycleCallbacks`;
   - a `StateManager.StateListener` proxy [A 11 §3.6];
   - `CrossWindowBlurListeners`;
   - a `ContentObserver` for the animator scale;
   - display and keyguard listeners.
3. **Consistency laws between redundant sources**, checked on the first occurrence:
   - a swallowed leash write without a record in `track`;
   - `SwipeRelease` without a start;
   - a host "away" write (`y8.l.a`) without `LaunchStarted` within two frames;
   - `RecentsAnimStart` from a gesture without `AppSwipeStart` within N ms;
   - `StateManager.getState()` read at each record or gesture start against region A.

   A broken law is an immediate, logged demotion. It is not a statistic.
4. **Self-healing snapshots.** The adapter sends `StateSnapshot` (state, flags) at every gesture start, record start and quiescence. The core reconciles A and "covered" to it.

### 7.3 Boot-time self-test

A gesture cannot be dry-run at boot. What can be checked at install:

- Every required method and field resolves, with the expected signature. Every DexKit query has exactly the expected number of results.
- **Caller counts of each choke point** match the audited numbers (for example `y8.l.e` has two call sites [A]). A new caller is an unknown writer.
- Deoptimization of every required caller succeeded.
- A canary through each setter guard that can be called on a detached dummy (`MultiScalePropertyFactory.apply`, `setDepth` with the current value): did our hook see it?
- **Verification is keyed by (build fingerprint, launcher APK version, launcher compiler filter and odex time).** The key changes with an OTA, an app update, or background dexopt moving the launcher from `verify` to `speed-profile`: the event CLAUDE.md names as the cause of dead hooks. A changed key → shadow mode until every required source has fired and every law of §7.2 has held at least once. Then the key is stored as verified.

### 7.4 Safe mode

Levels:

| Level | Meaning |
|---|---|
| L0 | full |
| L1 | home side only; windows drawn by Nothing; records `Unmanaged` |
| L2 | shadow: observe and log; stock animations |
| L3 | launcher hooks not installed |

"Required" per channel:

| Channel | Required. Any one missing → the channel is off. |
|---|---|
| Core (everything) | frame slot, lifecycle and state listeners, `Init`, sinks, kill switch |
| Window + IconLayer | launch start from **both** paths (runner, multi-open); close start from both factories; the flight end / cancel / reverse hooks and `RectFSpringAnim` fields; recents start / cancel / finish sent / finish committed; gesture start / release / **cancel**; the leash guard; the start-transaction hook; the snapshot-blend disable |
| HomeAlpha | all seven writers of audit 10 §1.4, and the state listener |
| HomeScale | the factory choke point, `y8.w.l`, the four raw `setScale` bypassers |
| Blur | `setDepth`, the blur gate, `setBaseSurfaceOverride`, availability, and a passed M2 pixel test |
| Cards, Tip | optional; off → stock for those |

Dependencies:
- IconLayer needs Blur's mode. If Blur is off, the z is fixed above.
- Window's landing size needs HomeScale. If HomeScale is off, read the host's value as an input.

Demotion:
- **At run time:** a broken law or K read-back violations → at the next quiescent point demote to L1 or L2 for the rest of the process. The settings app shows a health page with per-source counts and the last violation. A crash-class violation (an exception in the sink or in `step`) demotes at once: records jump to their end and guards disarm.
- **Across restarts:** the launcher crashing N times within M minutes with our frames on the stack → L3, stored. The project already has this fear for SystemUI; the launcher deserves the same guard.

---

## 8. Migration risk

The plan's rule "take a channel and delete its old writers in the same step" is right for writers. The risk is **readers**: old modules read flags the new ones delete.

### 8.1 Combinations worse than today

| Step | Combination | Why it is worse |
|---|---|---|
| M2 (Blur first) | New mode rule + old `HomePeek` + stock cards + old `WindowModeTip` | "Cards only after the switch" needs the Cards / Tip gate (M3, M6) and HomeAlpha as a channel value (M3). In M2 nothing delays the cards. They show under the Layered blur, or the mode switches on view alpha: the heuristic being deleted. |
| M2 | New Blur + old `LaunchIconLift` | The lift exists only while `OneLayerBlur` is active, and anchors to its layer [A 09 A-9, 10 D-6]. A permanent blur layer with new mode logic breaks its on/off triggers and its anchor. This is the most fragile code in the launcher hooks. |
| M2–M4 | Blur on the capped motion clock, icons' crossfade on the old clocks | After a stall the blur and the icon fade separate. "Blur cleared before the icons showed" is a bug already fixed once (CLAUDE.md). |
| M3 | HomeAlpha intercepts `y8.w.c`; old `Timed` slots on that spring, `fadeSprings`, `alphaAtRelease`, `iconsHiddenAtRelease` still present | Dead slots; the blur gate reads a flag nobody sets. |
| M4 | New single HomeScale spring + old `followIcon` | `followIcon` uses `HomeScalePresenter.predict` and the tail machine. A changed curve without a compatible `predict` moves the landing. |
| M1 shadow | New taps on methods old hooks replace or skip | A tap behind a skipping hook never fires: shadow counts read zero for a live source. Tap order and deoptimization also change timing. |
| M5 | Window + IconLayer + unified genie + alpha / radius as channels + the logical / visual split, in one step | The largest behavioural change with the least ability to bisect. A git revert is not a rollback on a daily phone. |

### 8.2 Proposed order and shims

- **M1** as planned, plus:
  - the verification key (§7.3);
  - taps installed outermost;
  - a baseline of SurfaceFlinger layer traces and recordings for every scenario.
- **M2 = HomeAlpha + Tip, with a Cards visibility gate.** The gate is a multiplier on RecentsView content and a trigger for its entrance; it is not the Cards channel. Source interception replaces `HomePeek`.
  - Shim: an object with `HomePeek`'s old names (`active`, `holdsOneLayer`, `iconsHiddenAtRelease`) computed from the director, for the old blur gate.
- **M3 = Blur** (radius, mode, dim layer, wallpaper-zoom channel), after the pixel test.
  - Shim: `OneLayerBlur.active` and the anchor, computed from the mode, for `LaunchIconLift` until M5.
- **M4 = HomeScale.**
  - Shim: `predict()` in closed form under the old name.
- **M5 split in three:**
  - **M5a:** records, contracts, event-driven kinds, the leash lifecycle and start-transaction writes, on top of the *existing* `WindowMotion` math and the existing icon lift.
  - **M5b:** unified genie; alpha and radius as channels; tracking as a channel mode; delete the sniffers.
  - **M5c:** the pre-rendered icon layer and the hand-over of §3.2.
- **M6, M7** as planned.

Rules:
- A flag is deleted only when a grep shows no reader. Otherwise it becomes a shim computed from the director, with the old name, and is deleted in the step that removes its last reader.
- Every channel has a **runtime switch** (debug pref): old path or new path, changeable without a rebuild.
- Each step's gate: the scenario suite's detector counts must not exceed the M0 baseline.

---

## 9. Over-engineered or under-specified

### Cut or defer

| Item | Why |
|---|---|
| M8 (separate thread) | The plan itself argues against it. Remove it from the table. |
| "Clean up leftover layers by name prefix" (R9) | Impossible and unneeded (case i). |
| Linear cross-fade of the response on a retarget (§3) | Contradicts closed form; hidden state; no measured need. |
| The 150 ms debounce as a "second insurance" next to hysteresis (§4) | Two mechanisms for one thing. With the tip's hysteresis made authoritative or dropped (case d) there is nothing left to debounce. |
| iOS dimming (§10 item 4) in the first pass | It opens the hole in the mode identity. Do it in M7 with the dim layer at a fixed z. |
| The 0.5 ms / zero-allocation / `MethodHandle` work in M1 | Correctness first; measure in M5. |
| AOSP's golden JSON format | A private format is enough. |
| `predict()` on every channel | Its user (`followIcon`) is deleted. Keep it for HomeScale only if §3.2 or a shim needs it. |
| N = 4 with eviction logic | Three records plus "extra records are `Unmanaged`" is simpler and never jumps a visible flight. |

### Specify

1. The leash lifecycle and start-transaction writes (B1).
2. The meaning of `FlightCanceled` and `FlightEndRequested` (B2).
3. Synchronous `step` (B3).
4. HomeDemand as a total priority table (B4), and the 14 states' families.
5. The debt ledger and the quiescence audit (B5).
6. The blur predicate, ε and the bounded fade (B6).
7. Record identity (B7).
8. Kinds `Gesture` and `Unmanaged`; records without an icon or without a leash.
9. Logical-arrival thresholds per kind, with numbers:
   - open: all edges < 0.5 px and opaque;
   - close: app alpha 0 and centre < 0.5 px.
10. PassThrough for animated host writes.
11. The "covered" predicate.
12. The hand-over decay rate and the per-type budgets.
13. The clock: cap in frames, lag bound, time-domain mapping, watchdogs in real time scaled by the animator scale.
14. Interplay with the other launcher hooks in the same process:
    - `ThumbReachHook`: icons are transformed, and the launch starts from the drawn position.
    - `LucentLiveBlurLauncherHook`: blur regions inside the launcher window, under Layered.
    - `DrawerBlurHook`.

    Add each to the scenario list.

---

## 10. Ranked list, with proposed plan text

### BLOCKERS (resolve in the plan before coding)

**B1. Leash lifecycle and start-transaction writes.**
Add §2.3a "Leash": states `none → pending(start transaction) → live → finishing(final transaction committed) → released`. A record's window part holds a leash with a generation.
- The first write to a leash goes **into the Shell start transaction**, through a hook on the runner's start-transaction point and on `TransitionSmoothHelper.buildStartTransaction`. It never goes into our frame transaction.
- It carries the complete state: matrix, crop, radius, alpha, stretch.
- Nothing's snapshot blend (`needAnimation`) is disabled afterwards.
- The finish contract is issued from the committed listener of the transaction carrying the final state.
- The sink checks `isValid()`. Add events `LeashAttached(record, gen)` and `LeashInvalid`.
- Amend §2.5: "one transaction per frame, **plus** the start transaction of each new leash".

**B2. Cancel and end semantics.**
Add to §2.3:
- `FlightEndRequested`: the contract completes synchronously; the picture is unchanged.
- `FlightCanceled`: the contract completes. If a successor leash attaches within the same main-loop pass, the kinematic state is handed over. Otherwise the window state is re-based to the kind's end state with `jump("leash lost")`.
- `RecentsAnimCanceled` / `StartTimedOut`: as `FlightCanceled`, and B → None.

**B3. `step` runs at arrival, synchronously, on the main thread. `frame(t)` only evaluates.**
Replace §2.5 step 1. Reasons:
- guards must arm inside the caller's stack (`CloseStarted` → `y8.l.h()`);
- `end()` and `cancel()` are synchronous contracts;
- PassThrough must not lag a frame.

Targets and "may show" latches are still evaluated once per frame. An event's time is the motion time of the last frame; sampled inputs carry their own event time.

**B4. HomeDemand is a total priority table; region B has sub-states and a complete exit list.**
Replace the §2.4 block with a table over:
- A's family (all 14 states enumerated);
- B ∈ {None, AppSwipe(verdict ∈ home / recents / window / quick switch), Released(target, windowMode), HomeSwipe, BackDrag, BackCancel};
- the records.

Rows as in §2.1 of this report. B's exits:
- `SwipeRelease` → Released; target settled → None;
- **`SwipeCancel` (`onGestureCancelled`)**, handler invalidated, consumer switched;
- `RecentsAnimCanceled` / `StartTimedOut`;
- `LaunchStarted` (for a home swipe);
- `ConfigChanged`, `LauncherDestroyed`, `ScreenOff`;
- watchdog: no input for 1 s with no pointer down.

**B5. Debt ledger and quiescence audit.**
Add §6.1a:
- Every guarded property keeps "host truth", the last value Nothing asked for, including swallowed ones.
- At quiescence (no records, B = None, A settled, all channels at rest) the sink sets every guarded property to host truth, releases every claim, disarms the guards and unregisters the driver.
- Any difference found is logged with the last record's history.
- A claim or an owned phase older than a real-time bound is force-released.

This is the plan's defence against stuck states. It turns "icon hidden forever" into "icon restored within a bound, with a log line".

**B6. Blur mode: the full predicate, the third mode, ε, the bounded fade, the pixel test.**
Rewrite the §5.5 rule:
- Modes are `Native | Layered | Behind`, with `desired` and `actual`.
- Actual changes only on a frame where one of these holds:
  - the launcher's visible content is empty (HomeAlpha, Cards, Tip and in-window floaters all 0);
  - radius = 0 ∧ dim = 0;
  - an opaque app covers the screen.
- Dim is a layer at a fixed z.
- "Zero" means ≤ ε (0.02), followed by a logged jump to 0.
- The Switcher fade is duration-bound (≤ 100 ms), and the gate *starts* the entrance of Cards and Tip.
- Correct §10 item 2: the delay is 100 ms with the bounded fade, or 170–280 ms with the 0.23 s spring. It is not 150 ms.
- M2's exit criterion is the screenshot diff of the two modes.

**B7. Record identity.**
Replace "key = component + user + slot":
- A record has a **window part**, identified by task id and holding the leash.
- It has an **icon part**, identified by slot, at most one per slot, reference-counted.
- A new transition on the same task takes the window part. A new transition to the same slot shares the icon part.
- Add kinds `Gesture` and `Unmanaged`.
- Records without an icon part target Nothing's rect.
- The landing centre uses `S_ref` (case c, item 3).

**B8. Missing event sources.**
Add to §2.2:

| Event | Source |
|---|---|
| `LaunchStarted` / `LaunchEnded` on multi-open | `startOpenAppAnim`, `y8.e.e` / reset |
| `LaunchAborted` | `y8.e.B` |
| `SwipeCancel` | `onGestureCancelled` |
| `HandlerInvalidated`, `ConsumerSwitched` | `reset()` / `invalidateHandler`, `onConsumerAboutToBeSwitched` |
| `ScreenOff`, `KeyguardState` | display and keyguard listeners |
| `Init(snapshot)`, `StateSnapshot` | built by the adapter |
| `PageScroll`, `SlotGone`, `Rebound`, `DragStart` | workspace |
| `TransactionCommitted` | the sink |

Add fields: task id, leash generation, MotionEvent time, `windowMode`, target slot, stop reason.

### SHOULD-FIX

**S1. Fail-open adapters and laws** (§7.2). Add to §6.1: tracking input comes from the guarded write; framework listeners are preferred; consistency laws are checked on first occurrence.

**S2. Self-test, verification key, safe-mode levels, required sets** (§7.3–7.4). Replace R12's "alarm when a source stays at zero".

**S3. Hide claim and early hand-over** (§3.2–3.3). Amend §5.2: hand over after the window part lands, with the derived counter-translation. Add the per-case release table.

**S4. Clock** (§4.2). Cap in frame intervals; lag bound; one mapping between event time and motion time; watchdogs on a real-time handler, scaled by the animator scale; fix R13's "multiply".

**S5. Transaction ordering** (§4.1 rows 4, 5, 7). Never mix on-draw and immediate for a layer without a flush. Discard pending on-draw transactions on stop. Tick view. Per-layer sequence numbers.

**S6. Always-on read-back and the SurfaceFlinger layer-trace oracle** (§4.3). The single-writer check runs in release builds, with demotion.

**S7. Icon layer start state and z** (case c, items 7 and 8). The layer starts as the icon is drawn now: alpha, scale, press scale, blurred or not. Its z is fixed at creation.

**S8. Migration order and shims** (§8.2). HomeAlpha before Blur; M5 in three; runtime switches; the shim rule.

**S9. `covered`, decisions under cover, and jumps while not started** (cases g, h). Define the predicate. Add the rule "known while covered → jump".

**S10. Wallpaper zoom and pivot as hand-over subjects** (§5 rows 7, 12).

**S11. Shift as a channel, and window–card registration** for non-HOME targets (case d, item 7).

**S12. Predictive back** (case f). Declare it `Unmanaged` in the first pass, with a HomeDemand row. Take it over in a later, named step.

**S13. Table generation, the `else` lint, the invariants and scenarios of §6.**

**S14. Open flights do not get an early release.** Correct §6.3. State the thresholds per kind.

**S15. Bounded properties use ζ = 1** (blur radius, dim, alpha), or the clamp is part of the curve.

**S16. Enumerate the 14 states' families**, and define PassThrough for animated host writes (the host's animators run; the guard records).

### NICE-TO-HAVE

**N1.** Tip in its own surface above the blur: no gate, instant.

**N2.** Cut M8, the layer cleanup, the response cross-fade, the redundant debounce and `predict()` on all channels. Defer dimming and the zero-allocation work.

**N3.** A health page in the settings app: per-source counts, the last violation, the current safe-mode level, the verification key.

**N4.** List `y8.e`'s input locks (300 ms, up to 1000 ms) as a known limit against the ColorOS bar, with a later optional step to shorten them.

**N5.** Scenarios for the other launcher hooks: `ThumbReachHook` gathered launch, Lucent theme widgets, `DrawerBlurHook` on and off.

**N6.** State in §8.3 what "absolute robustness" becomes after this review: the core's properties are verified; every adapter assumption has a law or an oracle; every swallowed write has an owner and a deadline; every failure demotes to stock behaviour rather than to a wrong picture.
