package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** HomeAlpha, Tip and the content three-state against the swipe scenarios (plan §2.4a, §5.5). */
class HomeTest {
    private val journal = Journal(1 shl 14)
    private val h = Home(Director(journal), journal)
    private val e = Event()
    private val input = FrameInput()
    private var now = 1_000_000_000L
    private var t = 0L

    /** A host that follows the gate: cards come in only once allowed, the one layer follows its shim. */
    private var cardsWanted = false
    private var last = Double.NaN
    private var maxStep = 0.0
    private var lastScale = Double.NaN
    private var maxScaleStep = 0.0

    private fun send(type: Ev, task: Int = Event.NO_TASK, arg: Int = 0, flag: Boolean = false) {
        h.step(e.set(type, now, task, arg, flag))
    }

    private fun frames(ms: Long) {
        val end = now + ms * 1_000_000L
        while (now < end) {
            now += FRAME
            // The adapter applies the mode and the radius before the next frame.
            input.layered = h.mode == BlurMode.LAYERED && input.layerPossible
            val cardsTarget = if (cardsWanted && h.cardsMayEnter) 1.0 else 0.0
            input.cardsVisible += (cardsTarget - input.cardsVisible).coerceIn(-0.1, 0.1)
            t = h.frame(now, FRAME, input)
            // What the adapter applies this frame, read back on the next.
            input.blur = if (h.ownsBlur) h.blurRadius.value(t) else input.hostBlur
            val sc = if (h.ownsScale) h.scale.value(t) else input.hostScale
            if (!lastScale.isNaN()) maxScaleStep = maxOf(maxScaleStep, abs(sc - lastScale))
            lastScale = sc
            input.scaleShown = sc
            val a = shownAlpha()
            if (!last.isNaN()) maxStep = maxOf(maxStep, abs(a - last))
            last = a
            // Never icons and cards at once while content is ours (after a release the host's attach runs as it comes).
            assertFalse("icons $a with cards ${input.cardsVisible}", a > Home.EPSILON && input.cardsVisible > Home.EPSILON && h.heading != null)
        }
    }

    private fun shownAlpha() = if (h.ownsAlpha) h.alpha.value(t) else input.hostAlpha

