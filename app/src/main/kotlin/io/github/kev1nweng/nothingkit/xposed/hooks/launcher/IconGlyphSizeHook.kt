package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Monochrome icons' glyphs as large as the symbol in the app's normal icon.
 *
 * Nothing scales every glyph to 0.3889 of the icon: the standard glyph (42 of the adaptive canvas'
 * 108), but without the zoom from the canvas to its visible 72 a normal icon is drawn with. Undoing
 * just that made many too large: an app's monochrome layer is often drawn bigger than its colored
 * one (X 55% of the icon against 42%). So the colored icon's foreground is measured ([measure])
 * and the glyph made that size, in the three renderers Nothing has ([DexQueries.ICON_GLYPH]): an
 * app's own monochrome vector, its other monochrome drawables, and glyphs generated from the
 * colored icon, whose bounds in it give the size.
 *
 * The rendered glyphs are stored in the icon cache: the theme's name in the cache's state carries
 * a mark, so they are made anew when the feature is switched (and the launcher restarted).
 */
object IconGlyphSizeHook : Hook {
    override val feature = Features.ICON_GLYPH_SIZE
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val MIN = 0.3f
    private const val MAX = 0.72f

    /** The adaptive canvas over its visible part. */
    private const val ZOOM = 1.5f

    /** An adaptive icon's visible part over the icon's bounds (`BaseIconFactory`'s margin). */
    private const val VISIBLE = 0.92f

    /** The standard glyph (42 of 72), at most, where the colored icon has no symbol of its own. */
    private const val STANDARD = 42f / 72f * VISIBLE

    /** Raise when the rendered size changes: cached icons are made again. */
    private const val MARK = "+nk-glyph5"

    /**
     * The normal icon: the share of the icon's bounds its symbol takes (null: none to measure, not
     * adaptive, or the foreground fills the icon, as a whole picture or with a plate of its own),
     * and its layers' zoom over the standard one.
     */
    private class Normal(val symbol: Float?, val zoom: Float)

    /** The normal icon while its glyph is rendered on this thread. */
    private val normal = ThreadLocal<Normal?>()

    private fun size(share: Float) = share.coerceIn(MIN, MAX)

    /** The glyph's size given its own as drawn by the app ([authored]). */
    private fun size(symbol: Float?, authored: Float) = size(symbol ?: minOf(authored * VISIBLE, STANDARD))

    /** `ViewPortAdjustment.applyTo`: zooms some icons' layers by 1.25 instead of 1.5, as it draws them. */
    private var adjust: Method? = null

    /** Measures [icon]'s foreground layer, laid out as Nothing draws the normal icon. */
    private fun measure(icon: AdaptiveIconDrawable?): Normal? {
        val foreground = icon?.foreground ?: return null
        val layers = listOfNotNull(foreground, icon.background)
        val old = icon.copyBounds()
        val oldLayers = layers.map { it.copyBounds() }
        try {
            icon.setBounds(0, 0, N, N)
            foreground.setBounds(-N / 4, -N / 4, N + N / 4, N + N / 4)
            adjust?.invoke(null, icon)
            val share = extent(foreground)
            return Normal(
                if (share <= 0f || share > 0.9f) null else share * VISIBLE,
                foreground.bounds.width() / (N * ZOOM),
            )
        } finally {
            icon.bounds = old
            layers.forEachIndexed { i, layer -> layer.bounds = oldLayers[i] }
        }
    }

    private const val N = 288

    /** The larger side of what [drawable] draws in an [N] px square, at its current bounds. */
    private fun extent(drawable: Drawable): Float {
        val bitmap = Bitmap.createBitmap(N, N, Bitmap.Config.ARGB_8888)
        drawable.draw(Canvas(bitmap))
        val px = IntArray(N * N)
        bitmap.getPixels(px, 0, N, 0, 0, N, N)
        bitmap.recycle()
        var l = N; var t = N; var r = -1; var b = -1
        for (y in 0 until N) for (x in 0 until N) {
            // Half covered, so neither a soft shadow nor the antialiased edge counts.
            if (px[y * N + x] ushr 24 < 128) continue
            l = minOf(l, x); r = maxOf(r, x); t = minOf(t, y); b = maxOf(b, y)
        }
        return if (r < 0) 0f else maxOf(r - l + 1, b - t + 1).toFloat() / N
    }

