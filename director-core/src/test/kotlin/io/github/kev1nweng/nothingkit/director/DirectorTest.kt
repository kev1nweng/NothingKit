package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scenarios the plan and the M0 experiments describe, event by event. */
class DirectorTest {
    private val d = Director(Journal(4096))
    private val e = Event()
    private var now = 1_000_000_000L

    private fun send(type: Ev, task: Int = Event.NO_TASK, arg: Int = 0, flag: Boolean = false, afterMs: Long = 4): Director {
        now += afterMs * 1_000_000L
        d.step(e.set(type, now, task, arg, flag))
        return d
    }

    private fun state(s: LauncherState, settled: Boolean = true) = send(if (settled) Ev.STATE_SETTLED else Ev.STATE_TRANSITION, arg = s.ordinal)

    private fun underApp() = send(Ev.INIT, arg = LauncherState.NORMAL.ordinal, flag = true)

    private fun demand(expected: HomeDemand) = assertEquals(expected, d.demand)

    @Test
    fun tappingAnIconKeepsHomeAwayUntilParked() {
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        demand(HomeDemand.HOME)
        send(Ev.LAUNCH_REQUESTED, arg = 7)
        // Only an intent: nothing is opening yet.
        demand(HomeDemand.HOME)
        assertEquals(7, d.intentSlot)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(1))
        assertEquals(Director.NO_INTENT, d.intentSlot)
        demand(HomeDemand.AWAY)
        // M0: the launcher stops about 190ms into the flight.
        send(Ev.LAUNCHER_STOPPED, afterMs = 190)
        demand(HomeDemand.AWAY)
        send(Ev.ARRIVED, task = 1, afterMs = 300)
        // In place means covered: no frame asks for Home before the adapter reports it.
        demand(HomeDemand.PARKED)
        send(Ev.LAUNCH_ENDED, task = 1)
        send(Ev.COVERED, flag = true)
        demand(HomeDemand.PARKED)
        assertTrue(d.isQuiet)
        assertEquals(0, d.anomalies)
    }

    @Test
    fun tappingTheLiveCardInOverviewNeverAsksForHome() {
        // Shadow run on the phone: finish to the app, 24ms later the state turns NORMAL, 5ms later the launcher stops.
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        state(LauncherState.OVERVIEW)
        send(Ev.HANDLER_INVALIDATED)
        demand(HomeDemand.OVERVIEW)
        send(Ev.RECENTS_FINISH_SENT, flag = false, afterMs = 1000)
        demand(HomeDemand.OVERVIEW)
        send(Ev.RECENTS_FINISH_COMMITTED, afterMs = 24)
        state(LauncherState.NORMAL, settled = false)
        demand(HomeDemand.PARKED)
        state(LauncherState.NORMAL)
        send(Ev.LAUNCHER_STOPPED)
        demand(HomeDemand.PARKED)
        assertTrue(d.isQuiet)
        assertEquals(0, d.anomalies)
    }

    /** Phone, 2026-12-26 19:08:39: a swipe up as a close landed; WM cancelled it after the last onResume. */
    private fun cancelledSwipeOverAGoneApp(focusFirst: Boolean) {
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        send(Ev.APP_SWIPE_START, task = 1)
        state(LauncherState.BACKGROUND_APP)
        if (focusFirst) send(Ev.LAUNCHER_FOCUS, flag = true, afterMs = 23)
        send(Ev.COVERED, flag = false, afterMs = 48)
        send(Ev.RECENTS_ANIM_CANCELED, afterMs = 1)
        send(Ev.HANDLER_INVALIDATED)
        state(LauncherState.NORMAL, settled = false)
        if (!focusFirst) send(Ev.LAUNCHER_FOCUS, flag = true)
        state(LauncherState.NORMAL)
        demand(HomeDemand.HOME)
        assertTrue(d.isQuiet)
    }

    @Test
    fun aCancelledSwipeWithTheLauncherFocusedIsHome() = cancelledSwipeOverAGoneApp(focusFirst = true)

    @Test
    fun theFocusAfterTheCancelBringsHomeBack() = cancelledSwipeOverAGoneApp(focusFirst = false)

    @Test
    fun aCancelledSwipeBackToTheAppStaysCovered() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        send(Ev.COVERED, flag = false)
        send(Ev.RECENTS_ANIM_CANCELED)
        state(LauncherState.NORMAL)
        demand(HomeDemand.PARKED)
    }

    @Test
    fun theSmallWindowTipAloneIsNotTheWindowVerdict() {
        // Phone, native launcher: tip shown, no pause, released still → the host went back to the app.
        underApp()
        send(Ev.APP_SWIPE_START, task = 1, arg = 1)
        send(Ev.TIP_STATE, arg = 3, flag = true)
        assertEquals(Verdict.HOME, d.verdict)
        send(Ev.PAUSE_CHANGED, flag = true)
        assertEquals(Verdict.WINDOW, d.verdict)
    }

    @Test
    fun aDoubleTapIsOneRecord() {
        send(Ev.INIT)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true, afterMs = 80)
        assertEquals(1, d.recordCount)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(1))
    }

    @Test
    fun swipingHome() {
        underApp()
        demand(HomeDemand.PARKED)
        send(Ev.APP_SWIPE_START, task = 1)
        assertEquals(RecordState.GESTURE, d.recordState(1))
        demand(HomeDemand.PEEK)
        send(Ev.RECENTS_ANIM_START, afterMs = 30)
        send(Ev.SWIPE_RELEASE, afterMs = 120)
        demand(HomeDemand.PEEK)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        assertEquals(Gesture.RELEASED_HOME, d.gesture)
        demand(HomeDemand.HOME)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        assertEquals(Gesture.NONE, d.gesture)
        assertEquals(RecordState.CLOSE_FLYING, d.recordState(1))
        demand(HomeDemand.HOME)
        state(LauncherState.NORMAL)
        send(Ev.FLIGHT_END_REQUESTED, task = 1, afterMs = 250)
        send(Ev.HANDLER_INVALIDATED)
        send(Ev.RECENTS_FINISH_SENT, flag = true)
        send(Ev.RECENTS_FINISH_COMMITTED, afterMs = 20)
        // The host is done; our flight is not (logical end before visual end).
        assertEquals(RecordState.CLOSE_FLYING, d.recordState(1))
        send(Ev.ARRIVED, task = 1, afterMs = 60)
        assertTrue(d.isQuiet)
        demand(HomeDemand.HOME)
    }

    @Test
    fun swipingToRecentsNeverAsksForHome() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        send(Ev.PAUSE_CHANGED, flag = true, afterMs = 200)
        // Paused and no small window on offer: recents.
        demand(HomeDemand.SWITCHER)
        send(Ev.RECENTS_ATTACHED, flag = true)
        send(Ev.SWIPE_RELEASE, afterMs = 50)
        demand(HomeDemand.SWITCHER)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        demand(HomeDemand.OVERVIEW)
        assertEquals(RecordState.UNMANAGED_IDLE, d.recordState(1))
        // The handler can be done before the launcher reports overview ([15 B4]).
        send(Ev.HANDLER_INVALIDATED, afterMs = 300)
        assertEquals(Gesture.RELEASED_RECENTS, d.gesture)
        demand(HomeDemand.OVERVIEW)
        send(Ev.RECENTS_FINISH_COMMITTED)
        // The gesture is over while the launcher still says BACKGROUND_APP or NORMAL…
        assertEquals(Gesture.NONE, d.gesture)
        state(LauncherState.OVERVIEW)
        demand(HomeDemand.OVERVIEW)
        assertTrue(d.isQuiet)
    }

    @Test
    fun recentsSettlesBeforeTheTransitionCommits() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        send(Ev.SWIPE_RELEASE, afterMs = 300)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        state(LauncherState.OVERVIEW, settled = false)
        demand(HomeDemand.OVERVIEW)
        state(LauncherState.OVERVIEW)
        assertEquals(Gesture.NONE, d.gesture)
        demand(HomeDemand.OVERVIEW)
        send(Ev.RECENTS_FINISH_COMMITTED)
        assertTrue(d.isQuiet)
    }

    @Test
    fun theSmallWindowTipAndQuickSwitchHideTheIcons() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1, arg = 1)
        send(Ev.PAUSE_CHANGED, flag = true)
        // Paused: the host attaches the cards on every pause, a small window on offer or not.
        assertEquals(Verdict.RECENTS, d.verdict)
        demand(HomeDemand.SWITCHER)
        send(Ev.TIP_STATE, flag = true)
        assertEquals(Verdict.WINDOW, d.verdict)
        demand(HomeDemand.SWITCHER)
        send(Ev.TIP_STATE, flag = false)
        send(Ev.PAUSE_CHANGED, flag = false)
        demand(HomeDemand.PEEK)
        send(Ev.LIKELY_NEW_TASK, flag = true)
        demand(HomeDemand.SWITCHER)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.NEW_TASK.ordinal)
        demand(HomeDemand.SWITCHER)
        send(Ev.RECENTS_FINISH_COMMITTED, afterMs = 300)
        assertTrue(d.isQuiet)
        // Another app is in front now.
        demand(HomeDemand.PARKED)
    }

    /** M0 experiment 10: gesture start, then the launch is ended and cancelled, then the start transaction. */
    @Test
    fun aSwipeCatchesALaunch() {
        send(Ev.INIT)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        send(Ev.APP_SWIPE_START, task = 1, afterMs = 150)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(1))
        // The dragged window's own launch doesn't keep home away: it peeks under the finger.
        demand(HomeDemand.PEEK)
        send(Ev.FLIGHT_END_REQUESTED, task = 1, afterMs = 20)
        send(Ev.LAUNCH_ENDED, task = 1, afterMs = 0)
        // The host reports success on a cancel too: the record must outlive it.
        assertEquals(RecordState.OPEN_AWAIT, d.recordState(1))
        send(Ev.FLIGHT_CANCELED, task = 1, afterMs = 0)
        assertEquals(RecordState.OPEN_AWAIT, d.recordState(1))
        d.poll(now + 14_000_000L)
        assertEquals(RecordState.OPEN_AWAIT, d.recordState(1))
        send(Ev.LEASH_ATTACHED, task = 1, afterMs = 14)
        assertEquals(RecordState.OPEN_TRACKING, d.recordState(1))
        demand(HomeDemand.PEEK)
        send(Ev.RECENTS_ANIM_START, afterMs = 30)
        send(Ev.SWIPE_RELEASE, afterMs = 100)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        assertEquals(RecordState.OPEN_TRACKING, d.recordState(1))
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        assertEquals(RecordState.CLOSE_FLYING, d.recordState(1))
        demand(HomeDemand.HOME)
        assertEquals(0, d.jumps)
        assertEquals(0, d.anomalies)
    }

    @Test
    fun aCancelWithoutSuccessorJumpsAfterTheWait() {
        send(Ev.INIT)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        send(Ev.FLIGHT_CANCELED, task = 1, afterMs = 100)
        d.poll(now + Director.SUCCESSOR_WAIT_NANOS - 1)
        assertEquals(RecordState.OPEN_AWAIT, d.recordState(1))
        d.poll(now + Director.SUCCESSOR_WAIT_NANOS)
        assertEquals(RecordState.ABSENT, d.recordState(1))
        assertEquals(1, d.jumps)
    }

    @Test
    fun aSuccessorBeforeTheCancelIsRemembered() {
        send(Ev.INIT)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        send(Ev.APP_SWIPE_START, task = 1, afterMs = 100)
        send(Ev.LEASH_ATTACHED, task = 1)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(1))
        send(Ev.FLIGHT_CANCELED, task = 1)
        assertEquals(RecordState.OPEN_TRACKING, d.recordState(1))
    }

    @Test
    fun aLaunchDuringACloseKeepsHomeAway() {
        underApp()
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.BUTTON.ordinal, flag = true)
        demand(HomeDemand.HOME)
        send(Ev.LAUNCH_STARTED, task = 2, flag = true, afterMs = 100)
        demand(HomeDemand.AWAY)
        send(Ev.ARRIVED, task = 1, afterMs = 200)
        demand(HomeDemand.AWAY)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(2))
    }

    @Test
    fun tappingTheClosingIconReversesTheSameRecord() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        send(Ev.SWIPE_RELEASE, afterMs = 100)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        send(Ev.FLIGHT_REVERSED, task = 1, afterMs = 120)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(1))
        assertEquals(1, d.recordCount)
        demand(HomeDemand.AWAY)
        send(Ev.ARRIVED, task = 1, afterMs = 300)
        demand(HomeDemand.PARKED)
    }

    @Test
    fun aFifthFlightIsLeftToTheHost() {
        send(Ev.INIT)
        for (task in 1..4) send(Ev.LAUNCH_STARTED, task = task, flag = true)
        assertEquals(4, d.managedCount)
        send(Ev.LAUNCH_STARTED, task = 5, flag = true)
        assertEquals(RecordState.UNMANAGED_OPENING, d.recordState(5))
        assertEquals(4, d.managedCount)
        // A reopen of one we already fly is not a fifth.
        send(Ev.CLOSE_STARTED, task = 2, arg = CloseKind.BUTTON.ordinal, flag = true)
        assertEquals(RecordState.CLOSE_FLYING, d.recordState(2))
        send(Ev.LAUNCH_STARTED, task = 2, flag = true)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(2))
    }

    @Test
    fun aLaunchThatCannotBeTakenOverIsUnmanagedUntilCovered() {
        send(Ev.INIT)
        send(Ev.LAUNCH_STARTED, task = 1, flag = false)
        assertEquals(RecordState.UNMANAGED_OPENING, d.recordState(1))
        demand(HomeDemand.AWAY)
        // Another gesture's transition committing is not this launch's end.
        send(Ev.RECENTS_FINISH_COMMITTED)
        demand(HomeDemand.AWAY)
        send(Ev.COVERED, flag = true, afterMs = 400)
        assertTrue(d.isQuiet)
        demand(HomeDemand.PARKED)
    }

    @Test
    fun theScreenGoingOffEndsEverythingWithJumps() {
        send(Ev.INIT)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        send(Ev.APP_SWIPE_START, task = 2)
        send(Ev.SCREEN_OFF)
        demand(HomeDemand.HOLD)
        assertTrue(d.isQuiet)
        assertEquals(2, d.jumps)
        send(Ev.SCREEN_ON)
        demand(HomeDemand.HOME)
    }

    @Test
    fun passThroughFamiliesWinOverEverything() {
        send(Ev.INIT)
        state(LauncherState.ALL_APPS)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        demand(HomeDemand.PASS_THROUGH)
        state(LauncherState.NORMAL)
        demand(HomeDemand.AWAY)
    }

    @Test
    fun aHomeSwipeIsTheHosts() {
        send(Ev.INIT)
        send(Ev.HOME_SWIPE_START)
        demand(HomeDemand.PASS_THROUGH)
        state(LauncherState.HINT_STATE, settled = false)
        send(Ev.HOME_SWIPE_START)
        send(Ev.HOME_SWIPE_END, afterMs = 200)
        // Still in the hint state: the host's until it settles.
        demand(HomeDemand.PASS_THROUGH)
        state(LauncherState.NORMAL)
        demand(HomeDemand.HOME)
    }

    @Test
    fun aBackDragCommitsIntoAClose() {
        underApp()
        send(Ev.BACK_DRAG_START)
        send(Ev.BACK_DRAG_START)
        demand(HomeDemand.PASS_THROUGH)
        send(Ev.BACK_COMMIT, afterMs = 200)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.BACK.ordinal, flag = true)
        assertEquals(CloseKind.BACK, d.closeKind(1))
        demand(HomeDemand.HOME)
        assertEquals(0, d.anomalies)
    }

    @Test
    fun aStuckReleasedGestureIsEndedByItsWatchdog() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        // A finger resting on the screen is not stuck.
        d.poll(now + 60_000_000_000L)
        assertEquals(Gesture.APP_SWIPE, d.gesture)
        assertEquals(RecordState.GESTURE, d.recordState(1))
        send(Ev.SWIPE_RELEASE, afterMs = 60_000)
        d.poll(now + Director.GESTURE_WATCHDOG_NANOS - 1)
        assertEquals(Gesture.APP_LIFTED, d.gesture)
        d.poll(now + Director.GESTURE_WATCHDOG_NANOS)
        assertTrue(d.isQuiet)
        demand(HomeDemand.PARKED)
        assertEquals(1, d.jumps)
    }

    @Test
    fun watchdogsStretchWithTheAnimatorScale() {
        send(Ev.INIT)
        d.watchdogScale = 5.0
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        d.poll(now + Director.RECORD_WATCHDOG_NANOS)
        assertEquals(RecordState.OPEN_FLYING, d.recordState(1))
        d.poll(now + 5 * Director.RECORD_WATCHDOG_NANOS)
        assertEquals(RecordState.ABSENT, d.recordState(1))
        assertEquals(1, d.anomalies)
    }

    @Test
    fun aNewSwipeOnAnotherTaskEndsTheOldGesturesRecord() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        send(Ev.CONSUMER_SWITCHED, afterMs = 50)
        send(Ev.APP_SWIPE_START, task = 2, flag = true)
        assertEquals(RecordState.ABSENT, d.recordState(1))
        assertEquals(RecordState.GESTURE, d.recordState(2))
        assertEquals(1, d.recordCount)
    }
}
