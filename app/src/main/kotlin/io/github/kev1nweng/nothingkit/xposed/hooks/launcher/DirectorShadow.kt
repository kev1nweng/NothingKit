package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import io.github.kev1nweng.nothingkit.director.Director
import io.github.kev1nweng.nothingkit.director.EndTarget
import io.github.kev1nweng.nothingkit.director.Ev
import io.github.kev1nweng.nothingkit.director.Event
import io.github.kev1nweng.nothingkit.director.Gesture
import io.github.kev1nweng.nothingkit.director.Home
import io.github.kev1nweng.nothingkit.director.CloseKind
import io.github.kev1nweng.nothingkit.director.Journal
import io.github.kev1nweng.nothingkit.director.LauncherState
import io.github.kev1nweng.nothingkit.director.RecordState
import io.github.kev1nweng.nothingkit.director.Verdict
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.WeakHashMap

/**
 * Shadow mode of the transition director (docs/launcher-director.md M1; trace flag `s`): the
 * host's facts are translated into the core's events (plan §2.2) and stepped through a
 * [Director] that drives nothing. Every event is logged as `S E <type> <task> <arg> <flag>
 * <time ns>` (enough to replay the session on the JVM), followed by `S =` with the regions when
 * they changed. `S 17` lines compare the derived verdict with the host's end target (appendix B
 * #17); `S sum` gives totals per event type, so a source that never fires shows as missing.
 *
 * The core has no channels yet, so nothing finds a window in place: the end of the host's own
 * closing flight stands in for [Ev.ARRIVED]. Do not combine with the other trace flags: they
 * hook the same methods.
 */
internal object DirectorShadow {
    private lateinit var ctx: HookContext
    private val main = Handler(Looper.getMainLooper())
    private val director = Director(Journal(4096))
    private val home = Home(director)

    /** The swipe-up gesture's record (docs/gesture-start.md §4.2): what the gesture hooks ask. */
    val swipe get() = director.swipe
    private val event = Event()
    private val counts = IntArray(Ev.values().size)
    private var total = 0

    /** Flights of the host by the task they move. */
    /** Written from the host's animation threads too (a launcher crash iterating it): always synchronized. */
    private val flights: MutableMap<Any, Int> = java.util.Collections.synchronizedMap(WeakHashMap<Any, Int>())
    /** Closing flights the host turned back toward open: their end is the reopened window in place. */
    private val reversed = WeakHashMap<Any, Boolean>()
    private val finishHooked = WeakHashMap<Any, Boolean>()

    /** Events that arrived on another thread and wait in the main queue (plan §2.3). */
    private val posted = java.util.concurrent.atomic.AtomicInteger()
    private val states = IdentityHashMap<Any, LauncherState>()

    // Dedupe of sources that repeat their value (plan §2.2).
    private var paused = false

    /** The swipe's finger moved (the recents key's synthetic swipe never does). */
    private var fingerMoved = false
    private var attached = false

    /** The adjacent cards are attached to the swipe's window (the host's own state). */
    val recentsAttached get() = attached
    private var likelyNewTask = false
    private var tip = 0

    private var backCommitted = false
    private var polling = false
    private var lastLine = ""

