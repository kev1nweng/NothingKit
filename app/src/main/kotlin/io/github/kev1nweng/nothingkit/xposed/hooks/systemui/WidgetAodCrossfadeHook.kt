package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Picture
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.util.WeakHashMap
import kotlin.math.pow

/**
 * With a visible AOD, Nothing's lockscreen widgets switch between their normal style and the
 * outlined AOD ("simple") style in `CardWidgetHostView.switchStyle(style, …)` (1 = normal,
 * 2 = simple), which swaps the host's content view in one frame. On wake the whole widget
 * container additionally fades in from 0 (`NTWidgetContainerViewModel.wakeAlpha`, driven by
 * `AodToLockscreenTransitionViewModel.lockscreenAlpha`), so the AOD widgets blink out first.
 *
 * Crossfades every style switch instead: the old style is snapshotted into the parent's overlay
 * and fades out while the host fades in with the new one, over [DURATION_MS] with easeOutExpo.
 * While a crossfade runs, the container is kept opaque; so is it from the moment of waking while
 * the widgets are in AOD style, since the wake alpha starts a frame before `switchStyle(1)`.
 */
object WidgetAodCrossfadeHook : Hook {
    override val feature = Features.LOCKSCREEN_WIDGET_AOD_CROSSFADE

    const val DURATION_MS = 500L

    private const val HOST_VIEW = "com.nothing.cardhost.CardWidgetHostView"
    private const val WIDGET_ELEMENT = "com.android.systemui.keyguard.ui.composable.elements.NTWidgetElementProvider"

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    /** Running crossfades by host view. Main thread. */
    private val running = WeakHashMap<View, ValueAnimator>()

    /** Until when the widget container is kept opaque (uptime ms). */
    @Volatile private var opaqueUntil = 0L

    /** Whether the widgets were last switched to the AOD style. */
    @Volatile private var aodStyle = false

    override fun install(ctx: HookContext) {
        val host = ctx.findClass(HOST_VIEW)
        fun field(name: String) = host.getDeclaredField(name).apply { isAccessible = true }
        val currentViewMode = field("currentViewMode")
        val initialStyle = field("initialStyle")
        val normalStyleView = field("normalStyleView")
        val simpleStyleView = field("simpleStyleView")
        val switchStyle = host.declaredMethods.single {
            it.name == "switchStyle" && it.parameterCount == 3 && it.parameterTypes[0] == Int::class.javaPrimitiveType
        }

        // All three hooked methods are small; a speed-profile compile inlines them into their callers.
        runCatching { ctx.deoptimizeCallers(ctx.dex(DexQueries.WIDGET_STYLE)) }
            .onFailure { ctx.logError("Widget style callers not deoptimized; the crossfade may be skipped", it) }

        // switchStyle(style, copyScrollStatus, smoothScroll)
        ctx.module.hook(switchStyle).intercept { chain ->
            val view = chain.thisObject as View
            val style = chain.getArg(0) as Int
            aodStyle = style == 2
            // A widget with no simple view switches its normal one itself (`IStyleSwitchable`), if it can.
            val simple = simpleStyleView.get(view)
            val target = if (style == 1) normalStyleView.get(view) else simple
            val switches = currentViewMode.getInt(view) == 1 && initialStyle.getInt(view) != style && (target != null || simple == null)
            val parent = view.parent as? ViewGroup
            if (!switches || parent == null || !view.isAttachedToWindow || !view.isShown || view.width == 0) {
                return@intercept chain.proceed()
            }
            running.remove(view)?.end()
            val snapshot = runCatching { snapshot(view) }
                .onFailure { ctx.logError("Widget snapshot failed", it) }
                .getOrNull() ?: return@intercept chain.proceed()
            val left = (view.left + view.translationX).toInt()
            val top = (view.top + view.translationY).toInt()
            // Lucent live blur regions can't be in the snapshot; they fade with it.
            val blurs = LucentLiveBlurHook.overlayBlurs(view, parent, left, top, windowRect = false)
            val result = chain.proceed()
            if (initialStyle.getInt(view) != style) return@intercept result
            runCatching { crossfade(view, parent, snapshot, blurs) }
                .onFailure { ctx.logError("Widget crossfade failed", it) }
            result
        }

        val wakefulness = ctx.findClass("com.android.systemui.keyguard.WakefulnessLifecycle")
        ctx.module.hook(wakefulness.getMethod("dispatchStartedWakingUp", Int::class.javaPrimitiveType)).intercept { chain ->
            if (aodStyle) opaqueUntil = SystemClock.uptimeMillis() + DURATION_MS + 50
            chain.proceed()
        }

        // Keep the container opaque while crossfading: NTWidget's AndroidView update lambda sets
        // its alpha to the wake alpha. NTWidget$lambda$12$lambda$11(visible, wakeAlpha, container)
        val elementClass = ctx.findClassOrNull(WIDGET_ELEMENT)
        val update = elementClass?.declaredMethods
            ?.singleOrNull { it.name == "NTWidget\$lambda\$12\$lambda\$11" && it.parameterCount == 3 }
        if (update == null) {
            ctx.logError("NTWidgetElementProvider alpha update not found; widgets still fade in on wake")
        } else {
            ctx.module.hook(update).intercept { chain ->
                val result = chain.proceed()
                val container = chain.getArg(2) as? View
                if (container != null && container.visibility == View.VISIBLE &&
                    SystemClock.uptimeMillis() < opaqueUntil
                ) {
                    container.alpha = 1f
                }
                result
            }
        }
    }

