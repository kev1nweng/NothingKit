package io.github.kev1nweng.nothingkit.xposed.motion

import android.view.animation.Interpolator
import kotlin.math.PI

/**
 * A [Spring] from 0 to 1 as an `Interpolator` over [durationMs], for Animators whose duration and
 * interpolator are set once (state transitions, released swipes). [rate0] is the release's speed
 * toward the end over the distance (1/s; negative moving away). A rate past the spring's own ω
 * would overshoot a critically damped spring, so ω is raised to it instead (a quicker
 * exponential, as `ReleaseSpring` does). The duration is the time to within [epsilon] of the end,
 * and the curve is normalized to reach 1 exactly there (no last-frame jump).
 */
class SpringCurve(params: SpringParams, rate0: Double = 0.0, epsilon: Double = 5e-4) : Interpolator {
    private val spring = Spring()
    private val response: Double
    val durationMs: Long
    private val norm: Double

    init {
        val w = 2.0 * PI / params.response
        response = if (params.damping >= 1.0 && rate0 > w) 2.0 * PI / rate0 else params.response
        spring.start(0.0, rate0, 1.0, 0L, response, params.damping)
        var t = 0L
        while (t < MAX_NANOS) {
            t += STEP_NANOS
            spring.evaluate(t)
            if (spring.isSettled(epsilon)) break
        }
        durationMs = t / 1_000_000L
        norm = spring.value.takeIf { it > 0.5 } ?: 1.0
    }

    @Synchronized
    override fun getInterpolation(input: Float): Float {
        if (input >= 1f) return 1f
        spring.evaluate((input.coerceAtLeast(0f) * durationMs * 1_000_000.0).toLong())
        return (spring.value / norm).toFloat()
    }

    private companion object {
        const val STEP_NANOS = 4_000_000L
        const val MAX_NANOS = 2_000_000_000L
    }
}
