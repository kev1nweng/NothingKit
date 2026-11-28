package io.github.kev1nweng.nothingkit.xposed

import android.content.SharedPreferences
import android.util.Log
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/**
 * Entry point, listed in META-INF/xposed/java_init.list.
 * The framework attaches itself before onModuleLoaded; do no work in the constructor.
 */
class NothingKitModule : XposedModule() {

    private val tag = HookContext.TAG

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(
            Log.INFO, tag,
            "Loaded in ${param.processName} on $frameworkName $frameworkVersion (API $apiVersion)",
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        // A scoped process may load other packages too; only act on its own package.
        if (!param.isFirstPackage) return

        val candidates = HookRegistry.hooks.filter { param.packageName in it.feature.targets }
        if (candidates.isEmpty()) return

        val prefs = remotePrefsOrNull()
        val ctx = HookContext(this, param)
        for (hook in candidates) {
            val feature = hook.feature
            val enabled = prefs?.getBoolean(feature.key, feature.defaultEnabled) ?: feature.defaultEnabled
            if (!enabled) continue
            runCatching { hook.install(ctx) }
                .onSuccess { ctx.log("Installed ${feature.key}") }
                .onFailure { ctx.logError("Failed to install ${feature.key}", it) }
        }
    }

    private fun remotePrefsOrNull(): SharedPreferences? =
        runCatching { getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { log(Log.WARN, tag, "Remote preferences unavailable, using defaults", it) }
            .getOrNull()
}
