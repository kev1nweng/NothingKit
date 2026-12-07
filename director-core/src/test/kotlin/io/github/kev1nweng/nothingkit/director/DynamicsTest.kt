package io.github.kev1nweng.nothingkit.director

import io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import io.github.kev1nweng.nothingkit.xposed.motion.Spring as LegacySpring

class DynamicsTest {
    private val ratios = doubleArrayOf(0.3, 0.7, 0.88, 0.99995, 1.0, 1.00005, 1.12, 2.0, 5.0)
    private val starts = arrayOf(doubleArrayOf(1.0, 0.0), doubleArrayOf(-250.0, 4000.0), doubleArrayOf(0.0, -3.0), doubleArrayOf(40.0, 900.0))

    /** x'' = −ω²x − 2ζωx' by RK4 at 10µs: independent of the closed forms. */
    @Test
    fun closedFormsMatchNumericIntegration() {
        for (response in doubleArrayOf(0.1, 0.48, 0.7)) for (z in ratios) for (s in starts) {
            val w = 2.0 * Math.PI / response
            val spring = SpringState()
            spring.start(s[0], s[1], 0L, w, z)
            var x = s[0]
            var v = s[1]
            val h = 1e-5
            val scale = max(abs(s[0]), abs(s[1]) / w)
            // Inside the critical band ζ is taken as exactly 1 (as the shipped spring does): off by
            // up to the band's width in the damping, about 1e-5 of the distance.
            val tolerance = if (abs(z - 1.0) < Spring.CRITICAL_BAND && z != 1.0) 1e-4 else 1e-8
            fun acc(x: Double, v: Double) = -w * w * x - 2.0 * z * w * v
            for (step in 1..100_000) {
                val k1x = v
                val k1v = acc(x, v)
                val k2x = v + h / 2 * k1v
                val k2v = acc(x + h / 2 * k1x, v + h / 2 * k1v)
                val k3x = v + h / 2 * k2v
                val k3v = acc(x + h / 2 * k2x, v + h / 2 * k2v)
                val k4x = v + h * k3v
                val k4v = acc(x + h * k3x, v + h * k3v)
                x += h / 6 * (k1x + 2 * k2x + 2 * k3x + k4x)
                v += h / 6 * (k1v + 2 * k2v + 2 * k3v + k4v)
                if (step % 1000 == 0) {
                    spring.evalAt(step * h)
                    assertEquals("x at ${step * h} response $response ζ $z", x, spring.x, tolerance * scale)
                    assertEquals("v at ${step * h} response $response ζ $z", v, spring.v, tolerance * scale * w)
                }
            }
        }
    }

    /** The three closed forms meet at ζ = 1: no step in the curve across the critical band. */
    @Test
    fun closedFormsAgreeAcrossTheCriticalBand() {
        val w = 2.0 * Math.PI / 0.4
        val below = SpringState().also { it.start(1.0, 3.0, 0L, w, 1.0 - 2e-4) }
        val at = SpringState().also { it.start(1.0, 3.0, 0L, w, 1.0) }
        val above = SpringState().also { it.start(1.0, 3.0, 0L, w, 1.0 + 2e-4) }
        for (ms in 0..800 step 7) {
            val t = ms / 1000.0
            below.evalAt(t); at.evalAt(t); above.evalAt(t)
            assertEquals(at.x, below.x, 1e-4)
            assertEquals(at.x, above.x, 1e-4)
        }
    }

    /** The same numbers as the shipped `xposed.motion.Spring`, including across retargets. */
    @Test
    fun channelSpringMatchesShippedSpring() {
        for (z in ratios) {
            val legacy = LegacySpring()
            val channel = Channel(0)
            val dynamics = Spring(0.42, z)
            channel.jump(10.0, Reason.FIRST_CUSTOM, 0L)
            legacy.start(10.0, 0.0, 250.0, 0L, 0.42, z)
            channel.animTo(250.0, dynamics, 0L)
            var t = 0L
            for (frame in 1..200) {
                t += 3_000_000L + frame * 70_000L
                if (frame == 40) {
                    legacy.retarget(-80.0, t)
                    channel.animTo(-80.0, dynamics, t)
                }
                if (frame == 55) {
                    legacy.retarget(300.0, t, 0.25, z)
                    channel.animTo(300.0, Spring(0.25, z), t)
                }
                legacy.evaluate(t)
                assertEquals("value, frame $frame ζ $z", legacy.value, channel.value(t), 1e-9)
                assertEquals("velocity, frame $frame ζ $z", legacy.velocity, channel.velocity(t), 1e-9)
                assertEquals(legacy.isSettled(1e-3), channel.isDone(t, 1e-3))
            }
        }
    }

    @Test
    fun turningPointIsWhereVelocityChangesSign() {
        for (z in doubleArrayOf(1.0, 1.12, 3.0)) for (s in starts) {
            val w = 2.0 * Math.PI / 0.3
            val turn = turningPoint(s[0], s[1], w, z)
            val spring = SpringState().also { it.start(s[0], s[1], 0L, w, z) }
            var extreme = Double.NaN
            var before = s[1]
            for (i in 1..200_000) {
                spring.evalAt(i * 1e-5)
                if (before != 0.0 && spring.v * before < 0.0) {
                    extreme = spring.x
                    break
                }
                before = spring.v
            }
            if (turn.isNaN()) assertTrue("no turn expected, ζ $z start ${s.toList()}", extreme.isNaN())
            else assertEquals(extreme, turn, 1e-6 * max(abs(s[0]), abs(s[1]) / w))
        }
    }

