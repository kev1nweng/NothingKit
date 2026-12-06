package io.github.kev1nweng.nothingkit.director

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

class ChannelTest {
    private val ms = 1_000_000L
    private val all: List<Dynamics> = listOf(
        Spring(0.1, 1.0), Spring(0.5, 0.7), Spring(0.48, 1.12), FittedSpring(),
        Timed(0.35, Easings.Smoothstep), Timed(0.5, Easings.EaseOutExpo), Timed(0.1, Easings.Linear),
    )

    @Before
    fun strict() {
        DirectorChecks.strict = true
    }

    @After
    fun reset() {
        DirectorChecks.strict = true
    }

    /** Every pair of dynamics, interrupted at several moments: value and velocity carry over. */
    @Test
    fun retargetKeepsValueAndVelocity() {
        for (first in all) for (second in all) for (at in longArrayOf(0, 3, 17, 60, 140, 340, 700)) {
            val channel = Channel(0)
            channel.jump(-200.0, Reason.FIRST_CUSTOM, 0L)
            channel.animTo(640.0, first, 0L)
            val t = at * ms
            val x = channel.value(t)
            val v = channel.velocity(t)
            channel.animTo(-90.0, second, t)
            assertEquals(x, channel.value(t), 1e-9)
            assertEquals(v, channel.velocity(t), 1e-7)
            // And it is a real velocity: the value moves at it right after.
            val h = 100L
            assertEquals(v, (channel.value(t + h) - channel.value(t)) / (h / 1e9), 1e-3 * (1.0 + abs(v)) + 2.0)
        }
    }

    @Test
    fun velocityIsTheDerivativeOfValue() {
        for (dynamics in all) {
            val channel = Channel(0)
            channel.animTo(500.0, dynamics, 0L)
            channel.animTo(120.0, dynamics, 40 * ms)
            for (at in 41..600 step 13) {
                val t = at * ms
                val h = 2000L
                val numeric = (channel.value(t + h) - channel.value(t - h)) / (2 * h / 1e9)
                assertEquals("$dynamics at $at ms", numeric, channel.velocity(t), 1e-3 * (1.0 + abs(numeric)))
            }
        }
    }

    @Test
    fun timedEndsOnTheTargetAtItsDeadline() {
        val channel = Channel(0)
        channel.animTo(1000.0, Spring(0.3, 0.8), 0L)
        channel.animTo(-40.0, Timed(0.35, Easings.Smoothstep), 50 * ms)
        assertFalse(channel.isDone(399 * ms, 1e-3))
        assertTrue(channel.isDone(400 * ms, 1e-3))
        assertEquals(-40.0, channel.value(400 * ms), 0.0)
        assertEquals(0.0, channel.velocity(400 * ms), 0.0)
        assertEquals(-40.0, channel.value(5000 * ms), 0.0)
    }

    @Test
    fun trackFollowsWithoutLagAndFitsItsVelocity() {
        val channel = Channel(0)
        // 1200/s, sampled at uneven times, with one late outlier-free frame.
        var t = 0L
        for (i in 0..12) {
            channel.track(5.0 + 1200.0 * t / 1e9, t)
            assertEquals(5.0 + 1200.0 * t / 1e9, channel.value(t), 0.0)
            t += (6 + i % 4) * ms
        }
        val last = t - (6 + 12 % 4) * ms
        assertEquals(1200.0, channel.velocity(last), 1e-6)
        assertTrue(channel.isTracking)
        assertFalse(channel.isDone(last, 1e9))
        // Plan appendix A: a 40ms old sample means the finger stopped.
        assertEquals(1200.0, channel.velocity(last + 40 * ms), 1e-6)
        assertEquals(0.0, channel.velocity(last + 41 * ms), 0.0)
        // The release carries the fitted velocity.
        channel.animTo(900.0, Spring(0.4, 0.85), last)
        assertEquals(1200.0, channel.velocity(last), 1e-6)
        assertFalse(channel.isTracking)
    }

