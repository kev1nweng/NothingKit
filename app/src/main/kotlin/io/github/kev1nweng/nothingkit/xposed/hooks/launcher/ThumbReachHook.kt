package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * One-handed reach on the home screen: swipe up from the right edge and the current page's icons and
 * the hotseat gather toward the bottom-right corner, within the thumb's reach; slide onto one and
 * lift to open it (a folder opens), lift anywhere else to put them back.
 *
 * Taken in `Launcher.dispatchTouchEvent`, ahead of every touch controller: a down right of the last
 * icon column's center (at least the right edge strip) is held back until the finger shows where it goes. Upward → the gesture is ours (the rest of
 * the stream never reaches the launcher, so swipe-up-for-drawer doesn't start); sideways, down, a
 * lift or a pause → the held down is replayed and the stream goes on as usual. A down in that strip
 * also starts the system's back gesture, which only triggers on a horizontal drag.
 *
 * Gathering only moves the icon views (`translation` / `scale`, labels hidden through
 * `BubbleTextView.setContainerTextVisibility`); widgets and other cell items fade out. Opening is the
 * icon's own click, made while it is still gathered, so the app launch / folder animation starts from
 * where the icon is drawn (launcher computes those bounds through view transforms).
 */
object ThumbReachHook : Hook {
    override val feature = Features.THUMB_REACH
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val EDGE_DP = 24f
    private const val TRIGGER_DP = 14f
    private const val BOTTOM_EXCLUDE_DP = 72f
    private const val HOLD_MS = 280L
    private const val ICON_SCALE = 0.82f
    private const val GAP_DP = 4f
    private const val EDGE_MARGIN_DP = 16f
    private const val PICK_SCALE = 1.15f
    private const val GATHER_MS = 380L
    private const val RESTORE_MS = 320L

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    private class Item(
        val view: View,
        val icon: Boolean,
        val tx: Float, val ty: Float, val sx: Float, val sy: Float, val alpha: Float,
        val label: View?, val labelVisibility: Float,
        val pivotX: Float, val pivotY: Float,
    ) {
        var size = 0f // icon width
        var px = 0f // icon center in the view
        var py = 0f
        var ox = 0f // icon center on screen, untransformed
        var oy = 0f
        var dx = 0f
        var dy = 0f
        var cx = 0f // gathered center on screen
        var cy = 0f
        var hl = 0f
        var hlAnim: ValueAnimator? = null
    }

    private enum class Mode { IDLE, PENDING, PASS, ACTIVE }

    private var mode = Mode.IDLE
    private var held: MotionEvent? = null
    private var items: List<Item> = emptyList()
    private var progress = 0f
    private var gatherAnim: ValueAnimator? = null
    private var picked: Item? = null
    private var pickRadius = 0f
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    // Reflection, filled in install().
    private lateinit var bubbleText: Class<*>
    private var folderIcon: Class<*>? = null
    private lateinit var getWorkspace: Method
    private lateinit var getHotseat: Method
    private lateinit var getCurrentPage: Method
    private lateinit var getPageAt: Method
    private lateinit var getShortcuts: Method
    private lateinit var setTextVisibility: Method
    private lateinit var getTextVisibility: Method
    private var getFolderName: Method? = null
    private var normalState: Any? = null
    private var getStateManager: Method? = null
    private var getState: Method? = null
    private var getTopOpenView: Method? = null
    private var getDragController: Method? = null
    private var isDragging: Method? = null
    private var isPageInTransition: Method? = null

    override fun install(ctx: HookContext) {
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        bubbleText = ctx.findClass("com.android.launcher3.BubbleTextView")
        folderIcon = ctx.findClassOrNull("com.android.launcher3.folder.BaseFolderIcon")
        getWorkspace = launcher.getMethod("getWorkspace")
        getHotseat = launcher.getMethod("getHotseat")
        val paged = ctx.findClass("com.android.launcher3.PagedView")
        getCurrentPage = paged.getMethod("getCurrentPage")
        getPageAt = paged.getMethod("getPageAt", Int::class.javaPrimitiveType)
        isPageInTransition = runCatching { paged.getMethod("isPageInTransition") }.getOrNull()
        getShortcuts = ctx.findClass("com.android.launcher3.CellLayout").getMethod("getShortcutsAndWidgets")
        setTextVisibility = bubbleText.getMethod("setContainerTextVisibility", Boolean::class.javaPrimitiveType)
        getTextVisibility = bubbleText.getMethod("getTextContainerVisibility")
        getFolderName = folderIcon?.let { c -> runCatching { c.getMethod("getFolderName") }.getOrNull() }
        runCatching {
            val state = ctx.findClass("com.android.launcher3.LauncherState")
            normalState = state.getField("NORMAL").get(null)
            getStateManager = launcher.getMethod("getStateManager")
            getState = getStateManager!!.returnType.getMethod("getState")
        }.onFailure { ctx.logError("Launcher state not found; thumb reach also starts outside home", it) }
        runCatching {
            val floating = ctx.findClass("com.android.launcher3.AbstractFloatingView")
            getTopOpenView = floating.methods.first { it.name == "getTopOpenView" && it.parameterCount == 1 }
        }.onFailure { ctx.logError("AbstractFloatingView.getTopOpenView not found", it) }
        runCatching {
            getDragController = launcher.getMethod("getDragController")
            isDragging = getDragController!!.returnType.getMethod("isDragging")
        }.onFailure { ctx.logError("Drag controller not found", it) }

        val dispatch = launcher.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        ctx.module.hook(dispatch).intercept { chain ->
            val activity = chain.thisObject as Activity
            if (replaying) return@intercept chain.proceed()
            val ev = chain.getArg(0) as MotionEvent
            val handled = runCatching { onTouch(activity, ev) { e -> dispatchThrough(activity, e) } }
                .onFailure {
                    ctx.logError("Thumb reach touch failed", it)
                    reset(activity)
                }.getOrNull()
            handled ?: chain.proceed()
        }
    }

