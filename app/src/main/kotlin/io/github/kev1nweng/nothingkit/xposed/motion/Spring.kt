package io.github.kev1nweng.nothingkit.xposed.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A damped spring (mass 1) parametrized like Apple's: [response] (s, the undamped period:
 * stiffness = (2π/response)²) and [damping] (the damping ratio ζ; 1 is critical).
 *
 * It is evaluated in closed form at absolute frame times ([evaluate]), never stepped, so dropped
 * or late frames only change which points of the same curve are shown. A retarget re-solves from
 * the value and velocity it has at that moment, so the motion stays continuous in position and
 * speed: the spring equation is linear, which makes this exactly what additive animations do.
 * Units are the caller's (px, ratio…); velocities are per second. Not thread-safe.
 */
class Spring {
    var response = 0.5
        private set
    var damping = 1.0
        private set
    var target = 0.0
        private set

    /** Displacement from [target] and velocity at [t0]. */
    private var x0 = 0.0
    private var v0 = 0.0
    private var t0 = 0L

    /** The last [evaluate]d value and velocity. */
    var value = 0.0
        private set
    var velocity = 0.0
        private set

    /** Starts at [value] moving at [velocity] toward [target], at [timeNanos]. */
    fun start(value: Double, velocity: Double, target: Double, timeNanos: Long, response: Double, damping: Double) {
        this.response = response
        this.damping = damping
        this.target = target
        x0 = value - target
        v0 = velocity
        t0 = timeNanos
        this.value = value
        this.velocity = velocity
    }

    /**
     * Heads for [target] from where it is at [timeNanos], keeping its velocity; may switch to new
     * [response] / [damping] on the way.
     */
    fun retarget(target: Double, timeNanos: Long, response: Double = this.response, damping: Double = this.damping) {
        evaluate(timeNanos)
        start(value, velocity, target, maxOf(timeNanos, t0), response, damping)
    }

    /** Value and velocity at [timeNanos] (clamped to the start), into [value] / [velocity]. */
    fun evaluate(timeNanos: Long) {
        val t = ((timeNanos - t0).coerceAtLeast(0L)) / 1e9
        val w = 2.0 * PI / response
        val z = damping
        val x: Double
        val v: Double
        if (abs(z - 1.0) < 1e-4) {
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
        value = target + x
        velocity = v
    }

    /**
     * Whether the last evaluated state is within [epsilon] of rest: its energy amplitude
     * √(x² + (v/ω)²) never grows, so this can't fire at a zero crossing of a bouncing spring.
     */
    fun isSettled(epsilon: Double): Boolean {
        val x = value - target
        val vw = velocity * response / (2.0 * PI)
        return x * x + vw * vw < epsilon * epsilon
    }

    /** An independent copy of this spring's state, for evaluating ahead. */
    fun copy(): Spring = Spring().also { it.set(this) }

    /** Takes [other]'s whole state. */
    fun set(other: Spring) {
        response = other.response
        damping = other.damping
        target = other.target
        x0 = other.x0
        v0 = other.v0
        t0 = other.t0
        value = other.value
        velocity = other.velocity
    }

    /** Ends at rest on [target]. */
    fun snap() {
        value = target
        velocity = 0.0
        x0 = 0.0
        v0 = 0.0
    }
}
