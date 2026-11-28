package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ComposeReflect

/**
 * The bouncer's primary status message ("输入数字密码", "PIN 码错误"…) is drawn by a Compose lambda
 * in `ComposableSingletons$BouncerContentKt` as `Text(fontSize = 14.sp, style = bodyLarge)`,
 * switching to Nothing's `NTIsolatedMarqueeText` (also 14sp) when it overflows one line.
 *
 * While that lambda runs, swap the font size passed to those two calls.
 */
object BouncerMessageSizeHook : Hook {
    override val feature = Features.BOUNCER_MESSAGE_SIZE

    const val FONT_SIZE_SP = 20f

    private const val SINGLETONS = "com.android.systemui.bouncer.ui.composable.ComposableSingletons\$BouncerContentKt"
    // Primary message lambda (Crossfade label "Bouncer primary message") on Nothing OS 5.0.
    private const val PRIMARY_MESSAGE_LAMBDA = "lambda__249896952\$lambda\$9"
    private const val MARQUEE_KT = "com.nothing.systemui.qs.workspace.workspace.NTIsolatedMarqueeKt"

    private val ORIGINAL_SIZE = ComposeReflect.sp(14f)
    private val NEW_SIZE = ComposeReflect.sp(FONT_SIZE_SP)

    /** Non-zero while the primary message lambda is composing on this thread. */
    private val depth = ThreadLocal.withInitial { 0 }

    override fun install(ctx: HookContext) {
        val compose = ComposeReflect(ctx.classLoader)
        val stringClass = String::class.java

        val lambda = ctx.findClass(SINGLETONS).declaredMethods.single { it.name == PRIMARY_MESSAGE_LAMBDA }
        val text = ctx.findClass("androidx.compose.material3.TextKt").declaredMethods.single {
            it.name == "Text-Nvy7gAk" && it.parameterTypes.firstOrNull() == stringClass
        }
        val marquee = ctx.findClass(MARQUEE_KT).declaredMethods.single { it.name == "NTIsolatedMarqueeText-Y2L_72g" }

        ctx.module.hook(lambda).intercept { chain ->
            depth.set(depth.get() + 1)
            try {
                chain.proceed()
            } finally {
                depth.set(depth.get() - 1)
            }
        }

        // Text(text, modifier, color, autoSize, fontSize: TextUnit, …)
        ctx.module.hook(text).intercept { chain ->
            if (depth.get() == 0 || chain.getArg(4) != ORIGINAL_SIZE) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[4] = NEW_SIZE
            chain.proceed(args)
        }

        // NTIsolatedMarqueeText(text, color, style: TextStyle, …)
        ctx.module.hook(marquee).intercept { chain ->
            val style = chain.getArg(2)
            if (depth.get() == 0 || style == null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = compose.textStyleWithFontSize(style, NEW_SIZE)
            chain.proceed(args)
        }
    }
}
