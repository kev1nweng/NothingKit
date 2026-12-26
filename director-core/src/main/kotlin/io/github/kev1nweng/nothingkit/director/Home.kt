package io.github.kev1nweng.nothingkit.director

/** What the launcher window shows (plan §5.5): never icons and cards at once. */
enum class Content { ICONS, EMPTY, CARDS }

/**
 * Where the blur is (plan §5.5): the host's own (`NATIVE`), over the launcher window's content
 * so icons and wallpaper blur as one (`LAYERED`), or under the window, the wallpaper only
 * (`BEHIND`). On this phone NATIVE and BEHIND are the same place outside the drawer and overview.
 */
enum class BlurMode { NATIVE, LAYERED, BEHIND }

/** What the adapter observed for a frame (plan §2.5): host values the M2 channels depend on. */
class FrameInput {
    /** The home screen's alpha as the host has it (its last write, applied or held back). */
    @JvmField var hostAlpha = 1.0

    /** How visible the recents cards are, 0..1 (`CardsVisible` until the Cards channel). */
    @JvmField var cardsVisible = 0.0

    /** Nothing wants its small-window tip shown (`setTipsViewState`). */
    @JvmField var tipWanted = false

    /** The blur under the gesture is the one layer over the launcher's content (`Layered`). */
    @JvmField var layered = false

    /** The one layer can be on at all (blur enabled, not throttled). Without it no mode waits. */
    @JvmField var layerPossible = true

    /**
     * The tip can be drawn above the one-layer blur (experiment, `TipLift`): it may then enter
     * with the icons' fade-out instead of after the mode switch.
     */
    @JvmField var tipLifts = false

    /** The blur radius as applied (ours while owned), a fraction of its maximum. */
    @JvmField var blur = 0.0

    /**
     * A launch / close icon is drawn in its own layer above the one layer (`LaunchIconLift`): only
     * there is it the genie's masked square; leaving the layer puts it back in the window unmasked.
     */
    @JvmField var iconsLifted = false

    /**
     * The icons are drawn on a layer of their own under the window (`HomeLayer`, shown now): the
     * window's cards and tip are drawn over them, sharp, and the icons dim on the layer. Nothing
     * has to fade out before cards or the tip enter.
     */
    @JvmField var iconsOnLayer = false

    /** The radius the host would apply now (its depth through its mapping), a fraction of its maximum. */
    @JvmField var hostBlur = 0.0

    /** The home screen's scale as the launcher's state has it (`MultiScalePropertyFactory`'s aggregate). */
    @JvmField var hostScale = 1.0

    /** The home screen's scale as drawn now. */
    @JvmField var scaleShown = 1.0

}

/**
 * The M2 channels of plan §2.4a: HomeAlpha, Tip and the card-entry gate, driven by the
 * [Director]'s [HomeDemand] once a frame on one [MotionClock].
 *
 * HomeAlpha is taken (guards hold the host's writes back) while the home screen peeks under an
 * app swipe or hides for the switcher, and kept until the host shows the same value at rest
 * (home, or wherever the gesture went: then it follows the host's value there); everything else
 * passes through to the host, which keeps the launch and state fades as they are (§9: the current
 * feel first). [step] keeps ownership in sync with the regions, so guards switch with the event
 * (§6.1); [frame] moves the channels and finds what time tells (a settle, a dwell cap).
 *
 * Content runs Icons ⇄ Empty ⇄ Cards: the icons fade out before cards or the tip may enter, and
 * fade back in only once the cards are gone and the one layer is back (§5.5). Until M3 owns the
 * blur, the mode is the old one-layer blur's, read back as [FrameInput.layered]; [wantLayered]
 * is the shim it follows (§11).
 */
class Home(val director: Director, val journal: Journal? = null) {
    val clock = MotionClock()
    val alpha = BoundedChannel(CH_ALPHA, 0.0, 1.0, journal, EPSILON)
    val tip = BoundedChannel(CH_TIP, 0.0, 1.0, journal, EPSILON)

    /** The blur radius, a fraction of the host's maximum (M3 step 2). */
    val blurRadius = BoundedChannel(CH_BLUR, 0.0, 1.0, journal, EPSILON)

    /** The radius is ours: the host's depth mapping is overridden. */
    var ownsBlur = false
        private set

    var forcedBlurHandbacks = 0
        private set

    /**
     * HomeScale (M4, plan §5.3): the workspace's and hotseat's scale about the screen center.
     * Not bounded: iOS's leave spring (0.70 / 0.88) overshoots its target a little.
     */
    val scale = Channel(CH_SCALE, journal, null, SCALE_EPSILON)

