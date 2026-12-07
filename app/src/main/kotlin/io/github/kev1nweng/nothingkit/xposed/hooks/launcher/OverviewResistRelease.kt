package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import android.view.animation.Interpolator
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve

/**
 * The cards' release after a held swipe from home (M6, plan §5.6, audit 11 §2.2 P4b / P4c): once
 * overview is reached the finger keeps moving the cards (`NoButtonNavbarToOverviewTouchController.onDrag`:
 * upward travel plays the resistance, shrinking them and moving them up; sideways and downward
 * travel moves RecentsView by a quarter of it). Released, the host settles them back with a fixed
 * curve over max(80ms, distance / 0.8 dp per ms) and no speed: `createAtomicAnimation(OVERVIEW,
 * OVERVIEW)` for the resistance, `RecentsView.animate()` for the translation. Both get the system
 * spring ([SpringCurve.SYSTEM]) started at the cards' own speed at release (least squares over
 * their last [WINDOW_NANOS] of drag samples), so a finger still pushing carries them on a little
 * before they fall back, and a still one lets them settle from rest. Main thread.
 */
internal object OverviewResistRelease {
    private const val WINDOW_NANOS = 50_000_000L
    private const val SAMPLES = 16

    private val time = LongArray(SAMPLES)
    private val secondary = FloatArray(SAMPLES)
    private val tx = FloatArray(SAMPLES)
    private val ty = FloatArray(SAMPLES)
    private var count = 0
    private var head = 0

    /** The release's curve while the host builds its settle animations. */
    private var settle: Settle? = null

    /**
     * [curve] a frame ahead: an Animator's first frame draws its start value (fraction 0), which
     * stood the released cards still for a frame between the finger's last move and the settle.
     */
    private class Settle(val curve: SpringCurve, frameMs: Long) : Interpolator {
        private val lead = frameMs.coerceIn(0L, curve.durationMs / 2)
        val durationMs = (curve.durationMs - lead).coerceAtLeast(1L)

        override fun getInterpolation(input: Float): Float =
            curve.getInterpolation((input * durationMs + lead) / curve.durationMs)
    }

    private fun frameMs(): Long = runCatching {
        val m = android.view.Choreographer::class.java.getMethod("getFrameIntervalNanos")
        ((m.invoke(android.view.Choreographer.getInstance()) as Long) / 1_000_000L).coerceIn(4L, 20L)
    }.getOrDefault(8L)

