package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs
import kotlin.random.Random

/**
 * Random command sequences against channels, with the invariants of plan §8.1 checked at every
 * command and frame, and a failing sequence shrunk to a minimal one. This slice checks
 * invariants 1 (value and velocity continuous unless a reasoned break was journaled) and 2
 * (bounded values in range); the rig grows with the core.
 */

/** One generated step. Values are relative, so any subsequence is still a valid sequence. */
sealed interface Op {
    /** A frame [realDt] ns of real time after the previous one. */
    data class Frame(val realDt: Long) : Op

    /** `animTo` the point [unit] of the channel's range on its [dynamics]-th dynamics, [lead] ns after the last frame. */
    data class Anim(val channel: Int, val unit: Double, val dynamics: Int, val lead: Long) : Op

    /** A tracked sample: [delta] of the channel's step from where it is. */
    data class Track(val channel: Int, val delta: Double, val lead: Long) : Op

    data class Jump(val channel: Int, val unit: Double, val lead: Long) : Op
}

/** A deliberately broken read, to prove the checks and the shrinker work. */
enum class Fault { NONE, VALUE_GLITCH, VELOCITY_GLITCH, OUT_OF_RANGE }

class Failure(val index: Int, val invariant: String, val message: String) {
    override fun toString() = "op $index: $invariant: $message"
}

/**
 * The channels under test: 0 an unbounded position (±[POSITION]) with an inertializer, 1 a
 * bounded alpha, 2 a bounded value mapped from channel 0. Commands are journaled as events, so
 * [replay] can rebuild a run from a journal's text.
 */
class Rig {
    val journal = Journal(1 shl 16)
    val clock = MotionClock()
    val position = Channel(0, journal, Inertializer("harness", Double.POSITIVE_INFINITY))
    val alpha = BoundedChannel(1, 0.0, 1.0, journal)
    val mapped = BoundedChannel(2, 0.0, 1.0, journal)
    val channels = arrayOf(position, alpha, mapped)
    var lastEvent = 0L
        private set

    init {
        clock.frame(0L, INTERVAL)
        position.jump(0.0, REASON_SETUP, 0L)
        alpha.jump(0.0, REASON_SETUP, 0L)
        mapped.jump(CURVE.value(0.0), REASON_SETUP, 0L)
        mapped.animTo(0.0, Mapped(position, CURVE), 0L)
    }

    /** Motion time of an event at [realNanos]; events never run backwards. */
    fun eventTime(realNanos: Long): Long = maxOf(lastEvent, clock.motionAt(realNanos))

    fun command(type: Int, channel: Int, aux: Int, value: Double, t: Long) {
        journal.event(t, type, l0 = channel.toLong(), l1 = aux.toLong(), a = value)
        lastEvent = t
        val ch = channels[channel]
        when (type) {
            ANIM -> ch.animTo(value, MENUS[channel][aux], t)
            TRACK -> ch.track(value, t)
            JUMP -> ch.jump(value, aux, t)
            else -> error("command $type")
        }
    }

    fun frame(realNanos: Long): Long {
        val t = clock.frame(realNanos, INTERVAL)
        journal.frame(t, realNanos, INTERVAL)
        if (clock.caughtUp) journal.catchUp(t, clock.paidNanos)
        lastEvent = maxOf(lastEvent, t)
        return t
    }

    fun output(t: Long) {
        for (ch in channels) journal.output(t, ch.id, ch.value(t), ch.velocity(t))
    }

    companion object {
        const val INTERVAL = 8_333_333L
        const val POSITION = 1000.0
        const val ANIM = 1
        const val TRACK = 2
        const val JUMP = 3
        const val REASON_SETUP = Reason.FIRST_CUSTOM
        const val REASON_TEST = Reason.FIRST_CUSTOM + 1
        val CURVE = RampCurve(-POSITION, 0.0, POSITION, 1.0, Easings.Smoothstep)

        private val BOUNDED: Array<Dynamics> = arrayOf(
            Spring(0.1, 1.0), Spring(0.48, 1.12), Spring(0.336 * 0.8, 1.0), Spring(0.3, 2.0), FittedSpring(),
            Timed(0.35, Easings.Smoothstep), Timed(0.5, Easings.EaseOutExpo), Timed(0.1, Easings.Linear),
        )
        val MENUS: Array<Array<Dynamics>> = arrayOf(
            BOUNDED + arrayOf<Dynamics>(Spring(0.5, 0.7), Spring(0.58, 0.88), Spring(0.7, 0.88), Spring(0.24, 0.5)),
            BOUNDED,
        )

        /** Rebuilds a run from its journal: the events and frames in, the same records out. */
        fun replay(recorded: Journal): Rig {
            val rig = Rig()
            // The rig's own set-up is already in its journal.
            for (n in recorded.first + rig.journal.written until recorded.written) {
                when (recorded.kind(n)) {
                    Journal.EVENT -> rig.command(recorded.id(n), recorded.long0(n).toInt(), recorded.long1(n).toInt(), recorded.double0(n), recorded.time(n))
                    Journal.FRAME -> rig.output(rig.frame(recorded.long0(n)))
                }
            }
            return rig
        }
    }
}

