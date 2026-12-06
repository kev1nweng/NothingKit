# OPlus System Launcher (`com.android.launcher`) — decompiled animation architecture

Research date 2026-12-06. Static analysis only; nothing was installed or executed.
Labels: **[seen]** = read in the decompiled code; **[inferred]** = deduced from names / garbled decompilation / surrounding code.
Paths are relative to `.local-research/coloros/src/sources/` unless they start with `src-showbad/` or `src-bad/`.

## 0. Provenance

| Item | Value |
|---|---|
| APK | `.local-research/coloros/apk/OplusLauncher.apk` (75 004 523 bytes) |
| Package / version | `com.android.launcher`, versionName **15.3.8**, versionCode 150030008, compile/target SDK 35, min SDK 30 |
| Build flavor | `OplusLauncher_RealmePallExportAallRelease` (Kotlin module name in metadata): the shared OPlus launcher code base, realme export flavor |
| APK sha256 | `6a810532efb6923c51e87a0553cf1d6dc36e04b881270a08611ab6549bb79176` |
| Signature | APK Signature Scheme v3 verifies (`apksigner verify --print-certs`, build-tools 37.0.0). Signer DN `EMAILADDRESS=oplus@oplus.com, CN=AndroidTeam, OU=OSTeam, O=Oplus, L=DongGuan, ST=GuangDong, C=CN`; cert SHA-256 `fc98dae63ad39626c8c67fbe83f2f06f74932a9cd146b92cecfc6a047a904386`, SHA-1 `57152bdfba78f435fa884585fdf2859684ba0316` |
| Where it was inside the firmware | `system_ext` partition, `/priv-app/OplusLauncher/OplusLauncher.apk` |
| Firmware | Official full OTA, realme GT 6T (India), realme UI 6.0 = ColorOS 15 base, build 15.0.0.310; `ro.system_ext.build.fingerprint=oplus/ossi/ossi:15/AP3A.240617.008/1731078606509:user/release-keys`, built 2024-11-08 |
| Source URL (official OPPO CDN, Aliyun OSS, `allawnofs.com`) | `https://gauss-otacostmanual-eu.allawnofs.com/remove-656d7325b1aa5b6845ebebd22cd8864f/component-ota/24/11/25/659871b7fd394899bcf99b057fdf5006.zip` (7 479 198 054 bytes, `Last-Modified: 2024-11-25`). Link found in the public link table `github.com/NeFeroN/Realme-GT6T-Neo-6SE` README |
| What was downloaded | Not the whole 7.5 GB zip. HTTP range requests fetched the zip directory, the `payload.bin` manifest, and only the `system_ext` partition's operations (≈ 805 MB compressed → 1 088 643 072-byte erofs image). Every operation's `data_sha256_hash` and the partition's `new_partition_info.hash` from the payload manifest matched. The image was deleted after extracting the APK |
| Tools | own Python range reader + `payload_dumper` 0.3.0's protobuf (PyPI, scratch venv); `erofs-utils` 1.9.4 (Homebrew, newly installed: `dump.erofs`, `fsck.erofs --extract`); `jadx` |
| Decompiled trees | `.local-research/coloros/src` (`jadx --no-res -j 8`, 17 169 files, 37 errors); `.local-research/coloros/src-showbad` (same plus `--show-bad-code`: needed because the most important methods — `startAppLaunchWindowAnim`, `startAppCloseWindowAnim`, `createAppToHomeAnimation`, `calculateEndTarget`, `applyScrollAndTransform`, `updateIconLayer` — fail normal decompilation and only appear there, with partly garbled control flow); `src-bad/` holds three single-class re-decompilations |

Limits of this sample:

- **ColorOS 16 / OxygenOS 16 were not obtained.** Their OTA links are dynamic (expire minutes after the update server issues them to a device); getting one means imitating a phone against OPPO's update API, which was out of bounds. APKMirror lists "OnePlus System Launcher" 16.x for this package but returns HTTP 403 to automated fetches; no workaround was attempted.
- 15.3.8 is **older than the 15.8.24** build the `chenpeigen2/AsyncAnimator` notes (source of doc 04) describe, and it is the realme flavor. Class names are unobfuscated, so differences are easy to see: several names quoted in 04 do not exist here (section 8).
- To go newer within the same rules: `android.googleapis.com/packages/ota-api/...` links for North-American OnePlus models, if a static one for OxygenOS 16 can be found, would work with the same range-extraction (`system_ext` only, < 1 GB).

## 1. Window driver: `CustomRectFSpringAnim`

File `com/android/quickstep/util/animation/CustomRectFSpringAnim.java` (Kotlin, 720 source lines).

**Six springs, one frame callback** [seen]. Each is a `SpringHolder` (value, velocity, min/max, start delay) wrapping a `SpringForce`; all six live in one `MultiDynamicAnimation`:

| Holder key | Animates | Notes |
|---|---|---|
| `centerX` | rect centre x | |
| `rectY` | tracked y: top / centre / bottom per `mTracking` (0 / 1 / 2, from `RectTransformHelper.getTracking(screenHeight, iconRect)`) | |
| `width` | rect width | clamped to `mMinWidth` (swipe home: 0.3 × target width) |
| `radio` | aspect ratio height / width | optional clamp between start and end (`mLimitRadioFlag`) |
| `radius` | corner radius | |
| `alpha` | `mAlphaPair.x → .y` | has a start delay |

The rect is rebuilt each frame from centre x, tracked y, width and ratio (`calculateFrameRectF`). Progress reported to listeners is `getProgress(width, startWidth, targetWidth)` — **progress is defined by the width spring**. There is no width ↔ height axis switch in this version.

