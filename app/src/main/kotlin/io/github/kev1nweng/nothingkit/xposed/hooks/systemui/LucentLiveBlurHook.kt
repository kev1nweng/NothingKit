package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.graphics.drawable.Drawable
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.LucentBlur

/**
 * Lucent theme lockscreen widgets over a live blur ([LucentBlur]).
 *
 * Only the lockscreen's live widgets: the wallpaper picker preview (`NTKeyguardFrostedBackdrop`
 * with a preview root or an override bitmap) keeps the bitmap. Frosted containers sit only in the
 * normal style; the AOD simple style has none, so the regions go with the normal view. While the
 * bouncer shows the regions blur nothing (the lockscreen fading under it does not reach them).
 * Snapshots ([WidgetAodCrossfadeHook], [LockscreenWakeAnimationHook]'s sleep fade) get the tint
 * only and lay [overlayBlurs] under themselves.
 */
object LucentLiveBlurHook : Hook {
    override val feature = Features.LUCENT_LIVE_BLUR
    override val targets = setOf(Packages.SYSTEM_UI)

    private const val KEYGUARD_BACKDROP = "com.nothing.systemui.widget.NTKeyguardFrostedBackdrop"

    private var blur: LucentBlur? = null

    override fun install(ctx: HookContext) {
        fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }
        val keyguard = ctx.findClass(KEYGUARD_BACKDROP)
        val fPreviewRoot = field(keyguard, "previewRoot")
        val fOverride = field(keyguard, "overrideBitmap")
        val engine = LucentBlur(ctx, softwareTintOnly = true, accept = { _, backdrop, _ ->
            keyguard.isInstance(backdrop) && fPreviewRoot.get(backdrop) == null && fOverride.get(backdrop) == null
        })
        engine.watchBackgrounds()
        blur = engine

        val state = ctx.findClass("com.android.systemui.shade.NotificationShadeWindowState")
        val fBouncer = field(state, "bouncerShowing")
        val apply = ctx.findClass("com.android.systemui.shade.NotificationShadeWindowControllerImpl")
            .getDeclaredMethod("apply", state)
        ctx.module.hook(apply).intercept { chain ->
            runCatching { engine.suppressed = fBouncer.getBoolean(chain.getArg(0)) }
            chain.proceed()
        }
        ctx.log("Lucent live blur on")
    }

    /** See [LucentBlur.overlayBlurs]; empty when the feature is off. */
    fun overlayBlurs(source: View, host: View, dx: Int, dy: Int, windowRect: Boolean): List<Pair<Drawable, Int>> =
        blur?.overlayBlurs(source, host, dx, dy, windowRect) ?: emptyList()
}
