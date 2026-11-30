package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.app.Dialog
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim

/**
 * Translucent, blurred volume dialog panels.
 *
 * The volume dialog is AOSP 17's `volume.dialog.VolumeDialog` with Nothing's slider binder
 * (`NTVolumeDialogSlidersViewBinder`). AOSP's own blur path (`BlurUtils.isVolumeAndPowerBlurEnabled`,
 * gated by `Flags.blurOnMoreSurfaces`, constant false here) swaps each panel background for a
 * `LayerDrawable`, but Nothing animates the slider panel's corners (expand / collapse) only while
 * its background is a plain `GradientDrawable`. So the backgrounds stay as they are, made
 * translucent with [ALPHA], and each panel gets a `BackgroundBlurDrawable` (a SurfaceFlinger blur
 * region, drawn with SRC_OVER instead of its own SRC so it does not erase the background) as its
 * foreground, its corner radius copied from the
 * background before every draw. The expand bar's own bottom-rounded background lies inside the
 * slider panel and would double the tint, so it is cleared. With window blur off (thermal,
 * battery saver) the panels go back to opaque.
 */
object VolumeDialogBlurHook : Hook {
    override val feature = Features.VOLUME_DIALOG_BLUR

    private const val BINDER = "com.android.systemui.volume.dialog.ui.binder.VolumeDialogViewBinder"

    /** Background alpha over the blur, like the shade panel. */
    private const val ALPHA = 153

    private val PANELS = listOf(
        "volume_dialog_background",
        "ringer_buttons_background",
        "accessibility_slider_container",
        "assistant_slider_container",
    )
    private const val EXPAND_BAR = "volume_expand_bar_container"

    override fun install(ctx: HookContext) {
        val binder = ctx.findClass(BINDER)
        val bind = binder.getDeclaredMethod(
            "bind", ctx.findClass("kotlinx.coroutines.CoroutineScope"), Dialog::class.java, Boolean::class.javaPrimitiveType,
        )
        val viewRootImpl = ctx.findClass("android.view.ViewRootImpl")
        val createBlur = viewRootImpl.getMethod("createBackgroundBlurDrawable")
        val blurClass = ctx.findClass("com.android.internal.graphics.drawable.BackgroundBlurDrawable")
        val setRadius = blurClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
        val setCorner = blurClass.getMethod("setCornerRadius", Float::class.javaPrimitiveType)
        val setXfermode = blurClass.getMethod("setXfermode", android.graphics.Xfermode::class.java)
        val getViewRoot = View::class.java.getMethod("getViewRootImpl")

        ctx.module.hook(bind).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val dialog = chain.getArg(1) as Dialog
                val root = dialog.findViewById<View>(id(dialog, "volume_dialog")) ?: return@runCatching
                val res = root.resources
                val radiusId = res.getIdentifier("volume_dialog_background_surface_blur_radius", "dimen", root.context.packageName)
                val radius = if (radiusId != 0) res.getDimensionPixelSize(radiusId) else (23 * res.displayMetrics.density).toInt()
                val wm = root.context.getSystemService(WindowManager::class.java)
                val vri = getViewRoot.invoke(root) ?: return@runCatching ctx.logError("Volume blur: no ViewRootImpl")

                root.findViewById<View>(id(dialog, EXPAND_BAR))?.background = null
                var count = 0
                for (name in PANELS) {
                    val panel = root.findViewById<View>(id(dialog, name)) ?: continue
                    if (panel.foreground != null && blurClass.isInstance(panel.foreground)) continue
                    val blur = createBlur.invoke(vri) as Drawable
                    setRadius.invoke(blur, radius)
                    // It paints its (transparent) shape with SRC so it can sit under a tint; as a
                    // foreground that would erase the background drawn below it.
                    setXfermode.invoke(blur, PorterDuffXfermode(PorterDuff.Mode.SRC_OVER))
                    panel.foreground = blur
                    // The glass rim goes in the overlay, drawn after the foreground.
                    val rim = object : Drawable() {
                        override fun draw(canvas: android.graphics.Canvas) {
                            val corner = (panel.background as? GradientDrawable)?.cornerRadius ?: 0f
                            GlassRim.draw(canvas, panel.context, 0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(), corner)
                        }
                        override fun setAlpha(alpha: Int) = Unit
                        override fun setColorFilter(filter: android.graphics.ColorFilter?) = Unit
                        @Deprecated("Deprecated in Java")
                        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
                    }
                    if (GlassRim.enabled) panel.overlay.add(rim)
                    var lastCorner = Float.NaN
                    var lastBlurOn: Boolean? = null
                    val sync = ViewTreeObserver.OnPreDrawListener {
                        runCatching {
                            if (rim.bounds.width() != panel.width || rim.bounds.height() != panel.height) {
                                rim.setBounds(0, 0, panel.width, panel.height)
                            }
                            val bg = panel.background as? GradientDrawable
                            val corner = bg?.cornerRadius ?: 0f
                            if (corner != lastCorner) {
                                lastCorner = corner
                                setCorner.invoke(blur, corner)
                            }
                            val on = wm?.isCrossWindowBlurEnabled ?: true
                            if (on != lastBlurOn) {
                                lastBlurOn = on
                                bg?.alpha = if (on) ALPHA else 255
                                setRadius.invoke(blur, if (on) radius else 0)
                            }
                        }
                        true
                    }
                    panel.viewTreeObserver.addOnPreDrawListener(sync)
                    count++
                }
                ctx.log("Volume dialog blur on $count panels (radius $radius)")
            }.onFailure { ctx.logError("Volume dialog blur failed", it) }
            result
        }
    }

    private fun id(dialog: Dialog, name: String) =
        dialog.context.resources.getIdentifier(name, "id", dialog.context.packageName)
}
