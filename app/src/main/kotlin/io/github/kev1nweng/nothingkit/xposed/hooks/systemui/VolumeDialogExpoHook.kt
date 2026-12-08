package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.LinearInterpolator
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.WeakHashMap
import kotlin.math.pow

/**
 * Volume dialog show / hide: in on the system spring ([SpringCurve.SYSTEM]), out with easeInExpo.
 *
 * `VolumeDialogViewBinder.animateVisibility` slides the dialog in from the screen edge with one
 * `SpringAnimation` (stiffness 700, damping 0.9) over a progress 0 → 1, applied by
 * `applyAnimationProgress` (translationX from ±width, alpha `ceil(progress)`), and its collector
 * (`VolumeDialogViewBinder$animateVisibility$1`) suspends on `SuspendAnimatorsKt.suspendAnimate`
 * until the spring ends, then dismisses the dialog when hiding. That spring is recognised from the
 * collector's constructor; its `animateToFinalPosition` is replaced by a tween that drives
 * `applyAnimationProgress` itself. When the tween ends the spring is started at its target, so it
 * ends on the next frame and resumes the collector (listeners are added before the call).
 */
object VolumeDialogExpoHook : Hook {
    override val feature = Features.VOLUME_DIALOG_EXPO

    private const val BINDER = "com.android.systemui.volume.dialog.ui.binder.VolumeDialogViewBinder"
    private const val SPRING = "androidx.dynamicanimation.animation.SpringAnimation"
    private const val DURATION_MS = 500L

    private val EXPO = 1f - 2f.pow(-10f)
    private val SHOW = io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve(io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve.SYSTEM)
    private fun easeInExpo(t: Float) = if (t <= 0f) 0f else (2f.pow(10f * (t - 1f)) - 2f.pow(-10f)) / EXPO

    private class Track(val binder: Any, val view: View) {
        var progress = 0f
        var driver: ValueAnimator? = null
    }

    /** Volume dialog springs; main thread. */
    private val tracks = WeakHashMap<Any, Track>()
    private var passing = false

    override fun install(ctx: HookContext) {
        val binder = ctx.findClass(BINDER)
        val spring = ctx.findClass(SPRING)
        val collector = ctx.findClass("$BINDER\$animateVisibility\$1")
        val apply = binder.getDeclaredMethod("applyAnimationProgress", View::class.java, Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val setStart = spring.getMethod("setStartValue", Float::class.javaPrimitiveType)
        val animateTo = spring.getMethod("animateToFinalPosition", Float::class.javaPrimitiveType)

        // Ends the spring at once: it starts at its target and settles on the first frame.
        fun finish(s: Any, target: Float) {
            runCatching {
                setStart.invoke(s, target)
                passing = true
                try { animateTo.invoke(s, target) } finally { passing = false }
            }.onFailure { ctx.logError("Volume dialog spring end failed", it) }
        }

        // (binder, junkListenerRef, spring, view, dialog, continuation)
        val ctor = collector.declaredConstructors.single { it.parameterCount == 6 }
        ctx.module.hook(ctor).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val s = chain.getArg(2)
                if (s != null && tracks[s] == null) tracks[s] = Track(chain.getArg(0)!!, chain.getArg(3) as View)
            }
            result
        }

        ctx.module.hook(animateTo).intercept { chain ->
            val track = if (passing) null else tracks[chain.thisObject]
            if (track == null) return@intercept chain.proceed()
            val target = chain.getArg(0) as Float
            val s = chain.thisObject
            runCatching {
                track.driver?.cancel()
                val from = track.progress
                val showing = target > from
                // Showing on the system spring; hiding keeps easeInExpo (it leaves accelerating).
                val curve = if (showing) SHOW else null
                val driver = ValueAnimator.ofFloat(0f, 1f).setDuration(curve?.durationMs ?: DURATION_MS)
                driver.interpolator = LinearInterpolator()
                driver.addUpdateListener { a ->
                    val t = a.animatedFraction
                    val p = from + (target - from) * (curve?.getInterpolation(t) ?: easeInExpo(t))
                    track.progress = p
                    runCatching { apply.invoke(track.binder, track.view, p) }
                        .onFailure { ctx.logError("Volume dialog frame failed", it); a.cancel() }
                }
                driver.addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: Animator) {
                        if (track.driver === animation) track.driver = null
                        if (cancelled) return
                        track.progress = target
                        finish(s, target)
                    }
                })
                track.driver = driver
                driver.start()
            }.onFailure {
                ctx.logError("Volume dialog animation failed", it)
                return@intercept chain.proceed()
            }
            null
        }

        // Keep the call sites going through the hooked spring method.
        val suspend = ctx.findClassOrNull("com.android.systemui.volume.dialog.ui.utils.SuspendAnimatorsKt")
        suspend?.declaredMethods?.filter { it.name.startsWith("suspendAnimate") }?.forEach { runCatching { ctx.deoptimize(it) } }
        collector.declaredMethods.forEach { runCatching { ctx.deoptimize(it) } }
        ctx.log("Volume dialog expo animation on")
    }
}
