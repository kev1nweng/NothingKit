package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.app.Application
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Proxy
import kotlin.math.pow

/**
 * Swiping up from the lockscreen opens the bouncer overlay (`ToBouncerTransitionKt`):
 * - the swipe distance is half the screen height, but the bouncer content only translates by
 *   `BOUNCER_INITIAL_TRANSLATION` (48dp) over it, so it barely moves while the finger travels
 *   ~1400px;
 * - on release, `SwipeAnimation.animateOffset` gets no spec and falls back to a decay + the
 *   motion scheme's spring.
 *
 * Makes the content start half a screen below, so it moves 1:1 with the finger, and finishes
 * every released bouncer swipe with a [SETTLE_MS] ms easeOutExpo.
 */
object BouncerSwipeFollowHook : Hook {
    override val feature = Features.BOUNCER_SWIPE_FOLLOW

    const val SETTLE_MS = 500

    private const val TRANSITIONS = "com.android.systemui.scene.ui.composable.transitions"
    private const val SWIPE_ANIMATION = "com.android.compose.animation.scene.SwipeAnimation"
    private const val SCROLL_TARGET = "com.android.compose.gesture.ScrollOffsetTargetAnimationKt"

    override fun install(ctx: HookContext) {
        val cl = ctx.classLoader

        // 1. Translation == swipe distance (half the screen height).
        val fromBouncer = ctx.findClass("$TRANSITIONS.FromBouncerTransitionKt")
        val getTranslation = fromBouncer.declaredMethods
            .single { it.name.startsWith("getBOUNCER_INITIAL_TRANSLATION") }
        ctx.module.hook(getTranslation).intercept { chain ->
            halfScreenDp() ?: chain.proceed()
        }
        // The getter is trivial and gets inlined into its callers.
        ctx.findClass("$TRANSITIONS.ToBouncerTransitionKt").declaredMethods
            .filter { it.name.startsWith("toBouncerTransition") }
            .forEach { ctx.deoptimize(it) }

        // 2. Release: tween(SETTLE_MS, easeOutExpo) instead of decay + spring.
        val easingClass = ctx.findClass("androidx.compose.animation.core.Easing")
        val easeOutExpo = Proxy.newProxyInstance(cl, arrayOf(easingClass)) { proxy, m, args ->
            when (m.name) {
                "transform" -> {
                    val t = args!![0] as Float
                    if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)
                }
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "EaseOutExpo"
                else -> null
            }
        }
        val settleSpec = ctx.findClass("androidx.compose.animation.core.AnimationSpecKt")
            .getMethod("tween", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, easingClass)
            .invoke(null, SETTLE_MS, 0, easeOutExpo)

        val swipe = ctx.findClass(SWIPE_ANIMATION)
        val animateOffset = swipe.declaredMethods.single { it.name == "animateOffset" && it.parameterCount == 5 }
        val getFrom = swipe.getMethod("getFromContent")
        val getTo = swipe.getMethod("getToContent")
        ctx.module.hook(animateOffset).intercept { chain ->
            // animateOffset(initialVelocity, targetContent, spec, onFling, continuation)
            val self = chain.thisObject
            val involvesBouncer = listOf(getFrom.invoke(self), getTo.invoke(self))
                .any { it.toString().contains("debugName=bouncer") }
            if (!involvesBouncer || chain.getArg(2) != null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = settleSpec
            chain.proceed(args)
        }

        // animateToScrollOffsetTarget would still run a decay first when the fling overshoots
        // and ignore the tween; for our spec, animate straight to the target instead.
        val animatable = ctx.findClass("androidx.compose.animation.core.Animatable")
        val animateTo = animatable.getMethod(
            "animateTo", Any::class.java, ctx.findClass("androidx.compose.animation.core.AnimationSpec"),
            Any::class.java, ctx.findClass("kotlin.jvm.functions.Function1"),
            ctx.findClass("kotlin.coroutines.Continuation"),
        )
        val toTarget = ctx.findClass(SCROLL_TARGET).declaredMethods
            .single { it.name == "animateToScrollOffsetTarget" && it.parameterCount == 6 }
        ctx.module.hook(toTarget).intercept { chain ->
            // (animatable, targetOffset, initialVelocity, decaySpec, spec, continuation)
            if (chain.getArg(4) !== settleSpec) return@intercept chain.proceed()
            animateTo.invoke(
                chain.getArg(0), chain.getArg(1) as Float, settleSpec, chain.getArg(2) as Float,
                null, chain.getArg(5),
            )
        }
    }

    @Volatile
    private var cachedHalfScreenDp: Float? = null

    private fun halfScreenDp(): Float? {
        cachedHalfScreenDp?.let { return it }
        val app = runCatching {
            Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                .invoke(null) as? Application
        }.getOrNull() ?: return null
        val display = app.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        return (metrics.heightPixels / 2f / metrics.density).also { cachedHalfScreenDp = it }
    }
}
