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
        input.cardsArrived = true
        send(Ev.INIT, LauncherState.NORMAL.ordinal, false)
        frames(50)
    }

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
        assertTrue("peak at $at ms", at in 110L..140L)
        assertEquals(0.0, h.rise.value(t), 0.0)
        assertFalse(h.riseBusy)
        // Smooth: a 120 Hz frame moves it ≈1 px of the 9 at most.
        assertTrue("step $maxStep", maxStep < 0.11)
    }

    @Test
    fun waitsForTheCards() {
        home()
        input.cardsArrived = false
        val entered = now
        state(LauncherState.OVERVIEW)
        frames(200)
        assertEquals(0.0, peak, 0.0)
        input.cardsArrived = true
        frames(800)
        assertEquals(1.0, peak, 0.02)
        assertTrue("peak at ${(peakAt - entered) / 1_000_000L}", (peakAt - entered) / 1_000_000L in 315L..350L)
        // Never arriving: it rises anyway, from the cap.
        state(LauncherState.NORMAL)
        frames(100)
        reset()
        input.cardsArrived = false
        val again = now
        state(LauncherState.OVERVIEW)
        frames(1000)
        assertEquals(1.0, peak, 0.02)
        assertTrue("capped peak at ${(peakAt - again) / 1_000_000L}", (peakAt - again) / 1_000_000L in 515L..550L)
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
