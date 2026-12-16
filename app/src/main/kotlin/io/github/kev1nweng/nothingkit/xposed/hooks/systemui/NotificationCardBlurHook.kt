package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim

/**
 * Blurs what is behind each notification card, so heads-up banners (and lockscreen
 * notifications) are translucent over a blurred background instead of a solid card.
 *
 * AOSP's `com.android.systemui.lockscreen_blur_for_notifications` gives every row's
 * `NotificationBackgroundView` a `BackgroundBlurDrawable` (a SurfaceFlinger blur region the size
 * and corner radius of the card, tinted with the row's color) whenever the row uses its
 * translucent background (`ActivatableNotificationView.usesBlurredBackground`), and lets rows on
 * the lockscreen use the translucent color too. Nothing builds the flag as constant `false`; it is
 * turned on and its readers deoptimized. The translucent row color itself comes from
 * [ShadeBlurHook] (Nothing's is solid), so this needs the shade blur feature on.
 */
object NotificationCardBlurHook : Hook {
    override val feature = Features.NOTIFICATION_CARD_BLUR

    private val READERS = listOf(
        "com.android.systemui.statusbar.notification.row.NotificationBackgroundView",
        "com.android.systemui.statusbar.notification.row.ActivatableNotificationView",
        "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
    )

    override fun install(ctx: HookContext) {
        val flag = ctx.findClass("com.android.systemui.Flags").getDeclaredMethod("lockscreenBlurForNotifications")
        ctx.module.hook(flag).intercept { true }
        var count = 0
        for (name in READERS) {
            val cls = ctx.findClassOrNull(name) ?: run { ctx.logError("Card blur: $name not found"); continue }
            for (m in cls.declaredMethods) runCatching { ctx.deoptimize(m); count++ }
            for (c in cls.declaredConstructors) runCatching { ctx.deoptimize(c); count++ }
            for (inner in cls.declaredClasses) for (m in inner.declaredMethods) runCatching { ctx.deoptimize(m); count++ }
        }
        ctx.log("Notification card blur on; deoptimized $count methods")
        runCatching { hookHeadsUpTransparency(ctx) }.onFailure { ctx.logError("Card blur: heads-up rows stay opaque", it) }
        runCatching { hookRegions(ctx) }.onFailure { ctx.logError("Card blur: regions failed", it) }
    }

    /** Rows whose blur drawable was drawn; main thread. */
    private val backgrounds = java.util.WeakHashMap<android.view.View, Unit>()

    /** The view's alpha times its ancestors' within the window: what the card actually shows at. */
    private fun effectiveAlpha(view: android.view.View): Float {
        var alpha = 1f
        var v: android.view.View? = view
        while (v != null) {
            alpha *= v.alpha * v.transitionAlpha
            if (v.visibility != android.view.View.VISIBLE) return 0f
            v = v.parent as? android.view.View
        }
        return alpha.coerceIn(0f, 1f)
    }

    /**
     * Glass rim of stacked cards: rows touching each other (the inner corners flattened) share
     * one gradient over the whole group, kept per background view in its own coordinates as the
     * gradient's top and bottom. Each row's group edge is lerped by its corner roundness from its
     * neighbour's (top edge = previous row's group top when the top corners are flat, its own top
     * when they are round), so rows joining or leaving a group (roundness animating) and rows
     * sliding in or out move the shared gradient smoothly. Rows move by translation, which redraws
     * nothing, so this runs before every frame of the shade window and redraws rows whose
     * gradient moved.
     */
    private val groupGradient = java.util.WeakHashMap<android.view.View, FloatArray>()
    private val watchedStacks = java.util.WeakHashMap<android.view.View, Unit>()
    private var rimGroups: ((android.view.View) -> Unit)? = null
    private var anvClass: Class<*>? = null

    private fun anvRows(ctx: HookContext): Class<*> =
        anvClass ?: ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView").also { anvClass = it }

    private fun watchStack(stackView: android.view.View) {
        if (stackView in watchedStacks || rimGroups == null || stackView.javaClass.name.let { !it.endsWith("NotificationStackScrollLayout") }) return
        watchedStacks[stackView] = Unit
        stackView.viewTreeObserver.addOnPreDrawListener {
            if (GlassRim.enabled) runCatching { rimGroups?.invoke(stackView) }
            true
        }
    }

