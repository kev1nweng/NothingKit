# 16 — Round-2 adversarial review of `launcher-director.md` (plan v3)

Date 2026-12-06. Read-only: no source changed, nothing run on the phone.

Read: plan v3 (all), reports 14 and 15 (all). Checked in the decompiled launcher (`.local-research/nothing-launcher/sources`, paths relative to it, jadx line numbers) and the module source only where a v3 claim was doubted. Plan references are `§n` and `L<line>` of `docs/launcher-director.md`.

Labels: **[code]** read in the decompile or module source; **[calc]** computed here; **[inf]** inferred.

## 0. Verdict

- **M0: ready to start**, after adding five experiments and a pass / fail / fallback column (§4.2 below). Nothing in M0 depends on the open design questions.
- **M1 core: not ready as written.** The spring math, channels, clock, journal skeleton and test harness can start. The region tables cannot: region C has no state list, HomeDemand has no target matrix, `Released` has no end, and two table rows give the wrong outcome. These are plan edits (about a day), not research.
- v3 closed the two reviews' blockers in scope and structure. What it added is where the new defects are: the `forSurface` hook cannot do what §5.1 says, the drag offset freezes when the finger is still, the "same main-loop pass" successor rule cannot hold, the counter-translation jumps the label and jumps again when HomeScale's target changes, and the blur mode can stay wrong without bound.

---

## 1. Closure check

Status: **R** resolved; **P** partly; **N** not addressed; **X** rejected (with or without a reason). "By reference" means v3 points at a report instead of stating the rule.

### 1.1 Report 14 §A (blocking)

| # | Item | Status | Where in v3 / what is missing |
|---|---|---|---|
| A1 | Window scope; track = stock + offset | **R** (scope), defect in mechanism | §5.1 table (L251–258). The hook named for it cannot read or modify values: §2a below |
| A2 | Leash change at the seam; binder-thread start transaction | **P** | §2.3 (L126–131). Missing: the hook point by name (14 names `TransitionSmoothHelper.buildStartTransaction`; v3 says "shell 的起始事务"), the snapshot's contents, key, coordinate space and version, and what happens to the stretch and alpha after the first frame (§2b) |
| A3 | Commit rule | **R** | §2.5 (L202–208) |
| A4 | End conditions per kind; icon tail on touch | **R**, one gap | §5.1 (L279–282), §5.2 release table. Gap: open's end is "窗口各弹簧到位（阈值 1px）"; 14 §7 also requires both genie rows settled, radius at the window's and app alpha 1 |
| A5 | Blur: three placements, "covered", live tile, attach animation | **P** | §5.5. Modes, predicate and "covered" are there. "这两处显式纳入门控" (L364) names no hook and no behaviour: delaying `setDrawLiveTileBelowRecents(true)` changes z-order of the live tile against RecentsView for up to 100 ms; delaying the attach animation needs a guard on the state-element animations. A developer has to guess both |
| A6 | HomeAlpha interception points | **R** | §5.4 (L328–331). 14 §4d (stock code that *reads* the views we now hold at other values) is not answered anywhere: see §2g |
| A7 | Event table: 12 rows, `LaunchAborted`, release without target, DexKit | **P** | §2.2 says "按 [14 §6] 修正过的 12 行为准…照那张修正表逐行落地". 14 §6 is a table of *problems*. It states the fix for about half the rows (2-arg `setEndTarget`, `cleanUpOnFailedRecentsAnimation`, 5-arg `setAnimation`, `NTLauncher.onIdpChanged`, read `getActivityFlags()`). For the rest it only states the problem: `onDragEnd` (jadx failed; `NoButtonNavbarToOverviewTouchController` skips `super`), the pause listener `AbsSwipeUpHandler$2`, the interface-default `setRecentsAttachedToAppWindow`, private `RectFSpringAnim.maybeOnEnd`, `updateDisplacement`, `getWindowAnimationToHomeInternal` once per handle. Not implementable without guessing. `LaunchAborted`, the late `EndTarget` and the DexKit queries are in |
| A8 | Migration order and deletions | **R**, one gap | §11, §5.6, §9. Gap: the drawer hooks' non-fluid `ReleaseSpring` branch (14 §11) is not mentioned; §9 deletes "非 Fluid 的窗口路径" and keeps the drawer hooks |
| A9 | PassThrough = call through and observe | **R** | §6.1 (L396), §5.3 (L322) |

### 1.2 Report 14 §B (non-blocking risks)

| Item | Status | Note |
|---|---|---|
| `getBgStatus()` gates | **R** (as M0 experiment) | L200 |
| Interface-default and numbered-anonymous hooks | **P** | Interface default is covered by "[14 C] 的 16 项". No rule for anonymous classes (`AbsSwipeUpHandler$2`): locate by content or accept the index? |
| jadx failures hide writers | **R** | §6.3 always-on read-back |
| Icon buffer resolution, async drawable | **P** | Two-stage buffer is in §5.2 (L292). The render size is not chosen (14 §2c: "must pick") |
| Child layer orphaned on stop | **R** | L291 |
| Derived verdict vs `calculateEndTarget` | **R** | §4, measured in M1 |
| Back scrim blur layer | **R** | §5.8, declared pass-through |
| Velocity on a clamped clock | **R** | L86, L197, L265. The mapping function itself (15 §4.2) is not written |
| Earlier end of the launch placeholder | **R** (moot) | Open is not shortened (L284); the close case has a test (§6.5) |
| Hotseat inner `MultiValueAlpha`, keep-clear area | **P** | Keep-clear is moot (getters no longer hooked). The inner alpha channels are not mentioned; only the generic read-back would see them |
| Doc 13 is one clip | **R** | L36, M0 |
| Inertialization on bounded values | **R** | §3 (L223) |
| One hook on `forSurface` instead of five setters | **P**, defective | Adopted in L265, but see §2a |

