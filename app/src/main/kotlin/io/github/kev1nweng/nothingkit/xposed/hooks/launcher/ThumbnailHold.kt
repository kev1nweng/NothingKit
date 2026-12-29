package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * A recents card shown with its picture never goes blank for a moment (docs/recents-continuity.md
 * §3.2 P3, invariant I3).
 *
 * Android 17's thumbnails are bound through coroutines (`TaskThumbnailView.setState`), and every
 * change first clears what is drawn (`resetViews`). Leaving overview, `RecentsView.reset()` unbinds
 * every card to `Uninitialized` (task id null); a gesture that brings overview back right away shows
 * those cards empty, their header alone over a white or black card, until the binding comes back.
 * So a change from a state with a picture (snapshot, splash) to one without (uninitialized,
 * background only) is held while the view is shown: the old picture stays until a state with a
 * picture arrives (applied at once), the card is bound to another task, the view is recycled, or
 * [HOLD_MS] pass (then the held state is applied as the host asked). The hold outlasts a swipe that
 * cuts overview's way home: `reset()` comes at its start, the cards leave with it (≈0.9 s later).
 *
 * The same reset empties each card's icon and title ([holdIcon]).
 *
 * A list reload (`applyLoadPlan`) instead recycles every card into the pool (`onRecycle` sets
 * `Uninitialized` without `setState`) and binds them again, the pictures a few frames later. So
 * each picture a card loses is kept per task id for [CACHE_MS], and before RecentsView draws, a
 * shown card of that task with no picture gets it back until its binding delivers. Trace flag `T`
 * turns it off.
 */
internal object ThumbnailHold {
    private const val HOLD_MS = 1200L
    private const val CACHE_MS = 1000L

    private class Cached(val state: Any, val at: Long)

    /** The last picture of each task, from when a card lost it. */
    private val cache = HashMap<Int, Cached>()
    private var taskViewClass: Class<*>? = null
    private var taskIds: Method? = null
    private var containers: Method? = null
    private var snapshotView: Method? = null
    private val listened = java.util.WeakHashMap<View, Boolean>()

    private fun remember(v: View) {
        val id = shownTask[v] ?: return
        val state = uiState?.get(v) ?: return
        if (hasPicture(state)) cache[id] = Cached(state, System.nanoTime())
    }

    private class Held(val state: Any, val taskId: Int?, val since: Long)

    private val held = java.util.WeakHashMap<View, Held>()
    /** The task each view last showed a picture of. */
    private val shownTask = java.util.WeakHashMap<View, Int>()
    private var uiState: Field? = null
    private var setState: Method? = null
    private var applying = false
    private val main = Handler(Looper.getMainLooper())

    fun install(ctx: HookContext) {
        if (LauncherTrace.has('T')) return
        val view = ctx.findClass("com.android.quickstep.task.thumbnail.TaskThumbnailView")
        uiState = view.getDeclaredField("uiState").apply { isAccessible = true }
        val set = view.declaredMethods.single { it.name == "setState" && it.parameterCount == 2 && !it.isBridge }
        setState = set
        ctx.module.hook(set).intercept { chain ->
            if (applying) return@intercept chain.proceed()
            val v = chain.thisObject as View
            val next = chain.getArg(0)
            val id = chain.getArg(1) as Int?
            val hold = runCatching { shouldHold(v, next, id) }.onFailure { LauncherHealth.violation("thumbnail hold", it) }.getOrDefault(false)
            if (!hold && hasPicture(uiState?.get(v)) && !hasPicture(next)) remember(v)
            if (hold) {
                if (held[v] == null) LauncherTrace.write("M thumbnail held: task ${shownTask[v]} ${kind(uiState?.get(v))} → ${kind(next)}")
                val since = held[v]?.since ?: System.nanoTime()
                held[v] = Held(next, id, since)
                main.postDelayed({ release(v) }, HOLD_MS)
                null
            } else {
                held.remove(v)
                if (hasPicture(next) && id != null) shownTask[v] = id
                chain.proceed()
            }
        }
        ctx.hookMethod(view, "onRecycle") { chain ->
            val v = chain.thisObject as View
            runCatching { remember(v) }
            held.remove(v)
            shownTask.remove(v)
            chain.proceed()
        }
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        val tv = ctx.findClass("com.android.quickstep.views.TaskView")
        taskViewClass = tv
        taskIds = tv.getMethod("getTaskIds")
        containers = tv.getMethod("getTaskContainers")
        snapshotView = ctx.findClass("com.android.quickstep.views.TaskContainer").getMethod("getSnapshotView")
        runCatching { holdIcon(ctx, tv) }.onFailure { ctx.logError("Recents cards leaving lose their icon and title", it) }
        ctx.hookMethod(rv, "onAttachedToWindow") { chain ->
            val r = chain.proceed()
            val view = chain.thisObject as View
            if (listened.put(view, true) == null) {
                view.viewTreeObserver.addOnPreDrawListener {
                    runCatching { refill(view) }.onFailure { LauncherHealth.violation("thumbnail refill", it) }
                    true
                }
            }
            r
        }
    }

