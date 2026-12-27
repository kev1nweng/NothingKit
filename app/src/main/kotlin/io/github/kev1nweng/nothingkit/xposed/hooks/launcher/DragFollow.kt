package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.MotionEvent
import android.view.VelocityTracker
import io.github.kev1nweng.nothingkit.director.DragAhead
import io.github.kev1nweng.nothingkit.director.FollowSpring
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference

/**
 * The dragged displacement (docs/gesture-start.md §4.6, §10). The swipe's window, cards and home
 * screen follow one value, the displacement `AbsSwipeUpHandler.updateDisplacement` is given; the
 * touch stream, the pause detector, the release velocity and the verdict read the real finger.
 *
 * - Follow spring (§10, default): the finger's displacement is the target of iOS's tracking
 *   spring ([FollowSpring]), retargeted at every event with position and velocity kept; the
 *   handler gets the spring's value. It trails a steady finger by 2ζ/ω (≈27 ms, as on iOS) and
 *   swings ≈10 % past a stopping one. Trace flag `6` drops it.
 * - Lead (F13–F15, only without the spring): the displacement runs [DragAhead.AHEAD_MS] ahead
 *   along the finger's velocity (the consumer's own `VelocityTracker`), decayed once no event
 *   came for [DragAhead.STALE_MS] (a held finger sends none). Through the spring it doubled the
 *   overshoot (§10.3). Trace flag `5` drops it.
 *
 * A held finger sends no events: the frame driver ([frame], [DirectorDrive]) moves both on its
 * clock. Only while the drive runs, which owns that clock, and for a swipe [SwipeLink] tracks.
 */
internal object DragFollow {
    private var consumer: WeakReference<Any>? = null
    private lateinit var tracker: java.lang.reflect.Field
    private lateinit var pointer: java.lang.reflect.Field
    private lateinit var navBar: java.lang.reflect.Field
    private lateinit var update: java.lang.reflect.Method

    private var lead = true
    private var spring: FollowSpring? = null

    // Main thread.
    private var handler: WeakReference<Any>? = null
    private var lastRaw = 0f
    private var lastAhead = 0.0
    private var shownAhead = 0.0
    private var lastEventNanos = 0L
    private var dragging = false
    private var following = false
    private var lastShown = Float.NaN

    private var downX = 0f
    private var downY = 0f

    /** The swiping finger's travel since its touch-down, px, up negative; NaN when unknown ([SwipeVerdict]). */
    var travelX = Float.NaN
        private set
    var travelY = Float.NaN
        private set

    /** The highest [travelY] so far. */
    var peakY = 0f
        private set

    /** Trace flag `L` (the latency probe): every step is logged. */
    private var logged = false

    /** The shown displacement may still move with no event: a lead to decay or a spring short of rest. */
    val busy: Boolean
        get() = dragging && following && (shownAhead != 0.0 || spring?.settled(0.25) == false)

    fun install(ctx: HookContext) {
        spring = if (LauncherTrace.has('6')) null else FollowSpring()
        // The lead is for the spring-less path: fed through the spring it doubled the overshoot (§10.3).
        lead = spring == null && !LauncherTrace.has('5')
        if (!lead && spring == null) return
        logged = LauncherTrace.has('L')
        val consumerClass = ctx.findClass("com.android.quickstep.inputconsumers.OtherActivityInputConsumer")
        tracker = consumerClass.getDeclaredField("mVelocityTracker").apply { isAccessible = true }
        pointer = consumerClass.getDeclaredField("mActivePointerId").apply { isAccessible = true }
        navBar = consumerClass.getDeclaredField("mNavBarPosition").apply { isAccessible = true }
        ctx.module.hook(consumerClass.getDeclaredMethod("onMotionEvent", MotionEvent::class.java)).intercept { chain ->
            val ev = chain.getArg(0) as? MotionEvent
            val action = ev?.actionMasked
            val track = action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
            if (ev != null) {
                lastEventNanos = ev.eventTimeNanos
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = ev.rawX
                    downY = ev.rawY
                    peakY = 0f
                }
                // A second finger ends the travel's meaning.
                travelX = if (ev.pointerCount == 1) ev.rawX - downX else Float.NaN
                travelY = if (ev.pointerCount == 1) ev.rawY - downY else Float.NaN
                if (travelY < peakY) peakY = travelY
                if (action == MotionEvent.ACTION_DOWN) {
                    following = false
                    spring?.begin()
                }
                dragging = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
            }
            if (track) consumer = WeakReference(chain.thisObject)
            try {
                chain.proceed()
            } finally {
                if (track) consumer = null
            }
        }
        val handlerClass = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        update = handlerClass.getDeclaredMethod("updateDisplacement", Float::class.javaPrimitiveType)
        ctx.module.hook(update).intercept { chain ->
            // Not from a touch event (our own frame replay, the host's own calls): as given.
            val c = consumer?.get() ?: return@intercept chain.proceed()
            lastRaw = chain.getArg(0) as Float
            if (!DirectorDrive.isOn() || !DirectorShadow.swipe.active) {
                // Not ours: the next one that is starts the spring afresh.
                following = false
                spring?.begin()
                shownAhead = 0.0
                return@intercept chain.proceed()
            }
            following = true
            handler = WeakReference(chain.thisObject)
            val ahead = if (!lead) 0.0 else runCatching {
                val vt = tracker.get(c) as VelocityTracker
                // The consumer computed it for this event (px/ms), on the displacement's axis
                // as `getDisplacement` takes it: y, or x with the navigation bar on a side.
                val id = pointer.getInt(c)
                val nav = navBar.get(c)
                val v = when {
                    nav.javaClass.getMethod("isRightEdge").invoke(nav) == true -> vt.getXVelocity(id)
                    nav.javaClass.getMethod("isLeftEdge").invoke(nav) == true -> -vt.getXVelocity(id)
                    else -> vt.getYVelocity(id)
                }
                DragAhead.ahead(v.toDouble())
            }.getOrDefault(0.0)
            lastAhead = ahead
            shownAhead = ahead
            val shown = spring?.retarget(lastRaw + ahead, lastEventNanos)?.toFloat() ?: (lastRaw + ahead.toFloat())
            lastShown = shown
            if (logged) LauncherTrace.write("L follow raw=${"%.1f".format(lastRaw)} ahead=${"%.1f".format(ahead)} shown=${"%.1f".format(shown)}")
            if (dragging) DirectorDrive.wake()
            if (shown == lastRaw) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = shown
            chain.proceed(args)
        }
        ctx.log("Drag follow on (lead ${if (lead) "${DragAhead.AHEAD_MS} ms" else "off"}, spring ${if (spring != null) "ζ ${FollowSpring.DAMPING} / ${FollowSpring.RESPONSE} s" else "off"})")
    }

    /** Each drive frame: a held finger's lead decays and its spring keeps moving. */
    fun frame(frameNanos: Long) {
        if (!busy) return
        val h = handler?.get() ?: return
        val a = DragAhead.decayed(lastAhead, (frameNanos - lastEventNanos) / 1e6)
        val s = spring
        val shown = when {
            s == null -> lastRaw + a.toFloat()
            a != shownAhead -> s.retarget(lastRaw + a, frameNanos).toFloat()
            else -> s.evaluate(frameNanos).toFloat()
        }
        shownAhead = a
        if (shown == lastShown) return
        lastShown = shown
        if (logged) LauncherTrace.write("L frame ahead=${"%.1f".format(a)} shown=${"%.1f".format(shown)}")
        runCatching { update.invoke(h, shown) }
    }
}
