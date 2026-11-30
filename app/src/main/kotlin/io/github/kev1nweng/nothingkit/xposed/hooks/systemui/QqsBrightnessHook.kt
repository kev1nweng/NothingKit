package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Proxy

/**
 * A brightness slider under the quick quick settings row in the collapsed shade.
 *
 * The shade scene (`ShadeSceneKt.SingleShade`) puts `QuickQuickSettingsKt.QuickQuickSettings` in a
 * top-start Box only when the grid is not Nothing's paged one (`NTPagedGridLayout` gets its own
 * fixed-height slot), i.e. with [Features.AOSP_QUICK_SETTINGS]. The QQS modifier gets bottom padding
 * for the slider, and the slider is composed right after QQS in the same Box, aligned to its bottom:
 * `BrightnessSliderContainer` inside `contentScope.Element(QuickSettings.Elements.BrightnessSlider)`,
 * the key the QS scene uses for its own slider, so Shade ↔ QS moves one slider between the two.
 * The view model is our own `BrightnessSliderViewModel` from its dagger factory (captured when
 * the graph builds it), created and activated by `rememberViewModel` like the scene's own.
 * Shade → QS shares the QQS tiles, but the QS grid ([AospQuickSettingsHook]'s chrome slot) lives
 * in the QS scene's nested layout, idle during Shade ↔ QS, so the tiles QQS doesn't show had no
 * transition at all: full alpha from the first frame, under the slider still moving down. Those
 * tiles (`TileKt.Tile` outside the shade scene, spec not in QQS) are clipped to above the moving
 * slider, which covers them as the media carousel used to (see [hookRows]).
 * Shared, the slider element is laid out at a size lerped toward the QS side's, which measures short
 * mid-transition (the slider shrank by up to a quarter, then snapped back), so every
 * `BrightnessSliderContainer` measures at its own height (`wrapContentHeight(unbounded = true)`).
 * Restarts (`$changed` bit 0, QQS recomposing alone from its update scope) pass through untouched:
 * they re-call QQS with the already padded modifier, and emitting the slider there would add groups
 * inside QQS's restart.
 */
object QqsBrightnessHook : Hook {
    override val feature = Features.QQS_BRIGHTNESS
    override val targets = setOf(Packages.SYSTEM_UI)

    /**
     * The visible slider (measured), the gap above it (the shade's own QQS → media gap), and the
     * container's padding under the visible slider. The element is padded like the QS scene's
     * (`qs_brightness_margin_top` above and below): a shared element whose two sizes differ is laid
     * out at the lerped size during Shade ↔ QS, which squashed the slider. That transparent padding
     * then hangs over the tiles and the gap below, and the element is shifted down by what lies
     * under the visible slider, so the slider sits [GAP_TOP_DP] under the tiles and ends at the
     * reserved space's bottom.
     */
    private const val SLIDER_DP = 56f
    private const val GAP_TOP_DP = 16f
    private const val CONTAINER_BOTTOM_PAD_DP = 6f
    private const val QS_MARGIN_FALLBACK_DP = 11f
    private const val GROUP_KEY = 0x4e4b5142 // "NKQB"

    private var factory: Any? = null

