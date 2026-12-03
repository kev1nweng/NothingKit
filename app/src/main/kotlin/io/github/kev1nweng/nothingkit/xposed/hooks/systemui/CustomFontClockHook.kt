package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.res.Configuration
import android.graphics.Typeface
import android.widget.TextView
import io.github.kev1nweng.nothingkit.shared.CustomFonts
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The status bar clock with a [CustomFonts] choice: Nothing's `StatusBarClock` text appearance turns
 * on `salt` (meant for Geist / Inter), and Sarasa, whose Latin comes from Inter, then swaps in its
 * alternate 1, 3, 4, 6 and 9, so the clock looked like another font than the rest of the UI. While
 * a custom font is in use ([CustomFonts.PROP] set and the font id not Nothing's Geist, 2; SystemUI's
 * `Configuration.ntFont` reads 0 with id 1 chosen, and Nothing itself only tests for 2), `salt` is
 * dropped from the clock.
 *
 * The status bar clock's font changes end in `Clock.setTypeface` (after `setTextAppearance` in
 * `PhoneStatusBarViewController.updateClockFont`), so the feature settings are cleaned there; the
 * shade header's `ScalableClock` sets `salt` after the typeface in its AndroidView update lambda,
 * which is hooked too.
 */
object CustomFontClockHook : Hook {
    override val feature = Features.SARASA_FONT
    override val targets = setOf(Packages.SYSTEM_UI)

    override fun install(ctx: HookContext) {
        val clock = ctx.findClass("com.android.systemui.statusbar.policy.Clock")
        val setTypeface = clock.getDeclaredMethod("setTypeface", Typeface::class.java)
        // Small enough to be inlined into their callers once SystemUI is compiled.
        val query = runCatching { ctx.dex(io.github.kev1nweng.nothingkit.xposed.dex.DexQueries.CLOCK_FONT) }
            .onFailure { ctx.logError("Clock font query failed", it) }.getOrNull()
        query?.let { runCatching { ctx.deoptimizeCallers(it) }.onFailure { e -> ctx.logError("Clock callers not deoptimized", e) } }
        val ntFont = runCatching { Configuration::class.java.getField("ntFont") }.getOrNull()
        fun dropSalt(view: TextView) = runCatching {
            val id = ntFont?.getInt(view.resources.configuration)
                ?: prop("persist.sys.ntfont", "1").toIntOrNull()
            if (id != 2 && CustomFonts.ALL.any { it.value == prop(CustomFonts.PROP, "") }) {
                val features = view.fontFeatureSettings
                if (features != null && "salt" in features) {
                    val kept = features.split(',').map { it.trim() }
                        .filter { it.isNotEmpty() && !it.trim('"', '\'').startsWith("salt") }
                    view.fontFeatureSettings = kept.joinToString(",").ifEmpty { null }
                }
            }
        }.onFailure { ctx.logError("Clock font features not changed", it) }
        ctx.module.hook(setTypeface).intercept { chain ->
            chain.proceed().also { dropSalt(chain.thisObject as TextView) }
        }
        // The shade header's clock (QQS / QS) sets salt after its typeface.
        val header = query?.let { runCatching { it.executables("header") }.getOrNull() }.orEmpty()
        if (header.isEmpty()) ctx.logError("Shade header clock update not found; its clock keeps salt")
        for (update in header) ctx.module.hook(update).intercept { chain ->
            chain.proceed().also { (chain.args.lastOrNull() as? TextView)?.let(::dropSalt) }
        }
    }

    private val systemProperties by lazy { Class.forName("android.os.SystemProperties") }

    private fun prop(key: String, default: String): String =
        systemProperties.getMethod("get", String::class.java, String::class.java).invoke(null, key, default) as String
}