    private fun underApp() {
        input.hostAlpha = 0.0
        // Behind an app the home screen is fully blurred (the host's depth, BACKGROUND_APP).
        input.hostBlur = 1.0
        input.blur = 1.0
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal, flag = true)
        frames(20)
        assertFalse(h.ownsAlpha)
    }

    @Test
    fun aSwipeHomePeeksThenHandsBackAtRest() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        assertTrue("taken with the event", h.ownsAlpha)
        frames(100)
        assertTrue(h.alpha.value(t) > 0.5)
        frames(300)
        assertEquals(1.0, h.alpha.value(t), 0.0)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        // The host goes to NORMAL: its truth is shown again once handed back.
        input.hostAlpha = 1.0
        frames(20)
        assertFalse("home at rest goes back to the host", h.ownsAlpha)
        assertTrue(maxStep < 0.2)
    }

    @Test
    fun theSwitcherFadesIconsOutBeforeCardsEnter() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(300)
        send(Ev.PAUSE_CHANGED, flag = true)
        cardsWanted = true
        frames(100)
        // Still within the verdict's settle: icons stay, cards wait.
        assertEquals(Content.ICONS, h.content)
        assertFalse(h.cardsMayEnter)
        assertEquals(0.0, input.cardsVisible, 0.0)
        frames(450)
        assertEquals(Content.CARDS, h.content)
        assertEquals(0.0, h.alpha.value(t), 0.0)
        assertTrue(input.cardsVisible > 0.5)
        send(Ev.RECENTS_ATTACHED, flag = true)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        assertTrue(h.cardsMayEnter)
        // Overview is the host's; its alpha is 0 like ours: handed back on the next frame.
        frames(10)
        assertFalse(h.ownsAlpha)
        assertEquals(0, h.forcedHandbacks)
    }

    @Test
    fun aFlickToRecentsFromThePeekFadesToTheHost() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(300)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        // The host has the icons hidden in overview; ours fade there instead of popping.
        frames(10)
        assertTrue(h.ownsAlpha)
        assertTrue(h.alpha.value(t) > 0.5)
        frames(400)
        assertFalse(h.ownsAlpha)
        assertTrue(maxStep < 0.2)
    }

    @Test
    fun homeIsHandedBackOnlyOnceTheHostsFadeArrives() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(100)
        send(Ev.PAUSE_CHANGED, flag = true)
        frames(400)
        send(Ev.PAUSE_CHANGED, flag = false)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        // The host fades its own way, slower than ours.
        var hostT = 0
        val end = now + 600_000_000L
        while (now < end) {
            hostT++
            input.hostAlpha = minOf(1.0, hostT / 50.0)
            frames(8)
            if (input.hostAlpha < 1.0 - Home.EPSILON) assertTrue(h.ownsAlpha)
        }
        assertFalse(h.ownsAlpha)
        assertTrue(maxStep < 0.2)
        assertEquals(0, h.forcedHandbacks)
    }

    @Test
    fun backHomeFromTheSwitcherWaitsForTheCards() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(100)
        send(Ev.PAUSE_CHANGED, flag = true)
        cardsWanted = true
        frames(650)
        assertEquals(Content.CARDS, h.content)
        // The hand moves on: verdict home again, the host withdraws the cards.
        send(Ev.PAUSE_CHANGED, flag = false)
        cardsWanted = false
        frames(30)
        assertTrue(input.cardsVisible > 0.0)
        assertEquals(0.0, h.alpha.value(t), 0.0)
        frames(300)
        assertEquals(Content.ICONS, h.content)
        assertEquals(1.0, h.alpha.value(t), 0.0)
        assertEquals(0, h.forcedSwitches)
    }

    @Test
    fun aFlickerShorterThanTheSettleNeverFadesTheIcons() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(300)
        send(Ev.PAUSE_CHANGED, flag = true)
        frames(100)
        send(Ev.PAUSE_CHANGED, flag = false)
        frames(200)
        assertEquals(1.0, h.alpha.value(t), 0.0)
        assertEquals(Content.ICONS, h.content)
    }

    @Test
    fun emptyDwellIsCappedWhenTheModeNeverSwitches() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(100)
        send(Ev.PAUSE_CHANGED, flag = true)
        cardsWanted = true
        // A blur that never leaves the one layer.
        val stuck = object {
            fun run(ms: Long) {
                val end = now + ms * 1_000_000L
                while (now < end) {
                    now += FRAME
                    input.layered = true
                    t = h.frame(now, FRAME, input)
                }
            }
        }
        stuck.run(900)
        assertEquals(Content.CARDS, h.content)
        assertEquals(1, h.forcedSwitches)
    }

    @Test
    fun theTipEntersOnlyWithTheCards() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1, arg = 1)
        frames(100)
        input.tipWanted = true
        send(Ev.TIP_STATE, flag = true)
        send(Ev.PAUSE_CHANGED, flag = true)
        frames(100)
        assertEquals(0.0, h.tip.value(t), 0.0)
        frames(850)
        assertEquals(Content.CARDS, h.content)
        assertEquals(1.0, h.tip.value(t), 0.0)
        input.tipWanted = false
        send(Ev.TIP_STATE, flag = false)
        frames(600)
        assertEquals(0.0, h.tip.value(t), 0.0)
    }

    @Test
    fun aLiftedTipEntersWithTheFadeOut() {
        input.tipLifts = true
        underApp()
        send(Ev.APP_SWIPE_START, task = 1, arg = 1)
        frames(100)
        input.tipWanted = true
        send(Ev.TIP_STATE, flag = true)
        send(Ev.PAUSE_CHANGED, flag = true)
        // The verdict's settle: still icons, no tip.
        frames(100)
        assertEquals(0.0, h.tip.value(t), 0.0)
        // Once it acts, the tip flies in while the icons are still fading on the one layer.
        frames(150)
        assertTrue("icons still fading", h.alpha.value(t) > Home.EPSILON)
        assertTrue("tip entering", h.tip.value(t) > 0.1)
        frames(600)
        assertEquals(Content.CARDS, h.content)
        assertEquals(1.0, h.tip.value(t), 0.0)
    }

    @Test
    fun aSwipeInterruptingALaunchPeeks() {
        input.hostAlpha = 1.0
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        frames(20)
        send(Ev.LAUNCH_REQUESTED, arg = 3)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        frames(60)
        assertEquals(HomeDemand.AWAY, h.director.demand)
        // The finger catches the opening window: home shows under it, as under any app swipe.
        input.hostAlpha = 0.5
        send(Ev.APP_SWIPE_START, task = 1)
        assertEquals(HomeDemand.PEEK, h.director.demand)
        assertTrue(h.ownsAlpha)
        frames(300)
        assertEquals(1.0, h.alpha.value(t), 0.0)
        // Released home before the launch's record has turned into a close: still home, still ours.
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        assertEquals(HomeDemand.HOME, h.director.demand)
        frames(20)
        assertTrue(h.ownsAlpha)
    }

    @Test
    fun aLaunchLayersTheBlurAndHomeLeavesItOnceClear() {
        input.hostAlpha = 1.0
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        frames(20)
        assertEquals(BlurMode.NATIVE, h.mode)
        send(Ev.LAUNCH_REQUESTED, arg = 3)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        // No blur yet: the move can't be seen.
        frames(10)
        assertEquals(BlurMode.LAYERED, h.mode)
        input.hostBlur = 1.0
        send(Ev.FLIGHT_END_REQUESTED, task = 1)
        send(Ev.LAUNCH_ENDED, task = 1)
        send(Ev.LEASH_ATTACHED, task = 1)
        send(Ev.APP_SWIPE_START, task = 1)
        frames(200)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        input.hostAlpha = 1.0
        // Home with the blur still on: the place is kept while icons show.
        frames(100)
        assertEquals(BlurMode.LAYERED, h.mode)
        input.hostBlur = 0.01
        // The closing icon still flies in its own layer: the place stays until it lands.
        input.iconsLifted = true
        frames(400)
        assertEquals(BlurMode.LAYERED, h.mode)
        input.iconsLifted = false
        frames(10)
        assertEquals(BlurMode.NATIVE, h.mode)
        assertEquals(0, h.forcedModes)
    }

    @Test
    fun theDrawerKeepsThePlaceUntilTheBlurIsGone() {
        input.hostAlpha = 1.0
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        frames(20)
        input.hostBlur = 0.5
        frames(20)
        assertEquals(BlurMode.LAYERED, h.mode)
        send(Ev.FLIGHT_END_REQUESTED, task = 1)
        send(Ev.LAUNCH_ENDED, task = 1)
        send(Ev.LEASH_ATTACHED, task = 1)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.BUTTON.ordinal, flag = true)
        send(Ev.STATE_TRANSITION, arg = LauncherState.ALL_APPS.ordinal)
        // The host rules the layer out in the drawer: physically off, the place kept.
        input.layerPossible = false
        frames(50)
        assertFalse(input.layered)
        input.hostBlur = 0.0
        frames(400)
        assertEquals(BlurMode.NATIVE, h.mode)
        assertEquals(0, h.forcedModes)
    }

    @Test
    fun aFlickToRecentsLeavesTheLayerBeforeTheCardsShow() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(300)
        assertEquals(BlurMode.LAYERED, h.mode)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        cardsWanted = true
        var blurredCards = 0
        val end = now + 500_000_000L
        while (now < end) {
            frames(8)
            if (input.cardsVisible > Home.EPSILON && input.layered) blurredCards++
        }
        assertTrue("cards under the layer for $blurredCards frames", blurredCards <= 1)
        // Behind and Native are the same place for the adapter (the window's background blur).
        assertNotEquals(BlurMode.LAYERED, h.mode)
    }

    @Test
    fun anEarlyReleaseToRecentsFadesTheIconsAsAHeldOneDoes() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(100)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        cardsWanted = true
        frames(100)
        val a = h.alpha.value(t)
        assertTrue("icons at $a 100ms after the release", a in 0.2..0.95)
        assertFalse("cards wait for the fade", h.cardsMayEnter)
        frames(400)
        assertEquals(Content.CARDS, h.content)
        assertTrue(h.cardsMayEnter)
        assertNotEquals(BlurMode.LAYERED, h.mode)
    }

    @Test
    fun aReleaseToAnotherTaskLetsItsCardInAtOnce() {
        underApp()
        // A shallow diagonal flick: not "likely a new task" under the finger, NEW_TASK at the release.
        send(Ev.APP_SWIPE_START, task = 1)
        frames(100)
        assertTrue("icons peek under the swipe", h.alpha.value(t) > 0.1)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.NEW_TASK.ordinal)
        cardsWanted = true
        assertTrue("the neighbour does not wait for a fade", h.cardsMayEnter)
        frames(16)
        assertEquals(0.0, h.alpha.value(t), 0.0)
        frames(300)
        assertTrue(h.cardsMayEnter)
    }

    @Test
    fun theBlurIsOursUnderASwipeAndClearsGoingHome() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(100)
        assertTrue(h.ownsBlur)
        assertEquals(1.0, input.blur, 0.0)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        input.hostAlpha = 1.0
        frames(150)
        assertTrue("clearing", input.blur in 0.1..0.9)
        // The host's depth clears too.
        input.hostBlur = 0.0
        frames(300)
        assertEquals(0.0, input.blur, 0.0)
        assertFalse(h.ownsBlur)
        assertEquals(0, h.forcedBlurHandbacks)
    }

    @Test
    fun launchesAndStatesStayTheHosts() {
        input.hostAlpha = 1.0
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        frames(20)
        send(Ev.LAUNCH_REQUESTED, arg = 3)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        frames(100)
        assertFalse(h.ownsAlpha)
        assertTrue(h.cardsMayEnter)
        send(Ev.STATE_SETTLED, arg = LauncherState.ALL_APPS.ordinal)
        frames(20)
        assertFalse(h.ownsAlpha)
    }

    @Test
    fun animationsOffJumps() {
        h.clock.animationScale = 0.0
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(10)
        assertEquals(1.0, h.alpha.value(t), 0.0)
    }

    @Test
    fun aLaunchZoomsHomeOutAndACloseBringsItBackIn() {
        input.hostAlpha = 1.0
        send(Ev.INIT, arg = LauncherState.NORMAL.ordinal)
        frames(20)
        assertFalse(h.ownsScale)
        send(Ev.LAUNCH_REQUESTED, arg = 3)
        send(Ev.LAUNCH_STARTED, task = 1, flag = true)
        assertTrue("taken with the event", h.ownsScale)
        frames(150)
        assertTrue(input.scaleShown in 0.9..0.99)
        frames(900)
        assertEquals(Home.AWAY_SCALE, input.scaleShown, 2e-3)
        send(Ev.FLIGHT_END_REQUESTED, task = 1)
        send(Ev.LAUNCH_ENDED, task = 1)
        send(Ev.LEASH_ATTACHED, task = 1)
        frames(50)
        // Covered: Nothing's state sits at BACKGROUND_APP's scale meanwhile.
        input.hostScale = 0.72
        send(Ev.APP_SWIPE_START, task = 1)
        assertEquals(HomeDemand.PEEK, h.director.demand)
        frames(200)
        assertEquals(Home.AWAY_SCALE, input.scaleShown, 2e-3)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        input.hostScale = 1.0
        input.hostAlpha = 1.0
        frames(433)
        assertTrue("95% home at ≈433ms: ${input.scaleShown}", input.scaleShown in 0.991..0.996)
        frames(600)
        assertFalse(h.ownsScale)
        assertEquals(0, h.forcedScaleHandbacks)
        // Every frame within the springs' speed: no jump anywhere along the way.
        assertTrue("max step $maxScaleStep", maxScaleStep < 0.01)
    }

    @Test
    fun aSwipeUpFromHomeWhileComingHomeIsTheStatesAtOnce() {
        underApp()
        frames(20)
        assertTrue(h.ownsScale)
        assertEquals(Home.AWAY_SCALE, h.scale.value(t), 0.0)
        send(Ev.APP_SWIPE_START, task = 1)
        frames(200)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.HOME.ordinal)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.GESTURE.ordinal, flag = true)
        frames(150)
        send(Ev.HOME_SWIPE_START)
        assertEquals(HomeDemand.PASS_THROUGH, h.director.demand)
        assertFalse("handed back with the event", h.ownsScale)
    }

    @Test
    fun overviewKeepsTheScaleAndHomeZoomsInFromIt() {
        underApp()
        send(Ev.APP_SWIPE_START, task = 1)
        frames(300)
        send(Ev.PAUSE_CHANGED, flag = true)
        cardsWanted = true
        frames(450)
        send(Ev.RECENTS_ATTACHED, flag = true)
        send(Ev.SWIPE_RELEASE)
        send(Ev.END_TARGET, arg = EndTarget.RECENTS.ordinal)
        send(Ev.STATE_SETTLED, arg = LauncherState.OVERVIEW.ordinal)
        input.hostScale = 1.0
        frames(300)
        assertTrue(h.ownsScale)
        assertEquals(Home.AWAY_SCALE, h.scale.value(t), 1e-3)
        // The last card cleared: overview → home zooms in with the fade.
        cardsWanted = false
        send(Ev.STATE_TRANSITION, arg = LauncherState.NORMAL.ordinal)
        assertEquals(HomeDemand.HOME, h.director.demand)
        frames(100)
        assertTrue(input.scaleShown in 0.9..0.99)
        frames(1000)
        assertFalse(h.ownsScale)
        assertEquals(0, h.forcedScaleHandbacks)
    }

    @Test
    fun aPredictiveBackKeepsHomeBackUntilItsCloseComesHome() {
        underApp()
        send(Ev.BACK_DRAG_START)
        frames(300)
        assertTrue(h.ownsScale)
        assertEquals(Home.AWAY_SCALE, h.scale.value(t), 0.0)
        send(Ev.BACK_COMMIT)
        send(Ev.CLOSE_STARTED, task = 1, arg = CloseKind.BACK.ordinal, flag = true)
        input.hostAlpha = 1.0
        assertEquals(HomeDemand.HOME, h.director.demand)
        frames(1000)
        assertFalse(h.ownsScale)
        assertEquals(0, h.forcedScaleHandbacks)
    }

    @Test
    fun parkedUnderAnAppJumps() {
        underApp()
        assertTrue(h.director.covered)
        assertEquals(HomeDemand.PARKED, h.director.demand)
        assertEquals(Home.AWAY_SCALE, h.scale.value(t), 0.0)
    }

    private companion object {
        const val FRAME = 8_333_333L
    }
}
