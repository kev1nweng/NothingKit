package io.github.kev1nweng.nothingkit.xposed.hooks.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.HostText
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.shared.SarasaFont
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/**
 * Adds a "Sarasa Gothic" card to Nothing's default-font dialog (显示 → 默认字体,
 * `DisplayDefaultFontDialogFragment`), next to Roboto (font id 1) and Nothing / Geist (id 2).
 *
 * Choosing it applies font id 1 like the Roboto card and sets [SarasaFont.PROP], which the
 * ksu-sarasa-font module reads at boot to give the zygote a Sarasa `font_fallback.xml`; so moving
 * to or from Sarasa within id 1 needs a reboot, which the dialog says.
 */
object SarasaFontSettingsHook : Hook {
    override val feature = Features.SARASA_FONT
    override val targets = setOf(Packages.SETTINGS)

    private const val PKG = "com.nothing.settings.display.font"

    /** Our card and whether it is the pending choice, per open dialog fragment. */
    private class State(val card: View, var chosen: Boolean)

    private val states: MutableMap<Any, State> = Collections.synchronizedMap(WeakHashMap())

    override fun install(ctx: HookContext) {
        val fragmentClass = ctx.findClass("$PKG.DisplayDefaultFontDialogFragment")
        val cardClass = ctx.findClass("$PKG.DisplayDefaultFontView")
        val cards = fragmentClass.declaredFields.filter { it.type == cardClass }
            .onEach { it.isAccessible = true }
        check(cards.size == 2) { "Expected 2 font cards, found ${cards.size}" }
        val fontIdField = fragmentClass.declaredFields
            .single { it.type == Int::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .apply { isAccessible = true }
        val setText = cardClass.getMethod("setText", CharSequence::class.java)
        val cardCtor = cardClass.getConstructor(Context::class.java)

        val onCreateDialog = fragmentClass.declaredMethods.single {
            it.parameterCount == 1 && it.parameterTypes[0] == Bundle::class.java &&
                android.app.Dialog::class.java.isAssignableFrom(it.returnType)
        }
        ctx.module.hook(onCreateDialog).intercept { chain ->
            val dialog = chain.proceed()
            val fragment = chain.thisObject
            runCatching {
                val views = cards.map { it.get(fragment) as View }
                val firstId = views[0].resources.getIdentifier("default_font_type_first", "id", views[0].context.packageName)
                val roboto = views.firstOrNull { it.id == firstId } ?: views[0]
                val nothing = views.first { it !== roboto }
                val row = roboto.parent as LinearLayout
                val context = roboto.context
                val card = cardCtor.newInstance(context) as View
                setText.invoke(card, SarasaFont.DISPLAY_NAME)
                findImage(card)?.setImageDrawable(PreviewDrawable(context))
                val margin = (12 * context.resources.displayMetrics.density).toInt()
                row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = margin
                })
                // Three cards in a row: drop the outer padding Nothing sized for two.
                row.setPadding(margin, row.paddingTop, margin, row.paddingBottom)

                val chosen = fontIdField.getInt(fragment) == 1 && sarasaSelected()
                val state = State(card, chosen)
                states[fragment] = state
                fun select(sarasa: Boolean) {
                    state.chosen = sarasa
                    card.isSelected = sarasa
                    if (sarasa) roboto.isSelected = false
                }
                select(chosen)
                card.setOnClickListener {
                    fontIdField.setInt(fragment, 1)
                    nothing.isSelected = false
                    select(true)
                }
            }.onFailure { ctx.logError("Sarasa card not added", it) }
            dialog
        }

        // Tapping Roboto / Nothing: the fragment selects its card; deselect ours.
        val onCardClick = fragmentClass.getMethod("onClick", View::class.java)
        ctx.module.hook(onCardClick).intercept { chain ->
            val result = chain.proceed()
            states[chain.thisObject]?.let { it.chosen = false; it.card.isSelected = false }
            result
        }

        // Positive button: record the choice before Nothing broadcasts the font id.
        val onButton = fragmentClass.getMethod(
            "onClick", android.content.DialogInterface::class.java, Int::class.javaPrimitiveType,
        )
        ctx.module.hook(onButton).intercept { chain ->
            val state = states[chain.thisObject]
            if (state != null && chain.getArg(1) == android.content.DialogInterface.BUTTON_POSITIVE) {
                runCatching {
                    val fontId = fontIdField.getInt(chain.thisObject)
                    val want = state.chosen && fontId == 1
                    val before = sarasaSelected()
                    setProp(if (want) SarasaFont.VALUE else "")
                    if (want != before && fontId == 1) {
                        Toast.makeText(state.card.context, HostText.pick("Restart the phone to apply the font", "重启手机后字体生效"), Toast.LENGTH_LONG).show()
                    }
                }.onFailure { ctx.logError("Could not save the Sarasa choice", it) }
            }
            chain.proceed()
        }

        // "默认字体" summary on the display page.
        val controller = ctx.findClass("$PKG.DisplayDefaultFontController")
        val preferenceClass = ctx.findClass("androidx.preference.Preference")
        val setSummary = preferenceClass.getMethod("w1", CharSequence::class.java)
        val updateState = controller.getMethod("updateState", preferenceClass)
        ctx.module.hook(updateState).intercept { chain ->
            val result = chain.proceed()
            val preference = chain.getArg(0)
            if (preference != null && ntFont() == 1 && sarasaSelected()) {
                runCatching { setSummary.invoke(preference, SarasaFont.DISPLAY_NAME) }
            }
            result
        }
    }

    private fun findImage(view: View): ImageView? = when (view) {
        is ImageView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findImage(view.getChildAt(it)) }
        else -> null
    }

    private val systemProperties by lazy { Class.forName("android.os.SystemProperties") }

    private fun prop(key: String, default: String): String =
        systemProperties.getMethod("get", String::class.java, String::class.java).invoke(null, key, default) as String

    private fun setProp(value: String) {
        systemProperties.getMethod("set", String::class.java, String::class.java)
            .invoke(null, SarasaFont.PROP, value)
    }

    private fun sarasaSelected() = prop(SarasaFont.PROP, "") == SarasaFont.VALUE

    private fun ntFont() = prop("persist.sys.ntfont", "1").toIntOrNull() ?: 1

    /** "Aa123" in Sarasa, sized and colored like Nothing's 80 x 21dp vector previews. */
    private class PreviewDrawable(context: Context) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = runCatching {
                File(SarasaFont.REGULAR).takeIf { it.isFile }?.let { Typeface.createFromFile(it) }
            }.getOrNull() ?: Typeface.DEFAULT
            textSize = 28 * density
            val id = context.resources.getIdentifier(
                "display_default_font_example_text_color", "color", context.packageName,
            )
            color = if (id != 0) context.getColor(id) else 0xFF000000.toInt()
        }
        private val text = "Aa123"
        private val bounds = Rect().also { paint.getTextBounds(text, 0, text.length, it) }

        override fun getIntrinsicWidth() = bounds.width()
        override fun getIntrinsicHeight() = bounds.height()

        override fun draw(canvas: Canvas) {
            val b = getBounds()
            val x = b.exactCenterX() - bounds.exactCenterX()
            val y = b.exactCenterY() - bounds.exactCenterY()
            canvas.drawText(text, x, y, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
