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
 *
 * On unlock Nothing hides the rest of the lockscreen at once, but the shortcuts follow
 * `LockscreenToGoneTransitionViewModel.shortcutsAlpha` (`1 - step` over the first 200ms), so they
 * lingered over the revealed app / home. Its step lambda returns 0 here, hiding them with the rest.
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
        runCatching { hideOnUnlock(ctx) }.onFailure { ctx.logError("Shortcuts keep their unlock fade", it) }
    }

    private fun hideOnUnlock(ctx: HookContext) {
        // The step lambda is a synthetic Function1 (Float -> 1 - Float); the class's other Function1
        // lambdas take booleans or compute something else.
        val name = "com.android.systemui.keyguard.ui.viewmodel.LockscreenToGoneTransitionViewModel"
        val lambdas = (0 until 16).mapNotNull { ctx.findClassOrNull("$name\$\$ExternalSyntheticLambda$it") }
            .mapNotNull { c -> c.declaredMethods.singleOrNull { it.name == "invoke" && it.parameterCount == 1 } }
        if (lambdas.isEmpty()) return ctx.logError("Shortcuts: LockscreenToGoneTransitionViewModel lambdas not found")
        for (m in lambdas) {
            ctx.module.hook(m).intercept { chain ->
                val result = chain.proceed()
                val step = chain.getArg(0)
                if (step is Float && result is Float && result == 1f - step) 0f else result
            }
        }
        ctx.log("Shortcuts hide with the lockscreen on unlock (${lambdas.size} lambdas)")
    }
}
