package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Matrix
import android.graphics.RectF
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import io.github.kev1nweng.nothingkit.director.HostFollow
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Every recents card's drawn rect kept continuous, whoever moved it (docs/recents-continuity.md
 * §3.2 P1, invariant I1).
 *
 * [CardsPose] guards four RecentsView properties against their writers; the host also moves cards
 * by everything else: an animator `end()`ed or `skipToEnd()`ed when a new touch comes (the reflow
 * after a dismiss jumped a card 646 px in one frame), a state set outright, the scroll set to a
 * page, cards rebound to other views. So this looks at the result instead: before each frame is
 * drawn (animations and layout done), each card's rect in window px, as the host placed it, is the
 * ledger, followed per task id (not per view: a reloaded list rebinds tasks to other views) on four
 * [HostFollow]s (centre x / y, width, height). A frame step off the card's own motion by more than
 * [JUMP_DP] is absorbed, position and speed kept, and eased onto the host's rect on a critically
 * damped spring (0.15 s). What is shown is put on the card as its RenderNode's animation matrix
 * (`View.setAnimationMatrix`, which the host never sets on task views and `getMatrix` leaves out:
 * the host reads, lays out and hit-tests its own placement).
 *
 * Not followed: a card shown as the live tile (the app's window draws it, placed by the host's
 * `TaskViewSimulator`; moving the card alone would part the two), and steps the finger makes:
 * while RecentsView handles a touch, the part of a step its scroll explains passes as is.
 * Trace flag `P` turns it off.
 */
internal object CardsContinuity {
    private const val JUMP_DP = 16.0
    /** A window drawn at most this long ago is what a masked card takes over from. */
    private const val HAND_NS = 60_000_000L
    /** A card unseen this long is forgotten (a frame or two off screen keeps its follower). */
    private const val FORGET_NS = 150_000_000L

    private class Card(jump: Double) {
        val cx = HostFollow("card cx", jump)
        val cy = HostFollow("card cy", jump)
        val w = HostFollow("card w", jump)
        val h = HostFollow("card h", jump)
        val all get() = arrayOf(cx, cy, w, h)
        var seen = 0L
        /** Followed behind its window (a masked task); [handed]: the frame the window was hidden and the card shown. */
        var masked = false
        var handed = -1L
        /** The last shown rect's horizontal extent in window px (on screen or not). */
        var left = Float.NaN
        var right = Float.NaN
    }

    private val cards = HashMap<Int, Card>()
    private var taskViewClass: Class<*>? = null
    private var taskIds: Method? = null
    private var handlingTouch: Method? = null
    private var contentAlpha: android.util.FloatProperty<Any>? = null
    private var lastFrameTime: Field? = null
    private var bypass = false
    private var released = false
    private var lastScroll = Int.MIN_VALUE
    private val listened = java.util.WeakHashMap<View, Boolean>()

