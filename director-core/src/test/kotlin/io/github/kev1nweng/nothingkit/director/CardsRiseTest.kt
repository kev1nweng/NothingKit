package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** The cards' rise on entering overview (plan §5.6): every path once, never twice, never elsewhere. */
class CardsRiseTest {
    private val h = Home(Director(null), null)
    private val e = Event()
    private val input = FrameInput()
    private var now = 1_000_000_000L
    private var t = 0L

    /** The largest rise seen, when, and the largest change between frames. */
    private var peak = 0.0
    private var peakAt = 0L
    private var maxStep = 0.0
    private var last = 0.0

    private fun send(type: Ev, arg: Int = 0, flag: Boolean = false) {
        h.step(e.set(type, now, Event.NO_TASK, arg, flag))
    }

    private fun state(s: LauncherState, animated: Boolean = true) {
        send(Ev.STATE_TRANSITION, s.ordinal, animated)
        send(Ev.STATE_SETTLED, s.ordinal)
    }

    private fun frames(ms: Long) {
        val end = now + ms * 1_000_000L
        while (now < end) {
            now += FRAME
            t = h.frame(now, FRAME, input)
            val r = h.rise.value(t)
            maxStep = maxOf(maxStep, abs(r - last))
            last = r
            if (r > peak) {
                peak = r
                peakAt = now
            }
        }
    }

    private fun reset() {
        peak = 0.0
        peakAt = 0L
    }

    private fun home() {
        send(Ev.INIT, LauncherState.NORMAL.ordinal, false)
        frames(50)
    }

    @Test
    fun fingerEntriesLeaveItToTheFinger() {
        home()
        // A swipe from an app released to recents.
        send(Ev.APP_SWIPE_START)
        state(LauncherState.BACKGROUND_APP)
        frames(200)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, EndTarget.RECENTS.ordinal, flag = true)
        frames(300)
        state(LauncherState.OVERVIEW, animated = false)
        frames(800)
        assertEquals(0.0, peak, 0.0)
        // A held swipe from home.
        state(LauncherState.NORMAL)
        send(Ev.HOME_SWIPE_START)
        send(Ev.STATE_TRANSITION, LauncherState.HINT_STATE.ordinal, true)
        frames(300)
        send(Ev.STATE_TRANSITION, LauncherState.OVERVIEW.ordinal, true)
        frames(400)
        send(Ev.STATE_SETTLED, LauncherState.OVERVIEW.ordinal)
        frames(600)
        assertEquals(0.0, peak, 0.0)
    }

    /** The recents key over an app: its synthetic swipe moves no finger. */
    @Test
    fun releaseToRecentsRisesOnce() {
        home()
        send(Ev.APP_SWIPE_START)
        state(LauncherState.BACKGROUND_APP)
        frames(200)
        val released = now
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, EndTarget.RECENTS.ordinal)
        frames(300)
        // The release's own end: overview set at once from the background state.
        state(LauncherState.OVERVIEW, animated = false)
        frames(900)
        assertEquals(1.0, peak, 0.02)
        val at = (peakAt - released) / 1_000_000L
        assertTrue("peak at $at ms", at in 310L..340L)
        assertEquals(0.0, h.rise.value(t), 0.0)
        assertFalse(h.riseBusy)
        // Smooth: a 120 Hz frame moves it ≈1 px of the 9 at most.
        assertTrue("step $maxStep", maxStep < 0.11)
    }

    /**
     * The cards' scale as shown, the host's arrival (critically damped, the system spring) times
     * the rise's (1 − 0.0242 r), shrinks once: from the host's fastest moment its speed only
     * falls until it turns. Recents key (from full screen at rest), a fast and a slow release.
     */
    @Test
    fun oneShrink() {
        val w = 2.0 * Math.PI / (0.336 * 0.8)
        for ((x0, v0) in listOf(0.458 to 0.0, 0.11 to -1.5, 0.05 to -0.3)) {
            val h = Home(Director(null), null)
            h.step(e.set(Ev.INIT, now, Event.NO_TASK, LauncherState.NORMAL.ordinal, false))
            var real = now
            h.frame(real, FRAME, input)
            val entry = real
            h.step(e.set(Ev.STATE_TRANSITION, real, Event.NO_TASK, LauncherState.OVERVIEW.ordinal, true))
            val shown = ArrayList<Double>()
            while (real - entry < 700_000_000L) {
                real += FRAME
                val tm = h.frame(real, FRAME, input)
                val s = (real - entry) / 1e9
                val host = 1.0 + (x0 + (v0 + w * x0) * s) * kotlin.math.exp(-w * s)
                shown += host * (1.0 - 0.0242 * h.rise.value(tm))
            }
            val v = (1 until shown.size).map { shown[it] - shown[it - 1] }
            val fastest = v.indices.minByOrNull { v[it] }!!
            val turn = (fastest until v.size).first { v[it] > 0.0 }
            for (i in fastest + 1 until turn) {
                assertTrue("($x0, $v0): speeds up again at frame $i: ${v[i - 1]} → ${v[i]}", v[i] >= v[i - 1] - 1e-6)
            }
            assertTrue("($x0, $v0): deepest ${shown.minOrNull()}", shown.minOrNull()!! < 0.982)
        }
    }

    @Test
    fun homeToOverviewRises() {
        home()
        state(LauncherState.HINT_STATE)
        frames(100)
        reset()
        state(LauncherState.OVERVIEW)
        frames(800)
        assertEquals(1.0, peak, 0.02)
    }

    @Test
    fun notAgainInsideOverview() {
        home()
        state(LauncherState.OVERVIEW)
        frames(1000)
        reset()
        state(LauncherState.OVERVIEW_MODAL_TASK)
        frames(100)
        state(LauncherState.OVERVIEW)
        frames(800)
        assertEquals(0.0, peak, 0.0)
        // Leaving overview arms the next entry.
        state(LauncherState.NORMAL)
        frames(100)
        state(LauncherState.OVERVIEW)
        frames(800)
        assertEquals(1.0, peak, 0.02)
    }

    @Test
    fun otherEndsDoNotRise() {
        home()
        for (target in listOf(EndTarget.HOME, EndTarget.LAST_TASK, EndTarget.NEW_TASK, EndTarget.WINDOW_MODE)) {
            send(Ev.APP_SWIPE_START)
            state(LauncherState.BACKGROUND_APP)
            frames(100)
            send(Ev.SWIPE_RELEASE)
            send(Ev.END_TARGET, target.ordinal)
            frames(600)
            state(LauncherState.NORMAL, animated = false)
            frames(100)
        }
        assertEquals(0.0, peak, 0.0)
    }

    @Test
    fun stoppedLauncherDropsIt() {
        home()
        state(LauncherState.OVERVIEW)
        frames(150)
        assertTrue(h.rise.value(t) > 0.1)
        send(Ev.LAUNCHER_STOPPED)
        frames(10)
        assertEquals(0.0, h.rise.value(t), 0.0)
        assertFalse(h.riseBusy)
    }

    @Test
    fun animationsOffNeverRises() {
        home()
        input.hostAlpha = 1.0
        // Duration scale 0: the clock says animations are off from its interval.
        h.clock.animationScale = 0.0
        state(LauncherState.OVERVIEW)
        frames(800)
        assertEquals(0.0, peak, 0.0)
    }

    companion object {
        private const val FRAME = 8_333_333L
    }
}
