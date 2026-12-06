package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Draws the launch's floating icon (`FloatingIconView`) above the one-layer blur instead of in
 * the launcher window, which the blur covers whole: the opening app's own icon stays sharp while
 * the home screen blurs behind it.
 *
 * The icon is redrawn every frame into a full-window transparent layer of its own (a
 * `SurfaceControlViewHost`, created once and kept), parented to the launcher's window surface
 * just above the blur's anchor; the launcher window records the floating view empty meanwhile
 * (its `dispatchDraw` is skipped), so it shows only once. Position, scale and alpha are the view's
 * own (left / top in the drag layer, its matrix, its alpha), its children (the morphing
 * `ClipIconView`) are drawn through their own render nodes as usual. Main thread.
 */
internal object LaunchIconLift {
    private var host: SurfaceControlViewHost? = null
    private var hostContext: Context? = null
    private var surface: SurfaceControl? = null
    private var proxy: View? = null
    private var width = 0
    private var height = 0

    /** The floating view drawn here instead of in the launcher window. */
    private var lifted: View? = null

    /** The layer (launcher window px) while it draws a floating icon, for [FluidWindowHook]'s genie. */
    val liftedSurface: SurfaceControl?
        get() = if (lifted != null) surface?.takeIf { it.isValid } else null

    /**
     * The floating icon is drawn by the layer alone (it drew it, the launcher window no longer
     * does), so the layer's genie masks every copy of it on screen.
     */
    val drawnByLayer: Boolean
        get() = lifted != null && proxyReady && liftedSurface != null

    /**
     * The anchor / window surface the layer is placed against. The one-layer blur re-creates its
     * anchor when the window's layer changes (a launch can stop the launcher, whose surface is
     * then replaced mid-animation): placed relative to a released anchor, the layer vanished
     * while the launcher window no longer drew the icon.
     */
    private var placedAnchor: SurfaceControl? = null
    private var placedBase: SurfaceControl? = null

    /** The lifted view's window root, whose next draw hides the layer again. */
    private var liftRoot: View? = null

    /**
     * Whether the layer drew [lifted] yet: until then the launcher window keeps drawing it too
     * (one frame under the sharp copy), so neither side leaves a gap.
     */
    private var proxyReady = false
    private var drawingProxy = false
    private val offset = IntArray(2)
    private lateinit var ctx: HookContext
    private val setRelativeLayer by lazy {
        SurfaceControl.Transaction::class.java.getMethod(
            "setRelativeLayer", SurfaceControl::class.java, SurfaceControl::class.java, Int::class.javaPrimitiveType,
        )
    }

