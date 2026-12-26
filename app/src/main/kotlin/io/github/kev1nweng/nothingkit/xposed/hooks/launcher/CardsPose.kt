package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.SystemClock
import android.util.FloatProperty
import android.view.Choreographer
import android.view.View
import io.github.kev1nweng.nothingkit.director.HostFollow
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method
import kotlin.math.abs

/**
 * The recents cards' pose, shown continuous whoever writes it (M6, plan §5.6, the Cards channel).
 *
 * Every card in overview, and the live tile with them (`RECENTS_SCALE_PROPERTY` also sets each
 * `TaskViewSimulator.recentsViewScale`), is placed from a few RecentsView properties: its scale,
 * the cards' secondary translation, the fullscreen progress (card ↔ window size, and the corner
 * radius with it) and the adjacent pages' offset. Stock writes each from many places that don't
 * agree where it is: animators that start from their own value, the state's non-animated
 * `setState` at a transition's end, resets when a gesture is cut, `end()` on animators a new gesture
 * interrupts, controllers scrubbed by touch. Shown as written, each disagreement is a card that
 * jumps in size or place, or whose corners snap, and complex sequences stack them.
 *
 * So each property's writes go through one guarded setter: the host's value is the ledger (what
 * the property's getter returns, so stock's logic reads its own values), and what is applied is the
 * core's [HostFollow] of it: an animator's regular frames pass as they are, any other write that
 * lands off the host's motion is absorbed (position and speed kept) and eased onto the host's value
 * on a critically damped spring. The cards' rise ([CardsRise]) is composed on top. While a follower
 * still differs from the host, a frame callback re-applies it; with the cards not shown, writes
 * pass as they are and the followers start over.
 *
 * Main thread. One hook per setter / getter in the module ([CardsRise] has none of its own).
 */
internal object CardsPose {
    /** A guarded property; [jump] is how far off the host's motion a write may land unabsorbed. */
    private class Prop(val name: String, val property: FloatProperty<Any>, jumpOf: (View) -> Double) {
        private val jumpFn = jumpOf
        var follow: HostFollow? = null
        fun follower(rv: View): HostFollow = follow ?: HostFollow("cards $name", jumpFn(rv)).also { follow = it }
        /** The host's last value, NaN until written or read. */
        var host = Float.NaN
        /** The value last applied (with the rise), NaN when the host's is shown as is. */
        var applied = Float.NaN
    }

    private const val SCALE = 0
    private const val TRANSLATION = 1
    private const val FULLSCREEN = 2
    private const val ADJACENT = 3

    private val props = arrayOfNulls<Prop>(4)
    private var installed = false
    private var recents: View? = null

    /** A write from our own frame callback: applied as is. */
    private var applying = false

    private var redraw: Method? = null
    private var lastFrameTime: java.lang.reflect.Field? = null

    /** Settled when the shown value is this close to the host's (scale, px, progress, offset). */
    private val settle = doubleArrayOf(0.0005, 0.5, 0.002, 0.002)

    /** The rise's contribution, set by [CardsRise] each frame it moves. */
    var rise = 0f
        private set

    fun install(ctx: HookContext) {
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        fun prop(field: String): FloatProperty<Any> {
            @Suppress("UNCHECKED_CAST")
            return rv.getField(field).get(null) as FloatProperty<Any>
        }
        val dp = { v: View -> v.resources.displayMetrics.density.toDouble() }
        props[SCALE] = Prop("scale", prop("RECENTS_SCALE_PROPERTY")) { 0.006 }
        props[TRANSLATION] = Prop("translation", prop("TASK_SECONDARY_TRANSLATION")) { 4.0 * dp(it) }
        props[FULLSCREEN] = Prop("fullscreen", prop("FULLSCREEN_PROGRESS")) { 0.02 }
        props[ADJACENT] = Prop("adjacent", prop("ADJACENT_PAGE_HORIZONTAL_OFFSET")) { 0.02 }
        for (i in props.indices) guard(ctx, i)
        hookLaunch(ctx)
        contentAlpha = prop("CONTENT_ALPHA")
        bypass = LauncherTrace.has('C')
        redraw = rv.getMethod("redrawLiveTile")
        lastFrameTime = runCatching {
            Choreographer::class.java.getDeclaredField("mLastFrameTimeNanos").apply { isAccessible = true }
        }.getOrNull()
        installed = true
    }

    private fun guard(ctx: HookContext, index: Int) {
        val p = props[index]!!
        val methods = p.property.javaClass.declaredMethods
        // The typed setter (the bridge from FloatProperty.setValue(Object, float) calls it).
        val set = methods.first { it.name == "setValue" && it.parameterCount == 2 && it.parameterTypes[1] == Float::class.javaPrimitiveType && !it.isBridge }
        ctx.module.hook(set).intercept { chain ->
            if (applying) return@intercept chain.proceed()
            val view = chain.getArg(0) as View
            val host = chain.getArg(1) as Float
            val shown = runCatching { onHostWrite(index, view, host) }
                .onFailure { LauncherHealth.violation("cards pose", it) }.getOrNull() ?: host
            if (shown == host) {
                p.applied = Float.NaN
                chain.proceed()
            } else {
                p.applied = shown
                val args = chain.args.toTypedArray()
                args[1] = shown
                chain.proceed(args)
            }
        }
        val get = methods.first { it.name == "get" && it.parameterCount == 1 && !it.isBridge }
        ctx.module.hook(get).intercept { chain ->
            if (!rawRead && !p.applied.isNaN() && !p.host.isNaN()) p.host else chain.proceed()
        }
    }

