package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Overview's window goes in the very frame its card shows the picture instead.
 *
 * A finish to the launcher hides the app's window; the host waits for the card to have drawn its
 * screenshot first, except when the way home is cut: a new swipe ends the animation, the state
 * "completes", and `RecentsView.reset()` finishes at once, the card's picture set but not drawn yet.
 * The same call also takes the blur off the live tile (`setDrawLiveTileBelowRecents(false)`), i.e.
 * from under the app's window to above it. Either way there was a frame with a pane of blur where
 * the app had been, the cards in full view. So, for a finish owed
 * ([io.github.kev1nweng.nothingkit.director.SwipeLink.finishOwed]) with the cards on screen: the
 * window's alpha 0 goes with the launcher's next frame (one transaction), and once SurfaceFlinger
 * has it (at most [WAIT_MS]) the blur is moved and the finish sent. A forced finish (a new recents
 * animation is starting) goes through.
 */
internal object HomeFinishFrame {
    private const val WAIT_MS = 60L
    private var passing = false
    private val main = Handler(Looper.getMainLooper())
    private var recents = java.lang.ref.WeakReference<View>(null)

    /** The windows of the animation about to be finished, while its finish waits. */
    private var windows: List<SurfaceControl> = emptyList()
    private var waiting = false

    /** `BlurUtils` whose move of the blur off the live tile is held. */
    private var heldBlur: Any? = null
    private var moveBlur: ((Any) -> Unit)? = null

    fun install(ctx: HookContext, moveBlurOffLiveTile: (Any) -> Unit) {
        val rvClass = ctx.findClass("com.android.quickstep.views.RecentsView")
        ctx.hookMethod(rvClass, "onAttachedToWindow") { chain ->
            chain.proceed().also { recents = java.lang.ref.WeakReference(chain.thisObject as View) }
        }
        val controller = ctx.findClass("com.android.quickstep.RecentsAnimationController")
        val requested = controller.getDeclaredField("mFinishRequested").apply { isAccessible = true }
        val handles = rvClass.getMethod("getRemoteTargetHandles")
        val current = rvClass.getMethod("getRecentsAnimationController")
        val finishFromCards = rvClass.declaredMethods.single { it.name == "finishRecentsAnimation" && it.parameterCount == 3 }
        val finish = controller.declaredMethods.single {
            it.name == "finishController" && it.parameterCount == 5 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }.apply { isAccessible = true }
        moveBlur = moveBlurOffLiveTile

        ctx.module.hook(finishFromCards).intercept { chain ->
            val rv = chain.thisObject as View
            runCatching {
                val c = current.invoke(rv)
                if (!waiting && chain.getArg(0) == true && c != null && !requested.getBoolean(c) && waits(rv) && picturesShown(rv)) {
                    windows = leashes(handles.invoke(rv) as? Array<*>)
                    waiting = true
                    // Whatever becomes of the finish.
                    main.postDelayed({ letGo() }, WAIT_MS + 40)
                }
            }.onFailure { LauncherHealth.violation("home finish windows", it) }
            chain.proceed()
        }
        ctx.module.hook(finish).intercept { chain ->
            val rv = recents.get()
            if (passing || !waiting || chain.getArg(0) != true || chain.getArg(3) == true || rv == null) {
                if (!passing && chain.getArg(3) == true) letGo()
                return@intercept chain.proceed()
            }
            val self = chain.thisObject
            val args = chain.args.toTypedArray()
            var sent = false
            val send = Runnable {
                if (sent) return@Runnable
                sent = true
                letGo()
                passing = true
                try {
                    finish.invoke(self, *args)
                } catch (t: Throwable) {
                    LauncherHealth.violation("home finish frame", t)
                } finally {
                    passing = false
                }
            }
            val asked = runCatching {
                val t = SurfaceControl.Transaction()
                for (w in windows) if (w.isValid) t.setAlpha(w, 0f)
                t.addTransactionCommittedListener({ main.post(it) }) { send.run() }
                val root = rv.rootSurfaceControl
                if (root == null || !root.applyTransactionOnDraw(t)) false else {
                    rv.invalidate()
                    true
                }
            }.getOrDefault(false)
            if (!asked) {
                send.run()
            } else {
                LauncherTrace.log { "home finish waits for the cards' frame, ${windows.size} windows" }
                main.postDelayed(send, WAIT_MS)
            }
            null
        }
    }

    /** Whether [blurUtils]' move of the blur off the live tile is held until the window is gone. */
    fun holdsBlur(blurUtils: Any): Boolean {
        if (waiting) heldBlur = blurUtils
        return waiting
    }

    private fun letGo() {
        waiting = false
        windows = emptyList()
        val b = heldBlur ?: return
        heldBlur = null
        runCatching { moveBlur?.invoke(b) }.onFailure { LauncherHealth.violation("home finish blur", it) }
    }

    /** No card on screen still stands for its window. */
    private fun picturesShown(rv: View): Boolean {
        val group = rv as ViewGroup
        return (0 until group.childCount).none { LiveCard.hasLiveTile(group.getChildAt(it)) }
    }

    private fun leashes(handles: Array<*>?): List<SurfaceControl> = handles.orEmpty().filterNotNull().flatMap { h ->
        val params = h.javaClass.getMethod("getTransformParams").invoke(h) ?: return@flatMap emptyList()
        val set = params.javaClass.getMethod("getTargetSet").invoke(params) ?: return@flatMap emptyList()
        val apps = set.javaClass.getField("apps").get(set) as? Array<*> ?: return@flatMap emptyList()
        apps.mapNotNull { a -> a?.let { it.javaClass.getField("leash").get(it) as? SurfaceControl } }
    }

    private fun waits(rv: View): Boolean = DirectorDrive.isOn() && Looper.myLooper() == Looper.getMainLooper() &&
        DirectorShadow.swipe.finishOwed(SystemClock.uptimeNanos()) && rv.isAttachedToWindow && rv.isShown && rv.alpha > 0f
}
