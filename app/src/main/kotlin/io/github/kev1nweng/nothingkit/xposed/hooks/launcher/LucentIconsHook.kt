package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim
import io.github.kev1nweng.nothingkit.xposed.util.LucentBlur
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Nothing's monochrome icon theme on frosted plates: the opaque circle `ThemedIconDelegate` fills
 * under an icon's glyph becomes Lucent's material, as folders and widgets have it.
 *
 * On the home screen and in the hotseat the plate is a `FrostedBackdropDrawable` of Nothing's own,
 * one per icon: [LucentBlur] then treats it like any other card (live blur, the home layer's
 * regions, the rim, hand-overs). Where the icon already sits over something blurred (a folder's
 * preview or open folder, the drawer) it is a light veil alone ([veil]): a blur region of its own
 * would blur the wallpaper again and cut through what is between, and the material's dark tint
 * twice over read as holes in the folder. Software canvases and windows
 * that aren't an activity's (drag bitmaps, the taskbar, the wallpaper picker's preview) keep the
 * stock plate. Only themed icons have this delegate, so the hook follows the icon theme by itself.
 */
object LucentIconsHook : Hook {
    override val feature = Features.LUCENT_ICONS
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    /** The plate's share of the icon's bounds (`ThemedIconDelegate.drawContent`'s scale). */
    private const val PLATE = 0.93f

    private lateinit var ctx: HookContext
    @Volatile private var on = false

    private class Frost(val provider: Any, val drawable: Drawable, delegate: Any) {
        val delegate = java.lang.ref.WeakReference(delegate)

        /** The tint as resolved for the theme, before an icon's alpha. */
        var tint = 0
        var alpha = 255
    }

    /** Icon delegate → its plate. Main thread. */
    private val plates = WeakHashMap<Any, Frost>()
    /** The same by drawable, for [shows]. */
    private val byDrawable = WeakHashMap<Drawable, Frost>()
    /** `IconShape` → corner radius as a share of its size. */
    private val corners = WeakHashMap<Any, Float>()

    private lateinit var providerOf: Method
    private lateinit var blurred: Method
    private lateinit var tintOnly: Method
    private lateinit var newFrosted: java.lang.reflect.Constructor<*>
    private lateinit var setClip: Method
    private lateinit var updateOffset: Method
    private lateinit var themeChanged: Method
    private lateinit var framePaint: Field
    private lateinit var tintPaint: Field
    private lateinit var shapePath: Field
    private lateinit var shapeSize: Field
    private lateinit var workspace: Class<*>
    private lateinit var hotseat: Class<*>
    private lateinit var folderIcon: Class<*>
    private lateinit var bubble: Class<*>
    private lateinit var iconVisible: Field
    private lateinit var iconField: Field
    private lateinit var delegateOf: Field

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        val provider = ctx.findClass("com.nothing.cardhost.frosted.FrostedBackdropProvider")
        // The provider in use; the compiler's accessor for its field looks the same and answers the same.
        providerOf = provider.declaredMethods.first {
            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == provider
        }.apply { isAccessible = true }
        val source = ctx.findClass("com.nothing.commBase.frosted.contract.IFrostedBackdrop")
        blurred = source.getMethod("getBlurredWallpaper")
        tintOnly = source.getMethod("isTintOnlyMode")
        val frosted = ctx.findClass(LucentBlur.DRAWABLE)
        newFrosted = frosted.getConstructor(Context::class.java, source, Boolean::class.javaPrimitiveType)
        setClip = frosted.getMethod("setClipRadius", Float::class.javaPrimitiveType)
        updateOffset = frosted.getMethod("updateOffset", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
        themeChanged = frosted.getMethod("onThemeChanged")
        framePaint = frosted.getDeclaredField("paint").apply { isAccessible = true }
        tintPaint = frosted.getDeclaredField("tintPaint").apply { isAccessible = true }
        val shape = ctx.findClass("com.android.launcher3.icons.IconShape")
        shapePath = shape.getField("path")
        shapeSize = shape.getField("pathSize")
        workspace = ctx.findClass("com.android.launcher3.Workspace")
        hotseat = ctx.findClass("com.android.launcher3.Hotseat")
        folderIcon = ctx.findClass("com.android.launcher3.folder.FolderIcon")

        bubble = ctx.findClass("com.android.launcher3.BubbleTextView")
        iconVisible = bubble.getDeclaredField("mIsIconVisible").apply { isAccessible = true }
        iconField = bubble.getDeclaredField("mIcon").apply { isAccessible = true }
        delegateOf = ctx.findClass("com.android.launcher3.icons.FastBitmapDrawable").getDeclaredField("delegate").apply { isAccessible = true }

        // drawContent(BitmapInfo, IconShape, Canvas, Rect, Paint): the plate and its shadow are
        // drawn with [Paint], the glyph with a paint of the delegate's.
        val draw = ctx.findClass("com.android.launcher3.icons.mono.ThemedIconDelegate")
            .declaredMethods.single { it.name == "drawContent" && !it.isSynthetic }
        ctx.module.hook(draw).intercept { chain ->
            val paint = chain.getArg(4) as Paint
            val alpha = paint.alpha
            val plated = drawPlate(chain.thisObject, chain.getArg(2) as Canvas, chain.getArg(3) as Rect, chain.getArg(1), alpha)
            if (!plated) return@intercept chain.proceed()
            paint.alpha = 0
            try {
                chain.proceed()
            } finally {
                paint.alpha = alpha
            }
        }
        on = true
        // The clock's live icon draws its plate itself, under its hands.
        runCatching {
            val clock = ctx.dex(DexQueries.THEMED_CLOCK_PLATE).method("draw")
            ctx.module.hook(clock).intercept { chain ->
                val plated = drawPlate(
                    chain.thisObject, chain.getArg(0) as Canvas, chain.getArg(1) as Rect, chain.getArg(2), (chain.getArg(3) as Paint).alpha,
                )
                if (plated) null else chain.proceed()
            }
        }.onFailure { ctx.logError("Lucent icons: the clock keeps its opaque plate", it) }
        ctx.log("Lucent icons on")
    }

    private fun provider(): Any? = providerOf.invoke(null)?.takeIf {
        blurred.invoke(it) != null || tintOnly.invoke(it) == true
    }

    /** Draws [delegate]'s plate in [bounds]; false: the stock one is to be drawn. */
    private fun drawPlate(delegate: Any, canvas: Canvas, bounds: Rect, shape: Any, alpha: Int): Boolean = runCatching {
        if (!canvas.isHardwareAccelerated || bounds.isEmpty) return false
        val view = LucentBlur.recordingView(canvas) ?: return false
        if (LucentBlur.activityOf(view.context) == null) return false
        val provider = provider() ?: return false
        val frost = plates[delegate]?.takeIf { it.provider === provider }
            ?: frost(view.context, provider, delegate).also {
                plates[delegate] = it
                byDrawable[it.drawable] = it
            }
        retint(frost, alpha)
        val r = plateRect(bounds)
        val corner = cornerOf(shape) * r.width()
        if (!folderIcon.isInstance(view) && onHome(view)) {
            val d = frost.drawable
            d.bounds = r
            setClip.invoke(d, corner)
            // Only seen while window blur is off: the frost is then cut from Nothing's bitmap.
            val at = IntArray(2)
            layoutPosition(view, at)
            updateOffset.invoke(d, at[0].toFloat(), at[1].toFloat())
            d.draw(canvas)
            drawLanding(view, canvas, bounds, r, corner, alpha)
        } else {
            val paint = veil(view.context)
            paint.alpha = paint.alpha * alpha / 255
            canvas.drawRoundRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), corner, corner, paint)
        }
        true
    }.onFailure { ctx.logError("Lucent icons: plate not drawn", it) }.getOrDefault(false)

    /** Icons whose flown plate fades out over their live one: the plate and the uptime ms it landed. */
    private val landings = WeakHashMap<View, Pair<Plate, Long>>()

    /**
     * [icon] takes over from its flown layer in the next frame. The flown plate is close to the
     * live blur but not the same (Nothing's bitmap has lost the wallpaper's fine bright detail, so
     * it is a little darker): it lies over the live one at first and fades out.
     */
    fun landed(icon: View, plate: Plate) {
        landings[icon] = plate to android.os.SystemClock.uptimeMillis()
        icon.invalidate()
    }

    private fun drawLanding(view: View, canvas: Canvas, bounds: Rect, r: Rect, corner: Float, alpha: Int) {
        val (plate, since) = landings[view] ?: return
        val t = (android.os.SystemClock.uptimeMillis() - since).toFloat() / LANDING_MS
        val shader = plate.shader(bounds)
        if (t >= 1f || shader == null) {
            landings.remove(view)
            return
        }
        val k = 1f - t.coerceAtLeast(0f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = shader
        paint.alpha = (alpha * k * k * (3f - 2f * k)).toInt()
        canvas.drawRoundRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), corner, corner, paint)
        view.postInvalidateOnAnimation()
    }

    /** Whether [view] still shows the icon [plate] lies under (true for anything that isn't an icon's plate). */
    fun shows(plate: Drawable, view: View): Boolean {
        val frost = byDrawable[plate] ?: return true
        if (!bubble.isInstance(view)) return true
        if (!iconVisible.getBoolean(view)) return false
        val icon = iconField.get(view) ?: return false
        return delegateOf.get(icon) === frost.delegate.get()
    }

    private fun frost(context: Context, provider: Any, delegate: Any): Frost {
        val f = Frost(provider, newFrosted.newInstance(context, provider, false) as Drawable, delegate)
        f.tint = (tintPaint.get(f.drawable) as Paint).color
        return f
    }

    /** The theme's tint at the icon's [alpha] (`setAlpha` multiplies into the last one). */
    private fun retint(f: Frost, alpha: Int) {
        val tint = tintPaint.get(f.drawable) as Paint
        val before = tint.color
        themeChanged.invoke(f.drawable)
        if (tint.color != before) {
            f.tint = tint.color
            f.alpha = 255
        }
        if (f.alpha == alpha) return
        f.alpha = alpha
        (framePaint.get(f.drawable) as Paint).alpha = alpha
        tint.color = (Color.alpha(f.tint) * alpha / 255 shl 24) or (f.tint and 0xFFFFFF)
    }

    /** A plate over something already frosted: raised glass, lighter than what is under it. */
    private fun veil(context: Context) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(if (GlassRim.isDark(context)) 26 else 102, 255, 255, 255)
    }

    private fun plateRect(b: Rect): Rect {
        val i = Math.round(b.width() * (1f - PLATE) / 2f)
        return Rect(b.left + i, b.top + i, b.right - i, b.bottom - i)
    }

    /**
     * A blur region is a rounded rect, so the icon shape is taken as the one that meets it on the
     * diagonal: there a square of half-width h with corner radius c reaches √2(h − c) + c.
     */
    private fun cornerOf(shape: Any): Float = corners.getOrPut(shape) {
        val size = shapeSize.getInt(shape).toFloat()
        val points = (shapePath.get(shape) as Path).approximate(size / 400f)
        val h = size / 2f
        var reach = 0f
        for (i in 0 until points.size / 3) {
            // The support along the diagonal, for a convex shape the farthest point on it.
            reach = maxOf(reach, ((points[i * 3 + 1] - h) + (points[i * 3 + 2] - h)) / SQRT2)
        }
        if (reach <= 0f) 0.5f else (((SQRT2 * h - reach) / (SQRT2 - 1f)) / size).coerceIn(0f, 0.5f)
    }

    private fun onHome(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (workspace.isInstance(v) || hotseat.isInstance(v)) return true
            v = v.parent as? View
        }
        return false
    }

    /** [view]'s place in its window as laid out: the home screen's zoom and fades left out. */
    private fun layoutPosition(view: View, out: IntArray) {
        var x = 0
        var y = 0
        var v: View? = view
        while (v != null) {
            x += v.left
            y += v.top
            v = v.parent as? View
            if (v != null) {
                x -= v.scrollX
                y -= v.scrollY
            }
        }
        out[0] = x
        out[1] = y
    }

    /**
     * [icon]'s plate for its flown layer ([IconLayer]): a full square of the material as it lies
     * under the icon at rest, so the hand-over to the live one doesn't jump.
     */
    class Plate internal constructor(
        private val frost: Drawable, private val over: Paint?, private val size: Int, private val sigma: Float, val key: Int,
    ) {
        /** Fills the top-left [px]² of [canvas]. Any thread. */
        fun draw(canvas: Canvas, px: Int) {
            val save = canvas.save()
            canvas.scale(px.toFloat() / size, px.toFloat() / size)
            val soft = runCatching { softened() }.onFailure { LauncherTrace.write("W icon plate not softened: $it") }.getOrNull()
            made = soft
            if (soft != null) {
                val m = margin.toFloat()
                canvas.drawBitmap(soft, null, android.graphics.RectF(-m, -m, size + m, size + m), Paint(Paint.FILTER_BITMAP_FLAG))
            } else {
                frost.draw(canvas)
            }
            if (over != null) canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), over)
            canvas.restoreToCount(save)
        }

        /** What [draw] made, for the landing. */
        @Volatile private var made: Bitmap? = null

        /** The flown material over an icon with [bounds]; null if it flew on Nothing's frost. */
        fun shader(bounds: Rect): android.graphics.Shader? {
            val soft = made?.takeIf { over == null } ?: return null
            val k = (size + 2f * margin) / soft.width * bounds.width() / size
            val m = android.graphics.Matrix()
            m.setScale(k, k)
            m.postTranslate(bounds.left - margin.toFloat() * bounds.width() / size, bounds.top - margin.toFloat() * bounds.width() / size)
            return android.graphics.BitmapShader(soft, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
                .apply { setLocalMatrix(m) }
        }

        /** Around the icon, so the blur at its edge sees what lies beyond. */
        private val margin = (sigma * 2f).toInt().coerceAtLeast(1)

        /**
         * The material as the live blur makes it. Nothing's bitmap is blurred far less than the
         * window blur under the icon at rest, and as plain sRGB values, where RackDefocus averages
         * light and weights highlights (`sf_quarter.sksl`): flown on its frost the plate was patchy
         * and at half the brightness, and jumped as it landed. So the untinted bitmap is blurred
         * the same way at 1 / [SHRINK] (three box passes each way, ≈ a Gaussian of [sigma]) and
         * tinted after. An opaque tint (Nothing's tint-only mode) leaves nothing to blur.
         */
        private fun softened(): Bitmap {
            val n = ((size + 2 * margin) / SHRINK).coerceAtLeast(4)
            val k = n.toFloat() / (size + 2 * margin)
            val paint = framePaint.get(frost) as Paint
            val tint = (tintPaint.get(frost) as Paint).color
            val filter = paint.colorFilter
            val picture = android.graphics.Picture()
            val c = picture.beginRecording(n, n)
            c.scale(k, k)
            c.translate(margin.toFloat(), margin.toFloat())
            frost.setBounds(-margin, -margin, size + margin, size + margin)
            paint.colorFilter = null
            try {
                frost.draw(c)
            } finally {
                paint.colorFilter = filter
                frost.setBounds(0, 0, size, size)
            }
            picture.endRecording()
            val hardware = Bitmap.createBitmap(picture, n, n, Bitmap.Config.HARDWARE)
            val out = hardware.copy(Bitmap.Config.ARGB_8888, true)
            hardware.recycle()
            val px = IntArray(n * n)
            out.getPixels(px, 0, n, 0, 0, n, n)
            var from = FloatArray(3 * n * n)
            var to = FloatArray(3 * n * n)
            for (i in px.indices) {
                var max = 0f
                for (j in 0..2) {
                    val v = (px[i] shr (16 - 8 * j) and 255) / 255f
                    from[3 * i + j] = v * v
                    max = maxOf(max, v * v)
                }
                for (j in 0..2) from[3 * i + j] /= 1f - HIGHLIGHT * max
            }
            val r = Math.round(sigma * k).coerceAtLeast(1)
            repeat(6) { boxTransposed(from, to, n, r); val t = from; from = to; to = t }
            val a = Color.alpha(tint) / 255f
            for (i in px.indices) {
                val max = maxOf(from[3 * i], from[3 * i + 1], from[3 * i + 2])
                var p = 255
                for (j in 0..2) {
                    val v = kotlin.math.sqrt(from[3 * i + j] / (1f + HIGHLIGHT * max)) * 255f
                    val t = tint shr (16 - 8 * j) and 255
                    p = (p shl 8) or Math.round(v * (1f - a) + t * a).coerceIn(0, 255)
                }
                px[i] = p
            }
            out.setPixels(px, 0, n, 0, 0, n, n)
            return out
        }

        /** Rows of [a] (RGB triples) averaged over 2[r] + 1 px into the columns of [b]. */
        private fun boxTransposed(a: FloatArray, b: FloatArray, n: Int, r: Int) {
            val w = 1f / (2 * r + 1)
            for (y in 0 until n) for (j in 0..2) {
                fun at(x: Int) = a[3 * (y * n + x.coerceIn(0, n - 1)) + j]
                for (x in 0 until n) {
                    var sum = 0f
                    for (i in -r..r) sum += at(x + i)
                    b[3 * (x * n + y) + j] = sum * w
                }
            }
        }
    }

    /** Main thread; null: [icon] has the stock plate. */
    fun plateOf(icon: View): Plate? {
        if (!on) return null
        return runCatching {
            val drawable = icon.javaClass.getMethod("getIcon").invoke(icon) ?: return null
            if (drawable.javaClass.getMethod("isThemed").invoke(drawable) != true) return null
            val provider = provider() ?: return null
            val b = Rect()
            icon.javaClass.getMethod("getIconBounds", Rect::class.java).invoke(icon, b)
            if (b.isEmpty) return null
            val at = IntArray(2)
            layoutPosition(icon, at)
            val d = newFrosted.newInstance(icon.context, provider, false) as Drawable
            d.setBounds(0, 0, b.width(), b.width())
            setClip.invoke(d, 0f)
            val x = at[0] + b.left
            val y = at[1] + b.top
            updateOffset.invoke(d, x.toFloat(), y.toFloat())
            val tint = tintPaint.get(d) as Paint
            val home = onHome(icon)
            val bitmap = blurred.invoke(provider) as? Bitmap
            val key = java.util.Objects.hash(x, y, b.width(), home, tint.color, System.identityHashCode(bitmap), bitmap?.generationId)
            Plate(d, if (home) null else veil(icon.context), b.width(), LucentBlur.radiusOf(icon) * SIGMA, key)
        }.onFailure { ctx.logError("Lucent icons: no plate for a flown icon", it) }.getOrNull()
    }

    /** The live blur's Gaussian equivalent over its SurfaceFlinger radius (RackDefocus, see CLAUDE.md). */
    private const val SIGMA = 0.235f
    private const val SHRINK = 6
    private const val LANDING_MS = 250L
    /** RackDefocus's highlight weight (`c / (1 + .6 max c)` and back). */
    private const val HIGHLIGHT = 0.6f

    private const val SQRT2 = 1.4142135f
}
