# AOSP architecture for launcher transitions: what to mirror in the director

Research report, 2026-12-06. Source read: AOSP tag `android-17.0.0_r1` (Launcher3, frameworks/base Shell + STL + Choreographer, frameworks/libs/systemui mechanics + viewcapture, platform_testing/libraries/motion), downloaded as gitiles archives and grepped locally. Line numbers are for that tag.

Legend: **[S]** = seen in source at that tag. **[I]** = inferred from the source read (my conclusion, not a statement in the code). **[K]** = general platform knowledge, not re-read this session.

Caveat that applies to everything in section 1: Nothing's launcher is a fork. `02-nothing-pipeline-map.md` already shows divergences (three-spring `RectFSpringAnim` used for *opening* too, `y8.e` AppAnimationController, `TransitionSmoothHelper`). Every AOSP name below must be confirmed in the decompiled Nothing APK before hooking it.

Link bases:

- L3 = `https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/`
- FB = `https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/`
- LIBS = `https://android.googlesource.com/platform/frameworks/libs/systemui/+/refs/tags/android-17.0.0_r1/`
- PT = `https://android.googlesource.com/platform/platform_testing/+/refs/tags/android-17.0.0_r1/`

---

## 1. Launcher3 / quickstep

### 1.1 StateManager: one state object, one current animation

[StateManager.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/statemanager/StateManager.java), [StateAnimationConfig.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/states/StateAnimationConfig.java)

- **Source of truth [S]**: four fields, `mState` (target, set at transition *start*), `mCurrentStableState` (set at transition *end*), `mLastStableState`, `mRestState`. `isInTransition()` and `isInStableState(state)` are derived from them.
- **Authoritative events [S]**: private `onStateTransitionStart(state)` (line 418: sets `mState`, calls `mContainer.onStateSetStart`, then every `StateListener.onStateTransitionStart`) and `onStateTransitionEnd(state)` (line 432: updates stable states, calls `StateListener.onStateTransitionComplete`). Public subscription: `addStateListener(StateListener)`.
- **Single-writer guard [S]**: there is exactly one `mConfig.currentAnimation` / `mConfig.playbackController` (inner class `AnimationState`). Every entry point (`goToState`, `createAnimationToNewWorkspace`, `setCurrentAnimation(AnimatorSet, S)`, `setCurrentAnimation(AnimatorSet, Animator...)`) calls `cancelAnimation()` first, which loops `mConfig.reset()` until no animation remains (lines 486-496; the loop exists because an end listener may install a new one). `AnimationState.changeId` ties a delayed start to its request, and `StartAnimRunnable.run()` refuses to start if `mConfig.currentAnimation != mAnim`.
- **Important limitation [S]**: interruption here is *cancel and restart*. `AnimationState.reset()` calls `anim.setDuration(0); anim.cancel()` or `pc.getAnimationPlayer().cancel(); pc.dispatchOnCancel().dispatchOnEnd()`. No velocity is carried over. `setCurrentAnimation(AnimatorSet, Animator...)` even does `reapplyState()` (snap to `mState`) when another animation was running.
- **StateHandler [S]**: interface with `setState(state)` and `setStateWithAnimation(toState, StateAnimationConfig, PendingAnimation)`. Handlers are collected once via `mContainer.collectStateHandlers(out)` (`Launcher.collectStateHandlers`, Launcher.java:2431). Each handler owns one group of properties (workspace, all apps, recents, depth, scrim). The handler adds its animators to the shared `PendingAnimation`; it does not run its own clock.
- **StateAnimationConfig [S]**: `duration`, `animFlags` (`SKIP_ALL_ANIMATIONS`, `SKIP_OVERVIEW`, `SKIP_DEPTH_CONTROLLER`, `SKIP_SCRIM`), `animProps` (`USER_CONTROLLED`, `HANDLE_STATE_APPLY`), and one interpolator slot per property type (`ANIM_WORKSPACE_SCALE`, `ANIM_WORKSPACE_FADE`, `ANIM_HOTSEAT_SCALE`, `ANIM_DEPTH`, `ANIM_OVERVIEW_FADE`, `ANIM_SCRIM_FADE`, ... 21 slots). This is AOSP's "channel table": a fixed list of animatable properties, each with one timing slot.
- **AtomicAnimationFactory [S]**: `prepareForAtomicAnimation(fromState, toState, config)` fills those slots for non-gesture transitions; `createStateElementAnimation(index, values)` plus `cancelStateElementAnimation(index)` keep one animator per shared element index in `mStateElementAnimators[]` (a per-index single-writer slot).

### 1.2 AnimatorPlaybackController: scrub, then hand over

[AnimatorPlaybackController.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/anim/AnimatorPlaybackController.java)

- `wrap(AnimatorSet, duration)` flattens the set into `Holder`s; `setPlayFraction(fraction)` writes every child from one progress value (the gesture is the clock) **[S]**.
- Release: `startWithVelocity(context, goingToEnd, velocityPxPerMs, endDistance, animationDuration)` (line 144). It converts the finger velocity to progress/ms, starts **one frame ahead** (`nextFrameProgress = progress + velocity × getSingleFrameMs`), and for children flagged `SpringProperty.FLAG_CAN_SPRING_ON_END/START` swaps the interpolator for a `SpringAnimationBuilder` solution with `setStartVelocity(velocityProgressPerMs)`. Non-spring children get `scrollInterpolatorForVelocity` clamped to the original duration **[S]**.
- `AnimatorControllerWithResistance` (used by `AbsSwipeUpHandler.mLauncherTransitionController`) wraps it for the swipe-up home-side animation **[S]**.
- Takeaway **[I]**: AOSP's hand-over is "same object, same progress variable, new driver". The progress never leaves the controller, so there is no seam between drag and settle. Velocity continuity is only approximate (interpolator swap), not a retargeted spring.

### 1.3 Gesture lifecycle: MultiStateCallback + GestureState

[AbsSwipeUpHandler.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/AbsSwipeUpHandler.java), [GestureState.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/GestureState.java), [MultiStateCallback.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/MultiStateCallback.java)

- **Mechanism [S]**: `MultiStateCallback` is a bit set plus `runOnceAtState(mask, Runnable)` / `addChangeListener(mask, Consumer<Boolean>)` / `hasStates(mask)`. Events only *set bits* (`setState`, `setStateOnUiThread`); behavior is declared once as "when all of these bits are present, run X". Order of arrival does not matter. This is how AOSP joins asynchronous facts (launcher drawn, WM controller received, finger lifted, screenshot captured) without timers.
- **Handler flags [S]** (AbsSwipeUpHandler.java:247-291): `STATE_LAUNCHER_PRESENT`, `STATE_LAUNCHER_STARTED`, `STATE_LAUNCHER_DRAWN`, `STATE_APP_CONTROLLER_RECEIVED`, `STATE_SCALED_CONTROLLER_HOME`, `STATE_SCALED_CONTROLLER_RECENTS`, `STATE_PARALLEL_ANIM_FINISHED`, `STATE_HANDLER_INVALIDATED`, `STATE_GESTURE_STARTED`, `STATE_GESTURE_CANCELLED`, `STATE_GESTURE_COMPLETED`, `STATE_CAPTURE_SCREENSHOT`, `STATE_SCREENSHOT_CAPTURED`, `STATE_SCREENSHOT_VIEW_SHOWN`, `STATE_RESUME_LAST_TASK`, `STATE_START_NEW_TASK`, `STATE_CURRENT_TASK_FINISHED`, `STATE_FINISH_WITH_NO_END`, `STATE_REJECT_HOME`.
- **The whole lifecycle table is `initStateCallbacks()`** (lines 505-570) **[S]**. Examples: `STATE_SCREENSHOT_CAPTURED | STATE_GESTURE_COMPLETED | STATE_SCALED_CONTROLLER_HOME → finishCurrentTransitionToHome`; `STATE_HANDLER_INVALIDATED → invalidateHandler`; `STATE_RESUME_LAST_TASK | STATE_APP_CONTROLLER_RECEIVED → resumeLastTask`.
- **GestureState flags [S]** (GestureState.java:129-158): `STATE_END_TARGET_SET`, `STATE_END_TARGET_ANIMATION_FINISHED`, `STATE_RECENTS_ANIMATION_INITIALIZED`, `STATE_RECENTS_ANIMATION_STARTED`, `STATE_RECENTS_ANIMATION_CANCELED`, `STATE_RECENTS_ANIMATION_FINISHED`, `STATE_RECENTS_ANIMATION_ENDED`, `STATE_RECENTS_SCROLLING_FINISHED`.
- **End target [S]**: enum `GestureState.GestureEndTarget { HOME, RECENTS, NEW_TASK, LAST_TASK, ALL_APPS, REJECT_HOME }` with `isLauncher` and `recentsAttachedToAppWindow`. Set in exactly one place for a normal swipe: `AbsSwipeUpHandler.handleNormalGestureEnd` → `mGestureState.setEndTarget(endTarget, false /* isAtomic */)` (line 1605). `setEndTarget` sets `STATE_END_TARGET_SET`; the caller must later set `STATE_END_TARGET_ANIMATION_FINISHED` (lines 1978, 2007, 2079, 2219). The target can be *revised* after the animation: lines 2069/2076 switch to `LAST_TASK` / `NEW_TASK` when the recents scroll settles.
- **Phase reactions hang off those bits [S]**: `STATE_END_TARGET_SET | STATE_RECENTS_ANIMATION_STARTED → onCalculateEndTarget()` (line 1304), `STATE_END_TARGET_ANIMATION_FINISHED | STATE_RECENTS_SCROLLING_FINISHED → onSettledOnEndTarget()` (line 1325, which then sets `STATE_SCALED_CONTROLLER_HOME` / `_RECENTS` / `STATE_START_NEW_TASK` / `STATE_RESUME_LAST_TASK` / `STATE_REJECT_HOME`).
- **Gesture entry points [S]**: `onGestureStarted(boolean isLikelyToStartNewTask)` (1162, sets `STATE_GESTURE_STARTED`), `onGestureCancelled()` (1234), `onGestureEnded(...)` (1251, sets `STATE_GESTURE_COMPLETED` then `handleNormalGestureEnd`), `onMotionPauseDetected()` / `onMotionPauseChanged(boolean)` (799/808), `onConsumerAboutToBeSwitched()` (2341).
- **Running task [S]**: `GestureState.getRunningTask()`, `updateRunningTask(CachedTaskInfo)`, `getLastAppearedTaskIds()`, `getLastStartedTaskIds()`.
- **Diagnostics [S]**: every flag change goes to `ActiveGestureLog` / `ActiveGestureErrorDetector` (source set `quickstep/src_protolog/com/android/quickstep/util/`), whose `GestureEvent` enum (`MOTION_DOWN`, `SET_END_TARGET_HOME`, `ON_SETTLED_ON_END_TARGET`, `ON_START_RECENTS_ANIMATION`, `FINISH_RECENTS_ANIMATION`, `TASK_APPEARED`, ...) is AOSP's own authoritative event vocabulary. ProtoLog groups: `ACTIVE_GESTURE_LOG`, `LAUNCHER_STATE_MANAGER`, `RECENTS_WINDOW`, `OVERVIEW_COMMAND_HELPER`.

