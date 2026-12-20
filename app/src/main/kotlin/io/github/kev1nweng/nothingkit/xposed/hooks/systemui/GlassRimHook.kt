package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim
import java.lang.reflect.Proxy

/**
 * Turns on [GlassRim] in SystemUI and the launcher. Most rims are drawn by the hooks that own each
 * blurred element (`NotificationCardBlurHook`, `VolumeDialogBlurHook`, `util/LucentBlur`), so an
 * element gets one only while its own blur feature is on too.
 *
 * AOSP QS tiles (with the AOSP quick settings feature) get theirs here: `TileKt.TileExpandable`
 * takes the tile's animated shape and its outer modifier, which gets a `drawWithContent` drawing
 * the rim along that shape's outline after the tile. Nothing's brightness slider
 * (`NTBrightnessCapsule`, QS and QQS) gets one around its capsule, centered in the composable,
 * and the bouncer's PIN pad buttons one along their animated rounded rect.
 */
object GlassRimHook : Hook {
    override val feature = Features.GLASS_RIM

    private const val TILE_KT = "com.android.systemui.qs.panels.ui.compose.infinitegrid.TileKt"

    override fun install(ctx: HookContext) {
        GlassRim.enabled = true
        if (ctx.packageName == Packages.SYSTEM_UI) {
            runCatching { hookTiles(ctx) }.onFailure { ctx.logError("Glass rim: QS tiles get none", it) }
            runCatching { hookBrightness(ctx) }.onFailure { ctx.logError("Glass rim: brightness slider gets none", it) }
            runCatching { hookNotificationScrim(ctx) }.onFailure { ctx.logError("Glass rim: notification scrim gets none", it) }
            runCatching { hookPinPad(ctx) }.onFailure { ctx.logError("Glass rim: PIN pad gets none", it) }
        }
        ctx.log("Glass rim on")
    }

    /** Draws a rim along a Compose `Shape`'s outline in a `DrawScope` (reflectively, target classloader). */
    private class OutlineRim(private val ctx: HookContext) {
        private val drawScope = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawScope")
        private val getSize = drawScope.getMethod("getSize-NH-jbRc")
        private val getLayoutDirection = drawScope.getMethod("getLayoutDirection")
        private val getDrawContext = drawScope.getMethod("getDrawContext")
        private val getCanvas = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawContext").getMethod("getCanvas")
        private val nativeCanvas = ctx.findClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt")
            .getMethod("getNativeCanvas", ctx.findClass("androidx.compose.ui.graphics.Canvas"))
        private val densityClass = ctx.findClass("androidx.compose.ui.unit.Density")
        private val getDensity = densityClass.getMethod("getDensity")
        private val createOutline = ctx.findClass("androidx.compose.ui.graphics.Shape").getMethod(
            "createOutline-Pq9zytI", Long::class.javaPrimitiveType, ctx.findClass("androidx.compose.ui.unit.LayoutDirection"), densityClass,
        )
        private val rounded = ctx.findClass("androidx.compose.ui.graphics.Outline\$Rounded")
        private val getRoundRect = rounded.getMethod("getRoundRect")
        private val roundRect = ctx.findClass("androidx.compose.ui.geometry.RoundRect")
        private val edges = listOf("getLeft", "getTop", "getRight", "getBottom").map { roundRect.getMethod(it) }
        // Path.addRoundRect order: top-left, top-right, bottom-right, bottom-left.
        private val corners = listOf("getTopLeftCornerRadius", "getTopRightCornerRadius", "getBottomRightCornerRadius", "getBottomLeftCornerRadius")
            .map { name -> roundRect.declaredMethods.single { it.name.startsWith(name) && it.parameterCount == 0 } }
        private val radii = FloatArray(8)