    // Appendix B #17.
    private var verdictAtRelease: Verdict? = null
    private var swipes = 0
    private var mismatches = 0

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            polling = false
            // Never let the trace take the launcher down: a throw here is a crash.
            runCatching {
                // What has arrived and is not stepped yet could be the very thing a timeout waits for.
                if (posted.get() == 0) home.poll(SystemClock.uptimeNanos())
                changed()
                schedule()
            }.onFailure { ctx.logError("TRACE S frame", it) }
        }
    }

    private var installed = false

    fun install(ctx: HookContext, drive: Boolean = false) {
        if (installed) return
        installed = true
        this.ctx = ctx
        LauncherTrace.write("S on")
        if (drive) runCatching { DirectorDrive.install(ctx, home) }.onFailure { ctx.logError("TRACE M install", it) }
        var missing = 0
        fun group(name: String, block: () -> Unit) = runCatching(block).onFailure {
            missing++
            ctx.logError("TRACE S source $name", it)
        }

        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        val hostState = ctx.findClass("com.android.launcher3.LauncherState")
        for (s in LauncherState.values()) {
            runCatching { states[hostState.getField(s.name).get(null)] = s }
                .onFailure { LauncherTrace.write("S no state ${s.name}") }
        }

        group("lifecycle") {
            after(launcher, "onCreate") { c ->
                (c.thisObject as? android.content.Context)?.applicationContext?.let(LauncherHealth::register)
                emit(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
            }
            after(launcher, "onDestroy") { emit(Ev.LAUNCHER_DESTROYED) }
            after(launcher, "onStart") { c ->
                if (director.screenOff) emit(Ev.SCREEN_ON)
                emit(Ev.LAUNCHER_STARTED)
                unused(c)
            }
            after(launcher, "onResume") { emit(Ev.COVERED, flag = false) }
            after(launcher, "onWindowFocusChanged") { emit(Ev.LAUNCHER_FOCUS, flag = it.args[0] as Boolean) }
            after(launcher, "onStop") { c -> stopped(c.thisObject as Activity) }
        }
        group("config") {
            after(ctx.findClass("com.nothing.launcher.NTLauncher"), "onIdpChanged") { emit(Ev.CONFIG_CHANGED) }
        }
        group("state") {
            val manager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
            val container = manager.getDeclaredField("mContainer").apply { isAccessible = true }
            fun state(c: Chain, type: Ev) {
                if (!launcher.isInstance(container.get(c.thisObject))) return
                val s = states[c.args[0]] ?: return
                emit(type, arg = s.ordinal)
            }
            after(manager, "onStateTransitionStart") { state(it, Ev.STATE_TRANSITION) }
            after(manager, "onStateTransitionEnd") { state(it, Ev.STATE_SETTLED) }
        }

        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val logic = ctx.findClass("com.android.quickstep.SwipeUpAnimationLogic")
        val gestureState = logic.getDeclaredField("mGestureState").apply { isAccessible = true }
        val topTask = ctx.findClass("com.android.quickstep.GestureState").getMethod("getTopRunningTaskId")
        fun taskOf(swipe: Any?): Int = runCatching { topTask.invoke(gestureState.get(swipe)) as Int }.getOrDefault(Event.NO_TASK)

        group("swipe") {
            val canWindow = runCatching {
                handler.getDeclaredMethod("isRunningTaskSupportWindowMode").apply { isAccessible = true }
            }.getOrNull()
            // Before the host: it reports verdict inputs from inside this call.
            before(handler, "onGestureStarted") { c ->
                paused = false
                fingerMoved = false
                attached = false
                tip = 0
                likelyNewTask = c.args[0] as Boolean
                verdictAtRelease = null
                val window = canWindow != null && runCatching { canWindow.invoke(c.thisObject) as Boolean }.getOrDefault(false)
                emit(Ev.APP_SWIPE_START, taskOf(c.thisObject), if (window) 1 else 0, c.args[0] as Boolean)
                if (likelyNewTask) emit(Ev.LIKELY_NEW_TASK, flag = true)
            }
            before(handler, "onGestureEnded") { emit(Ev.SWIPE_RELEASE) }
            // A finger's displacement (px); the recents key's swipe only ever reports 0.
            after(handler, "updateDisplacement") { c -> if (kotlin.math.abs(c.args[0] as Float) > 1f) fingerMoved = true }
            before(handler, "onGestureCancelled") { emit(Ev.SWIPE_CANCEL) }
            after(handler, "invalidateHandler") { emit(Ev.HANDLER_INVALIDATED) }
            before(handler, "onConsumerAboutToBeSwitched") { emit(Ev.CONSUMER_SWITCHED) }
            after(handler, "onRecentsAnimationStart") { c ->
                emit(Ev.RECENTS_ANIM_START)
                // Which windows the gesture got: a swipe whose task is not among them moves nothing.
                LauncherTrace.log { "S targets ${c.args.joinToString(" | ") { recentsTargets(it) }}" }
            }
            before(handler, "onRecentsAnimationCanceled") { emit(Ev.RECENTS_ANIM_CANCELED) }
            // A cancel WM makes before the start never reaches the handler (docs/gesture-start.md
            // F11): the swipe record hears it from the callbacks. Not as an event: the callbacks
            // also report cancels in overview, and the regions end the gesture on one.
            before(ctx.findClass("com.android.quickstep.RecentsAnimationCallbacks"), "onAnimationCanceled") {
                val time = SystemClock.uptimeNanos()
                main.post { runCatching { director.swipe.recentsCanceled(time) } }
            }
            before(handler, "cleanUpOnFailedRecentsAnimation") { emit(Ev.RECENTS_ANIM_FAILED) }
            // Before: the host attaches the cards inside it (`maybeUpdateRecentsAttachedState`), and
            // the card gate must already know the verdict (told after, a 5–40 ms flip as a finger
            // starts off the level let the cards in for a frame: a full-screen sheet).
            before(handler, "setIsLikelyToStartNewTask", params = 2) { c ->
                val v = c.args[0] as Boolean
                if (v != likelyNewTask) {
                    likelyNewTask = v
                    emit(Ev.LIKELY_NEW_TASK, flag = v)
                }
            }
        }
        group("verdict inputs") {
            after(ctx.findClass("com.android.quickstep.util.MotionPauseDetector"), "updatePaused") { c ->
                val v = c.args[0] as Boolean
                if (v != paused) {
                    paused = v
                    emit(Ev.PAUSE_CHANGED, flag = v)
                }
            }
            after(ctx.findClass("com.nothing.launcher.NTLauncher"), "setTipsViewState") { c ->
                val v = c.args[0] as Int
                if (v != tip) {
                    tip = v
                    emit(Ev.TIP_STATE, arg = v, flag = v and 2 != 0)
                }
            }
            after(ctx.findClass("com.android.quickstep.BaseActivityInterface\$DefaultAnimationFactory"), "onAttachedToWindowStateUpdated") { c ->
                val v = c.args[0] as Boolean
                if (v != attached) {
                    attached = v
                    emit(Ev.RECENTS_ATTACHED, flag = v)
                }
            }
        }
        group("end target") {
            val targets = HashMap<String, EndTarget>().apply {
                for (t in EndTarget.values()) put(t.name, t)
                put("REJECT_HOME", EndTarget.LAST_TASK)
            }
            before(ctx.findClass("com.android.quickstep.GestureState"), "setEndTarget", params = 2) { c ->
                val t = targets[c.args[0].toString()] ?: return@before
                endTarget(t)
            }
        }
        group("recents finish") {
            val controller = ctx.findClass("com.android.quickstep.RecentsAnimationController")
            val pending = controller.getDeclaredField("mPendingFinishCallbacks").apply { isAccessible = true }
            val add = ctx.findClass("com.android.launcher3.util.RunnableList").getMethod("add", Runnable::class.java)
            before(controller, "finishController", params = 5) { c ->
                emit(Ev.RECENTS_FINISH_SENT, flag = c.args[0] as Boolean)
                if (finishHooked.put(c.thisObject, true) == null) {
                    runCatching { add.invoke(pending.get(c.thisObject), Runnable { emit(Ev.RECENTS_FINISH_COMMITTED) }) }
                        .onFailure { LauncherTrace.write("S no finish callback $it") }
                }
            }
        }

        val target = Class.forName("android.view.RemoteAnimationTarget")
        val targetMode = target.getField("mode")
        val targetTask = target.getField("taskId")
        val targetInfo = target.getField("taskInfo")
        val infoType = Class.forName("android.app.TaskInfo").getField("topActivityType")
        fun taskWithMode(targets: Any?, mode: Int): Int {
            val array = targets as? Array<*> ?: return Event.NO_TASK
            for (t in array) if (t != null && targetMode.getInt(t) == mode) return targetTask.getInt(t)
            return Event.NO_TASK
        }

        /** The first app target's task (not home), whatever its mode. */
        fun appTask(targets: Any?): Int {
            val array = targets as? Array<*> ?: return Event.NO_TASK
            for (t in array) {
                if (t == null) continue
                val id = targetTask.getInt(t)
                val home = runCatching { targetInfo.get(t)?.let { infoType.getInt(it) } == ACTIVITY_TYPE_HOME }.getOrDefault(false)
                if (id != Event.NO_TASK && !home) return id
            }
            return Event.NO_TASK
        }

        group("launch") {
            after(ctx.findClass("com.android.launcher3.QuickstepTransitionManager"), "getActivityLaunchOptions") { c ->
                emit(Ev.LAUNCH_REQUESTED, arg = System.identityHashCode(c.args[0]) and 0x7fffffff)
            }
            val nt = ctx.findClass("com.android.quickstep.NTQuickstepTransitionManager")
            after(nt, "getOpeningWindowSpringAnim") { c ->
                val task = taskWithMode(c.args[2], MODE_OPENING)
                c.result?.let { flights[it] = task }
                // No opening target: the tap landed in the gap before a recents finish was committed
                // (the app came as a CHANGE); there is no window of ours to fly.
                emit(Ev.LAUNCH_STARTED, task, flag = task != Event.NO_TASK)
                (c.args[0] as? AnimatorSet)?.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = emit(Ev.LAUNCH_ENDED, task)
                })
            }
            // The Nothing override calls the base: one of them is enough.
            val closeOwner = if (nt.declaredMethods.any { it.name == "getClosingWindowAnimators" }) nt else nt.superclass
            after(closeOwner, "getClosingWindowAnimators") { c ->
                val task = taskWithMode(c.args[1], MODE_CLOSING)
                c.result?.let { flights[it] = task }
                val kind = if (backCommitted) CloseKind.BACK else CloseKind.BUTTON
                backCommitted = false
                emit(Ev.CLOSE_STARTED, task, kind.ordinal, true)
                (c.args[0] as? AnimatorSet)?.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = arrived(task, null)
                })
            }
        }
        group("launch aborted") {
            // Nothing's interrupt controller gives up a launch after the tap (`y8.e.B`, DexKit).
            hook(ctx.dex(DexQueries.APP_ANIMATION).method("abort"), "AppAnimationController.abort", true) { emit(Ev.LAUNCH_ABORTED) }
            // A runner handed no animation: the launch plays none.
            before(ctx.findClass("com.android.launcher3.LauncherAnimationRunner\$AnimationResult"), "setAnimation", params = 5) { c ->
                if (c.args[0] == null) emit(Ev.LAUNCH_ABORTED)
            }
        }
        group("recents launch") {
            // A card other than the live one: the host's own animation, ours only to know about.
            after(ctx.findClass("com.android.quickstep.TaskViewUtils"), "composeRecentsLaunchAnimator") { c ->
                // The live tile's app (the one just swiped up from) is already visible: not an
                // opening target. Unnamed, its record outlived the swipe that took the app home
                // (Away for good: the home screen stayed blurred and dimmed at rest).
                val task = taskWithMode(c.args[2], MODE_OPENING).takeIf { it != Event.NO_TASK } ?: appTask(c.args[2])
                emit(Ev.LAUNCH_STARTED, task, flag = false)
            }
        }
        group("swipe home") {
            val anim = ctx.findClass("com.android.quickstep.util.RectFSpringAnim")
            val addListener = anim.getMethod("addAnimatorListener", Animator.AnimatorListener::class.java)
            after(logic, "getWindowAnimationToHomeInternal") { c ->
                val task = taskOf(c.thisObject)
                if (c.args[c.args.size - 1] == true) {
                    // Nothing's small-window mode: the host's target stays HOME, nothing flies home.
                    endTarget(EndTarget.WINDOW_MODE)
                    return@after
                }
                val flight = c.result ?: return@after
                flights[flight] = task
                emit(Ev.CLOSE_STARTED, task, CloseKind.GESTURE.ordinal, true)
                runCatching {
                    addListener.invoke(flight, object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) = arrived(task, flight)
                    })
                }.onFailure { LauncherTrace.write("S no flight listener $it") }
            }
        }
        group("flight") {
            val anim = ctx.findClass("com.android.quickstep.util.RectFSpringAnim")
            fun flight(c: Chain, type: Ev) {
                val task = flights[c.thisObject] ?: return
                emit(type, task)
            }
            before(anim, "end") { flight(it, Ev.FLIGHT_END_REQUESTED) }
            before(anim, "cancel") { flight(it, Ev.FLIGHT_CANCELED) }
            before(anim, "reverseToOpen") { c ->
                c.thisObject?.let { reversed[it] = true }
                flight(c, Ev.FLIGHT_REVERSED)
            }
        }
        group("start transaction") {
            val helper = ctx.findClass("com.android.quickstep.utils.TransitionSmoothHelper")
            val m = helper.declaredMethods.first {
                it.name == "buildStartTransaction" && it.parameterCount == 4 && it.parameterTypes[0].name == "android.window.TransitionInfo"
            }
            hook(m, "buildStartTransaction", false) { c ->
                val array = c.args[2] as? Array<*> ?: return@hook
                for (t in array) {
                    val info = t?.let { targetInfo.get(it) } ?: continue
                    if (infoType.getInt(info) != ACTIVITY_TYPE_HOME) emit(Ev.LEASH_ATTACHED, targetTask.getInt(t))
                }
            }
        }
        group("back") {
            val back = ctx.findClass("com.android.quickstep.LauncherBackAnimationController")
            val backTarget = back.getDeclaredField("mBackTarget").apply { isAccessible = true }
            after(back, "tryStartBackAnimation") { c ->
                val t = backTarget.get(c.thisObject) ?: return@after
                emit(Ev.BACK_DRAG_START, targetTask.getInt(t))
            }
            before(back, "startTransition") {
                backCommitted = true
                emit(Ev.BACK_COMMIT)
            }
            after(back, "onCancelFinished") { emit(Ev.BACK_CANCEL_FINISHED) }
            after(back, "finishAnimation") {
                backCommitted = false
                emit(Ev.BACK_FINISHED)
            }
        }
        group("home swipe") {
            val base = ctx.findClass("com.android.launcher3.touch.AbstractStateChangeTouchController")
            before(base, "onDragStart") { emit(Ev.HOME_SWIPE_START) }
            after(base, "onDragEnd") { emit(Ev.HOME_SWIPE_END) }
            val quick = ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.NoButtonQuickSwitchTouchController")
            before(quick, "onDragStart") { emit(Ev.HOME_SWIPE_START) }
            after(quick, "onDragEnd") { emit(Ev.HOME_SWIPE_END) }
        }
        group("guard queries") {
            // Not hooked yet (M2's guards): resolved here so a missing match shows in shadow runs.
            for ((q, outputs) in listOf(DexQueries.CONTENT_ANIM to listOf("reset", "hide", "fade"), DexQueries.SCRIM_SPRING to listOf("start"))) {
                val r = ctx.dex(q)
                LauncherTrace.write("S query ${q.id}: " + outputs.joinToString { "$it=${r.method(it).let { m -> "${m.declaringClass.name}.${m.name}" }}" })
            }
        }
        LauncherTrace.write("S installed, $missing source groups failed")
        // §8.3: a level needing a source that failed stops below it (shadow only).
        LauncherHealth.install(ctx)
        if (drive && missing > 0) {
            DirectorDrive.degrade("$missing event source groups failed")
            LauncherHealth.installed("$missing event source groups failed")
        } else {
            LauncherHealth.installed("")
        }
    }

    /** The launcher is no longer shown: by the screen going off, or by an app. */
    private fun stopped(activity: Activity) {
        val interactive = runCatching {
            (activity.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        }.getOrDefault(true)
        // Locking from home stops the launcher as the keyguard shows, while the screen still
        // counts as interactive (Nothing OS 2611271550): taken for an app covering it, the home
        // screen sprang away (blur and zoom) under the lockscreen's fade.
        val locked = runCatching {
            (activity.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        }.getOrDefault(false)
        if (!interactive || locked) {
            emit(Ev.SCREEN_OFF)
        } else if (!director.covered && director.isQuiet) {
            // No launch callback, no gesture, and yet something covers the launcher (plan §2.2).
            LauncherTrace.write("S synthesized UNCALLED_LAUNCH")
            emit(Ev.UNCALLED_LAUNCH)
        }
        emit(Ev.LAUNCHER_STOPPED)
    }

    /** The host's own flight of [task] ended: where our channels would report the window in place. */
    private fun arrived(task: Int, flight: Any?) {
        val s = director.recordState(task)
        val ours = s == RecordState.CLOSE_FLYING || (s == RecordState.OPEN_FLYING && flight != null && reversed.containsKey(flight))
        if (ours) emit(Ev.ARRIVED, task) else LauncherTrace.write("S host flight of $task ended in $s")
    }

    private fun endTarget(t: EndTarget) {
        // Appendix B #17: the verdict as the finger lifted against where the host goes.
        val first = director.gesture == Gesture.APP_SWIPE || director.gesture == Gesture.APP_LIFTED
        if (first) verdictAtRelease = director.verdict
        val v = verdictAtRelease
        if (!first && t != EndTarget.WINDOW_MODE) {
            // The host changed its mind after the release: not the verdict's to predict.
            LauncherTrace.write("S 17 retarget host=$t in ${director.gesture}")
        } else if (v == Verdict.WINDOW && t == EndTarget.HOME) {
            // Small-window mode is still HOME to the host; WINDOW_MODE follows if it is entered.
            LauncherTrace.write("S 17 verdict=$v host=$t pending")
        } else if (v != null && Looper.myLooper() == Looper.getMainLooper()) {
            val agrees = when (t) {
                EndTarget.HOME, EndTarget.ALL_APPS -> v == Verdict.HOME
                EndTarget.WINDOW_MODE -> v == Verdict.WINDOW
                EndTarget.RECENTS -> v == Verdict.RECENTS
                EndTarget.NEW_TASK -> v == Verdict.QUICK_SWITCH
                // Back to the app: a downward fling from any verdict (the release's direction is not
                // known here), or a slow unpaused release.
                EndTarget.LAST_TASK -> true
            }
            swipes++
            if (!agrees) mismatches++
            LauncherTrace.write("S 17 verdict=$v host=$t ${if (agrees) "ok" else "MISMATCH"} ($mismatches/$swipes)")
        }
        emit(Ev.END_TARGET, arg = t.ordinal, flag = fingerMoved)
    }

    /**
     * The launcher is focused and at rest ([RecentsStuckGuard]), so no app covers it. Returns true
     * if the core still thought so: it held the home screen parked, and any blur cleared from
     * outside came back with its next radius.
     */
    fun homeInFront(): Boolean {
        if (!director.covered || director.gesture != Gesture.NONE || director.launcherState != LauncherState.NORMAL) return false
        emit(Ev.LAUNCHER_FOCUS, flag = true)
        return !director.covered
    }

    /** Steps [type] now on the main thread, or posts it there with its arrival time. */
    private fun emit(type: Ev, task: Int = Event.NO_TASK, arg: Int = 0, flag: Boolean = false) {
        val time = SystemClock.uptimeNanos()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            step(type, task, arg, flag, time, "")
        } else {
            val from = Thread.currentThread().name
            posted.incrementAndGet()
            main.post {
                posted.decrementAndGet()
                step(type, task, arg, flag, time, " @$from +${(SystemClock.uptimeNanos() - time) / 1000}us")
            }
        }
    }

    private fun step(type: Ev, task: Int, arg: Int, flag: Boolean, time: Long, note: String) {
        // The screen-on is only seen at the launcher's onStart. Unlocked straight into an app the
        // launcher stays stopped, and the first swipe home started with the screen still counted
        // off (demand HOLD: no peek, icons at alpha 0 and scale 1, fading in under the flight); a
        // finger's gesture says it is on.
        if (director.screenOff && (type == Ev.APP_SWIPE_START || type == Ev.HOME_SWIPE_START || type == Ev.BACK_DRAG_START || type == Ev.LAUNCH_REQUESTED)) {
            step(Ev.SCREEN_ON, Event.NO_TASK, 0, false, time, " (from $type)")
        }
        counts[type.ordinal]++
        LauncherTrace.write("S E $type $task $arg ${if (flag) 1 else 0} $time$note")
        runCatching { home.step(event.set(type, time, task, arg, flag)) }
            .onFailure { LauncherHealth.violation("event $type", it) }
        if (type == Ev.RECENTS_FINISH_COMMITTED) runCatching { SwipeOverlap.finishCommitted() }
        // Animator listeners and posted runnables call this outside any tap: nothing may escape.
        runCatching {
            changed()
            schedule()
            DirectorDrive.wake()
            if (++total % 200 == 0) summary()
        }.onFailure { ctx.logError("TRACE S after $type", it) }
    }

    private fun changed() {
        // Built every frame and event otherwise (string building and a set copy each time).
        if (!LauncherTrace.writing()) return
        val line = buildString {
            append(director.demand).append(' ').append(director.launcherState).append(' ').append(director.gesture)
            if (director.gesture != Gesture.NONE && director.gesture != Gesture.HOME_SWIPE) append('#').append(director.gestureTask)
            if (director.gesture == Gesture.APP_SWIPE) append(' ').append(director.verdict)
            if (director.covered) append(" covered")
            if (director.launcherStopped) append(" stopped")
            // Not `toSet()`: for one entry it calls `next()` after `size()`, and a key collected in between
            // threw NoSuchElementException (a launcher crash). `toHashSet` iterates with `hasNext`.
            for (task in synchronized(flights) { flights.values.toHashSet() } + director.gestureTask) {
                val s = director.recordState(task)
                if (s != RecordState.ABSENT) append(" [").append(task).append(' ').append(s).append(']')
            }
            append(" n=").append(director.recordCount).append(" a=").append(director.anomalies).append(" j=").append(director.jumps)
        }
        if (line != lastLine) {
            lastLine = line
            LauncherTrace.write("S = $line")
        }
    }

    fun isInstalled(): Boolean = installed

    /** Event sources fired and silent since start, and the core's anomalies (§8.3's health page). */
    fun healthLine(): String {
        val fired = Ev.values().filter { counts[it.ordinal] > 0 }.joinToString(" ") { "$it×${counts[it.ordinal]}" }
        val silent = Ev.values().filter { counts[it.ordinal] == 0 }.joinToString(" ")
        return "events: $fired\nnever: $silent\nanomalies ${director.anomalies} · jumps ${director.jumps}"
    }

    private fun summary() {
        val fired = Ev.values().filter { counts[it.ordinal] > 0 }.joinToString(" ") { "$it×${counts[it.ordinal]}" }
        val silent = Ev.values().filter { counts[it.ordinal] == 0 }.joinToString(" ")
        LauncherTrace.write("S sum $fired | never: $silent | anomalies ${director.anomalies} jumps ${director.jumps} #17 $mismatches/$swipes")
    }

    /** Watchdogs and the successor wait run on frames while anything is in transition. */
    private fun schedule() {
        if (polling || director.isQuiet) return
        polling = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun unused(@Suppress("UNUSED_PARAMETER") c: Chain) {}

    /** What a tap sees of a call: receiver, arguments, and the result when run after it. */
    private class Chain(val thisObject: Any?, val args: List<Any?>, val result: Any?)

    private fun before(c: Class<*>, name: String, params: Int = -1, tap: (Chain) -> Unit) = hookAll(c, name, params, true, tap)

    /** A `RecentsAnimationTargets`' apps as `task/mode/leash`, or the argument's class. */
    private fun recentsTargets(o: Any?): String = runCatching {
        o ?: return@runCatching "null"
        val apps = generateSequence<Class<*>>(o.javaClass) { it.superclass }
            .firstNotNullOfOrNull { k -> runCatching { k.getDeclaredField("apps").apply { isAccessible = true } }.getOrNull() }
            ?.get(o) as? Array<*> ?: return@runCatching o.javaClass.simpleName
        val t = Class.forName("android.view.RemoteAnimationTarget")
        apps.joinToString(",", "apps[", "]") { a ->
            val leash = t.getField("leash").get(a)?.toString()?.substringAfter("Surface(name=")?.substringBefore(")/@")?.take(30)
            "${t.getField("taskId").getInt(a)}/${t.getField("mode").getInt(a)}/$leash id@${System.identityHashCode(t.getField("leash").get(a))}"
        }
    }.getOrElse { "?" }

    private fun after(c: Class<*>, name: String, params: Int = -1, tap: (Chain) -> Unit) = hookAll(c, name, params, false, tap)

    private fun hookAll(c: Class<*>, name: String, params: Int, before: Boolean, tap: (Chain) -> Unit) {
        val methods = c.declaredMethods.filter {
            it.name == name && !it.isBridge && !it.isSynthetic && (params < 0 || it.parameterCount == params)
        }
        if (methods.isEmpty()) throw NoSuchMethodException("${c.simpleName}.$name")
        methods.forEach { hook(it, "${c.simpleName}.$name", before, tap) }
    }

    /** A tap never changes the call: it runs beside it and its own failure is only logged. */
    private fun hook(m: Method, name: String, before: Boolean, tap: (Chain) -> Unit) {
        ctx.module.hook(m).intercept { chain ->
            if (before) {
                runCatching { tap(Chain(chain.thisObject, chain.args, null)) }.onFailure { ctx.logError("TRACE S tap $name", it) }
                chain.proceed()
            } else {
                val r = chain.proceed()
                runCatching { tap(Chain(chain.thisObject, chain.args, r)) }.onFailure { ctx.logError("TRACE S tap $name", it) }
                r
            }
        }
        runCatching { ctx.deoptimize(m) }
    }

    private const val MODE_OPENING = 0
    private const val MODE_CLOSING = 1
    private const val ACTIVITY_TYPE_HOME = 2
}
