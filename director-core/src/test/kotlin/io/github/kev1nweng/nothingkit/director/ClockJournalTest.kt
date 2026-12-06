package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

class ClockJournalTest {
    private val ms = 1_000_000L
    private val frame = 8_333_333L

    @Test
    fun clockFollowsRealTimeOnRegularFrames() {
        val clock = MotionClock()
        assertEquals(0L, clock.frame(5_000 * ms, frame))
        for (i in 1..100) assertEquals(i * frame, clock.frame(5_000 * ms + i * frame, frame))
        assertEquals(0L, clock.debtNanos)
    }

    @Test
    fun clockCapsAStalledFrameAndPaysItsDebtPastTheLimit() {
        val clock = MotionClock()
        val cap = (2.5 * frame).toLong()
        clock.frame(0L, frame)
        // A 60ms stall: only 2.5 frames of motion, the rest is owed.
        assertEquals(cap, clock.frame(60 * ms, frame))
        assertEquals(60 * ms - cap, clock.debtNanos)
        assertFalse(clock.caughtUp)
        assertEquals(cap + frame, clock.frame(60 * ms + frame, frame))
        // A second stall takes the debt past 100ms: motion is back on real time, and says so.
        val real = 60 * ms + frame + 90 * ms
        assertEquals(real, clock.frame(real, frame))
        assertTrue(clock.caughtUp)
        assertEquals(real - 2 * cap - frame, clock.paidNanos)
        assertEquals(0L, clock.debtNanos)
        clock.frame(real + frame, frame)
        assertFalse(clock.caughtUp)
    }

    @Test
    fun clockConvertsEventTimesOnceAndNeverRunsBackwards() {
        val clock = MotionClock()
        clock.frame(1000 * ms, frame)
        clock.frame(1000 * ms + frame, frame)
        // An event between the last two frames.
        assertEquals(frame - 3 * ms, clock.motionAt(1000 * ms + frame - 3 * ms))
        // Before the previous frame: not earlier than it.
        assertEquals(0L, clock.motionAt(900 * ms))
        // Out of frame, after the last one: under the same cap, and the next frame is not before it.
        assertEquals(frame + 2 * ms, clock.motionAt(1000 * ms + frame + 2 * ms))
        val late = clock.motionAt(1000 * ms + frame + 500 * ms)
        assertEquals(frame + (2.5 * frame).toLong(), late)
        assertTrue(clock.frame(1000 * ms + frame + 500 * ms, frame) >= late)
    }

    @Test
    fun clockDividesByTheAnimationScale() {
        val clock = MotionClock()
        clock.animationScale = 2.0
        clock.frame(0L, frame)
        assertEquals(frame / 2, clock.frame(frame, frame))
        assertEquals(frame / 2 + ms, clock.motionAt(frame + 2 * ms))
        clock.animationScale = 0.0
        assertTrue(clock.animationsOff)
        assertEquals(frame / 2 + frame, clock.frame(2 * frame, frame))
        assertThrows(IllegalArgumentException::class.java) { clock.animationScale = -1.0 }
    }

    @Test
    fun journalKeepsTheNewestRecords() {
        val journal = Journal(4)
        for (i in 0 until 10) journal.output(i * ms, i, i * 0.5, -i.toDouble())
        assertEquals(10L, journal.written)
        assertEquals(6L, journal.first)
        assertEquals(4, journal.size)
        for (n in 6L until 10L) {
            assertEquals(Journal.OUTPUT, journal.kind(n))
            assertEquals(n * ms, journal.time(n))
            assertEquals(n.toInt(), journal.id(n))
            assertEquals(n * 0.5, journal.double0(n), 0.0)
        }
        assertThrows(IndexOutOfBoundsException::class.java) { journal.kind(5) }
        assertThrows(IndexOutOfBoundsException::class.java) { journal.kind(10) }
    }

