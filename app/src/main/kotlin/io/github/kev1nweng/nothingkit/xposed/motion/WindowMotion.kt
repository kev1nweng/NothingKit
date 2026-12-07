package io.github.kev1nweng.nothingkit.xposed.motion

import android.graphics.Matrix
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** A spring's damping ratio and response (s), as Apple specifies them. */
class SpringParams(val damping: Double, val response: Double)

/**
 * iOS SpringBoard moves an app window with three spring groups that settle at their own pace:
 * position (center), scale (size), layout (bounds: here the aspect ratio). Their lag is the
 * window's change of shape on the way.
 */
class WindowParams(val position: SpringParams, val scale: SpringParams, val layout: SpringParams)

/**
 * A window's rect (center, width, aspect ratio) on springs, from a start rect toward a target
 * rect, retargetable mid-flight with its velocity kept, plus iOS 26's genie.
 *
 * iOS warps the window into a mesh whose rows are layout springs with their own response
 * (`SBSwitcherGenieEffectView`: layout response × lerp(1 + m·g, 1 − m·g) from top to bottom, g
 * where the fast side is, −1 top … 1 bottom); position and scale move the mesh as a whole. Here
 * the window is [mid] (all three groups); its top / bottom edges have the window's remaining
 * distance scaled by how much less a layout row with their response factor has left than one
 * without ([plain]): the fast edge runs ahead, never past the window, exact at both ends. SurfaceFlinger's patched stretch shader draws the
 * rows ([genieShape]) inside [rect], the rect enclosing them.
 */
class WindowMotion {
    /**
     * A rect on springs. [layoutOnly]: every spring takes the layout params (an iOS mesh row);
     * else position / scale / layout as the window's. Responses × [factor].
     */
    private class Row(var factor: Double, val layoutOnly: Boolean) {
        val cx = Spring()
        val cy = Spring()
        val w = Spring()
        val ratio = Spring()

        private fun pos(p: WindowParams) = if (layoutOnly) p.layout else p.position
        private fun size(p: WindowParams) = if (layoutOnly) p.layout else p.scale

        fun start(from: RectF, to: RectF, vx: Double, vy: Double, vw: Double, t: Long, p: WindowParams) {
            cx.start(from.centerX().toDouble(), vx, to.centerX().toDouble(), t, pos(p).response * factor, pos(p).damping)
            cy.start(from.centerY().toDouble(), vy, to.centerY().toDouble(), t, pos(p).response * factor, pos(p).damping)
            w.start(from.width().toDouble(), vw, to.width().toDouble(), t, size(p).response * factor, size(p).damping)
            ratio.start(aspect(from), 0.0, aspect(to), t, p.layout.response * factor, p.layout.damping)
        }

        fun retarget(to: RectF, t: Long, p: WindowParams) {
            cx.retarget(to.centerX().toDouble(), t, pos(p).response * factor, pos(p).damping)
            cy.retarget(to.centerY().toDouble(), t, pos(p).response * factor, pos(p).damping)
            w.retarget(to.width().toDouble(), t, size(p).response * factor, size(p).damping)
            ratio.retarget(aspect(to), t, p.layout.response * factor, p.layout.damping)
        }

        fun evaluate(t: Long) {
            cx.evaluate(t)
            cy.evaluate(t)
            w.evaluate(t)
            ratio.evaluate(t)
        }

        val height get() = w.value * ratio.value
        val top get() = cy.value - height / 2.0
        val bottom get() = cy.value + height / 2.0

        fun settled() = cx.isSettled(EPS_PX) && cy.isSettled(EPS_PX) && w.isSettled(EPS_PX) && ratio.isSettled(EPS_RATIO)

        fun snap() {
            cx.snap()
            cy.snap()
            w.snap()
            ratio.snap()
        }
    }

    /** The window as a whole: position, scale and layout springs. */
    private var mid = Row(1.0, false)
    private var plain = Row(1.0, true)
    private var topRow = Row(1.0, true)
    private var bottomRow = Row(1.0, true)

    /** The rect enclosing the genie at the last [evaluate]: what Nothing maps the window onto. */
    val rect = RectF()

    /** The undeformed window at the last [evaluate], for progress. */
    val window = RectF()

    /** The edge rows at the last [evaluate]: centers and widths. */
    private var tCx = 0.0
    private var tW = 0.0
    private var bCx = 0.0
    private var bW = 0.0

    /** Smoothed stretch along the motion (0 = none), and the motion's direction (degrees). */
    private val strain = Spring()
    private var strainAngle = 90f

