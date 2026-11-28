package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ComposeReflect

/**
 * Nothing OS 5.0 (Android 17) renders every lockscreen element through
 * `LockscreenScopeImpl.LockscreenElement(key: Key, modifier: Modifier)`.
 * This lets a hook rewrite the Modifier of specific elements, identified by their ElementKey.
 */
internal object LockscreenElements {
    private const val PKG = "com.android.systemui.keyguard.ui.composable.elements"
    private const val KEYS = "com.android.systemui.plugins.keyguard.ui.composable.elements.LockscreenElementKeys"

    /** Reads `LockscreenElementKeys[.Nested].INSTANCE.getX()`. */
    fun key(ctx: HookContext, getter: String, nested: String? = null): Any {
        val cls = ctx.findClass(if (nested == null) KEYS else "$KEYS\$$nested")
        val instance = cls.getField("INSTANCE").get(null)
        return cls.getMethod(getter).invoke(instance)!!
    }

    /**
     * Rewrites the Modifier of elements whose key is in [keys]. [transform] returns the new
     * Modifier, or null to leave the element untouched.
     */
    fun hookModifier(
        ctx: HookContext,
        keys: () -> Set<Any>,
        transform: (compose: ComposeReflect, modifier: Any) -> Any?,
    ) {
        val compose = ComposeReflect(ctx.classLoader)
        val method = ctx.findClass("$PKG.LockscreenScopeImpl").getDeclaredMethod(
            "LockscreenElement",
            ctx.findClass("com.android.compose.animation.scene.Key"),
            ctx.findClass("androidx.compose.ui.Modifier"),
            ctx.findClass("androidx.compose.runtime.Composer"),
            Int::class.javaPrimitiveType,
        )
        // Call sites: keep them interpreted so the hook isn't bypassed by devirtualization/inlining.
        ctx.findClass("$PKG.LockscreenLowerRegionElementProvider\$LowerRegionElement").declaredMethods
            .filter { it.name == "ShortcutElement" || it.name == "LockscreenElement" }
            .forEach(ctx::deoptimize)

        val targetKeys by lazy(keys)
        ctx.module.hook(method).intercept { chain ->
            val modifier = chain.getArg(1)
            if (chain.getArg(0) !in targetKeys || !compose.isModifier(modifier)) {
                return@intercept chain.proceed()
            }
            val replaced = transform(compose, modifier!!) ?: return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[1] = replaced
            chain.proceed(args)
        }
    }
}
