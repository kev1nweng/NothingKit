# NothingKit

Xposed module for Nothing OS (Nothing / CMF phones), built on the **modern libxposed API** (`io.github.libxposed:api`, API 101–102). Targets Vector / LSPosed 2. The legacy `de.robv.android.xposed` API is intentionally not used.

## Build

- `./gradlew :app:assembleDebug` — debug APK. `./gradlew :app:assembleRelease` — R8-minified, debug-signed for now.
- AGP 9.5 with built-in Kotlin (do not add `org.jetbrains.kotlin.android`), Gradle 9.6.1 wrapper, versions in `gradle/libs.versions.toml`.
- compileSdk is 37.2 because libxposed 102 and Compose BOM 2026.11 require it; minSdk 34, targetSdk 36.
- No tests or device in CI; verify hooks on a real device via `adb logcat -s NothingKit`.

## Architecture

- `META-INF/xposed/java_init.list` names the entry class `xposed.NothingKitModule`. If it is renamed or moved, update that file; R8 rewrites it via `-adaptresourcefilecontents`.
- `module.prop`: minApiVersion/targetApiVersion. Don't call API 102-only methods (`HookHandle.getId`, hot reload, `HookBuilder.setId`) unless `minApiVersion` is raised to 102.
- `scope.list` is the recommended scope; every package a hook targets must be listed there and in `shared.Packages`.
- A feature = a `shared.Feature` (metadata, pref key, target packages) + a `xposed.Hook` implementation registered in `HookRegistry`. The entry class filters by `isFirstPackage` and target package, reads the toggle from remote preferences (group `ModulePrefs.GROUP`), and installs each hook inside `runCatching` so one broken hook cannot take down the process.
- Settings UI (`ui/`) is Material 3 with dynamic color (`ui/theme`). Features are grouped by `shared.Category`; every feature has its own switch. The "重启 SystemUI" action uses `su`.
- `xposed/util/`: `ComposeReflect` calls Compose functions in the target classloader (mangled names like `padding-qDBjuR0`); `HostResources` reads the target app's dimens at call time.
- Nothing OS 5.0 SystemUI lockscreen is fully Compose (Android 17 scene container). Element providers live in `com.android.systemui.keyguard.ui.composable.elements`. Every lockscreen element renders through `LockscreenScopeImpl.LockscreenElement(key, modifier)`; use `hooks/systemui/LockscreenElements.hookModifier` to change one element by its ElementKey. Hook composables by modifying their `Modifier` argument or return value; call `HookContext.deoptimize` on callers of small private helpers. Nothing's lockscreen grid unit is `keyguard_status_view_bottom_margin` (29px).
- To investigate SystemUI: pull `/system_ext/priv-app/SystemUI/SystemUI.apk`, `jadx --no-res`, `aapt2 dump resources` for dimen values, and `uiautomator dump` on the lockscreen for live bounds.
- The gesture navigation handle is NOT SystemUI: the nav bar window is Nothing Launcher's taskbar (`com.android.launcher3.taskbar.StashedHandleView`). A feature spanning processes uses one `Hook` per process and overrides `Hook.targets`. Its size comes from the outline provider `StashedHandleViewController$1.getOutline`, where Nothing hardcodes 48dp × 4dp instead of AOSP's `mStashedHandleWidth`.
- Debug builds include `debug/DebugPrefsReceiver` (DUMP-protected) to set a feature toggle from adb while the phone is locked; see README. Enable `debug_allow_secure_capture` to screenshot the bouncer (FLAG_SECURE is cleared in `NotificationShadeWindowControllerImpl.applyWindowLayoutParams`).
- adb shell on the test phone runs as root (KernelSU): post test notifications as `su 2000 -c "cmd notification post …"`, root-posted ones are dropped.
- Bouncer is Compose (`com.android.systemui.bouncer.ui.composable`). Compose lambdas in `ComposableSingletons$…` have hash-based names (e.g. `lambda__249896952$lambda$9`) that can change between OS builds; hooks targeting them must fail loudly.
- `shared/` must stay free of Xposed and UI imports: it is used both in the module app and in hooked processes.
- `libxposed:api` is `compileOnly` (the framework provides it); `libxposed:service` is bundled and only used by the settings UI.

