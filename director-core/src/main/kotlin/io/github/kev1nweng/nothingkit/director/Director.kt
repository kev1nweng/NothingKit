package io.github.kev1nweng.nothingkit.director

/**
 * The regions of plan §2: A mirrors the launcher's state, B is the gesture, C the records of
 * windows in transition; [demand] composes them into what the home screen is asked to be.
 *
 * [step] handles an event when it arrives (rule 3): region A, then B, then the records the event
 * is about, each by its sealed [TransitionTable]. [poll] finds what only time tells (a successor
 * leash that never came, watchdogs) and feeds it back as events (rule 5). Deterministic, no
 * allocation after construction, main thread only. Channels are not driven from here yet.
 */
class Director(val journal: Journal? = null) {
    var launcherState = LauncherState.NORMAL
        private set
    var gesture = Gesture.NONE
        private set

    /** The task of the current or last app swipe. */
    var gestureTask = Event.NO_TASK
        private set
    var screenOff = false
        private set
    /**
     * An opaque app window rests full screen over the launcher. The adapter reports it ([Ev.COVERED]);
     * the core also derives it where the events imply it, so the home screen is never asked home
     * for the frames between a window arriving and that report.
     */
    var covered = false
        private set
    var launcherStopped = false
        private set

    /** The launcher's window has input focus: whatever was over it is not in front any more. */
    var focused = false
        private set

    /** The slot of a launch that was requested and has not started ([NO_INTENT] if none). */
    var intentSlot = NO_INTENT
        private set

    /** Animator duration scale: stretches the watchdogs, which run on real time. */
    var watchdogScale = 1.0

    var anomalies = 0
        private set
    var jumps = 0
        private set

    // Verdict inputs (plan §4).
    private var paused = false
    private var tipShown = false
    private var recentsAttached = false
    private var likelyNewTask = false

    /** When the host last turned "likely a new task" on ([SwipeLink.NEVER] while it is off). */
    var likelyNewTaskSince = SwipeLink.NEVER
        private set
    private var canWindow = false
    private var lastGestureEvent = 0L

    // Region C: fixed slots; a free one is ABSENT.
    private val recordTask = IntArray(SLOTS) { Event.NO_TASK }
    private val recordState = Array(SLOTS) { RecordState.ABSENT }
    private val recordKind = Array(SLOTS) { CloseKind.GESTURE }
    private val recordEvent = LongArray(SLOTS)
    private val recordSince = LongArray(SLOTS)
    private val recordSuccessor = BooleanArray(SLOTS)
    private val recordBorn = LongArray(SLOTS)

    private val internal = Event()
    private var lastDemand = HomeDemand.HOME

    /** The swipe-up gesture's record (docs/gesture-start.md §4.2), fed every event. */
    val swipe = SwipeLink()

    val verdict: Verdict
        get() = when {
            likelyNewTask -> Verdict.QUICK_SWITCH
            // The host enters small-window mode only from a paused motion (calculateEndTargetForNonFling).
            tipShown && paused -> Verdict.WINDOW
            // The host attaches the cards on every pause (`onMotionPauseDetected`); with the card
            // gate (M2) that attach waits for the verdict, so the pause itself must decide.
            recentsAttached || paused -> Verdict.RECENTS
            else -> Verdict.HOME
        }

    fun step(e: Event) {
        journal?.event(e.time, e.type.ordinal, e.task.toLong(), e.arg.toLong(), if (e.flag) 1.0 else 0.0)
        regionA(e)
        regionB(e)
        swipe.step(e)
        when (Tables.scope(e.type)) {
            RecordScope.NONE -> {}
            RecordScope.TASK -> record(slotOf(e.task), e, e.task)
            RecordScope.GESTURE_TASK -> record(slotOf(gestureTask), e, gestureTask)
            RecordScope.ALL -> for (i in 0 until SLOTS) if (recordState[i] != RecordState.ABSENT) record(i, e, recordTask[i])
        }
        if (e.type == Ev.LAUNCH_REQUESTED) intentSlot = e.arg
        if (e.type == Ev.LAUNCH_ABORTED || e.type == Ev.LAUNCH_STARTED || e.type == Ev.UNCALLED_LAUNCH || e.type == Ev.INIT) intentSlot = NO_INTENT
        val d = demand
        if (d != lastDemand) {
            journal?.record(REGIONS, e.time, d.ordinal, gesture.ordinal.toLong(), launcherState.ordinal.toLong(), 0.0, 0.0, 0.0)
            lastDemand = d
        }
    }