        /**
         * [openBottom]: a square bottom edge is pushed past the bounds (clipped by the element's own
         * layer), for panels that run off the screen or are revealed from the top, and the sides fade
         * out down to [screenBottom] (local px), or the bounds' bottom.
         */
        fun draw(scope: Any, shape: Any?, openBottom: Boolean = false, screenBottom: Float = Float.MAX_VALUE) {
            val size = getSize.invoke(scope) as Long
            val w = java.lang.Float.intBitsToFloat((size ushr 32).toInt())
            val h = java.lang.Float.intBitsToFloat(size.toInt())
            val canvas = nativeCanvas.invoke(null, getCanvas.invoke(getDrawContext.invoke(scope))) as android.graphics.Canvas
            val density = getDensity.invoke(scope) as Float
            val dark = GlassRim.isDarkSystem()
            val outline = shape?.let { createOutline.invoke(it, size, getLayoutDirection.invoke(scope), scope) }
            var l = 0f
            var t = 0f
            var r = w
            var b = h
            if (outline != null && rounded.isInstance(outline)) {
                val rr = getRoundRect.invoke(outline)
                for (i in 0 until 4) {
                    // CornerRadius packs x in the high 32 bits, y in the low.
                    val packed = corners[i].invoke(rr) as Long
                    radii[2 * i] = java.lang.Float.intBitsToFloat((packed ushr 32).toInt())
                    radii[2 * i + 1] = java.lang.Float.intBitsToFloat(packed.toInt())
                }
                l = edges[0].invoke(rr) as Float
                t = edges[1].invoke(rr) as Float
                r = edges[2].invoke(rr) as Float
                b = edges[3].invoke(rr) as Float
            } else {
                radii.fill(0f)
            }
            if (!openBottom) {
                GlassRim.draw(canvas, density, dark, l, t, r, b, radii)
                return
            }
            // Open bottom: the sides fade out from below the top corners to the visible bottom, so
            // the screen's rounded corners don't cut the rim off.
            val visibleBottom = minOf(b, h, screenBottom)
            val fadeStart = t + maxOf(radii[1], radii[3])
            if (visibleBottom - fadeStart < 1f) return
            val saved = canvas.saveLayer(l - density, t - density, r + density, visibleBottom, null)
            val squareBottom = radii[4] == 0f && radii[6] == 0f
            GlassRim.draw(canvas, density, dark, l, t, r, if (squareBottom) maxOf(b, h) + 8 * density else b, radii)
            fadePaint.shader = android.graphics.LinearGradient(
                0f, fadeStart, 0f, visibleBottom,
                intArrayOf(android.graphics.Color.BLACK, 0x66000000, 0),
                floatArrayOf(0f, 0.45f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
            canvas.drawRect(l - density, t - density, r + density, visibleBottom, fadePaint)
            canvas.restoreToCount(saved)
        }

        private val fadePaint = android.graphics.Paint().apply {
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        }
    }

    /** A `Function1` proxy for `drawWithContent` that draws the content, then [draw] (failures logged once). */
    private fun rimLambda(ctx: HookContext, name: String, draw: (scope: Any) -> Unit): Any {
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val drawContent = ctx.findClass("androidx.compose.ui.graphics.drawscope.ContentDrawScope").getMethod("drawContent")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        var failed = false
        return Proxy.newProxyInstance(ctx.classLoader, arrayOf(function1)) { p, m, args ->
            when (m.name) {
                "equals" -> p === args?.get(0)
                "hashCode" -> System.identityHashCode(p)
                "toString" -> "NothingKit.$name"
                else -> {
                    val scope = args!![0]!!
                    drawContent.invoke(scope)
                    runCatching { draw(scope) }.onFailure {
                        if (!failed) ctx.logError("Glass rim ($name) failed", it)
                        failed = true
                    }
                    unit
                }
            }
        }
    }

    private fun drawWithContent(ctx: HookContext) = ctx.findClass("androidx.compose.ui.draw.DrawModifierKt").getMethod(
        "drawWithContent", ctx.findClass("androidx.compose.ui.Modifier"), ctx.findClass("kotlin.jvm.functions.Function1"),
    )

    private fun hookTiles(ctx: HookContext) {
        val tileKt = ctx.findClassOrNull(TILE_KT) ?: return ctx.log("Glass rim: no AOSP QS tiles")
        val expandable = tileKt.declaredMethods.single { it.name == "TileExpandable" && it.parameterCount == 10 }
        val drawWithContent = drawWithContent(ctx)
        val rim = OutlineRim(ctx)

        val companion = ctx.findClass("androidx.compose.ui.Modifier").getField("Companion").get(null)
        // Nothing's slider tiles in AOSP's grid are drawn (and shaped) by AospQuickSettingsHook.
        AospQuickSettingsHook.shapeRim = { shape ->
            drawWithContent.invoke(null, companion, rimLambda(ctx, "QsSliderRim") { scope -> rim.draw(scope, shape) })!!
        }

        // (expandable, color, shape, squishiness, haptics, modifier, content, composer, changed, default)
        ctx.module.hook(expandable).intercept { chain ->
            val shape = chain.getArg(2) ?: return@intercept chain.proceed()
            val lambda = rimLambda(ctx, "QsTileRim") { scope -> rim.draw(scope, shape) }
            val args = chain.args.toTypedArray()
            args[5] = drawWithContent.invoke(null, args[5], lambda)
            chain.proceed(args)
        }
        ctx.log("Glass rim on QS tiles")
    }

    /**
     * The shade's notification scrim (the panel below QQS): `NotificationsKt`'s
     * `NestedScrollingNotificationPanel` composes it in one of its lambdas (`$lambda$108` on 2609,
     * `$lambda$137` on 2611; found by its parameters, the names change with each build) as a `Box` with a
     * `graphicsLayer` (rounded `shape`, clip; Nothing wraps it in `NtRevealClipShape` while it is
     * revealed), an alpha layer and the scrim color (first argument: whether a background is drawn).
     * That `Box` gets the rim along the layer's shape; the shape lambda's last write is kept.
     * A restart of the `Box` re-passes its modifier, but only calls from the lambda append.
     */
    private fun hookNotificationScrim(ctx: HookContext) {
        val kt = ctx.findClassOrNull("com.android.systemui.notifications.ui.composable.NotificationsKt")
            ?: return ctx.log("Glass rim: no notification scrim")
        val contentScope = ctx.findClass("com.android.compose.animation.scene.ContentScope")
        val layerScope = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope")
        val panel = Regex("NestedScrollingNotificationPanel_[\\w-]+\\\$lambda\\\$\\d+")
        // The panel's content lambda: (drawBackground: Boolean, viewModel, key, …, contentScope, …).
        val content = kt.declaredMethods.filter { m ->
            val p = m.parameterTypes
            panel.matches(m.name) && p.size > 8 && p[0] == Boolean::class.javaPrimitiveType &&
                p[1].name.endsWith(".NotificationsPlaceholderViewModel") && contentScope in p
        }.singleOrNull() ?: return ctx.logError("Glass rim: notification scrim's panel lambda not found")
        // Its graphicsLayer block that sets the rounded shape: (…, contentScope, …, GraphicsLayerScope).
        val shapeLambda = kt.declaredMethods.filter { m ->
            val p = m.parameterTypes
            m.name.startsWith(content.name + "\$lambda\$") && p.isNotEmpty() && p.last() == layerScope && contentScope in p
        }.singleOrNull() ?: return ctx.logError("Glass rim: notification scrim's shape lambda not found")
        val contentSceneArg = content.parameterTypes.indexOf(contentScope)
        val shapeSceneArg = shapeLambda.parameterTypes.indexOf(contentScope)
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val composer = ctx.findClass("androidx.compose.runtime.Composer")
        val box = ctx.findClass("androidx.compose.foundation.layout.BoxKt")
            .getMethod("Box", modifierClass, composer, Int::class.javaPrimitiveType)
        val then = modifierClass.getMethod("then", modifierClass)
        val getShape = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope").getMethod("getShape")
        val drawWithContent = drawWithContent(ctx)
        val rim = OutlineRim(ctx)
        // Each scene's panel (shade, lockscreen, …) has its own shape, keyed by its ContentScope. It
        // is snapshot state: the layer block animates the corner radius without redrawing content,
        // so the rim reads it and redraws whenever it changes.
        val snapshotState = ctx.findClass("androidx.compose.runtime.SnapshotStateKt")
        val policy = snapshotState.getMethod("structuralEqualityPolicy").invoke(null)
        val mutableStateOf = snapshotState.getMethod("mutableStateOf", Any::class.java, ctx.findClass("androidx.compose.runtime.SnapshotMutationPolicy"))
        val mutableState = ctx.findClass("androidx.compose.runtime.MutableState")
        val getValue = mutableState.getMethod("getValue")
        val setValue = mutableState.getMethod("setValue", Any::class.java)
        val shapes = java.util.WeakHashMap<Any, Any>()
        fun stateOf(scene: Any) = shapes.getOrPut(scene) { mutableStateOf.invoke(null, null, policy) }
        val companion = modifierClass.getField("Companion").get(null)
        val pending = ThreadLocal<Any?>()

        // (f2, f3, contentScope, z2, viewModel, f, state, state2, GraphicsLayerScope)
        ctx.module.hook(shapeLambda).intercept { chain ->
            val result = chain.proceed()
            runCatching { setValue.invoke(stateOf(chain.getArg(shapeSceneArg)!!), getShape.invoke(chain.args.last())) }
            result
        }
        // The scrim's top in the window (its onPlaced reports it to the view model), so the side
        // fade ends at the screen's bottom: the scrim runs far below it.
        val tops = java.util.WeakHashMap<Any, Any>()
        fun topOf(viewModel: Any) = tops.getOrPut(viewModel) { mutableStateOf.invoke(null, null, policy) }
        runCatching {
            val vmClass = ctx.findClass("com.android.systemui.statusbar.notification.stack.ui.viewmodel.NotificationsPlaceholderViewModel")
            val changed = vmClass.declaredMethods.single { it.name == "onScrimBoundsChanged" }
            val getTop = changed.parameterTypes[0].getMethod("getTop")
            ctx.module.hook(changed).intercept { chain ->
                val bounds = chain.getArg(0)
                runCatching { setValue.invoke(topOf(chain.thisObject!!), bounds?.let { getTop.invoke(it) }) }
                chain.proceed()
            }
        }.onFailure { ctx.logError("Glass rim: notification scrim position unknown, its sides fade to its own bottom", it) }
        val screenHeight = android.content.res.Resources.getSystem().displayMetrics.heightPixels.toFloat()

        // (drawBackground, viewModel, key, f, state, f2, f3, contentScope, …)
        ctx.module.hook(content).intercept { chain ->
            if (chain.getArg(0) != true) return@intercept chain.proceed()
            val scene = chain.getArg(contentSceneArg) ?: return@intercept chain.proceed()
            val viewModel = chain.getArg(1) ?: return@intercept chain.proceed()
            val shape = stateOf(scene)
            val top = topOf(viewModel)
            pending.set(drawWithContent.invoke(null, companion, rimLambda(ctx, "NotificationScrimRim") { scope ->
                val y = getValue.invoke(top) as Float?
                rim.draw(scope, getValue.invoke(shape), openBottom = true, screenBottom = y?.let { screenHeight - it } ?: Float.MAX_VALUE)
            }))
            try { chain.proceed() } finally { pending.set(null) }
        }
        ctx.module.hook(box).intercept { chain ->
            val ours = pending.get() ?: return@intercept chain.proceed()
            pending.set(null)
            val args = chain.args.toTypedArray()
            args[0] = then.invoke(args[0], ours)
            chain.proceed(args)
        }
        ctx.log("Glass rim on the notification scrim")
    }

    /**
     * The bouncer's PIN pad: each button (digits, backspace, enter) is `PinBouncerKt.PinPadButton`,
     * whose `drawBehind` lambda `(color: State<Color>, cornerFraction: State<Float>, DrawScope)` fills
     * a rounded rect with the button's animated color and a corner radius of fraction × height (a
     * circle at rest, a rounded square while pressed). The rim follows it, faded only by a fill below
     * 10% alpha (transparent fills get none: Nothing's own digits without `BOUNCER_PIN_PAD_STYLE`). Found by its
     * parameters: the lambda's numbers change with each build.
     */
    private fun hookPinPad(ctx: HookContext) {
        val kt = ctx.findClassOrNull("com.android.systemui.bouncer.ui.composable.PinBouncerKt")
            ?: return ctx.log("Glass rim: no PIN pad")
        val state = ctx.findClass("androidx.compose.runtime.State")
        val drawScope = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawScope")
        val fill = kt.declaredMethods.filter {
            it.name.startsWith("PinPadButton") && it.name.contains("\$lambda\$") &&
                it.parameterTypes.contentEquals(arrayOf(state, state, drawScope))
        }.singleOrNull() ?: return ctx.logError("Glass rim: PIN pad button's background lambda not found")
        val getValue = state.getMethod("getValue")
        val color = ctx.findClass("androidx.compose.ui.graphics.Color")
        val unbox = color.getMethod("unbox-impl")
        val alphaOf = color.getMethod("getAlpha-impl", Long::class.javaPrimitiveType)
        val getSize = drawScope.getMethod("getSize-NH-jbRc")
        val getDrawContext = drawScope.getMethod("getDrawContext")
        val getCanvas = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawContext").getMethod("getCanvas")
        val nativeCanvas = ctx.findClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt")
            .getMethod("getNativeCanvas", ctx.findClass("androidx.compose.ui.graphics.Canvas"))
        val getDensity = ctx.findClass("androidx.compose.ui.unit.Density").getMethod("getDensity")
        val radii = FloatArray(8)
        var failed = false
        ctx.module.hook(fill).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                // Glass fills are faint (`BouncerPinPadStyleHook`'s digits: white at 15%): the rim is
                // full from 10% and only fades with a button fading out to transparent.
                val alpha = ((alphaOf.invoke(null, unbox.invoke(getValue.invoke(chain.getArg(0)))) as Float) / 0.1f).coerceAtMost(1f)
                if (alpha <= 0f) return@runCatching
                val scope = chain.getArg(2)!!
                val size = getSize.invoke(scope) as Long
                val w = java.lang.Float.intBitsToFloat((size ushr 32).toInt())
                val h = java.lang.Float.intBitsToFloat(size.toInt())
                radii.fill(((getValue.invoke(chain.getArg(1)) as Float) * h).coerceAtMost(minOf(w, h) / 2f))
                val canvas = nativeCanvas.invoke(null, getCanvas.invoke(getDrawContext.invoke(scope))) as android.graphics.Canvas
                GlassRim.draw(canvas, getDensity.invoke(scope) as Float, GlassRim.isDarkSystem(), 0f, 0f, w, h, radii, alpha)
            }.onFailure {
                if (!failed) ctx.logError("Glass rim on the PIN pad failed", it)
                failed = true
            }
            result
        }
        ctx.log("Glass rim on the PIN pad")
    }

