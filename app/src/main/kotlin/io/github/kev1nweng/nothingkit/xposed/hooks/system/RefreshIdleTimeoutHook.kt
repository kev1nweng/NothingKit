package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.RefreshIdle
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * SurfaceFlinger drops the display to its minimum rate (120 → 60Hz) when an idle timer expires.
 * Nothing's SF has two: AOSP's per-display one, reset by every commit (so it counts from the last
 * frame), and its own `SecondIdleTimer` (`ro.vendor.display.set_second_timer_ms`, else
 * `set_idle_timer_ms` = 1050ms), reset only by touch (`notifyPowerBoost`), which ends animations
 * that outlive the gesture at 60Hz. Nothing's private transaction 2005 only sets the second one,
 * so it is left at stock here.
 *
 * The frame timer's interval comes from the display manager's policy: AOSP's
 * `DesiredDisplayModeSpecs.idleScreenRefreshRateConfig` (`RefreshRateSelector::setPolicy`
 * restarts the timer with it). Every spec sent to SF gets ours; a change of [RefreshIdle.KEY_MS]
 * re-sends the last one per display. Android 17 sends them as an array with an apply token
 * (`setDesiredDisplayModeSpecs(IBinder, DesiredDisplayModeSpecs[])`, display token in each spec);
 * AOSP 15/16 took `(IBinder displayToken, DesiredDisplayModeSpecs)`.
 */
object RefreshIdleTimeoutHook : Hook {
    override val feature = Features.REFRESH_IDLE_TIMEOUT

    private const val SPECS = "android.view.SurfaceControl\$DesiredDisplayModeSpecs"
    private const val IDLE_CONFIG = "android.view.SurfaceControl\$IdleScreenRefreshRateConfig"

    private lateinit var ctx: HookContext
    private lateinit var setSpecs: Method
    private lateinit var copySpecs: Constructor<*>
    private lateinit var newIdleConfig: Constructor<*>
    private lateinit var idleConfigField: Field
    private var displayTokenField: Field? = null
    private var specsArray = false
    private val worker by lazy { Handler(HandlerThread("NothingKitRefreshIdle").apply { start() }.looper) }

    @Volatile private var timeoutMs = RefreshIdle.DEFAULT_MS
    private var prefs: SharedPreferences? = null

    /** Last specs the display manager sent, per display token (its values, not ours). */
    private val lastSpecs = HashMap<IBinder, Any>()

    // Remote preferences hold listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key != RefreshIdle.KEY_MS) return@OnSharedPreferenceChangeListener
        timeoutMs = RefreshIdle.clamp(p.getInt(key, RefreshIdle.DEFAULT_MS))
        worker.post(::resend)
    }

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        val specs = ctx.findClass(SPECS)
        val arrayType = java.lang.reflect.Array.newInstance(specs, 0).javaClass
        val surfaceControl = ctx.findClass("android.view.SurfaceControl")
        setSpecs = runCatching { surfaceControl.getDeclaredMethod("setDesiredDisplayModeSpecs", IBinder::class.java, arrayType) }
            .onSuccess { specsArray = true }
            .getOrElse { surfaceControl.getDeclaredMethod("setDesiredDisplayModeSpecs", IBinder::class.java, specs) }
        if (specsArray) displayTokenField = specs.getDeclaredField("displayToken")
        copySpecs = specs.getDeclaredConstructor(specs)
        newIdleConfig = ctx.findClass(IDLE_CONFIG).getDeclaredConstructor(Int::class.javaPrimitiveType)
        idleConfigField = specs.getDeclaredField("idleScreenRefreshRateConfig")

        prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { ctx.logError("Refresh idle timeout: no remote preferences", it) }.getOrNull()
        prefs?.let {
            timeoutMs = RefreshIdle.clamp(it.getInt(RefreshIdle.KEY_MS, RefreshIdle.DEFAULT_MS))
            it.registerOnSharedPreferenceChangeListener(prefsListener)
        }

        ctx.module.hook(setSpecs).intercept { chain ->
            val token = chain.getArg(0) as IBinder?
            val arg = chain.getArg(1) ?: return@intercept chain.proceed()
            val ours = runCatching {
                if (specsArray) {
                    @Suppress("UNCHECKED_CAST") val stock = arg as Array<Any?>
                    val copy = stock.clone()
                    for (i in copy.indices) {
                        val spec = copy[i] ?: continue
                        (displayTokenField!!.get(spec) as IBinder?)?.let { synchronized(lastSpecs) { lastSpecs[it] = spec } }
                        copy[i] = withTimeout(spec)
                    }
                    copy
                } else {
                    if (token != null) synchronized(lastSpecs) { lastSpecs[token] = arg }
                    withTimeout(arg)
                }
            }.onFailure { ctx.logError("Refresh idle timeout: cannot set the idle config", it) }
                .getOrNull() ?: return@intercept chain.proceed()
            chain.proceed(arrayOf(token, ours))
        }
        ctx.log("Refresh idle timeout: ${timeoutMs}ms")
    }

    /** A copy of [stock] with our frame idle timeout (the display manager keeps its own object). */
    private fun withTimeout(stock: Any): Any = copySpecs.newInstance(stock).also {
        idleConfigField.set(it, newIdleConfig.newInstance(timeoutMs))
    }

    private fun resend() {
        val pending = synchronized(lastSpecs) { lastSpecs.toList() }
        for ((token, specs) in pending) {
            // Goes through our hook, which applies the new timeout.
            val args: Array<Any?> = if (specsArray) {
                // A fresh apply token, as LocalDisplayAdapter makes for each request.
                val array = java.lang.reflect.Array.newInstance(specs.javaClass, 1).also { java.lang.reflect.Array.set(it, 0, specs) }
                arrayOf(android.os.Binder(), array)
            } else arrayOf(token, specs)
            runCatching { setSpecs.invoke(null, *args) }
                .onSuccess { ctx.log("Refresh idle timeout set to ${timeoutMs}ms") }
                .onFailure { ctx.logError("Refresh idle timeout: re-send failed", it) }
        }
    }
}
