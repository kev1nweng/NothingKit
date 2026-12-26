package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.Property
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.WeakHashMap
import kotlin.math.pow

/**
 * Heads-up banners fly in from fully above the screen (500ms easeOutExpo) and fly back out
 * (500ms easeInExpo), with no clip reveal.
 *
 * Stock: the appear start (`StackStateAnimator.processAnimationEvents`, reason `…headsUpAppear`) and
 * the animating-away target (`StackScrollAlgorithm.updateHeadsUpStates`, reason `…notDozing`; a
 * detached row uses `…disappear`) both come from `HeadsUpAnimator.getHeadsUpYTranslation`, only
 * `heads_up_appear_y_above_screen` above the stack top; the move is a physics spring
 * (`Flags.physicalNotificationMovement` is constant true), and `ActivatableNotificationView`'s
 * appear animation clips the row from the bottom and fades its content over 400ms.
 *
 * Here the start / target is the row's own height (plus its shadow) above the screen top, the row's
 * Y uses ViewState's interpolator path for the flight, the appear animation is skipped, and the
 * removal one (which removes the row when it ends) runs 500ms with its clip and fade held at rest.
 * Heads-up cycling (one banner replacing another) is one card changing (see [Morph]). Banners tied to a status bar chip
 * (Nothing marks a leaving banner so) would shrink toward the chip; they fly off the top too.
 */
object HeadsUpFlyHook : Hook {
    override val feature = Features.HEADS_UP_FLY

    private const val PKG = "com.android.systemui.statusbar.notification"
    private const val DURATION_MS = 500L
    private const val SHADOW_DP = 16f

    /** Pop-up handle: fades in over the fly-in's last 40%, out over the fly-out's first 30%. */
    private const val BAR_IN_START = 0.6f
    private const val BAR_OUT_END = 0.3f
    private const val HIDE_GRACE_MS = 80L

    private const val TYPE_APPEAR = 11
    private const val TYPE_DISAPPEAR = 12
    private const val TYPE_DISAPPEAR_CLICK = 13

    private val REASONS = setOf(
        "StackStateAnimator.processAnimationEvents.headsUpAppear",
        "StackStateAnimator.processAnimationEvents.disappear",
        "StackScrollAlgorithm.updateHeadsUpStates.notDozing",
    )

    private const val REASON_CYCLING_IN = "StackStateAnimator.processAnimationEvents.cyclingIn"

    private val EXPO = 1f - 2f.pow(-10f)
    private val EASE_OUT_EXPO = Interpolator { t -> if (t >= 1f) 1f else (1f - 2f.pow(-10f * t)) / EXPO }
    private val EASE_IN_EXPO = Interpolator { t -> if (t <= 0f) 0f else (2f.pow(10f * (t - 1f)) - 2f.pow(-10f)) / EXPO }

    private class Flight(val out: Boolean, val until: Long) {
        var driver: ValueAnimator? = null
        var target = 0f
        var afterEnd: (() -> Unit)? = null
    }

    /**
     * One banner replacing another (AOSP's heads-up cycling). Stock wipes the old card off downward
     * and the new one in from the top, both by clipping: made for opaque cards of one height. With
     * different heights the two edges part (a hole between the cards) and the old card jumps by the
     * difference to line the bottoms up; blur regions are SurfaceFlinger's, so the clip never
     * reaches them (the blur stood still at both cards' full size); and both pop-up handles show.
     *
     * Here it is one card: the new row takes the card over at the old one's height and place at
     * once and grows or shrinks to its own (its background's own height, which the blur region and
     * the rim follow), and the contents crossfade in it. A blur drawable erases what is under it in
     * the window, so the new row draws the old one's content over its own card. The old row only
     * lends its background for the first frames: a region shows a frame or two after it is first
     * drawn. The new row draws its card from its very first frame (started later, under the old
     * one, every region was gone for a frame).
     */
    private class Card(val from: Float) {
        /** The card's height as drawn now. */
        var height = from
        var drawn = false
        /** Frames since the new row was first drawn. */
        var ticks = 0
        var old: View? = null
        var oldAlpha = 1f
        var overlay: Drawable? = null
        val handedOver get() = ticks >= HAND_OVER_TICKS
    }

    private class Morph(val out: Boolean, val card: Card)

    /** Frames of the new card before the old one's background goes. */
    private const val HAND_OVER_TICKS = 3

