package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries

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
 *   cards fly out) clears over the whole fall instead. A depth on the window's tween
 *   ([depthTweened], [LauncherAnimExpoHook]) falls on easeOutExpo (half gone in ≈50ms) while the
 *   home icons crossfade in on a smoothstep: following the depth, the blur was gone before the icons
 *   showed. With the icons visible under the gesture ([HomePeek]) the blur follows the depth like the
 *   zoom; when they were hidden at the release ([iconsHiddenAtRelease]) it clears on their own
 *   smoothstep instead ([LauncherAnimExpoHook.CROSSFADE_PART]
 *   of [LauncherAnimExpoHook.DURATION_MS] from the fall's start), so the icons fade in blurred and
 *   sharpen as they land. Not longer: Nothing's spring stops (depth 0) once the tween's tail is
 *   below its threshold, ≈350ms in, and a blur still left was cut. The workspace and hotseat icons
 *   are blurred too.
 */
internal object LauncherBlurGate {
    /** Depth with full blur outside the drawer (BACKGROUND_APP and OVERVIEW are 0.7). */
    private const val FULL_BLUR_DEPTH = 0.7f

    /** While depth falls, blur reaches 0 at this depth (half of [FULL_BLUR_DEPTH]). */
    private const val CLEAR_BY_DEPTH = 0.35f

    /** Whether Nothing's depth spring runs the window's tween ([LauncherAnimExpoHook]). */
    @Volatile var depthTweened = false

    /** Whether the home icons were (mostly) hidden when the last swipe was released home. */
    @Volatile var iconsHiddenAtRelease = false

    /** Last depth mapped outside the drawer and whether it was falling; main thread. */
    private var lastDepth = 0f
    /** The launcher's depth controller, from its last blur update. */
    @Volatile
    private var lastDepthController: java.lang.ref.WeakReference<Any>? = null

    private var falling = false

    /** Uptime (ms) and depth when the current fall started. */
    private var fallStart = 0L
    private var fallFrom = 0f

    @Volatile private var drawer = false
    @Volatile private var transitions = false
    private var baseInstalled = false
    private var transitionsInstalled = false

    /** Whether a depth controller's launcher is in, entering or leaving the drawer. */
    @Volatile private var drawerCheck: ((Any) -> Boolean)? = null
    private fun inDrawer(controller: Any) = drawerCheck?.invoke(controller) ?: false

    /** A depth controller's launcher's current stable state. */
    @Volatile private var stableOf: ((Any) -> Any?)? = null

    /** A depth controller's launcher's current, target and stable states. */
    @Volatile private var statesOf: ((Any) -> List<Any?>)? = null

    /** Whether the depth being applied leaves overview; main thread, set around each apply. */
    private var applyingFromOverview = false

    /** Whether the depth being applied belongs to the drawer; main thread, set around each apply. */
    private var applyingDrawer = false

    /** Whether the depth being applied belongs to arranging the home screen; main thread. */
    private var applyingArrange = false

    /**
     * Home-screen arranging states: dragging an icon (spring-loaded, depth 0.15), edit mode (0.15),
     * folders, and the swipe-up hint (0.05). AOSP doesn't blur them; with the transition mapping
     * they got ≈20% blur on the wallpaper and the workspace icons around a lifted icon.
     */
    private val ARRANGE_STATES = listOf(
        "SPRING_LOADED", "EDIT_MODE", "FOLDER_SPRING_LOADED", "FOLDER_STATE", "DESKTOP_DRAG_MODE",
        "HINT_STATE", "HINT_STATE_TWO_BUTTON",
    )

    /**
     * The deepest arranging state (spring-loaded / edit mode, 0.15): an arranging state removes
     * only the blur of its own depth. Depth above that is left from the transition before (a swipe
     * up from home right after closing an app enters HINT_STATE at 0.4): zeroing it showed the
     * home screen sharp and unzoomed for a few frames between two blurred ones.
     */
    private const val ARRANGE_DEPTH = 0.15f

    /**
     * Nothing's folder states have a depth of their own (0.5, `rd.b`): only depth above it is a
     * transition's. The open folder is drawn in the launcher window, under the one-layer blur's
     * anchor, so taking 0.5 for a transition's leftover blurred the folder with everything else.
     */
    private val FOLDER_STATES = listOf("FOLDER_STATE", "FOLDER_SPRING_LOADED")
    private const val FOLDER_DEPTH = 0.5f

    private var oneLayer: OneLayerBlur? = null

    /**
     * The launcher is in, or going to / from, a state of its own (the drawer, a folder, arranging):
     * the depth controller's current, target or stable state, read at its last depth change.
     */
    @Volatile var hostState = false
        private set

    /** The blur is on the one layer over the launcher's content ([DirectorDrive]'s mode readback). */
    fun oneLayerActive(): Boolean = oneLayer?.active ?: false

    /** The one layer was asked for and has a surface: whether a mode switch can happen at all. */
    fun oneLayerPossible(): Boolean = oneLayer?.possible ?: false

    private var currentBlurField: java.lang.reflect.Field? = null
    private var containerField: java.lang.reflect.Field? = null

    private var applyNow: java.lang.reflect.Method? = null

    /**
     * The blur clears on a clock (the icons' crossfade) rather than the depth: it moves only when
     * the radius is mapped again, and a depth that settled first (the swipe home's spring, a
     * landing) left it a few px short of 0 for good. [DirectorDrive] re-applies while this holds.
     */
    @Volatile var timedClear = false
        private set

    /** Re-applies the depth and blur now (the director's radius moved without a depth change). */
    fun reapply() {
        val c = lastDepthController?.get() ?: return
        runCatching { applyNow?.invoke(c) }
    }

    private var applyForced: java.lang.reflect.Method? = null
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val reassertRun = Runnable { reassertNow() }

    /**
     * A blur write applied outside the launcher's frame queue (an immediate clear, the window
     * channel's flush while no frame comes) reaches SurfaceFlinger before any earlier frame still
     * on its way (held in a transition's sync group: an unlock); that frame's radius then lands
     * last. The host keeps its own value (`mCurrentBlur`) and skips equal writes, so the stale
     * radius stayed for good (the wallpaper blurred at 19 px at rest, the icons sharp). So after
     * such a write the host's current blur is written again through its own frame queue, which
     * BLASTBufferQueue orders after every earlier frame.
     */
    fun reassert(delayMs: Long = REASSERT_MS) {
        // Its own write while the window is stopped is applied directly too: no loop.
        if (applyForced == null || reasserting) return
        mainHandler.removeCallbacks(reassertRun)
        mainHandler.postDelayed(reassertRun, delayMs)
    }

    private fun reassertNow() {
        val c = lastDepthController?.get() ?: return
        reasserting = true
        try {
            runCatching { applyForced?.invoke(c, null, false, false) }
        } finally {
            reasserting = false
        }
        LauncherTrace.log { "blur gate: blur re-applied in frame order" }
    }

    /** Inside [reassertNow]: the write it makes is its own (the window channel does not echo it). */
    var reasserting = false
        private set

    private const val REASSERT_MS = 50L
    private const val BLUR_HANDLES = 4
    private const val RESUME_REASSERT_MS = 300L

    /** The launcher of the last depth update ([DirectorDrive] reads its home screen outside swipes). */
    fun launcher(): Any? = runCatching { lastDepthController?.get()?.let { containerField?.get(it) } }.getOrNull()
    private var maxBlurField: java.lang.reflect.Field? = null

    /** The host's blur as applied last, as seen ([toPerceived] of its radius; [DirectorDrive]'s readback). */
    fun blurFraction(): Float = runCatching {
        val c = lastDepthController?.get() ?: return 0f
        val max = maxBlurField?.getInt(c) ?: return 0f
        if (max <= 0) 0f else toPerceived((currentBlurField?.getInt(c) ?: 0).toFloat() / max, max)
    }.getOrDefault(0f)

    private var blurSurfaceField: java.lang.reflect.Field? = null

    /**
     * Our own handles of the last blur layers the launcher made: a layer whose removal was lost
     * (dropped with a frame, overtaken by a held one) keeps its radius off the launcher's books,
     * and the launcher's own handle is released with the removal, so nothing could reach it.
     */
    private val blurHandles = ArrayDeque<android.view.SurfaceControl>()
    private var normalState: Any? = null
    private var setRadius: java.lang.reflect.Method? = null

    /** Recoveries of a blur left at rest whose radius the launcher itself still counted (health report). */
    var restHealed = 0
        private set

    private fun keepHandle(layer: android.view.SurfaceControl) = runCatching {
        val copy = android.view.SurfaceControl::class.java
            .getConstructor(android.view.SurfaceControl::class.java, String::class.java)
            .newInstance(layer, "NothingKit blur handle") as android.view.SurfaceControl
        blurHandles.addLast(copy)
        // Each handle keeps its layer's memory alive (offscreen once removed): only the last few.
        while (blurHandles.size > BLUR_HANDLES) blurHandles.removeFirst().release()
    }

    /**
     * The home screen at rest (NORMAL, nothing clearing; the caller knows no finger, gesture or
     * transition is on) has no blur anywhere. A radius left over (a frame held in an unlock's sync
     * group landing over our clear, a lost removal) blurred the whole home screen until something
     * made the launcher write its blur again, and the launcher skips writes equal to what it last
     * wrote. So every blur layer we know of is set to 0 directly, then the launcher's own value is
     * written again in its frame order. Returns whether the launcher itself still counted a blur.
     */
    fun clearAtRest(): Boolean {
        fun skip(why: String): Boolean {
            LauncherTrace.log { "blur gate: rest check skipped, $why" }
            return false
        }
        val c = lastDepthController?.get() ?: return skip("no depth controller")
        if (timedClear || applyingDrawer) return skip("clearing")
        val normal = normalState ?: return skip("no state")
        val states = statesOf?.invoke(c).orEmpty()
        if (states.isEmpty() || !states.all { it === normal }) return skip("states $states")
        val radius = setRadius ?: return skip("no setter")
        // A bottom sheet (the widget picker) blurs the home screen in NORMAL through its own depth.
        val widget = depthValue(c, "widgetDepth")
        if (widget == null || widget > 1e-3f) return skip("widget depth $widget")
        // NORMAL's own depth is 0: one left above it (a spring cut off, a lost end) would only
        // write its radius back, so it is brought to rest through the launcher.
        val state = depthValue(c, "stateDepth") ?: 0f
        if (state > 1e-3f) {
            restHealed++
            runCatching { depthProperty(c, "stateDepth")?.let { it.javaClass.getMethod("setValue", Float::class.javaPrimitiveType).invoke(it, 0f) } }
            LauncherTrace.log { "blur gate: rest check, state depth $state at rest, set to 0" }
        }
        val counted = currentBlurField?.getInt(c) ?: 0
        val layers = (listOf(blurSurfaceField?.get(c), baseSurfaceField?.get(c)) + blurHandles)
            .filterIsInstance<android.view.SurfaceControl>().filter { it.isValid }
        android.view.SurfaceControl.Transaction().use { t ->
            layers.forEach { radius.invoke(t, it, 0) }
            t.apply()
        }
        if (counted > 0) {
            if (state <= 1e-3f) restHealed++
            runCatching { applyNow?.invoke(c) }
        }
        reassert()
        LauncherTrace.log { "blur gate: rest check, ${layers.size} layers to 0, launcher counted $counted" }
        return counted > 0 || state > 1e-3f
    }

    private fun depthProperty(controller: Any, name: String): Any? {
        var k: Class<*>? = controller.javaClass
        while (k != null) {
            val field = k.declaredFields.firstOrNull { it.name == name }
            if (field != null) return runCatching { field.apply { isAccessible = true }.get(controller) }.getOrNull()
            k = k.superclass
        }
        return null
    }

    private fun depthValue(controller: Any, name: String): Float? = runCatching {
        depthProperty(controller, name)?.let { it.javaClass.getMethod("getValue").invoke(it) as Float }
    }.getOrNull()
    private var baseSurfaceField: java.lang.reflect.Field? = null

    /**
     * Where [HomeDim] hangs: over the blur, whichever layer carries it. On the one layer, a child
     * of AOSP's blur surface (above the blur, under the anchor, so over icons and wallpaper);
     * otherwise a child of the launcher window under its content (z −1: over the wallpaper,
     * under the cards), which the window's own background blur then covers too (a uniform layer
     * blurs to itself).
     */
    /** The launcher window's surface, for the dim at z −1 (below its content). */
    fun dimBase(): Pair<android.view.SurfaceControl, Int>? = runCatching {
        val c = lastDepthController?.get() ?: return null
        val base = baseSurfaceField?.get(c) as? android.view.SurfaceControl
        if (base != null && base.isValid) base to -1 else null
    }.getOrNull()

    private var overrideSurfaceField: java.lang.reflect.Field? = null

    /**
     * The window surface and the surface whose background blur is the home screen's: the base
     * surface, or an override (overview's live tile puts the blur on the app's task surface,
     * under the whole launcher window).
     */
    fun blurCarrier(): Pair<android.view.SurfaceControl, android.view.SurfaceControl>? = runCatching {
        val c = lastDepthController?.get() ?: return null
        val base = baseSurfaceField?.get(c) as? android.view.SurfaceControl ?: return null
        if (!base.isValid) return null
        val over = overrideSurfaceField?.get(c) as? android.view.SurfaceControl
        base to (over?.takeIf { it.isValid } ?: base)
    }.getOrNull()

    fun dimParent(): Pair<android.view.SurfaceControl, Int>? = runCatching {
        val c = lastDepthController?.get() ?: return null
        val blur = blurSurfaceField?.get(c) as? android.view.SurfaceControl
        if (blur != null && blur.isValid && oneLayerActive()) return blur to 1
        val base = baseSurfaceField?.get(c) as? android.view.SurfaceControl
        if (base != null && base.isValid) base to -1 else null
    }.getOrNull()

    /**
     * `setupBlurSurface` makes a new "Overview Blur" layer without a parent and moves it under the
     * launcher window in the transaction it returns (applied with the launcher's next frame): the
     * dim joins it there ([HomeDim.joinNewBlur]). Private, so its callers are deoptimized.
     */
    private fun dimFollowsNewBlur(ctx: HookContext, depthController: Class<*>, blurSurface: java.lang.reflect.Field) {
        val setup = depthController.getDeclaredMethod("setupBlurSurface")
        val txField = ctx.findClass("com.android.quickstep.util.SurfaceTransaction").getDeclaredField("mTransaction").apply { isAccessible = true }
        listOf(
            runCatching { depthController.getDeclaredMethod("setBaseSurface", android.view.SurfaceControl::class.java) }.getOrNull(),
            runCatching {
                depthController.getDeclaredMethod("setBaseSurfaceOverride", android.view.SurfaceControl::class.java, Boolean::class.javaPrimitiveType)
            }.getOrNull(),
        ).filterNotNull().forEach(ctx::deoptimize)
        val baseSurface = depthController.getDeclaredField("mBaseSurface").apply { isAccessible = true }
        ctx.module.hook(setup).intercept { chain ->
            val before = blurSurface.get(chain.thisObject)
            val result = chain.proceed()
            val after = blurSurface.get(chain.thisObject) as? android.view.SurfaceControl
            if (result != null && after != null && after !== before) {
                keepHandle(after)
                // Until the launcher's frame lands, the new layer is a shown display root, and a
                // radius applied directly meanwhile (WindowChannel's flush after 100 ms without a
                // frame, a write while stopped, a reassert) blurred the whole display, apps
                // included, until the held frame finally came. Placed under the window now (empty, a
                // new layer has no radius: nothing shows), such a radius only blurs behind the window.
                runCatching {
                    val base = baseSurface.get(chain.thisObject) as? android.view.SurfaceControl
                    if (base != null && base.isValid && after.isValid) {
                        android.view.SurfaceControl.Transaction().reparent(after, base).apply()
                    }
                }.onFailure { ctx.logError("Launcher blur: a new blur layer stays unparented until the next frame", it) }
                runCatching { HomeDim.joinNewBlur(txField.get(result) as android.view.SurfaceControl.Transaction, after) }
                    .onFailure { ctx.logError("Home dim: not moved with a new blur layer", it) }
            }
            // The home layer goes under the blur's new carrier in the same transaction.
            if (result != null) runCatching { HomeLayer.followCarrier(txField.get(result) as android.view.SurfaceControl.Transaction) }
                .onFailure { ctx.logError("Home layer: not moved with the blur's carrier", it) }
            result
        }
    }

    /** While on the one layer: the launcher window's surface and the blur's anchor under it, to draw above ([TipLift]). */
    fun liftTarget(): Pair<android.view.SurfaceControl, android.view.SurfaceControl>? = oneLayer?.liftTarget()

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
        // Nothing's constant blur gate (`q9.a.c()` on this build), found by DexKit.
        val gate = ctx.dex(DexQueries.BLUR_GATE).method("gate")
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
        statesOf = { controller ->
            getStateManager.invoke(container.get(controller))?.let {
                listOf(getState.invoke(it), getTarget.invoke(it), getStable.invoke(it))
            } ?: emptyList()
        }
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

        val arrange = ARRANGE_STATES.mapNotNull { name ->
            runCatching { launcherState.getField(name).get(null) }.getOrNull()
        }.toSet()
        val hints = listOf("HINT_STATE", "HINT_STATE_TWO_BUTTON").mapNotNull { name ->
            runCatching { launcherState.getField(name).get(null) }.getOrNull()
        }.toSet()
        val folders = FOLDER_STATES.mapNotNull { name ->
            runCatching { launcherState.getField(name).get(null) }.getOrNull()
        }.toSet()

        val apply = depthController.declaredMethods.single { it.name == "applyDepthAndBlur" && it.parameterCount == 3 }
        applyForced = apply.apply { isAccessible = true }
        val unify = runCatching { OneLayerBlur(ctx, depthController) }
            .onFailure { ctx.logError("One-layer launcher blur unavailable; icons blur on their own", it) }.getOrNull()
        oneLayer = unify
        val currentBlur = depthController.getDeclaredField("mCurrentBlur").apply { isAccessible = true }
        currentBlurField = currentBlur
        applyNow = runCatching { depthController.getDeclaredMethod("applyDepthAndBlur").apply { isAccessible = true } }.getOrNull()
        containerField = runCatching { depthController.getDeclaredField("mContainer").apply { isAccessible = true } }.getOrNull()
        maxBlurField = runCatching { depthController.getDeclaredField("mMaxBlurRadius").apply { isAccessible = true } }.getOrNull()
        val depthField = depthController.getDeclaredField("mDepth").apply { isAccessible = true }
        val blurSurface = depthController.getDeclaredField("mBlurSurface").apply { isAccessible = true }
        val baseSurface = depthController.getDeclaredField("mBaseSurface").apply { isAccessible = true }
        blurSurfaceField = blurSurface
        baseSurfaceField = baseSurface
        overrideSurfaceField = runCatching { depthController.getDeclaredField("mBaseSurfaceOverride").apply { isAccessible = true } }.getOrNull()
        runCatching { dimFollowsNewBlur(ctx, depthController, blurSurface) }
            .onFailure { ctx.logError("Home dim: not moved with new blur layers", it) }
        val setBlurRadius = android.view.SurfaceControl.Transaction::class.java
            .getMethod("setBackgroundBlurRadius", android.view.SurfaceControl::class.java, Int::class.javaPrimitiveType)
        setRadius = setBlurRadius
        normalState = ctx.findClass("com.android.launcher3.LauncherState").getField("NORMAL").get(null)
        fun clearNow(controller: Any) = runCatching {
            val surface = (blurSurface.get(controller) ?: baseSurface.get(controller)) as? android.view.SurfaceControl
            if (surface != null && surface.isValid) {
                android.view.SurfaceControl.Transaction().use { t -> setBlurRadius.invoke(t, surface, 0); t.apply() }
                reassert()
            }
        }.onFailure { ctx.logError("Immediate blur clear failed", it) }
        // Locked from the home screen with its blur still clearing (a swipe home, then the power
        // key within a moment): a stopped launcher draws no frame, so the radius stayed where it
        // was on the window surface it keeps (`LauncherKeepSurface`), and the next unlock to home
        // showed the whole screen blurred until the launcher's first frame. At rest the home screen
        // has no blur: cleared directly at the stop, and again at the start that the unlock brings.
        runCatching {
            val launcherClass = ctx.findClass("com.android.launcher3.Launcher")
            val normal = ctx.findClass("com.android.launcher3.LauncherState").getField("NORMAL").get(null)
            var stoppedAtHome = false
            ctx.module.hook(launcherClass.getDeclaredMethod("onStop")).intercept { chain ->
                chain.proceed().also {
                    runCatching {
                        val activity = chain.thisObject as android.app.Activity
                        val interactive = activity.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
                        val controller = lastDepthController?.get()
                        if (!interactive && controller != null && statesOf?.invoke(controller)?.all { it === normal } == true) {
                            stoppedAtHome = true
                            if (currentBlur.getInt(controller) > 0) {
                                LauncherTrace.log { "blur gate: locked at home with blur ${currentBlur.getInt(controller)}, cleared" }
                                clearNow(controller)
                            }
                        }
                    }
                }
            }
            ctx.module.hook(launcherClass.getDeclaredMethod("onStart")).intercept { chain ->
                chain.proceed().also {
                    if (stoppedAtHome) {
                        stoppedAtHome = false
                        val controller = lastDepthController?.get()
                        if (controller != null && statesOf?.invoke(controller)?.all { it === normal } == true) clearNow(controller)
                    }
                }
            }
        }.onFailure { ctx.logError("Blur gate: blur not cleared when locked at home", it) }
        // Resumed (an unlock, a return home): whatever a stopped window applied directly may have
        // been overtaken by a frame held until now.
        runCatching {
            ctx.module.hook(ctx.findClass("com.android.launcher3.Launcher").getDeclaredMethod("onResume")).intercept { chain ->
                chain.proceed().also { reassert(RESUME_REASSERT_MS) }
            }
        }.onFailure { ctx.logError("Blur gate: no re-apply on resume", it) }
        // Finishing a recents transition back to the app (a swipe home reversed by a tap on the
        // app's icon, or released back): the shell's finish raises the app above home before the
        // launcher's next frame, so any blur still on home's layer would cover the app for a frame.
        ctx.findClass("com.android.quickstep.RecentsAnimationController").declaredMethods
            .filter { it.name == "finishController" && it.parameterTypes.firstOrNull() == Boolean::class.javaPrimitiveType }
            .forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    val controller = lastDepthController?.get()
                    if (chain.getArg(0) == false && controller != null && currentBlur.getInt(controller) > 0) clearNow(controller)
                    chain.proceed()
                }
            }
        ctx.module.hook(apply).intercept { chain ->
            lastDepthController = java.lang.ref.WeakReference(chain.thisObject)
            val blurBefore = currentBlur.getInt(chain.thisObject)
            val outer = applyingDrawer
            val outerOverview = applyingFromOverview
            val outerArrange = applyingArrange
            // Called every frame while the depth moves: the state manager is asked once.
            val states = statesOf?.invoke(chain.thisObject).orEmpty()
            applyingDrawer = drawer && allApps in states
            applyingFromOverview = states.getOrNull(2) === overview
            applyingArrange = states.any { it in arrange }
            // The swipe-up hint only scales the icons (the layer draws that); the others hide them.
            hostState = allApps in states || states.any { it in arrange && it !in hints } || states.any { it in folders }
            val own = if (states.any { it in folders }) FOLDER_DEPTH else ARRANGE_DEPTH
            val leftover = depthField.getFloat(chain.thisObject) > own + 1e-3f
            if (unify != null && !unify.switching) runCatching {
                unify.update(chain.thisObject, !applyingDrawer && (!applyingArrange || leftover) && overview !in states)
            }.onFailure { ctx.logError("One-layer launcher blur failed", it) }
            try {
                // The third argument skips a radius change under 1dp (3 px here) and catches up
                // only at the full radius: with the blur bound to the window's spring, whose tail
                // is slow, an open sat at 84 and 87 px for ≈100–200 ms each and then stepped to 90.
                // Outside the drawer every change is applied (each frame writes a blur anyway).
                if (!applyingDrawer && chain.getArg(2) == true) {
                    val args = chain.args.toTypedArray()
                    args[2] = false
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            } finally {
                applyingDrawer = outer
                applyingFromOverview = outerOverview
                applyingArrange = outerArrange
                // Blur cleared: apply it now, not with the launcher's next frame. At the end of a
                // reversed swipe home (a tap on the app's icon mid-flight) the launcher draws no
                // more frames, and the shell's finish raised the app while the 0 radius was still
                // pending: one frame of the app blurred full screen.
                if (blurBefore > 0 && currentBlur.getInt(chain.thisObject) == 0) clearNow(chain.thisObject)
            }
        }
        val map = depthController.getDeclaredMethod("mapDepthToBlur", Float::class.javaPrimitiveType)
        ctx.deoptimize(map)
        // Every result goes through the director (M3): its radius while it owns it; the host's mapping is its truth (§6.3).
        // Everything up to here is perceived blur; what the host multiplies by its maximum radius is the radius ([toRadius]).
        ctx.module.hook(map).intercept { chain ->
            val perceived = mapPerceived(chain)
            // Static: the maximum radius is the last applying controller's.
            val max = runCatching { lastDepthController?.get()?.let { maxBlurField?.getInt(it) } }.getOrNull() ?: 0
            toRadius(perceived, max)
        }

        // Icons: the base implementation serves every stable state but ALL_APPS (which keeps its own).
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        ctx.module.hook(launcherState.getDeclaredMethod("shouldBlurWorkspace", launcher, launcherState)).intercept { chain ->
            val state = chain.getArg(1)
            if (state in arrange || unify?.active == true) false else state !== allApps || chain.proceed() as Boolean
        }
    }

    /**
     * Blur as seen (0–1) → the fraction of the maximum radius to apply, so that a linear fade of
     * the blur reads as even. Watson & Ahumada 2011 ("Blur clarified", J. Vision 11(5)), the Weber
     * model fitted to seven blur-discrimination studies: perceived blur is ψ = √(σ² + β²) (eq. 3, σ
     * the equivalent Gaussian's standard deviation, β the eye's intrinsic blur, 0.6–1.2 arcmin
     * fitted, the dip near 1 arcmin) and two blurs differ visibly when ψ₂ = ω·ψ₁ (eq. 2, ρ = 1):
     * a just-noticeable step is a constant ratio of ψ, so the perceived scale (Fechner) is ln ψ,
     * normalized p = ln(1 + σ²/β²) / ln(1 + σ_max²/β²). Here σ = 0.235 × the SF radius (RackDefocus's
     * disc is radius × 48 / 102 px, a disc's σ is half its radius) and β = [INTRINSIC_BLUR_ARCMIN]
     * at [VIEW_MM] from the panel. With the radius linear in time, the last 22% of a fade (20 → 0
     * px) carried 58% of the perceived change: a blur that held, then cleared at once.
     */
    fun toRadius(perceived: Float, maxPx: Int): Float {
        if (perceived <= 0f) return 0f
        if (!PERCEPTUAL_RADIUS || perceived >= 1f || maxPx <= 0) return perceived.coerceAtMost(1f)
        val k = maxPx / intrinsicRadius()
        return (kotlin.math.sqrt(Math.pow(1.0 + k * k, perceived.toDouble()) - 1.0) / k).toFloat()
    }

    /** The inverse of [toRadius]: a radius fraction as seen. */
    fun toPerceived(radius: Float, maxPx: Int): Float {
        if (radius <= 0f) return 0f
        if (!PERCEPTUAL_RADIUS || radius >= 1f || maxPx <= 0) return radius.coerceAtMost(1f)
        val k = maxPx / intrinsicRadius()
        return (Math.log1p((k * radius) * (k * radius).toDouble()) / Math.log1p(k * k)).toFloat()
    }

    /**
     * Off: blur fractions are radius fractions (linear in the radius), as before the Weber
     * mapping; on the phone the mapped curve read as too little blur through most of a fade.
     */
    private const val PERCEPTUAL_RADIUS = false
    private const val INTRINSIC_BLUR_ARCMIN = 1.0
    private const val VIEW_MM = 330.0
    /** SF blur radius → equivalent Gaussian σ in px: RackDefocus's disc radius (× 48 / 102), halved. */
    private const val SIGMA_PER_RADIUS = 0.5 * 48.0 / 102.0

    /** β in SF radius units (≈ 7.4 on a 460 ppi panel). */
    private fun intrinsicRadius(): Double {
        val dpi = android.content.res.Resources.getSystem().displayMetrics.xdpi.toDouble().takeIf { it > 50 } ?: 460.0
        val arcminPerPx = 25.4 / dpi / VIEW_MM * (180.0 / Math.PI * 60.0)
        return INTRINSIC_BLUR_ARCMIN / arcminPerPx / SIGMA_PER_RADIUS
    }

    private fun mapPerceived(chain: io.github.libxposed.api.XposedInterface.Chain): Float {
        run {
            if (applyingDrawer) return DirectorDrive.blurFor(chain.proceed() as Float)
            val raw = chain.getArg(0) as Float
            if (applyingArrange) {
                // Only what is left above the arranging state's own depth (see ARRANGE_DEPTH).
                return DirectorDrive.blurFor(((raw - ARRANGE_DEPTH) / (FULL_BLUR_DEPTH - ARRANGE_DEPTH)).coerceIn(0f, 1f))
            }
            val depth = raw
            val wasFalling = falling
            if (depth < lastDepth) falling = true else if (depth > lastDepth) falling = false
            if (falling && !wasFalling) {
                fallStart = android.os.SystemClock.uptimeMillis()
                fallFrom = lastDepth
            }
            lastDepth = depth
            timedClear = false
            if (falling && depthTweened && iconsHiddenAtRelease && !applyingFromOverview) {
                if (depth <= 1e-3f) return DirectorDrive.blurFor(0f)
                val t = ((android.os.SystemClock.uptimeMillis() - fallStart).toFloat() /
                    (LauncherAnimExpoHook.CROSSFADE_PART * LauncherAnimExpoHook.DURATION_MS)).coerceIn(0f, 1f)
                timedClear = t < 1f
                return DirectorDrive.blurFor((fallFrom / FULL_BLUR_DEPTH).coerceIn(0f, 1f) * (1f - t * t * (3f - 2f * t)))
            }
            // Overview → home is a short linear tween, not the spring's long tail: clear over all of it.
            val from = if (falling && !applyingFromOverview && !depthTweened) CLEAR_BY_DEPTH else 0f
            return DirectorDrive.blurFor(((depth - from) / (FULL_BLUR_DEPTH - from)).coerceIn(0f, 1f))
        }
    }

    /**
     * Blurs the launcher's window content and the wallpaper as one layer: AOSP's "Overview Blur"
     * surface (`setupBlurSurface`, a child of the launcher's surface placed just below
     * `mBaseSurfaceOverride`, which then takes the blur instead of the window's background) is
     * anchored under an empty layer on top of the launcher's own children, so SurfaceFlinger blurs
     * the icons and the wallpaper together. Off in the drawer, while arranging and around overview
     * (its cards, and the small-window tip, are drawn in the launcher window and must stay sharp): there the wallpaper
     * blurs behind the window and the icons with their own `RenderEffect`, as before.
     */
    private class OneLayerBlur(ctx: HookContext, depthController: Class<*>) {
        private val baseField = depthController.getDeclaredField("mBaseSurface").apply { isAccessible = true }
        private val overrideField = depthController.getDeclaredField("mBaseSurfaceOverride").apply { isAccessible = true }
        private val setOverride = depthController.getMethod(
            "setBaseSurfaceOverride", android.view.SurfaceControl::class.java, Boolean::class.javaPrimitiveType,
        )
        private val container = depthController.getDeclaredField("mContainer").apply { isAccessible = true }
        private val overviewPanel = ctx.findClass("com.android.launcher3.Launcher").getMethod("getOverviewPanel")

        private var anchor: android.view.SurfaceControl? = null
        /**
         * The window layer the anchor hangs under, by name: ViewRootImpl keeps its SurfaceControl
         * object and swaps the layer inside it when the window's surface is recreated.
         */
        private var anchorParent: String? = null

        init {
            runCatching { crossfadeLaunchIcon(ctx) }
                .onFailure { ctx.logError("Launch icon crossfade unavailable", it) }

            // Overview's live-tile code clears the override whenever it has no live tile; ours stays.
            ctx.module.hook(setOverride).intercept { chain ->
                if (!switching && chain.getArg(0) == null && anchor != null &&
                    overrideField.get(chain.thisObject) === anchor
                ) null else chain.proceed()
            }
        }

        /**
         * The launch's floating icon (`FloatingIconView`, the original icon hides as it shows) is
         * drawn in the launcher window, under the opening app, so it blurs with the home screen:
         * kept at full alpha under the window for the whole launch (Nothing's `iconAlphaStart`,
         * 0 only with a splash screen, which then left the icon's spot empty), its colors spread
         * around the app window, and under the window's fade-in it showed as a blurred ghost.
         * While the blur is on the one layer it crossfades with the window instead: alpha
         * 1 − the window's alpha ([LaunchWindowFade]: the closing fade run backwards, asked by
         * `onUpdate` before the icon moves), so it hands over to the window at the size and shape
         * the window hands over to it when closing.
         * (Nothing's async surface icon, `a9.c`, is off in this build: `q9.a.f30356b` is false.)
         */
        private fun crossfadeLaunchIcon(ctx: HookContext) {
            val floating = ctx.findClass("com.android.launcher3.views.FloatingIconView")
            val opening = floating.getDeclaredField("mIsOpening").apply { isAccessible = true }
            val f = Float::class.javaPrimitiveType

            runCatching { LaunchIconLift.install(ctx, floating) }
                .onFailure { ctx.logError("Launch icon stays in the blurred window", it) }

            // A new launch's icon starts opaque, whatever the last window's alpha was.
            floating.declaredMethods.filter { it.name == "getFloatingIconView" && it.parameterCount == 7 }.forEach {
                ctx.module.hook(it).intercept { chain ->
                    if (chain.getArg(6) == true) LaunchWindowFade.openAlpha = 0f
                    val result = chain.proceed()
                    (result as? android.view.View)?.let(::lift)
                    result
                }
            }
            LaunchWindowFade.install(ctx)
            val update = floating.getMethod(
                "update", f, android.graphics.RectF::class.java, f, f, f, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
            ctx.module.hook(update).intercept { chain ->
                val fluid = FluidWindowHook.active && opening.getBoolean(chain.thisObject)
                val result = if (fluid) {
                    // Under the fluid window the icon stays opaque below the app (iOS), also when
                    // Nothing hides it for a splash screen (`iconAlphaStart` 0: a cold start
                    // showed the app fading in over nothing).
                    val args = chain.args.toTypedArray()
                    args[0] = 1f
                    chain.proceed(args)
                } else if (!active || !opening.getBoolean(chain.thisObject)) {
                    chain.proceed()
                } else {
                    val args = chain.args.toTypedArray()
                    args[0] = 1f - LaunchWindowFade.openAlpha
                    chain.proceed(args)
                }
                lift(chain.thisObject as android.view.View)
                result
            }
        }

        /** The launcher window surface the anchor hangs under, while [active]. */
        private var liftBase: android.view.SurfaceControl? = null

        /** While the blur is on the one layer, [fiv] is drawn above it ([LaunchIconLift]). */
        private fun lift(fiv: android.view.View) {
            val base = liftBase
            val anchor = anchor
            if (active && base != null && anchor != null) LaunchIconLift.follow(fiv, base, anchor) else LaunchIconLift.stop()
        }

        fun liftTarget(): Pair<android.view.SurfaceControl, android.view.SurfaceControl>? {
            val base = liftBase ?: return null
            val anchor = anchor ?: return null
            return if (active && base.isValid && anchor.isValid) base to anchor else null
        }

        /** A replaced anchor, removed once the override has moved off it. */
        private var stale: android.view.SurfaceControl? = null

        /** Whether the blur is on the one layer; main thread. */
        @Volatile var active = false
            private set

        /** Set while calling back into the controller (which re-applies the depth). */
        var switching = false
            private set

        fun update(controller: Any, wanted: Boolean) {
            android.os.Trace.beginSection("NothingKit#oneLayerBlur")
            try {
                updateTraced(controller, wanted)
            } finally {
                android.os.Trace.endSection()
            }
        }

        private var traceOn = false

        /** The depth asked for the one layer and the window has a surface ([oneLayerPossible]). */
        var possible = false
            private set
        private var lastWanted = false

        private fun updateTraced(controller: Any, wanted: Boolean) {
            val base = baseField.get(controller) as android.view.SurfaceControl?
            // Icons shown under a swipe ([HomePeek]) keep it until they have faded out: leaving it
            // swaps their blur for their own Gaussian `RenderEffect` at once.
            val recentsUp = base != null && recentsShown(controller)
            if (!recentsUp) HomePeek.homeReleaseDone()
            lastWanted = wanted
            possible = wanted && base != null && base.isValid
            // While the director has the content (M2), its mode is the one: it gates the cards itself.
            val on = possible && (DirectorDrive.holdsOneLayer() ?: (HomePeek.holdsOneLayer || !recentsUp))
            val current = overrideField.get(controller)
            val mine = current != null && current === anchor
            if (on != traceOn) {
                traceOn = on
                LauncherTrace.log { "oneLayer ${if (on) "ON" else "OFF"} wanted=$wanted peek=${HomePeek.holdsOneLayer} recents=${base?.let { recentsShown(controller) }}" }
            }
            // An override of AOSP's own (overview's live tile) is left alone.
            if (current != null && !mine) {
                active = false
                LaunchIconLift.stop()
                return
            }
            if (on) {
                val layer = anchorFor(base!!)
                active = true
                liftBase = base
                if (current !== layer) {
                    if (mine) call(controller, null)
                    call(controller, layer)
                }
                stale?.let { old ->
                    stale = null
                    if (old.isValid) android.view.SurfaceControl.Transaction().use { it.reparent(old, null).apply() }
                    old.release()
                }
                watch(controller)
            } else {
                // Off first: re-applying the depth asks shouldBlurWorkspace for the icons' blur.
                active = false
                LaunchIconLift.stop()
                if (mine) call(controller, null)
            }
        }

        /** The launcher's RecentsView (one per activity), asked every frame. */
        private var recentsOf: Any? = null
        private var recents: android.view.View? = null

        private fun recentsShown(controller: Any): Boolean {
            val launcher = container.get(controller)
            if (recentsOf !== launcher) {
                recents = runCatching { overviewPanel.invoke(launcher) as android.view.View? }.getOrNull()
                recentsOf = if (recents != null) launcher else null
            }
            val recents = recents
            return recents != null && recents.visibility == android.view.View.VISIBLE && recents.alpha > 0f ||
                tipShown(launcher)
        }

        /**
         * Nothing's small-window tip (`overview_tip`, in the drag layer under the cards) shows
         * while a swipe up from an app holds high, before the cards do: on the one layer it was
         * blurred with the home screen.
         */
        private var tipOf: Any? = null
        private var tip: android.view.View? = null

        private fun tipShown(launcher: Any?): Boolean {
            if (tipOf !== launcher) {
                tip = runCatching {
                    val activity = launcher as android.app.Activity
                    val id = activity.resources.getIdentifier("overview_tip", "id", activity.packageName)
                    if (id != 0) activity.findViewById<android.view.View>(id) else null
                }.getOrNull()
                tipOf = launcher
            }
            return tip?.visibility == android.view.View.VISIBLE
        }

        private var watched: android.view.View? = null

        /**
         * Overview's cards can show without a depth change (a sideways swipe on the handle switches
         * apps from BACKGROUND_APP): checked every frame, the blur leaves the one layer at once.
         */
        private fun watch(controller: Any) {
            val decor = (container.get(controller) as android.app.Activity).window.decorView
            if (watched === decor) return
            watched = decor
            decor.viewTreeObserver.addOnPreDrawListener {
                val managed = DirectorDrive.holdsOneLayer()
                if (managed != null) {
                    // The director's mode changes without a depth change: follow it this frame.
                    if (managed != active && (!managed || lastWanted)) update(controller, lastWanted)
                } else if (active && !HomePeek.holdsOneLayer && recentsShown(controller)) {
                    update(controller, false)
                }
                true
            }
        }

        private fun call(controller: Any, layer: android.view.SurfaceControl?) {
            switching = true
            try {
                // Removing an override, `setBaseSurfaceOverride(null, false)` applies the blur's
                // move behind the window at once, while the window's buffer still holds the icons
                // drawn sharp for the one layer: a frame of sharp icons (the home screen showing
                // under a swipe, [HomePeek], as the cards came). With `true` it goes with the next
                // frame (`SurfaceTransactionApplier`), the one whose icons have their `RenderEffect`.
                setOverride.invoke(controller, layer, layer == null)
            } finally {
                switching = false
            }
        }

        /** An empty layer above the launcher window's own children (its buffer). */
        private fun anchorFor(base: android.view.SurfaceControl): android.view.SurfaceControl {
            anchor?.let { if (anchorParent == base.toString() && it.isValid) return it }
            stale = anchor
            android.os.Trace.beginSection("NothingKit#blurAnchor")
            try {
                val layer = android.view.SurfaceControl.Builder()
                    .setName("NothingKit blur anchor").setParent(base).setHidden(false).build()
                android.view.SurfaceControl.Transaction().use { t ->
                    t.setLayer(layer, Int.MAX_VALUE)
                    t.apply()
                }
                anchor = layer
                anchorParent = base.toString()
                LaunchIconLift.reanchor(base, layer)
                return layer
            } finally {
                android.os.Trace.endSection()
            }
        }
    }
}
