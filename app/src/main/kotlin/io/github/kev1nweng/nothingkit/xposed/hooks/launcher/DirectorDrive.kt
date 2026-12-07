package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Looper
import android.view.Choreographer
import android.view.View
import io.github.kev1nweng.nothingkit.director.BlurMode
import io.github.kev1nweng.nothingkit.director.Content
import io.github.kev1nweng.nothingkit.director.HomeDemand
import io.github.kev1nweng.nothingkit.director.FrameInput
import io.github.kev1nweng.nothingkit.director.Gesture
import io.github.kev1nweng.nothingkit.director.Home
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * M2–M4 of the transition director (docs/launcher-director.md §11; trace flag `m`, implies `s`;
 * M3 the blur, M4 HomeScale through [HomeScalePresenter.drive]):
 * [DirectorShadow]'s events drive a [Home], whose HomeAlpha, Tip and card-entry gate replace
 * the decisions of [HomePeek] and [WindowModeTip]. Their sinks stay (HomePeek's pre-draw write
 * with its un-hiding, the tip's fly transform), as do the zoom and blur they also handle, which
 * later steps take over.
 *
 * FrameDriver: one `CALLBACK_INSETS_ANIMATION` callback a frame while anything is ours (after the
 * frame's animators, before pre-draw: M0 #1–2), which reads the frame's inputs, steps [Home] and
 * invalidates the root so the sinks write this frame. HomeAlpha's host truth is read back there:
 * a workspace alpha other than the one written last is the host's (§6.2–6.3).
 *
 * Card gate (§5.5): `AbsSwipeUpHandler.maybeUpdateRecentsAttachedState(boolean, boolean, boolean)`
 * (every caller of the adjacent cards' attach goes through it) is skipped while the cards may
 * not enter and are not attached; once they may, it is called again, since a paused finger
 * sends no more moves. The live tile's move under the blur (`BlurUtils.setDrawLiveTileBelowRecents(true)`,
 * an override of the blur's base surface that takes it from the one layer) is held the same way;
 * a `false` call drops a held one. Main thread.
 */
internal object DirectorDrive {
    @Volatile var on = false
        private set

    private lateinit var ctx: HookContext
    private lateinit var home: Home
    private val input = FrameInput()

    /** The host's workspace alpha: its last write, read back before ours. */
    private var hostAlpha = 1f
    private var written = Float.NaN

    private var alpha = 1f
    private var tip = 0f
    @Volatile var tipWanted = false

    /** The swipe whose attach was held back, to replay once the cards may enter. */
    private var heldAttach: Any? = null
    private var heldArgs: Array<Any?> = emptyArray()
    private var attachMethod: java.lang.reflect.Method? = null

    /** The `BlurUtils` whose live tile was to go under the blur, held until the cards may enter. */
    private var heldLiveTile: Any? = null
    private var liveTileMethod: java.lang.reflect.Method? = null

    private var posted = false
    private var root: View? = null
    private var workspace: View? = null
    private var hotseat: View? = null

    /** The presenter is driven by HomeScale (M4); released when the core hands it back. */
    private var scaleHeld = false

    /** The last frame's real time and its motion time, for predictions in real time. */
    private var lastReal = 0L
    private var lastMotion = 0L
    private var recents: View? = null
    private var adjacentOffset: android.util.Property<Any, Float>? = null

    private var last = ""
    private var frames = 0

    private val postCallback by lazy {
        Choreographer::class.java.getDeclaredMethod(
            "postCallback", Int::class.javaPrimitiveType, Runnable::class.java, Any::class.java,
        ).apply { isAccessible = true }
    }
    private val frameInterval by lazy {
        runCatching { Choreographer::class.java.getDeclaredMethod("getFrameIntervalNanos").apply { isAccessible = true } }.getOrNull()
    }

    private val frameTime by lazy {
        runCatching { Choreographer::class.java.getDeclaredMethod("getFrameTimeNanos").apply { isAccessible = true } }.getOrNull()
    }

    private val callback = Runnable {
        posted = false
        runCatching { frame() }.onFailure { LauncherHealth.violation("frame", it) }
    }

    fun isOn(): Boolean = on

    /**
     * §8.3: every channel back to the host at once (held calls replayed, our writes undone), the
     * drive off for the rest of the process. Never throws.
     */
    fun degrade(reason: String) {
        if (!on) return
        on = false
        LauncherTrace.write("M degraded: $reason")
        runCatching { releaseScale() }
        runCatching { releaseAttach() }
        runCatching { releaseLiveTile() }
        runCatching { CardsRise.apply(recents, 0f) }
        runCatching { WindowModeTip.drive(0f, false) }
        runCatching { HomeDim.clear() }
        runCatching { LauncherBlurGate.reapply() }
        runCatching { root?.invalidate() }
    }

    /** Forced hand-overs so far (§8.3's health page). */
    fun healthLine(): String = if (!::home.isInitialized) "drive: not installed" else
        "forced: switches ${home.forcedSwitches} · alpha ${home.forcedHandbacks} · modes ${home.forcedModes} · blur ${home.forcedBlurHandbacks} · scale ${home.forcedScaleHandbacks}"


    fun install(ctx: HookContext, home: Home) {
        this.ctx = ctx
        this.home = home
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val m = handler.declaredMethods.first {
            it.name == "maybeUpdateRecentsAttachedState" && it.parameterCount == 3
        }
        attachMethod = m.apply { isAccessible = true }
        ctx.module.hook(m).intercept { chain ->
            if (on && !home.cardsMayEnter && !DirectorShadow.recentsAttached) {
                if (heldAttach == null) LauncherTrace.write("M attach held")
                heldAttach = chain.thisObject
                heldArgs = chain.args.toTypedArray()
                null
            } else {
                chain.proceed()
            }
        }
        runCatching { ctx.deoptimize(m) }
        runCatching { gateLiveTile(ctx) }.onFailure { ctx.logError("TRACE M live tile gate", it) }
        runCatching { guardRawScale(ctx) }.onFailure { ctx.logError("TRACE M raw scale guard", it) }
        runCatching { CardsRise.install(ctx) }.onFailure { ctx.logError("Recents cards don't rise", it) }
        runCatching { OverviewResistRelease.install(ctx) }.onFailure { ctx.logError("Recents release keeps the host's curve", it) }
        @Suppress("UNCHECKED_CAST")
        adjacentOffset = runCatching {
            ctx.findClass("com.android.quickstep.views.RecentsView").getField("ADJACENT_PAGE_HORIZONTAL_OFFSET").get(null) as android.util.Property<Any, Float>
        }.getOrNull()
        on = true
        LauncherTrace.write("M on")
    }

    private fun gateLiveTile(ctx: HookContext) {
        val blur = ctx.findClass("com.android.quickstep.views.BlurUtils")
        val m = blur.getDeclaredMethod("setDrawLiveTileBelowRecents", Boolean::class.javaPrimitiveType)
        liveTileMethod = m.apply { isAccessible = true }
        ctx.module.hook(m).intercept { chain ->
            val below = chain.getArg(0) as Boolean
            val gated = on && !home.cardsMayEnter
            LauncherTrace.write("M liveTile $below gated=$gated content=${home.content} layered=${LauncherBlurGate.oneLayerActive()}")
            if (below && gated) {
                heldLiveTile = chain.thisObject
                null
            } else {
                if (!below) heldLiveTile = null
                chain.proceed()
            }
        }
        runCatching { ctx.deoptimize(m) }
        // Its callers: small enough for dexopt to inline it there.
        val recents = ctx.findClass("com.android.quickstep.views.RecentsView")
        recents.declaredMethods.filter { it.name == "onGestureAnimationEnd" || it.name == "onTaskLaunchAnimationEnd" }
            .forEach { runCatching { ctx.deoptimize(it) } }
    }

    /**
     * Writers that set the home screen's scale raw, past `MultiScalePropertyFactory` (audit 11
     * §4): predictive back's `setLauncherScale` (0.9 behind the app, 1 on cancel) is skipped while
     * HomeScale is ours; the overview → home preset (0.92 while hidden) is overwritten by the
     * driven value before anything draws.
     */
    private fun guardRawScale(ctx: HookContext) {
        val back = ctx.findClass("com.android.quickstep.LauncherBackAnimationController")
        val m = back.getDeclaredMethod("setLauncherScale", Float::class.javaPrimitiveType)
        ctx.module.hook(m).intercept { chain ->
            if (on && scaleHeld) {
                LauncherTrace.write("M raw scale ${chain.getArg(0)} skipped")
                null
            } else {
                chain.proceed()
            }
        }
        // Private and small: its callers may have it inlined.
        back.declaredMethods.filter { it.name == "resetScrim" || it.name == "onCancelFinished" }
            .forEach { runCatching { ctx.deoptimize(it) } }
    }

    /** Takes [launcher]'s home screen and window for frames outside swipes. */
    private fun adopt(launcher: Any?) {
        val activity = launcher as? android.app.Activity ?: return
        if (root == null) root = activity.window?.decorView
        if (workspace == null) workspace = runCatching { launcher.javaClass.getMethod("getWorkspace").invoke(launcher) as View? }.getOrNull()
        if (hotseat == null) hotseat = runCatching { launcher.javaClass.getMethod("getHotseat").invoke(launcher) as View? }.getOrNull()
        if (recents == null) recents = runCatching { launcher.javaClass.getMethod("getOverviewPanel").invoke(launcher) as View? }.getOrNull()
    }

    /** A swipe from an app began over [launcher] with this [workspace]. */
    fun begin(launcher: Any?, workspace: View?) {
        if (!on) return
        if (this.workspace !== workspace) {
            releaseScale()
            hotseat = null
        }
        this.workspace = workspace
        if (hotseat == null) hotseat = runCatching { launcher!!.javaClass.getMethod("getHotseat").invoke(launcher) as View? }.getOrNull()
        val activity = launcher as? android.app.Activity
        root = activity?.window?.decorView
        recents = runCatching {
            launcher!!.javaClass.getMethod("getOverviewPanel").invoke(launcher) as View?
        }.getOrNull()
        written = Float.NaN
        hostAlpha = workspace?.alpha ?: 1f
        heldAttach = null
        heldLiveTile = null
    }

    /** Something changed in the regions: frames run until nothing is ours. */
    fun wake() {
        if (!on || posted) return
        if (Looper.myLooper() != Looper.getMainLooper()) return
        posted = true
        runCatching { postCallback.invoke(Choreographer.getInstance(), CALLBACK_INSETS_ANIMATION, callback, null) }
            .onFailure {
                posted = false
                ctx.logError("TRACE M postCallback", it)
            }
    }

    /** The host's radius from its depth mapping, and ours as last applied (fractions of its maximum). */
    private var hostBlur = 0f
    private var appliedBlur = 0f

    /** [appliedBlur] is this ownership's (set by a frame since it was taken). */
    private var blurValid = false

    /** `mapDepthToBlur`'s result: ours while the director owns the radius; [host] is the host's truth. */
    fun blurFor(host: Float): Float {
        hostBlur = host
        // Taken in an event, before its first frame: still the host's (ours starts from it).
        return if (on && home.ownsBlur && blurValid) appliedBlur else host
    }

    /** HomeAlpha while ours, null while the host's. */
    fun alpha(): Float? = if (on && home.ownsAlpha) alpha else null

    /** The tip's fly progress. */
    fun tip(): Float = tip

    /** Whether the blur is to be on the one layer (M3: the director's mode), null while off. */
    fun holdsOneLayer(): Boolean? = if (on) home.mode == BlurMode.LAYERED else null

    /** HomeScale is ours (the presenter draws the director's value). */
    fun ownsScale(): Boolean = on && scaleHeld

    /** The home screen's drawn scale while HomeScale is ours, else null (`FluidWindowHook.followIcon`). */
    fun iconScale(): Float? = if (ownsScale()) workspace?.let { HomeScalePresenter.shown(it) } else null

    /**
     * M5: the scale a closing window's slot is placed at (`S_ref`, plan §5.1): HomeScale's
     * target, 1 while the demand is home; null while the scale isn't ours.
     */
    fun iconScaleRef(): Float? = when {
        !ownsScale() -> null
        home.director.demand == HomeDemand.HOME -> 1f
        else -> home.scale.target.toFloat()
    }

    /** The scale the home screen's views carry between frames (what the launcher measures), while on. */
    fun homeViewScale(): Float? = if (on) workspace?.scaleX else null

    /** The home screen's drawn scale and its pivot (display center) in its own coordinates, while on. */
    fun homeScaleNow(): Float? = if (on) workspace?.let { HomeScalePresenter.shown(it) } else null

    /**
     * Plan §11's shim for `FluidWindowHook.followIcon` until M5: where the scale will be at
     * [uptimeNanos] while it heads home, closed form from the channel; else null.
     */
    fun iconScaleAt(uptimeNanos: Long): Float? {
        if (!ownsScale() || home.director.demand != HomeDemand.HOME) return null
        val t = lastMotion + (uptimeNanos - lastReal).coerceAtLeast(0L)
        return home.scale.value(t).toFloat()
    }

    /**
     * A swipe released home: the window's landing rect is read from the icons right after, at
     * their rest. The director heads them home from its next frame.
     */
    fun restForLanding() {
        if (!ownsScale()) return
        scaleViews { HomeScalePresenter.rest(it, 1f) }
    }

    private inline fun scaleViews(block: (View) -> Unit) {
        workspace?.let(block)
        hotseat?.let(block)
    }

    private fun driveScale(t: Long) {
        if (home.ownsScale) {
            val value = home.scale.value(t).toFloat()
            val velocity = home.scale.velocity(t).toFloat()
            val rest = home.scale.target.toFloat()
            if (!scaleHeld) LauncherTrace.write("M scale taken at ${"%.3f".format(value)}")
            scaleHeld = true
            scaleViews { v ->
                val (px, py) = displayCenter(v)
                HomeScalePresenter.drive(v, value, velocity, rest, px, py)
            }
        } else if (scaleHeld) {
            val value = home.scale.value(t).toFloat()
            LauncherTrace.write("M scale handed back at ${"%.3f".format(value)} forced=${home.forcedScaleHandbacks}")
            releaseScale(value, home.scale.velocity(t).toFloat())
        }
    }

    private fun releaseScale(value: Float? = null, velocity: Float = 0f) {
        if (!scaleHeld) return
        scaleHeld = false
        scaleViews { HomeScalePresenter.release(it, value, velocity) }
    }

    /** Display center in [view]'s own coordinates (layout positions, before transforms). */
    private fun displayCenter(view: View): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        var v: View? = view
        while (v != null) {
            x += v.left
            y += v.top
            v = v.parent as? View
        }
        val root = view.rootView
        return (root.width / 2f - x) to (root.height / 2f - y)
    }

    /** [HomePeek] wrote [value] to the workspace. */
    fun wrote(value: Float) {
        written = value
    }

    /** Trace flag `!`: a frame throws once (the §8.3 degradation, tested on the phone). */
    private val injectFault by lazy { LauncherTrace.has('!') }
    private var faultInjected = false

    private fun frame() {
        if (injectFault && !faultInjected && frames == 30) {
            faultInjected = true
            throw IllegalStateException("injected fault (trace flag !)")
        }
        val choreographer = Choreographer.getInstance()
        // The frame's vsync time (hidden API), else now: both CLOCK_MONOTONIC, like event times.
        val now = (frameTime?.invoke(choreographer) as? Long) ?: android.os.SystemClock.uptimeNanos()
        val interval = (frameInterval?.invoke(choreographer) as? Long)?.takeIf { it > 0L } ?: 8_333_333L
        // A recreated launcher (theme, configuration): its new views, the old ones let go.
        if (root?.isAttachedToWindow == false) {
            releaseScale()
            root = null
            workspace = null
            hotseat = null
            recents = null
        }
        if (workspace == null || root == null || recents == null) adopt(LauncherBlurGate.launcher())
        workspace?.let { v ->
            // Readback (§6.3): anything other than our last write is the host's (§6.2).
            if (v.alpha != written) hostAlpha = v.alpha
        }
        input.hostAlpha = hostAlpha.toDouble()
        input.cardsVisible = cardsVisible().toDouble()
        input.tipWanted = tipWanted
        input.layered = LauncherBlurGate.oneLayerActive()
        input.layerPossible = LauncherBlurGate.oneLayerPossible()
        input.tipLifts = TipLift.enabled
        input.blur = LauncherBlurGate.blurFraction().toDouble()
        input.hostBlur = hostBlur.toDouble()
        input.iconsLifted = LaunchIconLift.anyLifted()
        workspace?.let { v ->
            input.hostScale = (HomeScalePresenter.state(v) ?: v.scaleX).toDouble()
            input.scaleShown = HomeScalePresenter.shown(v).toDouble()
        }
        val modeBefore = home.mode
        val wasGated = !home.cardsMayEnter
        val t = home.frame(now, interval, input)
        lastReal = now
        lastMotion = t
        driveScale(t)
        alpha = home.alpha.value(t).toFloat()
        if (home.ownsBlur) {
            val b = home.blurRadius.value(t).toFloat()
            if (b != appliedBlur || !blurValid) {
                appliedBlur = b
                blurValid = true
                LauncherBlurGate.reapply()
            }
        } else {
            blurValid = false
        }
        tip = home.tip.value(t).toFloat()
        val sw = root?.width?.toFloat() ?: 0f
        val dimBusy = sw > 0f && HomeDim.frame(now, home.director.demand, sw, sw * ICON_FRACTION)
        CardsRise.apply(recents, home.rise.value(t).toFloat())
        if (wasGated && home.cardsMayEnter) {
            releaseAttach()
            releaseLiveTile()
        }
        // The swipe is over: its handler is not to be called any more.
        if (home.director.gesture == Gesture.NONE) heldAttach = null
        WindowModeTip.drive(tip, tipWanted)
        // The one layer follows the mode in the window's pre-draw.
        root?.invalidate()
        if (home.mode != modeBefore) LauncherTrace.write("M mode ${home.mode} want=${home.wantMode} blur=${"%.2f".format(input.blur)} forced=${home.forcedModes}")
        log()
        val d = home.director.demand
        // A mode waiting for its moment, or a layer kept until the blur is gone (home, overview…).
        val modeWaits = home.mode != home.wantMode || home.mode == BlurMode.LAYERED &&
            (d == HomeDemand.HOME || d == HomeDemand.OVERVIEW || d == HomeDemand.PASS_THROUGH)
        val active = dimBusy || modeWaits || home.blurBusy || home.scaleBusy || home.ownsScale != scaleHeld || home.ownsAlpha || home.riseBusy || tip > 0f || tipWanted || heldAttach != null || heldLiveTile != null ||
            home.director.gesture != Gesture.NONE
        if (active) wake() else LauncherTrace.write("M idle after $frames frames")
        frames = if (active) frames + 1 else 0
    }

    private fun releaseAttach() {
        val swipe = heldAttach ?: return
        heldAttach = null
        LauncherTrace.write("M attach released")
        // The last held call as it was made (the pause's is animated: `(true, true, …)`).
        runCatching { attachMethod?.invoke(swipe, *heldArgs) }.onFailure { ctx.logError("TRACE M attach replay", it) }
    }

    private fun releaseLiveTile() {
        val blur = heldLiveTile ?: return
        heldLiveTile = null
        LauncherTrace.write("M liveTile released")
        runCatching { liveTileMethod?.invoke(blur, true) }.onFailure { ctx.logError("TRACE M live tile replay", it) }
    }

    private fun cardsVisible(): Float {
        val r = recents ?: return 0f
        if (r.visibility != View.VISIBLE) return 0f
        val offset = adjacentOffset?.let { runCatching { it.get(r) }.getOrNull() } ?: 0f
        return r.alpha * (1f - offset.coerceIn(0f, 1f))
    }

    private fun log() {
        val line = "own=${home.ownsAlpha} heading=${home.heading} content=${home.content} gate=${home.cardsMayEnter} " +
            "layered=${input.layered} tipWanted=$tipWanted forced=${home.forcedSwitches}/${home.forcedHandbacks}/${home.forcedModes}/${home.forcedBlurHandbacks}/${home.forcedScaleHandbacks} mode=${home.mode} ownBlur=${home.ownsBlur} ownScale=${home.ownsScale}"
        if (line != last) {
            last = line
            LauncherTrace.write("M = $line a=${"%.2f".format(alpha)} host=${"%.2f".format(hostAlpha)} cards=${"%.2f".format(input.cardsVisible)} tip=${"%.2f".format(tip)} blur=${"%.2f".format(appliedBlur)}/${"%.2f".format(hostBlur)} scale=${"%.3f".format(input.scaleShown)}/${"%.3f".format(input.hostScale)}")
        }
        if (home.content != Content.ICONS || home.ownsAlpha) {
            LauncherTrace.log { "M f a=${"%.3f".format(alpha)} host=${"%.3f".format(hostAlpha)} cards=${"%.2f".format(input.cardsVisible)} tip=${"%.2f".format(tip)}" }
        }
    }

    private const val CALLBACK_INSETS_ANIMATION = 2

    /** A home-screen icon's width over the screen's, for [HomeDim]'s progress of a dragged window. */
    private const val ICON_FRACTION = 0.19f
}
