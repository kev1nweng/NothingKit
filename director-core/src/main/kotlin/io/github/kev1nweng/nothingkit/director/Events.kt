package io.github.kev1nweng.nothingkit.director

/**
 * What the adapter tells the core (plan §2.2), and what the core tells itself. Every event is a
 * type, a task id, an int argument, a flag and its real time; what the argument and flag mean is
 * said per type. Events that only feed channels (swipe samples, host writes, transaction
 * commits) are not here yet.
 */
enum class Ev {
    /** Start over from the host's truth: [Event.arg] the launcher state's ordinal, [Event.flag] covered. */
    INIT,

    /** The launcher state machine heads for state [Event.arg]; [Event.flag] animated. */
    STATE_TRANSITION,

    /** It arrived at state [Event.arg]. */
    STATE_SETTLED,

    /** A swipe up over the app [Event.task]; [Event.flag] continued from a previous gesture. */
    APP_SWIPE_START,
    HOME_SWIPE_START,
    HOME_SWIPE_END,

    /** Verdict inputs while the finger is down (plan §4); each carries its value in [Event.flag]. */
    PAUSE_CHANGED,
    TIP_STATE,
    RECENTS_ATTACHED,
    LIKELY_NEW_TASK,

    /** The finger lifted; says nothing about where the gesture ends. */
    SWIPE_RELEASE,

    /**
     * The host's end target, [Event.arg] an [EndTarget] ordinal; may repeat and change. [Event.flag]:
     * a finger moved in this swipe (the recents key's synthetic swipe has none).
     */
    END_TARGET,
    SWIPE_CANCEL,
    HANDLER_INVALIDATED,
    CONSUMER_SWITCHED,
    RECENTS_ANIM_START,
    RECENTS_ANIM_CANCELED,
    RECENTS_ANIM_FAILED,

    /** The recents transition is told to finish; [Event.flag] to the launcher (else to an app). */
    RECENTS_FINISH_SENT,
    RECENTS_FINISH_COMMITTED,

    /** A launch may follow from slot [Event.arg]: only an intent. */
    LAUNCH_REQUESTED,

    /** The launch of [Event.task] animates; [Event.flag] whether its window can be taken over. */
    LAUNCH_STARTED,
    LAUNCH_ENDED,

    /** An app covers the launcher that no launch was announced for. */
    UNCALLED_LAUNCH,
    LAUNCH_ABORTED,

    /** [Event.task] closes toward home; [Event.arg] a [CloseKind] ordinal, [Event.flag] takeable. */
    CLOSE_STARTED,
    BACK_DRAG_START,
    BACK_COMMIT,
    BACK_CANCEL_FINISHED,
    BACK_FINISHED,

    /** The host's flight of [Event.task] was ended, cancelled, reversed toward open. */
    FLIGHT_END_REQUESTED,
    FLIGHT_CANCELED,
    FLIGHT_REVERSED,

    /** A start transaction gave [Event.task] a successor leash (plan §2.3); it read the snapshot. */
    LEASH_ATTACHED,
    LEASH_INVALID,

    /** An opaque app window is at rest full screen over the launcher: [Event.flag]. */
    COVERED,
    LAUNCHER_STOPPED,
    LAUNCHER_STARTED,
    CONFIG_CHANGED,
    LAUNCHER_DESTROYED,
    SCREEN_OFF,
    SCREEN_ON,

    /** The launcher's window gained or lost input focus: [Event.flag]. With it, no app is in front. */
    LAUNCHER_FOCUS,

    // Internal events (plan §2.1 rule 5): found by the core, handled like any other.

    /** The window of [Event.task] reached its end: an opening one is in place, a closing one faded out. */
    ARRIVED,

    /** No successor leash came for [Event.task] in time after its flight was cancelled. */
    SUCCESSOR_TIMEOUT,

    /** A newer gesture took over from the one on [Event.task]. */
    GESTURE_SUPERSEDED,

    /** No finger down and no gesture event for too long. */
    GESTURE_WATCHDOG,

    /** The record of [Event.task] saw no event for too long. */
    RECORD_WATCHDOG,
}

