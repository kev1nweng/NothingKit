package io.github.kev1nweng.nothingkit.xposed.util

import android.provider.Settings

/**
 * Whether notifications and Quick Settings are separate panels (AOSP's dual shade: two overlays
 * instead of scenes). SystemUI switches as soon as the setting changes, so this is read each time
 * (the settings provider's values are cached in the process).
 */
object DualShade {
    const val SETTING = "dual_shade"

    val on: Boolean
        get() = runCatching { Settings.Secure.getInt(HostResources.contentResolver()!!, SETTING, 0) == 1 }.getOrDefault(false)
}
