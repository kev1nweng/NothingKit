package io.github.kev1nweng.nothingkit.xposed.util

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * A motion released with speed: a critically damped spring fitted to the module's 500ms
 * easeOutExpo, used wherever a release carries a finger's or a window's speed (launcher swipes,
 * the drawer, SystemUI scene swipes).
 *
 * [rate0] is the speed toward the target over the distance left (1/s; negative moving away).
 * easeOutExpo's remaining distance e^(−λt) is itself a critically damped spring, the one whose
 * initial speed is λ × the distance: its start speed (≈14 × the distance per second, ≈15 px/ms
 * for a window flying 1000px home) is fixed whatever the finger did, so a slower release jumped
 * forward. Released at [u], the spring's remaining distance is (1 + (ω − u)t)e^(−ωt): position
 * and speed continue the motion. ω is fitted so it is 95% there when easeOutExpo is, at
 * T95 = ln 20 / λ ≈ 216ms ((1 + (ω − u)T95)e^(−ωT95) = 1/20, solved by Newton's method; exact,
 * ω = λ, when u = λ): released from rest ω ≈ 1.58λ, 90% there at ≈178ms and 99% at ≈302ms
 * (easeOutExpo 166 / 332ms). Fitting the settle instead (2^−10 left at [DURATION_MS], ω ≈ 1.34λ:
 * 90% at ≈210ms) felt slow; fitting the total lag (∫ remaining dt = 1/λ, ω ≈ 2λ: 99% at ≈235ms)
 * short and abrupt. A faster release (u > λ) is a quicker exponential (ω = u; ω < u would
 * overshoot). Normalized like easeOutExpo to end at [DURATION_MS].
 */
class ReleaseSpring(rate0: Float) {
    val u = rate0.coerceIn(MIN_RATE, MAX_RATE)
    val w = if (u >= EXPO_RATE) u else settlingRate(u)
    private val norm = 1f - remaining(DURATION_MS / 1000f)

    fun remaining(s: Float) = (1f + (w - u) * s) * exp(-w * s)

    /** Share of the way done at [s] seconds. */
    fun progress(s: Float) = (1f - remaining(s)) / norm

    /** Its rate of change (1/s). */
    fun rate(s: Float) = (u + w * (w - u) * s) * exp(-w * s) / norm

    /** [progress] at the fraction [x] of [DURATION_MS] (an interpolator / easing). */
    fun at(x: Float) = if (x >= 1f) 1f else progress(x * DURATION_MS / 1000f)

    companion object {
        const val DURATION_MS = 500L

        /** easeOutExpo's decay rate (1/s): its remaining distance is 2^(−10t/T) = e^(−λt). */
        val EXPO_RATE = 10f * ln(2f) * 1000f / DURATION_MS

        /** Release rates beyond these are clamped: twice easeOutExpo's start, either way. */
        private val MAX_RATE = 2f * EXPO_RATE
        private val MIN_RATE = -2f * EXPO_RATE

        /** A release at [velocity] (units/s) from [from] toward [to]; from rest if they meet. */
        fun of(velocity: Float, from: Float, to: Float) =
            ReleaseSpring(if (abs(to - from) > 1e-3f) velocity / (to - from) else 0f)

        /**
         * ω (1/s) for which a critically damped spring released at [u] (< λ) has 1/20 of its
         * distance left when easeOutExpo has (T95 = ln 20 / λ): the root of
         * ln(1 + (ω − u)T95) − ωT95 + ln 20 above λ, by Newton's method from 3λ (the function is
         * concave and negative there, so the steps fall monotonically onto the root).
         */
        private fun settlingRate(u: Float): Float {
            val target = ln(20.0)
            val t = target / EXPO_RATE
            var w = 3.0 * EXPO_RATE
            repeat(12) {
                val a = 1.0 + (w - u) * t
                val f = kotlin.math.ln(a) - w * t + target
                val df = t / a - t
                val next = w - f / df
                if (abs(next - w) < 1e-6) return next.toFloat()
                w = next
            }
            return w.toFloat()
        }
    }
}
