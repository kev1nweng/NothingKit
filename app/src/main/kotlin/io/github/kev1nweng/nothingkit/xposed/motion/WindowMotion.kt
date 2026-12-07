package io.github.kev1nweng.nothingkit.xposed.motion

import android.graphics.Matrix
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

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
 * rect, retargetable mid-flight with its velocity kept, plus iOS's genie.
 *
 * The genie is a mesh of [ROWS] rows, each a whole window on the three spring groups with its
 * responses × f(v) = lerp(1 + m·g, 1 − m·g, e(v)) (v 0 top … 1 bottom, e = √v for g ≥ 0, else
 * 1 − √(1 − v); g where the slow side is, see [genie]); row v of the shape is row v of its own
 * window. Fitted to iOS 27 (simulator capture of six icon slots, closes at two speeds, edges of
 * the mask per frame; docs/motion-research/19): opening, every spring of a row takes the factor
 * ([M_OPEN]): the icon's rows trail, so the icon-side edge first follows the window's center away
 * from its target; closing, only the horizontal ones do ([M_CLOSE]): the icon's rows narrow and
 * close in sideways sooner while the top / bottom edges keep the window's own motion (a release
 * carries on upward before landing). Every row is closed form, so any time, retarget or
 * turnaround is exact, and every row lands on the target with the window.
 *
 * SurfaceFlinger's patched stretch shader draws two end rows blended by √u or 1 − √(1 − u)
 * ([genieShape], [genieSign]): both are least-squared onto the mesh every [evaluate], with
 * whichever blend fits better, inside [rect], the rect enclosing them.
 */
class WindowMotion {
    /** A window on springs whose responses are × [fx] across (center x, width) and × [fy] along. */
    private class Row(var fx: Double, var fy: Double) {
        val cx = Spring()
        val w = Spring()
        val cy = Spring()

        /** The width its height is taken from: [w] on the vertical factor. */
        val wy = Spring()
        val ratio = Spring()

        fun start(from: RectF, to: RectF, vx: Double, vy: Double, vw: Double, t: Long, p: WindowParams) {
            cx.start(from.centerX().toDouble(), vx, to.centerX().toDouble(), t, p.position.response * fx, p.position.damping)
            w.start(from.width().toDouble(), vw, to.width().toDouble(), t, p.scale.response * fx, p.scale.damping)
            cy.start(from.centerY().toDouble(), vy, to.centerY().toDouble(), t, p.position.response * fy, p.position.damping)
            wy.start(from.width().toDouble(), vw, to.width().toDouble(), t, p.scale.response * fy, p.scale.damping)
            ratio.start(aspect(from), 0.0, aspect(to), t, p.layout.response * fy, p.layout.damping)
        }

        fun retarget(to: RectF, t: Long, p: WindowParams) {
            cx.retarget(to.centerX().toDouble(), t, p.position.response * fx, p.position.damping)
            w.retarget(to.width().toDouble(), t, p.scale.response * fx, p.scale.damping)
            cy.retarget(to.centerY().toDouble(), t, p.position.response * fy, p.position.damping)
            wy.retarget(to.width().toDouble(), t, p.scale.response * fy, p.scale.damping)
            ratio.retarget(aspect(to), t, p.layout.response * fy, p.layout.damping)
        }

        fun evaluate(t: Long) {
            cx.evaluate(t)
            w.evaluate(t)
            cy.evaluate(t)
            wy.evaluate(t)
            ratio.evaluate(t)
        }

        val height get() = wy.value * ratio.value

        fun settled() = cx.isSettled(EPS_PX) && w.isSettled(EPS_PX) && cy.isSettled(EPS_PX) &&
            wy.isSettled(EPS_PX) && ratio.isSettled(EPS_RATIO)

        fun snap() {
            cx.snap()
            w.snap()
            cy.snap()
            wy.snap()
            ratio.snap()
        }

        fun copy(): Row = Row(fx, fy).also {
            it.cx.set(cx)
            it.w.set(w)
            it.cy.set(cy)
            it.wy.set(wy)
            it.ratio.set(ratio)
        }
    }

    /** Bumped by every change of course ([start], [retarget], [setGenie], [snap]): a copy older than this is stale. */
    var version = 0
        private set

    /** The window as a whole (no factor): [window], [width], progress. */
    private var mid = Row(1.0, 1.0)

    /** The mesh, top to bottom. */
    private var rows = Array(ROWS) { Row(1.0, 1.0) }

    /** The rect enclosing the genie at the last [evaluate]: what Nothing maps the window onto. */
    val rect = RectF()

