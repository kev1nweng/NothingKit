package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.os.CombinedVibration
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Nothing's `VibratorManagerService.vibrateInternal` first asks
 * `NtVibratorManagerImpl.isNeedToSkipVibrate(effect, opPkg)` and returns null when it says yes:
 * a prebaked effect (CLICK / TICK, i.e. every key press) within `persist.sys.vib_internal` ms
 * (default 50, 65 on this phone) of the previous one is dropped. The timer is global across
 * apps, and dropped requests are never recorded, so `dumpsys vibrator_manager` shows nothing
 * (logcat: `NtVibratorManagerImpl: Prebake effect need a interval`). Fast typing loses key
 * haptics. A new effect still cancels the ongoing one in VibratorManagerService as in AOSP.
 */
object HapticThrottleHook : Hook {
    override val feature = Features.HAPTIC_NO_THROTTLE

    private const val IMPL = "com.nothing.server.vibrator.NtVibratorManagerImpl"

    override fun install(ctx: HookContext) {
        val impl = ctx.findClassOrNull(IMPL) ?: run {
            ctx.logError("$IMPL not found, haptic throttle left as is")
            return
        }
        ctx.hookMethod(
            impl, "isNeedToSkipVibrate", CombinedVibration::class.java, String::class.java,
        ) { _ -> false }
    }
}
