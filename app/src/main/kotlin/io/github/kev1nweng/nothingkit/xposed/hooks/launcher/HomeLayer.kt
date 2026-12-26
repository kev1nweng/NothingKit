package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * M0 experiment (trace flag `I`, `docs/home-layer.md`): the home screen's icons (every visible
 * workspace page and the hotseat) drawn in a layer of their own under the launcher window's
 * buffer (a child of the window surface at z −2, under [HomeDim] at −1), so the window's own
 * background blur blurs them with the wallpaper while the cards, the tip and the launch icon in
 * the window stay sharp above it: the icons never have to be hidden for the cards.
 *
 * The layer draws the pages' `ShortcutAndWidgetContainer`s and the hotseat's children at their
 * layout positions with `View.draw` (which skips the drawn view's own RenderNode properties: the
 * alpha / translation Nothing hides them with). Scale and alpha go on the layer's SurfaceControl,
 * merged into the launcher frame's own transaction, so they move in the same commit as the
 * window; the content is redrawn only when the workspace or hotseat subtree changed. While the
 * layer shows them, the window records the pages and the hotseat without their children
 * (`CellLayout.dispatchDraw` skipped), so each child is in the layer's tree only.
 *
 * Hand-over both ways in one launcher frame: the layer is kept drawn (hidden) at all times, and
 * shown in the transaction of the frame that records the pages empty; hidden in the frame that
 * draws them again. Main thread.
 */
internal object HomeLayer {
    @Volatile var on = false
        private set

    private lateinit var ctx: HookContext

    private var host: SurfaceControlViewHost? = null
    private var surface: SurfaceControl? = null
    private var proxy: Proxy? = null
    private var token: android.os.IBinder? = null
    private var width = 0
    private var height = 0

    private var decor: View? = null
    private var workspace: ViewGroup? = null
    private var hotseat: ViewGroup? = null

    /**
     * The workspace's page dots: a sibling of the workspace and the hotseat, in neither's tree.
     * Left in the window they stood sharp and unscaled over the blurred, zoomed icons.
     */
    private var dots: View? = null

    /** Content generations: drawn by the proxy, committed by SurfaceFlinger. */
    private var drawnGen = 0
    private var committedGen = -1
    /** The content changed while hidden; redrawn at the next hand-in. */
    private var stale = false
    /** The redraw a hand-in waits for at least. */
    private var freshGen = 0

    /** The layer shows the icons (the window's copies are clipped away). */
    private var shown = false
    private var wanted = false
    private var waited = 0
    private var placedBase: SurfaceControl? = null
    private var placedCarrier: SurfaceControl? = null
    private val setRelativeLayer by lazy {
        SurfaceControl.Transaction::class.java.getMethod("setRelativeLayer", SurfaceControl::class.java, SurfaceControl::class.java, Int::class.javaPrimitiveType)
    }

    private var lastScale = Float.NaN
    private var lastAlpha = Float.NaN
    private var lastPx = Float.NaN
    private var lastPy = Float.NaN
    private var sentShown = false

    /**
     * At rest the layer is hidden but kept a full-screen buffer or two (≈21 MB of the launcher's
     * graphics memory, 14 MB each on SurfaceFlinger). After [RELEASE_AT_REST_MS] down, the whole
     * host is released; a hand-in makes it anew, and waits for its first redraw to be committed
     * as for any hand-in (the window draws the icons meanwhile).
     */
    private const val RELEASE_AT_REST_MS = 10_000L
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var releasePosted = false
    private var obtainPosted = false
    private var warmed = false

    /** Hand back without waiting for an unscaled, opaque frame (a host state took the icons). */
    private var urgent = false
    private val releaseAtRest = Runnable {
        releasePosted = false
        if (on && !wanted && !shown && host != null) dropHost("released at rest")
    }

    fun install(ctx: HookContext) {
        this.ctx = ctx
        // While the layer shows the icons, the window records its pages and the hotseat without
        // their children (the layer draws those through `View.draw`, which skips this call).
        // An empty clip instead left them in the window's tree: a frosted card's blur region,
        // shared by both trees' RenderNode, was then placed from both, a second region at the
        // window's (scaled) place on the layer.
        val cell = ctx.findClassOrNull("com.android.launcher3.CellLayout")
            ?: throw IllegalStateException("CellLayout not found")
        ctx.module.hook(cell.getDeclaredMethod("dispatchDraw", android.graphics.Canvas::class.java)).intercept { chain ->
            if (shown && covers(chain.thisObject as View)) null else chain.proceed()
        }
        // The window's regions dispatched (RenderThread): a held hand-back may clear the layer's.
        runCatching {
            val vri = Class.forName("android.view.ViewRootImpl")
            val m = vri.getDeclaredMethod("dispatchBlurRegions", Array<FloatArray>::class.java, Long::class.javaPrimitiveType)
            ctx.module.hook(m).intercept { chain ->
                if (regionHoldSince >= 0 && (chain.getArg(0) as? Array<*>)?.isNotEmpty() == true) {
                    val root = decor?.let { runCatching { getViewRootOf(it) }.getOrNull() }
                    if (root == null || root === chain.thisObject) windowRegionsSeen = true
                }
                chain.proceed()
            }
        }.onFailure { ctx.logError("Home layer: no region dispatch hook (hand-backs hold the layer's regions 100 ms)", it) }
        // A widget a close lands on is drawn by the window (a ghost in `FloatingWidgetView`) until
        // the flight's end removes the ghost and shows the widget again, which the layer draws:
        // the window's frame without the ghost reached the screen a frame before the layer's with
        // the widget (one frame with no widget at all): the two frames go as one ([syncGhostRemoval]).
        runCatching {
            val removeGhost = Class.forName("android.view.GhostView").getMethod("removeGhost", View::class.java)
            ctx.module.hook(removeGhost).intercept { chain ->
                val v = chain.getArg(0) as? View
                if (v != null && shown && underHome(v)) syncGhostRemoval(v) { chain.proceed() } else chain.proceed()
            }
        }.onFailure { ctx.logError("Home layer: ghost removal not watched (a widget flown home is gone for a frame)", it) }
        on = true
        ctx.log("Home layer on")
    }

