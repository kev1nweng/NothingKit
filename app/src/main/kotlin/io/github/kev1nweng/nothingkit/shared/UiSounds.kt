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

    /** `Settings.Global` string: comma-separated [Group.id]s that use AOSP sounds; absent = all. */
    const val SELECTION = "nothingkit_aosp_ui_sounds_set"

    /** A choice in the sound picker: the [KEYS] it covers ([SCREENSHOT] has none, SystemUI hooks it). */
    class Group(val id: String, val keys: List<String>, val en: String, val zh: String)

    const val SCREENSHOT = "screenshot"

    val GROUPS = listOf(
        Group("lock", listOf("lock_sound", "unlock_sound", "trusted_sound"), "Lock / unlock", "锁屏 / 解锁"),
        Group("charging", listOf("charging_started_sound", "wireless_charging_started_sound"), "Charging", "充电"),
        Group("low_battery", listOf("low_battery_sound"), "Low battery", "低电量"),
        Group(
            "dock", listOf("car_dock_sound", "car_undock_sound", "desk_dock_sound", "desk_undock_sound"),
            "Dock", "底座",
        ),
        Group(SCREENSHOT, emptyList(), "Screenshot", "截屏"),
    )

    /** Parses [SELECTION]; null (unset) means every group. */
    fun parseSelection(value: String?): Set<String> =
        value?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: GROUPS.map { it.id }.toSet()
}