    /** The scale is ours: the launcher state's writes are recorded, not shown. */
    var ownsScale = false
        private set

    var forcedScaleHandbacks = 0
        private set

    /**
     * Cards (M6, plan §5.6): the rise on entering overview, on every path. 1 is the stock rise
     * at its largest (the recents key over an app: its shift overshoots from 0, 9 px up and 2.4%
     * smaller at the peak, measured); stock has a fraction of it after a swipe (∝ 1 − the shift
     * at release) and none from home. The adapter composes it onto the host's writes of the
     * cards' secondary translation and scale.
     */
    val rise = Channel(CH_RISE, journal, null, RISE_EPSILON)

    /** This entry into overview has risen; cleared once the launcher leaves overview. */
    private var risen = false

    /** The rise starts at this real time. */
    private var riseAt = NEVER

    /** Heading up to the peak (then back on [RISE_DOWN]). */
    private var rising = false

    /** Guards hold the host's HomeAlpha writes back. */
    var ownsAlpha = false
        private set

    var content = Content.ICONS
        private set

    /** Where content is heading while we manage it; null while the host has it. */
    var heading: Content? = null
        private set

    /** The host's card-entry calls may run (`setDrawLiveTileBelowRecents`, `setRecentsAttachedToAppWindow`). */
    val cardsMayEnter: Boolean
        get() {
            // Synchronous with the event that takes the content (before its first frame).
            val d = director.demand
            // On the layer the icons need no fade first, but a quick switch must have held: the host
            // turns "likely a new task" (and its attach) on for 5–40 ms as a finger starts off the
            // level, and the cards it let in for that frame showed as a full-screen sheet under the
            // window.
            if (layerIcons) return director.verdict != Verdict.QUICK_SWITCH || quickSwitchHeld() || d != HomeDemand.SWITCHER
            // Released to overview while we still show the icons: the cards wait for their fade too.
            // A quick switch's neighbour slides in under the finger from its first move.
            return !ownsAlpha || content == Content.CARDS || quickSwitch(d) ||
                d != HomeDemand.PEEK && d != HomeDemand.SWITCHER && !(d == HomeDemand.OVERVIEW && heading != null)
        }

    /** The blur's place as applied (M3 step 1: the radius is still the host's). */
    var mode = BlurMode.NATIVE
        private set

    /** Where the blur should be now; [mode] follows it only when the switch can't be seen (§5.5). */
    var wantMode = BlurMode.NATIVE
        private set

    /** Mode switches made while they could be seen (a deadline, or the host taking the layer away). */
    var forcedModes = 0
        private set

    /** Empty dwelt past its cap and content moved on with the mode unswitched. */
    var forcedSwitches = 0
        private set

    /** The host never came to agree and was given the property back anyway. */
    var forcedHandbacks = 0
        private set

    private var handbackSince = NEVER

    /** [FrameInput.iconsOnLayer] at the last frame (the gate is read between frames). */
    private var layerIcons = false
    private var taken = false
    private var emptySince = 0L
    private var switcherSince = NEVER
    private var alphaTarget = Double.NaN
    private var tipTarget = 0.0
    private var started = false
    private var modeMismatchSince = NEVER
    private var blurTaken = false
    private var blurTarget = Double.NaN
    private var blurHandbackSince = NEVER
    private var scaleTaken = false
    private var scaleTarget = Double.NaN
    private var scaleHandbackSince = NEVER

    /**
     * An unlock to the home screen: the screen came on (the launcher was parked: zoomed out and
     * blurred) and nothing else happened since. SystemUI zooms the revealed surface itself
     * (500 ms easeOutExpo: no finger releases an unlock, so a spring has no speed to carry), so
     * the home screen's own scale and blur go to rest at once instead of springing in under it.
     * Disarmed by any gesture or launch, and once used.
     */
    var unlockSnap = false
        private set

    /** Steps the director and switches ownership with the event. */
    fun step(e: Event) {
        when (e.type) {
            Ev.SCREEN_ON -> unlockSnap = true
            Ev.APP_SWIPE_START, Ev.HOME_SWIPE_START, Ev.BACK_DRAG_START, Ev.LAUNCH_REQUESTED, Ev.LAUNCH_STARTED -> unlockSnap = false
            else -> {}
        }
        val before = director.launcherState
        val fingerBefore = director.gesture != Gesture.NONE
        director.step(e)
        cardsStep(e, before, fingerBefore || director.gesture != Gesture.NONE)
        syncOwnership(director.demand)
    }

