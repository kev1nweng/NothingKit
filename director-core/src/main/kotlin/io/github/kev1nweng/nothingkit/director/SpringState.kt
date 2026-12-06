package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One damped spring (mass 1) around 0, solved in closed form at absolute times: never stepped, so
 * late or dropped frames only change which points of the same curve are shown. The formulas and
 * their order of operations are those of the module's `xposed.motion.Spring`.
 */
internal class SpringState {
    /** Displacement from the target and velocity at [t0] (ns). */
    var x0 = 0.0
        private set
    var v0 = 0.0
        private set
    var t0 = 0L
        private set

    /** Undamped angular frequency (1/s) and damping ratio. */
    var w = 1.0
        private set
    var z = 1.0
        private set

    /** Displacement and velocity at the last [eval]. */
    var x = 0.0
        private set
    var v = 0.0
        private set

    fun start(x0: Double, v0: Double, t0: Long, w: Double, z: Double) {
        this.x0 = x0
        this.v0 = v0
        this.t0 = t0
        this.w = w
        this.z = z
        x = x0
        v = v0
    }

    /** At rest on the target. */
    fun clear() = start(0.0, 0.0, t0, w, z)

    /** Into [x] / [v]; times before the start read the start. */
    fun eval(timeNanos: Long) = evalAt((timeNanos - t0).coerceAtLeast(0L) / 1e9)

    fun evalAt(t: Double) {
        if (abs(z - 1.0) < Spring.CRITICAL_BAND) {
            val c = v0 + w * x0
            val e = exp(-w * t)
            x = e * (x0 + c * t)
            v = e * (v0 - w * c * t)
        } else if (z < 1.0) {
            val a = z * w
            val wd = w * sqrt(1.0 - z * z)
            val b = (v0 + a * x0) / wd
            val e = exp(-a * t)
            val cs = cos(wd * t)
            val sn = sin(wd * t)
            x = e * (x0 * cs + b * sn)
            v = e * ((b * wd - a * x0) * cs - (x0 * wd + a * b) * sn)
        } else {
            val a = z * w
            val s = w * sqrt(z * z - 1.0)
            val r1 = -a + s
            val r2 = -a - s
            val c2 = (v0 - r1 * x0) / (r2 - r1)
            val c1 = x0 - c2
            val e1 = exp(r1 * t)
            val e2 = exp(r2 * t)
            x = c1 * e1 + c2 * e2
            v = c1 * r1 * e1 + c2 * r2 * e2
        }
    }

    /**
     * √(x² + (v/ω)²) at the last [eval]: the spring's energy as a distance. It never grows
     * (dE/dt = −4ζω v²), so it bounds every later displacement, and ω times it every later speed.
     */
    fun amplitude(): Double = sqrt(x * x + (v / w) * (v / w))
}

/**
 * The displacement at the one turning point a critically or over-damped spring can have after
 * its start, or NaN when it has none (it then runs monotonically from [x0] to 0).
 */
internal fun turningPoint(x0: Double, v0: Double, w: Double, z: Double): Double {
    if (abs(z - 1.0) < Spring.CRITICAL_BAND) {
        val c = v0 + w * x0
        if (c == 0.0) return Double.NaN
        val t = v0 / (w * c)
        if (!(t > 0.0)) return Double.NaN
        return exp(-w * t) * (x0 + c * t)
    }
    require(z > 1.0) { "under-damped springs turn forever" }
    val a = z * w
    val s = w * sqrt(z * z - 1.0)
    val r1 = -a + s
    val r2 = -a - s
    val c2 = (v0 - r1 * x0) / (r2 - r1)
    val c1 = x0 - c2
    if (c1 == 0.0) return Double.NaN
    // v = c1 r1 e^(r1 t) + c2 r2 e^(r2 t) = 0.
    val q = -(c2 * r2) / (c1 * r1)
    if (!(q > 0.0)) return Double.NaN
    val t = ln(q) / (r1 - r2)
    if (!(t > 0.0)) return Double.NaN
    return c1 * exp(r1 * t) + c2 * exp(r2 * t)
}