    /**
     * While the layer shows the icons, Lucent's frosted cards in them blur through regions the
     * layer sets itself on [regionSurface] (a sibling right under its content with the layer's
     * alpha, the layer's scale baked into the rects: SurfaceFlinger does not transform a layer's
     * regions by its scale; they blur what is under the layer, as the window's did), placed from each card's own RenderNode
     * matrix and its views' layout up to the drawn child ([placeRegions]); the window's
     * `BackgroundBlurDrawable` is not drawn meanwhile. A `BackgroundBlurDrawable` of the layer's
     * view root instead was placed by whichever tree last drew the card's node (the window also
     * drew it while the layer was prepared): a second region on the layer at the window's scaled
     * place, kept until either tree re-recorded the card, accumulating over time.
     */
    /** 0: the window draws the cards' regions; 2: the layer sets them. */
    @Volatile private var frost = 0

    /** An effect layer under the layer's content carrying the cards' blur regions. */
    private var regionSurface: SurfaceControl? = null
    private var sentRegions: Array<FloatArray> = emptyArray()
    /**
     * At a hand-back the window's regions reach SurfaceFlinger a frame or two after the frame that
     * hides the layer (`BackgroundBlurDrawable` dispatches them from the RenderThread draw of the
     * card's next recording): the layer's are kept until the window dispatched its own
     * ([windowRegionsSeen], set from `ViewRootImpl.dispatchBlurRegions`), at most
     * [REGION_HOLD_MAX_MS]; only for a hand-back at rest (scale and alpha 1), where both sit at
     * the same place. Cleared at once they left the cards unblurred for those frames.
     */
    @Volatile private var regionHoldSince = -1L
    private val getViewRootOf: (View) -> Any? = { v -> View::class.java.getMethod("getViewRootImpl").invoke(v) }
    @Volatile private var windowRegionsSeen = false
    private const val REGION_HOLD_MAX_MS = 100L
    private val setBlurRegions by lazy {
        SurfaceControl.Transaction::class.java.getDeclaredMethod("setBlurRegions", SurfaceControl::class.java, Array<FloatArray>::class.java)
    }

