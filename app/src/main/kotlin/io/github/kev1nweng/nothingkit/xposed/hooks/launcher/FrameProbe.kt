package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewTreeObserver
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * M0 experiments 1 and 2 of docs/launcher-director.md (trace flag `f`): what runs in which order
 * inside a launcher frame, whether a Choreographer callback of type `CALLBACK_INSETS_ANIMATION`
 * posted from the module runs every frame after the animators and before the same frame's draw,
 * and when Nothing's "background" gates (`getBgStatus()` in Choreographer and ViewRootImpl, which
 * skip a frame's input / animation phases and its traversal) are true for the launcher.
 *
 * Each frame is a string of marks in the order they happened: `0`–`4` Choreographer's callback
 * phases (input, animation, insets animation, traversal, commit), `a` an androidx spring step,
 * `v` the framework animators' step, `I` our insets-animation callback (which invalidates the
 * root), `p` the root's pre-draw, `D` its draw. Runs of the same pattern are logged as they end.
 */
internal object FrameProbe {
    private const val INSETS_ANIMATION = 2

    private lateinit var ctx: HookContext
    private val main = Handler(Looper.getMainLooper())
    private val marks = StringBuilder(64)
    private var run = ""
    private var runLength = 0
    private var root: View? = null
    private var posted = false

    /** Frames are probed until this uptime; any traced event extends it. */
    private var activeUntil = 0L

    private var choreoGate: Boolean? = null
    private var rootGate: Boolean? = null

    private val postCallback by lazy {
        Choreographer::class.java.getDeclaredMethod(
            "postCallback", Int::class.javaPrimitiveType, Runnable::class.java, Any::class.java,
        ).apply { isAccessible = true }
    }

    private val insetsCallback = Runnable {
        posted = false
        mark('I')
        root?.invalidate()
        schedule()
    }

    fun install(ctx: HookContext) {
        this.ctx = ctx
        val choreographer = Choreographer::class.java
        choreographer.declaredMethods.filter { it.name == "doCallbacks" }.forEach { m ->
            ctx.module.hook(m).intercept { chain ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    val type = chain.getArg(0) as Int
                    if (type == 0) startFrame()
                    mark('0' + type)
                }
                chain.proceed()
            }
        }
        val androidx = ctx.findClassOrNull("androidx.dynamicanimation.animation.DynamicAnimation")
        androidx?.getDeclaredMethod("doAnimationFrame", Long::class.javaPrimitiveType)?.let { m ->
            ctx.module.hook(m).intercept { chain -> mark('a'); chain.proceed() }
        } ?: ctx.log("TRACE frame: no androidx DynamicAnimation")
        Class.forName("android.animation.AnimationHandler").declaredMethods
            .filter { it.name == "doAnimationFrame" }.forEach { m ->
                ctx.module.hook(m).intercept { chain -> mark('v'); chain.proceed() }
            }
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        ctx.module.hook(launcher.getDeclaredMethod("onResume")).intercept { chain ->
            val r = chain.proceed()
            attach((chain.thisObject as Activity).window.decorView)
            r
        }
        // Gesture starts under a foreground app are what experiment 1 asks about.
        ctx.findClassOrNull("com.android.quickstep.AbsSwipeUpHandler")?.declaredMethods
            ?.filter { it.name == "onGestureStarted" }?.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    wake("gesture")
                    chain.proceed()
                }
            }
        ctx.findClassOrNull("com.android.quickstep.util.RectFSpringAnim")?.declaredMethods
            ?.filter { it.name == "start" }?.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    wake("flight")
                    chain.proceed()
                }
            }
    }

    private fun attach(decor: View) {
        if (root === decor) return
        root = decor
        decor.viewTreeObserver.addOnPreDrawListener(ViewTreeObserver.OnPreDrawListener { mark('p'); true })
        decor.viewTreeObserver.addOnDrawListener { mark('D') }
        LauncherTrace.write("frame: root attached")
        wake("resume")
    }

    private fun wake(why: String) {
        activeUntil = SystemClock.uptimeMillis() + 3000
        gates(why)
        if (Looper.myLooper() == Looper.getMainLooper()) schedule() else main.post { schedule() }
    }

    private fun schedule() {
        if (posted || SystemClock.uptimeMillis() > activeUntil) return
        posted = true
        runCatching { postCallback.invoke(Choreographer.getInstance(), INSETS_ANIMATION, insetsCallback, null) }
            .onFailure { posted = false; ctx.logError("TRACE frame: postCallback", it) }
    }

    private fun mark(c: Char) {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        // An animator can step many springs a frame; one mark per run is enough.
        if ((c == 'a' || c == 'v') && marks.isNotEmpty() && marks[marks.length - 1] == c) return
        if (marks.length < 60) marks.append(c)
    }

    private fun startFrame() {
        if (marks.isNotEmpty() && SystemClock.uptimeMillis() <= activeUntil + 100) {
            if (marks.contentEquals(run)) {
                runLength++
            } else {
                if (runLength > 0) LauncherTrace.write("frame: $run×$runLength")
                run = marks.toString()
                runLength = 1
            }
        } else if (runLength > 0) {
            LauncherTrace.write("frame: $run×$runLength (idle)")
            runLength = 0
            run = ""
        }
        marks.setLength(0)
        gates(null)
    }

    /** Logs Nothing's two background gates when either changes, and always when [why] is given. */
    private fun gates(why: String?) {
        val c = runCatching {
            val insert = Choreographer::class.java.getDeclaredField("mChoreographerFrameInsert")
                .apply { isAccessible = true }.get(Choreographer.getInstance())
            call(insert, "getBgStatus") as Boolean
        }.getOrNull()
        val r = runCatching {
            val vri = View::class.java.getMethod("getViewRootImpl").invoke(root) ?: return@runCatching null
            val nt = vri.javaClass.getDeclaredField("mNtViewRootImpl").apply { isAccessible = true }.get(vri)
            call(nt, "getBgStatus") as Boolean
        }.getOrNull()
        if (why != null || c != choreoGate || r != rootGate) {
            choreoGate = c
            rootGate = r
            LauncherTrace.write("frame: bg gates choreographer=$c root=$r${if (why != null) " at $why" else ""}")
        }
    }

    private fun call(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            c.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }?.let {
                it.isAccessible = true
                return it.invoke(target)
            }
            c = c.superclass
        }
        // The interfaces' defaults.
        return target.javaClass.getMethod(name).invoke(target)
    }
}
