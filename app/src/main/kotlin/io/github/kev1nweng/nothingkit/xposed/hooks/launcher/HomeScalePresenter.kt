package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import android.view.ViewTreeObserver
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.motion.Spring
import java.util.WeakHashMap

/**
 * The single writer of the workspace's and hotseat's drawn scale.
 *
 * Two sources decide where it goes, never at once:
 * - the launcher's state, through `MultiScalePropertyFactory.apply(view, aggregated)` (the min /
 *   max-bounded product of each index's value; index 2 is the state's): the drag-driven
 *   NORMAL → HINT_STATE, the atomic OVERVIEW animation `MotionPauseDetector` starts while the
 *   finger still moves, spring-loaded, …;
 * - a transition that [hold]s it: [WallpaperZoomFollow] (app launches, going home, [HomePeek]).
 *   While held, state writes are recorded but not shown; [release] hands back to the state.
 *
 * Nothing's own launch / home zoom wrote index 2 too, and so did the follower: a follower left
 * behind by one swipe home kept writing index 2 from the depth while the next swipe up from home
 * ran HINT_STATE on it, alternating with the state animation every frame (the home screen's
 * twitch under a slow hand).
 *
 * Whatever decides, the value is only the target of a critically damped spring that keeps its
 * value and speed across retargets (the way iOS retargets instead of restarting), drawn once per
 * frame in pre-draw: a change of intent (hint → recents, the gesture's verdict, a hold taken or
 * released) changes where it goes, never its speed. Between frames the view carries the target,
 * so code reading the scale right after a change (the swipe home's landing rect, read just after
 * [WallpaperZoomFollow.end]) sees it at rest; pre-draw puts back the spring's value before
 * anything draws. A hidden view (alpha 0, not shown) follows its target at once. Main thread.
 */
internal object HomeScalePresenter {
    /**
     * Spring response (s): tracking a moving finger it lags by 2/ω ≈ 32ms, short enough to read
     * as attached, long enough to smooth a hand-over.
     */
    private const val RESPONSE = 0.1
    private const val DAMPING = 1.0

    private const val EPSILON = 1e-4

    /**
     * Exponential tail ([hold] `accelTail`): once the spring closes in at [TAIL_RATE] (its speed
     * over the distance left, 1/s; it rises from 0 on a spring started at rest) the rest decays at
     * that constant rate, an easeOutExpo's end: position and speed stay continuous, and the speed
     * keeps falling in proportion instead of the spring's near-linear stop (its rate keeps rising).
     * [TAIL_RAMP] eases the rate onto [TAIL_RATE] if a frame overshot the hand-over.
     */
    private const val TAIL_SWITCH = 8.0
    private const val TAIL_RATE = 8.0
    private const val TAIL_RAMP = 0.06

    /** Settled on the tail (scale): its last 0.03% is under a pixel. */
    private const val TAIL_EPSILON = 3e-4

    /** An exponential tail toward [target] from [r1] left at [t1] (ns), its rate rising from [k1]. */
    private class Tail(val t1: Long, val r1: Double, val k1: Double, val target: Double) {
        /** Distance left and speed toward the target at [t]. */
        fun at(t: Long): Pair<Double, Double> {
            val tau = ((t - t1).coerceAtLeast(0L)) / 1e9
            val e = kotlin.math.exp(-tau / TAIL_RAMP)
            val integral = TAIL_RATE * tau - (TAIL_RATE - k1) * TAIL_RAMP * (1.0 - e)
            val r = r1 * kotlin.math.exp(-integral)
            val k = TAIL_RATE - (TAIL_RATE - k1) * e
            return r to k * r
        }
    }

    /** Whether [s], heading for its target, closes in fast enough to hand over to a [Tail]. */
    private fun tailFrom(s: Spring, t: Long): Tail? {
        val left = s.target - s.value
        if (kotlin.math.abs(left) < 1e-6) return null
        val rate = s.velocity / left
        return if (rate >= TAIL_SWITCH) Tail(t, left, rate, s.target) else null
    }

    private class Presented(val view: View, start: Float) : ViewTreeObserver.OnPreDrawListener {
        val spring = Spring()
        /** The state's aggregated value, last written. */
        var state = start
        /** A transition's value, overriding [state]. */
        var held: Float? = null
        val target get() = held ?: state
        /** Scale on screen (the spring's last value). */
        var shown = start
        var observer: ViewTreeObserver? = null

        /** Spring params for the current target: a hold's, or [RESPONSE] / [DAMPING] for the state. */
        var response = RESPONSE
        var damping = DAMPING

        /** Whether the current hold settles on an accelerating tail ([TAIL_SWITCH]). */
        var accelTail = false

