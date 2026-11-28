package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.util.DisplayMetrics
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import kotlin.math.roundToInt

/**
 * Nothing OS 5.0 PIN pad (`PinBouncerKt`):
 * - digits are 80dp circular buttons, but Nothing passes `Color.Transparent` as their
 *   container color, so nothing shows they are buttons;
 * - `VerticalGrid(columns = 3, verticalSpacing = 12dp, horizontalSpacing = 45dp)` makes each
 *   digit sit in a wide, short slot and the whole pad very wide.
 *
 * Gives digit buttons a translucent circle and uses the same spacing on both axes.
 */
object BouncerPinPadStyleHook : Hook {
    override val feature = Features.BOUNCER_PIN_PAD_STYLE

    const val SPACING_DP = 20f
    /** White at 15%, packed as a Compose sRGB `Color` (argb in the upper 32 bits). */
    private const val BUTTON_COLOR = 0x26FFFFFFL shl 32

    private const val PIN_BOUNCER = "com.android.systemui.bouncer.ui.composable.PinBouncerKt"
    private const val GRIDS = "com.android.compose.grid.GridsKt"

    /** Non-zero while PinPadContent is composing on this thread. */
    private val depth = ThreadLocal.withInitial { 0 }

    override fun install(ctx: HookContext) {
        val pin = ctx.findClass(PIN_BOUNCER)
        val content = pin.declaredMethods.single { it.name == "PinPadContent-EUb7tLY" }
        // DigitButton(digit, enabled, onClicked, onPointerDown, scaling, animate, containerColor: Color, …)
        val digit = pin.declaredMethods.single { it.name == "DigitButton-3EhgFcU" }
        // VerticalGrid(columns, modifier, verticalSpacing: Dp, verticalSpacingPx: Int?,
        //              horizontalSpacing: Dp, horizontalSpacingPx: Int?, …)
        val grid = ctx.findClass(GRIDS).declaredMethods.single { it.name == "VerticalGrid-K4TaLZ0" }

        // PinPad uses DENSITY_DEVICE_STABLE for its own sizes; match it for the pixel values.
        val stableDensity = DisplayMetrics.DENSITY_DEVICE_STABLE / 160f
        val spacingPx = (SPACING_DP * stableDensity).roundToInt()

        ctx.module.hook(content).intercept { chain ->
            depth.set(depth.get() + 1)
            try {
                chain.proceed()
            } finally {
                depth.set(depth.get() - 1)
            }
        }

        ctx.module.hook(grid).intercept { chain ->
            if (depth.get() == 0 || chain.getArg(0) != 3) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = SPACING_DP
            args[3] = spacingPx
            args[4] = SPACING_DP
            args[5] = spacingPx
            chain.proceed(args)
        }

        ctx.module.hook(digit).intercept { chain ->
            val args = chain.args.toTypedArray()
            args[6] = BUTTON_COLOR
            chain.proceed(args)
        }
    }
}
