package io.github.kev1nweng.nothingkit.xposed.util

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

/**
 * A sharpened edge around the module's blurred cards (notification cards, volume panels, QS tiles,
 * Lucent widgets / folders / search box), like iOS 27's glass: a dark hairline on the outside and,
 * right inside it, a light hairline lit at the top-left and bottom-right corners and faint along
 * the sides, so the edge reads like an unsharp-mask halo. Drawn by the hooks that own each blurred
 * element while [enabled] (the GLASS_RIM feature) is set. Main thread.
 */
object GlassRim {
    @Volatile var enabled = false

    /**
     * A notification row turning opaque on its way into a pop-up window
     * (`NotificationPopUpExpoHook`): its card's rim is drawn at [fadingAlpha], fading out with the
     * tint so it doesn't stay on the opaque card and cut when the cover overlay takes over.
     */
    @Volatile var fadingRow: java.lang.ref.WeakReference<android.view.View>? = null
    @Volatile var fadingAlpha = 1f

    /** The rim alpha for a card whose row is [row]. */
    fun alphaFor(row: Any?) = if (row != null && fadingRow?.get() === row) fadingAlpha else 1f

    /** Width of each of the two lines, in dp. */
    private const val WIDTH_DP = 0.6f

    private class Style(val outer: Int, peak: Float, side: Float) {
        val inner: Shader = LinearGradient(
            0f, 0f, 1f, 1f,
            intArrayOf(white(peak), white(side), white(side), white(peak)),
            floatArrayOf(0f, 0.3f, 0.7f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun white(alpha: Float) = ((alpha * 255).toInt().coerceIn(0, 255) shl 24) or 0xFFFFFF
    private fun black(alpha: Float) = (alpha * 255).toInt().coerceIn(0, 255) shl 24

    private val dark by lazy { Style(black(0.45f), 0.50f, 0.14f) }
    private val light by lazy { Style(black(0.16f), 0.90f, 0.45f) }
    private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val matrix = Matrix()
    private val rect = RectF()
    private val path = Path()
    private val radii = FloatArray(8)
    private val single = FloatArray(8)

    fun isDark(context: Context) = isDark(context.resources.configuration)
    fun isDarkSystem() = isDark(Resources.getSystem().configuration)
    private fun isDark(config: Configuration) =
        config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** A rim inside the given bounds with one corner [radius]. */
    fun draw(canvas: Canvas, context: Context, left: Float, top: Float, right: Float, bottom: Float, radius: Float, alpha: Float = 1f) {
        single.fill(radius)
        draw(canvas, context, left, top, right, bottom, single, alpha)
    }

    /** A rim inside the given bounds with per-corner radii (`Path.addRoundRect` order). */
    fun draw(canvas: Canvas, context: Context, left: Float, top: Float, right: Float, bottom: Float, cornerRadii: FloatArray, alpha: Float = 1f) =
        draw(canvas, context.resources.displayMetrics.density, isDark(context), left, top, right, bottom, cornerRadii, alpha)

    /**
     * As above, with the inner line's light mapped over [gradTop]..[gradBottom] instead of the
     * element's own height: cards stacked into one group share one gradient (lit at the group's
     * top-left and bottom-right corners).
     */
    fun draw(canvas: Canvas, context: Context, left: Float, top: Float, right: Float, bottom: Float, cornerRadii: FloatArray, gradTop: Float, gradBottom: Float) =
        draw(canvas, context.resources.displayMetrics.density, isDark(context), left, top, right, bottom, cornerRadii, 1f, gradTop, gradBottom)

    /** As above, for callers without a context (Compose draw scopes). */
    fun draw(
        canvas: Canvas, density: Float, dark: Boolean, left: Float, top: Float, right: Float, bottom: Float, cornerRadii: FloatArray,
        alpha: Float = 1f, gradTop: Float = top, gradBottom: Float = bottom,
    ) {
        if (!enabled || right - left <= 0f || bottom - top <= 0f) return
        val width = WIDTH_DP * density
        val style = if (dark) this.dark else light
        val a = (alpha * 255).toInt().coerceIn(0, 255)

        outerPaint.strokeWidth = width
        outerPaint.color = style.outer
        outerPaint.alpha = outerPaint.alpha * a / 255
        stroke(canvas, left, top, right, bottom, cornerRadii, width / 2, outerPaint)

        innerPaint.strokeWidth = width
        matrix.setScale((right - left).coerceAtLeast(1f), (gradBottom - gradTop).coerceAtLeast(1f))
        matrix.postTranslate(left, gradTop)
        style.inner.setLocalMatrix(matrix)
        innerPaint.shader = style.inner
        innerPaint.alpha = a
        stroke(canvas, left, top, right, bottom, cornerRadii, width * 1.5f, innerPaint)
    }

    private fun stroke(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, cornerRadii: FloatArray, inset: Float, paint: Paint) {
        rect.set(left + inset, top + inset, right - inset, bottom - inset)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        var uniform = true
        for (i in 0 until 8) {
            radii[i] = (cornerRadii.getOrElse(i) { 0f } - inset).coerceAtLeast(0f)
            if (radii[i] != radii[0]) uniform = false
        }
        // One corner radius (most callers): a round rect records far cheaper than a path.
        if (uniform) {
            canvas.drawRoundRect(rect, radii[0], radii[0], paint)
            return
        }
        path.rewind()
        path.addRoundRect(rect, radii, Path.Direction.CW)
        canvas.drawPath(path, paint)
    }
}
