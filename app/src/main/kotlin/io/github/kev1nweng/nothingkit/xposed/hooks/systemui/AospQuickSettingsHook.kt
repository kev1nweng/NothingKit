package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.res.Configuration
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.HostText
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ExpoSettle
import io.github.kev1nweng.nothingkit.xposed.util.DualShade
import io.github.kev1nweng.nothingkit.xposed.util.HostResources
import io.github.kev1nweng.nothingkit.xposed.util.TilePacking
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.pow

/**
 * Nothing's quick settings plug into AOSP 17's QS framework: `PanelsModuleBase` provides
 * Nothing's `NTPagedGridLayout` / `NTInfiniteGridLayout` as the `GridLayout`s that
 * `TileGridViewModel` hands to the shade scenes, and the scenes only draw Nothing's workspace when
 * the grid is an `NTPagedGridLayout`. `NTInfiniteGridLayout` wraps AOSP's own
 * `InfiniteGridLayout` (`delegate`), so this hands that to `TileGridViewModel` instead. The
 * collapsed shade then falls back to AOSP's `QuickQuickSettings` by itself.
 *
 * The expanded QS scene has no such fallback: Nothing removed AOSP's tile grid from
 * `QuickSettingsContent` and only reserves its height with `QuickSettingsChromeGridSlot` (an empty
 * spacer in a Column, under Nothing's workspace overlay). That slot is replaced by AOSP's
 * `TileGridKt.TileGrid(contentScope, tileGridViewModel)`, with the scope and view model taken from
 * the enclosing `QuickSettingsContent`, followed by an edit button that opens AOSP's tile editor
 * (`EditModeViewModel.startEditing`; its `EditMode` is still in the QS scene).
 *
 * Both grids get narrow side margins ([SIDE_PADDING_DP]) instead of lining up with the header,
 * and the brightness slider, which Nothing sizes to its own grid width, is widened to match.
 * Tiles take Nothing's corner radius (`qs_large_corner_radius`) instead of AOSP's pill / 24dp, and
 * large tiles' icon backgrounds a concentric one.
 *
 * Collapsing the shade while QS → shade is still running keeps the QS scene composed under the
 * newer shade → gone transition, which would draw the full grid squished over the home screen;
 * the grid is hidden while the latest transition no longer involves the QS scene.
 */
object AospQuickSettingsHook : Hook {
    override val feature = Features.AOSP_QUICK_SETTINGS

    /** Side margin of the expanded grid and brightness slider. */
    private const val SIDE_PADDING_DP = 16f

    /** Extra room below the status bar / header in the collapsed shade (already inset 16dp). */
    private const val QQS_TOP_PADDING_DP = 12f
    private const val GRID_TOP_PADDING_DP = 8f

    /** The split shade covers the top ~11dp of its QS column (under the header). */
    private const val SPLIT_GRID_TOP_PADDING_DP = 16f
    /** Extra start inset of the split shade's QS column, matching the notifications' end inset. */
    private const val SPLIT_START_INSET_DP = 30f
    private const val INFINITE_GRID_LAYOUT = "com.android.systemui.qs.panels.ui.compose.infinitegrid.InfiniteGridLayout"
    private const val SLIDER_GROUP_KEY = 0x4e4b534c // "NKSL"

    /** Nothing's slider tiles (`slider_brightness`, `slider_volume`): one column, two rows. */
    private const val SLIDER_PREFIX = "slider_"

    /** Specs of the empty cells that keep room for a slider's second row. */
    private const val GAP_PREFIX = "nothingkit_gap_"


    /** Set by [GlassRimHook]: a modifier drawing the glass rim along a Compose `Shape`. */
    @Volatile var shapeRim: ((shape: Any) -> Any)? = null
    private const val BRIGHTNESS_VERTICAL_PADDING_DP = 4f
    // AOSP: 72dp tile, 56dp toggle target inset 8dp, 6dp icon-label gap. Only the gap is widened.
    private const val NT_GRID_COLUMNS = 4
    private const val NT_GRID_ROWS = 4
    private const val TILE_LABEL_GAP_DP = 12f
    private const val PAGER_DOTS_PADDING_DP = 8f
    /** Tiles whose tops are this close (px) are in the same row. */
    private const val ROW_TOLERANCE_PX = 4f
    /** (56dp toggle target - 28dp large-tile icon) / 2. */
    private const val SINGLE_TARGET_LABEL_SHIFT_DP = 14f

    private const val QS_SCENE = "com.android.systemui.qs.ui.composable.QuickSettingsSceneKt"
    private const val QS_SCENE_CLASS = "com.android.systemui.qs.ui.composable.QuickSettingsScene"
    private const val NT_INFINITE = "com.nothing.systemui.qs.panels.ui.compose.infinitegrid.NTInfiniteGridLayout"
    private const val INFINITE_GRID = "com.android.systemui.qs.panels.ui.compose.infinitegrid"
    private const val TILE_DEFAULTS = "$INFINITE_GRID.CommonTileDefaults"

    /** Whether `QuickSettingsContent` is composing on this thread. */
    private val inQsContent = ThreadLocal<Boolean>()

