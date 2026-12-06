package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.util.FloatProperty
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
    val holdsOneLayer get() = active && (target > 0f || shown > 0f)

    /** Time (ms) until the icons are out, 0 when they are or are not fading out. */
    fun outInMs(): Long = if (active && target == 0f && phase > 0f) (phase * FADE_MS).toLong() else 0L

    /** Whether the icons are written by the gesture. */
    var active = false
        private set


    private var workspaceScale: FloatProperty<*>? = null
    private var hotseatScale: FloatProperty<*>? = null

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
        runCatching {
            val utils = ctx.findClass("com.android.launcher3.LauncherAnimUtils")
            fun property(name: String): FloatProperty<*>? {
                val f = utils.getField(name).get(null) ?: return null
                return f.javaClass.getMethod("get", Integer::class.java).invoke(f, SCALE_INDEX) as? FloatProperty<*>
            }
            workspaceScale = property("WORKSPACE_SCALE_PROPERTY_FACTORY")
            hotseatScale = property("HOTSEAT_SCALE_PROPERTY_FACTORY")
        }.onFailure { ctx.logError("Home peek: icons won't zoom with the wallpaper during the gesture", it) }
    }

    /** A swipe up from an app started over [launcher] (its [workspace] and [hotseat]). */
    fun begin(launcher: Any?, workspace: View?, hotseat: View?) {
        stop()
        val activity = launcher as? android.app.Activity ?: return
        views = listOfNotNull(workspace, hotseat)
        if (views.isEmpty()) return
        LauncherAnimExpoHook.cancelFade(views)
        // Zoomed out with the wallpaper (Nothing's own zoom only starts at the release).
        workspace?.let { v -> workspaceScale?.let { WallpaperZoomFollow.follow(v, it, AWAY_SCALE) } }
        hotseat?.let { v -> hotseatScale?.let { WallpaperZoomFollow.follow(v, it, AWAY_SCALE) } }
        shown = views.minOf { it.alpha }
        phase = shown
        attached = false
        tip = false
        leaving = false
        target = 1f
        lastFrame = 0L
        active = true
        decor = activity.window?.decorView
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
     * The gesture was released toward [endTarget] (a `GestureEndTarget` name). Returns the icons'
     * alpha at the release, null if the gesture didn't write them.
     */
    fun release(endTarget: String?): Float? {
        LauncherTrace.log { "peek release $endTarget active=$active shown=$shown" }
        if (!active) return null
        val alpha = shown
        if (endTarget == "HOME") {
            stop()
            // The window's landing rect is read from the icon as it is now: unzoomed, as Nothing
            // has it at a release (its zoom starts after, and follows the wallpaper from here).
            WallpaperZoomFollow.end()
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
        target = if (attached || tip) 0f else 1f
        LauncherTrace.log { "peek target=$target attached=$attached tip=$tip" }
        outFramed = false
        decor?.postInvalidateOnAnimation()
    }

    private fun step() {
        if (!active) return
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
        leaving = false
        observer?.let { if (it.isAlive) it.removeOnPreDrawListener(preDraw) }
        decor?.viewTreeObserver?.let { if (it.isAlive) it.removeOnPreDrawListener(preDraw) }
        observer = null
        decor = null
        views = emptyList()
    }

    /** Nothing's index of its launch / home zoom in the views' multi-scale properties. */
    private const val SCALE_INDEX = 2

    /** Any Nothing scale target below 1: [WallpaperZoomFollow] then follows away from home. */
    private const val AWAY_SCALE = 0.95f
}
