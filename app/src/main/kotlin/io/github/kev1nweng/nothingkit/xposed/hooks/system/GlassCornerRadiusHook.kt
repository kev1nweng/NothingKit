package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.os.Build
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import kotlin.math.abs

/**
 * The display's corner radius comes from the framework's `rounded_corner_radius` /
 * `config_roundedCornerRadiusArray` (`RoundedCorners.getRoundedCornerRadius`): the `RoundedCorner`s
 * apps get from the display (system_server builds them into the display's info) and the radius
 * window animations start from (`ScreenDecorationsUtils.getWindowCornerRadius`, in the launcher
 * and SystemUI / WM Shell). On some panels the configured value is not the glass's (Phone (3):
 * 115 px configured, 127 px measured with the debug build's `CornerTestActivity`, a circle), so a
 * window just leaving the screen's edges showed a gap of uneven width in the corners.
 * [GLASS_RADIUS] replaces the configured value by the measured one per device; system_server
 * needs a reboot.
 */
object GlassCornerRadiusHook : Hook {
    override val feature = Features.GLASS_CORNER_RADIUS

    /** `Build.DEVICE` → the configured corner radius (px) and the glass's as measured. */
    private val GLASS_RADIUS = mapOf("Metroid" to (115 to 127))

    override fun install(ctx: HookContext) {
        val (config, glass) = GLASS_RADIUS[Build.DEVICE] ?: run {
            ctx.log("Glass corner radius: no measurement for ${Build.DEVICE}")
            return
        }
        val corners = Class.forName("android.view.RoundedCorners")
        corners.declaredMethods.filter { it.name == "getRoundedCornerRadius" && it.returnType == Int::class.javaPrimitiveType }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                val r = chain.proceed()
                if (r == config) glass else r
            }
        }
        // Its caller may have the read inlined.
        val window = Class.forName("com.android.internal.policy.ScreenDecorationsUtils")
            .getMethod("getWindowCornerRadius", android.content.Context::class.java)
        ctx.module.hook(window).intercept { chain ->
            val r = chain.proceed()
            if (r is Float && abs(r - config) < 0.5f) glass.toFloat() else r
        }
        ctx.log("Glass corner radius: $glass px (configured $config)")
    }
}