    private const val TYPE_CYCLING_OUT = 16
    private const val TYPE_CYCLING_IN = 17
    private const val OUT_FADE_END = 0.3f
    private const val IN_FADE_START = 0.12f
    private const val IN_FADE_END = 0.55f

    private val morphs = WeakHashMap<View, Morph>()

    private fun smooth(t: Float) = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

    /** The banner showing now, from its appear event; main thread. */
    private var banner: java.lang.ref.WeakReference<View>? = null

    /**
     * Pairs a new banner with the one it replaces: the old one's event comes in the same batch or a
     * frame or two later, so it is the banner that was showing.
     */
    private fun startMorphs(events: List<Pair<View, Int>>, actualHeight: java.lang.reflect.Method) {
        for ((view, type) in events) {
            when (type) {
                TYPE_APPEAR -> banner = java.lang.ref.WeakReference(view)
                TYPE_DISAPPEAR, TYPE_DISAPPEAR_CLICK -> if (banner?.get() === view) banner = null
                TYPE_CYCLING_IN -> {
                    val old = events.lastOrNull { it.second == TYPE_CYCLING_OUT }?.first
                        ?: banner?.get()?.takeIf { it.isAttachedToWindow }
                    banner = java.lang.ref.WeakReference(view)
                    if (old == null || old === view) continue
                    release(old)
                    release(view)
                    val card = Card(heights[old] ?: (actualHeight.invoke(old) as Int).toFloat())
                    card.old = old
                    morphs[view] = Morph(out = false, card = card)
                    morphs[old] = Morph(out = true, card = card)
                    prepare(view, old, card)
                    cyclingY = if (old.isShown) old.translationY else null
                }
            }
        }
    }

    /** Heights of cards still changing, for a banner replaced meanwhile. */
    private val heights = WeakHashMap<View, Float>()

    private var release: (View) -> Unit = {}
    private var prepare: (new: View, old: View, card: Card) -> Unit = { _, _, _ -> }

    /** Where the old banner stands, if it shows: the new one starts there. */
    private var cyclingY: Float? = null