    /**
     * Entering overview (plan §5.6, audit 11 §2.2). Only an entry no finger drives rises on its
     * own: the recents key (over an app its synthetic swipe moves no finger; at home, in the
     * drawer the launcher just heads for overview). A finger's entry (a swipe released to
     * recents, a held swipe from home, a quick switch) leaves the cards to the finger: the
     * host's resistance moves them with it, and a rise of their own, played after the pause or
     * the release, was a second one out of step with the hand (seen on the phone). The end of
     * a release's own transition (non-animated, from the background state) is the same entry.
     * Leaving overview arms the next.
     */
    private fun cardsStep(e: Event, before: LauncherState, finger: Boolean) {
        when (e.type) {
            Ev.END_TARGET -> if (END_TARGETS[e.arg] == EndTarget.RECENTS) {
                if (e.flag) risen = true else enterOverview(e.time)
            }
            Ev.STATE_TRANSITION -> {
                val to = LAUNCHER_STATES[e.arg]
                if (to == LauncherState.OVERVIEW && before != LauncherState.OVERVIEW &&
                    before != LauncherState.OVERVIEW_MODAL_TASK && before != LauncherState.OVERVIEW_SPLIT_SELECT
                ) {
                    if (finger) risen = true else enterOverview(e.time)
                } else if (to.family != Family.OVERVIEW && to.family != Family.BACKGROUND) {
                    risen = false
                }
            }
            Ev.INIT, Ev.LAUNCHER_STOPPED, Ev.LAUNCHER_DESTROYED -> {
                risen = false
                riseAt = NEVER
                rising = false
                rise.jump(0.0, REASON_UNSEEN, clock.motionNanos)
            }
            else -> {}
        }
    }

    private fun enterOverview(realNanos: Long) {
        if (risen) return
        risen = true
        riseAt = realNanos + RISE_DELAY_NANOS
    }

    private fun driveRise(t: Long, realNanos: Long) {
        if (riseAt != NEVER && realNanos >= riseAt) {
            riseAt = NEVER
            rising = true
            rise.animTo(1.0, RISE_UP, t)
        }
        if (rising && rise.isDone(t, RISE_EPSILON)) {
            rising = false
            rise.animTo(0.0, RISE_DOWN, t)
        }
        if (riseAt == NEVER && !rising && rise.isDone(t, RISE_EPSILON) && rise.value(t) != 0.0) rise.jump(0.0, Reason.SETTLED, t)
    }

    /** Frames are needed for the rise: due, or moving. */
    val riseBusy: Boolean
        get() = riseAt != NEVER || rising || rise.value(clock.motionNanos) != 0.0

    /** Polls the director's timers; ownership follows what they fire. */
    fun poll(realNanos: Long) {
        director.poll(realNanos)
        syncOwnership(director.demand)
    }

    private fun syncOwnership(d: HomeDemand) {
        // Taken with the event; handed back only in [frame], once the host shows what we do.
        if ((d == HomeDemand.PEEK || d == HomeDemand.SWITCHER) && !ownsAlpha) {
            ownsAlpha = true
            taken = false
            alphaTarget = Double.NaN
        }
        if (d != HomeDemand.SWITCHER && d != HomeDemand.HOLD) switcherSince = NEVER
        if (blursFull(d) && !ownsBlur) {
            ownsBlur = true
            blurTaken = false
            blurTarget = Double.NaN
        }
        // The same demands push the home screen back (Switcher keeps it where it is), and so does
        // overview: its icons show blurred under the cards (the home layer), so it has one scale
        // however it was entered (from home the host's own overview scale, 0.72, showed there,
        // from an app ours).
        if ((blursFull(d) || d == HomeDemand.OVERVIEW) && !ownsScale) {
            ownsScale = true
            scaleTaken = false
            scaleTarget = Double.NaN
            scaleHandbackSince = NEVER
        }
        // A drag of the launcher's own state (a swipe up from home, the drawer, arranging): the
        // host's at once, from where it is drawn (the presenter carries the speed across). Not a
        // predictive back from an app: the home screen stays back behind the shrinking app (the
        // host's raw 0.9 is guarded) until its close comes home or its cancel parks it again.
        if (d == HomeDemand.PASS_THROUGH && ownsScale && director.gesture != Gesture.BACK_DRAG) handBackScale()
    }

    private fun handBackScale() {
        ownsScale = false
        scaleTarget = Double.NaN
        scaleHandbackSince = NEVER
    }

