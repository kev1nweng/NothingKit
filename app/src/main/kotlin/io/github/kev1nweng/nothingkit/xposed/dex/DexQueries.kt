package io.github.kev1nweng.nothingkit.xposed.dex

import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.util.singleOrFail
import io.github.kev1nweng.nothingkit.xposed.util.usingExactStrings
import java.lang.reflect.Modifier
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.enums.UsingType
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.FieldUsingType
import org.luckypray.dexkit.result.MethodData

/**
 * Every DexKit analysis, in the order the start-up grid shows them. Names in comments are this
 * build's (Nothing OS 5.0, Nothing Launcher / Settings); the queries do not depend on them.
 */
object DexQueries {
    private const val STATE_MANAGER = "com.android.launcher3.statemanager.StateManager"

    private fun calls(m: MethodData, cls: String, name: String) = m.invokes.any { it.className == cls && it.name == name }

    private const val DEPTH = "com.android.quickstep.util.BaseDepthControllerImpl"
    private const val QUICKSTEP_LAUNCHER = "com.android.launcher3.uioverrides.QuickstepLauncher"
    private const val SPRING_ANIMATION = "androidx.dynamicanimation.animation.SpringAnimation"
    private const val PREFERENCE = "androidx.preference.Preference"
    private const val PREFERENCE_GROUP = "androidx.preference.PreferenceGroup"
    private const val TWO_STATE = "androidx.preference.TwoStatePreference"

    /** Nothing's constant blur gate (`q9.a.c()`): a static boolean() of Nothing's own code called by both BaseDepthControllerImpl's blur update and QuickstepLauncher. */
    val BLUR_GATE = DexQuery("launcher.blur_gate", Packages.NOTHING_LAUNCHER, R.string.query_blur_gate, listOf("gate")) {
        val update = bridge.findMethod {
            matcher { declaredClass(DEPTH); usingExactStrings("mSurface is null and mCurrentBlur is: ") }
        }.singleOrFail("BaseDepthControllerImpl blur update")
        val launcherCalls = bridge.findMethod { matcher { declaredClass(QUICKSTEP_LAUNCHER) } }
            .flatMap { it.invokes }.map { it.descriptor }.toSet()
        val gate = update.invokes.filter {
            it.isMethod && it.paramCount == 0 && it.returnTypeName == "boolean" && Modifier.isStatic(it.modifiers) &&
                !it.className.startsWith("android.") && !it.className.startsWith("com.android.") &&
                it.descriptor in launcherCalls
        }.distinctBy { it.descriptor }.singleOrFail("blur gate")
        mapOf("gate" to gate.descriptor)
    }

    /** Drawer category cards (`ta.e.k(Context)`): getDrawable(R.drawable.all_app_icon_container_panel_bg). */
    val DRAWER_CARDS = DexQuery("launcher.drawer_cards", Packages.NOTHING_LAUNCHER, R.string.query_drawer_cards, listOf("cards", "callers")) {
        val id = resourceId("com.android.launcher3.R", "drawable", "all_app_icon_container_panel_bg")
        val byNumber = bridge.findMethod {
            matcher { paramTypes("android.content.Context"); returnType("android.graphics.drawable.Drawable"); usingNumbers(id) }
        }
        val byField = bridge.findMethod {
            matcher {
                paramTypes("android.content.Context"); returnType("android.graphics.drawable.Drawable")
                addUsingField("Lcom/android/launcher3/R\$drawable;->all_app_icon_container_panel_bg:I", UsingType.Read)
            }
        }
        val cards = (byNumber + byField).distinctBy { it.descriptor }.singleOrFail("drawer card background")
        mapOf("cards" to cards.descriptor, "callers" to callersOf(listOf(cards.descriptor)))
    }

