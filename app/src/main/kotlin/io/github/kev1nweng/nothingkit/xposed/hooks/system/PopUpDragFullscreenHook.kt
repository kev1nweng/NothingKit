package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.graphics.Point
import android.graphics.Rect
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries

/**
 * One drag from the mini pop-up window to full screen. A pop-up window is mini (windowing mode
 * "pinned window") or medium ("windowform"); `NtWindowPositionerImpl` resizes both by their edges
 * and classes the scale (`getLastDragScaleType`): 1 between the sizes, 2 small, 3 at least 0.94 of
 * the screen. Released at 3, a medium window goes full screen, but a mini one only becomes medium
 * (the same call as at 1), however far it was dragged: full screen took a second drag. Here a mini
 * window released at 3 is maximized too, and shows the medium one's full-screen hint on the way.
 */
object PopUpDragFullscreenHook : Hook {
    override val feature = Features.POPUP_DRAG_FULLSCREEN

    private const val POSITIONER = "com.android.server.wm.NtWindowPositionerImpl"
    private const val POP_UP = "com.android.server.wm.NtPopUpViewImpl"

    /** `getLastDragScaleType`: large enough for full screen. */
    private const val SCALE_FULL = 3

    /** The positioner of the resize in progress (one at a time, `TaskPositioningController`). */
    @Volatile
    private var resizing: Any? = null

    override fun install(ctx: HookContext) {
        val positioner = ctx.findClass(POSITIONER)
        val popUp = ctx.findClass(POP_UP)
        val task = ctx.findClass("com.android.server.wm.Task")
        val configuration = ctx.findClass("android.app.WindowConfiguration")
        val wms = ctx.findClass("com.android.server.wm.WindowManagerService")
        val dex = ctx.dex(DexQueries.POPUP_RELEASE)

        val mTask = positioner.getDeclaredField("mTask").apply { isAccessible = true }
        val taskId = task.getDeclaredField("mTaskId").apply { isAccessible = true }
        val scaleType = positioner.getMethod("getLastDragScaleType")
        val windowConfiguration = task.getMethod("getWindowConfiguration")
        val isMini = configuration.getMethod("isNtPinnedWindow")
        val service = positioner.declaredFields.single { it.type == wms }.apply { isAccessible = true }
        val controller = wms.getDeclaredField("mTaskPositioningController").apply { isAccessible = true }
        val finish = controller.type.getDeclaredMethod("finishTaskPositioning").apply { isAccessible = true }
        val instance = popUp.declaredMethods.single {
            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.returnType == popUp && it.parameterCount == 0
        }.apply { isAccessible = true }
        val maximize = popUp.getMethod("maximizePopUpView", Int::class.javaPrimitiveType)

        /** The task to maximize when [self]'s window is mini and dragged to full size, else null. */
        fun fullSizeMini(self: Any): Any? {
            val t = mTask.get(self) ?: return null
            return t.takeIf { scaleType.invoke(self) == SCALE_FULL && isMini.invoke(windowConfiguration.invoke(t)) == true }
        }

        ctx.hookMethod(
            positioner, "startDrag", Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
            Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
        ) { chain ->
            resizing = chain.thisObject.takeIf { chain.getArg(0) == true }
            chain.proceed()
        }
        ctx.hookMethod(positioner, "unregister") { chain ->
            if (resizing === chain.thisObject) resizing = null
            chain.proceed()
        }

        // The hint is the medium window's: told of the mini one's size the same way.
        ctx.module.hook(dex.method("hint")).intercept { chain ->
            val full = chain.getArg(3) == true ||
                resizing?.let { p -> runCatching { fullSizeMini(p) != null }.getOrDefault(false) } == true
            if (full == chain.getArg(3)) chain.proceed()
            else chain.proceed(arrayOf(chain.getArg(0), chain.getArg(1), chain.getArg(2), full))
        }

        // Posted at a mini window's release at 1 and at 3 (two identical methods).
        dex.executables("enter").forEach { method ->
            ctx.module.hook(method).intercept { chain ->
                val self = chain.thisObject
                val t = runCatching { fullSizeMini(self) }.onFailure { ctx.logError("Pop-up drag state", it) }.getOrNull()
                    ?: return@intercept chain.proceed()
                try {
                    maximize.invoke(instance.invoke(null), taskId.getInt(t))
                } catch (e: ReflectiveOperationException) {
                    ctx.logError("Pop-up window not maximized", e)
                    return@intercept chain.proceed()
                }
                // Ends the drag, as the host does after each of its own mode changes.
                runCatching { finish.invoke(controller.get(service.get(self))) }.onFailure { ctx.logError("Pop-up drag not finished", it) }
                null
            }
        }
        ctx.deoptimizeCallers(dex)
    }
}
