package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.provider.Settings
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.HostResources

/**
 * SystemUI half of "hide the navigation handle on the lockscreen": once the handle is gone,
 * move the indication text (charging info, "swipe up to open"…) down into the freed space.
 *
 * Places the text midway between the fingerprint ring and the bottom screen edge. Measured on
 * Nothing Phone (3) (480dpi): ring bottom at y≈2654px, screen edge 2800px → midpoint ≈2727px;
 * the text line is centered at ≈2711px by default, so shift by 16px (≈5.3dp).
 * Only applied in gesture navigation, the only mode that draws a handle.
 */
object LockscreenIndicationOffsetHook : Hook {
    override val feature = Features.LOCKSCREEN_HIDE_NAV_HANDLE
    override val targets = setOf(Packages.SYSTEM_UI)

    private const val SHIFT_DP = 16f / 3f
    private const val NAV_MODE_GESTURAL = 2

    override fun install(ctx: HookContext) {
        LockscreenElements.hookModifier(
            ctx,
            keys = { setOf(LockscreenElements.key(ctx, "getIndicationArea")) },
        ) { compose, modifier ->
            if (isGestureNav()) compose.offset(modifier, 0f, SHIFT_DP) else null
        }
    }

    private fun isGestureNav(): Boolean {
        val resolver = HostResources.contentResolver() ?: return false
        return Settings.Secure.getInt(resolver, "navigation_mode", 0) == NAV_MODE_GESTURAL
    }
}