    fun install(ctx: HookContext) {
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        val tv = ctx.findClass("com.android.quickstep.views.TaskView")
        taskViewClass = tv
        taskIds = tv.getMethod("getTaskIds")
        LiveCard.install(ctx)
        handlingTouch = ctx.findClass("com.android.launcher3.PagedView").getMethod("isHandlingTouch")
        @Suppress("UNCHECKED_CAST")
        contentAlpha = rv.getField("CONTENT_ALPHA").get(null) as android.util.FloatProperty<Any>
        lastFrameTime = runCatching {
            Choreographer::class.java.getDeclaredField("mLastFrameTimeNanos").apply { isAccessible = true }
        }.getOrNull()
        bypass = LauncherTrace.has('P')
        runCatching {
            val tvs = ctx.findClass("com.android.quickstep.util.TaskViewSimulator")
            val own = tvs.getDeclaredField("mMatrix").apply { isAccessible = true }
            val taskRect = tvs.getDeclaredField("mTaskRect").apply { isAccessible = true }
            val inverse = tvs.getDeclaredField("mInversePositionMatrix").apply { isAccessible = true }
            val crop = RectF()
            ctx.hookMethod(tvs, "applyWindowToHomeRotation", Matrix::class.java) { chain ->
                val r = chain.proceed()
                val m = chain.getArg(0) as Matrix
                // Only its own matrix, in `apply` (the swipe's landing and PiP pass theirs).
                if (CardsPose.launchHeld() && m === own.get(chain.thisObject)) runCatching {
                    val tr = taskRect.get(chain.thisObject) as android.graphics.Rect
                    crop.set(0f, 0f, tr.width().toFloat(), tr.height().toFloat())
                    (inverse.get(chain.thisObject) as Matrix).mapRect(crop)
                    correctWindow(m, crop)
                }.onFailure { LauncherHealth.violation("cards continuity window", it) }
                r
            }
        }.onFailure { ctx.logError("Recents launch: the window keeps the host's place (a card carrying an offset parts from it)", it) }
        ctx.hookMethod(rv, "onAttachedToWindow") { chain ->
            val r = chain.proceed()
            val view = chain.thisObject as View
            if (listened.put(view, true) == null) {
                view.viewTreeObserver.addOnPreDrawListener(ViewTreeObserver.OnPreDrawListener {
                    runCatching { step(view) }.onFailure {
                        LauncherHealth.violation("cards continuity", it)
                        runCatching { clear(view) }
                    }
                    true
                })
            }
            r
        }
    }

    /** §8.3: the host's placement from now on. */
    fun release() {
        released = true
        for (v in listened.keys) runCatching { clear(v) }
    }

    private fun frameTime(): Long = runCatching { lastFrameTime?.getLong(Choreographer.getInstance()) }.getOrNull()
        ?.takeIf { it > 0 } ?: System.nanoTime()

    /**
     * A launch from recents ([CardsPose.launchHeld]) of the card [view] is in: its window grows out
     * of the card's rect as the host places it (`TaskViewSimulator`), so a card still carrying an
     * absorbed offset (the release of a swipe into recents moved it 380 px at once) and its window
     * would part: a doubled card, and cleared at the launch, a card jumping onto its window. The
     * offset instead runs out on the card as before (the host's launch steps pass as they are) and
     * the same correction goes on the window ([correctWindow]).
     */
    fun launchStarts(view: View?) {
        var v: View? = view
        while (v != null && taskViewClass?.isInstance(v) != true) v = v.parent as? View
        launchTask = (v?.let { taskIds?.invoke(it) as? IntArray })?.firstOrNull() ?: -1
        launchFirstFrame = true
    }

    /**
     * The frame the launch was composed in: [CardsPose] has just shown the host's pose, and that
     * step is absorbed like any other; from the next frame the launch's own steps pass.
     */
    private var launchFirstFrame = false

    private var launchTask = -1
    private val winRect = RectF()
    private val winShown = RectF()
    private val winFix = Matrix()

    /**
     * Puts the launching card's offset, as of this frame, on its window's matrix [m] (layer →
     * window px), whose task-sized crop [crop] (layer px) is drawn at the host's card rect: the
     * window is moved and sized from there exactly as the card is.
     */
    private fun correctWindow(m: Matrix, crop: RectF) {
        if (!CardsPose.launchHeld()) return
        val f = cards[launchTask] ?: return
        val t = frameTime()
        val dx = f.cx.shown(t) - f.cx.host
        val dy = f.cy.shown(t) - f.cy.host
        val dw = f.w.shown(t) - f.w.host
        val dh = f.h.shown(t) - f.h.host
        if (listOf(dx, dy, dw, dh).any { it.isNaN() } || listOf(dx, dy, dw, dh).all { kotlin.math.abs(it) < 0.25 }) return
        m.mapRect(winRect, crop)
        val cx = winRect.centerX() + dx
        val cy = winRect.centerY() + dy
        val w = (winRect.width() + dw).coerceAtLeast(1.0)
        val h = (winRect.height() + dh).coerceAtLeast(1.0)
        winShown.set((cx - w / 2).toFloat(), (cy - h / 2).toFloat(), (cx + w / 2).toFloat(), (cy + h / 2).toFloat())
        winFix.setRectToRect(winRect, winShown, Matrix.ScaleToFit.FILL)
        m.postConcat(winFix)
    }

