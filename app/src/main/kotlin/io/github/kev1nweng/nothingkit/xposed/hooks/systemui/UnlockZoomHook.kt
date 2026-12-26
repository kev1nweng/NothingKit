package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.ValueAnimator
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method
import kotlin.math.min
import kotlin.math.pow

/**
 * On unlock the app or home screen behind the keyguard zooms from [START_SCALE] about its center
 * to full size over [DURATION_MS] with easeOutExpo (nothing here is released by a finger, so there
 * is no speed to carry and no reason to start from rest).
 *
 * Stock reveals that surface in a different way for nearly every way of unlocking, and which one
 * runs depends on how far the previous lock / sleep had got: a keyguard going-away transition
 * played by SystemUI's `KeyguardSurfaceBehindParamsApplier` (a 125ms fade plus a translateY spring
 * from 200dp, scale 0.95 → 1); a WAKE transition played by Shell's default handler with no
 * animation (fingerprint from screen off / AOD); a TO_FRONT transition still flagged "keyguard
 * appearing" that Shell's keyguard handler finishes at once (fingerprint a moment after AOD
 * showed); or a going-away transition followed by a WAKE one. Hooking those one by one missed
 * about one unlock in twenty and each new variant.
 *
 * What they share: SystemUI decides to unlock (`KeyguardViewMediator.handleHide`), and within
 * moments Shell plays a transition in which a task comes to the front. So the zoom lives in
 * Shell's player (`Transitions`, same process): during [WINDOW_MS] after an unlock, the first
 * transition played with such a task is zoomed on its leash, whichever handler plays it, and its
 * finish is held until the zoom ends (a finished transition's leash is gone). One zoom per unlock:
 * a second transition of the same unlock finds the clock done. A going-away transition that was
 * already playing when the unlock came (a swipe that dragged the surface in) is adopted from where
 * stock had drawn it. Meanwhile the applier only writes its alpha.
 *
 * The clock stands still until the display is on and the light-reveal scrim has opened part-way
 * (else the zoom's fast first half plays to a dark screen), and advances at most [MAX_FRAME_MS]
 * per frame, so stalls pause rather than skip it.
 */
object UnlockZoomHook : Hook {
    override val feature = Features.UNLOCK_ZOOM_ANIMATION

    private const val APPLIER = "com.android.systemui.keyguard.ui.binder.KeyguardSurfaceBehindParamsApplier"
    private const val DURATION_MS = 500f
    private const val START_SCALE = 0.8f
    /** Right after waking the display still runs 30Hz frames; a 20ms cap would slow the zoom. */
    private const val MAX_FRAME_MS = 50f
    /**
     * How long after an unlock a transition can still be that unlock's (seen: 25–120ms). Kept
     * short: an unlock WM never knew of brings no transition, and the next task to come to the
     * front is then whatever the user opens.
     */
    private const val WINDOW_MS = 600L
    /** The clock waits this long at most for the display and the scrim. */
    private const val VISIBLE_WAIT_MS = 400L
    private const val REVEAL_VISIBLE = 0.3f
    /** A held finish is let go after this, whatever the zoom is doing. */
    private const val HOLD_LIMIT_MS = 1500L
    private const val TRANSIT_OPEN = 1
    private const val TRANSIT_WAKE = 11
    /** TRANSIT_FLAG_KEYGUARD_GOING_AWAY | TRANSIT_FLAG_KEYGUARD_APPEARING (set on a wake straight to GONE). */
    private const val KEYGUARD_FLAGS = 0x100 or 0x800
    private const val TRANSIT_TO_FRONT = 3

    fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    /** Uptime of the last unlock decision; 0 once the keyguard shows again. */
    @Volatile private var unlockAt = 0L
    /** True from an unlock's zoom starting until the keyguard shows again: the applier only fades. */
    @Volatile private var zoomOwnsSurface = false
    @Volatile private var revealAmount = 1f
    /** The running zoom's leash, and whether it took over a surface stock had already moved. */
    @Volatile private var zoomLeash: SurfaceControl? = null
    @Volatile private var zoomAdopted = false

    // What stock's applier last drew (its own thread), for a zoom that continues a drag.
    @Volatile private var stockAlpha = 0f
    @Volatile private var stockScale = 1f
    @Volatile private var stockTranslationY = 0f
    @Volatile private var stockAt = 0L