    override fun install(ctx: HookContext) {
        val cl = ctx.classLoader
        val gridViewModel = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.TileGridViewModel")
        val ntInfinite = ctx.findClass(NT_INFINITE)
        val delegate = ntInfinite.getDeclaredField("delegate").apply { isAccessible = true }
        val gridLayoutClass = ctx.findClass("com.android.systemui.qs.panels.ui.compose.GridLayout")
        val editModeViewModelClass = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.EditModeViewModel")

        // TileGridViewModel and EditModeViewModel both take (…, gridLayoutMap, …, defaultGridLayout, …);
        // swap Nothing's layouts in both for AOSP's, or the tile editor renders Nothing's (empty) one.
        for (vmClass in listOf(gridViewModel, editModeViewModelClass)) {
            val constructor = vmClass.declaredConstructors.maxBy { it.parameterCount }
            val types = constructor.parameterTypes
            val mapIndex = types.indexOfFirst { Map::class.java.isAssignableFrom(it) }
            val defaultIndex = types.indexOfFirst { it == gridLayoutClass }
            if (mapIndex < 0 || defaultIndex < 0) {
                ctx.logError("${vmClass.simpleName}: grid layout parameters not found")
                continue
            }
            ctx.module.hook(constructor).intercept { chain ->
                val map = chain.getArg(mapIndex) as Map<*, *>
                val aosp = map.values.firstOrNull { ntInfinite.isInstance(it) }?.let { delegate.get(it) }
                if (aosp == null) {
                    ctx.logError("AOSP InfiniteGridLayout not found in ${map.values.map { it?.javaClass?.name }}")
                    return@intercept chain.proceed()
                }
                val args = chain.args.toTypedArray()
                args[mapIndex] = map.mapValues { aosp }
                args[defaultIndex] = aosp
                ctx.log("${vmClass.simpleName}: ${map.values.map { it?.javaClass?.simpleName }} -> ${aosp.javaClass.simpleName}")
                chain.proceed(args)
            }
        }

        runCatching { installSeparateLargeTiles(ctx) }
            .onFailure { ctx.logError("Separate panels share their large tiles with the combined one", it) }
        installLargeTiles(ctx)
        runCatching { installTileOrderPersistence(ctx) }
            .onFailure { ctx.logError("Tile order persistence not installed", it) }
        installEditTiles(ctx)
        installTileLayout(ctx)
        runCatching { installSliderTiles(ctx) }
            .onFailure { ctx.logError("Nothing's slider tiles show as plain tiles", it) }
        runCatching { installSliderEditing(ctx) }
            .onFailure { ctx.logError("Nothing's slider tiles are missing in the editor", it) }
        val paging = installPaging(ctx)

        val float = Float::class.javaPrimitiveType
        val scene = ctx.findClass(QS_SCENE)
        val content = scene.declaredMethods.single { it.name == "QuickSettingsContent" }
        val slot = scene.declaredMethods.single { it.name == "QuickSettingsChromeGridSlot" }
        val tileGrid = ctx.findClass("com.android.systemui.qs.panels.ui.compose.TileGridKt")
            .declaredMethods.single { it.name == "TileGrid" && it.parameterCount == 8 }
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val function0 = ctx.findClass("kotlin.jvm.functions.Function0")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val paddingKt = ctx.findClass("androidx.compose.foundation.layout.PaddingKt")
        val padding = paddingKt.getMethod("padding-VpY3zN4", modifierClass, float, float)
        val paddingAll = paddingKt.getMethod("padding-3ABfNKs", modifierClass, float)
        val padding4 = paddingKt.getMethod("padding-qDBjuR0", modifierClass, float, float, float, float)
        val sizeKt = ctx.findClass("androidx.compose.foundation.layout.SizeKt")
        val fillMaxWidth = sizeKt.getMethod("fillMaxWidth", modifierClass, float)
        val size = sizeKt.getMethod("size-3ABfNKs", modifierClass, float)
        val horizontal = ctx.findClass("androidx.compose.ui.Alignment\$Horizontal")
        val wrapContentWidth = sizeKt.getMethod("wrapContentWidth", modifierClass, horizontal, Boolean::class.javaPrimitiveType)
        val alignmentCompanion = ctx.findClass("androidx.compose.ui.Alignment").getField("Companion").get(null)
        val alignEnd = alignmentCompanion.javaClass.getMethod("getEnd").invoke(alignmentCompanion)
        val alignCenter = alignmentCompanion.javaClass.getMethod("getCenterHorizontally").invoke(alignmentCompanion)
        val graphicsLayer = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerModifierKt")
            .getMethod("graphicsLayer", modifierClass, function1)
        val setAlpha = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope").getMethod("setAlpha", float)
        val setTranslationX = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope").getMethod("setTranslationX", float)
        val shape = ctx.findClass("androidx.compose.ui.graphics.Shape")
        val clip = ctx.findClass("androidx.compose.ui.draw.ClipKt").getMethod("clip", modifierClass, shape)
        val circle = ctx.findClass("androidx.compose.foundation.shape.RoundedCornerShapeKt").getMethod("getCircleShape").invoke(null)
        val role = ctx.findClass("androidx.compose.ui.semantics.Role")
        val clickable = ctx.findClass("androidx.compose.foundation.ClickableKt").getMethod(
            "clickable-XHw0xAI\$default", modifierClass, Boolean::class.javaPrimitiveType, String::class.java, role,
            function0, Int::class.javaPrimitiveType, Any::class.java,
        )
        val painterClass = ctx.findClass("androidx.compose.ui.graphics.painter.Painter")
        val composer = ctx.findClass("androidx.compose.runtime.Composer")
        val painterResource = ctx.findClass("androidx.compose.ui.res.PainterResources_androidKt")
            .getMethod("painterResource", Int::class.javaPrimitiveType, composer, Int::class.javaPrimitiveType)
        val colorProducer = ctx.findClass("androidx.compose.ui.graphics.ColorProducer")
        val icon = ctx.findClass("androidx.compose.material3.IconKt").getMethod(
            "Icon", painterClass, colorProducer, String::class.java, modifierClass, composer,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        val layoutStateClass = ctx.findClass("com.android.compose.animation.scene.SceneTransitionLayoutState")
        val getTransitionState = layoutStateClass.getMethod("getTransitionState")
        val transitionClass = ctx.findClass("com.android.compose.animation.scene.content.state.TransitionState\$Transition")
        val getFromContent = transitionClass.getMethod("getFromContent")
        val getToContent = transitionClass.getMethod("getToContent")

        // Only one QS scene is composed at a time; the slot may also recompose on its own.
        var contentScope: Any? = null
        // The QS scene's own scope in the shade's layout; QuickSettingsContent gets the scope of
        // the scene's nested layout (normal / edit), which stays idle during shade transitions.
        var sceneScope: Any? = null
        var tileGridViewModel: Any? = null
        var editModeViewModel: Any? = null

        fun lambda(iface: Class<*>, name: String, body: (Array<Any?>?) -> Any?): Any =
            Proxy.newProxyInstance(cl, arrayOf(iface)) { proxy, m, args ->
                when (m.name) {
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "NothingKit.$name"
                    else -> body(args)
                }
            }

        /**
         * The grid's alpha during scene transitions. QS ↔ shade is left to AOSP (the tiles are
         * shared elements there). Nothing's transitions to anything else don't know AOSP's grid,
         * so it fades with the transition, and it is hidden once the newest transition no longer
         * involves the QS scene (QS → shade interrupted by shade → gone).
         */
        val baseScope = ctx.findClass("com.android.compose.animation.scene.BaseContentScope")
        val getLayoutState = baseScope.getMethod("getLayoutState")
        val getContentKey = baseScope.getMethod("getContentKey")
        var alphaFailureLogged = false
        val scenes = ctx.findClass("com.android.systemui.scene.shared.model.Scenes")
        val shadeScene = scenes.getField("Shade").get(null)
        val quickSettingsScene = scenes.getField("QuickSettings").get(null)
        val lockscreenScene = runCatching { scenes.getField("Lockscreen").get(null) }.getOrNull()
        val getProgress = transitionClass.getMethod("getProgress")
        fun qsAlpha(): Float {
            val scope = sceneScope ?: return 1f
            return runCatching {
                val layoutState = getLayoutState.invoke(scope)
                val key = getContentKey.invoke(scope)
                val state = getTransitionState.invoke(layoutState)
                if (!transitionClass.isInstance(state)) {
                    // Idle: shown only while the QS scene is the current one.
                    val current = state.javaClass.getMethod("getCurrentScene").invoke(state)
                    return@runCatching if (current == key) 1f else 0f
                }
                val from = getFromContent.invoke(state)
                val to = getToContent.invoke(state)
                val progress = (getProgress.invoke(state) as Float).coerceIn(0f, 1f)
                when {
                    from != key && to != key -> 0f
                    from == shadeScene || to == shadeScene -> 1f
                    from == key -> 1f - progress
                    else -> progress
                }
            }.getOrElse {
                if (!alphaFailureLogged) ctx.logError("QS grid alpha failed", it)
                alphaFailureLogged = true
                1f
            }
        }
        // QS → shade from a later page: the QQS tiles are shared with the first page's, which sits
        // a page or more off screen, so they flew in from the side over the page still showing.
        // When that transition starts, the pager scrolls back to the first page on its own clock
        // (500ms easeOutExpo; no finger drives it): following the swipe's progress made it as fast as the
        // fling, and it never settled.
        // Only the first two rows go back with the pager: they become the QQS tiles. The rows below
        // stay where they were (translated against the scroll) until the collapse ends, then snap.
        var collapseFrom = -1
        var pagerMethods: Triple<java.lang.reflect.Method, java.lang.reflect.Method, java.lang.reflect.Method>? = null
        // Last coordinates of every QS-scene tile, by spec; all pages are composed (see installPaging).
        val tileCoords = java.util.concurrent.ConcurrentHashMap<String, Any>()
        var lowerRowTiles: Set<String> = emptySet()
        val layoutCoordinates = ctx.findClass("androidx.compose.ui.layout.LayoutCoordinates")
        val isAttached = layoutCoordinates.getMethod("isAttached")
        val positionInRoot = ctx.findClass("androidx.compose.ui.layout.LayoutCoordinatesKt")
            .getMethod("positionInRoot", layoutCoordinates)
        /** Specs of the tiles below their page's first two rows, from where the tiles are now. */
        fun lowerRows(): Set<String> {
            val ys = tileCoords.mapNotNull { (spec, c) ->
                if (isAttached.invoke(c) != true) null
                else spec to Float.fromBits((positionInRoot.invoke(null, c) as Long).toInt())
            }
            val rows = ys.map { it.second }.sorted().fold(mutableListOf<Float>()) { acc, y ->
                if (acc.isEmpty() || y - acc.last() > ROW_TOLERANCE_PX) acc.add(y)
                acc
            }
            val third = rows.getOrNull(2) ?: return emptySet()
            return ys.filter { it.second >= third - ROW_TOLERANCE_PX }.mapTo(HashSet()) { it.first }
        }
        fun scrollHome(pager: Any, from: Int, scroll: java.lang.reflect.Method) {
            val choreographer = android.view.Choreographer.getInstance()
            var start = -1L
            val frame = object : android.view.Choreographer.FrameCallback {
                override fun doFrame(now: Long) {
                    if (start < 0) start = now
                    val t = ((now - start) / 1e6f / 500f).coerceIn(0f, 1f)
                    val eased = if (t >= 1f) 1f else (1f - 2f.pow(-10f * t)) / (1f - 2f.pow(-10f))
                    val position = from * (1f - eased)
                    val page = kotlin.math.round(position).toInt()
                    runCatching { scroll.invoke(pager, page, position - page) }
                        .onFailure { ctx.logError("QS collapse paging failed", it); return }
                    if (t < 1f) choreographer.postFrameCallback(this)
                }
            }
            choreographer.postFrameCallback(frame)
        }
        fun followCollapse() {
            val pager = paging?.qsPager ?: return
            val scope = sceneScope ?: return
            runCatching {
                val m = pagerMethods ?: Triple(
                    pager.javaClass.getMethod("getCurrentPage"),
                    pager.javaClass.getMethod("getCurrentPageOffsetFraction"),
                    pager.javaClass.getMethod("requestScrollToPage", Int::class.javaPrimitiveType, Float::class.javaPrimitiveType),
                ).also { pagerMethods = it }
                val state = getTransitionState.invoke(getLayoutState.invoke(scope))
                val collapsing = transitionClass.isInstance(state) &&
                    getFromContent.invoke(state) == getContentKey.invoke(scope) && getToContent.invoke(state) == shadeScene
                if (!collapsing) {
                    collapseFrom = -1
                    return@runCatching
                }
                if (collapseFrom < 0) {
                    val page = m.first.invoke(pager) as Int
                    val fraction = m.second.invoke(pager) as Float
                    collapseFrom = if (kotlin.math.abs(fraction) < 0.01f) page else 0
                    if (collapseFrom > 0) {
                        lowerRowTiles = lowerRows()
                        scrollHome(pager, collapseFrom, m.third)
                    }
                }
            }.onFailure {
                if (!alphaFailureLogged) ctx.logError("QS collapse paging failed", it)
                alphaFailureLogged = true
            }
        }
        val gridAlpha = lambda(function1, "QsGridAlpha") { args ->
            followCollapse()
            setAlpha.invoke(args!![0], qsAlpha())
            unit
        }
        // The paginated grid returns to its first page whenever this turns true. Reads snapshot
        // state (the transition), so it updates as the shade opens and closes.
        if (paging != null) runCatching { installLowerRowsStay(ctx, lambda = ::lambda, tileCoords = tileCoords) { layerScope, spec ->
            // graphicsLayer block of a QS-scene tile: reads the transition and the pager (snapshot
            // state), so it re-runs as the pager scrolls and once the collapse ends.
            var dx = 0f
            val pager = paging.qsPager
            val scope = sceneScope
            if (pager != null && scope != null) runCatching {
                val state = getTransitionState.invoke(getLayoutState.invoke(scope))
                val m = pagerMethods ?: return@runCatching
                val position = (m.first.invoke(pager) as Int) + (m.second.invoke(pager) as Float)
                val collapsing = transitionClass.isInstance(state) &&
                    getFromContent.invoke(state) == getContentKey.invoke(scope) && getToContent.invoke(state) == shadeScene
                if (collapsing && collapseFrom > 0 && spec in lowerRowTiles) {
                    val info = pager.javaClass.getMethod("getLayoutInfo").invoke(pager)!!
                    val stride = (info.javaClass.getMethod("getPageSize").invoke(info) as Int) +
                        (info.javaClass.getMethod("getPageSpacing").invoke(info) as Int)
                    dx = (position - collapseFrom) * stride
                }
            }
            setTranslationX.invoke(layerScope, dx)
        } }.onFailure { ctx.logError("QS collapse: lower rows scroll with the pager", it) }
        val qsListening = lambda(function0, "QsListening") { qsAlpha() > 0f }
        // The pager dots aren't shared with the shade: fade them out over the first half of
        // QS → shade (and in over the second half of shade → QS) instead of leaving them behind.
        paging?.dotsAlpha = {
            var alpha = qsAlpha()
            val scope = sceneScope
            if (scope != null) runCatching {
                val state = getTransitionState.invoke(getLayoutState.invoke(scope))
                if (transitionClass.isInstance(state)) {
                    val from = getFromContent.invoke(state)
                    val to = getToContent.invoke(state)
                    val progress = (getProgress.invoke(state) as Float).coerceIn(0f, 1f)
                    val key = getContentKey.invoke(scope)
                    if (from == key && to == shadeScene) alpha = (1f - 2f * progress).coerceIn(0f, 1f)
                    if (from == shadeScene && to == key) alpha = (2f * progress - 1f).coerceIn(0f, 1f)
                }
            }
            alpha
        }
        val startEditing = lambda(function0, "QsStartEditing") {
            editModeViewModel?.let { vm ->
                ctx.log("QS edit button: start editing")
                runCatching { vm.javaClass.getMethod("startEditing").invoke(vm) }
                    .onFailure { ctx.logError("Could not start QS edit mode", it) }
            }
            unit
        }
        val iconTint = lambda(colorProducer, "QsEditTint") { iconColor() }

        val visible = graphicsLayer.invoke(null, modifierCompanion, gridAlpha)
        // The grid is at most as tall as Nothing's reserved grid slot and scrolls inside it.
        val heightIn = sizeKt.getMethod("heightIn-VpY3zN4", modifierClass, float, float)
        val scrollKt = ctx.findClass("androidx.compose.foundation.ScrollKt")
        val rememberScrollState = scrollKt.getMethod(
            "rememberScrollState", Int::class.javaPrimitiveType, composer, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        val verticalScroll = scrollKt.getMethod(
            "verticalScroll", modifierClass, ctx.findClass("androidx.compose.foundation.ScrollState"),
            Boolean::class.javaPrimitiveType, ctx.findClass("androidx.compose.foundation.gestures.FlingBehavior"),
            Boolean::class.javaPrimitiveType,
        )
        val brightnessModifier = padding.invoke(
            null, fillMaxWidth.invoke(null, modifierCompanion, 1f), SIDE_PADDING_DP, BRIGHTNESS_VERTICAL_PADDING_DP,
        )

        // Modifiers this hook built: a composable restarting on its own is called again with them.
        val ours: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
        ctx.deoptimize(content)

        scene.declaredMethods.filter { it.name == "QuickSettingsScene" && it.parameterCount > 3 }.forEach { method ->
            ctx.module.hook(method).intercept { chain ->
                sceneScope = chain.getArg(0)
                chain.proceed()
            }
        }

        // QuickSettingsContent(contentScope, modifier, viewModel, headerViewModel, overscroll, fn, composer, changed, default)
        ctx.module.hook(content).intercept { chain ->
            runCatching {
                val vm = chain.getArg(2)!!
                val container = vm.javaClass.getMethod("getQsContainerViewModel").invoke(vm)!!
                tileGridViewModel = container.javaClass.getMethod("getTileGridViewModel").invoke(container)
                editModeViewModel = container.javaClass.getMethod("getEditModeViewModel").invoke(container)
                contentScope = chain.getArg(0)
            }.onFailure { ctx.logError("QuickSettingsContent: no tile grid view model", it) }
            val outer = inQsContent.get()
            inQsContent.set(true)
            try {
                chain.proceed()
            } finally {
                inQsContent.set(outer)
            }
        }

        // The brightness slider's Box: alphaWithA11y(width(gridWidth).align(center).padding(v = 4dp), alpha, z).
        val alphaWithA11y = ctx.findClassOrNull("com.nothing.systemui.qs.panels.ui.compose.NTPagedGridLayoutKt")
            ?.declaredMethods?.singleOrNull { it.name == "alphaWithA11y" && it.parameterCount == 3 }
        if (alphaWithA11y == null) {
            ctx.logError("NTPagedGridLayoutKt.alphaWithA11y not found; brightness slider keeps its width")
        } else {
            ctx.module.hook(alphaWithA11y).intercept { chain ->
                if (inQsContent.get() != true) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                args[0] = brightnessModifier
                chain.proceed(args)
            }
        }

        // QuickQuickSettings(contentScope, viewModel, modifier, listening, composer, changed, default)
        val qqs = ctx.findClass("com.android.systemui.qs.panels.ui.compose.QuickQuickSettingsKt")
            .declaredMethods.single { it.name == "QuickQuickSettings" && it.parameterCount == 7 }
        ctx.module.hook(qqs).intercept { chain ->
            val modifier = chain.getArg(2)
            // $changed bit 0: a restart from QQS's own update scope re-passes the modifier it got,
            // padded already (possibly wrapped by another hook, so not one of ours).
            if (modifier == null || modifier in ours || (chain.getArg(5) as Int) and 1 != 0) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            val padded = padding4.invoke(null, modifier, 0f, QQS_TOP_PADDING_DP, 0f, 0f)!!
            ours.add(padded)
            args[2] = padded
            chain.proceed(args)
        }

        // SystemUI's Application doesn't exist yet while hooks install; resolve on first use.
        @Suppress("DiscouragedApi")
        val editIcon by lazy {
            HostResources.resources()?.getIdentifier("ic_edit", "drawable", Packages.SYSTEM_UI) ?: 0
        }
        val editLabel by lazy {
            HostResources.resources()?.let { res ->
                @Suppress("DiscouragedApi")
                val id = res.getIdentifier("accessibility_quick_settings_edit", "string", Packages.SYSTEM_UI)
                if (id != 0) res.getString(id) else null
            }
        }

        // QuickSettingsChromeGridSlot(height, onPositioned, composer, changed)
        ctx.module.hook(slot).intercept { chain ->
            val scope = contentScope
            val vm = tileGridViewModel
            if (scope == null || vm == null) return@intercept chain.proceed()
            val composerArg = chain.getArg(2)
            // TileGrid(contentScope, viewModel, modifier, listening, z, composer, changed, default):
            // listening and z take their defaults.
            val scrollState = rememberScrollState.invoke(null, 0, composerArg, 0, 1)
            val maxHeight = chain.getArg(0) as Float
            val bounded = heightIn.invoke(null, visible, 0f, maxHeight)
            val gridModifier = padding4.invoke(
                null, verticalScroll.invoke(null, bounded, scrollState, true, null, false),
                SIDE_PADDING_DP, GRID_TOP_PADDING_DP, SIDE_PADDING_DP, 0f,
            )
            val paged = paging?.layoutFor(vm.javaClass.getMethod("getGridLayout").invoke(vm))
            if (paged != null) {
                // Pages of quick_settings_paginated_grid_num_rows rows side by side, as on Pixel.
                val pagedModifier = padding4.invoke(null, bounded, SIDE_PADDING_DP, GRID_TOP_PADDING_DP, SIDE_PADDING_DP, 0f)
                val tiles = vm.javaClass.getMethod("getTileViewModels").invoke(vm)
                paging.tileGrid.invoke(paged, scope, tiles, pagedModifier, qsListening, false, composerArg, 0)
            } else {
                tileGrid.invoke(null, scope, vm, gridModifier, null, false, composerArg, 0, 0b1100)
            }
            null
        }

        // The split shade (landscape) draws the tiles itself in QuickSettingsContentKt with
        // TileGrid(contentScope, viewModel, modifier, listening, z, composer, changed, default),
        // i.e. the infinite grid inside its scrolling column: page it there too.
        if (paging != null) {
            val getGridLayout = gridViewModel.getMethod("getGridLayout")
            val getTiles = gridViewModel.getMethod("getTileViewModels")
            val dualEdit = runCatching { DualEditor(ctx) }
                .onFailure { ctx.logError("Separate Quick Settings panel's editor appears over the tiles", it) }.getOrNull()
            val dualMedia = runCatching { dualMedia(ctx) }
                .onFailure { ctx.logError("Separate Quick Settings panel has no media card", it) }.getOrNull()
            ctx.module.hook(tileGrid).intercept { chain ->
                val vm = chain.getArg(1) ?: return@intercept chain.proceed()
                val listening = chain.getArg(3) ?: return@intercept chain.proceed()
                val paged = runCatching { paging.layoutFor(getGridLayout.invoke(vm)) }.getOrNull()
                    ?: return@intercept chain.proceed()
                if (DualShade.on) {
                    // The separate Quick Settings panel: inset by its container, dots in the footer.
                    // Nothing hands the media card to its own grid to draw: here it goes above the tiles.
                    dualMedia?.invoke(chain.getArg(5)!!)
                    val tiles = getTiles.invoke(vm) as List<*>
                    val modifier = (chain.getArg(2) ?: modifierCompanion).let { dualEdit?.gridModifier(it, tiles.size, chain.getArg(5)!!) ?: it }
                    paging.tileGrid.invoke(paged, chain.getArg(0), tiles, modifier, listening, false, chain.getArg(5), 0)
                    return@intercept null
                }
                val modifier = padding4.invoke(
                    null, chain.getArg(2) ?: modifierCompanion, SPLIT_START_INSET_DP, SPLIT_GRID_TOP_PADDING_DP, 0f, 0f,
                )
                // Its pager dots go into the split shade's page indicator row (below).
                paging.inSplit.set(true)
                try {
                    paging.tileGrid.invoke(paged, chain.getArg(0), getTiles.invoke(vm), modifier, listening, false, chain.getArg(5), 0)
                } finally {
                    paging.inSplit.set(false)
                }
                null
            }

            // Below the QS column the split shade keeps a 48dp row for Nothing's own page
            // indicator (`PagedSplitShadeStateHintSlot`), which only knows Nothing's grid and is
            // empty with AOSP's: draw the paginated grid's dots there.
            // PagedSplitShadeStateHintSlot(gridLayout, modifier, content, composer, changed, default)
            val hintSlot = ctx.findClassOrNull("com.nothing.systemui.qs.workspace.StateHintSlotKt")
                ?.declaredMethods?.singleOrNull { it.name == "PagedSplitShadeStateHintSlot" && it.parameterCount == 6 }
            if (hintSlot == null) {
                ctx.logError("PagedSplitShadeStateHintSlot not found; split shade QS has no pager dots")
            } else {
                ctx.module.hook(hintSlot).intercept { chain ->
                    val pager = paging.splitPager ?: return@intercept chain.proceed()
                    val modifier = wrapContentWidth.invoke(null, chain.getArg(1) ?: modifierCompanion, alignCenter, false)
                    paging.drawDots(pager, modifier, chain.getArg(3)!!)
                    null
                }
            }
        }

        // The split shade (landscape) sizes its brightness slider and media carousel to Nothing's
        // grid (`width(CELL_SIZE × nt_qs_grid_count_x)`), narrower than AOSP's tiles; give them the
        // tiles' width and insets instead.
        val splitSideModifier = padding4.invoke(
            null, fillMaxWidth.invoke(null, modifierCompanion, 1f),
            SIDE_PADDING_DP + SPLIT_START_INSET_DP, 0f, SIDE_PADDING_DP, 0f,
        )
        fun splitShade(): Boolean =
            HostResources.resources()?.configuration?.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // BrightnessSliderContainer(viewModel, modifier, colors, dimensions, composer, changed, default)
        val brightnessContainer = ctx.findClassOrNull("com.android.systemui.brightness.ui.compose.BrightnessSliderKt")
            ?.declaredMethods?.singleOrNull { it.name == "BrightnessSliderContainer" && it.parameterCount == 7 }
        if (brightnessContainer == null) {
            ctx.logError("BrightnessSliderContainer not found; split shade brightness keeps its width")
        } else {
            val brightnessModifier = padding.invoke(null, splitSideModifier, 0f, BRIGHTNESS_VERTICAL_PADDING_DP)
            ctx.module.hook(brightnessContainer).intercept { chain ->
                if (chain.getArg(1) == null || !splitShade() || DualShade.on) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                args[1] = brightnessModifier
                chain.proceed(args)
            }
        }

        // The split shade's footer (running apps + buttons) sits in a centered Box as wide as
        // Nothing's grid plus qs_footer_horizontal_padding on both sides; lay it over the tiles
        // instead. The QS column is half the screen.
        // FooterActionsWithAnimatedVisibility(contentScope, viewModel, …, modifier, composer, changed, default)
        val footerActions = ctx.findClassOrNull("com.android.systemui.qs.footer.ui.compose.FooterActionsKt")
            ?.declaredMethods?.singleOrNull { it.name == "FooterActionsWithAnimatedVisibility" && it.parameterCount == 8 }
        val requiredWidth = sizeKt.getMethod("requiredWidth-3ABfNKs", modifierClass, float)
        val offset = ctx.findClass("androidx.compose.foundation.layout.OffsetKt").getMethod("offset-VpY3zN4", modifierClass, float, float)
        if (footerActions == null) {
            ctx.logError("FooterActionsWithAnimatedVisibility not found; split shade footer keeps its width")
        } else {
            ctx.module.hook(footerActions).intercept { chain ->
                val res = HostResources.resources()
                val modifier = chain.getArg(4)
                if (res == null || modifier == null || !splitShade()) return@intercept chain.proceed()
                @Suppress("DiscouragedApi")
                val padId = res.getIdentifier("qs_footer_horizontal_padding", "dimen", Packages.SYSTEM_UI)
                val pad = if (padId != 0) res.getDimension(padId) / res.displayMetrics.density else 0f
                val tiles = res.configuration.screenWidthDp / 2f - SPLIT_START_INSET_DP - 2 * SIDE_PADDING_DP
                val args = chain.args.toTypedArray()
                args[4] = requiredWidth.invoke(
                    null, offset.invoke(null, modifier, SPLIT_START_INSET_DP / 2, 0f), tiles + 2 * pad,
                )
                chain.proceed(args)
            }
        }

        // The edit button sits in the footer, between the running-apps text and the settings
        // button: the user switcher's slot, which is empty unless several users exist.
        val footerKt = ctx.findClassOrNull("com.android.systemui.qs.footer.ui.compose.FooterActionsKt")
        val footerButton = footerKt?.declaredMethods?.singleOrNull {
            it.name == "IconButton" && it.parameterCount == 6 && it.parameterTypes[0] == function0
        }
        // Styled like the settings button (its tint and background), with the edit icon.
        val settingsVm = ctx.findClassOrNull(
            "com.android.systemui.qs.footer.ui.viewmodel.FooterActionsButtonViewModel\$SettingsActionViewModel",
        )
        val iconResource = ctx.findClassOrNull("com.android.systemui.common.shared.model.Icon\$Resource")
        val description = ctx.findClassOrNull("com.android.systemui.common.shared.model.ContentDescription\$Loaded")
        if (footerButton == null || settingsVm == null || iconResource == null || description == null) {
            ctx.logError("QS footer buttons not found; no tile edit button")
        } else {
            val onEditClick = lambda(function1, "QsEditClick") {
                function0.getMethod("invoke").invoke(startEditing)
            }
            val editButton by lazy {
                if (editIcon == 0) return@lazy null
                runCatching {
                    val icon = iconResource.getConstructor(Int::class.javaPrimitiveType, description.superclass)
                        .newInstance(editIcon, description.getConstructor(String::class.java).newInstance(editLabel ?: "Edit"))
                    val context = HostResources.application() ?: return@runCatching null
                    settingsVm.declaredConstructors.single { it.parameterCount == 2 }.newInstance(context, onEditClick)
                        .also { vm -> settingsVm.getDeclaredField("icon").apply { isAccessible = true }.set(vm, icon) }
                }.onFailure { ctx.logError("QS edit button: could not build its view model", it) }.getOrNull()
            }
            val wrapped: MutableMap<Any, Any> = WeakHashMap()
            ctx.module.hook(footerButton).intercept { chain ->
                val original = chain.getArg(0) ?: return@intercept chain.proceed()
                if (editModeViewModel == null) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                // Only the user switcher's view model can be null; fill that gap with the edit button.
                args[0] = synchronized(wrapped) {
                    wrapped.getOrPut(original) {
                        lambda(function0, "QsFooterButton") {
                            // SystemUI's own kotlin Function0, not the module's: call it reflectively.
                            val vm = function0.getMethod("invoke").invoke(original)
                            vm ?: runCatching { editButton }.getOrNull()
                        }
                    }
                }
                chain.proceed(args)
            }
        }

        // Nothing sizes the media carousel to its own tile grid, in the shade and in QS alike;
        // give it the AOSP grid's side margins in both so it doesn't jump between them.
        val mediaKey = runCatching {
            val elements = ctx.findClass("com.android.systemui.media.remedia.ui.compose.Media\$Elements")
            elements.getMethod("getMediaCarousel").invoke(elements.getField("INSTANCE").get(null))
        }.getOrNull()
        val element = ctx.findClassOrNull("com.android.compose.animation.scene.content.ContentScopeImpl")
            ?.declaredMethods?.singleOrNull { it.name == "Element" && it.parameterCount == 5 }
        val qsInternal = runCatching {
            val internal = ctx.findClass("$QS_SCENE_CLASS\$Companion\$InternalScenes")
            val instance = internal.getField("INSTANCE").get(null)
            listOf("getQS", "getEdit").map { internal.getMethod(it).invoke(instance) }
        }.getOrDefault(emptyList())
        val mediaScenes = setOf(shadeScene, quickSettingsScene) + qsInternal
        val mediaModifier = padding.invoke(null, fillMaxWidth.invoke(null, modifierCompanion, 1f), SIDE_PADDING_DP, 0f)
        val shadeMediaModifier = fillMaxWidth.invoke(null, modifierCompanion, 1f)
        if (mediaKey == null || element == null) {
            ctx.logError("Media carousel element not found; media keeps Nothing's width")
        } else {
            ctx.module.hook(element).intercept { chain ->
                if (chain.getArg(0) != mediaKey || chain.getArg(1) == modifierCompanion) return@intercept chain.proceed()
                if (getContentKey.invoke(chain.thisObject) != lockscreenScene && splitShade()) {
                    val args = chain.args.toTypedArray()
                    args[1] = splitSideModifier
                    return@intercept chain.proceed(args)
                }
                if (getContentKey.invoke(chain.thisObject) !in mediaScenes) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                // The shade's column is already inset like the tiles; QS's media box spans the screen.
                args[1] = if (getContentKey.invoke(chain.thisObject) == shadeScene) shadeMediaModifier else mediaModifier
                chain.proceed(args)
            }
        }
    }

    /**
     * Nothing saves the tile list (`UserTileSpecRepository.storeTiles`) as `nt_sysui_qs_tiles`, a
     * JSON map of spec -> Nothing grid cell taken from each `TileSpec.itemInfo`, after sorting the
     * list by those cells; loading sorts by them again. AOSP's editor only changes the list order
     * and creates added tiles without a cell, so after a restart reordered tiles went back to
     * their old cells and added tiles were dropped. Save in list order instead and give each tile
     * the next cell of a 4 x 4 paged grid (large tiles two cells wide, sliders two tall), so the order survives and
     * Nothing's own layout stays valid if the feature is turned off.
     */
    private fun installTileOrderPersistence(ctx: HookContext) {
        val companion = ctx.findClass("com.nothing.systemui.qs.QSTileHostEx\$Companion")
        val getSpec = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec").getMethod("getSpec")
        val sorted = companion.getMethod("tileItemInfoToString", List::class.java)
        val toJson = companion.getMethod("tileItemInfoToNTString", List::class.java)
        ctx.module.hook(sorted).intercept { chain -> ArrayList(chain.getArg(0) as List<*>) }
        ctx.module.hook(toJson).intercept { chain ->
            val tiles = chain.getArg(0) as List<*>
            val large = LargeTiles.current()
            val specs = tiles.mapNotNull { tile -> tile?.let { getSpec.invoke(it) as? String }?.takeIf { it.isNotEmpty() } }
            val sizes = specs.map { TilePacking.Size(if (it in large) 2 else 1, if (it.startsWith(SLIDER_PREFIX)) 2 else 1) }
            val cells = TilePacking.pack(sizes, NT_GRID_COLUMNS, NT_GRID_ROWS)
            val json = org.json.JSONObject()
            for ((i, spec) in specs.withIndex()) {
                json.put(spec, org.json.JSONObject()
                    .put("cellX", cells[i].column).put("cellY", cells[i].row)
                    .put("spanX", sizes[i].width).put("spanY", sizes[i].height)
                    .put("screenId", cells[i].page + 1))
            }
            json.toString()
        }
    }

    /**
     * Nothing made `TileSpec.equals` also compare the tile's workspace cell (`itemInfo`), so the
     * large tiles read from the preferences never equal the live tiles: the grid and quick-QS draw
     * every tile as an icon while the editor, which matches by name, shows them large. The sets
     * of large tiles are wrapped so membership is decided by the spec string, as in AOSP.
     */
    private fun installLargeTiles(ctx: HookContext) {
        // The getters below are small: once SystemUI is compiled (background dexopt), their
        // callers inline them and the expanded grid draws every tile as an icon.
        runCatching { ctx.deoptimizeCallers(ctx.dex(io.github.kev1nweng.nothingkit.xposed.dex.DexQueries.QS_LARGE_TILES)) }
            .onFailure { ctx.logError("Large-tile getter callers not deoptimized", it) }
        val tileSpec = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec")
        val getSpec = tileSpec.getMethod("getSpec")
        fun wrap(set: Any?): Any? = if (set is Set<*> && set !is SpecSet) SpecSet(set, getSpec) else set
        val sources = listOf(
            "com.android.systemui.qs.panels.data.repository.QSPreferencesRepository" to "getLargeTilesSpecs",
            "com.android.systemui.qs.panels.data.repository.DefaultLargeTilesRepository" to "getDefaultLargeTiles",
        )
        for ((className, name) in sources) {
            val methods = ctx.findClassOrNull(className)?.declaredMethods
                ?.filter { it.name == name && Set::class.java.isAssignableFrom(it.returnType) && !it.isBridge }
            if (methods.isNullOrEmpty()) {
                ctx.logError("$className.$name not found; large tiles show as icons")
                continue
            }
            for (method in methods) {
                if (java.lang.reflect.Modifier.isAbstract(method.modifiers)) continue
                ctx.module.hook(method).intercept { chain -> wrap(chain.proceed()) }
            }
        }
        // The grid reads them through a hydrated compose State, quick-QS through a private getter.
        val stateClass = ctx.findClass("androidx.compose.runtime.State")
        val stateProxies = WeakHashMap<Any, Any>()
        ctx.findClassOrNull("com.android.systemui.qs.panels.ui.viewmodel.DynamicIconTilesViewModel")
            ?.declaredMethods?.singleOrNull { it.name == "getLargeTilesState" && it.parameterCount == 0 }
            ?.let { method ->
                ctx.module.hook(method).intercept { chain ->
                    val state = chain.proceed() ?: return@intercept null
                    synchronized(stateProxies) {
                        stateProxies.getOrPut(state) {
                            Proxy.newProxyInstance(ctx.classLoader, arrayOf(stateClass)) { proxy, m, args ->
                                when (m.name) {
                                    "getValue" -> wrap(m.invoke(state))
                                    "equals" -> proxy === args?.get(0)
                                    "hashCode" -> System.identityHashCode(proxy)
                                    "toString" -> "NothingKit.LargeTilesState"
                                    else -> m.invoke(state, *(args ?: emptyArray()))
                                }
                            }
                        }
                    }
                }
            } ?: ctx.logError("DynamicIconTilesViewModel.getLargeTilesState not found")
        val qqsViewModel = ctx.findClassOrNull("com.android.systemui.qs.panels.ui.viewmodel.QuickQuickSettingsViewModel")
        qqsViewModel?.declaredMethods?.singleOrNull { it.name == "getLargeTiles" && it.parameterCount == 0 }
            ?.let { method ->
                ctx.module.hook(method).intercept { chain -> wrap(chain.proceed()) }
                // A small private getter: keep it from being inlined into its callers.
                qqsViewModel.declaredMethods.filter { it != method }.forEach { ctx.deoptimize(it) }
            }
            ?: ctx.logError("QuickQuickSettingsViewModel.getLargeTiles not found")

        val iconTiles = ctx.findClassOrNull("com.android.systemui.qs.panels.domain.interactor.IconTilesInteractor")
        val isIconTile = iconTiles?.declaredMethods?.singleOrNull { it.name == "isIconTile" && it.parameterCount == 1 }
        val largeSpecs = iconTiles?.getMethod("getLargeTilesSpecs")
        if (isIconTile == null || largeSpecs == null) {
            ctx.logError("IconTilesInteractor.isIconTile not found")
            return
        }
        ctx.module.hook(isIconTile).intercept { chain ->
            val flow = largeSpecs.invoke(chain.thisObject)
            val set = flow.javaClass.getMethod("getValue").invoke(flow)
            !(wrap(set) as Set<*>).contains(chain.getArg(0))
        }
        // The editor's resize checks the tile against the current tiles and the saved set with
        // TileSpec.equals, which also compares Nothing's workspace cell, so it silently does nothing.
        val resize = iconTiles.declaredMethods.singleOrNull { it.name == "resize" && it.parameterCount == 2 }
        val currentTiles = runCatching { iconTiles.getDeclaredField("currentTilesInteractor") }.getOrNull()
        val prefs = runCatching { iconTiles.getDeclaredField("preferencesInteractor") }.getOrNull()
        val setSpecs = prefs?.type?.declaredMethods
            ?.singleOrNull { it.name == "setLargeTilesSpecs" && it.parameterCount == 1 }
        val currentSpecs = currentTiles?.type?.methods?.singleOrNull { it.name == "getCurrentTilesSpecs" }
        if (resize == null || currentSpecs == null || setSpecs == null) {
            ctx.logError("IconTilesInteractor.resize not found; editor resizes are not saved")
            return
        }
        currentTiles.isAccessible = true
        prefs.isAccessible = true
        ctx.module.hook(resize).intercept { chain ->
            val self = chain.thisObject
            val spec = chain.getArg(0) ?: return@intercept null
            val toIcon = chain.getArg(1) as Boolean
            val key = getSpec.invoke(spec) as String
            if (key.startsWith(SLIDER_PREFIX)) return@intercept null
            val current = currentSpecs.invoke(currentTiles.get(self)) as List<*>
            if (current.none { it != null && getSpec.invoke(it) == key }) return@intercept null
            val flow = largeSpecs.invoke(self)
            val large = flow.javaClass.getMethod("getValue").invoke(flow) as Set<*>
            val isLarge = large.any { it != null && getSpec.invoke(it) == key }
            val updated = when {
                toIcon && isLarge -> large.filterTo(LinkedHashSet()) { it == null || getSpec.invoke(it) != key }
                !toIcon && !isLarge -> LinkedHashSet<Any?>(large).apply { add(spec) }
                else -> return@intercept null
            }
            setSpecs.invoke(prefs.get(self), updated)
            null
        }
    }

    /** A set of `TileSpec`s whose `contains` compares spec strings only. */
    private class SpecSet(private val base: Set<*>, private val getSpec: java.lang.reflect.Method) : AbstractSet<Any?>() {
        private val specs: Set<Any?> by lazy { base.mapTo(HashSet()) { key(it) } }
        private fun key(e: Any?): Any? = if (e != null && getSpec.declaringClass.isInstance(e)) getSpec.invoke(e) else e
        override val size get() = base.size
        override fun iterator(): Iterator<Any?> = base.iterator()
        override fun contains(element: Any?) = base.contains(element) || key(element) in specs
    }

    /** Compose `Color` (packed ARGB in the high 32 bits) for the edit icon. */
    private fun iconColor(): Long {
        val res = HostResources.resources()
        val night = res != null &&
            res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val argb = runCatching {
            res!!.getColor(
                if (night) android.R.color.system_on_surface_dark else android.R.color.system_on_surface_light,
                null,
            )
        }.getOrDefault(if (night) -0x1 else -0x1000000)
        return (argb.toLong() and 0xFFFFFFFFL) shl 32
    }

    /**
     * AOSP's tiles morph between a pill (inactive) and 24dp corners (active); Nothing's tiles are
     * rounded rectangles with `qs_large_corner_radius` (20dp) either way; a large tile's icon
     * background gets the matching concentric radius.
     * The composable getters still run (their composer calls stay balanced), only the value changes.
     */
    /**
     * Nothing replaced the content of AOSP's `EditTile` with its own `TileBody`, which lays out a
     * LARGE tile as Nothing's 2×2 cell (icon above the label), so in AOSP's one-row edit tiles the
     * icon lands on the label. When `TileBody` is called from `EditTile` (its icon slot is one of
     * `EditTileKt`'s lambdas), this draws AOSP's `LargeTileContent` instead: icon, then label, in
     * the Row that `EditTile` measures and offsets for its resize animation.
     */
    private fun installEditTiles(ctx: HookContext) {
        val tileBody = ctx.findClassOrNull("com.nothing.systemui.qs.workspace.workspace.TileBodyKt")
            ?.declaredMethods?.singleOrNull { it.name.startsWith("TileBody-") && it.parameterCount == 19 }
        val common = ctx.findClassOrNull("$INFINITE_GRID.CommonTileKt")
        val largeContent = common?.declaredMethods?.singleOrNull { it.name == "LargeTileContent" && it.parameterCount == 17 }
        val editTileViewModel = ctx.findClassOrNull("com.android.systemui.qs.panels.ui.viewmodel.EditTileViewModel")
        val tileColors = ctx.findClassOrNull("$INFINITE_GRID.TileColors")
        if (tileBody == null || largeContent == null || editTileViewModel == null || tileColors == null) {
            ctx.logError("Edit tile classes not found; the tile editor keeps Nothing's tile bodies")
            return
        }
        val lambdaImpl = ctx.findClass("androidx.compose.runtime.internal.ComposableLambdaImpl")
        val block = lambdaImpl.getDeclaredField("_block").apply { isAccessible = true }
        val getIcon = editTileViewModel.getMethod("getIcon")
        val getLabel = editTileViewModel.getMethod("getLabel")
        val annotatedText = getLabel.returnType.getMethod("getText")
        val function0 = ctx.findClass("kotlin.jvm.functions.Function0")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val editTilePrefix = "$INFINITE_GRID.EditTileKt"

        fun proxy(iface: Class<*>, name: String, body: (Array<Any?>?) -> Any?): Any =
            Proxy.newProxyInstance(ctx.classLoader, arrayOf(iface)) { p, m, args ->
                when (m.name) {
                    "equals" -> p === args?.get(0)
                    "hashCode" -> System.identityHashCode(p)
                    "toString" -> "NothingKit.$name"
                    else -> body(args)
                }
            }
        val fullSquish = proxy(function0, "EditTileSquish") { 1f }
        // Icon providers per tile, so LargeTileContent sees a stable lambda across recompositions.
        val iconProviders = WeakHashMap<Any, Any>()
        val invoke0 = function0.getMethod("invoke")
        var failureLogged = false

        // TileBody(state, label, labelColor, icon, …, modifier, composer, changed, changed1, default)
        ctx.module.hook(tileBody).intercept { chain ->
            val icon = chain.getArg(3)
            val captured = (if (lambdaImpl.isInstance(icon)) block.get(icon) else icon)
            if (captured == null || !captured.javaClass.name.startsWith(editTilePrefix)) return@intercept chain.proceed()
            val fields = captured.javaClass.declaredFields.onEach { it.isAccessible = true }
            val tile = fields.firstOrNull { editTileViewModel.isAssignableFrom(it.type) }?.get(captured)
            val colors = fields.firstOrNull { tileColors.isAssignableFrom(it.type) }?.get(captured)
            if (tile == null || colors == null) {
                if (!failureLogged) ctx.logError("Edit tile lambda has no tile/colors: ${fields.map { it.type.simpleName }}")
                failureLogged = true
                return@intercept chain.proceed()
            }
            val label = annotatedText.invoke(getLabel.invoke(tile)) as String
            val iconProvider = synchronized(iconProviders) {
                iconProviders.getOrPut(tile) { proxy(function1, "EditTileIcon") { getIcon.invoke(tile) } }
            }
            val modifier = chain.getArg(14)
            // EditTile's resize progress (0 = icon tile, 1 = large tile), read during composition so
            // a resize recomposes. Icon tiles don't clip their content, so the label is dropped until
            // the tile is more than half way to large instead of spilling past the tile's edge.
            val progress = (chain.getArg(5)?.let { invoke0.invoke(it) } as? Float) ?: 1f
            val shownLabel = if (progress > 0.5f) label else ""
            // LargeTileContent(label, secondaryLabel, iconProvider, sideDrawable, colors, squishiness,
            //   modifier, isVisible, accessibilityUiState, iconShape, textScale, onClick, onLongClick,
            //   composer, changed, changed1, default): everything after modifier takes its default.
            largeContent.invoke(
                null, shownLabel, "", iconProvider, null, colors, fullSquish, modifier,
                null, null, null, null, null, null, chain.getArg(15), 0, 0, 0b1_1111_1000_0000,
            )
            null
        }
    }

    private class Paging(
        val tileGrid: java.lang.reflect.Method,
        private val build: (Any) -> Any?,
    ) {
        @Volatile var dotsAlpha: () -> Float = { 1f }

        /** Set while the split shade composes the grid; its footer then leaves the dots out. */
        val inSplit = ThreadLocal<Boolean>()

        /** The split shade grid's pager state, for the dots drawn in its indicator row. */
        @Volatile var splitPager: Any? = null

        /** The portrait QS grid's pager state. */
        @Volatile var qsPager: Any? = null

        /** Draws pager dots for [pager]: `(pager, modifier, composer)`. */
        lateinit var drawDots: (Any, Any, Any) -> Unit
        private val layouts = WeakHashMap<Any, Any?>()
        fun layoutFor(grid: Any?): Any? = grid?.let { synchronized(layouts) { layouts.getOrPut(it) { build(it) } } }
    }

    /**
     * Nothing's dagger graph maps the paginated grid type to its own NTPagedGridLayout and never
     * builds AOSP's PaginatedGridLayout, so it is built here around AOSP's InfiniteGridLayout. Its
     * view model's dependencies are taken from SystemUI as they are constructed; its footer (build
     * number + an edit button we already place under the brightness slider) becomes just the dots.
     */
    private fun installPaging(ctx: HookContext): Paging? {
        val cl = ctx.classLoader
        val pkg = "com.android.systemui.qs.panels.ui"
        val layoutClass = ctx.findClassOrNull("$pkg.compose.PaginatedGridLayout")
        val viewModelClass = ctx.findClassOrNull("$pkg.viewmodel.PaginatedGridViewModel")
        val factoryClass = ctx.findClassOrNull("$pkg.viewmodel.PaginatedGridViewModel\$Factory")
        val infiniteClass = ctx.findClassOrNull("$INFINITE_GRID.InfiniteGridLayout")
        val falsingClass = ctx.findClassOrNull("com.android.systemui.classifier.domain.interactor.FalsingInteractor")
        val pointerClass = ctx.findClassOrNull("com.android.systemui.inputdevice.domain.interactor.PointerDeviceInteractor")
        val inFirstPageClass = ctx.findClassOrNull("$pkg.viewmodel.InFirstPageViewModel")
        val footer = ctx.findClassOrNull("$pkg.compose.PaginatedGridLayoutKt")
            ?.declaredMethods?.singleOrNull { it.name == "FooterBar" }
        val dots = ctx.findClassOrNull("com.android.systemui.common.ui.compose.PagerDotsKt")
            ?.declaredMethods?.singleOrNull { it.name.startsWith("PagerDots-") && it.parameterCount == 11 }
        if (layoutClass == null || viewModelClass == null || factoryClass == null || infiniteClass == null ||
            falsingClass == null || pointerClass == null || inFirstPageClass == null || footer == null || dots == null
        ) {
            ctx.logError("AOSP paginated grid classes not found; QS grid scrolls vertically")
            return null
        }
        var falsing: Any? = null
        var pointer: Any? = null
        var inFirstPage: Any? = null
        fun capture(c: Class<*>, set: (Any) -> Unit) = c.declaredConstructors.forEach { ctor ->
            ctx.module.hook(ctor).intercept { chain -> chain.proceed().also { set(chain.thisObject!!) } }
        }
        capture(falsingClass) { falsing = it }
        capture(pointerClass) { pointer = it }
        capture(inFirstPageClass) { inFirstPage = it }

        val viewModelCtor = viewModelClass.declaredConstructors.single { it.parameterCount == 6 }
        val ctorTypes = viewModelCtor.parameterTypes
        val iconTilesField = infiniteClass.getDeclaredField("iconTilesViewModel").apply { isAccessible = true }
        val layoutCtor = layoutClass.declaredConstructors.single { it.parameterCount == 2 }
        fun proxy(iface: Class<*>, body: (java.lang.reflect.Method) -> Any?): Any =
            Proxy.newProxyInstance(cl, arrayOf(iface)) { p, m, args ->
                when (m.name) {
                    "equals" -> p === args?.get(0)
                    "hashCode" -> System.identityHashCode(p)
                    "toString" -> "NothingKit.${iface.simpleName}"
                    else -> body(m)
                }
            }
        // The footer's factories are only used by FooterBar, which is replaced below.
        val unusedFactory = { c: Class<*> -> proxy(c) { error("${c.name} is not available") } }

        fun build(grid: Any): Any? {
            if (!infiniteClass.isInstance(grid)) return null
            val firstPage = inFirstPage ?: runCatching {
                val interactor = ctx.findClass("com.android.systemui.qs.panels.domain.interactor.InFirstPageInteractor")
                val repo = ctx.findClass("com.android.systemui.qs.panels.data.repository.InFirstPageRepository")
                inFirstPageClass.declaredConstructors.single().newInstance(
                    interactor.declaredConstructors.single().newInstance(repo.getDeclaredConstructor().newInstance()),
                )
            }.getOrNull()
            val f = falsing
            val pd = pointer
            if (firstPage == null || f == null || pd == null) {
                ctx.logError("Paginated QS: missing ${listOf("inFirstPage" to firstPage, "falsing" to f, "pointer" to pd).filter { it.second == null }.map { it.first }}")
                return null
            }
            val iconTiles = iconTilesField.get(grid)
            val factory = proxy(factoryClass) {
                viewModelCtor.newInstance(
                    iconTiles, firstPage, unusedFactory(ctorTypes[2]), unusedFactory(ctorTypes[3]), f, pd,
                )
            }
            return runCatching { layoutCtor.newInstance(factory, grid) }
                .onFailure { ctx.logError("Paginated QS: could not build the layout", it) }
                .getOrNull()
                ?.also { ctx.log("Paginated QS grid built") }
        }

        // FooterBar(buildNumberFactory, pagerState, showArrows, editButtonFactory, isVisible, composer, changed, default)
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val float = Float::class.javaPrimitiveType
        val sizeKt = ctx.findClass("androidx.compose.foundation.layout.SizeKt")
        val fillMaxWidth = sizeKt.getMethod("fillMaxWidth", modifierClass, float)
        val horizontal = ctx.findClass("androidx.compose.ui.Alignment\$Horizontal")
        val wrapContentWidth = sizeKt.getMethod("wrapContentWidth", modifierClass, horizontal, Boolean::class.javaPrimitiveType)
        val alignment = ctx.findClass("androidx.compose.ui.Alignment").getField("Companion").get(null)
        val center = alignment.javaClass.getMethod("getCenterHorizontally").invoke(alignment)
        val padding4 = ctx.findClass("androidx.compose.foundation.layout.PaddingKt")
            .getMethod("padding-qDBjuR0", modifierClass, float, float, float, float)
        val dotsModifier = padding4.invoke(
            null,
            wrapContentWidth.invoke(null, fillMaxWidth.invoke(null, modifierCompanion, 1f), center, false),
            0f, PAGER_DOTS_PADDING_DP, 0f, PAGER_DOTS_PADDING_DP,
        )
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val setAlpha = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope").getMethod("setAlpha", float)
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        lateinit var paging: Paging
        // graphicsLayer { alpha = paging.dotsAlpha() }: read at draw time, so it follows the transition.
        val dotsLayer = Proxy.newProxyInstance(cl, arrayOf(function1)) { p, m, args ->
            when (m.name) {
                "equals" -> p === args?.get(0)
                "hashCode" -> System.identityHashCode(p)
                "toString" -> "NothingKit.QsDotsAlpha"
                else -> setAlpha.invoke(args!![0], paging.dotsAlpha()).let { unit }
            }
        }
        val fadingDotsModifier = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerModifierKt")
            .getMethod("graphicsLayer", modifierClass, function1).invoke(null, dotsModifier, dotsLayer)
        fun drawDots(pager: Any, modifier: Any, composer: Any) {
            val active = iconColor()
            // Same color at ~30% alpha: Compose packs sRGB colors as ARGB in the high 32 bits.
            val inactive = (active and 0x00FFFFFF_00000000L) or (0x4DL shl 56)
            // PagerDots(pagerState, activeColor, nonActiveColor, modifier, dotSize, spaceSize, …, composer, changed, default)
            dots.invoke(null, pager, active, inactive, modifier, 0f, 0f, false, false, composer, 0, 0xF0)
        }
        ctx.module.hook(footer).intercept { chain ->
            val pager = chain.getArg(1)
            if (paging.inSplit.get() == true) {
                paging.splitPager = pager
                return@intercept null
            }
            if (pager != null && pager === paging.splitPager) return@intercept null
            paging.qsPager = pager
            // The fading is Shade ↔ QS's; the separate panel has no such transition.
            drawDots(pager!!, if (DualShade.on) dotsModifier!! else fadingDotsModifier, chain.getArg(5)!!)
            null
        }

        val tileGrid = layoutClass.declaredMethods.single { it.name == "TileGrid" && it.parameterCount == 7 }
        paging = Paging(tileGrid, ::build)
        paging.drawDots = ::drawDots
        return paging
    }

    /**
     * Nothing keeps one tile list for the combined shade and one for separate panels
     * (`nt_sysui_qs_tiles`, `nt_sysui_qs_tiles_separated`), but AOSP's set of large tiles is one
     * for both: resizing a tile in one changed the other, and switching between them, which
     * replaces the list at once, counted every tile missing from the new list as removed and made
     * it small. [LargeTiles] keeps a set for each and puts the one in use into AOSP's file.
     */
    private fun installSeparateLargeTiles(ctx: HookContext) {
        val repository = ctx.findClass("com.android.systemui.qs.panels.data.repository.QSPreferencesRepository")
        repository.declaredConstructors.filter { !it.isSynthetic }.forEach { c ->
            ctx.module.hook(c).intercept { chain ->
                chain.proceed().also {
                    runCatching { LargeTiles.start() }
                        .onFailure { ctx.logError("Separate panels share their large tiles with the combined one", it) }
                }
            }
        }
        val remove = repository.declaredMethods.single { it.name == "removeLargeTileSpecs" && it.parameterCount == 1 }
        ctx.findClassOrNull("com.android.systemui.qs.panels.domain.interactor.QSPreferencesInteractor")
            ?.declaredMethods?.filter { it.name == "removeLargeTilesSpecs" }?.forEach { ctx.deoptimize(it) }
        ctx.module.hook(remove).intercept { chain ->
            if (LargeTiles.switching()) null else chain.proceed()
        }
    }

    /** The large tiles of the combined shade and of separate panels; AOSP's file holds the set in use. */
    private object LargeTiles {
        private const val KEY = "large_tiles_specs"
        private const val MODE = "separated"

        /** After a switch, how long tiles leaving the list are the switch's, not the user's. */
        private const val SWITCH_MS = 5_000L
        private var switchedAt = Long.MIN_VALUE / 2
        private var started = false

        private fun inUse() = HostResources.application()!!.getSharedPreferences("quick_settings_prefs", 0)
        private fun setKey(separated: Boolean) = if (separated) "separated_tiles" else "combined_tiles"

        @Synchronized
        fun start() {
            sync()
            if (started) return
            started = true
            val uri = android.provider.Settings.Secure.getUriFor(DualShade.SETTING)
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            HostResources.contentResolver()!!.registerContentObserver(uri, false, object : android.database.ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    runCatching { sync() }
                }
            })
        }

        /** Swaps the sets if the shade was switched since the last call. */
        @Synchronized
        private fun sync() {
            val prefs = inUse()
            val ours = HostResources.application()!!.getSharedPreferences("nothingkit_large_tiles", 0)
            val separated = DualShade.on
            val before = ours.getBoolean(MODE, false)
            if (before == separated) return
            switchedAt = android.os.SystemClock.uptimeMillis()
            val old = prefs.getStringSet(KEY, null)
            val edit = ours.edit().putBoolean(MODE, separated)
            if (old != null) edit.putStringSet(setKey(before), HashSet(old))
            edit.apply()
            // The first time, the other shade starts with the same large tiles.
            ours.getStringSet(setKey(separated), null)?.let { prefs.edit().putStringSet(KEY, HashSet(it)).apply() }
        }

        @Synchronized
        fun switching(): Boolean {
            runCatching { sync() }
            return android.os.SystemClock.uptimeMillis() - switchedAt < SWITCH_MS
        }

        @Synchronized
        fun current(): Set<String> = runCatching {
            sync()
            inUse().getStringSet(KEY, null)
        }.getOrNull().orEmpty()
    }

