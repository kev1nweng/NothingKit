package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import android.view.ViewTreeObserver
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The home screen behind a swipe up from an app, the way iOS shows it: the workspace and hotseat
 * stay visible (blurred and zoomed out with the wallpaper) under the shrinking window instead of
 * being hidden until the gesture resolves, and fade out only while the gesture's verdict is
 * somewhere else: recents (the cards attached to the window, `onAttachedToWindowStateUpdated`) or
 * Nothing's small window (its tip shown). Released home, the icons are already there and only the
 * blur and the zoom play out, from the first frame.
 *
 * Nothing hides them for the gesture in several ways: the BACKGROUND_APP state's visible elements
 * (applied when the gesture starts the launcher), `LauncherContentAnimManager.e()` past the tip's
 * threshold, and the launch fade (0.5) when the gesture interrupts a launch. Rather than chase
 * each writer, the alpha is written on every pre-draw while the gesture runs (after the frame's
 * animations, before it draws). Main thread.
 */
internal object HomePeek {
    /**
     * Fade in / out time (ms) for a change of verdict, eased in and out (smoothstep). The one-layer
     * blur (SurfaceFlinger's, over icons and wallpaper) stays on until the icons are out
     * ([holdsOneLayer]), so they fade in the same blur; meanwhile the tip and the cards, drawn in
     * the same window, are blurred too: kept short.
     */
    private const val FADE_MS = 250f

    private var views: List<View> = emptyList()
    private var decor: View? = null
    private var observer: ViewTreeObserver? = null

    /** The alpha written to [views] and the one it moves toward. */
    private var shown = 0f
    private var target = 1f

    /** Linear phase of the fade; [shown] is its smoothstep. */
    private var phase = 0f
    private var lastFrame = 0L

    private var attached = false
    private var tip = false

    /** Released somewhere other than home: fading out, then done. */
    private var leaving = false

    /**
     * Whether the icons still need the one-layer blur: they are shown or not yet faded out.
     * [LauncherBlurGate] leaves it for the tip or the cards only after.
     */
    val holdsOneLayer get() = DirectorDrive.holdsOneLayer() ?: (active && (target > 0f || shown > 0f) || homeRelease)

    /**
     * Released home, until the swipe home is over: the icons stay on the one-layer blur though
     * RecentsView is still visible (alpha > 0 under a swipe slower than adb's). Leaving it at the
     * release swapped the icons' blur for their own Gaussian `RenderEffect` (a flash as the close
     * began) and took the flying icon off its lifted layer, so it landed without the genie's mask
     * (its position jumped as it settled). [LauncherBlurGate] ends it once RecentsView is gone.
     */
    var homeRelease = false
        private set

    private val endHomeRelease = Runnable { homeRelease = false }
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** The swipe home is over (RecentsView gone). */
    fun homeReleaseDone() {
        if (!homeRelease) return
        homeRelease = false
        main.removeCallbacks(endHomeRelease)
    }

    /** Time (ms) until the icons are out, 0 when they are or are not fading out. */
    fun outInMs(): Long = when {
        !active -> 0L
        // A verdict away from home waiting to settle ([AWAY_SETTLE_MS]): then the whole fade.
        target == 1f && (attached || tip) -> AWAY_SETTLE_MS + FADE_MS.toLong()
        target == 0f && phase > 0f -> (phase * FADE_MS).toLong()
        else -> 0L
    }