object SequenceHarness {
    /**
     * Rounding allowed in a value, as a share of the channel's scale. The closed forms add a
     * displacement to a target of the same size (one ulp each, ~2e-16 relative) through a few
     * products; 1e-9 leaves six digits of margin and is still a thousandth of a millipixel.
     */
    const val VALUE_ROUNDING = 1e-9

    /**
     * Rounding allowed in a velocity (per second), as a share of the channel's scale. Velocities
     * are the value's rounding times a rate: up to ω ≈ 63/s for the quickest spring here
     * (response 0.1 s) and ≈ 250/s for a bounded channel's raised exponential (4 × ω), so three
     * digits less than [VALUE_ROUNDING].
     */
    const val VELOCITY_ROUNDING = 1e-6

    // Beyond rounding, a frame may move a value by at most (speed bound) × dt and change its
    // velocity by (acceleration bound) × dt plus the step of a timed easing stopping at its
    // deadline. Those bounds are not constants: `Channel.speedBound` / `accelBound` /
    // `velocityStepBound` derive them from the dynamics running (a spring's energy only falls, so
    // ω × amplitude bounds its speed from then on), which is plan appendix A's "speed limit of the
    // channel's dynamics" with the numbers filled in by the dynamics themselves.

    private const val POSITION_GAP = 30.0
    private const val POSITION_STEP = 60.0
    private const val ALPHA_STEP = 0.05
    private const val MAX_LEAD = 4_000_000L

    fun generate(seed: Long, length: Int): List<Op> {
        val r = Random(seed)
        return List(length) {
            val roll = r.nextInt(100)
            val channel = r.nextInt(2)
            val lead = r.nextLong(MAX_LEAD + 1)
            when {
                roll < 45 -> Op.Frame(
                    when (r.nextInt(25)) {
                        0, 1 -> r.nextLong(60_000_000L, 150_000_000L) // a stall: capped, sometimes caught up
                        2, 3, 4 -> r.nextLong(16_000_000L, 40_000_000L)
                        else -> Rig.INTERVAL + r.nextLong(-2_000_000L, 2_000_001L)
                    },
                )
                roll < 68 -> Op.Anim(channel, if (r.nextInt(4) == 0) r.nextInt(2).toDouble() else r.nextDouble(), r.nextInt(64), lead)
                roll < 93 -> Op.Track(channel, r.nextDouble(-1.0, 1.0), lead)
                else -> Op.Jump(channel, r.nextDouble(), lead)
            }
        }
    }

    /** Runs [ops]; the first broken invariant, or null. */
    fun run(ops: List<Op>, fault: Fault = Fault.NONE): Failure? {
        DirectorChecks.strict = true
        val rig = Rig()
        val check = Checker(rig, fault)
        var real = 0L
        for ((index, op) in ops.withIndex()) {
            try {
                val problem = when (op) {
                    is Op.Frame -> {
                        real += op.realDt
                        check.frame(rig.frame(real))
                    }
                    is Op.Anim -> {
                        val t = rig.eventTime(real + op.lead)
                        val value = if (op.channel == 0) (2.0 * op.unit - 1.0) * Rig.POSITION else op.unit
                        check.command(Rig.ANIM, op.channel, op.dynamics % Rig.MENUS[op.channel].size, value, t)
                    }
                    is Op.Track -> {
                        val t = rig.eventTime(real + op.lead)
                        val ch = rig.channels[op.channel]
                        val value = when {
                            // A finger takes hold near where the value is; the gap is inertialized.
                            op.channel == 0 && !ch.isTracking -> ch.value(t) + op.delta * POSITION_GAP
                            op.channel == 0 -> (ch.target + op.delta * POSITION_STEP).coerceIn(-Rig.POSITION, Rig.POSITION)
                            // No inertializer on a bounded channel: tracking starts exactly where it is.
                            !ch.isTracking -> ch.value(t)
                            else -> (ch.target + op.delta * ALPHA_STEP).coerceIn(0.0, 1.0)
                        }
                        check.command(Rig.TRACK, op.channel, 0, value, t)
                    }
                    is Op.Jump -> {
                        val t = rig.eventTime(real + op.lead)
                        val value = if (op.channel == 0) (2.0 * op.unit - 1.0) * Rig.POSITION else op.unit
                        check.command(Rig.JUMP, op.channel, Rig.REASON_TEST, value, t)
                    }
                }
                if (problem != null) return Failure(index, problem.first, problem.second)
            } catch (e: DirectorViolation) {
                return Failure(index, "violation", e.message ?: "")
            } catch (e: IllegalArgumentException) {
                return Failure(index, "refused", e.message ?: "")
            }
        }
        return null
    }