    /**
     * Opaque panel colors (`ta.e`): `content` (`ta.e.b`, the drawer's / Essential Search's content
     * background, `color_all_apps_content_background_color` or its icon-pack variant) and `item`
     * (`ta.e.e`, search item groups, `all_search_item_color`). Both are `(Context) → int` methods
     * using those color ids.
     */
    val SEARCH_CARDS = DexQuery("launcher.search_cards", Packages.NOTHING_LAUNCHER, R.string.query_search_cards, listOf("content", "item", "callers")) {
        fun colorGetter(vararg names: String, what: String): String {
            val ids = names.map { resourceId("com.android.launcher3.R", "color", it) }
            val byNumber = bridge.findMethod {
                matcher { paramTypes("android.content.Context"); returnType("int"); usingNumbers(*ids.toTypedArray()) }
            }
            val byField = bridge.findMethod {
                matcher {
                    paramTypes("android.content.Context"); returnType("int")
                    names.forEach { addUsingField("Lcom/android/launcher3/R\$color;->$it:I", UsingType.Read) }
                }
            }
            return (byNumber + byField).distinctBy { it.descriptor }.singleOrFail(what).descriptor
        }
        val content = colorGetter(
            "color_all_apps_content_background_color", "color_all_apps_content_background_color_in_icon_pack",
            what = "content background color",
        )
        val item = colorGetter("all_search_item_color", "nt_all_apps_content_background_color", what = "search item color")
        mapOf("content" to content, "item" to item, "callers" to callersOf(listOf(content, item)))
    }

    /**
     * Callers of the large-tile getters AospQuickSettingsHook wraps (SystemUI, not obfuscated):
     * small enough that a speed-profile compile inlines them, after which the expanded grid
     * drew every tile as an icon.
     */
    val QS_LARGE_TILES = DexQuery("systemui.qs_large_tiles", Packages.SYSTEM_UI, R.string.query_qs_large_tiles, listOf("callers")) {
        val getters = listOf(
            "com.android.systemui.qs.panels.ui.viewmodel.DynamicIconTilesViewModel" to "getLargeTilesState",
            "com.android.systemui.qs.panels.ui.viewmodel.QuickQuickSettingsViewModel" to "getLargeTiles",
            "com.android.systemui.qs.panels.domain.interactor.IconTilesInteractor" to "isIconTile",
            "com.android.systemui.qs.panels.data.repository.QSPreferencesRepository" to "getLargeTilesSpecs",
            "com.android.systemui.qs.panels.data.repository.DefaultLargeTilesRepository" to "getDefaultLargeTiles",
        ).flatMap { (cls, name) -> bridge.findMethod { matcher { declaredClass(cls); name(name) } } }
        mapOf("callers" to callersOf(getters.map { it.descriptor }))
    }

    /**
     * The callers of the small methods `WidgetAodCrossfadeHook` hooks: a speed-profile compile
     * inlines `CardWidgetHostView.switchStyle` into `NTWidgetHostController.switchHostViewsStyle`,
     * and the style switch then never reaches the hook.
     */
    val WIDGET_STYLE = DexQuery("systemui.widget_style", Packages.SYSTEM_UI, R.string.query_widget_style, listOf("callers")) {
        val methods = listOf(
            "com.nothing.cardhost.CardWidgetHostView" to "switchStyle",
            "com.android.systemui.keyguard.WakefulnessLifecycle" to "dispatchStartedWakingUp",
            "com.android.systemui.keyguard.ui.composable.elements.NTWidgetElementProvider" to "NTWidget\$lambda\$12\$lambda\$11",
        ).flatMap { (cls, name) -> bridge.findMethod { matcher { declaredClass(cls); name(name) } } }
        check(methods.any { it.name == "switchStyle" }) { "CardWidgetHostView.switchStyle not found" }
        mapOf("callers" to callersOf(methods.map { it.descriptor }))
    }

    /** The callers of the separate Quick Settings panel's full-screen backdrop and of its color getter (`ShadeBlurHook`). */
    val QS_BACKDROP = DexQuery("systemui.qs_backdrop", Packages.SYSTEM_UI, R.string.query_qs_backdrop, listOf("callers")) {
        val color = bridge.findMethod {
            matcher {
                declaredClass("com.android.systemui.shade.ui.composable.OverlayShade\$Colors")
                name("panelBackgroundOpaque", StringMatchType.StartsWith)
            }
        }.singleOrFail("OverlayShade.Colors.panelBackgroundOpaque")
        val backdrop = bridge.findMethod {
            matcher { declaredClass("com.android.systemui.shade.ui.composable.OverlayShadeKt"); name("OverlayShadeBackdrop") }
        }.singleOrFail("OverlayShadeBackdrop")
        mapOf("callers" to callersOf(listOf(color.descriptor, backdrop.descriptor)))
    }