    private class RowRim(val bg: android.view.View, val top: Float, val bottom: Float, val topRound: Float, val bottomRound: Float)

    private fun updateGroups(stackView: android.view.View, anv: Class<*>, fDrawable: java.lang.reflect.Field, fRadii: java.lang.reflect.Field) {
        val group = stackView as? android.view.ViewGroup ?: return
        val fNormal = anvNormalField ?: anv.getDeclaredField("mBackgroundNormal").apply { isAccessible = true }.also { anvNormalField = it }
        val rows = ArrayList<RowRim>()
        var maxRadius = 1f
        var minRadius = Float.MAX_VALUE
        val raw = ArrayList<Pair<android.view.View, FloatArray>>()
        for (i in 0 until group.childCount) {
            val row = group.getChildAt(i)
            if (!anv.isInstance(row) || row.visibility != android.view.View.VISIBLE) continue
            val bg = fNormal.get(row) as? android.view.View ?: continue
            if (bg !in backgrounds) continue
            val drawable = fDrawable.get(bg) as? android.graphics.drawable.Drawable ?: continue
            val b = drawable.bounds
            if (b.height() <= 0) continue
            val radii = fRadii.get(bg) as FloatArray
            for (r in radii) { if (r > maxRadius) maxRadius = r; if (r < minRadius) minRadius = r }
            val offset = row.y + bg.y
            raw += bg to floatArrayOf(offset + b.top, offset + b.bottom, radii[0], radii[4])
        }
        // Nothing's joined corners keep a small radius (12px against 48px), so roundness runs from
        // the smallest radius on screen to the largest.
        val span = maxRadius - minRadius
        fun round(r: Float) = if (span < 1f) 1f else ((r - minRadius) / span).coerceIn(0f, 1f)
        for ((bg, v) in raw) rows += RowRim(bg, v[0], v[1], round(v[2]), round(v[3]))
        rows.sortBy { it.top }
        val n = rows.size
        val gTop = FloatArray(n)
        val gBottom = FloatArray(n)
        for (i in 0 until n) {
            val r = rows[i]
            gTop[i] = if (i == 0) r.top else gTop[i - 1] + (r.top - gTop[i - 1]) * r.topRound
        }
        for (i in n - 1 downTo 0) {
            val r = rows[i]
            gBottom[i] = if (i == n - 1) r.bottom else gBottom[i + 1] + (r.bottom - gBottom[i + 1]) * r.bottomRound
        }
        for (i in 0 until n) {
            val r = rows[i]
            val offset = r.top - (fDrawable.get(r.bg) as android.graphics.drawable.Drawable).bounds.top
            val top = gTop[i] - offset
            val bottom = gBottom[i] - offset
            val old = groupGradient[r.bg]
            if (old == null || kotlin.math.abs(old[0] - top) > 0.5f || kotlin.math.abs(old[1] - bottom) > 0.5f) {
                groupGradient[r.bg] = floatArrayOf(top, bottom)
                r.bg.invalidate()
            }
        }
    }

    private var anvNormalField: java.lang.reflect.Field? = null

