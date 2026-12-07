package io.github.kev1nweng.nothingkit.xposed

import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LauncherDirector
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LauncherTrace
import io.github.kev1nweng.nothingkit.shared.Feature
import android.content.SharedPreferences
import android.util.Log
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import io.github.kev1nweng.nothingkit.shared.Packages

/**
 * Entry point, listed in META-INF/xposed/java_init.list.
 * The framework attaches itself before onModuleLoaded; do no work in the constructor.
 */
class NothingKitModule : XposedModule() {

    private val tag = HookContext.TAG

    /**
     * "package/hookClass" pairs already installed in this process. onPackageReady can fire
     * again for the same package (e.g. SystemUI creating extra package contexts on
     * Nothing OS 5.0), and hooks must not be installed twice.
     */
    private val installed = HashSet<String>()

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(
            Log.INFO, tag,
            "Loaded in ${param.processName} on $frameworkName $frameworkVersion (API $apiVersion)",
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        // A scoped process may load other packages too; only act on its own package.
        if (!param.isFirstPackage) return

        val candidates = synchronized(installed) {
            HookRegistry.hooks.filter {
                (param.packageName in it.targets ||
                    Packages.INPUT_METHODS in it.targets && param.packageName !in Packages.NAMED) &&
                    installed.add("${param.packageName}/${it.javaClass.name}")
            }
        }
        if (candidates.isEmpty()) return
        installAll(HookContext(this, param), candidates)
    }

    /** system_server is scoped as [Packages.SYSTEM] ("系统框架" in the manager). */
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        val candidates = synchronized(installed) {
            HookRegistry.hooks.filter {
                Packages.SYSTEM in it.targets && installed.add("${Packages.SYSTEM}/${it.javaClass.name}")
            }
        }
        if (candidates.isEmpty()) return
        installAll(HookContext(this, Packages.SYSTEM, param.classLoader, null), candidates)
    }

    private fun installAll(ctx: HookContext, candidates: List<Hook>) {
        if (ctx.packageName == Packages.NOTHING_LAUNCHER && LauncherTrace.native()) {
            // Debugging: the launcher as Nothing ships it, with only the trace (docs/launcher-director.md M1).
            ctx.log("Launcher hooks skipped: trace flag N")
            runCatching { LauncherTrace.install(ctx) }.onFailure { ctx.logError("Trace failed", it) }
            ctx.closeDexKit()
            return
        }
        val prefs = remotePrefsOrNull()
        fun enabled(feature: Feature): Boolean {
            val category = feature.category
            val masterOn = prefs?.getBoolean(category.masterKey, category.masterDefault) ?: category.masterDefault
            return masterOn && (prefs?.getBoolean(feature.key, feature.defaultEnabled) ?: feature.defaultEnabled)
        }
        if (ctx.packageName == Packages.NOTHING_LAUNCHER) LauncherDirector.decide(::enabled)
        for (hook in candidates) {
            val feature = hook.feature
            if (!enabled(feature)) continue
            runCatching { hook.install(ctx) }
                .onSuccess { ctx.log("Installed ${feature.key}") }
                .onFailure { ctx.logError("Failed to install ${feature.key}", it) }
        }
        ctx.closeDexKit()
    }

    private fun remotePrefsOrNull(): SharedPreferences? =
        runCatching { getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { log(Log.WARN, tag, "Remote preferences unavailable, using defaults", it) }
            .getOrNull()
}
