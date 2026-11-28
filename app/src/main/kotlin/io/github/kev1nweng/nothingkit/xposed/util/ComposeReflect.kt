package io.github.kev1nweng.nothingkit.xposed.util

import java.lang.reflect.Method

/**
 * Calls Jetpack Compose functions that live in the *target* app's classloader.
 *
 * Kotlin mangles functions that take inline-class params (Dp), e.g. `padding-qDBjuR0`;
 * those are the real JVM names, so look them up by exact name.
 */
class ComposeReflect(private val classLoader: ClassLoader) {

    private val modifierClass: Class<*> by lazy {
        Class.forName("androidx.compose.ui.Modifier", false, classLoader)
    }

    private val paddingMethod: Method by lazy {
        Class.forName("androidx.compose.foundation.layout.PaddingKt", false, classLoader)
            .declaredMethods
            .first { it.name == "padding-qDBjuR0" && it.parameterTypes.size == 5 }
            .apply { isAccessible = true }
    }

    private val offsetMethod: Method by lazy {
        Class.forName("androidx.compose.foundation.layout.OffsetKt", false, classLoader)
            .declaredMethods
            .first { it.name == "offset-VpY3zN4" && it.parameterTypes.size == 3 }
            .apply { isAccessible = true }
    }

    fun isModifier(value: Any?): Boolean = value != null && modifierClass.isInstance(value)

    /** `modifier.padding(start, top, end, bottom)`; all values in dp. */
    fun padding(modifier: Any, start: Float, top: Float, end: Float, bottom: Float): Any =
        paddingMethod.invoke(null, modifier, start, top, end, bottom)!!

    /** `modifier.offset(x, y)`; moves placement (and touch target) without changing layout size. dp. */
    fun offset(modifier: Any, x: Float, y: Float): Any =
        offsetMethod.invoke(null, modifier, x, y)!!

    private val textStyleCopyDefault: Method by lazy {
        Class.forName("androidx.compose.ui.text.TextStyle", false, classLoader)
            .declaredMethods
            .first { it.name == "copy-p1EtxEg\$default" }
            .apply { isAccessible = true }
    }

    /** `style.copy(fontSize = fontSize)` where [fontSize] is a packed TextUnit (see [sp]). */
    fun textStyleWithFontSize(style: Any, fontSize: Long): Any {
        val types = textStyleCopyDefault.parameterTypes
        // (receiver, …value params…, mask: Int, marker: Object)
        val valueParams = types.size - 3
        val args = arrayOfNulls<Any>(types.size)
        for (i in types.indices) {
            args[i] = when (types[i]) {
                Long::class.javaPrimitiveType -> 0L
                Int::class.javaPrimitiveType -> 0
                Float::class.javaPrimitiveType -> 0f
                Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }
        args[0] = style
        args[2] = fontSize // value param #1 = fontSize
        args[types.size - 2] = ((1 shl valueParams) - 1) and 2.inv() // use defaults for all but fontSize
        return textStyleCopyDefault.invoke(null, *args)!!
    }

    companion object {
        private const val UNIT_TYPE_SP = 0x1_0000_0000L

        /** Packed `TextUnit` for [value].sp, as passed to Compose functions taking a TextUnit. */
        fun sp(value: Float): Long =
            UNIT_TYPE_SP or (java.lang.Float.floatToRawIntBits(value).toLong() and 0xffff_ffffL)
    }
}
