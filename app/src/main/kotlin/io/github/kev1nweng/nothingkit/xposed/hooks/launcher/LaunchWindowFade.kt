package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The opening window's fade, mirrored from the closing one.
 *
 * `SpringAnimRunner.getWindowAlpha(progress)` closes (mode 1) from 1 to 0 over progress 0–0.85
 * with `AccelerateInterpolator(1.5)`: the app stays visible until its window, shrinking, has
 * become the icon's circle (its corner radius lerps from the window's to half the icon's with the
 * same progress). Opening (mode 0) instead fades in over progress 0–0.15, which on an easeOutExpo
 * window (`LauncherAnimExpoHook`) is the first frame or two: the app showed while its window was
 * still a capsule much larger than the icon's circle. Opening now runs the closing curve
 * backwards, `alpha(p) = 1 − F((1 − p) / 0.85)` (0 until p = 0.15), so the app appears at the
 * same size and shape it disappears at when closing. [openAlpha] is the last value, for the
 * launch icon's crossfade ([LauncherBlurGate]). Main thread.
 */
internal object LaunchWindowFade {
    /** `SpringAnimRunner.mode` of an opening app (its window fades in). */
    const val OPEN_MODE = 0

    /** Closing's fade ends at this progress (`alphaEndProgress`'s default). */
    private const val CLOSE_FADE_END = 0.85f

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
    }

    /** Closing's alpha at progress 1 − [p]. */
    fun opening(p: Float): Float {
        val q = 1f - p
        if (q >= CLOSE_FADE_END) return 0f
        if (q <= 0f) return 1f
        return 1f - accelerate.getInterpolation(q / CLOSE_FADE_END)
    }
}
