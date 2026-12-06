# 17 — Consistency check of `launcher-director.md` (plan v4)

Date 2026-12-06. Read-only. Read: plan v4 (all), report 16 (all). Spot checks in the decompiled launcher (paths relative to `.local-research/nothing-launcher/sources`). Labels: **[code]** read in the decompile, **[calc]** computed here. `Rn` = row n of the §2.4 priority table, `B#n` = Appendix B experiment n.

## 1. Closure of report 16

### 1.1 The 17 edits of 16 §4.1

| # | Edit | Status | v4 section / what is missing |
|---|---|---|---|
| 1 | Two Window mechanisms, screen-space post-concat | DONE | §5.1 "两种机制" |
| 2 | Seam: forced apply, on-demand value, stretch / alpha, record kind, non-HOME release, 40 ms | PARTLY | §5.1 items 1–5, §2.5 "帧外求值". The record's type while an interrupted launch is being dragged is not stated (`Open`? `Gesture`?) |
| 3 | Leash list: scope, hook, snapshot, re-base, `isValid`, commit timeout | DONE | §2.3. Nits: "4 参数重载" is ambiguous, both overloads take 4 parameters (`TransitionSmoothHelper.java:123` and `:266` [code]; the call sites use `:123`); the commit timeout has no value |
| 4 | Cancel keyed on the successor mark | DONE | §2.3 cancel table |
| 5 | `Gesture` kind; `Unmanaged` direction | DONE | §2.3 type table (but see defect 2) |
| 6 | Internal events, order in `step`, ownership in `step`, re-entrancy flag | DONE | §2.1 rules 3–6, §2.5 steps 1 and 5 (but see defect 7) |
| 7 | §2.4 families, `Released` end, reorder, extra rows, back exits, quick switch, Overview alpha, covered, first-frame jump, ScreenOff | PARTLY | §2.4. `windowMode` and `ALL_APPS` appear only in the `Released`-end table, not as priority rows (`Released(ALL_APPS)` falls to R12 Home until the state transition). "Covered" is fixed in the note but not in R11's condition (defect 1) |
| 8 | Target matrix incl. Home from Overview | PARTLY | §2.4a + §2.4 last note. Dynamics are given for the scale column only; no column says owned vs pass-through for Home / Away / Peek / Switcher blur and alpha |
| 9 | Hand-over formula, delegate slot, label, latch, ledger, ThumbReach | DONE | §5.2 (slot index not named) |
| 10 | Landing: `animTo` on target change; `S_ref` in PassThrough / Overview | DONE | §5.1 "松手回家的目标" |
| 11 | Blur: ε unit, bound, return path, Cards source, per-demand values, host gates, tolerance | PARTLY | §5.5, §2.4a. The live-tile / attach gate still names no hook ("机制在 M0 实验确认") and no Appendix B row tests the mechanism (B#7 tests only the outcome) |
| 12 | Five inertialization sites with budgets; `Dynamics` taxonomy | DONE | §3 (two budgets contradict the body: defect 4) |
| 13 | Parked vs quiescent, limits, four host readers | DONE | §6.2, §6.4 (parked is unreachable as conditioned: defect 1) |
| 14 | Demotion timing, allowed configurations, periodic snapshot | DONE | §8.3, §6.2 (older wording survives elsewhere: defect 6) |
| 15 | Real hook table; fields `windowMode`, target slot, stop reason | PARTLY | §2.2. `windowMode` is on `EndTarget`. `CloseStarted(kind, taskId, v)` still has no target slot; `ActivityFlags` has no stop reason; "deopt callers" is not per row |
| 16 | Table input format, exactly-one-match, number table | DONE | §8.1, Appendix A |
| 17 | Migration: M5, M2 predicate, M4 `predict`, two shadow runs, baseline | DONE | §11 (M5 made atomic instead of specifying M5a shims) |

### 1.2 The 6 rows of 16 §4.2

| Row | Status | Where |
|---|---|---|
| Mock properties + `onBuildTargetParams`, after dexopt | DONE | B#11 |
| Finger still with offset | DONE | B#12 |
| Cancel vs recents start, 50 runs | DONE | B#10 |
| Counter-translation via delegate slot | DONE | B#13 (label capture dropped; moot, the label is hidden) |
| Drawer / arrange within 300 ms | DONE | B#16, but its fallback column is the rule §5.5 already mandates |
| Pixel diff tolerance and mask | DONE | B#6, §5.5 |

### 1.3 16 §3 rows 1–11 ("belongs in Plan")

| # | Item | Status | Note |
|---|---|---|---|
| 1 | Region C state machine | PARTLY | States listed (§2.3); which events move them is left to the table |
| 2 | Target matrix | PARTLY | As edit 8 |
| 3 | Row order, `Released`, `Unmanaged`, back exits, families | DONE | §2.4 |
| 4 | Identity and time conventions | DONE | §2.2 last bullet |
| 5 | `FrameInput`, core never calls the adapter | DONE | §2.1 rule 2 |
| 6 | `Dynamics` taxonomy, `SPEED` | DONE | §3 |
| 7 | Table source format | DONE | §8.1 |
| 8 | Invariant numbers | DONE | Appendix A; continuity bound explicitly left to M1 |
| 9 | Internal events, order in `step` / `frame` | DONE | §2.1, §2.5 |
| 10 | M0 pass / fail / section | DONE | Appendix B |
| 11 | Journal inputs / outputs | PARTLY | §8.1 "回放". Handle stability across replay and ring size absent |

## 2. Internal contradictions

| # | Statement A | Statement B |
|---|---|---|
| C1 | R11: parked when "A = Background, B = None, 没有记录" | §2.4 note: covered = opaque app at full screen and shift 0, "不看 launcher"; §6.2 parks on R11. The launcher leaves BACKGROUND_APP when it stops (`StatefulActivity.onStop` → `moveToRestState`, `:120-128`; `StateManager.java:505-510`) and a tap launch never enters it [code]. Under an app A is NORMAL, so R11 does not match and R12 (Home) does |
| C2 | §8.3: demote one level at the next quiescence; five configurations only | §6.3 "就把对应通道降级" (per channel, on detection); §2.1 rule 8 and R9 "触发就…降级" / "发现即降级" |
| C3 | §8.3: only L0–L4 exist | §11: M2 (HomeAlpha + Tip + gate) and M3 (+ Blur) are released steps; "到这一步是 L2" only at M4. Two shipped configurations are not in the list |
| C4 | §3: seam offset budget 150 px, exceeding it fails tests | §5.1 / §2.3: the offset is snapshot minus stock track. A launch interrupted early has a window near icon size against stock's full screen: hundreds of px plus a scale, on the path the seam exists for. A matrix offset also has no single px magnitude |
| C5 | §3: HomeScale owned ↔ pass-through budget 0.02 | §5.3 spring (0.48 s, ζ 1.12): residual is 0.0375 at 200 ms and falls under 0.02 only after ≈ 280 ms [calc]. Any drawer open or home swipe earlier (R9 / R2) exceeds it |
| C6 | §5.5: the actual mode changes only on a frame meeting one of three conditions; §8.1 invariant 4 | §5.5: "不一致超过 300ms：强制切换" (no condition holds); Empty "到了就按当时想要的方向走" |
| C7 | §2.5 step 2: HomeAlpha is an independent channel | §5.5 Cards → Icons: the icon fade-in waits for the mode (a step-3 value). §2.4a Peek alpha "1" carries no gate, while the cards column does |
| C8 | §2.4a: Drawer = PassThrough, radius "宿主", `Native` | §9: drawer hooks kept, "景深接到 Blur 通道" |
| C9 | §5.5 / §6.4: radius 0 committed at once when the recents animation ends back in the app | §2.4a Away radius "→ 满", held while parked (R11) |
| C10 | §5.5: forced switch is the rule; host gating is the design | B#16 lists the forced switch, B#7 the gating, as what to do if the test fails |
| C11 | §2.1 rule 3.3: events raised inside a contract action are queued | §0 (v2 → v3) / R2: a host event and the host's write share one call stack, so the guard must already be switched. A queued nested event has not switched it |
| C12 | §6.2: quiescent = Home settled or PassThrough; parked = R11 | R1 (screen off, held result), R4 (Overview) and Hint are neither. §8.1 invariant 6 requires one of the two; the 5 s limit of §6.2 then fires while sitting in overview |
| C13 | §5.5 state `Icons（图标可见，Layered）` | §2.4a Home: `Native` once radius ≤ ε (icons visible at rest) |
| C14 | §8.2 "v1 的 S1–S9" | Not defined in v4 or in any report of `docs/motion-research/` |
| C15 | §5.7: Tip entrance gated by mode "或放进独立图层后不受门控" | §2.4a / §5.5 treat the gate as decided |

No stale M5a/b/c, M8 or "§10 item N" references remain. Appendix A agrees with the body on every number it repeats; C4 and C5 are body-internal.

## 3. Eight situations

| # | Situation | Rows | Outcome | Defined / sensible |
|---|---|---|---|---|
| i | Swipe home from A, tap B mid-flight | R10 → R3 once B's `Open` exists | Away. A's centre retargets by `animTo` (§5.1), size follows HomeScale; after the hand-over the residual becomes a decaying offset (§5.2) | Defined, sensible. Open: does a `Pending` Open (only `LaunchRequested`) count as "未到位" for R3? If yes, an aborted launch zooms out and back |
| ii | Reverse on A's own icon | R10 → R3 | Same record becomes `Open`, Away | Defined while the close contract is open. After contract end (app alpha 0, icon tail alive) the tap is a fresh launch: a second window part for the same task id, start state against the shared icon layer unstated (defect 8) |
| iii | Release to recents after a pause | R6 (Switcher) → R4 (Overview) | Icons out ≤ 100 ms, `Behind`, cards in; then host values | Alpha defined. Blur not: `Behind` → `Native` with cards visible meets no switch condition, so the only rule is the forced dip to ε (a blur flash on the main path) or a 300 ms wait; radius "满" → "宿主" has no continuity rule and "宿主" is undefined (defect 3) |
| iv | Verdict jitter recents ↔ home | R6 ↔ R7 | Three-state machine, input hysteresis, Empty ≤ 150 ms | Defined, bounded. C6 and C7 apply |
| v | Recents key from an app, dismiss the last card | R7 (no verdict input set) → R4 in the same pass; then R12 | Jump to Overview under cover; then Home with the zoom-in | First half defined if `onGestureStarted` and `setEndTarget` share a pass (not stated). Second half: Home wants `Layered` while radius > ε coming from `Native`, then `Native` at ε: two switches or a forced one mid-fade. The `Gesture` → `Unmanaged` record of the live tile has no end, so "没有记录" never holds (defect 2) |
| vi | Drawer 200 ms after a close starts | R10 → R9 → R2 | PassThrough; icon claim ends at once; forced blur switch ≤ 120 ms | Defined. HomeScale hand-over exceeds its budget (C5). Whether the icon layer is dropped with the claim while the window still flies is not stated (double-drawn icon or a flight to nothing) |
| vii | Notification launch, then swipe home | R3 by a synthesized event, then R7 → R10 | Away, jump to Peek, Home | The synthesized event has no name, source or row in §2.2, and `Unmanaged(正在打开)` has no end, so R3 outranks R6 / R7 for the whole swipe (defect 2). A close without a slot has no visual end (§5.1: "图标部分交接完成") |
| viii | Screen off mid-flight, unlock to the app | R1, then R12 (C1) | Records jump to end, held result jumps; after unlock Home, not parked | Invisible either way. State is neither parked nor quiescent during R1 (C12), and after unlock it is quiescent instead of parked (C1) |

## 4. Remaining defects, ranked

1. **Parked is unreachable (C1).** R11 tests a launcher state the host leaves on stop; every launch lands on R12, becomes quiescent and is reconciled to host truth, which is what §6.2 says v4 removed. Fix: make R11 "covered (the note's definition), B = None, no records" for any A, and say that A is normally NORMAL there.
2. **`Unmanaged` has no birth for callback-less launches and no end.** It pins R3 over the gesture rows and blocks "没有记录". Fix: name the synthesized event and its source in §2.2, and end `Unmanaged` at covered, `RecentsFinishCommitted`, or launcher stop, whichever comes first.
3. **Blur across the owned / host boundary.** Switcher → Overview and Overview → Home are main paths with no usable switch rule, and "宿主" radius is undefined because stock gates blur off (`q9.a.c()`) while §9 keeps unnamed drawer hooks. Fix: list the host blur-gate hooks that stay, declare `Behind` → `Native` in overview a no-dip switch (same placement, or the fourth condition), and make Home keep its current mode until radius ≤ ε.
4. **Two inertialization budgets fail by design (C4, C5).** Fix: assert the seam offset against its definition (snapshot V minus stock at attach) instead of 150 px, and raise the HomeScale budget to the full Away–Home span (0.12).
5. **Rest states are incomplete (C12).** Fix: add Overview, Hint and the screen-off hold to the quiescent set (all pass-through or frozen), and define "A 已落定" for transitions that never report an end.
6. **Demotion and configurations are stated three ways (C2, C3).** Fix: replace the wording in §2.1 rule 8, §6.3 and R9 with a reference to §8.3, and add the M2 and M3 configurations as named sub-levels of L2.
7. **Nested events lose the same-stack guarantee (C11).** Fix: a nested event runs state update and guard modes at once; only its contract actions are queued.
8. **Record life after the close contract ends.** A tap on the same icon during the icon tail, and a close with no slot, are undefined. Fix: say the old record's window part is `Ended` at contract end so the task id is free, the new `Open` starts from the shared icon layer's rect and velocity, and a slot-less close ends visually at contract end.
