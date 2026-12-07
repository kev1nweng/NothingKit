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
 * Draws the launch's floating icons (`FloatingIconView`) above the one-layer blur instead of in
 * the launcher window, which the blur covers whole: the opening app's own icon stays sharp while
 * the home screen blurs behind it.
 *
 * Each floating icon is redrawn every frame into a full-window transparent layer of its own (a
 * `SurfaceControlViewHost`), parented to the launcher's window surface just above the blur's
 * anchor; the launcher window records that floating view empty meanwhile (its `dispatchDraw` is
 * skipped), so it shows only once. Several can fly at once (a close still landing while the next
 * launch starts): each gets its own layer, so each carries its own genie, and layers are kept in a
 * small pool (creating a host costs a WindowManager round trip; one shared layer swapped between
 * two icons was re-created twice a frame). Position, scale and alpha are the view's own (left /
 * top in the drag layer, its matrix, its alpha). Main thread.
 */
internal object LaunchIconLift {
    private class Lift(
        val host: SurfaceControlViewHost,
        val context: Context,
        val token: android.os.IBinder?,
        val surface: SurfaceControl,
        val proxy: Proxy,
    ) {
        var width = 0
        var height = 0
        var fiv: View? = null

        /**
         * Whether the layer drew [fiv] yet: until then the launcher window keeps drawing it too
         * (one frame under the sharp copy), so neither side leaves a gap.
         */
        var ready = false
        var drawing = false

        /** The lifted view's window root, whose next draw hides the layer again. */
        var root: View? = null
        var placedAnchor: SurfaceControl? = null
        var placedBase: SurfaceControl? = null

        /** Hidden but its hide not yet committed: not reused until then (it would be shown first). */
        var hiding = false
    }

    private val lifts = HashMap<View, Lift>()
    private val idle = ArrayList<Lift>()

    /** At most this many layers exist; more icons in flight stay in the launcher window. */
    private const val MAX_LIFTS = 3
    private var created = 0

    /** The layer drawing [fiv] (launcher window px), for [FluidWindowHook]'s genie. */
    fun surfaceOf(fiv: View?): SurfaceControl? = fiv?.let { lifts[it] }?.surface?.takeIf { it.isValid }

    /**
     * [fiv] is drawn by its layer alone (it drew it, the launcher window no longer does), so the
     * layer's genie masks every copy of it on screen.
     */
    /** Whether [sc] is a layer drawing an icon now (its genie stays until it hides). */
    fun isLifted(sc: SurfaceControl): Boolean = lifts.values.any { it.surface === sc }

    /** Some floating icon is drawn by its layer (the director keeps the blur on the one layer until it lands). */
    fun anyLifted(): Boolean = lifts.isNotEmpty() || IconLayer.anyActive()

    fun drawnByLayer(fiv: View?): Boolean = fiv?.let { lifts[it] }?.let { it.ready && it.surface.isValid } ?: false

    private lateinit var ctx: HookContext
    private val offset = IntArray(2)
    private val setRelativeLayer by lazy {
        SurfaceControl.Transaction::class.java.getMethod(
            "setRelativeLayer", SurfaceControl::class.java, SurfaceControl::class.java, Int::class.javaPrimitiveType,
        )
    }