**Integration** [seen]. `SpringForce` (`.../animation/SpringForce.java`) is a private copy of androidx's: closed-form over-/critically-/under-damped solutions evaluated per frame from the current (value, velocity) with the frame's delta. `MultiDynamicAnimation.doAnimationFrame(frameTime)` uses the **raw** delta `frameTime − mLastFrameTime`; the first callback only stamps the time and notifies listeners with the start values (one still frame, as in androidx). A retarget set as `mPendingPosition` is applied half-way through the frame (two half steps). The "snap delta to the SurfaceFlinger frame interval" logic exists only in the *view* spring fork (`DynamicAnimation.doAnimationFrame`: a delta within 1.5 intervals becomes exactly one interval), not in the window driver.

**Rest thresholds** [seen]. `valueThreshold = minVisibleChange × 0.75`, `velocityThreshold = valueThreshold × 62.5`; a spring rests when both are met, then snaps to the final value. The set ends when all six rest (or an end / cancel request is consumed on the next frame).

| Spring | minVisibleChange default | For `OPEN_FROM_HOME` (`updateMinVisibleChange(true)`) |
|---|---|---|
| centerX, rectY, width | 0.1 px | 1.0 px |
| radio | 0.005 (0.001 on unfolded foldables) | 0.001 |
| radius | 1.0 | 1.0 |
| alpha | 0.05 | 0.05 |

**Thread and vsync** [seen]. `start()` picks `OplusExecutors.ANIM_EXECUTOR` when `mStartAsync`, else the main executor. `ANIM_EXECUTOR` is the `HandlerThread` **`launcher.anim`, priority −19**, whose init runnable calls `AnimationHandler.getInstance().setProvider(new SfVsyncFrameCallbackProvider())` and registers the thread as a "UX thread" with `LauncherBooster` (`com/oplus/basecommon/thread/OplusExecutors.java`). `MultiDynamicAnimation` registers itself with `android.animation.AnimationHandler` (thread-local), so on that thread it ticks on SurfaceFlinger-vsync Choreographer callbacks. Other threads there: `UrgentTransactionHelper` −8, `TaskViewTransactionHelper` −8, `WallpaperTransactionHelper` −4, `onlineUXThread` −19.

Async is **not unconditional**: the flag passed to the constructor is `IconSurfaceManager.isViewSupportAsync(iconView)` for launches and `homeAnimationFactory.isViewSupportAsync()` for swipe home [seen, `src-showbad/.../OplusLauncherAppTransitionHelper.java`, `OplusBaseSwipeUpHandler.createAppToHomeAnimation`]. The async path exists only when the icon can be put in its own surface (section 3); otherwise the same class runs on the main thread with a `FloatingIconView`. The spring that takes over an opening app for a gesture (`GESTURE_TO_DRAG`) is forced to the main thread (`setAsyncStart(false)`).

**How a frame reaches the screen** [seen]. Every update listener builds one `SurfaceTransaction` (from a ring of 10, `CreateTransactionHelper`) carrying the window leash (matrix, crop, corner radius, alpha) **and the icon layer** (matrix, crop, alpha, corner radius), then `RectTransformHelper.applySurfaceParams` ends with:

- applier `null` (async path): `transaction.setFrameTimelineVsync(Choreographer.getSfInstance().getVsyncId()); transaction.apply()` — applied directly from the anim thread, tagged with the SF vsync id;
- applier set (main-thread path): `SurfaceTransactionApplier.scheduleApply` → `ViewRootImpl.registerRtFrameCallback` + `view.invalidate()` → `mergeWithNextTransaction(t, frame)`: synchronised with the launcher window's next drawn frame.

Listener callbacks (`AsyncAnimCallbacks`) are posted to the main thread (`Utilities.postAsyncCallback`); `onAnimActualEnd` is a separate "really finished" callback used by `MultiAnimatorSet`.

**Parameters** [seen, `.../animation/SpringAnimConstants.java`, `AnimParamProvider.java`]. Constructor default for every axis: stiffness 200, damping ratio 1.0. `MultiAnimatorSet.play(rectAnim)` calls `setAnimParamByType`, which loads the table below. Two columns = `AppLaunchAnimSpeedHandler.sSpeedLevel` 0 | 1 (default 1; 0 when "humming" is enabled or the device is animation level B/B+, or from the secure setting). Format: stiffness / damping ratio.

| AnimType | centerX | rectY | width | ratio | radius | alpha | alpha delay ms |
|---|---|---|---|---|---|---|---|
| `OPEN_FROM_HOME`, `REVERSE_TO_OPEN` | 400/1.04 \| 400/1.12 | same | 400/1.04 \| 370/1.12 | 400/1.04 \| 400/1.12 | 400/1.0 | 1000/1.0 | 20 \| 50 |
| `REMOTE_CLOSE_TO_HOME` | 250/0.86 \| 160/0.86 | same | same | same | 400/1.0 | 1000/1.0 | 20 \| 85 |
| `REMOTE_CLOSE_TO_HOME_ASSISTANT` | 250/0.86 | same | same | same | 400/1.0 | 1000/1.0 | 20 \| 85 |
| `SWIPE_TO_HOME` | 200/0.85 \| 132/0.85 | same | 200/0.85 \| 132/0.88 | 200/0.85 \| 132/0.85 | 400/1.0 | 1000/1.0 | 20 \| 80 |
| `SWIPE_TO_HOME_ASSISTANT` | 200/0.85 | same | same | same | 400/1.0 | 1000/1.0 | 20 \| 80 |
| `GESTURE_TO_DRAG` | 400/1.0 | same | same | same | 400/1.0 | 400/1.0 | – |

