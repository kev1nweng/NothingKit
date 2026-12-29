package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs
import kotlin.math.exp

/**
 * The swipe-up gesture's own record (docs/gesture-start.md §4.2): how it relates to the
 * transition before it, whether its recents animation has started, what its verdict may assume.
 * The adapter's hooks only ask it; none keeps a flag of its own. Fed every event [Director.step]
 * gets, on the main thread; times are the events' (CLOCK_MONOTONIC ns).
 */
class SwipeLink {
    // The transition before: a recents animation told to finish back to an app (plan §4.3).
    private var toAppSentAt = NEVER
    private var toAppCommitted = true
    private var launcherStoppedSince = NEVER

    // A recents animation the host will still finish to the launcher ([oweFinish]).
    private var finishOwedAt = NEVER
    private var owedCommitted = false

    // The current app swipe.
    /** An app swipe is under way: from its start to its handler's end. */
    var active = false
        private set

    /** It continues the previous gesture's recents animation (the host's flag). */
    var continued = false
        private set

    /** Its recents animation has started (it has had animation targets). */
    var started = false
        private set

    /** Its recents animation was cancelled before it started: the window never came. */
    var canceledBeforeStart = false
        private set

    /** The adapter took this gesture from the launcher's consumer ([take]). */
    var taken = false
        private set
    private var takenAt = NEVER

    fun step(e: Event) {
        when (e.type) {
            Ev.LAUNCH_REQUESTED, Ev.LAUNCH_STARTED, Ev.LAUNCHER_DESTROYED, Ev.INIT -> finishOwedAt = NEVER
            Ev.RECENTS_FINISH_COMMITTED -> owedCommitted = true
            // Focus alone may be from before: the finish is what gives the home screen the front.
            Ev.LAUNCHER_FOCUS -> if (e.flag && owedCommitted) finishOwedAt = NEVER
            else -> {}
        }
        when (e.type) {
            Ev.RECENTS_FINISH_SENT -> if (!e.flag) {
                toAppSentAt = e.time
                toAppCommitted = false
            } else {
                forgetFinishToApp()
            }
            // The home screen was in front since, or was told to be: the launcher resumed without
            // focus is no longer that finish's. Rapid sequences fit a whole launch and close
            // inside [TAKE_WINDOW_NANOS], and the swipe after them was taken as the app's: its
            // recents animation had no app to animate, WM cancelled it, the window never moved and
            // the release sent the home intent.
            Ev.LAUNCH_STARTED, Ev.CLOSE_STARTED, Ev.HOME_SWIPE_START -> forgetFinishToApp()
            Ev.RECENTS_FINISH_COMMITTED -> toAppCommitted = true
            Ev.LAUNCHER_STOPPED -> launcherStoppedSince = e.time
            Ev.LAUNCHER_STARTED -> launcherStoppedSince = NEVER
            Ev.APP_SWIPE_START -> {
                active = true
                continued = e.flag
                // A take at this gesture's touch-down comes before its start (the consumer is
                // chosen at the down, the gesture starts past the slop), and so may its recents
                // animation's start or cancel: those were recorded from the take on.
                taken = takePending(e.time)
                if (!taken) {
                    started = false
                    canceledBeforeStart = false
                    // An app swipe the host started by itself since that finish.
                    forgetFinishToApp()
                }
                takenAt = NEVER
            }
            Ev.RECENTS_ANIM_START -> if (active || takePending(e.time)) started = true
            Ev.RECENTS_ANIM_CANCELED, Ev.RECENTS_ANIM_FAILED -> recentsCanceled(e.time)
            Ev.HANDLER_INVALIDATED, Ev.LAUNCHER_DESTROYED, Ev.INIT -> {
                // One finish back to an app, one taken gesture: its own end makes the next record.
                if (taken) forgetFinishToApp()
                active = false
                taken = false
            }
            else -> {}
        }
    }

    /**
     * At [now] the host set out to finish the running recents animation to the launcher: a swipe
     * up in overview was released home, or a masked task (camera, finance, app lock) settled in
     * overview. It sends the finish only once a screenshot replaced the live window (made on a
     * background thread, 3–60 ms), and WM brings the launcher to the front after that.
     */
    fun oweFinish(now: Long) {
        finishOwedAt = now
        owedCommitted = false
    }

    /**
     * That finish is still to come: a gesture starting now is the launcher's. The host sees a
     * recents animation still running and no live tile any more, and let the gesture continue
     * that animation; the finish owed ended it a few ms later under the finger (a
     * lone card with no blur or icons, its release going nowhere).
     */
    fun finishOwed(now: Long): Boolean = finishOwedAt != NEVER && now - finishOwedAt <= OWED_NANOS

    private fun forgetFinishToApp() {
        toAppSentAt = NEVER
        toAppCommitted = true
    }

