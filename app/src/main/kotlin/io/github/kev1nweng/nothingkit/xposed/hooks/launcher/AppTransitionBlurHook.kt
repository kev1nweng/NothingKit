package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * AOSP's depth blur for app launches, going home and overview: the wallpaper and the workspace /
 * hotseat icons blur with the launcher's depth (see [LauncherBlurGate]).
 */
object AppTransitionBlurHook : Hook {
    override val feature = Features.APP_TRANSITION_BLUR

    override fun install(ctx: HookContext) = LauncherBlurGate.install(ctx, forDrawer = false)
}