    fun install(ctx: HookContext) {
        val controller = ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.NoButtonNavbarToOverviewTouchController")
        val reached = controller.getDeclaredField("mReachedOverview").apply { isAccessible = true }
        val recentsField = controller.getDeclaredField("mRecentsView").apply { isAccessible = true }
        val pauseField = controller.getDeclaredField("mMotionPauseDetector").apply { isAccessible = true }
        val recents = ctx.findClass("com.android.quickstep.views.RecentsView")
        @Suppress("UNCHECKED_CAST")
        val translation = recents.getField("TASK_SECONDARY_TRANSLATION").get(null) as android.util.FloatProperty<Any>
        val onDrag = controller.declaredMethods.single { it.name == "onDrag" && it.parameterCount == 3 }
        ctx.module.hook(onDrag).intercept { chain ->
            val r = chain.proceed()
            runCatching {
                if (reached.getBoolean(chain.thisObject)) {
                    val rv = recentsField.get(chain.thisObject) as View
                    sample(translation.get(rv) as Float, rv.translationX, rv.translationY)
                } else {
                    count = 0
                }
            }
            r
        }
        val dragEnd = controller.declaredMethods.single { it.name == "goToOverviewOrHomeOnDragEnd" && it.parameterCount == 1 }
        runCatching { ctx.deoptimize(dragEnd) }
        val isPaused = pauseField.type.getMethod("isPaused")
        ctx.module.hook(dragEnd).intercept { chain ->
            val curve = runCatching {
                if (!reached.getBoolean(chain.thisObject) || !(isPaused.invoke(pauseField.get(chain.thisObject)) as Boolean)) return@runCatching null
                val rv = recentsField.get(chain.thisObject) as View
                releaseCurve(translation.get(rv) as Float, rv.translationX, rv.translationY)
            }.onFailure { ctx.logError("Recents release keeps the host's curve", it) }.getOrNull()
            count = 0
            if (curve == null) return@intercept chain.proceed()
            val settled = Settle(curve, frameMs())
            settle = settled
            try {
                val r = chain.proceed()
                // The translation's ViewPropertyAnimator starts on the next frame: its duration and
                // interpolator are still read then.
                runCatching {
                    (recentsField.get(chain.thisObject) as View).animate().setDuration(settled.durationMs).setInterpolator(settled)
                }
                r
            } finally {
                settle = null
            }
        }
        // The resistance's settle: the duration is read before prepareForAtomicAnimation, the
        // interpolators after it.
        val manager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
        val config = ctx.findClass("com.android.launcher3.states.StateAnimationConfig")
        val duration = config.getField("duration")
        val interpolators = config.getDeclaredField("mInterpolators").apply { isAccessible = true }
        val atomic = manager.declaredMethods.single { it.name == "createAtomicAnimation" && it.parameterCount == 3 && !it.isBridge }
        ctx.module.hook(atomic).intercept { chain ->
            settle?.let { duration.setLong(chain.getArg(2), it.durationMs) }
            chain.proceed()
        }
        val factory = ctx.findClass("com.android.quickstep.util.RecentsAtomicAnimationFactory")
        val prepare = factory.declaredMethods.single { it.name == "prepareForAtomicAnimation" && it.parameterCount == 3 && !it.isBridge }
        ctx.module.hook(prepare).intercept { chain ->
            val r = chain.proceed()
            settle?.let { c ->
                @Suppress("UNCHECKED_CAST")
                val array = interpolators.get(chain.getArg(2)) as Array<Interpolator?>
                array.fill(c)
            }
            r
        }
    }

    private fun sample(t: Float, x: Float, y: Float) {
        time[head] = System.nanoTime()
        secondary[head] = t
        tx[head] = x
        ty[head] = y
        head = (head + 1) % SAMPLES
        if (count < SAMPLES) count++
    }

    /**
     * The settle for the farthest of the three moves (the resistance's secondary translation, or
     * RecentsView's own), from its speed (units/s, least squares over the last [WINDOW_NANOS]).
     */
    private fun releaseCurve(t: Float, x: Float, y: Float): SpringCurve {
        val values = when {
            kotlin.math.abs(t) >= kotlin.math.abs(x) && kotlin.math.abs(t) >= kotlin.math.abs(y) -> secondary to t
            kotlin.math.abs(y) >= kotlin.math.abs(x) -> ty to y
            else -> tx to x
        }
        val v = velocity(values.first)
        LauncherTrace.write("M resist release from ${"%.1f".format(values.second)} at ${"%.0f".format(v)}/s")
        return SpringCurve.of(v, values.second, 0f)
    }

    private fun velocity(v: FloatArray): Float {
        if (count < 2) return 0f
        val newest = (head + SAMPLES - 1) % SAMPLES
        val now = System.nanoTime()
        // A finger held still since its last move has no speed left.
        if (now - time[newest] > WINDOW_NANOS) return 0f
        var n = 0
        var st = 0.0
        var sv = 0.0
        var stt = 0.0
        var stv = 0.0
        for (k in 0 until count) {
            val i = (newest - k + SAMPLES) % SAMPLES
            val dt = (time[i] - time[newest]) / 1e9
            if (-dt * 1e9 > WINDOW_NANOS) break
            n++
            st += dt
            sv += v[i]
            stt += dt * dt
            stv += dt * v[i]
        }
        if (n < 2) return 0f
        val d = n * stt - st * st
        return if (d <= 0.0) 0f else ((n * stv - st * sv) / d).toFloat()
    }
}
