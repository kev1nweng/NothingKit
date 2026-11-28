package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/** Minimal example hook: logs after SystemUI's Application.onCreate runs. */
object DebugProbeHook : Hook {
    override val feature = Features.DEBUG_PROBE

    override fun install(ctx: HookContext) {
        // The class name varies by release (Android 17 / Nothing OS 5.0 uses
        // com.android.systemui.application.impl.SystemUIApplicationImpl), so take it from the manifest.
        val app = ctx.applicationClassOrNull()
            ?: error("No Application class declared for ${ctx.packageName}")
        ctx.hookMethod(app, "onCreate") { chain ->
            val result = chain.proceed()
            ctx.log("${app.name}.onCreate finished")
            result
        }
    }
}