    /** Current width (undeformed), for progress. */
    val width get() = mid.w.value

    /** Whether the flight heads for the app (its icon-side rows trail on their own springs). */
    private var opening = false

    /** Where the fast rows are, as given to [start] / [setGenie] (−1 top … 1 bottom). */
    var genieG = 0.0
        private set

    /**
     * Starts at [from] with velocities [vx], [vy] (px/s, center) and [vw] (px/s, width) toward
     * [to]; [g] places the fast rows, 0 for none.
     */
    fun start(
        from: RectF, to: RectF, vx: Double, vy: Double, vw: Double, t: Long, params: WindowParams, g: Double,
        opening: Boolean = false,
    ) {
        genieG = g
        this.opening = opening
        mid = Row(1.0, false)
        plain = Row(1.0, true)
        topRow = Row(rowFactor(g, 0.0, opening), true)
        bottomRow = Row(rowFactor(g, 1.0, opening), true)
        for (r in rows()) r.start(from, to, vx, vy, vw, t, params)
        w0 = from.width().toDouble()
        cx0 = from.centerX().toDouble()
        top0 = from.top.toDouble()
        winCx0 = from.centerX().toDouble()
        winCy0 = from.centerY().toDouble()
        winW0 = from.width().toDouble()
        val tf = trailFactor()
        trailW.start(w0, vw, to.width().toDouble(), t, params.scale.response * tf, params.scale.damping)
        trailCx.start(cx0, vx, to.centerX().toDouble(), t, params.position.response * tf, params.position.damping)
        strain.start(0.0, 0.0, 0.0, t, STRAIN_RESPONSE, 1.0)
        rect.set(from)
        window.set(from)
        tCx = from.centerX().toDouble()
        bCx = tCx
        tW = from.width().toDouble()
        bW = tW
    }

    /** Heads for [to] from the current state, velocity kept. */
    fun retarget(to: RectF, t: Long, params: WindowParams) {
        for (r in rows()) r.retarget(to, t, params)
        val tf = trailFactor()
        trailW.retarget(to.width().toDouble(), t, params.scale.response * tf, params.scale.damping)
        trailCx.retarget(to.centerX().toDouble(), t, params.position.response * tf, params.position.damping)
    }

    /** Moves the fast rows to [g] (a turnaround) while heading for [to], every row kept where it is. */
    fun setGenie(g: Double, to: RectF, t: Long, params: WindowParams, opening: Boolean) {
        genieG = g
        this.opening = opening
        topRow.factor = rowFactor(g, 0.0, opening)
        bottomRow.factor = rowFactor(g, 1.0, opening)
        // The trailing row turns around from the row on that side as last drawn, at its speed:
        // starting it from the window's width snapped the genie to a rectangle.
        val bottomTrails = bottomRow.factor >= topRow.factor
        val rw = if (bottomTrails) bW else tW
        val rcx = if (bottomTrails) bCx else tCx
        val rvw = if (bottomTrails) bWv else tWv
        val rvx = if (bottomTrails) bCxv else tCxv
        w0 = rw
        cx0 = rcx
        top0 = rect.top.toDouble()
        winCx0 = mid.cx.value
        winCy0 = mid.cy.value
        winW0 = mid.w.value
        trailW.start(rw, rvw, mid.w.target, t, params.scale.response, params.scale.damping)
        trailCx.start(rcx, rvx, mid.cx.target, t, params.position.response, params.position.damping)
        retarget(to, t, params)
    }

    fun evaluate(t: Long) {
        for (r in rows()) r.evaluate(t)
        trailW.evaluate(t)
        trailCx.evaluate(t)
        val pTW = tW
        val pBW = bW
        val pTCx = tCx
        val pBCx = bCx
        update()
        val dt = (t - lastEval) / 1e9
        if (lastEval != 0L && dt > 1e-4) {
            tWv = (tW - pTW) / dt
            bWv = (bW - pBW) / dt
            tCxv = (tCx - pTCx) / dt
            bCxv = (bCx - pBCx) / dt
        }
        lastEval = t
        // Stretch along the center's motion, by its speed; its own spring keeps it from jumping
        // when the velocity does (a release, a turnaround).
        val vx = mid.cx.velocity
        val vy = mid.cy.velocity
        val speed = hypot(vx, vy)
        if (speed > 50.0) strainAngle = Math.toDegrees(atan2(vy, vx)).toFloat()
        strain.retarget(STRAIN_MAX * (speed / STRAIN_SPEED).coerceAtMost(1.0), t)
        strain.evaluate(t)
    }