    /** The undeformed window at the last [evaluate], for progress. */
    val window = RectF()

    /** The shader's end rows at the last [evaluate]: centers and widths. */
    private var tCx = 0.0
    private var tW = 0.0
    private var bCx = 0.0
    private var bW = 0.0

    /** The shader's row blend at the last [evaluate]: 1 = √u, −1 = 1 − √(1 − u). */
    var genieSign = 1f
        private set

    /** Smoothed stretch along the motion (0 = none), and the motion's direction (degrees). */
    private val strain = Spring()
    private var strainAngle = 90f

    /** Current width (undeformed), for progress. */
    val width get() = mid.w.value

    /** Where the slow rows are, as given to [start] / [setGenie] (−1 top … 1 bottom). */
    var genieG = 0.0
        private set

    /**
     * Starts at [from] with velocities [vx], [vy] (px/s, center) and [vw] (px/s, width) toward
     * [to]; [g] places the slow rows (closing: away from the icon; opening: at it), 0 for none.
     */
    fun start(
        from: RectF, to: RectF, vx: Double, vy: Double, vw: Double, t: Long, params: WindowParams, g: Double,
        opening: Boolean = false,
    ) {
        version++
        genieG = g
        mid = Row(1.0, 1.0)
        rows = Array(ROWS) { i ->
            val f = rowFactor(g, i / (ROWS - 1.0), opening)
            Row(f, if (opening) f else 1.0)
        }
        mid.start(from, to, vx, vy, vw, t, params)
        for (r in rows) r.start(from, to, vx, vy, vw, t, params)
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
        version++
        mid.retarget(to, t, params)
        for (r in rows) r.retarget(to, t, params)
    }

    /**
     * Moves the slow rows to [g] (a turnaround) while heading for [to]: every row carries on from
     * where it is, at its speed, on its new response.
     */
    fun setGenie(g: Double, to: RectF, t: Long, params: WindowParams, opening: Boolean) {
        genieG = g
        for ((i, r) in rows.withIndex()) {
            val f = rowFactor(g, i / (ROWS - 1.0), opening)
            r.fx = f
            r.fy = if (opening) f else 1.0
        }
        retarget(to, t, params)
    }