    private var replaying = false

    /** Dispatches [e] through the launcher, past this hook. */
    private fun dispatchThrough(activity: Activity, e: MotionEvent): Boolean {
        replaying = true
        try {
            return activity.dispatchTouchEvent(e)
        } finally {
            replaying = false
        }
    }

    /** Returns the dispatch result, or null to let the event through unchanged. */
    private fun onTouch(activity: Activity, ev: MotionEvent, proceed: (MotionEvent) -> Boolean): Boolean? {
        val density = activity.resources.displayMetrics.density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPending()
                if (mode == Mode.ACTIVE) return true
                mode = Mode.IDLE
                val width = activity.window.decorView.width
                val height = activity.window.decorView.height
                if (ev.rawY > height - BOTTOM_EXCLUDE_DP * density || ev.rawY < height * 0.2f) return null
                // The strip reaches in to the last icon column's center.
                val edge = width - EDGE_DP * density
                if (ev.rawX < edge && ev.rawX < (lastColumnX(activity) ?: edge)) return null
                if (!canStart(activity)) return null
                mode = Mode.PENDING
                held = MotionEvent.obtain(ev)
                pendingReplay = replayRunnable(activity, proceed).also { handler.postDelayed(it, HOLD_MS) }
                return true
            }
            else -> Unit
        }
        return when (mode) {
            Mode.IDLE -> null
            Mode.PASS -> {
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) mode = Mode.IDLE
                null
            }
            Mode.PENDING -> {
                val down = held ?: return null.also { mode = Mode.IDLE }
                val dx = ev.rawX - down.rawX
                val dy = ev.rawY - down.rawY
                when {
                    ev.actionMasked == MotionEvent.ACTION_MOVE && -dy > TRIGGER_DP * density && -dy > abs(dx) * 1.2f -> {
                        cancelPending()
                        if (!canStart(activity) || !gather(activity, ev.rawY)) {
                            replay(proceed)
                            return proceed(ev)
                        }
                        mode = Mode.ACTIVE
                        activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE)
                        updatePick(ev)
                        true
                    }
                    ev.actionMasked == MotionEvent.ACTION_MOVE && hypot(dx, dy) <= TRIGGER_DP * density -> true
                    else -> {
                        cancelPending()
                        replay(proceed)
                        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) mode = Mode.IDLE
                        proceed(ev)
                    }
                }
            }
            Mode.ACTIVE -> {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> updatePick(ev)
                    MotionEvent.ACTION_UP -> release(activity, open = true)
                    MotionEvent.ACTION_CANCEL -> release(activity, open = false)
                }
                true
            }
        }
    }

    private fun replayRunnable(activity: Activity, proceed: (MotionEvent) -> Boolean) = Runnable {
        if (mode == Mode.PENDING && !activity.isDestroyed) replay(proceed)
    }

    /** Sends the held down on and lets the rest of the stream through. */
    private fun replay(proceed: (MotionEvent) -> Boolean) {
        val down = held
        held = null
        mode = Mode.PASS
        if (down != null) {
            proceed(down)
            down.recycle()
        }
    }

    private var pendingReplay: Runnable? = null

    private fun cancelPending() {
        pendingReplay?.let(handler::removeCallbacks)
        pendingReplay = null
    }

    private fun canStart(activity: Activity): Boolean {
        val state = getStateManager?.invoke(activity)?.let { getState?.invoke(it) }
        if (normalState != null && state !== normalState) return false
        if (getTopOpenView?.invoke(null, activity) != null) return false
        if (getDragController?.invoke(activity)?.let { isDragging?.invoke(it) } == true) return false
        val workspace = getWorkspace.invoke(activity) ?: return false
        if (isPageInTransition?.invoke(workspace) == true) return false
        return gatherAnim?.isRunning != true
    }

    /** The rightmost icon center on screen, as laid out (no gather transform). */
    private fun lastColumnX(activity: Activity): Float? {
        if (items.isNotEmpty()) return null
        val loc = IntArray(2)
        var x: Float? = null
        for (container in runCatching { containers(activity) }.getOrNull().orEmpty()) {
            for (i in 0 until container.childCount) {
                val v = container.getChildAt(i)
                if (v.visibility != View.VISIBLE || !(bubbleText.isInstance(v) || folderIcon?.isInstance(v) == true)) continue
                v.getLocationOnScreen(loc)
                val cx = loc[0] - v.translationX + v.width / 2f
                if (x == null || cx > x) x = cx
            }
        }
        return x
    }

    private fun containers(activity: Activity): List<ViewGroup> {
        val workspace = getWorkspace.invoke(activity) as ViewGroup
        val page = getPageAt.invoke(workspace, getCurrentPage.invoke(workspace) as Int)
        return listOfNotNull(page, getHotseat.invoke(activity)).mapNotNull { getShortcuts.invoke(it) as? ViewGroup }
    }

    private fun gather(activity: Activity, fingerY: Float): Boolean {
        // Icons still placed after a window landed go back on their slots first (their offset
        // would be taken for their rest position).
        IconHandover.endAll("thumb")
        val list = mutableListOf<Item>()
        val loc = IntArray(2)
        val bounds = Rect()
        val sections = containers(activity) // current page, then the hotseat
        val rows = mutableListOf<List<Item>>() // icons of each container
        for (container in sections) {
            val icons = mutableListOf<Item>()
            for (i in 0 until container.childCount) {
                val v = container.getChildAt(i)
                if (v.visibility != View.VISIBLE) continue
                val isIcon = bubbleText.isInstance(v) || folderIcon?.isInstance(v) == true
                val label = when {
                    bubbleText.isInstance(v) -> v
                    folderIcon?.isInstance(v) == true -> getFolderName?.invoke(v) as? View
                    else -> null
                }
                val labelVis = label?.let { getTextVisibility.invoke(it) as Float } ?: 1f
                val item = Item(v, isIcon, v.translationX, v.translationY, v.scaleX, v.scaleY, v.alpha, label, labelVis,
                    v.pivotX, v.pivotY)
                list += item
                if (!isIcon) continue
                // The icon's own bounds (the view is a whole cell, with room for a label).
                bounds.setEmpty()
                runCatching { v.javaClass.getMethod("getIconBounds", Rect::class.java).invoke(v, bounds) }
                if (bounds.isEmpty) bounds.set(0, 0, v.width, v.height)
                item.size = bounds.width().toFloat()
                item.px = bounds.exactCenterX()
                item.py = bounds.exactCenterY()
                v.getLocationOnScreen(loc) // includes the current translation; take it out
                item.ox = loc[0] - item.tx + item.px
                item.oy = loc[1] - item.ty + item.py
                icons += item
            }
            rows += icons
        }
        val all = rows.flatten()
        if (all.isEmpty()) return false
        val density = activity.resources.displayMetrics.density
        val size = all.map { it.size }.sorted()[all.size / 2] * ICON_SCALE
        val target = size + GAP_DP * density
        pickRadius = target * 0.6f
        // Keep the layout, closing the gaps: scale each axis so neighbouring icons end up GAP apart.
        fun pitch(along: (Item) -> Float, across: (Item) -> Float): Float =
            all.flatMap { a -> all.map { b -> a to b } }
                .filter { (a, b) -> abs(across(a) - across(b)) < size / 2 && along(b) - along(a) > size / 2 }
                .minOfOrNull { (a, b) -> along(b) - along(a) } ?: (size * 1.4f)
        val fx = (target / pitch({ it.ox }, { it.oy })).coerceAtMost(1f)
        val fy = (target / pitch({ it.oy }, { it.ox })).coerceAtMost(1f)
        val ax = all.maxOf { it.ox }
        val ay = all.maxOf { it.oy }
        for (item in all) {
            item.cx = ax + (item.ox - ax) * fx
            item.cy = ay + (item.oy - ay) * fy
        }
        // Centered vertically on the finger where the gesture started, kept between the status bar
        // and the hotseat.
        val half = size / 2
        val top = all.minOf { it.cy } - half
        val bottom = all.maxOf { it.cy } + half
        val decor = activity.window.decorView
        val minTop = (decor.rootWindowInsets?.systemWindowInsetTop ?: 0) + EDGE_MARGIN_DP * density
        var shift = fingerY - (top + bottom) / 2
        // Never below where the lowest row (the hotseat) already is: the search bar sits under it.
        shift = shift.coerceAtMost(0f)
        shift = shift.coerceAtLeast(minTop - top)
        for (item in all) item.cy += shift
        for (item in all) {
            item.dx = item.cx - item.ox
            item.dy = item.cy - item.oy
            item.view.pivotX = item.px
            item.view.pivotY = item.py
        }
        items = list
        picked = null
        unclip(sections)
        for (item in all) item.label?.let { setTextVisibility.invoke(it, false) }
        animateTo(1f, GATHER_MS, null)
        return true
    }

    /** Gathered icons leave their cell layouts' bounds, which clip children. */
    private val clipped = mutableListOf<Triple<ViewGroup, Boolean, Boolean>>()

    private fun unclip(containers: List<ViewGroup>) {
        reclip()
        val seen = HashSet<ViewGroup>()
        for (c in containers) {
            var g: ViewGroup? = c
            while (g != null && seen.add(g)) {
                clipped += Triple(g, g.clipChildren, g.clipToPadding)
                g.clipChildren = false
                g.clipToPadding = false
                g = g.parent as? ViewGroup
            }
        }
    }

    private fun reclip() {
        for ((g, children, padding) in clipped) {
            g.clipChildren = children
            g.clipToPadding = padding
        }
        clipped.clear()
    }

    private fun animateTo(target: Float, duration: Long, end: (() -> Unit)?) {
        gatherAnim?.cancel()
        val from = progress
        gatherAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = android.view.animation.Interpolator { easeOutExpo(it) }
            addUpdateListener {
                progress = from + (target - from) * (it.animatedValue as Float)
                applyAll()
            }
            if (end != null) addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) { if (!cancelled) end() }
            })
            start()
        }
    }

    private fun applyAll() = items.forEach(::apply)

    private fun apply(item: Item) {
        val p = progress
        val v = item.view
        if (!item.icon) {
            v.alpha = item.alpha * (1f - p.coerceIn(0f, 1f))
            return
        }
        v.translationX = item.tx + item.dx * p
        v.translationY = item.ty + item.dy * p
        val base = 1f + (ICON_SCALE - 1f) * p
        val s = base * (1f + (PICK_SCALE - 1f) * item.hl)
        v.scaleX = item.sx * s
        v.scaleY = item.sy * s
    }

    private fun updatePick(ev: MotionEvent) {
        val radius = pickRadius
        val hit = items.asSequence().filter { it.icon }
            .map { it to hypot(it.cx - ev.rawX, it.cy - ev.rawY) }
            .filter { it.second <= radius }
            .minByOrNull { it.second }?.first
        if (hit === picked) return
        picked?.let { highlight(it, 0f) }
        picked = hit
        hit?.let {
            highlight(it, 1f)
            it.view.performHapticFeedback(HapticFeedbackConstants.SEGMENT_TICK)
        }
    }

    private fun highlight(item: Item, target: Float) {
        item.hlAnim?.cancel()
        val from = item.hl
        item.hlAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = android.view.animation.Interpolator { easeOutExpo(it) }
            addUpdateListener {
                item.hl = from + (target - from) * (it.animatedValue as Float)
                apply(item)
            }
            start()
        }
    }

    private fun release(activity: Activity, open: Boolean) {
        mode = Mode.IDLE
        val target = picked?.takeIf { open }
        picked = null
        if (target != null) {
            target.hlAnim?.cancel()
            target.hl = 0f
            apply(target)
            target.view.performClick()
            handler.postDelayed({ restore() }, 250)
        } else {
            items.forEach { it.hlAnim?.cancel(); it.hl = 0f }
            restore()
        }
    }

    private fun restore() {
        val list = items
        if (list.isEmpty()) return
        animateTo(0f, RESTORE_MS) { finish(list) }
    }

    /** Puts every view back exactly as found. */
    private fun finish(list: List<Item>) {
        for (item in list) {
            item.hlAnim?.cancel()
            val v = item.view
            v.translationX = item.tx
            v.translationY = item.ty
            v.scaleX = item.sx
            v.scaleY = item.sy
            v.alpha = item.alpha
            v.pivotX = item.pivotX
            v.pivotY = item.pivotY
            item.label?.let { setTextVisibility.invoke(it, item.labelVisibility >= 0.5f) }
        }
        if (items === list) items = emptyList()
        progress = 0f
        reclip()
    }

    private fun reset(activity: Activity) {
        cancelPending()
        held?.recycle()
        held = null
        mode = Mode.IDLE
        gatherAnim?.cancel()
        finish(items)
    }
}
