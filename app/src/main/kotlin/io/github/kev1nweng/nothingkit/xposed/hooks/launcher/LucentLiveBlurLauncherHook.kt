package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.LucentBlur

/**
 * Lucent theme home screen over a live blur ([LucentBlur]): card widgets and the search box
 * (`NTFrosted*Layout` backgrounds), folder icons (`PreviewBackground`), the open folder, and dragged
 * / launching folder icons (`DragView`, `ClipIconView`). The launcher's own commBase copy is hooked
 * directly, widget providers' copies as they are set as backgrounds. Only drawables drawn in an
 * activity window: the wallpaper picker's preview (`NTLauncherPreviewRenderer`, a
 * `SurfaceControlViewHost` with no activity) keeps the bitmap, as do software snapshots (drag
 * previews). A blur region blurs only what is behind the launcher window (the wallpaper), as the
 * bitmap did: an open folder does not blur the icons under it.
 */
object LucentLiveBlurLauncherHook : Hook {
    override val feature = Features.LUCENT_LIVE_BLUR
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    override fun install(ctx: HookContext) {
        val engine = LucentBlur(ctx, softwareTintOnly = false, accept = { _, _, view ->
            LucentBlur.activityOf(view.context) != null
        })
        engine.hookClass()
        engine.watchBackgrounds()
        ctx.log("Lucent live blur on")
    }
}