    /** DrawerSearchBar's opaque mask (`kc.i.q`): the launcher's only onDrawBehind { drawRect(color, …) } lambda. */
    val SEARCH_MASK = DexQuery("launcher.search_mask", Packages.NOTHING_LAUNCHER, R.string.query_search_mask, listOf("mask")) {
        val mask = bridge.findMethod {
            matcher {
                usingExactStrings("\$this\$onDrawBehind")
                paramTypes(null, "long", "androidx.compose.ui.graphics.drawscope.DrawScope")
            }
        }.singleOrFail("DrawerSearchBar mask")
        mapOf("mask" to mask.descriptor)
    }

    /** Workspace / hotseat zoom (`y8.w`, Nothing's SpringAnimationImpl): a fade (sets View.alpha) and a scale, each keeping a spring. */
    val ZOOM = DexQuery(
        "launcher.zoom", Packages.NOTHING_LAUNCHER, R.string.query_zoom,
        listOf("fade", "scale", "alphaSpring", "scaleSpring"),
    ) {
        val zoom = bridge.findClass {
            matcher {
                usingStrings(
                    listOf("null cannot be cast to non-null type android.util.FloatProperty<T of com.nothing.launcher.anim.SpringAnimationImpl>"),
                    StringMatchType.Equals, false,
                )
            }
        }.singleOrFail("launcher zoom springs")
        val animators = zoom.methods.filter { it.paramTypeNames == listOf("float", "float", "android.util.FloatProperty") }
        fun isFade(m: MethodData) = m.invokes.any { it.className == "android.view.View" && it.name == "setAlpha" }
        val fade = animators.filter(::isFade).singleOrFail("zoom fade")
        val scale = animators.filterNot(::isFade).singleOrFail("zoom scale")
        fun springOf(m: MethodData) = m.writes().filter { it.typeName == SPRING_ANIMATION }.singleOrFail("${m.name} spring")
        mapOf(
            "fade" to fade.descriptor, "scale" to scale.descriptor,
            "alphaSpring" to springOf(fade).descriptor, "scaleSpring" to springOf(scale).descriptor,
        )
    }

    /**
     * Nothing's launch / home depth spring (`y8.j`, held by `LauncherContentAnimManager`): its
     * (from, to) start, which animates `DepthController.stateDepth` with an androidx spring.
     */
    val DEPTH_SPRING = DexQuery(
        "launcher.depth_spring", Packages.NOTHING_LAUNCHER, R.string.query_depth_spring, listOf("start", "spring"),
    ) {
        val start = bridge.findMethod { matcher { paramTypes("float", "float") } }.filter { m ->
            m.invokes.any { it.className == SPRING_ANIMATION && it.name == "animateToFinalPosition" } &&
                m.writes().any { it.typeName == SPRING_ANIMATION }
        }.filter { m ->
            bridge.findClass { matcher { className(m.className) } }.singleOrNull()
                ?.fields?.any { it.typeName == "com.android.launcher3.statehandlers.DepthController" } == true
        }.singleOrFail("depth spring start")
        val spring = start.writes().filter { it.typeName == SPRING_ANIMATION }.singleOrFail("depth spring field")
        mapOf("start" to start.descriptor, "spring" to spring.descriptor)
    }

    /**
     * Nothing's card slide shaper (`y8.s.a(translation, index, midpoint, offset)`): a static
     * (float, int, int, float) → float that `RecentsView.updatePageOffsets` applies to every card's
     * offset translation (on while opening recents from home).
     */
    val CARD_SLIDE = DexQuery("launcher.card_slide", Packages.NOTHING_LAUNCHER, R.string.query_card_slide, listOf("shape")) {
        val update = bridge.findMethod {
            matcher { declaredClass("com.android.quickstep.views.RecentsView"); name("updatePageOffsets"); paramCount(0) }
        }.singleOrFail("RecentsView.updatePageOffsets")
        val shape = update.invokes.filter {
            it.isMethod && Modifier.isStatic(it.modifiers) && it.returnTypeName == "float" &&
                it.paramTypeNames == listOf("float", "int", "int", "float")
        }.distinctBy { it.descriptor }.singleOrFail("card slide shaper")
        mapOf("shape" to shape.descriptor)
    }

