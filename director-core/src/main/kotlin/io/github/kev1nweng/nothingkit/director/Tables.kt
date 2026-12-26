package io.github.kev1nweng.nothingkit.director

import java.util.EnumSet

/** What an event does to region B. */
enum class GestureAction {
    STAY,

    /** Should not happen in this state: counted, nothing changes. */
    ANOMALY,
    TO_NONE,
    BEGIN_APP,
    BEGIN_HOME,
    BEGIN_BACK,

    /** A verdict input changed. */
    VERDICT,
    LIFT,

    /** To the released state of the host's end target. */
    TARGET,

    /** Ends if the closing that started is this gesture's own. */
    CLOSE_BEGAN,

    /** Ends if the launcher state it was waiting for is reached. */
    SETTLE,

    /** Released to recents: ends only once the launcher state is an overview one. */
    INVALIDATED,
}

/** What an event does to the record it is about. */
enum class RecordAction {
    STAY,

    /** About a task with no record: stale, nothing to do. */
    DROP,

    /** A new opening: ours if it can be taken over and there is room, else unmanaged. */
    OPEN,

    /** The same record turns to opening; value and velocity stay. */
    REOPEN,
    UNMANAGED_OPEN,
    CLOSE,
    UNMANAGED_CLOSE,
    BEGIN_GESTURE,

    /** Flight cancelled: keep extrapolating and wait for the successor leash. */
    AWAIT,

    /** The successor leash came before the cancel. */
    MARK_SUCCESSOR,

    /** The successor leash is here: hand the motion over. */
    SUCCEED,

    /** The host says the launch ended: over, unless a swipe just caught it (the cancel follows). */
    HOST_ENDED,

    /** The gesture got its end target: stays for home, otherwise the host's from here. */
    RELEASED,
    TO_IDLE,

    /** Ends if the app now covers the launcher. */
    COVER,
    END,

    /** Ends where it is not: its channels jump to the end state, with a reason. */
    END_JUMP,
    WATCHDOG,
}

/** How an event finds the records it is about. */
enum class RecordScope { NONE, TASK, GESTURE_TASK, ALL }

/** The two region tables, written as pattern rows (plan §2.2–2.4, revised by the M0 results). */
object Tables {
    private val G = EnumSet.allOf(Gesture::class.java)
    private val APP = EnumSet.of(Gesture.APP_SWIPE, Gesture.APP_LIFTED)
    private val RELEASED = EnumSet.of(
        Gesture.RELEASED_HOME, Gesture.RELEASED_WINDOW, Gesture.RELEASED_RECENTS, Gesture.RELEASED_TASK, Gesture.RELEASED_ALL_APPS,
    )

    private val R = EnumSet.allOf(RecordState::class.java)
    private val ABSENT = EnumSet.of(RecordState.ABSENT)
    private val PRESENT = EnumSet.complementOf(ABSENT)
    private val OPENING = EnumSet.of(RecordState.OPEN_FLYING, RecordState.OPEN_AWAIT, RecordState.OPEN_TRACKING)
    private val CLOSING = EnumSet.of(RecordState.CLOSE_FLYING, RecordState.CLOSE_AWAIT)
    private val FLYING = EnumSet.of(RecordState.OPEN_FLYING, RecordState.CLOSE_FLYING)
    private val AWAITING = EnumSet.of(RecordState.OPEN_AWAIT, RecordState.CLOSE_AWAIT)
    private val UNMANAGED = EnumSet.of(RecordState.UNMANAGED_OPENING, RecordState.UNMANAGED_CLOSING, RecordState.UNMANAGED_IDLE)

    /** Under a finger or just released from one, and not ours to fly. */
    private val HELD = EnumSet.of(RecordState.GESTURE, RecordState.OPEN_TRACKING, RecordState.UNMANAGED_IDLE)

    private fun <E : Enum<E>> EnumSet<E>.and(vararg more: E): EnumSet<E> = EnumSet.copyOf(this).apply { addAll(more) }
    private fun <E : Enum<E>> EnumSet<E>.or(other: EnumSet<E>): EnumSet<E> = EnumSet.copyOf(this).apply { addAll(other) }
    private fun <E : Enum<E>> EnumSet<E>.minus(other: EnumSet<E>): EnumSet<E> = EnumSet.copyOf(this).apply { removeAll(other) }
    private fun ev(vararg e: Ev): EnumSet<Ev> = EnumSet.copyOf(e.asList())

