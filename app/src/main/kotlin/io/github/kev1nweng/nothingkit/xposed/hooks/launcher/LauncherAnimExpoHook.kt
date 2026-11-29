package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.AnimatorSet
import android.view.animation.Interpolator
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * Nothing Launcher's app window transitions, all switched to [DURATION_MS] with easeOutExpo:
 *
 * - App open (`NTQuickstepTransitionManager.getOpeningWindowSpringAnim`) and swipe to home
 *   (`AbsSwipeUpHandler.animateToProgressInternal` → `createWindowAnimationToHome`) move the window
 *   with a `RectFSpringAnim`: three androidx springs (center x, y, scale progress), about 360ms and
 *   440ms to settle. Each spring's per-frame step `SpringAnimation.updateValueAndVelocity` is
 *   replaced by a timed easeOutExpo toward the spring's current final position. The async variant
 *   (obfuscated `z8.j`, its own spring engine with `z8.m` holders) gets the same treatment.
 * - Swipe release to recents or back to the app animates `mCurrentShift` with the duration and
 *   interpolator passed to `animateToProgressInternal` (300ms AccelerateDecelerate); both are replaced.
 * - Launching a task from recents builds an AnimatorSet in
 *   `TaskViewUtils.composeRecentsLaunchAnimator` (336ms); its duration and interpolator are replaced.
 * - After a card is dismissed in recents, the others close the gap with a spring chain
 *   (`RecentsDismissUtils.buildDismissReflowSpringAnimationChain`): a driver spring, and one spring
 *   per card that chases the one before it. Chasing compounds the curves into a soft start, so
 *   each spring instead goes straight to the chain's final translation on its own easeOutExpo;
 *   each card still starts a frame after its leader. A new touch on recents calls
 *   `SpringSet.speedUpSpringsToEnd` (stiffness 100000) so the layout settles before the next
 *   drag; those springs are handed back to the physics then, or rapid dismisses relayout the
 *   cards mid-animation.
 * - App drawer open/close. A released swipe animates the controller's play fraction with
 *   `AbstractStateChangeTouchController.updateSwipeCompleteAnimation` (velocity-based duration);
 *   the per-property "manual" interpolators map that fraction, so only its duration and curve are
 *   replaced. Atomic transitions (home button, back, tapping) get their interpolators from
 *   `AllAppsSwipeController.apply{NormalToAllApps,AllAppsToNormal}…Config`: the vertical progress
 *   becomes easeOutExpo, the clamped fades/scales are fed easeOutExpo time.
 */
object LauncherAnimExpoHook : Hook {
    override val feature = Features.LAUNCHER_ANIM_EXPO
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    const val DURATION_MS = 500L

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    private object EaseOutExpo : Interpolator {
        override fun getInterpolation(input: Float) = easeOutExpo(input)
    }

    /** A spring being driven by time instead of physics. */
    private class Timed(var from: Float, var to: Float, val rebase: Boolean) {
        var elapsed = 0L

        /** Advances by [dt] ms toward [target]; returns the new value and velocity (units/s). */
        fun step(current: Float, target: Float, dt: Long): Pair<Float, Float> {
            // A real retarget (e.g. reverseToOpen) restarts the curve from where we are; small
            // moves of the target (the icon tracking the workspace) are just followed.
            if (rebase && abs(target - to) > 0.5f * abs(to - from) && abs(target - to) > 1e-3f) {
                from = current
                elapsed = 0
            }
            to = target
            elapsed += dt
            val t = elapsed.toFloat() / DURATION_MS
            if (t >= 1f) return target to 0f
            val value = from + (target - from) * easeOutExpo(t)
            val velocity = (target - from) * 10f * ln(2f) * 2f.pow(-10f * t) * 1000f / DURATION_MS
            return value to velocity
        }

        val done get() = elapsed >= DURATION_MS
    }

    /**
     * An androidx spring we drive; [timed] is set on its first step. With [fixedTarget] the
     * spring's own (moving) final position is ignored.
     */
    private class Slot(val rebase: Boolean, val fixedTarget: Float? = null) {
        var timed: Timed? = null
    }

    /**
     * androidx springs we drive: RectFSpringAnim's (which restart the curve on a real retarget)
     * and recents reflow springs.
     */
    private val driven = Collections.synchronizedMap(WeakHashMap<Any, Slot>())

    /** The chain's final translation while Nothing builds a recents reflow chain. Main thread. */
    private var buildingReflow: Float? = null

    /** Async-engine spring holders (`z8.m`), all of which belong to window animations. */
    private val asyncHolders = Collections.synchronizedMap(WeakHashMap<Any, Timed>())

    override fun install(ctx: HookContext) {
        runCatching { hookRectSprings(ctx) }.onFailure { ctx.logError("RectFSpringAnim hook failed", it) }
        runCatching { hookAsyncSprings(ctx) }.onFailure { ctx.logError("Async spring hook failed; async window animations unchanged", it) }
        runCatching { hookSwipeRelease(ctx) }.onFailure { ctx.logError("Swipe release hook failed", it) }
        runCatching { hookRecentsLaunch(ctx) }.onFailure { ctx.logError("Recents launch hook failed", it) }
        runCatching { hookRecentsReflow(ctx) }.onFailure { ctx.logError("Recents reflow hook failed", it) }
        runCatching { hookDrawer(ctx) }.onFailure { ctx.logError("App drawer hook failed", it) }
    }

