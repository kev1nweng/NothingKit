package io.github.kev1nweng.nothingkit.director

/** What the launcher window shows (plan §5.5): never icons and cards at once. */
enum class Content { ICONS, EMPTY, CARDS }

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
            return !ownsAlpha || content == Content.CARDS || d != HomeDemand.PEEK && d != HomeDemand.SWITCHER
        }

    /** The blur mode content wants: the old one-layer blur's `holdsOneLayer` until M3. */
    val wantLayered get() = heading == Content.ICONS

    /** Empty dwelt past its cap and content moved on with the mode unswitched. */
    var forcedSwitches = 0
        private set

    /** The host never came to agree and was given the property back anyway. */
    var forcedHandbacks = 0
        private set

    private var handbackSince = NEVER
    private var taken = false
    private var emptySince = 0L
    private var switcherSince = NEVER
    private var alphaTarget = Double.NaN
    private var tipTarget = 0.0
    private var started = false

    /** Steps the director and switches ownership with the event. */
    fun step(e: Event) {
        director.step(e)
        syncOwnership(director.demand)
    }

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
    }

    /** One frame at [realNanos]; returns its motion time. Channels are read with [alpha] / [tip] at it. */
    fun frame(realNanos: Long, frameIntervalNanos: Long, input: FrameInput): Long {
        val t = clock.frame(realNanos, frameIntervalNanos)
        journal?.frame(t, realNanos, frameIntervalNanos)
        alpha.instant = clock.animationsOff
        tip.instant = clock.animationsOff
        if (!started) {
            started = true
            alpha.jump(input.hostAlpha.coerceIn(0.0, 1.0), REASON_TAKEN, t)
            tip.jump(0.0, REASON_TAKEN, t)
        }
        val d = director.demand
        if (d == HomeDemand.HOLD) return t

        if (d == HomeDemand.SWITCHER && switcherSince == NEVER) switcherSince = realNanos
        // A switcher verdict under the finger acts once it has held (current feel, until the
        // verdict inputs get their own hysteresis, plan §4); a quick switch, a release and back
        // home act at once.
        val actsNow = director.gesture != Gesture.APP_SWIPE || director.verdict == Verdict.QUICK_SWITCH ||
            switcherSince != NEVER && realNanos - switcherSince >= SWITCHER_SETTLE_NANOS
        heading = when {
            !ownsAlpha -> null
            d == HomeDemand.SWITCHER -> if (actsNow) Content.CARDS else heading ?: Content.ICONS
            d == HomeDemand.PEEK || d == HomeDemand.HOME -> Content.ICONS
            // Still ours elsewhere (released to recents, a launch…): follow the host, then hand back.
            else -> null
        }

        if (ownsAlpha && !taken) {
            taken = true
            alpha.jump(input.hostAlpha.coerceIn(0.0, 1.0), REASON_TAKEN, t)
            alphaTarget = Double.NaN
        }
        val iconsShown = if (ownsAlpha) alpha.value(t) else input.hostAlpha
        advanceContent(t, realNanos, iconsShown, input)

        if (ownsAlpha) driveAlpha(t, realNanos, d, input)
        driveTip(t, input)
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
            (h != Content.ICONS || content == Content.ICONS)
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

        /** Plan appendix A: alpha-like resolution. */
        const val EPSILON = 0.02

        /** First frame of ownership: the channel starts from the host's value. */
        const val REASON_TAKEN = Reason.FIRST_CUSTOM + 1

        /** Journal kind of an Empty dwell cut short. */
        const val FORCED = 'D'.code.toByte()

        /** Plan appendix A. */
        const val EMPTY_DWELL_NANOS = 150_000_000L

        /** `HomePeek`'s AWAY_SETTLE_MS: a switcher verdict acts once it has held this long. */
        const val SWITCHER_SETTLE_NANOS = 150_000_000L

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
    }
}