    /**
     * Each card's blur is a SurfaceFlinger blur region of the whole shade window, applied under it
     * at the drawable's own alpha. View alpha does not reach it: the notification shelf,
     * transparent while the shade opens, blurred a card-sized strip sliding down with the finger,
     * and the list fading under the bouncer left blurred rectangles. The drawable's alpha (the
     * region's blend in SurfaceFlinger) is the row's `mDrawableAlpha` times the card's alpha and
     * its ancestors'. Scaling the radius instead left fading cards sharper than the shade's own
     * window blur behind them. Alpha changes don't redraw, so it is re-applied from the card's and
     * the list's `setAlpha` (the list fades in on wake: cards kept the 0 they got asleep).
     */
    private fun hookRegions(ctx: HookContext) {
        val bg = ctx.findClass("com.android.systemui.statusbar.notification.row.NotificationBackgroundView")
        val blurClass = ctx.findClass("com.android.internal.graphics.drawable.BackgroundBlurDrawable")
        val fDrawable = bg.getDeclaredField("mBackgroundBlurDrawable").apply { isAccessible = true }
        val setRadius = blurClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
        val fDrawableAlpha = bg.getDeclaredField("mDrawableAlpha").apply { isAccessible = true }
        val hold = runCatching { LaunchHold(ctx) }.onFailure { ctx.logError("Card blur: no launch hold", it) }.getOrNull()
        var radius = -1
        fun alphaOf(view: android.view.View) =
            if (hold?.holds(view) == true) 0 else (fDrawableAlpha.getInt(view) * effectiveAlpha(view)).toInt().coerceIn(0, 255)
        fun apply(view: android.view.View) {
            val drawable = fDrawable.get(view) ?: return
            if (radius < 0) {
                val id = view.resources.getIdentifier("notification_background_blur_radius", "dimen", view.context.packageName)
                radius = if (id != 0) view.resources.getDimensionPixelSize(id) else return
            }
            setRadius.invoke(drawable, radius)
            (drawable as android.graphics.drawable.Drawable).alpha = alphaOf(view)
        }
        // The hold starts and ends without the cards redrawing: before each frame of the shade
        // window, the regions' alphas are brought up to date.
        val watchedRoots = java.util.WeakHashMap<android.view.View, Unit>()
        var holdFailed = false
        fun watchRoot(view: android.view.View) {
            // A card drawn while detached (into a snapshot) has no window's observer yet.
            if (!view.isAttachedToWindow) return
            val root = view.rootView ?: return
            if (root in watchedRoots) return
            watchedRoots[root] = Unit
            root.viewTreeObserver.addOnPreDrawListener {
                runCatching {
                    val views = backgrounds.keys.toList()
                    hold?.update(views)
                    for (v in views) {
                        val d = fDrawable.get(v) as? android.graphics.drawable.Drawable ?: continue
                        val a = alphaOf(v)
                        if (d.alpha != a) {
                            d.alpha = a
                            v.invalidate()
                        }
                    }
                }.onFailure {
                    if (!holdFailed) ctx.logError("Card blur: launch hold failed", it)
                    holdFailed = true
                }
                true
            }
        }
        // AOSP creates the blur drawable only once the view is attached and colors it mNormalColor,
        // dropping a tint set before that (colorized notifications such as screen recording's red
        // turned into a pale card under white text): it gets the view's tint here.
        val fTint = bg.getDeclaredField("mTintColor").apply { isAccessible = true }
        val setColor = blurClass.getMethod("setColor", Int::class.javaPrimitiveType)
        val colored = java.util.WeakHashMap<Any, Int>()
        val fRadii = bg.getDeclaredField("mCornerRadii").apply { isAccessible = true }
        var rimFailed = false
        val draw = bg.getDeclaredMethod("draw", android.graphics.Canvas::class.java, android.graphics.drawable.Drawable::class.java)
        ctx.module.hook(draw).intercept { chain ->
            val drawable = chain.getArg(1)
            if (blurClass.isInstance(drawable)) runCatching {
                val view = chain.thisObject as android.view.View
                backgrounds[view] = Unit
                watchRoot(view)
                val tint = fTint.getInt(view)
                if (tint != 0 && colored[drawable] != tint) {
                    colored[drawable] = tint
                    setColor.invoke(drawable, tint)
                }
                apply(view)
            }.onFailure { if (!holdFailed) ctx.logError("Card blur: draw failed", it); holdFailed = true }
            val result = chain.proceed()
            if (GlassRim.enabled && blurClass.isInstance(drawable)) runCatching {
                val view = chain.thisObject as android.view.View
                // Children of an expanded group sit inside the summary row's card, which draws the
                // group's rim: their own (square top, inset a pixel) doubled its sides.
                if (view.parent?.parent?.javaClass?.name?.endsWith("NotificationChildrenContainer") == true) return@runCatching
                val b = (drawable as android.graphics.drawable.Drawable).bounds
                val radii = fRadii.get(view) as FloatArray
                (view.parent?.parent as? android.view.View)?.let { watchStack(it) }
                val g = groupGradient[view]
                val alpha = GlassRim.alphaFor(view.parent)
                if (alpha <= 0f) return@runCatching
                GlassRim.draw(chain.getArg(0) as android.graphics.Canvas, view.context.resources.displayMetrics.density,
                    GlassRim.isDark(view.context), b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                    radii, alpha, g?.get(0) ?: b.top.toFloat(), g?.get(1) ?: b.bottom.toFloat())
            }.onFailure { if (!rimFailed) ctx.logError("Glass rim on notification cards failed", it); rimFailed = true }
            result
        }
        rimGroups = { stackView -> updateGroups(stackView, anvRows(ctx), fDrawable, fRadii) }
        // View alpha is a RenderNode property: changing it does not redraw, so re-apply here.
        val anv = ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView")
        val fNormal = anv.getDeclaredField("mBackgroundNormal").apply { isAccessible = true }
        val stack = ctx.findClass("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout")
        ctx.module.hook(android.view.View::class.java.getMethod("setAlpha", Float::class.javaPrimitiveType)).intercept { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (anv.isInstance(self)) runCatching {
                val bgView = fNormal.get(self) as? android.view.View
                if (bgView != null && bgView in backgrounds) {
                    apply(bgView)
                    bgView.invalidate()
                }
            } else if (stack.isInstance(self)) runCatching {
                // The whole list fading (wake from AOD / doze, SystemUI start) redraws no card.
                for (view in backgrounds.keys.toList()) {
                    apply(view)
                    view.invalidate()
                }
            }
            result
        }
    }