        /** The tail it is on, if it handed over. */
        var tail: Tail? = null

        /** The director's value for the next pre-draw ([drive]): drawn as is, no spring. */
        var direct: Float? = null

        /** The director has the scale ([drive] until [release]). */
        var driven = false

        /** Called once when the held scale settles on its target. */
        var onSettled: (() -> Unit)? = null

        /** The view's own pivot, to restore once back at scale 1 (null: not changed). */
        var pivot: Pair<Float, Float>? = null
        var pivotSet = false

        init {
            spring.start(start.toDouble(), 0.0, start.toDouble(), now(), RESPONSE, DAMPING)
        }

        fun schedule() {
            if (observer?.isAlive != true) {
                observer = view.viewTreeObserver.also { it.addOnPreDrawListener(this) }
            }
            view.postInvalidateOnAnimation()
        }

        override fun onPreDraw(): Boolean {
            val t = now()
            if (driven) {
                // The director's value, as last driven (its speed is in the spring for a hand-back).
                // Any pre-draw re-shows it: a second traversal in the frame, a raw write between.
                direct?.let { d ->
                    direct = null
                    shown = d
                    LauncherTrace.log { "present ${view.javaClass.simpleName} $d driven → $held" }
                }
                set(view, shown)
                observer?.let { if (it.isAlive) it.removeOnPreDrawListener(this) }
                observer = null
                return true
            }
            val goal = target.toDouble()
            if (view.alpha == 0f || !view.isShown) {
                tail = null
                spring.start(goal, 0.0, goal, t, response, damping)
            } else {
                val on = tail
                if (on != null && (on.target != goal || !accelTail)) {
                    // Retargeted off the tail: back on the spring from where it is, at its speed.
                    val (r, v) = on.at(t)
                    tail = null
                    spring.start(on.target - r, v * kotlin.math.sign(on.r1), goal, t, response, damping)
                } else if (on == null &&
                    (spring.target != goal || spring.response != response || spring.damping != damping)
                ) {
                    spring.retarget(goal, t, response, damping)
                }
            }
            val settled: Boolean
            val on = tail
            if (on != null) {
                val (r, _) = on.at(t)
                settled = kotlin.math.abs(r) < TAIL_EPSILON
                shown = if (settled) goal.toFloat() else (on.target - r).toFloat()
                if (settled) {
                    tail = null
                    spring.start(goal, 0.0, goal, t, response, damping)
                }
            } else {
                spring.evaluate(t)
                if (accelTail) tail = tailFrom(spring, t)
                settled = tail == null && spring.isSettled(EPSILON)
                if (settled) spring.snap()
                shown = spring.value.toFloat()
            }
            LauncherTrace.log { "present ${view.javaClass.simpleName} $shown → $goal held=${held != null} v=${"%.2f".format(spring.velocity)}" }
            set(view, shown)
            if (settled) {
                if (held == null && shown == 1f) restorePivot()
                onSettled?.let { cb -> onSettled = null; if (held != null) view.post(cb) }
                observer?.let { if (it.isAlive) it.removeOnPreDrawListener(this) }
                observer = null
            } else {
                view.postInvalidateOnAnimation()
            }
            return true
        }

        fun restorePivot() {
            val p = pivot ?: return
            pivot = null
            if (!pivotSet) view.resetPivot() else {
                view.pivotX = p.first
                view.pivotY = p.second
            }
        }
    }

    private val presented = WeakHashMap<View, Presented>()

    /** Frame time of the frame being drawn (pre-draw runs inside it). */
    private fun now(): Long = android.view.animation.AnimationUtils.currentAnimationTimeMillis() * 1_000_000L

    private fun set(view: View, scale: Float) {
        if (view.scaleX != scale) view.scaleX = scale
        if (view.scaleY != scale) view.scaleY = scale
    }

    private fun of(view: View) = presented.getOrPut(view) { Presented(view, view.scaleX) }

    /** The scale [view] will be drawn at, at [timeNanos] (uptime), if nothing changes its target. */
    fun predict(view: View, timeNanos: Long): Float? {
        val p = presented[view] ?: return null
        val goal = p.target.toDouble()
        p.tail?.let { if (it.target == goal) return (goal - it.at(timeNanos).first).toFloat() }
        val s = p.spring.copy()
        val t0 = now()
        if (s.target != goal || s.response != p.response || s.damping != p.damping) s.retarget(goal, t0, p.response, p.damping)
        if (p.accelTail) {
            // Step ahead to where it hands over to the tail, if it does before then.
            var t = t0
            while (t < timeNanos) {
                t = minOf(t + 4_000_000L, timeNanos)
                s.evaluate(t)
                tailFrom(s, t)?.let { return (goal - it.at(timeNanos).first).toFloat() }
            }
            return s.value.toFloat()
        }
        s.evaluate(timeNanos)
        return s.value.toFloat()
    }