    val gesture: TransitionTable<Gesture, GestureAction> =
        TransitionTable<Gesture, GestureAction>("gesture", Gesture.values(), Ev.values()).apply {
            fun rule(states: EnumSet<Gesture>, events: EnumSet<Ev>, action: GestureAction, otherwise: GestureAction, why: String) {
                row(states, events, action, why)
                val rest = G.minus(states)
                if (rest.isNotEmpty()) row(rest, events, otherwise, "$why: not in the other states")
            }
            val stay = GestureAction.STAY
            rule(G, ev(Ev.INIT, Ev.CONFIG_CHANGED, Ev.LAUNCHER_DESTROYED, Ev.SCREEN_OFF, Ev.GESTURE_WATCHDOG), GestureAction.TO_NONE, stay,
                "no gesture survives a restart, a rotation, the screen going off or its watchdog")
            rule(G, ev(Ev.APP_SWIPE_START), GestureAction.BEGIN_APP, stay, "a swipe over an app supersedes whatever was there")
            rule(RELEASED.and(Gesture.NONE, Gesture.HOME_SWIPE), ev(Ev.HOME_SWIPE_START), GestureAction.BEGIN_HOME, stay,
                "a home-screen drag starts, or is reported again mid-animation; an app swipe or back drag keeps the gesture")
            rule(EnumSet.of(Gesture.HOME_SWIPE), ev(Ev.HOME_SWIPE_END, Ev.LAUNCH_STARTED), GestureAction.TO_NONE, stay,
                "the home-screen drag ended, or a launch took over")
            rule(EnumSet.of(Gesture.APP_SWIPE), ev(Ev.PAUSE_CHANGED, Ev.TIP_STATE, Ev.RECENTS_ATTACHED, Ev.LIKELY_NEW_TASK), GestureAction.VERDICT, stay,
                "verdict inputs count while the finger is down; after the lift the verdict stands")
            rule(EnumSet.of(Gesture.APP_SWIPE), ev(Ev.SWIPE_RELEASE), GestureAction.LIFT, stay, "finger up; the end target comes separately")
            rule(APP.or(RELEASED), ev(Ev.END_TARGET), GestureAction.TARGET, stay, "the host's end target; it may repeat and change")
            rule(APP.or(RELEASED), ev(Ev.SWIPE_CANCEL, Ev.CONSUMER_SWITCHED, Ev.RECENTS_ANIM_CANCELED, Ev.RECENTS_ANIM_FAILED), GestureAction.TO_NONE, stay,
                "the system took the gesture away")
            row(APP.or(RELEASED).minus(EnumSet.of(Gesture.RELEASED_RECENTS)), ev(Ev.HANDLER_INVALIDATED), GestureAction.TO_NONE, "the swipe handler is done")
            row(EnumSet.of(Gesture.RELEASED_RECENTS), ev(Ev.HANDLER_INVALIDATED), GestureAction.INVALIDATED,
                "handler done on the way to recents: leaving before the launcher is in overview would read as home")
            row(EnumSet.of(Gesture.NONE, Gesture.HOME_SWIPE, Gesture.BACK_DRAG), ev(Ev.HANDLER_INVALIDATED), stay, "no app swipe to end")
            rule(RELEASED.and(Gesture.APP_LIFTED), ev(Ev.RECENTS_FINISH_COMMITTED), GestureAction.TO_NONE, stay,
                "the recents transition is committed: nothing of a released swipe is left")
            rule(EnumSet.of(Gesture.APP_LIFTED, Gesture.RELEASED_HOME, Gesture.BACK_DRAG), ev(Ev.CLOSE_STARTED), GestureAction.CLOSE_BEGAN, stay,
                "the closing record carries on from here")
            rule(EnumSet.of(Gesture.HOME_SWIPE, Gesture.RELEASED_RECENTS, Gesture.RELEASED_ALL_APPS), ev(Ev.STATE_TRANSITION, Ev.STATE_SETTLED), GestureAction.SETTLE, stay,
                "the launcher state these were waiting for")
            row(EnumSet.of(Gesture.NONE, Gesture.BACK_DRAG), ev(Ev.BACK_DRAG_START), GestureAction.BEGIN_BACK, "a back drag starts (reported up to twice)")
            row(G.minus(EnumSet.of(Gesture.NONE, Gesture.BACK_DRAG)), ev(Ev.BACK_DRAG_START), GestureAction.ANOMALY, "a back drag under another gesture")
            rule(EnumSet.of(Gesture.BACK_DRAG), ev(Ev.BACK_COMMIT, Ev.BACK_CANCEL_FINISHED, Ev.BACK_FINISHED), GestureAction.TO_NONE, stay,
                "the back drag is over; a commit continues as a closing record")
            row(G, ev(
                Ev.RECENTS_ANIM_START, Ev.RECENTS_FINISH_SENT, Ev.LAUNCH_REQUESTED, Ev.LAUNCH_ENDED, Ev.UNCALLED_LAUNCH, Ev.LAUNCH_ABORTED,
                Ev.FLIGHT_END_REQUESTED, Ev.FLIGHT_CANCELED, Ev.FLIGHT_REVERSED, Ev.LEASH_ATTACHED, Ev.LEASH_INVALID, Ev.COVERED,
                Ev.LAUNCHER_STOPPED, Ev.LAUNCHER_STARTED, Ev.LAUNCHER_FOCUS, Ev.SCREEN_ON, Ev.ARRIVED, Ev.SUCCESSOR_TIMEOUT, Ev.GESTURE_SUPERSEDED, Ev.RECORD_WATCHDOG,
            ), stay, "not about the gesture")
        }.seal()