## Conventions

- Kotlin, official code style. Hooks live in `xposed/hooks/<target>/`, one feature per file, named `<Something>Hook`.
- Nothing OS classes are obfuscated or change between releases: resolve them with `findClassOrNull` and degrade gracefully; log with `HookContext.log`/`logError` (tag `NothingKit`).
- Pref keys are a stable contract with users' saved settings — never rename a shipped key.
- To move a Compose element by a distance only known after layout, append `onGloballyPositioned { … }.offset { state }` to its Modifier (see `BouncerEmergencyAlignHook`): build the `Function1` lambdas with `java.lang.reflect.Proxy` against the target's `kotlin.jvm.functions.Function1`, and keep the shift in a `mutableStateOf` from the target classloader so writes re-place the element. UDFPS location comes from `FingerprintManager.getSensorPropertiesInternal()`.
- Lockscreen → bouncer is an STL overlay transition (`scene/ui/composable/transitions/ToBouncerTransitionKt`): swipe distance is half the content height, content translation is `FromBouncerTransitionKt.getBOUNCER_INITIAL_TRANSLATION` (48dp). Released swipes go through `SwipeAnimation.animateOffset(…, spec = null, …)` → `ScrollOffsetTargetAnimationKt.animateToScrollOffsetTarget` (decay + `motionScheme.slowSpatialSpec()`); `BouncerSwipeFollowHook` swaps in its own tween there. Verify motion with `adb shell input motionevent DOWN/MOVE/UP` and `screenrecord` + ffmpeg frames.
- Nothing's AOD setting picks one of three keyguard paths: AOD off (`doze_always_on=0`) runs LOCKSCREEN ↔ DOZING; AOD on (`aod_display_mode` 0 all-day / 1 scheduled / 2 tap) runs LOCKSCREEN ↔ AOD, and when `AODController.shouldShowAODView()` is false (outside the schedule, battery saver) Nothing hides the keyguard root via `KeyguardRootViewVisibilityController.setVisibility(INVISIBLE)` while asleep. Test all three when touching wake/sleep. Wake animation flows are built in `*ToLockscreenTransitionViewModel` via `KeyguardTransitionAnimationFlow.FlowBuilder.sharedFlow*-74qcysc$default`; `LockscreenWakeAnimationHook` swaps their `onStep`. With AOD off the rise is instead the burn-in `graphicsLayer` (`BurnInModifiersKt.burnInAware$lambda$0`), lerped by FAST_OUT_SLOW_IN in `AodBurnInViewModel`. On sleep every lockscreen element is hidden by its own doze gate, so the hook fades a snapshot of the shade window instead. Animator duration scale also slows these; reset it with `settings put global animator_duration_scale 1` (deleting the setting does not reset the live value).
- Lockscreen widgets (`com.nothing.cardhost.CardWidgetHostView`) swap between normal (1) and AOD "simple" (2) content views in `switchStyle`, driven by `NTWidgetHostController.switchHostViewsStyle`; on wake from AOD the widget container also fades in via `NTWidgetContainerViewModel.wakeAlpha`, applied in `NTWidgetElementProvider`'s `NTWidget$lambda$12$lambda$11`. `WidgetAodCrossfadeHook` crossfades the swap with a snapshot in the parent overlay.
- Launcher window transitions: app open (`NTQuickstepTransitionManager.getOpeningWindowSpringAnim`) and swipe-to-home use `RectFSpringAnim`, three androidx `SpringAnimation`s (stock ≈360ms / 440ms to settle); an async variant is obfuscated `z8.j` with `z8.m` spring holders. Swipe release to recents/app animates `mCurrentShift` with the duration/interpolator passed to `AbsSwipeUpHandler.animateToProgressInternal` (300ms); launching from recents is `TaskViewUtils.composeRecentsLaunchAnimator` (336ms). `LauncherAnimExpoHook` time-drives the springs and replaces the rest.