    /** Draws the separate panel's media card, which Nothing provides as a composition local. */
    private fun dualMedia(ctx: HookContext): (composer: Any) -> Unit {
        val locals = ctx.findClass("com.nothing.systemui.qs.panels.ui.compose.NTQSCompositionLocalsKt")
        val content = locals.getMethod("getLocalNTDs1MediaSlotContent").invoke(null)
        val visible = locals.getMethod("getLocalNTDs1MediaSlotVisible").invoke(null)
        val composerClass = ctx.findClass("androidx.compose.runtime.Composer")
        val int = Int::class.javaPrimitiveType
        val consume = composerClass.getMethod("consume", ctx.findClass("androidx.compose.runtime.CompositionLocal"))
        val startGroup = composerClass.getMethod("startReplaceGroup", int)
        val endGroup = composerClass.getMethod("endReplaceGroup")
        val any = Any::class.java
        // (Dp?, Composer, Int); the height is not read.
        val invoke = ctx.findClass("kotlin.jvm.functions.Function3").getMethod("invoke", any, any, any)

        // Media(factory, style, behavior, onDismiss, modifier, …): as wide as Nothing's grid; make
        // it as wide as the tiles, with the tiles' row gap below.
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val float = Float::class.javaPrimitiveType
        val fillWidth = ctx.findClass("androidx.compose.foundation.layout.SizeKt").getMethod("fillMaxWidth", modifierClass, float)
            .invoke(null, modifierClass.getField("Companion").get(null), 1f)
        val padding = ctx.findClass("androidx.compose.foundation.layout.PaddingKt")
            .getMethod("padding-qDBjuR0", modifierClass, float, float, float, float)
        val modifier by lazy {
            padding.invoke(null, fillWidth, 0f, 0f, 0f, HostResources.dimenDp("qs_tile_margin_vertical", Packages.SYSTEM_UI) ?: 0f)
        }
        val style = ctx.findClass("com.android.systemui.media.remedia.ui.compose.MediaPresentationStyle")
        val media = ctx.findClass("com.android.systemui.media.remedia.ui.compose.MediaKt").declaredMethods
            .single { it.name.startsWith("Media-") && it.parameterTypes.getOrNull(1) == style && it.parameterTypes.getOrNull(4) == modifierClass }
        ctx.module.hook(media).intercept { chain ->
            if (!DualShade.on || chain.getArg(1).toString() != "Compact") return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[4] = modifier
            chain.proceed(args)
        }
        return { composer ->
            startGroup.invoke(composer, 0x4e4b444d) // "NKDM"
            try {
                val slot = consume.invoke(composer, content)
                if (consume.invoke(composer, visible) == true && slot != null) invoke.invoke(slot, null, composer, 0)
            } finally {
                endGroup.invoke(composer)
            }
        }
    }