    private fun underHome(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === workspace || v === hotseat) return true
            v = v.parent as? View
        }
        return false
    }

    /** Whether [view]'s card is drawn by the layer, which sets its region (its window region is not drawn). */
    fun drawnByLayer(view: View): Boolean = frost == 2 && underHome(view) && !ghosted(view)

    /**
     * Whether [view] is drawn through a `GhostView`: a widget a launch / close flies from or to
     * is hidden (transition visibility) and drawn by the window's `FloatingWidgetView`, fading in
     * after a close lands. The layer skips it as hidden, so the window's region, which follows the
     * ghost and its fade-in, is the one (counted as the layer's, it had no region until the widget
     * was shown again ≈400 ms after the landing, then came on at full).
     */
    private fun ghosted(view: View): Boolean {
        val field = ghostField ?: return false
        var v: View? = view
        while (v != null && v !== workspace && v !== hotseat) {
            if (field.get(v) != null) return true
            v = v.parent as? View
        }
        return false
    }

    private val ghostField: java.lang.reflect.Field? by lazy {
        runCatching { View::class.java.getDeclaredField("mGhostView").apply { isAccessible = true } }
            .onFailure { ctx.logError("Home layer: no View.mGhostView (widgets flying home get no blur on the layer's watch)", it) }
            .getOrNull()
    }

    /** The views the layer draws from (their own and their ancestors' alpha / visibility are skipped). */
    fun frostAlphaRoot(view: View): Boolean {
        if (frost == 0) return false
        val parent = view.parent as? View ?: return false
        if (parent === hotseat) return true
        val grand = parent.parent as? View ?: return false
        return grand === workspace
    }

    private fun setFrost(mode: Int) {
        if (frost == mode) return
        frost = mode
        // The window's regions change in this very frame (a hand-over runs during its draw,
        // after the pre-draw pass that updates them).
        LucentLiveBlurLauncherHook.syncNow()
        val w = proxy?.width?.takeIf { it > 0 } ?: decor?.width ?: return
        forEachDrawn(w) { v, _, _ -> invalidateTree(v) }
    }

    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
    }

    /**
     * [t] goes with the layer's next frame, the first whose content shows what the window just
     * changed under it (a view shown again in the icons): false if the layer doesn't show them.
     * The flown close icon's layer is hidden this way as the real icon comes back, in one commit.
     */
    fun withContentFrame(t: SurfaceControl.Transaction): Boolean {
        if (!on || !shown) return false
        val p = proxy ?: return false
        val vri = runCatching { getViewRoot.invoke(p) }.getOrNull() ?: return false
        sendOnFrame(vri, t)
        redraw()
        return true
    }

    /** Whether a hand-over is pending or the layer shows the icons (the director keeps its frames). */
    fun busy(): Boolean = on && (shown != wanted || shown && alphaShown != alphaGoal)

    /** Whether the layer shows the icons now. */
    fun showing(): Boolean = on && shown

    /**
     * Called by [DirectorDrive.frame] every driven frame (and once more as it goes idle): [want]
     * whether home is away from rest. Decor / workspace / hotseat are the launcher's.
     */
    fun tick(launcherDecor: View?, ws: View?, hs: View?, want: Boolean, urgent: Boolean = false) {
        if (!on) return
        runCatching {
            adopt(launcherDecor, ws, hs)
            wanted = want && decor != null
            this.urgent = urgent
            if (wanted) {
                if (releasePosted) {
                    main.removeCallbacks(releaseAtRest)
                    releasePosted = false
                }
            } else if (!shown && host != null) {
                main.removeCallbacks(releaseAtRest)
                main.postDelayed(releaseAtRest, RELEASE_AT_REST_MS)
                releasePosted = true
            }
            if (!wanted && !shown) setFrost(0)
            if (wanted != shown) decor?.invalidate()
        }.onFailure { fail(it) }
    }

    private fun fail(e: Throwable) {
        ctx.logError("Home layer failed", e)
        on = false
        shown = false
        runCatching { rerecord() }
        runCatching { SurfaceControl.Transaction().use { t -> restoreSurfaces(t); t.apply() } }
        runCatching { surface?.takeIf { it.isValid }?.let { SurfaceControl.Transaction().setVisibility(it, false).apply() } }
        shown = false
    }

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (on) runCatching { beforeDraw() }.onFailure { fail(it) }
        true
    }
    private val onDraw = ViewTreeObserver.OnDrawListener {
        if (on) runCatching { duringDraw() }.onFailure { fail(it) }
    }

    private fun adopt(d: View?, ws: View?, hs: View?) {
        if (d == null) return
        if (decor !== d) {
            decor?.viewTreeObserver?.let {
                if (it.isAlive) {
                    it.removeOnPreDrawListener(preDraw)
                    it.removeOnDrawListener(onDraw)
                }
            }
            if (shown) {
                shown = false
                rerecord()
            }
            decor = d
            d.viewTreeObserver.addOnPreDrawListener(preDraw)
            d.viewTreeObserver.addOnDrawListener(onDraw)
        }
        if (ws is ViewGroup && ws !== workspace) {
            dots?.transitionAlpha = 1f
            workspace = ws
            dots = runCatching { ws.javaClass.getMethod("getPageIndicator").invoke(ws) as View? }
                .onFailure { ctx.logError("Home layer: no page indicator (the dots stay sharp in the window)", it) }.getOrNull()
            if (shown) dots?.transitionAlpha = 0f
        }
        hotseat = hs as? ViewGroup ?: hotseat
    }

    /** Pre-draw: the frame's clip goes with the frame's layer visibility. */
    private fun beforeDraw() {
        val d = decor ?: return
        if (wanted && !shown) {
            if (host == null) {
                // Made after this frame (≈4 ms on the main thread, in a launch's first frame
                // otherwise); the hand-in waits for its first redraw regardless.
                if (!obtainPosted) {
                    obtainPosted = true
                    main.post {
                        obtainPosted = false
                        val now = decor
                        if (on && wanted && host == null && now != null) runCatching { if (obtain(now)) now.invalidate() }.onFailure { fail(it) }
                    }
                }
                return
            }
            if (!obtain(d)) return
            if (drawnGen == 0 || stale) {
                stale = false
                redraw()
                freshGen = drawnGen
            }
            // Shown once the latest content is on SurfaceFlinger. Content that keeps changing
            // (a ripple, a widget) is taken a redraw behind after 4 frames, never older than the
            // redraw made for this hand-in.
            if (committedGen != drawnGen && !(committedGen >= freshGen && ++waited > 4)) return
            setFrost(2)
            shown = true
            // From what the window drew (a swipe up from home hands in ≈65 ms into overview,
            // while the host fades the icons out: the layer's own goal brought them back for a
            // frame, a full-screen flash of sharper, brighter icons), then on to its goal.
            alphaShown = (workspace?.alpha ?: 1f).coerceIn(0f, 1f)
            alphaVel = 0f
            alphaNanos = System.nanoTime()
            rerecord()
            LauncherTrace.write("H layer in gen=$committedGen/$drawnGen waited=$waited")
            waited = 0
        } else if (!wanted && shown) {
            // Handed back once a frame showed the layer unscaled and opaque: SurfaceFlinger's
            // resampling of a layer at 0.9997 softens every edge, and the window's crisp frame
            // right after read as a step 4× the motion's last.
            if (sentShown != shown || !urgent && (lastScale != 1f || lastAlpha != 1f)) {
                d.invalidate()
                return
            }
            setFrost(0)
            shown = false
            rerecord()
            workspace?.let(HomeScalePresenter::syncFrost)
            LauncherTrace.write("H layer out")
        }
    }

    /** During the launcher's draw: content redraw if the icons changed, the layer's state with this frame. */
    private fun duringDraw() {
        val d = decor ?: return
        // Released at rest: made again only for a hand-in (posted from pre-draw). The first one
        // in a process costs ≈40 ms (class loading, a cold renderer), so it is made once while
        // idle at rest and released after the usual delay.
        if (host == null) {
            if (!warmed && !wanted) {
                warmed = true
                main.post {
                    val now = decor
                    if (on && !wanted && host == null && now != null) runCatching {
                        if (obtain(now)) {
                            main.removeCallbacks(releaseAtRest)
                            main.postDelayed(releaseAtRest, RELEASE_AT_REST_MS)
                            releasePosted = true
                        }
                    }.onFailure { fail(it) }
                }
            }
            return
        }
        val ws = workspace ?: return
        val dirty = contentDirty() || drawnGen == 0
        // Hidden at rest: the window draws the icons, and nothing is shown from the layer until
        // a hand-in, which redraws it first. Redrawing it with every widget update there was
        // most of its frames.
        if (dirty && !wanted && !shown) {
            stale = true
        } else if (dirty) {
            redraw()
        }
        val sc = surface?.takeIf { it.isValid } ?: return
        val (base, carrier) = LauncherBlurGate.blurCarrier() ?: return
        val s = ws.scaleX
        // Pivot in window px (layout positions: the scale is about the display center or the host's pivot).
        var x = 0f
        var y = 0f
        var v: View? = ws
        while (v != null && v !== d) {
            x += v.left
            y += v.top
            v = v.parent as? View
        }
        val px = x + ws.pivotX
        val py = y + ws.pivotY
        // A quick switch hides the icons (the core's HomeAlpha): the blur is under the live tile
        // alone then, and the layer showed them sharp between the cards.
        val goal = if (!shown) 1f else if (DirectorDrive.quickSwitching()) 0f else 1f - 0.4f * DirectorDrive.cardsShown()
        val a = followAlpha(goal, shown)
        if (alphaShown != alphaGoal) d.postInvalidateOnAnimation()
        val surfacesChanged = surfacesChanged()
        var regions = placeRegions(d.width, s, px, py)
        if (regions.isEmpty() && sentRegions.isNotEmpty() && !shown) {
            val now = android.os.SystemClock.uptimeMillis()
            if (regionHoldSince < 0 && sentShown && lastScale == 1f && lastAlpha == 1f && s == 1f) {
                regionHoldSince = now
                windowRegionsSeen = false
            }
            if (regionHoldSince >= 0 && !windowRegionsSeen && now - regionHoldSince < REGION_HOLD_MAX_MS) {
                regions = sentRegions
                d.postInvalidateOnAnimation()
            }
        }
        if (regions.isEmpty() || shown) regionHoldSince = -1L
        val regionsChanged = !sameRegions(regions, sentRegions)
        if (!surfacesChanged && !regionsChanged && placedBase === base && placedCarrier === carrier && sentShown == shown && s == lastScale && a == lastAlpha && px == lastPx && py == lastPy) return
        val t = SurfaceControl.Transaction()
        if (surfacesChanged) if (shown) moveSurfaces(t, sc) else restoreSurfaces(t)
        if (placedBase !== base || placedCarrier !== carrier) placeUnder(t, sc, base, carrier, "")
        t.setScale(sc, s, s)
        t.setPosition(sc, px - s * px, py - s * py)
        t.setAlpha(sc, a)
        t.setVisibility(sc, shown)
        regionSurface?.takeIf { it.isValid }?.let { rs ->
            t.setAlpha(rs, a)
        }
        if (regionsChanged) {
            regionSurface?.takeIf { it.isValid }?.let { rs ->
                runCatching { setBlurRegions.invoke(t, rs, regions) }.onFailure { ctx.logError("Home layer: blur regions not set", it) }
            }
            sentRegions = regions
        }
        lastScale = s
        lastAlpha = a
        lastPx = px
        lastPy = py
        sentShown = shown
        withFrame(d, t)
    }

    /**
     * Under the surface that carries the blur, so it blurs the icons: the window, or overview's
     * live tile (the app's task, under the whole launcher window).
     */
    private fun placeUnder(t: SurfaceControl.Transaction, sc: SurfaceControl, base: SurfaceControl, carrier: SurfaceControl, how: String) {
        t.reparent(sc, base)
        if (carrier === base) t.setLayer(sc, -2) else setRelativeLayer.invoke(t, sc, carrier, -2)
        regionSurface?.takeIf { it.isValid }?.let { rs ->
            t.reparent(rs, base)
            if (carrier === base) t.setLayer(rs, -3) else setRelativeLayer.invoke(t, rs, carrier, -3)
        }
        LauncherTrace.write("H layer under ${if (carrier === base) "window" else carrier}$how")
        placedBase = base
        placedCarrier = carrier
    }

    /**
     * The blur changes carrier (`setupBlurSurface`: overview's live tile ends or begins) in [t],
     * which the depth controller applies at once or with the next frame: the layer moves in it.
     * Moved with the launcher's next frame instead, it sat a frame under the old carrier while
     * the new one blurred (the home screen's brightness flickered as recents began to leave).
     */
    fun followCarrier(t: SurfaceControl.Transaction) {
        if (!on || placedBase == null) return
        val sc = surface?.takeIf { it.isValid } ?: return
        val (base, carrier) = LauncherBlurGate.blurCarrier() ?: return
        if (placedBase === base && placedCarrier === carrier) return
        placeUnder(t, sc, base, carrier, " (with the blur)")
    }

    private val regionMatrix = android.graphics.Matrix()
    private val regionRect = android.graphics.RectF()
    private val drawnAt = java.util.IdentityHashMap<View, Long>()

    /**
     * The frosted cards' blur regions in the layer's px while it shows them: each card's matrix
     * and bounds in its owner's RenderNode, then up the views (their matrix, layout position less
     * the parent's scroll) to the child the layer draws at its own place (whose own alpha and
     * transform the layer skips, as it does for the content). Empty while hidden.
     */
    private fun placeRegions(width: Int, scale: Float, pivotX: Float, pivotY: Float): Array<FloatArray> {
        if (!shown || frost != 2) return emptyArray()
        drawnAt.clear()
        forEachDrawn(width) { v, x, y -> drawnAt[v] = (java.lang.Float.floatToRawIntBits(x).toLong() shl 32) or (java.lang.Float.floatToRawIntBits(y).toLong() and 0xffffffffL) }
        val out = ArrayList<FloatArray>()
        LucentLiveBlurLauncherHook.forEachCard { owner, local, bounds, corner, paintAlpha, radius ->
            val m = regionMatrix
            m.set(local)
            var alpha = paintAlpha / 255f
            var v: View = owner
            var at: Long? = null
            while (true) {
                at = drawnAt[v]
                if (at != null) break
                if (v.visibility != View.VISIBLE) return@forEachCard
                alpha *= v.alpha * v.transitionAlpha
                val parent = v.parent as? View ?: return@forEachCard
                if (!v.matrix.isIdentity) m.postConcat(v.matrix)
                m.postTranslate((v.left - parent.scrollX).toFloat(), (v.top - parent.scrollY).toFloat())
                v = parent
            }
            if (alpha <= 0f || radius <= 0) return@forEachCard
            m.postTranslate(java.lang.Float.intBitsToFloat((at!! ushr 32).toInt()), java.lang.Float.intBitsToFloat(at.toInt()))
            // The layer's own scale about its pivot: SurfaceFlinger places a layer's blur
            // regions in its parent's space without the layer's transform (given the layer's
            // scale, they stayed at full size while the icons shrank under a held swipe).
            m.postScale(scale, scale, pivotX, pivotY)
            regionRect.set(bounds)
            m.mapRect(regionRect)
            val c = m.mapRadius(corner)
            val layout = regionLayout
            if (layout == 0) return@forEachCard
            val r = FloatArray(layout)
            r[0] = radius.toFloat()
            r[1] = alpha.coerceIn(0f, 1f)
            r[2] = regionRect.left
            r[3] = regionRect.top
            r[4] = regionRect.right
            r[5] = regionRect.bottom
            for (i in 6 until layout) r[i] = c
            out.add(r)
        }
        drawnAt.clear()
        return out.toTypedArray()
    }

    /**
     * Floats per region `nativeSetBlurRegions` reads (`BackgroundBlurDrawable.BlurRegion.toFloatArray`):
     * 14 on Android 17 (an x and y radius per corner), 10 before; 0 if neither matches. A short
     * array is an exception inside JNI, which aborts the process: never guessed.
     */
    private val regionLayout: Int by lazy {
        runCatching {
            val c = Class.forName("com.android.internal.graphics.drawable.BackgroundBlurDrawable\$BlurRegion")
            val names = c.declaredFields.map { it.name }.toSet()
            when {
                "cornerRadiusTLY" in names && "cornerRadiusBRY" in names -> 14
                "cornerRadiusTL" in names && "cornerRadiusBR" in names -> 10
                else -> 0
            }
        }.getOrDefault(0).also { ctx.log("Home layer: blur region layout $it floats") }
    }

    private fun sameRegions(a: Array<FloatArray>, b: Array<FloatArray>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (!a[i].contentEquals(b[i])) return false
        return true
    }

    private var alphaShown = 1f
    private var alphaGoal = 1f
    private var alphaVel = 0f
    private var alphaNanos = 0L

    /**
     * The layer's alpha follows its goal (under the cards' share) on a critically damped spring
     * (response [ALPHA_RESPONSE]): the host snaps RecentsView's alpha (overview cut back from a
     * going home: the icons went 1 → 0.6 in a frame). Hidden, it is the goal at once.
     */
    private fun followAlpha(goal: Float, shown: Boolean): Float {
        val now = System.nanoTime()
        alphaGoal = goal
        if (!shown || alphaNanos == 0L) {
            alphaShown = goal
            alphaVel = 0f
        } else {
            val dt = ((now - alphaNanos) / 1e9f).coerceIn(0f, 0.05f)
            val w = (2.0 * Math.PI / ALPHA_RESPONSE).toFloat()
            val x = alphaShown - goal
            val e = kotlin.math.exp(-w * dt)
            val nx = (x + (alphaVel + w * x) * dt) * e
            alphaVel = ((alphaVel - (alphaVel + w * x) * w * dt) * e)
            alphaShown = goal + nx
            if (kotlin.math.abs(nx) < 0.002f && kotlin.math.abs(alphaVel) < 0.05f) {
                alphaShown = goal
                alphaVel = 0f
            }
        }
        alphaNanos = now
        return alphaShown
    }

    private const val ALPHA_RESPONSE = 0.15

    /**
     * Widgets with a surface of their own (Nothing's AI widget: a `SurfaceView` carrying the
     * widget process's `SurfaceControlViewHost`): the surface is a child of the launcher window's
     * bounds layer, above the window by relative z, and the RenderThread places it from the tree
     * that draws the view. While the layer draws it, that is the layer's unscaled tree, so the
     * surface stood still at full size over the scaled icons. While the layer shows the icons,
     * each such surface is a child of the layer (z 1 in it: over the icons, under the blur,
     * scaled with them), moved in the same transaction that shows the layer; handed back, it
     * returns to the bounds layer and its own relative z. A surface the view made anew meanwhile
     * (a launcher stop / start) is moved again.
     */
    private val movedSurfaces = java.util.WeakHashMap<android.view.SurfaceView, SurfaceControl>()
    private val foundSurfaceViews = ArrayList<java.lang.ref.WeakReference<android.view.SurfaceView>>()
    private var foundGen = -1

    private fun findSurfaceViews() {
        if (foundGen == drawnGen) return
        foundGen = drawnGen
        foundSurfaceViews.clear()
        val w = proxy?.width?.takeIf { it > 0 } ?: decor?.width ?: return
        forEachDrawn(w) { v, _, _ -> collectSurfaceViews(v) }
    }

    private fun collectSurfaceViews(v: View) {
        if (v is android.view.SurfaceView) {
            foundSurfaceViews.add(java.lang.ref.WeakReference(v))
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectSurfaceViews(v.getChildAt(i))
        }
    }

    private fun surfacesChanged(): Boolean {
        if (!shown) return movedSurfaces.isNotEmpty()
        findSurfaceViews()
        for (ref in foundSurfaceViews) {
            val sv = ref.get() ?: continue
            val ssc = sv.surfaceControl ?: continue
            if (ssc.isValid && movedSurfaces[sv] !== ssc) return true
        }
        return false
    }

    private fun moveSurfaces(t: SurfaceControl.Transaction, layer: SurfaceControl) {
        for (ref in foundSurfaceViews) {
            val sv = ref.get() ?: continue
            val ssc = sv.surfaceControl?.takeIf { it.isValid } ?: continue
            if (movedSurfaces[sv] === ssc) continue
            t.reparent(ssc, layer)
            t.setLayer(ssc, 1)
            movedSurfaces[sv] = ssc
            LauncherTrace.write("H layer takes surface ${sv.javaClass.simpleName}")
        }
    }

    private fun restoreSurfaces(t: SurfaceControl.Transaction) {
        for ((sv, ssc) in movedSurfaces) {
            if (!ssc.isValid || sv.surfaceControl !== ssc) continue
            val vri = runCatching { getViewRoot.invoke(sv) }.getOrNull() ?: continue
            runCatching {
                val bounds = updateBoundsLayer.invoke(vri, t) as SurfaceControl
                t.reparent(ssc, bounds)
                updateRelativeZ.invoke(sv, t)
            }.onFailure { ctx.logError("Home layer: surface not handed back", it) }
        }
        movedSurfaces.clear()
    }

    private val updateBoundsLayer by lazy {
        vriClass.getDeclaredMethod("updateAndGetBoundsLayer", SurfaceControl.Transaction::class.java).apply { isAccessible = true }
    }
    private val updateRelativeZ by lazy { updateRelativeZMethod() }

    // Runs in the launcher, where the framework lifts the hidden-API checks for the module.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private fun updateRelativeZMethod() =
        android.view.SurfaceView::class.java.getDeclaredMethod("updateRelativeZ", SurfaceControl.Transaction::class.java).apply { isAccessible = true }

    /**
     * The views the layer draws: each on-screen page's children and the hotseat's, with their
     * positions in the layer. Pages off screen are never drawn by anyone while the layer shows
     * them (the window skips their children), so their dirty flags are never cleared: only
     * what is drawn may tell the layer to redraw, or it redrew every frame.
     */
    private inline fun forEachDrawn(width: Int, action: (View, Float, Float) -> Unit) {
        val root = decor ?: return
        workspace?.let { ws ->
            val (x, y) = origin(ws, root)
            for (i in 0 until ws.childCount) {
                val page = ws.getChildAt(i) as? ViewGroup ?: continue
                val pageX = x + page.left - ws.scrollX
                if (pageX + page.width <= 0 || pageX >= width) continue
                for (j in 0 until page.childCount) {
                    val c = page.getChildAt(j)
                    action(c, pageX + c.left - page.scrollX, y + page.top - ws.scrollY + c.top - page.scrollY)
                }
            }
        }
        hotseat?.let { hs ->
            val (x, y) = origin(hs, root)
            for (j in 0 until hs.childCount) {
                val c = hs.getChildAt(j)
                if (c.visibility != View.VISIBLE && c !is ViewGroup) continue
                action(c, x + c.left - hs.scrollX, y + c.top - hs.scrollY)
            }
        }
        dots?.takeIf { it.visibility == View.VISIBLE }?.let { v ->
            val (x, y) = origin(v, root)
            action(v, x, y)
        }
    }

    /** [v]'s layout position in the window (no transforms). */
    private fun origin(v: View, root: View): Pair<Float, Float> {
        var x = v.left.toFloat()
        var y = v.top.toFloat()
        var p = v.parent as? View
        while (p != null && p !== root) {
            x += p.left - p.scrollX
            y += p.top - p.scrollY
            p = p.parent as? View
        }
        return x to y
    }

    private fun contentDirty(): Boolean {
        val w = proxy?.width?.takeIf { it > 0 } ?: decor?.width ?: return false
        forEachDrawn(w) { v, _, _ -> if (v.isDirty) return true }
        return false
    }

    /**
     * The window's next frame (the ghost gone) and the layer's (the widget shown again) are
     * applied as one transaction. Both are invalidated here, so both draw this frame.
     */
    private fun syncGhostRemoval(v: View, remove: () -> Any?): Any? {
        val window = decor?.rootSurfaceControl
        val layer = proxy?.rootSurfaceControl
        if (window == null || layer == null) return remove()
        val group = android.window.SurfaceSyncGroup("NothingKit home layer ghost")
        group.add(window, null)
        group.add(layer, null)
        try {
            return remove()
        } finally {
            // Never left unready: the window's frames would wait for it.
            runCatching {
                (v.parent as? View)?.invalidate()
                v.invalidate()
                redraw()
                decor?.invalidate()
            }.onFailure { fail(it) }
            group.markSyncReady()
            LauncherTrace.write("H ghost removed: synced frames")
        }
    }

    /** A page of the workspace or the hotseat: what the layer draws the children of. */
    private fun covers(v: View): Boolean = v === hotseat || (v.parent != null && v.parent === workspace)

    /**
     * The pages and the hotseat re-record: with their children while shown is false, without while
     * true. The dots, a view drawn itself, leave the window by their transition alpha, which
     * `View.draw` skips and the host never writes (it fades them through their own alpha).
     */
    private fun rerecord() {
        workspace?.let { ws -> for (i in 0 until ws.childCount) ws.getChildAt(i).invalidate() }
        hotseat?.invalidate()
        dots?.transitionAlpha = if (shown) 0f else 1f
    }

    /** Redraws the layer's content; [committedGen] follows once SurfaceFlinger has it. */
    private fun redraw() {
        val p = proxy ?: return
        val gen = ++drawnGen
        val vri = runCatching { getViewRoot.invoke(p) }.getOrNull()
        if (vri != null) {
            val t = SurfaceControl.Transaction()
            t.addTransactionCommittedListener(p.context.mainExecutor) {
                if (gen > committedGen) committedGen = gen
                if (wanted && !shown) decor?.invalidate()
            }
            sendOnFrame(vri, t)
        }
        p.invalidate()
    }

    /** Sends [t] merged into [view]'s window's next frame (as [HomeDim] does), else now. */
    private fun withFrame(view: View, t: SurfaceControl.Transaction) {
        val vri = runCatching { getViewRoot.invoke(view) }.getOrNull()
        if (vri == null) {
            t.apply()
            t.close()
            return
        }
        sendOnFrame(vri, t)
    }

    private fun sendOnFrame(vri: Any, t: SurfaceControl.Transaction) {
        val callback = frameCallbackCtor.newInstance(java.lang.reflect.InvocationHandler { proxy, m, args ->
            when (m.name) {
                "onFrameDraw" -> {
                    mergeWithNext.invoke(vri, t, args!!.last() as Long)
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "NothingKit home layer frame"
                else -> null
            }
        })
        registerRtFrame.invoke(vri, callback)
    }

    private val vriClass by lazy { Class.forName("android.view.ViewRootImpl") }
    private val frameCallbackClass by lazy { Class.forName("android.graphics.HardwareRenderer\$FrameDrawingCallback") }

    // The proxy class's constructor, looked up once (`newProxyInstance` looked it up per frame).
    @Suppress("DEPRECATION")
    private val frameCallbackCtor by lazy {
        java.lang.reflect.Proxy.getProxyClass(frameCallbackClass.classLoader, frameCallbackClass)
            .getConstructor(java.lang.reflect.InvocationHandler::class.java)
    }
    private val getViewRoot by lazy { View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true } }
    private val registerRtFrame by lazy { vriClass.getDeclaredMethod("registerRtFrameCallback", frameCallbackClass).apply { isAccessible = true } }
    private val mergeWithNext by lazy {
        vriClass.getDeclaredMethod("mergeWithNextTransaction", SurfaceControl.Transaction::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
    }

    /** The layer for the launcher window, its size. */
    private fun obtain(d: View): Boolean {
        val w = d.width
        val h = d.height
        if (w <= 0 || h <= 0 || !d.isAttachedToWindow) return false
        if (host != null && (token !== d.windowToken || surface?.isValid != true)) dropHost("dropped")
        host?.let {
            if (width != w || height != h) {
                it.relayout(w, h)
                width = w
                height = h
            }
            return true
        }
        val context = d.context
        val display = context.display ?: return false
        val t0 = android.os.SystemClock.uptimeNanos()
        val newHost = SurfaceControlViewHost(context, display, d.windowToken)
        val newProxy = Proxy(context)
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply { title = "NothingKit home layer" }
        runCatching {
            val f = WindowManager.LayoutParams::class.java.getField("inputFeatures")
            f.setInt(lp, f.getInt(lp) or (1 shl 1)) // INPUT_FEATURE_NO_INPUT_CHANNEL
        }
        runCatching {
            SurfaceControlViewHost::class.java.getMethod("setView", View::class.java, WindowManager.LayoutParams::class.java)
                .invoke(newHost, newProxy, lp)
        }.getOrElse { newHost.setView(newProxy, w, h) }
        val sc = newHost.surfacePackage?.surfaceControl ?: run {
            newHost.release()
            return false
        }
        val rs = runCatching {
            val b = SurfaceControl.Builder().setName("NothingKit home layer regions").setHidden(false)
            runCatching { SurfaceControl.Builder::class.java.getMethod("setEffectLayer").invoke(b) }
            b.build()
        }.onFailure { ctx.logError("Home layer: no region surface", it) }.getOrNull()
        SurfaceControl.Transaction().use { t ->
            t.setVisibility(sc, false)
            LauncherBlurGate.dimBase()?.first?.let { base ->
                t.reparent(sc, base)
                t.setLayer(sc, -2)
                rs?.let { t.reparent(it, base); t.setLayer(it, -3) }
                placedBase = base
                placedCarrier = base
            }
            t.apply()
        }
        sentShown = false
        host = newHost
        surface = sc
        regionSurface = rs
        sentRegions = emptyArray()
        proxy = newProxy
        token = d.windowToken
        width = w
        height = h
        val ms = (android.os.SystemClock.uptimeNanos() - t0) / 1e6
        ctx.log("Home layer: created ${w}x$h in ${"%.1f".format(ms)} ms")
        LauncherTrace.write("H layer created ${"%.1f".format(ms)}ms")
        return true
    }

    private fun dropHost(why: String) {
        val current = host ?: return
        ctx.log("Home layer: layer $why")
        LauncherTrace.write("H layer $why")
        surface?.takeIf { it.isValid }?.let { sc -> runCatching { SurfaceControl.Transaction().use { it.reparent(sc, null).apply() } } }
        regionSurface?.takeIf { it.isValid }?.let { rs -> runCatching { SurfaceControl.Transaction().use { it.reparent(rs, null).apply() }; rs.release() } }
        regionSurface = null
        sentRegions = emptyArray()
        runCatching { current.release() }
        host = null
        surface = null
        proxy = null
        placedBase = null
        placedCarrier = null
        drawnGen = 0
        committedGen = -1
        sentShown = false
        lastScale = Float.NaN
        lastAlpha = Float.NaN
        lastPx = Float.NaN
        lastPy = Float.NaN
    }

    private class Proxy(context: android.content.Context) : View(context) {
        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            forEachDrawn(width) { v, x, y -> draw(canvas, v, x, y) }
        }

        private fun draw(canvas: Canvas, v: View, x: Float, y: Float) {
            val count = canvas.save()
            canvas.translate(x - v.scrollX, y - v.scrollY)
            try {
                v.draw(canvas)
            } finally {
                canvas.restoreToCount(count)
            }
        }
    }
}