    /** A quick switch the core acts on now (held [QUICK_SWITCH_HOLD_NANOS], or released to a task): the icons are hidden. */
    fun quickSwitching(): Boolean = quickSwitch(director.demand)

    /**
     * The neighbouring app comes in beside the window: under a sideways swipe, and after any release
     * to another task. The host only calls a swipe "likely a new task" within 15° of level, so a
     * shallow diagonal flick is a plain swipe until its release picks NEW_TASK; treated as a held
     * switcher then, its cards waited ≈250ms for the icons' fade while the window was already
     * sliding away (an empty stretch beside it, then the neighbour popping in).
     */
    private fun quickSwitch(d: HomeDemand) = d == HomeDemand.SWITCHER &&
        (director.gesture == Gesture.RELEASED_TASK || director.gesture == Gesture.APP_SWIPE && quickSwitchHeld())

    /**
     * The host's "likely a new task" has held [QUICK_SWITCH_HOLD_NANOS] (at the last frame). It is
     * a 15° test on the displacement from the down point with no hysteresis, so a finger starting
     * off the level turns it on for 5–40 ms (76 such flips measured, none longer); acted on at once,
     * each hid the icons and let the cards in for a frame.
     */
    private fun quickSwitchHeld(): Boolean {
        val since = director.likelyNewTaskSince
        return director.verdict == Verdict.QUICK_SWITCH && since != NEVER && lastRealNanos != NEVER &&
            lastRealNanos - since >= QUICK_SWITCH_HOLD_NANOS
    }

    private var lastRealNanos = NEVER

    /** Demands whose radius is full and ours (§2.4a). */
    private fun blursFull(d: HomeDemand) =
        d == HomeDemand.AWAY || d == HomeDemand.PEEK || d == HomeDemand.SWITCHER || d == HomeDemand.PARKED

    /** One frame at [realNanos]; returns its motion time. Channels are read with [alpha] / [tip] at it. */
    fun frame(realNanos: Long, frameIntervalNanos: Long, input: FrameInput): Long {
        val t = clock.frame(realNanos, frameIntervalNanos)
        lastRealNanos = realNanos
        journal?.frame(t, realNanos, frameIntervalNanos)
        layerIcons = input.iconsOnLayer
        alpha.instant = clock.animationsOff
        tip.instant = clock.animationsOff
        blurRadius.instant = clock.animationsOff
        scale.instant = clock.animationsOff
        if (!started) {
            started = true
            alpha.jump(input.hostAlpha.coerceIn(0.0, 1.0), REASON_TAKEN, t)
            tip.jump(0.0, REASON_TAKEN, t)
            // Started under a running launcher: the blur is where it is.
            mode = if (input.layered) BlurMode.LAYERED else BlurMode.NATIVE
        }
        rise.instant = clock.animationsOff
        driveRise(t, realNanos)
        val d = director.demand
        if (d == HomeDemand.HOLD) return t

        if (d == HomeDemand.SWITCHER && switcherSince == NEVER) switcherSince = realNanos
        // A switcher verdict under the finger acts once it has held (current feel, until the
        // verdict inputs get their own hysteresis, plan §4); a quick switch, a release and back
        // home act at once.
        val actsNow = director.gesture != Gesture.APP_SWIPE || quickSwitchHeld() ||
            switcherSince != NEVER && realNanos - switcherSince >= SWITCHER_SETTLE_NANOS
        heading = when {
            !ownsAlpha -> null
            d == HomeDemand.SWITCHER -> if (actsNow) Content.CARDS else heading ?: Content.ICONS
            d == HomeDemand.PEEK || d == HomeDemand.HOME -> Content.ICONS
            // Released to overview before the switcher verdict acted (or during its fade): the
            // icons fade out as under a held finger, not on the host's quick hide.
            d == HomeDemand.OVERVIEW && heading != null && content != Content.CARDS -> Content.CARDS
            // Still ours elsewhere (released to recents, a launch…): follow the host, then hand back.
            else -> null
        }

        if (ownsAlpha && !taken) {
            taken = true
            alpha.jump(input.hostAlpha.coerceIn(0.0, 1.0), REASON_TAKEN, t)
            alphaTarget = Double.NaN
        }
        // A quick switch hides the icons at once, as the host does: the neighbour comes in beside
        // the app from the first move, and a fade first left it out (the home screen's blur where it
        // belongs) for ≈250ms.
        if (ownsAlpha && quickSwitch(d) && alpha.value(t) > 0.0) {
            alpha.jump(0.0, REASON_QUICK_SWITCH, t)
            alphaTarget = 0.0
        }
        val iconsShown = if (ownsAlpha) alpha.value(t) else input.hostAlpha
        advanceContent(t, realNanos, iconsShown, input)
        driveMode(t, realNanos, d, iconsShown, input)

        if (ownsAlpha) driveAlpha(t, realNanos, d, input)
        if (ownsBlur) driveBlur(t, realNanos, d, input)
        if (ownsScale) driveScale(t, realNanos, d, input)
        driveTip(t, input)
        if (unlockSnap && d == HomeDemand.HOME) unlockSnap = false
        return t
    }

