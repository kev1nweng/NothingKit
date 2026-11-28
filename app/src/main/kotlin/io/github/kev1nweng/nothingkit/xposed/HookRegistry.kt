package io.github.kev1nweng.nothingkit.xposed

import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LockscreenNavHandleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.DebugProbeHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenIndicationOffsetHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenMediaStyleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenShortcutSpacingHook

/**
 * Every hook the module ships. Add new hooks here. A feature may have several hooks
 * (e.g. one per target process); each is installed only when its feature is enabled.
 */
object HookRegistry {
    val hooks: List<Hook> = listOf(
        LockscreenMediaStyleHook,
        LockscreenShortcutSpacingHook,
        LockscreenNavHandleHook,
        LockscreenIndicationOffsetHook,
        DebugProbeHook,
    )
}
