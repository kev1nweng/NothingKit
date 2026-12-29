package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.director.EndTarget
import io.github.kev1nweng.nothingkit.director.SwipeLink
import android.animation.AnimatorSet
import android.view.View
import android.view.animation.Interpolator
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve
import io.github.kev1nweng.nothingkit.xposed.motion.SpringParams
import io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Nothing Launcher's app window transitions, all switched to [DURATION_MS] with easeOutExpo
 * (with [FluidWindowHook] on, the shift releases, recents launches, home → recents, the drawer and
 * recents reflow run its critically damped springs instead: [IOS_SYSTEM], [IOS_LAUNCH]):
 *
 * - App open (`NTQuickstepTransitionManager.getOpeningWindowSpringAnim`) and swipe to home
 *   (`AbsSwipeUpHandler.animateToProgressInternal` → `createWindowAnimationToHome`) move the window
 *   with a `RectFSpringAnim`: three androidx springs (center x, y, scale progress), about 360ms and
 *   440ms to settle. Each spring's per-frame step `SpringAnimation.updateValueAndVelocity` is
 *   replaced by a timed easeOutExpo toward the spring's current final position. A swipe home is released
 *   with the window's own measured speed ([WindowVelocity]) on a critically damped spring fitted
 *   to easeOutExpo ([ReleaseSpring]). The async variant
 *   (obfuscated `z8.j`, its own spring engine with `z8.m` holders) gets the same treatment.
 * - Swipe release to recents or back to the app animates `mCurrentShift` with the duration and
 *   interpolator passed to `animateToProgressInternal` (300ms AccelerateDecelerate); both are replaced.
 * - Launching a task from recents builds an AnimatorSet in
 *   `TaskViewUtils.composeRecentsLaunchAnimator` (336ms); its duration and interpolator are replaced.
 * - After a card is dismissed in recents, the others close the gap with a spring chain
 *   (`RecentsDismissUtils.buildDismissReflowSpringAnimationChain`): a driver spring, and one spring
 *   per card that chases the one before it. Chasing compounds the curves into a soft start, so
 *   each spring instead goes straight to the chain's final translation, started by its leader's
 *   first frame, on the system spring set as its own force (no per-frame hook: [hookRecentsReflow]).
 * - Home → recents (swipe up and hold from home, or the recents key) is an atomic state change
 *   (NORMAL / HINT_STATE → OVERVIEW, 500ms), configured in
 *   `RecentsAtomicAnimationFactory.prepareForAtomicAnimation`: it runs [DURATION_MS] with every
 *   property on easeOutExpo, replacing Nothing's (mostly OvershootInterpolator(1.2)) curves; the
 *   instant overview fade is kept so the cards' slide in from the side shows. Nothing's extra
 *   slide shaper (`y8.s.a`, DexQueries.CARD_SLIDE) is bypassed, so the cards move linearly with the
 *   offset as in AOSP.
 * - With app launches and going home, Nothing's `LauncherContentAnimManager` (`y8.l`) zooms the
 *   workspace and hotseat 1 ↔ 0.95 and fades them 1 ↔ 0.5, each with a `y8.w` pair of androidx
 *   springs (scale stiffness 600, alpha 285: done in ≈250ms, out of step with the window). The
 *   fade is driven like the window's, on the same [DURATION_MS] easeOutExpo; the zoom follows the
 *   wallpaper's instead ([WallpaperZoomFollow]), so icons and wallpaper shrink as one picture.
 *   Transitions that start from rest (app launch, home/back button, recents card tap) ease in
 *   over their first 40ms ([softExpo]); those carrying a swipe's velocity keep plain easeOutExpo.
 *   What the launcher draws (zoom, fade, depth/blur) is shown a frame ahead to meet the window.
 * - App drawer open/close. While dragging, `updateProgress` is rate-limited ([MAX_DRAG_SPEED]) so a
 *   fast flick doesn't jump the drawer. A released swipe animates the controller's play fraction
 *   with `AbstractStateChangeTouchController.updateSwipeCompleteAnimation` (velocity-based
 *   duration, started a frame of finger velocity ahead); it restarts from the shown fraction with
 *   the release spring ([ReleaseSpring]) carrying the finger's speed, over [DURATION_MS]. Atomic
 *   transitions run [ATOMIC_OPEN_MS] / [ATOMIC_CLOSE_MS]. Closing
 *   (ALL_APPS → NORMAL) is only filtered with the internal [FILTER_DRAWER_CLOSE] flag (off). The per-property "manual" interpolators map that fraction. Atomic transitions (home button, back, tapping) get their interpolators from
 *   `AllAppsSwipeController.apply{NormalToAllApps,AllAppsToNormal}…Config`: the vertical progress
 *   becomes easeOutExpo, the clamped fades/scales are fed easeOutExpo time. In both, the drawer
 *   fade, scrim and blur depth follow the whole progress and the hotseat fades over half of it,
 *   instead of Nothing's narrow slices, which pop on fast swipes.
 */
object LauncherAnimExpoHook : Hook {
    override val feature = Features.LAUNCHER_ANIM_EXPO
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    const val DURATION_MS = 500L

    /** Home → recents: the icons fade out over this (the director's switcher fade). */
    private const val HOME_FADE_OUT_MS = 250f

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    private object EaseOutExpo : Interpolator {
        override fun getInterpolation(input: Float) = easeOutExpo(input)
    }

    /**
     * easeOutExpo starts at its top speed (15% of the way in the first 120Hz frame, 43% in 40ms), so
     * a launch's start-up hiccups (the display switching to 120Hz, a late first frame) landed on its
     * biggest steps and the whole screen jumped. Starting from rest, its time instead ramps in over
     * [SOFT_RAMP] of the duration (speed rising linearly), then runs as easeOutExpo: the same tail,
     * ≈20ms later. Returns the value and its derivative (per unit time).
     */
    internal fun softExpo(t: Float): Pair<Float, Float> {
        val r = SOFT_RAMP
        val norm = 1f - r / 2f
        val (w, dw) = if (t < r) t * t / (2f * r) to t / r else t - r / 2f to 1f
        val u = w / norm
        if (u >= 1f) return 1f to 0f
        return easeOutExpo(u) to 10f * ln(2f) * 2f.pow(-10f * u) * dw / norm
    }

    /** Share of the duration over which [softExpo] ramps up: 40ms of 500. */
    private const val SOFT_RAMP = 0.08f

    private object SoftExpo : Interpolator {
        override fun getInterpolation(input: Float) = if (input >= 1f) 1f else softExpo(input).first
    }

    /**
     * A spring being driven by time instead of physics. [soft]: [softExpo] instead of easeOutExpo
     * (no momentum to carry). [lead]: shown a frame ahead, for what the launcher draws itself (its
     * buffers reach the screen a frame after the window's transactions, which SystemUI applies).
     */
    private class Timed(
        var from: Float,
        var to: Float,
        val rebase: Boolean,
        val soft: Boolean,
        val lead: Boolean,
        val ios: io.github.kev1nweng.nothingkit.xposed.motion.SpringParams? = null,
        startVelocity: Float = 0f,
        var release: ReleaseSpring? = null,
        /** A crossfade ([crossfade]) instead of the window's curve. */
        val fade: Boolean = false,
    ) {
        var elapsed = 0L

        /** With [ios]: the spring, in ms on [elapsed]; retargets keep its velocity. */
        private val spring = ios?.let {
            io.github.kev1nweng.nothingkit.xposed.motion.Spring().apply {
                start(from.toDouble(), startVelocity.toDouble(), to.toDouble(), 0L, it.response, it.damping)
            }
        }
        private var springDone = false

        /** Advances by [dt] ms toward [target]; returns the new value and velocity (units/s). */
        fun step(current: Float, target: Float, dt: Long): Pair<Float, Float> {
            stepInto(current, target, dt)
            return value to velocity
        }

        /** The last [stepInto]'s value and velocity. */
        var value = 0f
        var velocity = 0f

        /** [step] without boxing: the result is in [value] / [velocity]. */
        fun stepInto(current: Float, target: Float, dt: Long) {
            val sp = spring
            if (sp != null) {
                if (abs(target - to) > 1e-4f) {
                    sp.retarget(target.toDouble(), elapsed * 1_000_000L)
                    to = target
                }
                elapsed += dt
                val shown = if (lead) elapsed + dt.coerceAtMost(MAX_LEAD_MS) else elapsed
                sp.evaluate(shown * 1_000_000L)
                springDone = sp.isSettled(1e-3 * maxOf(abs(to - from).toDouble(), 0.05))
                if (springDone) sp.snap()
                value = sp.value.toFloat()
                velocity = sp.velocity.toFloat()
                return
            }
            // A real retarget (e.g. reverseToOpen) restarts the curve from where we are; small
            // moves of the target (the icon tracking the workspace) are just followed.
            if (rebase && abs(target - to) > 0.5f * abs(to - from) && abs(target - to) > 1e-3f) {
                // From the speed it has (e.g. a window flying home turned back to the app).
                release = if (elapsed > 0 && abs(target - current) > 1e-3f) ReleaseSpring(velocity / (target - current)) else null
                from = current
                elapsed = 0
            }
            to = target
            // A stalled launcher (≈50ms on the frame after a swipe is released) pauses the curve
            // instead of jumping ahead by the time it lost.
            elapsed += dt.coerceAtMost(MAX_STEP_MS)
            val shown = if (lead) elapsed + dt.coerceAtMost(MAX_LEAD_MS) else elapsed
            val t = shown.toFloat() / DURATION_MS
            if (t >= 1f) {
                value = target
                velocity = 0f
                return
            }
            if (fade) {
                val u = (t / CROSSFADE_PART).coerceAtMost(1f)
                value = from + (target - from) * u * u * (3f - 2f * u)
                velocity = if (u >= 1f) 0f else (target - from) * 6f * u * (1f - u) / CROSSFADE_PART * 1000f / DURATION_MS
                return
            }
            release?.let { r ->
                val sec = shown / 1000f
                value = from + (target - from) * r.progress(sec)
                velocity = (target - from) * r.rate(sec)
                return
            }
            val p: Float
            val dp: Float
            if (soft) {
                val (sp, sdp) = softExpo(t)
                p = sp
                dp = sdp
            } else {
                p = easeOutExpo(t)
                dp = TEN_LN2 * 2f.pow(-10f * t)
            }
            value = from + (target - from) * p
            velocity = (target - from) * dp * 1000f / DURATION_MS
        }

        val done get() = if (spring != null) springDone else elapsed >= DURATION_MS
    }