    private fun hookCycling(ctx: HookContext, activatable: Class<*>, clipSide: Class<*>) {
        val background = ctx.findClass("$PKG.row.NotificationBackgroundView")
        val fBackground = activatable.getDeclaredField("mBackgroundNormal").apply { isAccessible = true }
        val fFraction = activatable.getDeclaredField("mAppearAnimationFraction").apply { isAccessible = true }
        val fShift = activatable.getDeclaredField("mAppearAnimationTranslation").apply { isAccessible = true }
        val float = Float::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        val row = ctx.findClass("$PKG.row.ExpandableNotificationRow")
        val setAnimatingAway = row.getMethod("setHeadsUpAnimatingAway", Boolean::class.javaPrimitiveType)
        val isAnimatingAway = row.getMethod("isHeadsUpAnimatingAway")
        val maxRadius = row.getMethod("getMaxRadius")
        val applyRoundness = row.getMethod("applyRoundnessAndInvalidate")
        val setRadius = background.getDeclaredMethod("setRadius", float, float).apply { isAccessible = true }
        val setContentAlpha = activatable.getDeclaredMethod("setContentAlpha", float).apply { isAccessible = true }
        val setOutline = ctx.findClass("$PKG.row.ExpandableOutlineView")
            .getDeclaredMethod("setOutlineRect", float, float, float, float).apply { isAccessible = true }
        val drawing = activatable.getMethod("isDrawingAppearAnimation")
        val exClass = ctx.findClass("com.nothing.systemui.statusbar.notification.row.ExpandableNotificationRowEx")
        val getEx = row.getMethod("getEx")
        val getBar = exClass.getMethod("getHeadsupLaunchPopBarView")
        val placeBar = exClass.getMethod("updateHeadsupLaunchPopBarViewYIfNeeded")
        val fBarMargin = exClass.getDeclaredField("barBottomMargin").apply { isAccessible = true }
        val fBarHeight = exClass.getDeclaredField("barHeight").apply { isAccessible = true }
        fun moveBar(ex: Any, card: Card) {
            (getBar.invoke(ex) as View).translationY = card.height - fBarMargin.getInt(ex) - fBarHeight.getInt(ex)
        }
        // The host places the handle by the row's own height at every height change.
        val fExRow = exClass.getDeclaredField("row").apply { isAccessible = true }
        ctx.module.hook(placeBar).intercept { chain ->
            val result = chain.proceed()
            if (morphs.isNotEmpty()) runCatching {
                morphs[fExRow.get(chain.thisObject) as View]?.takeIf { !it.out }?.let { moveBar(chain.thisObject!!, it.card) }
            }
            result
        }
        for (m in row.declaredMethods) if (m.name == "setActualHeight") runCatching { ctx.deoptimize(m) }
        val fBlur = background.getDeclaredField("mBackgroundBlurDrawable").apply { isAccessible = true }
        val enableBlur = background.getDeclaredMethod("setBlurBackgroundEnabled", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        // Rows clip themselves to their own height: a card still taller than its row lost its foot.
        val expandable = ctx.findClass("$PKG.row.ExpandableView")
        val updateClipping = expandable.getDeclaredMethod("updateClipping").apply { isAccessible = true }
        ctx.module.hook(updateClipping).intercept { chain ->
            if (morphs.isEmpty() || morphs[chain.thisObject as View] == null) return@intercept chain.proceed()
            (chain.thisObject as View).clipBounds = null
            null
        }
        for (m in expandable.declaredMethods) if (m.name.startsWith("setClip") || m.name.startsWith("setActualHeight") || m.name == "onLayout") {
            runCatching { ctx.deoptimize(m) }
        }
        val getContentView = activatable.getDeclaredMethod("getContentView").apply { isAccessible = true }
        fun invalidateCard(row: View) = (fBackground.get(row) as View).invalidate()
        release = { row ->
            morphs.remove(row)?.let { morph ->
                heights.remove(row)
                runCatching {
                    applyRoundness.invoke(row)
                    updateClipping.invoke(row)
                    invalidateCard(row)
                    if (!morph.out) {
                        placeBar.invoke(getEx.invoke(row))
                        morph.card.overlay?.let { row.overlay.remove(it) }
                    }
                    // Its own leaving never came: it is an ordinary row again.
                    val old = morph.card.old
                    if (!morph.out && old != null && morphs[old]?.card === morph.card && drawing.invoke(old) != true) {
                        setContentAlpha.invoke(old, 1f)
                        setAnimatingAway.invoke(old, false)
                        release(old)
                    }
                }.onFailure { ctx.logError("Heads-up fly: cycling end failed", it) }
            }
        }

        prepare = { row, old, card ->
            runCatching {
                // Until its own event it is no banner any more and would show its list layout.
                if (isAnimatingAway.invoke(old) != true) setAnimatingAway.invoke(old, true)
                val content = getContentView.invoke(old) as? View
                if (content != null) {
                    card.overlay = OldContent(row, content, card).also {
                        it.setBounds(0, 0, row.width, row.height)
                        row.overlay.add(it)
                    }
                    setContentAlpha.invoke(old, 0f)
                }
                (getBar.invoke(getEx.invoke(old)) as View).visibility = View.GONE
                // A fresh row has no blur drawable at its first draw: an opaque card for a frame.
                if (fBlur.get(fBackground.get(old)) != null) enableBlur.invoke(fBackground.get(row), true)
                for (r in listOf(row, old)) {
                    val radius = maxRadius.invoke(r) as Float
                    setRadius.invoke(fBackground.get(r), radius, radius)
                }
            }.onFailure { ctx.logError("Heads-up fly: cycling start failed", it) }
        }
        // The old row is a list row again and flattens its corners, the new one may still be one.
        ctx.module.hook(setRadius).intercept { chain ->
            val row = if (morphs.isEmpty()) null else (chain.thisObject as View).parent as? View
            if (row == null || morphs[row] == null) return@intercept chain.proceed()
            val radius = maxRadius.invoke(row) as Float
            chain.proceed(arrayOf<Any>(radius, radius))
        }

        // The card's height: the background view checks its own field against the row's at every
        // draw and puts it back, so the height is given where it is read.
        ctx.module.hook(background.getDeclaredMethod("getActualHeight")).intercept { chain ->
            if (morphs.isEmpty()) return@intercept chain.proceed()
            val morph = morphs[(chain.thisObject as View).parent as? View] ?: return@intercept chain.proceed()
            if (!morph.out) morph.card.drawn = true
            if (morph.out && morph.card.handedOver) return@intercept 0
            Math.round(morph.card.height)
        }
        for (m in background.declaredMethods) runCatching { ctx.deoptimize(m) }

        ctx.module.hook(activatable.getDeclaredMethod("updateAppearRect", clipSide, int, int)).intercept { chain ->
            val row = chain.thisObject as View
            val morph = morphs[row] ?: return@intercept chain.proceed()
            val fraction = fFraction.getFloat(row).coerceIn(0f, 1f)
            val card = morph.card
            if (!morph.out) {
                val target = (chain.getArg(2) as Int).toFloat()
                card.height = card.from + (target - card.from) * EASE_OUT_EXPO.getInterpolation(fraction)
                heights[row] = card.height
                if (card.drawn) card.ticks++
                if (fraction == 0f || card.ticks == 0) updateClipping.invoke(row)
                moveBar(getEx.invoke(row)!!, card)
                card.oldAlpha = 1f - smooth(fraction / OUT_FADE_END)
                card.overlay?.let { row.invalidate() }
                card.old?.takeIf { morphs[it]?.card === card }?.let { old ->
                    invalidateCard(old)
                }
            }
            fShift.setFloat(row, 0f)
            setOutline.invoke(row, 0f, 0f, (chain.getArg(1) as Int).toFloat(), card.height)
            invalidateCard(row)
            null
        }
        ctx.module.hook(activatable.getDeclaredMethod("updateAppearAnimationAlpha")).intercept { chain ->
            val row = chain.thisObject as View
            val morph = morphs[row] ?: return@intercept chain.proceed()
            val fraction = fFraction.getFloat(row).coerceIn(0f, 1f)
            setContentAlpha.invoke(
                row,
                if (morph.out) 0f // drawn by the new row
                else smooth((fraction - IN_FADE_START) / (IN_FADE_END - IN_FADE_START)),
            )
            null
        }
        ctx.module.hook(activatable.getDeclaredMethod("enableAppearDrawing", Boolean::class.javaPrimitiveType)).intercept { chain ->
            if (chain.getArg(0) == false) {
                release(chain.thisObject as View)
            }
            chain.proceed()
        }
        for (c in activatable.declaredClasses) for (m in c.declaredMethods) runCatching { ctx.deoptimize(m) }
        for (m in activatable.declaredMethods) {
            if (m.name == "cancelAppearDrawing" || m.name.startsWith("perform")) runCatching { ctx.deoptimize(m) }
        }
        // The anonymous listener that ends the appear animation is not a declared class.
        for (i in 1..4) ctx.findClassOrNull("${activatable.name}\$$i")?.declaredMethods?.forEach { runCatching { ctx.deoptimize(it) } }
        cyclingHooked = true
    }

    private var cyclingHooked = false

    /** The replaced banner's content, drawn over the new one's card at [Card.oldAlpha]. */
    private class OldContent(private val row: View, private val content: View, private val card: Card) : Drawable() {
        override fun draw(canvas: Canvas) {
            val alpha = Math.round(card.oldAlpha * 255)
            if (alpha <= 0) return
            val save = canvas.save()
            canvas.clipRect(0f, 0f, row.width.toFloat(), card.height)
            canvas.saveLayerAlpha(null, alpha)
            canvas.translate(content.x, content.y)
            content.draw(canvas)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** True while the tween writes a row's translation through PhysicsPropertyAnimator. */
    private var driving = false

    private fun startFlight(
        ctx: HookContext, view: View, flight: Flight, companion: Any, setProperty: java.lang.reflect.Method,
        property: Any?, finishListener: AnimatorListenerAdapter?, endListener: Any?,
    ) {
        val from = view.translationY
        fun write(value: Float) {
            driving = true
            try {
                setProperty.invoke(companion, view, property, value, null, false, null, null)
            } finally {
                driving = false
            }
        }
        val ease = if (flight.out) EASE_IN_EXPO else EASE_OUT_EXPO
        // Nothing's pop-up handle fades in as the banner lands and out as it starts to leave.
        val bar = runCatching {
            val ex = view.javaClass.getMethod("getEx").invoke(view)
            ex.javaClass.getMethod("getHeadsupLaunchPopBarView").invoke(ex) as View
        }.getOrNull()
        fun barAlpha(f: Float) = if (flight.out) 1f - (f / BAR_OUT_END).coerceIn(0f, 1f)
        else ((f - BAR_IN_START) / (1f - BAR_IN_START)).coerceIn(0f, 1f)
        bar?.alpha = barAlpha(0f)
        val driver = ValueAnimator.ofFloat(0f, 1f).setDuration(DURATION_MS)
        driver.interpolator = LinearInterpolator()
        driver.addUpdateListener { a ->
            bar?.alpha = barAlpha(a.animatedFraction)
            runCatching { write(from + (flight.target - from) * ease.getInterpolation(a.animatedFraction)) }
                .onFailure { ctx.logError("Heads-up fly frame failed", it); a.cancel() }
        }
        finishListener?.let(driver::addListener)
        driver.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (flights[view] === flight) flights.remove(view)
                flight.afterEnd?.invoke()
                flight.afterEnd = null
                bar?.alpha = 1f
                runCatching {
                    write(flight.target)
                    endListener?.javaClass?.methods?.firstOrNull { it.name == "onAnimationEnd" && it.parameterCount == 4 }
                        ?.apply { isAccessible = true }
                        ?.invoke(endListener, null, false, flight.target, 0f)
                }.onFailure { ctx.logError("Heads-up fly end failed", it) }
            }
        })
        flight.driver = driver
        finishListener?.onAnimationStart(driver)
        driver.start()
    }