### 1.4 Recents animation: start, continue, finish

[TaskAnimationManager.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/TaskAnimationManager.java), [RecentsAnimationController.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/RecentsAnimationController.java), [RecentsAnimationCallbacks.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/RecentsAnimationCallbacks.java)

- **One controller at a time [S]**: `TaskAnimationManager.mController` / `mCallbacks` / `mLastGestureState`. `startRecentsAnimation(gestureState, intent, listener)` logs "New recents animation started before old animation completed" if `mController != null`, force-finishes running ones (`finishRunningRecentsAnimation(toHome=false, forceFinish=true, cb, reason)`) and only then calls `startRecentsAnimationInternal`.
- **Listener interface [S]**: `RecentsAnimationCallbacks.RecentsAnimationListener { onRecentsAnimationStart(controller, targets, transitionInfo); onRecentsAnimationCanceled(thumbnailDatas); onRecentsAnimationFinished(controller); onTasksAppeared(appearedTaskTargets, transitionInfo); onRecentsAnimationStartTimedOut() }`. `GestureState` implements it and turns each into a flag (GestureState.java:555-580).
- **Continue gesture [S]**: `TaskAnimationManager.continueRecentsAnimation(GestureState)` (line 487) swaps the listener from the old `GestureState` to the new one, sets `STATE_RECENTS_ANIMATION_INITIALIZED | STATE_RECENTS_ANIMATION_STARTED` on it and copies `mLastAppearedTaskTargets`. Callers: `OtherActivityInputConsumer` (lines 451, 514, guarded by `mTaskAnimationManager.isRecentsAnimationRunning()`) and `OverviewCommandHelper.kt:652`. The old handler gets `onConsumerAboutToBeSwitched()`: if its end target is not a launcher target it is a "Continued quick switch" (`cancelCurrentAnimation()`), otherwise `STATE_FINISH_WITH_NO_END` + `reset()`.
- **Which consumer gets the next touch [S]**: `InputConsumerUtils.kt:545` computes `previousGestureAnimatedToLauncher = previousGestureState.isRunningAnimationToLauncher || deviceState.isPredictiveBackToHomeInProgress` and then routes to a launcher input consumer. `GestureEndTarget.isLauncher` is documented as "if the end target is going to Launcher, then we can not interrupt the animation to start another gesture". So AOSP itself does not retarget a swipe-home in flight; it sends the touch to the launcher.
- **Finish contract [S]**: `RecentsAnimationController.finishController(toHome, callback, sendUserLeaveHint, forceFinish, reason)` (line 141). Guard: `mFinishRequested`; a second call only appends to `mPendingFinishCallbacks` (a `RunnableList`; adding to an already-executed list runs immediately). The real `mController.finish(toHome, sendUserLeaveHint, IResultReceiver)` runs on `UI_HELPER_EXECUTOR` (or inline when `forceFinish`), and the pending callbacks run on main when Shell's result receiver fires. `getFinishTargetIsLauncher()` is valid only after a request. Other calls: `setWillFinishToHome(boolean)`, `detachNavigationBarFromApp(boolean)`, `setFinishTaskTransaction(taskId, ...)`, `handOffAnimation(targets, states)`.
- **Shell side [S]** ([RecentsTransitionHandler.java](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/libs/WindowManager/Shell/src/com/android/wm/shell/recents/RecentsTransitionHandler.java)): `RecentsController.finish(toHome, sendUserLeaveHint, finishCb)` → `finishInner` → the transition's finish callback. Anything that arrives while the recents transition is active goes through `RecentsController.merge(info, startT, finishT, finishCallback)` (line 1096), which either `consumeMerge`s (new opening leaf tasks become `mListener.onTasksAppeared(targets, info)`, line 1536; `TRANSIT_END_RECENTS_TRANSITION` completes a pending finish) or `refuseMerge`s and usually `cancel(reason)`s ("transit_sleep", "keyguard_locked", "display change", "didn't merge", ...), which reaches the launcher as `onRecentsAnimationCanceled`.
- **Explicit animation hand-off [S]**: `AbsSwipeUpHandler.handOffAnimation(PointF velocityPxPerMs)` (line 2096, called when `mHandOffAnimationToHome`) reads `Choreographer.getInstance().getFrameTime()` and sends `WindowAnimationState[]` to Shell via `RecentsAnimationController.handOffAnimation` → `RecentsController.handOffAnimation` → `TransitionHandler.takeOverAnimation(transition, info, transaction, finishCallback, WindowAnimationState[] states)`. [`WindowAnimationState`](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/core/java/android/window/WindowAnimationState.aidl) is `{ long timestamp; RectF bounds; float scale; float topLeftRadius, topRightRadius, bottomRightRadius, bottomLeftRadius; PointF velocityPxPerMs; }`. This is AOSP's own definition of "the state another animator needs to continue a window without a jump": **timestamp + bounds + scale + corner radii + velocity**.

### 1.5 Who writes the task leash each frame

[TaskViewSimulator.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/util/TaskViewSimulator.java), [TransformParams.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/util/TransformParams.java), [SurfaceTransactionApplier.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/util/SurfaceTransactionApplier.java)

- **During the drag [S]**: `SwipeUpAnimationLogic.mCurrentShift` (an `AnimatedFloat`, line 78) is the only input; `AbsSwipeUpHandler.applyScrollAndTransform()` (3098) → `TaskViewSimulator.apply(TransformParams)` (425) → `TransformParams.createSurfaceParams(BuilderProxy)` → per target `BuilderProxy.onBuildTargetParams(builder, app, params)` (`TaskViewSimulator.onBuildTargetParams`, 541) → `TransformParams.applySurfaceParams(SurfaceTransaction)` → `SurfaceTransactionApplier.scheduleApply`.
- **Role separation in `createSurfaceParams` [S]**: the proxy is chosen per target: `mHomeBuilderProxy` for `ACTIVITY_TYPE_HOME`, the caller's proxy for targets whose `mode == targets.targetMode`, `mBaseBuilderProxy` for the rest. One `SurfaceTransaction` per frame for all leashes.
- **Commit [S]**: `scheduleApply(SurfaceTransaction)` does `mTargetViewRootImpl.registerRtFrameCallback(frame -> mTargetViewRootImpl.mergeWithNextTransaction(t, frame))` and `view.invalidate()`. The surface transaction is merged into the launcher window's own buffer transaction for that frame, so leash changes and launcher drawing land in one SurfaceFlinger transaction. `mLastSequenceNumber` + `MSG_UPDATE_SEQUENCE_NUMBER` gate `setCanRelease` (the applier is a `ReleaseCheck`; the recents animation is not released while a scheduled transaction has not been applied).
- **After release [S]**: the writer changes object. `mRunningWindowAnim` (`RunningWindowAnim[]`, wrapping either `RectFSpringAnim` for HOME or an `AnimatorSet` for the others, lines 1982-2092) takes over; a new gesture calls `endRunningWindowAnim(boolean cancel)` (1277) first. `mParallelRunningAnim` is always *ended*, never cancelled ("the parallel animation won't have anything to take up the work if it's canceled").
- **Not guarded [I]**: nothing stops two objects from building transactions for the same leash in one frame; the last `scheduleApply` wins inside SurfaceFlinger's merge order. AOSP relies on the "end the previous writer before starting the next" convention above.

