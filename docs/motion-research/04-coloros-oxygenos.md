# ColorOS / OxygenOS animation system (research agent report, 2026-12-05)

Labels: [V-src] read source/descriptors; [V-decomp] third-party JADX write-up with file:line; [MKT] marketing; [INF] inference.
Best source: github.com/chenpeigen2/AsyncAnimator docs/ (ColorOS 15 com.android.launcher 15.8.24 analysis, 34 vs-oppo reviews).

## Architecture
- [MKT] ColorOS 15 Aurora/Luminous engine = "parallel drawing": a new animation starts while the previous runs, both drawn. ColorOS 16 "seamless architecture", animations return where they came from. No engineering talk/article found.
- [V-decomp] `launcher.anim` HandlerThread prio −19, AnimationHandler.setProvider(SfVsyncFrameCallbackProvider) (OplusExecutors.java:95,169-171). CustomRectFSpringAnim.mStartAsync = true: window spring ticks there and applies SurfaceControl.Transactions directly → window motion independent of a busy main thread. (Trace showed app-vsync phase, not SF.)
- Transaction executors urgent/TaskView/wallpaper (−8/−8/−4).
- MultiAnimatorSet: main-thread animators, async animators, view springs, window spring; ends with slowest.
- Gesture MOVE → SurfaceTransactionApplier.scheduleApply synchronously; release HOME → async RectF spring; others main-thread AnimatorSet. deferStartAnimation: start one frame later with that frame's timestamp (OplusBaseSwipeUpHandler.java:5597-5605).
- SurfaceTransactionApplier.mAsyncAnimStarted: once async owns the leash, late main-thread writes for it are dropped (no back-jump) (:89-94).
- Icons in their own SurfaceControl layer: IconLayerUpdater.updateIconLayer (matrix/crop/alpha per frame); IconSurfaceSession (ColorOS 16/17).
- Recents: StackPagedViewEx, own OverScroller; RemoteAnimFrameRateManager; RecentsBooster.

## Parameters
| Item | Value | Status |
|---|---|---|
| Window spring | CustomRectFSpringAnim: 6 independent springs centerX, rectY, width or height, ratio (aspect), corner radius, alpha (delayed) | V-decomp / V-src |
| Default per axis | stiffness 200, ζ 1.0; per type via setAnimParamByType → setSpringHolderParamByType | V-decomp; stock per-type values unknown |
| AnimType | OPEN_FROM_HOME, REMOTE_CLOSE_TO_HOME(_ASSISTANT), GESTURE_TO_DRAG, SWIPE_TO_HOME(_ASSISTANT), REVERSE_TO_OPEN(_REMOTE) | |
| Integration | androidx SpringForce closed form; raw frame delta; snapped to SF frame interval | V-decomp |
| Rest | position 1px opening, ratio 0.001/0.005, alpha 0.05 | V-decomp |
| Speed setting | stiffness ÷ multiplier² | V-decomp |
| Debounce | canFinishRecent: refuse ≤500ms since last recents finish, ≤300ms since last app start | V-decomp |
| Timeouts | transition finish 1500ms; overview continuation 100ms | V-decomp |
| Time-based continuation | linear from currentFraction, remaining playtime (fallback 400ms) | V-decomp |
| First frame | setCurrentPlayTime(one frame) at start | V-decomp |
| COUI curves | MoveEase (0.3,0,0.1,1); Ease (0.33,0,0.67,1) | V-src |
| COUISpringInterpolator | k = (2π/response)², ζ = 1 − bounce | V-src |

## Interruption
- supportInterruption() gate; AnimationController states NONE, OPEN, REVERSE_OPEN, CLOSE, MULTI_OPEN, MULTI_REVERSE_OPEN, MULTI_CLOSE, WAITING, MULTI_WAITING, …; forbidTouch in open/MULTI_WAITING/REVERSE_OPEN; delayStartActivityIfNeed.
- Window: the 6 springs keep value + velocity; reverseToOpen / updateEndTargetRectF retarget live springs; width↔height axis switch converts velocity; copyNextAnimState predicts next frame in closed form so a new animation starts where the old one will be; requestEnd next frame.
- ColorOS 16/17 AnimationRecord chain [V-src descriptors, behaviour INF]: connectFromPriorAnimIfNeeded, checkCanConnectExistingAnim, isSameAppIcon, tryReuseIconLayerFrom / reuseIconLayerFromLastRecord, provideDirectBreakSpring → each transition starts from the prior record's live spring state and reuses the same icon layer. OplusBaseSwipeUpHandler.TryConnectExistingAnim (gesture over opening app).
- Press: before, an interrupted animation had to end before the next; now both run.

## Transferable
1. Per-axis springs (centerX, top, width, aspect, radius, alpha), ζ 1, retarget in place.
2. Off-main-thread window driver (URGENT_DISPLAY thread, SF vsync), drop main-thread applier writes for owned leash. FloatingIconView / blur stay View-drawn → keep main thread or icon layer (LaunchIconLift).
3. Transition record chain + reuse icon layer.
4. Gesture velocity → spring; start next frame with its timestamp.
5. Debounce/defer windows (300/500ms, 1500ms timeout).
6. Frame rate hint during gestures.
Not transferable: framework-level unified drawing, chip boosting.

## Deformation
Nothing concrete public; visible morph = independent ratio and radius springs + icon layer matrix/crop. Flux home = resizable icons.

## Sources
chenpeigen2/AsyncAnimator; V0idream/DreamGlass docs/DEX_TARGETS.md; AYwlilwYA/What-Color-OS hook/LauncherAnimHook.kt; immorgue/CherryPick-Icons AppWindowTilt.kt; XephiraOS XephiraDialer com/coui/appcompat/animation; lujinxin/NeXtep ColorOsLauncherHook.kt; DoNews 4572235, ifanr 1604245, gamersky 202509/2017693, ithome 0/885/133.