    private fun advanceContent(t: Long, realNanos: Long, iconsShown: Double, input: FrameInput) {
        val h = heading
        if (h == null) {
            // The host's: follow what it shows.
            content = if (input.cardsVisible > EPSILON) Content.CARDS else Content.ICONS
            return
        }
        val modeFor = { c: Content -> !input.layerPossible || (c == Content.CARDS) != input.layered }
        // Up to two moves a frame: Icons → Empty → Cards when the mode is already right.
        for (i in 0 until 2) {
            val next = when (content) {
                Content.ICONS -> if (h == Content.CARDS && iconsShown <= EPSILON) Content.EMPTY else null
                Content.CARDS -> if (h == Content.ICONS && input.cardsVisible <= EPSILON && tip.value(t) <= EPSILON) Content.EMPTY else null
                Content.EMPTY -> when {
                    modeFor(h) -> h
                    realNanos - emptySince >= EMPTY_DWELL_NANOS -> {
                        forcedSwitches++
                        journal?.record(FORCED, t, h.ordinal, realNanos - emptySince, 0L, 0.0, 0.0, 0.0)
                        h
                    }
                    else -> null
                }
            } ?: break
            if (next == Content.EMPTY) emptySince = realNanos
            content = next
        }
    }

    private fun wanted(d: HomeDemand, input: FrameInput): BlurMode {
        val h = heading
        // Whether the layer can be on (drawer, arranging, no depth asked yet) is the adapter's: it
        // keeps the layer off meanwhile. The place wanted doesn't change with it, or a launcher
        // restarted under an app wanted Native until its first depth and then waited out the
        // deadline with icons and blur showing.
        return when {
            h != null -> if (h == Content.ICONS) BlurMode.LAYERED else BlurMode.BEHIND
            // A flying icon is drawn above the layer until it lands: leaving earlier showed it
            // unmasked (a square) and off its place for a frame at the end of a close.
            input.iconsLifted && mode == BlurMode.LAYERED -> BlurMode.LAYERED
            // A card launching from overview: the other cards stay sharp until the app covers them.
            input.cardsVisible > EPSILON && mode != BlurMode.LAYERED -> mode
            d == HomeDemand.AWAY || d == HomeDemand.PEEK || d == HomeDemand.PARKED -> BlurMode.LAYERED
            d == HomeDemand.SWITCHER -> BlurMode.BEHIND
            // The cards are drawn in the window: never under the layer.
            d == HomeDemand.OVERVIEW -> BlurMode.NATIVE
            // Home, pass-through, hold: keep the place until there is no blur to move.
            input.blur <= EPSILON -> BlurMode.NATIVE
            else -> mode
        }
    }

    /**
     * The switch criteria of plan §5.5: the window shows nothing the move would change (no icons,
     * cards or in-window tip), there is no blur, the launcher is covered, or it is between the two
     * places that both leave the window out. Otherwise it waits, up to [MODE_DEADLINE_NANOS]; the
     * host taking the layer away can't wait.
     */
    private fun driveMode(t: Long, realNanos: Long, d: HomeDemand, iconsShown: Double, input: FrameInput) {
        val want = wanted(d, input)
        wantMode = want
        if (want == mode) {
            modeMismatchSince = NEVER
            return
        }
        val tipInWindow = tip.value(t) > EPSILON && !(input.tipLifts && input.layered)
        val empty = iconsShown <= EPSILON && input.cardsVisible <= EPSILON && !tipInWindow
        val unseen = empty || input.blur <= EPSILON || director.covered || director.launcherStopped ||
            mode != BlurMode.LAYERED && want != BlurMode.LAYERED
        // Cards already showing under the layer: waiting only keeps them blurred.
        val urgent = mode == BlurMode.LAYERED && input.cardsVisible > EPSILON
        if (modeMismatchSince == NEVER) modeMismatchSince = realNanos
        val late = realNanos - modeMismatchSince >= MODE_DEADLINE_NANOS
        if (unseen || late || urgent) {
            if (!unseen) {
                forcedModes++
                journal?.record(FORCED, t, 10 + want.ordinal, realNanos - modeMismatchSince, 0L, iconsShown, input.blur, 0.0)
            }
            mode = want
            modeMismatchSince = NEVER
        }
    }