    override fun install(ctx: HookContext) {
        val cl = ctx.classLoader
        val float = Float::class.javaPrimitiveType
        val int = Int::class.javaPrimitiveType

        val factoryImpl = ctx.findClass("com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel_Factory_Impl")
        factoryImpl.declaredConstructors.forEach { c ->
            ctx.module.hook(c).intercept { chain -> chain.proceed().also { factory = chain.thisObject } }
        }
        val factoryIface = ctx.findClass("com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel\$Factory")
        val createVm = factoryIface.getMethod("create", Boolean::class.javaPrimitiveType)
        // The QS container builds its slider from the same factory; capture it there too.
        ctx.findClassOrNull("com.android.systemui.qs.ui.viewmodel.QuickSettingsContainerViewModel")
            ?.declaredConstructors?.forEach { c ->
                ctx.module.hook(c).intercept { chain ->
                    chain.proceed().also { if (factory == null) factory = chain.getArg(0) }
                }
            }

        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val composerClass = ctx.findClass("androidx.compose.runtime.Composer")
        val function0 = ctx.findClass("kotlin.jvm.functions.Function0")
        val function3 = ctx.findClass("kotlin.jvm.functions.Function3")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val paddingKt = ctx.findClass("androidx.compose.foundation.layout.PaddingKt")
        val padding4 = paddingKt.getMethod("padding-qDBjuR0", modifierClass, float, float, float, float)
        val fillMaxWidth = ctx.findClass("androidx.compose.foundation.layout.SizeKt").getMethod("fillMaxWidth", modifierClass, float)
        val alignment = ctx.findClass("androidx.compose.ui.Alignment")
        val alignmentCompanion = alignment.getField("Companion").get(null)
        val bottomCenter = alignmentCompanion.javaClass.getMethod("getBottomCenter").invoke(alignmentCompanion)
        val boxScope = ctx.findClass("androidx.compose.foundation.layout.BoxScopeInstance")
        val boxScopeInstance = boxScope.getField("INSTANCE").get(null)
        val align = boxScope.getMethod("align", modifierClass, alignment)

        val elements = ctx.findClass("com.android.systemui.qs.shared.ui.QuickSettings\$Elements")
        val brightnessKey = elements.getMethod("getBrightnessSlider").invoke(elements.getField("INSTANCE").get(null))
        val elementKey = ctx.findClass("com.android.compose.animation.scene.ElementKey")
        val baseContentScope = ctx.findClass("com.android.compose.animation.scene.BaseContentScope")
        val element = baseContentScope.getMethod("Element", elementKey, modifierClass, function3, composerClass, int)

        val rememberViewModel = ctx.findClass("com.android.systemui.lifecycle.SysUiViewModelKt").getMethod(
            "rememberViewModel", String::class.java, Any::class.java,
            ctx.findClass("kotlin.coroutines.CoroutineContext"), function0, composerClass, int, int,
        )
        val sliderKt = ctx.findClass("com.android.systemui.brightness.ui.compose.BrightnessSliderKt")
        val sliderContainer = sliderKt.declaredMethods.single { it.name == "BrightnessSliderContainer" && it.parameterCount == 7 }
        val containerColors = ctx.findClass("com.android.systemui.brightness.ui.compose.ContainerColors")
        val colorsCtor = containerColors.declaredConstructors.single { it.parameterCount == 3 && it.parameterTypes[0] == Long::class.javaPrimitiveType }
        val colorsCompanion = containerColors.getField("Companion").get(null)
        val defaultContainerColor = colorsCompanion.javaClass.getMethod("getDefaultContainerColor", composerClass, int)
        val colorCompanion = ctx.findClass("androidx.compose.ui.graphics.Color").getField("Companion").get(null)
        val transparent = colorCompanion.javaClass.getMethod("getTransparent-0d7_KjU").invoke(colorCompanion) as Long

        val startReplaceGroup = composerClass.getMethod("startReplaceGroup", int)
        val endReplaceGroup = composerClass.getMethod("endReplaceGroup")

        fun lambda(iface: Class<*>, name: String, body: (Array<Any?>?) -> Any?): Any = lambdaIn(cl, iface, name, body)

        // Built once: stable objects keep Compose's skipping intact.
        val createViewModel = lambda(function0, "qqsBrightnessViewModel") { createVm.invoke(factory, false) }
        // SystemUI's resources only exist once its Application does; resolve on first use.
        val qsMargin by lazy {
            io.github.kev1nweng.nothingkit.xposed.util.HostResources.resources()?.let { res ->
                @Suppress("DiscouragedApi")
                val id = res.getIdentifier("qs_brightness_margin_top", "dimen", Packages.SYSTEM_UI)
                if (id != 0) res.getDimension(id) / res.displayMetrics.density else null
            } ?: QS_MARGIN_FALLBACK_DP
        }
        val sliderModifier by lazy { padding4.invoke(null, modifierCompanion, 0f, qsMargin, 0f, qsMargin) }
        // As wide as the tiles: the Box is the tile grid's width.
        val offset = ctx.findClass("androidx.compose.foundation.layout.OffsetKt").getMethod("offset-VpY3zN4", modifierClass, float, float)
        val elementModifier by lazy {
            offset.invoke(
                null, fillMaxWidth.invoke(null, align.invoke(boxScopeInstance, modifierCompanion, bottomCenter), 1f),
                0f, qsMargin + CONTAINER_BOTTOM_PAD_DP,
            )
        }
        val reserved = GAP_TOP_DP + SLIDER_DP

        val trackers = runCatching { hookRows(ctx, lambda = ::lambdaIn) }
            .onFailure { ctx.logError("QS-only tiles transition not installed; they show at once on Shade → QS", it) }
            .getOrNull()

        // Shade ↔ QS lays the shared slider element out at a size lerped toward the QS one, and the
        // QS side measures short while its nested layout settles: the slider shrank by up to a
        // quarter and snapped back at the end. Every slider container measures at its own height
        // instead (centered, allowed past the element's bounds).
        runCatching {
            val vertical = ctx.findClass("androidx.compose.ui.Alignment\$Vertical")
            val centerVertically = alignmentCompanion.javaClass.getMethod("getCenterVertically").invoke(alignmentCompanion)
            val wrapContentHeight = ctx.findClass("androidx.compose.foundation.layout.SizeKt")
                .getMethod("wrapContentHeight", modifierClass, vertical, Boolean::class.javaPrimitiveType)
            val natural = wrapContentHeight.invoke(null, modifierCompanion, centerVertically, true)
            val then = modifierClass.getMethod("then", modifierClass)
            // BrightnessSliderContainer(viewModel, modifier, colors, dimensions, composer, changed, default)
            ctx.module.hook(sliderContainer).intercept { chain ->
                if ((chain.getArg(5) as Int) and 1 != 0) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                val mask = args[6] as Int
                val inner = if (args[1] == null || mask and 0b10 != 0) modifierCompanion else args[1]
                val track = trackers?.let { if (inner === sliderModifier) it.shade else it.qs }
                args[1] = then.invoke(natural, if (track != null) then.invoke(inner, track) else inner)
                args[6] = mask and 0b10.inv()
                chain.proceed(args)
            }
        }.onFailure { ctx.logError("Brightness slider height pin not installed; it squashes during Shade ↔ QS", it) }


        val getTileViewModels = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.QuickQuickSettingsViewModel").getMethod("getTileViewModels")
        val getTile = ctx.findClass("com.android.systemui.qs.panels.shared.model.SizedTile").getMethod("getTile")
        val tileSpecOf = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.TileViewModel").getMethod("getSpec")
        val specString = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec").getMethod("getSpec")
        val qqs = ctx.findClass("com.android.systemui.qs.panels.ui.compose.QuickQuickSettingsKt")
            .declaredMethods.single { it.name == "QuickQuickSettings" && it.parameterCount == 7 }
        ctx.module.hook(qqs).intercept { chain ->
            val composer = chain.getArg(4)
            // Bit 0 of $changed marks a restart: QQS recomposing on its own through its update
            // scope, with the modifier we already padded and our slider already in the parent.
            if ((chain.getArg(5) as Int) and 1 != 0) return@intercept chain.proceed()
            shadeScope = chain.getArg(0)
            runCatching {
                @Suppress("UNCHECKED_CAST")
                val tiles = getTileViewModels.invoke(chain.getArg(1)) as List<Any>
                qqsSpecs = tiles.mapTo(HashSet()) { specString.invoke(tileSpecOf.invoke(getTile.invoke(it))) as String }
            }
            val args = chain.args.toTypedArray()
            if (factory != null) {
                args[2] = padding4.invoke(null, args[2] ?: modifierCompanion, 0f, 0f, 0f, reserved)
            }
            val result = chain.proceed(args)
            startReplaceGroup.invoke(composer, GROUP_KEY)
            try {
                if (factory != null) {
                    val viewModel = rememberViewModel.invoke(null, "nothingkit_qqs_brightness", null, null, createViewModel, composer, 6, 6)
                    val content = lambda(function3, "qqsBrightnessSlider") { a ->
                        val c = a!![1]
                        val colors = colorsCtor.newInstance(transparent, defaultContainerColor.invoke(colorsCompanion, c, 6), null)
                        // Default dimensions (mask bit 3).
                        sliderContainer.invoke(null, viewModel, sliderModifier, colors, null, c, 0, 8)
                        unit
                    }
                    element.invoke(chain.getArg(0), brightnessKey, elementModifier, content, composer, 0)
                }
            } finally {
                endReplaceGroup.invoke(composer)
            }
            result
        }
    }

