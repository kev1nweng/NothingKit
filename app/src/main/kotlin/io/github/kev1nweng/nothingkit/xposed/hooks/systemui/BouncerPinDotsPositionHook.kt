package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.res.Resources
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Proxy
import kotlin.math.roundToInt

/**
 * The upper half of Nothing's standard bouncer (`BouncerContentKt.StandardLayout$lambda$14`) is
 * a Column of: DynamicSpacer(67dp + margin), StatusMessage, DynamicSpacer(96dp, or 64dp on short
 * screens), OutputArea (the PIN dots). The keypad is stacked right below it, so the dots end up
 * far below the message and right above the keypad.
 *
 * Shrinking that spacer would drag the keypad up too, so instead this keeps the layout and
 * draws OutputArea higher with an offset, leaving [GAP_DP] between message and dots.
 *
 * DynamicSpacer is `weight(1f, fill = false).height(h)`, so it shrinks when space runs short,
 * e.g. when StatusMessage shows a secondary line ("PIN required after restart"). The shift is
 * therefore measured after layout: StatusMessage and OutputArea get `onGloballyPositioned`
 * callbacks, and OutputArea a lambda `offset` reading the shift from a snapshot state. The dots
 * are measured on `PinInputDisplay`, inside OutputArea's own `offset(y = -30dp)`. The column
 * can also give StatusMessage less height than its text needs, so the message is measured at its
 * natural height (`wrapContentHeight(unbounded = true)`) and the dots may move down as well.
 */
object BouncerPinDotsPositionHook : Hook {
    override val feature = Features.BOUNCER_PIN_DOTS_POSITION

    const val GAP_DP = 16f

    private const val BOUNCER_CONTENT = "com.android.systemui.bouncer.ui.composable.BouncerContentKt"

    /** Whether the PIN top-half lambda is composing on this thread. */
    private val inPinTop = ThreadLocal<Boolean>()

    override fun install(ctx: HookContext) {
        val cl = ctx.classLoader
        val methods = ctx.findClass(BOUNCER_CONTENT).declaredMethods
        val top = methods.single { it.name == "StandardLayout\$lambda\$14" }
        val statusMessage = methods.single { it.name == "StatusMessage" && it.parameterCount == 5 }
        val output = methods.single { it.name == "OutputArea" && it.parameterCount == 6 }
        val pinDisplay = ctx.findClass("com.android.systemui.bouncer.ui.composable.PinInputDisplayKt")
            .declaredMethods.single { it.name == "PinInputDisplay" && it.parameterCount == 6 }
        // Small private composables; make sure the calls aren't inlined away.
        ctx.deoptimize(top)

        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)
        val onPositioned = ctx.findClass("androidx.compose.ui.layout.OnGloballyPositionedModifierKt")
            .getMethod("onGloballyPositioned", modifierClass, function1)
        val alignment = ctx.findClass("androidx.compose.ui.Alignment")
        val companion = alignment.getField("Companion").get(null)
        val alignTop = companion.javaClass.getMethod("getTop").invoke(companion)
        val wrapContentHeight = ctx.findClass("androidx.compose.foundation.layout.SizeKt").getMethod(
            "wrapContentHeight", modifierClass, ctx.findClass("androidx.compose.ui.Alignment\$Vertical"),
            Boolean::class.javaPrimitiveType,
        )
        val offset = ctx.findClass("androidx.compose.foundation.layout.OffsetKt")
            .getMethod("offset", modifierClass, function1)
        val boxIntOffset = ctx.findClass("androidx.compose.ui.unit.IntOffset")
            .getDeclaredMethod("box-impl", Long::class.javaPrimitiveType)
        val coordinates = ctx.findClass("androidx.compose.ui.layout.LayoutCoordinates")
        val getSize = coordinates.getMethod("getSize-YbymL2g")
        val localPositionOf = coordinates.getMethod("localPositionOf-R5De75A", coordinates, Long::class.javaPrimitiveType)
        val isAttached = coordinates.getMethod("isAttached")

