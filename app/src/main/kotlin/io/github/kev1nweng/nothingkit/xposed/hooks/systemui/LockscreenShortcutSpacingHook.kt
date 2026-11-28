package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.HostResources

/**
 * The lockscreen shortcut row (flashlight / camera) is padded with
 * `keyguard_affordance_horizontal_offset` (32dp) on the sides but Nothing's
 * `nt_keyguard_lower_region_bottom_padding` (16dp) at the bottom.
 *
 * Moves only the two shortcut elements up by the difference (Modifier.offset), so the
 * indication text that shares the row stays where it is.
 */
object LockscreenShortcutSpacingHook : Hook {
    override val feature = Features.LOCKSCREEN_SHORTCUT_SPACING

    override fun install(ctx: HookContext) {
        val liftDp by lazy {
            val side = HostResources.dimenDp("keyguard_affordance_horizontal_offset", Packages.SYSTEM_UI)
            val bottom = HostResources.dimenDp("nt_keyguard_lower_region_bottom_padding", Packages.SYSTEM_UI)
            if (side == null || bottom == null) 0f else (side - bottom).coerceAtLeast(0f)
        }
        LockscreenElements.hookModifier(
            ctx,
            keys = {
                setOf(
                    LockscreenElements.key(ctx, "getStart", nested = "Shortcuts"),
                    LockscreenElements.key(ctx, "getEnd", nested = "Shortcuts"),
                )
            },
        ) { compose, modifier ->
            if (liftDp == 0f) null else compose.offset(modifier, 0f, -liftDp)
        }
    }
}