    /**
     * Records [view] into a picture, replayed through a RenderNode. Rendering it into a bitmap
     * (`Bitmap.createBitmap(Picture)`) instead made a hardware bitmap synchronously: a new
     * ImageReader surface and a RenderThread draw the main thread waited for, ≈1.7 ms per widget
     * inside FINISHED_WAKING_UP, the busiest stretch of a wake from AOD.
     */
    private fun snapshot(view: View): Drawable {
        val picture = Picture()
        view.draw(picture.beginRecording(view.width, view.height))
        picture.endRecording()
        return PictureSnapshot(picture, view.width, view.height)
    }

    /** Draws a recorded [picture] at its bounds with this drawable's alpha. */
    private class PictureSnapshot(private val picture: Picture, width: Int, height: Int) : Drawable() {
        private val node = RenderNode("NothingKitWidgetSnapshot").apply {
            setPosition(0, 0, width, height)
            val canvas = beginRecording(width, height)
            canvas.drawPicture(picture)
            endRecording()
        }
        private var alpha = 255

        override fun draw(canvas: Canvas) {
            if (alpha == 0) return
            val b = bounds
            if (canvas.isHardwareAccelerated) {
                node.setAlpha(alpha / 255f)
                val save = canvas.save()
                canvas.translate(b.left.toFloat(), b.top.toFloat())
                canvas.drawRenderNode(node)
                canvas.restoreToCount(save)
            } else {
                val save = canvas.saveLayerAlpha(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), alpha)
                canvas.translate(b.left.toFloat(), b.top.toFloat())
                canvas.drawPicture(picture)
                canvas.restoreToCount(save)
            }
        }

        override fun setAlpha(alpha: Int) {
            if (this.alpha == alpha) return
            this.alpha = alpha
            invalidateSelf()
        }

        override fun getAlpha(): Int = alpha
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun crossfade(view: View, parent: ViewGroup, snapshot: Drawable, blurs: List<Pair<android.graphics.drawable.Drawable, Int>>) {
        val left = (view.left + view.translationX).toInt()
        val top = (view.top + view.translationY).toInt()
        snapshot.setBounds(left, top, left + view.width, top + view.height)
        val overlay = parent.overlay
        for ((blur, _) in blurs) overlay.add(blur)
        overlay.add(snapshot)
        opaqueUntil = SystemClock.uptimeMillis() + DURATION_MS + 50
        containerOf(view)?.let { if (it.visibility == View.VISIBLE) it.alpha = 1f }
        view.alpha = 0f
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION_MS
            addUpdateListener {
                val e = easeOutExpo(it.animatedFraction)
                view.alpha = e
                snapshot.alpha = ((1f - e) * 255).toInt()
                for ((blur, alpha) in blurs) blur.alpha = ((1f - e) * alpha).toInt()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    overlay.remove(snapshot)
                    for ((blur, _) in blurs) overlay.remove(blur)
                    view.alpha = 1f
                    if (running[view] === animation) running.remove(view)
                }
            })
        }
        running[view] = animator
        animator.start()
    }

    /** The NTWidgetContainer holding [view], whose alpha the wake animation drives. */
    private fun containerOf(view: View): View? {
        var v = view.parent
        while (v is View) {
            if (v.javaClass.name == "com.nothing.systemui.widget.NTWidgetContainer") return v
            v = v.parent
        }
        return null
    }
}
