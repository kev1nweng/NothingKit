package io.github.kev1nweng.nothingkit.xposed.hooks.ime

import android.content.res.Configuration
import android.content.res.Resources
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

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
 * inlined into its callers, so the controller's methods are deoptimized.
 */
object ImeHideKeyboardButtonHook : Hook {
    override val feature = Features.IME_HIDE_KEYBOARD_BUTTON

    private const val NAVBAR_FLAG_VOICE_INPUT = 1024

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
            val night = Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            if (night) 0f else 1f
        }
        controller.declaredMethods.forEach { ctx.deoptimize(it) }
    }
}