    private fun hookDrawer(ctx: HookContext) {
        val state = ctx.findClass("com.android.launcher3.LauncherState")
        val normal = state.getField("NORMAL").get(null)
        val allApps = state.getField("ALL_APPS").get(null)
        fun isDrawer(a: Any?, b: Any?) = (a === normal && b === allApps) || (a === allApps && b === normal)

        val controller = ctx.findClass("com.android.launcher3.touch.AbstractStateChangeTouchController")
        val from = controller.getDeclaredField("mFromState").apply { isAccessible = true }
        val to = controller.getDeclaredField("mToState").apply { isAccessible = true }
        val complete = controller.declaredMethods.single { it.name == "updateSwipeCompleteAnimation" }
        ctx.module.hook(complete).intercept { chain ->
            val result = chain.proceed()
            if (isDrawer(from.get(chain.thisObject), to.get(chain.thisObject))) {
                (chain.getArg(0) as android.animation.ValueAnimator).apply {
                    duration = DURATION_MS
                    interpolator = EaseOutExpo
                }
            }
            result
        }

        val config = ctx.findClass("com.android.launcher3.states.StateAnimationConfig")
        val userControlled = config.getMethod("isUserControlled")
        val durationField = config.getField("duration")
        val interpolators = config.getDeclaredField("mInterpolators").apply { isAccessible = true }
        val swipe = ctx.findClass("com.android.launcher3.touch.AllAppsSwipeController")
        swipe.declaredMethods.filter {
            it.name == "applyNormalToAllAppsAnimConfig" || it.name == "applyAllAppsToNormalConfig"
        }.forEach { method ->
            ctx.module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val cfg = chain.getArg(1)
                if (!(userControlled.invoke(cfg) as Boolean)) {
                    durationField.setLong(cfg, DURATION_MS)
                    @Suppress("UNCHECKED_CAST")
                    val array = interpolators.get(cfg) as Array<Interpolator?>
                    for (i in array.indices) {
                        val orig = array[i] ?: continue
                        array[i] = if (i == 0) EaseOutExpo else Interpolator { orig.getInterpolation(easeOutExpo(it)) }
                    }
                }
                result
            }
        }
        listOf(swipe, ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.PortraitStatesTouchController"),
            ctx.findClass("com.android.quickstep.util.RecentsAtomicAnimationFactory"))
            .flatMap { it.declaredMethods.asList() }
            .forEach { runCatching { ctx.deoptimize(it) } }
    }

    private fun hookRectSprings(ctx: HookContext) {
        val rect = ctx.findClass("com.android.quickstep.util.RectFSpringAnim")
        val springFields = listOf("mRectXSpring", "mRectYSpring", "mRectScaleAnim")
            .map { rect.getDeclaredField(it).apply { isAccessible = true } }
        val start = rect.declaredMethods.single { it.name == "start" && it.parameterCount == 3 }
        ctx.module.hook(start).intercept { chain ->
            val result = chain.proceed()
            for (f in springFields) f.get(chain.thisObject)?.let { driven[it] = Slot(rebase = true) }
            result
        }

        val spring = ctx.findClass("androidx.dynamicanimation.animation.SpringAnimation")
        val dynamic = spring.superclass
        fun Class<*>.field(name: String): Field = getDeclaredField(name).apply { isAccessible = true }
        val value = dynamic.field("mValue")
        val velocity = dynamic.field("mVelocity")
        val min = dynamic.field("mMinValue")
        val max = dynamic.field("mMaxValue")
        val force = spring.field("mSpring")
        val pending = spring.field("mPendingPosition")
        val endRequested = spring.field("mEndRequested")
        val forceClass = force.type
        val getFinal = forceClass.getMethod("getFinalPosition")
        val setFinal = forceClass.getMethod("setFinalPosition", Float::class.javaPrimitiveType)
        val update = spring.getDeclaredMethod("updateValueAndVelocity", Long::class.javaPrimitiveType)

        ctx.module.hook(update).intercept { chain ->
            val anim = chain.thisObject
            val slot = driven[anim] ?: return@intercept chain.proceed()
            if (endRequested.getBoolean(anim)) {
                driven.remove(anim)
                return@intercept chain.proceed()
            }
            val f = force.get(anim)
            val p = pending.getFloat(anim)
            if (p != Float.MAX_VALUE) {
                setFinal.invoke(f, p)
                pending.setFloat(anim, Float.MAX_VALUE)
            }
            val target = slot.fixedTarget ?: getFinal.invoke(f) as Float
            val current = value.getFloat(anim)
            val timed = slot.timed ?: Timed(current, target, slot.rebase).also { slot.timed = it }
            val (v, vel) = timed.step(current, target, chain.getArg(0) as Long)
            value.setFloat(anim, v.coerceIn(min.getFloat(anim), max.getFloat(anim)))
            velocity.setFloat(anim, vel)
            if (timed.done) {
                driven.remove(anim)
                true
            } else {
                false
            }
        }
    }

    private fun hookAsyncSprings(ctx: HookContext) {
        // z8.m: b = force (z8.l), c = pending final, d = value, e = velocity, g = max, h = min.
        val holder = ctx.findClassOrNull("z8.m") ?: error("z8.m not found")
        fun field(name: String): Field = holder.getDeclaredField(name).apply { isAccessible = true }
        val forceField = field("b")
        val pending = field("c")
        val value = field("d")
        val velocity = field("e")
        val max = field("g")
        val min = field("h")
        val forceClass = forceField.type
        val getFinal = forceClass.getDeclaredMethod("a").apply { isAccessible = true }
        val setFinal = forceClass.getDeclaredMethod("e", Float::class.javaPrimitiveType).apply { isAccessible = true }
        check(getFinal.returnType == Float::class.javaPrimitiveType) { "z8.l.a() changed" }
        val step = holder.getDeclaredMethod("l", Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)

        ctx.module.hook(step).intercept { chain ->
            val h = chain.thisObject
            val f = forceField.get(h)
            val p = pending.getFloat(h)
            if (p != Float.MAX_VALUE) {
                setFinal.invoke(f, p)
                pending.setFloat(h, Float.MAX_VALUE)
            }
            val target = getFinal.invoke(f) as Float
            val current = value.getFloat(h)
            val timed = asyncHolders.getOrPut(h) { Timed(current, target, rebase = true) }
            val (v, vel) = timed.step(current, target, chain.getArg(0) as Long)
            value.setFloat(h, v.coerceIn(min.getFloat(h), max.getFloat(h)))
            velocity.setFloat(h, vel)
            if (timed.done) {
                asyncHolders.remove(h)
                true
            } else {
                chain.getArg(1) as Boolean
            }
        }
    }

    private fun hookSwipeRelease(ctx: HookContext) {
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        // animateToProgressInternal(start, end, duration, interpolator, endTarget, velocity)
        val method = handler.declaredMethods.single { it.name == "animateToProgressInternal" && it.parameterCount == 6 }
        ctx.module.hook(method).intercept { chain ->
            val args = chain.args.toTypedArray()
            args[2] = DURATION_MS
            args[3] = EaseOutExpo
            chain.proceed(args)
        }
    }

    private fun hookRecentsLaunch(ctx: HookContext) {
        val utils = ctx.findClass("com.android.quickstep.TaskViewUtils")
        val compose = utils.declaredMethods.single {
            it.name == "composeRecentsLaunchAnimator" && it.parameterCount == 11 && it.parameterTypes[0] == AnimatorSet::class.java
        }
        ctx.module.hook(compose).intercept { chain ->
            val result = chain.proceed()
            (chain.getArg(0) as AnimatorSet).apply {
                duration = DURATION_MS
                interpolator = EaseOutExpo
            }
            result
        }
    }

    private fun hookRecentsReflow(ctx: HookContext) {
        val utils = ctx.findClass("com.android.quickstep.views.RecentsDismissUtils")
        val spring = ctx.findClass("androidx.dynamicanimation.animation.SpringAnimation")
        // buildDismissReflowSpringAnimationChain(tasks, translation, driver, springSet, sliding)
        val chainBuilder = utils.declaredMethods.single {
            it.name == "buildDismissReflowSpringAnimationChain" && it.parameterCount == 5
        }
        ctx.module.hook(chainBuilder).intercept { chain ->
            val translation = chain.getArg(1) as Float
            chain.getArg(2)?.let { driven[it] = Slot(rebase = false, fixedTarget = translation) }
            buildingReflow = translation
            try {
                chain.proceed()
            } finally {
                buildingReflow = null
            }
        }
        // A new touch snaps running reflows to the end with a very stiff spring; let it.
        val springSet = ctx.findClass("com.android.quickstep.views.RecentsDismissUtils\$SpringSet")
        val trackedSprings = springSet.getDeclaredField("trackedSprings").apply { isAccessible = true }
        val speedUp = springSet.getDeclaredMethod("speedUpSpringsToEnd")
        ctx.deoptimize(speedUp)
        ctx.findClassOrNull("com.android.launcher3.uioverrides.touchcontrollers.TaskViewDismissTouchController")
            ?.declaredMethods?.filter { it.name == "onControllerInterceptTouchEvent" }?.forEach { ctx.deoptimize(it) }
        ctx.module.hook(speedUp).intercept { chain ->
            (trackedSprings.get(chain.thisObject) as? Collection<*>)?.forEach { driven.remove(it) }
            chain.proceed()
        }
        // Every spring given a SpringForce while the chain is built is a per-card reflow spring.
        val setSpring = spring.declaredMethods.single { it.name == "setSpring" && it.parameterCount == 1 }
        ctx.module.hook(setSpring).intercept { chain ->
            buildingReflow?.let { driven[chain.thisObject] = Slot(rebase = false, fixedTarget = it) }
            chain.proceed()
        }
    }
}