    /**
     * `NTBrightnessCapsule`'s outer modifier (parameter 9) gets a `drawWithContent` drawing the rim
     * around the capsule: Nothing's `nt_brightness_capsule_height`, vertically centered, full width.
     */
    private fun hookBrightness(ctx: HookContext) {
        val capsuleKt = ctx.findClassOrNull("com.nothing.systemui.brightness.ui.compose.NTBrightnessCapsuleKt")
            ?: return ctx.log("Glass rim: no Nothing brightness slider")
        val capsule = capsuleKt.declaredMethods.single { it.name == "NTBrightnessCapsule" && it.parameterCount == 18 }
        val cl = ctx.classLoader
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val then = modifierClass.getMethod("then", modifierClass)
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val drawWithContent = ctx.findClass("androidx.compose.ui.draw.DrawModifierKt")
            .getMethod("drawWithContent", modifierClass, function1)
        val drawContent = ctx.findClass("androidx.compose.ui.graphics.drawscope.ContentDrawScope").getMethod("drawContent")
        val drawScope = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawScope")
        val getSize = drawScope.getMethod("getSize-NH-jbRc")
        val getDrawContext = drawScope.getMethod("getDrawContext")
        val getCanvas = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawContext").getMethod("getCanvas")
        val nativeCanvas = ctx.findClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt")
            .getMethod("getNativeCanvas", ctx.findClass("androidx.compose.ui.graphics.Canvas"))
        val getDensity = ctx.findClass("androidx.compose.ui.unit.Density").getMethod("getDensity")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        fun hostDimen(name: String): Float? = io.github.kev1nweng.nothingkit.xposed.util.HostResources.resources()?.let { res ->
            @Suppress("DiscouragedApi")
            val id = res.getIdentifier(name, "dimen", Packages.SYSTEM_UI)
            if (id != 0) res.getDimension(id) else null
        }
        val capsuleHeight by lazy { hostDimen("nt_brightness_capsule_height") }
        val capsuleCorner by lazy { hostDimen("nt_brightness_capsule_corner") }
        val radii = FloatArray(8)
        var failed = false
        val rim = Proxy.newProxyInstance(cl, arrayOf(function1)) { p, m, args ->
            when (m.name) {
                "equals" -> p === args?.get(0)
                "hashCode" -> System.identityHashCode(p)
                "toString" -> "NothingKit.BrightnessRim"
                else -> {
                    val scope = args!![0]!!
                    drawContent.invoke(scope)
                    runCatching {
                        val size = getSize.invoke(scope) as Long
                        val w = java.lang.Float.intBitsToFloat((size ushr 32).toInt())
                        val h = java.lang.Float.intBitsToFloat(size.toInt())
                        val ch = (capsuleHeight ?: h).coerceAtMost(h)
                        val top = (h - ch) / 2f
                        radii.fill(capsuleCorner ?: (ch / 2f))
                        val canvas = nativeCanvas.invoke(null, getCanvas.invoke(getDrawContext.invoke(scope))) as android.graphics.Canvas
                        GlassRim.draw(canvas, getDensity.invoke(scope) as Float, GlassRim.isDarkSystem(), 0f, top, w, top + ch, radii)
                    }.onFailure {
                        if (!failed) ctx.logError("Glass rim on the brightness slider failed", it)
                        failed = true
                    }
                    unit
                }
            }
        }
        val ours = drawWithContent.invoke(null, modifierCompanion, rim)
        val combined = ctx.findClass("androidx.compose.ui.CombinedModifier")
        val inner = combined.getDeclaredField("inner").apply { isAccessible = true }
        // (level, range, auto, …, modifier = 9, …, composer = 14, changed, changed1, default = 17)
        ctx.module.hook(capsule).intercept { chain ->
            val args = chain.args.toTypedArray()
            val mask = args[17] as Int
            val m = args[9]
            // A restart of the capsule's own scope re-passes the modifier it got, rim included:
            // appending again stacked rims until they read as solid white and black lines.
            if (m === ours || (m != null && mask and (1 shl 9) == 0 && combined.isInstance(m) && inner.get(m) === ours)) {
                return@intercept chain.proceed()
            }
            args[9] = if (m == null || mask and (1 shl 9) != 0) ours else then.invoke(m, ours)
            args[17] = mask and (1 shl 9).inv()
            chain.proceed(args)
        }
        ctx.log("Glass rim on the brightness slider")
    }
}
