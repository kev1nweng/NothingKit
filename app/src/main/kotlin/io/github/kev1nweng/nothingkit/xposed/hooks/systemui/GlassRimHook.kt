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
 * (`NTBrightnessCapsule`, QS and QQS) gets one around its capsule, centered in the composable.
 */
object GlassRimHook : Hook {
    override val feature = Features.GLASS_RIM

    private const val TILE_KT = "com.android.systemui.qs.panels.ui.compose.infinitegrid.TileKt"

    override fun install(ctx: HookContext) {
        GlassRim.enabled = true
        if (ctx.packageName == Packages.SYSTEM_UI) {
            runCatching { hookTiles(ctx) }.onFailure { ctx.logError("Glass rim: QS tiles get none", it) }
            runCatching { hookBrightness(ctx) }.onFailure { ctx.logError("Glass rim: brightness slider gets none", it) }
        }
        ctx.log("Glass rim on")
    }

    private fun hookTiles(ctx: HookContext) {
        val tileKt = ctx.findClassOrNull(TILE_KT) ?: return ctx.log("Glass rim: no AOSP QS tiles")
        val expandable = tileKt.declaredMethods.single { it.name == "TileExpandable" && it.parameterCount == 10 }
        val cl = ctx.classLoader
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val drawWithContent = ctx.findClass("androidx.compose.ui.draw.DrawModifierKt")
            .getMethod("drawWithContent", modifierClass, function1)
        val drawContent = ctx.findClass("androidx.compose.ui.graphics.drawscope.ContentDrawScope").getMethod("drawContent")
        val drawScope = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawScope")
        val getSize = drawScope.getMethod("getSize-NH-jbRc")
        val getLayoutDirection = drawScope.getMethod("getLayoutDirection")
        val getDrawContext = drawScope.getMethod("getDrawContext")
        val getCanvas = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawContext").getMethod("getCanvas")
        val nativeCanvas = ctx.findClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt")
            .getMethod("getNativeCanvas", ctx.findClass("androidx.compose.ui.graphics.Canvas"))
        val densityClass = ctx.findClass("androidx.compose.ui.unit.Density")
        val getDensity = densityClass.getMethod("getDensity")
        val createOutline = ctx.findClass("androidx.compose.ui.graphics.Shape").getMethod(
            "createOutline-Pq9zytI", Long::class.javaPrimitiveType, ctx.findClass("androidx.compose.ui.unit.LayoutDirection"), densityClass,
        )
        val rounded = ctx.findClass("androidx.compose.ui.graphics.Outline\$Rounded")
        val getRoundRect = rounded.getMethod("getRoundRect")
        val roundRect = ctx.findClass("androidx.compose.ui.geometry.RoundRect")
        val edges = listOf("getLeft", "getTop", "getRight", "getBottom").map { roundRect.getMethod(it) }
        // Path.addRoundRect order: top-left, top-right, bottom-right, bottom-left.
        val corners = listOf("getTopLeftCornerRadius", "getTopRightCornerRadius", "getBottomRightCornerRadius", "getBottomLeftCornerRadius")
            .map { name -> roundRect.declaredMethods.single { it.name.startsWith(name) && it.parameterCount == 0 } }
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val radii = FloatArray(8)
        var failed = false

        fun drawRim(scope: Any, shape: Any) {
            val size = getSize.invoke(scope) as Long
            val outline = createOutline.invoke(shape, size, getLayoutDirection.invoke(scope), scope)
            val dark = GlassRim.isDarkSystem()
            val canvas = nativeCanvas.invoke(null, getCanvas.invoke(getDrawContext.invoke(scope))) as android.graphics.Canvas
            val density = getDensity.invoke(scope) as Float
            if (rounded.isInstance(outline)) {
                val rr = getRoundRect.invoke(outline)
                for (i in 0 until 4) {
                    // CornerRadius packs x in the high 32 bits, y in the low.
                    val packed = corners[i].invoke(rr) as Long
                    radii[2 * i] = java.lang.Float.intBitsToFloat((packed ushr 32).toInt())
                    radii[2 * i + 1] = java.lang.Float.intBitsToFloat(packed.toInt())
                }
                val (l, t, r, b) = edges.map { it.invoke(rr) as Float }
                GlassRim.draw(canvas, density, dark, l, t, r, b, radii)
            } else {
                radii.fill(0f)
                val w = java.lang.Float.intBitsToFloat((size ushr 32).toInt())
                val h = java.lang.Float.intBitsToFloat(size.toInt())
                GlassRim.draw(canvas, density, dark, 0f, 0f, w, h, radii)
            }
        }

        // (expandable, color, shape, squishiness, haptics, modifier, content, composer, changed, default)
        ctx.module.hook(expandable).intercept { chain ->
            val shape = chain.getArg(2) ?: return@intercept chain.proceed()
            val rim = Proxy.newProxyInstance(cl, arrayOf(function1)) { p, m, args ->
                when (m.name) {
                    "equals" -> p === args?.get(0)
                    "hashCode" -> System.identityHashCode(p)
                    "toString" -> "NothingKit.QsTileRim"
                    else -> {
                        val scope = args!![0]!!
                        drawContent.invoke(scope)
                        runCatching { drawRim(scope, shape) }.onFailure {
                            if (!failed) ctx.logError("Glass rim on QS tiles failed", it)
                            failed = true
                        }
                        unit
                    }
                }
            }
            val args = chain.args.toTypedArray()
            args[5] = drawWithContent.invoke(null, args[5], rim)
            chain.proceed(args)
        }
        ctx.log("Glass rim on QS tiles")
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
