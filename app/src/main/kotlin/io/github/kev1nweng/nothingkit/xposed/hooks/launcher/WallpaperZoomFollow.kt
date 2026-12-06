package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.res.Resources
import android.util.FloatProperty
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Makes the workspace and hotseat zoom exactly with the wallpaper during Nothing's app launch /
 * going home zoom (`LauncherContentAnimManager`, `y8.l`).
 *
 * The launcher hands its depth to `WallpaperManager.setWallpaperZoomOut`; WindowManager scales the
 * wallpaper window by `lerp(config_wallpaperMinScale, config_wallpaperMaxScale, 1 − zoom)` (1.0 /
 * 1.1 here) about the display center (`WallpaperController.zoomOutToScale`,
 * `WindowState.updateSurfacePosition`), so relative to home the wallpaper is at
 * `scale(zoom) / scale(0)`: 0.936 at BACKGROUND_APP's 0.7. Nothing instead springs the views to
 * 0.95 on their own clock. While its zoom runs, each view's scale (Nothing's property, an index of
 * the multi-scale factory) is set from every zoom the launcher sends, about the display center.
 */
internal object WallpaperZoomFollow {
    private class Target(val property: FloatProperty<View>, val pivotSet: Boolean, val pivotX: Float, val pivotY: Float)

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

    fun install(ctx: HookContext) {
        val setZoom = android.app.WallpaperManager::class.java
            .getMethod("setWallpaperZoomOut", android.os.IBinder::class.java, Float::class.javaPrimitiveType)
        ctx.module.hook(setZoom).intercept { chain ->
            val z = chain.getArg(1) as Float
            // iOS doesn't zoom the wallpaper with app launches / going home.
            val result = if (FluidWindowHook.active && targets.isNotEmpty()) {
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
        towardHome = target >= 1f
        if (targets.isEmpty()) zoomedOut = zoom > 0f
        if (view !in targets) {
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
        targets[view]?.property?.setValue(view, scaleFor(zoom))
    }

    private fun onZoom(z: Float) {
        zoom = z
        if (targets.isEmpty()) return
        val scale = scaleFor(z)
        for ((view, target) in targets) target.property.setValue(view, scale)
        if (z > 0f) zoomedOut = true
        // Back at home: by Nothing's zoom, or by a gesture that skipped it.
        else if (towardHome || zoomedOut) end()
    }

    /** Stops following: scale 1 and the views' own pivots back. */
    fun end() {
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
