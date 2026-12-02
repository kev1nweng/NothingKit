package io.github.kev1nweng.nothingkit.ui

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.xposed.dex.DexCache
import io.github.kev1nweng.nothingkit.xposed.dex.DexEnv
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import io.github.kev1nweng.nothingkit.xposed.dex.DexQuery
import io.github.kev1nweng.nothingkit.xposed.util.DexKit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Start-up analysis: runs every [DexQueries] query over the installed target APKs in this app and
 * stores the results for the hooked processes ([DexCache], remote preferences). Needed when a
 * package has no results for its current APK and system build (first run, app or OTA update).
 */
object DexInit {
    enum class State { Waiting, Running, Done, Failed }

    /** Why analysis is needed (a string resource), or null when every target's cache is current. */
    fun reason(context: Context, prefs: SharedPreferences): Int? {
        val stale = DexQueries.all.map { it.packageName }.distinct().filter { pkg ->
            val apk = info(context, pkg)?.sourceDir ?: return@filter false
            // Also stale when a query (new, or with new outputs) has neither results nor an error.
            !DexCache.isCurrent(prefs, pkg, apk) || DexQueries.all.any {
                it.packageName == pkg && DexCache.read(prefs, it, apk) == null && DexCache.error(prefs, it) == null
            }
        }
        if (stale.isEmpty()) return null
        val first = stale.none { DexCache.hasFingerprint(prefs, it) }
        return if (first) R.string.init_reason_first else R.string.init_reason_update
    }

    /** (passed, total) hook targets of the last analysis, counting packages not installed as passed. */
    fun summary(context: Context, prefs: SharedPreferences): Pair<Int, Int> {
        val passed = DexQueries.all.filter { q ->
            val apk = info(context, q.packageName)?.sourceDir ?: return@filter true
            DexCache.read(prefs, q, apk) != null
        }.sumOf { it.outputs.size }
        return passed to DexQueries.all.sumOf { it.outputs.size }
    }

    /**
     * Runs all queries; [onUpdate] gets each query's state (and results or error) as it goes, on
     * the caller's thread. Each query shows for at least [MIN_STEP_MS] so the grid can follow.
     */
    suspend fun run(
        context: Context,
        prefs: SharedPreferences,
        onUpdate: (DexQuery, State, Map<String, String>?, String?) -> Unit,
    ) {
        for ((pkg, queries) in DexQueries.all.groupBy { it.packageName }) {
            val info = info(context, pkg)
            if (info == null) {
                queries.forEach { onUpdate(it, State.Failed, null, context.getString(R.string.init_not_installed, pkg)) }
                continue
            }
            val editor = prefs.edit()
            val bridge = withContext(Dispatchers.Default) { DexKit.open(info.sourceDir, DexInit::class.java.classLoader!!) }
            try {
                val res = context.packageManager.getResourcesForApplication(info)
                val env = DexEnv(bridge) { _, type, name -> res.getIdentifier(name, type, pkg) }
                for (q in queries) {
                    onUpdate(q, State.Running, null, null)
                    val start = SystemClock.uptimeMillis()
                    val result = withContext(Dispatchers.Default) { runCatching { q.run(env) } }
                    delay((MIN_STEP_MS - (SystemClock.uptimeMillis() - start)).coerceAtLeast(0))
                    DexCache.write(editor, q, result)
                    result.onSuccess { onUpdate(q, State.Done, it, null) }
                        .onFailure { onUpdate(q, State.Failed, null, it.message ?: it.javaClass.simpleName) }
                }
                DexCache.writeFingerprint(editor, pkg, info.sourceDir)
            } finally {
                bridge.close()
                editor.apply()
            }
        }
    }

    private const val MIN_STEP_MS = 420L

    private fun info(context: Context, pkg: String): ApplicationInfo? =
        runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.getOrNull()
}
