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
 * With [FluidWindowHook] none of the above: the icons only get iOS's targets (0.88 behind an app,
 * 0.95 while a swipe's verdict is the switcher, 1 at home) and run iOS's own home screen spring
 * to them ([IOS_RESPONSE] / [IOS_DAMPING], not the window's, not the depth); following ends when
 * they settle home, or when a state drag starts (a swipe up from home) while they come home.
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

    /** iOS's home screen scale behind an app (`homeScreenScaleInApplication`). */
    private const val IOS_ICON_SCALE = 0.88f

    /** iOS's home screen scale in the app switcher (`homeScreenScaleInSwitcher`). */
    private const val IOS_SWITCHER_SCALE = 0.95f

    /**
     * iOS's home screen scale spring (`SBFluidSwitcherAnimationSettings.homeScreenScaleSettings`,
     * Face ID devices): its own, slower than the window's (0.24 open / 0.336 close), started with
     * it: from rest 95% there at ≈433ms, ≈180ms after a closing window lands, with a slight settle.
     */
    private const val IOS_RESPONSE = 0.7
    private const val IOS_DAMPING = 0.88

    /**
     * Going home: a quicker start on the same damping, handing over to an exponential tail
     * ([HomeScalePresenter] `accelTail`) so 95% is still at ≈433ms and the end eases out like an
     * easeOutExpo (99% ≈630ms) instead of the spring's near-linear stop.
     */
    private const val HOME_RESPONSE = 0.58

    /** With [FluidWindowHook]: targets on iOS's spring instead of following the depth. */
    private val ios get() = FluidWindowHook.active

    /** Whether a swipe's verdict is the app switcher (recents or Nothing's small-window tip). */
    private var switcher = false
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
        // A swipe up from home (or any state drag) while the icons come home: the launcher's
        // state has them again, from where they are drawn.
        runCatching {
            val controller = ctx.findClass("com.android.launcher3.touch.AbstractStateChangeTouchController")
            controller.declaredMethods.filter { it.name == "onDragStart" }.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    if (ios && towardHome && targets.isNotEmpty()) {
                        LauncherTrace.log { "zoom to state: drag" }
                        end()
                    }
                    chain.proceed()
                }
            }
        }.onFailure { ctx.logError("Icons coming home keep their zoom under a state drag", it) }
    }

    /** A transition zooms [view] toward [target] (Nothing's zoom, [HomePeek]): follow the wallpaper. */
    fun follow(view: View, target: Float) {
        // M4: the director's HomeScale decides (trace flag `m`).
        if (DirectorDrive.on) return
        landing = false
        if (ios) {
            followIos(view, target)
            return
        }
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
        if (DirectorDrive.on) {
            DirectorDrive.restForLanding()
            return
        }
        if (ios) {
            // Already heading home on its spring: only the landing read needs it at rest.
            towardHome = true
            landing = true
            for (view in targets.keys) holdIos(view, 1f, null, null)
            return
        }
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
        if (ios) {
            // The depth says nothing about the icons here: it moves with the window (and rises
            // briefly at a release home). A drag of the launcher's state ends going home instead
            // ([install]).
            if (towardHome) {
                return
            } else if (z > 0f) {
                zoomedOut = true
                peakZoom = maxOf(peakZoom, z)
                // Going home by a state change that skips Nothing's zoom (overview → home: the
                // last card cleared, the home key): its depth falls over ≈200ms. Waiting for 0
                // held the icons at 0.88 through it and then handed them to the state's quick
                // spring, a 12% jump in ≈100ms; they go home on iOS's spring from the start of
                // the fall instead. Not under a swipe (its window carries the depth).
                if (!HomePeek.active && z < peakZoom - FALL_START) goHome()
            } else if (zoomedOut && !HomePeek.active) {
                // Back at home by a state change that skipped Nothing's zoom (overview → home).
                // Not under a swipe: one started right after a launch sees the launcher stop
                // then (depth reset to 0), and releasing the icons to the state showed them at
                // BACKGROUND_APP's 0.72 under the gesture, then bouncing back at the release.
                goHome()
            }
            return
        }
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

    /** The highest zoom since the icons zoomed out ([onZoom], iOS). */
    private var peakZoom = 0f

    /** A fall of the zoom this far below its peak is a state change toward home. */
    private const val FALL_START = 0.1f

    /** iOS: the icons go home on iOS's home spring, as a close's do; following ends there. */
    private fun goHome() {
        towardHome = true
        LauncherTrace.log { "zoom home by state at $zoom" }
        for (view in targets.keys.toList()) holdIos(view, 1f, null, null)
    }

    /** A rising zoom below this (rounding of a falling one) doesn't take over from going home. */
    private const val HANDOFF_MIN_ZOOM = 0.02f

    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var ending = false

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

    /**
     * iOS: the scale only gets a target (0.88 behind an app, 0.95 in the switcher, 1 at home) and
     * [HomeScalePresenter] runs iOS's spring to it, retargeted with its speed kept; the depth only
     * drives the blur.
     */
    private fun followIos(view: View, target: Float) {
        val fresh = view !in targets
        if (targets.isEmpty()) {
            zoomedOut = zoom > 0f
            peakZoom = zoom
            switcher = false
        }
        towardHome = target >= 1f
        targets[view] = 1f
        val pivot = if (fresh) displayCenter(view) else null
        holdIos(view, if (towardHome) 1f else awayScale(), pivot?.first, pivot?.second)
    }

    private fun awayScale() = if (switcher) IOS_SWITCHER_SCALE else IOS_ICON_SCALE

    private fun holdIos(view: View, value: Float, pivotX: Float?, pivotY: Float?) {
        // Home: following is over once the icons have settled there.
        val done: (() -> Unit)? = if (value >= 1f) ({ if (towardHome) end() }) else null
        val home = value >= 1f
        HomeScalePresenter.hold(
            view, value, pivotX, pivotY, if (home) HOME_RESPONSE else IOS_RESPONSE, IOS_DAMPING, done,
            accelTail = home,
        )
    }

    /** The icons' drawn scale while iOS's zoom holds them (about the display center), else null. */
    fun iconScale(): Float? = if (DirectorDrive.on) DirectorDrive.iconScale() else if (ios) targets.keys.firstOrNull()?.let { HomeScalePresenter.shown(it) } else null

    /** Where [iconScale] will be at [timeNanos] (uptime), while the icons head home; else null. */
    fun iconScaleAt(timeNanos: Long): Float? =
        if (DirectorDrive.on) DirectorDrive.iconScaleAt(timeNanos) else if (ios && towardHome) targets.keys.firstOrNull()?.let { HomeScalePresenter.predict(it, timeNanos) } else null

    /** A swipe's verdict changed: the app switcher ([on]: recents, the small-window tip) or not. */
    fun setSwitcher(on: Boolean) {
        if (DirectorDrive.on || !ios || switcher == on) return
        switcher = on
        if (towardHome) return
        for (view in targets.keys) holdIos(view, awayScale(), null, null)
    }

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
            switcher = false
            for (view in targets.keys) HomeScalePresenter.release(view)
            targets.clear()
        } finally {
            ending = false
        }
    }
}
