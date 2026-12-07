package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Canvas
import android.graphics.PixelFormat
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * With the director (or trace flag `t` with `m`): Nothing's small-window tip drawn above the one-layer
 * blur, so it can fly in while the home screen's icons are still fading out on that layer
 * instead of after the blur has left it ([DirectorDrive]'s Empty step).
 *
 * As [LaunchIconLift] does for the launch icon: one full-window transparent layer (a
 * `SurfaceControlViewHost`) parented to the launcher window's surface, relative-above the blur's
 * anchor, draws the tip with its own matrix and the fly's alpha. The launcher window's copy is
 * kept at alpha 0 meanwhile (its visibility stays Nothing's: other code reads it), but only once
 * the layer has drawn it, so neither side leaves a gap. Back in the window (the blur left the
 * one layer, the tip is gone), the layer is hidden with the launcher's next frame, the one that
 * draws the tip again. Main thread.
 */
internal object TipLift {
    @Volatile var enabled = false

    private lateinit var ctx: HookContext

    private var host: SurfaceControlViewHost? = null
    private var surface: SurfaceControl? = null
    private var proxy: Proxy? = null
    private var token: android.os.IBinder? = null
    private var width = 0
    private var height = 0

    private var tip: View? = null
    private var alpha = 0f

    /** The layer drew the tip: the launcher window's copy may go. */
    private var ready = false
    private var shown = false
    private var placedBase: SurfaceControl? = null
    private var placedAnchor: SurfaceControl? = null

    private val offset = IntArray(2)
    private val setRelativeLayer by lazy {
        SurfaceControl.Transaction::class.java.getMethod(
            "setRelativeLayer", SurfaceControl::class.java, SurfaceControl::class.java, Int::class.javaPrimitiveType,
        )
    }

    fun install(ctx: HookContext) {
        this.ctx = ctx
        enabled = true
        LauncherTrace.write("T tip lift on")
    }

    /** Whether [view] is drawn by the layer this frame (its window copy goes to alpha 0). */
    fun follow(view: View, base: SurfaceControl, anchor: SurfaceControl, a: Float): Boolean {
        if (!enabled) return false
        return runCatching {
            if (tip !== view || !shown) {
                if (!start(view, base, anchor)) return false
            } else if (placedBase !== base || placedAnchor !== anchor) {
                SurfaceControl.Transaction().use { t ->
                    place(t, base, anchor)
                    t.apply()
                }
            }
            alpha = a
            proxy?.invalidate()
            ready
        }.onFailure {
            ctx.logError("Tip lift failed", it)
            stop()
        }.getOrDefault(false)
    }

    /** Back to the launcher window: the layer hides with the window's next frame. */
    fun stop() {
        val view = tip ?: return
        tip = null
        ready = false
        if (!shown) return
        shown = false
        val sc = surface ?: return
        if (!sc.isValid) return
        LauncherTrace.write("T tip lift stop a=${"%.2f".format(alpha)}")
        val t = SurfaceControl.Transaction().setVisibility(sc, false)
        val attached = view.rootView?.takeIf { it.isAttachedToWindow }?.rootSurfaceControl
        if (attached != null) {
            attached.applyTransactionOnDraw(t)
            view.rootView.invalidate()
        } else {
            t.apply()
            t.close()
        }
    }

    private fun start(view: View, base: SurfaceControl, anchor: SurfaceControl): Boolean {
        val root = view.rootView ?: return false
        if (!view.isAttachedToWindow || root.width <= 0 || root.height <= 0) return false
        if (!obtain(view, root.width, root.height)) return false
        val sc = surface ?: return false
        tip = view
        ready = false
        shown = true
        LauncherTrace.write("T tip lift start")
        // Shown with the layer's first frame of the tip.
        val t = SurfaceControl.Transaction()
        place(t, base, anchor)
        t.setVisibility(sc, true)
        val attached = proxy?.rootSurfaceControl
        if (attached != null) {
            attached.applyTransactionOnDraw(t)
        } else {
            t.apply()
            t.close()
        }
        return true
    }

    private fun place(t: SurfaceControl.Transaction, base: SurfaceControl, anchor: SurfaceControl) {
        val sc = surface ?: return
        t.reparent(sc, base)
        setRelativeLayer.invoke(t, sc, anchor, 1)
        t.setPosition(sc, 0f, 0f)
        placedBase = base
        placedAnchor = anchor
    }

    /** The layer for [view]'s window, sized [w] × [h]. */
    private fun obtain(view: View, w: Int, h: Int): Boolean {
        val current = host
        if (current != null && (token !== view.windowToken || surface?.isValid != true)) {
            ctx.log("Tip lift: layer dropped")
            runCatching { current.release() }
            host = null
            surface = null
            proxy = null
        }
        host?.let {
            if (width != w || height != h) {
                it.relayout(w, h)
                width = w
                height = h
            }
            return true
        }
        val context = view.context
        val display = context.display ?: return false
        val newHost = SurfaceControlViewHost(context, display, view.windowToken)
        val newProxy = Proxy(context)
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply { title = "NothingKit tip" }
        // No input channel: the layer covers the window and must never take touches.
        runCatching {
            val f = WindowManager.LayoutParams::class.java.getField("inputFeatures")
            f.setInt(lp, f.getInt(lp) or INPUT_FEATURE_NO_INPUT_CHANNEL)
        }
        runCatching {
            SurfaceControlViewHost::class.java.getMethod("setView", View::class.java, WindowManager.LayoutParams::class.java)
                .invoke(newHost, newProxy, lp)
        }.getOrElse { newHost.setView(newProxy, w, h) }
        val sc = newHost.surfacePackage?.surfaceControl ?: run {
            newHost.release()
            return false
        }
        host = newHost
        surface = sc
        proxy = newProxy
        token = view.windowToken
        width = w
        height = h
        ctx.log("Tip lift: layer created ${w}x$h")
        return true
    }

    private class Proxy(context: android.content.Context) : View(context) {
        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val v = tip ?: return
            val parent = v.parent as? View ?: return
            if (alpha <= 0f) return
            parent.getLocationInWindow(offset)
            val count = canvas.save()
            canvas.translate(
                (offset[0] + v.left - parent.scrollX).toFloat(),
                (offset[1] + v.top - parent.scrollY).toFloat(),
            )
            canvas.concat(v.matrix)
            if (alpha < 1f) canvas.saveLayerAlpha(0f, 0f, v.width.toFloat(), v.height.toFloat(), (alpha * 255).toInt())
            try {
                v.draw(canvas)
            } finally {
                canvas.restoreToCount(count)
            }
            if (!ready) {
                ready = true
                v.invalidate() // the window's copy goes to alpha 0 from the next frame
            }
        }
    }

    /** `WindowManager.LayoutParams.INPUT_FEATURE_NO_INPUT_CHANNEL` (hidden). */
    private const val INPUT_FEATURE_NO_INPUT_CHANNEL = 1 shl 1
}
