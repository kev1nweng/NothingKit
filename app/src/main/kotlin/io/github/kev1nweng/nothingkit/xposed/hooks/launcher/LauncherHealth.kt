package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.shared.LauncherHealthContract
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The director's self-check and degradation (plan §8.3). The level is what runs: 0 nothing,
 * 1 shadow only (events observed, nothing driven), 2 the home screen's channels (alpha, tip, card
 * gate, blur, scale), 3 also the window and icon layer (the sink), 4 also the cards. A level whose
 * event sources or guards failed to install stops below it; a violation at run time (our code
 * throwing in a frame or an event) drops the drive at once: every channel goes back to the host,
 * which then draws its own animation instead of a wrong one. The settings app's health row asks
 * for it ([LauncherHealthContract]).
 */
internal object LauncherHealth {
    /** The level running, from what is installed and on (a violation turns the drive off). */
    val level: Int
        get() = when {
            DirectorDrive.isOn() -> if (FluidWindowHook.sinkOn) 4 else 2
            DirectorShadow.isInstalled() -> 1
            else -> 0
        }
    @Volatile private var violation = ""
    @Volatile private var violations = 0
    private var registered = false
    private lateinit var ctx: HookContext

    fun install(ctx: HookContext) {
        this.ctx = ctx
    }

    /** Install is over: logs the level reached and why it is not higher (empty if nothing failed). */
    fun installed(why: String) {
        if (why.isNotEmpty()) record("install: $why")
        ctx.log("Launcher director level L$level${if (why.isNotEmpty()) " ($why)" else ""}")
    }

    /**
     * Our code failed at run time: the drive stops (the host's own animations from the next frame)
     * and the level falls to shadow. Never throws.
     */
    fun violation(what: String, t: Throwable? = null) {
        runCatching {
            violations++
            record("$what${t?.let { ": ${it.javaClass.simpleName} ${it.message}" } ?: ""}")
            if (t != null) ctx.logError("Launcher director: $what", t) else ctx.log("Launcher director: $what")
            // The window sink keeps flying (switching a flight's writer mid-way would show); its
            // reads of the drive (`iconScaleRef`…) fall back to the host's values once it is off.
            if (DirectorDrive.isOn()) DirectorDrive.degrade(what)
        }
    }

    /** A stuck state was found and undone ([RecentsStuckGuard]): kept and logged, the drive stays on. */
    fun healed(what: String) {
        runCatching {
            record("healed: $what")
            ctx.log("Launcher director: healed, $what")
            LauncherTrace.write("M healed: $what")
        }
    }

    private fun record(text: String) {
        violation = "${SystemClock.elapsedRealtime() / 1000}s $text"
    }

    /** Answers the settings app; registered once the launcher has a context. */
    fun register(context: Context) {
        if (registered) return
        registered = true
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    runCatching {
                        c.sendBroadcast(
                            Intent(LauncherHealthContract.ACTION_REPLY).setPackage(BuildConfig.APPLICATION_ID)
                                .putExtra(LauncherHealthContract.EXTRA_LEVEL, level)
                                .putExtra(LauncherHealthContract.EXTRA_VIOLATION, violation)
                                .putExtra(LauncherHealthContract.EXTRA_REPORT, report(c)),
                        )
                    }
                }
            }
            context.registerReceiver(receiver, IntentFilter(LauncherHealthContract.ACTION_REQUEST), Context.RECEIVER_EXPORTED)
        }.onFailure {
            registered = false
            ctx.logError("Launcher health receiver", it)
        }
    }

    private fun report(c: Context): String {
        val version = runCatching {
            c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode
        }.getOrDefault(-1L)
        return buildString {
            appendLine("L$level · violations $violations · healed ${RecentsStuckGuard.healed} · blur ${LauncherBlurGate.restHealed}")
            appendLine(DirectorShadow.healthLine())
            appendLine(DirectorDrive.healthLine())
            append("key ${Build.FINGERPRINT} · launcher $version")
        }
    }
}