    private val TEN_LN2 = 10f * ln(2f)

    /**
     * With [FluidWindowHook] the launcher's remaining transitions run on its spring engine
     * ([SpringCurve], critically damped like iOS's system motion) instead of [DURATION_MS] of
     * easeOutExpo: [IOS_SYSTEM] is the pace of the fluid window's button close (releases to
     * recents / back to the app, home → recents, the drawer, recents reflow), [IOS_LAUNCH] its
     * opening scale (a recents card launching its app).
     */
    private val IOS_SYSTEM = SpringCurve.SYSTEM
    private val IOS_LAUNCH = SpringParams(1.0, 0.295)

    private fun springs() = FluidWindowHook.active

    /** iOS's home screen opacity behind an app. */
    private const val IOS_HOME_ALPHA = 0.95f
    /**
     * The home screen's fade (Nothing's `y8.w` alpha spring) runs a smoothstep over this part of
     * [DURATION_MS]: on the window's easeOutExpo the icons were half in after ≈50ms, a pop rather
     * than a crossfade with the window flying onto them.
     */
    const val CROSSFADE_PART = 0.7f

    private val frameInterval by lazy {
        runCatching { android.view.Choreographer::class.java.getMethod("getFrameIntervalNanos") }.getOrNull()
    }

    /** The display's frame interval (ms), 8 if unknown. */
    private fun frameMs(): Long = runCatching {
        ((frameInterval?.invoke(android.view.Choreographer.getInstance()) as Long) / 1_000_000L).coerceIn(4L, 20L)
    }.getOrDefault(8L)

    /** Longest frame a driven curve advances by. */
    private const val MAX_STEP_MS = 20L

    /** Longest frame [Timed.lead] shows ahead (a stalled frame isn't skipped twice). */
    private const val MAX_LEAD_MS = 17L

    /** easeOutExpo's decay rate (1/s). */
    private val EXPO_RATE = ReleaseSpring.EXPO_RATE

    /** The dragged window's speed over the finger's (measured: its center ≈0.37× in a swipe home). */
    private const val WINDOW_FOLLOW = 0.37f


    /**
     * The finger's velocity (px/ms) of the swipe home being released, while its window springs are
     * built (`animateToProgressInternal` → `RectFSpringAnim.start`, which Nothing hands no velocity).
     */
    private var releasing: android.graphics.PointF? = null

    /** Gesture ends that animate `mCurrentShift` (not the window springs of HOME). */
    private val SHIFT_RELEASES = setOf("RECENTS", "LAST_TASK", "NEW_TASK")

    /** Nothing's fade spring (`y8.w`) last started on each view. Main thread. */
    private val fadeSprings = WeakHashMap<View, Any>()

    /** Cancels Nothing's fade springs on [views] (the gesture writes their alpha: [HomePeek]). */
    fun cancelFade(views: List<View>) {
        views.forEach { v -> fadeSprings[v]?.let { runCatching { it.javaClass.getMethod("cancel").invoke(it) } } }
    }

    /**
     * The workspace / hotseat alpha when the gesture was released ([HomePeek], or 0 where the
     * gesture hid them): Nothing first sets the home state at once (alpha 1), then fades from 0.5.
     */
    private var alphaAtRelease: Map<View, Float> = emptyMap()

    /** The released window's shrinking rate ([ReleaseSpring]), for the home screen's springs started with it. */
    @Volatile
    private var releaseRate = 0f

    /** The release rate of the swipe home whose window springs just started, 0 outside one. */
    fun homeReleaseRate(): Float =
        if (android.os.SystemClock.uptimeMillis() <= momentumUntil) releaseRate else 0f

    /**
     * An androidx spring we drive; [timed] is set on its first step. [background]: Nothing's launch / home zoom,
     * fade and depth, drawn by the launcher ([Timed.lead]), on the window's curve.
     */
    private class Slot(
        val rebase: Boolean,
        val background: Boolean = false,
        val window: Boolean = false,
        val home: HomeKind? = null,
        val release: Float? = null,
        /** Nothing's home-screen fade: a crossfade from [from] (else the spring's value). */
        val fade: Boolean = false,
        val from: Float? = null,
    ) {
        var timed: Timed? = null
    }

    /**
     * Uptime until which window springs started with momentum (a swipe released toward home) count
     * as the running transition's: background springs started meanwhile keep easeOutExpo too.
     */
    @Volatile
    private var momentumUntil = 0L

    private const val MOMENTUM_WINDOW_MS = 200L

    /**
     * Nothing's launch / home background springs. With [FluidWindowHook] they follow iOS 26's home
     * screen instead (`SBHomeScreenViewController` in-app values): the icons fade to 0.95 (not
     * 0.5) on a 1.0 / 0.23 spring; the depth (blur, and the icons' 0.88 zoom through
     * [WallpaperZoomFollow]) on the blur's 0.776 / 0.574 spring; responses × 0.8, the pace iOS 27's
     * recorded closes have against iOS 26's values (docs/motion-research/19).
     */
    enum class HomeKind(val damping: Double, val response: Double) {
        FADE(1.0, 0.23 * 0.8),
        DEPTH(0.776, 0.574 * 0.8),
    }

    /** The curve for [slot]'s spring on its first step, at [velocity]. */
    private fun newTimed(slot: Slot, current: Float, target: Float, velocity: Float): Timed {
        val home = slot.home
        if (home != null && FluidWindowHook.active) {
            return Timed(current, target, rebase = true, soft = false, lead = true,
                ios = io.github.kev1nweng.nothingkit.xposed.motion.SpringParams(home.damping, home.response),
                startVelocity = velocity)
        }
        if (slot.fade) return Timed(slot.from ?: current, target, rebase = false, soft = false, lead = true, fade = true)
        val momentum = android.os.SystemClock.uptimeMillis() <= momentumUntil
        val rate = when {
            slot.release != null -> slot.release
            slot.window && abs(velocity) > 1e-3f && abs(target - current) > 1e-3f -> velocity / (target - current)
            momentum -> releaseRate
            else -> null
        }
        return Timed(current, target, slot.rebase, soft = rate == null, lead = slot.background, release = rate?.let(::ReleaseSpring))
    }

    /**
     * androidx springs we drive: RectFSpringAnim's (which restart the curve on a real retarget),
     * Nothing's home-screen fade and its depth.
     */
    private val driven = Collections.synchronizedMap(WeakHashMap<Any, Slot>())

    /** The chain's final translation while Nothing builds a recents reflow chain ([hookRecentsReflow]). Main thread. */
    private var buildingReflow: Float? = null

    /** Async-engine spring holders (`z8.m`), all of which belong to window animations. */
    private val asyncHolders = Collections.synchronizedMap(WeakHashMap<Any, Timed>())