    /**
     * The shortest sequence found that still breaks the same invariant: everything after the
     * failure is dropped, then chunks of halving size are removed while it keeps failing, then
     * each remaining step is replaced by its plainest form, then single steps once more.
     */
    fun shrink(ops: List<Op>, fault: Fault = Fault.NONE): List<Op> {
        val original = run(ops, fault) ?: return ops
        fun fails(candidate: List<Op>) = run(candidate, fault)?.invariant == original.invariant
        var current = ops.take(original.index + 1)
        var chunk = maxOf(1, current.size / 2)
        while (true) {
            var removed = false
            var i = 0
            while (i < current.size) {
                val candidate = current.subList(0, i) + current.subList(minOf(current.size, i + chunk), current.size)
                if (fails(candidate)) {
                    current = candidate
                    removed = true
                } else {
                    i += chunk
                }
            }
            if (chunk == 1 && !removed) break
            if (!removed || chunk > current.size) chunk = maxOf(1, chunk / 2)
        }
        for (i in current.indices) {
            for (plain in plainer(current[i])) {
                val candidate = current.toMutableList().also { it[i] = plain }
                if (fails(candidate)) {
                    current = candidate
                    break
                }
            }
        }
        var i = 0
        while (i < current.size) {
            val candidate = current.subList(0, i) + current.subList(i + 1, current.size)
            if (fails(candidate)) current = candidate else i++
        }
        return current
    }

    private fun plainer(op: Op): List<Op> = when (op) {
        is Op.Frame -> listOf(Op.Frame(Rig.INTERVAL))
        is Op.Anim -> listOf(
            Op.Anim(op.channel, Math.round(op.unit).toDouble(), 0, 0L),
            Op.Anim(op.channel, Math.round(op.unit).toDouble(), op.dynamics, 0L),
            op.copy(lead = 0L),
        )
        is Op.Track -> listOf(Op.Track(op.channel, if (op.delta < 0) -1.0 else 1.0, 0L), op.copy(lead = 0L))
        is Op.Jump -> listOf(Op.Jump(op.channel, Math.round(op.unit).toDouble(), 0L), op.copy(lead = 0L))
    }.filter { it != op }

    fun describe(ops: List<Op>): String = ops.joinToString("\n") { "  $it" }

    /** Invariants 1 and 2, per command and per frame. */
    private class Checker(private val rig: Rig, private val fault: Fault) {
        private val n = rig.channels.size
        private val scale = doubleArrayOf(Rig.POSITION, 1.0, 1.0)

        /** The last frame's sample. */
        private val frameTime = LongArray(n)
        private val frameValue = DoubleArray(n)
        private val frameVelocity = DoubleArray(n)

        /** Since that frame: the largest bounds, movement that came from tracked input, breaks journaled. */
        private val speed = DoubleArray(n)
        private val accel = DoubleArray(n)
        private val step = DoubleArray(n)
        private val tracked = DoubleArray(n)
        private val valueBroken = BooleanArray(n)
        private val velocityBroken = BooleanArray(n)

        private val beforeValue = DoubleArray(n)
        private val beforeVelocity = DoubleArray(n)
        private val jumped = BooleanArray(n)
        private val seamed = BooleanArray(n)
        private var seen = rig.journal.written

        /** Fault triggers. */
        private var farAnims = 0
        private var alphaAnims = 0

        init {
            for (k in 0 until n) sample(k, 0L, rig.channels[k].value(0L), rig.channels[k].velocity(0L))
        }

        private fun sample(k: Int, t: Long, x: Double, v: Double) {
            val ch = rig.channels[k]
            frameTime[k] = t
            frameValue[k] = x
            frameVelocity[k] = v
            speed[k] = ch.speedBound(t)
            accel[k] = ch.accelBound(t)
            step[k] = ch.velocityStepBound(t)
            tracked[k] = 0.0
            valueBroken[k] = false
            // A tracked velocity is refitted from samples, and drops to 0 when they go stale.
            velocityBroken[k] = tracking(k)
        }