    /**
     * The drawn shape is scaled by this about the window's center after each evaluation (M5: a
     * closing window's size is its slot's at the home screen's scale now, derived each frame
     * rather than a target the springs chase). 1 = none.
     */
    var sizeFactor = 1.0

    private fun update() {
        updateShape()
        val k = sizeFactor
        if (k == 1.0) return
        val cx = window.centerX().toDouble()
        val cy = window.centerY().toDouble()
        fun sx(v: Float) = (cx + (v - cx) * k).toFloat()
        fun sy(v: Float) = (cy + (v - cy) * k).toFloat()
        window.set(sx(window.left), sy(window.top), sx(window.right), sy(window.bottom))
        rect.set(sx(rect.left), sy(rect.top), sx(rect.right), sy(rect.bottom))
        tCx = cx + (tCx - cx) * k
        bCx = cx + (bCx - cx) * k
        tW *= k
        bW *= k
    }

    private fun updateShape() {
        val halfW = (mid.w.value / 2.0).toFloat()
        val halfH = (mid.height / 2.0).toFloat()
        val cx = mid.cx.value.toFloat()
        val cy = mid.cy.value.toFloat()
        window.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        if (!opening) {
            updateClosing()
            return
        }
        // Each edge covers the window's remaining distance scaled by how much less its fast row
        // has left than the plain one: never past the window, exact at both ends.
        val cxT = mid.cx.target
        val wT = mid.w.target
        val topT = mid.cy.target - wT * mid.ratio.target / 2.0
        val bottomT = mid.cy.target + wT * mid.ratio.target / 2.0
        // A trailing row's width and center stay between where the flight (or its turnaround)
        // started and the target: scaled past the window's own lag, the near row narrowed below
        // the icon, to a point.
        // A trailing row (opening, the icon's side) widens on its own slower spring, as iOS's
        // does (measured: ω ≈ 14 from the icon's width), not by a multiple of the window's lag.
        tCx = between(rowValue(topRow, trailCx, mid.cx.value, topRow.cx.value, plain.cx.value, cxT), cx0, cxT)
        tW = between(rowValue(topRow, trailW, mid.w.value, topRow.w.value, plain.w.value, wT), w0, wT).coerceAtLeast(1.0)
        bCx = between(rowValue(bottomRow, trailCx, mid.cx.value, bottomRow.cx.value, plain.cx.value, cxT), cx0, cxT)
        bW = between(rowValue(bottomRow, trailW, mid.w.value, bottomRow.w.value, plain.w.value, wT), w0, wT).coerceAtLeast(1.0)
        // The content hangs from the top edge: trailing (an icon in the upper half), it keeps the
        // window's own pace (lagging further, the whole app sat low, then slid up); the genie is
        // its narrow, slower row.
        var gt = lead(window.top.toDouble(), topRow.top, plain.top, topT, if (topRow.factor > 1.0) 1.0 else SLOW_CAP).toFloat()
        var gb = lead(window.bottom.toDouble(), bottomRow.bottom, plain.bottom, bottomT).toFloat()
        // Never backing away from its target either (the bottom edge may: iOS's first rises with
        // the window).
        if (topRow.factor > 1.0) gt = between(gt.toDouble(), top0, topT).toFloat()
        // An underdamped landing: the rows are held between the start and the target, which
        // pinned the shape to the target and threw the window's overshoot away. What the
        // window's center and width are past their targets moves and sizes the whole shape (0
        // until they cross, so it starts from nothing; the window's own top / bottom aren't
        // used: the layout spring takes them past the target's mid-flight).
        val dx = past(mid.cx.value, winCx0, cxT)
        val dy = past(mid.cy.value, winCy0, mid.cy.target)
        val dw = past(mid.w.value, winW0, wT)
        val dh = dw * mid.ratio.target / 2.0
        tCx += dx
        bCx += dx
        tW += dw
        bW += dw
        gt = (gt + dy - dh).toFloat()
        gb = (gb + dy + dh).toFloat()
        if (gb < gt + 1f) {
            val c = (gt + gb) / 2f
            gt = c - 0.5f
            gb = c + 0.5f
        }
        rect.set(
            minOf(tCx - tW / 2.0, bCx - bW / 2.0).toFloat(), gt,
            maxOf(tCx + tW / 2.0, bCx + bW / 2.0).toFloat(), gb,
        )
    }