    /**
     * After a launch from the shade, the other cards keep no blur until the shade window hides.
     * The launched row ends its expand animation hidden (INVISIBLE), but the shade stays in its
     * expanded state for another ≈380ms, until the scene goes to Gone and the window root to GONE,
     * so the other rows draw again at full alpha meanwhile. The window is not on screen then, but
     * its last buffer, with those rows' blur regions in it (their content is not), was shown again
     * for a frame or two as the window went away: card-shaped blur over the opened app. From the
     * frame the launched row is hidden, every other region in its window is held at 0; a launch
     * that is cancelled brings the row back, and the hold with it. The launch is told by the row's
     * own `isExpandAnimationRunning`.
     *
     * A launch from anything else in the shade (the media player, a tile's long press, the footer)
     * has no row to tell it and left the same frame. There the shade collapses at once when the
     * launch animation ends (`StatusBarTransitionAnimatorController.onTransitionAnimationEnd`, the
     * wrapper of every launch from the shade window, then `instantCollapseShade`): no frame is
     * drawn after it, so the regions are taken off the window's surface in a transaction of their
     * own right before, and held at 0 until the window root is hidden, [OTHER_MAX_MS] at most.
     */
    private const val OTHER_MAX_MS = 700L

    private class LaunchHold(ctx: HookContext) {
        private val row = ctx.findClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
        private val expandRunning = ctx.findClass("com.android.systemui.statusbar.notification.row.ExpandableView")
            .getMethod("isExpandAnimationRunning")
        private var launched: java.lang.ref.WeakReference<android.view.View>? = null
        private var held = false

        /** A launch from elsewhere in the shade ended: its window root, and when. */
        private var otherRoot: java.lang.ref.WeakReference<android.view.View>? = null
        private var otherSince = 0L
        private var lastRoot: java.lang.ref.WeakReference<android.view.View>? = null

        init {
            runCatching {
                val controller = ctx.findClass("com.android.systemui.statusbar.phone.StatusBarTransitionAnimatorController")
                val viewRoot = android.view.View::class.java.getMethod("getViewRootImpl")
                val surfaceOf = ctx.findClass("android.view.ViewRootImpl").getMethod("getSurfaceControl")
                val setRegions = android.view.SurfaceControl.Transaction::class.java
                    .getMethod("setBlurRegions", android.view.SurfaceControl::class.java, Array<FloatArray>::class.java)
                ctx.module.hook(controller.getMethod("onTransitionAnimationEnd", Boolean::class.javaPrimitiveType)).intercept { chain ->
                    // Before the host's end: it collapses the shade at once (scene Gone, instant),
                    // and the window draws no more frame to drop the regions in.
                    runCatching {
                        val root = lastRoot?.get()
                        if (root != null && root.isAttachedToWindow && root.visibility == android.view.View.VISIBLE) {
                            otherRoot = java.lang.ref.WeakReference(root)
                            otherSince = android.os.SystemClock.uptimeMillis()
                            // So the regions go off the window's surface now, not with a frame.
                            runCatching {
                                val sc = surfaceOf.invoke(viewRoot.invoke(root)) as? android.view.SurfaceControl
                                if (sc != null && sc.isValid) {
                                    android.view.SurfaceControl.Transaction().use { t ->
                                        setRegions.invoke(t, sc, emptyArray<FloatArray>())
                                        t.apply()
                                    }
                                }
                            }.onFailure { ctx.logError("Card blur: regions not cleared at a launch's end", it) }
                            ctx.log("Card blur: a launch from the shade ended, regions cleared")
                            // The regions follow at the window's next pre-draw.
                            root.invalidate()
                            // A hidden window draws no frame to end the hold in, and the shade may
                            // be opened again right away: watched until it is hidden or time is up.
                            val since = otherSince
                            val watch = object : Runnable {
                                override fun run() {
                                    if (otherRoot?.get() !== root || otherSince != since) return
                                    val over = !root.isAttachedToWindow || root.visibility != android.view.View.VISIBLE ||
                                        android.os.SystemClock.uptimeMillis() - since > OTHER_MAX_MS
                                    if (over) {
                                        otherRoot = null
                                        root.invalidate()
                                    } else {
                                        root.postDelayed(this, 50)
                                    }
                                }
                            }
                            root.postDelayed(watch, 50)
                        }
                    }
                    chain.proceed()
                }
            }.onFailure { ctx.logError("Card blur: launches from outside a notification keep their last frame's blur", it) }
        }

