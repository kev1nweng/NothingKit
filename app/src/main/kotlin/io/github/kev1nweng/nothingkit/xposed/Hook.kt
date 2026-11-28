package io.github.kev1nweng.nothingkit.xposed

import android.content.pm.ApplicationInfo
import android.util.Log
import io.github.kev1nweng.nothingkit.shared.Feature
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

    fun log(msg: String) = module.log(Log.INFO, TAG, "[$packageName] $msg")

    fun logError(msg: String, tr: Throwable? = null) =
        module.log(Log.ERROR, TAG, "[$packageName] $msg", tr)

    companion object {
        const val TAG = "NothingKit"
    }
}
