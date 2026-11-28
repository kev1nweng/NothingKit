package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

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
 * spacer under Nothing's workspace overlay). That slot is replaced by AOSP's
 * `TileGridKt.TileGrid(contentScope, tileGridViewModel)`, with the scope and view model taken from
 * the enclosing `QuickSettingsContent`.
 */
object AospQuickSettingsHook : Hook {
    override val feature = Features.AOSP_QUICK_SETTINGS

    /** Side inset of the grid, lining it up with the brightness slider. */
    private const val SIDE_PADDING_DP = 33f

    /** The collapsed shade already insets quick-QS by 16dp; line it up with the header too. */
    private const val QQS_EXTRA_PADDING_DP = 17f

    /** Extra room below the status bar / header. */
    private const val QQS_TOP_PADDING_DP = 12f
    private const val GRID_TOP_PADDING_DP = 8f

    private const val QS_SCENE = "com.android.systemui.qs.ui.composable.QuickSettingsSceneKt"
    private const val NT_INFINITE = "com.nothing.systemui.qs.panels.ui.compose.infinitegrid.NTInfiniteGridLayout"

    override fun install(ctx: HookContext) {
        val gridViewModel = ctx.findClass("com.android.systemui.qs.panels.ui.viewmodel.TileGridViewModel")
        val ntInfinite = ctx.findClass(NT_INFINITE)
        val delegate = ntInfinite.getDeclaredField("delegate").apply { isAccessible = true }
        val constructor = gridViewModel.declaredConstructors.single { it.parameterCount == 4 }

        // TileGridViewModel(gridLayoutTypeInteractor, gridLayoutMap, tilesInteractor, defaultGridLayout)
        ctx.module.hook(constructor).intercept { chain ->
            val map = chain.getArg(1) as Map<*, *>
            val aosp = map.values.firstOrNull { ntInfinite.isInstance(it) }?.let { delegate.get(it) }
            if (aosp == null) {
                ctx.logError("AOSP InfiniteGridLayout not found in ${map.values.map { it?.javaClass?.name }}")
                return@intercept chain.proceed()
            }
            val args = chain.args.toTypedArray()
            args[1] = map.mapValues { aosp }
            args[3] = aosp
            ctx.log("QS grid: ${map.values.map { it?.javaClass?.simpleName }} -> ${aosp.javaClass.simpleName}")
            chain.proceed(args)
        }

        val scene = ctx.findClass(QS_SCENE)
        val content = scene.declaredMethods.single { it.name == "QuickSettingsContent" }
        val slot = scene.declaredMethods.single { it.name == "QuickSettingsChromeGridSlot" }
        val tileGrid = ctx.findClass("com.android.systemui.qs.panels.ui.compose.TileGridKt")
            .declaredMethods.single { it.name == "TileGrid" && it.parameterCount == 8 }
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val modifierCompanion = modifierClass.getField("Companion").get(null)
        val padding = ctx.findClass("androidx.compose.foundation.layout.PaddingKt").getMethod(
            "padding-VpY3zN4", modifierClass, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
        )
        val padding4 = ctx.findClass("androidx.compose.foundation.layout.PaddingKt").getMethod(
            "padding-qDBjuR0", modifierClass, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
        )
        val gridModifier = padding4.invoke(
            null, modifierCompanion, SIDE_PADDING_DP, GRID_TOP_PADDING_DP, SIDE_PADDING_DP, 0f,
        )
        // Modifiers this hook built: a composable restarting on its own is called again with them.
        val ours: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
        ctx.deoptimize(content)

        // Only one QS scene is composed at a time; the slot may also recompose on its own.
        var contentScope: Any? = null
        var tileGridViewModel: Any? = null

        // QuickSettingsContent(contentScope, modifier, viewModel, headerViewModel, overscroll, fn, composer, changed, default)
        ctx.module.hook(content).intercept { chain ->
            runCatching {
                val vm = chain.getArg(2)!!
                val container = vm.javaClass.getMethod("getQsContainerViewModel").invoke(vm)!!
                tileGridViewModel = container.javaClass.getMethod("getTileGridViewModel").invoke(container)
                contentScope = chain.getArg(0)
            }.onFailure { ctx.logError("QuickSettingsContent: no tile grid view model", it) }
            chain.proceed()
        }

        // QuickQuickSettings(contentScope, viewModel, modifier, listening, composer, changed, default)
        val qqs = ctx.findClass("com.android.systemui.qs.panels.ui.compose.QuickQuickSettingsKt")
            .declaredMethods.single { it.name == "QuickQuickSettings" && it.parameterCount == 7 }
        ctx.module.hook(qqs).intercept { chain ->
            val modifier = chain.getArg(2)
            if (modifier == null || modifier in ours) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            val padded = padding4.invoke(
                null, modifier, QQS_EXTRA_PADDING_DP, QQS_TOP_PADDING_DP, QQS_EXTRA_PADDING_DP, 0f,
            )!!
            ours.add(padded)
            args[2] = padded
            chain.proceed(args)
        }

        // QuickSettingsChromeGridSlot(height, onPositioned, composer, changed)
        ctx.module.hook(slot).intercept { chain ->
            val scope = contentScope
            val vm = tileGridViewModel
            if (scope == null || vm == null) return@intercept chain.proceed()
            // TileGrid(contentScope, viewModel, modifier, listening, z, composer, changed, default):
            // listening and z take their defaults.
            tileGrid.invoke(null, scope, vm, gridModifier, null, false, chain.getArg(2), 0, 0b1100)
            null
        }
    }
}
