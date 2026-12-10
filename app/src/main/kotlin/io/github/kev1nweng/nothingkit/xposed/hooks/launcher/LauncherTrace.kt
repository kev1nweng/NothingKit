package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Looper
import android.os.SystemClock
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Debugging aid, installed only when the system property [PROP] is set as the launcher starts
 * (`setprop debug.nothingkit.trace e`, then restart the launcher; `logcat -s NothingKit | grep
 * TRACE`). Flags: `e` logs every event source of the transition director's hook table
 * (docs/launcher-director.md §2.2) with thread, arguments and time, plus the hooks' own trace
 * lines; `c` counts the per-frame sources; `d` every depth write with its caller; `N` installs no
 * launcher feature hook (the native launcher); `s` runs the transition director in shadow mode
 * ([DirectorShadow], on its own); `m` lets it drive HomeAlpha, the tip and the card gate ([DirectorDrive],
 * M2); `t` with it draws the tip above the one-layer blur ([TipLift]). Without the property
 * nothing is hooked.
 */
internal object LauncherTrace {
    private const val PROP = "debug.nothingkit.trace"

    private lateinit var ctx: HookContext
    var on = false
        private set

    /** Trace lines are written (the property is set); without it the director runs silently. */
    private var verbose = false

    inline fun log(msg: () -> String) {
        if (on) write(msg())
    }

    fun write(msg: String) {
        val r = ring
        if (r == null && !verbose) return
        val thread = if (Looper.myLooper() == Looper.getMainLooper()) "" else " @${Thread.currentThread().name}"
        val now = SystemClock.uptimeMillis()
        if (r != null) synchronized(r) {
            if (r.size >= RING_LINES) r.removeFirst()
            r.addLast("$now$thread $msg")
        }
        if (verbose) ctx.log("TRACE ${now % 1000000}$thread $msg")
    }

    /** The motion recorder's memory ([MotionRecorderHook]): the last [RING_LINES] lines, about a minute of use. */
    private const val RING_LINES = 8000
    @Volatile private var ring: ArrayDeque<String>? = null

    /** Lines are produced and kept in memory from now on, whether or not the property is set. */
    fun enableRecorder() {
        if (ring == null) ring = ArrayDeque(RING_LINES)
        on = true
    }

    fun snapshot(): List<String> = ring?.let { synchronized(it) { it.toList() } } ?: emptyList()

    /** Flag `N`: no launcher feature hook is installed, only this trace (the native launcher, for shadow runs and baselines). */
    fun native(): Boolean = 'N' in flags()

    /** Whether the trace property carries [flag]. */
    fun has(flag: Char): Boolean = flag in flags()