    /**
     * The launcher's remote transition wrapper (`RemoteAnimationRunnerCompat.wrap`'s stub, `t3.s$a`):
     * its `startAnimation(IBinder, TransitionInfo, Transaction, IRemoteTransitionFinishedCallback)`
     * turns a transition into the targets of a launch / close animation.
     */
    val REMOTE_TRANSITION_WRAP = DexQuery(
        "launcher.remote_transition_wrap", Packages.NOTHING_LAUNCHER, R.string.query_remote_transition_wrap, listOf("start"),
    ) {
        val stub = bridge.findClass {
            matcher { usingStrings(listOf("mergeAnimation: isSameTaskSwitch="), StringMatchType.Equals, false) }
        }.singleOrFail("remote transition wrapper")
        val start = stub.methods.filter {
            it.name == "startAnimation" && it.paramTypeNames.getOrNull(1) == "android.window.TransitionInfo"
        }.singleOrFail("wrapper startAnimation")
        mapOf("start" to start.descriptor)
    }

    /**
     * Nothing's launch interrupt controller (`y8.e`, "AppAnimationController", OPlus' design): its
     * `onStartAppAbort` (`B()`), run when a launch is aborted after the tap (the director's
     * `LaunchAborted`, docs/launcher-director.md §2.2).
     */
    val APP_ANIMATION = DexQuery(
        "launcher.app_animation", Packages.NOTHING_LAUNCHER, R.string.query_app_animation, listOf("abort"),
    ) {
        val abort = bridge.findMethod {
            matcher { usingStrings(listOf("onStartAppAbort animationState:"), StringMatchType.Contains, false); paramCount(0) }
        }.singleOrFail("onStartAppAbort")
        mapOf("abort" to abort.descriptor)
    }

    /**
     * Nothing's AI widget controller (`com.nothing.launcher.card.ai.c`): `updateWidgetsAlpha`
     * (`F(List, String)`), run on every alpha change of the workspace and its pages. It builds a
     * debug message from the widgets' `toString` whether or not debug logging is on.
     */
    val AI_WIDGET_ALPHA = DexQuery(
        "launcher.ai_widget_alpha", Packages.NOTHING_LAUNCHER, R.string.query_ai_widget_alpha, listOf("update"),
    ) {
        val update = bridge.findMethod {
            matcher { usingStrings(listOf("updateWidgetsAlpha: caller="), StringMatchType.Contains, false); paramCount(2) }
        }.singleOrFail("updateWidgetsAlpha")
        mapOf("update" to update.descriptor)
    }

    /**
     * Lucent's wallpaper source (`i7.a`, launcher implementation `com.nothing.launcher.setup.d`):
     * `FrostedBackdropProvider` (unrenamed) asks it for the wallpaper it box-blurs into the frosted
     * bitmap. `sources`: every `(Rect) → Drawable` method of a class implementing the interface
     * that is the type of the provider's source field (the cardhost default and the launcher's).
     */
    val FROSTED_SOURCE = DexQuery(
        "launcher.frosted_source", Packages.NOTHING_LAUNCHER, R.string.query_frosted_source, listOf("sources"),
    ) {
        val provider = "com.nothing.cardhost.frosted.FrostedBackdropProvider"
        val iface = bridge.findClass { matcher { className(provider) } }.singleOrFail("FrostedBackdropProvider")
            .fields.map { it.typeName }.distinct().mapNotNull { name ->
                bridge.findClass { matcher { className(name) } }.singleOrNull()
            }.filter { c ->
                Modifier.isInterface(c.modifiers) && c.methods.any {
                    it.returnTypeName == "android.graphics.drawable.Drawable" && it.paramTypeNames == listOf("android.graphics.Rect")
                }
            }.singleOrFail("frosted wallpaper source interface")
        val sources = bridge.findClass { matcher { addInterface(iface.name) } }.flatMap { c ->
            c.methods.filter {
                it.returnTypeName == "android.graphics.drawable.Drawable" && it.paramTypeNames == listOf("android.graphics.Rect")
            }
        }
        check(sources.isNotEmpty()) { "no frosted wallpaper source" }
        mapOf("sources" to sources.map { it.descriptor }.sorted().joinToString(DexEnv.LIST_SEPARATOR))
    }

    /** The themed live clock icon's plate (Nothing's override in `ja.i` of the delegate's `drawShadowLayer`). */
    val THEMED_CLOCK_PLATE = DexQuery(
        "launcher.themed_clock_plate", Packages.NOTHING_LAUNCHER, R.string.query_themed_clock_plate, listOf("draw"),
    ) {
        val draw = bridge.findClass {
            matcher { superClass("com.android.launcher3.icons.ClockDrawableWrapper\$ClockDrawableDelegate") }
        }.flatMap { c -> c.methods.filter { it.name == "drawShadowLayer" } }.singleOrFail("themed clock plate")
        mapOf("draw" to draw.descriptor)
    }

