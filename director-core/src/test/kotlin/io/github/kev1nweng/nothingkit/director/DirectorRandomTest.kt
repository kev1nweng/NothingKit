package io.github.kev1nweng.nothingkit.director

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Arbitrary event sequences, most of them impossible on a phone: whatever arrives, the regions
 * stay consistent and come to rest once events stop (plan §8.1, invariants 5, 6 and 8).
 */
class DirectorRandomTest {
    private val external = Ev.values().filter {
        it != Ev.ARRIVED && it != Ev.SUCCESSOR_TIMEOUT && it != Ev.GESTURE_SUPERSEDED && it != Ev.GESTURE_WATCHDOG && it != Ev.RECORD_WATCHDOG
    } + Ev.ARRIVED

    /** Mostly one task, so the multi-event paths on a single window (a caught launch) come up. */
    private fun task(random: Random) = if (random.nextInt(10) < 6) 1 else random.nextInt(7) - 1

    private fun run(seed: Long, length: Int, journal: Journal? = null): Director {
        val random = Random(seed)
        val d = Director(journal)
        val e = Event()
        var now = 0L
        d.step(e.set(Ev.INIT, now, arg = LauncherState.NORMAL.ordinal, flag = random.nextBoolean()))
        repeat(length) { n ->
            now += random.nextInt(60) * 1_000_000L
            val type = external[random.nextInt(external.size)]
            val arg = when (type) {
                Ev.INIT, Ev.STATE_TRANSITION, Ev.STATE_SETTLED -> random.nextInt(LauncherState.values().size)
                Ev.END_TARGET -> random.nextInt(EndTarget.values().size)
                Ev.CLOSE_STARTED -> random.nextInt(CloseKind.values().size)
                else -> random.nextInt(2)
            }
            // Restarts and screen-offs wipe everything: keep them rare so sequences get deep.
            if ((type == Ev.INIT || type == Ev.SCREEN_OFF || type == Ev.LAUNCHER_DESTROYED || type == Ev.CONFIG_CHANGED) && random.nextInt(6) != 0) {
                return@repeat
            }
            d.step(e.set(type, now, task(random), arg, random.nextInt(4) != 0))
            if (random.nextInt(3) == 0) d.poll(now)
            check(d, "seed $seed step $n $type")
        }
        // Events stop: lift the finger, end the host's own gestures, let time pass.
        d.step(e.set(Ev.SCREEN_ON, now))
        d.step(e.set(Ev.SWIPE_RELEASE, now))
        d.step(e.set(Ev.HOME_SWIPE_END, now))
        d.step(e.set(Ev.BACK_FINISHED, now))
        for (ms in longArrayOf(49, 50, 999, 1000, 4999, 5000, 6000, 12000)) {
            d.poll(now + ms * 1_000_000L)
            check(d, "seed $seed settling at $ms ms")
        }
        assertTrue("seed $seed: ${d.gesture}, ${d.recordCount} records left", d.isQuiet)
        val rest = d.demand
        assertTrue("seed $seed: rests at $rest", rest == HomeDemand.HOME || rest == HomeDemand.PARKED || rest == HomeDemand.PASS_THROUGH || rest == HomeDemand.OVERVIEW)
        return d
    }

    private fun check(d: Director, where: String) {
        assertTrue("$where: ${d.managedCount} managed", d.managedCount <= Director.MAX_MANAGED)
        assertTrue("$where: ${d.recordCount} records", d.recordCount <= 12)
        var seen = 0
        for (task in -1..5) if (d.recordState(task) != RecordState.ABSENT) seen++
        // One record per task: every record is found under its own task id.
        assertEquals(where, d.recordCount, seen)
        val demand = d.demand
        if (d.screenOff) assertEquals(where, HomeDemand.HOLD, demand)
        var opening = false
        val dragged = if (d.gesture == Gesture.APP_SWIPE || d.gesture == Gesture.APP_LIFTED) d.gestureTask else null
        for (task in -1..5) {
            if (task == dragged) continue
            val s = d.recordState(task)
            if (s == RecordState.OPEN_FLYING || s == RecordState.OPEN_AWAIT || s == RecordState.OPEN_TRACKING || s == RecordState.UNMANAGED_OPENING) opening = true
        }
        // Row 3: while anything opens (not the window under the finger), the home screen is never asked home, to peek or to park.
        if (opening) assertTrue("$where: $demand while opening", demand == HomeDemand.AWAY || demand == HomeDemand.PASS_THROUGH || demand == HomeDemand.HOLD)
        if (demand == HomeDemand.PARKED) assertTrue(where, d.covered && d.gesture == Gesture.NONE && d.managedCount == 0)
        if (demand == HomeDemand.PEEK) assertTrue(where, d.gesture == Gesture.APP_SWIPE || d.gesture == Gesture.APP_LIFTED)
    }

    @Test
    fun anySequenceStaysConsistentAndComesToRest() {
        for (seed in 1L..3000L) run(seed, 120)
    }

    @Test
    fun longSequences() {
        for (seed in 1L..40L) run(seed, 5000)
    }

    @Test
    fun theSameEventsGiveTheSameJournal() {
        val a = Journal(100_000)
        val b = Journal(100_000)
        run(77L, 2000, a)
        run(77L, 2000, b)
        assertEquals(a.toString(), b.toString())
    }

    /** The sequences reach every record state, gesture state and demand. */
    @Test
    fun randomSequencesReachEveryState() {
        val records = HashSet<RecordState>()
        val gestures = HashSet<Gesture>()
        val demands = HashSet<HomeDemand>()
        for (seed in 1L..200L) {
            val random = Random(seed)
            val d = Director()
            val e = Event()
            var now = 0L
            repeat(400) {
                now += random.nextInt(60) * 1_000_000L
                val type = external[random.nextInt(external.size)]
                if ((type == Ev.INIT || type == Ev.SCREEN_OFF || type == Ev.LAUNCHER_DESTROYED || type == Ev.CONFIG_CHANGED) && random.nextInt(6) != 0) return@repeat
                val arg = when (type) {
                    Ev.INIT, Ev.STATE_TRANSITION, Ev.STATE_SETTLED -> random.nextInt(LauncherState.values().size)
                    Ev.END_TARGET -> random.nextInt(EndTarget.values().size)
                    Ev.CLOSE_STARTED -> random.nextInt(CloseKind.values().size)
                    else -> random.nextInt(2)
                }
                d.step(e.set(type, now, task(random), arg, random.nextInt(4) != 0))
                for (task in -1..5) records += d.recordState(task)
                gestures += d.gesture
                demands += d.demand
            }
        }
        assertEquals(RecordState.values().toSet(), records)
        assertEquals(Gesture.values().toSet(), gestures)
        assertEquals(HomeDemand.values().toSet(), demands)
    }
}