    /**
     * Closing: each edge is the window's plus how far its row is ahead of the plain row ([ahead]).
     * Scaling the window's remaining distance by the rows' remaining ratio ([lead]) diverged at
     * the landing: two springs' remainders decay at different rates, so their ratio runs off to 0
     * (fast) or the cap (slow) just as the window arrives, and even an icon near the middle (rows
     * ±8% apart) landed as a flat oval (234 px window, 150 px shape) before popping round. The
     * rows' difference instead peaks mid-flight and is gone when they land, and the window's own
     * overshoot passes through unchanged.
     */
    private fun updateClosing() {
        val cxT = mid.cx.target
        val wT = mid.w.target
        val topT = mid.cy.target - wT * mid.ratio.target / 2.0
        val bottomT = mid.cy.target + wT * mid.ratio.target / 2.0
        tCx = ahead(mid.cx.value, topRow.cx.value, plain.cx.value, cxT)
        bCx = ahead(mid.cx.value, bottomRow.cx.value, plain.cx.value, cxT)
        tW = ahead(mid.w.value, topRow.w.value, plain.w.value, wT).coerceAtLeast(1.0)
        bW = ahead(mid.w.value, bottomRow.w.value, plain.w.value, wT).coerceAtLeast(1.0)
        var gt = ahead(window.top.toDouble(), topRow.top, plain.top, topT).toFloat()
        var gb = ahead(window.bottom.toDouble(), bottomRow.bottom, plain.bottom, bottomT).toFloat()
        if (gb < gt + 1f) {
            val c = (gt + gb) / 2f
            gt = c - 0.5f
            gb = c + 0.5f
        }
        rect.set(
            minOf(tCx - tW / 2.0, bCx - bW / 2.0).toFloat(), gt,
            maxOf(tCx + tW / 2.0, bCx + bW / 2.0).toFloat(), gb,
        )
    }

    /** [window] moved by how far [row] is ahead of [plain], never across [target] before the window. */
    private fun ahead(window: Double, row: Double, plain: Double, target: Double): Double {
        val v = window + (row - plain)
        val windowSide = window - target
        return if (windowSide != 0.0 && (v - target) * windowSide < 0.0) target else v
    }

    private fun rowValue(row: Row, trail: Spring, window: Double, fast: Double, plain: Double, target: Double) =
        if (row.factor > 1.0 && opening) trail.value else lead(window, fast, plain, target)

    /**
     * The trailing row's width and center: the window's scale / position springs, slower by
     * [trailFactor] (iOS: ≈ 0.43 s against the window's 0.295 s for a dock icon).
     */
    private val trailW = Spring()
    private val trailCx = Spring()

    private fun trailFactor(): Double {
        val f = maxOf(topRow.factor, bottomRow.factor)
        return if (f > 1.0) 1.0 + TRAIL_SIZE * (f - 1.0) / OPEN_SLOW else 1.0
    }

    private fun between(v: Double, a: Double, b: Double) = v.coerceIn(minOf(a, b), maxOf(a, b))

    /** How far [v] is past [target], coming from [start]'s side (0 before it gets there). */
    private fun past(v: Double, start: Double, target: Double) =
        if ((v - target) * (start - target) < 0.0) v - target else 0.0

    /** The window's center and width at the flight's start (or its last turnaround). */
    private var winCx0 = 0.0
    private var winCy0 = 0.0
    private var winW0 = 0.0

    /** The edge rows' speeds (px/s) over the last [evaluate], for a turnaround. */
    private var tWv = 0.0
    private var bWv = 0.0
    private var tCxv = 0.0
    private var bCxv = 0.0
    private var lastEval = 0L

    /** The window's width and center when the flight (or its last turnaround) started. */
    private var w0 = 0.0
    private var top0 = 0.0
    private var cx0 = 0.0

    /** [window]'s value scaled toward [target] by the fast row's remaining share of the plain row's. */
    private fun lead(window: Double, fast: Double, plain: Double, target: Double, cap: Double = SLOW_CAP): Double {
        val rest = plain - target
        val share = if (abs(rest) < 1e-6) 0.0 else ((fast - target) / rest).coerceIn(0.0, cap)
        return target + (window - target) * share
    }

    /**
     * The rows as the patched stretch shader takes them, as of the last [evaluate]: the top and
     * bottom rows' width and center offset as fractions of [rect]'s width, into [out]:
     * `[wTop, cxTop, wBottom, cxBottom]`.
     */
    fun genieShape(out: FloatArray) {
        val ew = rect.width().toDouble()
        if (ew < 1.0) {
            out[0] = 1f; out[1] = 0f; out[2] = 1f; out[3] = 0f
            return
        }
        val ecx = rect.centerX().toDouble()
        out[0] = (tW / ew).toFloat()
        out[1] = ((tCx - ecx) / ew).toFloat()
        out[2] = (bW / ew).toFloat()
        out[3] = ((bCx - ecx) / ew).toFloat()
    }

