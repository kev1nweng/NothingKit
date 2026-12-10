package io.github.kev1nweng.nothingkit.shared

/**
 * The motion recorder (`DEBUG_MOTION_RECORDER`): the launcher keeps its last trace lines in
 * memory; the module's home-screen widget asks it to save them with [ACTION_SAVE], and the
 * launcher answers with [ACTION_SAVED] sent to the module's package.
 */
object MotionRecorderContract {
    const val ACTION_SAVE = "io.github.kev1nweng.nothingkit.action.MOTION_SAVE"
    const val ACTION_SAVED = "io.github.kev1nweng.nothingkit.action.MOTION_SAVED"

    /** Int: lines written. */
    const val EXTRA_LINES = "lines"

    /** String: the file's name (in the launcher's `files/nothingkit_motion`), empty if it failed. */
    const val EXTRA_FILE = "file"
}
