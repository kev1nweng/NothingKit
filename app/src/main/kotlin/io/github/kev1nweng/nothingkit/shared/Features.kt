package io.github.kev1nweng.nothingkit.shared

/**
 * Metadata shared by the settings UI (module app process) and the hooks
 * (injected into target processes). Keep this file free of Xposed and UI imports.
 */
data class Feature(
    /** Remote-preferences key; also used as a stable id. Never rename once shipped. */
    val key: String,
    val title: String,
    val summary: String,
    /** Packages whose process this feature hooks. Must also be in META-INF/xposed/scope.list. */
    val targets: Set<String>,
    val defaultEnabled: Boolean = false,
)

object Packages {
    const val SYSTEM_UI = "com.android.systemui"
    const val NOTHING_LAUNCHER = "com.nothing.launcher"
}

object ModulePrefs {
    /** Remote-preferences group written by the app and read by the hooks. */
    const val GROUP = "nothingkit"
}

object Features {
    val DEBUG_PROBE = Feature(
        key = "debug_probe",
        title = "Debug probe",
        summary = "Logs when SystemUI starts, to confirm the module is injected.",
        targets = setOf(Packages.SYSTEM_UI),
        defaultEnabled = true,
    )

    /** Order here is the order shown in the settings screen. */
    val all: List<Feature> = listOf(DEBUG_PROBE)
}