    /** ω is the root of the fit's equation, to the last digits. */
    @Test
    fun fittedSpringSolvesItsEquation() {
        val fit = FittedSpring()
        val lambda = fit.expoRate
        assertEquals(10.0 * ln(2.0) / 0.5, lambda, 0.0)
        val t95 = ln(20.0) / lambda
        var u = -3.0 * lambda
        while (u < 3.0 * lambda) {
            val w = fit.omega(u)
            val c = fit.clampedRate(u)
            if (c >= lambda) assertEquals(c, w, 0.0)
            else {
                assertTrue(w > lambda)
                assertEquals("u $u", 1.0 / 20.0, (1.0 + (w - c) * t95) * exp(-w * t95), 1e-12)
            }
            u += lambda / 37.0
        }
        assertEquals(lambda, fit.omega(lambda), 1e-9)
        // The documented from-rest fit: ω ≈ 1.58λ, 90% at ≈178ms, 99% at ≈302ms.
        val rest = ReleaseCurve(0.0)
        assertEquals(1.58, rest.w / lambda, 0.005)
        assertEquals(0.10, rest.remaining(0.178), 0.002)
        assertEquals(0.01, rest.remaining(0.302), 0.0005)
    }

    /**
     * Against the shipped `ReleaseSpring`. That class computes in Float, so it can only agree to
     * Float's precision; the Double port is the same formula (the test above pins it to 1e-12).
     */
    @Test
    fun releaseCurveMatchesShippedReleaseSpring() {
        val lambda = FittedSpring().expoRate
        var u = -2.5 * lambda
        while (u < 2.5 * lambda) {
            val legacy = ReleaseSpring(u.toFloat())
            val port = ReleaseCurve(u.toFloat().toDouble())
            assertEquals("ω at u $u", legacy.w.toDouble(), port.w, 2e-6 * port.w)
            for (ms in 0..500 step 10) {
                val s = ms / 1000.0
                assertEquals("progress at $ms ms, u $u", legacy.progress(s.toFloat()).toDouble(), port.progress(s), 2e-5)
                assertEquals("rate at $ms ms, u $u", legacy.rate(s.toFloat()).toDouble(), port.rate(s), 2e-4 * max(1.0, abs(port.rate(s))))
                assertEquals(legacy.at(ms / 500f).toDouble(), port.at(ms / 500.0), 2e-5)
            }
            assertEquals(1.0, port.progress(0.5), 1e-12)
            u += lambda / 11.0
        }
    }

    /** On a channel the fitted spring is `ReleaseSpring`'s curve before its end normalization. */
    @Test
    fun channelFittedSpringFollowsTheReleaseCurve() {
        val fit = FittedSpring()
        for (rate in doubleArrayOf(-20.0, -5.0, 0.0, 6.0, fit.expoRate, 20.0)) {
            val channel = Channel(0)
            channel.track(100.0 - rate * 900.0 * 0.01, 0L)
            channel.track(100.0, 10_000_000L)
            assertEquals(rate * 900.0, channel.velocity(10_000_000L), 1e-6)
            channel.animTo(1000.0, fit, 10_000_000L)
            val curve = ReleaseCurve(rate)
            for (ms in 0..600 step 5) {
                assertEquals("rate $rate at $ms", 1000.0 - 900.0 * curve.remaining(ms / 1000.0), channel.value(10_000_000L + ms * 1_000_000L), 1e-7)
            }
        }
    }

    @Test
    fun easingsStartAtZeroEndAtOneAndTheirSlopesAreTheirDerivatives() {
        for (e in arrayOf(Easings.Linear, Easings.EaseOutExpo, Easings.EaseOutQuad, Easings.EaseOutCubic, Easings.Smoothstep)) {
            assertEquals(0.0, e.value(0.0), 0.0)
            assertEquals(1.0, e.value(1.0), 0.0)
            assertEquals(e.slope(1.0), e.endSlope, 1e-12)
            var x = 0.001
            var previous = e.value(0.0)
            while (x < 0.999) {
                val h = 1e-6
                assertEquals(e.javaClass.simpleName, (e.value(x + h) - e.value(x - h)) / (2 * h), e.slope(x), 1e-6)
                assertTrue(abs(e.slope(x)) <= e.maxSlope + 1e-12)
                assertTrue(abs((e.slope(x + h) - e.slope(x - h)) / (2 * h)) <= e.maxCurvature + 1e-5)
                assertTrue("monotone", e.value(x) >= previous)
                previous = e.value(x)
                x += 0.0137
            }
        }
        // The hooks' easeOutExpo, to its missing 1/1024.
        assertEquals(1.0 - Math.pow(2.0, -3.0), Easings.EaseOutExpo.value(0.3), 1.0 / 1023.0)
    }
}
