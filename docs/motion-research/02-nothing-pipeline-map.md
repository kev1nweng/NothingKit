# Nothing Launcher motion pipeline map (research agent report, 2026-12-05)

Decompiled launcher (jadx): /private/tmp/claude-501/s/717965892256/scratchpad/launcher/src/sources/ (scratchpad, not durable; earlier copy /private/tmp/claude-501/s/025161146979/scratchpad/lx/src). APK sha1 2381517d… (not re-checked against the phone). configLaunchSpringAnim with --show-bad-code: scratchpad/launcher/bad/NTQTM.java. Upstream comparison used local Lawnchair 15 (Android 15) tree at ~/Documents/Codex/2026-07-20/bang/work/lawnchair15-source.

## Structural facts
1. Launch = NTQuickstepTransitionManager.getOpeningWindowSpringAnim → configLaunchSpringAnim → RectFSpringAnim (OPEN) + anon SpringAnimRunner (FloatingIconView.update then super.onUpdate). Springs started with new PointF() from an AnimatorSet onAnimationStart; a dummy 500ms ValueAnimator in the same set gates AnimationResult finish.
2. RectFSpringAnim rewritten: 3 androidx SpringAnimations (mRectXSpring, mRectYSpring, mRectScaleAnim), swipe_up_rect_*_v3 dimens via v9.k.b. Added reverseToOpen (mIsReverse, remap via h0.h.f25379q), SMOOTH_PROGRESS_END, isAsyncAnim/isFakeRunning. Private onUpdate() builds mCurrentRect → OnUpdateListener.onUpdate(rect, progress). maybeOnEnd() when 3 ended flags set. end() touches canSkipToEnd/skipToEnd, y8.e.y(), TransitionSmoothHelper.isIntercepted().
3. Rect → surface: SpringAnimRunner.onUpdate (launch/close-by-button: uniform scale, crop, radius lerp/scale, getWindowAlpha, new SurfaceTransaction per frame → SurfaceTransactionApplier.scheduleApply); swipe-home: SwipeUpAnimationLogic.SpringAnimationRunner.onUpdate (+ mHomeAnim.setPlayFraction, HomeAnimationFactory.update), Nothing override NTLauncherSwipeHandlerV2.NTSpringAnimationRunner (adjustCorner, putData on reversed end).
4. SurfaceTransactionApplier.scheduleApply = RT frame callback + ViewRootImpl.mergeWithNextTransaction → window transform, FloatingIconView draw and blur radius in one SF transaction per launcher frame.
5. Async engine (z8.j / z8.m / a9.c) dead: q9.a.f30356b static final false. hookAsyncSprings / SPRING_HOLDER droppable.
6. Home side: y8.l.g(open): y8.w springs workspace/hotseat alpha 1↔0.5 (k 285), scale 1↔0.95 (k 600, ζ 1), HW layer; y8.j depth (k 111, ζ 1) on stateDepth; y8.y SysUiScrim. Used when y8.e.K(); else AOSP getLauncherContentAnimator / ScalingWorkspaceRevealAnim.
7. BaseDepthControllerImpl.applyDepthAndBlur: setWallpaperZoomOut binder per depth change (not frame-synced); blur via applier on "Overview Blur"/base surface; q9.a.c() gate.
8. y8.e AppAnimationController states NONE/OPEN/DRAWER_OPEN/MULTI_OPEN/REVERSE_OPEN/HOME_CLOSE/OPEN_WAITING/TOUCH_WAITING/CLOSE; f(runnable) defers recents finish in MULTI_OPEN/OPEN_WAITING; o() touch forbid; h() target release; y() interruptFromRecent; 1000ms abort in D(); y8.a click time, g() > 300ms.

