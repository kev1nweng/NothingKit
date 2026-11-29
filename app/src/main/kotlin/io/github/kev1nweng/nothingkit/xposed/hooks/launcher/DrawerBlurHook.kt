package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Frosted app drawer, layered like [io.github.kev1nweng.nothingkit.xposed.hooks.systemui.ShadeBlurHook]:
 * the drawer's backdrop is the translucent back layer (≈60%, the QS panel's level) over a blurred
 * wallpaper, and its cards (category folders, prediction row, search results) are the content
 * layer. Cards hold icons, which separate themselves, so they get a light 45% tint; the search
 * pill holds text and gets the notification area's 80%.
 *
 * - Launcher3's `BaseDepthControllerImpl` blurs the wallpaper behind the launcher window by state
 *   depth, but Nothing gates it off with a constant (`q9.a.c()`, also read by
 *   `QuickstepLauncher.setupBlurState`), and `reduce_workspace_blur_usage` gives ALL_APPS depth 0.
 *   The gate is opened, ALL_APPS gets AOSP's depth 0.6 (full blur), and `shouldBlur` is limited to
 *   ALL_APPS (current or target) so overview, app launches and edit mode keep Nothing's look.
 * - The backdrop is the `ScrimView`, colored by `AllAppsState.getWorkspaceScrimColor` with
 *   Nothing's opaque neutral; a fully opaque scrim also disables the blur.
 * - Every card background comes from `ta.e.k(Context)` (`all_app_icon_container_panel_bg`).
 * - The Compose `drawer_search_bar` (`DrawerSearchBar`) masks content scrolling under it with an
 *   opaque scrim-colored rect (`kc.i.q`, its `drawWithCache` body). That rect would hide the blur,
 *   so it is skipped and the app list (`NTAllAppsRecyclerView.dispatchDraw`) is clipped at the
 *   search bar's top instead, fading out over [FADE_DP] above it; the pill is
 *   `NTAppsSearchContainerLayout.searchRelativeLayout`'s background, set in `updateSearchBg`.
 */
object DrawerBlurHook : Hook {
    override val feature = Features.DRAWER_BLUR
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val BACKDROP_ALPHA = 0.6f
    private const val CARD_ALPHA = 0.45f
    private const val SEARCH_ALPHA = 0.8f
    private const val ALL_APPS_DEPTH = 0.6f
    private const val FADE_DP = 72

