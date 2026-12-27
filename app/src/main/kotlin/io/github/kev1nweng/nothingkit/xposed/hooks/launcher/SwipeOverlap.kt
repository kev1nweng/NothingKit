package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import io.github.kev1nweng.nothingkit.director.SwipeLink
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Row 4 of the overlap table (docs/gesture-start.md §4.3, F10–F11). A swipe that starts right
 * after a recents animation was told to finish back to an app finds the launcher still resumed
 * without focus, and the host gives it `LauncherWithoutFocusInputConsumer`: the window stays, the
 * handle lifts, the release sends a home intent and the app closes with no speed. [take] lets
 * `LauncherAnimExpoHook`'s consumer hook give it the app's consumer instead; its recents
 * animation, requested before Shell reported the old finish, was cancelled by WM before it
 * started, so the start itself waits for that report ([SwipeLink.holdsStart]). If it is cancelled
 * anyway, the release sends the home intent the host would have sent.
 *
 * Every decision is [SwipeLink]'s; this only reads the host's facts and acts. Trace flag `2`
 * switches the row off, `H` keeps the take but not the hold (to exercise the fallback).
 */
internal object SwipeOverlap {
    private lateinit var ctx: HookContext
    private val main = Handler(Looper.getMainLooper())

    /** The start hook is in place: without it a take would only meet WM's cancel. */
    private var canHold = false
    private val held = ArrayList<() -> Unit>()
    private var deadline: Runnable? = null

    /**
     * Counts the host's recents starts, held or not. A start replaces the previous one's listeners
     * (`removeAllListeners`), so a held start run after a newer one had started took that newer
     * gesture's listeners away: its handler never heard of a start or a cancel and stayed in the
     * gesture's pose (a lone card, icons hidden, swipes dead). Only the newest start may run.
     */
    private var starts = 0

    /**
     * The order the host asked for its recents starts in, by gesture. While an older animation is
     * being finished a start waits (`startRecentsAnimation` chains it after a screenshot and the
     * finish), and a newer gesture's can run meanwhile: the older one, run last, took its
     * listeners away just like a held one.
     */
    private val asked = java.util.WeakHashMap<Any, Int>()
    private var lastAsked = 0
    private var newestRun = 0

    private val link: SwipeLink get() = DirectorShadow.swipe