    /** Fires what is due at [realNanos]; call once a frame while anything is active. */
    fun poll(realNanos: Long) {
        for (i in 0 until SLOTS) {
            val s = recordState[i]
            if (s == RecordState.ABSENT) continue
            val task = recordTask[i]
            if ((s == RecordState.OPEN_AWAIT || s == RecordState.CLOSE_AWAIT) && realNanos - recordSince[i] >= SUCCESSOR_WAIT_NANOS) {
                step(internal.set(Ev.SUCCESSOR_TIMEOUT, realNanos, task))
            } else if (!underFinger(i) && realNanos - recordEvent[i] >= scaled(RECORD_WATCHDOG_NANOS)) {
                step(internal.set(Ev.RECORD_WATCHDOG, realNanos, task))
            }
        }
        val waiting = gesture != Gesture.NONE && gesture != Gesture.APP_SWIPE && gesture != Gesture.HOME_SWIPE && gesture != Gesture.BACK_DRAG
        if (waiting && realNanos - lastGestureEvent >= scaled(GESTURE_WATCHDOG_NANOS)) {
            step(internal.set(Ev.GESTURE_WATCHDOG, realNanos, gestureTask))
        }
    }

    /** An app swipe's window is under the finger or released from it (its task is [gestureTask]). */
    val draggedOrReleased: Boolean
        get() = gesture == Gesture.APP_SWIPE || gesture == Gesture.APP_LIFTED || gesture == Gesture.RELEASED_HOME ||
            gesture == Gesture.RELEASED_WINDOW || gesture == Gesture.RELEASED_RECENTS || gesture == Gesture.RELEASED_TASK

    /** The priority table of plan §2.4: the first row that holds. */
    val demand: HomeDemand
        get() {
            if (screenOff) return HomeDemand.HOLD
            val family = launcherState.family
            if (family == Family.DRAWER || family == Family.ARRANGING || family == Family.FOLDER) return HomeDemand.PASS_THROUGH
            var opening = false
            var closing = false
            var managed = false
            // The window under the finger: a launch it interrupts (the seam, §5.1) is the swipe's now,
            // and the home screen shows under it like under any app swipe (a launch's Away hid it).
            // Released too: a release home with the launch still in its record was Away for the ≈20ms
            // until CLOSE_STARTED, long enough to hand HomeAlpha back and drop the release home.
            val dragged = if (draggedOrReleased) gestureTask else Event.NO_TASK
            for (i in 0 until SLOTS) {
                if (dragged != Event.NO_TASK && recordTask[i] == dragged) continue
                when (recordState[i]) {
                    RecordState.OPEN_FLYING, RecordState.OPEN_AWAIT, RecordState.OPEN_TRACKING -> {
                        opening = true
                        managed = true
                    }
                    RecordState.UNMANAGED_OPENING -> opening = true
                    RecordState.CLOSE_FLYING, RecordState.CLOSE_AWAIT -> {
                        closing = true
                        managed = true
                    }
                    RecordState.UNMANAGED_CLOSING -> closing = true
                    else -> {}
                }
            }
            if (opening) return HomeDemand.AWAY
            if (family == Family.OVERVIEW || gesture == Gesture.RELEASED_RECENTS) return HomeDemand.OVERVIEW
            if (gesture == Gesture.RELEASED_TASK) return HomeDemand.SWITCHER
            if (gesture == Gesture.APP_SWIPE || gesture == Gesture.APP_LIFTED) {
                return if (verdict == Verdict.HOME) HomeDemand.PEEK else HomeDemand.SWITCHER
            }
            if (gesture == Gesture.BACK_DRAG) return HomeDemand.PASS_THROUGH
            if (gesture == Gesture.HOME_SWIPE || family == Family.HINT || gesture == Gesture.RELEASED_ALL_APPS) return HomeDemand.PASS_THROUGH
            if (gesture == Gesture.RELEASED_HOME || gesture == Gesture.RELEASED_WINDOW || closing) return HomeDemand.HOME
            if (covered && !managed) return HomeDemand.PARKED
            return HomeDemand.HOME
        }

    fun recordState(task: Int): RecordState {
        val i = slotOf(task)
        return if (i < 0) RecordState.ABSENT else recordState[i]
    }

    fun closeKind(task: Int): CloseKind? {
        val i = slotOf(task)
        return if (i < 0) null else recordKind[i]
    }

