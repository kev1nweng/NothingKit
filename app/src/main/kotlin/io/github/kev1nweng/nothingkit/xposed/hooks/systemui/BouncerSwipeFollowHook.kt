package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.app.Application
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ExpoSettle

/**
 * Swiping up from the lockscreen opens the bouncer overlay (`ToBouncerTransitionKt`):
 * - the swipe distance is half the screen height, but the bouncer content only translates by
 *   `BOUNCER_INITIAL_TRANSLATION` (48dp) over it, so it barely moves while the finger travels
 *   ~1400px;
 * - on release, `SwipeAnimation.animateOffset` gets no spec and falls back to a decay + the
 *   motion scheme's spring.
 *
 * Makes the content start half a screen below, so it moves 1:1 with the finger, and finishes
 * every released bouncer swipe with [ExpoSettle]'s spec (the system spring at the release's speed).
 */
object BouncerSwipeFollowHook : Hook {
    override val feature = Features.BOUNCER_SWIPE_FOLLOW

    private const val TRANSITIONS = "com.android.systemui.scene.ui.composable.transitions"
    private const val SWIPE_ANIMATION = "com.android.compose.animation.scene.SwipeAnimation"

    override fun install(ctx: HookContext) {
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

        // 2. Release: ExpoSettle's spec (the system spring at the release's speed) instead of decay + spring.
        val settleSpec = ExpoSettle.spec(ctx)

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