### 1.3 Report 14 §D (simpler alternatives)

| # | Status | Note |
|---|---|---|
| D1 track = stock + offset | **R** | L257 |
| D2 narrow Window to flights | **R** | §5.1 |
| D3 one hook on `forSurface` | adopted, **defective** | §2a |
| D4 no draw detection | **R** | L204 |
| D5 two unobfuscated funnels | **R** | L328 |
| D6 blur as one layer, three z | **R** (conditional on M0) | L367 |
| D7 inertialization at two places only | **R**, self-contradicted | §3 says two places; §5.5 L372 adds wallpaper zoom ("切换同 HomeScale") and §5.3 L323 adds the pivot. That is four |
| D8 deterministic mutable core | **R** | §2.1 |
| D9 icon layer per record, no pool | **R** (variant: per slot, ref-counted) | §2.3, §5.2 |
| D10 opening has one end | **R** | L282 |

### 1.4 Report 15 §10

**Blockers**

| # | Status | Where / what is missing |
|---|---|---|
| B1 leash lifecycle | **P** | §2.3. Missing: the sink's `isValid()` check (only the `LeashInvalid` event is listed), the two-frame timeout on the committed listener, and scoping: "新 leash 的第一次写入进 shell 的起始事务" (L126) cannot apply to a fresh launch, whose task id does not exist when the snapshot is published. It applies to successor leashes only; say so |
| B2 cancel / end semantics | **R** as proposed; the proposal itself does not hold | L138–140. See §2b: "same main-loop pass" |
| B3 `step` at arrival | **P** | L69. Dropped: "targets and may-show latches are evaluated once per frame" and the definition of an event's time. Without the first, `TipState(0)` arriving before the release (15 §1d item 5) flips guard ownership for zero frames: §2c |
| B4 total HomeDemand, B sub-states, exit list | **P** | §2.4. Missing: the 14 states are not assigned to families (L150 says "分族", L168 ends in "等"); `Released` has no defined end; no exit for BackDrag / BackCancel; end targets `ALL_APPS` and `REJECT_HOME` exist (`GestureState.java:66-72` [code]) and have no row; `windowMode` is in the state but in no row. Two rows are in the wrong order: §2d |
| B5 ledger and quiescence | **R**, no numbers | §6.2. "真实时间上限" has no value (15 proposed 2 s). Interaction with "covered": §2g |
| B6 blur predicate | **R** | §5.5; §10 item 2 corrected to 100 ms. ε has no unit for the radius (§2f) |
| B7 record identity | **P** | Window by task, icon by slot: L115–116. Kind `Gesture` was not added and no reason is given: a plain drag and a notification-launched app have no record, yet the velocity sampler needs "the leash we care about" (L265) and the release needs a record to become `CloseGesture`. `Unmanaged` has no direction (§2d). `S_ref` in PassThrough / Overview ("the passed value") was dropped |
| B8 missing events and fields | **P** | Events are all listed except `StateSnapshot` (only `Init`). Fields missing: `windowMode` on `SwipeRelease` / `EndTarget`; target slot on `CloseStarted(kind, taskId, v)`; stop reason on `ActivityFlags`; a "back cancel finished" event (`LauncherBackAnimationController.onCancelFinished`, `:381` [code]) |

**Should-fix**

| # | Status | Note |
|---|---|---|
| S1 fail-open, laws | **P** | Same-hook rule and consistency checks are in (L109, L399). Dropped without reason: "prefer framework listeners" (lifecycle, `StateListener`, blur listener, animator-scale observer). The laws are not enumerated. A dead `StateTransition` tap is still the catastrophic case of 15 §7.1 and has no paired guard |
| S2 self-test, key, levels | **P** | §8.3. Dropped: caller-count check of each choke point, canary writes, "changed key → shadow until every source fired once", cross-restart crash counter → not installed |
| S3 early hand-over | **R**, new defects | §5.2. See §2e |
| S4 clock | **R** | L195–198 |
| S5 transaction ordering | **R**; tick view **X** | v3 invalidates the root (L204); 15 asked for a 1 × 1 tick view. No reason given; cost is in §7.2's last paragraph. Acceptable |
| S6 read-back, SF oracle | **R** | §6.3, §8.2. v3 compares "下一帧求值前"; 15 asked for `CALLBACK_COMMIT` of the same frame, which separates traversal-time writers from between-frame writers. Minor |
| S7 layer start state and z | **R** | L293 |
| S8 migration, shims, switches | **R**, one gap | §11. Gap: the per-step gate "detector counts ≤ M0 baseline" and the baseline capture itself are not in M0 |
| S9 covered, jump under cover | **P** | L179. The definition is a conjunction ("…并且 launcher 未处于前台绘制状态") that is already false when the recents key's synthetic gesture arrives, so the case it was written for (15 §1g) still fades instead of jumping. The home-key-vs-unlock cell is deferred to M1 |
| S10 wallpaper zoom, pivot | **R** | L323, L372 (and see D7) |
| S11 shift as a channel | **X**, reason given | Non-HOME targets stay stock (L258). Left open: the seam offset still decaying when the release goes to recents (§2a) |
| S12 predictive back | **R** | §5.8, table row; exits missing (B4) |
| S13 table, `else` lint, invariants | **R** by reference | §8.1 adopts 15 §6.4–6.5 wholesale. Shrinking (a property-test library) is not mentioned |
| S14 open has no early release | **R** | L284 |
| S15 ζ ≥ 1 for bounded | **R** | L223 |
| S16 families; PassThrough for animated writes | **P** | PassThrough: yes. Families: no |