    /** Cards whose emptied icon is still to be applied, by task container: how. */
    private val heldIcons = java.util.WeakHashMap<Any, Runnable>()

    /** `cancelJobs` (from `reset()`) empties the icon chip of a card still on screen: later. */
    private fun holdIcon(ctx: HookContext, tv: Class<*>) {
        val set = tv.declaredMethods.single { it.name == "setIconState" && it.parameterCount == 2 }.apply { isAccessible = true }
        ctx.deoptimize(tv.getDeclaredMethod("cancelJobs"))
        var passing = false
        ctx.module.hook(set).intercept { chain ->
            val card = chain.thisObject as View
            val container = chain.getArg(0)
            if (!passing) heldIcons.remove(container)?.let { main.removeCallbacks(it) }
            if (passing || container == null || chain.getArg(1) != null || !DirectorDrive.isOn() ||
                !card.isAttachedToWindow || !card.isShown
            ) return@intercept chain.proceed()
            val apply = Runnable {
                heldIcons.remove(container)
                passing = true
                try {
                    runCatching { set.invoke(card, container, null) }.onFailure { LauncherHealth.violation("icon hold", it) }
                } finally {
                    passing = false
                }
            }
            heldIcons[container] = apply
            main.postDelayed(apply, HOLD_MS)
            null
        }
        // Recycled: another task's card next.
        ctx.hookMethod(tv, "onRecycle") { chain ->
            runCatching {
                @Suppress("UNCHECKED_CAST")
                (containers?.invoke(chain.thisObject) as? List<Any>)?.forEach { c ->
                    heldIcons[c]?.let { main.removeCallbacks(it); it.run() }
                }
            }.onFailure { LauncherHealth.violation("icon hold recycle", it) }
            chain.proceed()
        }
    }

    /** Before RecentsView draws: a shown card left without a picture gets its task's last one back. */
    private fun refill(rv: View) {
        if (cache.isEmpty()) return
        val now = System.nanoTime()
        cache.values.removeAll { now - it.at > CACHE_MS * 1_000_000L }
        if (cache.isEmpty() || !DirectorDrive.isOn() || !rv.isShown) return
        val group = rv as android.view.ViewGroup
        for (i in 0 until group.childCount) {
            val card = group.getChildAt(i)
            if (taskViewClass?.isInstance(card) != true) continue
            @Suppress("UNCHECKED_CAST")
            val list = containers?.invoke(card) as? List<Any> ?: continue
            val ids = taskIds?.invoke(card) as? IntArray ?: continue
            if (list.size != 1 || ids.size != 1) continue
            val thumb = snapshotView?.invoke(list[0]) as? View ?: continue
            val k = kind(uiState?.get(thumb))
            if (k != "Uninitialized" && k != "BackgroundOnly") continue
            val c = cache[ids[0]] ?: continue
            LauncherTrace.write("M thumbnail refilled: task ${ids[0]} $k")
            applying = true
            try {
                setState?.invoke(thumb, c.state, ids[0])
            } finally {
                applying = false
            }
            shownTask[thumb] = ids[0]
        }
    }

    private fun kind(state: Any?): String = state?.javaClass?.simpleName ?: "null"

    private fun hasPicture(state: Any?): Boolean = when (kind(state)) {
        "Snapshot", "SnapshotSplash" -> true
        else -> false
    }

    private fun shouldHold(v: View, next: Any?, id: Int?): Boolean {
        if (!DirectorDrive.isOn() || next == null) return false
        val k = kind(next)
        if (k != "Uninitialized" && k != "BackgroundOnly") return false
        if (!hasPicture(uiState?.get(v))) return false
        if (!v.isAttachedToWindow || !v.isShown) return false
        // Bound to another task: its own (empty) state, not this one's picture.
        if (id != null && id != shownTask[v]) return false
        val h = held[v]
        if (h != null && System.nanoTime() - h.since > HOLD_MS * 1_000_000L) return false
        return true
    }

    /** The hold ran out: the host's last state, as it asked. */
    private fun release(v: View) {
        val h = held[v] ?: return
        if (System.nanoTime() - h.since < HOLD_MS * 1_000_000L - 2_000_000L) return
        held.remove(v)
        LauncherTrace.write("M thumbnail hold ran out: ${kind(h.state)}")
        applying = true
        try {
            runCatching { setState?.invoke(v, h.state, h.taskId) }.onFailure { LauncherHealth.violation("thumbnail release", it) }
        } finally {
            applying = false
        }
    }
}