    /** One unlock's zoom; Shell main thread only. */
    private class Zoom(val token: IBinder, val leash: SurfaceControl, val bounds: Rect, val offsetX: Float, val offsetY: Float,
                       val fromScale: Float, val fromTranslationY: Float) {
        val begin = SystemClock.uptimeMillis()
        var started = false
        var elapsed = 0f
        var last = 0L
        var done = false
        var finishHeld = false
        var heldWct: Any? = null
    }

    private var zoom: Zoom? = null
    /** The transition Shell is playing with a task coming to the front, if any (for adoption). */
    @Volatile private var playing: Triple<IBinder, Any, Any>? = null

    private val display by lazy {
        runCatching {
            (Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as android.content.Context)
                .getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)
        }.getOrNull()
    }
    private val screenCorner by lazy {
        runCatching { display?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() }.getOrNull() ?: 0f
    }

    override fun install(ctx: HookContext) {
        val tx = SurfaceControl.Transaction::class.java
        val setMatrix = tx.getMethod("setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java)
        val setCornerRadius = tx.getMethod("setCornerRadius", SurfaceControl::class.java, Float::class.javaPrimitiveType)

        installUnlockSignals(ctx)
        installPlayer(ctx, setMatrix, setCornerRadius)
        runCatching { installApplier(ctx) }.onFailure { ctx.logError("Unlock zoom: applier not hooked (stock reveal plays under the zoom)", it) }
    }

    /** When SystemUI unlocks and locks, and how far the light-reveal scrim has opened. */
    private fun installUnlockSignals(ctx: HookContext) {
        val mediator = ctx.findClass("com.android.systemui.keyguard.KeyguardViewMediator")
        val handleHide = mediator.declaredMethods.single { it.name == "handleHide" && it.parameterCount == 0 }
        val handleShow = mediator.declaredMethods.single { it.name == "handleShow" && it.parameterCount == 1 }
        ctx.module.hook(handleHide).intercept { chain ->
            unlockAt = SystemClock.uptimeMillis()
            chain.proceed().also { adopt?.invoke() }
        }
        ctx.module.hook(handleShow).intercept { chain ->
            unlockAt = 0L
            zoomOwnsSurface = false
            chain.proceed()
        }
        ctx.findClassOrNull("com.android.systemui.statusbar.LightRevealScrim")?.let { scrim ->
            runCatching {
                val set = scrim.getDeclaredMethod("setRevealAmount", Float::class.javaPrimitiveType)
                ctx.module.hook(set).intercept { chain ->
                    revealAmount = chain.getArg(0) as Float
                    chain.proceed()
                }
            }.onFailure { ctx.logError("Unlock zoom: light reveal not tracked", it) }
        }
    }

    private fun unlocking(): Boolean {
        val at = unlockAt
        return at != 0L && SystemClock.uptimeMillis() - at <= WINDOW_MS
    }

    private fun installPlayer(ctx: HookContext, setMatrix: Method, setCornerRadius: Method) {
        val transitions = ctx.findClass("com.android.wm.shell.transition.Transitions")
        val active = ctx.findClass("com.android.wm.shell.transition.Transitions\$ActiveTransition")
        val wct = ctx.findClass("android.window.WindowContainerTransaction")
        val tokenField = active.getDeclaredField("mToken").apply { isAccessible = true }
        val infoField = active.getDeclaredField("mInfo").apply { isAccessible = true }
        val startTField = active.getDeclaredField("mStartT").apply { isAccessible = true }
        val executorField = transitions.getDeclaredField("mMainExecutor").apply { isAccessible = true }
        val execute = executorField.type.getMethod("execute", Runnable::class.java)
        val play = transitions.declaredMethods.single { it.name == "playTransition" && it.parameterCount == 1 }
        val finishes = transitions.declaredMethods.filter {
            it.parameterTypes.contentEquals(arrayOf(IBinder::class.java, wct)) && !java.lang.reflect.Modifier.isStatic(it.modifiers)
        }
        val onFinish = finishes.singleOrNull { it.name == "onFinish" }
            ?: finishes.singleOrNull()
            ?: error("Transitions.onFinish not found among ${finishes.map { it.name }}")
        onFinish.isAccessible = true
        // Small private methods called from synthetic lambdas and wrappers: keep them from being inlined.
        transitions.declaredMethods.filter { it.name == "playTransitionWithTracing" || it.name.contains("lambda\$playTransition") }
            .forEach { ctx.deoptimize(it) }
        generateSequence(0) { it + 1 }.take(120)
            .mapNotNull { ctx.findClassOrNull("${transitions.name}\$\$ExternalSyntheticLambda$it") }
            .flatMap { it.declaredMethods.asSequence() }
            .filter { it.name == "onTransitionFinished" }
            .forEach { ctx.deoptimize(it) }

        // TransitionInfo is hidden API.
        val infoClass = infoField.type
        val getChanges = infoClass.getMethod("getChanges")
        val getType = infoClass.getMethod("getType")
        val getFlags = infoClass.getMethod("getFlags")
        /** A transition of the keyguard's or a wake: not an app the user opens right after unlocking. */
        fun ofUnlock(info: Any) = getType.invoke(info) as Int == TRANSIT_WAKE || (getFlags.invoke(info) as Int and KEYGUARD_FLAGS) != 0
        val changeClass = ctx.findClass("android.window.TransitionInfo\$Change")
        val getMode = changeClass.getMethod("getMode")
        val getLeash = changeClass.getMethod("getLeash")
        val getTaskInfo = changeClass.getMethod("getTaskInfo")
        val getEndAbsBounds = changeClass.getMethod("getEndAbsBounds")
        val getEndRelOffset = changeClass.getMethod("getEndRelOffset")

        /** The topmost task this transition brings to the front, if any. */
        fun openingTask(info: Any): Any? = (getChanges.invoke(info) as List<*>).firstOrNull {
            val mode = getMode.invoke(it) as Int
            getTaskInfo.invoke(it) != null && (mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT) &&
                (getLeash.invoke(it) as? SurfaceControl)?.isValid == true
        }

        val matrix = Matrix()
        val values = FloatArray(9)
        fun frame(t: SurfaceControl.Transaction, z: Zoom, e: Float) {
            val scale = z.fromScale + (1f - z.fromScale) * e
            matrix.setScale(scale, scale, z.bounds.width() / 2f, z.bounds.height() / 2f)
            matrix.postTranslate(z.offsetX, z.offsetY + z.fromTranslationY * (1f - e))
            setMatrix.invoke(t, z.leash, matrix, values)
            if (e < 1f) {
                // An app's task leash has no crop: cropped to its bounds, it rounds like the screen.
                t.setCrop(z.leash, z.bounds)
                setCornerRadius.invoke(t, z.leash, screenCorner)
            } else {
                setCornerRadius.invoke(t, z.leash, 0f)
            }
        }

        fun progress(z: Zoom) = min(1f, z.elapsed / DURATION_MS)

        fun release(self: Any, z: Zoom) {
            z.done = true
            if (zoom === z) zoom = null
            if (!z.finishHeld) return
            z.finishHeld = false
            runCatching { onFinish.invoke(self, z.token, z.heldWct) }
                .onFailure { ctx.logError("Unlock zoom: held finish failed", it) }
        }

        fun run(self: Any, z: Zoom) {
            val choreographer = Choreographer.getInstance()
            // Whatever happens to the frames, the transition is never held for good.
            Handler(Looper.myLooper()!!).postDelayed({ if (!z.done) release(self, z) }, HOLD_LIMIT_MS)
            choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (z.done) return
                    val now = frameTimeNanos / 1_000_000
                    if (!z.started) {
                        val visible = (display?.let { it.state == android.view.Display.STATE_ON } ?: true) && revealAmount >= REVEAL_VISIBLE
                        if (visible || SystemClock.uptimeMillis() - z.begin > VISIBLE_WAIT_MS) {
                            z.started = true
                            ctx.log("Unlock zoom: runs after ${SystemClock.uptimeMillis() - z.begin}ms (reveal $revealAmount)")
                        }
                    } else if (z.last != 0L) {
                        val scale = ValueAnimator.getDurationScale().takeIf { it > 0f } ?: 1f
                        z.elapsed += min((now - z.last).toFloat(), MAX_FRAME_MS) / scale
                    }
                    if (z.started) z.last = now
                    val p = progress(z)
                    val end = p >= 1f || !z.leash.isValid
                    runCatching {
                        if (z.leash.isValid) SurfaceControl.Transaction().also { frame(it, z, if (end) 1f else easeOutExpo(p)) }.apply()
                    }.onFailure {
                        ctx.logError("Unlock zoom: frame failed", it)
                        release(self, z)
                        return
                    }
                    if (end) release(self, z) else choreographer.postFrameCallback(this)
                }
            })
        }

        /** Starts this unlock's zoom on [change] of the transition [token]; [startT] if it has not been applied yet. */
        fun start(self: Any, token: IBinder, change: Any, startT: SurfaceControl.Transaction?, adopted: Boolean) {
            val leash = getLeash.invoke(change) as SurfaceControl
            val b = getEndAbsBounds.invoke(change) as Rect
            val offset = getEndRelOffset.invoke(change) as android.graphics.Point
            // A drag that had already shown the surface: carry on from where stock drew it.
            val dragged = adopted && stockAlpha > 0.01f && SystemClock.uptimeMillis() - stockAt < 300
            val z = Zoom(
                token, leash, Rect(0, 0, b.width(), b.height()), offset.x.toFloat(), offset.y.toFloat(),
                if (dragged) stockScale else START_SCALE, if (dragged) stockTranslationY else 0f,
            )
            if (startT != null) frame(startT, z, 0f) else SurfaceControl.Transaction().also { frame(it, z, 0f) }.apply()
            zoom = z
            zoomLeash = leash
            zoomAdopted = dragged
            zoomOwnsSurface = true
            // One zoom per unlock: later transitions of this unlock are left alone.
            unlockAt = 0L
            run(self, z)
            ctx.log("Unlock zoom: ${if (adopted) "adopted a playing transition" else "transition"} from ${z.fromScale}")
        }

        ctx.module.hook(play).intercept { chain ->
            runCatching {
                val at = chain.getArg(0)!!
                val token = tokenField.get(at) as IBinder
                val info = infoField.get(at)!!
                val change = if (ofUnlock(info)) openingTask(info) else null
                playing = change?.let { Triple(token, it, chain.thisObject) }
                if (change != null && zoom == null && unlocking()) {
                    start(chain.thisObject, token, change, startTField.get(at) as? SurfaceControl.Transaction, adopted = false)
                }
            }.onFailure { ctx.logError("Unlock zoom: transition not zoomed", it) }
            chain.proceed()
        }

        ctx.module.hook(onFinish).intercept { chain ->
            val token = chain.getArg(0)
            if (playing?.first === token) playing = null
            val z = zoom
            if (z != null && z.token === token && !z.done) {
                // The handler is done; the leash has to outlive the zoom.
                z.finishHeld = true
                z.heldWct = chain.getArg(1)
                return@intercept null
            }
            chain.proceed()
        }

        // Another transition is ready while the zoom plays: Shell only offers it to the playing
        // transition's handler to merge, and the unlock's handler, done from its own view, never
        // takes it, so it waited for the held finish (up to [HOLD_LIMIT_MS]). A swipe up right
        // after unlocking had its recents transition start that late, under a gesture already
        // running. The zoom ends at once instead and the held finish goes, so the queue moves.
        runCatching {
            val track = ctx.findClass("${transitions.name}\$Track")
            val ready = track.getDeclaredField("mReadyTransitions").apply { isAccessible = true }
            val processReadyQueue = transitions.getDeclaredMethod("processReadyQueue", track).apply { isAccessible = true }
            ctx.module.hook(processReadyQueue).intercept { chain ->
                val z = zoom
                // The unlock's own later transitions (a going-away then a wake) wait as before.
                val waiting = if (z == null || z.done) null else runCatching {
                    (ready.get(chain.getArg(0)) as List<*>).firstOrNull()
                        ?.takeUnless { ofUnlock(infoField.get(it)!!) }?.let { tokenField.get(it) as IBinder }
                }.getOrNull()
                if (z == null || waiting == null || waiting === z.token) return@intercept chain.proceed()
                ctx.log("Unlock zoom: cut short at ${progress(z)}, another transition is ready")
                val held = z.finishHeld
                runCatching { if (z.leash.isValid) SurfaceControl.Transaction().also { frame(it, z, 1f) }.apply() }
                // With the finish held, letting it go runs this queue itself.
                release(chain.thisObject, z)
                if (held) null else chain.proceed()
            }
        }.onFailure { ctx.logError("Unlock zoom: a transition queued behind it waits for the zoom", it) }

        // An unlock that comes while a transition with the task is already playing (a swipe had
        // started the going-away transition): adopt it on Shell's thread.
        adopt = {
            playing?.let { p ->
                runCatching {
                    execute.invoke(executorField.get(p.third), Runnable {
                        runCatching {
                            val now = playing
                            if (now != null && zoom == null && unlocking() && (getLeash.invoke(now.second) as SurfaceControl).isValid) {
                                start(now.third, now.first, now.second, null, adopted = true)
                            }
                        }.onFailure { ctx.logError("Unlock zoom: adoption failed", it) }
                    })
                }
            }
        }
    }

    @Volatile private var adopt: (() -> Unit)? = null

    /**
     * Stock's reveal on the going-away transition's leash: while a zoom owns the surface it only
     * writes the fade (the matrix is the zoom's); otherwise it runs, and what it drew is noted.
     */
    private fun installApplier(ctx: HookContext) {
        val applier = ctx.findClass(APPLIER)
        fun field(name: String) = applier.getDeclaredField(name).apply { isAccessible = true }
        val spring = field("translateYSpring")
        val springValue = field("animatedTranslationY")
        val animatingFrom = field("animatingFromTranslationY")
        val alphaAnimator = field("alphaAnimator")
        val animatedAlpha = field("animatedAlpha")
        val viewParams = field("viewParams")
        val surfacesBehind = field("surfacesBehind")
        val surfaceReleased = field("surfaceReleased")
        val applyLambda = applier.declaredMethods.single {
            it.name.startsWith("applyToSurfaceBehind\$lambda") && it.parameterCount == 2
        }.apply { isAccessible = true }
        val isRunning = spring.type.getMethod("isRunning")
        val holderValue = springValue.type.getMethod("getValue")
        val getAlpha = viewParams.type.getMethod("getAlpha")
        val getTranslationY = viewParams.type.getMethod("getTranslationY")
        val leashField = applyLambda.parameterTypes[1].getField("leash")
        val sameSurface = runCatching { SurfaceControl::class.java.getMethod("isSameSurface", SurfaceControl::class.java) }.getOrNull()
        val setMatrix = SurfaceControl.Transaction::class.java.getMethod("setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java)
        val identity = Matrix()
        val identityValues = FloatArray(9)

        // The lambda is called from synthetic lambdas; keep it from being inlined there.
        (0..3).mapNotNull { ctx.findClassOrNull("$APPLIER\$\$ExternalSyntheticLambda$it") }
            .flatMap { it.declaredMethods.toList() }
            .forEach { ctx.deoptimize(it) }
        applier.declaredMethods.filter { it.name == "applyToSurfaceBehind" }.forEach { ctx.deoptimize(it) }

        fun alphaNow(self: Any): Float = if ((alphaAnimator.get(self) as ValueAnimator).isRunning) {
            animatedAlpha.getFloat(self)
        } else {
            getAlpha.invoke(viewParams.get(self)) as Float
        }

        ctx.module.hook(applyLambda).intercept { chain ->
            val self = chain.getArg(0)
            val leash = leashField.get(chain.getArg(1)) as? SurfaceControl
            if (!zoomOwnsSurface || leash == null || !leash.isValid || surfacesBehind.get(self) == null || surfaceReleased.getBoolean(self)) {
                val result = chain.proceed()
                runCatching {
                    val ty = if (isRunning.invoke(spring.get(self)) as Boolean) {
                        holderValue.invoke(springValue.get(self)) as Float
                    } else {
                        getTranslationY.invoke(viewParams.get(self)) as Float
                    }
                    val f = (1f - ty / animatingFrom.getFloat(self)).coerceIn(0f, 1f)
                    stockScale = if (f.isNaN()) 1f else 0.95f + 0.05f * f
                    stockTranslationY = ty
                    stockAlpha = alphaNow(self)
                    stockAt = SystemClock.uptimeMillis()
                }
                return@intercept result
            }
            runCatching {
                val t = SurfaceControl.Transaction().setAlpha(leash, alphaNow(self))
                // An adopted drag: stock's own matrix is still on its leash. If that is a leash
                // around the zoom's, it goes back to identity (the zoom starts from what it showed).
                val own = zoomLeash
                if (zoomAdopted && own != null && sameSurface != null && sameSurface.invoke(leash, own) == false) {
                    setMatrix.invoke(t, leash, identity, identityValues)
                }
                t.apply()
            }
                .onFailure { surfaceReleased.setBoolean(self, true) }
            null
        }
    }
}
