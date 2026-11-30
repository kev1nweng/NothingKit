package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * Lucent theme lockscreen widgets over a live blur.
 *
 * In the Lucent theme (`nt_theme_style == 2`) Nothing's frosted cards are
 * `com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable`s: a wallpaper bitmap box-blurred
 * once (`FrostedBackdropProvider`, on wallpaper change), tinted by a color matrix and cut at the
 * view's `getLocationOnScreen` plus the wallpaper offset / scale. That position is refreshed only on
 * layout and on the host view's own translation, so `graphicsLayer` motion (wake rise, burn-in,
 * entry offset) left the cut-out off the wallpaper behind it. Here each one draws a
 * `BackgroundBlurDrawable` (a SurfaceFlinger blur region, placed by its RenderNode, so always
 * aligned and live) under Nothing's own tint instead: the tint's alpha blend over the blur is the
 * same formula as Nothing's matrix over the bitmap (its 1.15 saturation is lost).
 *
 * Every widget provider APK (Weather, Card Lab, …) brings its own copy of the drawable class in
 * its own `CardClassLoader`, so each copy is hooked when one is first set as a background. Only the
 * lockscreen's live widgets: the wallpaper picker preview (`NTKeyguardFrostedBackdrop` with a
 * preview root or an override bitmap) keeps the bitmap. Frosted containers sit only in the normal
 * style; the AOD simple style has none, so the regions go with the normal view.
 *
 * A blur region is composited by SurfaceFlinger under the window, outside the view tree: no
 * ancestor's alpha reaches it, least of all Compose's (the lockscreen fades out under the shade /
 * QS through `graphicsLayer`s). So before every frame its alpha is re-derived from the frosted
 * paint, the views up the tree and, across the Compose boundary (`AndroidViewHolder`), every
 * layer of every `LayoutNode` up to the root; it blurs nothing while the bouncer shows. Snapshots
 * (software canvases: [WidgetAodCrossfadeHook], [LockscreenWakeAnimationHook]'s sleep fade) can't
 * hold a region, so they get the tint only, and their owners lay [overlayBlurs] under the snapshot
 * to fade with it. With window blur off (thermal, battery saver) Nothing's bitmap is drawn.
 */
object LucentLiveBlurHook : Hook {
    override val feature = Features.LUCENT_LIVE_BLUR

    private const val DRAWABLE = "com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable"
    private const val KEYGUARD_BACKDROP = "com.nothing.systemui.widget.NTKeyguardFrostedBackdrop"

    private class Access(val backdrop: Field, val clip: Field, val tint: Field, val paint: Field)
    private class Blur(val viewRoot: Any, val drawable: Drawable, val access: Access) {
        var alpha = -1
        var radius = -1
    }

    /** Frosted drawable → its blur; main thread. */
    private val blurs = WeakHashMap<Drawable, Blur>()
    private val observers = Collections.newSetFromMap(WeakHashMap<ViewTreeObserver, Boolean>())
    @Volatile private var bouncerShowing = false
    private var radius = -1
    private var createBlur: Method? = null
    private var setCorner: Method? = null
    private var setRadius: Method? = null
    private var liveRect: Field? = null
    private var setXfermode: Method? = null
    private var getViewRoot: Method? = null
    private var composeAlpha: ((View) -> Float)? = null

    override fun install(ctx: HookContext) {
        fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }
        val keyguard = ctx.findClass(KEYGUARD_BACKDROP)
        val fPreviewRoot = field(keyguard, "previewRoot")
        val fOverride = field(keyguard, "overrideBitmap")

        createBlur = ctx.findClass("android.view.ViewRootImpl").getMethod("createBackgroundBlurDrawable")
        val blurClass = ctx.findClass("com.android.internal.graphics.drawable.BackgroundBlurDrawable")
        setRadius = blurClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
        setCorner = blurClass.getMethod("setCornerRadius", Float::class.javaPrimitiveType)
        liveRect = runCatching { field(blurClass, "mRect") }.getOrNull()
        setXfermode = blurClass.getMethod("setXfermode", android.graphics.Xfermode::class.java)
        getViewRoot = View::class.java.getMethod("getViewRootImpl")
        composeAlpha = runCatching { composeAlphaReader(ctx) }
            .onFailure { ctx.logError("Lucent live blur: Compose layer alpha unreadable", it) }.getOrNull()

        var wm: WindowManager? = null
        val rect = RectF()
        val preDraw = ViewTreeObserver.OnPreDrawListener { runCatching { sync() }; true }
        // Compose updates its layers while drawing, after the pre-draw read: the last frame of a
        // fade (back from the bouncer) left the regions at its previous alpha. Check once more on
        // the next frame after every drawn one.
        var pending = false
        val recheck = android.view.Choreographer.FrameCallback { pending = false; runCatching { sync() } }
        val onDraw = ViewTreeObserver.OnDrawListener {
            if (!pending) { pending = true; android.view.Choreographer.getInstance().postFrameCallback(recheck) }
        }

        fun hookDrawable(frosted: Class<*>) {
            val access = Access(field(frosted, "backdrop"), field(frosted, "clipRadius"), field(frosted, "tintPaint"), field(frosted, "paint"))
            ctx.module.hook(frosted.getDeclaredMethod("draw", Canvas::class.java)).intercept { chain ->
                val self = chain.thisObject as Drawable
                val handled = runCatching {
                    val backdrop = access.backdrop.get(self)
                    if (!keyguard.isInstance(backdrop) || fPreviewRoot.get(backdrop) != null || fOverride.get(backdrop) != null) {
                        return@runCatching false
                    }
                    val view = self.callback as? View ?: return@runCatching false
                    if (radius < 0) {
                        val res = view.rootView.resources
                        val id = res.getIdentifier("notification_background_blur_radius", "dimen", "com.android.systemui")
                        radius = if (id != 0) res.getDimensionPixelSize(id) else (30 * res.displayMetrics.density).toInt()
                        wm = view.context.getSystemService(WindowManager::class.java)
                        ctx.log("Lucent live blur: radius $radius")
                    }
                    if (wm?.isCrossWindowBlurEnabled == false) return@runCatching false
                    val canvas = chain.getArg(0) as Canvas
                    val corner = access.clip.getFloat(self)
                    if (canvas.isHardwareAccelerated) {
                        val viewRoot = getViewRoot!!.invoke(view) ?: return@runCatching false
                        var blur = blurs[self]
                        if (blur == null || blur.viewRoot !== viewRoot) {
                            blur = Blur(viewRoot, newBlur(viewRoot), access)
                            blurs[self] = blur
                        }
                        if (observers.add(view.viewTreeObserver)) {
                            view.viewTreeObserver.addOnPreDrawListener(preDraw)
                            view.viewTreeObserver.addOnDrawListener(onDraw)
                        }
                        blur.drawable.bounds = self.bounds
                        setCorner!!.invoke(blur.drawable, corner)
                        apply(self, blur, view)
                        blur.drawable.draw(canvas)
                    }
                    // A software canvas is a snapshot: its owner lays overlayBlurs under it.
                    rect.set(self.bounds)
                    canvas.drawRoundRect(rect, corner, corner, access.tint.get(self) as Paint)
                    true
                }.onFailure { ctx.logError("Lucent live blur draw failed", it) }.getOrDefault(false)
                if (handled) null else chain.proceed()
            }
        }

        // Each widget provider's APK brings its own copy of the drawable class (own class loader).
        val hooked = HashSet<Class<*>>()
        ctx.module.hook(View::class.java.getMethod("setBackground", Drawable::class.java)).intercept { chain ->
            val bg = chain.getArg(0)
            if (bg != null && bg.javaClass.name == DRAWABLE && hooked.add(bg.javaClass)) {
                runCatching { hookDrawable(bg.javaClass); ctx.log("Lucent live blur: hooked ${bg.javaClass.classLoader}") }
                    .onFailure { ctx.logError("Lucent live blur: cannot hook ${bg.javaClass.classLoader}", it) }
            }
            chain.proceed()
        }

        val state = ctx.findClass("com.android.systemui.shade.NotificationShadeWindowState")
        val fBouncer = field(state, "bouncerShowing")
        val apply = ctx.findClass("com.android.systemui.shade.NotificationShadeWindowControllerImpl")
            .getDeclaredMethod("apply", state)
        ctx.module.hook(apply).intercept { chain ->
            runCatching {
                val showing = fBouncer.getBoolean(chain.getArg(0))
                if (showing != bouncerShowing) {
                    bouncerShowing = showing
                    for (d in blurs.keys.toList()) d.invalidateSelf()
                }
            }
            chain.proceed()
        }
        ctx.log("Lucent live blur on")
    }

    /**
     * It paints its transparent shape with SRC, which clears whatever the window drew below it:
     * the shade's dimming scrim got card-shaped holes (pale shapes while the lockscreen faded out
     * under the shade, at any region alpha). SRC_OVER paints nothing.
     */
    private fun newBlur(viewRoot: Any): Drawable = (createBlur!!.invoke(viewRoot) as Drawable).also {
        setXfermode!!.invoke(it, android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_OVER))
    }

    /** Before each frame: regions follow every alpha above them. */
    private fun sync() {
        for ((frosted, blur) in blurs.entries.toList()) {
            val view = frosted.callback as? View ?: continue
            if (!view.isAttachedToWindow) continue
            if (apply(frosted, blur, view)) frosted.invalidateSelf()
        }
    }

    /** Sets the region's alpha / radius; true if they changed. */
    private fun apply(frosted: Drawable, blur: Blur, view: View): Boolean {
        val paintAlpha = (blur.access.paint.get(frosted) as Paint).alpha
        val alpha = (paintAlpha * effectiveAlpha(view)).toInt().coerceIn(0, 255)
        val r = if (bouncerShowing) 0 else radius
        if (alpha == blur.alpha && r == blur.radius) return false
        blur.alpha = alpha
        blur.radius = r
        blur.drawable.alpha = alpha
        setRadius!!.invoke(blur.drawable, r)
        return true
    }

    /** What [view] shows at: view alphas up the tree times every Compose layer above its holder. */
    private fun effectiveAlpha(view: View): Float {
        var alpha = 1f
        var v: View? = view
        while (v != null) {
            if (v.visibility != View.VISIBLE) return 0f
            alpha *= v.alpha * v.transitionAlpha
            composeAlpha?.let { alpha *= it(v!!) }
            v = v.parent as? View
        }
        return alpha.coerceIn(0f, 1f)
    }

    /** For an `AndroidViewHolder`, the product of the layer alphas of its LayoutNode and its ancestors; else 1. */
    private fun composeAlphaReader(ctx: HookContext): (View) -> Float {
        val holder = ctx.findClass("androidx.compose.ui.viewinterop.AndroidViewHolder")
        val getNode = holder.getMethod("getLayoutNode")
        val node = ctx.findClass("androidx.compose.ui.node.LayoutNode")
        val getParent = node.getMethod("getParent\$ui")
        val outer = node.getMethod("getOuterCoordinator\$ui")
        val inner = node.getMethod("getInnerCoordinator\$ui")
        val coordinator = ctx.findClass("androidx.compose.ui.node.NodeCoordinator")
        val wrapped = coordinator.getMethod("getWrapped\$ui")
        val getLayer = coordinator.getMethod("getLayer")
        val ownerLayer = ctx.findClass("androidx.compose.ui.platform.GraphicsLayerOwnerLayer")
        val graphicsLayer = ownerLayer.getDeclaredField("graphicsLayer").apply { isAccessible = true }
        val layerAlpha = ctx.findClass("androidx.compose.ui.graphics.layer.GraphicsLayer").getMethod("getAlpha")
        return reader@{ v ->
            if (!holder.isInstance(v)) return@reader 1f
            var alpha = 1f
            var n = getNode.invoke(v)
            while (n != null) {
                val last = inner.invoke(n)
                var c = outer.invoke(n)
                while (c != null) {
                    val layer = getLayer.invoke(c)
                    if (ownerLayer.isInstance(layer)) graphicsLayer.get(layer)?.let { alpha *= layerAlpha.invoke(it) as Float }
                    if (c === last) break
                    c = wrapped.invoke(c)
                }
                n = getParent.invoke(n)
            }
            alpha
        }
    }

    /**
     * Blur regions standing in for the live ones under [source] while a snapshot of it (drawn
     * without them) fades in [host]'s overlay: add them to the overlay below the snapshot, at
     * `alpha × fade`. [windowRect]: place them where the live regions last were in the window
     * (host is the window root); else by view offsets from [source], shifted by ([dx], [dy]).
     * Main thread; empty when nothing is blurred.
     */
    fun overlayBlurs(source: View, host: View, dx: Int, dy: Int, windowRect: Boolean): List<Pair<Drawable, Int>> {
        val create = createBlur ?: return emptyList()
        if (blurs.isEmpty()) return emptyList()
        return runCatching {
            val viewRoot = getViewRoot!!.invoke(host) ?: return emptyList()
            blurs.entries.mapNotNull { (frosted, blur) ->
                val view = frosted.callback as? View ?: return@mapNotNull null
                if (blur.alpha <= 0 || blur.radius <= 0 || !view.isAttachedToWindow) return@mapNotNull null
                val bounds = if (windowRect) {
                    Rect(liveRect?.get(blur.drawable) as? Rect ?: return@mapNotNull null).takeUnless { it.isEmpty } ?: return@mapNotNull null
                } else {
                    var x = 0f
                    var y = 0f
                    var v: View? = view
                    while (v != null && v !== source) {
                        x += v.left + v.translationX - v.scrollX
                        y += v.top + v.translationY - v.scrollY
                        v = v.parent as? View
                    }
                    if (v == null) return@mapNotNull null
                    Rect(frosted.bounds).apply { offset(x.toInt() + dx, y.toInt() + dy) }
                }
                val d = newBlur(viewRoot)
                d.bounds = bounds
                setCorner!!.invoke(d, blur.access.clip.getFloat(frosted))
                setRadius!!.invoke(d, blur.radius)
                d.alpha = blur.alpha
                d to blur.alpha
            }
        }.getOrDefault(emptyList())
    }
}