    private fun driveAlpha(t: Long, realNanos: Long, d: HomeDemand, input: FrameInput) {
        val host = input.hostAlpha.coerceIn(0.0, 1.0)
        val h = heading
        val to = when (h) {
            Content.ICONS -> if (content == Content.ICONS) 1.0 else 0.0
            Content.CARDS, Content.EMPTY -> 0.0
            null -> host
        }
        if (alphaTarget.isNaN() || kotlin.math.abs(to - alphaTarget) > EPSILON / 2) {
            alphaTarget = to
            alpha.animTo(to, if (to == 0.0 && h != null) OUT else IN, t)
        }
        if (alpha.isDone(t, EPSILON) && alpha.value(t) != to) alpha.jump(to, Reason.SETTLED, t)
        if (d == HomeDemand.PEEK || d == HomeDemand.SWITCHER) {
            handbackSince = NEVER
            return
        }
        if (handbackSince == NEVER) handbackSince = realNanos
        // Rest reconciliation (§6.2): back to the host once it shows what we do, so nothing jumps.
        val agreed = alpha.isDone(t, EPSILON) && kotlin.math.abs(alpha.value(t) - host) <= EPSILON &&
            (h != Content.ICONS || content == Content.ICONS) && (h != Content.CARDS || content == Content.CARDS)
        val late = realNanos - handbackSince >= HANDBACK_MAX_NANOS
        if (agreed || late) {
            if (!agreed) {
                forcedHandbacks++
                journal?.record(FORCED, t, -1, realNanos - handbackSince, 0L, alpha.value(t), host, 0.0)
            }
            ownsAlpha = false
            alphaTarget = Double.NaN
            heading = null
        }
    }

    /**
     * Full behind and under apps (Away, Peek, Switcher, parked), cleared going home with the icons'
     * crossfade, the host's elsewhere; back to the host once it applies the same at rest (§6.2).
     */
    private fun driveBlur(t: Long, realNanos: Long, d: HomeDemand, input: FrameInput) {
        if (d == HomeDemand.HOLD) return
        val host = input.hostBlur.coerceIn(0.0, 1.0)
        if (!blurTaken) {
            blurTaken = true
            // From what is on screen.
            blurRadius.jump(input.blur.coerceIn(0.0, 1.0), REASON_TAKEN, t)
            blurTarget = Double.NaN
        }
        val full = blursFull(d)
        val to = when {
            full -> 1.0
            d == HomeDemand.HOME -> 0.0
            else -> host
        }
        if (blurTarget.isNaN() || kotlin.math.abs(to - blurTarget) > EPSILON / 2) {
            val from = blurRadius.value(t)
            val dynamics = when {
                d == HomeDemand.HOME -> BLUR_OUT
                full && to >= from -> BLUR_IN
                else -> BLUR_FOLLOW
            }
            blurTarget = to
            if (unlockSnap && d == HomeDemand.HOME) blurRadius.jump(to, REASON_UNSEEN, t) else blurRadius.animTo(to, dynamics, t)
        }
        if (blurRadius.isDone(t, EPSILON) && blurRadius.value(t) != to) blurRadius.jump(to, Reason.SETTLED, t)
        if (full) {
            blurHandbackSince = NEVER
            return
        }
        if (blurHandbackSince == NEVER) blurHandbackSince = realNanos
        val agreed = blurRadius.isDone(t, EPSILON) && kotlin.math.abs(blurRadius.value(t) - host) <= EPSILON
        val late = realNanos - blurHandbackSince >= HANDBACK_MAX_NANOS
        if (agreed || late) {
            if (!agreed) {
                forcedBlurHandbacks++
                journal?.record(FORCED, t, -2, realNanos - blurHandbackSince, 0L, blurRadius.value(t), host, 0.0)
            }
            ownsBlur = false
            blurTarget = Double.NaN
            blurHandbackSince = NEVER
        }
    }

