package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs

/**
 * The offset that hides a switch of representation (plan §3): when what drives a value changes
 * and the new source is off by some distance and speed, that difference is absorbed here and
 * decays on a critically damped spring, so the shown value stays continuous in position and
 * velocity while the new source is followed from the first frame.
 *
 * It must not paper over real errors (risk R21), so each site has a [budget]: an absorbed offset
 * beyond it is a [DirectorViolation] in strict mode. The budget is checked against the total
 * offset right after absorbing, not its later peak (a velocity difference lets it grow briefly).
 */
class Inertializer(val site: String, val budget: Double, response: Double = RESPONSE) {
    private val spring = SpringState()
    private val omega = 2.0 * Math.PI / response

    /** The largest offset absorbed so far, for the journal and for tuning budgets. */
    var largest = 0.0
        private set

    /** Adds a difference of [value] and [velocity] (old minus new) at [timeNanos]. */
    fun absorb(value: Double, velocity: Double, timeNanos: Long) {
        spring.eval(timeNanos)
        val x = spring.x + value
        val v = spring.v + velocity
        spring.start(x, v, maxOf(timeNanos, spring.t0), omega, 1.0)
        if (abs(x) > largest) largest = abs(x)
        DirectorChecks.check(abs(x) <= budget) { "inertialization at $site: offset $x exceeds budget $budget" }
    }

    fun value(timeNanos: Long): Double {
        spring.eval(timeNanos)
        return spring.x
    }

    fun velocity(timeNanos: Long): Double {
        spring.eval(timeNanos)
        return spring.v
    }

    fun clear() = spring.clear()

    fun isDone(timeNanos: Long, threshold: Double): Boolean {
        spring.eval(timeNanos)
        return spring.amplitude() < threshold
    }

    /** Upper bounds of the offset's speed and acceleration from [timeNanos] on. */
    internal fun speedBound(timeNanos: Long): Double {
        spring.eval(timeNanos)
        return omega * spring.amplitude()
    }

    internal fun accelBound(timeNanos: Long): Double = 3.0 * omega * speedBound(timeNanos)

    companion object {
        /** Plan appendix A: critically damped, response 0.15 s. */
        const val RESPONSE = 0.15
    }
}

/** The five sites that may inertialize, and what each may absorb (plan §3). */
object InertialBudgets {
    /**
     * Window, launch spring → finger. No fixed size: the seam asserts instead that the offset is
     * the snapshot the hook used minus the native value at the hand-over.
     */
    const val WINDOW_SEAM = Double.POSITIVE_INFINITY

    /** HomeScale, takeover ↔ passthrough: the whole way from Away to Home (scale). */
    const val HOME_SCALE_OWNERSHIP = 0.12

    /** HomeScale's pivot change (px). */
    const val HOME_SCALE_PIVOT = 30.0

    /** Wallpaper zoom, takeover ↔ passthrough. */
    const val WALLPAPER_ZOOM = 0.05

    /** Residual translation of a handed-over icon when HomeScale's target changes (px). */
    const val ICON_RESIDUAL = 20.0
}
