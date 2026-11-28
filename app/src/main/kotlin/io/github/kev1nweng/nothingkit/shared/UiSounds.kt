package io.github.kev1nweng.nothingkit.shared

/**
 * Contract between the Settings switch and the SystemUI hook of [Features.AOSP_UI_SOUNDS].
 *
 * The system UI sounds are file paths in `Settings.Global` (lock, unlock, charging, low battery,
 * dock…). The switch repoints them from Nothing's [STOCK_DIR] to [AOSP_DIR], which the separate
 * `ksu-aosp-sounds` KernelSU module adds with the same file names, and records the choice in [FLAG].
 */
object UiSounds {
    const val STOCK_DIR = "/product/media/audio/ui/"
    const val AOSP_DIR = "/product/media/audio/ui_aosp/"

    /** `Settings.Global` int: 1 while the AOSP sounds are selected. */
    const val FLAG = "nothingkit_aosp_ui_sounds"

    /** `Settings.Global` keys holding a UI sound path. */
    val KEYS = listOf(
        "lock_sound",
        "unlock_sound",
        "trusted_sound",
        "charging_started_sound",
        "wireless_charging_started_sound",
        "low_battery_sound",
        "car_dock_sound",
        "car_undock_sound",
        "desk_dock_sound",
        "desk_undock_sound",
    )

    /** Keys KeyguardViewMediator loads into its SoundPool once at startup. */
    val LOCK_KEYS = listOf("lock_sound", "unlock_sound", "trusted_sound")

    /** AOSP plays the screenshot sound from the camera shutter; Nothing has its own file. */
    const val AOSP_SCREENSHOT = AOSP_DIR + "camera_click.ogg"
}