    /**
     * Where Nothing scales monochrome glyphs to 0.3888889 of the icon (`IconGlyphSizeHook`):
     * `vector` renders an app's monochrome vector with `draw`;
     * `bitmap` and `generated` scale a cropped glyph and one made from the colored icon. `renders`
     * (a list): the methods all of them run under, each given the icon's info (its `(Context,
     * Drawable icon, Bitmap)` class) first.
     */
    val ICON_GLYPH = DexQuery(
        "launcher.icon_glyph", Packages.NOTHING_LAUNCHER, R.string.query_icon_glyph,
        listOf("vector", "draw", "bitmap", "generated", "renders"),
    ) {
        val drawable = "android.graphics.drawable.Drawable"
        val bitmap = "android.graphics.Bitmap"
        val config = "android.graphics.Bitmap\$Config"
        val users = bridge.findMethod { matcher { usingNumbers(0.3888889f) } }
        val callees = users.flatMap { it.invokes }.distinctBy { it.descriptor }
        fun callee(what: String, returns: String, vararg params: String) =
            callees.filter { it.returnTypeName == returns && it.paramTypeNames == params.toList() }.singleOrFail(what)
        val draw = callee("glyph drawable renderer", drawable, drawable, "int", "float", "float", config)
        val vector = users.filter { m ->
            m.returnTypeName == drawable && m.paramTypeNames.firstOrNull() == drawable && m.invokes.any { it.descriptor == draw.descriptor }
        }.singleOrFail("monochrome vector renderer")
        val info = vector.callers.map { it.className }.distinct()
            .flatMap { name -> bridge.findMethod { matcher { declaredClass(name); name("<init>") } } }
            .filter { it.paramTypeNames.size == 3 && it.paramTypeNames[0] == "android.content.Context" }
            .map { it.paramTypeNames[1] }.distinct().singleOrFail("icon info class")
        val renders = (bridge.findMethod { matcher { paramTypes(info) } } + bridge.findMethod { matcher { paramTypes(info, "java.lang.String") } })
            .filter { it.isMethod && !Modifier.isStatic(it.modifiers) && it.className != info && !Modifier.isAbstract(it.modifiers) }
        check(renders.isNotEmpty()) { "no glyph render entry" }
        mapOf(
            "renders" to renders.map { it.descriptor }.distinct().sorted().joinToString(DexEnv.LIST_SEPARATOR),
            "vector" to vector.descriptor,
            "draw" to draw.descriptor,
            "bitmap" to callee("cropped glyph scaler", bitmap, bitmap, "int", "float", "float", config).descriptor,
            "generated" to callee("generated glyph scaler", bitmap, bitmap, "android.graphics.Rect", "int", "float", config).descriptor,
        )
    }

    /**
     * Nothing's `LauncherContentAnimManager` (`y8.l`), which zooms and fades the home screen around
     * launches and going home: `reset` ("resetViews", alpha 1 unless BACKGROUND_APP), `hide`
     * (alpha 0 at once, springs cancelled), `fade` (the atomic BACKGROUND_APP → NORMAL it starts).
     * Plan §5.4 guards these three.
     */
    val CONTENT_ANIM = DexQuery(
        "launcher.content_anim", Packages.NOTHING_LAUNCHER, R.string.query_content_anim, listOf("reset", "hide", "fade"),
    ) {
        val reset = bridge.findMethod {
            matcher { usingStrings(listOf("resetViews workspace.alpha="), StringMatchType.Contains, false); paramCount(0) }
        }.singleOrFail("content anim resetViews")
        val methods = bridge.findMethod { matcher { declaredClass(reset.className); paramCount(0); returnType("void") } }
        val hide = methods.filter {
            it.descriptor != reset.descriptor && calls(it, "android.view.View", "setAlpha") &&
                !calls(it, STATE_MANAGER, "getState") && !calls(it, STATE_MANAGER, "createAtomicAnimation")
        }.singleOrFail("content anim hide")
        val fade = methods.filter { calls(it, STATE_MANAGER, "createAtomicAnimation") }.singleOrFail("content anim fade")
        mapOf("reset" to reset.descriptor, "hide" to hide.descriptor, "fade" to fade.descriptor)
    }