    /**
     * Nothing's pop-up drag handle under a heads-up shows 560ms after it is set heads-up
     * (`ExpandableNotificationRowEx.updateHeadsupLaunchPopBarViewVisibility`), so it popped in after
     * the banner had landed, and hides as soon as the banner starts leaving. It is a child of the
     * row, so it is shown right away and hidden after the fly-out, flies with the banner, and fades
     * in as it lands / out as it starts to leave.
     */
    private fun hookPopBar(ctx: HookContext) {
        val ex = ctx.findClass("com.nothing.systemui.statusbar.notification.row.ExpandableNotificationRowEx")
        val handler = ctx.findClass("com.android.settingslib.utils.ThreadUtils").getMethod("getUiThreadHandler")
        val runnable = ex.getMethod("getShowHeadsupLaunchPopBarViewRunnable")
        val fRow = ex.getDeclaredField("row").apply { isAccessible = true }
        val update = ex.getDeclaredMethod("updateHeadsupLaunchPopBarViewVisibility")
        val getBar = ex.getMethod("getHeadsupLaunchPopBarView")
        ctx.module.hook(update).intercept { chain ->
            // Leaving: the handle flies out with the banner and is hidden once it is gone.
            val row = runCatching { fRow.get(chain.thisObject) as View }.getOrNull()
            val flight = row?.let { flights[it] }
            if (flight != null && flight.out && flight.driver?.isRunning == true) {
                flight.afterEnd = { runCatching { update.invoke(chain.thisObject) } }
                return@intercept null
            }
            // Replaced by another banner: its handle goes as the new card takes over.
            if (row != null && morphs[row]?.out == true) return@intercept null
            val bar = runCatching { getBar.invoke(chain.thisObject) as View }.getOrNull()
            val wasVisible = bar?.visibility == View.VISIBLE
            val result = chain.proceed()
            runCatching {
                val h = handler.invoke(null) as android.os.Handler
                val r = runnable.invoke(chain.thisObject) as Runnable
                if (h.hasCallbacks(r)) {
                    h.removeCallbacks(r)
                    r.run()
                }
                // The banner stops being heads-up a frame or two before its fly-out starts: keep
                // the handle until then, and through the fly-out if one starts.
                if (row != null && bar != null && wasVisible && bar.visibility != View.VISIBLE) {
                    bar.visibility = View.VISIBLE
                    row.postDelayed({
                        val f = flights[row]
                        if (f != null && f.out && f.driver?.isRunning == true) {
                            val previous = f.afterEnd
                            f.afterEnd = { previous?.invoke(); bar.visibility = View.GONE }
                        } else {
                            bar.visibility = View.GONE
                        }
                    }, HIDE_GRACE_MS)
                }
            }.onFailure { ctx.logError("Heads-up pop bar failed", it) }
            result
        }
        for (m in ex.declaredMethods) runCatching { ctx.deoptimize(m) }
    }

