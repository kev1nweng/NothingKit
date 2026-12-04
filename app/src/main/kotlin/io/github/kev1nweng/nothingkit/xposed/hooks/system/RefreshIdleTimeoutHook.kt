package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.RefreshIdle
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.lang.reflect.Method

/**
 * The display drops from its peak refresh rate to the minimum (120 → 60Hz) when SurfaceFlinger's
 * idle timer sees no new frames for `ro.surface_flinger.set_idle_timer_ms` (1050ms here). Nothing's
 * SurfaceFlinger takes a runtime override through a private transaction (2005: enable, timeout ms;
 * logcat `enable idle fps: …`), which nt-services' `NtRefreshRateController` sends only when a
 * focused app's `display_refresh_rate_config.json` entry disables the idle timer (games) or sets
 * its own `idlefpstimeout`, and with timeout 0 (stock interval) once that app leaves.
 *
 * Its sender (`v(boolean disable, int timeout)`, [DexQueries.IDLE_FPS]) keeps a disable as is and
 * replaces the stock interval with ours (a shorter per-app one wins); the controller's first vote
 * after boot sends ours once, and so does a change of [RefreshIdle.KEY_MS]. A timeout of 0 would
 * turn the timer off and pin the peak rate, so values are clamped to [RefreshIdle.MIN_MS].
 */
object RefreshIdleTimeoutHook : Hook {
    override val feature = Features.REFRESH_IDLE_TIMEOUT

    private const val CONTROLLER = "com.android.server.wm.NtRefreshRateController"

    private lateinit var ctx: HookContext
    private lateinit var setIdle: Method
    private val worker by lazy { Handler(HandlerThread("NothingKitRefreshIdle").apply { start() }.looper) }

    @Volatile private var timeoutMs = RefreshIdle.DEFAULT_MS
    @Volatile private var controller: Any? = null
    @Volatile private var disabled = false
    private var prefs: SharedPreferences? = null

    // Remote preferences hold listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key != RefreshIdle.KEY_MS) return@OnSharedPreferenceChangeListener
        timeoutMs = RefreshIdle.clamp(p.getInt(key, RefreshIdle.DEFAULT_MS))
        worker.post { if (!disabled) send() }
    }

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        setIdle = ctx.dex(DexQueries.IDLE_FPS).method("setIdle")
        val controllerClass = setIdle.declaringClass

        prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { ctx.logError("Refresh idle timeout: no remote preferences", it) }.getOrNull()
        prefs?.let {
            timeoutMs = RefreshIdle.clamp(it.getInt(RefreshIdle.KEY_MS, RefreshIdle.DEFAULT_MS))
            it.registerOnSharedPreferenceChangeListener(prefsListener)
        }

        ctx.module.hook(setIdle).intercept { chain ->
            controller = chain.thisObject
            val disable = chain.getArg(0) as Boolean
            disabled = disable
            if (disable) return@intercept chain.proceed()
            val own = chain.getArg(1) as Int
            val ms = if (own > 0) minOf(own, timeoutMs) else timeoutMs
            chain.proceed(arrayOf<Any?>(false, ms))
        }

        // Public (INtRefreshRateController), so not renamed. Runs for every window's vote: only
        // the first one, once the display and SurfaceFlinger are up, sends the timeout.
        val update = controllerClass.getDeclaredMethod("updateVoteResult")
        ctx.module.hook(update).intercept { chain ->
            val result = chain.proceed()
            if (controller == null) {
                controller = chain.thisObject
                worker.post { if (!disabled) send() }
            }
            result
        }
        ctx.log("Refresh idle timeout: ${timeoutMs}ms (${CONTROLLER.substringAfterLast('.')}.${setIdle.name})")
    }

    /** Sends the idle timer through the controller's own sender (our hook fills in the timeout). */
    private fun send() {
        val c = controller ?: return
        runCatching { setIdle.invoke(c, false, 0) }
            .onSuccess { ctx.log("Refresh idle timeout set to ${timeoutMs}ms") }
            .onFailure { ctx.logError("Refresh idle timeout: send failed", it) }
    }
}
