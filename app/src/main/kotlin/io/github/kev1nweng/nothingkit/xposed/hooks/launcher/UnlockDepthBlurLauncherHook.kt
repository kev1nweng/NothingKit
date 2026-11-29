package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RenderEffect
import android.graphics.Shader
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

    override fun install(ctx: HookContext) {
        val launcherClass = ctx.findClass("com.android.launcher3.Launcher")
        val getDragLayer = launcherClass.getMethod("getDragLayer")

        fun dragLayer(): View? = launcher.get()?.let { runCatching { getDragLayer.invoke(it) as? View }.getOrNull() }

        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val view = dragLayer()
                val t = (SystemClock.uptimeMillis() - start) / UnlockZoomHook.DEPTH_DURATION_MS
                val radius = UnlockZoomHook.MAX_BLUR_PX * (1f - UnlockZoomHook.easeOutExpo(t.coerceIn(0f, 1f)))
                if (view == null || t >= 1f || radius < 0.5f) {
                    view?.setRenderEffect(null)
                    running = false
                    return
                }
                runCatching {
                    view.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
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
