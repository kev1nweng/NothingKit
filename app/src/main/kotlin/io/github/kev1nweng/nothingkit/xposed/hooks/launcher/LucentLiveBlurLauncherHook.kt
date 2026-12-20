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

    /** Cards whose blur region appears (first draw, after a widget animation's ghost) fade it in. */
    private const val FADE_IN_MS = 250L

    private var engine: LucentBlur? = null

    /** [icon] takes over from its flown layer in the next frame: its card fades in. */
    fun appear(icon: android.view.View) {
        engine?.appear(icon)
    }

    /** Every live card drawn in the launcher's windows ([LucentBlur.forEachCard]). */
    fun forEachCard(action: (android.view.View, android.graphics.Matrix, android.graphics.Rect, Float, Int, Int) -> Unit) {
        engine?.forEachCard(action)
    }

    /** Every region re-derived now ([LucentBlur.syncNow]). */
    fun syncNow() {
        engine?.syncNow()
    }

    override fun install(ctx: HookContext) {
        val engine = LucentBlur(ctx, softwareTintOnly = false, fadeInMs = FADE_IN_MS, accept = { _, _, view ->
            LucentBlur.activityOf(view.context) != null
        }, drawnElsewhere = HomeLayer::drawnByLayer, alphaRoot = HomeLayer::frostAlphaRoot, stillDrawn = LucentIconsHook::shows)
        this.engine = engine
        engine.hookClass()
        engine.watchBackgrounds()
        runCatching { engine.watchGhosts() }.onFailure { ctx.logError("Lucent live blur: widget animation ghosts not watched", it) }
        ctx.log("Lucent live blur on")
    }
}
