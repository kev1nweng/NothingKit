package io.github.kev1nweng.nothingkit.xposed.util

import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.result.MethodData

/**
 * DexKit (bundled; `libdexkit.so` loads from the module APK through the module's class loader).
 * Queries run on the hooked app's dex files and return descriptors; `getMethodInstance(classLoader)`
 * etc. turn them into reflection objects of the target class loader.
 */
object DexKit {
    private val loaded by lazy { System.loadLibrary("dexkit") }

    fun open(apkPath: String?, classLoader: ClassLoader): DexKitBridge {
        loaded
        return if (apkPath != null) DexKitBridge.create(apkPath) else DexKitBridge.create(classLoader, true)
    }
}

/** usingStrings with whole-string matches (DexKit's vararg overload matches substrings). */
fun MethodMatcher.usingExactStrings(vararg strings: String): MethodMatcher =
    usingStrings(strings.asList(), StringMatchType.Equals, false)

/** The only element, or an error naming what was looked for and how many matched. */
fun <T> List<T>.singleOrFail(what: String): T =
    singleOrNull() ?: error("$what: ${size} matches${if (size in 2..5) " ($this)" else ""}")

/** The only result, as a Method of [classLoader]. */
fun List<MethodData>.singleMethod(what: String, classLoader: ClassLoader): java.lang.reflect.Method =
    singleOrFail(what).getMethodInstance(classLoader)
