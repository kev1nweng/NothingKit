package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Outline
import android.graphics.Rect
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The gesture handle is Nothing Launcher's taskbar `StashedHandleView`, clipped to an outline
 * set by `StashedHandleViewController`'s ViewOutlineProvider. AOSP sizes that outline with
 * `mStashedHandleWidth` (`taskbar_stashed_small_screen`, 108dp, on phones); Nothing hardcodes
 * 48dp × 4dp instead.
 *
 * After Nothing's provider runs, widen the bounds back to `mStashedHandleWidth` around the same
 * center. The bounds are also what the stash reveal animation and region sampling use.
 */
object NavHandleWidthHook : Hook {
    override val feature = Features.NAV_HANDLE_AOSP_WIDTH
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val CONTROLLER = "com.android.launcher3.taskbar.StashedHandleViewController"

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass(CONTROLLER)
        fun field(name: String) = controller.getDeclaredField(name).apply { isAccessible = true }
        val widthField = field("mStashedHandleWidth")
        val boundsField = field("mStashedHandleBounds")
        val radiusField = field("mStashedHandleRadius")
        val viewField = field("mStashedHandleView")
        val updateSampledRegion = viewField.type.getMethod("updateSampledRegion", Rect::class.java)

        // The anonymous outline provider set up in init(): StashedHandleViewController$1.
        val provider = ctx.findClass("$CONTROLLER\$1")
        val outer = provider.declaredFields.single { it.type == controller }.apply { isAccessible = true }
        val getOutline = provider.getDeclaredMethod("getOutline", View::class.java, Outline::class.java)

        ctx.module.hook(getOutline).intercept { chain ->
            val result = chain.proceed()
            val self = outer.get(chain.thisObject) ?: return@intercept result
            val width = widthField.getInt(self)
            val bounds = boundsField.get(self) as Rect
            if (width <= 0 || bounds.isEmpty || bounds.width() >= width) return@intercept result
            val centerX = bounds.centerX()
            bounds.left = centerX - width / 2
            bounds.right = bounds.left + width
            viewField.get(self)?.let { updateSampledRegion.invoke(it, bounds) }
            (chain.getArg(1) as Outline).setRoundRect(bounds, radiusField.getFloat(self))
            result
        }
    }
}
