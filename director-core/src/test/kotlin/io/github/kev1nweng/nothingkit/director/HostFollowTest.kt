package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostFollowTest {
    private val frame = 8_333_333L // 120 Hz

    private fun t(i: Int) = i * frame

    /** Largest frame-to-frame change of the shown value's step (a jump or a kink shows up here). */
    private fun maxKink(shown: List<Double>): Double =
        (2 until shown.size).maxOf { abs((shown[it] - shown[it - 1]) - (shown[it - 1] - shown[it - 2])) }

    @Test
    fun directSetMidMotionKeepsPositionAndSpeed() {
        val f = HostFollow("test", jump = 0.01)
        val shown = ArrayList<Double>()
        // The host moves at 1 / s, then a direct set lands 0.2 off and it carries on from there.
        val a = HostFollow.Writer.ANIMATOR
        for (i in 0..20) shown += f.write(i * frame / 1e9, t(i), a)
        f.write(0.2 + 21 * frame / 1e9, t(21), HostFollow.Writer.OTHER).also { shown += it }
        for (i in 22..80) shown += f.write(0.2 + i * frame / 1e9, t(i), a)
        assertEquals(1, f.absorbed.toLong())
        // Continuous in speed: what is left is the offset spring's own start (ω² · 0.2 · dt²).
        assertTrue("kink ${maxKink(shown)}", maxKink(shown) < 0.015)
        // Lands on the host's.
        assertEquals(0.2 + 80 * frame / 1e9, shown.last(), 1e-3)
    }

    @Test
    fun setStateAtRestDecaysWithoutStepping() {
        val f = HostFollow("test", jump = 0.01)
        val shown = ArrayList<Double>()
        // An animation cut halfway, then the state's non-animated set to its end.
        for (i in 0..10) shown += f.write(0.5 + 0.02 * i, t(i), HostFollow.Writer.ANIMATOR)
        for (i in 11..60) shown += f.write(1.0, t(i))
        val steps = (1 until shown.size).map { shown[it] - shown[it - 1] }
        assertTrue("never turns back", steps.all { it >= -1e-9 })
        assertTrue("no step: ${maxKink(shown)}", maxKink(shown) < 0.015)
        assertEquals(1.0, shown.last(), 1e-3)
    }

    @Test
    fun animatorStartFromRestIsNotSoftened() {
        val f = HostFollow("test", jump = 0.01)
        for (i in 0..5) f.write(0.0, t(i))
        // easeOutExpo over 500 ms from 0 to 1: its first frame is a 0.11 step.
        for (i in 6..70) {
            val p = ((i - 5) * frame / 1e9 / 0.5).coerceAtMost(1.0)
            val v = 1 - 2.0.pow(-10 * p)
            val w = if (f.needsWriter(v, t(i))) HostFollow.Writer.ANIMATOR else HostFollow.Writer.OTHER
            assertEquals(v, f.write(v, t(i), w), 1e-12)
        }
        assertEquals(0, f.absorbed.toLong())
    }

    @Test
    fun animatorEndJumpIsAbsorbed() {
        val f = HostFollow("test", jump = 0.01)
        for (i in 0..10) f.write(0.05 * i, t(i), HostFollow.Writer.ANIMATOR)
        // end(): straight to the end value from a direct call.
        val shownAtEnd = f.write(1.0, t(11), HostFollow.Writer.OTHER)
        assertEquals(0.55, shownAtEnd, 1e-9)
        assertTrue(f.isActive(t(12), 1e-3))
        assertTrue(!f.isActive(t(11) + 1_000_000_000L, 1e-3))
    }

    @Test
    fun writesOfOneFrameAreMeasuredOnce() {
        val f = HostFollow("test", jump = 0.01)
        for (i in 0..10) f.write(0.0, t(i))
        f.write(0.5, t(11))
        // The same value again in the same frame (a second writer agreeing) is no new jump.
        f.write(0.5, t(11))
        assertEquals(1, f.absorbed.toLong())
        assertEquals(0.0, f.shown(t(11)), 1e-9)
    }

    @Test
    fun smallDirectStepsPassAsIs() {
        val f = HostFollow("test", jump = 0.01)
        // A touch-scrubbed controller: uneven but small steps.
        var v = 0.0
        for (i in 0..50) {
            v += if (i % 3 == 0) 0.008 else 0.002
            assertEquals(v, f.write(v, t(i)), 1e-12)
        }
    }

    @Test
    fun resetShowsTheHostAtOnce() {
        val f = HostFollow("test", jump = 0.01)
        for (i in 0..10) f.write(0.0, t(i))
        f.write(1.0, t(11))
        f.reset(1.0, t(12))
        assertEquals(1.0, f.shown(t(12)), 1e-12)
    }

    @Test
    fun twoWritersInOneFrameShowTheLast() {
        val f = HostFollow("test", jump = 0.006)
        val shown = ArrayList<Double>()
        for (i in 0..5) shown += f.write(1.0, t(i))
        // Each frame one animator writes a rising value, then another the falling one that stays.
        for (i in 6..60) {
            val k = i - 5
            f.write(1.0 + 0.03 * k, t(i), HostFollow.Writer.ANIMATOR)
            val last = 1.0 - 0.003 * k
            val w = if (f.needsWriter(last, t(i))) HostFollow.Writer.OTHER else HostFollow.Writer.ANIMATOR
            shown += f.write(last, t(i), w)
            assertEquals(last, shown.last(), 1e-9)
        }
        assertEquals(0, f.absorbed.toLong())
    }

    @Test
    fun aJumpLaterInTheFrameIsStillAbsorbedOnce() {
        val f = HostFollow("test", jump = 0.01)
        for (i in 0..10) f.write(0.0, t(i))
        // A frame with a regular write, then a direct set far off: one absorption, shown stays.
        f.write(0.0, t(11), HostFollow.Writer.ANIMATOR)
        val s = f.write(1.0, t(11), HostFollow.Writer.OTHER)
        assertEquals(0.0, s, 1e-9)
        assertEquals(1, f.absorbed.toLong())
        val s2 = f.write(1.0, t(11), HostFollow.Writer.OTHER)
        assertEquals(0.0, s2, 1e-9)
        assertEquals(1, f.absorbed.toLong())
    }

    /** A masked card taking over from its window 37 px beside it (the privacy trace at 426766). */
    @Test
    fun takingOverStartsWhereTheWindowWasAndLandsOnTheHost() {
        val f = HostFollow("t", 48.0)
        val frame = 8_333_333L
        for (i in 0..5) f.write(630.0, i * frame, HostFollow.Writer.ANIMATOR)
        f.write(522.0, 6 * frame)
        f.showFrom(592.5, 6 * frame)
        org.junit.Assert.assertEquals(592.5, f.shown(6 * frame), 1e-6)
        var last = 592.5
        for (i in 7..120) {
            val v = f.write(522.0, i * frame)
            org.junit.Assert.assertTrue("frame $i: $last → $v", kotlin.math.abs(v - last) < 12)
            last = v
        }
        org.junit.Assert.assertEquals(522.0, last, 0.5)
    }
}