    private fun flags(): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, PROP, "") as String
    }.getOrDefault("")

    private fun short(a: Any?): String = when (a) {
        null -> "null"
        is Boolean, is Number, is Enum<*> -> a.toString()
        is CharSequence -> if (a.length > 60) "${a.subSequence(0, 60)}…" else a.toString()
        is android.graphics.RectF -> a.toShortString()
        is Array<*> -> "${a.javaClass.componentType?.simpleName}[${a.size}]"
        is android.graphics.PointF -> "(${a.x},${a.y})"
        else -> a.javaClass.simpleName.ifEmpty { a.toString().substringAfterLast('.').take(40) }
    }

    private val sigs = HashMap<String, Int>()
    private var lastSigLogged = 0

    fun install(ctx: HookContext) {
        val flags = flags()
        if (flags.isEmpty() || flags == "0") {
            // The transition director by default (plan M5's switch), silent.
            if (LauncherDirector.byDefault) {
                runCatching { DirectorShadow.install(ctx, drive = true) }
                    .onSuccess { ctx.log("Launcher director on") }
                    .onFailure { ctx.logError("Launcher director failed", it) }
                // The tip flies in with the icons' fade-out, drawn above the one layer.
                runCatching { TipLift.install(ctx) }.onFailure { ctx.logError("Tip lift failed", it) }
            }
            return
        }
        this.ctx = ctx
        verbose = true
        // Shadow mode alone keeps the hooks' own per-frame trace lines off.
        on = flags.any { it != 's' && it != 'N' && it != 'm' && it != 't' }
        ctx.log("TRACE on: $flags")
        // `m`: the director drives HomeAlpha, the tip and the card gate (M2), on top of the shadow.
        if ('s' in flags || 'm' in flags || LauncherDirector.byDefault) runCatching { DirectorShadow.install(ctx, drive = 'm' in flags || LauncherDirector.byDefault) }.onFailure { ctx.logError("TRACE shadow", it) }
        // The small-window tip drawn above the one-layer blur: with the director, or `t` (with `m`).
        if ('t' in flags || 'm' in flags || LauncherDirector.byDefault) runCatching { TipLift.install(ctx) }.onFailure { ctx.logError("TRACE tip lift", it) }
        if ('d' in flags) installDepth(ctx)
        if ('e' in flags) installEvents(ctx)
        if ('c' in flags) installCounters(ctx)
    }

    private fun installEvents(ctx: HookContext) {
        val targets = mapOf(
            "com.android.quickstep.AbsSwipeUpHandler" to setOf(
                "onGestureStarted", "onGestureEnded", "onGestureCancelled", "animateToProgressInternal",
                "onSettledOnEndTarget", "finishCurrentTransitionToHome", "finishCurrentTransitionToRecents",
                "reset", "invalidateHandler", "onRecentsAnimationStart", "onRecentsAnimationCanceled",
                "onRecentsAnimationFinished", "cancelCurrentAnimation", "onConsumerAboutToBeSwitched",
                "cleanUpOnFailedRecentsAnimation",
            ),
            "com.android.quickstep.SwipeUpAnimationLogic" to setOf("getWindowAnimationToHomeInternal"),
            "com.android.quickstep.GestureState" to setOf("setEndTarget"),
            "com.android.quickstep.util.MotionPauseDetector" to setOf(
                "updatePaused", "setOnMotionPauseListener", "clear",
            ),
            "com.nothing.launcher.NTLauncher" to setOf("setTipsViewState", "onIdpChanged"),
            "com.android.quickstep.BaseContainerInterface\$AnimationFactory" to setOf("setRecentsAttachedToAppWindow"),
            "com.android.quickstep.RecentsAnimationController" to setOf("finishController", "finish"),
            "com.android.quickstep.TaskAnimationManager" to setOf(
                "startRecentsAnimation", "finishRunningRecentsAnimation", "onLauncherDestroyed", "cleanUpRecentsAnimation",
            ),
            "com.android.launcher3.Launcher" to setOf("startActivitySafely", "onResume", "onPause", "onStop", "onStart"),
            "com.android.launcher3.uioverrides.QuickstepLauncher" to setOf("onActivityFlagsChanged"),
            "com.android.launcher3.QuickstepTransitionManager" to setOf("getActivityLaunchOptions", "getClosingWindowAnimators"),
            "com.android.quickstep.NTQuickstepTransitionManager" to setOf(
                "getActivityLaunchOptions", "getClosingWindowAnimators", "startOpenAppAnim", "getOpeningWindowSpringAnim",
            ),
            "com.android.launcher3.LauncherAnimationRunner" to setOf("onAnimationStart", "onAnimationCancelled"),
            "com.android.launcher3.LauncherAnimationRunner\$AnimationResult" to setOf("setAnimation"),
            "com.android.quickstep.LauncherBackAnimationController" to setOf(
                "tryStartBackAnimation", "startTransition", "onCancelFinished", "finishAnimation",
            ),
            "com.android.launcher3.statemanager.StateManager" to setOf(
                "onStateTransitionStart", "onStateTransitionEnd", "createAtomicAnimation", "goToStateAnimated",
            ),
            "com.android.launcher3.touch.AbstractStateChangeTouchController" to setOf("onDragStart", "onDragEnd"),
            "com.android.launcher3.uioverrides.touchcontrollers.NoButtonQuickSwitchTouchController" to
                setOf("onDragStart", "onDragEnd"),
            "com.android.quickstep.util.RectFSpringAnim" to setOf("start", "end", "cancel", "reverseToOpen"),
            "com.android.quickstep.utils.TransitionSmoothHelper" to setOf(
                "buildStartTransaction", "buildFinishTransaction", "putData", "removeData", "clear",
            ),
            "com.android.quickstep.BaseActivityInterface\$DefaultAnimationFactory" to setOf("onAttachedToWindowStateUpdated"),
            "com.android.quickstep.InputConsumerUtils" to setOf("newConsumer"),
            "com.android.quickstep.TouchInteractionService" to setOf("newConsumer", "onConsumerInactive"),
        )
        for ((cls, names) in targets) {
            val c = ctx.findClassOrNull(cls) ?: run { ctx.log("TRACE no $cls"); continue }
            val found = c.declaredMethods.filter { it.name in names && !it.isBridge && !it.isSynthetic }
            (names - found.map { it.name }.toSet()).forEach { ctx.log("TRACE no ${c.simpleName}.$it") }
            found.forEach { m ->
                runCatching {
                    ctx.module.hook(m).intercept { chain ->
                        val t0 = android.os.SystemClock.uptimeMillis()
                        val r = chain.proceed()
                        val dt = android.os.SystemClock.uptimeMillis() - t0
                        val args = chain.args.joinToString(",") { short(it) }
                        log { "${c.simpleName}.${m.name}($args)${if (r != null) " -> ${short(r)}" else ""}${if (dt > 4) " [${dt}ms]" else ""}" }
                        r
                    }
                    runCatching { ctx.deoptimize(m) }
                }.onFailure { ctx.log("TRACE hook failed ${c.simpleName}.${m.name}: $it") }
            }
        }
    }

    /**
     * Per-frame sources are only counted (flag `c`), reported once a second: how often each is
     * reached tells whether background dexopt inlined it into its callers.
     */
    private fun installCounters(ctx: HookContext) {
        val targets = mapOf(
            "com.android.quickstep.util.SurfaceTransaction" to setOf("forSurface"),
            "com.android.quickstep.util.TaskViewSimulator" to setOf("onBuildTargetParams", "apply"),
            "com.android.quickstep.util.TransformParams" to setOf("createSurfaceParams", "applySurfaceParams"),
            "com.android.quickstep.SwipeUpAnimationLogic" to setOf("updateDisplacement"),
            "com.android.quickstep.AbsSwipeUpHandler" to setOf(
                "updateDisplacement", "applyScrollAndTransform", "onCurrentShiftUpdated",
            ),
            "com.android.quickstep.util.RectFSpringAnim" to setOf("onUpdate"),
            "com.android.quickstep.GestureState" to setOf("getEndTarget"),
        )
        val names = ArrayList<String>()
        val counts = ArrayList<IntArray>()
        var last = 0L
        for ((cls, wanted) in targets) {
            val c = ctx.findClassOrNull(cls) ?: run { ctx.log("TRACE no $cls"); continue }
            val found = c.declaredMethods.filter { it.name in wanted && !it.isBridge && !it.isSynthetic }
            (wanted - found.map { it.name }.toSet()).forEach { ctx.log("TRACE no counter ${c.simpleName}.$it") }
            found.groupBy { it.name }.forEach { (name, overloads) ->
                val slot = IntArray(1)
                names += "${c.simpleName}.$name"
                counts += slot
                overloads.forEach { m ->
                    runCatching {
                        ctx.module.hook(m).intercept { chain ->
                            slot[0]++
                            val now = SystemClock.uptimeMillis()
                            if (now - last > 1000 && Looper.myLooper() == Looper.getMainLooper()) {
                                last = now
                                val line = names.indices.filter { counts[it][0] > 0 }
                                    .joinToString(" ") { "${names[it]}×${counts[it][0]}" }
                                counts.forEach { it[0] = 0 }
                                write("counts: $line")
                            }
                            chain.proceed()
                        }
                    }.onFailure { ctx.log("TRACE hook failed ${c.simpleName}.$name: $it") }
                }
            }
        }
    }

    private fun installDepth(ctx: HookContext) {
        runCatching {
            val depth = ctx.findClass("com.android.quickstep.util.BaseDepthControllerImpl")
            val m = depth.getDeclaredMethod("setDepth", Float::class.javaPrimitiveType)
            ctx.module.hook(m).intercept { chain ->
                val st = Throwable().stackTrace
                val frames = st.map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                    .filter { !it.startsWith("LSP") && !it.contains("Hooker") && !it.startsWith("Method.") && !it.startsWith("LauncherTrace") }
                val sig = frames.take(14).joinToString("<")
                val id = sigs.getOrPut(sig) { sigs.size + 1 }
                if (id > lastSigLogged) { lastSigLogged = id; log { "depthsig#$id $sig" } }
                log { "depth ${chain.getArg(0)} sig#$id" }
                chain.proceed()
            }
            runCatching { ctx.deoptimize(m) }
        }.onFailure { ctx.logError("TRACE depth", it) }
    }
}