## Transition table
| Transition | Driver | Clock | Written | Finish gating | Seam |
|---|---|---|---|---|---|
| Launch icon/folder/hotseat | NTAppLaunchAnimationRunner → composeIconAndWidgetLaunchSpringAnimator → configLaunchSpringAnim → RectFSpringAnim + SpringAnimRunner + FloatingIconView; home y8.e.d → y8.l.a | 3 androidx springs | leash matrix/crop/radius/alpha; FIV; y8.w; depth → zoom + blur | AnimationResult = AnimatorSet (dummy 500ms) AND RectFSpringAnim end; $7 → putData; y8.e.c0 → f0 → y8.l.f | clock: RectFSpringAnim start/end/cancel/reverseToOpen/onTargetPositionChanged; geometry: SpringAnimRunner.onUpdate; shorten dummy 500ms |
| Widget launch | same, FloatingWidgetView ($5) | same | same | same | same |
| Notification launch | SystemUI ActivityTransitionAnimator | — | — | — | separate SystemUI hook |
| Close by home button/back | WallpaperOpenLauncherAnimationRunner → createWallpaperOpenAnimations (decompile failed) → getClosingWindowAnimators → RectFSpringAnim + SpringAnimRunner anon 11/12; tryPlayNTContentCloseAnimation (dummy 350ms + y8.l.a) | springs | as launch, closing alpha | BackAnimState.applyToAnimationResult | same; start rect from TransitionSmoothHelper if interrupting a launch |
| Swipe-up home | AbsSwipeUpHandler.mCurrentShift → applyScrollAndTransform → TaskViewSimulator; release animateToProgressInternal(HOME) → createWindowAnimationToHome → RectFSpringAnim + NTSpringAnimationRunner; y8.e.c → HOME_CLOSE | finger, then springs started AT REST (new PointF(), AbsSwipeUpHandler.java:822); velocity only in animateToProgressInternal pointF (arg 5) | leash via TransformParams; mHomeAnim.setPlayFraction | spring end → onAnimationSuccess → y8.e.f → STATE_END_TARGET_ANIMATION_FINISHED → finishController(toHome) → Shell | clock RectFSpringAnim.start with stashed velocity; geometry SpringAnimationRunner.onUpdate |
| Tap same icon during close | FloatingIconView.prepareForRecentAnimReverse → NTLauncherSwipeHandlerV2.tryReverseRecentAnim → reverseToOpen(tvs.getCropRect()), y8.e.C, LAST_TASK, H(true) | retarget | isReverse remap/adjustCorner | LAST_TASK → resumeLastTask; putData (updateDuration(400)) | engine retarget; keep state calls |
| Tap other icon during close | y8.e.D OPEN_WAITING → onTasksAppeared → startOpenAppAnim (y8.e.e MULTI_OPEN) | springs | as launch | y8.e.f holds recents finish | same seam |
| Swipe during launch | interceptByRecents → cancel → $7 putData; C0438e.onAnimationCancel updateDuration; TaskViewSimulator.setTransitionData → mOpenSmoothToRecents ValueAnimator → needAnimation(f) lerp | ValueAnimator | via onBuildTargetParams | animator end → setTransitionData(null) | engine keeps last state + analytic velocity; take over needAnimation |
| Recents / back to app / quick switch | animateToProgressInternal else: mCurrentShift.animateToValue + RecentsView.onPrepareGestureEndAnimation; quick switch OverScroller → startNewTask | ValueAnimator/OverScroller | TaskViewSimulator fullScreenProgress, recentsViewScale, taskPrimaryTranslation | AnonymousClass10(endTarget) | velocity-aware spring interpolator; deform in onBuildTargetParams |
| Home → recents atomic | RecentsAtomicAnimationFactory (500ms Overshoot 1.2); y8.s.a | StateManager | views | StateManager | StateAnimationConfig |
| Launch from recents | TaskViewUtils.composeRecentsLaunchAnimator (PendingAnimation 336) | AnimatorSet | TransformParams, TaskView alpha | AnimationResult | spring interpolator; deform in TVS params |
| Drawer | AbstractStateChangeTouchController, AllAppsSwipeController, AllAppsTransitionController | APC / ValueAnimator | views, depth | StateManager | existing seams |
| Folder | Folder (+ Nothing reverseToOpen L1919) | AnimatorSet | views | — | separate |

## Proposed architecture
- A. Clock seam: RectFSpringAnim as shell around a MotionEngine. Let original construct springs (end/skipToEnd/getSpring valid) but don't run them; set mAnimsStarted, fire onAnimationStart; one Choreographer/AnimationHandler callback; per frame write mCurrentCenterX/mCurrentY/mCurrentScaleProgress (or richer state) and call private onUpdate() via cached MethodHandle; on settle set ended flags then maybeOnEnd(). Route end/cancel/reverseToOpen/onTargetPositionChanged. Keep reverseToOpen side effects (mRevertRect, mRevertRadio, mStartRect, mStartRadio, mIsReverse, y8.e.C()).
- B. Geometry seam: SpringAnimRunner.onUpdate, SwipeUpAnimationLogic.SpringAnimationRunner.onUpdate / onBuildTargetParams, TaskViewSimulator.onBuildTargetParams. Keep FIV update, setPlayFraction, mMatrix/mCropRect fields. Alternative: append engine sets to the same SurfaceTransaction in scheduleApply (later sets win).
- C. Commit: stay on SurfaceTransactionApplier; blur same transaction; wallpaper zoom separate binder (WallpaperZoomFollow).
- D. Home side: drive y8.w / y8.j from the same clock (DexQueries ZOOM / DEPTH_SPRING).
- E. Animator paths: precomputed spring as TimeInterpolator (duration = settle, initial slope = velocity).
- F. Shorten/remove dummy animators (500ms open, 350ms close) or AnimationResult waits; y8.e.o() forbids touch meanwhile.
- G. Shared engine state per task id (last rect/radius/velocity) replaces LaunchHandoff transaction sniffing.

## Risks
1. Tap-in-gap CHANGE: keep hookChangedLaunchTarget / hookLaunchAfterHomeFinish.
2. Blur frame after reverse: keep immediate clear; final engine frame radius 0.
3. Icon lost a frame: maybeOnEnd after final frame merged; keep LaunchIconLift committed-listener deferral.
4. Dexopt inlining: getCornerRadius, isEnded, isReverse, getTrackedYFromRect; deoptimize callers; test speed-profile.
5. Obfuscation drift: DexKit for y8/z8.
6. end() must snap and finish in the same call.
7. y8.e timers (1000ms abort, 300ms click, updateDuration(400)) assume Nothing durations — retest reverse/multi-open/fresh.
8. Main-thread cost: no per-frame reflection/boxing; MethodHandles; one merged transaction per frame.
9. Non-uniform matrix + crop/radius in layer space → elliptical corners; verify; aspect via crop is safe.
10. Wallpaper zoom unsynced (≥1 frame).
11. Blur cost; thermal ≥3 disables blur.
12. Swipe-home release starts springs at rest; velocity only in animateToProgressInternal pointF / setSwipeVelocity.
13. Tuning history: 0.37s critically damped spring judged slow (9a3d470); everything reverted to expo (ddbe4ba).
14. Fallback to stock on exception.
15. createWallpaperOpenAnimations not decompiled.
16. Notification launches are SystemUI.
