package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import android.view.ViewTreeObserver
import java.util.WeakHashMap

/**
 * M5 step 5b (plan §5.2, trace flag `w`): a closing window lands on its icon's slot placed at the
 * reference scale `S_ref` (the home screen's target), sized by the scale drawn now. The real icon
 * belongs to the home screen, scaled by s about the display center P, so when it takes over from
 * the icon layer it gets the derived counter-translation
 *
 *     δ = (r − P) · (S_ref − s) / s
 *
 * (r: its icon bounds' center at rest, screen px; δ in its parent's coordinates) and stands where
 * the layer was; δ is re-derived every frame and is gone once the scale reaches `S_ref`. It goes
 * through a free slot of the icon's `MultiTranslateDelegate` ([SLOT]; reorder, centring, QSB and
 * taskbar use others), never the raw translation the launcher's own writers sum over.
 *
 * The icon's label is hidden while its window flies (the floating text alpha, the slot Nothing's
 * pop-ups and floating views use) and fades in after the hand-over, the way iOS's appears after
 * its icon lands. Main thread.
 */
internal object IconHandover {
    /** The free `MultiTranslateDelegate` slot (of ten; 0, 1, 3, 6, 8 are the launcher's on the home screen). */
    private const val SLOT = 7

    private const val LABEL_FADE_NANOS = 250_000_000L
    private const val MAX_NANOS = 1_500_000_000L

    private class Landing(val rx: Float, val ry: Float, val ref: Float)

    private class Held(val icon: View, val landing: Landing?, val startNanos: Long) {
        var dx = 0f
        var dy = 0f
    }

    /** By floating view: where its window lands ([expect]), until the view finishes. */
    private val expected = WeakHashMap<View, Landing>()

    /** Icons whose label we hid, by icon. */
    private val labelHidden = WeakHashMap<View, Boolean>()

    private val held = LinkedHashMap<View, Held>()
    private var observer: ViewTreeObserver? = null