    @Test
    fun journalTextReadsBackBitForBit() {
        val journal = Journal(8)
        journal.event(1L, 3, l0 = -7L, l1 = Long.MAX_VALUE, a = 0.1, b = -0.0, c = 1e-320)
        journal.frame(2L, 123456789L, frame)
        journal.output(2L, 5, 1.0 / 3.0, Double.MIN_VALUE)
        journal.evaluation(3L, 5, Double.NaN, Double.NEGATIVE_INFINITY)
        journal.jump(4L, 2, Reason.SETTLED, 0.019, 0.0)
        journal.seam(5L, 2, Reason.VELOCITY_TRIMMED, 18.75, 4.2)
        journal.inertial(6L, 0, -0.03, 0.12)
        journal.catchUp(7L, 104 * ms)
        journal.event(8L, 0)
        journal.event(9L, 1, c = -0.0)
        val text = journal.toString()
        assertEquals("nkj1 2 8", text.lineSequence().first())
        assertTrue("compact: zero fields are left out", text.contains("\nE 8 0\n"))
        val parsed = Journal.parse(text)
        assertEquals(journal.first, parsed.first)
        assertEquals(journal.written, parsed.written)
        for (n in journal.first until journal.written) {
            assertEquals(journal.kind(n), parsed.kind(n))
            assertEquals(journal.time(n), parsed.time(n))
            assertEquals(journal.id(n), parsed.id(n))
            assertEquals(journal.long0(n), parsed.long0(n))
            assertEquals(journal.long1(n), parsed.long1(n))
            assertEquals(journal.double0(n).toRawBits(), parsed.double0(n).toRawBits())
            assertEquals(journal.double1(n).toRawBits(), parsed.double1(n).toRawBits())
            assertEquals(journal.double2(n).toRawBits(), parsed.double2(n).toRawBits())
        }
        assertEquals(text, parsed.toString())
        assertThrows(IllegalArgumentException::class.java) { Journal.parse("nkj1 0 2\nE 1 0\n") }
        assertThrows(IllegalArgumentException::class.java) { Journal.parse("hello") }
    }

    /** Plan §2.1 rule 2: the hot path (commands, evaluation, journaling) allocates nothing. */
    @Test
    fun hotPathDoesNotAllocate() {
        val threads = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        val journal = Journal(1024)
        val clock = MotionClock()
        val position = Channel(0, journal, Inertializer("test", Double.POSITIVE_INFINITY))
        val alpha = BoundedChannel(1, 0.0, 1.0, journal)
        val mapped = BoundedChannel(2, 0.0, 1.0, journal)
        val dynamics = arrayOf(Spring(0.3, 0.8), Spring(0.48, 1.12), FittedSpring(), Timed(0.35, Easings.Smoothstep), Timed(0.5, Easings.EaseOutExpo))
        val bounded = arrayOf(Spring(0.3, 1.0), Spring(0.48, 1.12), FittedSpring(), Timed(0.35, Easings.Smoothstep))
        mapped.animTo(0.0, Mapped(position, RampCurve(0.0, 0.0, 500.0, 1.0, Easings.Smoothstep)), 0L)
        var real = 0L
        var sink = 0.0
        fun run(frames: Int) {
            for (i in 0 until frames) {
                real += frame + (i % 7) * 400_000L
                val t = clock.frame(real, frame)
                journal.frame(t, real, frame)
                when (i % 40) {
                    0 -> position.animTo((i % 9) * 100.0, dynamics[i % dynamics.size], t)
                    7 -> alpha.animTo((i % 3) / 2.0, bounded[i % bounded.size], t)
                    20, 21, 22, 23 -> position.track(position.value(t) + 3.0, t)
                    24 -> position.animTo(0.0, dynamics[2], t)
                    30 -> alpha.track(alpha.value(t), t)
                    31 -> alpha.track(0.5, t)
                    33 -> alpha.jump(0.25, Reason.FIRST_CUSTOM, t)
                }
                journal.output(t, 0, position.value(t), position.velocity(t))
                journal.output(t, 1, alpha.value(t), alpha.velocity(t))
                journal.output(t, 2, mapped.value(t), mapped.velocity(t))
                sink += position.speedBound(t) + alpha.accelBound(t) + if (position.isDone(t, 0.5)) 1.0 else 0.0
            }
        }
        run(20_000)
        val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
        run(200_000)
        val allocated = threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
        assertTrue("sink $sink", sink.isFinite())
        // Not zero: the JVM itself allocates a little on this thread (class loading on a first
        // path, the measurement). A single boxed double per frame would be 4.8 MB.
        assertTrue("allocated $allocated bytes over 200000 frames", allocated < 64 * 1024)
    }
}