    /**
     * Nothing's brightness and volume slider tiles (`slider_*`, in its separate Quick Settings
     * panel), one column wide and two rows tall. AOSP's tile only knows icons and labels and
     * showed them as "!", and its grid has no row spans. Pages with a slider are laid out here
     * ([TilePacking]): every cell not holding a tile's start gets an empty one, so AOSP's grid
     * puts each tile where it was packed, and the slider is drawn by Nothing's own cell over its
     * own place and the empty one below.
     */
    private fun installSliderTiles(ctx: HookContext) {
        val slider = "com.nothing.systemui.qs.tiles.slider"
        val stateClass = ctx.findClass("$slider.SliderTileState")
        // SliderTileCell(tile, state, modifier, z, composer, changed, default)
        val cell = ctx.findClass("$slider.SliderTileCellKt").declaredMethods
            .single { it.name == "SliderTileCell" && it.parameterCount == 7 }
        val tileViewModel = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.TileViewModel")
        val tileField = tileViewModel.getDeclaredField("tile").apply { isAccessible = true }
        val getState = tileViewModel.getMethod("getState")
        val getCurrentState = tileViewModel.getMethod("getCurrentState")
        val getSpec = tileViewModel.getMethod("getSpec")
        val getExpandable = tileViewModel.getMethod("getExpandable")
        val newTile = tileViewModel.declaredConstructors.single { it.parameterCount == 3 }
        val specClass = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec")
        val specString = specClass.getMethod("getSpec")
        val createSpec = specClass.getMethod("create", String::class.java)
        fun nameOf(tile: Any?) = specString.invoke(getSpec.invoke(tile)) as String

        val gridViewModel = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.InfiniteGridViewModel")
        val split = gridViewModel.declaredMethods.single { it.name == "splitIntoPages" && it.parameterCount == 2 && !it.isBridge }
        val widthOf = gridViewModel.getDeclaredMethod("widthOf", specClass).apply { isAccessible = true }
        val columnsField = gridViewModel.getDeclaredField("columnsWithMediaViewModel").apply { isAccessible = true }
        val getColumns = columnsField.type.getMethod("getColumns")
        ctx.findClassOrNull("com.android.systemui.qs.panels.ui.compose.PaginatedGridLayout")
            ?.declaredMethods?.filter { it.name == "TileGrid" }?.forEach { ctx.deoptimize(it) }
        ctx.module.hook(split).intercept { chain ->
            val tiles = chain.getArg(0) as List<*>
            val rows = chain.getArg(1) as Int
            if (rows < 2 || tiles.none { nameOf(it).startsWith(SLIDER_PREFIX) }) return@intercept chain.proceed()
            val self = chain.thisObject
            val columns = getColumns.invoke(columnsField.get(self)) as Int
            val sizes = tiles.map {
                if (nameOf(it).startsWith(SLIDER_PREFIX)) TilePacking.Size(1, 2)
                else TilePacking.Size(minOf(widthOf.invoke(self, getSpec.invoke(it)) as Int, columns), 1)
            }
            val cells = TilePacking.pack(sizes, columns, rows)
            var gaps = 0
            cells.indices.groupBy { cells[it].page }.toSortedMap().values.map { page ->
                val starts = page.associateBy { cells[it].row * columns + cells[it].column }
                val end = page.maxOf { cells[it].row + sizes[it].height } * columns
                val out = ArrayList<Any?>()
                var at = 0
                while (at < end) {
                    val i = starts[at]
                    if (i != null) {
                        out.add(tiles[i])
                        at += sizes[i].width
                    } else {
                        // Any tile will do behind the empty cell; only its name is used.
                        val any = tiles.first()
                        out.add(newTile.newInstance(tileField.get(any), createSpec.invoke(null, GAP_PREFIX + gaps++), getExpandable.invoke(any)))
                        at++
                    }
                }
                out
            }
        }

        val composerClass = ctx.findClass("androidx.compose.runtime.Composer")
        val int = Int::class.javaPrimitiveType
        val float = Float::class.javaPrimitiveType
        val startGroup = composerClass.getMethod("startReplaceGroup", int)
        val endGroup = composerClass.getMethod("endReplaceGroup")
        val collectAsState = ctx.findClass("androidx.compose.runtime.SnapshotStateKt").getMethod(
            "collectAsState", ctx.findClass("kotlinx.coroutines.flow.Flow"), Any::class.java,
            ctx.findClass("kotlin.coroutines.CoroutineContext"), composerClass, int, int,
        )
        val getValue = ctx.findClass("androidx.compose.runtime.State").getMethod("getValue")

        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val companion = modifierClass.getField("Companion").get(null)
        val then = modifierClass.getMethod("then", modifierClass)
        val sizeKt = ctx.findClass("androidx.compose.foundation.layout.SizeKt")
        val fillWidth = sizeKt.getMethod("fillMaxWidth", modifierClass, float).invoke(null, companion, 1f)
        val height = sizeKt.getMethod("height-3ABfNKs", modifierClass, float)
        val box = ctx.findClass("androidx.compose.foundation.layout.BoxKt").getMethod("Box", modifierClass, composerClass, int)
        val defaults = ctx.findClass(TILE_DEFAULTS)
        val defaultsInstance = defaults.getField("INSTANCE").get(null)
        val tileHeight = defaults.declaredMethods.single { it.name.startsWith("getTileHeight") && it.parameterCount == 2 }
        val dimension = ctx.findClass("androidx.compose.ui.res.PrimitiveResources_androidKt").getMethod("dimensionResource", int, composerClass, int)
        @Suppress("DiscouragedApi")
        fun dimenId(name: String) = HostResources.resources()?.getIdentifier(name, "dimen", Packages.SYSTEM_UI) ?: 0
        val rowGapId by lazy { dimenId("qs_tile_margin_vertical") }
        val cornerId by lazy { dimenId("qs_corner_radius") }
        val roundedShape = ctx.findClass("androidx.compose.foundation.shape.RoundedCornerShapeKt").getMethod("RoundedCornerShape-0680j_4", float)
        // Nothing's cell insets its pill by this much on every side.
        val shellPadding = ctx.findClass("com.nothing.systemui.qs.workspace.workspace.QSTileOuterShellKt")
            .declaredMethods.single { it.name.startsWith("getTILE_PADDING") && it.parameterCount == 0 }.invoke(null) as Float
        val place = overflowLayout(ctx)

        // The same dimensions give the same modifier, so Compose can skip the cell.
        var built: Pair<List<Float>, Any>? = null
        fun sliderModifier(tile: Float, gap: Float, corner: Float): Any {
            val key = listOf(tile, gap, corner, if (shapeRim != null) 1f else 0f)
            built?.let { if (it.first == key) return it.second }
            // One cell in the grid, two drawn, the rim along the pill, the pill's inset outside it.
            var m = then.invoke(height.invoke(null, fillWidth, tile), place(2 * tile + gap, 0f))!!
            shapeRim?.let { m = then.invoke(m, it(roundedShape.invoke(null, corner)!!))!! }
            m = then.invoke(m, place(null, shellPadding))!!
            built = key to m
            return m
        }

        // Tile(contentScope, viewModel, …, composer, changed, changed1, default)
        val tile = ctx.findClass("$INFINITE_GRID.TileKt").declaredMethods.single { it.name == "Tile" && it.parameterCount == 16 }
        ctx.module.hook(tile).intercept { chain ->
            val viewModel = chain.getArg(1)
            val name = runCatching { nameOf(viewModel) }.getOrNull().orEmpty()
            val gap = name.startsWith(GAP_PREFIX)
            if (!gap && !name.startsWith(SLIDER_PREFIX)) return@intercept chain.proceed()
            val composer = chain.getArg(12)
            startGroup.invoke(composer, if (gap) SLIDER_GROUP_KEY + 1 else SLIDER_GROUP_KEY)
            try {
                val h = tileHeight.invoke(defaultsInstance, composer, 6) as Float
                if (gap) {
                    box.invoke(null, height.invoke(null, companion, h), composer, 0)
                } else {
                    val state = getValue.invoke(
                        collectAsState.invoke(null, getState.invoke(viewModel), getCurrentState.invoke(viewModel), null, composer, 0, 2),
                    )
                    val modifier = sliderModifier(
                        h, dimension.invoke(null, rowGapId, composer, 0) as Float, dimension.invoke(null, cornerId, composer, 0) as Float,
                    )
                    if (stateClass.isInstance(state)) cell.invoke(null, tileField.get(viewModel), state, modifier, false, composer, 0, 0)
                }
            } finally {
                endGroup.invoke(composer)
            }
            null
        }
    }

