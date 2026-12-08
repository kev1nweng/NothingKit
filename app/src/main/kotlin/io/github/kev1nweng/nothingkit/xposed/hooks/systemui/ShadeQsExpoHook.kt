package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ExpoSettle

/**
 * Shade (QQS) ↔ QuickSettings scene transitions use [ExpoSettle]'s spec (run as the system spring
 * from the current speed by its `Animatable.animateTo` hook):
 * - programmatic changes (`FromShadeToQuickSettingsTransitionKt`) get it as the transition spec
 *   instead of a linear-ish `tween(500)`;
 * - released swipes between the two scenes get it in `SwipeAnimation.animateOffset` instead of
 *   decay + the motion scheme's spring.
 */
object ShadeQsExpoHook : Hook {
    override val feature = Features.SHADE_QS_EXPO

    private const val TRANSITIONS =
        "com.android.systemui.scene.ui.composable.transitions.FromShadeToQuickSettingsTransitionKt"

    override fun install(ctx: HookContext) {
        val spec = ExpoSettle.spec(ctx)

        val transitions = ctx.findClass(TRANSITIONS)
        val builderClass = ctx.findClass("com.android.compose.animation.scene.TransitionBuilder")
        val setSpec = builderClass.getMethod(
            "setSpec", ctx.findClass("androidx.compose.animation.core.AnimationSpec"),
        )
        transitions.declaredMethods
            .filter {
                (it.name == "shadeToQuickSettingsTransition" || it.name == "quickSettingsToShadeTransition") &&
                    it.parameterCount == 3
            }
            .forEach { method ->
                ctx.module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    setSpec.invoke(chain.getArg(0), spec)
                    result
                }
            }
        transitions.declaredMethods
            .filter { it.name.endsWith("Transition\$default") }
            .forEach { ctx.deoptimize(it) }

        val scenes = ctx.findClass("com.android.systemui.scene.shared.model.Scenes")
        val shade = scenes.getField("Shade").get(null)
        val qs = scenes.getField("QuickSettings").get(null)
        val swipe = ctx.findClass("com.android.compose.animation.scene.SwipeAnimation")
        val animateOffset = swipe.declaredMethods.single { it.name == "animateOffset" && it.parameterCount == 5 }
        val getFrom = swipe.getMethod("getFromContent")
        val getTo = swipe.getMethod("getToContent")
        ctx.module.hook(animateOffset).intercept { chain ->
            // animateOffset(initialVelocity, targetContent, spec, onFling, continuation)
            val self = chain.thisObject
            val from = getFrom.invoke(self)
            val to = getTo.invoke(self)
            val shadeQs = (from == shade && to == qs) || (from == qs && to == shade)
            if (!shadeQs || chain.getArg(2) != null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = spec
            chain.proceed(args)
        }
    }
}