    /** Which records an event is delivered to. */
    fun scope(event: Ev): RecordScope = when (event) {
        Ev.APP_SWIPE_START, Ev.GESTURE_SUPERSEDED, Ev.LAUNCH_STARTED, Ev.LAUNCH_ENDED, Ev.UNCALLED_LAUNCH, Ev.CLOSE_STARTED,
        Ev.FLIGHT_CANCELED, Ev.FLIGHT_REVERSED, Ev.LEASH_ATTACHED, Ev.LEASH_INVALID, Ev.ARRIVED, Ev.SUCCESSOR_TIMEOUT, Ev.RECORD_WATCHDOG,
        -> RecordScope.TASK
        Ev.END_TARGET, Ev.SWIPE_CANCEL, Ev.HANDLER_INVALIDATED, Ev.RECENTS_ANIM_CANCELED, Ev.RECENTS_ANIM_FAILED, Ev.GESTURE_WATCHDOG,
        -> RecordScope.GESTURE_TASK
        Ev.INIT, Ev.CONFIG_CHANGED, Ev.LAUNCHER_DESTROYED, Ev.SCREEN_OFF, Ev.RECENTS_FINISH_COMMITTED, Ev.COVERED, Ev.LAUNCHER_STOPPED,
        -> RecordScope.ALL
        else -> RecordScope.NONE
    }