    private fun lambdaIn(cl: ClassLoader, iface: Class<*>, name: String, body: (Array<Any?>?) -> Any?): Any =
        Proxy.newProxyInstance(cl, arrayOf(iface)) { proxy, m, args ->
            when (m.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "NothingKit.$name"
                else -> body(args)
            }
        }

    /** Spec strings of the tiles QQS shows (Nothing's `TileSpec.equals` also compares the cell). */
    @Volatile private var qqsSpecs: Set<String> = emptySet()

    /** The shade scene's content scope, from QQS: its layout runs Shade ↔ QS. */
    @Volatile private var shadeScope: Any? = null

    /** Coordinates of the shade's slider container and the QS one's, and which of them drew last. */
    @Volatile private var shadeSliderCoords: Any? = null
    @Volatile private var qsSliderCoords: Any? = null
    @Volatile private var qsSliderDrawn = true

    /** Modifiers [hookRows] hands to the slider containers to track them. */
    private class SliderTrackers(val shade: Any, val qs: Any)

    /**
     * The QS-only tiles. They are drawn at their final place from the first frame of Shade ↔ QS
     * (the nested layout is idle). Without the QQS slider the media carousel moving down covered
     * them; now the slider moves over them first, so each tile is drawn only above the slider
     * capsule's outline extended downward: above its top edge and beside its two top rounded
     * corners (the capsule is translucent over the shade blur: nothing may show through it), using the live root positions of the tile and of whichever slider container drew last
     * (a shared element draws in one scene only). Idle in QS the slider is below every row, so
     * nothing is cut.
     * Any running transition re-runs the clip (its progress is read there), so collapsing
     * QS → Gone keeps it too.
     */
    private fun hookRows(
        ctx: HookContext,
        lambda: (ClassLoader, Class<*>, String, (Array<Any?>?) -> Any?) -> Any,
    ): SliderTrackers {
        val cl = ctx.classLoader
        val float = Float::class.javaPrimitiveType
        val baseScope = ctx.findClass("com.android.compose.animation.scene.BaseContentScope")
        val getLayoutState = baseScope.getMethod("getLayoutState")
        val getContentKey = baseScope.getMethod("getContentKey")
        val getTransitionState = ctx.findClass("com.android.compose.animation.scene.SceneTransitionLayoutState").getMethod("getTransitionState")
        val transitionClass = ctx.findClass("com.android.compose.animation.scene.content.state.TransitionState\$Transition")
        val getProgress = transitionClass.getMethod("getProgress")
        val scenes = ctx.findClass("com.android.systemui.scene.shared.model.Scenes")
        val shadeScene = scenes.getField("Shade").get(null)

        val stateClass = ctx.findClass("com.android.compose.animation.scene.SceneTransitionLayoutState")
        val getCurrentTransitions = stateClass.getMethod("getCurrentTransitions")

        /** Reads the state and progress of every running transition, so the caller re-runs on changes. */
        fun observeTransitions() {
            runCatching {
                val layoutState = getLayoutState.invoke(shadeScope ?: return)
                getTransitionState.invoke(layoutState)
                for (transition in getCurrentTransitions.invoke(layoutState) as List<*>) getProgress.invoke(transition)
            }
        }

        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val then = modifierClass.getMethod("then", modifierClass)
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val drawWithContent = ctx.findClass("androidx.compose.ui.draw.DrawModifierKt").getMethod("drawWithContent", modifierClass, function1)
        val drawScope = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawScope")
        val getDrawContext = drawScope.getMethod("getDrawContext")
        val getDrawSize = drawScope.getMethod("getSize-NH-jbRc")
        val drawContext = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawContext")
        val getCanvas = drawContext.getMethod("getCanvas")
        val canvasClass = ctx.findClass("androidx.compose.ui.graphics.Canvas")
        val drawContent = ctx.findClass("androidx.compose.ui.graphics.drawscope.ContentDrawScope").getMethod("drawContent")
        val coordinates = ctx.findClass("androidx.compose.ui.layout.LayoutCoordinates")
        val positionInRoot = ctx.findClass("androidx.compose.ui.layout.LayoutCoordinatesKt").getMethod("positionInRoot", coordinates)
        val getSize = coordinates.methods.single { it.name.startsWith("getSize") && it.parameterCount == 0 }
        val onPositioned = ctx.findClass("androidx.compose.ui.layout.OnGloballyPositionedModifierKt").getMethod("onGloballyPositioned", modifierClass, function1)

        // Offset packs x in the high 32 bits, y in the low; IntSize likewise width / height.
        fun height(c: Any): Float = ((getSize.invoke(c) as Long).toInt()).toFloat()
        val isAttached = coordinates.getMethod("isAttached")
        fun tracker(name: String, record: (Any) -> Unit): Any =
            onPositioned.invoke(null, modifierCompanion, lambda(cl, function1, name) { a -> record(a!![0]!!); unit })
        val qsScene = scenes.getField("QuickSettings").get(null)
        val getFromContent = transitionClass.getMethod("getFromContent")
        val getToContent = transitionClass.getMethod("getToContent")

        /**
         * Whether [scene] takes part in the newest transition state (read in draw, so the slider
         * redraws when it changes). Swiping on before QS → Shade settles runs Shade → Gone with
         * QS → Shade still finishing: both scenes stay composed, and the QS slider, drawn there
         * for a frame, stayed on screen (its cached display list) until the old transition ended.
         */
        fun inNewestState(scene: Any): Boolean = runCatching {
            val state = getTransitionState.invoke(getLayoutState.invoke(shadeScope ?: return true))
            if (transitionClass.isInstance(state)) getFromContent.invoke(state) == scene || getToContent.invoke(state) == scene
            else state!!.javaClass.getMethod("getCurrentScene").invoke(state) == scene
        }.getOrDefault(true)

        fun drawMark(name: String, qs: Boolean): Any =
            drawWithContent.invoke(null, modifierCompanion, lambda(cl, function1, name) { a ->
                if (inNewestState(if (qs) qsScene else shadeScene)) {
                    qsSliderDrawn = qs
                    drawContent.invoke(a!![0])
                }
                unit
            })

        val trackers = SliderTrackers(
            shade = then.invoke(tracker("qqsSliderTrack") { shadeSliderCoords = it }, drawMark("qqsSliderDraw", false)),
            qs = then.invoke(tracker("qsSliderTrack") { qsSliderCoords = it }, drawMark("qsSliderDraw", true)),
        )

        fun hostDimen(name: String): Float? = io.github.kev1nweng.nothingkit.xposed.util.HostResources.resources()?.let { res ->
            @Suppress("DiscouragedApi")
            val id = res.getIdentifier(name, "dimen", Packages.SYSTEM_UI)
            if (id != 0) res.getDimension(id) else null
        }
        // Nothing's capsule; the container around it can be taller.
        val capsuleHeight by lazy { hostDimen("nt_brightness_capsule_height") ?: 0f }
        val capsuleCorner by lazy { hostDimen("nt_brightness_capsule_corner") }
        val getNativeCanvas = ctx.findClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt").getMethod("getNativeCanvas", canvasClass)
        val capsulePath = android.graphics.Path()
        val radii = FloatArray(8)

        /** Live root bounds (left, top, right) of the drawn slider capsule, null if unknown. */
        fun sliderCapsule(): FloatArray? {
            val c = (if (qsSliderDrawn) qsSliderCoords else shadeSliderCoords) ?: return null
            if (isAttached.invoke(c) != true) return null
            val pos = positionInRoot.invoke(null, c) as Long
            val left = Float.fromBits((pos ushr 32).toInt())
            val top = Float.fromBits(pos.toInt()) + (height(c) - capsuleHeight).coerceAtLeast(0f) / 2f
            return floatArrayOf(left, top, left + ((getSize.invoke(c) as Long) ushr 32).toInt())
        }

        /**
         * Draws the tile only outside the drawn slider capsule extended downward: above its top
         * edge, and beside its two top rounded corners.
         */
        fun clipFor(tileCoords: () -> Any?) = lambda(cl, function1, "qsOnlyTileClip") { a ->
            val scope = a!![0]!!
            observeTransitions()
            val capsule = sliderCapsule()
            val tile = tileCoords()
            if (capsule == null || tile == null || isAttached.invoke(tile) != true) {
                drawContent.invoke(scope)
                return@lambda unit
            }
            val tilePos = positionInRoot.invoke(null, tile) as Long
            val tileX = Float.fromBits((tilePos ushr 32).toInt())
            val tileY = Float.fromBits(tilePos.toInt())
            val size = getDrawSize.invoke(scope) as Long
            val height = Float.fromBits(size.toInt())
            val top = capsule[1] - tileY
            if (top >= height) {
                drawContent.invoke(scope)
            } else {
                val canvas = getCanvas.invoke(getDrawContext.invoke(scope))
                val native = getNativeCanvas.invoke(null, canvas) as android.graphics.Canvas
                val r = capsuleCorner ?: (capsuleHeight / 2f)
                radii[0] = r; radii[1] = r; radii[2] = r; radii[3] = r
                capsulePath.rewind()
                capsulePath.addRoundRect(
                    capsule[0] - tileX, top, capsule[2] - tileX, maxOf(height, top) + r + 1f,
                    radii, android.graphics.Path.Direction.CW,
                )
                native.save()
                try {
                    native.clipOutPath(capsulePath)
                    drawContent.invoke(scope)
                } finally {
                    native.restore()
                }
            }
            unit
        }

        // Built once per spec from Modifier.Companion: stable, so Compose keeps skipping the tiles.
        val tileModifiers = java.util.concurrent.ConcurrentHashMap<String, Any>()
        fun modifierFor(spec: String): Any = tileModifiers.getOrPut(spec) {
            var coords: Any? = null
            val track = tracker("qsTileTrack") { coords = it }
            drawWithContent.invoke(null, track, clipFor { coords })
        }

        val tileSpecOf = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.TileViewModel").getMethod("getSpec")
        val specString = ctx.findClass("com.android.systemui.qs.pipeline.shared.TileSpec").getMethod("getSpec")
        // Tile(contentScope, viewModel, iconOnly, squishiness, scope, bounceable, haptics, modifier,
        //      isVisible, requestToggleTextFeedback, detailsViewModel, isEditing, composer, changed, changed1, default)
        val tile = ctx.findClass("com.android.systemui.qs.panels.ui.compose.infinitegrid.TileKt")
            .declaredMethods.single { it.name == "Tile" && it.parameterCount == 16 }
        ctx.module.hook(tile).intercept { chain ->
            val spec = runCatching {
                if (getContentKey.invoke(chain.getArg(0)) == shadeScene) null
                else (specString.invoke(tileSpecOf.invoke(chain.getArg(1))) as String).takeIf { it !in qqsSpecs }
            }.getOrNull() ?: return@intercept chain.proceed()
            val ours = modifierFor(spec)
            val args = chain.args.toTypedArray()
            // Tile is a ContentScope extension: the receiver takes no default-mask bit, so the
            // modifier (parameter 7) is bit 6.
            val mask = args[15] as Int
            args[7] = if (args[7] == null || mask and (1 shl 6) != 0) ours else then.invoke(args[7], ours)
            args[15] = mask and (1 shl 6).inv()
            chain.proceed(args)
        }
        return trackers
    }
}
