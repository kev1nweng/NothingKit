package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import android.animation.ArgbEvaluator
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim
import io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve
import io.github.kev1nweng.nothingkit.xposed.util.SpeedSamples

/**
 * Dragging a heads-up notification down into a pop-up window (`HeadsUpTouchHelperEx`) resizes
 * the notification three times: the drag scrubs it to 2/3 of a predicted rect
 * (`calculatePopWindowRect`: a 9:16 window plus 12/16/8dp cover margins), the release grows it to
 * that rect (500ms remainder + 200ms), and once WM starts the pop-up, an overlay morphs from the
 * predicted rect to the real window bounds (300ms). The predicted rect is taller than the real
 * window, so the notification shrinks, overshoots, then shrinks again.
 *
 * Here the row's drag path (`createMoveToSmallPopWindowAnimator`) ends at the real window bounds:
 * the predicted rect is replaced with one whose 2/3 is the target, the drag scrubs that path
 * linearly up to [DRAG_SHARE] of it (so an overlong drag still eases in), and the release finishes
 * it from where the finger left it with the system spring ([SpringCurve], as long as it takes to settle), carrying the
 * drag's speed along the path.
 * Then the overlay is shown at the target and the pop-up is launched, skipping the grow step. The
 * real bounds are only known once WM starts the pop-up (`startLaunchHandoffMorph`), so the target
 * is the last pop-up's bounds for the same screen / app orientation (kept in SystemUI's
 * device-protected prefs); the first time it falls back to Nothing's rect without margins and
 * Nothing's handoff morph corrects the rest.
 *
 * A release short of the launch threshold (`restoreDragToLaunchPop`, `trackingAnimator.reverse()`)
 * runs the path back the same way.
 *
 * With translucent rows (`ShadeBlurHook` / card blur) the growing row showed the blurred material
 * and then cut to Nothing's opaque cover overlay. Along the path the row's tint goes from its own
 * color to the row's opaque color (`mOpaqueColor`), which covers its blur region, and the overlay
 * is filled with that same color.
 */
object NotificationPopUpExpoHook : Hook {
    override val feature = Features.NOTIFICATION_POPUP_EXPO

    private const val HELPER = "com.nothing.systemui.statusbar.phone.HeadsUpTouchHelperEx"
    private const val DURATION_MS = 500L
    private const val SMALL_FACTOR = 2f / 3f
    private const val PREFS = "nothingkit_popup"

    /** Share of the path a full drag covers, so the release always has an eased remainder. */
    private const val DRAG_SHARE = 0.6f

    /** Duration of the path in Nothing's scrub time (it seeks progress × 500ms). */
    private val PATH_MS = (500 / DRAG_SHARE).toLong()

    /** Path fraction over time while the finger drags (main thread). */
    private val dragSamples = SpeedSamples()

    /** One of our release drivers moves the path (its frames are not the finger's). */
    private var driving = false

    /** Target pop-up bounds (screen px) by [key]; main thread. */
    private val popUpTargets = HashMap<String, Rect>()

    /** Key and target of the drag being set up; written on Nothing's worker, read on main. */
    @Volatile private var currentKey: String? = null
    @Volatile private var currentTarget: RectF? = null

    /** Opaque color the dragged row ends in, for the cover overlay; null with an opaque row. */
    @Volatile private var solidColor: Int? = null

    /** Row whose tint is faded along the drag path, and its current tint; main thread. */
    @Volatile private var fadeRow: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var fadeColor: Int? = null

    private fun releaseTint(updateTint: java.lang.reflect.Method) {
        val row = fadeRow?.get()
        fadeRow = null
        fadeColor = null
        GlassRim.fadingRow = null
        GlassRim.fadingAlpha = 1f
        if (row != null) updateTint.invoke(row)
    }