    val recordCount: Int
        get() {
            var n = 0
            for (i in 0 until SLOTS) if (recordState[i] != RecordState.ABSENT) n++
            return n
        }

    val managedCount: Int
        get() {
            var n = 0
            for (i in 0 until SLOTS) if (isManaged(recordState[i])) n++
            return n
        }

    /** Nothing in transition: the launcher is at rest or parked under an app. */
    val isQuiet get() = gesture == Gesture.NONE && recordCount == 0

    private fun regionA(e: Event) {
        when (e.type) {
            Ev.INIT -> {
                launcherState = LAUNCHER_STATES[e.arg]
                covered = e.flag
                screenOff = false
                launcherStopped = false
                focused = false
            }
            Ev.STATE_TRANSITION, Ev.STATE_SETTLED -> launcherState = LAUNCHER_STATES[e.arg]
            Ev.SCREEN_OFF -> screenOff = true
            Ev.SCREEN_ON -> screenOff = false
            Ev.COVERED -> covered = e.flag
            // The recents transition ends at an app (a card tapped in overview, a swipe back to the
            // app): the launcher state turns NORMAL before the launcher stops, which must not read as home.
            Ev.RECENTS_FINISH_SENT -> if (!e.flag) covered = true
            Ev.LAUNCHER_STOPPED -> {
                launcherStopped = true
                focused = false
            }
            Ev.LAUNCHER_FOCUS -> {
                focused = e.flag
                if (e.flag && gesture == Gesture.NONE) covered = false
            }
            Ev.LAUNCHER_STARTED -> launcherStopped = false
            else -> {}
        }
    }

    private fun regionB(e: Event) {
        val action = Tables.gesture.action(gesture, e.type)
        if (action == GestureAction.STAY) return
        lastGestureEvent = e.time
        when (action) {
            GestureAction.STAY -> {}
            GestureAction.ANOMALY -> anomaly(e, ANOMALY_GESTURE)
            GestureAction.TO_NONE -> {
                // A swipe that ends without going home or to recents leaves an app in front, unless
                // the launcher has the focus: a swipe up begun as a close was landing went on over an
                // app already gone, and WM cancelled it 1 ms after the launcher's last onResume. Read
                // as covered, the home screen stayed parked (blurred) at rest.
                if (leavesAppInFront(e.type) && (gesture == Gesture.APP_SWIPE || gesture == Gesture.APP_LIFTED || gesture == Gesture.RELEASED_TASK)) {
                    covered = !focused
                }
                gesture = Gesture.NONE
            }
            GestureAction.BEGIN_APP -> {
                val old = gestureTask
                if (old != e.task && slotOf(old) >= 0) {
                    record(slotOf(old), internal.set(Ev.GESTURE_SUPERSEDED, e.time, old), old)
                }
                gesture = Gesture.APP_SWIPE
                gestureTask = e.task
                covered = false
                paused = false
                tipShown = false
                recentsAttached = false
                likelyNewTask = false
                likelyNewTaskSince = SwipeLink.NEVER
                canWindow = e.arg != 0
            }
            GestureAction.BEGIN_HOME -> gesture = Gesture.HOME_SWIPE
            GestureAction.BEGIN_BACK -> {
                gesture = Gesture.BACK_DRAG
                covered = false
            }
            GestureAction.VERDICT -> when (e.type) {
                Ev.PAUSE_CHANGED -> paused = e.flag
                Ev.TIP_STATE -> tipShown = e.flag
                Ev.RECENTS_ATTACHED -> recentsAttached = e.flag
                else -> {
                    if (e.flag && !likelyNewTask) likelyNewTaskSince = e.time
                    if (!e.flag) likelyNewTaskSince = SwipeLink.NEVER
                    likelyNewTask = e.flag
                }
            }
            GestureAction.LIFT -> gesture = Gesture.APP_LIFTED
            GestureAction.TARGET -> gesture = when (END_TARGETS[e.arg]) {
                EndTarget.HOME -> Gesture.RELEASED_HOME
                EndTarget.WINDOW_MODE -> Gesture.RELEASED_WINDOW
                EndTarget.RECENTS -> Gesture.RELEASED_RECENTS
                EndTarget.LAST_TASK, EndTarget.NEW_TASK -> Gesture.RELEASED_TASK
                EndTarget.ALL_APPS -> Gesture.RELEASED_ALL_APPS
            }
            GestureAction.CLOSE_BEGAN -> {
                val kind = CLOSE_KINDS[e.arg]
                val own = if (gesture == Gesture.BACK_DRAG) kind == CloseKind.BACK else kind == CloseKind.GESTURE && e.task == gestureTask
                if (own) gesture = Gesture.NONE
            }
            GestureAction.SETTLE -> {
                val to = LAUNCHER_STATES[e.arg]
                val reached = when (gesture) {
                    Gesture.HOME_SWIPE -> e.type == Ev.STATE_SETTLED
                    Gesture.RELEASED_RECENTS -> e.type == Ev.STATE_SETTLED && to.family == Family.OVERVIEW
                    else -> to == LauncherState.ALL_APPS
                }
                if (reached) gesture = Gesture.NONE
            }
            GestureAction.INVALIDATED -> if (launcherState.family == Family.OVERVIEW) gesture = Gesture.NONE
        }
    }

