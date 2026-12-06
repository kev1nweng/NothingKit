package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Debugging aid, off in builds ([ENABLED]): logs the gesture / launch sequence, the one-layer blur,
 * the home screen's peek / zoom and every depth write with its caller (`logcat -s NothingKit |
 * grep TRACE`). Used to untangle overlapping transitions (a close still landing while the next
 * gesture or launch starts).
 */
internal object LauncherTrace {
    private const val ENABLED = false

    private lateinit var ctx: HookContext
    var on = false
        private set

    inline fun log(msg: () -> String) {
        if (on) write(msg())
    }

    fun write(msg: String) = ctx.log("TRACE ${android.os.SystemClock.uptimeMillis() % 100000} $msg")

    private fun short(a: Any?): String = when (a) {
        null -> "null"
        is Boolean, is Number, is Enum<*> -> a.toString()
        is android.graphics.RectF -> a.toShortString()
        is android.graphics.PointF -> "(${a.x},${a.y})"
        else -> a.javaClass.simpleName
    }

    private val sigs = HashMap<String, Int>()
    private var lastSigLogged = 0

    fun install(ctx: HookContext) {
        if (!ENABLED) return
        this.ctx = ctx
        on = true
        val targets = mapOf(
            "com.android.quickstep.AbsSwipeUpHandler" to setOf(
                "onGestureStarted", "onGestureEnded", "onGestureCancelled", "animateToProgressInternal",
                "onSettledOnEndTarget", "finishCurrentTransitionToHome", "finishCurrentTransitionToRecents",
                "reset", "invalidateHandler", "onRecentsAnimationStart", "onRecentsAnimationCanceled",
                "onRecentsAnimationFinished", "cancelCurrentAnimation", "onConsumerAboutToBeSwitched",
            ),
            "com.android.quickstep.RecentsAnimationController" to setOf("finishController", "finish"),
            "com.android.quickstep.TaskAnimationManager" to setOf(
                "startRecentsAnimation", "finishRunningRecentsAnimation", "onLauncherDestroyed", "cleanUpRecentsAnimation",
            ),
            "com.android.launcher3.Launcher" to setOf("startActivitySafely", "onResume", "onPause", "onStop", "onStart"),
            "com.android.quickstep.util.RectFSpringAnim" to setOf("start", "end", "cancel", "reverseToOpen"),
            "com.android.quickstep.BaseActivityInterface\$DefaultAnimationFactory" to setOf("onAttachedToWindowStateUpdated"),
            "com.android.quickstep.InputConsumerUtils" to setOf("newConsumer"),
            "com.android.quickstep.TouchInteractionService" to setOf("newConsumer", "onConsumerInactive"),
        )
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
        for ((cls, names) in targets) {
            val c = ctx.findClassOrNull(cls) ?: run { ctx.log("TRACE no $cls"); continue }
            c.declaredMethods.filter { it.name in names && !it.isBridge && !it.isSynthetic }.forEach { m ->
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
                }
            }
        }
    }
}
