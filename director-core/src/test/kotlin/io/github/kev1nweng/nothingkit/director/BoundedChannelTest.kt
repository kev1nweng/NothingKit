package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BoundedChannelTest {
    private val ms = 1_000_000L

    @Before
    fun strict() {
        DirectorChecks.strict = true
    }

    private fun assertStaysInRange(channel: BoundedChannel, from: Long) {
        var t = from
        while (t < from + 1500 * ms) {
            val x = channel.value(t)
            assertTrue("value $x at ${(t - from) / 1e6} ms", x >= channel.min && x <= channel.max)
            t += 250_000L
        }
    }

    @Test
    fun refusesUnderDampedSpringsAndTargetsOutsideTheRange() {
        val alpha = BoundedChannel(0, 0.0, 1.0)
        assertThrows(IllegalArgumentException::class.java) { alpha.animTo(1.0, Spring(0.3, 0.8), 0L) }
        assertThrows(IllegalArgumentException::class.java) { alpha.animTo(1.2, Spring(0.3, 1.0), 0L) }
        assertThrows(DirectorViolation::class.java) { alpha.jump(-0.1, Reason.FIRST_CUSTOM, 0L) }
        assertThrows(DirectorViolation::class.java) { alpha.track(1.5, 0L) }
        // ζ inside the critical band is solved as critical, so it is allowed.
        alpha.animTo(1.0, Spring(0.3, 0.99995), 0L)
        alpha.animTo(1.0, FittedSpring(), 0L)
    }

    /** Fast toward the end of the range: a critically damped spring would overshoot it. */
    @Test
    fun velocityTowardTheTargetRunsAsAnExponentialInsteadOfOvershooting() {
        for (dynamics in listOf(Spring(0.5, 1.0), Spring(0.5, 1.5), FittedSpring())) {
            val journal = Journal(32)
            val alpha = BoundedChannel(0, 0.0, 1.0, journal)
            alpha.track(0.50, 0L)
            alpha.track(0.60, 8 * ms) // 12.5/s toward 1 with 0.4 left: rate 31/s, past every ω here
            val v = alpha.velocity(8 * ms)
            val records = journal.written
            alpha.animTo(1.0, dynamics, 8 * ms)
            assertEquals(0.60, alpha.value(8 * ms), 1e-12)
            assertEquals("velocity kept", v, alpha.velocity(8 * ms), 1e-9)
            assertEquals("nothing to record: still continuous", records, journal.written)
            assertStaysInRange(alpha, 8 * ms)
            assertTrue(alpha.isDone(700 * ms, 1e-3))
        }
    }

    /** Flung outward, or toward the end faster than a spring can stop: velocity is cut and recorded. */
    @Test
    fun velocityThatWouldLeaveTheRangeIsTrimmedAndJournaled() {
        // Outward, then asked to return.
        val journal = Journal(32)
        val alpha = BoundedChannel(3, 0.0, 1.0, journal)
        alpha.track(0.80, 0L)
        alpha.track(0.95, 8 * ms)
        alpha.animTo(0.0, Spring(0.4, 1.0), 8 * ms)
        val seam = journal.written - 1
        assertEquals(Journal.SEAM, journal.kind(seam))
        assertEquals(Reason.VELOCITY_TRIMMED.toLong(), journal.long0(seam))
        assertEquals(18.75, journal.double0(seam), 1e-9)
        assertTrue(journal.double1(seam) in 0.0..18.75)
        assertEquals(journal.double1(seam), alpha.velocity(8 * ms), 1e-12)
        assertStaysInRange(alpha, 8 * ms)
        // It keeps as much as fits: the turning point touches the end of the range.
        var peak = 0.0
        for (i in 0..4000) peak = maxOf(peak, alpha.value(8 * ms + i * 50_000L))
        assertEquals(1.0, peak, 1e-6)

        // A hair from the end at speed: stopping inside is a collision.
        val edge = BoundedChannel(4, 0.0, 1.0, journal)
        edge.track(0.5, 0L)
        edge.track(0.999, 8 * ms)
        edge.animTo(1.0, Spring(0.4, 1.0), 8 * ms)
        assertEquals(Reason.VELOCITY_TRIMMED.toLong(), journal.long0(journal.written - 1))
        assertStaysInRange(edge, 8 * ms)

        // Sitting on the end with outward velocity.
        val top = BoundedChannel(5, 0.0, 1.0, journal)
        top.track(0.9, 0L)
        top.track(1.0, 8 * ms)
        top.animTo(1.0, Spring(0.4, 1.2), 8 * ms)
        assertEquals(0.0, top.velocity(8 * ms), 1e-6)
        assertStaysInRange(top, 8 * ms)
    }

    @Test
    fun timedFadeStartsAtItsOwnSpeedAndSaysSo() {
        val journal = Journal(32)
        val alpha = BoundedChannel(0, 0.0, 1.0, journal)
        alpha.animTo(1.0, Spring(0.3, 1.0), 0L)
        val v = alpha.velocity(60 * ms)
        alpha.animTo(0.0, Timed(0.35, Easings.Smoothstep), 60 * ms)
        assertEquals(0.0, alpha.velocity(60 * ms), 0.0)
        val seam = journal.written - 1
        assertEquals(Journal.SEAM, journal.kind(seam))
        assertEquals(Reason.TIMED_START.toLong(), journal.long0(seam))
        assertEquals(v, journal.double0(seam), 1e-12)
        assertStaysInRange(alpha, 60 * ms)
        assertEquals(0.0, alpha.value(410 * ms), 0.0)
    }

    /** Every allowed dynamics from every kind of state, densely sampled. */
    @Test
    fun neverLeavesItsRange() {
        val dynamics = listOf(
            Spring(0.1, 1.0), Spring(0.48, 1.12), Spring(0.3, 3.0), FittedSpring(),
            Timed(0.35, Easings.Smoothstep), Timed(0.5, Easings.EaseOutExpo), Timed(0.1, Easings.Linear),
        )
        val random = kotlin.random.Random(20261206)
        repeat(4000) {
            val channel = BoundedChannel(0, -2.0, 6.0)
            val a = -2.0 + 8.0 * random.nextDouble()
            val b = (a + (random.nextDouble() - 0.5) * 4.0 * random.nextDouble()).coerceIn(-2.0, 6.0)
            channel.track(a, 0L)
            channel.track(b, (1 + random.nextInt(30)) * ms)
            var t = 31 * ms
            repeat(3) {
                val target = when (random.nextInt(4)) {
                    0 -> -2.0
                    1 -> 6.0
                    else -> -2.0 + 8.0 * random.nextDouble()
                }
                channel.animTo(target, dynamics[random.nextInt(dynamics.size)], t)
                val until = t + random.nextInt(1, 200) * ms
                while (t < until) {
                    val x = channel.value(t)
                    assertTrue("value $x", x in -2.0..6.0)
                    t += 500_000L
                }
            }
            assertStaysInRange(channel, t)
        }
    }
}