**Nice-to-have**: N1 **R** (optional, L365). N2 **R**, except the record cap: v3 keeps 4 with eviction by jump (L145) where 15 proposed "extra records are `Unmanaged`"; no reason given, and eviction jumps a visible flight. N3 **R**. N4 **R** (L284). N5 **R** (L500). N6 **R** (§8.4).

---

## 2. New problems in what v3 changed

### (a) Window channel: flights + one seam

**a1. A hook on `SurfaceTransaction.forSurface` cannot sample or modify anything by itself.** [code]
- `SurfaceProperties.setMatrix` writes straight into the transaction: `SurfaceTransaction.this.mTransaction.setMatrix(this.mSurface, matrix, …)` (`com/android/quickstep/util/SurfaceTransaction.java:149-151`). `forSurface` (`:199-201`) returns before any value exists, and a `Transaction` has no getters.
- The only substitute object available is `MockProperties` (`:14-98`). It stores `matrix`, `windowCrop`, `alpha`, `cornerRadius` (by reference: the simulator's shared mutable objects) and drops `setLayer`, `setRelativeLayer`, `setShow`, `reparent`.
- So the two uses in §5.1 need two mechanisms, and v3 names one:
  - **Flights** (we write): `forSurface` returns a `MockProperties` for the guarded leash. Nothing's per-frame update (`SpringAnimRunner.java:109-142`, which also calls `setShow()`) is swallowed. We must set show and layer ourselves.
  - **Drag** (stock × offset, "层级…原样不动"): a mock would lose the layer. The usable point is an after-hook on `TaskViewSimulator.onBuildTargetParams` (`TaskViewSimulator.java:351-375`), which receives the real `SurfaceProperties` and the target; read `mMatrix` / `mSmoothAnimMatrix`, set matrix × offset again on the same properties, sample there. Filter by `isSameSurface`: one simulator writes every app target (`TransformParams.java:118-135`).

**a2. The offset freezes when the finger stops.** Stock applies only when the shift changed (`AnimatedFloat.updateValue`, `com/android/launcher3/anim/AnimatedFloat.java:89-93` [code]). With drag = stock × decaying offset, a finger held still gives no stock write, so the offset stops decaying on screen and resumes with a step at the next move. Stock's own blend avoided this by calling `applyScrollAndTransform()` from its animator every frame (`AbsSwipeUpHandler.java:3368-3382`), which v3 disables. Rule needed: while the offset is non-zero the FrameDriver calls `applyScrollAndTransform()` every frame.

**a3. The offset is evaluated outside `frame(t)`.** Stock's drag write runs in the input phase; the FrameDriver runs after animators (L200). The hook needs the offset's value for this frame before the motion clock has advanced. §2.1 rule 3 ("`frame(t)` 只求值") has no provision for an on-demand `value(t)` from a hook, and the journal would not see it.

**a4. A matrix offset does not carry the rest of the state.** At the seam the old leash has a stretch (genie) and possibly alpha < 1. The start transaction writes them (L126). Afterwards: stock writes alpha 1 on the next frame; nobody decays the stretch; §3 forbids offsets on bounded values. Result as written: alpha pops to 1 and the stretch either stays or is cut. State who writes stretch and alpha during the offset's life.

**a5. Offset left at release to recents / last task / new task.** These are `Unmanaged` "整条一致，不中途切换" (L146). A launch interrupted by a swipe and released to recents 50 ms later is an owned Open record with a live offset that must become unmanaged mid-way. Undefined: the record's kind during the drag, when it ends, and whether Cards may enter while the offset is non-zero (15 S11's second half).

**a6. Velocity source gaps.** "时间用 MotionEvent 时间" (L265): the hook runs in stock's apply, which is also driven by animators and page scrolls with no MotionEvent. No staleness rule (15: a last sample older than 40 ms means 0). With a2's forced re-apply the sampler sees repeated values at new times.

**a7. No record owns the leash during a plain drag.** See B7. The sampler is installed "只在我们关心的那条 leash 上", but region C has no entry for it until `CloseStarted`.

### (b) Leash lifecycle, binder-thread hook, blend disabled

**b1. "Successor in the same main-loop pass" cannot be relied on.** `LauncherAnimationRunner.onAnimationCancelled` is a binder call that posts to the main handler (`LauncherAnimationRunner.java:327-333`); `RecentsAnimationCallbacks.onAnimationStart` is another binder call that posts separately (`RecentsAnimationCallbacks.java:237-283`) [code]. They are two messages in arbitrary order. If the cancel is handled first, L140 applies: `jump("leash lost")` to full screen, and the snapshot is republished as full screen. The seam is lost exactly in the case it exists for. The successor is known earlier, on the binder thread: the start-transaction hook has seen the task id. Rule: the hook sets a thread-safe "successor pending for task T, snapshot version V" mark; `FlightCanceled` checks the mark, not the message loop.

**b2. The snapshot is stale by the time the main thread attaches.** The binder hook reads snapshot version V. The main thread handles `RecentsAnimStart` one to three frames later, with the Open flight advanced. At 5000 px/s that is 40–120 px [calc]. If the offset is computed from the channel's current state instead of from V, the new leash steps. The hook must report V, and `LeashAttached` must re-base from V. Between the start transaction and the first main-thread write the new leash is frozen (as in stock); say whether that is accepted.

