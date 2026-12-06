package io.github.kev1nweng.nothingkit.xposed.util

import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Proxy
import io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve
import kotlin.math.pow

/**
 * The module's shared `tween(500, easeOutExpo)` for SceneTransitionLayout swipes in SystemUI.
 *
 * A released swipe given this spec through `SwipeAnimation.animateOffset` would still run a decay
 * first when the fling overshoots (`animateToScrollOffsetTarget`). The first [spec] call hooks
 * that function so our spec animates straight to the target, carrying the release's speed: the
 * tween's easing there is a [SpringCurve] ([SpringCurve.SYSTEM], the launcher's spring engine) for
 * the initial velocity over the distance left, as long as it takes to settle
 * (a plain easeOutExpo starts at ≈14× the distance per second whatever the finger did).
 */
object ExpoSettle {
    const val DURATION_MS = 500

    private val EXPO_SCALE = 1f - 2f.pow(-10f)

    private const val SCROLL_TARGET = "com.android.compose.gesture.ScrollOffsetTargetAnimationKt"

    @Volatile
    private var cached: Any? = null

    @Synchronized
    fun spec(ctx: HookContext): Any {
        cached?.let { return it }
        val cl = ctx.classLoader
        val easingClass = ctx.findClass("androidx.compose.animation.core.Easing")
        val tween = ctx.findClass("androidx.compose.animation.core.AnimationSpecKt")
            .getMethod("tween", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, easingClass)
        fun easing(name: String, f: (Float) -> Float): Any = Proxy.newProxyInstance(cl, arrayOf(easingClass)) { proxy, m, args ->
            when (m.name) {
                "transform" -> f(args!![0] as Float)
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> name
                else -> null
            }
        }
        val easeOutExpo = Proxy.newProxyInstance(cl, arrayOf(easingClass)) { proxy, m, args ->
            when (m.name) {
                "transform" -> {
                    val t = args!![0] as Float
                    // Normalized so it reaches 1 continuously: the plain 1 − 2^(−10t) jumps the
                    // last 0.1% (≈2px) in one frame, which Compose reports as a ~1200px/s end
                    // velocity; SwipeAnimation hands that unconsumed velocity on as a fling
                    // (QS → Shade: the notification stack overshot after a fast swipe).
                    if (t >= 1f) 1f else (1f - 2f.pow(-10f * t)) / EXPO_SCALE
                }
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "EaseOutExpo"
                else -> null
            }
        }
        val spec = tween.invoke(null, DURATION_MS, 0, easeOutExpo)!!

        val animatable = ctx.findClass("androidx.compose.animation.core.Animatable")
        val animateTo = animatable.getMethod(
            "animateTo", Any::class.java, ctx.findClass("androidx.compose.animation.core.AnimationSpec"),
            Any::class.java, ctx.findClass("kotlin.jvm.functions.Function1"),
            ctx.findClass("kotlin.coroutines.Continuation"),
        )
        val valueOf = animatable.getMethod("getValue")
        val toTarget = ctx.findClass(SCROLL_TARGET).declaredMethods
            .single { it.name == "animateToScrollOffsetTarget" && it.parameterCount == 6 }
        ctx.module.hook(toTarget).intercept { chain ->
            // (animatable, targetOffset, initialVelocity, decaySpec, spec, continuation)
            if (chain.getArg(4) !== spec) return@intercept chain.proceed()
            animateTo.invoke(
                chain.getArg(0), chain.getArg(1) as Float, spec, chain.getArg(2) as Float,
                null, chain.getArg(5),
            )
        }
        // Every animation with our spec (from animateToScrollOffsetTarget above, or animateOffset's
        // own animateTo) carries its initial velocity.
        ctx.module.hook(animateTo).intercept { chain ->
            if (chain.getArg(1) !== spec) return@intercept chain.proceed()
            val target = chain.getArg(0) as? Float ?: return@intercept chain.proceed()
            val velocity = chain.getArg(2) as? Float ?: 0f // units/s
            val released = runCatching {
                val c = SpringCurve.of(velocity, valueOf.invoke(chain.thisObject) as Float, target)
                tween.invoke(null, c.durationMs.toInt(), 0, easing("SpringCurve") { c.getInterpolation(it) })!!
            }.getOrNull() ?: return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[1] = released
            chain.proceed(args)
        }
        cached = spec
        return spec
    }
}
