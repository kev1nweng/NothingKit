package io.github.kev1nweng.nothingkit.director

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * How a channel gets to its target (plan §3). These are immutable descriptions, created once and
 * shared; the moving state lives in the [Channel].
 */
sealed interface Dynamics

/**
 * A damped spring parametrized like Apple's: [response] (s) is the undamped period, stiffness
 * (2π/response)² at mass 1; [dampingRatio] ζ is 1 at critical damping. Within [CRITICAL_BAND] of
 * 1 it is solved as critical, where the other two closed forms lose their digits.
 */
class Spring(val response: Double, val dampingRatio: Double) : Dynamics {
    init {
        require(response > 0.0 && dampingRatio > 0.0) { "response $response, damping ratio $dampingRatio" }
    }

    /** Undamped angular frequency (1/s). */
    val omega = 2.0 * PI / response

    val isUnderDamped get() = dampingRatio < 1.0 - CRITICAL_BAND

    companion object {
        const val CRITICAL_BAND = 1e-4
    }
}

/**
 * A release that carries on at the speed it was let go with: a critically damped spring whose ω
 * is fitted to an easeOutExpo of [durationSeconds] (the module's `ReleaseSpring`).
 *
 * easeOutExpo's remaining distance is e^(−λt), λ = 10 ln 2 / duration: the critically damped
 * spring released at rate λ (speed over the distance left). Released at another rate u, the
 * spring's remaining distance is (1 + (ω − u)t)e^(−ωt), and ω is chosen so it has 1/20 left when
 * easeOutExpo has (T95 = ln 20 / λ). At u ≥ λ it is ω = u, a quicker pure exponential (a smaller
 * ω would overshoot). Rates are clamped to ±2λ for the fit only.
 */
class FittedSpring(val durationSeconds: Double = 0.5) : Dynamics {
    init {
        require(durationSeconds > 0.0)
    }

    /** easeOutExpo's decay rate λ (1/s). */
    val expoRate = 10.0 * ln(2.0) / durationSeconds

    /** The release rate the fit uses for [rate0] (speed toward the target over the distance, 1/s). */
    fun clampedRate(rate0: Double): Double = rate0.coerceIn(-2.0 * expoRate, 2.0 * expoRate)

    /** ω (1/s) for a release at [rate0]. */
    fun omega(rate0: Double): Double {
        val u = clampedRate(rate0)
        if (u >= expoRate) return u
        // Root of ln(1 + (ω − u)T95) − ωT95 + ln 20 above λ. The function is concave and negative
        // at 3λ, so Newton's steps fall monotonically onto the root.
        val t = LN_20 / expoRate
        var w = 3.0 * expoRate
        for (i in 0 until 40) {
            val a = 1.0 + (w - u) * t
            val f = ln(a) - w * t + LN_20
            val next = w - f / (t / a - t)
            if (abs(next - w) < 1e-13 * w) return next
            w = next
        }
        return w
    }

    private companion object {
        val LN_20 = ln(20.0)
    }
}

/**
 * The curve of one release on a [FittedSpring], as a share of the way done: the form existing
 * hooks use as an interpolator. Like easeOutExpo it is normalized to reach 1 exactly at the
 * duration. A [Channel] runs the same spring without that normalization (it would change the
 * release speed by up to 0.1%) and with the true, unclamped velocity.
 */
class ReleaseCurve(rate0: Double, val fit: FittedSpring = DEFAULT) {
    val u = fit.clampedRate(rate0)
    val w = fit.omega(rate0)
    private val norm = 1.0 - remaining(fit.durationSeconds)

    fun remaining(seconds: Double): Double = (1.0 + (w - u) * seconds) * exp(-w * seconds)

    /** Share of the way done at [seconds]. */
    fun progress(seconds: Double): Double = (1.0 - remaining(seconds)) / norm

    /** Its rate of change (1/s). */
    fun rate(seconds: Double): Double = (u + w * (w - u) * seconds) * exp(-w * seconds) / norm

    /** [progress] at the fraction [x] of the duration. */
    fun at(x: Double): Double = if (x >= 1.0) 1.0 else progress(x * fit.durationSeconds)

    companion object {
        val DEFAULT = FittedSpring()
    }
}

/** An effect that must be over by a deadline: [easing] from the start value to the target. */
class Timed(val durationSeconds: Double, val easing: Easing) : Dynamics {
    init {
        require(durationSeconds > 0.0)
    }
}