    fun install(ctx: HookContext) {
        this.ctx = ctx
        if (LauncherTrace.has('2')) return
        val tam = ctx.findClass("com.android.quickstep.TaskAnimationManager")
        // What the host runs once older animations are finished (`startRecentsAnimation` runs it
        // at once when none is running): no name-free hook point does that. Checked here: if it is
        // gone, nothing is taken (§7 of the plan).
        val run = tam.declaredMethods.singleOrNull { it.name == "lambda\$startRecentsAnimation\$1" && it.parameterCount == 4 }
            ?.apply { isAccessible = true }
        if (run == null) {
            ctx.logError("Swipe overlap: no recents start to hold; swipes after a return to the app stay the host's", null)
            return
        }
        val request = tam.declaredMethods.single { it.name == "startRecentsAnimation" && it.parameterCount == 3 }
        ctx.module.hook(request).intercept { chain ->
            chain.getArg(0)?.let { asked[it] = ++lastAsked }
            chain.proceed()
        }
        ctx.module.hook(run).intercept { chain ->
            val order = asked[chain.getArg(0)] ?: 0
            if (order in 1 until newestRun) {
                LauncherTrace.log { "swipe overlap: recents start $order dropped, $newestRun already ran" }
                return@intercept null
            }
            if (order > newestRun) newestRun = order
            val now = SystemClock.uptimeNanos()
            val start = ++starts
            if (!LauncherAnimExpoHook.startingTakenRecents || !link.isTaken(now) || !link.holdsStart(now) || LauncherTrace.has('H')) {
                return@intercept chain.proceed()
            }
            val self = chain.thisObject
            val args = chain.args.toTypedArray()
            var done = false
            held += {
                if (!done) {
                    done = true
                    if (start != starts) {
                        LauncherTrace.log { "swipe overlap: held start dropped, a newer one started" }
                    } else {
                        runCatching { run.invoke(self, *args) }.onFailure { ctx.logError("Held recents start failed", it) }
                    }
                }
            }
            LauncherTrace.log { "swipe overlap: recents start held for the finish back to the app" }
            deadline?.let(main::removeCallbacks)
            deadline = Runnable { release("deadline") }.also {
                main.postDelayed(it, ((link.holdDeadline() - now) / 1_000_000L).coerceAtLeast(0L) + 1)
            }
            null
        }
        // Its callers (the method and the Runnable that runs it) can have it inlined.
        runCatching { ctx.deoptimizeCallers(ctx.dex(io.github.kev1nweng.nothingkit.xposed.dex.DexQueries.RECENTS_START)) }
            .onFailure { ctx.logError("Swipe overlap: recents start callers not deoptimized", it) }
        canHold = true

        // The fallback: a taken gesture whose animation WM cancelled before it started.
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val container = handler.getDeclaredField("mContainer").apply { isAccessible = true }
        val observer = ctx.findClass("com.android.quickstep.OverviewComponentObserver")
        val home = observer.declaredMethods.singleOrNull {
            it.name == "startHomeIntentSafely" && it.parameterCount == 4 && it.parameterTypes[1] == android.os.Bundle::class.java
        }
        ctx.module.hook(handler.getMethod("onGestureEnded", Float::class.javaPrimitiveType, android.graphics.PointF::class.java, Boolean::class.javaPrimitiveType))
            .intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    if (link.taken && link.canceledBeforeStart && (chain.getArg(0) as Float) < 0f && home != null) {
                        val launcher = container.get(chain.thisObject) as? android.content.Context ?: return@runCatching
                        LauncherTrace.log { "swipe overlap: its animation never came, home intent" }
                        home.invoke(null, launcher, null, "NothingKit swipe overlap", 0)
                    }
                }.onFailure { ctx.logError("Swipe overlap: home intent failed", it) }
                result
            }
    }

    /**
     * Asked at a touch-down the host would give its launcher consumer: should the gesture be the
     * app's? [gestureState] is the new gesture's `GestureState`.
     */
    fun take(gestureState: Any?, now: Long): Boolean {
        if (!canHold || gestureState == null || !link.mayTake(now)) return false
        return runCatching {
            val gc = gestureState.javaClass
            val task = gc.getMethod("getRunningTask").invoke(gestureState) ?: return@runCatching false
            val home = task.javaClass.getMethod("isHomeTask").invoke(task) == true
            val ci = gc.getMethod("getContainerInterface").invoke(gestureState) ?: return@runCatching false
            val resumed = ci.javaClass.getMethod("isResumed").invoke(ci) == true
            val container = ci.javaClass.methods.firstOrNull { it.name.endsWith("getCreatedContainer") && it.parameterCount == 0 }?.invoke(ci)
            val root = container?.javaClass?.getMethod("getRootView")?.invoke(container) as? View
            val focus = root?.hasWindowFocus() == true
            val takes = link.takesAfterFinishToApp(now, resumed && !focus, home)
            if (takes) {
                link.take(now)
                LauncherTrace.log { "swipe overlap: the gesture takes the app (launcher resumed without focus)" }
            }
            takes
        }.onFailure { ctx.logError("Swipe overlap: consumer check failed", it) }.getOrDefault(false)
    }

    /** Shell reported a recents finish ([DirectorShadow]): held starts go. */
    fun finishCommitted() {
        if (held.isNotEmpty()) release("finish reported")
    }

    private fun release(why: String) {
        deadline?.let(main::removeCallbacks)
        deadline = null
        if (held.isEmpty()) return
        val starts = held.toList()
        held.clear()
        LauncherTrace.log { "swipe overlap: ${starts.size} held start(s) released ($why)" }
        starts.forEach { it() }
    }
}