    private val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            if (lifted === v) stop()
        }
    }

    fun install(ctx: HookContext, floating: Class<*>) {
        this.ctx = ctx
        ctx.module.hook(floating.getDeclaredMethod("dispatchDraw", Canvas::class.java)).intercept { chain ->
            if (lifted === chain.thisObject && proxyReady && !drawingProxy) null else chain.proceed()
        }
        runCatching {
            val finish = floating.declaredMethods.single { it.name == "finish" && it.parameterCount == 1 }
                .apply { isAccessible = true }
            ctx.module.hook(finish).intercept { chain ->
                val fiv = chain.thisObject as View
                if (finishing || lifted !== fiv || !proxyReady || !land(fiv) { finishNow(finish, fiv, chain.getArg(0)) }) {
                    chain.proceed()
                } else {
                    null
                }
            }
        }.onFailure { ctx.logError("Launch icon lift: landing not synced", it) }
    }

    /** Set while a deferred `FloatingIconView.finish` runs (it then proceeds as usual). */
    private var finishing = false

    private fun finishNow(finish: java.lang.reflect.Method, fiv: View, dragLayer: Any?) {
        if (lifted === fiv) {
            lifted = null
            proxyReady = false
            liftRoot = null
            fiv.removeOnAttachStateChangeListener(detach)
        }
        finishing = true
        try {
            finish.invoke(fiv, dragLayer)
        } catch (e: ReflectiveOperationException) {
            ctx.logError("Launch icon lift: finishing the floating icon failed", e)
        } finally {
            finishing = false
        }
    }

    /**
     * The launch ended (`FloatingIconView.finish`, right after the original icon is shown
     * again): removing the floating view now would make the layer redraw empty, and that frame
     * could reach the screen before the launcher's frame with the icon back in place (the icon
     * vanished for a frame). Instead the layer keeps drawing it, is hidden with the launcher's
     * next frame, and [done] removes the floating view once SurfaceFlinger has applied that.
     */
    private fun land(fiv: View, done: () -> Unit): Boolean = runCatching {
        val sc = surface?.takeIf { it.isValid } ?: return false
        val root = liftRoot?.takeIf { it.isAttachedToWindow } ?: return false
        val attached = root.rootSurfaceControl ?: return false
        var ran = false
        val run = Runnable {
            if (ran) return@Runnable
            ran = true
            done()
        }
        val t = SurfaceControl.Transaction().setVisibility(sc, false)
        t.addTransactionCommittedListener(fiv.context.mainExecutor) { run.run() }
        attached.applyTransactionOnDraw(t)
        root.invalidate()
        root.postDelayed(run, LAND_TIMEOUT_MS)
        true
    }.onFailure { ctx.logError("Launch icon lift: landing failed", it) }.getOrDefault(false)

    /**
     * Each frame of a launch while the blur is on the one layer: [fiv] is drawn above [anchor]
     * (a child of [base], the launcher window's surface).
     */
    fun follow(fiv: View, base: SurfaceControl, anchor: SurfaceControl) {
        if (lifted !== fiv) {
            stop()
            if (!fiv.isAttachedToWindow || !base.isValid || !anchor.isValid) return
            if (!start(fiv, base, anchor)) return
        } else if (placedAnchor !== anchor || placedBase !== base) {
            if (!base.isValid || !anchor.isValid) {
                stop()
                return
            }
            runCatching {
                val sc = surface ?: return
                SurfaceControl.Transaction().use { t ->
                    place(t, sc, base, anchor)
                    t.apply()
                }
            }.onFailure { ctx.logError("Launch icon lift: re-anchoring failed", it) }
        }
        val p = proxy ?: return
        p.alpha = fiv.alpha
        p.invalidate()
    }

    /** The blur moved to a new [anchor] under [base]: a lifted icon follows it at once. */
    fun reanchor(base: SurfaceControl, anchor: SurfaceControl) {
        if (lifted == null) return
        runCatching {
            val sc = surface ?: return
            SurfaceControl.Transaction().use { t ->
                place(t, sc, base, anchor)
                t.apply()
            }
        }.onFailure { ctx.logError("Launch icon lift: re-anchoring failed", it) }
    }

    /** Back to the launcher window (the blur left the one layer, or the launch ended). */
    fun stop() {
        val fiv = lifted ?: return
        lifted = null
        proxyReady = false
        val root = liftRoot
        liftRoot = null
        fiv.removeOnAttachStateChangeListener(detach)
        fiv.invalidate()
        // The layer keeps its last frame until the launcher draws what replaces it (the icon
        // back in place, or the floating view itself): hidden with that draw, not before.
        val sc = surface?.takeIf { it.isValid } ?: return
        val t = SurfaceControl.Transaction().setVisibility(sc, false)
        val attached = root?.takeIf { it.isAttachedToWindow }?.rootSurfaceControl
        if (attached != null) {
            attached.applyTransactionOnDraw(t)
            root.invalidate()
        } else {
            t.apply()
            t.close()
        }
    }

    private fun start(fiv: View, base: SurfaceControl, anchor: SurfaceControl): Boolean = runCatching {
        val root = fiv.rootView
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return false
        ensureHost(fiv, w, h)
        val sc = surface ?: return false
        val view = proxy ?: return false
        // Shown with the layer's first frame of this icon (it still holds the last one's).
        val t = SurfaceControl.Transaction()
        place(t, sc, base, anchor)
        t.setVisibility(sc, true)
        val attached = view.rootSurfaceControl
        if (attached != null) {
            attached.applyTransactionOnDraw(t)
        } else {
            t.apply()
            t.close()
        }
        lifted = fiv
        liftRoot = fiv.rootView
        proxyReady = false
        fiv.addOnAttachStateChangeListener(detach)
        true
    }.onFailure { ctx.logError("Launch icon lift failed", it) }.getOrDefault(false)

    private fun place(t: SurfaceControl.Transaction, sc: SurfaceControl, base: SurfaceControl, anchor: SurfaceControl) {
        t.reparent(sc, base)
        setRelativeLayer.invoke(t, sc, anchor, 1)
        t.setPosition(sc, 0f, 0f)
        placedAnchor = anchor
        placedBase = base
    }

    private fun ensureHost(fiv: View, w: Int, h: Int) {
        val context = fiv.context
        if (host != null && hostContext !== context) release()
        val existing = host
        if (existing != null) {
            if (w != width || h != height) {
                existing.relayout(w, h)
                width = w
                height = h
            }
            return
        }
        val display = context.display ?: return
        val newHost = SurfaceControlViewHost(context, display, fiv.windowToken)
        val view = Proxy(context)
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply { title = "NothingKit launch icon" }
        // No input channel: the layer covers the window and must never take touches.
        runCatching {
            val f = WindowManager.LayoutParams::class.java.getField("inputFeatures")
            f.setInt(lp, f.getInt(lp) or INPUT_FEATURE_NO_INPUT_CHANNEL)
        }
        runCatching {
            SurfaceControlViewHost::class.java.getMethod("setView", View::class.java, WindowManager.LayoutParams::class.java)
                .invoke(newHost, view, lp)
        }.getOrElse { newHost.setView(view, w, h) }
        host = newHost
        hostContext = context
        proxy = view
        surface = newHost.surfacePackage?.surfaceControl
        width = w
        height = h
        ctx.log("Launch icon lift: layer created ${w}x$h")
    }

    private fun release() {
        runCatching { host?.release() }
        host = null
        hostContext = null
        proxy = null
        surface = null
    }

    private class Proxy(context: Context) : View(context) {
        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val fiv = lifted ?: return
            val parent = fiv.parent as? View ?: return
            parent.getLocationInWindow(offset)
            canvas.save()
            canvas.translate(
                (offset[0] + fiv.left - parent.scrollX).toFloat(),
                (offset[1] + fiv.top - parent.scrollY).toFloat(),
            )
            canvas.concat(fiv.matrix)
            if (!proxyReady) {
                proxyReady = true
                fiv.invalidate() // the launcher window stops drawing it from its next frame
            }
            drawingProxy = true
            try {
                fiv.draw(canvas)
            } finally {
                drawingProxy = false
                canvas.restore()
            }
        }
    }

    /** Removes the floating view anyway if the launcher draws no frame to hide the layer with. */
    private const val LAND_TIMEOUT_MS = 100L

    /** `WindowManager.LayoutParams.INPUT_FEATURE_NO_INPUT_CHANNEL` (hidden). */
    private const val INPUT_FEATURE_NO_INPUT_CHANNEL = 1 shl 1
}