    override fun install(ctx: HookContext) {
        runCatching { LauncherTrace.install(ctx) }.onFailure { ctx.logError("Trace failed", it) }
        runCatching { hookRectSprings(ctx) }.onFailure { ctx.logError("RectFSpringAnim hook failed", it) }
        runCatching { LaunchWindowFade.install(ctx) }.onFailure { ctx.logError("Opening window fade unchanged", it) }
        runCatching { WindowModeTip.install(ctx) }.onFailure { ctx.logError("Small-window tip unchanged", it) }
        runCatching { HomePeek.install(ctx) }.onFailure { ctx.logError("Home screen stays hidden under swipes", it) }
        ClosingIconHide.install(ctx)
        runCatching { LaunchHandoff.install(ctx) }.onFailure { ctx.logError("Interrupted launches keep the linear handoff", it) }
        runCatching { hookAsyncSprings(ctx) }.onFailure { ctx.logError("Async spring hook failed; async window animations unchanged", it) }
        runCatching { hookWorkspaceZoom(ctx) }.onFailure { ctx.logError("Workspace zoom hook failed", it) }
        runCatching { hookDepthSpring(ctx) }.onFailure { ctx.logError("Depth spring hook failed; wallpaper zoom keeps Nothing's spring", it) }
        runCatching { hookSwipeRelease(ctx) }.onFailure { ctx.logError("Swipe release hook failed", it) }
        runCatching { hookRecentsLaunch(ctx) }.onFailure { ctx.logError("Recents launch hook failed", it) }
        runCatching { LaunchHandoff.install(ctx) }.onFailure { ctx.logError("Interrupted launches keep the linear handoff", it) }
        runCatching { hookHomeToOverview(ctx) }.onFailure { ctx.logError("Home to overview hook failed", it) }
        runCatching { hookRecentsReflow(ctx) }.onFailure { ctx.logError("Recents reflow hook failed", it) }
        runCatching { hookDismissEndsAtTouch(ctx) }.onFailure { ctx.logError("Recents: a dismissal ends on its own springs", it) }
        runCatching { hookChangedLaunchTarget(ctx) }.onFailure { ctx.logError("Launch target hook failed", it) }
        runCatching { hookLaunchAfterHomeFinish(ctx) }.onFailure { ctx.logError("Launch deferral hook failed", it) }
        runCatching { hookDrawer(ctx, open = true) }.onFailure { ctx.logError("App drawer open hook failed", it) }
        if (FILTER_DRAWER_CLOSE) {
            runCatching { hookDrawer(ctx, open = false) }.onFailure { ctx.logError("App drawer close hook failed", it) }
        }
    }

    /**
     * Internal flag: also filter the drawer's close (ALL_APPS → NORMAL) the same way. Off, the close
     * stays Nothing's own animation.
     */
    private const val FILTER_DRAWER_CLOSE = false

    /** Max drawer progress per ms while dragging (a full open in 150ms): only extreme flicks. */
    private const val MAX_DRAG_SPEED = 1f / 150f

    private const val ATOMIC_OPEN_MS = 400L
    private const val ATOMIC_CLOSE_MS = 300L

    /**
     * Rate-limits a drag's play fraction. [offer] returns true when the target is close enough to
     * apply directly; otherwise frames step toward it at [MAX_DRAG_SPEED]. Main thread only.
     */
    private class DragFilter(val apply: (Any, Float) -> Unit) : android.view.Choreographer.FrameCallback {
        private var anim: Any? = null
        private var shown = 0f
        private var target = 0f
        private var lastFrame = 0L
        private var posted = false

