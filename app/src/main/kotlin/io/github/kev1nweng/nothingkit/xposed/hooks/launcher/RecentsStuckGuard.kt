package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference

/**
 * The last line against a swipe left in the gesture's pose. `RecentsView.onGestureAnimationStart`
 * hides the task icons, turns free scroll off and marks the gesture active; only the swipe's handler
 * ends it (`onGestureAnimationEnd`), once its animation is done. A handler that never hears of its
 * recents animation again (listeners taken away, a start that came too late, a replay that was lost)
 * left a lone card with no icon, actions or blur, snapping back sideways, with swipes dead, until
 * something else happened to reset the launcher.
 *
 * A gesture is active only while a finger is down or its end animation runs (well under a second),
 * so [STUCK_MS] after the last finger went up with no new touch since, an active gesture is stuck:
 * the recents animation still running is finished, home if the cards show (the swipe was leaving
 * the app), else back to the app in front; RecentsView ends the gesture the host's way and the
 * launcher goes to its rest state at once. Each recovery is
 * logged and kept in the health report, so the next one leaves evidence.
 */
internal object RecentsStuckGuard {
    /** The host ends a gesture once its launch request returned and its end animation ran: < 1 s. */
    private const val STUCK_MS = 3000L

    private lateinit var ctx: HookContext
    private val main = Handler(Looper.getMainLooper())

    private var fingers = 0
    private var lastTouch = 0L
    private var recents: WeakReference<View>? = null
    private var tam: WeakReference<Any>? = null

    /** Recoveries so far (the health report). */
    var healed = 0
        private set

    private val check = Runnable { check() }
    private val restBlur = Runnable { restBlur() }
    private val restBlurLate = Runnable { restBlur() }

    /** After a touch / resume: the blur's clear going home takes ≈350 ms, the depth's spring a bit more. */
    private const val REST_BLUR_MS = 1200L
    private const val REST_BLUR_LATE_MS = 2500L

    private var gestureActive: (() -> Boolean)? = null
    private var animating: (() -> Boolean)? = null
    private var launcher: WeakReference<android.app.Activity>? = null

    fun install(ctx: HookContext) {
        this.ctx = ctx
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        val isGestureActive = rv.getMethod("isGestureActive")
        val onGestureEnd = rv.getMethod("onGestureAnimationEnd")
        // Trace flag `K` (testing): the host's next gesture end is skipped, leaving a stuck gesture.
        var healing = false
        var skipped = false
        ctx.module.hook(rv.getDeclaredMethod("onGestureAnimationEnd")).intercept { chain ->
            if (!healing && !skipped && LauncherTrace.has('K')) {
                skipped = true
                LauncherTrace.write("M gesture end skipped (trace K)")
                return@intercept null
            }
            chain.proceed()
        }
        ctx.module.hook(rv.declaredMethods.single { it.name == "onGestureAnimationStart" && it.parameterCount == 1 }).intercept { chain ->
            recents = WeakReference(chain.thisObject as View)
            chain.proceed()
        }
        val tamClass = ctx.findClass("com.android.quickstep.TaskAnimationManager")
        tamClass.declaredMethods.filter { it.name == "startRecentsAnimation" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                tam = WeakReference(chain.thisObject)
                chain.proceed()
            }
        }
        val running = tamClass.getMethod("isRecentsAnimationRunning")
        val compound = ctx.findClass("com.android.quickstep.util.ActiveGestureLog\$CompoundString")
        val finish = tamClass.getMethod("finishRunningRecentsAnimation", Boolean::class.javaPrimitiveType, compound)
        val compoundOf = compound.getConstructor(String::class.java, Array<Any>::class.java)

        // Every navigation gesture comes through Quickstep's input monitor; touches on the launcher
        // window itself (cards, icons) count too.
        val handler = ctx.findClass("com.android.quickstep.TouchInteractionHandler")
        // The raw entry: `onInputEvent` misses events Nothing buffers while its own animation
        // controller is not ready (a held finger would read as no touch).
        val dispatch = runCatching { handler.getDeclaredMethod("onDispatchInputEvent", InputEvent::class.java) }
            .getOrElse { handler.getDeclaredMethod("onInputEvent", InputEvent::class.java) }
        ctx.module.hook(dispatch).intercept { chain ->
            (chain.getArg(0) as? MotionEvent)?.let(::touch)
            chain.proceed()
        }
        ctx.module.hook(ctx.findClass("com.android.launcher3.Launcher").getMethod("dispatchTouchEvent", MotionEvent::class.java)).intercept { chain ->
            (chain.getArg(0) as? MotionEvent)?.let(::touch)
            chain.proceed()
        }

