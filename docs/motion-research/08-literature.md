# Literature and prior art for the transition director (research agent report, 2026-12-06)

Scope: sources that inform or challenge the redesign (one state machine fed by authoritative events, one writer per visual property, one frame loop, retargeted closed-form springs). Spring math is in `03-spring-engine-math.md` and is not repeated.

Source status legend: **[read]** page opened and the claim checked against it; **[partial]** opened, but the part we care about was missing or truncated; **[not opened]** could not be fetched, listed for follow-up only, nothing below relies on it.

Not opened / not found, stated up front:
- Andy Matuschak's own notes on interruptible animation: two searches did not find a page on his notes site. His WWDC14 session 236 (co-presented with Josh Shaffer) was read through a transcript index and is used instead. A quote attributed to him elsewhere ("APIs parameterized by duration and curve are opposed to fluid interactivity") is unverified and is not used as a source.
- David Bollo's GDC 2018 slides/video: only the GDC Vault abstract was readable. The math below comes from Daniel Holden's write-ups and the Unreal documentation.
- Harel 1987 "Statecharts: a visual formalism for complex systems" (ScienceDirect returned 403). Statechart content below is from statecharts.dev and the XState docs.
- Game Programming Patterns "Game Loop" (bot check). Gaffer on Games and the Unity manual are used instead.
- Paparazzi, Rebound javadoc, Unreal state-machine docs: not opened.
- Web Animations sections on effect stack / replace state: the fetch was truncated before them.

---

## 1. Interruptible / retargetable UI animation architecture

- **WWDC14 236, Building Interruptible and Responsive Interactions (Shaffer, Matuschak)** [read, transcript] — https://nonstrict.eu/wwdcindex/wwdc2014/236/ (Apple page: https://developer.apple.com/videos/play/wwdc2014/236/)
  - Idea: from iOS 8 UIKit animations are additive. The model value jumps to the destination at once; each animation contributes an offset that shrinks to zero; on screen = model + sum of offsets. Reversing adds a new offset on top, so position and velocity stay continuous.
  - Idea: an absolute animation started without "begin from current state" jumps; with it, position is kept but velocity is not ("hits a brick wall").
  - Pitfall they name: completion handlers fire later than expected under additive stacking, so count in-flight transitions instead of trusting one callback. Hit testing must use the presentation value. Client-side timers not synced to display frames are discouraged.
  - Rule for us: target and displayed value are two things. The phase sets the target immediately; the channel owns the displayed value and its approach. Never use "animation ended" as the signal that a phase ended.

- **WWDC18 803, Designing Fluid Interfaces** [read, transcript] — https://developer.apple.com/videos/play/wwdc2018/803/
  - Idea: gestures must be redirectable so "thought and gesture happen in parallel"; detect a change of intent from the motion itself (finger deceleration for the multitasking pause), not from a timer; hand off between elements "in smooth curves"; pick the end point from projected momentum.
  - Rule: the director's verdict (home / recents / last task) is a pure function of the latest touch sample and may change every frame until release; no phase may be gated on a timeout.

- **Facebook Pop** [read, README] — https://github.com/facebookarchive/pop
  - Idea: an animation is attached to an object under a key; a property is a (read block, write block, threshold) triple; "Updating the toValue of a running animation can provide the most seamless way to change course."
  - Rule: a channel = one persistent object per visual property with read / write / settle threshold. Retarget by changing its target, never by replacing the object. (The README does not say what happens when a second animation is added under an existing key.)

- **Facebook Rebound** [partial] — https://facebookarchive.github.io/rebound/
  - Idea (from the landing page only): a `Spring` created by a `SpringSystem`, `setEndValue`, listeners read `getCurrentValue` in `onSpringUpdate`. Retarget semantics and the at-rest callbacks were not on the page; the integration scheme is in doc 03.
  - Rule: consumers observe the spring; they do not own time.

- **jtrivedi/Wave** [read, README] — https://github.com/jtrivedi/Wave
  - Idea: every animation is retargetable with velocity preserved; gesture lift-off velocity is injected at start; completion reports `finished == false, retargeted == true` when the target changed in flight.
  - Rule: a channel's "done" notification must distinguish settled from retargeted, and nothing may treat a retarget as a completion.

