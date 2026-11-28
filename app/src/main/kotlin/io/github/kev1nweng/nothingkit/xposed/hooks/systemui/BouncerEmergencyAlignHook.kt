package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.app.Application
import android.hardware.display.DisplayManager
import android.view.Display
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.math.roundToInt

/**
 * On the PIN bouncer, Nothing puts the emergency call button (`BouncerContentKt.ActionArea`)
 * right under the keypad, above the under-display fingerprint ring. This moves it down so its
 * center is level with the fingerprint sensor.
 *
 * The button's position is only known after layout, so the hook appends
 * `onGloballyPositioned { … }.offset { state }` to ActionArea's modifier: the callback (outside
 * the offset, so it sees the unshifted position) computes the shift and writes it to a snapshot
 * state, which the lambda `offset` reads during placement.
 *
 * The position is measured relative to `BouncerContent`'s own (innermost) coordinates, not the
 * screen: the overlay transition translates the whole bouncer content, and a screen-based shift
 * would pin the button in place while everything else slides. BouncerContent only pads for the
 * navigation bar / IME, so at rest its top is the screen top.
 */
object BouncerEmergencyAlignHook : Hook {
    override val feature = Features.BOUNCER_EMERGENCY_ALIGN

    private const val BOUNCER_CONTENT = "com.android.systemui.bouncer.ui.composable.BouncerContentKt"

    override fun install(ctx: HookContext) {
        val cl = ctx.classLoader
        val actionArea = ctx.findClass(BOUNCER_CONTENT).declaredMethods
            .single { it.name == "ActionArea" && it.parameterCount == 5 }
        val modifierClass = ctx.findClass("androidx.compose.ui.Modifier")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")
        val unit = ctx.findClass("kotlin.Unit").getField("INSTANCE").get(null)

        val onPositioned = ctx.findClass("androidx.compose.ui.layout.OnGloballyPositionedModifierKt")
            .getMethod("onGloballyPositioned", modifierClass, function1)
        val offset = ctx.findClass("androidx.compose.foundation.layout.OffsetKt")
            .getMethod("offset", modifierClass, function1)
        val boxIntOffset = ctx.findClass("androidx.compose.ui.unit.IntOffset")
            .getDeclaredMethod("box-impl", Long::class.javaPrimitiveType)
        val coordinates = ctx.findClass("androidx.compose.ui.layout.LayoutCoordinates")
        val getSize = coordinates.getMethod("getSize-YbymL2g")
        val localPositionOf = coordinates.getMethod("localPositionOf-R5De75A", coordinates, Long::class.javaPrimitiveType)
        val isAttached = coordinates.getMethod("isAttached")
        val bouncerContent = ctx.findClass(BOUNCER_CONTENT).declaredMethods
            .single { it.name == "BouncerContent" && it.parameterCount == 7 }

        val snapshotState = ctx.findClass("androidx.compose.runtime.SnapshotStateKt")
        val policy = snapshotState.getMethod("structuralEqualityPolicy").invoke(null)
        val mutableStateOf = snapshotState.getMethod(
            "mutableStateOf", Any::class.java,
            ctx.findClass("androidx.compose.runtime.SnapshotMutationPolicy"),
        )
        val mutableState = ctx.findClass("androidx.compose.runtime.MutableState")
        val getValue = mutableState.getMethod("getValue")
        val setValue = mutableState.getMethod("setValue", Any::class.java)

        /** Vertical shift in px; read by the offset lambda, so writes re-place the button. */
        val shiftY = mutableStateOf.invoke(null, 0, policy)

        fun lambda(body: (Any?) -> Any?): Any =
            Proxy.newProxyInstance(cl, arrayOf(function1)) { proxy, m, args ->
                when (m.name) {
                    "invoke" -> body(args?.get(0))
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "NothingKit.BouncerEmergencyAlign"
                    else -> null
                }
            }

        var rootCoords: Any? = null
        var buttonCoords: Any? = null

        fun update() {
            val root = rootCoords ?: return
            val button = buttonCoords ?: return
            if (isAttached.invoke(root) != true || isAttached.invoke(button) != true) return
            val sensorY = sensorCenterY(ctx) ?: return
            val height = (getSize.invoke(button) as Long and 0xFFFFFFFFL).toInt()
            val top = Float.fromBits((localPositionOf.invoke(root, button, 0L) as Long and 0xFFFFFFFFL).toInt())
            val shift = (sensorY - (top + height / 2f)).roundToInt()
            if (getValue.invoke(shiftY) != shift) setValue.invoke(shiftY, shift)
        }

        val positioned = lambda { coords ->
            buttonCoords = coords
            update()
            unit
        }
        val rootPositioned = lambda { coords ->
            rootCoords = coords
            update()
            unit
        }
        val offsetLambda = lambda {
            val dy = getValue.invoke(shiftY) as Int
            boxIntOffset.invoke(null, dy.toLong() and 0xFFFFFFFFL)
        }

        ctx.module.hook(actionArea).intercept { chain ->
            val viewModel = chain.getArg(0)
            val auth = runCatching {
                viewModel!!.javaClass.getMethod("getAuthMethodViewModel").invoke(viewModel)
            }.getOrNull()
            if (auth?.javaClass?.simpleName != "PinBouncerViewModel" || sensorCenterY(ctx) == null) {
                return@intercept chain.proceed()
            }
            val args = chain.args.toTypedArray()
            // ActionArea(viewModel, modifier, composer, changed, default): modifier is null when
            // the default bit is set; never the case for StandardLayout, but stay safe.
            val base = args[1] ?: return@intercept chain.proceed()
            args[1] = offset.invoke(null, onPositioned.invoke(null, base, positioned), offsetLambda)
            chain.proceed(args)
        }

        // BouncerContent(contentScope, viewModel, dialogFactory, modifier, composer, changed, default):
        // appended last, so the callback gets the innermost coordinates (inside the transition).
        ctx.module.hook(bouncerContent).intercept { chain ->
            val modifier = chain.getArg(3) ?: return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[3] = onPositioned.invoke(null, modifier, rootPositioned)
            chain.proceed(args)
        }
    }

    @Volatile
    private var cachedSensorY: Float? = null

    /** Center Y of the under-display fingerprint sensor in screen px, or null if there is none. */
    private fun sensorCenterY(ctx: HookContext): Float? {
        cachedSensorY?.let { return it }
        val app = runCatching {
            Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                .invoke(null) as? Application
        }.getOrNull() ?: return null
        return runCatching {
            val fpm = app.getSystemService("fingerprint") ?: return null
            val props = fpm.javaClass.getMethod("getSensorPropertiesInternal").invoke(fpm) as List<*>
            val udfps = props.firstOrNull {
                it!!.javaClass.getMethod("isAnyUdfpsType").invoke(it) as Boolean
            } ?: return null
            val location = udfps.javaClass.getMethod("getLocation").invoke(udfps)!!
            val y = location.javaClass.getField("sensorLocationY").getInt(location)
            // Sensor coordinates are in the display's native resolution.
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val nativeWidth = display.supportedModes.maxOf { it.physicalWidth }
            val currentWidth = display.mode.physicalWidth
            (y * currentWidth.toFloat() / nativeWidth).also {
                cachedSensorY = it
                ctx.log("UDFPS center y=$it")
            }
        }.onFailure { ctx.logError("Could not read UDFPS location", it) }.getOrNull()
    }
}
