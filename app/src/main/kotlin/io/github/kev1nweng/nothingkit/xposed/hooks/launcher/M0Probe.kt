package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.app.Activity
import android.graphics.Matrix
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceControl
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Device experiments for the transition director (docs/launcher-director.md, appendix B), run by
 * a digit in the trace property. They disturb what is on screen and exist to settle how the
 * director's adapters must be built; nothing here runs without the property.
 *
 * `3`: the two ways to commit a surface transaction from the launcher, following its next drawn
 * frame (`applyTransactionOnDraw`) or applying at once, in runs of each and alternating: a layer's
 * position is set to a rising number each frame and SurfaceFlinger's commit order is compared with
 * the order they were sent in.
 *
 * `A` (appendix B #11): while a window flight runs, `SurfaceTransaction.forSurface` returns the
 * host's own mock properties for leashes, so the host's per-frame writes never reach a
 * transaction; counts the swallowed calls and the matrix writes that still reach a leash. The
 * window stands still during the flight.
 *
 * `B` (#12): a drag starts with a 300 px offset that decays (critically damped, response 0.15 s),
 * post-multiplied onto the matrix the host just wrote in `TaskViewSimulator.onBuildTargetParams`;
 * while it is not zero the host's `applyScrollAndTransform` is called every frame so it keeps
 * decaying under a still finger. Logs each write.
 *
 * `D` (#18): once overview settles with a live tile, writes RecentsView's
 * `TASK_SECONDARY_TRANSLATION` and `RECENTS_SCALE_PROPERTY` from outside, each alone and then
 * followed by an `invalidate()` of RecentsView, holding every step 1.5 s, and counts the live
 * tile's surface writes (`TaskViewSimulator.onBuildTargetParams`) in the frames after each: tells
 * whether the window follows the cards without an explicit redraw.
 *
 * `H` (M6): logs every write of RecentsView's `TASK_SECONDARY_TRANSLATION` and
 * `RECENTS_SCALE_PROPERTY` (value, uptime, the writer's first caller outside the property), the
 * shift releases (`animateToProgressInternal`) and state transitions: with `N`, the stock rise.
 *
 * `E` (#5): a child layer (`nk-m0-child`, 1×1, hidden) is made under the launcher window's
 * surface at the first resume; at every stop, start and resume logs whether the window's
 * `SurfaceControl` still holds the same layer (`isSameSurface` against a copy taken at creation),
 * and whether the child is valid. `dumpsys SurfaceFlinger --list` from adb tells whether the
 * child is still in the tree.
 *
 * `F` (#6): 4 s after the first resume, with workspace and hotseat at alpha 0, a full-screen
 * effect layer with a fixed background blur radius is put under the launcher window's content
 * (child z −1: `Behind`) and above it (z max: `Layered`), with and without the page indicator.
 * Each step holds [STEP_MS]; the step starts are logged so adb can take a screenshot in each.
 *
 * `G` (#4): the icon layer prototype of plan §5.2. 4 s after the first resume, the home-screen
 * icon under (202, 1445) is drawn into a hardware buffer set on a child layer of the launcher
 * window (above its content), the real icon hidden; every state is only the layer's matrix
 * (uniform scale + translation) and the patched SurfaceFlinger genie (`setStretchEffect`, launch
 * icon mode: rows below the square repeat its last row). Steps: the real icon, the layer in its
 * place, 2/3/4× from the launcher's own icon bitmap and from the app's adaptive icon drawn at 3×,
 * a tall genie rect over a screen-ratio buffer and over a square one, and a narrowing genie. Each
 * step holds [STEP_MS] for a screenshot.
 */
internal object M0Probe {
    private lateinit var ctx: HookContext

    fun install(ctx: HookContext, flags: String) {
        this.ctx = ctx
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        if ('3' in flags) {
            var ran = false
            ctx.module.hook(launcher.getDeclaredMethod("onResume")).intercept { chain ->
                val r = chain.proceed()
                if (!ran) {
                    ran = true
                    val decor = (chain.thisObject as Activity).window.decorView
                    decor.postDelayed({ runCatching { CommitOrder(decor).start() }.onFailure { ctx.logError("TRACE m0#3", it) } }, 3000)
                }
                r
            }
        }
        if ('A' in flags) runCatching { swallowFlights(ctx) }.onFailure { ctx.logError("TRACE m0#11", it) }
        if ('B' in flags) runCatching { dragOffset(ctx) }.onFailure { ctx.logError("TRACE m0#12", it) }
        if ('D' in flags) runCatching { cardProperties(ctx) }.onFailure { ctx.logError("TRACE m0#18", it) }
        if ('H' in flags) runCatching { cardWrites(ctx) }.onFailure { ctx.logError("TRACE m0 card writes", it) }
        if ('E' in flags) runCatching { childLayer(ctx, launcher) }.onFailure { ctx.logError("TRACE m0#5", it) }
        if ('F' in flags) runCatching { blurPositions(ctx, launcher) }.onFailure { ctx.logError("TRACE m0#6", it) }
        if ('G' in flags) {
            var ran = false
            ctx.module.hook(launcher.getDeclaredMethod("onResume")).intercept { chain ->
                val r = chain.proceed()
                val a = chain.thisObject as Activity
                if (!ran) {
                    ran = true
                    a.window.decorView.postDelayed({ runCatching { IconLayer(a).start() }.onFailure { ctx.logError("TRACE m0#4", it) } }, 4000)
                }
                r
            }
        }
    }

    private fun swallowFlights(ctx: HookContext) {
        val anim = ctx.findClass("com.android.quickstep.util.RectFSpringAnim")
        val transaction = ctx.findClass("com.android.quickstep.util.SurfaceTransaction")
        val mock = ctx.findClass("com.android.quickstep.util.SurfaceTransaction\$MockProperties")
            .getDeclaredConstructor(transaction).apply { isAccessible = true }
        val names = HashSet<String>()
        // Other hooks on the animation's end do not always pass the call on, so a flight is
        // simply the 900 ms after its start here.
        var until = 0L
        var swallowed = 0
        var passed = 0
        var reached = 0
        fun flying(): Boolean {
            val now = SystemClock.uptimeMillis()
            if (now < until) return true
            if (until != 0L) {
                until = 0L
                LauncherTrace.write("m0#11 flight: swallowed $swallowed passed $passed leash matrix writes $reached")
            }
            return false
        }
        anim.declaredMethods.filter { it.name == "start" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                flying()
                swallowed = 0; passed = 0; reached = 0
                until = SystemClock.uptimeMillis() + 900
                chain.proceed()
            }
        }
        ctx.module.hook(transaction.getDeclaredMethod("forSurface", SurfaceControl::class.java)).intercept { chain ->
            if (Looper.myLooper() != Looper.getMainLooper() || !flying()) return@intercept chain.proceed()
            val name = chain.getArg(0).toString()
            if (names.add(name)) LauncherTrace.write("m0#11 surface $name")
            if ("Task=" in name) {
                swallowed++
                mock.newInstance(chain.thisObject)
            } else {
                passed++
                chain.proceed()
            }
        }
        val setMatrix = SurfaceControl.Transaction::class.java.getDeclaredMethod(
            "setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java,
        )
        ctx.module.hook(setMatrix).intercept { chain ->
            if (until != 0L && "Task=" in chain.getArg(0).toString()) reached++
            chain.proceed()
        }
    }

    private fun dragOffset(ctx: HookContext) {
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val simulator = ctx.findClass("com.android.quickstep.util.TaskViewSimulator")
        val props = ctx.findClass("com.android.quickstep.util.SurfaceTransaction\$SurfaceProperties")
        val setMatrix = props.getDeclaredMethod("setMatrix", Matrix::class.java)
        val hostMatrix = simulator.getDeclaredField("mMatrix").apply { isAccessible = true }
        val apply = handler.getDeclaredMethod("applyScrollAndTransform").apply { isAccessible = true }
        val scratch = Matrix()
        val values = FloatArray(9)
        var active: Any? = null
        var startedAt = 0L
        var writes = 0
        var forced = 0
        var inForced = false
        fun offset(): Float {
            val t = (SystemClock.uptimeNanos() - startedAt) / 1e9
            val w = 2 * Math.PI / 0.15
            return (300.0 * (1 + w * t) * Math.exp(-w * t)).toFloat()
        }
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val h = active ?: return
                if (offset() < 0.05f) {
                    LauncherTrace.write("m0#12 offset done: writes $writes forced frames $forced")
                    active = null
                    return
                }
                inForced = true
                forced++
                runCatching { apply.invoke(h) }.onFailure { LauncherTrace.write("m0#12 apply failed $it") }
                inForced = false
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        handler.declaredMethods.filter { it.name == "onGestureStarted" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                val r = chain.proceed()
                active = chain.thisObject
                startedAt = SystemClock.uptimeNanos()
                writes = 0
                forced = 0
                Choreographer.getInstance().postFrameCallback(frame)
                r
            }
        }
        handler.declaredMethods.filter { it.name == "onGestureEnded" || it.name == "onGestureCancelled" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                if (active != null) LauncherTrace.write("m0#12 released with offset ${offset()}: writes $writes forced frames $forced")
                active = null
                chain.proceed()
            }
        }
        val build = simulator.declaredMethods.first { it.name == "onBuildTargetParams" }
        ctx.module.hook(build).intercept { chain ->
            val r = chain.proceed()
            if (active != null) {
                val off = offset()
                scratch.set(hostMatrix.get(chain.thisObject) as Matrix)
                scratch.getValues(values)
                val hostY = values[Matrix.MTRANS_Y]
                scratch.postTranslate(0f, off)
                setMatrix.invoke(chain.getArg(0), scratch)
                writes++
                LauncherTrace.write("m0#12 write host y $hostY offset $off${if (inForced) " forced" else ""}")
            }
            r
        }
        runCatching { ctx.deoptimize(build) }
    }

    private fun blurPositions(ctx: HookContext, launcher: Class<*>) {
        var ran = false
        ctx.module.hook(launcher.getDeclaredMethod("onResume")).intercept { chain ->
            val r = chain.proceed()
            val a = chain.thisObject as Activity
            if (!ran) {
                ran = true
                a.window.decorView.postDelayed({ runCatching { BlurPositions(a, launcher).start() }.onFailure { ctx.logError("TRACE m0#6", it) } }, 4000)
            }
            r
        }
    }

    private class BlurPositions(private val activity: Activity, launcher: Class<*>) {
        private val root = activity.window.decorView
        private val workspace = launcher.getMethod("getWorkspace").invoke(activity) as View
        private val hotseat = launcher.getMethod("getHotseat").invoke(activity) as View
        private val indicator = runCatching {
            workspace.javaClass.getMethod("getPageIndicator").invoke(workspace) as? View
        }.getOrNull()
        private val window: SurfaceControl = View::class.java.getMethod("getViewRootImpl").invoke(root)!!.let {
            it.javaClass.getMethod("getSurfaceControl").invoke(it) as SurfaceControl
        }
        private val layer: SurfaceControl = SurfaceControl.Builder().setName("nk-m0-blur").setParent(window).setHidden(true).also { b ->
            runCatching { b.javaClass.getMethod("setEffectLayer").invoke(b) }
                .onFailure { LauncherTrace.write("m0#6 no effect layer: $it") }
        }.build()
        private val alphas = floatArrayOf(workspace.alpha, hotseat.alpha, indicator?.alpha ?: 1f)

        /** Name, z (0: blur off), indicator shown. */
        private val steps = listOf(
            Triple("reference", 0, false),
            Triple("behind", -1, false),
            Triple("layered", Int.MAX_VALUE, false),
            Triple("behind+indicator", -1, true),
            Triple("layered+indicator", Int.MAX_VALUE, true),
            Triple("behind again", -1, false),
        )

        fun start() {
            val w = root.width
            val h = root.height
            val t = SurfaceControl.Transaction().setCrop(layer, android.graphics.Rect(0, 0, w, h))
            SurfaceControl.Transaction::class.java.getMethod("setBackgroundBlurRadius", SurfaceControl::class.java, Int::class.javaPrimitiveType)
                .invoke(t, layer, RADIUS)
            t.apply()
            LauncherTrace.write("m0#6 start ${w}x$h radius $RADIUS indicator=${indicator?.javaClass?.simpleName} visible=${indicator?.visibility} alpha=${indicator?.alpha}")
            step(0)
        }

        private fun step(i: Int) {
            if (i >= steps.size) {
                workspace.alpha = alphas[0]
                hotseat.alpha = alphas[1]
                indicator?.alpha = alphas[2]
                SurfaceControl.Transaction().reparent(layer, null).apply()
                layer.release()
                LauncherTrace.write("m0#6 done")
                return
            }
            val (name, z, shown) = steps[i]
            workspace.alpha = 0f
            hotseat.alpha = 0f
            indicator?.alpha = if (shown) 1f else 0f
            // Shown with the frame that hides the icons, so both land together.
            val t = SurfaceControl.Transaction()
            if (z == 0) t.setVisibility(layer, false) else t.setLayer(layer, z).setVisibility(layer, true)
            val vri = View::class.java.getMethod("getViewRootImpl").invoke(root)!!
            vri.javaClass.getMethod("applyTransactionOnDraw", SurfaceControl.Transaction::class.java).invoke(vri, t)
            root.invalidate()
            LauncherTrace.write("m0#6 step $i $name")
            root.postDelayed({ runCatching { step(i + 1) }.onFailure { LauncherTrace.write("m0#6 step failed: $it") } }, STEP_MS)
        }
    }

    private class IconLayer(private val activity: Activity) {
        private val root = activity.window.decorView
        private val vri = View::class.java.getMethod("getViewRootImpl").invoke(root)!!
        private val window = vri.javaClass.getMethod("getSurfaceControl").invoke(vri) as SurfaceControl
        private val icon: View = find(root) ?: error("no icon under the point")
        private val bounds = android.graphics.Rect().also {
            icon.javaClass.getMethod("getIconBounds", android.graphics.Rect::class.java).invoke(icon, it)
            val at = IntArray(2)
            icon.getLocationInWindow(at)
            it.offset(at[0], at[1])
        }
        private val size = bounds.width()

        /** The visible circle's side: `ClipIconView.mStartRevealRect` is the icon scaled by 0.92. */
        private val visible = size * 0.92f
        private val screenW = root.width
        private val screenH = root.height
        private val setStretch = SurfaceControl.Transaction::class.java.getDeclaredMethod(
            "setStretchEffect", SurfaceControl::class.java, *Array(10) { Float::class.javaPrimitiveType },
        ).apply { isAccessible = true }
        private val setMatrix = SurfaceControl.Transaction::class.java.getMethod(
            "setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java,
        )
        private val layer = SurfaceControl.Builder().setName("nk-m0-icon").setParent(window).setHidden(true)
            .setFormat(android.graphics.PixelFormat.RGBA_8888).build()

        /** The launcher's own full-resolution icon (what drags and launches draw), unmasked. */
        private val full: android.graphics.drawable.Drawable = run {
            val component = activity.javaClass.getMethod("getActivityComponent").invoke(activity)
            val loader = component.javaClass.getMethod("getIconLoader").apply { isAccessible = true }.invoke(component)
            val m = loader.javaClass.declaredMethods.first { it.name == "getFullDrawable" && it.parameterCount == 5 }
            val result = m.invoke(loader, icon.tag, size, size, false, null)
            result.javaClass.getField("icon").get(result) as android.graphics.drawable.Drawable
        }
        private val adaptive = full as? android.graphics.drawable.AdaptiveIconDrawable

        /** Draws [d]'s layers unmasked into [side]² at [inset] (fraction of the side, per edge), circle-clipped if [clip]. */
        private fun render(side: Int, height: Int, inset: Float, clip: Boolean): android.graphics.Bitmap {
            val picture = android.graphics.Picture()
            val c = picture.beginRecording(side, height)
            if (clip) {
                val r = side * 0.46f
                c.clipPath(android.graphics.Path().apply { addCircle(side / 2f, side / 2f, r, android.graphics.Path.Direction.CW) })
            }
            val i = (side * inset).toInt()
            val layers = if (adaptive != null) listOfNotNull(adaptive.background, adaptive.foreground) else listOf(full)
            for (d in layers) {
                val old = android.graphics.Rect(d.bounds)
                d.setBounds(i, i, side - i, side - i)
                d.draw(c)
                d.bounds = old
            }
            picture.endRecording()
            return android.graphics.Bitmap.createBitmap(picture, side, height, android.graphics.Bitmap.Config.HARDWARE)
        }

        /** The inset that makes the unmasked layers, cut to the visible circle, match the real icon. */
        private val inset: Float by lazy {
            val picture = android.graphics.Picture()
            val c = picture.beginRecording(size, size)
            val d = icon.javaClass.getMethod("getIcon").invoke(icon) as android.graphics.drawable.Drawable
            val old = android.graphics.Rect(d.bounds)
            d.setBounds(0, 0, size, size)
            d.draw(c)
            d.bounds = old
            picture.endRecording()
            val real = android.graphics.Bitmap.createBitmap(picture, size, size, android.graphics.Bitmap.Config.HARDWARE)
                .copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            var best = 0f
            var bestErr = Double.MAX_VALUE
            var f = -0.30f
            while (f <= 0.12f) {
                val cand = render(size, size, f, true).copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                val e = error(real, cand)
                if (e < bestErr) { bestErr = e; best = f }
                f += 0.005f
            }
            LauncherTrace.write("m0#4 fit: adaptive=${adaptive != null} inset $best error ${"%.2f".format(bestErr)}/255")
            best
        }

        /** Mean channel difference inside the visible circle, 3 px in from its edge. */
        private fun error(a: android.graphics.Bitmap, b: android.graphics.Bitmap): Double {
            val r = size * 0.46f - 3f
            val cx = size / 2f
            var sum = 0L
            var n = 0
            for (y in 0 until size step 2) for (x in 0 until size step 2) {
                val dx = x - cx
                val dy = y - cx
                if (dx * dx + dy * dy > r * r) continue
                val p = a.getPixel(x, y)
                val q = b.getPixel(x, y)
                sum += Math.abs((p shr 16 and 255) - (q shr 16 and 255)) + Math.abs((p shr 8 and 255) - (q shr 8 and 255)) + Math.abs((p and 255) - (q and 255))
                n += 3
            }
            return sum.toDouble() / n
        }

        private fun find(v: View): View? {
            if (v.javaClass.name.contains("BubbleTextView") && v.isShown) {
                val at = IntArray(2)
                v.getLocationInWindow(at)
                if (202 in at[0]..at[0] + v.width && 1445 in at[1]..at[1] + v.height) return v
            }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }

        /** [rect]: the genie's rect (the visible square at its top); [q] the source resolution. */
        private class Step(val name: String, val rect: android.graphics.RectF?, val q: Int = 1, val bottomRow: Float = 1f)

        private val steps: List<Step> by lazy {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            fun square(scale: Float) = (visible * scale / 2f).let { android.graphics.RectF(cx - it, cy - it, cx + it, cy + it) }
            val w = visible * 3f
            val tall = android.graphics.RectF((screenW - w) / 2f, 300f, (screenW + w) / 2f, 300f + w * 2.1f)
            listOf(
                Step("real icon", null),
                Step("square source 1x", square(1f)),
                Step("square source 1x from 4x", square(1f), q = 4),
                Step("square source 4x from 4x", square(4f), q = 4),
                Step("genie tall", tall, q = 4),
                Step("genie narrowing", tall, q = 4, bottomRow = 0.35f),
            )
        }

        fun start() {
            LauncherTrace.write("m0#4 icon bounds $bounds full ${full.javaClass.simpleName} ${full.intrinsicWidth}px")
            inset
            safeStep(0)
        }

        private fun step(i: Int) {
            val t = SurfaceControl.Transaction()
            if (i >= steps.size) {
                icon.javaClass.getMethod("setIconVisible", Boolean::class.javaPrimitiveType).invoke(icon, true)
                t.reparent(layer, null).apply()
                layer.release()
                LauncherTrace.write("m0#4 done")
                return
            }
            val s = steps[i]
            val e = s.rect
            if (e == null) {
                t.setVisibility(layer, false)
            } else {
                // The whole icon square (bleed included), its visible square spanning the rect's width from its top.
                val side = size * s.q
                val scale = e.width() / (visible * s.q)
                val height = (side * screenH / screenW)
                t.setBuffer(layer, render(side, height, inset, false).hardwareBuffer)
                val bleed = (size - visible) / 2f * s.q * scale
                val m = Matrix()
                m.setScale(scale, scale)
                m.postTranslate(e.left - bleed, e.top - bleed)
                setMatrix.invoke(t, layer, m, FloatArray(9))
                // Rows below the visible square repeat its last row; the shader's corners make the circle.
                val clamp = ((e.width() - 1f) / e.height()).coerceIn(0f, 1f)
                val radius = (e.width() / 2f).toInt().coerceAtMost(4000)
                setStretch.invoke(t, layer, 1f, s.bottomRow, 10f, 10f, -(2000f + clamp), 1f, e.left, e.top, e.right + 4096f * radius, e.bottom)
                t.setLayer(layer, Int.MAX_VALUE).setVisibility(layer, true)
            }
            icon.javaClass.getMethod("setIconVisible", Boolean::class.javaPrimitiveType).invoke(icon, e == null)
            vri.javaClass.getMethod("applyTransactionOnDraw", SurfaceControl.Transaction::class.java).invoke(vri, t)
            root.invalidate()
            LauncherTrace.write("m0#4 step $i ${s.name}")
            root.postDelayed({ safeStep(i + 1) }, STEP_MS)
        }

        private fun safeStep(i: Int) = runCatching { step(i) }.onFailure {
            LauncherTrace.write("m0#4 step $i failed: $it")
            runCatching { icon.javaClass.getMethod("setIconVisible", Boolean::class.javaPrimitiveType).invoke(icon, true) }
            runCatching { SurfaceControl.Transaction().reparent(layer, null).apply(); layer.release() }
        }
    }

    private fun childLayer(ctx: HookContext, launcher: Class<*>) {
        var child: SurfaceControl? = null
        var copy: SurfaceControl? = null
        var made = 0
        val sameSurface = SurfaceControl::class.java.getMethod("isSameSurface", SurfaceControl::class.java)
        val copyCtor = SurfaceControl::class.java.getConstructor(SurfaceControl::class.java, String::class.java)
        fun windowSurface(a: Activity): SurfaceControl? {
            val vri = View::class.java.getMethod("getViewRootImpl").invoke(a.window.decorView) ?: return null
            return vri.javaClass.getMethod("getSurfaceControl").invoke(vri) as SurfaceControl
        }
        fun check(a: Activity, at: String) {
            val sc = windowSurface(a)
            val same = if (sc != null && copy != null) sameSurface.invoke(sc, copy) as Boolean else null
            LauncherTrace.write(
                "m0#5 $at window valid=${sc?.isValid} same=$same name=${sc?.toString()?.take(80)} child valid=${child?.isValid} made=$made",
            )
            if (sc != null && sc.isValid && (child == null || same == false)) {
                // First time, or the window's layer was replaced: a new child under the new layer.
                child?.let { SurfaceControl.Transaction().reparent(it, null).apply(); it.release() }
                made++
                child = SurfaceControl.Builder().setName("nk-m0-child-$made").setParent(sc).setBufferSize(1, 1).setHidden(true).build()
                // A kept copy holds the old window layer alive in SurfaceFlinger: release it.
                copy?.release()
                copy = copyCtor.newInstance(sc, "nk-m0")
                LauncherTrace.write("m0#5 made child $made")
            }
        }
        for (name in listOf("onResume", "onStart", "onStop")) {
            ctx.module.hook(launcher.getDeclaredMethod(name)).intercept { chain ->
                val r = chain.proceed()
                val a = chain.thisObject as Activity
                runCatching { check(a, name) }.onFailure { LauncherTrace.write("m0#5 $name failed $it") }
                if (name != "onStop") a.window.decorView.post { runCatching { check(a, "$name+post") } }
                r
            }
        }
    }

    private fun cardWrites(ctx: HookContext) {
        val recents = ctx.findClass("com.android.quickstep.views.RecentsView")
        for ((tag, name) in listOf("T" to "TASK_SECONDARY_TRANSLATION", "S" to "RECENTS_SCALE_PROPERTY")) {
            val property = recents.getField(name).get(null) ?: continue
            val set = property.javaClass.declaredMethods.first { it.name == "setValue" && it.parameterTypes.size == 2 && it.parameterTypes[1] == Float::class.javaPrimitiveType }
            ctx.module.hook(set).intercept { chain ->
                val caller = Thread.currentThread().stackTrace.asSequence().drop(3)
                    .map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                    .firstOrNull { !it.startsWith("RecentsView") && !it.contains("Hook") && !it.contains("Chain") && !it.contains("LSP") && !it.startsWith("M0Probe") && !it.startsWith("Method") }
                LauncherTrace.write("H $tag ${chain.getArg(1)} at ${SystemClock.uptimeMillis()} by $caller")
                chain.proceed()
            }
        }
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        handler.declaredMethods.filter { it.name == "animateToProgressInternal" && it.parameterCount == 6 }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                LauncherTrace.write("H shift ${chain.getArg(0)} -> ${chain.getArg(1)} ${chain.getArg(2)}ms ${chain.getArg(3)?.javaClass?.simpleName} ${chain.getArg(4)} at ${SystemClock.uptimeMillis()}")
                chain.proceed()
            }
        }
        val manager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
        val base = ctx.findClass("com.android.launcher3.statemanager.BaseState")
        for (n in listOf("onStateTransitionStart", "onStateTransitionEnd")) {
            ctx.module.hook(manager.getDeclaredMethod(n, base)).intercept { chain ->
                LauncherTrace.write("H $n ${chain.getArg(0)} at ${SystemClock.uptimeMillis()}")
                chain.proceed()
            }
        }
    }

    private fun cardProperties(ctx: HookContext) {
        val manager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
        val container = manager.getDeclaredField("mContainer").apply { isAccessible = true }
        val launcherClass = ctx.findClass("com.android.launcher3.Launcher")
        val recents = ctx.findClass("com.android.quickstep.views.RecentsView")
        val translation = recents.getField("TASK_SECONDARY_TRANSLATION").get(null) as android.util.FloatProperty<Any>
        val scale = recents.getField("RECENTS_SCALE_PROPERTY").get(null) as android.util.FloatProperty<Any>
        val liveTile = recents.getMethod("getEnableDrawingLiveTile")
        val simulator = ctx.findClass("com.android.quickstep.util.TaskViewSimulator")
        val build = simulator.declaredMethods.first { it.name == "onBuildTargetParams" }
        var writes = 0
        var lastY = Float.NaN
        val values = FloatArray(9)
        val hostMatrix = simulator.getDeclaredField("mMatrix").apply { isAccessible = true }
        ctx.module.hook(build).intercept { chain ->
            val r = chain.proceed()
            writes++
            (hostMatrix.get(chain.thisObject) as Matrix).getValues(values)
            lastY = values[Matrix.MTRANS_Y]
            r
        }
        runCatching { ctx.deoptimize(build) }
        var running = false
        ctx.module.hook(manager.getDeclaredMethod("onStateTransitionEnd", ctx.findClass("com.android.launcher3.statemanager.BaseState"))).intercept { chain ->
            val r = chain.proceed()
            val launcher = container.get(chain.thisObject)
            if (!running && launcherClass.isInstance(launcher) && chain.getArg(0).javaClass.simpleName.contains("Overview")) {
                val rv = launcherClass.getMethod("getOverviewPanel").invoke(launcher) as View
                running = true
                val scale0 = scale.get(rv) as Float
                val steps = listOf<Pair<String, () -> Unit>>(
                    "baseline" to {},
                    "translation -150" to { translation.setValue(rv, -150f) },
                    "invalidate" to { rv.invalidate() },
                    "translation 0" to { translation.setValue(rv, 0f) },
                    "invalidate" to { rv.invalidate() },
                    "scale ${scale0 * 0.85f}" to { scale.setValue(rv, scale0 * 0.85f) },
                    "invalidate" to { rv.invalidate() },
                    "scale $scale0" to { scale.setValue(rv, scale0) },
                    "invalidate" to { rv.invalidate() },
                )
                fun run(i: Int) {
                    if (i >= steps.size) {
                        running = false
                        LauncherTrace.write("m0#18 done")
                        return
                    }
                    writes = 0
                    val y0 = lastY
                    steps[i].second()
                    LauncherTrace.write("m0#18 step ${steps[i].first} at ${SystemClock.uptimeMillis()} liveTile=${liveTile.invoke(rv)}")
                    rv.postDelayed({
                        LauncherTrace.write("m0#18 after ${steps[i].first}: live tile writes $writes, y $y0 -> $lastY")
                        rv.postDelayed({ run(i + 1) }, 1450)
                    }, 50)
                }
                rv.postDelayed({ run(0) }, 800)
            }
            r
        }
    }

    private class CommitOrder(private val root: View) : Choreographer.FrameCallback {
        private val vri: Any = View::class.java.getMethod("getViewRootImpl").invoke(root)!!
        private val onDraw = vri.javaClass.getMethod("applyTransactionOnDraw", SurfaceControl.Transaction::class.java)
        private val layer: SurfaceControl = SurfaceControl.Builder()
            .setName("nk-m0-commit")
            .setParent(vri.javaClass.getMethod("getSurfaceControl").invoke(vri) as SurfaceControl)
            .setBufferSize(1, 1)
            .build()

        private val sentAt = LongArray(FRAMES)
        private val committedAt = LongArray(FRAMES)
        private val order = IntArray(FRAMES)
        private var committed = 0
        private var seq = 0

        fun start() {
            LauncherTrace.write("m0#3 start")
            Choreographer.getInstance().postFrameCallback(this)
        }

        /** 0: follows the drawn frame, 1: applied at once. */
        private fun mode(i: Int) = when {
            i < RUN -> 0
            i < 2 * RUN -> 1
            else -> i and 1
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (seq >= FRAMES) {
                root.postDelayed({ report() }, 500)
                return
            }
            val i = seq++
            val t = SurfaceControl.Transaction().setPosition(layer, i.toFloat(), 0f)
            t.addTransactionCommittedListener(root.context.mainExecutor) {
                committedAt[i] = SystemClock.uptimeMillis()
                if (committed < FRAMES) order[committed++] = i
            }
            sentAt[i] = SystemClock.uptimeMillis()
            if (mode(i) == 0) {
                onDraw.invoke(vri, t)
                root.invalidate()
            } else {
                t.apply()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }

        private fun report() {
            for ((name, from, to) in listOf(Triple("onDraw", 0, RUN), Triple("apply", RUN, 2 * RUN), Triple("mixed", 2 * RUN, FRAMES))) {
                val seen = (0 until committed).map { order[it] }.filter { it in from until to }
                var inversions = 0
                var high = -1
                for (s in seen) if (s < high) inversions++ else high = s
                val lag = (from until to).filter { committedAt[it] > 0 }.map { committedAt[it] - sentAt[it] }
                val byMode = (from until to).filter { committedAt[it] > 0 }.groupBy { mode(it) }
                    .map { (m, l) -> "mode$m avg ${l.map { committedAt[it] - sentAt[it] }.average().toInt()}ms" }
                LauncherTrace.write(
                    "m0#3 $name: sent ${to - from} committed ${seen.size} out-of-order $inversions " +
                        "lag avg ${lag.average().toInt()}ms max ${lag.maxOrNull()}ms $byMode",
                )
            }
            SurfaceControl.Transaction().reparent(layer, null).apply()
            layer.release()
        }
    }

    private const val RUN = 90
    private const val RADIUS = 60
    private const val STEP_MS = 4000L
    private const val FRAMES = 360
}
