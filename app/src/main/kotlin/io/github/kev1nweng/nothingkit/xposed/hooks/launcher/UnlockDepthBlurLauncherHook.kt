package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RenderEffect
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.UnlockZoomHook
import java.lang.ref.WeakReference

/**
 * The home screen half of the unlock depth blur. SystemUI's blur is a SurfaceFlinger background
 * blur over the revealed surface, which for home would blur the wallpaper (its own window) too, so
 * when the target is home SystemUI only broadcasts the zoom's start time ([ACTION], uptime ms, sent
 * with SystemUI's `STATUS_BAR_SERVICE` permission) and the launcher blurs its drag layer (every
 * launcher view, not the wallpaper) with a `RenderEffect` on the same curve.
 *
 * The blur is our own separable Gaussian (two AGSL passes, [TAPS] samples each side spread over
 * ±3σ), not `RenderEffect.createBlurEffect`: HWUI's blur downsamples by a power of two chosen from
 * the radius, so an animated radius jumps in softness each time it crosses one of those steps,
 * which read as the blur pulsing near the end. This one changes continuously with the radius.
 */
object UnlockDepthBlurLauncherHook : Hook {
    override val feature = Features.UNLOCK_DEPTH_BLUR
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    const val ACTION = "io.github.kev1nweng.nothingkit.UNLOCK_DEPTH_BLUR"
    const val EXTRA_START = "start"
    private const val SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE"

    private var launcher = WeakReference<Activity>(null)
    private var receiver: BroadcastReceiver? = null
    private var start = 0L
    private var running = false

    private const val TAPS = 32

    private val BLUR_SKSL = """
        uniform shader content;
        uniform float sigma;
        uniform float2 dir;
        half4 main(float2 p) {
            float step = 3.0 * sigma / $TAPS.0;
            half4 acc = content.eval(p);
            float wsum = 1.0;
            for (int i = 1; i <= $TAPS; i++) {
                float x = float(i) * step;
                float w = exp(-0.5 * (x / sigma) * (x / sigma));
                acc += (content.eval(p + dir * x) + content.eval(p - dir * x)) * w;
                wsum += 2.0 * w;
            }
            return acc / wsum;
        }
    """.trimIndent()

    private val horizontal by lazy {
        android.graphics.RuntimeShader(BLUR_SKSL).apply { setFloatUniform("dir", 1f, 0f) }
    }
    private val vertical by lazy {
        android.graphics.RuntimeShader(BLUR_SKSL).apply { setFloatUniform("dir", 0f, 1f) }
    }

    /**
     * A Gaussian blur of [radius], continuous in the radius down to none: HWUI's own conversion
     * (σ = 0.57735·r + 0.5) keeps σ ≥ 0.5, so its blur ends with a visible snap to sharp.
     */
    private fun gaussian(radius: Float): RenderEffect {
        val sigma = radius * 0.57735f
        horizontal.setFloatUniform("sigma", sigma)
        vertical.setFloatUniform("sigma", sigma)
        return RenderEffect.createChainEffect(
            RenderEffect.createRuntimeShaderEffect(vertical, "content"),
            RenderEffect.createRuntimeShaderEffect(horizontal, "content"),
        )
    }

    override fun install(ctx: HookContext) {
        val launcherClass = ctx.findClass("com.android.launcher3.Launcher")
        val getDragLayer = launcherClass.getMethod("getDragLayer")

        fun dragLayer(): View? = launcher.get()?.let { runCatching { getDragLayer.invoke(it) as? View }.getOrNull() }

        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val view = dragLayer()
                val t = (SystemClock.uptimeMillis() - start) / UnlockZoomHook.DEPTH_DURATION_MS
                val radius = UnlockZoomHook.depthBlurRadius(UnlockZoomHook.easeOutExpo(t.coerceIn(0f, 1f)))
                if (view == null || t >= 1f || radius < 0.05f) {
                    view?.setRenderEffect(null)
                    running = false
                    return
                }
                runCatching {
                    view.setRenderEffect(gaussian(radius))
                }.onFailure {
                    ctx.logError("Unlock depth blur frame failed", it)
                    view.setRenderEffect(null)
                    running = false
                    return
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        ctx.module.hook(launcherClass.getDeclaredMethod("onCreate", Bundle::class.java)).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val activity = chain.thisObject as Activity
                receiver?.let { old -> runCatching { launcher.get()?.unregisterReceiver(old) } }
                launcher = WeakReference(activity)
                val r = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        start = intent.getLongExtra(EXTRA_START, SystemClock.uptimeMillis())
                        if (!running) {
                            running = true
                            Choreographer.getInstance().postFrameCallback(frame)
                        }
                    }
                }
                activity.registerReceiver(r, IntentFilter(ACTION), SENDER_PERMISSION, null, Context.RECEIVER_EXPORTED)
                receiver = r
                // Compile the blur shader now rather than on the first unlock frame.
                runCatching { gaussian(UnlockZoomHook.MAX_BLUR_PX) }
                ctx.log("Unlock depth blur receiver registered")
            }.onFailure { ctx.logError("Unlock depth blur receiver failed", it) }
            result
        }

        ctx.module.hook(launcherClass.getDeclaredMethod("onDestroy")).intercept { chain ->
            val activity = chain.thisObject as Activity
            if (launcher.get() === activity) {
                receiver?.let { runCatching { activity.unregisterReceiver(it) } }
                receiver = null
            }
            chain.proceed()
        }
    }
}
