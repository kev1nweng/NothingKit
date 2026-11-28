package io.github.kev1nweng.nothingkit.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.ui.FrameworkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug builds only: sets a feature toggle in the framework's remote preferences, so features
 * can be switched from adb even while the phone is locked:
 *
 *     adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver \
 *         -a io.github.kev1nweng.nothingkit.SET_FEATURE --es key <feature_key or category_xxx> --ez enabled true
 *
 * Result code: 0 ok, 1 bad arguments, 2 framework not connected.
 */
class DebugPrefsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra("key")
        val known = Features.all.map { it.key } + Category.entries.map { it.masterKey }
        if (key == null || key !in known || !intent.hasExtra("enabled")) {
            Log.w(TAG, "Unknown or missing key/enabled: $key (known: ${known.joinToString()})")
            resultCode = 1
            return
        }
        val enabled = intent.getBooleanExtra("enabled", false)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            // The framework binds to the module app shortly after its process starts.
            val service = withTimeoutOrNull(5_000) { FrameworkState.service.filterNotNull().first() }
            if (service == null) {
                Log.e(TAG, "Framework service not connected; is the module enabled?")
                pending.resultCode = 2
            } else {
                service.getRemotePreferences(ModulePrefs.GROUP).edit().putBoolean(key, enabled).commit()
                Log.i(TAG, "$key = $enabled")
                pending.resultCode = 0
            }
            pending.finish()
        }
    }

    private companion object {
        const val TAG = "NothingKitDebug"
    }
}
