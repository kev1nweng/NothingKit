package io.github.kev1nweng.nothingkit.director

import kotlin.math.abs

/**
 * One visual property: its shown value, its velocity and what moves it (plan §3).
 *
 * Three verbs change it. [animTo] heads for a target from the value and velocity it has, so
 * interrupting never shows; [track] follows an input with no lag and estimates its velocity for
 * the release; [jump] is the only way to break continuity and always says why. Everything is
 * solved in closed form at the time asked, so [value] and [velocity] can be read at any time at
 * or after the last command (a frame, an out-of-frame evaluation, a prediction) without changing
 * the motion. Times are motion-clock nanoseconds; a command dated before the previous one happens
 * at the previous one's time. Velocities are per second. Not thread-safe.
 *
 * Switching to a source with its own value ([track], [Mapped]) may leave a gap. With an
 * [inertial] offset the gap and the velocity difference decay away; without one a gap larger
 * than [epsilon] is a caller's bug ([Reason.SEAM_VIOLATION]): jump explicitly instead. A channel's
 * first command is exempt, since nothing was shown before it.
 *
 * @param epsilon the property's resolution in its own unit (px, scale, alpha…).
 */
open class Channel(
    val id: Int,
    val journal: Journal? = null,
    private val inertial: Inertializer? = null,
    val epsilon: Double = 1e-6,
) {
    private var mode = REST
    private var lastCommand = Long.MIN_VALUE

    /** Where it is going: the animation's target, the last tracked value, the source's mapped target. */
    var target = 0.0
        get() = if (mode == MAPPED) curve!!.value(source!!.target) else field
        private set

    /** Animator duration scale 0: every [animTo] is a [jump] (plan §2.5). */
    var instant = false

    val isTracking get() = mode == TRACK

    // SPRING
    private val spring = SpringState()

    // TIMED
    private var from = 0.0
    private var start = 0L
    private var duration = 1.0
    private var easing: Easing = Easings.Linear

    /** Velocity the easing does not start with, blended out over [blend] seconds. */
    private var blendVelocity = 0.0
    private var blend = 1.0

    // TRACK
    private val sampleTime = LongArray(SAMPLES)
    private val sampleValue = DoubleArray(SAMPLES)
    private var sampleCount = 0
    private var sampleHead = 0

    // MAPPED
    private var source: Channel? = null
    private var curve: Curve? = null

    /** Value and velocity at [evalTime], without and with the inertial offset. */
    private var evalTime = Long.MIN_VALUE
    private var evalValid = false
    private var baseValue = 0.0
    private var baseVelocity = 0.0
    private var shownValue = 0.0
    private var shownVelocity = 0.0

    /** Heads for [target] on [dynamics] from the value and velocity it has at [t]. */
    fun animTo(target: Double, dynamics: Dynamics, t: Long) {
        if (instant) {
            jump(target, Reason.ANIMATIONS_OFF, t)
            return
        }
        admit(target, dynamics)
        val now = maxOf(t, lastCommand)
        eval(now)
        val x = baseValue
        val v = baseVelocity
        when (dynamics) {
            is Spring -> {
                startSpring(x - target, v, now, dynamics.omega, dynamics.dampingRatio, target)
                mode = SPRING
            }
            is FittedSpring -> {
                // Toward the target over the distance left; from rest if it is already there.
                val d = target - x
                val rate = if (d != 0.0) v / d else 0.0
                startSpring(x - target, v, now, dynamics.omega(rate), 1.0, target)
                mode = SPRING
            }
            is Timed -> {
                from = x
                start = now
                duration = dynamics.durationSeconds
                easing = dynamics.easing
                blend = minOf(duration, VELOCITY_BLEND)
                blendVelocity = timedBlend(v - (target - x) / duration * easing.slope(0.0), now)
                mode = TIMED
            }
            is Mapped -> {
                require(dynamics.source !== this) { "a channel cannot map itself" }
                val sx = dynamics.source.value(now)
                seam(
                    x - dynamics.curve.value(sx),
                    v - dynamics.curve.slope(sx) * dynamics.source.velocity(now),
                    now, Reason.MAPPED_START,
                )
                source = dynamics.source
                curve = dynamics.curve
                mode = MAPPED
            }
        }
        this.target = target
        commanded(now)
    }

    /**
     * Follows an input: the value is [value] from now on, the velocity a least-squares fit of
     * the last samples (zero once the newest is older than [STALE_NANOS]).
     */
    fun track(value: Double, eventTime: Long) {
        val to = admitValue(value)
        val now = maxOf(eventTime, lastCommand)
        if (mode != TRACK) {
            eval(now)
            // The fit starts over with one sample, so the velocity it had is all difference.
            seam(baseValue - to, baseVelocity, now, Reason.TRACK_START)
            sampleCount = 0
            sampleHead = 0
            mode = TRACK
        }
        // Two writes at one time are one sample: a fit must not read motion over no time.
        val last = (sampleHead + SAMPLES - 1) % SAMPLES
        val i = if (sampleCount > 0 && sampleTime[last] >= now) last else sampleHead
        sampleTime[i] = now
        sampleValue[i] = to
        if (i == sampleHead) {
            sampleHead = (i + 1) % SAMPLES
            if (sampleCount < SAMPLES) sampleCount++
        }
        target = to
        commanded(now)
    }

    /** An explicit break: at [value] and at rest from [t], because of [reason] (a [Reason] code). */
    fun jump(value: Double, reason: Int, t: Long) {
        require(reason != 0) { "a jump needs a reason" }
        val to = admitValue(value)
        val now = maxOf(t, lastCommand)
        eval(now)
        journal?.jump(now, id, reason, shownValue, to)
        inertial?.clear()
        mode = REST
        target = to
        commanded(now)
    }

    fun value(t: Long): Double {
        eval(t)
        return shownValue
    }

    fun velocity(t: Long): Double {
        eval(t)
        return shownVelocity
    }

    /**
     * Whether it is within [threshold] of its target and slow enough to stay there. For a spring
     * that is its energy amplitude √(x² + (v/ω)²), which never grows, so a bouncing spring is not
     * done while it crosses its target. A tracked value is never done.
     */
    fun isDone(t: Long, threshold: Double): Boolean {
        if (inertial != null && !inertial.isDone(t, threshold)) return false
        return when (mode) {
            REST -> true
            SPRING -> {
                spring.eval(t)
                spring.amplitude() < threshold
            }
            TIMED -> seconds(t) >= duration
            TRACK -> false
            else -> source!!.isDone(t, threshold)
        }
    }

    /**
     * Upper bound of |velocity| from [t] until the next command, for continuity checks (plan
     * appendix A: |Δvalue| ≤ speed bound × dt + ε). A tracked value moves as its input does, which
     * is not bounded here.
     */
    fun speedBound(t: Long): Double {
        val own = when (mode) {
            SPRING -> {
                spring.eval(t)
                spring.w * spring.amplitude()
            }
            TIMED -> {
                val s = seconds(t)
                if (s >= duration) 0.0
                else abs(target - from) / duration * easing.maxSlope + if (s < blend) abs(blendVelocity) else 0.0
            }
            MAPPED -> curve!!.maxSlope * source!!.speedBound(t)
            else -> 0.0
        }
        return own + (inertial?.speedBound(t) ?: 0.0)
    }

    /** Upper bound of |acceleration| from [t] until the next command; infinite where unknown. */
    fun accelBound(t: Long): Double {
        val own = when (mode) {
            SPRING -> {
                // |a| = |ω²x + 2ζωv| ≤ (1 + 2ζ) ω · (ω × amplitude).
                spring.eval(t)
                (1.0 + 2.0 * spring.z) * spring.w * spring.w * spring.amplitude()
            }
            TIMED -> {
                val s = seconds(t)
                if (s >= duration) 0.0
                else abs(target - from) / (duration * duration) * easing.maxCurvature +
                    // |d²/dq² q(1 − q)²| = |6q − 4| ≤ 4.
                    if (s < blend) 4.0 * abs(blendVelocity) / blend else 0.0
            }
            MAPPED -> Double.POSITIVE_INFINITY
            else -> 0.0
        }
        return own + (inertial?.accelBound(t) ?: 0.0)
    }

    /** The velocity step still ahead at [t]: a timed easing stopping at its deadline. */
    fun velocityStepBound(t: Long): Double =
        if (mode == TIMED && seconds(t) < duration) abs(target - from) / duration * easing.endSlope else 0.0

    /** Refuses targets and dynamics this channel may not take. */
    protected open fun admit(target: Double, dynamics: Dynamics) {
        require(target.isFinite()) { "channel $id: target $target" }
    }

    /** A tracked or jumped-to value, made acceptable. */
    protected open fun admitValue(value: Double): Double {
        require(value.isFinite()) { "channel $id: value $value" }
        return value
    }

    /** The value as shown, checked. */
    protected open fun present(value: Double): Double = value

    /** Starts the spring at displacement [x0] from [target] with velocity [v0]. */
    protected open fun startSpring(x0: Double, v0: Double, t: Long, w: Double, z: Double, target: Double) {
        spring.start(x0, v0, t, w, z)
    }

    /**
     * What to do with the velocity [excess] a timed easing does not start with: the part returned
     * is blended out over the first [VELOCITY_BLEND] seconds on v·B·q(1 − q)², which starts with
     * that velocity and ends at 0 with none, inside the deadline.
     */
    protected open fun timedBlend(excess: Double, t: Long): Double = excess

    /** Records a break of velocity only. */
    protected fun velocitySeam(t: Long, reason: Int, before: Double, after: Double) {
        journal?.seam(t, id, reason, before, after)
    }

    private fun seam(gap: Double, velocityGap: Double, t: Long, reason: Int) {
        // Nothing was shown before the first command: there is nothing to be continuous with.
        if (lastCommand == Long.MIN_VALUE) return
        if (inertial != null) {
            inertial.absorb(gap, velocityGap, t)
            journal?.inertial(t, id, inertial.value(t), inertial.budget)
            return
        }
        if (abs(gap) > epsilon) {
            journal?.jump(t, id, Reason.SEAM_VIOLATION, shownValue, shownValue - gap)
            DirectorChecks.fail("channel $id: ${Reason.name(reason)} with a gap of $gap and no inertializer; jump first")
        }
        if (velocityGap != 0.0) velocitySeam(t, reason, velocityGap, 0.0)
    }

    private fun commanded(t: Long) {
        lastCommand = t
        evalValid = false
    }

    private fun seconds(t: Long) = (t - start).coerceAtLeast(0L) / 1e9

    private fun eval(t: Long) {
        // A mapped value follows its source, which may change without this channel knowing.
        if (evalValid && t == evalTime && mode != MAPPED) return
        when (mode) {
            REST -> {
                baseValue = target
                baseVelocity = 0.0
            }
            SPRING -> {
                spring.eval(t)
                baseValue = target + spring.x
                baseVelocity = spring.v
            }
            TIMED -> {
                val s = seconds(t)
                if (s >= duration) {
                    baseValue = target
                    baseVelocity = 0.0
                } else {
                    val p = s / duration
                    val d = target - from
                    baseValue = from + d * easing.value(p)
                    baseVelocity = d / duration * easing.slope(p)
                    if (blendVelocity != 0.0 && s < blend) {
                        val q = s / blend
                        baseValue += blendVelocity * blend * q * (1.0 - q) * (1.0 - q)
                        baseVelocity += blendVelocity * (1.0 - q) * (1.0 - 3.0 * q)
                    }
                }
            }
            TRACK -> {
                baseValue = target
                baseVelocity = trackedVelocity(t)
            }
            else -> {
                val sx = source!!.value(t)
                baseValue = curve!!.value(sx)
                baseVelocity = curve!!.slope(sx) * source!!.velocity(t)
            }
        }
        var x = baseValue
        var v = baseVelocity
        if (inertial != null) {
            x += inertial.value(t)
            v += inertial.velocity(t)
        }
        shownValue = present(x)
        shownVelocity = v
        evalTime = t
        evalValid = true
    }

    /** Least-squares slope (1/s) of the samples within [FIT_NANOS] of the newest. */
    private fun trackedVelocity(t: Long): Double {
        if (sampleCount < 2) return 0.0
        val last = (sampleHead + SAMPLES - 1) % SAMPLES
        val t0 = sampleTime[last]
        if (t - t0 > STALE_NANOS) return 0.0
        var n = 0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (k in 0 until sampleCount) {
            val i = (last - k + SAMPLES) % SAMPLES
            if (t0 - sampleTime[i] > FIT_NANOS) break
            val x = (sampleTime[i] - t0) / 1e9
            // Relative to the newest value, so large coordinates keep their digits.
            val y = sampleValue[i] - sampleValue[last]
            n++
            sx += x
            sy += y
            sxx += x * x
            sxy += x * y
        }
        if (n < 2) return 0.0
        val den = n * sxx - sx * sx
        if (den <= 1e-15) return 0.0
        return (n * sxy - sx * sy) / den
    }

    companion object {
        private const val REST = 0
        private const val SPRING = 1
        private const val TIMED = 2
        private const val TRACK = 3
        private const val MAPPED = 4

        /** As `WindowVelocity`: a line through the last 50ms, 8 samples at most. */
        const val FIT_NANOS = 50_000_000L
        private const val SAMPLES = 8

        /** Plan appendix A: a newest sample older than 40ms means the input stopped. */
        const val STALE_NANOS = 40_000_000L

        /** A timed easing takes this long (s, or its whole duration if shorter) to shed a velocity it did not start with. */
        const val VELOCITY_BLEND = 0.15
    }
}

