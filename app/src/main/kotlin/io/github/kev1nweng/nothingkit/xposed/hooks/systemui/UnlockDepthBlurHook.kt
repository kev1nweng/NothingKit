package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Blurs the app or home screen revealed on unlock by its zoom depth: heavily blurred at the start
 * of [UnlockZoomHook]'s zoom and sharp once it reaches full size. Drawn by [UnlockZoomHook] on its
 * own clock, so it needs that feature on.
 */
object UnlockDepthBlurHook : Hook {
    override val feature = Features.UNLOCK_DEPTH_BLUR
    override val targets = setOf(Packages.SYSTEM_UI)

    override fun install(ctx: HookContext) {
        UnlockZoomHook.depthBlur = true
        ctx.log("Unlock depth blur on")
    }
}
