package io.github.kev1nweng.nothingkit.xposed.util

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * The module's motion curve: a spring settling at [SETTLE_RATE], started at [rate0] (the speed
 * toward the target over the distance left, 1/s; negative moving away), used for launcher window
 * transitions and every release that carries a finger's or a window's speed (launcher swipes, the
 * drawer, SystemUI scene swipes). Normalized to end at [DURATION_MS].
 *
 * The start speed and the settle are separate: a release keeps its speed, and whatever the speed
 * the last stretch decelerates at [SETTLE_RATE] (from 10% to 1% left in ≈135ms). The earlier
 * curves were easeOutExpo and a spring fitted to it, whose decay rate followed the release (a fast
 * fling went from 10% to 1% in ≈80ms): most of the motion in the first ≈150ms and a tail too
 * short to see, read as dry, ending abruptly.
 *
 * - From rest or slower than [SETTLE_RATE]: critically damped, remaining distance
 *   (1 + (ω − u)t)e^(−ωt) with ω = [SETTLE_RATE]; from rest it speeds up for ≈60ms, then
 *   decelerates: 50% at ≈100ms, 90% at ≈230ms, 95% at ≈280ms, 99% at ≈390ms.
 * - Faster: a fast component carrying the excess speed plus the same settle,
 *   A·e^(−2ut) + (1 − A)·e^(−ωt) with A = (u − ω) / (2u − ω), so its start speed is u and it never
 *   overshoots.
 */
class ReleaseSpring(rate0: Float) {
    val u = rate0.coerceIn(MIN_RATE, MAX_RATE)

    /** The settle's decay rate (1/s). */
    val w = SETTLE_RATE

    private val fast = 2f * u
    private val share = if (u > w) (u - w) / (fast - w) else 0f
    private val norm = 1f - remaining(DURATION_MS / 1000f)

    fun remaining(s: Float) =
        if (u > w) share * exp(-fast * s) + (1f - share) * exp(-w * s) else (1f + (w - u) * s) * exp(-w * s)

    /** Share of the way done at [s] seconds. */
    fun progress(s: Float) = (1f - remaining(s)) / norm

    /** Its rate of change (1/s). */
    fun rate(s: Float) = (
        if (u > w) share * fast * exp(-fast * s) + (1f - share) * w * exp(-w * s)
        else (u + w * (w - u) * s) * exp(-w * s)
        ) / norm

    /** [progress] at the fraction [x] of [DURATION_MS] (an interpolator / easing). */
    fun at(x: Float) = if (x >= 1f) 1f else progress(x * DURATION_MS / 1000f)

    /** [rate] at the fraction [x] of [DURATION_MS], per unit of that fraction. */
    fun rateAt(x: Float) = if (x >= 1f) 0f else rate(x * DURATION_MS / 1000f) * DURATION_MS / 1000f

    companion object {
        const val DURATION_MS = 500L

        /** easeOutExpo's decay rate (1/s) over [DURATION_MS]: the default speed of a moving start. */
        val EXPO_RATE = 10f * ln(2f) * 1000f / DURATION_MS

        /** How fast every motion settles (1/s). */
        const val SETTLE_RATE = 17f

        /** Release rates beyond these are clamped: twice easeOutExpo's start, either way. */
        private val MAX_RATE = 2f * EXPO_RATE
        private val MIN_RATE = -2f * EXPO_RATE

        /** From rest (a tap, nothing to carry). */
        val REST = ReleaseSpring(0f)

        /** Already moving at easeOutExpo's start speed (a window flying with the gesture). */
        val MOVING = ReleaseSpring(EXPO_RATE)

        /** A release at [velocity] (units/s) from [from] toward [to]; from rest if they meet. */
        fun of(velocity: Float, from: Float, to: Float) =
            ReleaseSpring(if (abs(to - from) > 1e-3f) velocity / (to - from) else 0f)
    }
}