    val record: TransitionTable<RecordState, RecordAction> =
        TransitionTable<RecordState, RecordAction>("record", RecordState.values(), Ev.values()).apply {
            val stay = RecordAction.STAY
            /** [states] do [action]; other records stay; no record, nothing. */
            fun rule(states: EnumSet<RecordState>, events: EnumSet<Ev>, action: RecordAction, why: String) {
                row(states, events, action, why)
                val rest = PRESENT.minus(states)
                if (rest.isNotEmpty()) row(rest, events, stay, "$why: not in the other states")
                if (RecordState.ABSENT !in states) row(ABSENT, events, RecordAction.DROP, "$why: no record")
            }
            rule(PRESENT, ev(Ev.INIT, Ev.CONFIG_CHANGED, Ev.LAUNCHER_DESTROYED, Ev.SCREEN_OFF), RecordAction.END_JUMP,
                "no flight survives a restart, a rotation or the screen going off")
            row(ABSENT.or(UNMANAGED), ev(Ev.APP_SWIPE_START), RecordAction.BEGIN_GESTURE, "a swipe over an app we are not flying")
            row(PRESENT.minus(UNMANAGED), ev(Ev.APP_SWIPE_START), stay,
                "a swipe caught a flight: the host cancels it next, then the successor leash comes (M0 experiment 10)")
            row(EnumSet.of(RecordState.GESTURE), ev(Ev.GESTURE_SUPERSEDED), RecordAction.END, "a newer gesture is on another task")
            row(EnumSet.of(RecordState.OPEN_TRACKING), ev(Ev.GESTURE_SUPERSEDED), RecordAction.TO_IDLE, "its offset decays on without the finger")
            row(R.minus(EnumSet.of(RecordState.GESTURE, RecordState.OPEN_TRACKING)), ev(Ev.GESTURE_SUPERSEDED), stay, "not under the old gesture")
            rule(EnumSet.of(RecordState.GESTURE, RecordState.OPEN_TRACKING), ev(Ev.END_TARGET), RecordAction.RELEASED, "the gesture's window learns where it goes")
            rule(HELD, ev(Ev.SWIPE_CANCEL, Ev.HANDLER_INVALIDATED, Ev.RECENTS_ANIM_CANCELED, Ev.RECENTS_ANIM_FAILED), RecordAction.END,
                "the gesture is over and nothing of ours flies")
            rule(HELD, ev(Ev.GESTURE_WATCHDOG), RecordAction.END_JUMP, "the gesture's watchdog")
            rule(HELD.and(RecordState.UNMANAGED_CLOSING), ev(Ev.RECENTS_FINISH_COMMITTED), RecordAction.END,
                "the recents transition is committed; an unmanaged opening is not part of it and waits to be covered")
            row(ABSENT, ev(Ev.LAUNCH_STARTED), RecordAction.OPEN, "a launch animates")
            row(EnumSet.of(RecordState.OPEN_FLYING), ev(Ev.LAUNCH_STARTED), stay, "the same launch again (double tap): only the leash is updated")
            row(CLOSING.and(RecordState.OPEN_AWAIT), ev(Ev.LAUNCH_STARTED), RecordAction.REOPEN, "tapped again while closing or cancelled: the same record reopens")
            row(UNMANAGED.and(RecordState.GESTURE, RecordState.OPEN_TRACKING), ev(Ev.LAUNCH_STARTED), RecordAction.UNMANAGED_OPEN,
                "a launch of a window the host is moving: leave it to the host")
            rule(EnumSet.of(RecordState.OPEN_FLYING), ev(Ev.LAUNCH_ENDED), RecordAction.HOST_ENDED,
                "the host's launch ended; after a cancel its listeners also report success, which ends nothing")
            row(ABSENT, ev(Ev.UNCALLED_LAUNCH), RecordAction.UNMANAGED_OPEN, "an app appeared without a launch callback")
            row(PRESENT, ev(Ev.UNCALLED_LAUNCH), stay, "already known")
            row(ABSENT, ev(Ev.CLOSE_STARTED), RecordAction.CLOSE, "a close by key or back")
            row(OPENING.and(RecordState.GESTURE, RecordState.CLOSE_AWAIT), ev(Ev.CLOSE_STARTED), RecordAction.CLOSE, "the same record turns home")
            row(EnumSet.of(RecordState.CLOSE_FLYING), ev(Ev.CLOSE_STARTED), stay, "reported once per target")
            row(UNMANAGED, ev(Ev.CLOSE_STARTED), RecordAction.UNMANAGED_CLOSE, "the host closes a window it kept")
            rule(FLYING, ev(Ev.FLIGHT_CANCELED), RecordAction.AWAIT, "cancelled: the successor's start transaction reads the snapshot 3–14ms later")
            rule(CLOSING, ev(Ev.FLIGHT_REVERSED), RecordAction.REOPEN, "the host reverses a close toward open")
            row(AWAITING, ev(Ev.LEASH_ATTACHED), RecordAction.SUCCEED, "the successor leash")
            row(FLYING, ev(Ev.LEASH_ATTACHED), RecordAction.MARK_SUCCESSOR, "a successor before the cancel (never seen in M0, still handled)")
            row(PRESENT.minus(AWAITING).minus(FLYING), ev(Ev.LEASH_ATTACHED), stay, "a start transaction for a window we do not fly")
            row(ABSENT, ev(Ev.LEASH_ATTACHED), RecordAction.DROP, "a start transaction for an unknown task")
            row(OPENING.or(CLOSING), ev(Ev.LEASH_INVALID), RecordAction.END_JUMP, "the leash is gone under a flight")
            row(UNMANAGED.and(RecordState.GESTURE), ev(Ev.LEASH_INVALID), RecordAction.END, "the leash is gone")
            row(ABSENT, ev(Ev.LEASH_INVALID), RecordAction.DROP, "an unknown leash")
            rule(UNMANAGED, ev(Ev.COVERED), RecordAction.COVER, "an unmanaged window ends once it covers the launcher")
            rule(UNMANAGED, ev(Ev.LAUNCHER_STOPPED), RecordAction.END, "nothing of the launcher shows under it")
            rule(FLYING, ev(Ev.ARRIVED), RecordAction.END, "in place (opening) or faded out (closing): the window part is over")
            rule(AWAITING, ev(Ev.SUCCESSOR_TIMEOUT), RecordAction.END_JUMP, "no successor leash within the wait")
            rule(PRESENT, ev(Ev.RECORD_WATCHDOG), RecordAction.WATCHDOG, "no event for too long")
            row(R, ev(
                Ev.STATE_TRANSITION, Ev.STATE_SETTLED, Ev.HOME_SWIPE_START, Ev.HOME_SWIPE_END, Ev.PAUSE_CHANGED, Ev.TIP_STATE, Ev.RECENTS_ATTACHED,
                Ev.LIKELY_NEW_TASK, Ev.SWIPE_RELEASE, Ev.CONSUMER_SWITCHED, Ev.RECENTS_ANIM_START, Ev.RECENTS_FINISH_SENT, Ev.LAUNCH_REQUESTED,
                Ev.LAUNCH_ABORTED, Ev.BACK_DRAG_START, Ev.BACK_COMMIT, Ev.BACK_CANCEL_FINISHED, Ev.BACK_FINISHED, Ev.FLIGHT_END_REQUESTED,
                Ev.LAUNCHER_STARTED, Ev.LAUNCHER_FOCUS, Ev.SCREEN_ON,
            ), stay, "not about a record")
        }.seal()
}
