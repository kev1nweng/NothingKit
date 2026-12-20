package io.github.kev1nweng.nothingkit.xposed.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Choreographer
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap

/**
 * Nothing's Lucent frosted material (`com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable`)
 * drawn over a live SurfaceFlinger blur instead of its pre-blurred wallpaper bitmap.
 *
 * The bitmap is a wallpaper box-blurred once (`FrostedBackdropProvider`, on wallpaper change),
 * tinted by a color matrix and cut at the view's `getLocationOnScreen` plus the wallpaper offset /
 * scale, refreshed only at certain times, so motion it does not see (Compose `graphicsLayer`s,
 * animations) left the cut-out off the wallpaper behind it. Here a hooked drawable draws a
 * `BackgroundBlurDrawable` (a SurfaceFlinger blur region, placed by its own RenderNode, so always
 * aligned and live) under Nothing's own tint: the tint's alpha blend over the blur is the same
 * formula as Nothing's matrix over the bitmap (its 1.15 saturation is lost).
 *
 * Every card widget provider APK (Weather, Card Lab, …) loads its own copy of commBase in a
 * `CardClassLoader`, so besides the host's own copy ([hookClass]) each copy is hooked when one is
 * first set as a background ([watchBackgrounds]). The view a drawable is drawn in is the one whose
 * RenderNode the canvas records (`RecordingCanvas.mNode` → `ViewAnimationHostBridge.mView`): folder
 * backgrounds and the like are drawn by their owners, not as a background.
 *
 * A blur region is composited by SurfaceFlinger under the window, outside the view tree: no
 * ancestor's alpha reaches it. So before every frame its alpha is re-derived from the frosted
 * paint, the views up the tree and, across a Compose boundary (`AndroidViewHolder`), every layer
 * of every `LayoutNode` up to the root (STL element fades are `placeWithLayer` layers on the placed
 * coordinator). Compose updates its layers while drawing, after that pre-draw read, so every drawn
 * frame is followed by one more check. `BackgroundBlurDrawable` paints its transparent shape with
 * SRC, clearing whatever the window drew below it (it punched card-shaped holes into the shade's
 * scrim): it is switched to SRC_OVER. With window blur off (thermal, battery saver) Nothing's
 * bitmap is drawn.
 */
