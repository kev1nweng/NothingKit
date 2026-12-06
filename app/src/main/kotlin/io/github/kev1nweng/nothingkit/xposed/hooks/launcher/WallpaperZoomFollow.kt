package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Resources
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Zooms the workspace and hotseat with the wallpaper during Nothing's app launch / going home zoom
 * (`LauncherContentAnimManager`, `y8.l`), and the home screen under a swipe ([HomePeek]).
 *
 * The launcher hands its depth to `WallpaperManager.setWallpaperZoomOut`; WindowManager scales the
 * wallpaper window by `lerp(config_wallpaperMinScale, config_wallpaperMaxScale, 1 − zoom)` (1.0 /
 * 1.1 here) about the display center (`WallpaperController.zoomOutToScale`,
 * `WindowState.updateSurfacePosition`), so relative to home the wallpaper is at
 * `scale(zoom) / scale(0)`: 0.936 at BACKGROUND_APP's 0.7. Nothing instead springs the views to
 * 0.95 on their own clock.
 *
 * Away from home (a launch, a swipe's home screen) each view's scale (Nothing's property, an index
 * of the multi-scale factory) is set from every zoom the launcher sends, about the display center,
 * at [ICON_DEPTH] × the wallpaper's distance from 1: the icons sit further back than the wallpaper
 * (0.87 at BACKGROUND_APP), like iOS's home screen behind an app. Following the wallpaper's 6%
 * alone, going home barely read as a zoom, and most of it was over in the depth's first 100ms
 * while the window flew home. Going home they come forward from where they are on the window's
 * own release spring stretched by [HOME_STRETCH] (95% at ≈280ms, the window's at 216ms): an
 * easeOutCubic read as nearly linear, with no settle at its end.
 *
 * The scale is [HomeScalePresenter]'s: following [HomeScalePresenter.hold]s it and [end] releases
 * it to the launcher's state. Neither this nor Nothing's zoom (`y8.w`, whose call is skipped)
 * writes the state's index any more: a follower outliving its transition (the home curve ended,
 * the depth never quite 0) kept writing it from the depth while a swipe up from home ran
 * HINT_STATE on the same index, every frame. A follower is over once its home curve ends; a
 * depth rising meanwhile (a swipe up from home right after closing an app) is the launcher's
 * state again, and the presenter carries the scale's speed across the hand-over.
 */
internal object WallpaperZoomFollow {
    /** How much further back than the wallpaper the icons sit (scale distance from 1). */
    private const val ICON_DEPTH = 2f

    /**
     * Going home the icons run the window's release spring ([LauncherAnimExpoHook.homeReleaseRate])
     * this much slower: started with the window, still settling after it lands.
     */
    private const val HOME_STRETCH = 1.3f

    /** Views following the wallpaper and the scale each came home from; main thread. */
    private val targets = HashMap<View, Float>()

    /** Last zoom sent to the wallpaper; main thread. */
    private var zoom = 0f

    /** Whether the running zoom goes back to home (Nothing's scale target 1). */
    private var towardHome = false

    /** Whether the zoom left 0 since following started (a launch starts at 0). */
    private var zoomedOut = false

    private const val IOS_ICON_SCALE = 0.88f
    private const val BACKGROUND_DEPTH = 0.7f
    /** At rest for a release home, waiting for Nothing's zoom home to start ([restForLanding]). */
    private var landing = false

    /** The icons coming forward going home. */
    private var home: ValueAnimator? = null

    private val minScale by lazy { systemFloat("config_wallpaperMinScale", 1f) }
    private val maxScale by lazy { systemFloat("config_wallpaperMaxScale", 1.1f) }

    private fun systemFloat(name: String, default: Float): Float = runCatching {
        val res = Resources.getSystem()
        res.getFloat(res.getIdentifier(name, "dimen", "android"))
    }.getOrDefault(default)

    /**
     * The icons' scale at [zoom]: the wallpaper's relative to home (zoom 0), or with
     * [FluidWindowHook] iOS's: the wallpaper stays put and the icons shrink to 0.88 at
     * BACKGROUND_APP's depth (0.7).
     */
    fun scaleFor(zoom: Float): Float {
        if (FluidWindowHook.active) return 1f - (1f - IOS_ICON_SCALE) * (zoom / BACKGROUND_DEPTH).coerceIn(0f, 1f)
        fun s(z: Float) = minScale + (maxScale - minScale) * (1f - z)
        return s(zoom.coerceIn(0f, 1f)) / s(0f)
    }

    /** The icons' scale at [zoom]. */
    private fun iconScaleFor(zoom: Float) = 1f - ICON_DEPTH * (1f - scaleFor(zoom))

    fun install(ctx: HookContext) {
        val setZoom = android.app.WallpaperManager::class.java
            .getMethod("setWallpaperZoomOut", android.os.IBinder::class.java, Float::class.javaPrimitiveType)
        ctx.module.hook(setZoom).intercept { chain ->
            val z = chain.getArg(1) as Float
            // iOS doesn't zoom the wallpaper with app launches / going home. Always 0, not only
            // while following: the wallpaper jumped to the live depth when following ended mid-way
            // (a swipe up from home right after closing an app).
            val result = if (FluidWindowHook.active) {
                chain.proceed(arrayOf(chain.getArg(0), 0f))
            } else {
                chain.proceed()
            }
            runCatching { onZoom(z) }.onFailure { ctx.logError("Workspace zoom follow failed", it) }
            result
        }
    }

    /** A transition zooms [view] toward [target] (Nothing's zoom, [HomePeek]): follow the wallpaper. */
    fun follow(view: View, target: Float) {
        landing = false
        val wasHome = towardHome
        towardHome = target >= 1f
        if (targets.isEmpty()) zoomedOut = zoom > 0f
        val fresh = view !in targets
        var pivotX: Float? = null
        var pivotY: Float? = null
        if (fresh) {
            // Display center in the view's own coordinates (layout positions, before transforms).
            var x = 0f
            var y = 0f
            var v: View? = view
            while (v != null) {
                x += v.left
                y += v.top
                v = v.parent as? View
            }
            val root = view.rootView
            pivotX = root.width / 2f - x
            pivotY = root.height / 2f - y
        }
        if (towardHome) {
            // From where it is drawn (mid-zoom), or where the wallpaper puts it (a fresh follow).
            val from = if (fresh) iconScaleFor(zoom) else HomeScalePresenter.shown(view)
            targets[view] = from
            HomeScalePresenter.hold(view, from, pivotX, pivotY)
            // A view joining a running zoom (the hotseat right after the workspace) keeps its clock.
            if (!wasHome || home == null) startHome()
        } else {
            home?.cancel()
            home = null
            targets[view] = 1f
            HomeScalePresenter.hold(view, iconScaleFor(zoom), pivotX, pivotY)
        }
    }

    /**
     * A swipe is released home: the window's landing rect is read from the icons right after, so
     * they are at rest (scale 1) until the zoom home takes them from where they are drawn.
     */
    fun restForLanding() {
        home?.cancel()
        home = null
        towardHome = true
        landing = true
        for (view in targets.keys) HomeScalePresenter.hold(view, 1f)
    }

    private fun startHome() {
        home?.cancel()
        // The window's own release spring (its speed, the exponential settle), stretched.
        val spring = io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring(LauncherAnimExpoHook.homeReleaseRate() * HOME_STRETCH)
        home = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring.DURATION_MS * HOME_STRETCH).toLong()
            interpolator = android.view.animation.Interpolator { x -> spring.at(x) }
            addUpdateListener { a ->
                if (home !== a) return@addUpdateListener
                val p = a.animatedValue as Float
                for ((view, from) in targets) HomeScalePresenter.hold(view, from + (1f - from) * p)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (home !== animation) return
                    home = null
                    // Not from inside the animator's own end (re-entered it and overflowed the stack).
                    if (!cancelled && towardHome) main.post { if (home == null && towardHome) end() }
                }
            })
            start()
        }
    }

    private fun onZoom(z: Float) {
        val rising = z > zoom + 1e-4f
        zoom = z
        if (targets.isEmpty()) return
        if (towardHome) {
            // Home is reached by the home curve, never by the depth. A depth rising meanwhile, or
            // after it (the curve over, its end not yet run), is the launcher's state: a swipe up
            // from home. The presenter takes the scale from where it is drawn.
            if ((home == null && !landing) || (rising && z >= HANDOFF_MIN_ZOOM)) {
                LauncherTrace.log { "zoom to state at $z running=${home != null}" }
                end()
            }
            return
        }
        val scale = iconScaleFor(z)
        for (view in targets.keys) HomeScalePresenter.hold(view, scale)
        if (z > 0f) zoomedOut = true
        // Back at home by a gesture that skipped Nothing's zoom.
        else if (zoomedOut) end()
    }

    /** A rising zoom below this (rounding of a falling one) doesn't take over from going home. */
    private const val HANDOFF_MIN_ZOOM = 0.02f

    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var ending = false

    /** Stops following: the launcher's state has the scale again. */
    fun end() {
        if (ending) return
        ending = true
        try {
            LauncherTrace.log { "zoom end scales=${targets.keys.map { HomeScalePresenter.shown(it) }} zoom=$zoom" }
            val running = home
            home = null
            running?.cancel()
            towardHome = false
            landing = false
            for (view in targets.keys) HomeScalePresenter.release(view)
            targets.clear()
        } finally {
            ending = false
        }
    }
}