    /** Nothing's system UI scrim spring (`y8.y`): its start(from, to) on `SysUiScrim.getSysUIProgress()`. */
    val SCRIM_SPRING = DexQuery(
        "launcher.scrim_spring", Packages.NOTHING_LAUNCHER, R.string.query_scrim_spring, listOf("start"),
    ) {
        val start = bridge.findMethod { matcher { paramTypes("float", "float"); usingNumbers(300.0f) } }.filter { m ->
            m.returnTypeName == m.className && calls(m, "com.android.launcher3.graphics.SysUiScrim", "getSysUIProgress")
        }.singleOrFail("scrim spring start")
        mapOf("start" to start.descriptor)
    }

    /**
     * Async-engine spring holder (`z8.m`, "SpringHolder(key=…)"): its step(long, boolean), its
     * force (a SpringForce copy) with get/set final position, and six floats R8 named in
     * declaration order: pending final, value, velocity, (min visible change), max, min.
     */
    val SPRING_HOLDER = DexQuery(
        "launcher.spring_holder", Packages.NOTHING_LAUNCHER, R.string.query_spring_holder,
        listOf("step", "force", "setFinal", "getFinal", "pending", "value", "velocity", "max", "min"),
    ) {
        val holder = bridge.findClass {
            matcher { usingStrings(listOf("SpringHolder(key="), StringMatchType.Equals, false) }
        }.singleOrFail("async spring holder")
        val step = holder.methods.filter { it.paramTypeNames == listOf("long", "boolean") && it.returnTypeName == "boolean" }
            .singleOrFail("spring holder step")
        val fields = holder.fields.filterNot { Modifier.isStatic(it.modifiers) }
        val floats = fields.filter { it.typeName == "float" }.sortedBy { it.name }
        check(floats.size == 6) { "spring holder floats: ${floats.map { it.name }}" }
        val force = fields.filter { it.typeName != "float" && it.typeName != "java.lang.String" }.singleOrFail("spring holder force")
        // The step hands the pending final position to the force: its only (float) call there.
        val setFinal = step.invokes.filter { it.className == force.typeName && it.paramTypeNames == listOf("float") }
            .distinctBy { it.descriptor }.singleOrFail("spring force setFinalPosition")
        val getFinal = bridge.findMethod {
            matcher { declaredClass(force.typeName); paramCount(0); returnType("float") }
        }.singleOrFail("spring force getFinalPosition")
        mapOf(
            "step" to step.descriptor, "force" to force.descriptor,
            "setFinal" to setFinal.descriptor, "getFinal" to getFinal.descriptor,
            "pending" to floats[0].descriptor, "value" to floats[1].descriptor, "velocity" to floats[2].descriptor,
            "max" to floats[4].descriptor, "min" to floats[5].descriptor,
        )
    }