    @Test
    fun trackFitIgnoresSamplesOlderThanItsWindowAndMergesSameTimeWrites() {
        val channel = Channel(0)
        channel.track(0.0, 0L)
        channel.track(500.0, 10 * ms)
        // 60ms later: the old samples are out of the 50ms window, one sample is no velocity.
        channel.track(500.0, 70 * ms)
        assertEquals(0.0, channel.velocity(70 * ms), 0.0)
        channel.track(503.0, 80 * ms)
        // Twice in one instant (the host writes a layer twice per frame): the last one counts.
        channel.track(506.0, 80 * ms)
        assertEquals(600.0, channel.velocity(80 * ms), 1e-6)
        assertEquals(506.0, channel.value(80 * ms), 0.0)
    }

    @Test
    fun jumpStopsAndIsJournaledWithItsReason() {
        val journal = Journal(16)
        val channel = Channel(7, journal)
        channel.animTo(100.0, Spring(0.3, 1.0), 0L)
        val before = channel.value(50 * ms)
        channel.jump(3.0, Reason.FIRST_CUSTOM + 4, 50 * ms)
        assertEquals(3.0, channel.value(50 * ms), 0.0)
        assertEquals(0.0, channel.velocity(50 * ms), 0.0)
        assertTrue(channel.isDone(50 * ms, 1e-9))
        assertEquals(1, journal.size)
        assertEquals(Journal.JUMP, journal.kind(0))
        assertEquals(7, journal.id(0))
        assertEquals((Reason.FIRST_CUSTOM + 4).toLong(), journal.long0(0))
        assertEquals(before, journal.double0(0), 0.0)
        assertEquals(3.0, journal.double1(0), 0.0)
        assertThrows(IllegalArgumentException::class.java) { channel.jump(1.0, 0, 60 * ms) }
    }

    @Test
    fun animationsOffTurnsAnimToIntoAReasonedJump() {
        val journal = Journal(16)
        val channel = Channel(1, journal)
        channel.instant = true
        channel.animTo(42.0, Spring(0.3, 1.0), 5 * ms)
        assertEquals(42.0, channel.value(5 * ms), 0.0)
        assertEquals(Reason.ANIMATIONS_OFF.toLong(), journal.long0(0))
    }

    @Test
    fun mappedIsRecomputedFromItsSource() {
        val source = Channel(0)
        val alpha = BoundedChannel(1, 0.0, 1.0)
        val curve = RampCurve(100.0, 0.0, 300.0, 1.0, Easings.Smoothstep)
        alpha.animTo(0.0, Mapped(source, curve), 0L)
        source.animTo(400.0, Spring(0.3, 0.7), 0L)
        for (at in 0..900 step 9) {
            val t = at * ms
            assertEquals(curve.value(source.value(t)), alpha.value(t), 0.0)
            assertEquals(curve.slope(source.value(t)) * source.velocity(t), alpha.velocity(t), 0.0)
            assertTrue(alpha.value(t) in 0.0..1.0)
        }
        // A command on the source at the same instant is seen at once.
        assertEquals(1.0, alpha.target, 0.0)
        assertFalse(alpha.isDone(100 * ms, 1e-3))
        source.jump(200.0, Reason.FIRST_CUSTOM, 900 * ms)
        assertEquals(0.5, alpha.value(900 * ms), 1e-12)
        assertEquals(0.5, alpha.target, 1e-12)
        assertTrue(alpha.isDone(900 * ms, 1e-3))
        // Leaving the mapping animates from the mapped value.
        alpha.animTo(1.0, Spring(0.2, 1.0), 900 * ms)
        assertEquals(0.5, alpha.value(900 * ms), 1e-12)
    }