- **Motion (motion.dev) MotionValue** [read] — https://motion.dev/docs/react-motion-value
  - Idea: "Motion values track the state and velocity of animated values" and render outside React's render cycle. API: `get`, `getVelocity`, `set`, `jump` (sets without continuity: velocity 0, ends active animations), `stop`, events `change / animationStart / animationCancel / animationComplete`. Values compose (`useTransform`, `useSpring`).
  - Rule: give channels exactly two write verbs: `setTarget` (continuous) and `jump` (explicit discontinuity, logged). Derived values are functions of other channels, not separately animated copies.
  - Not confirmed on the page: that a MotionValue runs only one animation at a time.

- **Motion layout animations / shared layout** [read] — https://motion.dev/docs/react-layout-animations and Nanda Syahrasyad, "Inside Framer's Magic Motion" [read] — https://www.nan.fyi/magic-motion
  - Idea: FLIP (measure first and last box, invert with a transform, play the transform to identity). Shared elements (`layoutId`): the new element animates out of the old one, and "If the original component is still on the page when the new one enters, they will automatically crossfade." Children of a scaled parent need scale correction recomputed every frame, because the correct inverse does not follow the parent's easing curve. Components that update separately do not see each other's layout changes unless grouped (`LayoutGroup`).
  - Rule: a hand-over between two representations of the same thing (flying icon layer → home icon) is defined in screen space: both are given the same projected box on the hand-over frame, then the difference is removed. Anything that must stay locked to a moving parent is derived from the parent's live value each frame.
  - Not covered by either page: how a layout animation is re-measured when interrupted.

- **react-spring imperative API** [read] — https://www.react-spring.dev/docs/concepts/imperative-api
  - Idea: a `SpringRef` / `Controller` updates animations "without requiring a react-render to occur"; queued updates are flushed by `start()`.
  - Rule: animation state lives outside the host's own update cycle, and writes are flushed at one defined point.

- **Flutter AnimationController + Simulation** [read] — https://api.flutter.dev/flutter/animation/AnimationController-class.html, https://docs.flutter.dev/cookbook/animation/physics-simulation
  - Idea: the controller holds `value`, `velocity`, `status` and is driven by a `Ticker` from a `vsync` provider; `animateWith(Simulation)` runs physics; when an animation is cancelled its future never completes (only `orCancel` reports it). The cookbook converts gesture velocity from pixels/s into the controller's units before building the `SpringSimulation`.
  - Rule: velocities are converted into the channel's own units at the boundary; no logic awaits a completion that cancellation can leave pending.

- **Jetpack Compose Animatable, Transition, TargetBasedAnimation** [read] — https://developer.android.com/develop/ui/compose/animation/value-based
  - Idea: `Animatable` "ensures consistent continuation and mutual exclusiveness"; a new `animateTo` cancels the running one and starts "from the current snapshot value with the current velocity". `snapTo` exists for when "the animation is not the only source of truth and must synchronize with other states, such as touch events". `Transition` maps one state enum to many child values (`animateFloat { state -> … }`), with per-pair specs. `TargetBasedAnimation` is stateless: the caller supplies play time.
  - Rule: this is our design almost literally: phase enum → per-channel target table, per-(from, to) dynamics, stateless evaluation at a supplied time.

- **Compose MutatorMutex** [read] — https://developer.android.com/reference/kotlin/androidx/compose/foundation/MutatorMutex
  - Idea: "enforces that only a single writer can be active at a time for a particular state resource"; a new mutator of equal or higher `MutatePriority` cancels the current one, a lower one is rejected; the cancelled block's `finally` runs before the next block starts.
  - Rule: where a channel must accept more than one driver (finger tracking vs. spring), model it as one channel with prioritized exclusive ownership and a cancellation hook, not as two writers.

- **Compose SeekableTransitionState** [read] — https://developer.android.com/reference/kotlin/androidx/compose/animation/core/SeekableTransitionState
  - Idea: `seekTo(fraction, target)` for gesture-driven progress, `animateTo` to finish, `snapTo` to cut. On interruption "`currentState` is changed to the former `targetState` and the start values are animated toward the former `targetState`", i.e. the origin of the new transition keeps moving instead of freezing.
  - Rule: seek (finger) and animate (release) are two modes of the same transition object; an interrupted transition's start is a moving value, never a frozen snapshot.