    /** Whether the icons are written by the gesture. */
    var active = false
        private set


    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        step()
        true
    }

    fun install(ctx: HookContext) {
        val factory = ctx.findClass("com.android.quickstep.BaseActivityInterface\$DefaultAnimationFactory")
        ctx.module.hook(factory.getMethod("onAttachedToWindowStateUpdated", Boolean::class.javaPrimitiveType)).intercept { chain ->
            val result = chain.proceed()
            if (active && !leaving) {
                attached = chain.getArg(0) as Boolean
                retarget()
            }
            result
        }
    }

    /** A swipe up from an app started over [launcher] (its [workspace] and [hotseat]). */
    fun begin(launcher: Any?, workspace: View?, hotseat: View?) {
        stop()
        homeReleaseDone()
        val activity = launcher as? android.app.Activity ?: return
        views = listOfNotNull(workspace, hotseat)
        if (views.isEmpty()) return
        LauncherAnimExpoHook.cancelFade(views)
        // Zoomed out with the wallpaper (Nothing's own zoom only starts at the release).
        workspace?.let { WallpaperZoomFollow.follow(it, AWAY_SCALE) }
        hotseat?.let { WallpaperZoomFollow.follow(it, AWAY_SCALE) }
        shown = views.minOf { it.alpha }
        phase = shown
        attached = false
        tip = false
        leaving = false
        target = 1f
        lastFrame = 0L
        active = true
        decor = activity.window?.decorView
        DirectorDrive.begin(launcher, workspace)
        observer = decor?.viewTreeObserver?.also { it.addOnPreDrawListener(preDraw) }
        decor?.postInvalidateOnAnimation()
        LauncherTrace.log { "peek begin alpha=$shown" }
    }

    /** Nothing's small-window tip shows or hides. */
    fun setTip(shown: Boolean) {
        if (!active || leaving) return
        tip = shown
        retarget()
    }

    /**
     * A verdict away from home (the cards attached, the small-window tip) acts only once it has
     * held for this long; back home acts at once. Nothing decides both on every move from the
     * finger's height and speed, so a hand slowing near a threshold flips them within a few
     * frames (cards attached for ≈120ms, the tip on and off in one): each flip faded the icons
     * out and in, switched the one-layer blur (RackDefocus ↔ the icons' own Gaussian) and
     * retargeted the zoom, and the home screen flickered.
     */
    private const val AWAY_SETTLE_MS = 150L

    /** [homeRelease] ends by then anyway. */
    private const val HOME_RELEASE_MAX_MS = 2000L

    private val applyAway = Runnable {
        if (active && !leaving && (attached || tip)) apply(true)
    }

    /**
     * The gesture was released toward [endTarget] (a `GestureEndTarget` name). Returns the icons'
     * alpha at the release, null if the gesture didn't write them.
     */
    fun release(endTarget: String?): Float? {
        LauncherTrace.log { "peek release $endTarget active=$active shown=$shown" }
        if (!active) return null
        // Back for the release's floating icon to hide again in the same call (no frame drawn).
        if (endTarget == "HOME") ClosingIconHide.restore()
        val alpha = shown
        if (DirectorDrive.on) {
            // The director's: it keeps the icons until the host shows the same.
            if (endTarget == "HOME") {
                homeRelease = true
                main.removeCallbacks(endHomeRelease)
                main.postDelayed(endHomeRelease, HOME_RELEASE_MAX_MS)
                WallpaperZoomFollow.restForLanding()
            }
            return alpha
        }
        if (endTarget == "HOME") {
            stop()
            homeRelease = true
            main.removeCallbacks(endHomeRelease)
            main.postDelayed(endHomeRelease, HOME_RELEASE_MAX_MS)
            // The window's landing rect is read from the icon right after: unzoomed, as Nothing
            // has it at a release (its zoom starts after, from where the icons are drawn).
            WallpaperZoomFollow.restForLanding()
        } else {
            // Behind the app or the cards from here on: out, then Nothing's state has them.
            leaving = true
            target = 0f
            decor?.postInvalidateOnAnimation()
        }
        return alpha
    }

    private var outFramed = false

    private fun retarget() {
        val away = attached || tip
        val d = decor
        d?.removeCallbacks(applyAway)
        if (!away || target == 0f || d == null) apply(away) else d.postDelayed(applyAway, AWAY_SETTLE_MS)
    }

    private fun apply(away: Boolean) {
        target = if (away) 0f else 1f
        WallpaperZoomFollow.setSwitcher(away)
        LauncherTrace.log { "peek target=$target attached=$attached tip=$tip" }
        outFramed = false
        decor?.postInvalidateOnAnimation()
    }

    private fun step() {
        if (!active) return
        if (DirectorDrive.on) {
            val a = DirectorDrive.alpha()
            if (a == null) {
                stop()
                return
            }
            shown = a
            for (v in views) show(v)
            DirectorDrive.wrote(views.first().alpha)
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0L else (now - lastFrame).coerceAtMost(32L)
        lastFrame = now
        val d = dt / FADE_MS
        phase = if (phase < target) (phase + d).coerceAtMost(target) else (phase - d).coerceAtLeast(target)
        shown = phase * phase * (3f - 2f * phase)
        for (v in views) show(v)
        if (phase != target) {
            decor?.postInvalidateOnAnimation()
        } else if (target == 0f && !outFramed) {
            // One more frame once out: the one-layer blur is left in its pre-draw.
            outFramed = true
            decor?.postInvalidateOnAnimation()
        } else if (leaving) {
            stop()
        }
    }

    /**
     * BACKGROUND_APP hides them deeper too: each workspace page's icons (its
     * `ShortcutAndWidgetContainer`, alpha 0), the hotseat (INVISIBLE), and both are moved up
     * (its translation, 112px here), which NORMAL drops at once on the release.
     */
    private fun show(v: View) {
        if (v.alpha != shown) v.alpha = shown
        if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
        if (v.translationY != 0f) v.translationY = 0f
        if (v === views.firstOrNull() && v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                val page = v.getChildAt(i) as? android.view.ViewGroup ?: continue
                for (j in 0 until page.childCount) {
                    val c = page.getChildAt(j)
                    if (c.javaClass.simpleName == "ShortcutAndWidgetContainer" && c.alpha != 1f) c.alpha = 1f
                }
            }
        }
    }

    private fun stop() {
        if (!active) return
        LauncherTrace.log { "peek stop shown=$shown" }
        active = false
        ClosingIconHide.restore()
        leaving = false
        decor?.removeCallbacks(applyAway)
        observer?.let { if (it.isAlive) it.removeOnPreDrawListener(preDraw) }
        decor?.viewTreeObserver?.let { if (it.isAlive) it.removeOnPreDrawListener(preDraw) }
        observer = null
        decor = null
        views = emptyList()
    }

    /** Any Nothing scale target below 1: [WallpaperZoomFollow] then follows away from home. */
    private const val AWAY_SCALE = 0.95f
}
