package io.github.kev1nweng.nothingkit.xposed

import android.content.pm.ApplicationInfo
import android.util.Log
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.xposed.dex.DexCache
import io.github.kev1nweng.nothingkit.xposed.dex.DexEnv
import io.github.kev1nweng.nothingkit.xposed.dex.DexQuery
import io.github.kev1nweng.nothingkit.xposed.dex.DexResults
import io.github.kev1nweng.nothingkit.xposed.util.DexKit
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/** One user-toggleable feature implemented as one or more hooks. */
interface Hook {
    val feature: Feature

    /** Packages this hook installs into; defaults to all of the feature's targets. */
    val targets: Set<String> get() = feature.targets
    fun install(ctx: HookContext)
}

/** What a hook gets when it is installed into a target package (or system_server). */
class HookContext(
    val module: XposedModule,
    val packageName: String,
    val classLoader: ClassLoader,
    private val applicationInfo: ApplicationInfo?,
) {
    constructor(module: XposedModule, param: PackageReadyParam) :
        this(module, param.packageName, param.classLoader, param.applicationInfo)

    private var dexKitBridge: org.luckypray.dexkit.DexKitBridge? = null

    /**
     * A DexKit bridge over this package's APK (system_server: its class loader), opened on first
     * use and closed by [closeDexKit] once every hook of this install pass has run. For members
     * the app's obfuscation renames: find them by what they contain (strings, resource ids, calls,
     * signatures) instead of by name.
     */
    val dexKit: org.luckypray.dexkit.DexKitBridge
        get() = dexKitBridge ?: DexKit.open(applicationInfo?.sourceDir, classLoader).also {
            dexKitBridge = it
            log("DexKit opened")
        }

    private val dexPrefs by lazy {
        runCatching { module.getRemotePreferences(DexCache.GROUP) }
            .onFailure { logError("DexKit cache unavailable", it) }.getOrNull()
    }

    /**
     * [query]'s results for this process: from the settings app's start-up analysis when it was
     * made for this exact APK and system build ([DexCache]), else analyzed here and now.
     */
    fun dex(query: DexQuery): DexResults {
        val apk = query.apkPath ?: applicationInfo?.sourceDir
        val cached = if (apk != null) dexPrefs?.let { DexCache.read(it, query, apk) } else null
        if (cached != null) {
            val results = DexResults(query, cached, classLoader)
            // A stale entry (same fingerprint, different code) must not stick: check it resolves.
            if (runCatching { query.outputs.forEach { results.resolve(it) } }.isSuccess) return results
            logError("${query.id}: cached results do not resolve, analyzing again")
        }
        // A query over one framework jar opens a bridge over just that jar, not the whole class loader.
        val own = query.apkPath?.let { DexKit.open(it, classLoader) }
        val found = try {
            val env = DexEnv(own ?: dexKit) { rClass, type, name ->
                runCatching { findClass("$rClass\$$type").getField(name).getInt(null) }.getOrDefault(0)
            }
            query.run(env)
        } finally {
            own?.close()
        }
        log("${query.id}: analyzed in process${if (apk != null && dexPrefs != null) " (no cache for this APK)" else ""}: $found")
        return DexResults(query, found, classLoader)
    }

    fun closeDexKit() {
        dexKitBridge?.close()
        dexKitBridge = null
    }

    fun findClass(name: String): Class<*> = Class.forName(name, false, classLoader)

    fun findClassOrNull(name: String): Class<*>? = runCatching { findClass(name) }.getOrNull()

    /** The package's Application class as declared in its manifest, if any. */
    fun applicationClassOrNull(): Class<*>? =
        applicationInfo?.className?.let { findClassOrNull(it) }

    /**
     * Hooks a method by name and parameter types, declared on [clazz] or the nearest superclass
     * (note: hooking an inherited method affects every subclass that doesn't override it).
     */
    fun hookMethod(
        clazz: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
        hooker: XposedInterface.Hooker,
    ): HookHandle {
        val method = generateSequence(clazz) { it.superclass }
            .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod(name, *paramTypes) }.getOrNull() }
            ?: throw NoSuchMethodException("${clazz.name}.$name(${paramTypes.joinToString { it.name }})")
        return module.hook(method).intercept(hooker)
    }

    /**
     * Forces [executable] to run interpreted, so hooks on small methods it inlined
     * (common for private Compose helpers) still take effect.
     */
    fun deoptimize(executable: java.lang.reflect.Executable) {
        if (!module.deoptimize(executable)) logError("Could not deoptimize $executable")
    }

    /**
     * Deoptimizes the callers a query found under [output] ([io.github.kev1nweng.nothingkit.xposed.dex.DexEnv.callersOf]),
     * so hooks on the small methods they call survive a speed-profile compile.
     */
    fun deoptimizeCallers(results: DexResults, output: String = "callers") {
        val callers = results.executables(output)
        val failed = callers.count { !module.deoptimize(it) }
        log("${results.query.id}: deoptimized ${callers.size - failed} callers${if (failed > 0) ", $failed failed" else ""}")
    }

    fun log(msg: String) = module.log(Log.INFO, TAG, "[$packageName] $msg")

    fun logError(msg: String, tr: Throwable? = null) =
        module.log(Log.ERROR, TAG, "[$packageName] $msg", tr)

    companion object {
        const val TAG = "NothingKit"
    }
}