    /** Applies [e] to the record in [slot] (−1: none) of [task]. */
    private fun record(slot: Int, e: Event, task: Int) {
        val state = if (slot < 0) RecordState.ABSENT else recordState[slot]
        val action = Tables.record.action(state, e.type)
        if (action == RecordAction.STAY || action == RecordAction.DROP) return
        var i = slot
        if (i < 0) {
            i = freeSlot(e)
            if (i < 0) return
            recordTask[i] = task
            recordSuccessor[i] = false
            recordBorn[i] = e.time
        }
        recordEvent[i] = e.time
        val takeable = e.flag
        when (action) {
            RecordAction.STAY, RecordAction.DROP -> {}
            RecordAction.OPEN -> to(i, if (takeable && hasRoom(i)) RecordState.OPEN_FLYING else RecordState.UNMANAGED_OPENING)
            RecordAction.REOPEN -> to(i, RecordState.OPEN_FLYING)
            RecordAction.UNMANAGED_OPEN -> to(i, RecordState.UNMANAGED_OPENING)
            RecordAction.CLOSE -> {
                covered = false
                recordKind[i] = CLOSE_KINDS[e.arg]
                to(i, if (takeable && hasRoom(i)) RecordState.CLOSE_FLYING else RecordState.UNMANAGED_CLOSING)
            }
            RecordAction.UNMANAGED_CLOSE -> {
                covered = false
                to(i, RecordState.UNMANAGED_CLOSING)
            }
            RecordAction.BEGIN_GESTURE -> to(i, RecordState.GESTURE)
            RecordAction.AWAIT -> {
                val opening = state == RecordState.OPEN_FLYING
                if (recordSuccessor[i]) {
                    succeed(i, opening)
                } else {
                    recordSince[i] = e.time
                    to(i, if (opening) RecordState.OPEN_AWAIT else RecordState.CLOSE_AWAIT)
                }
            }
            RecordAction.MARK_SUCCESSOR -> recordSuccessor[i] = true
            RecordAction.SUCCEED -> succeed(i, state == RecordState.OPEN_AWAIT)
            RecordAction.HOST_ENDED -> {
                // A swipe that just caught this launch: the host ends it, then cancels it.
                if ((gesture == Gesture.APP_SWIPE || gesture == Gesture.APP_LIFTED) && gestureTask == task) {
                    recordSince[i] = e.time
                    to(i, RecordState.OPEN_AWAIT)
                } else {
                    covered = true
                    end(i)
                }
            }
            RecordAction.RELEASED -> if (END_TARGETS[e.arg] != EndTarget.HOME) to(i, RecordState.UNMANAGED_IDLE)
            RecordAction.TO_IDLE -> to(i, RecordState.UNMANAGED_IDLE)
            RecordAction.COVER -> if (e.flag) end(i)
            RecordAction.END -> {
                // An opening window in place, or one the launcher stopped under, covers the launcher.
                if ((state == RecordState.OPEN_FLYING && e.type == Ev.ARRIVED) ||
                    (state == RecordState.UNMANAGED_OPENING && e.type == Ev.LAUNCHER_STOPPED)
                ) {
                    covered = true
                }
                end(i)
            }
            RecordAction.END_JUMP -> {
                jump(e, task)
                end(i)
            }
            RecordAction.WATCHDOG -> {
                anomaly(e, ANOMALY_RECORD_WATCHDOG)
                jump(e, task)
                end(i)
            }
        }
    }

