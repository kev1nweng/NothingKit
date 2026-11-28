package io.github.kev1nweng.nothingkit.xposed.util

import android.app.Application
import android.content.res.Resources

/** Reads resources of the hooked app at call time (after its Application exists). */
object HostResources {

    private val currentApplication by lazy {
        Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
    }

    fun resources(): Resources? =
        runCatching { (currentApplication.invoke(null) as? Application)?.resources }.getOrNull()

    fun application(): Application? =
        runCatching { currentApplication.invoke(null) as? Application }.getOrNull()

    fun contentResolver() =
        runCatching { (currentApplication.invoke(null) as? Application)?.contentResolver }.getOrNull()

    /** A dimen of [pkg] converted to dp, or null if it doesn't exist on this build. */
    fun dimenDp(name: String, pkg: String): Float? {
        val res = resources() ?: return null
        @Suppress("DiscouragedApi")
        val id = res.getIdentifier(name, "dimen", pkg)
        if (id == 0) return null
        return res.getDimension(id) / res.displayMetrics.density
    }
}