    /** True while the stack decides on the animation of a banner over the closed shade; main thread. */
    private var ignoreSeen = false

    /**
     * Stock skips a banner's appear and disappear animation over the closed shade once its
     * notification is marked seen (`Flags.notificationAvalancheThrottleHun`: the shade was opened
     * while it was a banner, or it became one while rows could not be reordered), and the mark stays
     * until the notification is gone. Alerting again (a chat's next message), its row got no start
     * position; if the new content also changed its height, the resize animation, which moves Y too,
     * slid it to the top from its old place in the list, mid-screen. A pinned banner gets its appear
     * / disappear whatever was seen before.
     */
    private fun hookSeenBanners(ctx: HookContext) {
        val stack = ctx.findClass("$PKG.stack.NotificationStackScrollLayout")
        val row = ctx.findClass("$PKG.row.ExpandableNotificationRow")
        val isPinned = row.getMethod("isPinned")
        val generate = stack.declaredMethods.single {
            it.name == "generateHeadsUpAnimation" && it.parameterTypes.firstOrNull() == row
        }
        val isSeen = ctx.findClass("$PKG.collection.NotificationEntryAdapter").getDeclaredMethod("isSeenInShade")
        ctx.module.hook(isSeen).intercept { chain -> if (ignoreSeen) false else chain.proceed() }
        ctx.module.hook(generate).intercept { chain ->
            // Leaving rows were pinned until now; an appearing one that is not pinned is in the shade.
            ignoreSeen = runCatching { chain.getArg(1) == false || isPinned.invoke(chain.getArg(0)) == true }
                .getOrDefault(false)
            try {
                chain.proceed()
            } finally {
                ignoreSeen = false
            }
        }
        ctx.deoptimize(generate)
    }

