package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Debug: SystemUI adds FLAG_SECURE to the notification shade window while the bouncer
 * (PIN / pattern / password) is showing, which makes screenshots black. Clear it right before
 * the layout params are applied so the bouncer can be captured for layout work.
 */
object AllowSecureCaptureHook : Hook {
    override val feature = Features.DEBUG_ALLOW_SECURE_CAPTURE

    private const val CONTROLLER = "com.android.systemui.shade.NotificationShadeWindowControllerImpl"

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass(CONTROLLER)
        val lpChanged = controller.getDeclaredField("mLpChanged").apply { isAccessible = true }
        val apply = controller.getDeclaredMethod("applyWindowLayoutParams")

        ctx.module.hook(apply).intercept { chain ->
            (lpChanged.get(chain.thisObject) as? WindowManager.LayoutParams)?.let {
                it.flags = it.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            }
            chain.proceed()
        }
    }
}
