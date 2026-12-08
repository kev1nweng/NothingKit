package io.github.kev1nweng.nothingkit.xposed.hooks.ime

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.Collections
import java.util.WeakHashMap

/**
 * In gesture nav the bar under the keyboard (back / hide keyboard on the left, IME switcher on the
 * right) is drawn by the framework inside the IME's own process:
 * `android.inputmethodservice.NavigationBarController` → `navigationbar.NavigationBarView`. Nothing
 * turns its back button (`input_method_nav_back`, key code BACK) into Essential Voice while that
 * setting is on: the system sends nav button flag 128, the view gets navbar flag 1024, and
 * `getBackDrawable` returns `zzz_voice_input_icon`, which `KeyButtonView` sends to
 * `NtWindowManager.startVoiceInput` instead of BACK. Clearing 1024 in `setNavbarFlags` brings back
 * AOSP's down arrow and its BACK key, which the IME takes to hide itself.
 *
 * The buttons' tint comes from `calculateTargetDarkIntensity(appearance, legacyBackground)`: dark
 * icons when the IME window asks for a light navigation bar. WeChat's keyboard asks for one in dark
 * mode too, so the icons were dark on its dark background; they follow the system's dark mode
 * instead (the legacy black background still gets light icons). That static helper is tiny and
 * inlined into its callers, so the controller's methods are deoptimized. The framework only
 * recomputes the tint when the bar is set up or the IME's appearance changes, and dark mode is
 * not one of its inputs: switched with a keyboard process alive (WeChat's keyboard never changes
 * its appearance; the "auto" schedule switches by itself), the icons kept the old mode's color
 * until the process restarted. So a dark mode change re-runs `onSystemBarAppearanceChanged` with
 * the current appearance on every live controller.
 */
object ImeHideKeyboardButtonHook : Hook {
    override val feature = Features.IME_HIDE_KEYBOARD_BUTTON

    private const val NAVBAR_FLAG_VOICE_INPUT = 1024

    /** Live controllers (one per input method service). */
    private val controllers = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))
    @Volatile private var callbacksRegistered = false
    @Volatile private var night: Boolean? = null

    override fun install(ctx: HookContext) {
        val view = ctx.findClass("android.inputmethodservice.navigationbar.NavigationBarView")
        ctx.hookMethod(view, "setNavbarFlags", Int::class.javaPrimitiveType!!) { chain ->
            val args = chain.args.toTypedArray()
            args[0] = (args[0] as Int) and NAVBAR_FLAG_VOICE_INPUT.inv()
            chain.proceed(args)
        }

        val controller = ctx.findClass("android.inputmethodservice.NavigationBarController")
        ctx.hookMethod(
            controller, "calculateTargetDarkIntensity",
            Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
        ) { chain ->
            if (chain.getArg(1) == true) return@hookMethod chain.proceed() // legacy black background
            if (isNight(Resources.getSystem().configuration)) 0f else 1f
        }
        controller.declaredMethods.forEach { ctx.deoptimize(it) }

        val appearanceField = controller.getDeclaredField("mAppearance").apply { isAccessible = true }
        val retint = controller.getDeclaredMethod("onSystemBarAppearanceChanged", Int::class.javaPrimitiveType!!)
            .apply { isAccessible = true }
        controller.declaredConstructors.forEach { c ->
            ctx.module.hook(c).intercept { chain ->
                chain.proceed().also {
                    val self = chain.thisObject ?: return@also
                    controllers.add(self)
                    runCatching { watchDarkMode(ctx, appearanceField, retint) }
                        .onFailure { ctx.logError("IME nav bar: dark mode not watched", it) }
                }
            }
        }
    }

    /** Re-tints every live bar when dark mode flips (main thread, like the framework's own calls). */
    @Synchronized
    private fun watchDarkMode(
        ctx: HookContext,
        appearanceField: java.lang.reflect.Field,
        retint: java.lang.reflect.Method,
    ) {
        if (callbacksRegistered) return
        // The controller is built in the service's field initializer, before it has a base context.
        val app = runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Context?
        }.getOrNull() ?: return
        callbacksRegistered = true
        night = isNight(app.resources.configuration)
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                val n = isNight(newConfig)
                if (n == night) return
                night = n
                val live = synchronized(controllers) { controllers.toList() }
                live.forEach { c ->
                    runCatching { retint.invoke(c, appearanceField.getInt(c)) }
                        .onFailure { ctx.logError("IME nav bar: re-tint failed", it) }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    private fun isNight(config: Configuration) =
        config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
}