    override fun install(ctx: HookContext) {
        val found = ctx.dex(DexQueries.ICON_GLYPH)
        // Without the mark the cache would keep whichever size it has: first.
        val state = ctx.findClass("com.android.launcher3.icons.PersistedItemState")
        val withTheme = state.declaredMethods.single { it.name == "withTheme" }
        ctx.findClass("com.android.launcher3.icons.LauncherIconProvider").declaredMethods
            .filter { it.name == "updateSystemState" }.forEach { ctx.deoptimize(it) }
        ctx.module.hook(withTheme).intercept { chain ->
            chain.proceed(arrayOf("${chain.getArg(0)}$MARK", *(1 until withTheme.parameterCount).map { chain.getArg(it) }.toTypedArray()))
        }

        adjust = ctx.findClassOrNull("com.android.launcher3.icons.ViewPortAdjustment")?.declaredMethods
            ?.firstOrNull { it.name == "applyTo" && it.parameterCount == 1 }?.apply { isAccessible = true }
        val iconsOf = HashMap<Class<*>, List<Field>>()
        for (render in found.executables("renders")) ctx.module.hook(render).intercept { chain ->
            val before = normal.get()
            val info = chain.getArg(0)
            normal.set(if (info == null) before else runCatching {
                val fields = synchronized(iconsOf) {
                    iconsOf.getOrPut(info.javaClass) {
                        generateSequence<Class<*>>(info.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
                            .filter { it.type == Drawable::class.java }.onEach { it.isAccessible = true }.toList()
                    }
                }
                measure(fields.firstNotNullOfOrNull { it.get(info) as? AdaptiveIconDrawable })
            }.onFailure { ctx.logError("Icon glyph size: an icon could not be measured", it) }.getOrNull())
            try {
                chain.proceed()
            } finally {
                normal.set(before)
            }
        }

        // (cropped glyph, icon size, share, extra scale, config): cropped from the visible icon.
        ctx.module.hook(found.method("bitmap")).intercept { chain ->
            val glyph = chain.getArg(0) as Bitmap
            val icon = chain.getArg(1) as Int
            val share = maxOf(glyph.width, glyph.height).toFloat() / icon
            chain.proceed(arrayOf(glyph, icon, size(normal.get()?.symbol, share), chain.getArg(3), chain.getArg(4)))
        }
        // (icon, glyph's bounds in it, icon size, share, config): generated from the colored icon, drawn
        // without its margin and with the standard zoom.
        ctx.module.hook(found.method("generated")).intercept { chain ->
            val from = chain.getArg(0) as Bitmap
            val r = chain.getArg(1) as Rect
            val share = maxOf(r.width(), r.height()).toFloat() / from.width * VISIBLE * (normal.get()?.zoom ?: 1f)
            chain.proceed(arrayOf(from, r, chain.getArg(2), size(share), chain.getArg(4)))
        }
        // (monochrome vector, generator): drawn unzoomed, so its share of the canvas × [ZOOM].
        val draw = found.method("draw")
        ctx.module.hook(found.method("vector")).intercept { chain ->
            val stock = chain.proceed()
            runCatching {
                val mono = chain.getArg(0) as Drawable
                val icon = (stock as BitmapDrawable).bitmap
                val share = mono.run { val old = copyBounds(); setBounds(0, 0, N, N); extent(this).also { bounds = old } }
                if (share <= 0f) return@runCatching null
                draw.invoke(singleton(draw.declaringClass), mono, icon.width, size(normal.get()?.symbol, share * ZOOM) / share, 1f, Bitmap.Config.ALPHA_8)
            }.onFailure { ctx.logError("Icon glyph size: a vector keeps Nothing's size", it) }.getOrNull() ?: stock
        }
        ctx.log("Icon glyph size on")
    }

    private fun singleton(c: Class<*>): Any = c.declaredFields.first {
        java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == c
    }.apply { isAccessible = true }.get(null)!!
}
