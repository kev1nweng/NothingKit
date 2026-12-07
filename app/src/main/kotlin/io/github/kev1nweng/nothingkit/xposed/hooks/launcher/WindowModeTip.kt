package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.PathInterpolator
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Nothing's small-window tip during a swipe up from an app ("release to open in a small window",
 * `WindowModeTipsView` `overview_tip` in the drag layer, toggled by `NTLauncher.setTipsViewState`).
 *
 * The tip popped in and out (Nothing switches its visibility): it now flies in from above the
 * screen's top and back out.
 *
 * `AbsSwipeUpHandler.updateDisplacement` also hides the home screen (`updateContainerContentAlpha`
 * → `LauncherContentAnimManager.e()`: workspace and hotseat alpha 0 at once, their fade springs
 * cancelled) whenever the window's shift is past the tip's threshold (22% of the screen height),
 * including while a release animates the shift: after a swipe home released high the icons, already
 * fading in, vanished again and came back (a flash between the small-window and home outcomes).
 * The gesture's own state hides them while the finger is down anyway (BACKGROUND_APP), so that
 * hide now only runs while the finger is down and the tip shows. Main thread.
 */
internal object WindowModeTip {
    private const val IN_MS = 450L
    private const val OUT_MS = 300L

    /** How far above its place the tip starts / leaves, in its height plus its top margin. */
    private const val FLY = 0.8f
    private const val SCALE_FROM = 0.9f

    private val easeOut = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    private val easeIn = PathInterpolator(0.4f, 0f, 1f, 1f)

    private var installed = false
    private var dragging = false

    private var anim: ValueAnimator? = null

    /** Shown progress of the tip: 0 out of view, 1 in place. */
    private var shown = 0f
    private var hiding = false

    fun install(ctx: HookContext) {
        if (installed) return
        installed = true
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val tipsState = handler.getDeclaredField("mWindowModeTipsState").apply { isAccessible = true }
        ctx.module.hook(handler.getDeclaredMethod("updateContainerContentAlpha")).intercept { chain ->
            // [HomePeek] fades the icons for the tip itself.
            if (!HomePeek.active && dragging && tipsState.getInt(chain.thisObject) and 1 != 0) chain.proceed() else null
        }
        ctx.module.hook(handler.getMethod("onGestureStarted", Boolean::class.javaPrimitiveType)).intercept { chain ->
            dragging = true
            chain.proceed()
        }
        handler.declaredMethods.filter { it.name == "onGestureEnded" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                dragging = false
                chain.proceed()
            }
        }

        val launcher = ctx.findClass("com.nothing.launcher.NTLauncher")
        val tipField = launcher.getDeclaredField("mOverviewTip").apply { isAccessible = true }
        ctx.module.hook(launcher.getMethod("setTipsViewState", Int::class.javaPrimitiveType)).intercept { chain ->
            val tip = tipField.get(chain.thisObject) as? View ?: return@intercept chain.proceed()
            val show = (chain.getArg(0) as Int) and 1 != 0
            val wasShown = tip.visibility == View.VISIBLE && !hiding
            chain.proceed()
            HomePeek.setTip(show)
            if (DirectorDrive.on) {
                // The director flies it ([drive]), once the icons are out.
                driven = tip
                DirectorDrive.tipWanted = show
                drive(DirectorDrive.tip(), show)
                DirectorDrive.wake()
                return@intercept null
            }
            if (show && !wasShown) {
                if (anim == null) shown = 0f
                // After the home screen's icons are out (until then the one-layer blur, which
                // covers the tip too, stays: [HomePeek.holdsOneLayer]).
                fly(tip, 1f, HomePeek.outInMs())
            } else if (!show && wasShown) {
                // Kept visible until it has flown out.
                tip.visibility = View.VISIBLE
                fly(tip, 0f)
            }
            null
        }
    }

    private fun fly(tip: View, to: Float, delayMs: Long = 0L) {
        anim?.cancel()
        hiding = to == 0f
        tip.pivotX = tip.width / 2f
        tip.pivotY = 0f
        apply(tip, shown)
        anim = ValueAnimator.ofFloat(shown, to).apply {
            duration = if (hiding) OUT_MS else IN_MS
            startDelay = delayMs
            interpolator = if (hiding) easeIn else easeOut
            addUpdateListener {
                shown = it.animatedValue as Float
                apply(tip, shown)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (anim === animation) anim = null
                    if (cancelled || !hiding) return
                    hiding = false
                    tip.visibility = View.GONE
                    shown = 0f
                    apply(tip, 1f) // Nothing's own state, should anything else show it.
                }
            })
            start()
        }
    }

    private var driven: View? = null

    /** The director's fly progress [p]; Nothing [wanted] the tip shown. */
    fun drive(p: Float, wanted: Boolean) {
        val tip = driven ?: return
        if (p > 0f || wanted) {
            if (tip.visibility != View.VISIBLE) tip.visibility = View.VISIBLE
            apply(tip, p)
            // Experiment: above the one-layer blur while it is on ([TipLift], flag `t`).
            val target = if (TipLift.enabled && p > 0f) LauncherBlurGate.liftTarget() else null
            if (target != null) {
                if (TipLift.follow(tip, target.first, target.second, p)) tip.alpha = 0f
            } else {
                TipLift.stop()
            }
        } else {
            TipLift.stop()
            if (tip.visibility == View.VISIBLE) {
                tip.visibility = View.GONE
                apply(tip, 1f) // Nothing's own state, should anything else show it.
            }
        }
    }

    private fun apply(tip: View, p: Float) {
        tip.translationY = -(1f - p) * FLY * (tip.height + tip.top)
        val s = SCALE_FROM + (1f - SCALE_FROM) * p
        tip.scaleX = s
        tip.scaleY = s
        tip.alpha = p
    }
}
