package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeLinkTest {
    private val ms = 1_000_000L
    private val e = Event()

    private fun SwipeLink.at(t: Long, type: Ev, flag: Boolean = false) = step(e.set(type, t * ms, flag = flag))

    @Test
    fun takesOnlyRightAfterAFinishBackToTheApp() {
        val s = SwipeLink()
        assertFalse("no finish yet", s.takesAfterFinishToApp(0, true, false))
        s.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
        assertTrue(s.takesAfterFinishToApp(130 * ms, true, false))
        assertFalse("the launcher has focus: the host is right", s.takesAfterFinishToApp(130 * ms, false, false))
        assertFalse("home is the running task", s.takesAfterFinishToApp(130 * ms, true, true))
        assertFalse("past the window", s.takesAfterFinishToApp(800 * ms, true, false))
        s.at(150, Ev.LAUNCHER_STOPPED)
        assertFalse("the app is on top", s.takesAfterFinishToApp(160 * ms, true, false))
    }

    /** The handoff trace at 888959–889548: a finish back to the app, then a launch and a close, then a swipe 589 ms later. */
    @Test
    fun aFinishBackToTheAppIsForgottenOnceSomethingElseHappened() {
        for (later in listOf(Ev.LAUNCH_STARTED, Ev.CLOSE_STARTED, Ev.HOME_SWIPE_START)) {
            val s = SwipeLink()
            s.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
            s.at(200, later)
            assertFalse("$later", s.mayTake(300 * ms))
            assertFalse("$later", s.takesAfterFinishToApp(300 * ms, true, false))
            assertFalse("$later", s.holdsStart(300 * ms))
        }
        val s = SwipeLink()
        s.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
        s.at(250, Ev.RECENTS_FINISH_SENT, flag = true)
        assertFalse("a finish to the launcher since", s.takesAfterFinishToApp(300 * ms, true, false))
        val u = SwipeLink()
        u.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
        u.at(200, Ev.APP_SWIPE_START)
        assertFalse("an app swipe of the host's own since", u.takesAfterFinishToApp(300 * ms, true, false))
    }

    /** The momentum trace at 832088–832119: home from overview, a third swipe before the owed finish. */
    @Test
    fun aGestureWhileOverviewIsLeftForHomeIsTheLaunchers() {
        val s = SwipeLink()
        assertFalse(s.finishOwed(0))
        s.oweFinish(88 * ms)
        assertTrue("the finish is still owed", s.finishOwed(93 * ms))
        s.at(97, Ev.RECENTS_FINISH_SENT, flag = true)
        s.at(100, Ev.LAUNCHER_FOCUS, flag = true)
        assertTrue("sent, not committed", s.finishOwed(105 * ms))
        s.at(119, Ev.RECENTS_FINISH_COMMITTED)
        assertTrue("committed, the home screen not in front yet", s.finishOwed(125 * ms))
        s.at(134, Ev.LAUNCHER_FOCUS, flag = true)
        assertFalse(s.finishOwed(135 * ms))
        s.oweFinish(200 * ms)
        s.at(210, Ev.LAUNCH_STARTED)
        assertFalse("an app was launched since", s.finishOwed(220 * ms))
        s.oweFinish(300 * ms)
        assertFalse("never for long", s.finishOwed(1400 * ms))
    }

    @Test
    fun aTakenGestureKeepsItsHoldAndUsesTheFinishUp() {
        val s = SwipeLink()
        s.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
        assertTrue(s.takesAfterFinishToApp(120 * ms, true, false))
        s.take(120 * ms)
        s.at(140, Ev.APP_SWIPE_START)
        assertTrue("its start still waits for the finish", s.holdsStart(150 * ms))
        s.at(400, Ev.HANDLER_INVALIDATED)
        assertFalse("used up", s.takesAfterFinishToApp(410 * ms, true, false))
    }

    @Test
    fun aFinishToTheLauncherIsNotOne() {
        val s = SwipeLink()
        s.at(100, Ev.RECENTS_FINISH_SENT, flag = true)
        assertFalse(s.takesAfterFinishToApp(120 * ms, true, false))
        assertFalse(s.holdsStart(120 * ms))
    }

    @Test
    fun startHeldUntilTheFinishIsReportedOrTheDeadline() {
        val s = SwipeLink()
        s.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
        assertTrue(s.holdsStart(140 * ms))
        s.at(150, Ev.RECENTS_FINISH_COMMITTED)
        assertFalse(s.holdsStart(151 * ms))
        s.at(1000, Ev.RECENTS_FINISH_SENT, flag = false)
        assertTrue(s.holdsStart(1290 * ms))
        assertFalse("capped", s.holdsStart(1301 * ms))
        assertEquals(1300 * ms, s.holdDeadline())
    }

    @Test
    fun anyOrderOfCommitAndStopEndsTheOverlap() {
        for (commitFirst in listOf(true, false)) {
            val s = SwipeLink()
            s.at(100, Ev.RECENTS_FINISH_SENT, flag = false)
            if (commitFirst) s.at(120, Ev.RECENTS_FINISH_COMMITTED) else s.at(120, Ev.LAUNCHER_STOPPED)
            if (commitFirst) s.at(130, Ev.LAUNCHER_STOPPED) else s.at(130, Ev.RECENTS_FINISH_COMMITTED)
            assertFalse(s.holdsStart(140 * ms))
            assertFalse(s.takesAfterFinishToApp(140 * ms, true, false))
        }
    }

    @Test
    fun takeAppliesToTheGestureThatFollows() {
        val s = SwipeLink()
        s.take(100 * ms)
        s.at(130, Ev.APP_SWIPE_START)
        assertTrue(s.taken)
        s.at(400, Ev.HANDLER_INVALIDATED)
        s.at(500, Ev.APP_SWIPE_START)
        assertFalse("one gesture only", s.taken)
        s.take(1000 * ms)
        s.at(1500, Ev.APP_SWIPE_START)
        assertFalse("too late to be that touch-down's", s.taken)
    }

    @Test
    fun aTakenGesturesStartAndCancelCountFromTheTouchDown() {
        val s = SwipeLink()
        s.take(100 * ms)
        assertTrue(s.isTaken(110 * ms))
        s.at(120, Ev.RECENTS_ANIM_CANCELED)
        s.at(140, Ev.APP_SWIPE_START)
        assertTrue(s.taken)
        assertTrue("cancelled before its start, between the down and the slop", s.canceledBeforeStart)
        assertTrue(s.isTaken(150 * ms))
        s.at(400, Ev.HANDLER_INVALIDATED)
        assertFalse(s.isTaken(410 * ms))
    }

    @Test
    fun cancelBeforeStartIsRemembered() {
        val s = SwipeLink()
        s.at(0, Ev.APP_SWIPE_START)
        s.at(20, Ev.RECENTS_ANIM_CANCELED)
        assertTrue(s.canceledBeforeStart)
        s.at(100, Ev.APP_SWIPE_START)
        s.at(120, Ev.RECENTS_ANIM_START)
        s.at(300, Ev.RECENTS_ANIM_CANCELED)
        assertFalse("cancelled after it started: the host handles that", s.canceledBeforeStart)
    }

    @Test
    fun verdictBeforeTheWindowCameGoesByDirection() {
        val s = SwipeLink()
        s.at(0, Ev.APP_SWIPE_START)
        assertFalse("a flick up goes home", s.scrollsToNewTask(true, false, 0.4f, -7f))
        assertTrue("a sideways flick switches", s.scrollsToNewTask(true, false, -4f, -0.1f))
        assertFalse("never overrides a no", s.scrollsToNewTask(false, false, -4f, 0f))
        assertTrue("with targets the pages are real", s.scrollsToNewTask(true, true, 0.4f, -7f))
        s.at(10, Ev.APP_SWIPE_START, flag = true)
        assertTrue("a continued gesture is what AOSP meant", s.scrollsToNewTask(true, false, 0.4f, -7f))
        s.at(20, Ev.APP_SWIPE_START)
        s.at(30, Ev.RECENTS_ANIM_START)
        assertTrue("started once: the host's answer", s.scrollsToNewTask(true, false, 0.4f, -7f))
    }

    @Test
    fun aHookAtTheEndOfAHighSwipeIsNoSwitch() {
        fun switches(dx: Float, dy: Float, vx: Float) = SwipeLink.switchesFromHigh(dx, dy, vx, 1260f, 2800f)
        assertFalse("the reported hook", switches(-52f, -978f, 6.9f))
        assertFalse("the same hook along its drift", switches(52f, -978f, 6.9f))
        assertFalse("far across, but hooked back", switches(500f, -978f, -5f))
        assertTrue("a quick switch along the handle", switches(400f, -62f, 5f))
        assertTrue("a short flick along the handle", switches(90f, 37f, 5f))
        assertTrue("lifted, then clearly across", switches(520f, -978f, 5f))
        assertTrue("a slow drag across, let go still", switches(-600f, -500f, 0.1f))
        assertTrue("travel unknown: the host's answer", switches(Float.NaN, Float.NaN, 5f))
    }

    @Test
    fun withoutTheSwitchAHookGoesHomeAndAFlingDownBack() {
        fun target(host: EndTarget, vx: Float, vy: Float, fling: Boolean, paused: Boolean = false, back: Float = 40f) =
            SwipeLink.targetWithoutSwitch(host, vx, vy, fling, paused, back, 1000f)
        assertEquals(EndTarget.HOME, target(EndTarget.HOME, 6.9f, -3.1f, true))
        assertEquals("a gentle hook down", EndTarget.HOME, target(EndTarget.LAST_TASK, 2f, 0.8f, false))
        assertEquals("pages scrolled, hooked across", EndTarget.HOME, target(EndTarget.NEW_TASK, 5f, 3f, true))
        assertEquals("a fling down", EndTarget.LAST_TASK, target(EndTarget.NEW_TASK, 1f, 6f, true, back = 400f))
        assertEquals("a quick hook down, 50 px of it", EndTarget.HOME, target(EndTarget.LAST_TASK, 2.1f, 2.4f, true, back = 50f))
        assertEquals("a pause", EndTarget.RECENTS, target(EndTarget.RECENTS, 1f, 0f, false, true))
        assertEquals("a pause with recents disabled", EndTarget.LAST_TASK, target(EndTarget.LAST_TASK, 1f, 0f, false, true))
    }

    @Test
    fun hostDurationKeptWhereItsEndIsTheContract() {
        assertTrue(SwipeLink.keepsHostDuration(EndTarget.NEW_TASK))
        assertTrue(SwipeLink.keepsHostDuration(EndTarget.LAST_TASK))
        assertFalse(SwipeLink.keepsHostDuration(EndTarget.HOME))
        assertFalse(SwipeLink.keepsHostDuration(EndTarget.RECENTS))
    }

    @Test
    fun catchUpDecaysFromRestToNothing() {
        assertEquals(1.0, CatchUp.remaining(0.0), 0.0)
        var last = 1.0
        var t = 0.0
        while (t < 0.3) {
            val r = CatchUp.remaining(t)
            assertTrue(r <= last)
            last = r
            t += 0.004
        }
        assertTrue(CatchUp.remaining(0.150) < 0.06)
        assertEquals(0.0, CatchUp.remaining(0.4), 0.0)
        // From rest: the first 4 ms move it by under 1%.
        assertTrue(1.0 - CatchUp.remaining(0.004) < 0.01)
    }

    @Test
    fun edgeFitIsTheLineThroughTheWindow() {
        val f = EdgeFit()
        assertTrue(f.slope().isNaN())
        for (i in 0 until 6) f.add(i * 8 * ms, 100.0 + 2.0 * i * 8)
        assertEquals(2.0, f.slope(), 1e-9)
        f.add(1000 * ms, 0.0)
        assertTrue("the old samples are out of its window", f.slope().isNaN())
    }

    @Test
    fun dragAheadIsCappedAndDecaysWhenTheFingerHolds() {
        assertEquals(-28.8, DragAhead.ahead(-2.4), 1e-9)
        assertEquals(-48.0, DragAhead.ahead(-10.0), 0.0)
        assertEquals(-28.8, DragAhead.decayed(-28.8, 15.0), 0.0)
        assertTrue(DragAhead.decayed(-28.8, 45.0) > -11.0)
        assertEquals(0.0, DragAhead.decayed(-28.8, 200.0), 0.0)
    }
}