    /**
     * Row 4 of the overlap table (§4.3): a touch-down while the launcher is still resumed without
     * focus over an app, right after a recents animation was told to finish back to that app. The
     * host would pick its focus-less launcher consumer (the release sends a home intent, the app
     * closes with no speed); the gesture belongs to the app.
     */
    fun takesAfterFinishToApp(now: Long, launcherResumedWithoutFocus: Boolean, runningTaskIsHome: Boolean): Boolean =
        launcherResumedWithoutFocus && !runningTaskIsHome && toAppSentAt != NEVER &&
            now - toAppSentAt <= TAKE_WINDOW_NANOS && (launcherStoppedSince == NEVER || launcherStoppedSince < toAppSentAt)

    /**
     * A recents animation was cancelled ([Ev.RECENTS_ANIM_CANCELED], or the adapter's report from
     * the callbacks: one WM refuses before its start never reaches the handler, F11). Not an event
     * of its own: the regions treat the handler's cancel as the gesture taken away, and the
     * callbacks also report cancels in overview that are no such thing.
     */
    fun recentsCanceled(time: Long) {
        if ((active || takePending(time)) && !started) canceledBeforeStart = true
    }

    /** The adapter took the gesture starting with the touch-down at [now]. */
    fun take(now: Long) {
        takenAt = now
        started = false
        canceledBeforeStart = false
    }

    /** A take waits for its gesture's start. */
    private fun takePending(now: Long) = takenAt != NEVER && now - takenAt <= TAKE_TO_START_NANOS

    /** The gesture at [now] is a taken one: started, or its touch-down was taken and it has not started yet. */
    fun isTaken(now: Long): Boolean = (active && taken) || takePending(now)

    /** Cheap first check for [takesAfterFinishToApp]: a finish back to an app is recent enough. */
    fun mayTake(now: Long): Boolean = toAppSentAt != NEVER && now - toAppSentAt <= TAKE_WINDOW_NANOS

    /**
     * The taken gesture's recents animation may not be requested yet: Shell has not reported the
     * finish back to the app, and WM cancels a start made before it (F11). At most [HOLD_NANOS]
     * after that finish was sent.
     */
    fun holdsStart(now: Long): Boolean =
        !toAppCommitted && toAppSentAt != NEVER && now - toAppSentAt <= HOLD_NANOS

    /** Until when a start held now may wait. */
    fun holdDeadline(): Long = toAppSentAt + HOLD_NANOS

    /**
     * The host's `isScrollingToNewTask` ([host]) with no animation targets yet ([hasTargets]):
     * AOSP reads that as a continued gesture and says yes, also for a flick released before its
     * own recents animation came (F6). Before the window ever came, the release's direction
     * decides: sideways is another task (a quick-switch flick, F8), up is not. The recents pages
     * can't tell, they keep the last gesture's (F7).
     */
    fun scrollsToNewTask(host: Boolean, hasTargets: Boolean, vx: Float, vy: Float): Boolean =
        if (!host || hasTargets || started || continued) host else abs(vx) > abs(vy)

    companion object {
        const val NEVER = Long.MIN_VALUE

        /** Lifted past this share of the display's height, a swipe up is a swipe home unless [switchesFromHigh]. */
        const val HIGH_LIFT = 0.12f

        /** A switch from high up goes at least this share of the display's width sideways… */
        const val SWITCH_WIDTH = 0.15f

        /** … and at least this share of the lift. */
        const val SWITCH_SLOPE = 0.4f

        /** The share of the lift a fling down has undone when it means the app again. */
        const val RETURN_SHARE = 0.2f

        /** Sideways speed (px/ms) below which its sign says nothing. */
        const val STILL_VX = 0.3f

        /**
         * May a release switch tasks, going by where the finger went (docs/gesture-start.md §4.5)?
         * The host decides by the release velocity alone: a finger that carried the window far up
         * and hooked sideways as it left the glass (978 px up, 52 px across, vx 6.9 px/ms)
         * switched to the neighbouring app. Low down, where quick switches are made, the host's
         * answer stands; from high up the finger must have travelled sideways too, the way it is
         * moving. [dx] / [dy]: finger's travel since the touch-down, up negative.
         */
        fun switchesFromHigh(dx: Float, dy: Float, vx: Float, width: Float, height: Float): Boolean {
            val lift = -dy
            if (dx.isNaN() || dy.isNaN() || lift < HIGH_LIFT * height) return true
            if (abs(vx) > STILL_VX && vx * dx < 0) return false
            return abs(dx) >= maxOf(SWITCH_WIDTH * width, SWITCH_SLOPE * lift)
        }

        /**
         * The target of a release whose switch [switchesFromHigh] refused, the host having decided
         * [host] without it. A hook back is no way back to the app unless it is a real fling down
         * ([flingY], more down than across, and [back] px down from the highest point, a good part
         * of that [peak] lift); a pause's own answer (recents, or its replacement while recents
         * are disabled) stays.
         */
        fun targetWithoutSwitch(host: EndTarget, vx: Float, vy: Float, flingY: Boolean, paused: Boolean, back: Float, peak: Float): EndTarget = when {
            host != EndTarget.NEW_TASK && host != EndTarget.LAST_TASK -> host
            flingY && vy > 0 && vy > abs(vx) && back >= RETURN_SHARE * peak -> EndTarget.LAST_TASK
            paused && !flingY -> host
            else -> EndTarget.HOME
        }

        /** How long after a finish back to an app a touch-down may still find the launcher resumed. */
        const val TAKE_WINDOW_NANOS = 600_000_000L

        /** A finish owed is over within this whatever became of it. */
        const val OWED_NANOS = 1_000_000_000L

        /** A touch-down's take applies to the gesture that starts within this. */
        const val TAKE_TO_START_NANOS = 400_000_000L

        /** A held start waits at most this after the finish was sent. */
        const val HOLD_NANOS = 300_000_000L

        /**
         * Released to another task or back to the app, the release animator's end is where the
         * host starts the task and finishes the recents animation (F9): its duration stays the
         * host's, only the curve is ours.
         */
        fun keepsHostDuration(target: EndTarget): Boolean = target == EndTarget.NEW_TASK || target == EndTarget.LAST_TASK
    }
}