        private fun rowOf(view: android.view.View): android.view.View? {
            var v: android.view.View? = view
            while (v != null && !row.isInstance(v)) v = v.parent as? android.view.View
            return v
        }

        /** Before each frame of the shade window: notes a launching row, ends the hold. */
        fun update(views: Collection<android.view.View>) {
            views.firstOrNull { it.isAttachedToWindow }?.rootView?.let { if (lastRoot?.get() !== it) lastRoot = java.lang.ref.WeakReference(it) }
            otherRoot?.get().let { root ->
                if (root == null || !root.isAttachedToWindow || root.visibility != android.view.View.VISIBLE ||
                    android.os.SystemClock.uptimeMillis() - otherSince > OTHER_MAX_MS
                ) otherRoot = null
            }
            for (v in views) {
                val r = rowOf(v) ?: continue
                if (expandRunning.invoke(r) != true || launched?.get() === r) continue
                launched = java.lang.ref.WeakReference(r)
            }
            val r = launched?.get() ?: return
            val visible = r.visibility == android.view.View.VISIBLE && expandRunning.invoke(r) != true
            if (!r.isAttachedToWindow || visible || r.rootView.visibility != android.view.View.VISIBLE) {
                launched = null
                held = false
            } else if (r.visibility != android.view.View.VISIBLE) {
                held = true
            }
        }

        /** Whether [view]'s region is held at 0: another card's, in the launched row's window. */
        fun holds(view: android.view.View): Boolean {
            otherRoot?.get()?.let { if (view.rootView === it) return true }
            if (!held) return false
            val r = launched?.get() ?: return false
            if (view.rootView !== r.rootView) return false
            var v: android.view.View? = view
            while (v != null) {
                if (v === r) return false
                v = v.parent as? android.view.View
            }
            return true
        }
    }

    /**
     * `ExpandableNotificationRow.usesTransparentBackground` is false while the row
     * `mustStayOnScreen()` (heads-up), so AOSP keeps banners opaque (`mOpaqueColor`, and no blur
     * drawable when blur support arrives while it is showing). Here that condition is dropped; the
     * rest (blur supported, group parent transparent) is AOSP's. AOSP also turns banners opaque
     * for their disappear animation (`mHeadsupDisappearRunning`); here they stay translucent while
     * they fly out.
     */
    private fun hookHeadsUpTransparency(ctx: HookContext) {
        val anv = ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView")
        val row = ctx.findClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
        fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }
        val blurSupported = field(anv, "mIsBlurSupported")
        val parent = field(row, "mNotificationParent")
        val isChildInGroup = row.getMethod("isChildInGroup")
        val method = row.getDeclaredMethod("usesTransparentBackground")
        ctx.module.hook(method).intercept { chain ->
            if (chain.proceed() == true) return@intercept true
            val self = chain.thisObject
            // AOSP's super check with lockscreen blur on: just blur support.
            blurSupported.getBoolean(self) &&
                (isChildInGroup.invoke(self) != true || parent.get(self)?.let { method.invoke(it) } == true)
        }
    }
}
