package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Picture
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.view.SurfaceControl
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * M5 step 5a (plan §5.2, trace flag `w`): a flight's icon as a pre-rendered layer, placed in the
 * window's own transaction ([FluidWindowHook]'s sink) instead of Nothing's `FloatingIconView`
 * redrawn into a layer of its own every frame ([LaunchIconLift]).
 *
 * The buffer is the launcher's full-resolution icon (`IconLoader.getFullDrawable`, what drags and
 * launches draw) as its unmasked square: an adaptive icon's background and foreground drawn
 * [LAYER_INSET] outside the icon box (fitted on the phone in M0 #4: cut to the visible circle it
 * matches the real icon within 0.2/255), [SOURCE_SCALE] × the icon's size for sharpness, on a
 * buffer of the screen's aspect (×1.1) so the genie's rows below the square stay inside the
 * layer. Each frame only the layer's matrix (uniform), alpha and genie are set: the visible square
 * spans the genie rect's width from its top, its bleed hanging outside (the shader masks it to the
 * rect, rounds the corners and repeats the square's last row below). The floating view keeps
 * Nothing's bookkeeping and is drawn by no one.
 *
 * The layer sits on top of the launcher window's content, above the one-layer blur's anchor while
 * there is one, so the icon stays sharp over the blurred home screen. It lands with Nothing's
 * `FloatingIconView.finish` (the original icon shown again): hidden with the launcher's next frame
 * ([LaunchIconLift]'s finish hook hands it here). Main thread.
 *
 * Loading the full-resolution icon (`getFullDrawable`, `@WorkerThread` in the launcher: an XML
 * inflate and an image decode from the app's APK) took ≈4 ms, and it ran in the launch's first
 * frame on the main thread. So an icon's buffer is rendered on a thread of its own from the
 * touch-down on it ([prefetch], ≈40 ms ahead of that frame), and the last [CACHE_SIZE] buffers
 * are kept, so the close that follows a launch reuses its buffer.
 */
internal object IconLayer {
    @Volatile var enabled = false
        private set

    private lateinit var ctx: HookContext

    private class Layer(val sc: SurfaceControl, val bitmap: Bitmap, val boxPx: Float, val heightPx: Float, val cached: Cached?) {
        var root: View? = null
        var icon: View? = null
        var placedBase: SurfaceControl? = null
        var placedAnchor: SurfaceControl? = null
        var landing = false

        /** When a flight or seam last placed it ([sweep]). */
        var placedNanos = System.nanoTime()

        /** When a seam took it ([orphan]); 0 while a floating view owns it. */
        var orphanedNanos = 0L
    }

    /** Layers a seam holds ([orphan]), until it releases them ([releaseOrphan]). */
    private val orphans = HashSet<Layer>()

    /** By floating view. */
    private val layers = HashMap<View, Layer>()

    private val originalIcon by lazy {
        ctx.findClass("com.android.launcher3.views.FloatingIconView").getDeclaredField("mOriginalIcon").apply { isAccessible = true }
    }
    private val setRelativeLayer by lazy {
        SurfaceControl.Transaction::class.java.getMethod(
            "setRelativeLayer", SurfaceControl::class.java, SurfaceControl::class.java, Int::class.javaPrimitiveType,
        )
    }
    private val setMatrix by lazy {
        SurfaceControl.Transaction::class.java.getMethod("setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java)
    }
    private val matrix = Matrix()
    private val values = FloatArray(9)

    fun install(ctx: HookContext) {
        this.ctx = ctx
        enabled = true
        IconHandover.install(ctx)
        runCatching {
            val bubble = ctx.findClass("com.android.launcher3.BubbleTextView")
            ctx.hookMethod(bubble, "onTouchEvent", android.view.MotionEvent::class.java) { chain ->
                val ev = chain.getArg(0) as android.view.MotionEvent
                if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    runCatching { prefetch(chain.thisObject as View) }
                        .onFailure { ctx.logError("Icon layer: prefetch failed", it) }
                }
                chain.proceed()
            }
        }.onFailure { ctx.logError("Icon layer: no prefetch on touch (BubbleTextView.onTouchEvent)", it) }
        LauncherTrace.write("W icon layer on")
    }

    /** A rendered icon buffer, shared by the layers made from it while it is cached. */
    private class Cached(val key: Key, val bitmap: Bitmap) {
        var refs = 0
        var evicted = false
    }

    /** The icon's item (by identity), its launcher bitmap (a new one when the icon changes) and the buffer's size. */
    private class Key(info: Any, val bitmapId: Int, val side: Int, val height: Int, val sourcePx: Int, val themed: Boolean, val plate: LucentIconsHook.Plate?) {
        val info = java.lang.ref.WeakReference(info)
        fun matches(o: Key) = info.get() != null && info.get() === o.info.get() &&
            bitmapId == o.bitmapId && side == o.side && height == o.height && sourcePx == o.sourcePx &&
            themed == o.themed && plate?.key == o.plate?.key
    }

    /** Most recent last. Main thread. */
    private val cache = ArrayList<Cached>()
    private val pending = ArrayList<Pair<Key, java.util.concurrent.Future<Bitmap?>>>()
    private val loader by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
                r.run()
            }, "nk.icon")
        }
    }
    private val itemBitmap by lazy {
        runCatching { ctx.findClass("com.android.launcher3.model.data.ItemInfoWithIcon").getField("bitmap") }.getOrNull()
    }

    private fun key(original: View, info: Any): Key? {
        val iconSize = iconSize(original)
        if (iconSize <= 0) return null
        val root = original.rootView
        val screenW = root.width.coerceAtLeast(1)
        val screenH = root.height.coerceAtLeast(1)
        val b = (iconSize * SOURCE_SCALE).coerceAtMost(screenW)
        val h = (b * screenH.toFloat() / screenW * 1.1f).toInt()
        val bitmapId = itemBitmap?.takeIf { it.declaringClass.isInstance(info) }?.get(info)?.let(System::identityHashCode) ?: 0
        val plate = if (isFolder(original, info)) null else LucentIconsHook.plateOf(original)
        return Key(info, bitmapId, b, h, iconSize * SOURCE_SCALE, themed(original), plate)
    }

    /** Whether [icon] shows the icon theme's monochrome glyph: its flown icon does too, as stock's. */
    private fun themed(icon: View): Boolean = runCatching {
        val drawable = icon.javaClass.getMethod("getIcon").invoke(icon) ?: return false
        drawable.javaClass.getMethod("isThemed").invoke(drawable) == true
    }.getOrDefault(false)

    private fun isFolder(original: View, info: Any) =
        info.javaClass.name.contains("Folder") || original.javaClass.name.contains("Folder")

    /** Touch-down on [icon]: its buffer is rendered on [loader] unless cached or under way. */
    private fun prefetch(icon: View) {
        val info = icon.tag ?: return
        if (isFolder(icon, info)) return
        val activity = icon.context as? android.app.Activity ?: return
        val k = key(icon, info) ?: return
        if (cache.any { it.key.matches(k) } || pending.any { it.first.matches(k) }) return
        pending.removeAll { it.second.isDone && it.first.info.get() == null }
        val f = loader.submit<Bitmap?> {
            val d = fullDrawable(activity, info, k.sourcePx, k.themed) ?: return@submit null
            render(d, k.side, k.height, k.sourcePx, square = true, themed = k.themed, plate = k.plate)
        }
        pending.add(k to f)
        while (pending.size > CACHE_SIZE) pending.removeAt(0).second.cancel(false)
    }

    /** [k]'s buffer: cached, prefetched (waited for at most [PREFETCH_WAIT_MS]) or made now. */
    private fun cachedBitmap(k: Key, activity: android.app.Activity?, info: Any): Cached? {
        cache.firstOrNull { it.key.matches(k) }?.let {
            cache.remove(it)
            cache.add(it)
            return it
        }
        val p = pending.firstOrNull { it.first.matches(k) }
        if (p != null) pending.remove(p)
        val bitmap = p?.second?.let { f ->
            runCatching { f.get(PREFETCH_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
                .onFailure { LauncherTrace.write("W icon prefetch not ready: $it") }.getOrNull()
        } ?: run {
            val a = activity ?: return null
            val d = fullDrawable(a, info, k.sourcePx, k.themed) ?: return null
            render(d, k.side, k.height, k.sourcePx, square = true, themed = k.themed, plate = k.plate)
        }
        val c = Cached(k, bitmap)
        cache.add(c)
        while (cache.size > CACHE_SIZE) {
            val old = cache.removeAt(0)
            old.evicted = true
            if (old.refs == 0) old.bitmap.recycle()
        }
        return c
    }

    /** A layer's buffer is no longer shown: freed unless the cache still holds it. */
    private fun freeBitmap(l: Layer) {
        val c = l.cached
        if (c == null) {
            l.bitmap.recycle()
            return
        }
        c.refs--
        if (c.evicted && c.refs <= 0) c.bitmap.recycle()
    }

    /** [fiv] flies with a sink flight: its layer is made now, before the view would draw. */
    fun claim(fiv: View, closing: Boolean) {
        if (layers.containsKey(fiv)) return
        val l = create(fiv) ?: return
        // Closing: the icon's label stays hidden until the window has landed ([IconHandover]).
        if (closing) l.icon?.let(IconHandover::hideLabel)
    }

    /**
     * [sc] is an icon layer still alive (a flight's, a seam's or a flying icon's): its mask is
     * its own and goes only as it is hidden or released here.
     */
    fun owns(sc: SurfaceControl): Boolean = layers.values.any { it.sc === sc } || orphans.any { it.sc === sc }

    /** [fiv]'s icon is ours (its layer exists). */
    fun has(fiv: View?): Boolean = fiv != null && layers.containsKey(fiv)

    /** Some icon is flying on a layer above the blur (the director keeps the blur layered meanwhile). */
    fun anyActive(): Boolean = layers.isNotEmpty()

    /**
     * In the window's transaction [t]: [fiv]'s icon over the genie rect [e] (display px) at
     * [alpha]. Returns the layer and its matrix (scale, left, top) for the genie, null if none.
     */
    fun place(t: SurfaceControl.Transaction, fiv: View, e: RectF, inset: Float, alpha: Float): Placed? {
        if (e.width() <= 1f || e.height() <= 1f) return null
        val l = layers[fiv] ?: create(fiv) ?: return null
        return placeLayer(t, l, e, inset, alpha)
    }

    private fun placeLayer(t: SurfaceControl.Transaction, l: Layer, e: RectF, inset: Float, alpha: Float): Placed? {
        if (e.width() <= 1f || e.height() <= 1f) return null
        if (!l.sc.isValid || l.landing) return null
        if (!anchor(t, l)) return null
        val box = e.width() / (1f - 2f * inset)
        val k = box / l.boxPx
        val left = e.left - inset * box
        val top = e.top - inset * box
        if (top + l.heightPx * k < e.bottom - 1f) {
            LauncherTrace.log { "W icon layer short: rect ${e.height() / e.width()} of its width" }
        }
        matrix.setScale(k, k)
        matrix.postTranslate(left, top)
        setMatrix.invoke(t, l.sc, matrix, values)
        FluidWindowHook.markIconScale(t, l.sc, k)
        t.setAlpha(l.sc, alpha.coerceIn(0f, 1f))
        t.setVisibility(l.sc, true)
        l.placedNanos = System.nanoTime()
        scheduleSweep()
        return Placed(l.sc, k, left, top)
    }

    class Placed(val sc: SurfaceControl, val scale: Float, val left: Float, val top: Float)

    /** On top of the launcher window's content: above the blur's anchor while it is there. */
    private fun anchor(t: SurfaceControl.Transaction, l: Layer): Boolean {
        val lift = LauncherBlurGate.liftTarget()
        val base: SurfaceControl
        val anchor: SurfaceControl?
        if (lift != null) {
            base = lift.first
            anchor = lift.second
        } else {
            base = l.root?.let(::rootSurface) ?: return false
            anchor = null
        }
        if (!base.isValid) return false
        if (l.placedBase === base && l.placedAnchor === anchor) return true
        t.reparent(l.sc, base)
        if (anchor != null && anchor.isValid) setRelativeLayer.invoke(t, l.sc, anchor, 1) else t.setLayer(l.sc, Int.MAX_VALUE)
        l.placedBase = base
        l.placedAnchor = anchor
        return true
    }

    private fun rootSurface(v: View): SurfaceControl? = runCatching {
        val vri = getViewRootImpl.invoke(v.rootView) ?: return null
        val m = vriSurface ?: vri.javaClass.getMethod("getSurfaceControl").also { vriSurface = it }
        m.invoke(vri) as? SurfaceControl
    }.getOrNull()

    // Looked up once: per frame, `getMethod` was most of this call's cost (≈85 ms in 40 s of
    // opens and closes).
    private val getViewRootImpl by lazy { View::class.java.getMethod("getViewRootImpl") }
    private var vriSurface: java.lang.reflect.Method? = null

    private fun create(fiv: View): Layer? = runCatching {
        val original = originalIcon.get(fiv) as? View ?: return null
        val info = original.tag ?: return null
        val iconSize = iconSize(original)
        if (iconSize <= 0) return null
        // A folder's icon (`FolderAdaptiveIcon`) lays its preview out in the icon's own px and
        // doesn't scale with its bounds: asked at 3× it drew a third-size preview without its
        // plate (the landing showed a tiny folder until the real one took over). Asked at 1×, it
        // is drawn scaled up.
        val folder = isFolder(original, info)
        val root = fiv.rootView
        val k = key(original, info) ?: return null
        val b = k.side
        val h = k.height
        // A folder is drawn as the home screen draws it (its plate, preview and stroke), so the
        // hand-over to the real one doesn't jump; the launcher's folder drawable is a different
        // shape and layout (a rounded square), and its preview doesn't scale with its bounds.
        val folderBitmap = if (folder) renderFolder(original, b, h) else null
        val cached = if (folderBitmap == null) cachedBitmap(k, activityOf(fiv), info) ?: return null else null
        val bitmap = folderBitmap ?: cached!!.bitmap
        val sc = SurfaceControl.Builder().setName("NothingKit icon layer").setHidden(true)
            .setFormat(android.graphics.PixelFormat.RGBA_8888).build()
        SurfaceControl.Transaction().use { t ->
            t.setBuffer(sc, bitmap.hardwareBuffer)
            t.apply()
        }
        cached?.let { it.refs++ }
        val l = Layer(sc, bitmap, b.toFloat(), h.toFloat(), cached)
        l.root = root
        l.icon = original
        layers[fiv] = l
        fiv.addOnAttachStateChangeListener(detach)
        LauncherTrace.write("W icon layer for ${original.javaClass.simpleName} ${b}x$h folder=$folder cached=${cached?.refs}")
        l
    }.onFailure { ctx.logError("Icon layer: not created", it) }.getOrNull()

    /** The icon's drawn size (its icon bounds' width), px. */
    private fun iconSize(original: View): Int = runCatching {
        val r = android.graphics.Rect()
        original.javaClass.getMethod("getIconBounds", android.graphics.Rect::class.java).invoke(original, r)
        r.width()
    }.getOrNull()?.takeIf { it > 0 } ?: original.width

    private fun activityOf(v: View): android.app.Activity? =
        (v.context as? android.app.Activity) ?: (LauncherBlurGate.launcher() as? android.app.Activity)

    /** `IconLoader.getFullDrawable` (a worker-thread method in the launcher): any thread. */
    private fun fullDrawable(activity: android.app.Activity, info: Any, size: Int, themed: Boolean): Drawable? {
        val component = activity.javaClass.getMethod("getActivityComponent").invoke(activity)
        val loader = component.javaClass.getMethod("getIconLoader").apply { isAccessible = true }.invoke(component)
        val m = loader.javaClass.declaredMethods.first { it.name == "getFullDrawable" && it.parameterCount == 5 }
        val result = m.invoke(loader, info, size, size, themed, null) ?: return null
        return result.javaClass.getField("icon").get(result) as? Drawable
    }

    /** [folder]'s icon bounds as it draws them, scaled into the top [side]² of a [side] × [height] buffer. */
    private fun renderFolder(folder: View, side: Int, height: Int): Bitmap? = runCatching {
        val icon = android.graphics.Rect()
        folder.javaClass.getMethod("getIconBounds", android.graphics.Rect::class.java).invoke(folder, icon)
        if (icon.width() <= 0) return null
        val bg = folder.javaClass.getMethod("getBackground").invoke(folder)!!
        // The square is the plate's own circle (larger than the icon bounds: drawn into those, the
        // flown plate was too small and the real one jumped out around its preview at the end).
        val r = plateBounds(bg) ?: icon
        LauncherTrace.write("W folder plate $r, icon bounds $icon")
        val visible = runCatching { folder.javaClass.getMethod("getBackgroundIsVisible").invoke(folder) as Boolean }.getOrNull()
        val setVisible = folder.javaClass.getMethod("setIconVisible", Boolean::class.javaPrimitiveType)
        val skipFill = runCatching { bg.javaClass.getDeclaredField("mSkipFillForDragCapture").apply { isAccessible = true } }.getOrNull()
        val picture = Picture()
        val c = picture.beginRecording(side, height)
        c.scale(side.toFloat() / r.width(), side.toFloat() / r.width())
        c.translate(-r.left.toFloat(), -r.top.toFloat())
        // Hidden while it flies (`setIconVisible(false)`): shown for this draw only.
        if (visible == false) setVisible.invoke(folder, true)
        val skipped = skipFill?.getBoolean(bg)
        try {
            // The plate as a full square of its material ([squarePlate]); the stock circle (drawn by
            // the cell layout while delegated, else by the folder itself) is left out of the draw.
            val delegated = runCatching {
                bg.javaClass.getDeclaredMethod("drawingDelegated").apply { isAccessible = true }.invoke(bg) == true
            }.getOrDefault(false)
            val squared = skipFill != null && squarePlate(bg, c, r)
            if (squared) skipFill!!.setBoolean(bg, true)
            else if (delegated) bg.javaClass.getMethod("drawBackground", android.graphics.Canvas::class.java).invoke(bg, c)
            folder.draw(c)
        } finally {
            if (skipped != null) skipFill.setBoolean(bg, skipped)
            if (visible == false) setVisible.invoke(folder, false)
        }
        picture.endRecording()
        Bitmap.createBitmap(picture, side, height, Bitmap.Config.HARDWARE)
    }.onFailure { ctx.logError("Icon layer: folder not drawn", it) }.getOrNull()

    /** The plate's circle bounds in the folder's px (`PreviewBackground`'s offset and scaled radius). */
    private fun plateBounds(bg: Any): android.graphics.Rect? = runCatching {
        fun int(n: String) = bg.javaClass.getDeclaredMethod(n).apply { isAccessible = true }.invoke(bg) as Int
        val x = int("getOffsetX")
        val y = int("getOffsetY")
        val d = 2 * int("getScaledRadius")
        android.graphics.Rect(x, y, x + d, y + d).takeIf { d > 0 }
    }.onFailure { LauncherTrace.write("W folder plate bounds: $it") }.getOrNull()

    /**
     * A folder's plate ([bg], `PreviewBackground`) as a full square of its material over the icon
     * bounds [r], like an app icon's full-bleed square: the genie rounds it to the plate's circle
     * at the icon, and the rows the shader repeats below the square are the plate's (drawn as its
     * circle, the square's last row was transparent but for a grey stem down the window). The
     * material is Nothing's frost (its `FrostedBackdropDrawable`, unclipped, square-cornered) or
     * the plate's color. false: not drawn (the caller draws the stock circle).
     */
    private fun squarePlate(bg: Any, c: android.graphics.Canvas, r: android.graphics.Rect): Boolean = runCatching {
        val cls = bg.javaClass
        val frosted = if (cls.getDeclaredMethod("refreshFrostedBackdrop").apply { isAccessible = true }.invoke(bg) == true) {
            cls.getDeclaredField("mFrostedDrawable").apply { isAccessible = true }.get(bg) as? Drawable
        } else null
        if (frosted != null) {
            val clip = frosted.javaClass.getDeclaredField("clipRadius").apply { isAccessible = true }
            val bounds = frosted.copyBounds()
            val radius = clip.getFloat(frosted)
            try {
                frosted.bounds = r
                clip.setFloat(frosted, 0f)
                frosted.draw(c)
            } finally {
                clip.setFloat(frosted, radius)
                frosted.bounds = bounds
            }
        } else {
            val color = cls.getMethod("getBgColor").invoke(bg) as Int
            c.drawRect(r, android.graphics.Paint().apply { this.color = color })
        }
        true
    }.onFailure { LauncherTrace.write("W folder plate not squared: $it") }.getOrDefault(false)

    /**
     * The icon's unmasked square in the top [side]² of a [side] × [height] buffer, on [plate]
     * instead of its own background if it has one (a themed icon on a frosted plate).
     */
    private fun render(d: Drawable, side: Int, height: Int, sourcePx: Int, square: Boolean, themed: Boolean = false, plate: LucentIconsHook.Plate? = null): Bitmap {
        val picture = Picture()
        val c = picture.beginRecording(side, height)
        // Drawn at the size it was asked at, scaled up to the buffer's square.
        val px = sourcePx.coerceAtLeast(1)
        c.scale(side.toFloat() / px, side.toFloat() / px)
        // Not an app's icon (a folder): drawn whole, in its own shape (plan §5.2: no square).
        val adaptive = (d as? AdaptiveIconDrawable)?.takeIf { square }
        if (adaptive != null) {
            plate?.draw(c, px)
            for (layer in listOfNotNull(adaptive.background.takeIf { plate == null }, adaptive.foreground)) {
                val old = android.graphics.Rect(layer.bounds)
                val i = (px * if (themed && layer === adaptive.foreground) GLYPH_INSET else LAYER_INSET).toInt()
                layer.setBounds(i, i, px - i, px - i)
                layer.draw(c)
                layer.bounds = old
            }
        } else {
            val old = android.graphics.Rect(d.bounds)
            d.setBounds(0, 0, px, px)
            d.draw(c)
            d.bounds = old
        }
        picture.endRecording()
        return Bitmap.createBitmap(picture, side, height, Bitmap.Config.HARDWARE)
    }

    /**
     * Nothing finished the flight (the original icon shown again): the layer hides with the
     * launcher's next frame, which draws the icon in place; [done] (the floating view's own
     * finish) runs once SurfaceFlinger applied that, or after [LAND_TIMEOUT_MS].
     */
    fun land(fiv: View, done: () -> Unit): Boolean {
        // A cut close's icon flying on alone: Nothing's finish runs, its real icon stays hidden.
        // (Not once a new launch made [fiv] a layer of its own: Nothing recycled the view.)
        if (!layers.containsKey(fiv) && FluidWindowHook.iconFlightHolds(fiv, done)) return true
        // An interrupted launch: the seam fades the layer out with the window's blend.
        if (FluidWindowHook.seamAdopt(fiv)) return false
        if (layers.containsKey(fiv) && FluidWindowHook.holdForSeam(fiv, done)) return true
        val l = layers[fiv] ?: return false
        if (l.landing) return true
        l.landing = true
        // The icon is shown in the launcher's next frame: placed where the layer is from it on.
        l.icon?.let {
            runCatching { IconHandover.begin(fiv, it) }
            runCatching { LucentLiveBlurLauncherHook.appear(it) }
            l.cached?.key?.plate?.let { plate -> runCatching { LucentIconsHook.landed(it, plate) } }
        }
        val root = l.root?.takeIf { it.isAttachedToWindow }
        val attached = root?.rootSurfaceControl
        var ran = false
        val run = Runnable {
            if (ran) return@Runnable
            ran = true
            release(fiv)
            done()
        }
        val t = SurfaceControl.Transaction().setVisibility(l.sc, false)
        FluidWindowHook.clearStretch(t, l.sc)
        if (attached == null || !l.sc.isValid) {
            WindowChannel.apply(t)
            run.run()
            return true
        }
        t.addTransactionCommittedListener(fiv.context.mainExecutor) { run.run() }
        // The icons drawn in the home layer: hidden with that layer's frame showing the icon.
        if (!HomeLayer.withContentFrame(t)) attached.applyTransactionOnDraw(t)
        root.invalidate()
        root.postDelayed(run, LAND_TIMEOUT_MS)
        return true
    }

    /** [fiv]'s layer, no longer its (the seam places and releases it): a token, null if none. */
    fun orphan(fiv: View): Any? {
        val l = layers.remove(fiv) ?: return null
        fiv.removeOnAttachStateChangeListener(detach)
        l.orphanedNanos = System.nanoTime()
        orphans.add(l)
        scheduleSweep()
        return l
    }

    fun placeOrphan(t: SurfaceControl.Transaction, token: Any, e: RectF, inset: Float, alpha: Float): Placed? =
        (token as? Layer)?.let { placeLayer(t, it, e, inset, alpha) }

    fun orphanSurface(token: Any?): SurfaceControl? = (token as? Layer)?.sc

    /** The home-screen icon [fiv]'s layer stands for. */
    fun iconOf(fiv: View): View? = layers[fiv]?.icon

    /** The home-screen icon an orphaned layer stands for. */
    fun orphanIcon(token: Any?): View? = (token as? Layer)?.icon

    /** Hidden and removed in [t]; freed once that is surely applied. */
    fun releaseOrphan(t: SurfaceControl.Transaction, token: Any) {
        val l = token as? Layer ?: return
        if (!orphans.remove(l)) return
        if (l.sc.isValid) {
            t.setVisibility(l.sc, false)
            FluidWindowHook.clearStretch(t, l.sc)
            t.setBuffer(l.sc, null)
            t.reparent(l.sc, null)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { l.sc.release() }
            freeBitmap(l)
        }, ORPHAN_FREE_MS)
    }

    /**
     * [fiv]'s layer hidden and released now, unless it is landing: its flight no longer draws
     * the window (a newer flight took it, [FluidWindowHook]).
     */
    fun drop(fiv: View, reason: String) {
        val l = layers[fiv] ?: return
        if (l.landing) return
        hideAndRelease(fiv, l)
        LauncherTrace.write("W icon layer dropped ($reason)")
    }

    /** [fiv]'s layer hidden in [t] and released (its window went in the same transaction). */
    fun hideNow(t: SurfaceControl.Transaction, fiv: View) {
        val l = layers[fiv] ?: return
        if (l.landing || !l.sc.isValid) return
        t.setVisibility(l.sc, false)
        FluidWindowHook.clearStretch(t, l.sc)
        l.icon?.let { runCatching { IconHandover.restore(it) } }
        // Released once [t] is surely applied (its hide is in [t]).
        layers.remove(fiv)
        fiv.removeOnAttachStateChangeListener(detach)
        mainHandler.postDelayed({
            runCatching { if (l.sc.isValid) WindowChannel.apply(SurfaceControl.Transaction().setBuffer(l.sc, null).reparent(l.sc, null)); l.sc.release() }
            freeBitmap(l)
        }, ORPHAN_FREE_MS)
        LauncherTrace.write("W icon layer hidden with its window")
    }

    private fun hideAndRelease(fiv: View, l: Layer) {
        l.icon?.let { runCatching { IconHandover.restore(it) } }
        release(fiv)
    }

    /**
     * Every layer is owned by a flight that places it each frame, a seam, or a landing; nothing
     * else may keep one on screen. Its release used to hang on the floating view's own finish
     * (some interleavings never call it for a layer made by a later flight on a recycled view)
     * and, from the launcher keeping its window surface while stopped, a layer missed that way
     * stayed on screen for good (a full-screen icon over the home screen). So a layer no
     * running flight uses and nobody placed for [STALE_NANOS] goes, and a seam's after
     * [ORPHAN_MAX_NANOS] (the seam itself ends by then).
     */
    private fun sweep() {
        sweepPosted = false
        val now = System.nanoTime()
        for ((fiv, l) in layers.entries.toList()) {
            if (l.landing || now - l.placedNanos < STALE_NANOS || FluidWindowHook.iconInUse(fiv)) continue
            hideAndRelease(fiv, l)
            LauncherTrace.write("W icon layer swept: unplaced for ${(now - l.placedNanos) / 1_000_000}ms")
        }
        for (l in orphans.toList()) {
            if (now - l.orphanedNanos < ORPHAN_MAX_NANOS) continue
            val t = SurfaceControl.Transaction()
            releaseOrphan(t, l)
            WindowChannel.apply(t)
            LauncherTrace.write("W icon layer swept: a seam's, held ${(now - l.orphanedNanos) / 1_000_000}ms")
        }
        if (layers.isNotEmpty() || orphans.isNotEmpty()) scheduleSweep()
    }

    private var sweepPosted = false
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private fun scheduleSweep() {
        if (sweepPosted) return
        sweepPosted = true
        mainHandler.postDelayed({ runCatching { sweep() }.onFailure { sweepPosted = false; ctx.logError("Icon layer: sweep failed", it) } }, SWEEP_MS)
    }

    private fun release(fiv: View) {
        val l = layers.remove(fiv) ?: return
        fiv.removeOnAttachStateChangeListener(detach)
        runCatching {
            // Hidden, emptied and taken out of the tree behind every write queued before this
            // ([WindowChannel]): none of them can show it again. Its mask goes with it.
            if (l.sc.isValid) {
                val t = SurfaceControl.Transaction().setVisibility(l.sc, false)
                FluidWindowHook.clearStretch(t, l.sc)
                WindowChannel.apply(t.setBuffer(l.sc, null).reparent(l.sc, null))
            }
            l.sc.release()
        }
        freeBitmap(l)
    }

    private val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            val l = layers[v] ?: return
            l.icon?.let(IconHandover::restore)
            release(v)
        }
    }

    /** The source's resolution over the icon's: sharp up to ≈3× (M0 #4: 4× from 1× went soft). */
    private const val SOURCE_SCALE = 3

    /** Buffers kept for reuse (4.9 MB each here: 708 × 1730, 3× a 236 px icon on a screen-aspect buffer). */
    private const val CACHE_SIZE = 2

    /** How long the first frame waits for a prefetch under way before rendering the icon itself. */
    private const val PREFETCH_WAIT_MS = 8L

    /** Adaptive layers drawn this far outside the icon box per edge (fraction of its side). */
    private const val LAYER_INSET = -0.075f

    /** A themed icon's glyph, inset in its own layer for the theme (at [LAYER_INSET] it flew a fifth too small). */
    private const val GLYPH_INSET = -0.2f

    private const val LAND_TIMEOUT_MS = 100L

    private const val SWEEP_MS = 100L

    /** Longer than any gap between a flight's frames and its icon's landing (which marks it). */
    private const val STALE_NANOS = 250_000_000L

    /** Past [FluidWindowHook]'s longest seam (1.5 s). */
    private const val ORPHAN_MAX_NANOS = 2_000_000_000L
    private const val ORPHAN_FREE_MS = 500L
}
