package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.View
import android.view.animation.AccelerateInterpolator
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.NavHandleContract
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference

/**
 * On Nothing OS 5.0 the gesture handle is not drawn by SystemUI: the navigation bar window
 * is Nothing Launcher's taskbar, and the handle is its `StashedHandleView`.
 *
 * After every SystemUI state update, hide that view while the keyguard (or bouncer) is
 * showing and not occluded. Gestures keep working: they are handled by the launcher's
 * TouchInteractionService, not by this view.
 *
 * Hidden by its transition alpha, which nothing in the taskbar writes. Its visibility is the
 * host's: the handle's `MultiValueAlpha` sets it from the alpha at every alpha write
 * (`setUpdateVisibility(true)`), so an alpha animation running after the state update (on waking
 * the screen) showed the handle again on the lockscreen.
 *
 * It fades with the screen, both ways.
 *
 * - Locking: the state arrives 0.2–0.5 s before the screen starts to dim (later over an app than
 *   over the home screen), so the fade waits for SystemUI to say that it does
 *   ([NavHandleContract]). The host cuts the handle on its own as the phone starts to dream
 *   (`TaskbarStashController` → `setIsHomeButtonDisabled(true)`, alpha 0 at once): that alpha
 *   stays 1 here and the reason counts as one more to hide.
 * - Unlocking: the home screen shows ≈130 ms after the keyguard starts going away.
 */
object LockscreenNavHandleHook : Hook {
    override val feature = Features.LOCKSCREEN_HIDE_NAV_HANDLE
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val CONTROLLER = "com.android.launcher3.taskbar.StashedHandleViewController"

    // QuickStepContract.SYSUI_STATE_* (values from this build's launcher).
    private const val BOUNCER_SHOWING = 1L shl 3
    private const val KEYGUARD_SHOWING = 1L shl 6
    private const val KEYGUARD_OCCLUDED = 1L shl 9
    private const val KEYGUARD_GOING_AWAY = 1L shl 31

    private const val DEVICE_DREAMING = 1L shl 27
    private const val WAKEFULNESS_MASK = 3L shl 28
    private const val WAKEFULNESS_AWAKE = 1L shl 28

    /** As the screen dims: the scrim takes ≈130 ms to reach the handle's place. */
    private const val DIM_FADE_MS = 130L
    private const val FADE_OUT_MS = 200L
    private const val FADE_IN_DELAY_MS = 120L
    private const val FADE_IN_MS = 450L

    /** Without a word from SystemUI the handle fades this long after the state. */
    private const val DIM_WAIT_MS = 800L

    /** The handle last set (a re-created taskbar has a new one), whether hidden, and its fade. */
    private var handle = WeakReference<View>(null)
    private var hidden = false
    private var fade: ValueAnimator? = null

    /** Set while a hidden handle waits for the screen to dim. */
    private var waiting: Runnable? = null
    private var dimAt = 0L
    private var homeDisabled = false
    private var registered = false

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass(CONTROLLER)
        val handleField = controller.getDeclaredField("mStashedHandleView").apply { isAccessible = true }
        val long = Long::class.javaPrimitiveType!!
        val boolean = Boolean::class.javaPrimitiveType!!
        val update = controller.getDeclaredMethod("updateStateForSysuiFlags", long)

        ctx.module.hook(update).intercept { chain ->
            val result = chain.proceed()
            val flags = chain.getArg(0) as Long
            val onLockscreen = flags and (KEYGUARD_SHOWING or BOUNCER_SHOWING) != 0L &&
                flags and (KEYGUARD_OCCLUDED or KEYGUARD_GOING_AWAY) == 0L
            val dreaming = flags and DEVICE_DREAMING != 0L
            (handleField.get(chain.thisObject) as? View)?.let { view ->
                register(ctx, view)
                val asleep = dreaming || flags and WAKEFULNESS_MASK != WAKEFULNESS_AWAKE
                setHidden(view, onLockscreen || dreaming || homeDisabled, asleep)
            }
            result
        }
        // Called right before the update above with the home button's own state, and right after
        // it with true while dreaming (counted there from the flags).
        ctx.hookMethod(controller, "setIsHomeButtonDisabled", boolean) { chain ->
            homeDisabled = chain.getArg(0) as Boolean
            chain.proceed(arrayOf(false))
        }
        // Small methods: keep them from being inlined past the hooks.
        ctx.deoptimize(
            ctx.findClass("com.android.launcher3.taskbar.TaskbarStashController")
                .getDeclaredMethod("updateStateForSysuiFlags", long, boolean),
        )
        ctx.deoptimize(
            ctx.findClass("com.android.launcher3.taskbar.TaskbarActivityContext")
                .getDeclaredMethod("updateSysuiStateFlags", long, boolean),
        )
    }

    private fun register(ctx: HookContext, view: View) {
        if (registered) return
        registered = true
        runCatching {
            val context = view.context.applicationContext ?: view.context
            val uid = context.packageManager.getPackageUid(Packages.SYSTEM_UI, 0)
            context.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (sentFromUid != uid) return
                    dimAt = SystemClock.uptimeMillis()
                    waiting?.run()
                }
            }, IntentFilter(NavHandleContract.ACTION_DIM), NavHandleContract.PERMISSION, null, Context.RECEIVER_EXPORTED)
        }.onFailure { ctx.logError("Navigation handle: no word of the screen dimming", it) }
    }

    /** Main thread. Called at every state update, most of which change nothing here. */
    private fun setHidden(view: View, hide: Boolean, asleep: Boolean) {
        val known = handle.get() === view
        if (known && hide == hidden) return
        fade?.cancel()
        fade = null
        waiting?.let { handle.get()?.removeCallbacks(it) }
        waiting = null
        handle = WeakReference(view)
        hidden = hide
        when {
            !known || !view.isAttachedToWindow -> view.transitionAlpha = if (hide) 0f else 1f
            !hide -> fade(view, 1f, FADE_IN_MS, FADE_IN_DELAY_MS)
            !asleep -> fade(view, 0f, FADE_OUT_MS)
            SystemClock.uptimeMillis() - dimAt < DIM_WAIT_MS -> fade(view, 0f, DIM_FADE_MS)
            else -> {
                val start = object : Runnable {
                    override fun run() {
                        if (waiting !== this) return
                        view.removeCallbacks(this)
                        waiting = null
                        fade(view, 0f, DIM_FADE_MS)
                    }
                }
                waiting = start
                view.postDelayed(start, DIM_WAIT_MS)
            }
        }
    }

    private fun fade(view: View, target: Float, duration: Long, delay: Long = 0) {
        val animator = ValueAnimator.ofFloat(view.transitionAlpha, target)
        animator.duration = duration
        animator.startDelay = delay
        if (duration == DIM_FADE_MS) animator.interpolator = AccelerateInterpolator()
        animator.addUpdateListener { view.transitionAlpha = it.animatedValue as Float }
        fade = animator
        animator.start()
        // The display may stop giving frames as it turns off: don't leave a half faded handle.
        view.postDelayed({ if (fade === animator) animator.end() }, animator.totalDuration + 100)
    }
}