    /**
     * The release list (plan §5.2): a page scroll, an icon drag, a state other than the home
     * screen (drawer, arranging, folder, overview, a swipe up from home) put every placed icon
     * back on its slot at once ([ThumbReachHook] calls [endAll] itself before it gathers).
     */
    fun install(ctx: io.github.kev1nweng.nothingkit.xposed.HookContext) {
        fun after(cls: String, name: String, block: (Array<Any?>) -> Unit) = runCatching {
            ctx.findClass(cls).declaredMethods.filter { it.name == name }.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    val r = chain.proceed()
                    if (held.isNotEmpty()) runCatching { block(chain.args.toTypedArray()) }
                    r
                }
            }
        }.onFailure { ctx.logError("Icon hand-over: $name not watched", it) }
        after("com.android.launcher3.PagedView", "onPageBeginTransition") { endAll("page") }
        after("com.android.launcher3.dragndrop.DragController", "callOnDragStart") { endAll("drag") }
        after("com.android.launcher3.statemanager.StateManager", "onStateTransitionStart") { args ->
            val state = args.firstOrNull() ?: return@after
            val ordinal = runCatching { state.javaClass.getField("ordinal").getInt(state) }.getOrDefault(-1)
            if (ordinal != NORMAL) endAll("state $ordinal")
        }
    }

    /** `LauncherState.NORMAL.ordinal`. */
    private const val NORMAL = 0

    /** A closing flight claimed [icon]: its label hides until the hand-over. */
    fun hideLabel(icon: View) {
        if (setLabel(icon, 0f)) labelHidden[icon] = true
    }

    /**
     * [fiv]'s window landed with its slot at ([rx], [ry]) from the display center (rest, screen
     * px) placed at scale [ref].
     */
    fun expect(fiv: View, rx: Float, ry: Float, ref: Float) {
        expected[fiv] = Landing(rx, ry, ref)
    }

    /** [fiv]'s icon [icon] is shown again in the launcher's next frame: from then on it is placed. */
    fun begin(fiv: View, icon: View) {
        val landing = expected.remove(fiv)
        if (landing == null && labelHidden[icon] == null) return
        end(icon, "replaced")
        val h = Held(icon, landing, System.nanoTime())
        held[icon] = h
        place(h)
        val vto = icon.rootView.viewTreeObserver
        if (observer !== vto || !vto.isAlive) {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
            vto.addOnPreDrawListener(preDraw)
            observer = vto
        }
        LauncherTrace.write(
            "W hand-over ${landing?.let { "ref ${it.ref} s ${DirectorDrive.homeScaleNow()} δ ${"%.1f".format(h.dx)},${"%.1f".format(h.dy)}" } ?: "label only"}",
        )
    }

    /** [icon]'s floating view went away without landing: its label back, nothing placed. */
    fun restore(icon: View) {
        if (labelHidden.remove(icon) != null) setLabel(icon, 1f)
    }

    /** Every icon back on its slot now (the home screen is taken elsewhere: a launch, a drag, a page). */
    fun endAll(reason: String) {
        for (icon in held.keys.toList()) end(icon, reason)
    }

    private fun end(icon: View, reason: String) {
        val h = held.remove(icon) ?: return
        if (h.dx != 0f || h.dy != 0f) {
            setTranslation(icon, 0f, 0f)
            if (reason != "settled") LauncherTrace.write("W hand-over ended ($reason) with δ ${"%.1f".format(h.dx)},${"%.1f".format(h.dy)}")
        }
        if (labelHidden.remove(icon) != null) setLabel(icon, 1f)
    }

    private val preDraw: ViewTreeObserver.OnPreDrawListener = object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
            for (h in held.values.toList()) runCatching { step(h) }.onFailure { held.remove(h.icon); restore(h.icon) }
            if (held.isEmpty()) {
                observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
                observer = null
            }
            return true
        }
    }

    private fun step(h: Held) {
        val now = System.nanoTime()
        if (!h.icon.isAttachedToWindow) {
            end(h.icon, "detached")
            return
        }
        val settled = place(h)
        val fade = ((now - h.startNanos).toFloat() / LABEL_FADE_NANOS).coerceIn(0f, 1f)
        if (labelHidden[h.icon] != null) setLabel(h.icon, fade * fade * (3f - 2f * fade))
        when {
            settled && fade >= 1f -> end(h.icon, "settled")
            now - h.startNanos > MAX_NANOS -> end(h.icon, "late")
        }
    }

    /** δ for the scale drawn now; true once it is (about) gone. */
    private fun place(h: Held): Boolean {
        val l = h.landing ?: return true
        val s = DirectorDrive.homeScaleNow() ?: return true
        val f = (l.ref - s) / s.coerceAtLeast(0.01f)
        val dx = l.rx * f
        val dy = l.ry * f
        val gone = kotlin.math.abs(dx) < 0.05f && kotlin.math.abs(dy) < 0.05f
        val x = if (gone) 0f else dx
        val y = if (gone) 0f else dy
        if (x != h.dx || y != h.dy) {
            setTranslation(h.icon, x, y)
            h.dx = x
            h.dy = y
        }
        return gone
    }

    private fun setTranslation(icon: View, x: Float, y: Float) {
        runCatching {
            val delegate = icon.javaClass.getMethod("getTranslateDelegate").invoke(icon) ?: return
            val c = delegate.javaClass
            setValue(c.getMethod("getTranslationX", Int::class.javaPrimitiveType).invoke(delegate, SLOT), x)
            setValue(c.getMethod("getTranslationY", Int::class.javaPrimitiveType).invoke(delegate, SLOT), y)
        }
    }

    private fun setValue(property: Any?, v: Float) {
        property ?: return
        property.javaClass.getMethod("setValue", Float::class.javaPrimitiveType).invoke(property, v)
    }

    private fun setLabel(icon: View, alpha: Float): Boolean = runCatching {
        val p = icon.javaClass.getMethod("getFloatingViewTextAlpha").invoke(icon) ?: return false
        setValue(p, alpha)
        true
    }.getOrDefault(false)
}