### 1.6 RectFSpringAnim

[RectFSpringAnim.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/util/RectFSpringAnim.java)

- Three androidx `SpringAnimation`s: `mRectXSpring` (`RECT_CENTER_X`), `mRectYSpring` (`RECT_Y`, tracking `TRACKING_TOP` / `TRACKING_CENTER` / `TRACKING_BOTTOM`), `mRectScaleAnim` (`RECT_SCALE_PROGRESS`, 0 → 1, `setMaxValue(1f)`) **[S]**.
- `start(Context, DeviceProfile, PointF velocityPxPerMs)` (205): velocity ×1000, shaped by `adjustVelocity(velocity, min, max, fallOffFactor)` using `swipe_up_min/max_velocity_x/y_px_per_s` and `swipe_up_max_velocity_fall_off_factor`; the scale spring starts at `velocityPxPerMs.y * minVisibleChange` **[S]**. So AOSP *does* inject the finger velocity; Nothing's `new PointF()` (risk 12 in the pipeline map) is a regression of the fork.
- **Retarget in place [S]**: `onTargetPositionChanged()` (166) calls `animateToFinalPosition(...)` on the X and Y springs and clears their ended flags. It is wired from `FloatingIconView.setOnTargetChangeListener` (the icon moved while the window flies). This is the one place where AOSP launcher code retargets a live spring keeping its velocity.
- **End protocol [S]**: `end()` (287) does `skipToEnd()` on each spring, forces a final `onUpdate()`, then sets the three ended flags and `maybeOnEnd()`. `isEnded()` requires all three flags.
- In AOSP 17 it is used for *closing* only (`QuickstepTransitionManager.getClosingWindowAnimators`, 1699, with `SpringAnimRunner` from `com.android.launcher3.remoteanimations` as the `OnUpdateListener`) and for swipe-home. *Opening* is a duration-based `ValueAnimator` with `MultiValueUpdateListener(mOpeningInterpolator)` (`getOpeningWindowAnimators`, 859/961) **[S]**.

### 1.7 Depth: one value, indexed inputs

[BaseDepthControllerImpl.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/quickstep/util/BaseDepthControllerImpl.java), [DepthController.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/launcher3/statehandlers/DepthController.java)

- `mDepth` is written only by private `setDepth(float)`, reached through `MultiPropertyFactory<>(this, DEPTH, DEPTH_INDEX_COUNT, Float::max)` with `stateDepth = get(DEPTH_INDEX_STATE_TRANSITION)` and `widgetDepth = get(DEPTH_INDEX_WIDGET)`; `folderZoom` is a separate factory feeding `mWallpaperZoomOnly` **[S]**.
- `setDepth` quantizes to 1/256 unless the value equals the target state's depth, and returns early when unchanged **[S]**.
- `applyDepthAndBlur(surfaceTransaction, applyImmediately, skipSimilarBlur)`: `mWallpaperManager.setWallpaperZoomOut(windowToken, wallpaperZoom)` (a binder call, not in the frame transaction), then `setBackgroundBlurRadius(mCurrentBlur)` + `setOpaque` on `mBlurSurface ?: mBaseSurface`, committed through `mSurfaceTransactionApplier.scheduleApply` or `apply()` when immediate. It skips blur deltas under 1dp and brackets blur changes with `setEarlyWakeupStart/End` **[S]**.
- `DepthController` is a `StateHandler`: `setState(toState)` / `setStateWithAnimation(...)` animate `stateDepth` with `config.getInterpolator(ANIM_DEPTH, LINEAR)` unless `SKIP_DEPTH_CONTROLLER` **[S]**.
- `setBaseSurfaceOverride(SurfaceControl, boolean)` + `setupBlurSurface()` create the "Overview Blur" layer `setRelativeLayer(mBaseSurfaceOverride, -1)` **[S]** (already used by `LauncherBlurGate.OneLayerBlur`).

### 1.8 MultiPropertyFactory family: AOSP's answer to several writers

[MultiPropertyFactory.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/util/MultiPropertyFactory.java), [MultiScalePropertyFactory.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/util/MultiScalePropertyFactory.java), [MultiValueAlpha.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/util/MultiValueAlpha.java), `MultiTranslateDelegate.java` (same directory)

- Rule **[S]**: nobody writes the view property directly. Each source gets an index; `MultiProperty.setValue(newValue)` recomputes `aggregator(aggregationOfOthers, newValue)` and applies the result. Aggregators: alpha = product (`MultiValueAlpha`), depth = `Float::max`, scale = product bounded to min/max (`MultiScalePropertyFactory`), translation = sum (`MultiTranslateDelegate`).
- Channel index tables **[S]**: `LauncherAnimUtils.SCALE_INDEX_UNFOLD_ANIMATION = 1`, `SCALE_INDEX_WORKSPACE_STATE = 2`, `SCALE_INDEX_REVEAL_ANIM = 3`, `SCALE_INDEX_WIDGET_TRANSITION = 4`, `SCALE_INDEX_FOLDER_ANIM = 5` on `WORKSPACE_SCALE_PROPERTY_FACTORY` / `HOTSEAT_SCALE_PROPERTY_FACTORY`; `DragLayer.ALPHA_INDEX_OVERLAY/LOADER`; `TaskbarViewController.ALPHA_INDEX_HOME ... ALPHA_INDEX_RECREATE` (9 slots).
- Debug support **[S]**: `MultiPropertyFactory.dump(prefix, pw, label, alphaIndexLabels...)` prints every index's value, so "who is holding alpha at 0" is answerable from `dumpsys`.
- Limits **[I]**: it resolves *independent* contributions (unfold × state × reveal). It does not arbitrate two writers of the same index, and it has no notion of time or velocity. `HomeScalePresenter` already sits on top of `MultiScalePropertyFactory.apply`; that is the right place.

### 1.9 FloatingIconView lifecycle

[FloatingIconView.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/src/com/android/launcher3/views/FloatingIconView.java)

- Create: `static getFloatingIconView(launcher, originalView, visibilitySyncView, fadeOutView, hideOriginal, positionOut, isOpening)` (629). Recycled from `launcher.getViewCache()`, added to the drag layer's parent, `INVISIBLE` until `onAnimationStart` **[S]**.
- Per frame: `update(alpha, rect, progress, shapeProgressStart, cornerRadius, isOpening[, taskViewDrawAlpha])` (152/167) **[S]**.
- Target moved: `onGlobalLayout()` re-reads `getLocationBoundsForView` and runs `mOnTargetChangeRunnable` (→ `RectFSpringAnim.onTargetPositionChanged`) **[S]**.
- End: it is an `Animator.AnimatorListener`; `onAnimationEnd` → `mEndRunnable` → `updateViewsVisibility(true)` (original icon visible again) then `finish(dragLayer)` (remove + recycle). `fastFinish()` runs `mFastFinishRunnable`, cancels icon loading and runs `mEndRunnable`; it is also triggered by `mListenerView` (a `ListenerView` in the drag layer that fires on touch / state change) **[S]**.
- Single-instance guard **[I]**: the view comes from a one-slot view cache and `recycle()` is called on reuse, so a second launch reuses the same object. There is no hand-over of the live icon between two transitions (the ColorOS "reuse the icon layer" idea has no AOSP equivalent).

### 1.10 LauncherAnimationRunner / QuickstepTransitionManager and interrupted launches

