package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.animation.Interpolator
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import kotlin.math.pow

/**
 * Back gesture in the app drawer.
 *
 * - Predictive back: Launcher's state callback forwards each `BackEvent` progress to every
 *   `StateHandler.onBackProgressed`, and only `AllAppsTransitionController` acts on it, scaling the
 *   whole apps view (and the scrim header) 1 → 0.9 about its center while the finger drags; the
 *   close then starts from that shrunken drawer. The progress is dropped, so the drawer stays put
 *   until release (`setupState` resets the scale to 1 anyway).
 * - Swiping up from the nav bar in the drawer (go home) does the same pull-back:
 *   `NavBarToHomeTouchController.initCurrentAnimation` adds `getAllAppScale()` 1 → 0.9 to the drag's
 *   `PendingAnimation` on DecelerateInterpolator(3). It becomes a lighter rubber band instead:
 *   [PULLBACK_SCALE] on easeOutExpo of the drag (the play fraction is the drag over the screen
 *   height; Nothing commits home at Decelerate(3) ≥ 0.5, about a ninth of the screen, unchanged).
 * - Release: `AllAppsState.onBackInvoked` → `goToState(NORMAL)`, an atomic ALL_APPS → NORMAL
 *   through `RecentsAtomicAnimationFactory` → `AllAppsSwipeController.applyAllAppsToNormalConfig`.
 *   StateManager's config is still flagged user-controlled there, so Nothing applies its drag
 *   interpolators (near-linear progress, narrow fade slices) to the timed animation. Only inside
 *   `onBackInvoked`, the config gets [CLOSE_MS] of easeOutExpo, with the drawer fade, scrim and blur
 *   over the whole progress and the hotseat / workspace returning in its second half (Nothing's
 *   narrow slices would pop on the fast start). Swipe-down and home closes keep Nothing's animation.
 */
object DrawerBackHook : Hook {
    override val feature = Features.DRAWER_BACK
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val CLOSE_MS = 300L
    private const val PULLBACK_SCALE = 0.96f

    // StateAnimationConfig animation ids.
    private const val ANIM_VERTICAL_PROGRESS = 0
    private const val ANIM_WORKSPACE_FADE = 3
    private const val ANIM_ALL_APPS_FADE = 10
    private const val ANIM_SCRIM_FADE = 11
    private const val ANIM_DEPTH = 13
    private const val ANIM_HOTSEAT_FADE = 16

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    /** True while `AllAppsState.onBackInvoked` runs (main thread). */
    private var inBack = false

    override fun install(ctx: HookContext) {
        val state = ctx.findClass("com.android.launcher3.LauncherState")
        val controller = ctx.findClass("com.android.launcher3.allapps.AllAppsTransitionController")
        val onBackProgressed = controller.getDeclaredMethod("onBackProgressed", state, Float::class.javaPrimitiveType)
        ctx.module.hook(onBackProgressed).intercept { null }

        runCatching { hookHomePullback(ctx, controller) }.onFailure { ctx.logError("Drawer home pull-back hook failed; the drawer still shrinks on swipe home", it) }

        runCatching { hookRelease(ctx) }.onFailure { ctx.logError("Drawer back release hook failed; Nothing's close curve kept", it) }
    }

    /** Set while `NavBarToHomeTouchController.initCurrentAnimation` runs (main thread). */
    private var inHomePullback = false
    private var pullbackScale: Any? = null

    private fun hookHomePullback(ctx: HookContext, controller: Class<*>) {
        val touch = ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.NavBarToHomeTouchController")
        val animatedFloat = ctx.findClass("com.android.launcher3.anim.AnimatedFloat")
        val pending = ctx.findClass("com.android.launcher3.anim.PendingAnimation")
        val add = pending.getDeclaredMethod(
            "addAnimatedFloat", animatedFloat, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            android.animation.TimeInterpolator::class.java,
        )
        ctx.module.hook(controller.getDeclaredMethod("getAllAppScale")).intercept { chain ->
            chain.proceed().also { if (inHomePullback) pullbackScale = it }
        }
        ctx.module.hook(add).intercept { chain ->
            if (!inHomePullback || pullbackScale == null || chain.getArg(0) !== pullbackScale) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = PULLBACK_SCALE
            args[3] = android.animation.TimeInterpolator { easeOutExpo(it) }
            chain.proceed(args)
        }
        ctx.module.hook(touch.getDeclaredMethod("initCurrentAnimation")).intercept { chain ->
            inHomePullback = true
            try {
                chain.proceed()
            } finally {
                inHomePullback = false
                pullbackScale = null
            }
        }
    }

    private fun hookRelease(ctx: HookContext) {
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        val allAppsState = ctx.findClass("com.android.launcher3.uioverrides.states.AllAppsState")
        ctx.module.hook(allAppsState.getDeclaredMethod("onBackInvoked", launcher)).intercept { chain ->
            inBack = true
            try {
                chain.proceed()
            } finally {
                inBack = false
            }
        }

        val config = ctx.findClass("com.android.launcher3.states.StateAnimationConfig")
        val duration = config.getField("duration")
        val interpolators = config.getDeclaredField("mInterpolators").apply { isAccessible = true }
        val swipe = ctx.findClass("com.android.launcher3.touch.AllAppsSwipeController")
        val methods = swipe.declaredMethods.filter { it.name == "applyAllAppsToNormalConfig" }
        check(methods.isNotEmpty()) { "applyAllAppsToNormalConfig not found" }
        methods.forEach { method ->
            ctx.module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val cfg = chain.getArg(1)
                if (!inBack) return@intercept result
                @Suppress("UNCHECKED_CAST")
                val slots = interpolators.get(cfg) as Array<Interpolator?>
                val linear = Interpolator { it }
                val secondHalf = Interpolator { (2f * it - 1f).coerceAtLeast(0f) }
                slots[ANIM_DEPTH] = linear
                slots[ANIM_ALL_APPS_FADE] = linear
                slots[ANIM_SCRIM_FADE] = linear
                slots[ANIM_WORKSPACE_FADE] = secondHalf
                slots[ANIM_HOTSEAT_FADE] = secondHalf
                for (i in slots.indices) {
                    val orig = slots[i] ?: continue
                    slots[i] = if (i == ANIM_VERTICAL_PROGRESS) Interpolator { easeOutExpo(it) } else Interpolator { orig.getInterpolation(easeOutExpo(it)) }
                }
                duration.setLong(cfg, CLOSE_MS)
                result
            }
        }
    }
}
