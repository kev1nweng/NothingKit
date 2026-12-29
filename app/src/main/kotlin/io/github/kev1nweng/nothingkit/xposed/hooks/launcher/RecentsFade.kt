package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.animation.ValueAnimator
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method

/**
 * The recents cards never vanish in one frame while seen (docs/recents-continuity.md §3.2 P2,
 * invariant I2).
 *
 * The host hides overview by setting its content alpha (`RecentsView.setContentAlpha`, which also
 * turns RecentsView INVISIBLE at 0) outright when a state is applied without animation, a gesture
 * is cut, or a transition ends early: cards on screen were gone from one frame to the next, the
 * home screen behind them. Such a drop (a direct write, not an animator's frame, from shown to
 * hidden, with a card that is not the live tile on screen) plays as a [FADE_MS] fade instead; the
 * host reads its own value meanwhile (`getContentAlpha`), and any write of its own ends the fade.
 *
 * "Shown" is what the last frame drew ([drawnAlpha]), not what was last set: at every swipe's
 * start the host sets the alpha to 1 (the state) and back to 0 (cards not attached) before any
 * frame, and fading from that 1 drew the stale cards of the previous gesture for the fade's
 * length. Under a full window nobody saw them; under an interrupted launch's small, transparent
 * window (the seam) they were three or four black frames over the whole home screen.
 * Trace flag `F` turns it off.
 */
internal object RecentsFade {
    private const val FADE_MS = 120L

    private var getContentAlpha: Method? = null
    private var taskViewClass: Class<*>? = null
    private var applying = false
    private var fade: ValueAnimator? = null
    private var target = Float.NaN

    /** The content alpha and visibility as of the launcher's last drawn frame. */
    private var drawnAlpha = 0f
    private var drawnShown = false
    private var observed: java.lang.ref.WeakReference<android.view.ViewTreeObserver>? = null

    private fun observe(rv: View) {
        val o = rv.viewTreeObserver
        if (observed?.get() === o || !o.isAlive) return
        observed = java.lang.ref.WeakReference(o)
        // Nothing known drawn through this observer yet: the host's writes pass until a frame.
        drawnAlpha = 0f
        drawnShown = false
        o.addOnPreDrawListener {
            runCatching {
                drawnAlpha = actualAlpha(rv)
                drawnShown = rv.isAttachedToWindow && rv.isShown
            }
            true
        }
    }

    /** The alpha applied to the view (during a fade the getter answers the host's value). */
    private fun actualAlpha(rv: View): Float {
        val was = applying
        applying = true
        try {
            return getContentAlpha?.invoke(rv) as? Float ?: 0f
        } finally {
            applying = was
        }
    }

    fun install(ctx: HookContext) {
        if (LauncherTrace.has('F')) return
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        val tv = ctx.findClass("com.android.quickstep.views.TaskView")
        taskViewClass = tv
        LiveCard.install(ctx)
        val get = rv.getMethod("getContentAlpha")
        getContentAlpha = get
        ctx.hookMethod(rv, "getContentAlpha") { chain ->
            if (fade != null && !applying && !target.isNaN()) target else chain.proceed()
        }
        ctx.hookMethod(rv, "setContentAlpha", Float::class.javaPrimitiveType!!) { chain ->
            if (applying) return@hookMethod chain.proceed()
            val view = chain.thisObject as View
            val value = chain.getArg(0) as Float
            runCatching { observe(view) }
            // The same value again keeps the fade; any other write of the host's ends it.
            if (fade != null && value == target) return@hookMethod null
            fade?.let { stop() }
            val start = runCatching { shouldFade(view, value) }.onFailure { LauncherHealth.violation("recents fade", it) }.getOrNull()
            if (start == null) return@hookMethod chain.proceed()
            LauncherTrace.write("M recents fade: content alpha $start → $value")
            target = value
            fade = ValueAnimator.ofFloat(start, value).apply {
                duration = FADE_MS
                addUpdateListener { set(view, it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: android.animation.Animator) {
                        if (fade !== a) return
                        fade = null
                        set(view, value)
                        target = Float.NaN
                    }
                })
                start()
            }
            null
        }
    }

    /** §8.3: the host's value at once. */
    fun release() {
        // Ending it applies the host's value (the end listener).
        fade?.end()
    }

    private fun stop() {
        val f = fade ?: return
        fade = null
        target = Float.NaN
        f.cancel()
    }

    private fun set(view: View, value: Float) {
        applying = true
        try {
            view.javaClass.getMethod("setContentAlpha", Float::class.javaPrimitiveType).invoke(view, value)
        } finally {
            applying = false
        }
    }

    /** The alpha to fade from, or null for the host's write as is. */
    private fun shouldFade(rv: View, value: Float): Float? {
        if (!DirectorDrive.isOn() || value > 0.05f) return null
        // Only what a frame showed can vanish from one frame to the next.
        val current = drawnAlpha
        if (current < 0.4f || !drawnShown || !rv.isAttachedToWindow || !rv.isShown) return null
        // An animator's own frame moves it as designed.
        if (Throwable().stackTrace.any { it.methodName == "doAnimationFrame" }) return null
        val r = Rect()
        val group = rv as ViewGroup
        for (i in 0 until group.childCount) {
            val card = group.getChildAt(i)
            if (taskViewClass?.isInstance(card) != true || !card.isShown) continue
            if (LiveCard.isLive(card)) continue
            if (card.getGlobalVisibleRect(r) && r.width() > rv.rootView.width / 10) return current
        }
        return null
    }
}