        /** Channel 2 follows channel 0, breaks included. */
        private fun tracking(k: Int) = rig.channels[if (k == 2) 0 else k].isTracking

        private fun scanJournal() {
            jumped.fill(false)
            seamed.fill(false)
            val journal = rig.journal
            for (s in seen until journal.written) {
                when (journal.kind(s)) {
                    Journal.JUMP -> jumped[journal.id(s)] = true
                    Journal.SEAM -> seamed[journal.id(s)] = true
                }
            }
            seen = journal.written
            if (jumped[0]) jumped[2] = true
            if (seamed[0]) seamed[2] = true
        }

        fun command(type: Int, channel: Int, aux: Int, value: Double, t: Long): Pair<String, String>? {
            val continuing = type == Rig.TRACK && rig.channels[channel].isTracking
            for (k in 0 until n) {
                beforeValue[k] = rig.channels[k].value(t)
                beforeVelocity[k] = rig.channels[k].velocity(t)
            }
            rig.command(type, channel, aux, value, t)
            if (type == Rig.ANIM) {
                if (channel == 0 && value > 0.5 * Rig.POSITION) farAnims++
                if (channel == 1) alphaAnims++
            }
            scanJournal()
            for (k in 0 until n) {
                val ch = rig.channels[k]
                val x = ch.value(t)
                val v = ch.velocity(t)
                val affected = k == channel || (k == 2 && channel == 0)
                if (affected && continuing) {
                    // Zero lag: the value moved as far as the input did.
                    tracked[k] += abs(x - beforeValue[k])
                    velocityBroken[k] = true
                } else {
                    if (!jumped[k] && abs(x - beforeValue[k]) > VALUE_ROUNDING * scale[k]) {
                        return "command-value" to "channel $k went ${beforeValue[k]} → $x with no jump journaled"
                    }
                    if (!jumped[k] && !seamed[k] && abs(v - beforeVelocity[k]) > VELOCITY_ROUNDING * scale[k]) {
                        return "command-velocity" to "channel $k velocity went ${beforeVelocity[k]} → $v with nothing journaled"
                    }
                }
                if (ch is BoundedChannel && (x < ch.min || x > ch.max)) return "range" to "channel $k at $x"
                valueBroken[k] = valueBroken[k] || jumped[k]
                velocityBroken[k] = velocityBroken[k] || jumped[k] || seamed[k] || tracking(k)
                speed[k] = maxOf(speed[k], ch.speedBound(t))
                accel[k] = maxOf(accel[k], ch.accelBound(t))
                step[k] = maxOf(step[k], ch.velocityStepBound(t))
            }
            return null
        }

        fun frame(t: Long): Pair<String, String>? {
            scanJournal()
            var problem: Pair<String, String>? = null
            for (k in 0 until n) {
                val ch = rig.channels[k]
                var x = ch.value(t)
                var v = ch.velocity(t)
                when (fault) {
                    Fault.VALUE_GLITCH -> if (k == 0 && farAnims >= 2) x += 1e5
                    Fault.VELOCITY_GLITCH -> if (k == 1 && alphaAnims >= 1) v += 1e6
                    Fault.OUT_OF_RANGE -> if (k == 1 && x > 0.9) x += 0.5
                    Fault.NONE -> {}
                }
                rig.journal.output(t, k, x, v)
                val dt = (t - frameTime[k]) / 1e9
                if (problem == null) {
                    if (ch is BoundedChannel && (x < ch.min || x > ch.max)) {
                        problem = "range" to "channel $k at $x"
                    } else if (!valueBroken[k] && abs(x - frameValue[k]) > speed[k] * dt + tracked[k] + VALUE_ROUNDING * scale[k]) {
                        problem = "value" to "channel $k moved ${x - frameValue[k]} in $dt s, allowed ${speed[k] * dt + tracked[k]}"
                    } else if (!velocityBroken[k] && !tracking(k) && accel[k].isFinite() &&
                        abs(v - frameVelocity[k]) > accel[k] * dt + step[k] + VELOCITY_ROUNDING * scale[k]
                    ) {
                        problem = "velocity" to "channel $k velocity changed ${v - frameVelocity[k]} in $dt s, allowed ${accel[k] * dt + step[k]}"
                    }
                }
                sample(k, t, x, v)
            }
            if (fault == Fault.VALUE_GLITCH && farAnims >= 2) farAnims = 0
            seen = rig.journal.written
            return problem
        }
    }
}
