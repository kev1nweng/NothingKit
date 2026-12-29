package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.graphics.PointF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference

/**
 * A swipe whose recents animation never comes (docs/gesture-start.md §4.3). Its handler has put
 * RecentsView in the gesture's pose at the touch-down's slop and only leaves it on the
 * animation's start or cancel; when neither arrives (Shell not reachable: `startRecentsTransition`
 * returns false, with no callback and no timeout; a start WM drops; listeners a replaced start
 * took along) the card stood alone over the shrunken home screen until the host's 3 s timeout or
 * [RecentsStuckGuard]. The same with one that came and was taken away without the gesture
 * hearing of it. [WAIT_MS] after such a swipe's release it is ended the way the host ends a
 * cancelled one, and goes home if the release said so. Trace flag `Y` (testing) swallows one
 * recents start that follows another within 1.5 s; `y` switches this off.
 */
internal object SwipeOrphan {
    /** The animation normally starts ≈100 ms after the slop. */
    private const val WAIT_MS = 700L
    private const val AGAIN_MS = 300L

    private val main = Handler(Looper.getMainLooper())
    private var newest: WeakReference<Any>? = null
    private var swallowed = false
    private var lastStart = -10_000L

    fun install(ctx: HookContext) {
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        fun field(name: String): java.lang.reflect.Field {
            var c: Class<*>? = handler
            while (c != null) {
                c.declaredFields.firstOrNull { it.name == name }?.let { return it.apply { isAccessible = true } }
                c = c.superclass
            }
            throw NoSuchFieldException(name)
        }
        val states = field("mStateCallback")
        val received = field("STATE_APP_CONTROLLER_RECEIVED").getInt(null)
        val invalidated = field("STATE_HANDLER_INVALIDATED").getInt(null)
        val controller = field("mRecentsAnimationController")
        val gesture = field("mGestureState")
        val container = field("mContainer")
        val manager = field("mTaskAnimationManager")
        val hasStates = states.type.getMethod("hasStates", Int::class.javaPrimitiveType)
        val endTarget = gesture.type.getMethod("getEndTarget")
        val canceled = handler.getMethod("onRecentsAnimationCanceled", HashMap::class.java)
        val callbacks = manager.type.getDeclaredField("mCallbacks").apply { isAccessible = true }
        val listeners = callbacks.type.getDeclaredField("mListeners").apply { isAccessible = true }
        val notifyCanceled = callbacks.type.getMethod("notifyAnimationCanceled")
        val home = ctx.findClass("com.android.quickstep.OverviewComponentObserver").declaredMethods.singleOrNull {
            it.name == "startHomeIntentSafely" && it.parameterCount == 4 && it.parameterTypes[1] == Bundle::class.java
        }

        if (LauncherTrace.has('Y')) {
            val proxy = ctx.findClass("com.android.quickstep.SystemUiProxy")
            proxy.declaredMethods.filter { it.name == "startRecentsTransition" && it.returnType == Boolean::class.javaPrimitiveType }.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    // The first start that follows another closely: a swipe over a close still landing.
                    val now = android.os.SystemClock.uptimeMillis()
                    val close = now - lastStart < 1500
                    lastStart = now
                    if (swallowed || !close) return@intercept chain.proceed()
                    swallowed = true
                    LauncherTrace.write("swipe orphan: recents start swallowed (trace Y)")
                    false
                }
            }
        }
        if (LauncherTrace.has('y')) return

        fun check(h: Any, velocity: Float, again: Boolean = false) {
            // A newer gesture has RecentsView now, and ended this one's handler with its consumer.
            if (newest?.get() !== h) return
            val state = states.get(h) ?: return
            if (hasStates.invoke(state, invalidated) == true) return
            val target = (endTarget.invoke(gesture.get(h)) as? Enum<*>)?.name
            val came = hasStates.invoke(state, received) == true
            if (came) {
                // It came and is gone, the gesture still open: also in recents, whose settled
                // state ended the handler (above). The end follows the finish within a few
                // frames, so look twice.
                if (controller.get(h) != null) return
                if (!again) {
                    main.postDelayed({
                        runCatching { check(h, velocity, true) }.onFailure { ctx.logError("Swipe without a recents animation: check failed", it) }
                    }, AGAIN_MS)
                    return
                }
            }
            LauncherHealth.healed("swipe ${if (came) "whose recents animation is gone" else "without a recents animation"}, released to $target")
            val launcher = container.get(h) as? Context
            // The callbacks first: marked cancelled, an animation still to come finishes itself.
            val current = manager.get(h)?.let { callbacks.get(it) }
            if (current != null && (listeners.get(current) as Collection<*>).any { it === h }) notifyCanceled.invoke(current)
            main.post {
                runCatching {
                    if (hasStates.invoke(state, invalidated) != true) canceled.invoke(h, HashMap<Int, Any>())
                    if (!came && launcher != null && home != null && (target == "HOME" || target == null && velocity < 0f)) {
                        home.invoke(null, launcher, null, "NothingKit swipe orphan", 0)
                    }
                }.onFailure { ctx.logError("Swipe without a recents animation: not ended", it) }
            }
        }

        ctx.module.hook(handler.getMethod("onGestureStarted", Boolean::class.javaPrimitiveType)).intercept { chain ->
            newest = WeakReference(chain.thisObject)
            chain.proceed()
        }
        ctx.module.hook(handler.getMethod("onGestureEnded", Float::class.javaPrimitiveType, PointF::class.java, Boolean::class.javaPrimitiveType))
            .intercept { chain ->
                val h = chain.thisObject
                val velocity = chain.getArg(0) as Float
                newest = WeakReference(h)
                val result = chain.proceed()
                main.postDelayed({
                    runCatching { check(h, velocity) }.onFailure { ctx.logError("Swipe without a recents animation: check failed", it) }
                }, WAIT_MS)
                result
            }
        ctx.module.hook(handler.getMethod("onGestureCancelled")).intercept { chain ->
            val h = chain.thisObject
            val result = chain.proceed()
            main.postDelayed({
                runCatching { check(h, 0f) }.onFailure { ctx.logError("Swipe without a recents animation: check failed", it) }
            }, WAIT_MS)
            result
        }
    }
}
