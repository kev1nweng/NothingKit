package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.shared.Features

/**
 * Whether the launcher's transition director (docs/launcher-director.md, M2–M5) runs: by default
 * when the features it drives are all on (the expo curves with the home screen's alpha / scale,
 * the fluid window, the transition blur), else only with the trace flag `m` (`w` for the window
 * sink). Trace flag `o` turns the default off (the pre-director path, for comparison).
 */
internal object LauncherDirector {
    @Volatile var byDefault = false
        private set

    /** Decided before the launcher's hooks install, from the same preferences. */
    fun decide(enabled: (Feature) -> Boolean) {
        byDefault = !LauncherTrace.has('o') &&
            enabled(Features.LAUNCHER_ANIM_EXPO) && enabled(Features.LAUNCHER_FLUID_WINDOW) && enabled(Features.APP_TRANSITION_BLUR)
    }

    /** The window sink and icon layer (M5): with the director, by default or by `w` + `m`. */
    fun sink(): Boolean = byDefault || (LauncherTrace.has('w') && LauncherTrace.has('m'))
}