    override fun install(ctx: HookContext) {
        // Nothing's "launcher blur off" constant.
        val gate = ctx.findClassOrNull("q9.a")?.getDeclaredMethod("c")
            ?.takeIf { it.returnType == Boolean::class.javaPrimitiveType && it.parameterCount == 0 }
            ?: error("q9.a.c() not found")
        ctx.module.hook(gate).intercept { false }
        val depthController = ctx.findClass("com.android.quickstep.util.BaseDepthControllerImpl")
        listOf(depthController, ctx.findClass("com.android.launcher3.uioverrides.QuickstepLauncher"))
            .flatMap { it.declaredMethods.asList() }
            .forEach { runCatching { ctx.deoptimize(it) } }

        val launcherState = ctx.findClass("com.android.launcher3.LauncherState")
        val allApps = launcherState.getField("ALL_APPS").get(null)
        val allAppsState = ctx.findClass("com.android.launcher3.uioverrides.states.AllAppsState")
        val activityContext = ctx.findClass("com.android.launcher3.views.ActivityContext")
        ctx.module.hook(allAppsState.getDeclaredMethod("getDepthUnchecked", activityContext))
            .intercept { ALL_APPS_DEPTH }

        // Blur only for the drawer.
        val container = depthController.superclass.declaredFields.plus(depthController.declaredFields)
            .first { it.name == "mContainer" }.apply { isAccessible = true }
        val statefulContainer = ctx.findClass("com.android.launcher3.statemanager.StatefulContainer")
        val getStateManager = statefulContainer.getMethod("getStateManager")
        val stateManager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
        val getState = stateManager.getMethod("getState")
        val getTarget = stateManager.getMethod("getTargetState")
        ctx.module.hook(depthController.getDeclaredMethod("shouldBlur")).intercept { chain ->
            val blur = chain.proceed() as Boolean
            if (!blur) return@intercept false
            val manager = getStateManager.invoke(container.get(chain.thisObject)) ?: return@intercept false
            getState.invoke(manager) === allApps || getTarget.invoke(manager) === allApps
        }

        // Backdrop: Nothing's scrim color at the back-layer alpha.
        val scrimColors = ctx.findClass("com.android.launcher3.views.ScrimColors")
        val background = scrimColors.getMethod("getBackgroundColor")
        val foreground = scrimColors.getMethod("getForegroundColor")
        val scrimCtor = scrimColors.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        ctx.module.hook(allAppsState.getDeclaredMethod("getWorkspaceScrimColor", launcher)).intercept { chain ->
            val colors = chain.proceed() ?: return@intercept null
            val bg = background.invoke(colors) as Int
            scrimCtor.newInstance(withAlpha(bg, BACKDROP_ALPHA), foreground.invoke(colors) as Int)
        }

        // Cards.
        val cards = ctx.findClassOrNull("ta.e")?.declaredMethods?.singleOrNull {
            it.name == "k" && it.parameterTypes.contentEquals(arrayOf(Context::class.java)) &&
                it.returnType == Drawable::class.java
        } ?: error("ta.e.k(Context) not found")
        ctx.module.hook(cards).intercept { chain ->
            (chain.proceed() as Drawable?)?.mutate()?.apply { alpha = (CARD_ALPHA * 255).toInt() }
        }

        // Search bar: drop the opaque mask strip, tint the pill.
        val mask = ctx.findClassOrNull("kc.i")?.declaredMethods?.singleOrNull {
            it.name == "q" && it.parameterCount == 3 && it.parameterTypes[1] == Long::class.javaPrimitiveType &&
                it.parameterTypes[2].name == "androidx.compose.ui.graphics.drawscope.DrawScope"
        } ?: error("DrawerSearchBar mask (kc.i.q) not found")
        // The launcher's Kotlin is obfuscated (Unit is `ve.g0`): take the singleton from the return type.
        val unit = mask.returnType.declaredFields
            .single { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == mask.returnType }
            .apply { isAccessible = true }.get(null)
        ctx.module.hook(mask).intercept { unit }
        val searchLayout = ctx.findClass("com.nothing.launcher.allapps.search.NTAppsSearchContainerLayout")
        val searchBg = searchLayout.getDeclaredField("searchRelativeLayout").apply { isAccessible = true }
        ctx.module.hook(searchLayout.getDeclaredMethod("updateSearchBg")).intercept { chain ->
            chain.proceed()
            (searchBg.get(chain.thisObject) as View?)?.background?.mutate()?.alpha =
                (SEARCH_ALPHA * 255).toInt()
            null
        }
        searchLayout.declaredMethods.forEach { runCatching { ctx.deoptimize(it) } }

        val list = ctx.findClass("com.nothing.launcher.allapps.search.NTAllAppsRecyclerView")
        val searchBars = java.util.WeakHashMap<View, View>()
        val listPos = IntArray(2)
        val barPos = IntArray(2)
        ctx.module.hook(list.getDeclaredMethod("dispatchDraw", Canvas::class.java)).intercept { chain ->
            val view = chain.thisObject as View
            val canvas = chain.args[0] as Canvas
            val bar = searchBars.getOrPut(view) {
                val id = view.resources.getIdentifier("drawer_search_bar", "id", view.context.packageName)
                view.rootView.findViewById(id)
            }
            var bottom = -1
            if (bar != null && bar.isShown) {
                view.getLocationInWindow(listPos)
                bar.getLocationInWindow(barPos)
                bottom = (barPos[1] - listPos[1]).takeIf { it > view.height / 2 && it < view.height } ?: -1
            }
            if (bottom < 0) return@intercept chain.proceed()
            val top = view.scrollY.toFloat()
            val end = top + bottom
            val fade = FADE_DP * view.resources.displayMetrics.density
            val save = canvas.saveLayer(0f, top, view.width.toFloat(), end, null)
            try {
                canvas.clipRect(0f, top, view.width.toFloat(), end)
                chain.proceed()
                fadePaint.shader = LinearGradient(
                    0f, end - fade, 0f, end, 0, 0xFF000000.toInt(), Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, end - fade, view.width.toFloat(), end, fadePaint)
            } finally {
                canvas.restoreToCount(save)
            }
            null
        }
    }

    private val fadePaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }

    private fun withAlpha(color: Int, alpha: Float): Int =
        (color and 0x00FFFFFF) or ((alpha * 255).toInt() shl 24)
}
