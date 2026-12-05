package io.github.kev1nweng.nothingkit.xposed.util

import kotlin.math.exp
import kotlin.math.ln

/**
 * The module's 500ms easeOutExpo, started at a given speed: for a motion that is turned around
 * or retargeted mid-flight (e.g. a window flying home sent back to its app), which otherwise
 * restarted easeOutExpo from where it was at easeOutExpo's own start speed (≈14 × the distance
 * per second): the speed jumped and the window lurched.
 *
 * [rate0] is the speed toward the target over the distance left (1/s; negative moving away).
 * The remaining distance is e^(−λt) + (λ − u)·t·e^(−2λt): easeOutExpo's (λ ≈ 13.9/s) plus a
 * correction that sets the start speed to u and dies out twice as fast, so the tail is
 * easeOutExpo's own. u = λ is exactly easeOutExpo. Normalized to end at [DURATION_MS].
 */
class CarryExpo(rate0: Float) {
    private val u = rate0.coerceIn(-2f * RATE, 2f * RATE)
    private val norm = 1f - remaining(DURATION_MS / 1000f)

    private fun remaining(s: Float) = exp(-RATE * s) + (RATE - u) * s * exp(-2f * RATE * s)

    /** Share of the way done at [s] seconds. */
    fun progress(s: Float) = if (s * 1000f >= DURATION_MS) 1f else (1f - remaining(s)) / norm

    /** Its rate of change (1/s). */
    fun rate(s: Float) = if (s * 1000f >= DURATION_MS) 0f else
        (RATE * exp(-RATE * s) - (RATE - u) * (1f - 2f * RATE * s) * exp(-2f * RATE * s)) / norm

    companion object {
        const val DURATION_MS = 500L

        /** easeOutExpo's decay rate (1/s): its remaining distance is 2^(−10t/T) = e^(−λt). */
        val RATE = 10f * ln(2f) * 1000f / DURATION_MS
    }
}