        val snapshotState = ctx.findClass("androidx.compose.runtime.SnapshotStateKt")
        val policy = snapshotState.getMethod("structuralEqualityPolicy").invoke(null)
        val mutableStateOf = snapshotState.getMethod(
            "mutableStateOf", Any::class.java,
            ctx.findClass("androidx.compose.runtime.SnapshotMutationPolicy"),
        )
        val mutableState = ctx.findClass("androidx.compose.runtime.MutableState")
        val getValue = mutableState.getMethod("getValue")
        val setValue = mutableState.getMethod("setValue", Any::class.java)

        /** Upward shift of the dots in px; read by the offset lambda, so writes re-place them. */
        val shiftY = mutableStateOf.invoke(null, 0, policy)
        val gapPx = GAP_DP * Resources.getSystem().displayMetrics.density

        fun lambda(name: String, body: (Any?) -> Any?): Any =
            Proxy.newProxyInstance(cl, arrayOf(function1)) { proxy, m, args ->
                when (m.name) {
                    "invoke" -> body(args?.get(0))
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "NothingKit.$name"
                    else -> null
                }
            }

        var messageCoords: Any? = null
        var dotsCoords: Any? = null

        fun update() {
            val message = messageCoords ?: return
            val dots = dotsCoords ?: return
            if (isAttached.invoke(message) != true || isAttached.invoke(dots) != true) return
            val height = (getSize.invoke(message) as Long and 0xFFFFFFFFL).toInt()
            // Message bottom in the dots' coordinates (negative when above them). These include
            // our own shift, so add it back to get the unshifted distance.
            val current = getValue.invoke(shiftY) as Int
            val bottom = Float.fromBits(
                (localPositionOf.invoke(dots, message, height.toFloat().toRawBits().toLong() and 0xFFFFFFFFL) as Long
                    and 0xFFFFFFFFL).toInt(),
            ) - current
            // Positive moves the dots up; negative (message taller than its slot) moves them down.
            val shift = (-bottom - gapPx).roundToInt()
            if (getValue.invoke(shiftY) != shift) setValue.invoke(shiftY, shift)
        }

        val messagePositioned = lambda("PinMessagePositioned") { coords ->
            messageCoords = coords
            update()
            unit
        }
        val dotsPositioned = lambda("PinDotsPositioned") { coords ->
            dotsCoords = coords
            update()
            unit
        }
        val offsetLambda = lambda("PinDotsOffset") {
            val dy = -(getValue.invoke(shiftY) as Int)
            boxIntOffset.invoke(null, dy.toLong() and 0xFFFFFFFFL)
        }

        ctx.module.hook(top).intercept { chain ->
            val viewModel = chain.getArg(0)
            val auth = runCatching {
                viewModel!!.javaClass.getMethod("getAuthMethodViewModel").invoke(viewModel)
            }.getOrNull()
            if (auth?.javaClass?.simpleName != "PinBouncerViewModel") return@intercept chain.proceed()
            val outer = inPinTop.get()
            inPinTop.set(true)
            try {
                chain.proceed()
            } finally {
                inPinTop.set(outer)
            }
        }

        // StatusMessage(messageViewModel, modifier, composer, changed, default)
        ctx.module.hook(statusMessage).intercept { chain ->
            val modifier = chain.getArg(1)
            if (inPinTop.get() != true || modifier == null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            // The column can give StatusMessage less height than its text needs (a secondary line
            // then overflows into the dots); measure the text at its natural height instead.
            val natural = wrapContentHeight.invoke(null, modifier, alignTop, true)
            args[1] = onPositioned.invoke(null, natural, messagePositioned)
            chain.proceed(args)
        }

        // OutputArea(contentScope, viewModel, modifier, composer, changed, default)
        ctx.module.hook(output).intercept { chain ->
            val modifier = chain.getArg(2)
            if (inPinTop.get() != true || modifier == null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = offset.invoke(null, modifier, offsetLambda)
            chain.proceed(args)
        }

        // PinInputDisplay(contentScope, viewModel, modifier, composer, changed, default): OutputArea
        // passes it a modifier with Nothing's own offset(y = -30dp), so measure the dots here.
        ctx.module.hook(pinDisplay).intercept { chain ->
            val modifier = chain.getArg(2)
            if (inPinTop.get() != true || modifier == null) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[2] = onPositioned.invoke(null, modifier, dotsPositioned)
            chain.proceed(args)
        }
    }
}