    /** The getters read the view itself, not the ledger ([adoptDirectWrites]). */
    private var rawRead = false

    /**
     * The host also sets these through RecentsView's own setters (`setFullscreenProgress` in
     * `RecentsViewStateController.setState` and the quick switch controllers), which the ledger
     * never sees: a follower still easing then wrote over the state's value and, settled, left the
     * stale one for good (a big rounded card at a background state's pose). What the view holds
     * that differs from what was last written is such a write: it becomes the host's value.
     */
    private fun adoptDirectWrites(rv: View, t: Long) {
        for (i in props.indices) {
            val p = props[i] ?: continue
            if (p.host.isNaN()) continue
            val written = if (p.applied.isNaN()) p.host else p.applied
            rawRead = true
            val raw = try {
                runCatching { p.property.get(rv) }.getOrNull()
            } finally {
                rawRead = false
            } ?: continue
            if (abs(raw - written) <= 1e-4f) continue
            LauncherTrace.write("M cards ${p.name} written directly: $raw (ours $written)")
            p.host = raw
            p.applied = Float.NaN
            p.follow?.reset(raw.toDouble(), t)
        }
    }

    /**
     * A launch from recents places the app's window by the host's pose (its `TaskViewSimulator`s
     * read RecentsView's getters, the ledger), so from its composition until it ends the cards
     * show the host's values: smoothed there, a launch tapped while the entry still moved (the
     * adjacent offset eased from 0.09 to the host's 0) drew the card off the window that grew out
     * of it, a doubled card that then jumped onto the window.
     */
    private var launchUntil = 0L

    fun launchHeld(): Boolean = SystemClock.uptimeMillis() < launchUntil

