package io.github.kev1nweng.nothingkit.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.LockscreenCarrier
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.ui.FrameworkState
import io.github.kev1nweng.nothingkit.xposed.dex.DexCache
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
 * Set the lock screen carrier name (no `text`: empty, the stock name):
 *
 *     adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver \
 *         -a io.github.kev1nweng.nothingkit.SET_CARRIER_TEXT --es text <text>
 *
 * Clear the DexKit cache, so the app runs its start-up analysis again on next launch:
 *
 *     adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver \
 *         -a io.github.kev1nweng.nothingkit.CLEAR_DEX_CACHE
 *
 * Post a heads-up notification that opens the module app (a real app, so it can be dragged into
 * Nothing's pop-up view; shell-posted notifications can't carry a content intent):
 *
 *     adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver \
 *         -a io.github.kev1nweng.nothingkit.POST_TEST_NOTIFICATION [--ei id 2] [--ei lines 5]
 *
 * (`id`, default 1: a re-post of the same id gets no new heads-up; `lines`: a big text of that
 * many lines and an action, for a taller banner.)
 *
 * Result code: 0 ok, 1 bad arguments, 2 framework not connected.
 */
class DebugPrefsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == POST_TEST_NOTIFICATION) {
            postTestNotification(context, intent.getIntExtra("id", 1), intent.getIntExtra("lines", 1))
            return
        }
        if (intent.action == CLEAR_DEX_CACHE) {
            withService { it.getRemotePreferences(DexCache.GROUP).edit().clear().commit(); Log.i(TAG, "DexKit cache cleared") }
            return
        }
        if (intent.action == SET_CARRIER_TEXT) {
            val text = intent.getStringExtra("text").orEmpty().take(LockscreenCarrier.MAX_LENGTH)
            withService {
                it.getRemotePreferences(ModulePrefs.GROUP).edit().putString(LockscreenCarrier.KEY_TEXT, text).commit()
                Log.i(TAG, "${LockscreenCarrier.KEY_TEXT} = \"$text\"")
            }
            return
        }
        val key = intent.getStringExtra("key")
        val known = Features.all.map { it.key } + Category.entries.map { it.masterKey }
        if (key == null || key !in known || !intent.hasExtra("enabled")) {
            Log.w(TAG, "Unknown or missing key/enabled: $key (known: ${known.joinToString()})")
            resultCode = 1
            return
        }
        val enabled = intent.getBooleanExtra("enabled", false)
        withService {
            it.getRemotePreferences(ModulePrefs.GROUP).edit().putBoolean(key, enabled).commit()
            Log.i(TAG, "$key = $enabled")
        }
    }

    private fun postTestNotification(context: Context, id: Int, lines: Int) {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(
            android.app.NotificationChannel("debug_test", "Debug test", android.app.NotificationManager.IMPORTANCE_HIGH),
        )
        val open = android.app.PendingIntent.getActivity(
            context, 0,
            Intent(context, io.github.kev1nweng.nothingkit.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = android.app.Notification.Builder(context, "debug_test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("NothingKit")
            .setContentText("Test notification $id")
            .setContentIntent(open)
            .setAutoCancel(true)
            .apply {
                if (lines > 1) {
                    style = android.app.Notification.BigTextStyle()
                        .bigText((1..lines).joinToString("\n") { "Test notification $id, line $it" })
                    // Without an action the banner stays the compact one-line layout.
                    addAction(android.app.Notification.Action.Builder(null, "Open", open).build())
                }
            }
            .build()
        runCatching { nm.notify(id, n) }.onFailure { Log.e(TAG, "notify failed", it); resultCode = 1 }
    }

    private fun withService(block: (io.github.libxposed.service.XposedService) -> Unit) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            // The framework binds to the module app shortly after its process starts.
            val service = withTimeoutOrNull(5_000) { FrameworkState.service.filterNotNull().first() }
            if (service == null) {
                Log.e(TAG, "Framework service not connected; is the module enabled?")
                pending.resultCode = 2
            } else {
                block(service)
                pending.resultCode = 0
            }
            pending.finish()
        }
    }

    private companion object {
        const val TAG = "NothingKitDebug"
        const val CLEAR_DEX_CACHE = "io.github.kev1nweng.nothingkit.CLEAR_DEX_CACHE"
        const val SET_CARRIER_TEXT = "io.github.kev1nweng.nothingkit.SET_CARRIER_TEXT"
        const val POST_TEST_NOTIFICATION = "io.github.kev1nweng.nothingkit.POST_TEST_NOTIFICATION"
    }
}