    /**
     * The separate panel switches to the editor and back in stages (Nothing's
     * `Ds1StagedTransitionController`): the next body is laid out unseen, and once it reports that
     * it is there the old one fades out and it fades in. Nothing's grids report and fade
     * themselves; AOSP's did neither, so the editor lay over the tiles until a timeout.
     */
    private class DualEditor(ctx: HookContext) {
        private val locals = ctx.findClass("com.nothing.systemui.qs.workspace.LocalDS1EditOverlayExitHandlerKt")
        private val editPlaced = locals.getMethod("getLocalDS1EditChromePlacedSink").invoke(null)
        private val tilesComposed = locals.getMethod("getLocalDS1QsTilesComposedSink").invoke(null)
        private val composerClass = ctx.findClass("androidx.compose.runtime.Composer")
        private val consume = composerClass.getMethod("consume", ctx.findClass("androidx.compose.runtime.CompositionLocal"))
        private val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        private val companion = modifierClass.getField("Companion").get(null)
        private val then = modifierClass.getMethod("then", modifierClass)
        private val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        private val invoke0 = ctx.findClass("kotlin.jvm.functions.Function0").getMethod("invoke")
        private val invoke2 = ctx.findClass("kotlin.jvm.functions.Function2").getMethod("invoke", Any::class.java, Any::class.java)
        private val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        private val onPlaced = ctx.findClass("androidx.compose.ui.layout.OnPlacedModifierKt").getMethod("onPlaced", modifierClass, function1)
        private val graphicsLayer = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerModifierKt").getMethod("graphicsLayer", modifierClass, function1)
        private val setAlpha = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope").getMethod("setAlpha", Float::class.javaPrimitiveType)
        private val loader = ctx.classLoader

