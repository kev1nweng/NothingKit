package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/** Minimal example hook: logs after SystemUI's Application.onCreate runs. */
object DebugProbeHook : Hook {
    override val feature = Features.DEBUG_PROBE

    override fun install(ctx: HookContext) {
        val app = ctx.findClass("com.android.systemui.SystemUIApplication")
        ctx.hookMethod(app, "onCreate") { chain ->
            val result = chain.proceed()
            ctx.log("SystemUIApplication.onCreate finished")
            result
        }
    }
}