class LucentBlur(
    private val ctx: HookContext,
    /** Whether [frosted] (with its `backdrop`), drawn in [view], gets a live blur. */
    private val accept: (frosted: Drawable, backdrop: Any?, view: View) -> Boolean,
    /**
     * Software canvases (snapshots) can't hold a region. true: draw the tint only (the snapshot's
     * owner lays [overlayBlurs] under it); false: Nothing's bitmap.
     */
    private val softwareTintOnly: Boolean,
    /**
     * > 0: a region fades in over this many ms whenever it appears (new, or after being fully
     * hidden), instead of the card switching from its bare tint to the blur in one frame.
     */
    private val fadeInMs: Long = 0,
    /**
     * Whether [view]'s card is drawn by another surface now (the launcher's home layer, `HomeLayer`,
     * which sets that card's region on its own surface from [forEachCard]): its window region is
     * then not drawn. A region is placed by whichever tree last drew its RenderNode but belongs to
     * the view root it was made for; with one region per view root the card's node, drawn by both
     * the window and the layer, put a second region on the layer at the window's scaled place
     * (stale until either tree re-recorded it, so its offset and life varied from time to time).
     */
    private val drawnElsewhere: ((View) -> Boolean)? = null,
    /** Views whose own alpha and ancestors' don't reach the region (the home layer draws from them down). */
    private val alphaRoot: ((View) -> Boolean)? = null,
    /**
     * Whether [view] still draws [frosted]: an icon's plate goes with its icon (hidden while it
     * flies, replaced on a theme change), which its view shows by not drawing it any more. null: always.
     */
    private val stillDrawn: ((frosted: Drawable, view: View) -> Boolean)? = null,
) {
    private class Access(val backdrop: Field, val clip: Field, val tint: Field, val paint: Field)
    private class Blur(val viewRoot: Any, val drawable: Drawable, val access: Access, var owner: WeakReference<View>) {
        var alpha = -1
        var radius = -1
        var shown = false
        var fadeStart = -1L
        /** The fade-in's factor as last applied: the rim drawn over the tint fades with the region. */
        var fade = 1f
        /** [drawnElsewhere] at the last [apply]. */
        var elsewhere = false
        /** Uptime ms a rim-only fade-in began ([appear]); -1: none. */
        var rimStart = -1L
        /** Uptime ms of the last [appear]; -1: none. */
        var appearedAt = -1L
        /** The rim's strength as the owner's display list last drew it. */
        var drawnRim = 1f
        var corner = Float.NaN
        /** The canvas matrix and bounds it was last drawn at, in its owner's RenderNode (tree independent). */
        val local = android.graphics.Matrix()
        val bounds = Rect()
    }

    /**
     * Frosted drawable → its blur; main thread. Snapshots of it iterate (`toCollection`), never `toList()` / `toSet()`: for one entry those
     * call `next()` right after `size()`, and a key collected in between throws.
     */
    private val blurs = WeakHashMap<Drawable, Blur>()
    private val observers = Collections.newSetFromMap(WeakHashMap<ViewTreeObserver, Boolean>())
    private val hooked = HashSet<Class<*>>()
    private var radius = -1
    private var wm: WindowManager? = null
    private val rect = RectF()

    private fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }

    private val blurClass = ctx.findClass("com.android.internal.graphics.drawable.BackgroundBlurDrawable")
    private val createBlur = ctx.findClass("android.view.ViewRootImpl").getMethod("createBackgroundBlurDrawable")
    private val setRadius = blurClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
    private val setCorner = blurClass.getMethod("setCornerRadius", Float::class.javaPrimitiveType)
    private val setXfermode = blurClass.getMethod("setXfermode", android.graphics.Xfermode::class.java)
    private val liveRect = runCatching { field(blurClass, "mRect") }.getOrNull()
    private val getViewRoot = View::class.java.getMethod("getViewRootImpl")
    private val composeAlpha: ((View) -> Float)? = runCatching { composeAlphaReader() }
        .onFailure { ctx.log("Lucent live blur: no Compose layer alpha (${it.javaClass.simpleName})") }.getOrNull()

    private val preDraw = ViewTreeObserver.OnPreDrawListener { runCatching { sync() }; true }
    private var pending = false
    private val recheck = Choreographer.FrameCallback { pending = false; runCatching { sync() } }

    /**
     * Whether the last [sync] met a Compose holder above a region: only Compose updates alphas
     * while drawing, so only then is a drawn frame followed by another check.
     */
    private var composeAbove = true
    private val onDraw = ViewTreeObserver.OnDrawListener {
        if (!pending && composeAbove && blurs.isNotEmpty()) {
            pending = true
            Choreographer.getInstance().postFrameCallback(recheck)
        }
    }

    /** Hooks the host's own copy of the drawable class, if it has one. */
    fun hookClass(name: String = DRAWABLE) {
        val cls = ctx.findClassOrNull(name) ?: return
        if (hooked.add(cls)) hookDrawable(cls)
    }

    /** Hooks each widget provider's copy when one is first set as a background. */
    fun watchBackgrounds() {
        ctx.module.hook(View::class.java.getMethod("setBackground", Drawable::class.java)).intercept { chain ->
            val bg = chain.getArg(0)
            if (bg != null && bg.javaClass.name == DRAWABLE && hooked.add(bg.javaClass)) {
                runCatching { hookDrawable(bg.javaClass); ctx.log("Lucent live blur: hooked ${bg.javaClass.classLoader}") }
                    .onFailure { ctx.logError("Lucent live blur: cannot hook ${bg.javaClass.classLoader}", it) }
            }
            chain.proceed()
        }
    }

    /**
     * The launcher's widget open / close animation draws the widget through a `GhostView`; when the
     * ghost goes away the regions drawn through it are lost, and the card showed its bare tint until
     * the widget next redrew (~0.4s later, its deferred update). Give those cards new regions now.
     */
    fun watchGhosts() {
        val removeGhost = Class.forName("android.view.GhostView").getMethod("removeGhost", View::class.java)
        ctx.module.hook(removeGhost).intercept { chain ->
            val result = chain.proceed()
            val root = chain.getArg(0) as? View
            if (root != null) runCatching {
                for ((frosted, blur) in blurs.entries.toCollection(ArrayList())) {
                    var v: View? = blur.owner.get() ?: continue
                    while (v != null && v !== root) v = v.parent as? View
                    if (v == null) continue
                    // Drawn by another surface now (the home layer under a close's landing), which
                    // places the region from this entry before it draws the card again: removed, the
                    // widget had no blur for a frame. That surface's region is not the lost one.
                    if (blur.owner.get()?.let { drawnElsewhere?.invoke(it) } == true) {
                        blur.owner.get()?.invalidate()
                        continue
                    }
                    blurs.remove(frosted)
                    frosted.invalidateSelf()
                    blur.owner.get()?.invalidate()
                }
            }.onFailure { ctx.logError("Lucent live blur: ghost removal", it) }
            result
        }
    }

    private fun owner(canvas: Canvas, drawable: Drawable): View? = recordingView(canvas) ?: drawable.callback as? View

    private fun hookDrawable(frosted: Class<*>) {
        val access = Access(field(frosted, "backdrop"), field(frosted, "clipRadius"), field(frosted, "tintPaint"), field(frosted, "paint"))
        ctx.module.hook(frosted.getDeclaredMethod("draw", Canvas::class.java)).intercept { chain ->
            val self = chain.thisObject as Drawable
            val handled = runCatching {
                val canvas = chain.getArg(0) as Canvas
                val hardware = canvas.isHardwareAccelerated
                if (!hardware && !softwareTintOnly) return@runCatching false
                val view = (if (hardware) owner(canvas, self) else self.callback as? View) ?: return@runCatching false
                if (!accept(self, access.backdrop.get(self), view)) return@runCatching false
                if (radius < 0) {
                    radius = radiusOf(view)
                    wm = view.context.getSystemService(WindowManager::class.java)
                    ctx.log("Lucent live blur: radius $radius")
                }
                if (wm?.isCrossWindowBlurEnabled == false) return@runCatching false
                val corner = access.clip.getFloat(self)
                var rim = 1f
                if (hardware) {
                    val viewRoot = getViewRoot.invoke(view) ?: return@runCatching false
                    var blur = blurs[self]
                    if (blur == null || blur.viewRoot !== viewRoot) {
                        blur = Blur(viewRoot, newBlur(viewRoot), access, WeakReference(view))
                        blurs[self] = blur
                    } else if (blur.owner.get() !== view) {
                        blur.owner = WeakReference(view)
                    }
                    if (observers.add(view.viewTreeObserver)) {
                        view.viewTreeObserver.addOnPreDrawListener(preDraw)
                        view.viewTreeObserver.addOnDrawListener(onDraw)
                    }
                    blur.drawable.bounds = self.bounds
                    if (corner != blur.corner) {
                        setCorner.invoke(blur.drawable, corner)
                        blur.corner = corner
                    }
                    apply(self, blur, view, null)
                    @Suppress("DEPRECATION")
                    canvas.getMatrix(blur.local)
                    blur.bounds.set(self.bounds)
                    if (drawnElsewhere?.invoke(view) != true) blur.drawable.draw(canvas)
                    // The view's own alpha reaches the rim through the canvas; the region's
                    // fade-in does not (the rim stood at full strength on a still clear card).
                    rim = rimOf(blur) * (access.paint.get(self) as Paint).alpha / 255f
                    blur.drawnRim = rim
                }
                rect.set(self.bounds)
                canvas.drawRoundRect(rect, corner, corner, access.tint.get(self) as Paint)
                GlassRim.draw(canvas, view.context, rect.left, rect.top, rect.right, rect.bottom, corner, rim)
                true
            }.onFailure { ctx.logError("Lucent live blur draw failed", it) }.getOrDefault(false)
            if (handled) null else chain.proceed()
        }
    }

    /**
     * Every live card drawn in a window: its owner view, the matrix and bounds it is drawn at in
     * the owner's RenderNode, its corner radius, the frosted paint's alpha (0–255) and the radius.
     */
    fun forEachCard(action: (owner: View, local: android.graphics.Matrix, bounds: Rect, corner: Float, paintAlpha: Int, radius: Int) -> Unit) {
        for ((frosted, blur) in blurs) {
            val view = blur.owner.get() ?: continue
            if (!view.isAttachedToWindow || blur.radius < 0 || blur.corner.isNaN()) continue
            if (stillDrawn?.invoke(frosted, view) == false) continue
            val paintAlpha = (blur.access.paint.get(frosted) as Paint).alpha
            action(view, blur.local, blur.bounds, blur.corner, paintAlpha, blur.radius)
        }
    }

    /** SRC_OVER: its own SRC clears what the window drew below it. */
    private fun newBlur(viewRoot: Any): Drawable = (createBlur.invoke(viewRoot) as Drawable).also {
        setXfermode.invoke(it, PorterDuffXfermode(PorterDuff.Mode.SRC_OVER))
    }

    /** The [sync] pass's clock, or -1 outside one. */
    private var passNow = -1L

    /** Ancestor → the alpha from it up to the root, for one [sync] pass (cards share ancestors). */
    private val passAlpha = java.util.IdentityHashMap<View, Float>()
    private val chain = ArrayList<View>()
    private val chainAlpha = FloatArray(64)

    /**
     * [view]'s cards come back on screen now (a flown icon layer, which has no rim, hands over to
     * the real icon): the rim fades in. The region stays full: the layer's plate was opaque, and
     * a region fading in from clear showed the sharp wallpaper through the plate for a few frames.
     */
    fun appear(view: View) {
        if (fadeInMs <= 0) return
        val now = android.os.SystemClock.uptimeMillis()
        for ((_, blur) in blurs) {
            if (blur.owner.get() !== view) continue
            blur.rimStart = now
            blur.appearedAt = now
            view.invalidate()
        }
    }

    private fun rimOf(blur: Blur): Float {
        if (blur.rimStart < 0) return blur.fade
        val t = ((android.os.SystemClock.uptimeMillis() - blur.rimStart).toFloat() / fadeInMs).coerceIn(0f, 1f)
        if (t >= 1f) blur.rimStart = -1
        return blur.fade * t * t * (3f - 2f * t)
    }

    /** Re-derives every region now (a card's drawing surface changed during this frame's draw). */
    fun syncNow() {
        runCatching { sync() }.onFailure { ctx.logError("Lucent live blur sync failed", it) }
    }

    /** Before each frame: regions follow every alpha above them. */
    private fun sync() {
        if (blurs.isEmpty()) return
        composeAbove = false
        passNow = android.os.SystemClock.uptimeMillis()
        try {
            // In place (a copy of a WeakHashMap's entries cost more than the walk): nothing here
            // changes the map, and invalidateSelf only schedules a redraw.
            val it = blurs.entries.iterator()
            while (it.hasNext()) {
                val (frosted, blur) = it.next()
                val view = blur.owner.get()
                if (view == null) {
                    it.remove()
                    continue
                }
                if (!view.isAttachedToWindow) continue
                val wasClear = blur.alpha <= 0
                if (apply(frosted, blur, view, passAlpha)) frosted.invalidateSelf()
                // The region's alpha needs no redraw, the rim does; and the launcher's cards have
                // no View callback, so invalidateSelf reaches nobody (the rim stayed as last drawn:
                // full, from the first frame of a fade-in). Nor does a clear region: the blur
                // drawable skips drawing at alpha 0, so recorded then it has no region until the
                // card is recorded again (through its ghost, for a widget flying home).
                if (rimOf(blur) * (blur.access.paint.get(frosted) as Paint).alpha / 255f != blur.drawnRim || (wasClear && blur.alpha > 0)) invalidateDrawn(view)
            }
        } finally {
            passAlpha.clear()
            passNow = -1
        }
    }

    /** Sets the region's alpha / radius; true if they changed. [memo]: see [passAlpha]. */
    private fun apply(frosted: Drawable, blur: Blur, view: View, memo: java.util.IdentityHashMap<View, Float>?): Boolean {
        val elsewhere = drawnElsewhere?.invoke(view) == true
        if (elsewhere != blur.elsewhere) {
            blur.elsewhere = elsewhere
            // The card's display list holds the blur drawable only if it was recorded while the
            // window drew it: re-record it (a widget flying home is drawn by a ghost that does not
            // re-record it on its own, and recorded under the home layer it never blurred there).
            invalidateDrawn(view)
        }
        // Drawn by another surface that sets the card's region itself: this one is cleared at
        // once (no fade state touched, so it is back in full when the window draws the card
        // again). Its node, still drawn by that surface's tree until re-recorded, placed it there
        // for a frame or two at that tree's (unscaled) place, over the other's.
        if (elsewhere) {
            // Shown meanwhile, by the other surface: handed back, the card goes on in full. A
            // fade-in state left from before (the icons hidden under an app) faded the window's
            // region in from 0 at a hand-back at rest, while the other surface's regions were
            // already gone: the frosted cards showed nearly clear for ≈150 ms.
            blur.shown = true
            blur.fadeStart = -1
            // The rim (drawn with the card, in whichever tree draws it) follows the fade: left at
            // a hidden card's 0 it was missing on the layer and popped in at the hand-back.
            blur.fade = 1f
            val r = radius
            if (blur.alpha == 0 && blur.radius == r) return false
            blur.alpha = 0
            blur.radius = r
            blur.drawable.alpha = 0
            setRadius.invoke(blur.drawable, r)
            return true
        }
        val paintAlpha = (blur.access.paint.get(frosted) as Paint).alpha
        val target = if (stillDrawn?.invoke(frosted, view) == false) 0
        else (paintAlpha * effectiveAlpha(view, memo)).toInt().coerceIn(0, 255)
        var fade = 1f
        if (fadeInMs > 0) {
            val now = if (passNow >= 0) passNow else android.os.SystemClock.uptimeMillis()
            if (target == 0) {
                blur.shown = false
                blur.fadeStart = -1
            } else if (!blur.shown) {
                blur.shown = true
                // Taking over from its flown layer ([appear]): in full, that layer's plate was opaque.
                blur.fadeStart = if (blur.appearedAt >= 0 && now - blur.appearedAt < APPEAR_MS) -1 else now
            }
            if (blur.fadeStart >= 0) {
                val t = ((now - blur.fadeStart).toFloat() / fadeInMs).coerceIn(0f, 1f)
                if (t >= 1f) blur.fadeStart = -1
                // Ease out cubic. Each changed alpha invalidates the card, so frames keep coming.
                fade = 1f - (1f - t) * (1f - t) * (1f - t)
            }
        }
        val alpha = (target * fade).toInt()
        blur.fade = fade
        val r = radius
        if (alpha == blur.alpha && r == blur.radius) return false
        blur.alpha = alpha
        blur.radius = r
        blur.drawable.alpha = alpha
        setRadius.invoke(blur.drawable, r)
        return true
    }

    /**
     * What [view] shows at: view alphas up the tree times every Compose layer above its holder.
     * A view drawn by a `GhostView` (the launcher's widget open / close animation draws the widget
     * through one in `FloatingWidgetView`, hiding the widget itself with transition visibility) is
     * followed through its ghost, so its region keeps blurring instead of the card showing its bare
     * tint until the ghost goes away.
     */
    private fun effectiveAlpha(view: View, memo: java.util.IdentityHashMap<View, Float>?): Float {
        // Walks up until an ancestor already known in this pass, noting each view's own factor,
        // then fills in the products top-down so the next card under the same ancestors stops early.
        chain.clear()
        var above = 1f
        var v: View? = view
        var n = 0
        while (v != null) {
            val known = memo?.get(v)
            if (known != null) {
                above = known
                break
            }
            if (alphaRoot?.invoke(v) == true) {
                if (n < chainAlpha.size) {
                    chain.add(v)
                    chainAlpha[n++] = 1f
                }
                break
            }
            var own: Float
            val ghost = try { ghostView?.get(v) as? View } catch (_: IllegalAccessException) { null }
            val next: View?
            if (ghost != null) {
                own = v.alpha
                next = ghost
            } else {
                own = if (v.visibility != View.VISIBLE) 0f else v.alpha * v.transitionAlpha
                val compose = composeAlpha
                if (compose != null && own != 0f) {
                    val c = compose(v)
                    if (c != NOT_COMPOSE) {
                        composeAbove = true
                        own *= c
                    }
                }
                val parent = v.parent
                next = if (overlayGroup?.isInstance(parent) == true) overlayHost?.get(parent) as? View else parent as? View
            }
            if (n < chainAlpha.size) {
                chain.add(v)
                chainAlpha[n++] = own
            } else {
                above *= own
            }
            v = next
        }
        for (i in n - 1 downTo 0) {
            above *= chainAlpha[i]
            memo?.put(chain[i], above)
        }
        chain.clear()
        return above.coerceIn(0f, 1f)
    }

    /**
     * Invalidates [view] and, if a `GhostView` draws it, the ghosted ancestor (a ghost re-records
     * its view's display list only when that view itself is invalidated).
     */
    private fun invalidateDrawn(view: View) {
        view.invalidate()
        var v: View? = view.parent as? View
        while (v != null) {
            val ghost = try { ghostView?.get(v) } catch (_: IllegalAccessException) { null }
            if (ghost != null) {
                v.invalidate()
                return
            }
            v = v.parent as? View
        }
    }

    private val ghostView = runCatching { field(View::class.java, "mGhostView") }.getOrNull()
    private val overlayGroup = runCatching { Class.forName("android.view.ViewOverlay\$OverlayViewGroup") }.getOrNull()
    private val overlayHost = overlayGroup?.let { c -> runCatching { field(c, "mHostView") }.getOrNull() }

    /** For an `AndroidViewHolder`, the product of the layer alphas of its LayoutNode and its ancestors; else 1. */
    private fun composeAlphaReader(): (View) -> Float {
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
        val graphicsLayer = field(ownerLayer, "graphicsLayer")
        val layerAlpha = ctx.findClass("androidx.compose.ui.graphics.layer.GraphicsLayer").getMethod("getAlpha")
        return reader@{ v ->
            if (!holder.isInstance(v)) return@reader NOT_COMPOSE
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
        if (blurs.isEmpty()) return emptyList()
        return runCatching {
            val viewRoot = getViewRoot.invoke(host) ?: return emptyList()
            blurs.entries.mapNotNull { (frosted, blur) ->
                val view = blur.owner.get() ?: return@mapNotNull null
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
                setCorner.invoke(d, blur.access.clip.getFloat(frosted))
                setRadius.invoke(d, blur.radius)
                d.alpha = blur.alpha
                d to blur.alpha
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val DRAWABLE = "com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable"

        /** How long after [appear] a card coming back on screen is the flown icon's. */
        private const val APPEAR_MS = 200L

        /** [composeAlphaReader]'s answer for a view that isn't an `AndroidViewHolder` (factor 1). */
        private const val NOT_COMPOSE = -1f

        private val canvasNode = runCatching { hidden("android.graphics.RecordingCanvas", "mNode") }.getOrNull()
        private val nodeHost = runCatching { hidden("android.graphics.RenderNode", "mAnimationHost") }.getOrNull()
        private val hostView = runCatching { hidden("android.view.ViewAnimationHostBridge", "mView") }.getOrNull()

        private fun hidden(cls: String, name: String) = Class.forName(cls).getDeclaredField(name).apply { isAccessible = true }

        /** The view whose display list [canvas] records; null for any other canvas. */
        fun recordingView(canvas: Canvas): View? = try {
            canvasNode?.get(canvas)?.let { node -> nodeHost?.get(node) }?.let { host -> hostView?.get(host) } as? View
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        /** The blur radius of every card, as the notification rows' (px). */
        fun radiusOf(view: View): Int {
            val res = view.rootView.resources
            val id = res.getIdentifier("notification_background_blur_radius", "dimen", "com.android.systemui")
            return if (id != 0) res.getDimensionPixelSize(id) else (25 * res.displayMetrics.density).toInt()
        }

        /** The activity [context] belongs to, if any. */
        fun activityOf(context: Context): Activity? {
            var c: Context? = context
            while (c != null) {
                if (c is Activity) return c
                c = (c as? ContextWrapper)?.baseContext
            }
            return null
        }
    }
}