    /** A source with its own value needs a jump or an inertializer: no silent gaps. */
    @Test
    fun aGapWithoutInertializerIsAViolation() {
        val channel = Channel(0)
        channel.jump(10.0, Reason.FIRST_CUSTOM, 0L)
        assertThrows(DirectorViolation::class.java) { channel.track(12.0, ms) }
        val source = Channel(1)
        assertThrows(DirectorViolation::class.java) { channel.animTo(0.0, Mapped(source, RampCurve(0.0, 0.0, 1.0, 1.0)), ms) }
        // Outside strict mode it is counted and journaled as a jump instead.
        val journal = Journal(8)
        val lenient = Channel(2, journal)
        lenient.jump(0.0, Reason.FIRST_CUSTOM, 0L)
        DirectorChecks.strict = false
        val count = DirectorChecks.violations
        lenient.track(5.0, ms)
        assertEquals(count + 1, DirectorChecks.violations)
        assertEquals(Reason.SEAM_VIOLATION.toLong(), journal.long0(1))
        assertEquals(5.0, lenient.value(ms), 0.0)
        // A channel's first command has nothing to be continuous with.
        DirectorChecks.strict = true
        Channel(3).track(5.0, ms)
    }

    @Test
    fun inertializerHidesTheSeamAndDecays() {
        val journal = Journal(8)
        val channel = Channel(0, journal, Inertializer("test", 30.0))
        channel.animTo(100.0, Spring(0.4, 1.0), 0L)
        val t = 60 * ms
        val x = channel.value(t)
        val v = channel.velocity(t)
        channel.track(x - 20.0, t)
        assertEquals(x, channel.value(t), 1e-9)
        assertEquals(v, channel.velocity(t), 1e-9)
        assertEquals(Journal.INERTIAL, journal.kind(0))
        assertEquals(20.0, journal.double0(0), 1e-9)
        // Critically damped at response 0.15 s: gone within a few responses, following the input.
        channel.track(x - 20.0, t + 600 * ms)
        assertEquals(x - 20.0, channel.value(t + 600 * ms), 1e-6)
    }

    @Test
    fun inertializerDecaysAsACriticallyDampedSpring() {
        val offset = Inertializer("test", 10.0)
        offset.absorb(4.0, -30.0, 0L)
        val w = 2.0 * Math.PI / 0.15
        for (at in 0..500 step 10) {
            val s = at / 1000.0
            assertEquals(Math.exp(-w * s) * (4.0 + (-30.0 + w * 4.0) * s), offset.value(at * ms), 1e-12)
        }
        assertTrue(offset.isDone(500 * ms, 1e-3))
        assertFalse(offset.isDone(50 * ms, 1e-3))
        // A second switch adds to what is left of the first.
        val left = offset.value(20 * ms)
        offset.absorb(1.0, 0.0, 20 * ms)
        assertEquals(left + 1.0, offset.value(20 * ms), 1e-12)
    }

    @Test
    fun inertializerBudgetFailsInStrictModeOnly() {
        val offset = Inertializer("HomeScale ownership", InertialBudgets.HOME_SCALE_OWNERSHIP)
        offset.absorb(0.12, 0.0, 0L)
        assertThrows(DirectorViolation::class.java) { offset.absorb(0.05, 0.0, ms) }
        DirectorChecks.strict = false
        val count = DirectorChecks.violations
        Inertializer("pivot", InertialBudgets.HOME_SCALE_PIVOT).absorb(31.0, 0.0, 0L)
        assertEquals(count + 1, DirectorChecks.violations)
        Inertializer("seam", InertialBudgets.WINDOW_SEAM).absorb(1e6, 0.0, 0L)
        assertEquals(count + 1, DirectorChecks.violations)
    }

    @Test
    fun commandsDatedBeforeTheLastOneHappenAtTheLastOne() {
        val channel = Channel(0)
        channel.animTo(100.0, Spring(0.3, 1.0), 50 * ms)
        channel.animTo(0.0, Spring(0.3, 1.0), 20 * ms)
        assertEquals(0.0, channel.value(50 * ms), 0.0)
        assertEquals(0.0, channel.value(10 * ms), 0.0)
    }
}
