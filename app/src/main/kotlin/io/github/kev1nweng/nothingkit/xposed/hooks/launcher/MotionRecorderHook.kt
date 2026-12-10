package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.MotionRecorderContract
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A flight recorder for motion glitches that can't be reproduced on demand: the launcher keeps
 * its last [LauncherTrace] lines in memory (nothing goes to logcat), and a tap on the module's
 * home-screen widget (which starts no launcher animation, so the moment is not overwritten by a
 * new one) saves them to `files/nothingkit_motion/<time>.txt` in the launcher's data directory.
 * The newest [KEEP] files are kept. Read them with a root shell.
 */
object MotionRecorderHook : Hook {
    override val feature = Features.DEBUG_MOTION_RECORDER

    private const val DIR = "nothingkit_motion"
    private const val KEEP = 20
    private const val TRIES = 40

    override fun install(ctx: HookContext) {
        LauncherTrace.enableRecorder()
        val currentApp = Class.forName("android.app.ActivityThread").getMethod("currentApplication")
        val main = Handler(Looper.getMainLooper())
        var tries = 0
        // The application does not exist yet when hooks install.
        main.post(object : Runnable {
            override fun run() {
                val app = runCatching { currentApp.invoke(null) as? Context }.getOrNull()
                if (app == null) {
                    if (++tries < TRIES) main.postDelayed(this, 250)
                    return
                }
                runCatching { register(ctx, app) }.onFailure { ctx.logError("Motion recorder: receiver", it) }
            }
        })
        ctx.log("Motion recorder on")
    }

    private fun register(ctx: HookContext, app: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val lines = LauncherTrace.snapshot()
                val wall = System.currentTimeMillis()
                val uptime = SystemClock.uptimeMillis()
                Thread {
                    val name = runCatching { save(app, lines, wall, uptime) }
                        .onFailure { ctx.logError("Motion recorder: save", it) }.getOrDefault("")
                    runCatching {
                        app.sendBroadcast(
                            Intent(MotionRecorderContract.ACTION_SAVED).setPackage(BuildConfig.APPLICATION_ID)
                                .putExtra(MotionRecorderContract.EXTRA_LINES, lines.size)
                                .putExtra(MotionRecorderContract.EXTRA_FILE, name),
                        )
                    }
                    ctx.log("Motion recorder: ${lines.size} lines saved as $name")
                }.start()
            }
        }
        app.registerReceiver(receiver, IntentFilter(MotionRecorderContract.ACTION_SAVE), Context.RECEIVER_EXPORTED)
    }

    private fun save(app: Context, lines: List<String>, wall: Long, uptime: Long): String {
        val dir = File(app.filesDir, DIR).apply { mkdirs() }
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(wall)) + ".txt"
        File(dir, name).bufferedWriter().use { w ->
            // Lines carry uptime ms: wall time = saved-at wall − (saved-at uptime − line's uptime).
            w.write("saved $wall wall, $uptime uptime; module ${BuildConfig.VERSION_NAME}; ${Build.FINGERPRINT}\n")
            for (l in lines) {
                w.write(l)
                w.write("\n")
            }
        }
        dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
        return name
    }
}
