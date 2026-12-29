package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs

/**
 * One value the host writes from many places (the recents cards' scale, translation, fullscreen
 * progress…), shown continuous whoever writes it (plan §5.6, Cards).
 *
 * The host moves such a value with animators that each start from wherever they like, sets it
 * outright when a state ends (`setState`), resets it when a gesture is cut, and ends animators
 * early (`end()` jumps to the end value): every one of those writes is a jump on screen if shown
 * as is. Here the shown value is the host's plus an [Inertializer] offset: a write that does not
 * continue the host's motion is absorbed (the offset takes the difference, so position stays) and
 * the next write tells the host's new speed, which the offset's velocity takes too (so speed
 * stays); the offset then decays on its critically damped spring, and the shown value lands on the
 * host's.
 *
 * Which writes continue the host's motion is the caller's to say ([Writer]): an animator in one of
 * its regular frames moves the value as designed, however fast (an easeOutExpo's first frame from
 * rest is a step of a tenth of its distance), so it is never absorbed; anything else (a direct set,
 * an animator's `end()`, a controller scrubbed by touch) is absorbed when it lands farther than
 * [jump] from where the host's last motion was heading. Since telling the writer costs a stack
 * walk, [needsWriter] says first whether a write needs it.
 *
 * Writes of one frame (same [write] time) are each decided as if it were the frame's only one: the
 * state is put back to the frame's start before each, so only the last counts. Two animators
 * writing the same property in one frame (a launch from recents and the state's animation both
 * set the cards' scale) read as a jump at every second write otherwise, and the absorbed offsets
 * piled up: the cards grew to 4.8× while the host's value shrank. Not thread-safe (main thread).
 */
class HostFollow(val site: String, private val jump: Double, response: Double = Inertializer.RESPONSE) {
    enum class Writer { ANIMATOR, OTHER }

    private val offset = Inertializer(site, Double.POSITIVE_INFINITY, response)

    /** The host's last value and the frame it was written in. */
    var host = Double.NaN
        private set
    private var hostT = 0L

    /** The frame before [hostT]'s value, and the host's speed (per second) carried into [hostT]'s frame. */
    private var prevHost = Double.NaN
    private var prevT = 0L
    private var hostV = 0.0

    /** A jump was absorbed in frame [jumpT]; the next frame's speed is still to be matched. */
    private var jumpT = -1L
    private var speedBeforeJump = 0.0

    /** Jumps absorbed so far (journal / trace). */
    var absorbed = 0
        private set

    /** The frame whose start [saved] holds (−1: none), and that state. */
    private var frameT = -1L
    private val savedOffset = SpringState()
    private val saved = DoubleArray(5)
    private val savedL = LongArray(3)
    private var savedAbsorbed = 0

    /** Before a frame's first write: its starting state. Before every later one: back to it. */
    private fun frameStart(timeNanos: Long) {
        if (timeNanos == frameT) {
            offset.restore(savedOffset)
            host = saved[0]; prevHost = saved[1]; hostV = saved[2]; speedBeforeJump = saved[3]
            hostT = savedL[0]; prevT = savedL[1]; jumpT = savedL[2]
            absorbed = savedAbsorbed
            return
        }
        frameT = timeNanos
        offset.save(savedOffset)
        saved[0] = host; saved[1] = prevHost; saved[2] = hostV; saved[3] = speedBeforeJump
        savedL[0] = hostT; savedL[1] = prevT; savedL[2] = jumpT
        savedAbsorbed = absorbed
    }

    /** Where the host's motion was heading at [timeNanos] (the last frame's speed carried on). */
    private fun reference(timeNanos: Long, speed: Double): Double {
        if (timeNanos == hostT) return host
        val dt = (timeNanos - hostT) / 1e9
        // Not written for longer than a frame and a half: the value stood still on screen.
        return if (dt <= MAX_PREDICT_S) host + speed * dt else host
    }