    fun evaluate(t: Long) {
        mid.evaluate(t)
        for (r in rows) r.evaluate(t)
        update()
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

    private val ys = DoubleArray(ROWS)
    private val ws = DoubleArray(ROWS)
    private val cs = DoubleArray(ROWS)

    private fun update() {
        val halfW = mid.w.value / 2.0
        val halfH = mid.height / 2.0
        val cx = mid.cx.value
        val cy = mid.cy.value
        val k = sizeFactor
        window.set(
            (cx - halfW * k).toFloat(), (cy - halfH * k).toFloat(),
            (cx + halfW * k).toFloat(), (cy + halfH * k).toFloat(),
        )
        // The mesh, scaled with the window about its center.
        var top = Double.MAX_VALUE
        var bottom = -Double.MAX_VALUE
        for ((i, r) in rows.withIndex()) {
            val v = i / (ROWS - 1.0)
            val h = r.height
            ys[i] = cy + (r.cy.value - h / 2.0 + v * h - cy) * k
            ws[i] = r.w.value * k
            cs[i] = cx + (r.cx.value - cx) * k
            top = minOf(top, ys[i])
            bottom = maxOf(bottom, ys[i])
        }
        if (bottom < top + 1.0) {
            val c = (top + bottom) / 2.0
            top = c - 0.5
            bottom = c + 0.5
        }
        fitShader(top, bottom)
        rect.set(
            minOf(tCx - tW / 2.0, bCx - bW / 2.0).toFloat(), top.toFloat(),
            maxOf(tCx + tW / 2.0, bCx + bW / 2.0).toFloat(), bottom.toFloat(),
        )
    }

    /**
     * The shader's two end rows, least-squared onto the mesh rows (widths and centers by their
     * height along the shape), with whichever of its blends fits better.
     */
    private fun fitShader(top: Double, bottom: Double) {
        val span = bottom - top
        var best = Double.MAX_VALUE
        for (sign in intArrayOf(1, -1)) {
            // Normal equations for value ≈ a·(1 − f) + b·f.
            var s00 = 0.0
            var s01 = 0.0
            var s11 = 0.0
            var w0 = 0.0
            var w1 = 0.0
            var c0 = 0.0
            var c1 = 0.0
            for (i in 0 until ROWS) {
                val u = ((ys[i] - top) / span).coerceIn(0.0, 1.0)
                val f = if (sign > 0) sqrt(u) else 1.0 - sqrt(1.0 - u)
                val g = 1.0 - f
                s00 += g * g
                s01 += g * f
                s11 += f * f
                w0 += g * ws[i]
                w1 += f * ws[i]
                c0 += g * cs[i]
                c1 += f * cs[i]
            }
            val det = s00 * s11 - s01 * s01
            if (abs(det) < 1e-9) continue
            val wa = (w0 * s11 - w1 * s01) / det
            val wb = (w1 * s00 - w0 * s01) / det
            val ca = (c0 * s11 - c1 * s01) / det
            val cb = (c1 * s00 - c0 * s01) / det
            var err = 0.0
            for (i in 0 until ROWS) {
                val u = ((ys[i] - top) / span).coerceIn(0.0, 1.0)
                val f = if (sign > 0) sqrt(u) else 1.0 - sqrt(1.0 - u)
                val dw = wa + (wb - wa) * f - ws[i]
                val dc = ca + (cb - ca) * f - cs[i]
                err += dw * dw + dc * dc
            }
            // Ties (no genie: every row alike) keep the previous blend.
            if (err < best - 1e-6 || (abs(err - best) <= 1e-6 && sign.toFloat() == genieSign)) {
                best = err
                tW = wa.coerceAtLeast(1.0)
                bW = wb.coerceAtLeast(1.0)
                tCx = ca
                bCx = cb
                genieSign = sign.toFloat()
            }
        }
        if (best == Double.MAX_VALUE) {
            tW = ws[0].coerceAtLeast(1.0)
            bW = tW
            tCx = cs[0]
            bCx = tCx
        }
    }

    /**
     * The rows as the patched stretch shader takes them, as of the last [evaluate]: the top and
     * bottom rows' width and center offset as fractions of [rect]'s width, into [out]:
     * `[wTop, cxTop, wBottom, cxBottom]`. Blend: [genieSign].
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
        if (mid.settled() && rows.all { it.settled() }) return true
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
        version++
        mid.snap()
        for (r in rows) r.snap()
        update()
        strain.snap()
    }

    /**
     * An independent copy of the whole state (every spring, the last evaluation, the stretch),
     * for another thread to evaluate: the springs are closed form, so it gives the same rect at
     * any time until this one changes course ([version]). The stretch ([deformation]) and the
     * shader's tie-break follow the evaluations made, so they can differ slightly.
     */
    fun copy(): WindowMotion = WindowMotion().also {
        it.version = version
        it.mid = mid.copy()
        it.rows = Array(rows.size) { i -> rows[i].copy() }
        it.rect.set(rect)
        it.window.set(window)
        it.tCx = tCx
        it.tW = tW
        it.bCx = bCx
        it.bW = bW
        it.genieSign = genieSign
        it.strain.set(strain)
        it.strainAngle = strainAngle
        it.genieG = genieG
        it.sizeFactor = sizeFactor
    }

    companion object {
        private const val EPS_PX = 0.5
        private const val EPS_RATIO = 2e-3
        private const val NEAR_PX = 1.0

        /** Mesh rows: the shader draws two, fitted to these. */
        private const val ROWS = 9

        /** Stretch at [STRAIN_SPEED] px/s or faster: 8% longer along the motion, 7% narrower. */
        private const val STRAIN_MAX = 0.08
        private const val STRAIN_SPEED = 6000.0
        private const val STRAIN_RESPONSE = 0.15

        /** iOS 27's row spread opening (every spring of a row) and closing (across only). */
        private const val M_OPEN = 0.231
        private const val M_CLOSE = 0.45

        private fun aspect(r: RectF) = if (r.width() > 0f) (r.height() / r.width()).toDouble() else 1.0

        /** Response factor of the row at [v] (0 top, 1 bottom): lerp(1 + m·g, 1 − m·g, e(v)). */
        private fun rowFactor(g: Double, v: Double, opening: Boolean): Double {
            val m = if (opening) M_OPEN else M_CLOSE
            val e = if (g >= 0.0) sqrt(v) else 1.0 - sqrt(1.0 - v)
            val f = 1.0 + m * g - 2.0 * m * g * e
            // Closing, the far rows keep the window's pace (f ≤ 1): slower, they landed ≈300ms after
            // the window and the icon sat lopsided meanwhile. iOS shows no such tail; the fit is
            // the same either way (27.8 px).
            return if (opening) f else min(f, 1.0)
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
