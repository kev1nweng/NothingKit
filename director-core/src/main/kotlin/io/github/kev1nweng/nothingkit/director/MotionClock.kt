package io.github.kev1nweng.nothingkit.director

/**
 * The one clock every channel runs on (plan §2.5).
 *
 * It advances by the real time between frames, but by no more than [maxFrameIntervals] frame
 * intervals per frame: a stalled frame then costs a pause instead of a jump along every curve.
 * What it withholds is its debt to real time; once that passes [maxDebtNanos] it is paid at once
 * (the motion catches up, [caughtUp] says so for the journal), so motion never trails real time
 * by more than that. The animator duration scale divides the advance; at scale 0 there is no
 * motion to slow down, the clock runs at real speed and [animationsOff] turns `animTo` into
 * jumps. All times are nanoseconds; motion time starts at 0 on the first frame.
 */
class MotionClock(
    val maxFrameIntervals: Double = MAX_FRAME_INTERVALS,
    val maxDebtNanos: Long = MAX_DEBT_NANOS,
) {
    var animationScale = 1.0
        set(value) {
            require(value >= 0.0 && value.isFinite())
            field = value
        }

    val animationsOff get() = animationScale == 0.0

    /** Motion time of the last frame. */
    var motionNanos = 0L
        private set

    /** Real time of the last frame. */
    var realNanos = 0L
        private set

    /** Real time withheld so far and not yet paid back. */
    var debtNanos = 0L
        private set

    /** Whether the last frame paid the debt, and how much. */
    var caughtUp = false
        private set
    var paidNanos = 0L
        private set

    private var started = false
    private var previousMotion = 0L
    private var cap = 0L

    /** A frame at [realNanos], [frameIntervalNanos] after the display's previous one; returns its motion time. */
    fun frame(realNanos: Long, frameIntervalNanos: Long): Long {
        require(frameIntervalNanos > 0L)
        cap = (maxFrameIntervals * frameIntervalNanos).toLong()
        caughtUp = false
        paidNanos = 0L
        if (!started) {
            started = true
            this.realNanos = realNanos
            return motionNanos
        }
        val real = (realNanos - this.realNanos).coerceAtLeast(0L)
        var advance = minOf(real, cap)
        debtNanos += real - advance
        if (debtNanos > maxDebtNanos) {
            advance += debtNanos
            paidNanos = debtNanos
            debtNanos = 0L
            caughtUp = true
        }
        previousMotion = motionNanos
        motionNanos += scaled(advance)
        this.realNanos = maxOf(realNanos, this.realNanos)
        return motionNanos
    }

    /**
     * The only conversion from real (event) time to motion time. An event before the last frame
     * lands between the last two frames; a time after it (an out-of-frame evaluation) advances
     * under the same per-frame cap, so the next frame is never before it.
     */
    fun motionAt(realNanos: Long): Long {
        if (!started) return motionNanos
        val d = realNanos - this.realNanos
        return if (d >= 0L) motionNanos + scaled(minOf(d, cap))
        else maxOf(previousMotion, motionNanos - scaled(-d))
    }

    private fun scaled(nanos: Long): Long = if (animationScale == 0.0 || animationScale == 1.0) nanos else (nanos / animationScale).toLong()

    companion object {
        /** Plan appendix A. */
        const val MAX_FRAME_INTERVALS = 2.5
        const val MAX_DEBT_NANOS = 100_000_000L
    }
}