[LauncherAnimationRunner.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/launcher3/LauncherAnimationRunner.java), [QuickstepTransitionManager.java](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/launcher3/QuickstepTransitionManager.java), [LauncherTransition.kt](https://android.googlesource.com/platform/packages/apps/Launcher3/+/refs/tags/android-17.0.0_r1/quickstep/src/com/android/launcher3/remotetransitions/LauncherTransition.kt), [RemoteAnimationRunnerCompat.java](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/packages/SystemUI/animation/src/com/android/systemui/animation/RemoteAnimationRunnerCompat.java)

- **Launch start [S]**: `LauncherAnimationRunner.onAnimationStart(transit, appTargets, wallpaperTargets, nonAppTargets, Runnable)` (binder thread) posts to main: `finishExistingAnimation()`, create `AnimationResult`, call `RemoteAnimationFactory.onAnimationStart(..., result)`. Factories: `QuickstepTransitionManager.AppLaunchAnimationRunner` (2206) for launches, `WallpaperOpenLauncherAnimationRunner` (2156) for returning home (registered as the `RemoteTransition` "QuickstepLaunchHome" with a `TransitionFilter` in `registerRemoteTransitions`, 1451).
- **Launch end [S]**: `AnimationResult.setAnimation(AnimatorSet, Context, Runnable onCompleteCallback, boolean skipFirstFrame)` adds an end listener that calls `finish()`: sync runnable on main, then `mASyncFinishRunnable` (the WM finish callback) on `UI_HELPER_EXECUTOR`, then `mOnCompleteCallback` on main. Guards: `mInitialized` (throws "Animation already initialized"), `mFinished` (if already finished, the animation is started and ended immediately). `skipFirstFrame` advances one frame via `setCurrentPlayTime(getSingleFrameMs)`.
- **One result per runner [S]**: `finishExistingAnimation()` finishes the previous `mAnimationResult` before a new start and on `onAnimationCancelled()`.
- **A swipe during a launch [S]/[I]**: the recents transition becomes ready while the launch `RemoteTransition` is playing, so Shell asks the playing handler to merge it (`RemoteTransitionHandler.mergeAnimation` → remote `mergeAnimation`). The launcher's side is explicit about not supporting it: `RemoteAnimationRunnerCompat` says `// TODO: hook up merge to recents onTaskAppeared if applicable. Until then, adapt to legacy cancel.` and does `runner.onAnimationCancelled(); finishRunnable.run();`. `LauncherTransition.mergeAnimation` does the same (`finishExistingAnimation()` + `delegate.onTransitionConsumed(transition, true)`), and `AppLaunchAnimationRunner.onAnimationCancelled()` only runs `mOnEndCallback.executeAllAndDestroy()`. **So stock AOSP ends the launch animation at once and the recents animation starts from the window's real (full-screen) state [I]**. There is no AOSP equivalent of Nothing's `TransitionSmoothHelper`; continuity across this seam is something we have to own entirely.
- **The reverse direction [S]**: a launch while the recents animation runs arrives as `RecentsController.merge` → `onTasksAppeared(targets, info)` → `AbsSwipeUpHandler.onTasksAppeared` (2859), which may finish the recents animation and start the new task's splash exit (`animateSplashScreenExit`), or log "unexpected task appeared mid-gesture" and go through `maybeHandleUnfinishedTaskLaunch`.

---

## 2. SystemUI SceneTransitionLayout (STL) and mechanics

Sources: `FB/packages/SystemUI/compose/scene/src/com/android/compose/animation/scene/` ([dir](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/packages/SystemUI/compose/scene/src/com/android/compose/animation/scene/)), `LIBS/mechanics/src/com/android/mechanics/` ([dir](https://android.googlesource.com/platform/frameworks/libs/systemui/+/refs/tags/android-17.0.0_r1/mechanics/src/com/android/mechanics/)).

### 2.1 One state object

- `TransitionState` (`content/state/TransitionState.kt`) is `sealed`: `Idle(currentScene, currentOverlays)` or `Transition(fromContent, toContent, replacedTransition)` with subclasses `ChangeScene`, `ShowOrHideOverlay`, `ReplaceOverlay` **[S]**.
- Every `Transition` exposes the same read-only contract: `progress`, `progressVelocity`, `isInitiatedByUserInput`, `isUserInputOngoing`, `gestureContext`, `isProgressStable`, `previewProgress`, plus `currentScene` (the scene the user will end on, which flips at release, before the settle finishes) **[S]**.
- `MutableSceneTransitionLayoutStateImpl.transitionStates: List<TransitionState>` is the single store (snapshot state). Invariants are `check`ed: the list is either one `Idle` or only `Transition`s **[S]** (SceneTransitionLayoutState.kt:541-570).
- **Single-thread guard [S]**: `checkThread()` throws "Only the original thread that created a SceneTransitionLayoutState can mutate it" at the top of `setTargetScene`, `startTransition`, `finishTransition`, `snapTo`.
- Elements never store a phase. They read `transitionStates` during layout / draw and compute their value from `(transition, progress)` through the transition's `TransformationSpec` **[S]** (Element.kt).
- `ObservableTransitionState` (`ObservableTransitionState.kt`) is the flow-based mirror for non-Compose consumers **[S]**.

### 2.2 Interruption without jumps (three separate mechanisms)

1. **Freeze the old one [S]**: when a new transition starts while one is running, `addTransitionToTransitionStates` calls `currentState.freezeAndAnimateToCurrentState()` ("Force the current transition to finish to currentScene"). For a swipe, `SwipeAnimation.freezeAndAnimateToCurrentState()` is `animateOffset(initialVelocity = 0f, targetContent = currentContent)` unless it is already settling. The old transition is not cancelled; it keeps animating to a definite end.
2. **Chain [S]**: with `chain = true` (default) the new transition is appended: `transitionStates = transitionStates + transition`, so A→B and B→C run in parallel and elements resolve against the list. `InterruptionHandler.onInterruption(interrupted, newTargetScene): InterruptionResult?` chooses `animateFrom` (must be the interrupted transition's from or to scene) and `chain`. `DefaultInterruptionHandler` = animate from `interrupted.currentScene`, chain on. Safety valve: `MAX_CONCURRENT_TRANSITIONS = 100`, beyond which everything is force-finished and logged.
3. **Interruption delta [S]** (the part that removes the jump): `Element.State` keeps `lastOffset / lastSize / lastScale / lastAlpha` (what was actually drawn last frame). On interruption `prepareInterruption` copies them to `offsetBeforeInterruption / sizeBeforeInterruption / scaleBeforeInterruption / alphaBeforeInterruption`. On the first frame of the new transition `computeInterruptedValue` stores `delta = valueBeforeInterruption − newValue` and from then on returns `value + delta × interruptionProgress`. `Transition.interruptionProgress(layoutImpl)` is an `Animatable` going **1 → 0** with `motionScheme.defaultEffectsSpec()` (`interruptionDecay`), shared along the `replacedTransition` chain. Net effect: the new transition's value is exact, and the discontinuity is a decaying additive offset.

Limits **[I]**: the delta is position-only (C0 continuity). Velocity is not matched; the decay hides it. For window-sized motion a retargeted spring is better; the delta trick fits properties whose new target function is discontinuous by nature (alpha, blur, corner radius, an icon-layer swap).

### 2.3 Gestures and release

- `DraggableHandler.onDragStarted` creates a `SwipeAnimation` (`createSwipeAnimation(swipes, result)`), the drag writes `gestureContext.dragOffset`; `progress = dragOffset / distance` **[S]**.
- Release: `SwipeAnimation.animateOffset(initialVelocity, targetContent, spec, awaitFling)` may be called **once** (`check(!isAnimatingOffset())`). It sets `currentContent = targetContent` *before* the settle runs ("so the user can for instance quickly swipe ... or immediately go back"), then runs `Animatable.animateToScrollOffsetTarget(targetOffset, initialVelocity, decayAnimationSpec, spec ?: motionScheme.slowSpatialSpec())` and returns the consumed velocity **[S]**.
- Drag deltas are ignored once the settle runs (`if (!isDrivingTransition || swipeAnimation.isAnimatingOffset()) return`) **[S]**. A new touch creates a new transition whose `replacedTransition` is the old one.
- The `transitions {}` DSL (`TransitionDsl.kt`, `TransitionDslImpl.kt`, `SceneTransitions.kt`) declares per (from, to[, key]) pair the transformations per `ElementMatcher` (`fade`, `translate`, `scaleSize`, `anchoredTranslate`, `sharedElement`, ...), `fractionRange`/`timestampRange`, and `interruptionHandler` **[S]**. Shared elements (`SharedElement.kt`, `MovableElement.kt`) are placed by one owner content chosen per frame; the others skip drawing **[S]**.

### 2.4 Mechanics (`com.android.mechanics`): spec-driven springs

- `MotionValue(input: () -> Float, gestureContext, spec: () -> MotionSpec, label, stableThreshold, hapticPlayer)` maps an input (gesture distance, a size, a progress) to an output through a `MotionSpec` = `Breakpoint`s + `Mapping` per `Segment` **[S]** (MotionValue.kt).
- Contract stated in the KDoc **[S]**: mappings must be deterministic and continuous; the only discontinuities are at breakpoints, and "`MotionValue` automatically animates these discontinuities using a spring animation" with per-breakpoint spring parameters. Internally that is `DiscontinuityAnimation(springStartState: SpringState, springParameters, springStartTimeNanos)`, where `SpringState` packs (displacement, velocity) and `calculateUpdatedState` advances it analytically. Output = mapping(input) + decaying spring displacement.
- `Guarantee.None | InputDelta(delta) | GestureDragDelta(delta)`: "the spring parameters will be continuously adjusted, ensuring the guarantee's target will be met", so a fast gesture cannot leave a spring behind the choreography **[S]** (spec/Guarantee.kt).
- A spec can be replaced at any time; a differing output is animated with `MotionSpec.resetSpring` **[S]**.
- `GestureContext` (direction + drag offset) carries user intent next to the raw input **[S]**.
- `ViewMotionValue` (view/ViewMotionValue.kt) is the non-Compose version with `addUpdateCallback(ViewMotionValueListener)`; it ticks via a `ValueAnimator` ("HACK: Use a ValueAnimator to listen to animation frames without using Choreographer directly") **[S]**.
- STL integrates it under `scene/mechanics/` (`TransitionScopedMechanicsAdapter.kt`, `UserActionGesture.kt`) **[S]**.

### 2.5 Rules extracted

1. One immutable-per-frame state value (phase, from, to, progress, velocity, user-input flags). Elements derive; they never keep their own phase.
2. Mutations on one thread, asserted.
3. "Where the user will end up" (`currentScene` / end target) changes at release, before the animation ends.
4. An interrupted transition is never cancelled into a snap: it is frozen onto a definite target and either chained or replaced.
5. Record what was drawn last frame per element and per property; on any change of governing function, add `drawn − computed` as an offset that decays to 0.
6. Position = pure function of input + spring-animated discontinuity. Never integrate state across frames by accumulating deltas.
7. A release animation is started once per transition object; a new intent means a new object that references the one it replaces.

---

## 3. WM Shell transitions, frame commit, Choreographer

### 3.1 Transitions / TransitionHandler / merge

[Transitions.java](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/libs/WindowManager/Shell/src/com/android/wm/shell/transition/Transitions.java), [RemoteTransitionHandler.java](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/libs/WindowManager/Shell/src/com/android/wm/shell/transition/RemoteTransitionHandler.java)

- **Tracks [S]**: each `Track` has one `mActiveTransition` and a `mReadyTransitions` queue. `processReadyQueue(track)`: if nothing is active, play the first ready one (`playTransition`), else call `playing.mHandler.mergeAnimation(ready.mToken, ready.mInfo, ready.mStartT, ready.mFinishT, playing.mToken, wct -> onMerged(playingToken, readyToken))`.
- **Merge contract [S]** (KDoc of `TransitionHandler.mergeAnimation`): option 1, do nothing = reject, the incoming transition stays queued until the playing one finishes; option 2, merge, and then "it must call the finishCallback immediately, or at-least before the original transition's finishCallback is called". The handler applies the incoming `startTransaction` only if it merges; it must not apply `finishTransaction`.
- `onMerged` removes the merged one from the ready queue, records it in `playing.mMerged`, calls `merged.mHandler.onTransitionConsumed(token, false, finishT)` and `TransitionObserver.onTransitionMerged`. It throws on a cross-track merge **[S]**.
- **Finish [S]**: `onFinish(token, wct)` requires `track.mActiveTransition == active`; otherwise it logs "Trying to finish a non-running transition. Either remote crashed or a handler didn't properly deal with a merge." It then merges the start + finish transactions of every merged transition into the playing one's finish transaction, applies, reports to WM core and calls `processReadyQueue` again.
- **`startAnimation` contract [S]**: the handler *must apply* `startTransaction`, must *not* apply `finishTransaction`, and must call `finishCallback` on the main thread.
- **Remote [S]**: `RemoteTransitionHandler.mergeAnimation` forwards to `IRemoteTransition.mergeAnimation(transition, info, t, mergeTarget, cb)`; it logs an error if the remote reports a merge after its merge target already finished ("erroneously accepted/ran the merge request after finishing the mergeTarget").
- **Takeover [S]**: `getHandlerForTakeover(transition, info)` + `takeOverAnimation(transition, info, transaction, finishCallback, WindowAnimationState[] states)`: the new handler's finish callback replaces the original one.
- **Observers [S]**: `Transitions.registerObserver(TransitionObserver)` with `onTransitionReady`, `onTransitionStarting`, `onTransitionMerged`, `onTransitionFinished(token, aborted)`. That is the authoritative Shell-side event stream (in the SystemUI process, not the launcher's).

What the launcher must do to finish correctly **[S]/[I]**:

1. Launch / return-home remote transition: call the finish callback exactly once (`AnimationResult.finish()`), after the last frame is committed. If a merge request or `onTransitionConsumed` arrives first, the animation must end immediately (the leashes are about to be released) and the callback fires then.
2. Recents: exactly one `finishController(toHome, ...)` per controller; later callers only queue callbacks. Nothing may write to the leashes after the finish result arrives (the surfaces are released; `SurfaceTransactionApplier`'s `ReleaseCheck` exists to delay that until the last scheduled transaction is applied).
3. Hold a finish only for bounded time. Shell queues every later transition on the same track behind an unfinished one (this is why the dummy 500ms/350ms animators delay everything, and why Nothing's `y8.e.f` deferral is risky).

### 3.2 Committing view and surface changes in one frame

- `ViewRootImpl.registerRtFrameCallback(frame -> ...)` + `mergeWithNextTransaction(t, frame)`: used by `SurfaceTransactionApplier` **[S]**. The transaction is attached to the buffer of that exact frame number.
- `AttachedSurfaceControl.applyTransactionOnDraw(Transaction)` (public API; `View.getRootSurfaceControl()`): merges `t` with the window's next drawn frame **[K]**. In Launcher3 it is used once (`TaskbarOverlayController.java:387`); `ViewUtils.java:111` is the other `registerRtFrameCallback` user **[S]**. Both need a frame to actually be drawn: `scheduleApply` calls `view.invalidate()` for that reason **[S]**.
- [`SurfaceSyncGroup`](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/core/java/android/window/SurfaceSyncGroup.java) (public since API 34): `add(AttachedSurfaceControl, Runnable)`, `add(SurfaceControlViewHost.SurfacePackage, Runnable)`, `add(SurfaceView, ...)`, `addTransaction(Transaction)`, `markSyncReady()`, `addSyncCompleteCallback(executor, runnable)`. "Allows different parts of the system to synchronize different surfaces themselves without having to manage timing of different rendering threads" **[S]**. It is the tool for one-shot atomic swaps across windows (the `LaunchIconLift` `SurfaceControlViewHost` layer + launcher window hide/show), not for per-frame animation: each sync waits for every member to draw and has a timeout (`toggleTimeout`) **[S]/[I]**.
- `Transaction.addTransactionCommittedListener` (already used by `LaunchIconLift`) is the only confirmation that SurfaceFlinger latched a change **[K]**.
- Not synchronizable: `WallpaperManager.setWallpaperZoomOut` (binder to system_server, applied by WM on its own schedule) **[S]** for the call, **[I]** for the consequence: it will always be ≥1 frame off the launcher's transaction.

### 3.3 Choreographer ordering and the frame clock

[Choreographer.java](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-17.0.0_r1/core/java/android/view/Choreographer.java)

- Order in `doFrame` (lines 1202-1211) **[S]**: `CALLBACK_INPUT (0)` → `CALLBACK_ANIMATION (1)` → `CALLBACK_INSETS_ANIMATION (2)` → `CALLBACK_TRAVERSAL (3)` → `CALLBACK_COMMIT (4)`.
- `AnimationUtils.lockAnimationClock(frameTimeNanos / NANOS_PER_MS)` wraps the whole frame **[S]**: inside a frame, `AnimationUtils.currentAnimationTimeMillis()` equals the frame time for every caller. `SystemClock.uptimeMillis()` and `System.nanoTime()` do not. Mixing them is a guaranteed source of per-frame phase error.
- If the frame starts late by ≥ one interval, `frameTimeNanos` is moved forward to the latest vsync boundary ("Skipped N frames!") **[S]**. A director must therefore evaluate closed-form in absolute frame time (a late frame then shows the correct later position); a per-frame dt cap (the current "≤20ms per frame") deliberately slows time instead and should be a conscious, per-channel choice.
- `postFrameCallback(FrameCallback)` and `postVsyncCallback(VsyncCallback)` both enqueue as `CALLBACK_ANIMATION` **[S]** (line 656-661). `VsyncCallback.onVsync(FrameData)` gives `FrameData.getFrameTimeNanos()`, `getPreferredFrameTimeline()` and `getFrameTimelines()`, each `FrameTimeline` with `getVsyncId()`, `getExpectedPresentationTimeNanos()`, `getDeadlineNanos()` **[S]**. `Choreographer.getExpectedPresentationTimeNanos()` / `getVsyncId()` / `getFrameDeadline()` are also readable during a frame (hidden) **[S]**.
- Hidden but `@UnsupportedAppUsage @TestApi`: `postCallback(int callbackType, Runnable action, Object token)` and hidden `postVsyncCallback(int callbackType, VsyncCallback)` **[S]**. They allow posting into `CALLBACK_INSETS_ANIMATION`, which runs after *all* `ValueAnimator` / androidx `SpringAnimation` updates of the frame (both tick in `CALLBACK_ANIMATION` **[K]**) and before measure/layout/draw.
- `ViewTreeObserver.OnPreDrawListener` runs inside `CALLBACK_TRAVERSAL` (after layout, before draw) and only when that window traverses **[K]**. `OnDrawListener` runs in the draw pass.
- `CALLBACK_COMMIT` runs after the traversal; its frame time may be adjusted for delays **[S]**. Useful for "what did this frame actually write" bookkeeping (the `last*` values of rule 5), not for writing.

Where the single frame loop belongs **[I]**:

- One `CALLBACK_INSETS_ANIMATION` callback per frame (fallback: `postVsyncCallback` in `CALLBACK_ANIMATION`, re-posted from inside itself so it is queued after animators that were posted earlier; ordering inside one type is by due time, so this is weaker).
- In it: read the frame time / expected presentation time once; evaluate every channel; write View properties; build one `SurfaceControl.Transaction`; hand it to `SurfaceTransactionApplier.scheduleApply` (or `applyTransactionOnDraw`) and `invalidate()`. Nothing's animators have already run, so their writes can be recorded as inputs and overwritten in the same frame without a hook on each setter.
- Layout-dependent reads (icon bounds after a relayout) still need a pre-draw step; keep exactly one pre-draw listener owned by the loop for "late geometry" and let it only *correct targets*, never own a clock.
- A `CALLBACK_COMMIT` callback stores what was written (per channel value + velocity) for interruption deltas and for the trace.

---

## 4. Motion testing and what is usable from adb on a rooted phone

### 4.1 AOSP motion goldens (`platform_testing/libraries/motion`)

[dir](https://android.googlesource.com/platform/platform_testing/+/refs/tags/android-17.0.0_r1/libraries/motion/)

- `MotionTestRule<Toolkit>` (`src/platform/test/motion/MotionTestRule.kt`) records a `RecordedMotion` and compares with a golden: `assertThat(recordedMotion)` → `RecordedMotionSubject` / `TimeSeriesSubject`; `readGoldenTimeSeries`, `writeGeneratedTimeSeries`, `GoldenNotFoundException` **[S]**.
- Data model **[S]** (`golden/TimeSeries.kt`): `TimeSeries(frameIds: List<FrameId>, features: Map<String, Feature<*>>)`, each feature having exactly one `DataPoint` per frame; `FrameId` = `TimestampFrameId(milliseconds)` or `SupplementalFrameId.Before / After`. Serialized by `JsonGoldenSerializer`; typed by `DataPointType`; tolerant comparison via `FloatTolerances`.
- View toolkit **[S]** (`view/ViewToolkit.kt`, `AnimationSampling.kt`): `ViewRecordingSpec` (capture root, `AnimationSampling(sampleAt, sampleBefore, sampleAfter)` / `evenlySampled`, visual capture, `timeSeriesCapture`), `MotionTestRule<ViewToolkit>.record(...)`, and `AnimatorSet.makeTestable(): SeekableAnimation` with `seekTo(progress)`. It samples by *seeking* an `AnimatorSet`, i.e. deterministic, no real clock.
- Compose toolkit **[S]** (`compose/`): `ComposeToolkit`, `TransitionFeatureCapture`, `MotionTestValues` / `LocalEnableMotionTesting` (the UI exports named values per frame), `AsyncTouchInputDispatcher`, `RunMonotonicClockTest` (virtual frame clock). STL tests use this.
- Filmstrips: `filmstrip/Filmstrip.kt`, `Mp4VideoFileExporter.kt`, `ScreenshotZipExporter.kt`; a `golden_updater/` web tool reviews diffs **[S]**.
- Usable for us **[I]**: not directly (instrumentation tests in the app's process with a controlled clock; spring-driven, surface-level launcher motion is not seekable). What transfers is the *format and method*: a per-frame multivariate time series keyed by frame id, named features with types and tolerances, before/after supplemental frames, golden JSON under version control, and UI code that exports its own values (`MotionTestValues`) instead of the test scraping them.

### 4.2 ViewCapture

[viewcapturelib](https://android.googlesource.com/platform/frameworks/libs/systemui/+/refs/tags/android-17.0.0_r1/viewcapturelib/)

- `ViewCapture.WindowListener` is a `ViewTreeObserver.OnDrawListener` that copies the view tree's properties on every draw and serializes off-thread; it is a Perfetto data source `android.viewcapture` (`ViewCaptureDataSource.DATA_SOURCE_NAME`), viewed in Winscope **[S]**.
- `ViewCaptureFactory` returns `NoOpViewCapture` when `!android.os.Build.IS_DEBUGGABLE` **[S]**. On Nothing's user build it is off **[I]**; do not plan on it. Our own in-process recorder does the same job.

### 4.3 What works from adb on the rooted phone

| Tool | What it gives | Notes |
|---|---|---|
| Director trace (ours) | Per-frame row: frame time, vsync id, phase, per-channel value + velocity + target, leash rect | **[I]** The only source that sees channels. Write to a ring buffer, dump via the debug receiver or a file; format it as a `TimeSeries` (4.1). Continuity checks run on this. |
| `cmd input motionevent <DOWN\|UP\|MOVE\|CANCEL> <x> <y>` | Scripted gesture with arbitrary path | **[S]** in `InputShellCommand` (line 350). One binder shell call per event: timing jitter of several ms, fine for coarse paths, poor for velocity-sensitive releases **[I]**. |
| `input swipe x1 y1 x2 y2 [ms]` | Linear swipe | **[S]** events are generated at `SWIPE_EVENT_HZ_DEFAULT = 120` by linear interpolation, i.e. constant velocity up to the lift. Not human-like (no acceleration, no deceleration before release), which is exactly the class of bug in commit dc1bd37 ("human-speed swipe"). |
| `getevent -lt /dev/input/eventN` → replay with `sendevent` or by writing raw `input_event` structs to the device node | Real recorded finger traces with real timing, through the full input pipeline (InputReader resampling included) | **[K]** Needs root (have it). `sendevent` per line is too slow; replay with one process that sleeps to the recorded timestamps (a small native binary or a script writing the binary structs). This is the best fidelity. |
| `app_process` jar calling `InputManager.injectInputEvent` with a timed path | Programmatic human-like paths (minimum-jerk profile, set release velocity) | **[K]** Shell uid holds `INJECT_EVENTS`. One long-lived process, event times set explicitly (`MotionEvent.obtain(downTime, eventTime, ...)`), so sub-ms scheduling. Same mechanism as TAPL: `LauncherInstrumentation.linearGesture` / `movePointer` / `sendPointer` with `GESTURE_STEP_MS = 16` via `UiAutomation.injectInputEvent` **[S]** (that path itself needs instrumentation, so not usable for a non-debuggable launcher). |
| `dumpsys gfxinfo <pkg> framestats` | Per-frame timestamps (intended vsync, vsync, input, animation, traversal, draw, sync, swap, deadline, GPU complete) for the last 120 frames per window | **[K]** `dumpsys gfxinfo <pkg> reset` first. Tells which stage made a frame late; says nothing about content. |
| `dumpsys SurfaceFlinger --latency <layer name>` | Up to 127 rows of desired present / actual present / frame ready per layer | **[K]** Use the task leash's or launcher's layer name; `--latency-clear` first. Gives actual presentation cadence of the window, the truth for dropped frames. |
| Perfetto with `android.surfaceflinger.frametimeline` | Expected vs actual timeline per vsync id, jank type attribution (app deadline missed, SF CPU/GPU deadline missed, prediction error, buffer stuffing) | **[K]** The vsync id is the join key with our trace (`Choreographer.getVsyncId()`, 3.3). `perfetto` runs as shell/root on user builds. |
| Winscope traces: SurfaceFlinger layers (`android.surfaceflinger.layers`), transactions, Shell transitions, WM | Per-frame layer geometry (matrix, crop, corner radius, alpha, blur radius) as SurfaceFlinger composed it | **[K]** Root makes layer tracing available on a user build. This is the independent check of what reached the screen, including the blur radius and `Overview Blur` layer. Heavy; use for investigations, not every run. |
| `dumpsys activity service SystemUIService WMShell protolog enable-text WM_SHELL_TRANSITIONS` / `WM_SHELL_RECENTS_TRANSITION` | Merge / refuse / cancel / finish decisions with reasons | **[S]** group names in `RecentsTransitionHandler`; command already in CLAUDE.md. Confirms the finish contract in every scenario. |
| `ActiveGestureLog` (launcher) | Launcher's own authoritative gesture event list with error detection | **[S]** class exists in `src_protolog`; dump path through `TouchInteractionService` dump **[I]** (not traced to the exact print call). Nothing may have stripped it. |
| `screenrecord` + ffmpeg frames | Pixels | Already used. Last resort for "what did the user see"; 60 fps cap **[K]**. |
| `InteractionJankMonitor` CUJs | `CUJ_LAUNCHER_APP_LAUNCH_FROM_ICON`, `CUJ_LAUNCHER_APP_CLOSE_TO_HOME`, `CUJ_LAUNCHER_APP_SWIPE_TO_RECENTS`, `CUJ_LAUNCHER_QUICK_SWITCH`, `CUJ_LAUNCHER_APP_LAUNCH_FROM_RECENTS`, ... begin/end markers | **[S]** names; they appear as trace slices `J<...>` in Perfetto **[K]**, giving free authoritative brackets for each transition when a trace is recorded. |

### 4.4 Harness shape that follows from this **[I]**

1. **Stimulus**: a library of recorded real gestures (`getevent`) plus generated ones (app_process player) covering: slow / fast / flick home, swipe-and-hold to recents, quick switch, swipe during launch at 50/150/300 ms, tap during close at 0.40-0.51 s, double interruption. Each is a file; replay is deterministic to about a millisecond.
2. **Record**: the director's per-frame trace (phase, channels, vsync id), switched on by a debug pref.
3. **Check per frame**, per channel: value continuity (|Δ| bounded by velocity × dt + ε), velocity continuity at every phase change (the retarget invariant), no channel written by two owners in a frame, monotonic phase sequence allowed by the state machine, finish called exactly once and after the last write, frame time deltas vs vsync period.
4. **Cross-check** occasionally against SurfaceFlinger (`--latency`, layers trace) to prove that the trace equals the screen.
5. **Goldens**: store the trace of each scenario as JSON; diff with tolerances; review changes like AOSP's `golden_updater`.

---

## 5. Table: AOSP mechanism → what it solves → reuse / mirror

| AOSP mechanism | What it solves | How the director reuses or mirrors it (via hooks) |
|---|---|---|
| `StateManager` `mState` / `mCurrentStableState` + `StateListener` | One truth for the launcher UI state; start/end events | Hook `StateManager.onStateTransitionStart/End` (or register a `StateListener`) as the *only* source of launcher-state phase. Stop inferring from RecentsView alpha / visibility. |
| `AnimationState.currentAnimation` + `cancelAnimation()` loop + `changeId` | One running state animation; stale requests ignored | Mirror: one live `Transition` record in the director; each request carries a generation id; late callbacks with an old id are dropped. Do not mirror "cancel = snap". |
| `StateAnimationConfig` `ANIM_*` slots | A fixed channel list with one timing slot each | The director's channel table (window rect, window alpha, radius, icon, home scale, home alpha, blur radius, blur mode, depth/wallpaper zoom, scrim). Keep using the slots for stock paths (`LauncherAnimExpoHook` already edits them). |
| `AnimatorPlaybackController.setPlayFraction` → `startWithVelocity` (one frame ahead) | Seamless drag → settle on one progress variable | Same channel object for drag and release; release = retarget the spring with the measured velocity, first frame already advanced (matches our "start a frame back" fix). |
| `MultiStateCallback.runOnceAtState(mask, …)` | Joining asynchronous facts without timers or ordering assumptions | Director prerequisites as bit masks: e.g. "land icon" = `END_TARGET_HOME ∧ ICON_BOUNDS_KNOWN ∧ RECENTS_STARTED`. Replaces `momentumUntil`, `AWAY_SETTLE_MS`, `LAND_TIMEOUT_MS` style timers. |
| `GestureState.GestureEndTarget` + `STATE_END_TARGET_SET` / `_ANIMATION_FINISHED` | Authoritative verdict of a gesture, and when its animation is done | Hook `GestureState.setEndTarget(target, isAtomic)`; phase `Release(target)` starts there. Handle the late revision to `LAST_TASK` / `NEW_TASK` as a retarget, not a new transition. |
| `TaskAnimationManager.mController` + `continueRecentsAnimation` | One recents animation; a new gesture adopts the running one | Director keys its window record by the recents controller instance; on `continueRecentsAnimation` the record is adopted (same channels, new gesture id) instead of rebuilt. |
| `RecentsAnimationController.finishController` (`mFinishRequested`, `mPendingFinishCallbacks`) | Exactly-once finish, late callers queued | Director's `finish` gate: channels settled ∧ last frame committed → let the stock call through. Keep the existing `mPendingFinishCallbacks` hook for "Shell reported finish". |
| `WindowAnimationState` (`timestamp, bounds, scale, radii, velocityPxPerMs`) + `takeOverAnimation` | AOSP's definition of the state needed to continue a window elsewhere | Use the same tuple as the per-task hand-over record (replaces `LaunchHandoff` transaction sniffing and `TransitionSmoothHelper.putData` reads). If Nothing's build has `handOffAnimation`, never enable it by accident. |
| `TransformParams.createSurfaceParams` (proxy per target role) + `SurfaceTransactionApplier.scheduleApply` | One transaction per frame for all leashes, merged with the launcher's frame | Keep as the commit path. The director writes through a `BuilderProxy`-level seam (`onBuildTargetParams`) or appends to the same `SurfaceTransaction`; never `apply()` directly except for the documented "clear blur now" case. |
| `endRunningWindowAnim(cancel)` before a new writer | Convention against two leash writers | Make it a rule with an assert: the director owns the leash from launch/recents start to finish; any other `setMatrix` on that leash in the trace is a bug. |
| `RectFSpringAnim.onTargetPositionChanged` → `animateToFinalPosition` | Retarget a live spring when the icon moves | The general model for every channel. Hook it as the "target moved" event (already done by `followIcon`). |
| `RectFSpringAnim.end()` (skip, final `onUpdate`, then flags) | Deterministic end with a last frame at the target | Director `end()` = snap all channels, emit one final frame, then report end, in one call (risk 6 in the pipeline map). |
| `MultiPropertyFactory` / `MultiValueAlpha` / `MultiScalePropertyFactory` / `MultiTranslateDelegate` | Several *independent* contributors to one view property | Take one index per property for the director (as `HomeScalePresenter` does for scale); block or record stock writes to the indices it replaces; use `dump()` in the trace to see foreign indices. |
| `BaseDepthControllerImpl` `stateDepth` / `widgetDepth` (max) → `setDepth` → `applyDepthAndBlur` | One depth value, quantized, de-duplicated; blur in the frame transaction | Director's depth channel writes `stateDepth` only; blur radius and blur mode are director channels applied in `applyDepthAndBlur`'s transaction. Wallpaper zoom stays a separate, unsynced output. |
| `FloatingIconView` `getFloatingIconView` / `update` / `fastFinish` / `mEndRunnable` | Icon stand-in lifecycle with a guaranteed restore of the original icon | Director owns an "icon" channel with states `Lifted / Flying / Landing / Returned`; `mEndRunnable` stays the only code that restores the original icon, called by the director after the committed-hide. |
| `LauncherAnimationRunner.AnimationResult` (`mInitialized`, `mFinished`, sync + async finish) | Exactly-once finish of a remote transition; finish-before-start handled | Hook `AnimationResult.setAnimation` (launch start) and `finish` (launch end) as authoritative; the director decides when `finish` may run instead of the dummy 500/350 ms animators. |
| `LauncherTransition.mergeAnimation` / `RemoteAnimationRunnerCompat` "legacy cancel" | (Does not solve it) launch interrupted by another transition is cut | Treat `onAnimationCancelled` / `onTransitionConsumed` as "leash ownership ends now": freeze the record (`WindowAnimationState`), let the next owner (recents `onRecentsAnimationStart`) adopt it. |
| STL `TransitionState` list + `checkThread()` | Single immutable state per frame; single mutating thread | `Director.state` value object published once per frame; main-thread assert on every mutation; modules get read-only access. |
| STL `freezeAndAnimateToCurrentState` + chaining + `replacedTransition` | No cancel-to-snap; overlapping transitions resolved explicitly | A new transition references the one it replaces; replaced transitions keep running only for channels the new one does not own. |
| STL `lastOffset/lastAlpha…` → `…BeforeInterruption` → `…InterruptionDelta` × `interruptionProgress` (1 → 0) | Jump-free switch between two value functions | Use for non-spring channels (alpha, blur radius, blur mode cross-fade, corner radius, icon layer swap): store drawn value each frame; on phase change add a decaying delta. |
| STL `SwipeAnimation.animateOffset` (once, sets `currentContent` first) | Intent is known at release, before settle ends | Director publishes `endTarget` at release; consumers (blur mode, peek, tip) switch on it immediately instead of waiting for depth to move. |
| Mechanics `MotionValue` = mapping(input) + spring-animated discontinuity; `Guarantee` | Continuous, deterministic outputs from gesture input; springs that keep up with fast gestures | Model for gesture-driven channels: output = f(shift) + decaying spring term; speed up the spring when the finger outruns it (`GestureDragDelta`). Analytic `SpringState` matches `03-spring-engine-math.md`. |
| Shell `Track` + `mergeAnimation` + `onFinish` invariants | Queueing/merging of concurrent transitions; exactly-once finish | Scenario tests assert, from protolog, one finish per transition and no "finish a non-running transition" errors. Never delay a finish unboundedly. |
| `Choreographer` callback types + `FrameData` / vsync id + locked animation clock | Deterministic per-frame order and one time base | One loop in `CALLBACK_INSETS_ANIMATION` (after stock animators, before traversal); time from frame data only; vsync id in every trace row. |
| `registerRtFrameCallback` + `mergeWithNextTransaction`, `applyTransactionOnDraw`, `SurfaceSyncGroup`, `addTransactionCommittedListener` | Atomic view + surface updates; confirmation of latch | Per-frame: applier. One-shot cross-window swaps: `SurfaceSyncGroup` or committed listeners. |
| Motion goldens `TimeSeries` / `Feature` / `FrameId` + `MotionTestValues` | Reviewable, tolerance-based per-frame regression data | Director trace in the same shape; adb-driven scenarios; JSON goldens in the repo. |
| `ActiveGestureLog` / `GestureEvent` | Vocabulary + log of authoritative gesture events | Name director events after it; if present in Nothing's build, read it as a cross-check. |

---

## 6. Authoritative event sources to hook (Launcher3 names at `android-17.0.0_r1`)

All **[S]** in AOSP; each needs confirmation in Nothing's APK (several are private or may be inlined: check dexopt, use `deoptimize`).

Gesture lifecycle (`com.android.quickstep.AbsSwipeUpHandler`, Nothing subclass `NTLauncherSwipeHandlerV2`):

- Start: `onGestureStarted(boolean isLikelyToStartNewTask)`.
- Recents animation attached: `onRecentsAnimationStart(RecentsAnimationController, RecentsAnimationTargets, TransitionInfo)`; failure paths `onRecentsAnimationCanceled(HashMap)`, `onRecentsAnimationStartTimedOut()`.
- Per-frame input: `SwipeUpAnimationLogic.onCurrentShiftUpdated()` / `mCurrentShift` (finger progress), `applyScrollAndTransform()`.
- Hold detection: `onMotionPauseDetected()`, `onMotionPauseChanged(boolean)`.
- End of touch: `onGestureEnded(...)`, `onGestureCancelled()`.
- **Verdict**: `GestureState.setEndTarget(GestureEndTarget, boolean isAtomic)` (covers the swipe via `handleNormalGestureEnd` and atomic cases; also fires for the late `LAST_TASK` / `NEW_TASK` revision).
- Release animation built: `animateToProgressInternal(start, end, duration, interpolator, endTarget, velocityPxPerMs)`, `SwipeUpAnimationLogic.createWindowAnimationToHome(startProgress, HomeAnimationFactory)`.
- Settled: `onSettledOnEndTarget()` (runs at `STATE_END_TARGET_ANIMATION_FINISHED | STATE_RECENTS_SCROLLING_FINISHED`); generic alternative: `GestureState.setState(int)` filtered on `STATE_END_TARGET_ANIMATION_FINISHED`.
- Teardown: `invalidateHandler()`, `reset()`, `onConsumerAboutToBeSwitched()` (continued gesture), `endRunningWindowAnim(boolean cancel)` (a new gesture ends the old window animation).
- Mid-gesture task launch: `onTasksAppeared(RemoteAnimationTarget[], TransitionInfo)`.

Recents animation (process-wide):

- Start requested: `TaskAnimationManager.startRecentsAnimation(GestureState, Intent, RecentsAnimationListener)`.
- Adopted by a new gesture: `TaskAnimationManager.continueRecentsAnimation(GestureState)`.
- Finish requested: `RecentsAnimationController.finishController(boolean toHome, Runnable, boolean sendUserLeaveHint, boolean forceFinish, CompoundString reason)` (first call with `mFinishRequested == false`).
- Finish confirmed by Shell: execution of `mPendingFinishCallbacks` (`RunnableList.executeAllAndDestroy`), already hooked.
- Ended either way: `GestureState.onRecentsAnimationFinished(controller)` / `onRecentsAnimationCanceled(thumbnailDatas)`.
- Next touch routing: `GestureState.isRunningAnimationToLauncher()` (read, not hook).

Launcher state transitions:

- `StateManager.onStateTransitionStart(S)` / `onStateTransitionEnd(S)` (private; or `addStateListener` with `onStateTransitionStart` / `onStateTransitionComplete`).
- User-controlled state animation: `StateManager.setCurrentUserControlledAnimation(AnimatorPlaybackController)`, `createAnimationToNewWorkspace(...)`; cancel: `cancelAnimation()`.
- Atomic configuration: `AtomicAnimationFactory.prepareForAtomicAnimation(from, to, config)` (`RecentsAtomicAnimationFactory`).

App launch / return home:

- Launch requested (click): `QuickstepTransitionManager.getActivityLaunchOptions(View, ItemInfo)` (creates the runner with its `RunnableList onEndCallback`).
- Launch animation start: `LauncherAnimationRunner.onAnimationStart(...)` → `QuickstepTransitionManager.AppLaunchAnimationRunner.onAnimationStart(transit, appTargets, wallpaperTargets, nonAppTargets, AnimationResult)`; `AnimationResult.setAnimation(AnimatorSet, Context, Runnable, boolean)`.
- Launch end: `AnimationResult.finish()` (private) / the `onEndCallback` `RunnableList`.
- Launch cut short: `AppLaunchAnimationRunner.onAnimationCancelled()`, `LauncherTransition.mergeAnimation(...)` / `onTransitionConsumed(transition, aborted)` (if Nothing ships `LauncherTransition.kt`; otherwise `RemoteAnimationRunnerCompat`'s wrapper, which is `t3.s$a` / `DexQueries.REMOTE_TRANSITION_WRAP` in Nothing's build).
- Return home by button/back: `QuickstepTransitionManager.WallpaperOpenLauncherAnimationRunner.onAnimationStart(...)`, `createWallpaperOpenAnimations(...)`, `getClosingWindowAnimators(...)`.
- Window spring: `RectFSpringAnim.start(Context, DeviceProfile, PointF)`, `onTargetPositionChanged()`, `end()`, `cancel()`, private `maybeOnEnd()`.
- Icon: `FloatingIconView.getFloatingIconView(...)`, `update(...)`, `fastFinish()`, `onAnimationEnd(Animator)`.

Outputs to intercept rather than observe (single-writer seams): `TransformParams.applySurfaceParams(SurfaceTransaction)` / `SurfaceTransactionApplier.scheduleApply(SurfaceTransaction)`, `BaseDepthControllerImpl.setDepth(float)` and `applyDepthAndBlur(...)`, `MultiScalePropertyFactory` / `MultiPropertyFactory.MultiProperty.setValue`.

---

## 7. Not verified

- **Nothing's fork vs these names.** Nothing read from the Nothing APK in this pass. In particular: whether `handOffAnimation` / `mHandOffAnimationToHome`, `LauncherTransition.kt`, `SpringAnimRunner.kt` (as a Kotlin class in `remoteanimations`), `AnimatedSurface`, and `ActiveGestureLog` exist there, and whether Nothing's base is exactly 17.0.0_r1 or a QPR.
- Which Shell handler is the `mTakeoverHandler` and when Shell sets the extra. Launcher side **[S]**: `mHandOffAnimationToHome = targets.extras.getBoolean(KEY_EXTRA_SHELL_CAN_HAND_OFF_ANIMATION, false)` in `onRecentsAnimationStart` (AbsSwipeUpHandler.java:1104).
- `ViewRootImpl.registerRtFrameCallback` / `mergeWithNextTransaction` / `applyTransactionOnDraw` internals and the `SurfaceSyncGroup.md` document: semantics stated from API knowledge, source not opened.
- That androidx `SpringAnimation` (its `AnimationHandler`) and `ValueAnimator` both tick in `CALLBACK_ANIMATION` on this build: standard behavior, not re-read. The recommendation to use `CALLBACK_INSETS_ANIMATION` depends on it and on that hidden constant being callable from the hooked process; needs a device test (and insets animations sharing that slot must not be disturbed).
- WM core side of transition queueing (`TransitionController` in system_server); only the Shell side was read.
- All adb tooling rows marked **[K]** (framestats columns, `--latency` row count, FrameTimeline jank types, Winscope layer tracing on a user build with root, `screenrecord` frame rate): from prior knowledge, not checked against this build. `getevent`/raw-write replay fidelity on this touch driver is untested.
- Where `ActiveGestureLog` is printed in `dumpsys` (the `TouchInteractionHandler.dump` body was not read to the end).
- cs.android.com was not used; all links are android.googlesource.com at the tag. Line numbers will drift on other tags.
- STL: `DraggableHandler` interception details (how a new drag picks the transition to replace), `SharedElement` / `MovableElement` ownership rules and the `transitions {}` DSL builders were skimmed by name, not read line by line. The KDoc of `InterruptionResult` and the code of `computeInterruptedValue`, `interruptionProgress`, `addTransitionToTransitionStates`, `animateOffset` were read in full.
- Mechanics: `Computations.kt` (how `Guarantee` rescales the spring) not read; behavior quoted from KDoc.