    /** The cancelled flight's motion goes to the successor leash. */
    private fun succeed(i: Int, opening: Boolean) {
        recordSuccessor[i] = false
        val held = gestureTask == recordTask[i] &&
            (gesture == Gesture.APP_SWIPE || gesture == Gesture.APP_LIFTED || gesture == Gesture.RELEASED_HOME)
        to(i, when {
            opening && held -> RecordState.OPEN_TRACKING
            opening -> RecordState.UNMANAGED_IDLE
            else -> RecordState.UNMANAGED_CLOSING
        })
    }

    private fun to(i: Int, state: RecordState) {
        recordState[i] = state
    }

    private fun end(i: Int) {
        recordState[i] = RecordState.ABSENT
        recordTask[i] = Event.NO_TASK
        recordSuccessor[i] = false
    }

    private fun jump(e: Event, task: Int) {
        jumps++
        journal?.record(RECORD_JUMP, e.time, e.type.ordinal, task.toLong(), 0L, 0.0, 0.0, 0.0)
    }

    private fun anomaly(e: Event, code: Int) {
        anomalies++
        journal?.record(ANOMALY, e.time, code, e.type.ordinal.toLong(), e.task.toLong(), 0.0, 0.0, 0.0)
    }

    private fun slotOf(task: Int): Int {
        for (i in 0 until SLOTS) if (recordState[i] != RecordState.ABSENT && recordTask[i] == task) return i
        return -1
    }

    /** A free slot, or the oldest unmanaged record's when full (it is only bookkeeping for the home screen). */
    private fun freeSlot(e: Event): Int {
        var oldest = -1
        for (i in 0 until SLOTS) {
            val s = recordState[i]
            if (s == RecordState.ABSENT) return i
            if (!isManaged(s) && s != RecordState.GESTURE && (oldest < 0 || recordBorn[i] < recordBorn[oldest])) oldest = i
        }
        anomaly(e, ANOMALY_RECORDS_FULL)
        if (oldest >= 0) end(oldest)
        return oldest
    }

    /** Whether the record in [i] may become (or stay) one of the [MAX_MANAGED] we write. */
    private fun hasRoom(i: Int): Boolean = isManaged(recordState[i]) || managedCount < MAX_MANAGED

    private fun isManaged(s: RecordState) = when (s) {
        RecordState.OPEN_FLYING, RecordState.OPEN_AWAIT, RecordState.OPEN_TRACKING, RecordState.CLOSE_FLYING, RecordState.CLOSE_AWAIT -> true
        else -> false
    }

    /** A finger holds it: no event may come for as long as the finger rests. */
    private fun underFinger(i: Int): Boolean =
        gesture == Gesture.APP_SWIPE && recordTask[i] == gestureTask &&
            (recordState[i] == RecordState.GESTURE || recordState[i] == RecordState.OPEN_TRACKING)

    private fun leavesAppInFront(type: Ev) = when (type) {
        Ev.SWIPE_CANCEL, Ev.CONSUMER_SWITCHED, Ev.RECENTS_ANIM_CANCELED, Ev.RECENTS_ANIM_FAILED, Ev.HANDLER_INVALIDATED,
        Ev.RECENTS_FINISH_COMMITTED, Ev.GESTURE_WATCHDOG,
        -> true
        else -> false
    }

    private fun scaled(nanos: Long): Long = if (watchdogScale > 1.0) (nanos * watchdogScale).toLong() else nanos

    companion object {
        const val NO_INTENT = -1

        /** Plan §2.3: taken-over records at once; a fifth is left to the host. */
        const val MAX_MANAGED = 4
        private const val SLOTS = 12

        /** Plan §2.3 (M0 experiment 10: the start transaction came 3–14ms after the cancel). */
        const val SUCCESSOR_WAIT_NANOS = 50_000_000L

        /** Plan appendix A. */
        const val GESTURE_WATCHDOG_NANOS = 1_000_000_000L
        const val RECORD_WATCHDOG_NANOS = 5_000_000_000L

        /** Journal kinds of this layer: a demand change, a record ended by a jump, an anomaly. */
        const val REGIONS = 'R'.code.toByte()
        const val RECORD_JUMP = 'X'.code.toByte()
        const val ANOMALY = 'A'.code.toByte()

        const val ANOMALY_GESTURE = 1
        const val ANOMALY_RECORD_WATCHDOG = 2
        const val ANOMALY_RECORDS_FULL = 3

        private val LAUNCHER_STATES = LauncherState.values()
        private val END_TARGETS = EndTarget.values()
        private val CLOSE_KINDS = CloseKind.values()
    }
}