        /** The transition's state, remembered by the panel. */
        @Volatile private var controller: java.lang.ref.WeakReference<Any>? = null

        /** Modifiers by the panel's callback, so a recomposition passes the same one. */
        private val edit = WeakHashMap<Any, Any>()
        private val grid = WeakHashMap<Any, Pair<Int, Any>>()

        init {
            val controllerClass = ctx.findClass("com.nothing.systemui.qs.workspace.Ds1StagedTransitionController")
            val getEditAlpha = controllerClass.getMethod("getEditAlpha")
            val getValue = ctx.findClass("androidx.compose.animation.core.Animatable").getMethod("getValue")
            controllerClass.declaredConstructors.filter { !it.isSynthetic }.forEach { c ->
                ctx.module.hook(c).intercept { chain ->
                    chain.proceed().also { controller = java.lang.ref.WeakReference(chain.thisObject!!) }
                }
            }
            // EditTileGrid(tiles, modifier, onAdd, onRemove, onSetTiles, onStopEditing, composer, changed)
            val editGrid = ctx.findClass(INFINITE_GRID_LAYOUT).declaredMethods
                .single { it.name == "EditTileGrid" && it.parameterCount == 8 && !it.isBridge }
            ctx.module.hook(editGrid).intercept { chain ->
                if (!DualShade.on) return@intercept chain.proceed()
                val sink = consume.invoke(chain.getArg(6), editPlaced) ?: return@intercept chain.proceed()
                val ours = synchronized(edit) {
                    edit.getOrPut(sink) {
                        val placed = onPlaced.invoke(null, companion, lambda("QsEditorPlaced") { invoke0.invoke(sink) })
                        graphicsLayer.invoke(null, placed, lambda("QsEditorAlpha") { scope ->
                            val alpha = controller?.get()?.let { getValue.invoke(getEditAlpha.invoke(it)) as Float } ?: 1f
                            setAlpha.invoke(scope, alpha)
                        })
                    }
                }
                val given = chain.getArg(1)
                if (io.github.kev1nweng.nothingkit.xposed.util.ModifierChain.contains(given, ours)) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                args[1] = then.invoke(ours, given)
                chain.proceed(args)
            }
        }