    /** Rows in a fly-in / fly-out; main thread. */
    private val flights = WeakHashMap<View, Flight>()

    /** Screen top in stack coordinates, from the `getHeadsUpYTranslation` call just made. */
    private var pendingTop: Float? = null
    /** SystemUI's HeadsUpAnimator, from its first hooked call. */
    @Volatile private var headsUpAnimatorInstance: Any? = null

    override fun install(ctx: HookContext) {
        val animatorClass = ctx.findClass("$PKG.stack.StackStateAnimator")
        val eventClass = ctx.findClass("$PKG.stack.NotificationStackScrollLayout\$AnimationEvent")
        val viewState = ctx.findClass("$PKG.stack.ViewState")
        val expandableState = ctx.findClass("$PKG.stack.ExpandableViewState")
        val props = ctx.findClass("$PKG.stack.AnimationProperties")
        val headsUpAnimator = ctx.findClass("$PKG.headsup.HeadsUpAnimator")
        val activatable = ctx.findClass("$PKG.row.ActivatableNotificationView")
        val clipSide = ctx.findClass("$PKG.row.ExpandableView\$ClipSide")

        fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }
        val fType = field(eventClass, "animationType")
        val fView = field(eventClass, "mChangingView")
        val fYTranslation = field(viewState, "mYTranslation")
        val fHeight = field(expandableState, "height")
        val fIsHeadsUp = field(activatable, "mIsHeadsUpAnimation")
        val fCycling = field(activatable, "mIsHeadsUpCycling")
        val fFraction = field(activatable, "mAppearAnimationFraction")
        val getActualHeight = ctx.findClass("$PKG.row.ExpandableView").getMethod("getActualHeight")
        val shadow = SHADOW_DP * Resources.getSystem().displayMetrics.density

        // Rows that start a heads-up appear / disappear in this batch of events.
        ctx.module.hook(animatorClass.getDeclaredMethod("processAnimationEvents", ArrayList::class.java)).intercept { chain ->
            runCatching {
                val until = SystemClock.uptimeMillis() + DURATION_MS + 150
                if (cyclingHooked) {
                    startMorphs(
                        (chain.getArg(0) as ArrayList<*>).mapNotNull { e -> (fView.get(e) as? View)?.let { it to fType.getInt(e) } },
                        getActualHeight,
                    )
                }
                for (event in chain.getArg(0) as ArrayList<*>) {
                    val type = fType.getInt(event)
                    if (type != TYPE_APPEAR && type != TYPE_DISAPPEAR && type != TYPE_DISAPPEAR_CLICK) continue
                    val view = fView.get(event) as? View ?: continue
                    flights.remove(view)?.driver?.cancel()
                    flights[view] = Flight(out = type != TYPE_APPEAR, until = until)
                }
            }.onFailure { ctx.logError("Heads-up fly events failed", it) }
            chain.proceed()
        }