/**
 * The swipe's start (§4.4): the window can only move once the recents animation hands over its
 * leash, 95–120 ms in, by when the finger is far ahead. The gap between the full window and
 * where the finger has it, frozen when the gesture's first frame shows, is added to the
 * tracking and decays from rest: (1 + yt) e^(−yt). The finger's moves pass 1:1 (a blend weight
 * scaled them, F4).
 */
object CatchUp {
    /** y (1/s): 5% left at yt = 4.74, ≈150 ms. */
    const val RATE = 32.0

    /** Below this the offset counts as gone. */
    const val DONE = 0.002

    /** The share of the frozen offset left [seconds] after the first frame showed. */
    fun remaining(seconds: Double): Double {
        if (seconds <= 0.0) return 1.0
        val x = RATE * seconds
        val r = (1.0 + x) * exp(-x)
        return if (r < DONE) 0.0 else r
    }
}

/**
 * Least-squares slope of the newest samples within [windowNanos] (like `VelocityTracker`'s
 * line fit): one late frame does not skew it. Fixed ring, no allocation.
 */
class EdgeFit(private val capacity: Int = 8, private val windowNanos: Long = 50_000_000L) {
    private val times = LongArray(capacity)
    private val values = DoubleArray(capacity)
    private var count = 0
    private var head = 0

    fun clear() {
        count = 0
        head = 0
    }

    fun add(time: Long, value: Double) {
        times[head] = time
        values[head] = value
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    val size: Int get() = count

    /** Units per ms, or NaN with fewer than [minSamples] in the window. */
    fun slope(minSamples: Int = 3): Double {
        if (count == 0) return Double.NaN
        val last = (head + capacity - 1) % capacity
        val t0 = times[last]
        var n = 0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (k in 0 until count) {
            val i = (last - k + capacity) % capacity
            val x = (times[i] - t0) / 1e6
            if (x < -windowNanos / 1e6) break
            n++
            sx += x
            sy += values[i]
            sxx += x * x
            sxy += x * values[i]
        }
        if (n < minSamples) return Double.NaN
        val den = n * sxx - sx * sx
        if (den <= 1e-9) return Double.NaN
        return (n * sxy - sx * sy) / den
    }
}

/**
 * The drag runs ahead of the finger (§4.6, F13–F15): the displacement goes [AHEAD_MS] further
 * along the finger's velocity, at most [MAX_PX]. A held finger sends no events, so a
 * prediction older than [STALE_MS] decays on the frame clock with [DECAY_MS].
 */
object DragAhead {
    const val AHEAD_MS = 12.0
    const val MAX_PX = 48.0
    const val STALE_MS = 20.0
    const val DECAY_MS = 25.0

    /** The offset for a velocity of [pxPerMs] along the displacement. */
    fun ahead(pxPerMs: Double): Double = (pxPerMs * AHEAD_MS).coerceIn(-MAX_PX, MAX_PX)

    /** [ahead] as it stands [ageMs] after the last event; 0 once below half a px. */
    fun decayed(ahead: Double, ageMs: Double): Double {
        if (ageMs <= STALE_MS) return ahead
        val a = ahead * exp(-(ageMs - STALE_MS) / DECAY_MS)
        return if (abs(a) < 0.5) 0.0 else a
    }
}