    /** The host's speed as of a write in a new frame at [timeNanos] (the last frame's step), or the speed kept over a jump. */
    private fun speedAt(timeNanos: Long): Double {
        if (timeNanos == hostT) return hostV
        if (hostT == jumpT) return speedBeforeJump
        val dt = (hostT - prevT) / 1e9
        return if (dt > 0 && dt <= MAX_PREDICT_S) (host - prevHost) / dt else 0.0
    }

    /** Whether [value] written at [timeNanos] lands farther than [jump] off the host's motion: [write] needs its [Writer]. */
    fun needsWriter(value: Double, timeNanos: Long): Boolean {
        if (!host.isNaN()) frameStart(timeNanos)
        if (host.isNaN() || (timeNanos != hostT && hostT == jumpT)) return false
        return isJump(value, reference(timeNanos, speedAt(timeNanos)))
    }

    /**
     * Off both the host's last value and where its motion was heading: a write that stays where
     * the host was (an animator's end value set again by the state) or carries its motion on is
     * no jump, however fast the host had moved.
     */
    private fun isJump(value: Double, reference: Double): Boolean =
        abs(value - host) > jump && abs(value - reference) > jump

    /** The last absorbed jump, for the trace: from the shown value, the host's value before, its speed (/s). */
    var lastJump = ""
        private set

    /**
     * The host writes [value] at [timeNanos] (the frame's time); returns the value to show.
     * [writer] matters only when [needsWriter] said so.
     */
    fun write(value: Double, timeNanos: Long, writer: Writer = Writer.OTHER): Double {
        if (host.isNaN()) {
            reset(value, timeNanos)
            return value
        }
        frameStart(timeNanos)
        if (timeNanos != hostT) {
            if (hostT == jumpT) {
                // The first frame after a jump tells the host's new speed: the offset's velocity
                // takes the change, so the shown speed carries on; no second jump is read here.
                val dt = (timeNanos - hostT) / 1e9
                val newV = if (dt > 0 && dt <= MAX_PREDICT_S) (value - host) / dt else 0.0
                offset.absorb(0.0, speedBeforeJump - newV, hostT)
                hostV = newV
                jumpT = -1
                prevHost = host; prevT = hostT
                host = value; hostT = timeNanos
                return shown(timeNanos)
            }
            hostV = speedAt(timeNanos)
            prevHost = host; prevT = hostT
        }
        val ref = reference(timeNanos, hostV)
        val e = value - ref
        if (writer == Writer.OTHER && isJump(value, ref)) {
            lastJump = "from %.4f (host %.4f, %.3f/s, %.1f ms) to %.4f".format(ref, host, hostV, (timeNanos - hostT) / 1e6, value)
            offset.absorb(-e, 0.0, timeNanos)
            if (jumpT != timeNanos) speedBeforeJump = hostV
            jumpT = timeNanos
            absorbed++
        }
        host = value
        hostT = timeNanos
        return shown(timeNanos)
    }

    fun shown(timeNanos: Long): Double = if (host.isNaN()) host else host + offset.value(timeNanos)

    /**
     * What was on screen until now was at [value], not where this follower had it (a card taking
     * over from its window): shown from there at [timeNanos], after that frame's [write].
     */
    fun showFrom(value: Double, timeNanos: Long) {
        if (!host.isNaN()) offset.absorb(value - shown(timeNanos), 0.0, timeNanos)
    }

    /** Whether the shown value still differs from the host's by more than [threshold]. */
    fun isActive(timeNanos: Long, threshold: Double): Boolean = !offset.isDone(timeNanos, threshold)

    /** Nothing to hide (the cards aren't shown): the host's value as is from now on. */
    fun reset(value: Double, timeNanos: Long) {
        offset.clear()
        frameT = -1L
        host = value; hostT = timeNanos; prevHost = value; prevT = timeNanos
        hostV = 0.0
        jumpT = -1
    }

    companion object {
        /**
         * The host's motion is carried over gaps up to this (a frame and a half at 60 Hz); a value
         * not written for longer stood still on screen, and its speed is taken as 0.
         */
        const val MAX_PREDICT_S = 0.025
    }
}
