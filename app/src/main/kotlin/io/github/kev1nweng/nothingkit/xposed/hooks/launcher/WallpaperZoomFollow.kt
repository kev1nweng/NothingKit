package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Resources
import android.util.FloatProperty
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
 */
internal object WallpaperZoomFollow {
    private class Target(val property: FloatProperty<View>, val pivotSet: Boolean, val pivotX: Float, val pivotY: Float) {
        /** Scale when the zoom toward home started. */
        var from = 1f
    }

    /** How much further back than the wallpaper the icons sit (scale distance from 1). */
    private const val ICON_DEPTH = 2f

    /**
     * Going home the icons run the window's release spring ([LauncherAnimExpoHook.homeReleaseRate])
     * this much slower: started with the window, still settling after it lands.
     */
    private const val HOME_STRETCH = 1.3f

    /** Views following the wallpaper; main thread. */
    private val targets = HashMap<View, Target>()

    /** Last zoom sent to the wallpaper; main thread. */
    private var zoom = 0f

    /** Whether the running zoom goes back to home (Nothing's scale target 1). */
    private var towardHome = false

    /** Whether the zoom left 0 since following started (a launch starts at 0). */
    private var zoomedOut = false

    private const val IOS_ICON_SCALE = 0.88f
    private const val BACKGROUND_DEPTH = 0.7f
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

    /** Nothing started zooming [view] toward [target] with [property]: follow the wallpaper instead. */
    @Suppress("UNCHECKED_CAST")
    fun follow(view: View, property: FloatProperty<*>, target: Float) {
        val wasHome = towardHome
        towardHome = target >= 1f
        if (targets.isEmpty()) zoomedOut = zoom > 0f
        val fresh = view !in targets
        if (fresh) {
            targets[view] = Target(property as FloatProperty<View>, view.isPivotSet, view.pivotX, view.pivotY)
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
            view.pivotX = root.width / 2f - x
            view.pivotY = root.height / 2f - y
        }
        val t = targets[view] ?: return
        if (towardHome) {
            // From where it is (mid-zoom), or where the wallpaper puts it (a fresh follow).
            t.from = if (fresh) iconScaleFor(zoom) else (t.property.get(view) ?: iconScaleFor(zoom))
            t.property.setValue(view, t.from)
            // A view joining a running zoom (the hotseat right after the workspace) keeps its clock.
            if (!wasHome || home == null) startHome()
        } else {
            home?.cancel()
            home = null
            t.property.setValue(view, iconScaleFor(zoom))
        }
    }

    private fun startHome() {
        home?.cancel()
        // The window's own release spring (its speed, the exponential settle), stretched.
        val spring = io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring(LauncherAnimExpoHook.homeReleaseRate() * HOME_STRETCH)
        home = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring.DURATION_MS * HOME_STRETCH).toLong()
            interpolator = android.view.animation.Interpolator { x -> spring.at(x) }
            addUpdateListener { a ->
                val p = a.animatedValue as Float
                for ((view, target) in targets) target.property.setValue(view, target.from + (1f - target.from) * p)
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

    /**
     * Where each view was when a transition took over from the zoom toward home, over the depth's
     * scale: decays over [HANDOFF_MS] (the two curves differ by a few percent).
     */
    private var handoff: Map<View, Float> = emptyMap()
    private var handoffStart = 0L
    private const val HANDOFF_MS = 120f

    private fun onZoom(z: Float) {
        val rising = z > zoom + 1e-4f
        zoom = z
        if (targets.isEmpty()) return
        val running = home
        if (running != null) {
            // Another transition zooms out again while the icons come home (a swipe up from home
            // right after closing an app): follow the depth from here instead of pulling toward 1.
            if (!rising || z < HANDOFF_MIN_ZOOM) return
            home = null
            running.cancel()
            towardHome = false
            handoff = targets.entries.associate { (v, t) -> v to ((t.property.get(v) ?: 1f) - iconScaleFor(z)) }
            handoffStart = android.os.SystemClock.uptimeMillis()
            LauncherTrace.log { "zoom handoff at $z" }
        }
        val scale = iconScaleFor(z)
        val decay = if (handoff.isEmpty()) 0f
        else kotlin.math.exp(-(android.os.SystemClock.uptimeMillis() - handoffStart) / HANDOFF_MS)
        if (decay < 0.01f) handoff = emptyMap()
        for ((view, target) in targets) target.property.setValue(view, scale + (handoff[view] ?: 0f) * decay)
        if (z > 0f) zoomedOut = true
        // Back at home by a gesture that skipped Nothing's zoom.
        else if (towardHome || zoomedOut) end()
    }

    /** A rising zoom below this (rounding of a falling one) doesn't take over from going home. */
    private const val HANDOFF_MIN_ZOOM = 0.02f

    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var ending = false

    /** Stops following: scale 1 and the views' own pivots back. */
    fun end() {
        if (ending) return
        ending = true
        try {
            endInternal()
        } finally {
            ending = false
        }
    }

    private fun endInternal() {
        LauncherTrace.log { "zoom end scales=${targets.map { (v, t) -> t.property.get(v) }} zoom=$zoom" }
        val running = home
        home = null
        running?.cancel()
        handoff = emptyMap()
        for ((view, target) in targets) {
            target.property.setValue(view, 1f)
            if (!target.pivotSet) view.resetPivot()
            else {
                view.pivotX = target.pivotX
                view.pivotY = target.pivotY
            }
        }
        targets.clear()
    }
}