    private fun engaged(rv: View): Boolean = !bypass && !released && DirectorDrive.isOn() && rv.isAttachedToWindow &&
        rv.isShown && rv.alpha > 0f && (runCatching { contentAlpha?.get(rv) as Float }.getOrNull() ?: 1f) > 0f

    private fun clear(rv: View) {
        cards.clear()
        lastScroll = Int.MIN_VALUE
        val group = rv as ViewGroup
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (c.animationMatrix != null) c.animationMatrix = null
        }
    }

    private val w = Matrix()
    private val q = Matrix()
    private val qInv = Matrix()
    private val c = Matrix()
    private val a = Matrix()
    private val tmp = Matrix()
    private val host = RectF()
    private val shown = RectF()

    /** [v]'s local px → window px (the host's transforms; animation matrices left out). */
    private fun toWindow(v: View, out: Matrix) {
        val chain = ArrayList<View>()
        var cur: View? = v
        while (cur != null) {
            chain.add(cur)
            cur = cur.parent as? View
        }
        out.reset()
        for (i in chain.indices.reversed()) {
            val view = chain[i]
            val parent = view.parent as? View
            if (parent != null) out.preTranslate(-parent.scrollX.toFloat(), -parent.scrollY.toFloat())
            out.preTranslate(view.left.toFloat(), view.top.toFloat())
            if (!view.matrix.isIdentity) out.preConcat(view.matrix)
        }
    }

    private fun step(rv: View) {
        if (!engaged(rv)) {
            if (cards.isNotEmpty() || lastScroll != Int.MIN_VALUE) clear(rv)
            return
        }
        val t = frameTime()
        val density = rv.resources.displayMetrics.density.toDouble()
        val jump = JUMP_DP * density
        // The scroll's share of a step, in window px (RecentsView's own scale applied).
        toWindow(rv, w)
        val launching = CardsPose.launchHeld() && !launchFirstFrame
        launchFirstFrame = false
        val touching = runCatching { handlingTouch?.invoke(rv) as Boolean }.getOrDefault(false)
        val pts = floatArrayOf(0f, 0f, 1f, 0f)
        w.mapPoints(pts)
        val scrollShift = if (lastScroll == Int.MIN_VALUE) 0.0 else -(rv.scrollX - lastScroll) * (pts[2] - pts[0]).toDouble()
        lastScroll = rv.scrollX
        var active = false
        val group = rv as ViewGroup
        val screen = rv.rootView.width
        // With the app's window in the scene (a live tile), the cards move with it as the host
        // places both: absorbing there would part them (the scroll set at a quick switch's start,
        // the list laid out as a swipe enters overview). Offsets still held run out.
        var live = false
        for (i in 0 until group.childCount) {
            val card = group.getChildAt(i)
            if (taskViewClass?.isInstance(card) == true && card.width > 0 && LiveCard.isLive(card)) live = true
        }
        for (i in 0 until group.childCount) {
            val card = group.getChildAt(i)
            if (taskViewClass?.isInstance(card) != true) continue
            val id = (taskIds?.invoke(card) as? IntArray)?.firstOrNull() ?: -1
            // Hidden behind its window until the release, which shows it where the host puts it, up to
            // 150 px from the window: followed all along, so that step is absorbed.
            val masked = live && LiveCard.isMasked(card)
            if (id < 0 || !masked && LiveCard.isLive(card) || card.width == 0) {
                if (card.animationMatrix != null) card.animationMatrix = null
                if (id >= 0) cards.remove(id)
                continue
            }
            // q: the card's parent-offset space (where the animation matrix applies) → window.
            q.set(w)
            q.preTranslate(-rv.scrollX.toFloat(), -rv.scrollY.toFloat())
            q.preTranslate(card.left.toFloat(), card.top.toFloat())
            tmp.set(q)
            if (!card.matrix.isIdentity) tmp.preConcat(card.matrix)
            host.set(0f, 0f, card.width.toFloat(), card.height.toFloat())
            tmp.mapRect(host)
            val f = cards.getOrPut(id) { Card(jump) }
            f.seen = t
            // Off screen before and now: nothing seen moved, nothing to carry into view later.
            val wasOff = f.left.isNaN() || f.right <= 0f || f.left >= screen
            if (wasOff && (host.right <= 0f || host.left >= screen)) f.all.forEach { it.reset(Double.NaN, t) }
            val hx = host.centerX().toDouble()
            // A step the finger's scroll explains passes as an animator's frame.
            val xWriter = if (live || launching || touching && !f.cx.host.isNaN() && kotlin.math.abs(hx - f.cx.host - scrollShift) <= jump)
                HostFollow.Writer.ANIMATOR else HostFollow.Writer.OTHER
            val other = if (live || launching) HostFollow.Writer.ANIMATOR else HostFollow.Writer.OTHER
            val before = f.all.sumOf { it.absorbed }
            var sx = f.cx.write(hx, t, xWriter)
            var sy = f.cy.write(host.centerY().toDouble(), t, other)
            var sw = f.w.write(host.width().toDouble(), t, other)
            var sh = f.h.write(host.height().toDouble(), t, other)
            if (f.masked && !masked) f.handed = t
            f.masked = masked
            if (f.handed == t) WindowVelocity.lastRect(t, HAND_NS)?.let { r ->
                // The window it takes over from, where it was last drawn (the drag's spring and
                // the host's own scroll offset put it up to 40 px from the hidden card).
                f.cx.showFrom((r[0] + r[2]) / 2.0, t)
                f.cy.showFrom((r[1] + r[3]) / 2.0, t)
                f.w.showFrom((r[2] - r[0]).toDouble(), t)
                f.h.showFrom((r[3] - r[1]).toDouble(), t)
                sx = f.cx.shown(t); sy = f.cy.shown(t); sw = f.w.shown(t); sh = f.h.shown(t)
                LauncherTrace.write("M card $id takes over from its window at ${r.joinToString(",") { "%.0f".format(it) }}")
            }
            f.left = (sx - sw / 2).toFloat()
            f.right = (sx + sw / 2).toFloat()
            if (f.all.sumOf { it.absorbed } != before) {
                LauncherTrace.write("M card $id jump absorbed: rect ${host.toShortString()} shown ${"%.0f,%.0f %.0fx%.0f".format(sx, sy, sw, sh)}")
            }
            val off = kotlin.math.abs(sx - hx) > 0.25 || kotlin.math.abs(sy - host.centerY()) > 0.25 ||
                kotlin.math.abs(sw - host.width()) > 0.25 || kotlin.math.abs(sh - host.height()) > 0.25
            if (!off || masked) {
                if (card.animationMatrix != null) card.animationMatrix = null
                continue
            }
            active = true
            shown.set((sx - sw / 2).toFloat(), (sy - sh / 2).toFloat(), (sx + sw / 2).toFloat(), (sy + sh / 2).toFloat())
            c.setRectToRect(host, shown, Matrix.ScaleToFit.FILL)
            // A = q⁻¹ · c · q: the window-space correction in the card's own space.
            if (!q.invert(qInv)) continue
            tmp.setConcat(c, q)
            a.setConcat(qInv, tmp)
            card.animationMatrix = a
        }
        if (cards.isNotEmpty()) cards.values.removeAll { t - it.seen > FORGET_NS }
        if (active) rv.postInvalidateOnAnimation()
    }
}