    private fun hookLaunch(ctx: HookContext) {
        val utils = ctx.findClassOrNull("com.android.quickstep.TaskViewUtils") ?: return
        utils.declaredMethods.filter { it.name == "composeRecentsLaunchAnimator" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                runCatching {
                    launchUntil = SystemClock.uptimeMillis() + LAUNCH_HOLD_MS
                    recents?.let { rv ->
                        if (props.any { it != null && !it.applied.isNaN() }) LauncherTrace.write("M cards host pose for the launch")
                        settleAll(rv)
                    }
                    CardsContinuity.launchStarts(chain.getArg(1) as? View)
                }.onFailure { LauncherHealth.violation("cards pose launch", it) }
                chain.proceed()
            }
        }
    }

    /** The launch's animation is 336 ms; a little more for its end callbacks. */
    private const val LAUNCH_HOLD_MS = 600L

    private fun frameTime(): Long = runCatching { lastFrameTime?.getLong(Choreographer.getInstance()) }.getOrNull()
        ?.takeIf { it > 0 } ?: System.nanoTime()

    private var contentAlpha: FloatProperty<Any>? = null

    /** Trace flag `C`: every write shown as the host wrote it (the rise still composed), for A/B runs. */
    private var bypass = false

    /**
     * Whether the cards are on screen, the only time a jump shows: RecentsView shown with its
     * content (`CONTENT_ALPHA`) not faded out. Before the cards appear (a swipe's start, where
     * the host places RecentsView for the entry) its writes are the cards' starting pose.
     */
    private fun engaged(rv: View): Boolean = !bypass && !launchHeld() && DirectorDrive.isOn() && rv.isAttachedToWindow && rv.isShown &&
        (runCatching { contentAlpha?.get(rv) as Float }.getOrNull() ?: 1f) > 0f

    /** The value to apply for the host's write of [host]. */
    private fun onHostWrite(index: Int, rv: View, host: Float): Float {
        val p = props[index]!!
        if (recents !== rv) {
            recents = rv
            props.forEach { it?.follow = null }
        }
        p.host = host
        val t = frameTime()
        val f = p.follower(rv)
        val v = host.toDouble()
        val followed = if (!engaged(rv)) {
            f.reset(v, t)
            host
        } else {
            val writer = if (f.needsWriter(v, t)) writerOf(Throwable().stackTrace) else HostFollow.Writer.OTHER
            val before = f.absorbed
            val s = f.write(v, t, writer).toFloat()
            if (f.absorbed != before) LauncherTrace.write("M cards ${p.name} jump absorbed ${f.lastJump} (${writer.name.lowercase()})")
            if (f.isActive(t, settle[index])) schedule()
            s
        }
        return compose(index, rv, followed)
    }

    private fun compose(index: Int, rv: View, value: Float): Float = when (index) {
        SCALE -> CardsRise.composeScale(value, rise)
        TRANSLATION -> CardsRise.composeTranslation(rv, value, rise)
        else -> value
    }

    /**
     * Who wrote: an animator in one of its regular frames (its own value, however far it moved),
     * or anything else (a direct set; an animator's `end()`, or a listener of its start / end; a
     * controller scrubbed by touch: no animation frame on the stack). A controller played by an
     * animator (`AnimatorPlaybackController`) counts as the animator, and so does the swipe's shift. Only walked for writes that land off the host's motion.
     */
    private fun writerOf(stack: Array<StackTraceElement>): HostFollow.Writer {
        var frame = false
        for (e in stack) {
            val c = e.className
            // The swipe's shift (`AbsSwipeUpHandler.onCurrentShiftUpdated`): the finger through
            // [DragFollow]'s spring, or its release animation. Continuous already; absorbed, a
            // fast drag's every frame lagged and caught up after the release.
            if (e.methodName == "onCurrentShiftUpdated") return HostFollow.Writer.ANIMATOR
            // A listener's start / end callback sets values outright.
            if (e.methodName.startsWith("onAnimationEnd") || e.methodName.startsWith("onAnimationCancel") ||
                e.methodName.startsWith("onAnimationStart")) return HostFollow.Writer.OTHER
            if (!c.startsWith("android.animation.") && !c.startsWith("androidx.dynamicanimation.")) continue
            when (e.methodName) {
                "end", "skipToEnd", "skipToEndValue", "endAnimation", "cancel", "notifyEndListeners" -> return HostFollow.Writer.OTHER
                "doAnimationFrame" -> frame = true
            }
        }
        return if (frame) HostFollow.Writer.ANIMATOR else HostFollow.Writer.OTHER
    }

    private var posted = false
    private val callback = Choreographer.FrameCallback { runCatching { tick() }.onFailure { LauncherHealth.violation("cards pose frame", it) } }

    private fun schedule() {
        if (posted) return
        posted = true
        Choreographer.getInstance().postFrameCallback(callback)
    }

    /** Re-applies every follower still off the host's value; keeps frames until none is. */
    private fun tick() {
        posted = false
        val rv = recents ?: return
        if (!engaged(rv)) {
            settleAll(rv)
            return
        }
        val t = frameTime()
        adoptDirectWrites(rv, t)
        var active = false
        for (i in props.indices) {
            val p = props[i] ?: continue
            val f = p.follow ?: continue
            if (p.host.isNaN()) continue
            val on = f.isActive(t, settle[i])
            val value = compose(i, rv, if (on) f.shown(t).toFloat() else p.host)
            if (on) active = true
            if (value != (if (p.applied.isNaN()) p.host else p.applied)) apply(i, rv, value)
        }
        runCatching { redraw?.invoke(rv) }
        if (active) schedule()
    }

    private fun apply(index: Int, rv: View, value: Float) {
        val p = props[index]!!
        p.applied = if (value == p.host) Float.NaN else value
        applying = true
        try {
            p.property.setValue(rv, value)
        } finally {
            applying = false
        }
    }

    /** Shows the host's values (with the rise) and forgets every offset. */
    private fun settleAll(rv: View) {
        val t = frameTime()
        adoptDirectWrites(rv, t)
        for (i in props.indices) {
            val p = props[i] ?: continue
            if (p.host.isNaN()) continue
            p.follow?.reset(p.host.toDouble(), t)
            val value = compose(i, rv, p.host)
            if (!p.applied.isNaN() || value != p.host) apply(i, rv, value)
        }
    }

    /** The rise moved to [value] (stock's peak = 1): re-applied through the ledger. */
    fun setRise(rv: View?, value: Float) {
        if (!installed || rv == null || value == rise) return
        if (recents !== rv) {
            recents = rv
            props.forEach { it?.follow = null }
        }
        // The ledger from what is shown while nothing is composed.
        for (i in intArrayOf(SCALE, TRANSLATION)) {
            val p = props[i]!!
            if (p.host.isNaN() || (rise == 0f && p.applied.isNaN())) p.host = p.property.get(rv) as Float
        }
        rise = value
        val t = frameTime()
        for (i in intArrayOf(SCALE, TRANSLATION)) {
            val p = props[i]!!
            val f = p.follow
            val base = if (f != null && engaged(rv) && f.isActive(t, settle[i])) f.shown(t).toFloat() else p.host
            apply(i, rv, compose(i, rv, base))
        }
        runCatching { redraw?.invoke(rv) }
    }

    /** §8.3: the host's values from now on. */
    fun release() {
        val rv = recents ?: return
        rise = 0f
        settleAll(rv)
    }

    fun hostValue(index: Int): Float = props[index]?.host ?: Float.NaN
    val hostScale: Float get() = hostValue(SCALE)
    val hostTranslation: Float get() = hostValue(TRANSLATION)
}
