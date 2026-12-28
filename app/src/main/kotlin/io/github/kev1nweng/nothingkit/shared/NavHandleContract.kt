package io.github.kev1nweng.nothingkit.shared

/**
 * SystemUI tells the launcher that the screen starts to dim as the phone goes to sleep
 * ([ACTION_DIM]), so the navigation handle (the launcher's, above the scrim that dims) fades with
 * it. Sent once per sleep, with the identity of the sender shared (the launcher checks the uid).
 */
object NavHandleContract {
    const val ACTION_DIM = "io.github.kev1nweng.nothingkit.action.SLEEP_DIM"

    /**
     * What the sender must hold. The system logs a WTF for every broadcast of a persistent app
     * (SystemUI) that a receiver without one gets.
     */
    const val PERMISSION = "android.permission.STATUS_BAR_SERVICE"
}