    /**
     * androidx.preference in Nothing Settings (renamed: `PreferenceGroup.J1` = addPreference, …).
     * Setters are found by the fields that unrenamed methods read: getKey() (key),
     * compareTo() (order, title), isChecked() (checked), and the persist chain setChecked →
     * persistBoolean → shouldPersist → isPersistent.
     */
    val PREFERENCE_API = DexQuery(
        "settings.preference", Packages.SETTINGS, R.string.query_preference,
        listOf("addPreference", "getContext", "setTitle", "setSummary", "setOrder", "setKey", "setPersistent", "setChecked"),
    ) {
        fun methods(cls: String) = bridge.findMethod { matcher { declaredClass(cls) } }
        val pref = methods(PREFERENCE)
        val twoState = methods(TWO_STATE)
        fun MethodData.sig(vararg params: String, ret: String = "void") =
            paramTypeNames == params.toList() && returnTypeName == ret
        fun named(list: List<MethodData>, name: String) = list.filter { it.name == name }.singleOrFail(name)
        fun writerOf(list: List<MethodData>, field: FieldData, vararg params: String) =
            list.filter { it.sig(*params) && field.descriptor in it.writes().map { f -> f.descriptor } }
                .singleOrFail("writer of ${field.name}")

        val addPreference = bridge.findMethod {
            matcher { declaredClass(PREFERENCE_GROUP); usingStrings(listOf("Found duplicated key: \""), StringMatchType.Contains, false) }
        }.singleOrFail("addPreference")
        val getContext = pref.filter { it.sig(ret = "android.content.Context") }.singleOrFail("getContext")
        val keyField = named(pref, "getKey").reads().singleOrFail("key field")
        // compareTo: R8 keeps only the Comparable bridge, compareTo(Object), which calls the real
        // (renamed) compareTo(Preference) — or is it, if R8 merged them.
        val bridgeCompare = pref.filter { it.name == "compareTo" && it.paramCount == 1 && it.returnTypeName == "int" }
            .singleOrFail("compareTo")
        val compare = bridgeCompare.invokes
            .mapNotNull { m -> pref.firstOrNull { it.descriptor == m.descriptor && it.sig(PREFERENCE, ret = "int") } }
            .singleOrNull() ?: bridgeCompare
        val compareFields = compare.reads().filter { it.declaredClassName == PREFERENCE }
        val orderField = compareFields.filter { it.typeName == "int" }.singleOrFail("order field")
        val titleField = compareFields.filter { it.typeName == "java.lang.CharSequence" }.singleOrFail("title field")
        val setSummary = bridge.findMethod {
            matcher { declaredClass(PREFERENCE); usingExactStrings("Preference already has a SummaryProvider set.") }
        }.singleOrFail("setSummary")
        val checkedField = named(twoState, "isChecked").reads().singleOrFail("checked field")
        val setChecked = writerOf(twoState, checkedField, "boolean")

        // Calls on `this` may reference TwoStatePreference or Preference; resolve to Preference's own.
        fun MethodData.prefCalls(vararg params: String, ret: String) =
            invokes.filter { it.className == PREFERENCE || it.className == TWO_STATE }
                .filter { it.sig(*params, ret = ret) }
                .mapNotNull { m -> pref.firstOrNull { it.name == m.name && it.paramTypeNames == m.paramTypeNames } }
                .distinctBy { it.descriptor }
        val persistBoolean = setChecked.prefCalls("boolean", ret = "boolean").singleOrFail("persistBoolean")
        val hasKey = { m: MethodData -> keyField.descriptor in m.reads().map { it.descriptor } }
        val shouldPersist = persistBoolean.prefCalls(ret = "boolean")
            .filter { m -> m.prefCalls(ret = "boolean").any(hasKey) }
            .singleOrFail("shouldPersist")
        val isPersistent = shouldPersist.prefCalls(ret = "boolean").filterNot(hasKey).singleOrFail("isPersistent")
        val persistentField = isPersistent.reads().filter { it.typeName == "boolean" }.singleOrFail("persistent field")

        mapOf(
            "addPreference" to addPreference.descriptor,
            "getContext" to getContext.descriptor,
            "setTitle" to writerOf(pref, titleField, "java.lang.CharSequence").descriptor,
            "setSummary" to setSummary.descriptor,
            "setOrder" to writerOf(pref, orderField, "int").descriptor,
            "setKey" to writerOf(pref, keyField, "java.lang.String").descriptor,
            "setPersistent" to writerOf(pref, persistentField, "boolean").descriptor,
            "setChecked" to setChecked.descriptor,
        )
    }

    /**
     * CustomFontClockHook: `header`, the shade header's `ScalableClock` update lambdas (static, last
     * parameter a `Clock`, setting `salt` after the typeface), and `callers`, the callers of those and
     * of `Clock.setTypeface`, which a compiled SystemUI inlines.
     */
    val CLOCK_FONT = DexQuery("systemui.clock_font", Packages.SYSTEM_UI, R.string.query_clock_font, listOf("header", "callers")) {
        val clock = "com.android.systemui.statusbar.policy.Clock"
        val setTypeface = bridge.findMethod {
            matcher { declaredClass(clock); name("setTypeface"); paramTypes("android.graphics.Typeface") }
        }.singleOrFail("Clock.setTypeface")
        val header = bridge.findMethod {
            matcher { declaredClass("com.android.systemui.shade.ui.composable.ShadeHeaderKt"); modifiers(Modifier.STATIC) }
        }.filter { m ->
            // The call is made on the Clock type, so match it by name rather than by descriptor.
            m.paramTypeNames.lastOrNull() == clock && m.invokes.any { it.name == "setFontFeatureSettings" }
        }
        check(header.isNotEmpty()) { "ShadeHeader clock update not found" }
        mapOf(
            "header" to header.map { it.descriptor }.sorted().joinToString(DexEnv.LIST_SEPARATOR),
            "callers" to callersOf(header.map { it.descriptor } + setTypeface.descriptor),
        )
    }