    private val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            stop(v)
        }
    }

    fun install(ctx: HookContext, floating: Class<*>) {
        this.ctx = ctx
        ctx.module.hook(floating.getDeclaredMethod("dispatchDraw", Canvas::class.java)).intercept { chain ->
            val fiv = chain.thisObject as View
            val l = lifts[fiv]
            if (IconLayer.has(fiv) || (l != null && l.ready && !l.drawing)) null else chain.proceed()
        }
        runCatching {
            val finish = floating.declaredMethods.single { it.name == "finish" && it.parameterCount == 1 }
                .apply { isAccessible = true }
            ctx.module.hook(finish).intercept { chain ->
                val fiv = chain.thisObject as View
                if (!finishing && IconLayer.land(fiv) { finishNow(finish, fiv, chain.getArg(0)) }) return@intercept null
                val l = lifts[fiv]
                if (finishing || l == null || !l.ready || !land(fiv, l) { finishNow(finish, fiv, chain.getArg(0)) }) {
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
        lifts.remove(fiv)?.let { release(it, hidden = true) }
        fiv.removeOnAttachStateChangeListener(detach)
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
    private fun land(fiv: View, l: Lift, done: () -> Unit): Boolean = runCatching {
        if (!l.surface.isValid) return false
        val root = l.root?.takeIf { it.isAttachedToWindow } ?: return false
        val attached = root.rootSurfaceControl ?: return false
        var ran = false
        val run = Runnable {
            if (ran) return@Runnable
            ran = true
            done()
        }
        val t = SurfaceControl.Transaction().setVisibility(l.surface, false)
        FluidWindowHook.clearStretch(t, l.surface)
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
        if (IconLayer.has(fiv)) {
            // Drawn by its pre-rendered layer: not by this one too.
            stop(fiv)
            return
        }
        var l = lifts[fiv]
        if (l == null) {
            if (!fiv.isAttachedToWindow || !base.isValid || !anchor.isValid) return
            l = start(fiv, base, anchor) ?: return
        } else if (l.placedAnchor !== anchor || l.placedBase !== base) {
            if (!base.isValid || !anchor.isValid) {
                stop(fiv)
                return
            }
            runCatching {
                SurfaceControl.Transaction().use { t ->
                    place(t, l, base, anchor)
                    t.apply()
                }
            }.onFailure { ctx.logError("Launch icon lift: re-anchoring failed", it) }
        }
        l.proxy.alpha = fiv.alpha
        l.proxy.invalidate()
    }

    /** The blur moved to a new [anchor] under [base]: lifted icons follow it at once. */
    fun reanchor(base: SurfaceControl, anchor: SurfaceControl) {
        if (lifts.isEmpty()) return
        runCatching {
            SurfaceControl.Transaction().use { t ->
                for (l in lifts.values) place(t, l, base, anchor)
                t.apply()
            }
        }.onFailure { ctx.logError("Launch icon lift: re-anchoring failed", it) }
    }

    /** Back to the launcher window, every icon (the blur left the one layer). */
    fun stop() {
        for (fiv in lifts.keys.toList()) stop(fiv)
    }

    /** Back to the launcher window, [fiv]. */
    fun stop(fiv: View) {
        val l = lifts.remove(fiv) ?: return
        fiv.removeOnAttachStateChangeListener(detach)
        fiv.invalidate()
        // The layer keeps its last frame until the launcher draws what replaces it (the icon
        // back in place, or the floating view itself): hidden with that draw, not before.
        val root = l.root
        l.fiv = null
        l.ready = false
        l.root = null
        if (!l.surface.isValid) {
            discard(l)
            return
        }
        val t = SurfaceControl.Transaction().setVisibility(l.surface, false)
        FluidWindowHook.clearStretch(t, l.surface)
        val attached = root?.takeIf { it.isAttachedToWindow }?.rootSurfaceControl
        if (attached != null) {
            l.hiding = true
            t.addTransactionCommittedListener(fiv.context.mainExecutor) { release(l, hidden = true) }
            attached.applyTransactionOnDraw(t)
            root.invalidate()
            root.postDelayed({ if (l.hiding) release(l, hidden = true) }, LAND_TIMEOUT_MS)
        } else {
            t.apply()
            t.close()
            release(l, hidden = true)
        }
    }

    /** [l] is no longer drawing an icon: back to the pool once hidden. */
    private fun release(l: Lift, @Suppress("UNUSED_PARAMETER") hidden: Boolean) {
        // Already drawing another icon (a late commit callback / timeout of an earlier hide).
        if (l in lifts.values) return
        l.hiding = false
        l.fiv = null
        l.ready = false
        l.root = null
        if (l !in idle) idle += l
    }

    private fun discard(l: Lift) {
        idle.remove(l)
        runCatching { l.host.release() }
        created--
    }

    private fun start(fiv: View, base: SurfaceControl, anchor: SurfaceControl): Lift? = runCatching {
        val root = fiv.rootView
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return null
        val l = obtain(fiv, w, h) ?: return null
        l.fiv = fiv
        l.ready = false
        l.hiding = false
        l.root = root
        lifts[fiv] = l
        // Shown with the layer's first frame of this icon (it may still hold the last one's).
        val t = SurfaceControl.Transaction()
        place(t, l, base, anchor)
        t.setVisibility(l.surface, true)
        val attached = l.proxy.rootSurfaceControl
        if (attached != null) {
            attached.applyTransactionOnDraw(t)
        } else {
            t.apply()
            t.close()
        }
        fiv.addOnAttachStateChangeListener(detach)
        l
    }.onFailure { ctx.logError("Launch icon lift failed", it) }.getOrNull()

    private fun place(t: SurfaceControl.Transaction, l: Lift, base: SurfaceControl, anchor: SurfaceControl) {
        t.reparent(l.surface, base)
        setRelativeLayer.invoke(t, l.surface, anchor, 1)
        t.setPosition(l.surface, 0f, 0f)
        l.placedAnchor = anchor
        l.placedBase = base
    }

    /** An idle layer of [fiv]'s window, sized [w] × [h], or a new one while under [MAX_LIFTS]. */
    private fun obtain(fiv: View, w: Int, h: Int): Lift? {
        val context = fiv.context
        // Layers of another launcher window (the activity recreated) are dropped.
        idle.filter { it.token !== fiv.windowToken || !it.surface.isValid }.forEach {
            ctx.log("Launch icon lift: layer dropped (${if (!it.surface.isValid) "surface released" else "new window"})")
            discard(it)
        }
        val reused = idle.firstOrNull()
        if (reused != null) {
            idle.remove(reused)
            if (reused.width != w || reused.height != h) {
                reused.host.relayout(w, h)
                reused.width = w
                reused.height = h
            }
            return reused
        }
        if (created >= MAX_LIFTS) return null
        val display = context.display ?: return null
        val host = SurfaceControlViewHost(context, display, fiv.windowToken)
        val proxy = Proxy(context)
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
                .invoke(host, proxy, lp)
        }.getOrElse { host.setView(proxy, w, h) }
        val surface = host.surfacePackage?.surfaceControl ?: run {
            host.release()
            return null
        }
        created++
        ctx.log("Launch icon lift: layer ${created} created ${w}x$h")
        return Lift(host, context, fiv.windowToken, surface, proxy).also {
            it.width = w
            it.height = h
            proxy.lift = it
        }
    }

    private class Proxy(context: Context) : View(context) {
        var lift: Lift? = null

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val l = lift ?: return
            val fiv = l.fiv ?: return
            val parent = fiv.parent as? View ?: return
            parent.getLocationInWindow(offset)
            canvas.save()
            canvas.translate(
                (offset[0] + fiv.left - parent.scrollX).toFloat(),
                (offset[1] + fiv.top - parent.scrollY).toFloat(),
            )
            canvas.concat(fiv.matrix)
            if (!l.ready) {
                l.ready = true
                fiv.invalidate() // the launcher window stops drawing it from its next frame
            }
            l.drawing = true
            try {
                fiv.draw(canvas)
            } finally {
                l.drawing = false
                canvas.restore()
            }
        }
    }

    /** Removes the floating view anyway if the launcher draws no frame to hide the layer with. */
    private const val LAND_TIMEOUT_MS = 100L

    /** `WindowManager.LayoutParams.INPUT_FEATURE_NO_INPUT_CHANNEL` (hidden). */
    private const val INPUT_FEATURE_NO_INPUT_CHANNEL = 1 shl 1
}