    /**
     * The host's radius jumped while the home screen shows (a state snapped: overview → home cut
     * back to overview, a gesture finishing a state animation at once): ours from [shown], what is
     * drawn, following the host's on [BLUR_FOLLOW] and handed back once they agree.
     */
    fun claimBlur(shown: Double) {
        if (ownsBlur) return
        ownsBlur = true
        blurTaken = true
        blurTarget = Double.NaN
        blurHandbackSince = NEVER
        blurRadius.jump(shown.coerceIn(0.0, 1.0), REASON_TAKEN, clock.motionNanos)
        claimedBlurs++
    }

    /** How many host radius jumps were claimed ([claimBlur]). */
    var claimedBlurs = 0
        private set

    /** Frames are needed for the radius: it moves, or waits to be handed back. */
    val blurBusy: Boolean
        get() = ownsBlur && (blurHandbackSince != NEVER || !blursFull(director.demand) || blurTarget.isNaN() ||
            blurRadius.value(clock.motionNanos) != blurTarget)

    /**
     * Back behind apps (Away, Peek, parked) and in overview on iOS's leave spring, home on one
     * over-damped spring (the shipped spring + exponential tail within 4%, [HomeScaleClaimTest]);
     * the switcher keeps it where it is (overview → home zooms in with the fade, §2.4). Decisions while covered are unseen: they jump (not merely while stopped: a
     * close's first frames may come before the launcher's onStart). Handed back at home
     * once the state agrees at rest, at once to a drag of the state ([syncOwnership]).
     */
    private fun driveScale(t: Long, realNanos: Long, d: HomeDemand, input: FrameInput) {
        if (!scaleTaken) {
            scaleTaken = true
            scale.jump(input.scaleShown, REASON_TAKEN, t)
            scaleTarget = Double.NaN
        }
        val to = when (d) {
            HomeDemand.AWAY, HomeDemand.PEEK, HomeDemand.PARKED, HomeDemand.OVERVIEW -> AWAY_SCALE
            HomeDemand.HOME -> 1.0
            else -> Double.NaN // keep
        }
        if (!to.isNaN() && (scaleTarget.isNaN() || kotlin.math.abs(to - scaleTarget) > SCALE_EPSILON / 2)) {
            scaleTarget = to
            if (director.covered || (unlockSnap && d == HomeDemand.HOME)) {
                scale.jump(to, REASON_UNSEEN, t)
            } else {
                scale.animTo(to, if (to >= 1.0) SCALE_HOME else SCALE_LEAVE, t)
            }
        }
        if (scale.isDone(t, SCALE_EPSILON) && !scaleTarget.isNaN() && scale.value(t) != scaleTarget) {
            scale.jump(scaleTarget, Reason.SETTLED, t)
        }
        if (d != HomeDemand.HOME) {
            scaleHandbackSince = NEVER
            return
        }
        if (scaleHandbackSince == NEVER) scaleHandbackSince = realNanos
        val agreed = scale.isDone(t, SCALE_EPSILON) && kotlin.math.abs(input.hostScale - 1.0) <= SCALE_EPSILON
        val late = realNanos - scaleHandbackSince >= HANDBACK_MAX_NANOS + SCALE_HOME_NANOS
        if (agreed || late) {
            if (!agreed) {
                forcedScaleHandbacks++
                journal?.record(FORCED, t, -3, realNanos - scaleHandbackSince, 0L, scale.value(t), input.hostScale, 0.0)
            }
            handBackScale()
        }
    }

    /** Frames are needed for the scale: it moves, or waits to be handed back. */
    val scaleBusy: Boolean
        get() = ownsScale && (director.demand == HomeDemand.HOME || !scale.isDone(clock.motionNanos, SCALE_EPSILON))

    private fun driveTip(t: Long, input: FrameInput) {
        val mayShow = cardsMayEnter && heading != Content.ICONS ||
            input.tipLifts && input.layered && heading == Content.CARDS
        val to = if (input.tipWanted && mayShow) 1.0 else 0.0
        if (to != tipTarget) {
            tipTarget = to
            tip.animTo(to, if (to > 0.0) TIP else TIP_OUT, t)
        }
        if (tip.isDone(t, EPSILON) && tip.value(t) != to) tip.jump(to, Reason.SETTLED, t)
    }

