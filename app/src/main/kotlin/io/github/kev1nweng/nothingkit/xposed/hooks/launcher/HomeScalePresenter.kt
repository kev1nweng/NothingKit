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
            val goal = target.toDouble()
            if (view.alpha == 0f || !view.isShown) {
                spring.start(goal, 0.0, goal, t, response, damping)
            } else if (spring.target != goal || spring.response != response || spring.damping != damping) {
                spring.retarget(goal, t, response, damping)
            }
            spring.evaluate(t)
            val settled = spring.isSettled(EPSILON)
            if (settled) spring.snap()
            shown = spring.value.toFloat()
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
        val s = p.spring.copy()
        val goal = p.target.toDouble()
        if (s.target != goal || s.response != p.response || s.damping != p.damping) s.retarget(goal, now(), p.response, p.damping)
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
    ) {
        val p = of(view)
        p.response = response
        p.damping = damping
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

    /** The transition is over: [view] goes back to the state's scale, from where it is. */
    fun release(view: View) {
        val p = presented[view] ?: return
        if (p.held == null) return
        p.held = null
        p.onSettled = null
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