- **Web Animations timing model** [partial] — https://www.w3.org/TR/web-animations-1/
  - Idea: timelines are time sources; an animation connects one effect to a timeline; the timing model is stateless (same input time, same output), which gives frame-rate independence and seeking. The spec's own caveat: it "can only truly be described as stateless in the absence of dynamic changes to its timing properties".
  - Rule: every channel reads one timeline. Statelessness ends at a retarget, so a retarget is an explicit recorded event carrying (x, v, t₀).

- **Chromium cc/animation** [partial] — https://chromium.googlesource.com/chromium/src/+/main/cc/animation/README.md; overview of which properties are accelerated [read] — https://developer.chrome.com/blog/hardware-accelerated-animations
  - Idea: `AnimationHost` ticks the list of active animations with an input time; a `KeyframeModel` refers to its property only by an opaque id; state is pushed main → impl thread at commit (`PushPropertiesTo`). Accelerated animations (transform, opacity, filter) are "not affected by the main thread".
  - Rule: animation objects do not hold the view or surface; one host ticks them all with one time and commits once. For us the equivalent of the compositor split is SurfaceControl transactions vs. View properties: decide per channel which side it lives on and never split one property across both.
  - Not confirmed from the part read: which copy is authoritative for an animated value.

## 2. Game-animation techniques for seamless transitions

- **Inertialization (David Bollo, GDC 2018, Gears of War 4)** [abstract only] — https://www.gdcvault.com/play/1025331/Inertialization-High-Performance-Animation-Transitions
  - Idea (abstract): remove blended transitions; treat a transition as a post-process on the destination, so the source no longer has to be evaluated.

- **Unreal Engine, Inertialization node** [read] — https://dev.epicgames.com/documentation/en-us/unreal-engine/animation-blueprint-blend-nodes-in-unreal-engine
  - Idea: "Once an inertial blend is activated, the source pose is no longer evaluated at all." The node stores the difference between outgoing and incoming pose and fades it out. One node serves many requests; with several, the shortest requested duration wins.
  - Limits stated: short blends work best; repeated interruptions degrade quality; it ignores blend curves (the Dead Blending node honours them); source-side notifies stop firing once the blend starts.
  - Rule: after a switch only the destination is evaluated, plus one offset. One offset per channel, placed after whatever requested the switch.

- **Daniel Holden, "Spring-It-On: The Game Developer's Spring-Roll-Call"** [read] — https://theorangeduck.com/page/spring-roll-call
  - Inertialization, exact form: at the switch `off_x = (src_x + off_x) − dst_x`, `off_v = (src_v + off_v) − dst_v`; every frame decay `(off_x, off_v)` with a critically damped spring to zero and output `dst + off`. The old offset is folded into the new one, so nested interruptions keep a single offset. Stated pitfall: it "does not provide a fixed blend time and can easily overshoot".
  - Exact damper: `x = lerp(x, g, 1 − 2^(−dt/halflife))`; the naive `lerp(x, g, k)` per frame is frame-rate dependent and `lerp(x, g, damping·dt)` is unstable when `damping·dt > 1`.
  - Double spring (two chained springs at half the half-life) gives an S-shaped start; timed spring and velocity spring track a linearly moving intermediate goal to arrive at a time or hold a speed; extrapolation with decaying velocity `x += (v/y)(1 − e^(−y·dt))`.
  - Rule: parametrise decay by half-life; never write `value += (target − value) * k` per frame. Use the double spring where a channel should start gently without a second tween.