        /** [modifier] reporting the tiles' placement, for the way back from the editor. */
        fun gridModifier(modifier: Any, tiles: Int, composer: Any): Any {
            val sink = consume.invoke(composer, tilesComposed) ?: return modifier
            val (_, ours) = synchronized(grid) {
                grid[sink]?.takeIf { it.first == tiles } ?: (tiles to onPlaced.invoke(
                    null, companion, lambda("QsTilesPlaced") { invoke2.invoke(sink, tiles, tiles) },
                )!!).also { grid[sink] = it }
            }
            return then.invoke(modifier, ours)!!
        }

        private fun lambda(name: String, body: (Any) -> Unit): Any =
            Proxy.newProxyInstance(loader, arrayOf(function1)) { p, m, args ->
                when (m.name) {
                    "equals" -> p === args?.get(0)
                    "hashCode" -> System.identityHashCode(p)
                    "toString" -> "NothingKit.$name"
                    else -> body(args!![0]!!).let { unit }
                }
            }
    }

    /**
     * AOSP's editor only knows the stock tiles: the slider tiles were missing there, and saving a
     * new order dropped them from the panel. They join its list with separate panels.
     */
    private fun installSliderEditing(ctx: HookContext) {
        val specClass = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec")
        val getSpec = specClass.getMethod("getSpec")
        val createSpec = specClass.getMethod("create", String::class.java)
        val names = listOf("${SLIDER_PREFIX}brightness", "${SLIDER_PREFIX}volume")
        val stock = ctx.findClass("com.android.systemui.qs.panels.data.repository.StockTilesRepository").getDeclaredMethod("getStockTiles")
        val interactor = ctx.findClass("com.android.systemui.qs.panels.domain.interactor.EditTilesListInteractor")
        val getTiles = interactor.declaredMethods.single { it.name == "getTilesToEdit" && it.parameterCount == 1 }
        val editData = interactor.getDeclaredMethod("ntLegacyTileEditData", specClass)
        val model = "com.android.systemui.common.shared.model"
        val text = ctx.findClass("$model.Text\$Loaded").getConstructor(String::class.java)
        val description = ctx.findClass("$model.ContentDescription\$Loaded").getConstructor(String::class.java)
        val icon = ctx.findClass("$model.Icon\$Resource").declaredConstructors.single { it.parameterCount == 2 }
        val data = editData.returnType.declaredConstructors.single { it.parameterCount == 6 && !it.isSynthetic }
        val unknown = data.parameterTypes[5].getField("UNKNOWN").get(null)
        // Both are small enough to be inlined there.
        ctx.deoptimize(getTiles)
        ctx.module.hook(stock).intercept { chain ->
            val tiles = chain.proceed() as List<*>
            if (!DualShade.on) return@intercept tiles
            val known = tiles.mapTo(HashSet()) { getSpec.invoke(it) }
            tiles + names.filter { it !in known }.map { createSpec.invoke(null, it) }
        }
        ctx.module.hook(editData).intercept { chain ->
            val name = getSpec.invoke(chain.getArg(0)) as String
            if (name !in names) return@intercept chain.proceed()
            val brightness = name.endsWith("brightness")
            val label = if (brightness) HostText.pick("Brightness", "亮度") else HostText.pick("Volume", "音量")
            @Suppress("DiscouragedApi")
            val drawable = HostResources.resources()!!
                .getIdentifier(if (brightness) "ic_brightness_full" else "ic_volume_media", "drawable", Packages.SYSTEM_UI)
            data.newInstance(chain.getArg(0), icon.newInstance(drawable, description.newInstance(label)), text.newInstance(label), null, null, unknown)
        }
    }