    /**
     * The callers of `TaskAnimationManager.lambda$startRecentsAnimation$1` (the recents start
     * `SwipeOverlap` holds): `startRecentsAnimation` and the synthetic Runnable it hands the
     * chaining path, either of which may have it inlined.
     */
    val RECENTS_START = DexQuery("launcher.recents_start", Packages.NOTHING_LAUNCHER, R.string.query_recents_start, listOf("callers")) {
        val start = bridge.findMethod {
            matcher { declaredClass("com.android.quickstep.TaskAnimationManager"); name("lambda\$startRecentsAnimation\$1") }
        }.singleOrFail("TaskAnimationManager.lambda\$startRecentsAnimation\$1")
        // Two levels: D8 calls it through a static accessor (`TaskAnimationManager.f`), itself
        // small enough to be inlined into the Runnable that runs it.
        val first = callersOf(listOf(start.descriptor)).split(DexEnv.LIST_SEPARATOR).filter { it.isNotEmpty() }
        mapOf("callers" to (first + callersOf(first).split(DexEnv.LIST_SEPARATOR)).filter { it.isNotEmpty() }.distinct().sorted().joinToString(DexEnv.LIST_SEPARATOR))
    }

    /**
     * Essential Search's app-name score (`com.nothing.launcher.allapps.search.f.f(keyword, target)`,
     * class renamed): the drawer search's and Essential Search's app category both rank apps by it
     * (≥ 0.9 is a hit). The only `(String, String) → float` method calling
     * `StringMatcherUtility.matchWithIndex`.
     */
    val APP_NAME_SCORE = DexQuery("launcher.app_name_score", Packages.NOTHING_LAUNCHER, R.string.query_app_name_score, listOf("score")) {
        val score = bridge.findMethod {
            matcher {
                returnType("float")
                paramTypes("java.lang.String", "java.lang.String")
                addInvoke { declaredClass("com.android.launcher3.search.StringMatcherUtility"); name("matchWithIndex") }
            }
        }.singleOrFail("app name score")
        mapOf("score" to score.descriptor)
    }

    /**
     * `PopUpDragFullscreenHook` (system_server): what a mini pop-up window's resize posts at its
     * release to become a medium one, the resize hint's per-frame update, and their callers.
     */
    val POPUP_RELEASE = DexQuery("system.popup_release", Packages.SYSTEM, R.string.query_popup_release, listOf("enter", "hint", "callers"),
        apkPath = "/system/framework/nt-services.jar") {
        val enter = bridge.findMethod {
            matcher {
                declaredClass("com.android.server.wm.NtWindowPositionerImpl")
                paramCount(0)
                usingStrings(listOf("enterWindowformWindowingMode!"), StringMatchType.Equals)
            }
        }
        check(enter.isNotEmpty()) { "enterWindowformWindowingMode not found" }
        val hint = bridge.findMethod {
            matcher {
                declaredClass("com.android.server.wm.NtResizeHintController")
                returnType("void")
                paramTypes("android.graphics.Point", "android.graphics.Rect", "float", "boolean")
            }
        }.singleOrFail("NtResizeHintController's update")
        mapOf(
            "enter" to enter.map { it.descriptor }.sorted().joinToString(DexEnv.LIST_SEPARATOR),
            "hint" to hint.descriptor,
            "callers" to callersOf(enter.map { it.descriptor } + hint.descriptor),
        )
    }

    val all = listOf(BLUR_GATE, DRAWER_CARDS, SEARCH_CARDS, SEARCH_MASK, ZOOM, DEPTH_SPRING, SPRING_HOLDER, CARD_SLIDE, REMOTE_TRANSITION_WRAP,
        APP_ANIMATION, AI_WIDGET_ALPHA, FROSTED_SOURCE, THEMED_CLOCK_PLATE, ICON_GLYPH, CONTENT_ANIM, SCRIM_SPRING, PREFERENCE_API, QS_LARGE_TILES, WIDGET_STYLE, QS_BACKDROP, CLOCK_FONT, RECENTS_START,
        APP_NAME_SCORE, POPUP_RELEASE)

    private fun MethodData.writes() = usingFields.filter { it.usingType == FieldUsingType.Write }.map { it.field }.distinctBy { it.descriptor }
    private fun MethodData.reads() = usingFields.filter { it.usingType == FieldUsingType.Read }.map { it.field }.distinctBy { it.descriptor }
}
