package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The shade's "no notifications" hint only fades in.
 *
 * Its content fades by itself (`StackScrollerDecorView.setContentVisible`, 260ms), but the stack
 * also animates its place: dismissing the last notification runs `ExpandableViewState.animateTo`
 * on it, a bouncy spring from wherever it was last laid out. Last shown under the full Quick
 * Settings panel (another stack top), it dropped ≈250px while fading in and overshot by 28px.
 * Its state is applied at once instead, as the stack does when nothing is animating.
 */
object EmptyShadeFadeHook : Hook {
    override val feature = Features.EMPTY_SHADE_FADE

    private const val PKG = "com.android.systemui.statusbar.notification"

    override fun install(ctx: HookContext) {
        val state = ctx.findClass("$PKG.stack.ExpandableViewState")
        val props = ctx.findClass("$PKG.stack.AnimationProperties")
        // With an icon (`Flags.showIconInEmptyShade`, on here) or text only.
        val hints = listOf("EmptyShadeIconView", "EmptyShadeView")
            .mapNotNull { ctx.findClassOrNull("$PKG.emptyshade.ui.view.$it") }
        check(hints.isNotEmpty()) { "No empty shade view" }
        val apply = ctx.findClass("$PKG.stack.ViewState").getMethod("applyToView", View::class.java)
        ctx.module.hook(state.getDeclaredMethod("animateTo", View::class.java, props)).intercept { chain ->
            val view = chain.getArg(0)
            if (hints.none { it.isInstance(view) }) return@intercept chain.proceed()
            runCatching { apply.invoke(chain.thisObject, view) }.fold(
                onSuccess = { null },
                onFailure = { ctx.logError("Empty shade hint failed", it); chain.proceed() },
            )
        }
        ctx.log("Empty shade hint hook installed")
    }
}