    /**
     * Modifiers that lay the content out larger than the place it takes: [height] dp tall (null:
     * as tall as the place) and `outset` dp beyond every side.
     */
    private fun overflowLayout(ctx: HookContext): (height: Float?, outset: Float) -> Any {
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val companion = modifierClass.getField("Companion").get(null)
        val function3 = ctx.findClass("kotlin.jvm.functions.Function3")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val int = Int::class.javaPrimitiveType
        val long = Long::class.javaPrimitiveType
        val layout = ctx.findClass("androidx.compose.ui.layout.LayoutModifierKt").getMethod("layout", modifierClass, function3)
        val constraints = ctx.findClass("androidx.compose.ui.unit.Constraints")
        val unbox = constraints.getMethod("unbox-impl")
        val maxWidth = constraints.getMethod("getMaxWidth-impl", long)
        val maxHeight = constraints.getMethod("getMaxHeight-impl", long)
        val newConstraints = ctx.findClass("androidx.compose.ui.unit.ConstraintsKt").getMethod("Constraints", int, int, int, int)
        val measure = ctx.findClass("androidx.compose.ui.layout.Measurable").getMethod("measure-BRTryo0", long)
        val measureScope = ctx.findClass("androidx.compose.ui.layout.MeasureScope")
        val measured = measureScope.getMethod("layout", int, int, Map::class.java, function1)
        val density = ctx.findClass("androidx.compose.ui.unit.Density").getMethod("getDensity")
        val placeable = ctx.findClass("androidx.compose.ui.layout.Placeable")
        val place = ctx.findClass("androidx.compose.ui.layout.Placeable\$PlacementScope")
            .getMethod("place", placeable, int, int, Float::class.javaPrimitiveType)
        fun lambda(iface: Class<*>, name: String, body: (Array<Any?>) -> Any?): Any =
            Proxy.newProxyInstance(ctx.classLoader, arrayOf(iface)) { p, m, args ->
                when (m.name) {
                    "equals" -> p === args?.get(0)
                    "hashCode" -> System.identityHashCode(p)
                    "toString" -> "NothingKit.$name"
                    else -> body(args!!)
                }
            }
        return { height, outset ->
            layout.invoke(null, companion, lambda(function3, "QsSliderLayout") { a ->
                val d = density.invoke(a[0]) as Float
                val c = unbox.invoke(a[2]) as Long
                val w = maxWidth.invoke(null, c) as Int
                val h = maxHeight.invoke(null, c) as Int
                val out = Math.round(outset * d)
                val cw = w + 2 * out
                val ch = (if (height != null) Math.round(height * d) else h) + 2 * out
                val child = measure.invoke(a[1], newConstraints.invoke(null, cw, cw, ch, ch))
                measured.invoke(a[0], w, h, emptyMap<Any, Any>(), lambda(function1, "QsSliderPlace") { b ->
                    place.invoke(b[0], child, -out, -out, 0f)
                    unit
                })
            })!!
        }
    }

    /**
     * For QS collapsing from a later page: every QS-scene tile gets a modifier that records where it
     * is (into [tileCoords], by spec) and a graphicsLayer running [layer] (scope, spec) to shift it.
     * The paginated grid composes all its pages, so the page the collapse starts on stays composed
     * while the pager scrolls back to the first (HorizontalPager keeps only one page either side).
     */
    private fun installLowerRowsStay(
        ctx: HookContext,
        lambda: (Class<*>, String, (Array<Any?>?) -> Any?) -> Any,
        tileCoords: MutableMap<String, Any>,
        layer: (Any, String) -> Unit,
    ) {
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val then = modifierClass.getMethod("then", modifierClass)
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val onPositioned = ctx.findClass("androidx.compose.ui.layout.OnGloballyPositionedModifierKt")
            .getMethod("onGloballyPositioned", modifierClass, function1)
        val graphicsLayer = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerModifierKt")
            .getMethod("graphicsLayer", modifierClass, function1)
        val getContentKey = ctx.findClass("com.android.compose.animation.scene.BaseContentScope").getMethod("getContentKey")
        val shadeScene = ctx.findClass("com.android.systemui.scene.shared.model.Scenes").getField("Shade").get(null)
        val tileSpecOf = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.TileViewModel").getMethod("getSpec")
        val specString = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec").getMethod("getSpec")

        // Built once per spec from Modifier.Companion: stable, so Compose keeps skipping the tiles.
        val modifiers = java.util.concurrent.ConcurrentHashMap<String, Any>()
        fun modifierFor(spec: String): Any = modifiers.getOrPut(spec) {
            val track = onPositioned.invoke(null, modifierCompanion, lambda(function1, "QsTilePosition") { a ->
                tileCoords[spec] = a!![0]!!
                unit
            })
            graphicsLayer.invoke(null, track, lambda(function1, "QsTileCollapseShift") { a ->
                layer(a!![0]!!, spec)
                unit
            })
        }
        // Tile(contentScope, viewModel, iconOnly, squishiness, scope, bounceable, haptics, modifier,
        //      isVisible, requestToggleTextFeedback, detailsViewModel, isEditing, composer, changed, changed1, default)
        val tile = ctx.findClass("$INFINITE_GRID.TileKt").declaredMethods.single { it.name == "Tile" && it.parameterCount == 16 }
        ctx.module.hook(tile).intercept { chain ->
            val spec = runCatching {
                if (getContentKey.invoke(chain.getArg(0)) == shadeScene) null
                else specString.invoke(tileSpecOf.invoke(chain.getArg(1))) as String
            }.getOrNull() ?: return@intercept chain.proceed()
            val ours = modifierFor(spec)
            val args = chain.args.toTypedArray()
            // Tile is a ContentScope extension: the receiver takes no default-mask bit, so the
            // modifier (parameter 7) is bit 6.
            val mask = args[15] as Int
            // A restart passes the modifier it got last time: ours is in it already.
            if (mask and (1 shl 6) == 0 && io.github.kev1nweng.nothingkit.xposed.util.ModifierChain.contains(args[7], ours)) return@intercept chain.proceed()
            args[7] = if (args[7] == null || mask and (1 shl 6) != 0) ours else then.invoke(args[7], ours)
            args[15] = mask and (1 shl 6).inv()
            chain.proceed(args)
        }

        // HorizontalPager(state, modifier, contentPadding, pageSize, beyondViewportPageCount, …), called
        // from PaginatedGridLayout.TileGrid.
        val pager = ctx.findClass("androidx.compose.foundation.pager.PagerKt").declaredMethods
            .single { it.name.startsWith("HorizontalPager-") && it.parameterCount == 19 }
        val getPageCount = ctx.findClass("androidx.compose.foundation.pager.PagerState").getMethod("getPageCount")
        val inGrid = ThreadLocal<Boolean>()
        val paginated = ctx.findClass("com.android.systemui.qs.panels.ui.compose.PaginatedGridLayout")
            .declaredMethods.single { it.name == "TileGrid" && it.parameterCount == 7 }
        ctx.module.hook(paginated).intercept { chain ->
            val outer = inGrid.get()
            inGrid.set(true)
            try {
                chain.proceed()
            } finally {
                inGrid.set(outer)
            }
        }
        ctx.module.hook(pager).intercept { chain ->
            if (inGrid.get() != true) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            val pages = runCatching { getPageCount.invoke(args[0]) as Int }.getOrDefault(0)
            args[4] = maxOf(args[4] as Int, pages - 1)
            chain.proceed(args)
        }
        ctx.log("QS collapse: rows below the first two stay put")
    }

    private val inTileLabels = ThreadLocal<Boolean>()
    private val singleTarget = ThreadLocal<Boolean>()

    private fun installTileLayout(ctx: HookContext) {
        val defaults = ctx.findClassOrNull(TILE_DEFAULTS)
        if (defaults == null) {
            ctx.logError("CommonTileDefaults not found; tiles keep AOSP's layout")
            return
        }
        val dims = mapOf(
            "getTileArrangementPadding-D9Ej5fM" to TILE_LABEL_GAP_DP,
        )
        for ((name, value) in dims) {
            val method = defaults.declaredMethods.singleOrNull { it.name == name }
            if (method == null) {
                ctx.logError("CommonTileDefaults.$name not found")
                continue
            }
            ctx.module.hook(method).intercept { chain ->
                chain.proceed()
                value
            }
        }
        // The arrangement padding is a plain getter: keep it from being inlined.
        ctx.findClassOrNull("$INFINITE_GRID.TileKt")?.declaredMethods
            ?.filter { it.name.startsWith("tileHorizontalArrangement") || it.name.startsWith("LargeTileContent") }
            ?.forEach { ctx.deoptimize(it) }
        ctx.findClassOrNull("$INFINITE_GRID.CommonTileKt")?.declaredMethods
            ?.filter { it.name.startsWith("LargeTileContent") }
            ?.forEach { ctx.deoptimize(it) }

        // Labels: AOSP's titleSmallEmphasized (14sp) / labelMedium (12sp) are smaller than
        // Nothing's 16sp tile labels; use the next step up while the labels compose.
        val labels = ctx.findClassOrNull("$INFINITE_GRID.CommonTileKt")?.declaredMethods
            ?.singleOrNull { it.name == "LargeTileLabels" && !it.isSynthetic }
        val typography = ctx.findClassOrNull("androidx.compose.material3.Typography")
        if (labels == null || typography == null) {
            ctx.logError("LargeTileLabels not found; tile labels keep AOSP's size")
            return
        }
        ctx.deoptimize(labels)
        // Single-target tiles (no onClick for a separate toggle) draw their icon without a
        // background, centered in the 56dp toggle target; pull their labels left by the icon's
        // side margin in that target, so the gap to the icon matches the dual-target tiles.
        val largeContent = ctx.findClassOrNull("$INFINITE_GRID.CommonTileKt")?.declaredMethods
            ?.singleOrNull { it.name == "LargeTileContent" && it.parameterCount == 17 }
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val float = Float::class.javaPrimitiveType
        val offset = ctx.findClass("androidx.compose.foundation.layout.OffsetKt")
            .getMethod("offset-VpY3zN4", modifierClass, float, float)
        val shifted: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
        if (largeContent == null) {
            ctx.logError("LargeTileContent not found; single-target labels keep AOSP's position")
        } else {
            ctx.module.hook(largeContent).intercept { chain ->
                val outer = singleTarget.get()
                singleTarget.set(chain.getArg(11) == null)
                try {
                    chain.proceed()
                } finally {
                    singleTarget.set(outer)
                }
            }
        }
        ctx.module.hook(labels).intercept { chain ->
            val outer = inTileLabels.get()
            inTileLabels.set(true)
            try {
                val modifier = chain.getArg(3)
                if (singleTarget.get() == true && modifier != null && modifier !in shifted) {
                    val args = chain.args.toTypedArray()
                    // Restarts of LargeTileLabels get this modifier back: don't shift it twice.
                    args[3] = offset.invoke(null, modifier, -SINGLE_TARGET_LABEL_SHIFT_DP, 0f)!!.also { shifted.add(it) }
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            } finally {
                inTileLabels.set(outer)
            }
        }
        val swaps = mapOf("getTitleSmallEmphasized" to "getTitleMediumEmphasized", "getLabelMedium" to "getBodyMedium")
        for ((from, to) in swaps) {
            val original = typography.getMethod(from)
            val replacement = typography.getMethod(to)
            ctx.module.hook(original).intercept { chain ->
                if (inTileLabels.get() == true) replacement.invoke(chain.thisObject) else chain.proceed()
            }
        }
    }

}