    /** The scale [view] is drawn at. */
    fun shown(view: View): Float = presented[view]?.shown ?: view.scaleX

    /**
     * A transition takes [view]'s scale to [value] on a spring of [response] (s) / [damping], about
     * ([pivotX], [pivotY]) if given; [onSettled] runs (posted) once it settles there.
     */
    fun hold(
        view: View, value: Float, pivotX: Float? = null, pivotY: Float? = null,
        response: Double = RESPONSE, damping: Double = DAMPING, onSettled: (() -> Unit)? = null,
        accelTail: Boolean = false,
    ) {
        val p = of(view)
        p.response = response
        p.damping = damping
        p.accelTail = accelTail
        p.driven = false
        p.onSettled = onSettled
        if (pivotX != null && pivotY != null) {
            if (p.pivot == null) {
                p.pivotSet = view.isPivotSet
                p.pivot = view.pivotX to view.pivotY
            }
            view.pivotX = pivotX
            view.pivotY = pivotY
        }
        p.held = value
        set(view, value)
        p.schedule()
    }

    /**
     * The director's HomeScale (M4): [view] is drawn at [value] this frame, moving at [velocity]
     * (1/s) toward [rest], which the view carries between frames (a landing rect read after a
     * release sees it at rest). The pivot is set every time: the host's state changes and its
     * predictive back move it.
     */
    fun drive(view: View, value: Float, velocity: Float, rest: Float, pivotX: Float, pivotY: Float) {
        val p = of(view)
        if (p.pivot == null) {
            p.pivotSet = view.isPivotSet
            p.pivot = view.pivotX to view.pivotY
        }
        if (view.pivotX != pivotX) view.pivotX = pivotX
        if (view.pivotY != pivotY) view.pivotY = pivotY
        p.response = RESPONSE
        p.damping = DAMPING
        p.accelTail = false
        p.tail = null
        p.onSettled = null
        p.held = rest
        p.driven = true
        p.direct = value
        p.shown = value
        // So a hand-back (or a frame the director misses) carries on from here at this speed.
        p.spring.start(value.toDouble(), velocity.toDouble(), rest.toDouble(), now(), RESPONSE, DAMPING)
        set(view, rest)
        p.schedule()
    }

    /** [view] is at [rest] until the next pre-draw (the director's target changed out of frame). */
    fun rest(view: View, rest: Float) {
        val p = presented[view] ?: return
        if (p.held == null) return
        p.held = rest
        set(view, rest)
        p.schedule()
    }

    /** The launcher state's scale for [view] (its last aggregate), null before any. */
    fun state(view: View): Float? = presented[view]?.state

    /**
     * The transition is over: [view] goes back to the state's scale, from where it is, or from the
     * director's [value] / [velocity] now (its spring kept running on its own since the last drive).
     */
    fun release(view: View, value: Float? = null, velocity: Float = 0f) {
        val p = presented[view] ?: return
        if (p.held == null) return
        if (value != null) {
            p.spring.start(value.toDouble(), velocity.toDouble(), p.state.toDouble(), now(), RESPONSE, DAMPING)
            p.shown = value
        }
        p.held = null
        p.driven = false
        p.direct = null
        p.onSettled = null
        p.accelTail = false
        // The state's own changes (a drag, its animations) are followed closely again.
        p.response = RESPONSE
        p.damping = DAMPING
        set(view, p.state)
        p.schedule()
    }

    fun install(ctx: HookContext) {
        val factory = ctx.findClass("com.android.launcher3.util.MultiScalePropertyFactory")
        val apply = factory.getDeclaredMethod("apply", View::class.java, Float::class.javaPrimitiveType)
        // `apply` is two calls long: deoptimize its caller so the hook is not inlined away.
        val property = ctx.findClass("com.android.launcher3.util.MultiScalePropertyFactory\$MultiScaleProperty")
        property.declaredMethods.filter { it.name == "setValue" }.forEach { runCatching { ctx.deoptimize(it) } }
        ctx.module.hook(apply).intercept { chain ->
            val view = chain.getArg(0) as? View
            val before = view?.scaleX ?: 1f
            val result = chain.proceed()
            if (view == null) return@intercept result
            runCatching {
                val p = presented.getOrPut(view) { Presented(view, before) }
                p.state = chain.getArg(1) as Float
                p.held?.let { set(view, it) }
                p.schedule()
            }.onFailure { ctx.logError("Home scale presenter failed", it) }
            result
        }
    }
}