        fun offer(anim: Any, fraction: Float, target: Float): Boolean {
            if (anim !== this.anim) {
                this.anim = anim
                shown = fraction
            }
            this.target = target
            if (!posted && abs(target - shown) <= MAX_DRAG_SPEED * 16f) {
                shown = target
                return true
            }
            if (!posted) {
                posted = true
                lastFrame = System.nanoTime()
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
            return false
        }

        override fun doFrame(frameTimeNanos: Long) {
            posted = false
            val anim = anim ?: return
            val dt = ((frameTimeNanos - lastFrame) / 1_000_000f).coerceIn(1f, 32f)
            lastFrame = frameTimeNanos
            val step = MAX_DRAG_SPEED * dt
            shown += (target - shown).coerceIn(-step, step)
            apply(anim, shown)
            if (shown != target) {
                posted = true
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }

        fun stop() {
            if (posted) android.view.Choreographer.getInstance().removeFrameCallback(this)
            posted = false
            anim = null
        }
    }

    // StateAnimationConfig animation ids.
    private const val ANIM_WORKSPACE_FADE = 3
    private const val ANIM_ALL_APPS_FADE = 10
    private const val ANIM_SCRIM_FADE = 11
    private const val ANIM_DEPTH = 13
    private const val ANIM_HOTSEAT_FADE = 16

    /**
     * [open]: gestures and transitions from NORMAL to ALL_APPS (an open released back to home
     * included); otherwise those from ALL_APPS to NORMAL.
     */
    private fun hookDrawer(ctx: HookContext, open: Boolean) {
        val state = ctx.findClass("com.android.launcher3.LauncherState")
        val normal = state.getField("NORMAL").get(null)
        val allApps = state.getField("ALL_APPS").get(null)
        fun isDrawer(a: Any?, b: Any?) = if (open) a === normal && b === allApps else a === allApps && b === normal

        val controller = ctx.findClass("com.android.launcher3.touch.AbstractStateChangeTouchController")
        val from = controller.getDeclaredField("mFromState").apply { isAccessible = true }
        val to = controller.getDeclaredField("mToState").apply { isAccessible = true }
        val current = controller.getDeclaredField("mCurrentAnimation").apply { isAccessible = true }
        val playback = ctx.findClass("com.android.launcher3.anim.AnimatorPlaybackController")
        val setFraction = playback.getMethod("setPlayFraction", Float::class.javaPrimitiveType)
        val getFraction = playback.getMethod("getProgressFraction")

        // Drag: follow the finger, but no faster than MAX_DRAG_SPEED; a fast flick is caught up on
        // the next frames instead of jumping the whole drawer in one.
        val filters = WeakHashMap<Any, DragFilter>() // per direction: each install has its own
        val update = controller.getDeclaredMethod("updateProgress", Float::class.javaPrimitiveType)
        ctx.module.hook(update).intercept { chain ->
            val self = chain.thisObject
            if (!isDrawer(from.get(self), to.get(self))) return@intercept chain.proceed()
            val anim = current.get(self) ?: return@intercept chain.proceed()
            val filter = filters.getOrPut(self) { DragFilter { a, v -> setFraction.invoke(a, v) } }
            val target = chain.getArg(0) as Float
            if (filter.offer(anim, getFraction.invoke(anim) as Float, target)) chain.proceed() else null
        }
        ctx.module.hook(controller.getDeclaredMethod("onDragEnd", Float::class.javaPrimitiveType)).intercept { chain ->
            filters.remove(chain.thisObject)?.stop()
            chain.proceed()
        }

        // Release: from where the drawer is shown (Nothing adds a frame of finger velocity), the
        // release spring ([ReleaseSpring]) carrying the finger's speed (`velocity × mProgressMultiplier`
        // is progress per ms, as in `onDragEnd`), over [DURATION_MS] like the other releases.
        val multiplier = controller.getDeclaredField("mProgressMultiplier").apply { isAccessible = true }
        val complete = controller.declaredMethods.single { it.name == "updateSwipeCompleteAnimation" }
        ctx.module.hook(complete).intercept { chain ->
            val self = chain.thisObject
            val result = chain.proceed()
            if (isDrawer(from.get(self), to.get(self))) {
                val target = chain.getArg(2)
                val end = if (target === to.get(self)) 1f else 0f
                val start = current.get(self)?.let { getFraction.invoke(it) as Float }
                val animator = chain.getArg(0) as android.animation.ValueAnimator
                val from = start ?: (animator.animatedValue as? Float) ?: 0f
                // progress per ms, signed like the progress
                val speed = (chain.getArg(3) as Float) * multiplier.getFloat(self)
                val rate = if (abs(end - from) > 1e-3f) speed * 1000f / (end - from) else 0f
                if (springs()) {
                    val c = SpringCurve(IOS_SYSTEM, rate.toDouble())
                    animator.apply {
                        setFloatValues(from, end)
                        duration = c.durationMs
                        interpolator = c
                    }
                } else {
                    val r = ReleaseSpring(rate)
                    val total = DURATION_MS / 1000f
                    animator.apply {
                        setFloatValues(from, end)
                        duration = DURATION_MS
                        interpolator = Interpolator { x -> if (x >= 1f) 1f else r.progress(x * total) }
                    }
                }
            }
            result
        }

        val config = ctx.findClass("com.android.launcher3.states.StateAnimationConfig")
        val userControlled = config.getMethod("isUserControlled")
        val durationField = config.getField("duration")
        val interpolators = config.getDeclaredField("mInterpolators").apply { isAccessible = true }
        val swipe = ctx.findClass("com.android.launcher3.touch.AllAppsSwipeController")
        val configMethod = if (open) "applyNormalToAllAppsAnimConfig" else "applyAllAppsToNormalConfig"
        swipe.declaredMethods.filter { it.name == configMethod }.forEach { method ->
            ctx.module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val cfg = chain.getArg(1)
                @Suppress("UNCHECKED_CAST")
                val slots = interpolators.get(cfg) as Array<Interpolator?>
                // Nothing squeezes the fades and the blur depth into slices of the progress (blur 0–0.3,
                // drawer 0.3–0.8, scrim 0.4–0.9, hotseat 0.3–0.6), so a fast swipe or easeOutExpo's quick
                // start crosses them in a few frames and they pop. Spread them out, QS-style: the drawer,
                // its scrim and the blur follow the whole progress, the hotseat/workspace leave in the
                // first half (and come back in the second half on close).
                val linear = Interpolator { it }
                slots[ANIM_DEPTH] = linear
                slots[ANIM_ALL_APPS_FADE] = linear
                slots[ANIM_SCRIM_FADE] = linear
                val homeFade = if (open) Interpolator { (2f * it).coerceAtMost(1f) } else Interpolator { (2f * it - 1f).coerceAtLeast(0f) }
                slots[ANIM_WORKSPACE_FADE] = homeFade
                slots[ANIM_HOTSEAT_FADE] = homeFade
                if (!(userControlled.invoke(cfg) as Boolean)) {
                    val c = if (springs()) SpringCurve(IOS_SYSTEM) else null
                    durationField.setLong(cfg, c?.durationMs ?: if (open) ATOMIC_OPEN_MS else ATOMIC_CLOSE_MS)
                    val curve: Interpolator = c ?: EaseOutExpo
                    @Suppress("UNCHECKED_CAST")
                    val array = interpolators.get(cfg) as Array<Interpolator?>
                    for (i in array.indices) {
                        val orig = array[i] ?: continue
                        array[i] = if (i == 0) curve else Interpolator { orig.getInterpolation(curve.getInterpolation(it)) }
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

    private fun hookWorkspaceZoom(ctx: HookContext) {
        // Nothing's per-view zoom (`y8.w` on this build): a fade and a scale, each with its spring.
        val zoom = ctx.dex(DexQueries.ZOOM)
        val alphaSpring = zoom.field("alphaSpring")
        val scaleSpring = zoom.field("scaleSpring")
        val fade = zoom.method("fade")
        val scale = zoom.method("scale")
        val viewField = fade.declaringClass.declaredFields.first { it.type == View::class.java }.apply { isAccessible = true }
        // Each call restarts the curve from where the view is. Released toward home, Nothing first
        // sets the home state at once (alpha 1) and then fades from 0.5 because the alpha is 1:
        // the icons fade from where the gesture left them instead (visible: [HomePeek]).
        ctx.module.hook(fade).intercept { chain ->
            val view = viewField.get(chain.thisObject) as? View
            val released = view?.let { alphaAtRelease[it] }
            val result = chain.proceed()
            if (released != null) view.alpha = released
            alphaSpring.get(chain.thisObject)?.let {
                driven[it] = Slot(rebase = false, background = true, fade = true, from = released, home = HomeKind.FADE)
                if (view != null) fadeSprings[view] = it
            }
            result
        }
        // The zoom follows the wallpaper's (the launcher's depth) instead of its own spring.
        WallpaperZoomFollow.install(ctx)
        runCatching { HomeScalePresenter.install(ctx) }.onFailure { ctx.logError("Home scale presenter unavailable", it) }
        // Nothing's call is skipped: it set the state's scale index (2) and sprang it, sharing that
        // index with the state animations; [HomeScalePresenter] holds the scale instead.
        ctx.module.hook(scale).intercept { chain ->
            runCatching {
                scaleSpring.get(chain.thisObject)?.let { it.javaClass.getMethod("cancel").invoke(it) }
                val view = viewField.get(chain.thisObject) as View
                WallpaperZoomFollow.follow(view, chain.getArg(1) as Float)
            }.onFailure {
                ctx.logError("Workspace zoom not following the wallpaper", it)
                return@intercept chain.proceed()
            }
            chain.thisObject
        }
    }

    /**
     * Nothing's launch / home depth spring (`y8.j`, stiffness 111): the wallpaper zoom, the blur and
     * (through [WallpaperZoomFollow]) the icons' zoom follow it; it runs the window's tween instead.
     */
    private fun hookDepthSpring(ctx: HookContext) {
        val depth = ctx.dex(DexQueries.DEPTH_SPRING)
        val spring = depth.field("spring")
        LauncherBlurGate.depthTweened = true
        ctx.module.hook(depth.method("start")).intercept { chain ->
            val result = chain.proceed()
            spring.get(chain.thisObject)?.let { driven[it] = Slot(rebase = false, background = true, home = HomeKind.DEPTH) }
            result
        }
    }

    private fun hookRectSprings(ctx: HookContext) {
        val rect = ctx.findClass("com.android.quickstep.util.RectFSpringAnim")
        val springFields = listOf("mRectXSpring", "mRectYSpring", "mRectScaleAnim")
            .map { rect.getDeclaredField(it).apply { isAccessible = true } }
        val start = rect.declaredMethods.single { it.name == "start" && it.parameterCount == 3 }
        val startRectField = rect.getDeclaredField("mStartRect").apply { isAccessible = true }
        val targetRectField = rect.getDeclaredField("mTargetRect").apply { isAccessible = true }
        val trackingField = rect.getDeclaredField("mTracking").apply { isAccessible = true }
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
        // Read every frame: the field (a double in androidx) is cheaper than a reflective call.
        val finalField = runCatching { forceClass.field("mFinalPosition").takeIf { it.type == Double::class.javaPrimitiveType } }.getOrNull()
        ctx.module.hook(start).intercept { chain ->
            val result = chain.proceed()
            val springs = springFields.mapNotNull { it.get(chain.thisObject) }
            // A window started with velocity carries momentum; an app launch starts it from rest.
            // (Nothing starts the swipe-to-home springs at rest too: see hookSwipeRelease.)
            val moving = springs.any { dynamic.isInstance(it) && abs(velocity.getFloat(it)) > 1e-3f }
            if (moving) {
                releaseRate = EXPO_RATE
                momentumUntil = android.os.SystemClock.uptimeMillis() + MOMENTUM_WINDOW_MS
            }
            val rates = releasing?.takeIf { !moving && springs.size == 3 }?.let { finger ->
                fun distance(s: Any) = (finalField?.getDouble(force.get(s))?.toFloat() ?: getFinal.invoke(force.get(s)) as Float) - value.getFloat(s)
                // Units per second over each spring's distance left.
                fun rate(s: Any, perMs: Float): Float? = distance(s).takeIf { abs(it) >= 1e-3f }?.let { perMs * 1000f / it }
                val startRect = startRectField.get(chain.thisObject) as android.graphics.RectF
                val targetRect = targetRectField.get(chain.thisObject) as android.graphics.RectF
                val window = WindowVelocity.velocity()
                if (window != null) {
                    // The window's own edges: center x, the tracked y (top / center / bottom), and
                    // the width, which the scale progress maps linearly to the target's.
                    val (vl, vt, vr, vb) = window.toList()
                    val vy = when (trackingField.getInt(chain.thisObject)) {
                        0 -> vt
                        2 -> vb
                        else -> (vt + vb) / 2f
                    }
                    val dw = targetRect.width() - startRect.width()
                    val vs = if (abs(dw) >= 1f) (vr - vl) / dw else 0f
                    val y = rate(springs[1], vy) ?: EXPO_RATE
                    // The size only ever heads for the icon's: a window still growing back (or a
                    // misread) would otherwise swell past its release size first.
                    listOf(rate(springs[0], (vl + vr) / 2f) ?: y, y, (rate(springs[2], vs) ?: 0f).coerceAtLeast(0f))
                } else {
                    // Not recorded: the finger's, scaled by how much slower the window follows it
                    // (≈0.37); the size from rest (the finger rising says nothing about it).
                    val y = rate(springs[1], finger.y * WINDOW_FOLLOW) ?: EXPO_RATE
                    listOf(rate(springs[0], finger.x * WINDOW_FOLLOW) ?: y, y, 0f)
                }
            }
            if (rates != null) {
                // The home screen behind didn't move before the release: it follows the window's
                // shrinking (never backwards, as the window's center may still be rising).
                releaseRate = rates[2].coerceAtLeast(0f)
                momentumUntil = android.os.SystemClock.uptimeMillis() + MOMENTUM_WINDOW_MS
            }
            springs.forEachIndexed { i, s -> driven[s] = Slot(rebase = true, window = true, release = rates?.get(i)) }
            result
        }
        val update = spring.getDeclaredMethod("updateValueAndVelocity", Long::class.javaPrimitiveType)
        // androidx's first frame only notes its time and redraws the start value: a window released
        // with speed stood still for a frame. Back-dated a frame, it already moves on its first.
        val lastFrame = dynamic.field("mLastFrameTime")
        ctx.module.hook(dynamic.getDeclaredMethod("doAnimationFrame", Long::class.javaPrimitiveType)).intercept { chain ->
            val anim = chain.thisObject
            val slot = driven[anim]
            if (slot != null && slot.timed == null && lastFrame.getLong(anim) == 0L &&
                (slot.release != null || android.os.SystemClock.uptimeMillis() <= momentumUntil) && (slot.window || slot.background)
            ) {
                lastFrame.setLong(anim, (chain.getArg(0) as Long) - frameMs())
            }
            chain.proceed()
        }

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
            var target = finalField?.getDouble(f)?.toFloat() ?: getFinal.invoke(f) as Float
            // iOS dims the home screen behind an app to 0.95, not Nothing's 0.5.
            if (slot.home == HomeKind.FADE && FluidWindowHook.active && target < 0.999f) target = IOS_HOME_ALPHA
            val current = value.getFloat(anim)
            val timed = slot.timed ?: newTimed(slot, current, target, velocity.getFloat(anim)).also { slot.timed = it }
            timed.stepInto(current, target, chain.getArg(0) as Long)
            value.setFloat(anim, timed.value.coerceIn(min.getFloat(anim), max.getFloat(anim)))
            velocity.setFloat(anim, timed.velocity)
            if (timed.done) {
                driven.remove(anim)
                true
            } else {
                false
            }
        }
    }

    private fun hookAsyncSprings(ctx: HookContext) {
        // Async-engine spring holder (`z8.m` on this build) and its force (`z8.l`).
        val holder = ctx.dex(DexQueries.SPRING_HOLDER)
        val step = holder.method("step")
        val forceField = holder.field("force")
        val setFinal = holder.method("setFinal")
        val getFinal = holder.method("getFinal")
        val pending = holder.field("pending")
        val value = holder.field("value")
        val velocity = holder.field("velocity")
        val max = holder.field("max")
        val min = holder.field("min")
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
            val timed = asyncHolders.getOrPut(h) {
                val v = velocity.getFloat(h)
                val moving = abs(v) > 1e-3f
                if (moving) {
                    releaseRate = EXPO_RATE
                    momentumUntil = android.os.SystemClock.uptimeMillis() + MOMENTUM_WINDOW_MS
                }
                val release = if (moving && abs(target - current) > 1e-3f) ReleaseSpring(v / (target - current)) else null
                Timed(current, target, rebase = true, soft = !moving, lead = false, release = release)
            }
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
        val container = handler.getDeclaredField("mContainer").apply { isAccessible = true }
        val launcherClass = ctx.findClass("com.android.launcher3.Launcher")
        val getWorkspace = launcherClass.getMethod("getWorkspace")
        val getHotseat = launcherClass.getMethod("getHotseat")
        val dragLength = ctx.findClass("com.android.quickstep.SwipeUpAnimationLogic")
            .getDeclaredField("mTransitionDragLength").apply { isAccessible = true }
        ctx.module.hook(method).intercept { chain ->
            val args = chain.args.toTypedArray()
            // To another task or back to the app the end of this Animator is the host's contract
            // (docs/gesture-start.md F9): it starts the task and finishes the recents animation
            // there, and a swipe before it only continues this gesture. Its duration stays the
            // host's; only the curve is ours (trace flag `4`: ours, as before).
            val hostMs = args[2] as Long
            val contract = !LauncherTrace.has('4') &&
                (args[4] as? Enum<*>)?.name?.let { n -> EndTarget.values().firstOrNull { it.name == n } }?.let(SwipeLink::keepsHostDuration) == true
            args[2] = if (contract) hostMs else DURATION_MS
            args[3] = EaseOutExpo
            // Recents / back to an app animate the shift (= finger travel over the drag length):
            // it carries on at the finger's speed.
            val target = (args[4] as? Enum<*>)?.name
            val from = args[0] as Float
            val to = args[1] as Float
            val finger = args[5] as? android.graphics.PointF
            if (target in SHIFT_RELEASES && finger != null && abs(to - from) > 1e-3f) runCatching {
                val length = dragLength.getInt(chain.thisObject).toFloat()
                if (length > 0f) {
                    val rate = -finger.y / length * 1000f / (to - from)
                    if (springs()) {
                        val c = if (contract) SpringCurve(IOS_SYSTEM, rate.toDouble(), capMs = hostMs) else SpringCurve(IOS_SYSTEM, rate.toDouble())
                        args[2] = c.durationMs
                        args[3] = c
                    } else {
                        val r = ReleaseSpring(rate)
                        val total = (args[2] as Long) / 1000f
                        args[3] = Interpolator { x -> if (x >= 1f) 1f else r.progress(x * total) }
                    }
                }
            }.onFailure { ctx.logError("Shift release keeps easeOutExpo", it) }
            // Read when the window springs start, after the launcher adjusted it for the orientation.
            releasing = args[5] as? android.graphics.PointF
            WindowVelocity.end()
            alphaAtRelease = runCatching {
                val launcher = container.get(chain.thisObject)
                val views = listOfNotNull(getWorkspace.invoke(launcher) as? View, getHotseat.invoke(launcher) as? View)
                val peek = HomePeek.release(target)
                if (target == "HOME") LauncherBlurGate.iconsHiddenAtRelease = (peek ?: views.minOfOrNull { it.alpha } ?: 1f) < 0.5f
                if (peek != null) views.associateWith { peek } else views.filter { it.alpha == 0f }.associateWith { 0f }
            }.getOrDefault(emptyMap())
            try {
                chain.proceed(args)
            } finally {
                releasing = null
                alphaAtRelease = emptyMap()
            }
        }
        runCatching {
            WindowVelocity.install(ctx)
            ctx.module.hook(handler.getMethod("onGestureStarted", Boolean::class.javaPrimitiveType)).intercept { chain ->
                WindowVelocity.begin()
                DragCatchup.begin()
                runCatching {
                    val launcher = container.get(chain.thisObject)
                    HomePeek.begin(launcher, getWorkspace.invoke(launcher) as? View, getHotseat.invoke(launcher) as? View)
                    // The app is in the air: its own icon isn't on the home screen shown under it.
                    if (HomePeek.active) ClosingIconHide.begin(chain.thisObject, launcher)
                }.onFailure { ctx.logError("Home screen not shown under the gesture", it) }
                chain.proceed()
            }
            // The finger is up: the window stays where it was until the release animation starts.
            handler.declaredMethods.filter { it.name == "onGestureEnded" }.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    WindowVelocity.end()
                    chain.proceed()
                }
            }
        }.onFailure { ctx.logError("Window velocity not tracked: releases use the finger's", it) }
        // A swipe released toward home builds its window springs here and starts them with no
        // velocity (`start(…, new PointF())`), but the window is moving with the finger: keep
        // easeOutExpo for it and the background, or the release would stall and then speed up.
        handler.declaredMethods.filter { it.name == "createWindowAnimationToHome" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                momentumUntil = android.os.SystemClock.uptimeMillis() + MOMENTUM_WINDOW_MS
                chain.proceed()
            }
        }
    }

    /**
     * A tap on an app's icon right as a swipe home from that app finishes (between the launcher
     * finishing the recents transition and WindowManager committing it, ≈20ms) reaches WM while the
     * app is still visible: the OPEN transition carries its task as a CHANGE (moved to top) instead
     * of TO_FRONT, the launcher's transition wrapper (`RemoteAnimationRunnerCompat`, DexQueries
     * .REMOTE_TRANSITION_WRAP) hands the launch runner no opening app, and the window is left full
     * screen at once. In an OPEN transition with no opening task, such a fullscreen task is marked
     * TO_FRONT before the wrapper reads it, so it gets the launch animation.
     */
    private fun hookChangedLaunchTarget(ctx: HookContext) {
        val info = ctx.findClass("android.window.TransitionInfo")
        val change = ctx.findClass("android.window.TransitionInfo\$Change")
        val getType = info.getMethod("getType")
        val getChanges = info.getMethod("getChanges")
        val getMode = change.getMethod("getMode")
        val setMode = change.getMethod("setMode", Int::class.javaPrimitiveType)
        val hasFlags = change.getMethod("hasFlags", Int::class.javaPrimitiveType)
        val getTaskInfo = change.getMethod("getTaskInfo")
        val getLeash = change.getMethod("getLeash")
        val windowingMode = android.app.TaskInfo::class.java.getMethod("getWindowingMode")
        val activityType = android.app.TaskInfo::class.java.getMethod("getActivityType")
        val start = ctx.dex(DexQueries.REMOTE_TRANSITION_WRAP).method("start")
        ctx.module.hook(start).intercept { chain ->
            runCatching {
                val transition = chain.getArg(1) ?: return@runCatching
                if (getType.invoke(transition) != TRANSIT_OPEN) return@runCatching
                val tasks = (getChanges.invoke(transition) as List<*>).filter { it != null && getTaskInfo.invoke(it) != null }
                if (tasks.any { getMode.invoke(it) == TRANSIT_OPEN || getMode.invoke(it) == TRANSIT_TO_FRONT }) return@runCatching
                val moved = tasks.filter {
                    val task = getTaskInfo.invoke(it) as android.app.TaskInfo
                    getMode.invoke(it) == TRANSIT_CHANGE && hasFlags.invoke(it, FLAG_MOVED_TO_TOP) == true &&
                        windowingMode.invoke(task) == WINDOWING_MODE_FULLSCREEN && activityType.invoke(task) == ACTIVITY_TYPE_STANDARD
                }
                if (moved.size == 1) {
                    setMode.invoke(moved[0], TRANSIT_TO_FRONT)
                    // WM still has the app on top, so the start transaction shows it full screen:
                    // hide it until the launch's first frame places it on the icon. (The wallpaper
                    // stays hidden for this launch; home shows on black.)
                    (chain.getArg(2) as? android.view.SurfaceControl.Transaction)?.let { t ->
                        (getLeash.invoke(moved[0]) as? android.view.SurfaceControl)?.let { t.setAlpha(it, 0f) }
                    }
                    val pkg = (getTaskInfo.invoke(moved[0]) as android.app.TaskInfo).baseIntent.component?.packageName
                    ctx.log("Launch of $pkg came as a CHANGE (still visible after going home): animating it as opening")
                }
            }.onFailure { ctx.logError("Launch target check failed", it) }
            chain.proceed()
        }
    }

    /** Generation of the swipe-home finish being waited on; 0 when none is pending. */
    private var homeFinishPending = 0
    private var homeFinishGeneration = 0
    private val deferredLaunches = ArrayList<() -> Unit>()

    /**
     * Keeps a launch out of that ≈20ms gap in the first place ([hookChangedLaunchTarget] only fixes
     * the motion; the wallpaper is hidden for such a launch and home shows on black): from
     * `RecentsAnimationController.finishController(toHome = true)` until Shell reports the finish
     * (its `mPendingFinishCallbacks` run), `Launcher.startActivitySafely` returns an empty
     * `RunnableList` and launches on the next frame after, the way the launcher already defers
     * launches while it isn't resumed. All on the main thread.
     */
    private fun hookLaunchAfterHomeFinish(ctx: HookContext) {
        val controller = ctx.findClass("com.android.quickstep.RecentsAnimationController")
        val runnableList = ctx.findClass("com.android.launcher3.util.RunnableList")
        val add = runnableList.getMethod("add", Runnable::class.java)
        val executeAllAndDestroy = runnableList.getMethod("executeAllAndDestroy")
        val pendingCallbacks = controller.getDeclaredField("mPendingFinishCallbacks").apply { isAccessible = true }
        val main = android.os.Handler(android.os.Looper.getMainLooper())

        fun release(generation: Int) {
            if (homeFinishPending != generation) return
            homeFinishPending = 0
            LauncherTrace.log { "home finish released gen=$generation deferred=${deferredLaunches.size}" }
            if (deferredLaunches.isEmpty()) return
            val launches = deferredLaunches.toList()
            deferredLaunches.clear()
            // One more frame: Shell reports the finish before WM has applied it everywhere.
            android.view.Choreographer.getInstance().postFrameCallback { launches.forEach { it() } }
        }

        controller.declaredMethods.filter {
            it.name == "finishController" && it.parameterCount == 5 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                val result = chain.proceed()
                if (chain.getArg(0) == true) {
                    runCatching {
                        val generation = ++homeFinishGeneration
                        homeFinishPending = generation
                        main.postDelayed({ release(generation) }, HOME_FINISH_WAIT_MS)
                        // Runs at once if the controller already finished.
                        add.invoke(pendingCallbacks.get(chain.thisObject), Runnable { release(generation) })
                    }.onFailure { ctx.logError("Home finish wait failed", it) }
                }
                result
            }
        }

        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        val start = launcher.declaredMethods.single {
            it.name == "startActivitySafely" && it.parameterCount == 3 && it.returnType == runnableList
        }
        ctx.module.hook(start).intercept { chain ->
            if (homeFinishPending == 0 || chain.getArg(1) == null) return@intercept chain.proceed()
            val self = chain.thisObject
            val args = chain.args.toTypedArray()
            val list = runnableList.getDeclaredConstructor().newInstance()
            deferredLaunches += {
                runCatching {
                    val started = start.invoke(self, *args)
                    if (started == null) executeAllAndDestroy.invoke(list)
                    else add.invoke(started, Runnable { executeAllAndDestroy.invoke(list) })
                }.onFailure { ctx.logError("Deferred launch failed", it) }
            }
            ctx.log("Launch tapped while the swipe home is finishing: deferred until WM has it")
            LauncherTrace.log { "launch deferred gen=$homeFinishPending" }
            list
        }
    }

