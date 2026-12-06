package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The opening window's fade and the opening icon's shape, mirrored from closing.
 *
 * `SpringAnimRunner.getWindowAlpha(progress)` closes (mode 1) from 1 to 0 over progress 0–0.85
 * with `AccelerateInterpolator(1.5)`: the app stays visible until its window, shrinking, has
 * become the icon's circle (its corner radius lerps from the window's to half the icon's with the
 * same progress). Opening (mode 0) instead fades in over progress 0–0.15, which on an easeOutExpo
 * window (`LauncherAnimExpoHook`) is the first frame or two: the app showed while its window was
 * still a capsule much larger than the icon's circle. Opening now runs the closing curve
 * backwards, `alpha(p) = 1 − F((1 − p) / 0.85)` (0 until p = 0.15), so the app appears at the
 * same size and shape it disappears at when closing. [openAlpha] is the last value, for the
 * launch icon's crossfade ([LauncherBlurGate]).
 *
 * The icon's shape: `ClipIconView` clips to a reveal path, the icon's shape morphing into a
 * rounded rect fixed when the morph is created (`ShapeDelegate.createRevealAnimator(…, mOutline,
 * mTaskCornerRadius, …)`). Closing creates it at the window's size, so icon and window share one
 * rounded rect; opening creates it on the first frame, when that rect is the icon's own circle,
 * and finishes the morph by progress 0.1 (`mapToRange(…, 0, 10)`): from then on the icon stayed
 * clipped to a circle of its first width, scaled up with the view, while the window it crossfades
 * with grew into a taller rounded rect with a smaller radius. Opening icons are clipped instead to
 * the rounded rect the window is cropped to (`mOutline` / `mTaskCornerRadius`, set from the same
 * rect and `getCornerRadius(progress)`), grown from the icon's resting shape
 * (`mStartRevealRect`) by the time the window starts to show. Main thread.
 */
internal object LaunchWindowFade {
    /** `SpringAnimRunner.mode` of an opening app (its window fades in). */
    const val OPEN_MODE = 0

    /** Closing's fade ends at this progress (`alphaEndProgress`'s default). */
    private const val CLOSE_FADE_END = 0.85f

    /** The opening window shows from this progress on ([opening] is 0 before). */
    private const val OPEN_FADE_START = 1f - CLOSE_FADE_END

    private val accelerate = android.view.animation.AccelerateInterpolator(1.5f)

    /** The opening window's alpha in the current launch. */
    var openAlpha = 0f

    private var installed = false

    fun install(ctx: HookContext) {
        if (installed) return
        installed = true
        val runner = ctx.findClass("com.android.launcher3.remoteanimations.SpringAnimRunner")
        val mode = runner.getDeclaredField("mode").apply { isAccessible = true }
        ctx.module.hook(runner.getMethod("getWindowAlpha", Float::class.javaPrimitiveType)).intercept { chain ->
            if (mode.getInt(chain.thisObject) != OPEN_MODE) return@intercept chain.proceed()
            val p = chain.getArg(0) as Float
            val alpha = opening(p)
            openAlpha = alpha
            alpha
        }
        runCatching { clipOpeningIcon(ctx) }
            .onFailure { ctx.logError("Opening icon keeps its own clip", it) }
    }

    /** Closing's alpha at progress 1 − [p]. */
    fun opening(p: Float): Float {
        // iOS (measured): the app is half in at half the flight and opaque by ≈ 0.7, over the
        // icon, which stays opaque below it.
        if (FluidWindowHook.active) return ((p - 0.15f) / 0.6f).coerceIn(0f, 1f)
        val q = 1f - p
        if (q >= CLOSE_FADE_END) return 0f
        if (q <= 0f) return 1f
        return 1f - accelerate.getInterpolation(q / CLOSE_FADE_END)
    }

    private fun clipOpeningIcon(ctx: HookContext) {
        val floating = ctx.findClass("com.android.launcher3.views.FloatingIconView")
        val clipView = ctx.findClass("com.android.launcher3.views.ClipIconView")
        val wrapper = ctx.findClass("com.android.launcher3.graphics.PathWrapper")
        fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }
        val isOpening = field(floating, "mIsOpening")
        val clipOf = field(floating, "mClipIconView")
        val adaptive = field(clipView, "mIsAdaptiveIcon")
        val outline = field(clipView, "mOutline")
        val radius = field(clipView, "mTaskCornerRadius")
        val start = field(clipView, "mStartRevealRect")
        val clipPath = field(clipView, "mClipPath")
        val pathOf = wrapper.getMethod("getPath")
        val newWrapper = wrapper.getDeclaredConstructor()
        val f = Float::class.javaPrimitiveType
        val update = floating.getMethod(
            "update", f, RectF::class.java, f, f, f, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        val rect = RectF()
        var own: Any? = null
        ctx.module.hook(update).intercept { chain ->
            val result = chain.proceed()
            val fiv = chain.thisObject
            val genie = FluidWindowHook.iconUnderGenie(fiv as View)
            if (!genie && !isOpening.getBoolean(fiv)) return@intercept result
            val cv = clipOf.get(fiv) as? View ?: return@intercept result
            if (!adaptive.getBoolean(cv)) return@intercept result
            if (genie) {
                // Both ways under the genie: the icon's visible square, square corners (the
                // genie's mask rounds them and its shader extends the last row; Nothing's circle
                // → rounded-rect morph cut through the glyph). `FluidWindowHook` lays the view out
                // so this square spans the genie's rect.
                val from = start.get(cv) as Rect
                rect.set(from)
                if (cv.width > 0) FluidWindowHook.iconInset = from.left.toFloat() / cv.width
                val holder = own ?: newWrapper.newInstance().also { own = it }
                val path = pathOf.invoke(holder) as Path
                path.rewind()
                path.addRect(rect, Path.Direction.CW)
                clipPath.set(cv, holder)
                // Its outline clip too (`mOutline` rounded by the window's radius, half the
                // icon at the end of a close): the last row sat on that circle's bottom, and the
                // extension below it was a thin stick.
                radius.setFloat(cv, 0f)
                cv.invalidateOutline()
                cv.invalidate()
                return@intercept result
            }
            val out = outline.get(cv) as Rect
            val from = start.get(cv) as Rect
            val r = radius.getFloat(cv)
            val t = ((chain.getArg(2) as Float) / OPEN_FADE_START).coerceIn(0f, 1f)
            rect.set(
                lerp(from.left.toFloat(), out.left.toFloat(), t),
                lerp(from.top.toFloat(), out.top.toFloat(), t),
                lerp(from.right.toFloat(), out.right.toFloat(), t),
                lerp(from.bottom.toFloat(), out.bottom.toFloat(), t),
            )
            val corner = lerp(minOf(from.width(), from.height()) / 2f, r, t)
            val holder = own ?: newWrapper.newInstance().also { own = it }
            val path = pathOf.invoke(holder) as Path
            path.rewind()
            path.addRoundRect(rect, corner, corner, Path.Direction.CW)
            clipPath.set(cv, holder)
            cv.invalidate()
            result
        }
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
