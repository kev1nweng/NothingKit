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

    /** The core hides the icons for a quick switch ([Home.quickSwitching]). */
    fun quickSwitching(): Boolean = on && ::home.isInitialized && home.quickSwitching()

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
        runCatching { CardsPose.release() }
        runCatching { CardsContinuity.release() }
        runCatching { RecentsFade.release() }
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
        runCatching { CardsPose.install(ctx) }.onFailure { ctx.logError("Recents cards keep the host's pose (no rise, no smoothing)", it) }
        runCatching { CardsContinuity.install(ctx) }.onFailure { ctx.logError("Recents cards drawn where the host puts them (no continuity)", it) }
        runCatching { ThumbnailHold.install(ctx) }.onFailure { ctx.logError("Recents thumbnails clear as the host binds them", it) }
        runCatching { HomeFinishFrame.install(ctx) { liveTileMethod?.invoke(it, false) } }.onFailure { ctx.logError("Recents: a cut way home can blink its card", it) }
        runCatching { RecentsFade.install(ctx) }.onFailure { ctx.logError("Recents hidden as the host sets it", it) }
        runCatching { RecentsScrollHold.install(ctx) }.onFailure { ctx.logError("Gesture window placed from a stale page layout", it) }
        runCatching { HomeQuickSwitchFade.install(ctx) }.onFailure { ctx.logError("Quick switch from home keeps the host's fade", it) }
        runCatching { SwipeRubberBand.install(ctx) }.onFailure { ctx.logError("Swipe past overview keeps AOSP's resistance", it) }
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
                if (!below && HomeFinishFrame.holdsBlur(chain.thisObject)) null else chain.proceed()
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

    private var blurShown = Float.NaN
    private var blurShownNanos = 0L

    /**
     * The radius drawn: while a window flies ([FluidWindowHook]) it follows the window's own
     * spring (how far the window covers the home screen, the dim's curves) instead of the
     * channel's timed curve, so blur, dim and window move as one and a flight turned around or
     * sped up takes the blur with it. A short lag ([BLUR_BIND_TAU]) joins the two at a flight's
     * start and end.
     */
    private fun boundBlur(channel: Float, now: Long): Float {
        val last = blurShown
        // A close only uncovers the home screen: its curve starts at the full radius, and under
        // an app the radius may rest short of it (81–87 px seen), so it rose for ≈45 ms first.
        val goal = (HomeDim.flightCover() ?: channel).let {
            if (HomeDim.flightClosing() && !last.isNaN() && blurValid && it > last) last else it
        }
        // At most a frame: not called while a drag holds the blur, the first frame of a flight
        // otherwise took the whole lag at once (90 → 49 px at a close's release).
        val dt = ((now - blurShownNanos) / 1e9).coerceIn(0.0, 1.0 / 60)
        blurShownNanos = now
        val shown = if (last.isNaN() || !blurValid) goal else (goal + (last - goal) * kotlin.math.exp(-dt / BLUR_BIND_TAU)).toFloat()
        blurShown = if (kotlin.math.abs(shown - goal) < 0.002f) goal else shown
        return blurShown
    }

    private const val BLUR_BIND_TAU = 0.03

    /** The radius returned last: what the launcher applies. */
    private var blurOut = Float.NaN

    /**
     * `mapDepthToBlur`'s result: ours while the director owns the radius; [host] is the host's truth.
     * A host radius moving more than [BLUR_JUMP] at once while the home screen shows (a state the
     * host snapped: overview → home cut back to overview, a gesture finishing a state animation; a
     * swipe up from home entering the hint state's mapping while the blur still fades) is claimed
     * from what is drawn and followed ([Home.claimBlur]). Not in the drawer, a folder or arranging
     * (their own blur), nor while the director owns it (an app raised over home is cleared at once
     * by [LauncherBlurGate], outside this mapping).
     */
    fun blurFor(host: Float): Float {
        hostBlur = host
        val d = home.director.demand
        if (on && !home.ownsBlur && !blurOut.isNaN() && kotlin.math.abs(host - blurOut) > BLUR_JUMP && d != HomeDemand.HOLD && !LauncherBlurGate.hostState &&
            !HomeQuickSwitchFade.scrubbing
        ) {
            val from = blurOut
            home.claimBlur(from.toDouble())
            appliedBlur = from
            blurValid = true
            blurShown = from
            blurShownNanos = System.nanoTime()
            LauncherTrace.write("M blur claimed ${"%.2f".format(from)} → ${"%.2f".format(host)} d=$d")
            wake()
            return from
        }
        // Taken in an event, before its first frame: still the host's (ours starts from it).
        val out = if (on && home.ownsBlur && blurValid) appliedBlur else host
        blurOut = out
        return out
    }

    private const val BLUR_JUMP = 0.07f

    /** HomeAlpha while ours, null while the host's. */
    fun alpha(): Float? = if (on && home.ownsAlpha) alpha else null

    /** The tip's fly progress. */
    fun tip(): Float = tip

    /** Whether the blur is to be on the one layer (M3: the director's mode), null while off. */
    fun holdsOneLayer(): Boolean? = if (on) home.mode == BlurMode.LAYERED && !HomeLayer.on else null

    /** The cards' visible share (alpha × slide), for [HomeLayer]. */
    fun cardsShown(): Float = cardsVisible()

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

    private var layerWant = false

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
        input.iconsOnLayer = HomeLayer.on && HomeLayer.showing()
        workspace?.let { v ->
            input.hostScale = (HomeScalePresenter.state(v) ?: v.scaleX).toDouble()
            input.scaleShown = HomeScalePresenter.shown(v).toDouble()
        }
        val modeBefore = home.mode
        val t = home.frame(now, interval, input)
        lastReal = now
        lastMotion = t
        driveScale(t)
        alpha = home.alpha.value(t).toFloat()
        if (home.ownsBlur) {
            val b = boundBlur(home.blurRadius.value(t).toFloat(), now)
            if (b != appliedBlur || !blurValid) {
                appliedBlur = b
                blurValid = true
                LauncherBlurGate.reapply()
            }
        } else {
            // Handed back: the host's radius is applied now. It re-applies only when its depth
            // moves, and a close's depth had settled: our last radius (1 px) stayed at rest.
            val handedBack = blurValid
            blurValid = false
            if (handedBack || LauncherBlurGate.timedClear) LauncherBlurGate.reapply()
        }
        tip = home.tip.value(t).toFloat()
        val sw = root?.width?.toFloat() ?: 0f
        val dimBusy = sw > 0f && HomeDim.frame(now, home.director.demand, sw, sw * ICON_FRACTION)
        CardsRise.apply(recents, home.rise.value(t).toFloat())
        // Level, not edge: the gate also opens on events between frames, and a frame that only
        // saw it open never replayed what it held (the neighbouring cards stayed off screen, or
        // recents never attached: a lone card in a gesture's pose).
        if (home.cardsMayEnter) {
            releaseAttach()
            releaseLiveTile()
        }
        // The swipe is over with a call still held: the host decides from its own end state now
        // (dropped, RecentsView kept whatever attach state the pause had left).
        if (home.director.gesture == Gesture.NONE) releaseAttach()
        WindowModeTip.drive(tip, tipWanted)
        // The one layer follows the mode in the window's pre-draw.
        root?.invalidate()
        if (home.mode != modeBefore) LauncherTrace.write("M mode ${home.mode} want=${home.wantMode} blur=${"%.2f".format(input.blur)} forced=${home.forcedModes}")
        log()
        val d = home.director.demand
        // A mode waiting for its moment, or a layer kept until the blur is gone (home, overview…).
        val modeWaits = home.mode != home.wantMode || home.mode == BlurMode.LAYERED &&
            (d == HomeDemand.HOME || d == HomeDemand.OVERVIEW || d == HomeDemand.PASS_THROUGH)
        runCatching { DragFollow.frame(now) }
        if (HomeLayer.on) {
            val away = d != HomeDemand.HOME && d != HomeDemand.PASS_THROUGH && d != HomeDemand.HOLD
            // As drawn: the view carries the scale's target between frames (HomeScalePresenter).
            val moved = LauncherBlurGate.blurFraction() > 0.025f || (home.ownsBlur && appliedBlur > 0.025f) ||
                listOfNotNull(workspace, hotseat).any { HomeScalePresenter.shown(it) != 1f || (HomeScalePresenter.state(it) ?: 1f) != 1f }
            // The drawer, a folder, arranging: Nothing hides or fades the icons through the
            // workspace's own alpha, which the layer does not draw. Back to the window at once.
            val host = LauncherBlurGate.hostState
            val want = !host && (away || moved || (d == HomeDemand.HOLD && HomeLayer.showing()))
            if (want != layerWant) {
                layerWant = want
                LauncherTrace.write("H want=$want d=$d blur=${"%.3f".format(LauncherBlurGate.blurFraction())}/${"%.2f".format(appliedBlur)} own=${home.ownsBlur} " +
                    listOfNotNull(workspace, hotseat).joinToString { "${"%.4f".format(HomeScalePresenter.shown(it))}/${HomeScalePresenter.state(it)}" })
            }
            HomeLayer.tick(root, workspace, hotseat, want, urgent = host)
        }
        // The layer is handed back at rest only from a frame: kept while the host settles home.
        val layerSettling = HomeLayer.showing() && (d == HomeDemand.HOME || d == HomeDemand.PASS_THROUGH)
        val active = DragFollow.busy || HomeLayer.busy() || layerSettling || dimBusy || modeWaits || home.blurBusy || home.scaleBusy || home.ownsScale != scaleHeld || home.ownsAlpha || home.riseBusy || tip > 0f || tipWanted || heldAttach != null || heldLiveTile != null ||
            home.director.gesture != Gesture.NONE ||
            // An open record is ended by its events or, failing them, by the core's watchdog (5 s),
            // which only fires from a frame: idle, a record no event names kept the home screen
            // Away (blurred and dimmed at rest) until the next gesture.
            home.director.recordCount > 0 || LauncherBlurGate.timedClear
        if (!active) runCatching { StatusBarCover.rest() }
        if (active) wake() else LauncherTrace.write("M idle after $frames frames layer=${HomeLayer.showing()} want=$layerWant d=${home.director.demand} blur=${LauncherBlurGate.blurFraction()} scale=${workspace?.let { HomeScalePresenter.shown(it) }}/${hotseat?.let { HomeScalePresenter.shown(it) }}")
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
        if (!LauncherTrace.on) return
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
