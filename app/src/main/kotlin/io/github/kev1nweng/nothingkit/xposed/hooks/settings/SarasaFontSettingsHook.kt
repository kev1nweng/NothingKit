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
import io.github.kev1nweng.nothingkit.shared.CustomFonts
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/**
 * Adds the [CustomFonts] cards (Sarasa Gothic, Vellum) to Nothing's default-font dialog (显示 → 默认字体,
 * `DisplayDefaultFontDialogFragment`), under Roboto (font id 1) and Nothing / Geist (id 2): the
 * dialog's row of two becomes a 2 × 2 grid, since four cards in a row cut their labels.
 *
 * Choosing one applies font id 1 like the Roboto card and sets [CustomFonts.PROP], which the
 * ksu-sarasa-font module reads at boot to give the zygote its `font_fallback.xml`; so moving
 * between choices within id 1 needs a reboot, which the dialog says.
 */
object SarasaFontSettingsHook : Hook {
    override val feature = Features.SARASA_FONT
    override val targets = setOf(Packages.SETTINGS)

    private const val PKG = "com.nothing.settings.display.font"

    /** Our cards and the pending choice (null: Roboto / Nothing), per open dialog fragment. */
    private class State(val cards: Map<CustomFonts.Choice, View>, var chosen: CustomFonts.Choice?)

    private val states: MutableMap<Any, State> = Collections.synchronizedMap(WeakHashMap())

    override fun install(ctx: HookContext) {
        val fragmentClass = ctx.findClass("$PKG.DisplayDefaultFontDialogFragment")
        val cardClass = ctx.findClass("$PKG.DisplayDefaultFontView")
        val cardFields = fragmentClass.declaredFields.filter { it.type == cardClass }
            .onEach { it.isAccessible = true }
        check(cardFields.size == 2) { "Expected 2 font cards, found ${cardFields.size}" }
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
                val views = cardFields.map { it.get(fragment) as View }
                val firstId = views[0].resources.getIdentifier("default_font_type_first", "id", views[0].context.packageName)
                val roboto = views.firstOrNull { it.id == firstId } ?: views[0]
                val nothing = views.first { it !== roboto }
                val root = roboto.parent as LinearLayout
                val context = roboto.context
                val gap = (12 * context.resources.displayMetrics.density).toInt()

                // The dialog's root row becomes a column of two rows: Roboto | Nothing, then ours.
                fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                val first = row()
                for (card in listOf(roboto, nothing)) {
                    val lp = card.layoutParams
                    root.removeView(card)
                    first.addView(card, lp)
                }
                val second = row()
                val cards = CustomFonts.ALL.mapIndexed { i, choice ->
                    val card = cardCtor.newInstance(context) as View
                    setText.invoke(card, choice.displayName)
                    findImage(card)?.setImageDrawable(PreviewDrawable(context, choice.preview))
                    second.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = gap
                    })
                    choice to card
                }.toMap()
                root.orientation = LinearLayout.VERTICAL
                root.addView(first, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                root.addView(second, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = gap
                })

                val current = if (fontIdField.getInt(fragment) == 1) selected() else null
                val state = State(cards, current)
                states[fragment] = state
                fun select(choice: CustomFonts.Choice?) {
                    state.chosen = choice
                    for ((c, card) in cards) card.isSelected = c == choice
                    if (choice != null) roboto.isSelected = false
                }
                select(current)
                for ((choice, card) in cards) card.setOnClickListener {
                    fontIdField.setInt(fragment, 1)
                    nothing.isSelected = false
                    select(choice)
                }
            }.onFailure { ctx.logError("Custom font cards not added", it) }
            dialog
        }

        // Tapping Roboto / Nothing: the fragment selects its card; deselect ours.
        val onCardClick = fragmentClass.getMethod("onClick", View::class.java)
        ctx.module.hook(onCardClick).intercept { chain ->
            val result = chain.proceed()
            states[chain.thisObject]?.let { state ->
                state.chosen = null
                for (card in state.cards.values) card.isSelected = false
            }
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
                    val want = if (fontId == 1) state.chosen else null
                    val before = selected()
                    setProp(want?.value ?: "")
                    if (want != before && fontId == 1) {
                        Toast.makeText(state.cards.values.first().context, HostText.pick("Restart the phone to apply the font", "重启手机后字体生效"), Toast.LENGTH_LONG).show()
                    }
                }.onFailure { ctx.logError("Could not save the font choice", it) }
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
            val choice = selected()
            if (preference != null && ntFont() == 1 && choice != null) {
                runCatching { setSummary.invoke(preference, choice.displayName) }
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
            .invoke(null, CustomFonts.PROP, value)
    }

    private fun selected(): CustomFonts.Choice? = prop(CustomFonts.PROP, "").let { v -> CustomFonts.ALL.firstOrNull { it.value == v } }

    private fun ntFont() = prop("persist.sys.ntfont", "1").toIntOrNull() ?: 1

    /** "Aa123" in the choice's font, sized and colored like Nothing's 80 x 21dp vector previews. */
    private class PreviewDrawable(context: Context, file: String) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = runCatching {
                File(file).takeIf { it.isFile }?.let { Typeface.createFromFile(it) }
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
