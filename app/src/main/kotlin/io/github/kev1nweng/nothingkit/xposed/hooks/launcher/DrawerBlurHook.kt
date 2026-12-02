package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.content.res.Resources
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
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim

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
 *   The gate is opened ([LauncherBlurGate]), ALL_APPS gets AOSP's depth 0.6 (full blur), and
 *   `shouldBlur` is limited to ALL_APPS unless [AppTransitionBlurHook] is on too.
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
 * - With GLASS_RIM on, cards and Essential Search's panels get the glass rim: card drawables are
 *   marked and rimmed after their own `draw`, along `getOutline`; the Compose panels are found by
 *   their fill color (the panel colors this hook returns) in `BaseRecordingCanvas.drawRoundRect`.
 */
object DrawerBlurHook : Hook {
    override val feature = Features.DRAWER_BLUR
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val BACKDROP_ALPHA = 0.6f
    private const val CARD_ALPHA = 0.45f
    private const val SEARCH_ALPHA = 0.8f
    private const val HIGHLIGHT_ALPHA = CARD_ALPHA
    private const val ALL_APPS_DEPTH = 0.6f
    private const val MASK_GAP_DP = 8
    private const val FADE_DP = 48

    override fun install(ctx: HookContext) {
        // Nothing's "launcher blur off" constant, and blur only for the drawer.
        LauncherBlurGate.install(ctx, forDrawer = true)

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
        // `ta.e.k(Context)` on this build: getDrawable(R.drawable.all_app_icon_container_panel_bg).
        val cardResults = ctx.dex(DexQueries.DRAWER_CARDS)
        val cards = cardResults.method("cards")
        runCatching { ctx.deoptimizeCallers(cardResults) }
            .onFailure { ctx.logError("Drawer card callers not deoptimized", it) }
        ctx.module.hook(cards).intercept { chain ->
            (chain.proceed() as Drawable?)?.mutate()?.apply {
                alpha = (CARD_ALPHA * 255).toInt()
                rimDrawable(ctx, this)
            }
        }

        // Opaque panels drawn from colors (Essential Search's answer card and result groups, the
        // drawer list's panels): the cards' alpha. Optional: older builds may not have them.
        runCatching {
            val panels = ctx.dex(DexQueries.SEARCH_CARDS)
            runCatching { ctx.deoptimizeCallers(panels) }
                .onFailure { ctx.logError("Search card color callers not deoptimized", it) }
            listOf("content", "item").forEach { name ->
                ctx.module.hook(panels.method(name)).intercept { chain ->
                    withAlpha(chain.proceed() as Int, CARD_ALPHA).also { rimColors.add(it) }
                }
            }
            hookPanelRims(ctx)
        }.onFailure { ctx.logError("Search card colors not found; Essential Search cards stay opaque", it) }

        // The highlighted (selected / top) search result: Compose `colorResource` →
        // `ResourcesCompat.getColor` (the framework `Resources.getColor` below it is inlined).
        // It is drawn over its group's card, so the cards' alpha already reads ≈70% covered, and
        // its darker color keeps it apart.
        runCatching {
            val highlight = ctx.findClass("com.android.launcher3.R\$color")
                .getField("search_result_item_high_light_color").getInt(null)
            val compat = ctx.findClass("androidx.core.content.res.ResourcesCompat").getMethod(
                "getColor", android.content.res.Resources::class.java, Int::class.javaPrimitiveType,
                android.content.res.Resources.Theme::class.java,
            )
            ctx.module.hook(compat).intercept { chain ->
                val color = chain.proceed() as Int
                if (chain.getArg(1) == highlight) withAlpha(color, HIGHLIGHT_ALPHA) else color
            }
            ctx.findClassOrNull("androidx.compose.ui.res.ColorResources_androidKt")?.declaredMethods
                ?.filter { it.name == "colorResource" }?.forEach { ctx.deoptimize(it) }
        }.onFailure { ctx.logError("Search highlight color not found; it stays opaque", it) }

        // Search bar: drop the opaque mask strip, tint the pill.
        // `kc.i.q` on this build: DrawerSearchBar's onDrawBehind { drawRect(color, …) } lambda.
        val mask = ctx.dex(DexQueries.SEARCH_MASK).method("mask")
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

    // Glass rim (with GLASS_RIM on): card drawables are marked and get the rim after
    // their own draw, along their outline; Essential Search's Compose panels are rounded rects
    // filled with the panel colors above, so the rim follows each such drawRoundRect.
    private val rimmed = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Drawable, Boolean>())
    private val rimColors = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val hookedDraws = mutableSetOf<java.lang.reflect.Method>()
    private val rimOutline = android.graphics.Outline()
    private val rimRect = android.graphics.Rect()
    private val rimRadii = FloatArray(8)

    private fun rimDrawable(ctx: HookContext, drawable: Drawable) {
        rimmed.add(drawable)
        val draw = generateSequence<Class<*>>(drawable.javaClass) { it.superclass }
            .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod("draw", Canvas::class.java) }.getOrNull() } ?: return
        if (!hookedDraws.add(draw)) return
        ctx.module.hook(draw).intercept { chain ->
            val result = chain.proceed()
            val self = chain.thisObject as Drawable
            if (GlassRim.enabled && self in rimmed) runCatching { drawableRim(chain.args[0] as Canvas, self) }
            result
        }
    }

    private fun drawableRim(canvas: Canvas, drawable: Drawable) {
        rimOutline.setEmpty()
        drawable.getOutline(rimOutline)
        val radius: Float
        if (rimOutline.getRect(rimRect)) {
            radius = rimOutline.radius
        } else {
            rimRect.set(drawable.bounds)
            radius = 0f
        }
        if (rimRect.isEmpty) return
        rimRadii.fill(radius)
        GlassRim.draw(
            canvas, Resources.getSystem().displayMetrics.density, GlassRim.isDarkSystem(),
            rimRect.left.toFloat(), rimRect.top.toFloat(), rimRect.right.toFloat(), rimRect.bottom.toFloat(), rimRadii,
        )
    }

    private fun hookPanelRims(ctx: HookContext) {
        val roundRect = Class.forName("android.graphics.BaseRecordingCanvas").getDeclaredMethod(
            "drawRoundRect", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Paint::class.java,
        )
        val radii = FloatArray(8)
        ctx.module.hook(roundRect).intercept { chain ->
            val result = chain.proceed()
            val paint = chain.args[6] as Paint
            if (GlassRim.enabled && paint.shader == null && paint.style == Paint.Style.FILL && paint.color in rimColors) {
                val a = chain.args
                radii.fill(a[4] as Float)
                GlassRim.draw(
                    chain.thisObject as Canvas, Resources.getSystem().displayMetrics.density, GlassRim.isDarkSystem(),
                    a[0] as Float, a[1] as Float, a[2] as Float, a[3] as Float, radii,
                )
            }
            result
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