/** One event; reused by the caller, never kept by the core. */
class Event {
    @JvmField var type = Ev.INIT
    @JvmField var task = NO_TASK
    @JvmField var arg = 0
    @JvmField var flag = false

    /** Real time (ns): the MotionEvent's, or when it arrived. */
    @JvmField var time = 0L

    fun set(type: Ev, time: Long, task: Int = NO_TASK, arg: Int = 0, flag: Boolean = false): Event {
        this.type = type
        this.time = time
        this.task = task
        this.arg = arg
        this.flag = flag
        return this
    }

    companion object {
        /** Events about no task in particular; also the id of a launch whose task is unknown. */
        const val NO_TASK = -1
    }
}

/** The launcher's 14 states, by the names the host gives them. */
enum class LauncherState(val family: Family) {
    NORMAL(Family.HOME),
    BACKGROUND_APP(Family.BACKGROUND),
    OVERVIEW(Family.OVERVIEW),
    OVERVIEW_MODAL_TASK(Family.OVERVIEW),
    OVERVIEW_SPLIT_SELECT(Family.OVERVIEW),
    QUICK_SWITCH_FROM_HOME(Family.OVERVIEW),
    HINT_STATE(Family.HINT),
    HINT_STATE_TWO_BUTTON(Family.HINT),
    ALL_APPS(Family.DRAWER),
    SPRING_LOADED(Family.ARRANGING),
    EDIT_MODE(Family.ARRANGING),
    DESKTOP_DRAG_MODE(Family.ARRANGING),
    FOLDER_STATE(Family.FOLDER),
    FOLDER_SPRING_LOADED(Family.FOLDER),
}

/** Region A (plan §2.4): the states that ask the same of the home screen. */
enum class Family { HOME, BACKGROUND, OVERVIEW, HINT, DRAWER, ARRANGING, FOLDER }

/** Where the host says a released swipe goes. `REJECT_HOME` counts as [LAST_TASK]. */
enum class EndTarget { HOME, WINDOW_MODE, RECENTS, LAST_TASK, NEW_TASK, ALL_APPS }

enum class CloseKind { GESTURE, BUTTON, BACK }

/** Region B (plan §2.4). */
enum class Gesture {
    NONE,

    /** Finger down over an app. */
    APP_SWIPE,

    /** Finger up, the host has not said where to yet: the verdict still stands. */
    APP_LIFTED,
    RELEASED_HOME,

    /** Home into Nothing's small-window mode: no closing flight. */
    RELEASED_WINDOW,
    RELEASED_RECENTS,

    /** Back to the app, or on to another one. */
    RELEASED_TASK,
    RELEASED_ALL_APPS,

    /** A swipe on the home screen: the host's own. */
    HOME_SWIPE,
    BACK_DRAG,
}

/** Where a swipe over an app would go if released now (plan §4). */
enum class Verdict { HOME, RECENTS, WINDOW, QUICK_SWITCH }

/** Region C: one task's window (plan §2.3), type and window state in one. */
enum class RecordState {
    /** No record: where events about unknown tasks land. */
    ABSENT,

    /** Under the finger, the host writes the window. */
    GESTURE,
    OPEN_FLYING,

    /** Its flight was cancelled; extrapolating until the successor leash comes. */
    OPEN_AWAIT,

    /** A launch caught by a swipe: under the finger, with our decaying offset. */
    OPEN_TRACKING,
    CLOSE_FLYING,
    CLOSE_AWAIT,

    /** Not ours to write; the home screen only needs to know it is there. */
    UNMANAGED_OPENING,
    UNMANAGED_CLOSING,
    UNMANAGED_IDLE,
}

/** What the home screen is asked to be (plan §2.4, the priority table). */
enum class HomeDemand {
    /** Screen off: keep the last answer, jump to it. */
    HOLD,
    PASS_THROUGH,
    AWAY,
    OVERVIEW,
    SWITCHER,
    PEEK,
    HOME,

    /** Covered by an app and idle: parked at Away. */
    PARKED,
}
