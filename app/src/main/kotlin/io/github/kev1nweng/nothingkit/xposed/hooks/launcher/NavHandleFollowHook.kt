package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.res.Resources
import android.view.Choreographer
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The gesture handle follows the finger like the iOS home indicator, everywhere a navigation
 * gesture starts (apps, home, drawer, recents).
 *
 * Every gesture reaches Quickstep's input monitor, `TouchInteractionHandler.onInputEvent`, which
 * picks an `InputConsumer` per display on ACTION_DOWN (`InputResource.uncheckedConsumer`, its type
 * bits OR'ed through delegates). A gesture counts when that consumer is a launcher / other-activity
 * one. The handle (`StashedHandleViewController`, the taskbar runs in this process) then moves
 * after the finger with the same resistance as the home screen's icons: swiping up from home drags
 * NORMAL → HINT_STATE at progress = drag / screen height (`NoButtonNavbarToOverviewTouchController
 * .initCurrentAnimation`), and the workspace scale (1 → 0.92) runs on Launcher's ZOOM_OUT
 * interpolator (`h0.h.Y`, `(1 − 0.35 / (p + 0.35)) / 0.7407`, a hyperbola that keeps rising slowly
 * past p = 1 toward 1.35). The handle lifts [LIFT_DP] × that curve, and moves sideways [SHIFT_DP]
 * × the same curve of the drag over the screen width, so it has no hard stop either.
 * On release it returns on a spring with damping ratio [DAMPING] and response [RESPONSE_S]
 * (UIKit's `UISpringTimingParameters(damping:response:)`: ω = 2π / response), seeded with the
 * finger's velocity through the drag curve's slope (capped like the demos at 30 × the distance
 * left), so a flick throws it and it overshoots a little. Grabbing it again interrupts the spring
 * where the handle is. Translation goes through `setTranslationYForSwipe`, which adds the stash
 * offset. The handle's window (the taskbar, `TaskbarActivityContext.mWindowLayoutParams`) is only
 * 24dp tall with the handle near its middle, so it grows by [WINDOW_EXTRA_DP] while a gesture runs
 * (`setTaskbarWindowSize`) and shrinks back once the handle has settled. Every inset it provides
 * has an explicit size (`TaskbarInsetsController.setProviderInsets`), so apps' insets don't change.
 */
object NavHandleFollowHook : Hook {
    override val feature = Features.NAV_HANDLE_FOLLOW
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    /** Offset at a full-screen drag (the curve tends to 1.35 × this). */
    private const val LIFT_DP = 32f
    private const val SHIFT_DP = 32f
    private const val WINDOW_EXTRA_DP = 64f
    private const val DAMPING = 0.8
    private const val RESPONSE_S = 0.3
    private const val MAX_RELATIVE_VELOCITY = 30f

    // InputConsumer types that are a navigation gesture.
    private const val TYPE_LAUNCHER = 2
    private const val TYPE_OTHER_ACTIVITY = 4
    private const val TYPE_LAUNCHER_WITHOUT_FOCUS = 128
    private const val GESTURE_TYPES = TYPE_LAUNCHER or TYPE_OTHER_ACTIVITY or TYPE_LAUNCHER_WITHOUT_FOCUS

    private val metrics = Resources.getSystem().displayMetrics
    private val density = metrics.density

    /** Launcher's ZOOM_OUT interpolator (`h0.h.Y`), the home screen's swipe-up resistance. */
    private fun zoomOut(p: Float): Float = (1f - 0.35f / (p + 0.35f)) / 0.7407408f

    /** Drag (px, signed) over [rangePx] → offset (px), [limitDp] at a full-range drag. */
    private fun follow(dragPx: Float, rangePx: Float, limitDp: Float): Float =
        sign(dragPx) * limitDp * density * zoomOut(abs(dragPx) / rangePx)

    /** d offset / d drag at [dragPx], to hand the finger's velocity to the spring. */
    private fun slope(dragPx: Float, rangePx: Float, limitDp: Float): Float =
        (follow(dragPx + density, rangePx, limitDp) - follow(dragPx - density, rangePx, limitDp)) / (2 * density)

    private fun height() = maxOf(metrics.heightPixels, 1).toFloat()
    private fun width() = maxOf(metrics.widthPixels, 1).toFloat()

    /** Analytic under-damped spring toward 0 from x0 px with v0 px/s. */
    private class Spring(private val x0: Double, v0: Double) {
        private val w = 2 * PI / RESPONSE_S
        private val wd = w * sqrt(1 - DAMPING * DAMPING)
        private val b = (v0 + DAMPING * w * x0) / wd
        private fun decay(t: Double) = exp(-DAMPING * w * t)
        fun position(t: Double) = decay(t) * (x0 * cos(wd * t) + b * sin(wd * t))
        fun velocity(t: Double) =
            decay(t) * ((b * wd - DAMPING * w * x0) * cos(wd * t) - (x0 * wd + DAMPING * w * b) * sin(wd * t))
    }

    /** Every live `StashedHandleViewController` (one per display). */
    private val handles = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    private var tracking = false
    private var downX = 0f
    private var downY = 0f
    private var baseX = 0f
    private var baseY = 0f
    private var dragX = 0f
    private var dragY = 0f
    private var offsetX = 0f
    private var offsetY = 0f
    private var velocity: VelocityTracker? = null
    private var settling: Choreographer.FrameCallback? = null

    /** Taskbar contexts whose window we grew, with the height to restore. */
    private val grown = WeakHashMap<Any, Int>()

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass("com.android.launcher3.taskbar.StashedHandleViewController")
        val setLift = controller.getDeclaredMethod("setTranslationYForSwipe", Float::class.javaPrimitiveType)
        val viewField = controller.getDeclaredField("mStashedHandleView").apply { isAccessible = true }
        val activityRef = controller.getDeclaredField("mActivityRef").apply { isAccessible = true }
        val taskbar = ctx.findClass("com.android.launcher3.taskbar.TaskbarActivityContext")
        val setWindowSize = taskbar.getMethod("setTaskbarWindowSize", Int::class.javaPrimitiveType)
        val windowParams = taskbar.getDeclaredField("mWindowLayoutParams").apply { isAccessible = true }
        fun windowHeight(context: Any) = (windowParams.get(context) as WindowManager.LayoutParams).height
        val extra = (WINDOW_EXTRA_DP * density).toInt()

        fun growWindows() {
            handles.forEach { handle ->
                runCatching {
                    val context = (activityRef.get(handle) as WeakReference<*>).get() ?: return@runCatching
                    if (context in grown) return@runCatching
                    val height = windowHeight(context)
                    if (height <= 0) return@runCatching // fullscreen / match_parent
                    grown[context] = height
                    setWindowSize.invoke(context, height + extra)
                }.onFailure { ctx.logError("Nav handle follow: window grow failed", it) }
            }
        }

        fun shrinkWindows() {
            grown.forEach { (context, height) ->
                runCatching {
                    // Only undo our own size; someone else may have resized it since.
                    if (windowHeight(context) == height + extra) setWindowSize.invoke(context, height)
                }
            }
            grown.clear()
        }

        controller.declaredConstructors.forEach { c ->
            ctx.module.hook(c).intercept { chain -> chain.proceed().also { handles.add(chain.thisObject) } }
        }

        fun apply(x: Float, y: Float) {
            offsetX = x
            offsetY = y
            handles.forEach { handle ->
                runCatching {
                    setLift.invoke(handle, y)
                    (viewField.get(handle) as? View)?.translationX = x
                }
            }
        }

        fun stopSettling() {
            settling?.let { Choreographer.getInstance().removeFrameCallback(it) }
            settling = null
        }

        /** Finger velocity → handle velocity, capped at [MAX_RELATIVE_VELOCITY] × distance left. */
        fun handoff(fingerVelocity: Float, drag: Float, rangePx: Float, limitDp: Float, offset: Float): Double {
            val v = fingerVelocity * slope(drag, rangePx, limitDp)
            val cap = MAX_RELATIVE_VELOCITY * maxOf(abs(offset), 8f * density)
            return v.coerceIn(-cap, cap).toDouble()
        }

        fun release() {
            if (!tracking) return
            tracking = false
            val tracker = velocity
            velocity = null
            tracker?.computeCurrentVelocity(1000)
            val vx = handoff(tracker?.xVelocity ?: 0f, dragX, width(), SHIFT_DP, offsetX)
            val vy = if (dragY < 0f) handoff(tracker?.yVelocity ?: 0f, dragY, height(), LIFT_DP, offsetY) else 0.0
            tracker?.recycle()
            if (offsetX == 0f && offsetY == 0f) {
                shrinkWindows()
                return
            }
            val springX = Spring(offsetX.toDouble(), vx)
            val springY = Spring(offsetY.toDouble(), vy)
            var start = -1L
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (start < 0) start = frameTimeNanos
                    val t = (frameTimeNanos - start) / 1e9
                    val x = springX.position(t)
                    val y = springY.position(t)
                    val atRest = abs(x) < 0.5 && abs(y) < 0.5 &&
                        abs(springX.velocity(t)) < 10 && abs(springY.velocity(t)) < 10
                    if (atRest || t > 2.0) {
                        apply(0f, 0f)
                        settling = null
                        shrinkWindows()
                    } else {
                        apply(x.toFloat(), y.toFloat())
                        Choreographer.getInstance().postFrameCallback(this)
                    }
                }
            }
            settling = callback
            Choreographer.getInstance().postFrameCallback(callback)
        }

        val handler = ctx.findClass("com.android.quickstep.TouchInteractionHandler")
        val getInputResource = handler.getDeclaredMethod("getInputResource", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val consumerField = getInputResource.returnType.getDeclaredField("uncheckedConsumer").apply { isAccessible = true }
        val consumerType = ctx.findClass("com.android.quickstep.InputConsumer").getMethod("getType")
        val onInputEvent = handler.getDeclaredMethod("onInputEvent", android.view.InputEvent::class.java)
        val getDisplayId = android.view.InputEvent::class.java.getMethod("getDisplayId") // hidden API

        ctx.module.hook(onInputEvent).intercept { chain ->
            val result = chain.proceed()
            val event = chain.getArg(0) as? MotionEvent ?: return@intercept result
            runCatching {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val consumer = getInputResource.invoke(chain.thisObject, getDisplayId.invoke(event))?.let { consumerField.get(it) }
                        val type = consumer?.let { consumerType.invoke(it) as Int } ?: 0
                        if (type and GESTURE_TYPES != 0) {
                            // Catch the handle where it is, as iOS does.
                            stopSettling()
                            tracking = true
                            downX = event.rawX
                            downY = event.rawY
                            baseX = offsetX
                            baseY = offsetY
                            dragX = 0f
                            dragY = 0f
                            velocity?.recycle()
                            velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                            growWindows()
                        }
                    }
                    MotionEvent.ACTION_MOVE -> if (tracking) {
                        velocity?.addMovement(event)
                        dragX = event.rawX - downX
                        dragY = (event.rawY - downY).coerceAtMost(0f) // only an upward drag lifts it
                        apply(baseX + follow(dragX, width(), SHIFT_DP), baseY + follow(dragY, height(), LIFT_DP))
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (tracking) {
                        velocity?.addMovement(event)
                        release()
                    }
                }
            }.onFailure { tracking = false; ctx.logError("Nav handle follow failed", it) }
            result
        }
    }
}