    companion object {
        const val CH_ALPHA = 20
        const val CH_TIP = 21
        const val CH_BLUR = 22
        const val CH_SCALE = 23
        const val CH_RISE = 24

        /** Rise resolution: a tenth of a pixel of the 9 px peak. */
        const val RISE_EPSILON = 0.01

        /**
         * Plan §5.6: the rise is one motion with the cards' arrival, as stock's overshoot is. It
         * starts while they still shrink and grows slower than their arrival slows, so the shrink
         * only ever slows down until it turns ([CardsRiseTest.oneShrink]). Started once they had
         * arrived (scale ≤ 1.015), the arrival had nearly stopped and the rise sped the shrink up
         * again: two shrinks, seen on the phone. Then back on a critically damped spring from rest.
         * Turn ≈320ms after the entry; the launcher's 40–60ms stall at a release only moves the
         * start earlier relative to the arrival, which the margin over 60ms covers.
         */
        const val RISE_DELAY_NANOS = 80_000_000L
        val RISE_UP = Timed(0.24, Easings.Smoothstep)
        val RISE_DOWN = Spring(0.33, 1.0)

        private val END_TARGETS = EndTarget.values()
        private val LAUNCHER_STATES = LauncherState.values()

        /** Scale resolution: a pixel at the screen's edge. */
        const val SCALE_EPSILON = 1e-3

        /** iOS's home screen behind an app (`homeScreenScaleInApplication`). */
        const val AWAY_SCALE = 0.88

        /** Plan §5.3: going home, one over-damped spring (95% at ≈433ms, tail rate ≈8/s). */
        val SCALE_HOME = Spring(0.48, 1.12)

        /** Plan §5.3: leaving home, iOS's `homeScreenScaleSettings`. */
        val SCALE_LEAVE = Spring(0.70, 0.88)

        /** About how long [SCALE_HOME] takes: the hand-back deadline starts after it. */
        const val SCALE_HOME_NANOS = 700_000_000L

        /** A decision while covered or stopped: nothing shows it. */
        const val REASON_UNSEEN = Reason.FIRST_CUSTOM + 2

        /** Plan appendix A: alpha-like resolution. */
        const val EPSILON = 0.02

        /** First frame of ownership: the channel starts from the host's value. */
        const val REASON_TAKEN = Reason.FIRST_CUSTOM + 1

        /** A quick switch: the icons leave without a fade. */
        const val REASON_QUICK_SWITCH = Reason.FIRST_CUSTOM + 3

        /** Journal kind of an Empty dwell cut short. */
        const val FORCED = 'D'.code.toByte()

        /** Plan appendix A. */
        const val EMPTY_DWELL_NANOS = 150_000_000L

        /** Plan §5.5: wanted and applied mode differ at most this long. */
        const val MODE_DEADLINE_NANOS = 300_000_000L

        /** `HomePeek`'s AWAY_SETTLE_MS: a switcher verdict acts once it has held this long. */
        const val SWITCHER_SETTLE_NANOS = 150_000_000L

        /** A quick-switch verdict acts once it has held this long ([quickSwitchHeld]). */
        const val QUICK_SWITCH_HOLD_NANOS = 50_000_000L

        /** Ours past the gesture and the host still disagrees: handed back anyway (plan §6.2's deadline is 2s). */
        const val HANDBACK_MAX_NANOS = 1_000_000_000L

        private const val NEVER = Long.MIN_VALUE

        /** iOS's alpha spring (plan §2.4a). */
        val IN = Spring(0.23, 1.0)

        /** The switcher fade-out (§5.5): 100ms read as a cut on the phone; the cards wait for it. */
        val OUT = Timed(0.25, Easings.Smoothstep)

        /** Tip fly-in / out: critically damped, to be fitted (`WindowModeTip` was 450 / 300ms). */
        val TIP = Spring(0.45, 1.0)

        /** Out quicker (95% ≈ 150ms): content waits for it before the icons may return. */
        val TIP_OUT = Spring(0.2, 1.0)

        /**
         * Blur rising behind a launch: an easeOutCubic over 450ms (≈53% at 100ms, 91% at 250ms). The
         * window's easeOutExpo (75% at 100ms, before the window left the icon) came too early on
         * the phone, a 500ms smoothstep (10% at 100ms) too late. While the window flies the drawn
         * radius follows the window's own spring instead (the hooks' `DirectorDrive.boundBlur`).
         */
        val BLUR_IN = Timed(0.45, Easings.EaseOutCubic)

        /**
         * Blur clearing at home: an easeOut over 350ms (half gone at ≈70ms). A smoothstep, timed with
         * the icons' crossfade, read as slow on the phone: it barely moves for the first 100ms.
         */
        val BLUR_OUT = Timed(0.35, Easings.EaseOutCubic)

        /** Toward the host's radius before handing back (overview, pass-through). */
        val BLUR_FOLLOW = Spring(0.25, 1.0)
    }
}
