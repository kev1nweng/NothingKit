package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import kotlin.math.min

/**
 * Nothing keeps AOSP's back gesture indicator (`navigationbar.gestural.BackPanel`) with all of its
 * springs, including the background pill's width, height, corner radii and alpha, but its
 * `onDraw` only draws a dotted arrow (`BackPanelEx.calculateArrowPath`) in a region-sampled
 * color, and never draws or colors the background.
 *
 * This replaces `onDraw` with AOSP's: the morphing rounded background in Material You's
 * secondary container color, keeping Nothing's dotted arrow on it. The background dimensions in
 * Nothing's resources are still AOSP's (48dp disc), but Nothing almost doubled the arrow
 * (12 × 13.5dp instead of 6.4 × 7.2dp) to fit its dots, so the background is drawn
 * [BACKGROUND_SCALE] larger and the arrow [ARROW_SCALE] smaller to keep Pixel's proportions.
 */
object BackGestureAospStyleHook : Hook {
    override val feature = Features.BACK_GESTURE_AOSP_STYLE

    private const val BACK_PANEL = "com.android.systemui.navigationbar.gestural.BackPanel"
    private const val BACKGROUND_SCALE = 1.25f
    private const val ARROW_SCALE = 0.8f

    /** Dots per arm besides the tip, as in Nothing's `BackPanelEx.calculateArrowPath`. */
    private const val DOTS = 3

    override fun install(ctx: HookContext) {
        val panel = ctx.findClass(BACK_PANEL)
        fun field(name: String) = panel.getDeclaredField(name).apply { isAccessible = true }
        val animatedFloat = ctx.findClass("$BACK_PANEL\$AnimatedFloat")
        val getPos = animatedFloat.getMethod("getPos")
        val arrowLength = field("arrowLength")
        val arrowHeight = field("arrowHeight")
        val backgroundWidth = field("backgroundWidth")
        val backgroundHeight = field("backgroundHeight")
        val edgeCorner = field("backgroundEdgeCornerRadius")
        val farCorner = field("backgroundFarCornerRadius")
        val scale = field("scale")
        val scalePivotX = field("scalePivotX")
        val horizontalTranslation = field("horizontalTranslation")
        val verticalTranslation = field("verticalTranslation")
        val arrowAlpha = field("arrowAlpha")
        val backgroundAlpha = field("backgroundAlpha")
        val arrowPaintField = field("arrowPaint")
        val backgroundPaintField = field("arrowBackgroundPaint")
        val backgroundRectField = field("arrowBackgroundRect")
        val arrowPathField = field("arrowPath")
        val isLeftPanel = field("isLeftPanel")
        val arrowsPointLeft = field("arrowsPointLeft")
        val onDraw = panel.getDeclaredMethod("onDraw", Canvas::class.java)

        val backgroundPath = Path()
        val typedValue = TypedValue()

        fun pos(self: Any, f: java.lang.reflect.Field) = getPos.invoke(f.get(self)) as Float

        /** AOSP's colors: Material You secondary container (fixed variants in light mode). */
        fun applyColors(view: View, arrowPaint: Paint, backgroundPaint: Paint) {
            val context = view.context
            val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            fun attr(name: String, fallback: Int): Int {
                val id = context.resources.getIdentifier(name, "attr", "android")
                return if (id != 0 && context.theme.resolveAttribute(id, typedValue, true)) typedValue.data
                else context.getColor(fallback)
            }
            backgroundPaint.color = if (night) {
                attr("materialColorSecondaryContainer", android.R.color.system_secondary_container_dark)
            } else {
                attr("materialColorSecondaryFixedDim", android.R.color.system_secondary_fixed_dim)
            }
            arrowPaint.color = if (night) {
                attr("materialColorOnSecondaryContainer", android.R.color.system_on_secondary_container_dark)
            } else {
                attr("materialColorOnSecondaryFixed", android.R.color.system_on_secondary_fixed)
            }
        }

        ctx.module.hook(onDraw).intercept { chain ->
            val self = chain.thisObject as View
            val canvas = chain.getArg(0) as Canvas
            val arrowPaint = arrowPaintField.get(self) as Paint
            val backgroundPaint = backgroundPaintField.get(self) as Paint
            applyColors(self, arrowPaint, backgroundPaint)
            // Nothing's arrow thickness (1.5dp) is the dot radius.
            arrowPaint.style = Paint.Style.FILL
            val dotRadius = arrowPaint.strokeWidth

            val halfHeight = pos(self, backgroundHeight) * BACKGROUND_SCALE / 2f
            val width = pos(self, backgroundWidth) * BACKGROUND_SCALE
            val edge = pos(self, edgeCorner) * BACKGROUND_SCALE
            val far = pos(self, farCorner) * BACKGROUND_SCALE
            val left = isLeftPanel.getBoolean(self)

            canvas.save()
            if (!left) canvas.scale(-1f, 1f, self.width / 2f, 0f)
            canvas.translate(pos(self, horizontalTranslation), self.height * 0.5f + pos(self, verticalTranslation))
            val s = pos(self, scale)
            canvas.scale(s, s, pos(self, scalePivotX), 0f)

            val rect = backgroundRectField.get(self) as RectF
            rect.set(0f, -halfHeight, width, halfHeight)
            backgroundPath.reset()
            backgroundPath.addRoundRect(rect, floatArrayOf(edge, edge, far, far, far, far, edge, edge), Path.Direction.CW)
            val bgAlpha = pos(self, backgroundAlpha)
            backgroundPaint.alpha = (255 * bgAlpha).toInt().coerceIn(0, 255)
            canvas.drawPath(backgroundPath, backgroundPaint)

            var dx = pos(self, arrowLength) * ARROW_SCALE
            val dy = pos(self, arrowHeight) * ARROW_SCALE
            // Centre the arrow in the background, measured from its tip or back.
            canvas.translate((width - dx) / 2f, 0f)
            if (!(arrowsPointLeft.getBoolean(self) xor left)) {
                canvas.scale(-1f, 1f, 0f, 0f)
                canvas.translate(-dx, 0f)
            }
            val arrowPath = arrowPathField.get(self) as Path
            arrowPath.reset()
            if (dx < dotRadius) dx = 0f
            arrowPath.addCircle(0f, 0f, dotRadius, Path.Direction.CW)
            for (i in 1..DOTS) {
                val x = dx * i / DOTS
                val y = dy * i / DOTS
                arrowPath.addCircle(x, y, dotRadius, Path.Direction.CW)
                arrowPath.addCircle(x, -y, dotRadius, Path.Direction.CW)
            }
            arrowPaint.alpha = (255 * min(pos(self, arrowAlpha), bgAlpha)).toInt().coerceIn(0, 255)
            canvas.drawPath(arrowPath, arrowPaint)
            canvas.restore()
            null
        }
    }
}
