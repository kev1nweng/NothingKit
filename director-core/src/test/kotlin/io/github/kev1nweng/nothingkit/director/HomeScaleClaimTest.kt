package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp

/**
 * Plan §5.3 replaces the shipped going-home scale curve (spring 0.58 / 0.88 handing over, once it
 * closes in at 8/s, to an exponential tail at that rate: `HomeScalePresenter` `accelTail`) with one
 * over-damped spring (0.48 / 1.12), claiming at most 4% difference. This recomputes the claim.
 */
class HomeScaleClaimTest {
    @Test
    fun overDampedSpringAgainstSpringPlusTail() {
        val legacy = SpringState().also { it.start(-1.0, 0.0, 0L, 2.0 * Math.PI / 0.58, 0.88) }
        val plan = SpringState().also { it.start(-1.0, 0.0, 0L, 2.0 * Math.PI / 0.48, 1.12) }
        // The hand-over in continuous time: where speed / distance left first reaches 8/s.
        var handOver = 0.0
        while (true) {
            legacy.evalAt(handOver)
            if (legacy.x != 0.0 && legacy.v / -legacy.x >= 8.0) break
            handOver += 1e-5
        }
        val left = -legacy.x
        fun legacyLeft(t: Double): Double {
            if (t >= handOver) return left * exp(-8.0 * (t - handOver))
            legacy.evalAt(t)
            return -legacy.x
        }
        var worst = 0.0
        var worstAt = 0.0
        var worstLate = 0.0
        var legacy95 = 0.0
        var plan95 = 0.0
        var t = 0.0
        while (t < 1.5) {
            plan.evalAt(t)
            val a = legacyLeft(t)
            val b = -plan.x
            if (abs(a - b) > worst) {
                worst = abs(a - b)
                worstAt = t
            }
            if (t >= 0.3) worstLate = maxOf(worstLate, abs(a - b))
            if (legacy95 == 0.0 && a <= 0.05) legacy95 = t
            if (plan95 == 0.0 && b <= 0.05) plan95 = t
            t += 1e-4
        }
        plan.evalAt(1.0)
        println(
            "home scale: hand-over at %.0f ms with %.1f%% left; worst difference %.2f%% at %.0f ms, %.2f%% after 300 ms; 95%% at %.0f ms (shipped) / %.0f ms (plan); plan tail rate %.2f/s"
                .format(handOver * 1e3, left * 100, worst * 100, worstAt * 1e3, worstLate * 100, legacy95 * 1e3, plan95 * 1e3, plan.v / -plan.x),
        )
        assertTrue("worst difference $worst", worst < 0.06)
    }
}