**b3. Snapshot contents are unspecified.** Needed: key (task id), version, matrix in which space (the new leash can have another root offset; 15 §5 row 13), crop, radius, alpha, stretch parameters, and the publication point (after `frame(t)`, L190) against a binder read at any time (a seqlock or an immutable object swapped atomically; the latter allocates per frame, which §2.1 rule 2 forbids).

**b4. Disabling the blend is feasible, the method is not stated.** The blend runs when any simulator's `getTransitionData() != null` at `onRecentsAnimationStart` (`AbsSwipeUpHandler.java:3352-3392`), and `onBuildTargetParams` then writes `mSmoothAnimMatrix` with alpha 1 (`TaskViewSimulator.java:353-356`) [code]. The same data feeds the stock `buildStartTransaction` (`quickstep/utils/TransitionSmoothHelper.java:266-290`) and `buildFinishTransaction` (`:76`). Removing the data for the task after our start-transaction write disables all three; say whether the finish transaction's use is needed.

**b5. Both start-transaction sites must be hooked.** `RecentsAnimationCallbacks.java:193-197` and `LauncherAnimationRunner.java:354-358` both call `buildStartTransaction` then `transaction.apply()` [code]; an after-hook on the 4-argument `buildStartTransaction` covers both. v3 does not name it.

### (c) Synchronous `step`

