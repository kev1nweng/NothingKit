package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * On Nothing OS 5.0 the gesture handle is not drawn by SystemUI: the navigation bar window
 * is Nothing Launcher's taskbar, and the handle is its `StashedHandleView`.
 *
 * After every SystemUI state update, hide that view while the keyguard (or bouncer) is
 * showing and not occluded. Gestures keep working: they are handled by the launcher's
 * TouchInteractionService, not by this view.
 *
 * Hidden by its transition alpha, which nothing in the taskbar writes. Its visibility is the
 * host's: the handle's `MultiValueAlpha` sets it from the alpha at every alpha write
 * (`setUpdateVisibility(true)`), so an alpha animation running after the state update (on waking
 * the screen) showed the handle again on the lockscreen.
 */
object LockscreenNavHandleHook : Hook {
    override val feature = Features.LOCKSCREEN_HIDE_NAV_HANDLE
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val CONTROLLER = "com.android.launcher3.taskbar.StashedHandleViewController"

    // QuickStepContract.SYSUI_STATE_* (values from this build's launcher).
    private const val BOUNCER_SHOWING = 1L shl 3
    private const val KEYGUARD_SHOWING = 1L shl 6
    private const val KEYGUARD_OCCLUDED = 1L shl 9
    private const val KEYGUARD_GOING_AWAY = 1L shl 31

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass(CONTROLLER)
        val handleField = controller.getDeclaredField("mStashedHandleView").apply { isAccessible = true }
        val update = controller.getDeclaredMethod("updateStateForSysuiFlags", Long::class.javaPrimitiveType)

        ctx.module.hook(update).intercept { chain ->
            val result = chain.proceed()
            val flags = chain.getArg(0) as Long
            val onLockscreen = flags and (KEYGUARD_SHOWING or BOUNCER_SHOWING) != 0L &&
                flags and (KEYGUARD_OCCLUDED or KEYGUARD_GOING_AWAY) == 0L
            (handleField.get(chain.thisObject) as? View)?.transitionAlpha = if (onLockscreen) 0f else 1f
            result
        }
    }
}
