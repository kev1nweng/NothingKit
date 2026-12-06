package io.github.kev1nweng.nothingkit.director

/** A broken invariant of the core: a value out of its range, an unreasoned seam, a budget exceeded. */
class DirectorViolation(message: String) : IllegalStateException(message)

/**
 * Where the core reports its own broken invariants. Strict throws; otherwise the violation is
 * counted and the caller carries on with a safe value, since a launcher that draws slightly wrong
 * beats one that crashes (plan §2.1 rule 12). Not strict unless asked: tests turn it on with the
 * system property `nothingkit.director.strict`, so a build that forgets to choose cannot crash
 * the launcher.
 */
object DirectorChecks {
    @JvmField
    var strict = System.getProperty("nothingkit.director.strict") == "true"

    @JvmField
    var violations = 0

    @JvmField
    var last: String? = null

    /** The message is only built on failure, so checks cost nothing on the hot path. */
    inline fun check(ok: Boolean, message: () -> String) {
        if (!ok) fail(message())
    }

    fun fail(message: String) {
        violations++
        last = message
        if (strict) throw DirectorViolation(message)
    }
}

/**
 * Why a value broke continuity. Every jump carries one (plan §2.1 rule 9); codes below
 * [FIRST_CUSTOM] are the core's own, callers number theirs from there.
 */
object Reason {
    /** Within the settle threshold of the target: snapped onto it. */
    const val SETTLED = 1

    /** Animator duration scale 0: every `animTo` is a jump. */
    const val ANIMATIONS_OFF = 2

    /** A channel started following an input: its velocity is now the input's estimate. */
    const val TRACK_START = 3

    /** A channel started deriving its value from another one. */
    const val MAPPED_START = 4

    /** A bounded channel's timed fade starts at its easing's own speed. */
    const val TIMED_START = 5

    /** A bounded channel dropped velocity that would have carried it out of its range. */
    const val VELOCITY_TRIMMED = 6

    /** A representation switch with a gap, no inertializer and no explicit jump: a caller's bug. */
    const val SEAM_VIOLATION = 7

    const val FIRST_CUSTOM = 100

    fun name(code: Int): String = when (code) {
        SETTLED -> "settled"
        ANIMATIONS_OFF -> "animations-off"
        TRACK_START -> "track-start"
        MAPPED_START -> "mapped-start"
        TIMED_START -> "timed-start"
        VELOCITY_TRIMMED -> "velocity-trimmed"
        SEAM_VIOLATION -> "seam-violation"
        else -> "custom-$code"
    }
}
