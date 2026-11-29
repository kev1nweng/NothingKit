package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Launcher3's depth blur (`BaseDepthControllerImpl`), shared by the features that use it: the
 * wallpaper behind the launcher window is blurred by `mMaxBlurRadius × mapDepthToBlur(depth)`, and
 * `LauncherDepthController.blurWorkspaceDepthTargets` blurs the workspace and hotseat views with a
 * `RenderEffect` of the same radius when the stable state's `shouldBlurWorkspace` says so. Nothing
 * gates all of it off with a constant (`q9.a.c()`).
 *
 * - Drawer ([DrawerBlurHook]): blur only while ALL_APPS is the current, target or stable state.
 * - Transitions ([AppTransitionBlurHook]): blur everywhere, as AOSP does: depth moves with app
 *   launches and going home (Nothing's `LauncherContentAnimManager` (`y8.l`) depth spring,
 *   BACKGROUND_APP = 0.7; AOSP's own launch depth animation is gone, `mIsAppLaunchBlurEnabled`
 *   is never read) and in overview (0.7). Shortcut launches skip Nothing's spring, so the depth
 *   only jumps to 0.7 when the launcher is hidden.
 *   Outside the drawer, a rising depth (launch, entering overview) maps to blur over its whole
 *   range (0–[FULL_BLUR_DEPTH]) instead of AOSP's 0–0.3, so the blur follows the transition
 *   instead of saturating in its first part. A falling depth (going home) clears the blur by
 *   [CLEAR_BY_DEPTH], like AOSP's home reveal (`ScalingWorkspaceRevealAnim`, blur gone in the first
 *   2/3 of 350ms): with Nothing's critically damped spring that is ≈160ms, so home is readable
 *   long before the spring's tail settles. Leaving overview (a ≈180ms linear depth tween while the
 *   cards fly out) clears over the whole fall instead. The workspace and hotseat icons are blurred too.
 */
internal object LauncherBlurGate {
    /** Depth with full blur outside the drawer (BACKGROUND_APP and OVERVIEW are 0.7). */
    private const val FULL_BLUR_DEPTH = 0.7f

    /** While depth falls, blur reaches 0 at this depth (half of [FULL_BLUR_DEPTH]). */
    private const val CLEAR_BY_DEPTH = 0.35f

    /** Last depth mapped outside the drawer and whether it was falling; main thread. */
    private var lastDepth = 0f
    private var falling = false

    @Volatile private var drawer = false
    @Volatile private var transitions = false
    private var baseInstalled = false
    private var transitionsInstalled = false

    /** Whether a depth controller's launcher is in, entering or leaving the drawer. */
    @Volatile private var drawerCheck: ((Any) -> Boolean)? = null
    private fun inDrawer(controller: Any) = drawerCheck?.invoke(controller) ?: false

    /** A depth controller's launcher's current stable state. */
    @Volatile private var stableOf: ((Any) -> Any?)? = null

    /** Whether the depth being applied leaves overview; main thread, set around each apply. */
    private var applyingFromOverview = false

    /** Whether the depth being applied belongs to the drawer; main thread, set around each apply. */
    private var applyingDrawer = false

    /** Installs the gate for one user: the drawer ([forDrawer]) or app transitions. */
    fun install(ctx: HookContext, forDrawer: Boolean) {
        if (forDrawer) drawer = true else transitions = true
        val (base, extra) = synchronized(this) {
            val base = !baseInstalled
            val extra = !forDrawer && !transitionsInstalled
            baseInstalled = true
            if (!forDrawer) transitionsInstalled = true
            base to extra
        }
        if (base) installBase(ctx)
        if (extra) installTransitions(ctx)
    }

    private fun installBase(ctx: HookContext) {
        val gate = ctx.findClassOrNull("q9.a")?.getDeclaredMethod("c")
            ?.takeIf { it.returnType == Boolean::class.javaPrimitiveType && it.parameterCount == 0 }
            ?: error("q9.a.c() not found")
        ctx.module.hook(gate).intercept { false }
        val depthController = ctx.findClass("com.android.quickstep.util.BaseDepthControllerImpl")
        val launcherDepth = ctx.findClass("com.android.launcher3.statehandlers.LauncherDepthController")
        listOf(depthController, launcherDepth, ctx.findClass("com.android.launcher3.uioverrides.QuickstepLauncher"))
            .flatMap { it.declaredMethods.asList() }
            .forEach { runCatching { ctx.deoptimize(it) } }

        val allApps = ctx.findClass("com.android.launcher3.LauncherState").getField("ALL_APPS").get(null)
        val container = depthController.declaredFields.first { it.name == "mContainer" }.apply { isAccessible = true }
        val getStateManager = ctx.findClass("com.android.launcher3.statemanager.StatefulContainer").getMethod("getStateManager")
        val stateManager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
        val getState = stateManager.getMethod("getState")
        val getTarget = stateManager.getMethod("getTargetState")
        val getStable = stateManager.getMethod("getCurrentStableState")
        // Stable state too: closing from the drawer, state and target are already NORMAL.
        stableOf = { controller -> getStateManager.invoke(container.get(controller))?.let { getStable.invoke(it) } }
        drawerCheck = { controller ->
            val manager = getStateManager.invoke(container.get(controller))
            manager != null && (getState.invoke(manager) === allApps || getTarget.invoke(manager) === allApps ||
                getStable.invoke(manager) === allApps)
        }

        ctx.module.hook(depthController.getDeclaredMethod("shouldBlur")).intercept { chain ->
            val blur = chain.proceed() as Boolean
            blur && (transitions || (drawer && inDrawer(chain.thisObject)))
        }
    }

    private fun installTransitions(ctx: HookContext) {
        val depthController = ctx.findClass("com.android.quickstep.util.BaseDepthControllerImpl")
        val launcherState = ctx.findClass("com.android.launcher3.LauncherState")
        val allApps = launcherState.getField("ALL_APPS").get(null)
        val overview = launcherState.getField("OVERVIEW").get(null)

        val apply = depthController.declaredMethods.single { it.name == "applyDepthAndBlur" && it.parameterCount == 3 }
        ctx.module.hook(apply).intercept { chain ->
            val outer = applyingDrawer
            val outerOverview = applyingFromOverview
            applyingDrawer = drawer && inDrawer(chain.thisObject)
            applyingFromOverview = stableOf?.invoke(chain.thisObject) === overview
            try {
                chain.proceed()
            } finally {
                applyingDrawer = outer
                applyingFromOverview = outerOverview
            }
        }
        val map = depthController.getDeclaredMethod("mapDepthToBlur", Float::class.javaPrimitiveType)
        ctx.deoptimize(map)
        ctx.module.hook(map).intercept { chain ->
            if (applyingDrawer) return@intercept chain.proceed()
            val depth = chain.getArg(0) as Float
            if (depth < lastDepth) falling = true else if (depth > lastDepth) falling = false
            lastDepth = depth
            // Overview → home is a short linear tween, not the spring's long tail: clear over all of it.
            val from = if (falling && !applyingFromOverview) CLEAR_BY_DEPTH else 0f
            ((depth - from) / (FULL_BLUR_DEPTH - from)).coerceIn(0f, 1f)
        }

        // Icons: the base implementation serves every stable state but ALL_APPS (which keeps its own).
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        ctx.module.hook(launcherState.getDeclaredMethod("shouldBlurWorkspace", launcher, launcherState)).intercept { chain ->
            chain.getArg(1) !== allApps || chain.proceed() as Boolean
        }
    }
}