        gestureActive = { recents?.get()?.let { isGestureActive.invoke(it) == true } == true }
        animating = { tam?.get()?.let { running.invoke(it) == true } == true }
        ctx.module.hook(ctx.findClass("com.android.launcher3.Launcher").getDeclaredMethod("onResume")).intercept { chain ->
            chain.proceed().also {
                launcher = WeakReference(chain.thisObject as android.app.Activity)
                main.removeCallbacks(restBlur)
                main.postDelayed(restBlur, REST_BLUR_MS)
                // An unlock's sync group can hold the launcher's frame (and the radius in it) until
                // the unlock zoom ends (at most 1.5 s), after the first check: once more after it.
                main.removeCallbacks(restBlurLate)
                main.postDelayed(restBlurLate, REST_BLUR_LATE_MS)
            }
        }

        heal = { view ->
            if (isGestureActive.invoke(view) == true) {
                val animating = tam?.get()?.let { running.invoke(it) == true } == true
                val why = "gesture stuck ${SystemClock.uptimeMillis() - lastTouch}ms after the last touch" +
                    (if (animating) ", recents animation running" else "") + (if (view.isShown) ", cards shown" else "")
                healed++
                LauncherHealth.healed(why)
                val shown = view.isShown && view.alpha > 0f
                tam?.get()?.takeIf { animating }?.let { t ->
                    runCatching { finish.invoke(t, shown, compoundOf.newInstance("NothingKit stuck gesture", emptyArray<Any>())) }
                        .onFailure { ctx.logError("Stuck gesture: recents animation not finished", it) }
                }
                healing = true
                try {
                    runCatching { onGestureEnd.invoke(view) }.onFailure { ctx.logError("Stuck gesture: not ended", it) }
                } finally {
                    healing = false
                }
                runCatching { toRest(view.context) }.onFailure { ctx.logError("Stuck gesture: launcher not set to rest", it) }
            }
        }
    }

    private var heal: ((View) -> Unit)? = null

    private fun touch(ev: MotionEvent) {
        lastTouch = SystemClock.uptimeMillis()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingers = 1
                main.removeCallbacks(check)
                main.removeCallbacks(restBlur)
                main.removeCallbacks(restBlurLate)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fingers = 0
                main.removeCallbacks(check)
                main.postDelayed(check, STUCK_MS)
                main.removeCallbacks(restBlur)
                main.postDelayed(restBlur, REST_BLUR_MS)
            }
        }
    }

    private fun check() {
        if (fingers > 0 || SystemClock.uptimeMillis() - lastTouch < STUCK_MS) return
        val view = recents?.get() ?: return
        runCatching { heal?.invoke(view) }.onFailure { ctx.logError("Stuck gesture check failed", it) }
    }

    /** The home screen in front and at rest: no blur may be left anywhere ([LauncherBlurGate.clearAtRest]). */
    private fun restBlur() {
        if (fingers > 0 || SystemClock.uptimeMillis() - lastTouch < REST_BLUR_MS - 50) return
        val activity = launcher?.get() ?: return
        runCatching {
            if (!activity.hasWindowFocus() || gestureActive?.invoke() == true || animating?.invoke() == true) {
                LauncherTrace.log { "M rest check skipped, focus ${activity.hasWindowFocus()} gesture ${gestureActive?.invoke()} recents ${animating?.invoke()}" }
                return
            }
            if (DirectorShadow.homeInFront()) {
                // The core clears the home screen itself; checked again once it has.
                LauncherHealth.healed("home screen parked with no app over it")
                main.removeCallbacks(restBlurLate)
                main.postDelayed(restBlurLate, REST_BLUR_MS)
                return
            }
            if (LauncherBlurGate.clearAtRest()) LauncherHealth.healed("blur left on the home screen at rest")
        }.onFailure { ctx.logError("Rest blur check failed", it) }
    }

    /** The launcher's state machine to NORMAL, unanimated. */
    private fun toRest(context: Context) {
        var c: Context? = context
        while (c != null && c.javaClass.methods.none { it.name == "getStateManager" && it.parameterCount == 0 }) {
            c = (c as? ContextWrapper)?.baseContext
        }
        val launcher = c ?: return
        val manager = launcher.javaClass.getMethod("getStateManager").invoke(launcher) ?: return
        val normal = launcher.javaClass.classLoader!!.loadClass("com.android.launcher3.LauncherState").getField("NORMAL").get(null)
        val goTo = manager.javaClass.methods.first {
            it.name == "goToState" && it.parameterCount == 2 && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        goTo.invoke(manager, normal, false)
    }
}
