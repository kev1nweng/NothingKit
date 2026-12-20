package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.Context
import android.graphics.Color
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries

/**
 * Turns on AOSP's translucent, blurred notification shade / QS (`com.android.systemui
 * .notification_shade_blur`). Nothing builds it disabled and read-only, so `Flags
 * .notificationShadeBlur()` is a constant `false`, but every code path behind it ships: scrim
 * alphas (`ScrimController` / `ScrimState`), the window blur in `NotificationShadeDepthController`
 * (otherwise zeroed while the scrims are visible, and by Nothing's `ntOpaqueShadeCoversScreen`
 * once the shade is fully open), and the shade / QS / footer colors. The blur itself is
 * SurfaceFlinger's background blur on the shade window.
 *
 * The flag method is trivial, so callers compiled ahead of time may have inlined `false`; every
 * method of the classes that read it is deoptimized.
 *
 * Nothing also rewrote `shade.ui.ShadeColors`: the shade panel (upper part) gets Nothing's own
 * neutral at ~54% alpha, and the notification scrim (lower part) stays opaque whether or not
 * blur is supported. They are restored to AOSP's (16 QPR2) logic: panel = framework
 * `shade_panel_fg` over `shade_panel_bg` (composited over `shade_panel_scrim` with `withScrim`),
 * notifications = `notification_scrim_base`; the fallbacks without blur. AOSP's private helpers
 * (`shadePanelStandard`, …) still ship and are called.
 *
 * Changed from AOSP: the layers are reversed and spread apart. AOSP's panel is ≈72% (32% fg over
 * 32% bg over the 40% scrim) and its notification scrim 50%. Here notifications are the solid
 * layer at [NOTIFICATION_SCRIM_ALPHA] and the QS panel is scaled to ≈60% ([PANEL_ALPHA_SCALE]):
 * a 20-point opacity step, which over mid-tone wallpapers (L* 40–80) separates them by ≈8–12 L*,
 * about the tonal gap between Material 3's surface and surfaceContainerHigh. Over dark wallpapers
 * no opacity split is visible; more transparent panels wash out over light ones.
 *
 * Notification cards: AOSP's `notification_row_transparency` is on in Nothing's build, but
 * `ActivatableNotificationView.updateColors` sets both its translucent and opaque color to
 * Nothing's solid `notification_background_color`. They are set back to AOSP's: `surfaceEffect1`
 * (dark `#8a131313`) when blur is supported, `materialColorSurfaceContainer` otherwise.
 */
object ShadeBlurHook : Hook {
    override val feature = Features.SHADE_BLUR

    /** Notification scrim alpha with blur (AOSP: 0.5). */
    private const val NOTIFICATION_SCRIM_ALPHA = 0.8f

    /** Shade panel alpha scale with blur: AOSP's ≈0.72 → ≈0.60. */
    private const val PANEL_ALPHA_SCALE = 0.83f

    /** Classes that call `Flags.notificationShadeBlur()` on Nothing OS 5.0 (jadx). */
    private val READERS = listOf(
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToDreamingTransitionViewModel",
        "com.android.systemui.keyguard.ui.viewmodel.BouncerToGoneFlows",
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToOccludedTransitionViewModel",
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToGoneTransitionViewModel",
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToLockscreenTransitionViewModel",
        "com.android.systemui.keyguard.dagger.KeyguardModule",
        "com.android.systemui.communal.ui.viewmodel.CommunalViewModel",
        "com.android.systemui.statusbar.NotificationShadeDepthController",
        "com.android.systemui.statusbar.BlurUtils",
        "com.android.systemui.statusbar.notification.footer.ui.viewbinder.FooterViewBinder\$bind\$2",
        "com.android.systemui.statusbar.notification.footer.ui.view.FooterView",
        "com.android.systemui.statusbar.notification.stack.ui.viewmodel.SharedNotificationContainerViewModel",
        "com.android.systemui.statusbar.notification.stack.ui.viewbinder.NotificationScrollViewBinder\$bind\$3",
        "com.android.systemui.statusbar.phone.ScrimState",
        "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
        "com.android.systemui.statusbar.phone.ScrimController",
        "com.android.systemui.qs.ui.viewmodel.QuickSettingsSceneContentViewModel",
        "com.android.systemui.qs.ui.viewmodel.QuickSettingsShadeOverlayContentViewModel",
        "com.android.systemui.qs.footer.ui.compose.FooterActionsKt",
        "com.android.systemui.qs.composefragment.QSFragmentComposeKt",
        "com.android.systemui.qs.composefragment.QSFragmentCompose",
        "com.android.systemui.window.ui.viewmodel.WindowRootViewModel",
        "com.android.systemui.shade.ShadeHeaderController",
        "com.android.systemui.shade.NotificationPanelViewController",
        "com.android.systemui.shade.ui.viewmodel.ShadeSceneContentViewModel",
        "com.android.systemui.notifications.ui.viewmodel.NotificationsShadeOverlayContentViewModel",
        // ShadeColors callers.
        "com.android.systemui.shade.ui.composable.ShadePanelScrimKt",
        "com.android.systemui.shade.ui.composable.ShadeSceneKt",
        "com.android.systemui.shade.ui.composable.OverlayShade",
        "com.android.systemui.bouncer.ui.BouncerColors",
    )