    private const val HOME_FINISH_WAIT_MS = 300L

    // WindowManager transition / change types and TransitionInfo.FLAG_MOVED_TO_TOP.
    private const val TRANSIT_OPEN = 1
    private const val TRANSIT_TO_FRONT = 3
    private const val TRANSIT_CHANGE = 6
    private const val FLAG_MOVED_TO_TOP = 1 shl 20
    private const val WINDOWING_MODE_FULLSCREEN = 1
    private const val ACTIVITY_TYPE_STANDARD = 1

    private fun hookRecentsLaunch(ctx: HookContext) {
        val utils = ctx.findClass("com.android.quickstep.TaskViewUtils")
        val compose = utils.declaredMethods.single {
            it.name == "composeRecentsLaunchAnimator" && it.parameterCount == 11 && it.parameterTypes[0] == AnimatorSet::class.java
        }
        ctx.module.hook(compose).intercept { chain ->
            val result = chain.proceed()
            (chain.getArg(0) as AnimatorSet).apply {
                if (springs()) {
                    val c = SpringCurve(IOS_LAUNCH) // a tap on a card: from rest
                    duration = c.durationMs
                    interpolator = c
                } else {
                    duration = DURATION_MS
                    interpolator = SoftExpo // a tap on a card: nothing to carry
                }
                recentsLaunch = java.lang.ref.WeakReference(this)
                // Live tile launch (AnonymousClass9's path): its rest state follows WM's finish.
                launchRest = if (chain.getArg(5) == true) chain.getArg(6) to chain.getArg(7) else null
                // The tapped card's app among the recents animation's targets (RemoteAnimationTarget, hidden).
                val ids = runCatching { chain.getArg(1)!!.javaClass.getMethod("getTaskIds").invoke(chain.getArg(1)) as IntArray }
                    .getOrNull() ?: IntArray(0)
                launchedTask = (chain.getArg(2) as Array<*>).firstNotNullOfOrNull { t ->
                    (t!!.javaClass.getField("taskInfo").get(t) as android.app.TaskInfo?)?.takeIf { it.taskId in ids }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (recentsLaunch?.get() === animation) recentsLaunch = null
                    }
                })
            }
            result
        }
        runCatching { hookRecentsLaunchCut(ctx) }.onFailure { ctx.logError("Recents launch cut hook failed", it) }
        runCatching { SwipeOverlap.install(ctx) }.onFailure { ctx.logError("Swipe overlap hook failed", it) }
        runCatching { SwipeOrphan.install(ctx) }.onFailure { ctx.logError("Swipes without a recents animation: not watched", it) }
        runCatching { RecentsStuckGuard.install(ctx) }.onFailure { ctx.logError("Stuck gesture guard not installed", it) }
        runCatching { SwipeVerdict.install(ctx) }.onFailure { ctx.logError("Swipe verdict hook failed", it) }
    }

    /** The running launch from a recents card (its whole flight runs inside the gesture's recents animation). */
    @Volatile private var recentsLaunch: java.lang.ref.WeakReference<AnimatorSet>? = null

    /** The launch's (state manager, recents view) when its rest state waits for WM's finish. */
    @Volatile private var launchRest: Pair<Any?, Any?>? = null

    /** A cut launch's late rest state is to be skipped (its uptime deadline). */
    @Volatile private var skipRestUntil = 0L

    /**
     * Stock ends a live tile launch with the launcher's rest state (NORMAL, re-applied) once WM has
     * finished the recents animation, ≈30 ms on: after a cut that lands under the new gesture, which
     * has already laid RecentsView out for itself, and re-laid it as home (the cut app's card stood
     * full size beside the shrinking window). So it is done here, at once and unanimated, and the
     * late one is skipped.
     */
    private fun restNow(ctx: HookContext) {
        val (sm, rv) = launchRest ?: return
        launchRest = null
        runCatching {
            rv!!.javaClass.getMethod("updateTaskLaunchedAnimState", java.lang.Boolean::class.java).invoke(rv, false)
            sm!!.javaClass.getMethod("moveToRestState", Boolean::class.javaPrimitiveType).invoke(sm, false)
            sm.javaClass.getMethod("reapplyState").invoke(sm)
            skipRestUntil = android.os.SystemClock.uptimeMillis() + 2000
        }.onFailure { ctx.logError("Recents launch cut: rest state left to the launch", it) }
    }

    /** The task [recentsLaunch] brings up. */
    @Volatile private var launchedTask: android.app.TaskInfo? = null

    private lateinit var tamController: Field
    /** Until when (uptime) a new gesture may still meet the recents animation a cut launch is finishing. */
    @Volatile private var cutUntil = 0L
    private var trackingStart = false
    private var startingRecents = false

    /** Inside the recents start of a gesture taken here (a cut launch's, or [SwipeOverlap]'s). */
    val startingTakenRecents: Boolean get() = startingRecents

    /** While the input consumer for a new gesture is chosen after cutting a recents launch short. */
    private var cuttingLaunch = false

    /** While the host chooses the input consumer for a new gesture. */
    private var choosingConsumer = false

    private lateinit var cachedInfo: Class<*>

    /** Gives [gesture] a running task list with [task] on top (the rest as cached). */
    private fun runOnTop(gesture: Any, task: android.app.TaskInfo) {
        val gc = gesture.javaClass
        val old = gc.getMethod("getRunningTask").invoke(gesture) ?: return
        fun field(name: String) = cachedInfo.getDeclaredField(name).apply { isAccessible = true }.get(old)
        @Suppress("UNCHECKED_CAST")
        val rest = (field("mAllCachedTasks") as List<android.app.TaskInfo>?).orEmpty().filter { it.taskId != task.taskId }
        val ctor = cachedInfo.getDeclaredConstructor(List::class.java, android.content.Context::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val info = ctor.newInstance(listOf(task) + rest, field("mContext"), field("mDisplayId"), field("mActiveDeskId"))
        gc.getMethod("updateRunningTask", cachedInfo).invoke(gesture, info)
    }

    /**
     * A swipe during a launch from recents takes the app. The launch plays inside the previous
     * gesture's recents animation, so the new gesture's consumer was the launcher's (live tile, the
     * previous gesture "still animating to launcher") and the swipe was dropped until the launch
     * finished (≈500 ms with the spring): swiping up right after tapping a card never reached recents.
     * Here the launch is ended at the new gesture's down (its end finishes the old recents animation to
     * the app) and the consumer is chosen as if it were over: `OtherActivityInputConsumer`, whose
     * `startRecentsAnimation` waits for the old animation's finish before starting its own.
     */
    private fun hookRecentsLaunchCut(ctx: HookContext) {
        val utils = ctx.findClass("com.android.quickstep.InputConsumerUtils")
        val newConsumer = utils.declaredMethods.single { it.name == "newConsumer" && it.parameterCount == 17 }
        val liveTile = ctx.findClass("com.android.quickstep.BaseContainerInterface").getDeclaredMethod("isInLiveTileMode")
        val toLauncher = ctx.findClass("com.android.quickstep.GestureState").getDeclaredMethod("isRunningAnimationToLauncher")
        val main = android.os.Looper.getMainLooper()
        ctx.module.hook(newConsumer).intercept { chain ->
            val set = recentsLaunch?.get()
            val down = chain.args.firstOrNull { it is android.view.MotionEvent } as android.view.MotionEvent?
            if (down?.actionMasked != android.view.MotionEvent.ACTION_DOWN || android.os.Looper.myLooper() != main) return@intercept chain.proceed()
            if (set == null || !set.isRunning) {
                // Row 4 of the overlap table (SwipeOverlap): right after a finish back to the app,
                // the gesture is the app's, taken the way a cut launch's is.
                if (!SwipeOverlap.take(chain.args[5], android.os.SystemClock.uptimeNanos())) {
                    choosingConsumer = true
                    return@intercept try { chain.proceed() } finally { choosingConsumer = false }
                }
                cutUntil = android.os.SystemClock.uptimeMillis() + 1000
                cuttingLaunch = true
                return@intercept try {
                    chain.proceed()
                } finally {
                    cuttingLaunch = false
                }
            }
            val left = set.totalDuration - set.currentPlayTime
            recentsLaunch = null
            set.end()
            restNow(ctx)
            cutUntil = android.os.SystemClock.uptimeMillis() + 1000
            // WM puts the task on top only once the finish commits (≈25 ms on): until then the
            // gesture's running task is home, read as "launcher resumed through a shell transition".
            launchedTask?.let { task -> runCatching { runOnTop(chain.args[5]!!, task) }.onFailure { ctx.logError("Recents launch cut: running task kept", it) } }
            ctx.log("Swipe during a launch from recents: launch ended ${left}ms early, the gesture takes the app")
            LauncherTrace.log { "recents launch cut left=$left" }
            cuttingLaunch = true
            try {
                chain.proceed()
            } finally {
                cuttingLaunch = false
            }
        }
        val resumed = ctx.findClass("com.android.quickstep.BaseActivityInterface").getDeclaredMethod("isResumed")
        for (m in listOf(liveTile, toLauncher, resumed)) {
            ctx.module.hook(m).intercept { chain ->
                when {
                    cuttingLaunch -> false
                    // SwipeLink.finishOwed: the launcher's consumer, as while a gesture animates to it.
                    m === toLauncher && choosingConsumer && DirectorShadow.swipe.finishOwed(android.os.SystemClock.uptimeNanos()) -> {
                        LauncherTrace.log { "consumer: the recents animation is about to be finished, the launcher takes the gesture" }
                        true
                    }
                    else -> chain.proceed()
                }
            }
        }
        // A swipe up in overview released home, its recents animation still to be finished.
        val toHome = ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.NavBarToHomeTouchController")
        val homeLauncher = toHome.getDeclaredField("mLauncher").apply { isAccessible = true }
        val recentsPanel = ctx.findClass("com.android.launcher3.Launcher").getMethod("getOverviewPanel")
        val toHomeController = ctx.findClass("com.android.quickstep.views.RecentsView").getMethod("getRecentsAnimationController")
        val goingHome = ctx.findClass("com.android.quickstep.views.RecentsView").declaredMethods
            .filter { it.name == "switchToScreenshot" && it.parameterCount == 2 }
        var draggingEnd = false
        ctx.module.hook(toHome.declaredMethods.single { it.name == "onDragEnd" && it.parameterCount == 1 }).intercept { chain ->
            draggingEnd = runCatching {
                toHomeController.invoke(recentsPanel.invoke(homeLauncher.get(chain.thisObject))) != null
            }.onFailure { ctx.logError("Overview to home: recents animation unknown", it) }.getOrDefault(false)
            try { chain.proceed() } finally { draggingEnd = false }
        }
        // A masked task (camera, finance, app lock) settled in overview: the same, right away.
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val masked = handler.getDeclaredMethod("isNeedFinishLiveTileWindow").apply { isAccessible = true }
        ctx.hookMethod(handler, "finishCurrentTransitionToRecents") { chain ->
            runCatching {
                if (masked.invoke(chain.thisObject) == true) {
                    LauncherTrace.log { "masked task settled in overview, its recents animation about to be finished" }
                    DirectorShadow.swipe.oweFinish(android.os.SystemClock.uptimeNanos())
                }
            }.onFailure { ctx.logError("Recents: a masked task's owed finish unknown", it) }
            chain.proceed()
        }
        // Only the release that goes home asks for the screenshot.
        goingHome.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                if (draggingEnd) DirectorShadow.swipe.oweFinish(android.os.SystemClock.uptimeNanos())
                chain.proceed()
            }
        }
        cachedInfo = ctx.findClass("com.android.quickstep.TopTaskTracker\$CachedTaskInfo")
        // AnonymousClass9's rest state after WM's finish (the posting lambda and the posted one).
        val lateRest = ctx.findClass("com.android.quickstep.TaskViewUtils\$9").declaredMethods.filter {
            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.parameterCount == 5 &&
                it.parameterTypes[0].name == "com.android.quickstep.views.RecentsView" && it.parameterTypes[4].isArray
        }
        if (lateRest.isEmpty()) throw NoSuchMethodException("TaskViewUtils\$9 rest state")
        lateRest.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                if (android.os.SystemClock.uptimeMillis() < skipRestUntil) {
                    skipRestUntil = 0
                    ctx.log("Recents launch cut: late rest state skipped")
                    null
                } else chain.proceed()
            }
        }
        // The cut launch's recents animation stays set until WM finishes it, and the new gesture
        // would continue it (lost a few ms later) and take its touch slop as passed (its gesture
        // never "started": no home peek, no blur): while the consumer is built and starts tracking,
        // a finishing animation counts as not running, so the gesture starts its own, which
        // TaskAnimationManager.startRecentsAnimation chains after the old one's finish.
        val tam = ctx.findClass("com.android.quickstep.TaskAnimationManager")
        tamController = tam.getDeclaredField("mController").apply { isAccessible = true }
        val finishRequested = ctx.findClass("com.android.quickstep.RecentsAnimationController")
            .getDeclaredField("mFinishRequested").apply { isAccessible = true }
        val consumer = ctx.findClass("com.android.quickstep.inputconsumers.OtherActivityInputConsumer")
        val tracking = consumer.declaredMethods.single { it.name == "startTouchTrackingForWindowAnimation" }
        ctx.module.hook(tracking).intercept { chain ->
            if (android.os.SystemClock.uptimeMillis() > cutUntil) return@intercept chain.proceed()
            trackingStart = true
            try { chain.proceed() } finally { trackingStart = false }
        }
        ctx.module.hook(tam.getDeclaredMethod("isRecentsAnimationRunning")).intercept { chain ->
            val controller = if ((trackingStart || cuttingLaunch) && !startingRecents) tamController.get(chain.thisObject) else null
            if (controller != null && finishRequested.getBoolean(controller)) false else chain.proceed()
        }
        val start = tam.declaredMethods.single { it.name == "startRecentsAnimation" && it.parameterCount == 3 }
        ctx.module.hook(start).intercept { chain ->
            if (!trackingStart) return@intercept chain.proceed()
            ctx.log("Recents launch cut: the gesture starts its own recents animation")
            cutUntil = 0
            startingRecents = true
            try { chain.proceed() } finally { startingRecents = false }
        }
        // The getters are small enough for dexopt to inline into their callers.
        utils.declaredMethods.forEach { ctx.deoptimize(it) }
        consumer.declaredConstructors.forEach { ctx.deoptimize(it) }
        ctx.deoptimize(tracking)
    }

    /**
     * Recents reflow after a dismiss (M6, plan §5.6): each card's spring gets the system spring
     * ([IOS_SYSTEM], critically damped) as its force, and goes straight to the chain's final
     * translation from its leader's first frame instead of chasing the leader (chasing compounded
     * the curves into a soft start). Nothing's own springs keep running, so `SpringSet` sees each
     * end once and relays out when they are all done; no per-frame hook on androidx is needed.
     */
    private fun hookRecentsReflow(ctx: HookContext) {
        val utils = ctx.findClass("com.android.quickstep.views.RecentsDismissUtils")
        val spring = ctx.findClass("androidx.dynamicanimation.animation.SpringAnimation")
        val dynamic = spring.superclass
        val listenerType = ctx.findClass("androidx.dynamicanimation.animation.DynamicAnimation\$OnAnimationUpdateListener")
        val animateTo = spring.getMethod("animateToFinalPosition", Float::class.javaPrimitiveType)
        val forceClass = ctx.findClass("androidx.dynamicanimation.animation.SpringForce")
        val setStiffness = forceClass.getMethod("setStiffness", Float::class.javaPrimitiveType)
        val setDamping = forceClass.getMethod("setDampingRatio", Float::class.javaPrimitiveType)
        val omega = 2.0 * Math.PI / IOS_SYSTEM.response
        val stiffness = (omega * omega).toFloat()
        // createExpressiveGridReflowSpringForce(finalPosition): the reflow chain's and the grid end's.
        val force = utils.declaredMethods.single { it.name == "createExpressiveGridReflowSpringForce" && it.parameterCount == 1 && !it.isBridge }
        ctx.module.hook(force).intercept { chain ->
            val f = chain.proceed() ?: return@intercept null
            runCatching {
                setStiffness.invoke(f, stiffness)
                setDamping.invoke(f, IOS_SYSTEM.damping.toFloat())
                LauncherTrace.write("reflow force ${chain.getArg(0)} stiffness $stiffness")
            }.onFailure { ctx.logError("Recents reflow keeps Nothing's spring", it) }
            f
        }
        runCatching { ctx.deoptimize(force) }
        // buildDismissReflowSpringAnimationChain(tasks, translation, driver, springSet, sliding)
        val chainBuilder = utils.declaredMethods.single {
            it.name == "buildDismissReflowSpringAnimationChain" && it.parameterCount == 5
        }
        ctx.module.hook(chainBuilder).intercept { chain ->
            buildingReflow = chain.getArg(1) as Float
            try {
                chain.proceed()
            } finally {
                buildingReflow = null
            }
        }
        // While the chain is built, a leader's "follower.animateToFinalPosition(my value)" listener
        // (a lambda holding only the follower) becomes a one-shot start toward the final translation.
        val add = dynamic.getMethod("addUpdateListener", listenerType)
        ctx.module.hook(add).intercept { chain ->
            val final = buildingReflow ?: return@intercept chain.proceed()
            val listener = chain.getArg(0) ?: return@intercept chain.proceed()
            val fields = listener.javaClass.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            val follower = fields.singleOrNull()?.takeIf { spring.isAssignableFrom(it.type) }
                ?.apply { isAccessible = true }?.get(listener)
            if (follower == null || follower === chain.thisObject) return@intercept chain.proceed()
            var started = false
            val once = java.lang.reflect.Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType)) { proxy, m, a ->
                when (m.name) {
                    "onAnimationUpdate" -> {
                        if (!started) {
                            started = true
                            LauncherTrace.write("reflow card started toward $final")
                            runCatching { animateTo.invoke(follower, final) }.onFailure { ctx.logError("Recents reflow card not started", it) }
                        }
                        null
                    }
                    "equals" -> proxy === a?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "NothingKit reflow start"
                    else -> null
                }
            }
            val args = chain.args.toTypedArray()
            args[0] = once
            chain.proceed(args)
        }
    }

    /**
     * A touch that comes while a dismissed card's springs still run ends them at once. Stock only
     * stiffens them, so the card's removal and the new layout came a few frames into the new touch:
     * the swipe that meant to dismiss the next card lost it and its release counted as a click,
     * launching an app (stock for a second swipe 220–300 ms after the first; with the softer reflow
     * springs 300–400 ms, the pace cards are cleared at). Ended here, the list is laid out before
     * the touch looks for its card. Only a dismissal: a card settling back must land on its spring.
     */
    private fun hookDismissEndsAtTouch(ctx: HookContext) {
        val controller = ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.TaskViewDismissTouchController")
        val springs = controller.getDeclaredField("springAnimation").apply { isAccessible = true }
        val dismissing = controller.getDeclaredField("isDismissing").apply { isAccessible = true }
        val end = springs.type.getMethod("end")
        ctx.module.hook(controller.getMethod("onControllerInterceptTouchEvent", android.view.MotionEvent::class.java)).intercept { chain ->
            val event = chain.getArg(0) as android.view.MotionEvent
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                runCatching {
                    val set = springs.get(chain.thisObject)
                    if (set != null && dismissing.getBoolean(chain.thisObject)) end.invoke(set)
                }.onFailure { ctx.logError("Recents: dismissal not ended at the touch", it) }
            }
            chain.proceed()
        }
    }

    private fun hookHomeToOverview(ctx: HookContext) {
        // Nothing reshapes the middle card's and its neighbour's slide (offset → translation) with
        // a PathInterpolator(0.05, 0.7, 0.1, 1) while opening recents from home, so most of the
        // slide is over in a few frames; AOSP's translation is linear in the offset.
        runCatching {
            ctx.module.hook(ctx.dex(DexQueries.CARD_SLIDE).method("shape")).intercept { chain -> chain.getArg(0) }
        }.onFailure { ctx.logError("Card slide shaper hook failed; recents cards keep Nothing's slide", it) }
        val state = ctx.findClass("com.android.launcher3.LauncherState")
        val overview = state.getField("OVERVIEW").get(null)
        val from = listOf("NORMAL", "HINT_STATE", "HINT_STATE_TWO_BUTTON").mapNotNull { name ->
            runCatching { state.getField(name).get(null) }.getOrNull()
        }
        val config = ctx.findClass("com.android.launcher3.states.StateAnimationConfig")
        val durationField = config.getField("duration")
        val interpolators = config.getDeclaredField("mInterpolators").apply { isAccessible = true }
        val factory = ctx.findClass("com.android.quickstep.util.RecentsAtomicAnimationFactory")
        val prepare = factory.declaredMethods.single { it.name == "prepareForAtomicAnimation" && it.parameterCount == 3 && !it.isBridge }
        ctx.module.hook(prepare).intercept { chain ->
            val result = chain.proceed()
            val fromState = chain.getArg(0)
            if (chain.getArg(1) === overview && from.any { it === fromState }) {
                val cfg = chain.getArg(2)
                val c = if (springs()) SpringCurve(IOS_SYSTEM) else null
                durationField.setLong(cfg, c?.durationMs ?: DURATION_MS)
                val curve: Interpolator = c ?: EaseOutExpo
                @Suppress("UNCHECKED_CAST")
                val array = interpolators.get(cfg) as Array<Interpolator?>
                // Nothing's curves here are mostly OvershootInterpolator(1.2), itself front-loaded:
                // feeding it easeOutExpo time compounds into a ~100ms snap, so properties get the
                // plain curve instead. Instant ones stay: the overview shows at once (with tasks) so
                // the cards are seen sliding in (adjacent page offset 1 → 0).
                for (i in array.indices) {
                    val orig = array[i]
                    if (orig == null || orig.getInterpolation(0.01f) < 0.99f) array[i] = curve
                }
                // The icons' fade (workspace 3, hotseat 16): on the front-loaded curve they were
                // gone in ≈150ms; a smoothstep over HOME_FADE_OUT_MS of the transition instead,
                // as the director's switcher fade.
                val total = durationField.getLong(cfg).coerceAtLeast(1L).toFloat()
                val fade = Interpolator { x ->
                    val p = (x * total / HOME_FADE_OUT_MS).coerceIn(0f, 1f)
                    p * p * (3f - 2f * p)
                }
                for (i in intArrayOf(3, 16)) if (i < array.size) array[i] = fade
            }
            result
        }
    }
}
