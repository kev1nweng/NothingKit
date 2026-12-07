package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method

/**
 * The Cards channel's sink (M6, plan §5.6): the core's rise ([io.github.kev1nweng.nothingkit.director.Home.rise],
 * 1 = stock's largest) is composed onto the two RecentsView properties stock moves its cards with,
 * `RECENTS_SCALE_PROPERTY` (scale × (1 − [SCALE_DROP] · r)) and `TASK_SECONDARY_TRANSLATION`
 * (+ [RISE_DP] · r along the orientation's secondary direction: up in portrait).
 *
 * Guards (review 14 §9): stock writes both properties in the same frames (the shift's playback
 * controllers, the resistance after a home hold, the non-animated `goToState(OVERVIEW)` at a
 * release's end), so every write goes through the setter hook, which records the host's value
 * (the ledger) and applies it with the rise on top; reads through the properties get the host's
 * value back while the rise is not zero, so nothing bakes it in. The frame driver re-applies the
 * ledger when the rise moves and no host write came, and redraws the live tile: a translation
 * alone does not move the running app's window (M0 #18). Main thread.
 */
internal object CardsRise {
    /** Stock's rise at its peak (the recents key over an app, measured): 9 px at 3.0 density. */
    private const val RISE_DP = 3f
    private const val SCALE_DROP = 0.0242f

    private var installed = false
    private var translation: android.util.FloatProperty<Any>? = null
    private var scale: android.util.FloatProperty<Any>? = null
    private var redraw: Method? = null
    private var orientation: Method? = null
    private var direction: Method? = null

    /** The rise applied, 0 at rest. */
    private var r = 0f

    /** The host's last values (the ledger), NaN until read. */
    private var hostScale = Float.NaN
    private var hostTranslation = Float.NaN

    fun install(ctx: HookContext) {
        val recents = ctx.findClass("com.android.quickstep.views.RecentsView")
        @Suppress("UNCHECKED_CAST")
        val t = recents.getField("TASK_SECONDARY_TRANSLATION").get(null) as android.util.FloatProperty<Any>
        @Suppress("UNCHECKED_CAST")
        val s = recents.getField("RECENTS_SCALE_PROPERTY").get(null) as android.util.FloatProperty<Any>
        guard(ctx, t, isScale = false)
        guard(ctx, s, isScale = true)
        translation = t
        scale = s
        redraw = recents.getMethod("redrawLiveTile")
        orientation = runCatching { recents.getMethod("getPagedOrientationHandler") }.getOrNull()
        installed = true
    }

    private fun guard(ctx: HookContext, property: Any, isScale: Boolean) {
        val methods = property.javaClass.declaredMethods
        // The typed setter (the bridge from FloatProperty.setValue(Object, float) calls it).
        val set = methods.first { it.name == "setValue" && it.parameterCount == 2 && it.parameterTypes[1] == Float::class.javaPrimitiveType && !it.isBridge }
        ctx.module.hook(set).intercept { chain ->
            val host = chain.getArg(1) as Float
            if (isScale) hostScale = host else hostTranslation = host
            if (r == 0f) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[1] = compose(chain.getArg(0) as View, host, isScale)
            chain.proceed(args)
        }
        val get = methods.first { it.name == "get" && it.parameterCount == 1 && !it.isBridge }
        ctx.module.hook(get).intercept { chain ->
            val host = if (isScale) hostScale else hostTranslation
            if (r != 0f && !host.isNaN()) host else chain.proceed()
        }
    }

    private fun compose(rv: View, host: Float, isScale: Boolean): Float =
        if (isScale) {
            host * (1f - SCALE_DROP * r)
        } else {
            host + directionOf(rv) * RISE_DP * rv.resources.displayMetrics.density * r
        }

    /** The orientation's secondary direction (−1 in portrait: up); 0 if unknown (no rise moves it). */
    private fun directionOf(rv: View): Float = runCatching {
        val handler = orientation?.invoke(rv) ?: return 0f
        val m = direction ?: handler.javaClass.getMethod("getSecondaryTranslationDirectionFactor").also { direction = it }
        (m.invoke(handler) as Int).toFloat()
    }.getOrDefault(0f)

    private var translationField: java.lang.reflect.Field? = null

    private fun shownTranslation(rv: View): Float = runCatching {
        val f = translationField ?: rv.javaClass.findField("mTaskViewsSecondaryTranslation").also { translationField = it }
        f.getFloat(rv)
    }.getOrDefault(Float.NaN)

    private fun Class<*>.findField(name: String): java.lang.reflect.Field {
        var c: Class<*>? = this
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }

    /** The host's own scale of the cards (the ledger, or what is shown while nothing is composed). */
    fun hostScale(rv: View): Float =
        if (r != 0f && !hostScale.isNaN()) hostScale else (scale?.get(rv) as? Float) ?: rv.scaleX

    /** The frame's rise [value] for [rv]; writes and redraws only when it changed. */
    fun apply(rv: View?, value: Float) {
        if (!installed || rv == null || value == r) return
        val s = scale ?: return
        val t = translation ?: return
        // The ledger from what is shown while nothing is composed.
        if (r == 0f) {
            hostScale = s.get(rv) as Float
            hostTranslation = t.get(rv) as Float
        }
        r = value
        // Through the guarded setters: the host's value with the rise on top (or alone at 0).
        s.setValue(rv, hostScale)
        t.setValue(rv, hostTranslation)
        runCatching { redraw?.invoke(rv) }
        LauncherTrace.write("M rise ${"%.3f".format(value)} scale ${"%.4f".format(rv.scaleX)}/${"%.4f".format(hostScale)} translation ${"%.1f".format(shownTranslation(rv))}/${"%.1f".format(hostTranslation)}")
    }
}
