package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.res.Resources
import android.view.MotionEvent
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

/**
 * The gesture handle follows the finger with a rubber band, everywhere a navigation gesture starts
 * (apps, home, drawer, recents).
 *
 * Every gesture reaches Quickstep's input monitor, `TouchInteractionHandler.onInputEvent`, which
 * picks an `InputConsumer` per display on ACTION_DOWN (`InputResource.uncheckedConsumer`, its type
 * bits OR'ed through delegates). A gesture counts when that consumer is a launcher / other-activity
 * one. The handle (`StashedHandleViewController`, the taskbar runs in this process) then moves by
 * UIScrollView's rubber band `L · (1 − 1 / (c·d / L + 1))` with a soft [STIFFNESS] and limits well
 * past any real drag ([LIFT_DP] up, [SHIFT_DP] sideways), so it never pins at a hard stop; it eases
 * back over [RETURN_MS] of easeOutExpo on release. Translation goes through
 * `setTranslationYForSwipe`, which adds the stash offset. The handle's window (the taskbar,
 * `TaskbarActivityContext.mWindowLayoutParams`) is only 24dp tall with the handle near its middle,
 * so it grows by [WINDOW_EXTRA_DP] while a gesture runs (`setTaskbarWindowSize`) and shrinks back
 * once the handle has settled. Every inset it provides has an explicit size
 * (`TaskbarInsetsController.setProviderInsets`), so apps' insets don't change.
 */
object NavHandleFollowHook : Hook {
    override val feature = Features.NAV_HANDLE_FOLLOW
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val LIFT_DP = 56f
    private const val SHIFT_DP = 120f
    private const val STIFFNESS = 0.3f
    private const val WINDOW_EXTRA_DP = 64f
    private const val RETURN_MS = 400L

    // InputConsumer types that are a navigation gesture.
    private const val TYPE_LAUNCHER = 2
    private const val TYPE_OTHER_ACTIVITY = 4
    private const val TYPE_LAUNCHER_WITHOUT_FOCUS = 128
    private const val GESTURE_TYPES = TYPE_LAUNCHER or TYPE_OTHER_ACTIVITY or TYPE_LAUNCHER_WITHOUT_FOCUS

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    private fun rubberBand(d: Float, limit: Float): Float = sign(d) * limit * (1f - 1f / (STIFFNESS * abs(d) / limit + 1f))

    /** Every live `StashedHandleViewController` (one per display). */
    private val handles = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    private var tracking = false
    private var downX = 0f
    private var downY = 0f
    private var offsetX = 0f
    private var offsetY = 0f
    private var settle: ValueAnimator? = null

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
        fun windowHeight(context: Any) = (windowParams.get(context) as android.view.WindowManager.LayoutParams).height
        val extra = (WINDOW_EXTRA_DP * Resources.getSystem().displayMetrics.density).toInt()

        fun growWindows() {
            handles.forEach { handle ->
                runCatching {
                    val context = (activityRef.get(handle) as java.lang.ref.WeakReference<*>).get() ?: return@runCatching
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

        fun release() {
            if (!tracking) return
            tracking = false
            val fromX = offsetX
            val fromY = offsetY
            if (fromX == 0f && fromY == 0f) {
                shrinkWindows()
                return
            }
            settle = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = RETURN_MS
                interpolator = TimeInterpolator { easeOutExpo(it) }
                addUpdateListener { val k = it.animatedValue as Float; apply(fromX * k, fromY * k) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled && !tracking) shrinkWindows() }
                })
                start()
            }
        }

        val handler = ctx.findClass("com.android.quickstep.TouchInteractionHandler")
        val getInputResource = handler.getDeclaredMethod("getInputResource", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val consumerField = getInputResource.returnType.getDeclaredField("uncheckedConsumer").apply { isAccessible = true }
        val consumerType = ctx.findClass("com.android.quickstep.InputConsumer").getMethod("getType")
        val onInputEvent = handler.getDeclaredMethod("onInputEvent", android.view.InputEvent::class.java)
        val getDisplayId = android.view.InputEvent::class.java.getMethod("getDisplayId") // hidden API
        val density = Resources.getSystem().displayMetrics.density
        val lift = LIFT_DP * density
        val shift = SHIFT_DP * density

        ctx.module.hook(onInputEvent).intercept { chain ->
            val result = chain.proceed()
            val event = chain.getArg(0) as? MotionEvent ?: return@intercept result
            runCatching {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val consumer = getInputResource.invoke(chain.thisObject, getDisplayId.invoke(event))?.let { consumerField.get(it) }
                        val type = consumer?.let { consumerType.invoke(it) as Int } ?: 0
                        if (type and GESTURE_TYPES != 0) {
                            settle?.cancel()
                            tracking = true
                            growWindows()
                            downX = event.rawX
                            downY = event.rawY
                        }
                    }
                    MotionEvent.ACTION_MOVE -> if (tracking) {
                        val up = (downY - event.rawY).coerceAtLeast(0f)
                        apply(rubberBand(event.rawX - downX, shift), -rubberBand(up, lift))
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
                }
            }.onFailure { tracking = false; ctx.logError("Nav handle follow failed", it) }
            result
        }
    }
}
