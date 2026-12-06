package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RandomSequenceTest {
    /** Plan §8.1 invariants 1 and 2 over seeded random sequences; a failure prints its minimal sequence. */
    @Test
    fun invariantsHoldOverRandomSequences() {
        for (seed in 1L..SEEDS) {
            val ops = SequenceHarness.generate(seed, LENGTH)
            val failure = SequenceHarness.run(ops) ?: continue
            val minimal = SequenceHarness.shrink(ops)
            fail("seed $seed: $failure\nminimal sequence (${minimal.size} of ${ops.size} steps): ${SequenceHarness.run(minimal)}\n${SequenceHarness.describe(minimal)}")
        }
    }

    /** The sequences do reach the hard parts: every break kind, stalls, catch-ups. */
    @Test
    fun randomSequencesCoverEveryKindOfRecord() {
        val kinds = HashMap<Byte, Int>()
        val reasons = HashSet<Long>()
        for (seed in 1L..40L) {
            val journal = record(SequenceHarness.generate(seed, LENGTH)).journal
            for (n in journal.first until journal.written) {
                kinds.merge(journal.kind(n), 1, Int::plus)
                if (journal.kind(n) == Journal.JUMP || journal.kind(n) == Journal.SEAM) reasons += journal.long0(n)
            }
        }
        for (kind in byteArrayOf(Journal.EVENT, Journal.FRAME, Journal.OUTPUT, Journal.JUMP, Journal.SEAM, Journal.INERTIAL, Journal.CATCH_UP)) {
            assertTrue("no ${kind.toInt().toChar()} records", (kinds[kind] ?: 0) > 0)
        }
        for (reason in intArrayOf(Reason.TRACK_START, Reason.TIMED_START, Reason.VELOCITY_TRIMMED, Rig.REASON_TEST)) {
            assertTrue("no ${Reason.name(reason)}", reason.toLong() in reasons)
        }
    }

    @Test
    fun aValueGlitchIsCaughtAndShrunkToItsCause() {
        val minimal = shrunk(Fault.VALUE_GLITCH, "value")
        // Two far animTo on the position and the frame that shows the glitch.
        assertEquals(SequenceHarness.describe(minimal), 3, minimal.size)
        assertEquals(2, minimal.count { it is Op.Anim && it.channel == 0 })
        assertTrue(minimal.last() is Op.Frame)
    }

    @Test
    fun aVelocityGlitchIsCaughtAndShrunkToItsCause() {
        val minimal = shrunk(Fault.VELOCITY_GLITCH, "velocity")
        assertEquals(SequenceHarness.describe(minimal), 2, minimal.size)
        assertTrue(minimal[0] is Op.Anim && (minimal[0] as Op.Anim).channel == 1)
        assertTrue(minimal[1] is Op.Frame)
    }

    @Test
    fun aValueOutOfRangeIsCaughtAndShrunkToItsCause() {
        val minimal = shrunk(Fault.OUT_OF_RANGE, "range")
        // The shrinker removes and simplifies steps but never invents one, so a slow fade into
        // the faulty zone keeps the frames it needs to get there.
        assertTrue(SequenceHarness.describe(minimal), minimal.size <= 3)
        assertTrue(minimal.last() is Op.Frame)
    }

    /** A run rebuilt from its journal's text writes the same journal, bit for bit. */
    @Test
    fun aJournalReplaysToTheSameOutputs() {
        for (seed in 1L..20L) {
            val text = record(SequenceHarness.generate(seed, LENGTH)).journal.toString()
            assertEquals("seed $seed", text, Rig.replay(Journal.parse(text)).journal.toString())
        }
    }

    private fun shrunk(fault: Fault, invariant: String): List<Op> {
        for (seed in 1L..SEEDS) {
            val ops = SequenceHarness.generate(seed, LENGTH)
            val failure = SequenceHarness.run(ops, fault) ?: continue
            assertEquals(invariant, failure.invariant)
            val minimal = SequenceHarness.shrink(ops, fault)
            val again = SequenceHarness.run(minimal, fault)
            assertNotNull(again)
            assertEquals(invariant, again!!.invariant)
            assertEquals("fails on its last step", minimal.size - 1, again.index)
            assertNull("the fault is what fails, not the sequence", SequenceHarness.run(minimal))
            return minimal
        }
        throw AssertionError("$fault never showed in $SEEDS seeds")
    }

    /** Runs [ops] with frame outputs journaled and no checks. */
    private fun record(ops: List<Op>): Rig {
        // The checked run journals the same records; its rig is not exposed, so run it plainly.
        val rig = Rig()
        var real = 0L
        for (op in ops) {
            when (op) {
                is Op.Frame -> {
                    real += op.realDt
                    rig.output(rig.frame(real))
                }
                is Op.Anim -> rig.command(Rig.ANIM, op.channel, op.dynamics % Rig.MENUS[op.channel].size, if (op.channel == 0) (2.0 * op.unit - 1.0) * Rig.POSITION else op.unit, rig.eventTime(real + op.lead))
                is Op.Track -> {
                    val t = rig.eventTime(real + op.lead)
                    val ch = rig.channels[op.channel]
                    // Plain absolute samples from where it is: enough to exercise replay.
                    val value = if (op.channel == 0) ch.value(t) + op.delta * 20.0 else if (ch.isTracking) (ch.target + op.delta * 0.05).coerceIn(0.0, 1.0) else ch.value(t)
                    rig.command(Rig.TRACK, op.channel, 0, value, t)
                }
                is Op.Jump -> rig.command(Rig.JUMP, op.channel, Rig.REASON_TEST, if (op.channel == 0) (2.0 * op.unit - 1.0) * Rig.POSITION else op.unit, rig.eventTime(real + op.lead))
            }
        }
        return rig
    }

    private companion object {
        const val SEEDS = 400L
        const val LENGTH = 300
    }
}