Large screens use `LargeScreenAnimParamProvider` / `LargeScreenAnimConstants` (not transcribed). Observations: opening is slightly **over**damped (1.04–1.12, no overshoot past full screen), closing is **under**damped (0.85–0.86, a small overshoot at the icon), corner radius and alpha run on their own faster critically damped springs.

Stiffness scaling (`getRateStiffness`) [seen]: `stiffness / durationScale²` with the system `animator_duration_scale`; `(0.5·scale)²` instead for the "home gesture light animation" profile; another ×0.36 on the divisor in "evaluation" scenes; not applied to `GESTURE_TO_DRAG`.

The window's **alpha is not the alpha spring** for normal icons: `RectTransformHelper.calculateWindowAlpha` maps size progress through a window (`THRESHOLD_RANGE_GRADIENT`: opening 0.2 → 0.5, closing 0.3 → 0.6); the alpha spring is used for widgets and fallbacks.

## 2. Interruption model

### 2.1 State machine: `AnimationController`

File `com/oplus/quickstep/utils/AnimationController.java`, reached through the singleton `OplusAnimManager.getAnimController()`. It exists only when `supportInterruption()` = not "light animation" profile **and** `ENABLE_SHELL_TRANSITIONS` **and** `isSupportBlockableAnimation()`; otherwise a no-op `DefaultAnimationController` is used [seen].

States (enum `AnimationState`): `NONE, OPEN, REVERSE_OPEN, CLOSE, MULTI_OPEN, MULTI_REVERSE_OPEN, MULTI_CLOSE, WAITING, MULTI_WAITING, UNKNOWN`. It keeps two lists: running launch factories (`mAppLaunchAnims`) and running to-home springs (`mRecentsAnims`). All transitions [seen]:

| Event | From → to |
|---|---|
| launch animation starts (`appLaunchAnimStartOrEnd(false…)`) | `NONE → OPEN`; `CLOSE`, `MULTI_CLOSE → MULTI_OPEN`; anything else `→ UNKNOWN` (logged as an error) |
| last launch animation ends, a gesture is in progress (`mOnceGestureProcessing`) | `OPEN → WAITING`; `MULTI_OPEN → MULTI_WAITING` |
| last launch animation ends, no gesture | `checkAllAnimationFinished()` → `reset()` → `NONE` once both lists are empty |
| to-home spring added (`addRecentsAnim`) | `OPEN`, `NONE`, `REVERSE_OPEN`, `WAITING → CLOSE`; `MULTI_OPEN`, `MULTI_WAITING`, `MULTI_REVERSE_OPEN → MULTI_CLOSE`; `CLOSE`, `MULTI_CLOSE → UNKNOWN` |
| `reverseToOpen` on a to-home spring (`revertRecentsAnimation`) | `CLOSE → REVERSE_OPEN`; `MULTI_CLOSE → MULTI_REVERSE_OPEN`; else `UNKNOWN` |
| everything finished / `reset()` | `→ NONE` |

So the machine is a *bookkeeping* of what overlaps ("single" vs "MULTI" = an open and a close alive at once), not a table of permitted transitions: an unexpected event does not get refused, it lands in `UNKNOWN`.

Touch and launch gating [seen]:

- `forbidTouch()` = `mOpenWindowAnimRunning` (set when a launch animation starts; cleared when it ends or by a **600 ms** message, `RELEASE_TOUCH_DELAY`) **or** state `MULTI_WAITING` **or** `REVERSE_OPEN` **or** a deferred `startActivityRunnable` is pending. Consumers: `OplusDragLayer.onInterceptTouchEvent` / `canFindActiveController` (workspace touches are swallowed).
- `delayStartActivityIfNeed(context, intent, call, runnable)` (called from `Launcher.startActivitySafely` and other launch entry points): parks the launch in `startActivityRunnable` while a gesture's transition is between "animation ended" and "Shell finished" (`mIsBetweenTransitionEndAndFinish`), or while a landscape / split-screen gesture is exiting. The parked launch runs from a `TaskStateHelper` listener (`ON_TRANSITION_FINISH`, `ON_LAND_SCAPE_SCENE_EXIT`) with timeouts **1500 ms** (portrait / split) and **2500 ms** (landscape exit).
- `forbidSwipeUp`: set while a landscape app is opening from a portrait home.

### 2.2 Sequencing and debounce: `AnimationSeqHelper`

File `com/oplus/quickstep/utils/AnimationSeqHelper.java` [seen]:

- `canFinishRecent()` is false within **500 ms** of the last recents-finish (`AnimSeqTimeStamp.getTimeGapToLastRecentFinishTime()`); `delayFinishRecents(r)` then posts `r` for the remaining time instead of running it. `AnimationController.canFinishRecentsAnim` additionally requires no launch animation alive and the animation id to match.
- `canInterceptGesture()` is false within **300 ms** of the last app start. `OplusBaseTouchInteractionService.onInputEvent` then **queues** the gesture's `MotionEvent`s in `mPendingInput` and replays them once allowed (dropped if UP/CANCEL arrives first). This is a deferral of the gesture, not of finishing recents.
- Every `startActivity` and every recents finish get a monotonically increasing sequence id (`interrupt.transition.startActivity.seqId` in the ActivityOptions bundle; `getNextFinishSeqId`), so the system side can order a launch against a recents finish.

### 2.3 Retargeting a live spring

Three mechanisms on `CustomRectFSpringAnim`, all executed on the spring's own thread [seen]:

- **`updateEndTargetRectF(rect, radius)`**: sets the final position of centerX / rectY / width (and radius unless −1). Velocity untouched. Callers: (a) `OplusBaseSwipeUpHandler.applyScrollAndTransform` every drag frame while a "break open" spring runs (section 5); (b) `OplusLauncherSwipeHandlerV2Impl$createHomeAnimationFactory$3.updateTargetRectIfNeed`: re-reads the live icon bounds (`mapIconBoundsToDragLayer`) so a closing window follows an icon that is still moving.
- **`reverseToOpen(targetRect, radius, afterReverse)`**: in place — start rect := current rect, new target, alpha pair `(current, 1)`, params switched to `REVERSE_TO_OPEN` (= the open table), final positions rewritten; springs keep their value and velocity. Tells the controller (`revertRecentsAnimation`). Only caller: `tryReverseRecentAnim` in the home animation factory — a tap on the floating icon of the app that is being swiped home.
- **`copyNextAnimState(newTarget, newEndAlpha)`**: builds a *new* `CustomRectFSpringAnim` whose start values are each holder's **predicted next-frame value** (`SpringHolder.getNextFrameValue(singleFrameMs)`, closed form, one refresh interval ahead) and whose start velocities are the old holders' current velocities (`inheritVelocity`); tracking mode and async flag are copied. The old spring is cancelled, which takes effect on *its* next frame (`requestEnd(true)`), so old and new overlap by design for one frame with the new one already one frame ahead.

### 2.4 Record chain: `AnimationRecord`

File `com/android/quickstep/util/animation/AnimationRecord.java`. One record per transition: animation id (0…10000, wrapping), task id, icon view id, cell position, component, item type, the `MultiAnimatorSet`, the `IconSurfaceHolder`, crop orientation. `QuickstepTransitionManager` keeps the latest open / close / recent(to-home) records; the swipe handler keeps `mBreakOpenAnimRecord` and `mAppToHomeAnimRecord`. (`AnimConnectManager` holds three static records but only has setters in this build.)

`tryConnectExistingAnim(existing, newTarget, newEndAlpha)` [seen]:

1. No running window spring in `existing` → `null` (start fresh).
2. Allowed if either side is `GESTURE_TO_DRAG`, or an open is being interrupted by a swipe home, or **`isSameAppIcon`** (same task id — or same view id for grouped cards — plus same view id, same cell x/y, same component, same big-folder flag). Otherwise: cancel the old set except its view springs and return `null`.
3. If `canReuseIconLayer` (same icon, old layer not released, same location type): mark the old record `mIconLayerReusing`, take over its `IconSurfaceHolder`, call `reuseIconSurface()`, and remove the old floating icon's end listener from the old spring so the old animation's end does not hide the layer.
4. `copyNextAnimState(...)`, cancel the old set (`cancelAllAnimExceptSpringAnim()` = `cancel(TYPE_ANIMATOR_SET | TYPE_RECTF_SPRING_ANIM)`: the home-content view springs are deliberately left running and simply dropped from the old set's bookkeeping), inherit the crop orientation.

Call sites [seen]: launch (`startAppLaunchWindowAnim`, against the close record), remote close (`startAppCloseWindowAnim`, against the open record), swipe home (`createAppToHomeAnimation`, against `getLastRunningAnimRecord(true)` = break-open record, else a reversed to-home, else the open record), and gesture start over an opening app (`createBreakAppOpenAnim`).

`releaseIconLayerIfNeeded(animationId)` only releases when the record's layer is not being reused and the id matches — every end callback carries the animation id, and stale ends are ignored (`OplusAnimManager.matchAnimationId`). `LauncherContentAnimManager.resetViewState` uses the same id check before restoring workspace alpha / scale / blur.

### 2.5 Remote "break" hand-over

Launch and remote-close animations pass a `RemoteAnimationTargetCompat.BreakParam` to the system (`LauncherAnimationRunner.AnimationResult.getBreakParam()`): `CustomRectFSpringAnim.initFirstFrameForBreakScene` pre-computes the first frame (position, scale, radius, alpha, crop) and `updateBreakParam`s it, `applySurfaceParams` goes through `target.updateSurfaceAsync(...)` with the break param, and `breakParam.remoteFinish` / `noNeedInterrupt` flags gate the icon layer. `AppOpenAnimMergeHelper` / `MultiAppAnimMergeHelper` merge a new recents animation with a still-running open remote. [seen that it exists; the system-side half is in the framework and was not available] This is the part that depends on OPlus's modified Shell and is not portable.

## 3. Icon layer

Files `com/android/launcher3/anim/iconsurfacemanager/{IconSurfaceManager,IconSurfaceHolder,IconSurfaceProvider,SurfaceControlHolder}.java`, `com/android/quickstep/util/animation/IconLayerUpdater.java` (`updateIconLayer` readable in `src-bad/IconLayerUpdater.java`). `IconSurfaceSession` does not exist in this version.

- **What it is** [seen, `IconSurfaceManager.transferViewToSurface`]: a `SurfaceControl` created through a `SurfaceSession` (pooled by `IconSurfaceProvider`, reuse optional), parented to a dedicated `SurfaceView` in the launcher (`Launcher.getFloatingIconSurfaceContainerView()`), falling back to the launcher window's own surface. The icon is drawn **once**: `surface.lockHardwareCanvas()` (wide-gamut variant if supported), clear, `View.DragShadowBuilder(view).onDrawShadow(canvas)`, `unlockCanvasAndPost`. After that it is a static buffer; the animation only moves the layer.
- **Per frame** [seen, `IconLayerUpdater.updateIconLayer`]: in the *same* `SurfaceTransaction` as the window: `setAlpha`, `setMatrix` (scale from rect width or height over the layer size, translate to the rect plus the workspace scroll offset), `setWindowCrop` (the crop follows the animated aspect ratio), `setCornerRadius(…, radiusWeight)`; `setShow()` on the first frame, after which the *original* icon view is hidden on the main thread (`onIconLayerShowed → hideOriginalIcon`) — hide-after-show order, not before.
- **Alpha** is binary [seen, `getIconAlpha`]: 1 while the window is not fully opaque, 0 once `windowAlpha` reaches 1 (for opening, also 0 once the remote break finished and window alpha > 0.15). The cross-fade is carried by the *window's* alpha ramp over the icon, not by fading the icon.
- **Lifecycle bookkeeping** [seen]: at most two surfaces, `currentFloatingIconSurface` and `lastFloatingIconSurface`, keyed by icon view id; `viewIdAnimMap` remembers per icon whether an open (+1) or close (−1) is running; an end for direction *d* releases only if the map still says *d* (`tryReleaseLastIconSurface`, `canSetIconVisibleOnAnimationEnd`). For closes, the layer is reparented into the container on the first frame with alpha > 0 (`needReparent`).
- **Hand-over to the static icon at the end of a close** [seen, `IconSurfaceHolder.endWindowAnim` → `IconSurfaceManager.releaseIconSurface(view, isOpen=false…)` → `hideOrRemoveIconSurfaceInNextFrame`]: on the main thread, in one go, (1) the real icon view is made visible (`resetIconToVisible`), and (2) a transaction `setHide().reparent(null)` (or `remove`) for the layer is given to `SurfaceTransactionApplier(view).scheduleApply`, i.e. merged into **the launcher window's next frame** (`mergeWithNextTransaction`) — the very frame that first draws the icon view. The release bookkeeping runs later from `addOnSafeToReleaseCallback`. So the layer disappears in the same SurfaceFlinger transaction in which the view appears: no empty frame, and no double-draw frame other than identical pixels.
- At the end of an **open** the layer is under an opaque window, so it is released directly (`releaseIconSurface(sc)`), and the icon view is made visible again only if no opposite animation took the icon over.
- Special cases [seen]: the layer is hidden and the real icon shown when the workspace scrolls so far that the icon leaves the screen (`hideIcoLayerByWpTransitionIfNeeded`); when the icon's view id changes mid-flight (layout changed) a 350 ms "blockable" alpha fade of the layer runs and then the original icon fades in (`CloseAppFadeInAnimUpdater`).

## 4. Home screen coupling

`com/oplus/quickstep/anim/LauncherContentAnimManager.java` (`startLauncherContentAnim(multiAnimatorSet, isOpen, fromAllApps)`), `AbsLauncherContentAnim`, `WorkspaceContentAnim`, `DragLayerContentAnim`; depth in `com/android/launcher3/uioverrides/states/OplusDepthController.java`.

- **What moves** [seen]: either the whole `DragLayer` or `Workspace` + page indicator (choice: `isDragLayerContentAnim`), scale 1 ↔ **0.9** and alpha 1 ↔ 0, each a per-view spring obtained from the view's own `getSpringAnimImp().scaleTo(true, from, to, stiffness, damping)` / `alphaTo(...)`; the alpha start value is the view's *current* alpha. Plus `DepthController.getDepthSpringAnimImp().depthTo(...)` (blur) and `.iconBlurTo(...)`, plus `startWallpaperAnimation(isOpen, APP_LAUNCHER | APP_EXIT)` for the wallpaper zoom (skipped when already at target). The animated view is put on a hardware layer for the duration.
- **Parameters** [seen]: `CONTENT_VIEW_PARAM` — launch 300/1.0; remote close and swipe home 300/1.0 | 200/1.0 (speed level 0 | 1). Different from the window's springs: the home screen does **not** share the window's curve.
- **Synchronisation** [seen]: these are *view* springs (`DynamicAnimation` fork on `android.animation.AnimationHandler`, i.e. the **main thread**), started in the same `MultiAnimatorSet.start()` call as the window spring and nothing more: not the same thread and not the same transaction as an async window. `MultiAnimatorSet` (AnimatorSet + view springs + rect spring) only unifies start, cancel masks and "ended when all three ended".
- **Swipe home is coupled differently** [seen, `OplusBaseSwipeUpHandler$createAppToHomeAnimation$4.onUpdate`]: the window spring's update listener calls `homeAnim.setPlayFraction(progress)` on the `AnimatorPlaybackController` returned by `homeAnimationFactory.createActivityAnimationToHome()` with `progress = getProgress(currentWindowWidth, fullScreenWidth, targetWidth)`, then posts a main-thread runnable per frame. Here the home content is **slaved to the window's width progress** (and that call is made from whichever thread the spring runs on).
- **Gesture start** [seen]: the DragLayer is faded out by a 200 ms linear `ObjectAnimator` (`startHideDragLayerOnGestureStart`), a separate 300 ms linear blur animator runs (`createAndStartDepthBlurAnim`); both have explicit cancel hooks called from the release path (`cancelHideDragLayer`, `cancelDepthBlurAnim`).
- **No single state object.** Evidence of several writers for one property [seen]: DragLayer alpha is written by the content springs, the gesture-start fade animator, `resetViewState`, `LauncherState.getDragLayerScaleAndAlpha` applied directly, and `hideDragLayer()` in the swipe handler; `IconLayerUpdater` *reads* DragLayer alpha to copy it to the icon layer when a to-home and a to-recents run together. Arbitration is ad hoc: per-view spring objects that are retargeted from the current value, explicit cancels, the animation-id check in `resetViewState`, `AvoidUpdateDuringAnimUtil`, and a delayed (500 ms) `RESET_VIEWS` in `RemoteAnimInterrupter`.

## 5. Gesture

`com/oplus/quickstep/gesture/OplusBaseSwipeUpHandler.java` (6091 lines; garbled methods in `src-showbad`), `com/android/quickstep/OplusLauncherSwipeHandlerV2Impl*.java`, `com/android/quickstep/util/SurfaceTransactionApplier.java`.

- **Drag phase** [seen, `applyScrollAndTransform`]: normally `taskViewSimulator.apply(transformParams)` → `SurfaceTransactionApplier.scheduleApply` (synchronised with the launcher window's frame, AOSP behaviour).
- **Gesture over an opening app** [seen, `createBreakAppOpenAnim` + `applyScrollAndTransform`]: a `GESTURE_TO_DRAG` spring (400/1.0 on every axis, main thread, same applier as the gesture) is created from the open animation via `tryConnectExistingAnim` (next-frame state + inherited velocities). While it runs, the gesture **does not write the window**: each drag frame computes the rect the finger wants (`taskViewSimulator.getCurrentApplyRect()`, mapped by `mAppToHomeWindowMapping`) and passes it to `spring.updateEndTargetRectF(rect, cornerRadius)`; the spring's own listener applies the surface and records the applied matrix / crop (`getActualMatrixBeforeGestureEnd`). When the spring comes to rest, direct `taskViewSimulator.apply` resumes. One writer at a time, and the hand-over point is "the spring caught the finger".
- **Release to home** [seen, `createAppToHomeAnimation`]: start rect = the window's current rect (or the connected spring's next-frame state); target = icon rect; then velocity injection, in px/ms, each clamped:

  | Axis | Value | Cap |
  |---|---|---|
  | x | 0.5 × finger vx | 13 |
  | y | (0.8 \| 0.5) × finger vy | 13.5 |
  | width | (1.0 \| 1.3) × the y velocity above | 18 |
  | ratio | width velocity mapped proportionally to the ratio's travel (`mapRatioVelocity`) | 19.5 |
  | radius | 0 | |

  If |vy| ≥ 6 px/ms and a "wrapper" velocity (set elsewhere in the handler, upward) exists, it replaces the finger's. `setMinWidth(0.3 × target width)`. The spring is async when the icon supports a layer; then `applier.setAsyncAnimStarted(true)`, and `SurfaceTransactionApplier` **drops** (with an error log) any later transaction flagged `isFromTaskViewSimulator` until the spring's end callbacks reset the flag — late main-thread drag frames cannot pull the window back.
- **First frame** [seen]: `deferStartAnimation` = `Choreographer.postFrameCallback` → post to the main handler → `animateToProgressInternal`. Used when the launcher was already visible but has not drawn its first frame of this gesture, or when the transition comes from the recents key; if the launcher has not drawn at all the start waits for `STATE_LAUNCHER_DRAWN`. The callback's frame time is not used. The window spring itself draws its start values on its first callback (a still frame) and integrates from the second.
- **Verdict** [seen, `calculateEndTarget`, garbled control flow; constants exact]: AOSP's structure with OPlus inputs:
  - reached-overview threshold: `currentShift ≥ 0.14` (`OPLUS_MIN_PROGRESS_FOR_OVERVIEW`);
  - `isUpInGoHomeRegion(upPos)`: the finger-up position must lie in a "go home" screen region for HOME, otherwise a sideways move is a task switch;
  - paused motion (`mIsMotionPaused`, AOSP `MotionPauseDetector`) → RECENTS, unless RecentsView's tilt-angle test (`isAllowGoingToRecentByTiltAngle` / `isAllowGoingToNewTaskByTiltAngle`, with a "loose" threshold mode) says the path was too diagonal; a paused sideways release needs `currentShift ≥ 0.7` (portrait) / `0.4` (landscape) to count as RECENTS, else LAST_TASK;
  - a fling compares `|vx|` with `quickstep_fling_threshold_speed` and with the end velocity for NEW_TASK vs HOME;
  - three-finger gestures never go HOME; overview disabled maps RECENTS to LAST_TASK.

  No time-based hysteresis or debounce of the verdict was found. Flip-flop is avoided structurally: the verdict is computed **once, at release**; during the drag only the pause detector (which has its own internal timing) changes what is shown. The debounce that exists is on *sequencing* (the 300 / 500 / 600 / 1500 ms windows of section 2), not on thresholds.
- **Other targets** [seen]: RECENTS / LAST_TASK / NEW_TASK go to AOSP's `super.animateToProgress` (duration + interpolator on `mCurrentShift`, main thread); for non-HOME targets any icon surface is force-released first.

## 6. Recents entry / exit

- The to-home spring is the only "recents animation" the state machine tracks: `AnimationController.addRecentsAnim(spring, recentsController, targets)` puts it in `mRecentsAnims`; its end listener removes the other task targets, and finishes the recents controller through `AnimationSeqHelper.delayFinishRecents` (500 ms rule) only if no launch animation is alive [seen].
- Entering overview (release to RECENTS, recents key) is outside `CustomRectFSpringAnim`: AOSP `mCurrentShift` animation plus OPlus view animations in `com/oplus/quickstep/utils/RecentsViewAnimUtil.java` (adjacent-task offsets and alpha, header alpha 100 ms, launch-from-recents delay 100 ms, task launch delay 80 ms) and `com/android/quickstep/views/OplusRecentsViewImpl.java`. The state machine only *observes* it: `LauncherContentAnimManager.isOverviewShowing()` blocks content resets, `RecentsViewAnimUtil.isAppToHomeSwipeToRecentTogetherRunning()` lets a to-home and a to-recents overlap, `startLauncherContentAnim` cancels a running gesture-to-recents animation when a launch starts [seen].
- `com/oplus/quickstep/utils/SwipeUpSpringAnim.java` holds a second spring set (translation x 400/1.0 | 220/1.0, y 450/1.0 | 220/1.0, scale 450/1.0 | 190/1.0, blur 508.98/0.969 | 110/1.0, drag scale 508.98/0.969 | 80/1.0, capsule 550–450/1.0), used by `com/android/quickstep/util/OplusRectFSpringAnim.java` for the non-icon destinations (assistant screen, split, capsule, bracket space) [constants seen; usage not traced further].
- `StackPagedViewEx` and `RemoteAnimFrameRateManager` do not exist in this build; `RecentsBooster` does. Frame-rate handling seen here is `RefreshRateTracker.getSingleFrameMs` (for next-frame prediction) and `VRRServiceHelper.notifyLauncherEvent()` at swipe-home start.

## 7. Coordinators and sources of truth

| Object | Responsibility | Is it a single source of truth? |
|---|---|---|
| `OplusAnimManager` (singleton) | owns `AnimationController`, `AnimationSeqHelper`, `AppOpenAnimMergeHelper`, `MultiAppAnimMergeHelper`, `InterceptKeyEventHelper`; `supportInterruption()`; `matchAnimationId` | registry, no state of its own |
| `AnimationController` | which launch / to-home animations are alive; touch and launch gating; finish callbacks | yes for "what overlaps"; it does not own any visual value |
| `AnimationRecord` (+ `QuickstepTransitionManager` getters, `mBreakOpenAnimRecord`, `mAppToHomeAnimRecord`) | identity of one transition; link to its spring set and icon layer | yes for "which animation owns this icon / window", by id |
| `CustomRectFSpringAnim` | the window rect, radius, alpha — value **and** velocity | **yes: the only writer of the window while it runs** (enforced by `mAsyncAnimStarted` dropping and by the gesture feeding targets instead of writing) |
| `IconSurfaceManager` | current / last icon surface, per-icon running direction | yes for the icon layer |
| `RemoteAnimInterrupter` (singleton) | opening / closing / swipe progress per task + icon, start progress for an interrupting animation | duplicate bookkeeping next to the records |
| `LauncherContentAnimManager` | home content springs, depth, wallpaper | no: several writers per property (section 4) |

The design has a single writer for the **window** and for the **icon layer**, and a chain of records that hands both over with state. It does **not** have a single writer for home-screen properties, and its state machine has an `UNKNOWN` state plus four timeouts (600 / 1500 / 2500 ms, 500 ms reset) to recover from sequences it did not model.

Side note [inferred]: several names here also appear in Nothing Launcher as described in `CLAUDE.md` — `LauncherContentAnimManager`, `reverseToOpen`, spring holders behind an async rect spring, an icon-surface path, an "app animation controller" with a waiting state. Nothing's launcher appears to carry a port of this OPlus design with the async / icon-surface half switched off.

## 8. Claims in doc 04: verified / refuted / unverifiable

| # | Claim in `04-coloros-oxygenos.md` | Verdict against 15.3.8 |
|---|---|---|
| 1 | `launcher.anim` HandlerThread, priority −19, `AnimationHandler.setProvider(SfVsyncFrameCallbackProvider)` | **Verified** (`OplusExecutors`; line numbers differ) |
| 2 | `mStartAsync = true`: the window spring ticks there and applies transactions directly | **Partly.** Async only when the icon supports a surface layer; then yes, `setFrameTimelineVsync(sf vsync id)` + `apply()` on that thread. Otherwise main thread + `SurfaceTransactionApplier` |
| 3 | Transaction executors urgent / TaskView / wallpaper at −8 / −8 / −4 | **Verified** |
| 4 | `MultiAnimatorSet`: main-thread animators, async animators, view springs, window spring; ends with the slowest | **Verified** (three groups: `AnimatorSet`, view `SpringAnimation`s, rect spring) |
| 5 | Gesture MOVE → `scheduleApply` synchronously; release HOME → async rect spring; others main-thread | **Verified** (with the break-open exception of section 5) |
| 6 | `deferStartAnimation`: start one frame later *with that frame's timestamp* | **Partly refuted.** One frame later, yes; the timestamp is ignored |
| 7 | `SurfaceTransactionApplier.mAsyncAnimStarted` drops late main-thread writes | **Verified**; only transactions flagged `isFromTaskViewSimulator` are dropped |
| 8 | Icon in its own SurfaceControl, `IconLayerUpdater.updateIconLayer` sets matrix / crop / alpha per frame | **Verified** (+ corner radius, same transaction as the window) |
| 9 | `IconSurfaceSession` (ColorOS 16/17) | **Unverifiable** here (absent) |
| 10 | Recents: `StackPagedViewEx`, own OverScroller, `RemoteAnimFrameRateManager`, `RecentsBooster` | Only `RecentsBooster` exists; rest **unverifiable** |
| 11 | Six independent springs: centerX, rectY, width **or height**, ratio, radius, alpha (delayed) | **Verified** except "or height": always width here |
| 12 | Default 200 / ζ 1.0, per type via `setAnimParamByType`; stock values unknown | **Verified**, and the stock values are now known (section 1) |
| 13 | AnimTypes incl. `REVERSE_TO_OPEN_REMOTE` | Seven types here; `REVERSE_TO_OPEN_REMOTE` absent (**unverifiable**) |
| 14 | Integration: androidx `SpringForce` closed form; raw frame delta; snapped to SF frame interval | Closed form (private copy) and raw delta **verified** for the window; the snapping is in the view-spring fork only |
| 15 | Rest: position 1 px opening, ratio 0.001 / 0.005, alpha 0.05 | **Verified** as *minimum visible change*; the actual value threshold is 0.75× that; non-opening position is 0.1 px |
| 16 | Speed setting: stiffness ÷ multiplier² | **Verified** (`animator_duration_scale`); the user "speed level" instead selects a parameter column |
| 17 | `canFinishRecent`: refuse ≤ 500 ms since last recents finish, ≤ 300 ms since last app start | 500 ms **verified** (postpones, does not refuse). The 300 ms rule is `canInterceptGesture`: gesture input is queued |
| 18 | Transition finish timeout 1500 ms | **Verified** (+ 2500 ms landscape, 600 ms touch release) |
| 19 | Overview continuation 100 ms; time-based continuation linear from current fraction, fallback 400 ms; `setCurrentPlayTime(one frame)` at start | **Not found** in the classes read (unverifiable; possibly newer or elsewhere) |
| 20 | COUI curves / `COUISpringInterpolator` | Not examined |
| 21 | `supportInterruption()` gate; states `NONE … MULTI_WAITING`; `delayStartActivityIfNeed` | **Verified** (10 states incl. `UNKNOWN`) |
| 22 | `forbidTouch` in OPEN / MULTI_WAITING / REVERSE_OPEN | **Refined**: open-running flag (≤ 600 ms) / `MULTI_WAITING` / `REVERSE_OPEN` / pending deferred launch |
| 23 | Springs keep value + velocity; `reverseToOpen` / `updateEndTargetRectF` retarget live springs | **Verified** |
| 24 | Width ↔ height axis switch converts velocity | **Refuted for this version** (no such code) |
| 25 | `copyNextAnimState` predicts the next frame in closed form; old animation `requestEnd` next frame | **Verified** |
| 26 | Record chain `connectFromPriorAnimIfNeeded`, `checkCanConnectExistingAnim`, `tryReuseIconLayerFrom`, `reuseIconLayerFromLastRecord`, `provideDirectBreakSpring` | Names **absent**; same behaviour **verified** under `tryConnectExistingAnim`, `canReuseIconLayer`, `isSameAppIcon`, `reuseIconSurface` |
| 27 | `TryConnectExistingAnim` for a gesture over an opening app | **Verified** as `createBreakAppOpenAnim` (`GESTURE_TO_DRAG`) |
| 28 | "Before, an interrupted animation had to end; now both run" | **Verified** in structure: `MULTI_*` states, two icon surfaces, old spring ends one frame after the new one starts |

## 9. What to copy / avoid

Target: one transition state machine + one writer per visual property + one frame loop.

Copy:

1. **Predict-then-inherit hand-over** (`copyNextAnimState`): a new transition starts from the old driver's *next-frame* values with its velocities, the old one is asked to stop on its next frame. Cheap, and it removes the repeated frame at every hand-over.
2. **A running spring is the only writer; the finger becomes its target** (`GESTURE_TO_DRAG` + `updateEndTargetRectF` per drag frame, direct writes resume when the spring rests). This is the cleanest answer found to "gesture interrupts a launch", and to "window chases a moving icon" (`updateTargetRectIfNeed`).
3. **Ownership flag at the applier** (`mAsyncAnimStarted`): once a driver owns a leash, late writes from the previous owner are dropped at the single choke point, and logged.
4. **Transition records with ids; every end / reset callback checks the id** (`matchAnimationId`). Stale completions become no-ops instead of visual resets.
5. **Icon identity test before reuse** (`isSameAppIcon`: task, view id, cell, component) and "reusing" marking so the old animation's end cannot release a layer the new one took.
6. **Icon → view hand-over in one frame**: show the real view and put the layer's hide in a transaction merged with that window frame (`scheduleApply` / `mergeWithNextTransaction`); show the layer first, hide the view after. Matches what `LaunchIconLift` already does with `applyTransactionOnDraw`.
7. **Window and icon layer in one transaction per frame**, built by one listener.
8. **Per-axis springs with separate damping**: opening overdamped (≈ 1.04–1.12, 400), closing underdamped (≈ 0.85, 132–250), corner radius 400/1.0 and alpha 1000/1.0 on their own, alpha start delay 20–85 ms; progress derived from width.
9. **Release velocity with scale factors and caps per axis** (x 0.5, y 0.5–0.8, width from y, hard caps) and a minimum width, instead of the raw finger velocity.
10. **Sequence ids and short deferral windows instead of dropping input**: queue the gesture for ≤ 300 ms after a launch; postpone a recents finish to ≥ 500 ms after the previous; park a launch until the Shell transition finishes (1500 ms cap).
11. Rest thresholds scaled per transition (1 px opening, 0.1 px closing onto an icon).

Avoid:

1. **A state machine that only records.** `UNKNOWN`, `MULTI_*` doubles and four recovery timeouts show a machine that is told what happened after the fact. Ours should own the legal transitions and refuse or queue the rest.
2. **Several writers on home-screen properties** (DragLayer alpha has at least five) arbitrated by cancels, ids and delayed resets. One presenter per property (as `HomeScalePresenter` already does for scale) is the stronger design.
3. **Two coupling models for the same thing**: content springs with their own parameters for launch / remote close, but content slaved to window width progress for swipe home. Pick one; slaving to the single driver's state fits "one frame loop".
4. **Different threads without a shared transaction** for window (anim thread, direct apply) and home content (main thread view properties). Only worth it with the framework's support for unified drawing; without it, keep one loop and one transaction, or accept that only surface-only layers go off-thread.
5. **Parallel bookkeeping** (`RemoteAnimInterrupter` progress, `IconSurfaceManager.viewIdAnimMap`, `AnimationController` lists, records) that must agree. One record should carry it.
6. **Binary icon alpha driven by window alpha thresholds** (0.15, 1.0) scattered in the updater; keep such thresholds in the transition's own curve description.
7. Anything depending on `BreakParam` / `updateSurfaceAsync` / merged remote animations: framework-side, not available to a hook module.