- **Daniel Holden, "Dead Blending"** [read] — https://theorangeduck.com/page/dead-blending
  - Idea: instead of storing an offset, extrapolate the source forward from its last pose and velocity (velocity decayed by a half-life so it cannot run away) and cross-fade that extrapolation into the destination with a smoothstep. Needs only "the current pose, which should pretty much always be available" and a finite-difference velocity; offset inertialization needs both source and destination evaluated on the switch frame. Offset blending is blamed for "floaty, swimming motions".
  - Rule: when we take over motion we did not drive (the host's launch spring, a window whose last frames we only observed), dead blending is the matching technique: last value + fitted velocity, decayed, cross-faded into our spring. This is what `LaunchHandoff` approximates; it should become one generic channel operation.

- **Unity Mecanim transition interruption** [read] — https://unity.com/blog/technology/wait-ive-changed-my-mind-state-machine-transition-interruptions
  - Idea: transitions are not interruptible by default; interruption sources and "ordered interruption" (priority) decide who may interrupt. On interruption "the animation system records the pose at the time of the interruption" and blends from that frozen pose.
  - Pitfalls stated: priority silently blocks expected transitions; an interruption can skip the intended destination; same-frame triggers resolve by ordering that is hard to predict.
  - Rule (counter-example): a frozen-pose blend loses velocity, which is exactly the "window stopped dead, then moved" symptom. And: write the interruption table out explicitly (which event may interrupt which phase), with same-frame events resolved by a fixed documented order.

- **Motion matching (Simon Clavet, GDC 2016)** [abstract only] — https://www.gdcvault.com/play/1023280/Motion-Matching-and-The-Road
  - Idea: pick each frame the recorded pose that best matches current pose and planned trajectory; no explicit transitions. Not applicable (we have no motion database); the takeaway is only that it relies on inertialization-style smoothing to hide its constant switches.

- **Update order in game loops** — Unity execution order [partial] — https://docs.unity.com/en-us/engine/current/manual/scripting/managing-update-order/execution-order; Glenn Fiedler, "Fix Your Timestep!" [read] — https://gafferongames.com/post/fix_your_timestep/
  - Unity: script updates, then internal animation update, then rendering callbacks; and "you can't rely on the order in which the same event function is invoked for different GameObjects". (The LateUpdate section, the usual place for followers such as cameras, was not in the text fetched.)
  - Fiedler: "the behavior of your physics simulation depends on the delta time you pass in"; the renderer produces time and the simulation consumes it; capping dt (semi-fixed step) is not exactly reproducible; a backlog can spiral.
  - Rule: order between writers must be explicit, never incidental (hook order, listener order, pre-draw order). Per frame: drain events → director step → independent channels → dependent channels (those that read other channels' values) → one commit. Closed-form evaluation at `T − t₀` sidesteps the accumulator; anything still integrated per frame must not be fed raw frame dt.

- **Decaying offset for representation switches** — sources: WWDC14 236 (model + shrinking offsets), Holden (offset + offset velocity decayed by a spring), Unreal (difference stored, source no longer evaluated), Motion shared layout (crossfade + projected box).
  - Rule: when the thing that draws a property changes (icon layer → static icon, RackDefocus layer → `RenderEffect`), switch the representation in one frame and carry `offset = old_displayed − new_displayed` (and its velocity) on the channel, decaying to zero. For quantities that are not numerically comparable across representations (two blur algorithms), the offset must be defined in a calibrated common unit, or the switch must happen where the quantity is zero; otherwise use a cross-fade (dead-blending style) with both drawn for a few frames.

## 3. State management: one source of truth for motion

- **Elm Architecture** [read] — https://guide.elm-lang.org/architecture/ and **Redux three principles** [read] — https://redux.js.org/understanding/thinking-in-redux/three-principles
  - Idea: Model / Update / View loop; single source of truth; state changes only through actions; reducers are "pure functions that take the previous state and an action, and return the next state"; actions "can be logged, serialized, stored, and later replayed for debugging or testing purposes".
  - Rule: `step(phaseState, event) → phaseState` is pure (no clock read, no View read, no side effect). Events are plain data with a timestamp and are logged in order.

- **Statecharts** [read] — https://statecharts.dev/, https://statecharts.dev/state-machine-state-explosion.html; **XState parallel states** [read] — https://stately.ai/docs/parallel-states
  - Idea: hierarchy, parallel regions, guards, entry/exit actions, history. A flat machine explodes when independent traits multiply; "Adding more regions does not cause an explosion of states." Parallel states are for aspects "that are related but operate independently"; use nested states when only one may be active.
  - Stated downsides: a foreign paradigm, more code for small charts, diagrams grow complex, type safety between chart and consumer is hard.
  - Rule: do not enumerate (window phase × home visibility × blur mode × icon ownership) as flat states. Use a few orthogonal regions with guards; targets are derived from the tuple of region states.

- **XState actor model** [read] — https://stately.ai/docs/actor-model
  - Idea: "Actors process one message at a time."; "Internal actor state is not shared between actors."; a mailbox queues events.
  - Rule: run-to-completion. Events raised while the director is stepping (including ones caused by our own writes re-entering host callbacks) are queued, not handled re-entrantly.

- **Event sourcing (Fowler)** [read] — https://martinfowler.com/eaaDev/EventSourcing.html
  - Idea: state is derived from an event log, which allows rebuild, temporal query and replay. Pitfall: during replay, external systems "don't know the difference between real processing and replays", so outbound effects go through a gateway that can be muted, and answers to external queries must be stored and reused.
  - Rule: everything the director or a channel reads from the host (icon rect, window bounds, host depth, touch samples) enters as a recorded event; channels write through a sink that a replay can replace with a recorder.

- **Controlled vs. uncontrolled components (React)** [read] — https://react.dev/learn/sharing-state-between-components
  - Idea: "For each unique piece of state, you will choose the component that 'owns' it." A controlled component's key state is driven from outside; an uncontrolled one keeps its own.
  - Rule: for each property we take, the host becomes a controlled component: its own writes to that property are intercepted and turned into events or dropped. A property is either fully ours or fully the host's during a phase; ownership changes only at phase boundaries, with a hand-over offset.

- **Strangler fig (Fowler)** [read] — https://martinfowler.com/bliki/StranglerFigApplication.html; **Anti-corruption layer (Evans, via Microsoft)** [read] — https://learn.microsoft.com/en-us/azure/architecture/patterns/anti-corruption-layer
  - Idea: replace a legacy system piece by piece through seams where behaviour can be intercepted; transitional code is expected and thrown away. The ACL translates between two models so the legacy one does not leak in; keep it to translation ("Avoid placing business rules or orchestration in the layer"); it adds latency and must be observable.
  - Rule: Xposed hooks are the seams. One adapter layer turns host callbacks into director events and host writes into no-ops/observations; it contains no motion decisions. Obfuscated names and host quirks stay inside it.

## 4. Verifying motion

- **AOSP motion test library (`platform_testing/libraries/motion`)** [read: `MotionTestRule.kt`] — https://android.googlesource.com/platform/platform_testing/+/refs/heads/main/libraries/motion/src/platform/test/motion/MotionTestRule.kt
  - Idea: records "a time-series of values, at specified intervals, during an animation", compares it with a golden JSON asset, writes `.actual.json` (plus optional video) with PASSED / FAILED / MISSING_REFERENCE, and can take a filmstrip screenshot per data frame. Capture is done by toolkit adapters (Compose, View).
  - Rule: goldens are numeric time series per channel, not pixels; pixels are a secondary debugging artefact. (The comparison method itself lives in another file that was not read.)

- **Compose test clock** [read] — https://developer.android.com/develop/ui/compose/testing/synchronization; **Flutter `pump`** [read] — https://api.flutter.dev/flutter/flutter_test/WidgetTester/pump.html
  - Idea: `mainClock.autoAdvance = false`, then `advanceTimeByFrame()` / `advanceTimeBy(ms)`; the clock drives recomposition, animation and gestures but not Android's measure/draw. Flutter: `pump(duration)` "Triggers a frame after `duration` amount of time" under a fake clock.
  - Rule: the frame loop takes time as a parameter. Tests drive `frame(t)` with any sequence of timestamps, including irregular and stalled ones.

- **Roborazzi** [read, first 100k chars] — https://github.com/takahirom/roborazzi
  - Idea: JVM (Robolectric) screenshots with record / compare / verify, pixel-change threshold; frame-by-frame video recording is experimental and record-only.
  - Relevance: low. Our output is SurfaceControl transactions and View properties inside another app's process; pixel goldens on the JVM cannot see it. Paparazzi was not opened.

- **Perfetto FrameTimeline** [read] — https://perfetto.dev/docs/data-sources/frametimeline
  - Idea: expected vs. actual timeline per app and for SurfaceFlinger, joined by the Choreographer token; jank types (AppDeadlineMissed, BufferStuffing, SurfaceFlinger CPU/GPU deadline missed, DisplayHAL, PredictionError); SQL tables `expected_frame_timeline_slice` / `actual_frame_timeline_slice`. SurfaceViews are not supported.
  - Rule: separate "wrong value on time" (our bug) from "right value late" (jank) by joining our per-frame trace with FrameTimeline through the vsync id.

- **Touch replay** — `getevent` [read] — https://source.android.com/docs/core/interaction/input/getevent
  - Idea: `getevent -t -l` gives labelled kernel input events with CLOCK_MONOTONIC timestamps. The page does not document `sendevent`; replay tooling was not verified from a source here.
  - Rule: capture human swipes once (the bugs appear at human speed, not with `input swipe`), store them as fixtures, and feed them both to the device and, converted to director events, to the JVM tests.

- **Perceptual metrics** — SSIM [read] — https://en.wikipedia.org/wiki/Structural_similarity_index_measure
  - Idea: windowed luminance / contrast / structure comparison against a reference; it "does not contain any parameters directly related to temporal effects"; per-frame averaging is the common workaround.
  - Rule: SSIM between consecutive screen-recording frames is at best a coarse flash detector (a one-frame dip between two similar neighbours). No established flicker metric was verified in this pass; treat pixel metrics as a backstop and trajectory checks as primary.

- **Continuity checks on sampled trajectories** — not from a source; follows from the closed forms in doc 03 and the property/metamorphic testing idea.
  - C0: `|x[n] − x[n−1]| ≤ vmax·dt + ε`, with `vmax` from the spring's analytic bound for that phase; a `jump` must be an explicit logged event, any other violation fails.
  - C1: finite-difference velocity equals the channel's analytic velocity within tolerance, and does not change sign or magnitude abruptly across a retarget or an owner change.
  - Metamorphic: shifting an interrupting event by ±1 frame changes every channel's trajectory by a bounded amount; sampling the same event log at 60 / 90 / 120 Hz or with a dropped frame gives the same curve at the shared timestamps; replaying a log twice is bit-identical.
  - Single-writer: every write carries its channel id; two writers for one property in one frame is a failure by construction.

## 5. Critiques of a central director, and migration

- **Mediator → god object** [read] — https://refactoring.guru/design-patterns/mediator
  - Idea: centralising communication reduces coupling ("Components must not be aware of other components"), and the listed downside is that the mediator "can evolve into a God Object".
  - Mitigation: the director owns the phase and nothing else. It holds no View, no surface, no spring, no clock. Channels own their dynamics, their settle test and their hand-over offset. The phase → target table is data.

- **Statechart cost** [read] — https://statecharts.dev/ (downsides listed in section 3)
  - Mitigation: keep the chart small enough to print; put continuous quantities (progress, depth) in channels, not in states.

- **Latency of an extra layer** [read] — ACL page above ("adds latency"), WWDC18 803 (no timers in front of feedback)
  - Mitigation: events are processed in the same frame they arrive, before channels are evaluated; finger tracking is a channel mode driven directly by the latest sample, not a round trip through phase changes.

- **Frozen-pose and priority surprises** [read] — Unity interruption post above
  - Mitigation: explicit interruption table; one resolution order for same-frame events; no implicit priorities.

- **Inertialization limits** [read] — Unreal docs and Holden above
  - Offsets overshoot and have no fixed end; repeated interruptions degrade. Mitigation: critically damped decay, clamp bounded properties after adding the offset, cap the offset's lifetime, fold old offset into new.

- **Shadow mode** — GitHub Scientist [read] — https://github.com/github/scientist
  - Idea: run control (old) and candidate (new) side by side, always return the control's result, publish mismatches, mark known differences as ignored, ramp up gradually. Warning: "Scientist is only safe for wrapping methods that aren't changing data", since both paths execute.
  - Rule: the shadow director consumes the real events and computes phase and targets but writes nothing; its output is compared with what the existing code wrote (from the same trace). Known, intended differences are listed explicitly so new ones stand out.

- **Parallel change (expand / migrate / contract)** [read] — https://martinfowler.com/bliki/ParallelChange.html and strangler fig above
  - Warning: "If the contract phase is not executed you might end up in a worse state than you started."
  - Rule: migrate one channel at a time (take the writer, delete the old writers and their inference in the same change). A property with both an old and a new writer, even behind a flag, recreates the bug class we are removing.

---

## (a) Design rules distilled

1. **Target ≠ displayed value.** A phase change sets the target instantly; the channel owns how the displayed value gets there. (WWDC14 236; Compose `Animatable`)
2. **One persistent channel per visual property**, with read, write, settle threshold; retarget it, never replace it. (Pop; MotionValue; Wave)
3. **Retarget keeps value and velocity; a cut is a separate, logged verb** (`jump`). "Begin from current position" without velocity is the brick-wall bug. (WWDC14 236; MotionValue `jump`; Compose `snapTo`)
4. **Exclusive ownership with priority.** If finger and spring both drive a property, they are modes of one channel; the loser is cancelled and told so. (MutatorMutex; SeekableTransitionState seek/animate)
5. **Phase → targets is a table, dynamics are per (from, to).** (Compose `Transition` / `transitionSpec`)
6. **`step(state, event)` is pure**; events are timestamped plain data, processed one at a time, queued if raised during a step. (Elm; Redux; XState actors)
7. **Orthogonal regions instead of a flat product of states.** (statecharts.dev state explosion; XState parallel states)
8. **An explicit interruption table** says which event may interrupt which phase and how same-frame events are ordered. (Unity interruption pitfalls)
9. **Phases never advance on timers or on "animation finished".** Verdicts come from the motion; settle is a reported fact, and a retargeted animation is not a finished one. (WWDC18 803; WWDC14 236 completion pitfall; Wave; Flutter cancelled futures)
10. **One clock, passed in.** The frame loop is `frame(t)`; channels are evaluated statelessly at `t − t₀`; a retarget is the only thing that resets `t₀`. (Web Animations timing model; Compose `TargetBasedAnimation`; Fiedler; Compose/Flutter test clocks)
11. **Fixed evaluation order per frame:** events → director → independent channels → dependent channels → single commit. Never rely on hook or listener order. (Unity execution order; cc `AnimationHost`; react-spring flush)
12. **Derived values are recomputed from their source each frame**, not animated in parallel with a matching curve. (Motion scale correction; MotionValue `useTransform`)
13. **Representation switches carry a decaying offset.** Switch in one frame, add `old − new` (value and velocity) to the channel, decay critically damped, fold any previous offset in, clamp bounded outputs. (Holden; Unreal Inertialization; WWDC14 additive)
14. **Taking over motion we did not drive uses extrapolate-and-cross-fade** from last value + fitted, decaying velocity. (Holden, Dead Blending)
15. **Shared-element hand-over is defined in screen space**: both representations get the same box on the hand-over frame. (Motion `layoutId`)
16. **Exponential approaches are parametrised by half-life / closed form**, never `lerp` by a per-frame constant. (Holden, damper section)
17. **Host writes to an owned property are neutralised at one adapter layer** that only translates; ownership changes only at phase boundaries. (React controlled components; anti-corruption layer; strangler-fig seams)
18. **Everything read from the host is a recorded event; all writes go through a replaceable sink**, so a log replays deterministically off-device. (Fowler event sourcing; Redux replay)
19. **Goldens are per-channel time series; continuity (C0/C1) and single-writer are asserted on every trace**; pixels and FrameTimeline are secondary evidence. (AOSP MotionTestRule; Perfetto FrameTimeline)
20. **Migrate by shadow first, then one channel at a time, deleting the old writer in the same change.** (Scientist; Parallel Change; strangler fig)

## (b) Risks and counter-arguments

- **The director becomes the new place where 40 inferences live.** The mediator critique applies directly. If phase guards start reading View state or host fields "just to be sure", the design has failed quietly. Test: the director compiles with no Android imports.
- **"Authoritative events" may not exist for everything.** Some host transitions are only observable through side effects (the CLAUDE.md notes cases such as depth rising briefly at a release home, or quick switch changing no depth). The adapter layer then has to synthesise an event from side signals. That is acceptable only if the synthesis is in one place, named, and logged; it moves inference rather than removing it.
- **One clock vs. stall behaviour.** The current code caps per-frame advance (≤20 ms, 50 ms right after wake) so stalls pause motion instead of jumping. True closed-form at wall time jumps after a stall. Fiedler notes a capped step is not exactly reproducible. A single virtual motion clock (advanced by `min(dt, cap)`, shared by all channels, recorded in the log) keeps both properties, but then springs no longer match wall-clock durations after a stall. This needs a decision, not a default.
- **Additive/offset approaches hide errors.** A decaying offset makes any wrong target look smooth; a bug that used to be a visible jump becomes a soft drift that is harder to notice and to bisect. Log offset magnitude at every switch and fail tests above a threshold per hand-over type.
- **Offsets overshoot and stack.** Holden and Unreal both warn about overshoot and repeated interruptions. Bounded properties (alpha, blur radius, corner radius, scale near 0) need clamping after the offset is added; clamping breaks C1, so prefer critical damping and a zero-velocity offset for those.
- **Not everything is numerically blendable.** Two blur implementations with different looks cannot be reconciled by an offset on the radius. The decaying-offset rule does not solve the blur mode swap by itself; it needs a perceptual calibration between the two or a rule that modes only change at radius 0 or under cover.
- **Springs everywhere is not obviously right.** WWDC18 itself says bounce must be purposeful, and Holden notes springs give no fixed end time. Effects that must end with a host deadline (the launch finish gate, a WM snapshot fade) may need timed springs or tweens; the channel abstraction should allow a duration-bound dynamic without breaking rule 3.
- **Per-frame single commit vs. host transactions.** The host and WM apply their own transactions (deferred, on-draw, on-commit). A single commit point on our side does not order ours against theirs; the existing notes describe frames lost to exactly that. Channel order solves writer conflicts inside the module only.
- **Shadow mode is weaker here than in the Scientist setting.** The old system has no single "result" to compare; its output is a stream of writes from many places. The comparison is only as good as the write trace, and intended behaviour changes will show as mismatches from day one.
- **Statechart overhead.** For one developer and one host build, a formal chart can cost more than it saves if phases are few. The value is in the interruption table and the log; a library is not required.
- **Testing blind spot.** JVM tests with a virtual clock verify the director and channels, not the hooks, SurfaceFlinger ordering, or dexopt inlining. Device traces remain necessary; there is no CI device.

## (c) Open questions

1. Which host callbacks are authoritative for each phase edge, and which edges still need a synthesised event? (Cross-check with `02-nothing-pipeline-map.md`.)
2. Motion clock policy on stalls: wall time, capped virtual time, or cap only for the first frames after wake? One policy for all channels?
3. What is the common unit for the two blur implementations, and is there a radius (or cover state) at which a mode switch is invisible, so no blend is needed?
4. For the flying-icon → home-icon hand-over: offset inertialization on the box (rule 13) or a short cross-fade with both drawn (rule 14)? The first needs both boxes on the switch frame; the second costs frames with two layers.
5. How are bounded properties handled when an offset would push them out of range: clamp, re-plan the spring, or forbid offsets on them?
6. Do region states need history (resume where a phase was interrupted), or is "current values + new target" always enough?
7. Where does finger tracking live: as a channel mode with direct input (lowest latency) or as events through the director (fully logged)? Can the log capture direct-mode samples without the round trip?
8. What does the shadow comparison measure in practice: phase sequence only, or per-channel targets against the old writers' values, and with what tolerance?
9. Golden format: adopt the AOSP motion library's JSON time-series shape (so its tooling could be reused later) or a private one? The comparison file of that library still needs reading.
10. How are human touch traces replayed on the device with real timing? `getevent` capture is documented; the replay path (`sendevent`, `UiAutomation.injectInputEvent`, or the existing `input motionevent`) and its timing fidelity were not verified in this pass.
11. Is there a usable temporal flicker metric for screen recordings, or is "one-frame dip in consecutive-frame similarity" enough as a backstop? Not answered by the sources read.
12. Follow-ups not opened: Bollo's GDC slides (quaternion/vector math, blend-time control), Harel 1987, Matuschak's own notes, Game Programming Patterns "Game Loop", Web Animations effect-stack / replace-state sections, Paparazzi.