    /**
     * Affine-only stand-in (no patched SurfaceFlinger): a stretch along the motion, area kept,
     * into [out]. Unused while the hook keeps it off.
     */
    fun deformation(out: Matrix): Boolean {
        val e = strain.value.toFloat()
        if (abs(e) < 1e-3f) return false
        val cx = window.centerX()
        val cy = window.centerY()
        out.setRotate(-strainAngle, cx, cy)
        out.postScale(1f + e, 1f / (1f + e), cx, cy)
        out.postRotate(strainAngle, cx, cy)
        return true
    }

    /**
     * At rest, or (as last [evaluate]d) the window and every genie edge within [NEAR_PX] of the
     * target rect: a spring can otherwise creep the last few px for half a second, holding back
     * Nothing's end (and with it the shell's finish and the launcher's touch lock).
     */
    fun isSettled(): Boolean {
        if (rows().all { it.settled() }) return true
        val tw = mid.w.target * sizeFactor
        val th = tw * mid.ratio.target
        val l = mid.cx.target - tw / 2.0
        val t = mid.cy.target - th / 2.0
        val r = l + tw
        val b = t + th
        fun near(f: RectF) = abs(f.left - l) < NEAR_PX && abs(f.right - r) < NEAR_PX &&
            abs(f.top - t) < NEAR_PX && abs(f.bottom - b) < NEAR_PX
        return near(rect) && near(window)
    }

    /** Puts every spring at rest on its target, [rect] on the target rect, no deformation. */
    fun snap() {
        for (r in rows()) r.snap()
        update()
        strain.snap()
    }

    private fun rows() = arrayOf(mid, plain, topRow, bottomRow)

    companion object {
        private const val EPS_PX = 0.5
        private const val EPS_RATIO = 2e-3
        private const val NEAR_PX = 1.0

        /** Stretch at [STRAIN_SPEED] px/s or faster: 8% longer along the motion, 7% narrower. */
        private const val STRAIN_MAX = 0.08
        private const val STRAIN_SPEED = 6000.0
        private const val STRAIN_RESPONSE = 0.15

        /**
         * How much faster the fast edge's layout springs are (× (1 − this) at full g). iOS also
         * slows the far side (× 1.5): its edge then kept the window tall after the rest had
         * landed, and the floating icon, drawn into that rect, crossfaded as a tall oval. Here the
         * far side keeps the window's pace, so the genie is gone exactly when the window lands.
         */
        private const val GENIE_STRENGTH = 0.6

        private fun aspect(r: RectF) = if (r.width() > 0f) (r.height() / r.width()).toDouble() else 1.0

        /**
         * Opening, the edge near the icon trails: its layout row × up to 1 + [OPEN_SLOW] (at
         * |g| = 1), its remaining distance at most [SLOW_CAP] × the window's. Fitted to iOS 26
         * (a dock icon, 60 fps capture): the far edge keeps the window's pace, the near one
         * first rises with the window's center, then lands last.
         */
        private const val OPEN_SLOW = 1.6
        private const val SLOW_CAP = 3.0

        /** The trailing row's width / center response × (1 + this × |g|). */
        private const val TRAIL_SIZE = 0.55

        /**
         * Response factor of the edge row at [u] (0 top, 1 bottom). Closing: < 1 on the fast
         * side only; opening: > 1 on the icon's side only.
         */
        private fun rowFactor(g: Double, u: Double, opening: Boolean): Double {
            if (opening) return 1.0 + OPEN_SLOW * maxOf(0.0, g * (1.0 - 2.0 * u))
            return (1.0 + GENIE_STRENGTH * g - 2.0 * GENIE_STRENGTH * g * u).coerceIn(0.25, 1.0)
        }

        /**
         * iOS's genie position of [icon] along [window] (phone: vertical only):
         * 2·(iconY − top)/height − 1, clamped to ±1, negatives scaled by 0.75.
         */
        fun genie(icon: RectF, window: RectF): Double {
            if (window.height() <= 0f) return 0.0
            val g = (2.0 * (icon.centerY() - window.top) / window.height() - 1.0).coerceIn(-1.0, 1.0)
            return if (g < 0) g * 0.75 else g
        }

        fun lerp(a: Double, b: Double, f: Double) = a + (b - a) * f.coerceIn(0.0, 1.0)
    }
}
