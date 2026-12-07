package io.github.kev1nweng.nothingkit.shared

/**
 * The settings app asks the launcher (the transition director, plan §8.3) for its health with
 * [ACTION_REQUEST]; the launcher answers with [ACTION_REPLY] sent to the module's package.
 */
object LauncherHealthContract {
    const val ACTION_REQUEST = "io.github.kev1nweng.nothingkit.action.LAUNCHER_HEALTH"
    const val ACTION_REPLY = "io.github.kev1nweng.nothingkit.action.LAUNCHER_HEALTH_REPLY"

    /** Int: the level running (0 not installed … 4 every channel ours). */
    const val EXTRA_LEVEL = "level"

    /** String: the last violation and why the level is lower, if it is; empty if none. */
    const val EXTRA_VIOLATION = "violation"

    /** String: the full report (event sources fired, silent ones, forced hand-overs, key). */
    const val EXTRA_REPORT = "report"
}