        // Start / target: the row's height above the screen top instead of a few dp.
        ctx.module.hook(
            headsUpAnimator.getDeclaredMethod(
                "getHeadsUpYTranslation", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            ),
        ).intercept { chain ->
            val result = chain.proceed()
            headsUpAnimatorInstance = chain.thisObject
            // A banner tied to a status bar chip leaves toward the chip (halfway up); it flies off
            // the top like the rest.
            pendingTop = if (chain.getArg(0) == false) {
                runCatching { -(headsUpAnimator.getMethod("getStackTopMargin").invoke(chain.thisObject) as Int).toFloat() }
                    .getOrNull()
            } else {
                null
            }
            result
        }
        ctx.module.hook(viewState.getDeclaredMethod("setYTranslation", Float::class.javaPrimitiveType, String::class.java))
            .intercept { chain ->
                val pending = pendingTop
                pendingTop = null
                if (chain.getArg(1) == REASON_CYCLING_IN && morphs.values.any { !it.out }) {
                    // The state still holds the row's own place, without the stock start offset.
                    val args = chain.args.toTypedArray()
                    args[0] = cyclingY ?: fYTranslation.getFloat(chain.thisObject)
                    return@intercept chain.proceed(args)
                }
                if (chain.getArg(1) !in REASONS || !expandableState.isInstance(chain.thisObject)) return@intercept chain.proceed()
                // ART may inline getHeadsUpYTranslation into its caller, skipping the hook above;
                // then the top comes from the animator seen earlier, unless the banner comes from
                // the bottom (the stock value is below the stack top).
                val top = pending ?: headsUpAnimatorInstance?.let { animator ->
                    val stock = chain.getArg(0) as Float
                    val bottom = runCatching { headsUpAnimator.getMethod("getHeadsUpAppearHeightBottom").invoke(animator) as Int }.getOrDefault(0)
                    if (bottom > 0 && stock >= bottom) null
                    else runCatching { -(headsUpAnimator.getMethod("getStackTopMargin").invoke(animator) as Int).toFloat() }.getOrNull()
                } ?: return@intercept chain.proceed()
                val height = fHeight.getInt(chain.thisObject)
                val args = chain.args.toTypedArray()
                args[0] = top - height - shadow
                chain.proceed(args)
            }

        // The flight is a tween, not the physics spring. Every translationY write of a notification
        // row goes through PhysicsPropertyAnimator.setProperty (physics is constant on); while a row
        // flies, the stack's own writes only update the target and the tween writes the value through
        // the same entry, so the physics bookkeeping (the PropertyData view tag) stays consistent.
        val animKt = ctx.findClass("$PKG.PhysicsPropertyAnimatorKt")
        val physicsProperty = ctx.findClass("$PKG.PhysicsProperty")
        val obtainData = animKt.getDeclaredMethod("obtainPropertyData", View::class.java, physicsProperty)
            .apply { isAccessible = true }
        val getProperty = physicsProperty.getMethod("getProperty")
        val getSpring = obtainData.returnType.getMethod("getAnimator")
        val companion = ctx.findClass("$PKG.PhysicsPropertyAnimator\$Companion")
        val setProperty = companion.declaredMethods.single { it.name == "setProperty" && it.parameterCount == 7 }
        val getFinishListener = props.getMethod("getAnimationFinishListener", Property::class.java)
        ctx.module.hook(setProperty).intercept { chain ->
            if (driving || flights.isEmpty() && morphs.isEmpty()) return@intercept chain.proceed()
            val view = chain.getArg(0) as View
            // A replaced banner stands still while its content fades.
            if (morphs[view]?.out == true && getProperty.invoke(chain.getArg(1)) === View.TRANSLATION_Y) return@intercept null
            val flight = flights[view] ?: return@intercept chain.proceed()
            val swallow = runCatching {
                if (getProperty.invoke(chain.getArg(1)) !== View.TRANSLATION_Y) return@runCatching false
                val value = chain.getArg(2) as Float
                if (flight.driver != null) {
                    flight.target = value
                    return@runCatching true
                }
                if (chain.getArg(4) != true) return@runCatching false // the start position
                if (SystemClock.uptimeMillis() > flight.until) {
                    flights.remove(view)
                    return@runCatching false
                }
                // Stop a spring already moving the row (e.g. leaving while still arriving).
                val spring = getSpring.invoke(obtainData.invoke(null, view, chain.getArg(1)))
                spring?.javaClass?.getMethod("cancel")?.invoke(spring)
                flight.target = value
                startFlight(ctx, view, flight, chain.thisObject, setProperty, chain.getArg(1),
                    chain.getArg(3)?.let { getFinishListener.invoke(it, View.TRANSLATION_Y) as AnimatorListenerAdapter? },
                    chain.getArg(5))
                true
            }.onFailure { ctx.logError("Heads-up fly failed", it); flights.remove(view) }.getOrDefault(false)
            if (swallow) null else chain.proceed()
        }

