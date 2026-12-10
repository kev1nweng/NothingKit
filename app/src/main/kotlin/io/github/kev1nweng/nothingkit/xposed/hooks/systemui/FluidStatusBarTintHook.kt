package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.os.SystemClock
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The status bar's icons take an opening app's colors in a tint animation WindowManager asks for
 * with the launch (`appTransitionStarting(display, startTime, duration)`: start = the launcher's
 * status bar delay, duration AOSP's constant 120ms, most of it in the first ≈50ms of
 * LINEAR_OUT_SLOW_IN). Under the fluid window that read as a cut. A delayed start only comes from
 * a launcher launch (others pass 0), so those get a longer tint; [FluidWindowHook] sets the delay
 * so its middle falls where the window reaches the bar.
 */
object FluidStatusBarTintHook : Hook {
    override val feature = Features.LAUNCHER_FLUID_WINDOW
    override val targets = setOf(Packages.SYSTEM_UI)

    private const val TINT_MS = 280L
    private const val MIN_DELAY_MS = 20L

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass("com.android.systemui.statusbar.phone.LightBarTransitionsController")
        val starting = controller.declaredMethods.single { it.name == "appTransitionStarting" && it.parameterCount == 4 }
        ctx.module.hook(starting).intercept { chain ->
            val start = chain.getArg(1) as Long
            if (start - SystemClock.uptimeMillis() > MIN_DELAY_MS && (chain.getArg(2) as Long) < TINT_MS) {
                val args = chain.args.toTypedArray()
                args[2] = TINT_MS
                chain.proceed(args)
            } else {
                chain.proceed()
            }
        }
    }
}
