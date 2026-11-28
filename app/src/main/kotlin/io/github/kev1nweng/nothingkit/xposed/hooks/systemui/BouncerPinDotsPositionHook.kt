package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ComposeReflect

/**
 * The upper half of Nothing's standard bouncer (`BouncerContentKt.StandardLayout$lambda$14`) is
 * a Column of: DynamicSpacer(67dp + margin), StatusMessage, DynamicSpacer(96dp, or 64dp on short
 * screens), OutputArea (the PIN dots). The keypad is stacked right below it, so the dots end up
 * far below the message and right above the keypad.
 *
 * Shrinking that spacer would drag the keypad up too, so instead this keeps the layout and
 * draws OutputArea higher with an offset, leaving [GAP_DP] between message and dots.
 */
object BouncerPinDotsPositionHook : Hook {
    override val feature = Features.BOUNCER_PIN_DOTS_POSITION

    const val GAP_DP = 16f

    private const val BOUNCER_CONTENT = "com.android.systemui.bouncer.ui.composable.BouncerContentKt"

    /** State of the PIN top-half lambda currently composing on this thread, or null. */
    private class Pass {
        var spacers = 0
        var gapDp = 0f
    }

    private val pass = ThreadLocal<Pass?>()

    override fun install(ctx: HookContext) {
        val compose = ComposeReflect(ctx.classLoader)
        val methods = ctx.findClass(BOUNCER_CONTENT).declaredMethods
        val top = methods.single { it.name == "StandardLayout\$lambda\$14" }
        val spacer = methods.single { it.name == "DynamicSpacer-ziNgDLE" }
        val output = methods.single { it.name == "OutputArea" && it.parameterCount == 6 }
        // Both are small private composables; make sure the calls aren't inlined away.
        ctx.deoptimize(top)

        ctx.module.hook(top).intercept { chain ->
            val viewModel = chain.getArg(0)
            val auth = runCatching {
                viewModel!!.javaClass.getMethod("getAuthMethodViewModel").invoke(viewModel)
            }.getOrNull()
            if (auth?.javaClass?.simpleName != "PinBouncerViewModel") return@intercept chain.proceed()
            val outer = pass.get()
            pass.set(Pass())
            try {
                chain.proceed()
            } finally {
                pass.set(outer)
            }
        }

        // DynamicSpacer(columnScope, height: Dp, composer, changed): #1 is message → dots.
        ctx.module.hook(spacer).intercept { chain ->
            val p = pass.get() ?: return@intercept chain.proceed()
            if (p.spacers++ == 1) p.gapDp = chain.getArg(1) as Float
            chain.proceed()
        }

        // OutputArea(contentScope, viewModel, modifier, composer, changed, default)
        ctx.module.hook(output).intercept { chain ->
            val p = pass.get()
            val shift = (p?.gapDp ?: 0f) - GAP_DP
            val modifier = chain.getArg(2)
            if (shift <= 0f || modifier == null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = compose.offset(modifier, 0f, -shift)
            chain.proceed(args)
        }
    }
}
