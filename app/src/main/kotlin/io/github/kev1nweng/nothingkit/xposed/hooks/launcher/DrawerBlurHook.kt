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
 * - ALL_APPS lists the hotseat (with its search box) as a visible element; it is removed so the
 *   hotseat fades out with the transition instead of vanishing when it settles.
 * - Every card background comes from `ta.e.k(Context)` (`all_app_icon_container_panel_bg`).
 * - The Compose `drawer_search_bar` (`DrawerSearchBar`) masks content scrolling under it with an
 *   opaque scrim-colored rect (`kc.i.q`, its `drawWithCache` body). That rect would hide the blur,
 *   so it is skipped; instead the drawer container (`ActivityAllAppsContainerView.dispatchDraw`,
 *   outside the list's stretch overscroll) erases the list from [MASK_GAP_DP] above the bar, with a
 *   [FADE_DP] fade above that which fades away as the list's last item reaches it; the pill is
 *   `NTAppsSearchContainerLayout.searchRelativeLayout`'s background, set in `updateSearchBg`.
 */
object DrawerBlurHook : Hook {
    override val feature = Features.DRAWER_BLUR
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val BACKDROP_ALPHA = 0.6f
    private const val CARD_ALPHA = 0.45f
    private const val SEARCH_ALPHA = 0.8f
    private const val ALL_APPS_DEPTH = 0.6f
    private const val MASK_GAP_DP = 8
    private const val FADE_DP = 48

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

        // Nothing keeps the hotseat (element bit 1, which also drives the workspace's alpha) visible in
        // ALL_APPS behind its opaque scrim and drops it only when the state settles; fade it with the
        // drawer instead. Bit 2 is the app list's own (AllAppsTransitionController); leave it.
        val uiState = ctx.findClass("com.android.launcher3.LauncherUiState")
        ctx.module.hook(allAppsState.getDeclaredMethod("getVisibleElements", uiState)).intercept { chain ->
            (chain.proceed() as Int) and 1.inv()
        }

        // Blur only for the drawer.
        val container = depthController.superclass.declaredFields.plus(depthController.declaredFields)
            .first { it.name == "mContainer" }.apply { isAccessible = true }
        val statefulContainer = ctx.findClass("com.android.launcher3.statemanager.StatefulContainer")
        val getStateManager = statefulContainer.getMethod("getStateManager")
        val stateManager = ctx.findClass("com.android.launcher3.statemanager.StateManager")
        val getState = stateManager.getMethod("getState")
        val getTarget = stateManager.getMethod("getTargetState")
        val getStable = stateManager.getMethod("getCurrentStableState")
        ctx.module.hook(depthController.getDeclaredMethod("shouldBlur")).intercept { chain ->
            val blur = chain.proceed() as Boolean
            if (!blur) return@intercept false
            val manager = getStateManager.invoke(container.get(chain.thisObject)) ?: return@intercept false
            // Stable state too: closing from the drawer, state and target are already NORMAL.
            getState.invoke(manager) === allApps || getTarget.invoke(manager) === allApps ||
                getStable.invoke(manager) === allApps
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

        val recycler = ctx.findClass(recyclerView)
        childPosition = recycler.getMethod("getChildAdapterPosition", View::class.java)
        getAdapter = recycler.getMethod("getAdapter")
        itemCount = getAdapter.returnType.getMethod("getItemCount")
        // Scrolling redraws only the list's own display list; redraw the container too so the fade
        // strength follows.
        val appsListClass = ctx.findClass("com.nothing.launcher.allapps.search.NTAllAppsRecyclerView")
        ctx.module.hook(recycler.getDeclaredMethod("dispatchOnScrolled", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType))
            .intercept { chain ->
                val result = chain.proceed()
                if (appsListClass.isInstance(chain.thisObject)) ((chain.thisObject as View).parent as? View)?.invalidate()
                result
            }
        // The list's bottom edge: faded out [MASK_GAP_DP] above the search bar. Drawn by the drawer
        // container, so the list's stretch overscroll (which scales the list's own drawing) leaves
        // it in place; it fades away as the list reaches its end.
        val drawerView = ctx.findClass("com.android.launcher3.allapps.ActivityAllAppsContainerView")
        val views = java.util.WeakHashMap<View, Pair<View?, View?>>()
        val listPos = IntArray(2)
        val barPos = IntArray(2)
        val hostPos = IntArray(2)
        ctx.module.hook(drawerView.getDeclaredMethod("dispatchDraw", Canvas::class.java)).intercept { chain ->
            val host = chain.thisObject as View
            val canvas = chain.args[0] as Canvas
            val (list, bar) = views.getOrPut(host) {
                fun find(root: View, name: String) =
                    root.findViewById<View>(host.resources.getIdentifier(name, "id", host.context.packageName))
                find(host, "apps_list_view") to find(host.rootView, "drawer_search_bar")
            }
            if (list == null || bar == null || !list.isShown || !bar.isShown) return@intercept chain.proceed()
            host.getLocationInWindow(hostPos)
            list.getLocationInWindow(listPos)
            bar.getLocationInWindow(barPos)
            val density = host.resources.displayMetrics.density
            val left = (listPos[0] - hostPos[0]).toFloat()
            val right = left + list.width
            val listBottom = (listPos[1] - hostPos[1] + list.height).toFloat()
            val edge = barPos[1] - hostPos[1] - MASK_GAP_DP * density
            if (edge <= listPos[1] - hostPos[1] || edge >= listBottom) return@intercept chain.proceed()
            val fade = FADE_DP * density
            // Fade strength from the scroll distance left: RecyclerView ends with the last item's
            // bottom at its content bottom (height − paddingBottom). Measured from the laid-out item,
            // since the scroll range is only an estimate.
            val strength = lastItemBottom(list)?.let { bottom ->
                ((bottom - (list.height - list.paddingBottom)) / fade).coerceIn(0f, 1f)
            } ?: 1f
            val save = canvas.saveLayer(null, null)
            try {
                chain.proceed()
                if (strength > 0f) {
                    erasePaint.shader = LinearGradient(
                        0f, edge - fade, 0f, edge, 0, ((strength * 255).toInt() shl 24), Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(left, edge - fade, right, edge, erasePaint)
                }
                erasePaint.shader = null
                erasePaint.color = 0xFF000000.toInt()
                // Down to the container's bottom: items also draw past the list's own bottom edge.
                canvas.drawRect(left, edge, right, host.height.toFloat(), erasePaint)
            } finally {
                canvas.restoreToCount(save)
            }
            null
        }
    }

    private val erasePaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private val recyclerView = "androidx.recyclerview.widget.RecyclerView"
    private lateinit var childPosition: java.lang.reflect.Method
    private lateinit var getAdapter: java.lang.reflect.Method
    private lateinit var itemCount: java.lang.reflect.Method

    /** Bottom of the list's last adapter item in list coordinates, or null when it isn't laid out. */
    private fun lastItemBottom(list: View): Float? {
        val group = list as android.view.ViewGroup
        val adapter = getAdapter.invoke(list) ?: return null
        val last = (itemCount.invoke(adapter) as Int) - 1
        for (i in group.childCount - 1 downTo 0) {
            val child = group.getChildAt(i)
            if (childPosition.invoke(list, child) as Int == last) return child.bottom + child.translationY
        }
        return null
    }

    private fun withAlpha(color: Int, alpha: Float): Int =
        (color and 0x00FFFFFF) or ((alpha * 255).toInt() shl 24)
}