    override fun install(ctx: HookContext) {
        val flag = ctx.findClass("com.android.systemui.Flags").getDeclaredMethod("notificationShadeBlur")
        ctx.module.hook(flag).intercept { true }

        runCatching { hookShadeColors(ctx) }.onFailure { ctx.logError("Shade blur: ShadeColors not restored", it) }
        runCatching { hookNotificationRows(ctx) }.onFailure { ctx.logError("Shade blur: notification rows stay opaque", it) }
        runCatching { hookBrightnessCapsule(ctx) }.onFailure { ctx.logError("Shade blur: brightness slider stays opaque", it) }
        runCatching { hookSeparateQsBackdrop(ctx) }.onFailure { ctx.logError("Shade blur: separate Quick Settings stays opaque once open", it) }

        var count = 0
        fun deoptimizeAll(cls: Class<*>) {
            for (m in cls.declaredMethods) runCatching { ctx.deoptimize(m); count++ }
            for (c in cls.declaredConstructors) runCatching { ctx.deoptimize(c); count++ }
            cls.declaredClasses.forEach(::deoptimizeAll)
        }
        val missing = READERS.filter { name ->
            val cls = ctx.findClassOrNull(name) ?: return@filter true
            deoptimizeAll(cls)
            false
        }
        if (missing.isNotEmpty()) ctx.logError("Shade blur: flag readers not found: $missing")
        ctx.log("Shade blur on; deoptimized $count methods")
    }

    private fun hookShadeColors(ctx: HookContext) {
        val colors = ctx.findClass("com.android.systemui.shade.ui.ShadeColors")
        fun helper(name: String) = colors.getDeclaredMethod(name, Context::class.java).apply { isAccessible = true }
        val panelStandard = helper("shadePanelStandard")
        val panelFallback = helper("shadePanelFallback")
        val panelScrimBehind = helper("shadePanelScrimBehind")
        val notifStandard = helper("notificationScrimStandard")
        val notifFallback = helper("notificationScrimFallback")
        val bool = Boolean::class.javaPrimitiveType

        val shadePanel = colors.getDeclaredMethod("shadePanel", Context::class.java, bool, bool)
        ctx.module.hook(shadePanel).intercept { chain ->
            val context = chain.getArg(0) as Context
            if (chain.getArg(1) as Boolean) {
                val standard = panelStandard.invoke(null, context) as Int
                val panel = if (chain.getArg(2) as Boolean) {
                    composite(standard, panelScrimBehind.invoke(null, context) as Int)
                } else {
                    standard
                }
                val alpha = (Color.alpha(panel) * PANEL_ALPHA_SCALE).toInt()
                (panel and 0x00FFFFFF) or (alpha shl 24)
            } else {
                panelFallback.invoke(null, context) as Int
            }
        }

        fun notificationScrim(context: Context, blur: Boolean): Int {
            if (!blur) return notifFallback.invoke(null, context) as Int
            // notificationScrimStandard is notification_scrim_base at 50%; keep its color only.
            val base = notifStandard.invoke(null, context) as Int
            return (base and 0x00FFFFFF) or ((NOTIFICATION_SCRIM_ALPHA * 255).toInt() shl 24)
        }
        val notif = colors.getDeclaredMethod("notificationScrim", Context::class.java, bool)
        ctx.module.hook(notif).intercept { chain ->
            notificationScrim(chain.getArg(0) as Context, chain.getArg(1) as Boolean)
        }
        // Android 17's scene-container shade draws its notification area with this one.
        colors.declaredMethods.singleOrNull { it.name == "classicShadeNotificationScrimBg" }?.let { m ->
            ctx.module.hook(m).intercept { chain ->
                notificationScrim(chain.getArg(0) as Context, chain.getArg(1) as Boolean)
            }
        }
    }

    private fun hookNotificationRows(ctx: HookContext) {
        val row = ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView")
        val normal = row.getDeclaredField("mNormalColor").apply { isAccessible = true }
        val opaque = row.getDeclaredField("mOpaqueColor").apply { isAccessible = true }
        val effect1 = ctx.findClass("com.android.systemui.common.shared.colors.SurfaceEffectColors")
            .getDeclaredMethod("surfaceEffect1", Context::class.java)
        val updateTint = row.getDeclaredMethod("updateBackgroundTint").apply { isAccessible = true }

        fun applyAosp(view: android.view.View) {
            val context = view.context
            normal.setInt(view, effect1.invoke(null, context) as Int)
            val container = context.resources.getIdentifier("materialColorSurfaceContainer", "color", "android")
            if (container != 0) opaque.setInt(view, context.getColor(container))
        }
        // updateColors runs before the tint is applied; the theme-change path sets the colors and
        // tints itself, so it is re-tinted.
        ctx.module.hook(row.getDeclaredMethod("updateColors")).intercept { chain ->
            val result = chain.proceed()
            applyAosp(chain.thisObject as android.view.View)
            result
        }
        ctx.module.hook(row.getDeclaredMethod("updateBackgroundColorsForThemeChanged")).intercept { chain ->
            val result = chain.proceed()
            applyAosp(chain.thisObject as android.view.View)
            updateTint.invoke(chain.thisObject)
            result
        }
    }

