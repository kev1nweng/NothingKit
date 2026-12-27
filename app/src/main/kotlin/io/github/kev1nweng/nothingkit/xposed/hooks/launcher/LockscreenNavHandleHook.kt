package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.ValueAnimator
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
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
 * It fades both ways: out as the phone locks, in as it unlocks (from the keyguard going away).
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

    private const val FADE_OUT_MS = 200L
    private const val FADE_IN_MS = 300L

    /** The handle last set (a re-created taskbar has a new one), whether hidden, and its fade. */
    private var handle = WeakReference<View>(null)
    private var hidden = false
    private var fade: ValueAnimator? = null

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass(CONTROLLER)
        val handleField = controller.getDeclaredField("mStashedHandleView").apply { isAccessible = true }
        val update = controller.getDeclaredMethod("updateStateForSysuiFlags", Long::class.javaPrimitiveType)

        ctx.module.hook(update).intercept { chain ->
            val result = chain.proceed()
            val flags = chain.getArg(0) as Long
            val onLockscreen = flags and (KEYGUARD_SHOWING or BOUNCER_SHOWING) != 0L &&
                flags and (KEYGUARD_OCCLUDED or KEYGUARD_GOING_AWAY) == 0L
            (handleField.get(chain.thisObject) as? View)?.let { setHidden(it, onLockscreen) }
            result
        }
    }

    /** Main thread. Called at every state update, most of which change nothing here. */
    private fun setHidden(view: View, hide: Boolean) {
        val known = handle.get() === view
        if (known && hide == hidden) return
        fade?.cancel()
        handle = WeakReference(view)
        hidden = hide
        val target = if (hide) 0f else 1f
        if (!known || !view.isAttachedToWindow) {
            view.transitionAlpha = target
            return
        }
        val animator = ValueAnimator.ofFloat(view.transitionAlpha, target)
        animator.duration = if (hide) FADE_OUT_MS else FADE_IN_MS
        animator.addUpdateListener { view.transitionAlpha = it.animatedValue as Float }
        fade = animator
        animator.start()
        // The display may stop giving frames as it turns off: don't leave a half faded handle.
        view.postDelayed({ if (fade === animator) animator.end() }, animator.duration + 100)
    }
}