/**
 * The value is [curve] of [source]'s value, recomputed from the source at every evaluation (plan
 * §2.1 rule 10); the target passed to `animTo` is ignored.
 */
class Mapped(val source: Channel, val curve: Curve) : Dynamics

/** A monotone easing from 0 to 1 over [0, 1]. */
interface Easing {
    fun value(x: Double): Double

    fun slope(x: Double): Double

    /** Upper bounds over [0, 1], for continuity checks. */
    val maxSlope: Double
    val maxCurvature: Double

    /** The slope it still has at 1, where the motion stops: a velocity step. */
    val endSlope: Double
}

object Easings {
    object Linear : Easing {
        override fun value(x: Double) = x.coerceIn(0.0, 1.0)
        override fun slope(x: Double) = 1.0
        override val maxSlope = 1.0
        override val maxCurvature = 0.0
        override val endSlope = 1.0
    }

    /**
     * 1 − 2^(−10x), divided by its value at 1 so it ends on the target. The hooks' unnormalized
     * form stops 1/1024 short and jumps there on the last frame.
     */
    object EaseOutExpo : Easing {
        private val RATE = 10.0 * ln(2.0)
        private val NORM = 1.0 - 2.0.pow(-10.0)
        override fun value(x: Double) = if (x >= 1.0) 1.0 else if (x <= 0.0) 0.0 else (1.0 - 2.0.pow(-10.0 * x)) / NORM
        override fun slope(x: Double) = RATE * 2.0.pow(-10.0 * x.coerceIn(0.0, 1.0)) / NORM
        override val maxSlope = RATE / NORM
        override val maxCurvature = RATE * RATE / NORM
        override val endSlope = RATE * 2.0.pow(-10.0) / NORM
    }

    /** 1 − (1 − x)²: a gentler easeOut. */
    object EaseOutQuad : Easing {
        override fun value(x: Double): Double {
            val r = 1.0 - x.coerceIn(0.0, 1.0)
            return 1.0 - r * r
        }

        override fun slope(x: Double): Double = 2.0 * (1.0 - x.coerceIn(0.0, 1.0))

        override val maxSlope = 2.0
        override val maxCurvature = 2.0
        override val endSlope = 0.0
    }

    /** 1 − (1 − x)³: most of the way early, a soft stop. */
    object EaseOutCubic : Easing {
        override fun value(x: Double): Double {
            val r = 1.0 - x.coerceIn(0.0, 1.0)
            return 1.0 - r * r * r
        }

        override fun slope(x: Double): Double {
            val r = 1.0 - x.coerceIn(0.0, 1.0)
            return 3.0 * r * r
        }

        override val maxSlope = 3.0
        override val maxCurvature = 6.0
        override val endSlope = 0.0
    }

    object Smoothstep : Easing {
        override fun value(x: Double): Double {
            val c = x.coerceIn(0.0, 1.0)
            return c * c * (3.0 - 2.0 * c)
        }

        override fun slope(x: Double): Double {
            val c = x.coerceIn(0.0, 1.0)
            return 6.0 * c * (1.0 - c)
        }

        override val maxSlope = 1.5
        override val maxCurvature = 6.0
        override val endSlope = 0.0
    }
}

/** A function of another channel's value, for [Mapped]. */
interface Curve {
    fun value(x: Double): Double

    fun slope(x: Double): Double

    /** Upper bound of |slope|, for continuity checks. */
    val maxSlope: Double
}

/** [y0] up to [x0], [y1] from [x1] on, [easing] in between ([x0] may be above [x1]). */
class RampCurve(
    private val x0: Double,
    private val y0: Double,
    private val x1: Double,
    private val y1: Double,
    private val easing: Easing = Easings.Linear,
) : Curve {
    init {
        require(x0 != x1)
    }

    override fun value(x: Double): Double = y0 + (y1 - y0) * easing.value((x - x0) / (x1 - x0))

    override fun slope(x: Double): Double {
        val p = (x - x0) / (x1 - x0)
        return if (p <= 0.0 || p >= 1.0) 0.0 else (y1 - y0) / (x1 - x0) * easing.slope(p)
    }

    override val maxSlope = abs((y1 - y0) / (x1 - x0)) * easing.maxSlope
}
