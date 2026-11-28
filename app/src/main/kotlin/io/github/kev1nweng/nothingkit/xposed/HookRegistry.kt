package io.github.kev1nweng.nothingkit.xposed

import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.DebugProbeHook

/** Every hook the module ships. Add new hooks here. */
object HookRegistry {
    val hooks: List<Hook> = listOf(
        DebugProbeHook,
    )
}
