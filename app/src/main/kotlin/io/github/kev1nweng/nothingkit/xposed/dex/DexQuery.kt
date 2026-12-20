package io.github.kev1nweng.nothingkit.xposed.dex

import android.content.SharedPreferences
import android.os.Build
import java.io.File
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexClass
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod

/**
 * One DexKit analysis of an obfuscated app: finds members by content (strings, resource ids,
 * calls, field use) and returns them as dex descriptors, one per named [outputs] entry. Queries
 * run in the settings app at start-up (cached per APK, [DexCache]) and, on a cache miss, inside the
 * hooked process. No Xposed API here: both sides use it.
 */
class DexQuery(
    val id: String,
    val packageName: String,
    @param:androidx.annotation.StringRes val title: Int,
    /** Hook targets this query yields, in grid order. */
    val outputs: List<String>,
    /**
     * The dex file to analyze instead of the package's APK: system_server ([io.github.kev1nweng.nothingkit.shared.Packages.SYSTEM])
     * has no APK, so its queries name the framework jar holding their classes (also the cache key).
     */
    val apkPath: String? = null,
    private val find: DexEnv.() -> Map<String, String>,
) {
    fun run(env: DexEnv): Map<String, String> {
        val found = env.find()
        val missing = outputs.filterNot { it in found }
        check(missing.isEmpty()) { "$id: no result for $missing" }
        return found
    }
}

/**
 * What a query runs against: a DexKit bridge over the app's dex, and its resource ids (the settings
 * app asks the package's Resources; a hooked process reads [rClass]'s generated fields).
 */
class DexEnv(val bridge: DexKitBridge, private val resources: (rClass: String, type: String, name: String) -> Int) {
    fun resourceId(rClass: String, type: String, name: String): Int =
        resources(rClass, type, name).also { check(it != 0) { "resource $type/$name not found" } }

    /**
     * Every method of the app that calls one of [methods] (dex descriptors), as one output that
     * [DexResults.executables] reads back. Hooks on small methods deoptimize these: once the
     * background dexopt compiles the app (speed-profile), ART inlines small callees into their
     * callers and those calls skip the hook. `MethodData.callers` alone misses callers in another
     * dex file of the app (ART inlines across them), so the calls are also matched by descriptor.
     */
    fun callersOf(methods: Collection<String>): String {
        check(methods.isNotEmpty()) { "no methods to find callers of" }
        return methods.flatMap { d ->
            val sameDex = bridge.getMethodData(d)?.callers ?: error("$d not found")
            sameDex + bridge.findMethod { matcher { addInvoke(d) } }
        }
            .filter { it.name != "<clinit>" }
            .map { it.descriptor }.distinct().sorted().joinToString(LIST_SEPARATOR)
    }

    companion object {
        /** Separates the descriptors of a list output. */
        const val LIST_SEPARATOR = "\n"
    }
}

/** Resolved results of one query in the hooked process. */
class DexResults(val query: DexQuery, private val found: Map<String, String>, private val classLoader: ClassLoader) {
    /** Resolves [name] whatever its kind (method, field or class). */
    fun resolve(name: String): Any {
        val d = descriptor(name)
        return when {
            "(" in d || d.isEmpty() -> executables(name)
            "->" !in d -> type(name)
            else -> field(name)
        }
    }

    /** A method or constructor output, or a list of them ([DexEnv.callersOf]). */
    fun executables(name: String): List<java.lang.reflect.Executable> =
        descriptor(name).split(DexEnv.LIST_SEPARATOR).filter { it.isNotEmpty() }.map { d ->
            val m = DexMethod(d)
            if (m.isConstructor) m.getConstructorInstance(classLoader) else m.getMethodInstance(classLoader)
        }

    private fun descriptor(name: String) = found[name] ?: error("${query.id}.$name not in results")
    fun method(name: String): java.lang.reflect.Method =
        DexMethod(descriptor(name)).getMethodInstance(classLoader).apply { isAccessible = true }
    fun field(name: String): java.lang.reflect.Field =
        DexField(descriptor(name)).getFieldInstance(classLoader).apply { isAccessible = true }
    fun type(name: String): Class<*> = DexClass(descriptor(name)).getInstance(classLoader)
}

/**
 * Query results in remote preferences (group [GROUP], written by the settings app), valid for one
 * APK: [fingerprint] covers the system build (OTA updates keep /system files' sizes and mtimes
 * unreliable) and the APK's path, size and mtime (app updates).
 */
object DexCache {
    const val GROUP = "nothingkit_dex"

    /** Raise when a query finds something else in the same APK, so cached results are redone. */
    private const val REVISION = 2

    fun fingerprint(apkPath: String): String {
        val apk = File(apkPath)
        return "${Build.FINGERPRINT}|$apkPath|${apk.length()}|${apk.lastModified()}|r$REVISION"
    }

    private fun fingerprintKey(packageName: String) = "fp/$packageName"
    private fun resultKey(query: DexQuery, output: String) = "q/${query.id}/$output"
    private fun errorKey(query: DexQuery) = "err/${query.id}"

    fun hasFingerprint(prefs: SharedPreferences, packageName: String) = prefs.contains(fingerprintKey(packageName))

    fun isCurrent(prefs: SharedPreferences, packageName: String, apkPath: String) =
        prefs.getString(fingerprintKey(packageName), null) == fingerprint(apkPath)

    /** The cached results, if they were found for this exact APK. */
    fun read(prefs: SharedPreferences, query: DexQuery, apkPath: String): Map<String, String>? {
        if (!isCurrent(prefs, query.packageName, apkPath)) return null
        return query.outputs.associateWith { prefs.getString(resultKey(query, it), null) ?: return null }
    }

    fun error(prefs: SharedPreferences, query: DexQuery): String? = prefs.getString(errorKey(query), null)

    fun write(editor: SharedPreferences.Editor, query: DexQuery, result: Result<Map<String, String>>) {
        query.outputs.forEach { editor.remove(resultKey(query, it)) }
        editor.remove(errorKey(query))
        result.onSuccess { found -> found.forEach { (name, desc) -> editor.putString(resultKey(query, name), desc) } }
            .onFailure { editor.putString(errorKey(query), it.message ?: it.javaClass.name) }
    }

    fun writeFingerprint(editor: SharedPreferences.Editor, packageName: String, apkPath: String) {
        editor.putString(fingerprintKey(packageName), fingerprint(apkPath))
    }
}