        fun plainHeadsUp(row: Any) = fIsHeadsUp.getBoolean(row) && !fCycling.getBoolean(row)

        // No clip reveal on appear.
        ctx.module.hook(
            activatable.getDeclaredMethod(
                "performAddAnimation", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Runnable::class.java,
            ),
        ).intercept { chain ->
            if (chain.getArg(2) != true || chain.getArg(3) != false) {
                if (morphs[chain.thisObject as View] == null) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                args[1] = DURATION_MS
                return@intercept chain.proceed(args)
            }
            activatable.getMethod("cancelAppearDrawing").invoke(chain.thisObject)
            null
        }

        // The removal animation ends the row's life: same length as the flight, clip / fade at rest.
        val remove = activatable.declaredMethods.single { it.name == "performRemoveAnimation" && it.parameterCount == 9 }
        ctx.module.hook(remove).intercept { chain ->
            if ((chain.getArg(3) != true || chain.getArg(4) != false) && morphs[chain.thisObject as View] == null) {
                return@intercept chain.proceed()
            }
            val args = chain.args.toTypedArray()
            args[0] = DURATION_MS
            chain.proceed(args)
        }
        fun atRest(name: String, vararg types: Class<*>) {
            ctx.module.hook(activatable.getDeclaredMethod(name, *types)).intercept { chain ->
                val row = chain.thisObject
                if (!plainHeadsUp(row)) return@intercept chain.proceed()
                val fraction = fFraction.getFloat(row)
                fFraction.setFloat(row, 1f)
                try {
                    chain.proceed()
                } finally {
                    fFraction.setFloat(row, fraction)
                }
            }
        }
        atRest("updateAppearRect", clipSide, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        atRest("updateAppearAnimationAlpha")

        // Small private helpers above may be inlined into their callers.
        for (m in activatable.declaredMethods) {
            if (m.name.startsWith("startAppearAnimation") || m.name.startsWith("lambda\$startAppearAnimation")) {
                runCatching { ctx.deoptimize(m) }
            }
        }
        for (m in viewState.declaredMethods) {
            if (m.name.startsWith("startYTranslation") || m.name == "animateTo" || m.name == "updateAnimationY" ||
                m.name == "applyToView"
            ) runCatching { ctx.deoptimize(m) }
        }
        for (m in expandableState.declaredMethods) if (m.name == "animateTo") runCatching { ctx.deoptimize(m) }
        // So that getHeadsUpYTranslation is not inlined there.
        for (m in ctx.findClass("$PKG.stack.StackScrollAlgorithm").declaredMethods) {
            if (m.name == "updateHeadsUpStates") runCatching { ctx.deoptimize(m) }
        }
        for (m in animatorClass.declaredMethods) {
            if (m.name == "processAnimationEvents" || m.name == "getHeadsUpYTranslationStart") runCatching { ctx.deoptimize(m) }
        }
        for (m in ctx.findClass("$PKG.PhysicsPropertyAnimator").declaredMethods) {
            if (m.name == "setProperty") runCatching { ctx.deoptimize(m) }
        }
        for (m in companion.declaredMethods) if (m.name.startsWith("setProperty")) runCatching { ctx.deoptimize(m) }
        runCatching { hookCycling(ctx, activatable, clipSide) }.onFailure { ctx.logError("Heads-up fly: cycling stays stock", it) }
        runCatching { hookPopBar(ctx) }.onFailure { ctx.logError("Heads-up fly: pop bar stays delayed", it) }
        runCatching { hookSeenBanners(ctx) }.onFailure { ctx.logError("Heads-up fly: seen banners stay unanimated", it) }
        ctx.log("Heads-up fly hooks installed")
    }
}