**c1. `frame(t)` is not evaluation-only.** Step 1 of §2.5 "检查到位和结束，产生契约动作". Arrival is a state transition, and a contract action (ending Nothing's placeholder, `maybeOnEnd`) calls into the host, which calls back into taps synchronously: `step` runs inside `frame`. Either arrivals are internal events with rows in the table and contract actions run after `frame` returns, or §2.1 rule 3 is false. Rule 5 ("只靠事件和通道报告的到位") already treats arrival as an event; make it one.

**c2. Guard decisions during a `step`.** A guard must answer (swallow or pass) synchronously while `step` is mid-way through a contract action that triggered the host write. Queued events (L69) cannot answer it. Define the order inside `step`: update region state → set guard modes → run contract actions; and that guards read adapter-side mode flags only.

**c3. Ownership is synchronous, targets are per frame; v3 says only the second.** §2.4: HomeDemand is composed "每帧". §6.1: guard state switches "在 `step` 里同步". Guard state is a function of HomeDemand (owned vs PassThrough). If it follows the per-frame value, B3's one-frame hole is back. If it follows `step`, the zero-frame flips of 15 §1d item 5 toggle ownership and fire two inertialization switches within one pass. Needed: ownership computed in `step`; ownership changes that revert before the next `frame` cancel out and produce no switch record.

**c4. Our own sink writes pass the same choke points** (`MultiScalePropertyFactory.apply`, `setWorkspaceProperty`). A re-entrancy flag is needed; not stated.

### (d) HomeDemand table: walked situations

Rows numbered 1–10 from L168–177.

| # | Situation | Row hit | Outcome | Verdict |
|---|---|---|---|---|
| 1 | A closing (swipe home), tap B during the flight | 8 if B = `Released(桌面)` still holds, else 9 | Home or Away | **Wrong or undefined.** L181 claims Away. `Released` ends at "终点落定" (L162), which is not defined. If it lasts for the flight, row 8 outranks the Open record and the home screen zooms in under an opening app |
| 2 | Reverse: tap the closing app's own icon | same as 1 | same | **Same defect** |
| 3 | Release to recents | 2 | Overview | Correct. Dynamics from Switcher's ≤ 100 ms fade to Overview's 0 unstated |
| 4 | Release to last task | 2 | Overview (alpha 0, scale pass-through) | Acceptable. Afterwards A stays BACKGROUND_APP with B = None: no row names it; falls to 9 (covered) |
| 5 | Quick switch from an app | 4 | Away | **Wrong if Away's alpha is 0.95** (L332 "按宿主或 0.95"): icons show beside the sliding window, audit 10 D-13. 15 specified icons hidden. Use Switcher or pin Away's alpha to the host's here |
| 6 | Back drag, then commit | 6 | PassThrough | **B never leaves BackDrag.** The exit list (L162) has no back exits and there is no cancel-finished event. Only the 1 s watchdog ends it; the close flight after commit runs under PassThrough instead of Home |
| 7 | Home swipe to overview | 7, then 2 when A flips at `StateTransition` start | PassThrough → Overview | **Conflict.** Overview owns alpha = 0 (L332) while the host's 500 ms state animation is fading the workspace; scale is pass-through in the same state (L320). Either Overview is pass-through for alpha too, or the host's fade is replaced with unstated dynamics |
| 8 | Drawer opened during a close flight | 1 | PassThrough | Icon part hands over at once (L311). Window still flying: its centre target is "slot at HomeScale's target", and PassThrough has no target. Blur: see f1 |
| 9 | Folder open, launch from the folder | 1 | PassThrough | Home side stock, window ours. Fine. On the later swipe the launcher goes to BACKGROUND_APP at gesture start, so row 5 applies |
| 10 | Overview → home | 10 once A = NORMAL | Home, owned | **Regression risk.** L320: "图标透明度为 0 时直接 `jump`" puts the scale at 1 while hidden, then alpha fades in: no zoom. Commit de1afa4 ("overview → home zooms the icons in with the fade") is lost. Nothing in the plan describes Home's entrance from Overview |
| 11 | Notification launch, then swipe home | 9 (jump), then 5 | Away → Peek | Works if the synthesized "launch without callback" event exists (L108). Re-acquisition at gesture start: see g2 |
| 12 | Small-window release | 8 (`Released(桌面)` with `windowMode`) | Home | Right outcome by accident; the row does not mention `windowMode`, and no `CloseStarted` follows. Make it a row |
| 13 | Screen off mid-gesture | B → None; A = BACKGROUND_APP, launcher still started → not covered → 10 | Home, animated | R14 jumps records only. Channels animate to Home behind a dark screen; on wake into the app they jump to Away. Add "ScreenOff: channels jump" (15 §1h) |
| 14 | Recents key from an app | 2 | Overview | The jump-under-cover does not fire (S9), so cards wait for the fade on every press |
| 15 | Widget launch (`Unmanaged`) | 10 until covered, then 9 | Home, then jump to Away | **`Unmanaged` has no direction.** Row 9 tests "存在 Open 记录". An unmanaged opening leaves Home owned, Nothing's away writes are swallowed into the ledger, and the home screen stays sharp at scale 1 until it jumps under cover. Same for recents-card launch and split |
| 16 | Release with end target `ALL_APPS` / `REJECT_HOME` | none | — | No row |

Required: move "an Open (or unmanaged-opening) record exists" above "`Released(桌面)`", or define `Released(桌面)` to end at `CloseStarted`; give `Unmanaged` a direction; add the back exits; decide Overview's alpha ownership; define `Released`'s end per target.

### (e) Landing and icon hand-over

Notation: pivot P (display centre), icon rest centre r, HomeScale current s, target S_t.

**e1. The counter-translation formula is missing, and the literal reading is wrong.** The real icon's parent chain is scaled by s about P. A translation δ in the icon's parent coordinates appears on screen as δ·s. To hold the icon at P + (r − P)·S_t:

δ = (r − P) · (S_t − s) / s

v3 says the translation "每帧 = 这个差值" (L302), i.e. the screen-space difference (r − P)(S_t − s). At s = 0.95, d = 1000 px the two differ by 2.6 px [calc], above the plan's own 0.5 px assertion. r must be the centre of `getIconBounds`, not of the view.

**e2. The label and the dot jump at the hand-over.** `setIconVisible(false)` hides only the icon drawable (`BubbleTextView.java:1093-1099` [code]); the label stays drawn at the scaled grid position during the flight. Translating the view at the hand-over moves the label with it, by (r − P)(S_t − s) in one frame. With the plan's spring (0.48 s, ζ 1.12) the residual at a 300 ms landing is 14 % of 0.12, so 1 − s ≈ 0.017 and the jump is ≈ 15–18 px for a top-row or corner icon [calc]. Options: apply the offset to the icon drawable only (a draw-time canvas translate), or apply the view translation from the start of the claim and accept the label standing off-grid, or hide the label for the claim. The plan must pick; M0 experiment 11 should capture the label.

**e3. A change of HomeScale's target after the hand-over is a jump.** The translation is derived from S_t with no dynamics. Another launch starting (S_t 1 → 0.88) changes δ by (r − P)·0.12 / s in one frame: up to ≈ 120 px [calc]. Before the hand-over v3 does not say either that the centre spring is retargeted by `animTo` on such a change (15 §1c item 3 did). Rule needed: latch S_t at the hand-over; on a target change, the current residual becomes a decaying offset (this is a third inertialization site), or the icon is released to the grid at once with a logged jump when the icons are covered.

**e4. Raw `setTranslationX/Y` fights the launcher.** `BubbleTextView`, folder icons and widgets route translation through `MultiTranslateDelegate`: ten `MultiPropertyFactory` slots summed into the view (`util/MultiTranslateDelegate.java:12-31` [code]). Slot 0 is the reorder preview (`celllayout/ReorderPreviewAnimation.java:49-50,137`), 1 the reorder bounce (`CellLayout.java:291,320,631`), 3 the cell / hotseat centring with non-zero rest values (`ShortcutAndWidgetContainer.java:160`, `MultipageCellLayout.java:46`, `Hotseat.java:121`), 6 the QSB, 8 the taskbar. Any slot write overwrites a raw view translation with the sum. The counter-translation must use a free slot of the delegate (15 §3.2 said "its own translation index"; v3 dropped it). `ThumbReachHook` writes raw `translationX/Y` and reads them back as its baseline (`ThumbReachHook.kt:298,414-415,478-479` [code]): a gather during the tail captures our offset as the icon's rest position.

**e5. The counter-translation has no owner after the claim is released.** The release table (L308–315) covers the hide claim. The translation lives on for ≈ 450 ms more. Not covered: page scroll, drag start (the `DragView` starts from the translated position), reorder, rebind (the offset stays on a recycled view), entering arrange / folder / drawer. It needs a ledger entry and the same release list.

**e6. Not said:** S_ref when HomeDemand is PassThrough or Overview; whether "窗口落位" for the hand-over includes app alpha = 0 (15 §3.2 did; L300 says position and size springs only, so the swap can happen under a still-visible window, which is harmless only if the layer is below it).

### (f) Blur

**f1. Desired ≠ actual has no bound; one common path deadlocks.** Close flight in `Layered` with the radius decaying; the user opens the drawer (or long-presses into arrange) within ≈ 350 ms. Desired becomes `Native`. The radius passes through the host's rising depth (L338), the drawer content is visible, no app covers: none of the three conditions (L352–354) becomes true. The drawer is composited under the `Layered` layer, i.e. blurred, for as long as it is open. Needed: a forced switch (bounded radius dip to ε, at most N ms, then switch), or an accepted visible switch with a log line, for transitions into the Native family.

**f2. ε has no unit for the radius.** "半径 ≤ ε 并且变暗 ≤ ε", ε = 0.02 (L353, L356). Radius is in px (0–90) or normalized depth; 0.02 px and 0.02 × 90 px are different rules.

**f3. Return path is not gated.** Cards and Tip wait for `Behind`. The reverse (verdict flips recents → home under jitter) is unstated: either icons fade in sharp in `Behind`, or they wait hidden until the host's detach animation has taken Cards to ε. 15 §1d item 6 asked for an explicit `Icons | Empty | Cards` machine with a dwell; v3 has neither that nor a bound on Empty time.

**f4. Cards' visible amount has no source before M6.** The predicate reads Cards (L352, L189). Blur is M3; Cards is M6. In M3 the value must be observed from RecentsView (a tap that is not listed).

**f5. Frame-order cycle.** Mode reads Cards / Tip; their "may enter" reads the mode (L189). The mode therefore reads last frame's Cards value. Harmless, but say so, or invariant 4 ("only on a frame satisfying the predicate") is checked against the wrong frame.

**f6. No table of blur targets.** HomeScale and HomeAlpha list a target per HomeDemand. Blur lists none: neither radius nor desired mode per demand (only "图标可见且有模糊 → Layered"). Overview's mode (Native, for the live-tile placement) is implied, not stated.

**f7. Dim as a fixed layer** (L358): where? Above the launcher window it dims cards and the tip; below it dims only the wallpaper. Deferred to M7 (§10 item 4) but already part of the predicate.

**f8. Pixel test tolerance.** RackDefocus output may not be bit-identical between two placements (sampling grid, dithering). The M0 criterion needs a tolerance and a region mask, or it fails for reasons unrelated to the rule.

### (g) Ledger, quiescence, read-back, safe mode

**g1. Quiescence under cover contradicts "covered → hold Away".** After a launch settles: no records, B = None, A settled, channels at rest. That is the definition of quiescent (L404), so the properties are set to host truth and guards disarm. Host truth there is Nothing's launch state (alpha 0.5, scale 0.95 from `y8.l.g`), not Away's 0.88. Two consequences: the audit "finds a difference" on every launch (L406) and feeds the violation counter; and Away is never actually held.

**g2. Re-acquisition at gesture start is not a jump.** At `AppSwipeStart` the launcher is already started for the recents animation, so "covered" is false (L179) and the rule "盖住…一律 `jump`" does not apply. The channels animate from host truth (0.95 / 0.5) to Peek (0.88 / 1) while the window uncovers the home screen: a zoom and fade at the start of every gesture. Add: the first frame of an app gesture jumps.

**g3. Stock code reads the views we hold** (14 §4d, unanswered): `QuickstepAtomicAnimationFactory` presets scale 0.92 only if the workspace is hidden; `ScalingWorkspaceRevealAnim` starts from 0.9 only if `scaleX == 1`; `y8.l.g` starts from the view's values; `y8.l.e` short-circuits on alpha 0. With our values on the views, the host's subsequent writes differ from stock's, so "host truth" is not what stock would have done. Either the guards answer reads too (not possible for field reads), or these four are listed as contracts with the value they must see.

**g4. Mid-flight demotion is undefined.** §6.3: a read-back mismatch in an owned phase demotes the channel. §8.3: a violation lowers the level. 15 said "at the next quiescent point". v3 does not say when, nor what the picture does if the Window channel is demoted during a flight.

**g5. Three overlapping off-switches.** Required-set per channel (L507), four global levels (L508), per-channel runtime switches (L560). Combinations are unconstrained: Window on with HomeScale off (the landing size needs it; 15 §7.4's dependency rules were dropped), HomeAlpha on with Blur off (the card gate reads the mode). Define the allowed configurations as a short list and test only those.

**g6. Same-hook rule covers pairs only.** Taps with no guard (`StateTransition`, `SwipeCancel`, `RecentsFinishCommitted`, `ActivityFlags`) still fail closed. The periodic `StateSnapshot` reconciliation (15 §7.2 item 4) was the defence and is not in v3.

### (h) Core and tables

**h1. "No catch-all" is formal if the generator's input has wildcards.** ≈ 23 000 cells cannot be authored one by one. The input must be pattern rows. A pattern row is a catch-all for the cells it covers. Needed in the plan: the input format; a check that every cell is matched by exactly one row (overlap = error, none = error); the generated file as the review artifact.

**h2. Region C has no state list.** Regions A and B are enumerated (B in L154–160). C's window part, leash (5 states, L123), contract, and icon part (none / layer / handed over / counter-translating) are prose. The table cannot be generated from prose.

**h3. No `FrameInput`.** The core "不 import android" and is replayable, but each frame needs values only the adapter has: pass-through host values, the slot's current rect (it moves with page scroll), the frame interval, real time. If the core pulls them, replay breaks; if they are events, `PageScroll` at 120 Hz joins `SwipeSample` on the hot path. State that `frame(t, input)` carries them and the journal records them.

**h4. `Dynamics` = spring table cannot reproduce today's feel.** §9 promises initial values that reproduce the current result. Today's motion includes velocity-dependent ω (`ReleaseSpring`: ω solved per release), easeOutExpo tweens, 350 ms smoothstep crossfades, progress-mapped alpha curves (`LaunchWindowFade`), and a global `SPEED` applied to some channels only. A table keyed (kind, property) → (response, ζ) with one tempo factor (L222) holds none of these. Either `Dynamics` admits timed curves and a velocity-fitted spring, or "keep the feel first" is dropped and M5 changes feel and architecture together, which §9 forbids.

**h5. Eviction.** The fifth record evicts the oldest by jump (L145): a visible flight jumps. 15's alternative (extra records are `Unmanaged`) never does.

### (i) Migration

**i1. M5a without M5b.** M5a owns close flights; opening and reverse stay on the old hooks until M5b. A tap on the closing app's icon during an M5a flight must hand the window from the new record to the old opening path (`reverseToOpen` driven by the old `FluidWindowHook`), and a launch interrupted by a swipe and released home goes old seam (`LaunchHandoff`, `WindowVelocity`) → new close flight with two velocity sources. Neither hand-over is specified. Either M5a also takes reverse, or the shim for each direction is written down.

**i2. M5a's icon.** The hand-over, counter-translation and release table arrive in M5c. In M5a the close flight lands on the old `LaunchIconLift` layer with the new landing rule (centre at target, size × current). Which hide rule applies in between (0.7 s, or today's)? `LaunchIconLift` also needs `OneLayerBlur`'s anchor, deleted in M3; the shim is implied by the general rule only.

**i3. M2's card gate reads a mode that M3 introduces.** In M2 the mode is the old `OneLayerBlur` state, itself driven through the `holdsOneLayer` shim computed by the director. The plan says only "旧的 BlurGate 改读垫片". Write the M2 predicate explicitly.

**i4. M4 before M5.** The old `followIcon` uses `HomeScalePresenter.predict` and the tail machine that M4 deletes. A closed-form `predict` shim (15 §8.2) is needed and not named.

**i5. Shadow mode behind old hooks.** Taps on methods the old hooks skip or replace never fire, and `HostWrite` observes the old module's writes as host writes. M1's criterion "每个事件源都触发过" needs two runs: old hooks on, and the launcher feature off (stock).

**i6. Mixed clocks in M2–M4** (15 §8.1): HomeAlpha on the capped motion clock, blur radius on the old depth follower. After a stall they separate ("blur cleared before the icons showed" was fixed once). Not addressed.

---

## 3. What a developer starting M0 / M1 still has to decide

Ranked by rework if guessed wrong.

| # | Missing | Rework | Belongs in |
|---|---|---|---|
| 1 | Region C state machine: window-part, leash, contract and icon-part states and which events move them | Highest: it is the table | Plan |
| 2 | HomeDemand → target matrix: for each demand × {HomeScale, HomeAlpha, translation, visibility, blur radius, desired mode, wallpaper zoom, Tip, card gate}: value, dynamics, owned or pass-through. Today scattered and incomplete (no blur row, no Switcher scale, Overview alpha vs scale inconsistent) | High: every home-side test asserts against it | Plan |
| 3 | Row order and `Released` lifetime (§2d); `Unmanaged` direction; back exits; family assignment of the 14 states | High | Plan |
| 4 | Event data model: identity types (task id; slot = container + screen + cell + item id?), leash handle + generation, geometry payloads (slot rect, icon bounds, pivot, start rect, Nothing's target rect), time stamps (event time vs motion time), `HostWrite` property enum with the MultiScale index, `StateTransition` flags, `Init` fields | High for identity and time; low for the rest | Plan: conventions and the identity / time fields. M1 design: full field list |
| 5 | `FrameInput` and the "core never calls the adapter" rule (h3) | High: decides determinism | Plan |
| 6 | `Dynamics` taxonomy and the initial table: each entry mapped to today's constant and source file; which entries are timed curves or velocity-fitted (h4); where `SPEED` applies today | High: goldens against today's behaviour depend on it | Plan: taxonomy. M1: values |
| 7 | Table source format and the exactly-one-match check (h1) | Medium | Plan: format in one paragraph. M1: generator |
| 8 | Invariants as predicates with numbers: continuity bound per channel, quiescence time T, claim and owned-phase limits, watchdog values and their scaling, clock lag (given: 100 ms), hand-over budgets per switch type (15 §5 proposed numbers; v3 has none), ε with units | Medium | Plan: one number table |
| 9 | Internal events (arrival, watchdog, visual end) and the order inside `step` and `frame` (c1–c3) | Medium | Plan |
| 10 | M0 protocols: pass criterion, tolerance, and which plan section each result changes | Medium: M0 "decides" but has no decision rule | Plan (table in §4.2) |
| 11 | Journal: what counts as input (events, frame inputs, watchdog firings, synthesized events) and as output (frame output, guard modes, contract actions); handle stability across replay; on-device ring size | Low–medium | Plan: the input / output list. M1: encoding |
| 12 | Build: separate JVM Gradle module vs source set + check (14 §10 item 5); property-test library with shrinking | Low | M1 design |
| 13 | Shadow-mode reference (i5) and tap installation order against old hooks | Low | M1 design |
| 14 | Icon buffer render size; snapshot struct | Low now | M5 design |

---

## 4. Required changes to the plan text

### 4.1 Edits

1. **§5.1, "拖动时的速度" paragraph.** Replace the `forSurface` sentence with two mechanisms: flights swallow through `forSurface` → `MockProperties` (we set show and layer); drag samples and post-multiplies in an after-hook on `TaskViewSimulator.onBuildTargetParams`, filtered by `isSameSurface`. State "screen-space post-concat" for the offset.
2. **§5.1, seam row.** Add: while the offset is non-zero the driver calls `applyScrollAndTransform()` every frame; the offset is evaluated on demand at hook time and journaled; who writes stretch and alpha during the offset; the record's kind during the drag; behaviour when released to a non-HOME target with offset left; 40 ms staleness rule for velocity.
3. **§2.3, leash list.** Scope the start-transaction rule to successor leashes. Name the hook (after `TransitionSmoothHelper.buildStartTransaction`, 4-argument overload; both call sites). Specify the snapshot: key, version, fields, coordinate space, publication primitive. Add: `LeashAttached` re-bases from the version the hook consumed. Add the sink's `isValid()` check and the committed-listener timeout.
4. **§2.3, cancel table.** Replace "同一轮主循环里有后继" by "the start-transaction hook has marked a successor for this task".
5. **§2.3, kinds.** Add `Gesture` (leash + sampler, no flight) or state why not; give `Unmanaged` a direction.
6. **§2.1 rule 3 and §2.5 step 1.** Arrival, watchdog and visual end are internal events with table rows; contract actions run after `frame` returns; order inside `step`; guard ownership computed in `step`, targets per frame, zero-frame ownership flips cancel; own-write re-entrancy flag.
7. **§2.4.** List the 14 states by family. Define `Released`'s end per target. Reorder: Open / unmanaged-opening above `Released(桌面)`. Add rows: `windowMode`, `ALL_APPS`, `REJECT_HOME`, BACKGROUND_APP with B = None. Add back exits and a cancel-finished event. Quick switch → icons hidden. Decide Overview's alpha ownership. Fix "covered" for the recents key (opaque app at shift 0, regardless of launcher draw state). Add "first frame of an app gesture jumps" and "ScreenOff: channels jump".
8. **New §2.4a: target matrix** (item 2 of §3 above), including the entrance of Home from Overview (keep or drop de1afa4's zoom).
9. **§5.2, hand-over.** Give δ = (r − P)(S_t − s)/s with r from `getIconBounds`. Write it through a free `MultiTranslateDelegate` slot. Decide the label / dot treatment. Latch S_t; define the behaviour on a target change (decaying residual, declared as an inertialization site in §3). Give the counter-translation a ledger entry and the release list. State the interaction with `ThumbReachHook`.
10. **§5.1, landing.** Centre target changes are `animTo`; S_ref in PassThrough / Overview = the passed value.
11. **§5.5.** Unit for ε on the radius. Bound on desired ≠ actual with a forced-switch rule for entering the Native family. The return path (Cards → Icons). Source of Cards' visible amount before M6. Per-demand radius and mode. Mechanism for the live-tile and attach gates. Tolerance for the pixel test.
12. **§3.** Count the inertialization sites correctly (window seam, HomeScale boundary, pivot, wallpaper zoom, hand-over residual) with a budget number each. `Dynamics` taxonomy.
13. **§6.2.** Decide whether "covered" is quiescent; if so the audit compares against host truth only for properties not under an Away hold, and Away is a re-acquired state. Give the real-time limits. List the four host readers of 14 §4d as contracts.
14. **§8.3.** Demotion happens at the next quiescent point, except crash-class violations (records jump, guards disarm). List the allowed channel configurations. Restore the periodic state snapshot reconciliation.
15. **§2.2.** Replace "照那张修正表逐行落地" with the actual hook table (method, overload, thread, size, deopt callers), marking rows whose point is still unknown. Add fields: `windowMode`, target slot, stop reason.
16. **§8.1.** Table input format and the exactly-one-match check; the invariant number table.
17. **§11.** M5a: reverse and interrupted-launch behaviour against the old opening path, and the icon rule until M5c. M2: the gate predicate. M4: the `predict` shim. M1: shadow runs with old hooks on and with the feature off. M0: baseline capture.

### 4.2 M0 additions

| Experiment | Pass criterion | If it fails |
|---|---|---|
| `forSurface` → `MockProperties` swallows a flight's writes; after-hook on `onBuildTargetParams` re-sets the matrix in the same transaction; both survive `speed-profile` | hit counts equal frames; no stock value reaches SF (layer trace) | hook the two setters filtered by `mSurface` |
| Finger held still with a non-zero offset | offset keeps decaying with forced `applyScrollAndTransform()`, no step on the next move | own transaction for the offset (ordering risk) |
| Order and spacing of launch cancel vs recents start on the main thread, and binder-hook time vs both, over 50 interrupted launches | recorded; successor mark always set before the cancel is handled | hold the cancel's re-base for N frames |
| Counter-translation through a delegate slot: icon rect ±0.5 px; label displacement captured; a page scroll, a drag and a `ThumbReach` gather during the tail | no residual translation after each | hold the claim until HomeScale settles for labelled icons |
| Drawer / arrange entered within 300 ms of a close | drawer never composited under the blur layer | forced-switch rule of edit 11 |
| Existing: blur pixel diff | diff within a stated tolerance in a masked region | fallback already in §5.5 |

---

## 5. Top residual risks

1. **The seam.** Binder-thread start transaction, successor detection, stale snapshot, stock's apply cadence, stretch and alpha outside the matrix offset. Five interacting mechanisms, none testable on the desktop core, on the path the user hits whenever a launch is interrupted.
2. **Blur mode.** Pixel equivalence under RackDefocus is unproven; desired ≠ actual has no bound; the fallback (gesture in `Behind`) is the look the owner already refused.
3. **Home content and window disagreeing.** The derived verdict, the HomeDemand row order and `Released`'s lifetime all feed one outcome; the taps behind them sit on small or deferred methods (`setEndTarget`, pause listener, interface default) whose survival under dexopt is an M0 unknown.
4. **Ledger against reality.** Host truth is distorted by stock code reading our view values; quiescence under cover either raises false violations (demotion) or is exempted (masking). The always-on read-back cannot see surfaces at all.
5. **Intermediate releases.** M5a–M5c straddle old and new owners of the same window and icon; shims are specified only by a general rule; per-channel switches multiply the untested configurations on a daily-use phone.
