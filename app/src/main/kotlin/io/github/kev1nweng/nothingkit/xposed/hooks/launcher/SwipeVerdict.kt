package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.res.Resources
import android.graphics.PointF
import io.github.kev1nweng.nothingkit.director.EndTarget
import io.github.kev1nweng.nothingkit.director.SwipeLink
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The one verdict input changed (docs/gesture-start.md §4.5, F6–F8): the host's
 * `isScrollingToNewTask` answers yes whenever the handler has no animation targets, which AOSP
 * means for a continued gesture, and which a flick released before its own recents animation
 * came also meets. [io.github.kev1nweng.nothingkit.director.SwipeLink.scrollsToNewTask] decides
 * that case by the release's direction. And from high up the release velocity alone does not
 * switch tasks: the finger must have gone sideways too
 * ([io.github.kev1nweng.nothingkit.director.SwipeLink.switchesFromHigh]). Trace flag `3`
 * switches both off.
 */
internal object SwipeVerdict {
    fun install(ctx: HookContext) {
        if (LauncherTrace.has('3')) return
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val scrolling = handler.declaredMethods.single { it.name == "isScrollingToNewTask" }
        val hasTargets = handler.getDeclaredMethod("hasTargets").apply { isAccessible = true }
        val calculate = handler.declaredMethods.single { it.name == "calculateEndTarget" }
        var vx = 0f
        var vy = 0f
        var deciding = false
        var refused = false
        val paused = handler.getDeclaredField("mIsMotionPaused").apply { isAccessible = true }
        val targetClass = calculate.returnType
        ctx.module.hook(calculate).intercept { chain ->
            (chain.getArg(0) as? PointF)?.let { vx = it.x; vy = it.y }
            deciding = true
            refused = false
            val host = try {
                chain.proceed()
            } finally {
                deciding = false
            }
            if (!refused || chain.getArg(3) == true) return@intercept host
            runCatching {
                val from = EndTarget.entries.firstOrNull { it.name == (host as Enum<*>).name } ?: return@runCatching host
                val to = SwipeLink.targetWithoutSwitch(
                    from, vx, vy, chain.getArg(2) == true, paused.getBoolean(chain.thisObject),
                    back = DragFollow.travelY - DragFollow.peakY, peak = -DragFollow.peakY,
                )
                LauncherTrace.log { "swipe verdict: high up (${DragFollow.travelX}, ${DragFollow.travelY}) v $vx $vy, no switch: $from → $to" }
                if (to == from) host else targetClass.enumConstants!!.first { (it as Enum<*>).name == to.name }
            }.onFailure { ctx.logError("Swipe verdict failed", it) }.getOrDefault(host)
        }
        ctx.module.hook(scrolling).intercept { chain ->
            val host = chain.proceed()
            if (!deciding || host !is Boolean) return@intercept host
            runCatching {
                val targets = hasTargets.invoke(chain.thisObject) == true
                val ours = DirectorShadow.swipe.scrollsToNewTask(host, targets, vx, vy)
                if (ours != host) LauncherTrace.log { "swipe verdict: no targets yet, v $vx $vy → scrolling $ours" }
                val screen = Resources.getSystem().displayMetrics
                if (ours && !SwipeLink.switchesFromHigh(DragFollow.travelX, DragFollow.travelY, vx, screen.widthPixels.toFloat(), screen.heightPixels.toFloat())) {
                    refused = true
                    false
                } else {
                    ours
                }
            }.onFailure { ctx.logError("Swipe verdict failed", it) }.getOrDefault(host)
        }
        // A private one-liner the end-target calculation calls: its callers keep the hook.
        runCatching { ctx.deoptimize(calculate) }
        handler.declaredMethods.filter { it.name.startsWith("calculateEndTargetFor") }.forEach { runCatching { ctx.deoptimize(it) } }
    }
}