    /**
     * Nothing's brightness slider (`NTBrightnessCapsule`, QS and QQS) fills its track with
     * `brightness_color_background`: translucent in light mode but the opaque `system_neutral1_800`
     * in dark, so it was the one solid block in the blurred shade. It gets the tiles' inactive
     * color instead (`TileDefaults.inactiveTileColors`: `surfaceEffect1`). The capsule is the
     * color's only user; it is read through Compose's `colorResource`.
     */
    private fun hookBrightnessCapsule(ctx: HookContext) {
        val capsule = ctx.findClass("com.nothing.systemui.brightness.ui.compose.NTBrightnessCapsuleKt")
        val colorResource = ctx.findClass("androidx.compose.ui.res.ColorResources_androidKt").getMethod(
            "colorResource", Int::class.javaPrimitiveType, ctx.findClass("androidx.compose.runtime.Composer"), Int::class.javaPrimitiveType,
        )
        val effect1 = ctx.findClass("com.android.systemui.common.shared.colors.SurfaceEffectColors")
            .getDeclaredMethod("surfaceEffect1", Context::class.java)
        val app = Class.forName("android.app.ActivityThread").getMethod("currentApplication")
        var id = 0
        ctx.module.hook(colorResource).intercept { chain ->
            if (id == 0) {
                val context = app.invoke(null) as? Context ?: return@intercept chain.proceed()
                @Suppress("DiscouragedApi")
                id = context.resources.getIdentifier("brightness_color_background", "color", context.packageName).takeIf { it != 0 } ?: -1
            }
            if (chain.getArg(0) != id) return@intercept chain.proceed()
            chain.proceed()
            val argb = effect1.invoke(null, app.invoke(null)) as Int
            // Compose's sRGB Color: ARGB in the upper 32 bits.
            (argb.toLong() and 0xFFFFFFFFL) shl 32
        }
        // colorResource is small enough to be inlined into the capsule.
        for (m in capsule.declaredMethods) runCatching { ctx.deoptimize(m) }
    }

    /**
     * With separate notifications and Quick Settings panels (`dual_shade`), Nothing puts a
     * full-screen backdrop under the Quick Settings one, in the panel color forced opaque
     * (`panelBackgroundOpaque`) and at half alpha until the panel has settled: the blur behind
     * showed while it opened and was covered once open. AOSP has no backdrop, nor does the
     * notifications panel; with blur it is drawn clear (in the translucent panel color it doubled
     * the panel's own and left the blur faint).
     */
    private fun hookSeparateQsBackdrop(ctx: HookContext) {
        ctx.deoptimizeCallers(ctx.dex(DexQueries.QS_BACKDROP))
        // Only there: the brightness slider also takes the opaque color, for its mirror.
        val backdrop = ctx.findClass("com.android.systemui.shade.ui.composable.OverlayShadeKt")
            .declaredMethods.single { it.name == "OverlayShadeBackdrop" }
        var inBackdrop = false
        ctx.module.hook(backdrop).intercept { chain ->
            inBackdrop = true
            try {
                chain.proceed()
            } finally {
                inBackdrop = false
            }
        }
        // (blur, composer, changed) → Compose Color; 0 is Color.Transparent.
        val opaque = ctx.findClass("com.android.systemui.shade.ui.composable.OverlayShade\$Colors")
            .declaredMethods.single { it.name.startsWith("panelBackgroundOpaque-") }
        ctx.module.hook(opaque).intercept { chain ->
            val color = chain.proceed()
            if (inBackdrop && chain.getArg(0) as Boolean) 0L else color
        }
    }

    /** `ColorUtils.compositeColors(foreground, background)`. */
    private fun composite(fg: Int, bg: Int): Int {
        val fa = Color.alpha(fg) / 255f
        val ba = Color.alpha(bg) / 255f
        val a = fa + ba * (1 - fa)
        if (a == 0f) return 0
        fun channel(f: Int, b: Int) = ((f * fa + b * ba * (1 - fa)) / a).toInt().coerceIn(0, 255)
        return Color.argb(
            (a * 255).toInt(),
            channel(Color.red(fg), Color.red(bg)),
            channel(Color.green(fg), Color.green(bg)),
            channel(Color.blue(fg), Color.blue(bg)),
        )
    }
}
