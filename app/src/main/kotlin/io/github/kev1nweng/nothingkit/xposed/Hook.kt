package io.github.kev1nweng.nothingkit.xposed

import android.util.Log
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/** One user-toggleable feature implemented as one or more hooks. */
interface Hook {
    val feature: Feature
    fun install(ctx: HookContext)
}

/** What a hook gets when it is installed into a target package. */
class HookContext(
    val module: XposedModule,
    val param: PackageReadyParam,
) {
    val packageName: String get() = param.packageName
    val classLoader: ClassLoader get() = param.classLoader

    fun findClass(name: String): Class<*> = Class.forName(name, false, classLoader)

    fun findClassOrNull(name: String): Class<*>? = runCatching { findClass(name) }.getOrNull()

    /** Hooks a declared method by name and parameter types. */
    fun hookMethod(
        clazz: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
        hooker: XposedInterface.Hooker,
    ): HookHandle {
        val method = clazz.getDeclaredMethod(name, *paramTypes)
        return module.hook(method).intercept(hooker)
    }

    fun log(msg: String) = module.log(Log.INFO, TAG, "[$packageName] $msg")

    fun logError(msg: String, tr: Throwable? = null) =
        module.log(Log.ERROR, TAG, "[$packageName] $msg", tr)

    companion object {
        const val TAG = "NothingKit"
    }
}