    override fun install(ctx: HookContext) {
        val helper = ctx.findClass(HELPER)
        val row = ctx.findClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
        val hum = ctx.findClass("com.android.systemui.statusbar.notification.headsup.HeadsUpManager")
        val panel = ctx.findClass(
            "com.android.systemui.statusbar.notification.headsup.HeadsUpTouchHelper\$HeadsUpNotificationViewController",
        )
        fun field(name: String) = helper.getDeclaredField(name).apply { isAccessible = true }
        val fProgress = field("launchPopProgress")
        val fForce = field("forceLaunchPop")
        val fScreenOn = field("isScreenOn")
        val fTracking = field("trackingAnimator")
        val fAnimView = field("animationView")
        val fLayout = field("layout")
        val fShouldLaunch = field("shouldLaunchPop")
        val fContext = field("context")
        val launchPopView = helper.getDeclaredMethod("launchPopView", hum, row, panel).apply { isAccessible = true }
        val startAlpha = helper.getDeclaredMethod("startAlphaAnimateViewAnimation", View::class.java, row)
            .apply { isAccessible = true }
        val neutralize = helper.getDeclaredMethod("neutralizeForScreenOff", hum, row, panel, String::class.java).apply { isAccessible = true }
        val leftAnchor = helper.getDeclaredMethod(
            "leftAnchorInParent", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        // Predicted rect → one whose 2/3 (Nothing's "small" step) is the target.
        val calc = helper.getDeclaredMethod(
            "calculatePopWindowRect", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Rect::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Point::class.java,
        )
        ctx.module.hook(calc).intercept { chain ->
            val predicted = chain.proceed() as RectF
            runCatching {
                val key = "${chain.getArg(0)}x${chain.getArg(1)}_${chain.getArg(3)}_${chain.getArg(4)}"
                val center = chain.getArg(5) as Point
                val known = synchronized(popUpTargets) {
                    popUpTargets[key] ?: load(fContext.get(chain.thisObject) as Context, key)?.also { popUpTargets[key] = it }
                }
                val target = known?.let { RectF(it) } ?: run {
                    val d = android.content.res.Resources.getSystem().displayMetrics.density
                    RectF(predicted.left + 12 * d, predicted.top + 16 * d, predicted.right - 12 * d, predicted.bottom - 8 * d)
                }
                currentKey = key
                currentTarget = target
                val w = target.width() / SMALL_FACTOR
                val left = center.x + (target.left - center.x) / SMALL_FACTOR
                RectF(left, target.top, left + w, target.top + target.height() / SMALL_FACTOR)
            }.onFailure { ctx.logError("Pop-up target failed", it) }.getOrDefault(predicted)
        }

        // The drag follows the finger linearly along that path.
        val anv = ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView")
        val getTint = anv.getMethod("getCurrentBackgroundTint")
        val setTint = anv.getDeclaredMethod("setBackgroundTintColor", Int::class.javaPrimitiveType).apply { isAccessible = true }
        val updateTint = anv.getDeclaredMethod("updateBackgroundTint").apply { isAccessible = true }
        val fOpaque = anv.getDeclaredField("mOpaqueColor").apply { isAccessible = true }
        ctx.module.hook(helper.getDeclaredMethod("createMoveToSmallPopWindowAnimator", row, Rect::class.java)).intercept { chain ->
            val set = chain.proceed() as AnimatorSet
            runCatching {
                set.interpolator = LinearInterpolator()
                set.childAnimations.forEach {
                    it.interpolator = LinearInterpolator()
                    // Nothing scrubs progress × 500ms: the drag covers DRAG_SHARE of the path.
                    it.duration = PATH_MS
                }
            }
            solidColor = null
            // The drag's speed along the path, for the release to carry on with it.
            dragSamples.clear()
            val owner = chain.thisObject
            (set.childAnimations.firstOrNull() as? ValueAnimator)?.addUpdateListener {
                if (driving) return@addUpdateListener
                runCatching { dragSamples.add(android.os.SystemClock.uptimeMillis(), (fProgress.get(owner) as Float) * DRAG_SHARE) }
            }
            runCatching {
                val picked = chain.getArg(0)
                releaseTint(updateTint)
                val from = getTint.invoke(picked) as Int
                if (Color.alpha(from) == 255) return@runCatching
                val to = (fOpaque.getInt(picked)) or (0xFF shl 24)
                solidColor = to
                fadeRow = java.lang.ref.WeakReference(picked)
                val evaluator = ArgbEvaluator()
                (set.childAnimations.firstOrNull() as? ValueAnimator)?.addUpdateListener { a ->
                    if (fadeRow?.get() !== picked) return@addUpdateListener
                    val k = a.animatedFraction.coerceIn(0f, 1f)
                    fadeColor = evaluator.evaluate(k, from, to) as Int
                    GlassRim.fadingRow = java.lang.ref.WeakReference(picked as View)
                    GlassRim.fadingAlpha = 1f - k
                    runCatching { setTint.invoke(picked, fadeColor) }
                }
            }.onFailure { ctx.logError("Pop-up tint fade failed", it) }
            set
        }

        // Nothing re-applies the row's tint every frame of the drag: hold the faded one meanwhile.
        ctx.module.hook(setTint).intercept { chain ->
            val color = fadeColor
            if (color != null && fadeRow?.get() === chain.thisObject) {
                val args = chain.args.toTypedArray()
                args[0] = color
                chain.proceed(args)
            } else chain.proceed()
        }
        // Back to the row's own tint once Nothing puts it back, or once the pop-up has taken over.
        val restore = helper.declaredMethods.firstOrNull { it.name == "restoreState" && it.parameterCount == 6 }
        if (restore != null) ctx.module.hook(restore).intercept { chain ->
            val result = chain.proceed()
            runCatching { releaseTint(updateTint) }
            result
        } else ctx.logError("Pop-up: restoreState not found")
        ctx.module.hook(helper.getDeclaredMethod("completeLaunchHandoff")).intercept { chain ->
            runCatching { releaseTint(updateTint) }
            chain.proceed()
        }

        // A release short of the threshold runs the path back on the release spring, not Nothing's linear reverse.
        val restoreDefault = helper.declaredMethods.firstOrNull { it.name == "restoreState\$default" }?.apply { isAccessible = true }
        ctx.module.hook(helper.getDeclaredMethod("restoreDragToLaunchPop", hum, row, panel, Boolean::class.javaPrimitiveType)).intercept { chain ->
            val self = chain.thisObject
            val tracking = fTracking.get(self) as AnimatorSet?
            if (chain.getArg(3) == true || tracking == null || restoreDefault == null) return@intercept chain.proceed()
            val headsUp = chain.getArg(0)
            val picked = chain.getArg(1)
            val panelArg = chain.getArg(2)
            val start = tracking.currentPlayTime
            val release = SpringCurve.of(dragSamples.rate(), start.toFloat() / PATH_MS, 0f)
            driving = true
            val driver = ValueAnimator.ofFloat(0f, 1f).setDuration(release.durationMs)
            driver.interpolator = LinearInterpolator()
            driver.addUpdateListener { a ->
                if (fTracking.get(self) !== tracking) { a.cancel(); return@addUpdateListener }
                runCatching { tracking.currentPlayTime = (start * (1f - release.getInterpolation(a.animatedFraction))).toLong() }
                    .onFailure { ctx.logError("Pop-up restore drive failed", it); a.cancel() }
            }
            driver.addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true; driving = false }
                override fun onAnimationEnd(animation: Animator) {
                    driving = false
                    if (cancelled) return
                    runCatching {
                        restoreDefault.invoke(null, self, headsUp, picked, panelArg, false, false, false, 48, null)
                    }.onFailure { ctx.logError("Pop-up restore failed", it) }
                }
            })
            driver.start()
            null
        }

        // The real bounds, for next time.
        ctx.module.hook(helper.getDeclaredMethod("startLaunchHandoffMorph", Rect::class.java, Long::class.javaPrimitiveType)).intercept { chain ->
            runCatching {
                val bounds = Rect(chain.getArg(0) as Rect)
                val key = currentKey
                ctx.log("Pop-up bounds $bounds (target was ${currentTarget?.let { Rect().also(it::round) }})")
                if (key != null) {
                    synchronized(popUpTargets) { popUpTargets[key] = bounds }
                    save(fContext.get(chain.thisObject) as Context, key, bounds)
                }
            }
            chain.proceed()
        }

        val finalAnimator = helper.getDeclaredMethod(
            "startFinalAnimator", hum, row, panel, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        ctx.module.hook(finalAnimator).intercept { chain ->
            val self = chain.thisObject
            val tracking = fTracking.get(self) as AnimatorSet?
            val view = fAnimView.get(self) as View?
            val target = currentTarget
            val launching = ((fProgress.get(self) as Float) > 0.5f || fForce.get(self) == true) &&
                chain.getArg(3) == false && fScreenOn.get(self) == true
            if (!launching || tracking == null || view == null || target == null) return@intercept chain.proceed()

            // Let Nothing set up the launch state, but have it start an empty set.
            fTracking.set(self, AnimatorSet())
            val result = try {
                chain.proceed()
            } finally {
                fTracking.set(self, tracking)
            }
            val headsUp = chain.getArg(0)
            val picked = chain.getArg(1)
            val panelArg = chain.getArg(2)
            val from = ((fProgress.get(self) as Float) * DRAG_SHARE).coerceIn(0f, 1f)
            val total = PATH_MS
            val release = SpringCurve.of(dragSamples.rate(), from, 1f)
            driving = true
            val driver = ValueAnimator.ofFloat(0f, 1f).setDuration(release.durationMs)
            driver.interpolator = LinearInterpolator()
            driver.addUpdateListener { a ->
                if (fTracking.get(self) !== tracking) { a.cancel(); return@addUpdateListener }
                val f = from + (1f - from) * release.getInterpolation(a.animatedFraction)
                runCatching { tracking.currentPlayTime = (f * total).toLong() }
                    .onFailure { ctx.logError("Pop-up drive failed", it); a.cancel() }
            }
            driver.addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true; driving = false }
                override fun onAnimationEnd(animation: Animator) {
                    driving = false
                    if (cancelled || fShouldLaunch.get(self) != true) return
                    runCatching {
                        if (fScreenOn.get(self) != true) {
                            neutralize.invoke(self, headsUp, picked, panelArg, "popUpExpoEnd")
                            return@runCatching
                        }
                        place(view, fLayout.get(self) as View, target, leftAnchor, self)
                        logRow(ctx, picked as View, target)
                        solidColor?.let { view.background?.colorFilter = PorterDuffColorFilter(it, PorterDuff.Mode.SRC_ATOP) }
                        view.alpha = 1f
                        view.visibility = View.VISIBLE
                        launchPopView.invoke(self, headsUp, picked, panelArg)
                        startAlpha.invoke(self, view, picked)
                    }.onFailure { ctx.logError("Pop-up launch failed", it) }
                }
            })
            driver.start()
            result
        }
    }

    /** Puts Nothing's cover overlay at [target] (screen px), as `startLaunchHandoffMorph` lays it out. */
    private fun place(view: View, layout: View, target: RectF, leftAnchor: java.lang.reflect.Method, helper: Any) {
        val loc = IntArray(2).also(layout::getLocationOnScreen)
        val lp = view.layoutParams
        lp.width = target.width().toInt()
        lp.height = target.height().toInt()
        view.layoutParams = lp
        val parentWidth = (view.parent as? View)?.width ?: layout.width
        val rtl = layout.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val anchor = leftAnchor.invoke(helper, rtl, parentWidth, target.width()) as Float
        view.translationX = target.left - loc[0] - anchor
        view.translationY = target.top - loc[1]
    }

    private fun logRow(ctx: HookContext, row: View, target: RectF) {
        val loc = IntArray(2).also(row::getLocationOnScreen)
        val h = runCatching { row.javaClass.getMethod("getActualHeight").invoke(row) as Int }.getOrDefault(row.height)
        ctx.log("Pop-up release end: row ${row.width}x$h@${loc[0]},${loc[1]} target ${target.width().toInt()}x${target.height().toInt()}@${target.left.toInt()},${target.top.toInt()}")
    }

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context, key: String): Rect? =
        runCatching { prefs(context).getString(key, null)?.let(Rect::unflattenFromString) }.getOrNull()

    private fun save(context: Context, key: String, bounds: Rect) {
        runCatching { prefs(context).edit().putString(key, bounds.flattenToString()).apply() }
    }
}