/**
 * A property with a range it must never leave (alpha, blur radius, dim, corner radius).
 *
 * It refuses under-damped springs and takes no inertial offset (plan §3). Critically and
 * over-damped springs can still leave the range when they start with velocity, so a start is
 * checked against its one turning point: velocity toward the target that would carry it through
 * and past the range's end runs as a pure exponential at that rate instead (no overshoot, value
 * and velocity still continuous; what `SpringCurve` does), and velocity heading out of the range,
 * or needing more than [MAX_RATE_RAISE] × ω, is cut to what stays inside, recorded as
 * [Reason.VELOCITY_TRIMMED]. A timed easing starts at its own speed ([Reason.TIMED_START]).
 * A shown value outside the range is a [DirectorViolation].
 */
class BoundedChannel(
    id: Int,
    val min: Double,
    val max: Double,
    journal: Journal? = null,
    epsilon: Double = 1e-6,
) : Channel(id, journal, null, epsilon) {
    init {
        require(min < max)
    }

    /** Rounding in the closed forms, relative to the range. */
    private val slack = 1e-9 * (max - min)

    override fun admit(target: Double, dynamics: Dynamics) {
        if (dynamics is Spring) {
            require(!dynamics.isUnderDamped) { "channel $id is bounded: no under-damped spring (ζ ${dynamics.dampingRatio})" }
        }
        if (dynamics !is Mapped) require(target in min..max) { "channel $id: target $target outside $min..$max" }
    }

    override fun admitValue(value: Double): Double {
        require(!value.isNaN()) { "channel $id: value NaN" }
        DirectorChecks.check(value >= min - slack && value <= max + slack) { "channel $id: $value outside $min..$max" }
        return value.coerceIn(min, max)
    }

    override fun present(value: Double): Double {
        DirectorChecks.check(value >= min - slack && value <= max + slack) { "channel $id: shows $value outside $min..$max" }
        return value.coerceIn(min, max)
    }

    override fun startSpring(x0: Double, v0: Double, t: Long, w: Double, z: Double, target: Double) {
        val lo = min - target
        val hi = max - target
        var v = v0
        var ww = w
        var zz = z
        if (leaves(turningPoint(x0, v, ww, zz), lo, hi)) {
            val through = x0 != 0.0 && v * x0 < 0.0
            if (through && -v / x0 <= MAX_RATE_RAISE * w) {
                ww = -v / x0
                zz = 1.0
            } else {
                if (through) {
                    v = -MAX_RATE_RAISE * w * x0
                    ww = MAX_RATE_RAISE * w
                    zz = 1.0
                } else {
                    // The turning point moves out monotonically with the speed: bisect the share kept.
                    var keep = 0.0
                    var cut = 1.0
                    for (i in 0 until 40) {
                        val k = (keep + cut) / 2.0
                        if (leaves(turningPoint(x0, v0 * k, ww, zz), lo, hi)) cut = k else keep = k
                    }
                    v = v0 * keep
                }
                velocitySeam(t, Reason.VELOCITY_TRIMMED, v0, v)
            }
        }
        super.startSpring(x0, v, t, ww, zz, target)
    }

    override fun timedBlend(excess: Double, t: Long): Double {
        if (excess != 0.0) velocitySeam(t, Reason.TIMED_START, excess, 0.0)
        return 0.0
    }

    private fun leaves(turn: Double, lo: Double, hi: Double) = !turn.isNaN() && (turn < lo - slack || turn > hi + slack)

    private companion object {
        /** Past this multiple of the spring's ω a stop inside the range is a collision, not an animation. */
        const val MAX_RATE_RAISE = 4.0
    }
}
