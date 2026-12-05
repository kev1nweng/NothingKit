package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Work the launcher redoes at the start of every navigation gesture, on its main thread while the
 * finger is already moving (a profile of repeated open / swipe-home put each at ~4% of the
 * gesture's input handling):
 *
 * - `Utilities.getTrimmedStackTrace` (`StateManager.cancelAnimation` / `createAtomicAnimation` /
 *   `goToState`, `RecentsView.finishRecentsAnimation`, …) formats a whole `Exception` stack with
 *   `Log.getStackTraceString` and splits it, only to put five lines into a log message. It returns
 *   its tag instead.
 * - Every gesture builds `TaskViewSimulator`s, whose `FullscreenDrawParams` read the window corner
 *   radius through `ScreenDecorationsUtils.getWindowCornerRadius`: five `obtainTypedArray` reads of
 *   the rounded-corner arrays plus their adjustments. The result only depends on the resources'
 *   configuration and the display, so it is cached by those.
 */
object LauncherGestureLeanHook : Hook {
    override val feature = Features.LAUNCHER_GESTURE_LEAN

    override fun install(ctx: HookContext) {
        runCatching {
            val utilities = ctx.findClass("com.android.launcher3.Utilities")
            ctx.module.hook(utilities.getMethod("getTrimmedStackTrace", String::class.java)).intercept { chain ->
                chain.getArg(0) ?: ""
            }
        }.onFailure { ctx.logError("Launcher trace logging left as is", it) }

        runCatching { cacheCornerRadius(ctx) }
            .onFailure { ctx.logError("Window corner radius not cached", it) }
    }

    /** (display id, configuration hash) → radius; main thread mostly, so synchronized but tiny. */
    private val radii = HashMap<Long, Float>()

    private fun cacheCornerRadius(ctx: HookContext) {
        val utils = Class.forName("com.android.internal.policy.ScreenDecorationsUtils")
        val method = utils.getMethod("getWindowCornerRadius", Context::class.java)
        val displayOf = Context::class.java.getMethod("getDisplayNoVerify")
        ctx.module.hook(method).intercept { chain ->
            val context = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
            val display = try {
                (displayOf.invoke(context) as? android.view.Display)?.displayId ?: -1
            } catch (_: ReflectiveOperationException) {
                return@intercept chain.proceed()
            }
            val key = (display.toLong() shl 32) or (context.resources.configuration.hashCode().toLong() and 0xFFFFFFFFL)
            synchronized(radii) { radii[key] }?.let { return@intercept it }
            val radius = chain.proceed() as Float
            synchronized(radii) {
                if (radii.size >= 16) radii.clear()
                radii[key] = radius
            }
            radius
        }
    }
}
