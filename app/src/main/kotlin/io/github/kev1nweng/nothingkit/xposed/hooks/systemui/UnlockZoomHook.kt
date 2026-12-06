package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.ValueAnimator
import android.graphics.Matrix
import android.view.Choreographer
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.min
import kotlin.math.pow

/**
 * With the scene container (so `KeyguardWmStateRefactor`), the app or home screen behind the
 * keyguard is revealed on unlock by `KeyguardSurfaceBehindParamsApplier`: a 125ms alpha fade plus
 * a translateY spring from 200dp below, scaling 0.95 → 1 with it, on its own
 * "KeyguardSurfaceBehindAnim" thread. Every frame ends in the static
 * `applyToSurfaceBehind$lambda…(applier, surface)`, which sets the leash's matrix and alpha.
 *
 * Once the reveal spring starts, this takes over the matrix: the surface scales from
 * [START_SCALE] around its center to full size on the system spring ([CURVE]), on its own
 * Choreographer clock on that thread (≤ [MAX_FRAME_MS] per frame, so stalls pause rather than
 * skip it). The stock alpha fade is kept. If a drag had already shown the surface (swipe to
 * unlock without a secure lock), it starts from where the drag left it instead. While it runs the
 * surface is reported as still animating, so the keyguard does not hand it back early.
 */
object UnlockZoomHook : Hook {
    override val feature = Features.UNLOCK_ZOOM_ANIMATION

    private const val APPLIER = "com.android.systemui.keyguard.ui.binder.KeyguardSurfaceBehindParamsApplier"
    private val CURVE = io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve(io.github.kev1nweng.nothingkit.xposed.motion.SpringCurve.SYSTEM)
    private val DURATION_MS = CURVE.durationMs.toFloat()
    private const val MAX_FRAME_MS = 20f
    private const val START_SCALE = 0.8f

    fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    private class Anim(val fromScale: Float, val fromTranslationY: Float) {
        var elapsed = 0f
        var lastFrameMs = 0L
        var progress = 0f
    }

    // All on the applier's animation thread, except the releases.
    @Volatile private var anim: Anim? = null
    private var lastAlpha = 0f
    private var lastScale = 1f
    private var lastTranslationY = 0f
    private val matrix = Matrix()
    private val tmp = FloatArray(9)

    /** Uptime (ms) of the last "wake directly to gone"; 0 when consumed. */
    @Volatile private var wakeToGoneAt = 0L
    private const val WAKE_WINDOW_MS = 1500L
    private const val DISPLAY_ON_WAIT_MS = 1000L
    private const val WAKE_GIVE_UP_MS = 2500L
    /**
     * Frame cap for the wake path: right after waking the display still runs at a low refresh
     * rate (30Hz frames), which [MAX_FRAME_MS] would turn into a slower zoom.
     */
    private const val WAKE_MAX_FRAME_MS = 50f
    private var currentAppRef: (() -> Any?)? = null
    private const val TRANSIT_WAKE = 11
    private const val TRANSIT_OPEN = 1
    private const val TRANSIT_TO_FRONT = 3

    private fun installWakeZoom(
        ctx: HookContext,
        visibility: Class<*>,
        defaultHandler: Class<*>,
        setMatrix: Method,
        setCornerRadius: Method,
        screenCorner: () -> Float,
    ) {
        val setLockscreenShowing = visibility.declaredMethods.first {
            it.name == "setLockscreenShowing" && it.parameterCount == 3
        }
        ctx.module.hook(setLockscreenShowing).intercept { chain ->
            if (chain.getArg(0) == false && (chain.getArg(1) as? String)?.contains("wake directly to gone") == true) {
                wakeToGoneAt = android.os.SystemClock.uptimeMillis()
            }
            chain.proceed()
        }

        val start = defaultHandler.declaredMethods.first {
            it.name == "startAnimation" && it.parameterCount == 5 && java.lang.reflect.Modifier.isPublic(it.modifiers)
        }
        val finished = start.parameterTypes[4].methods.first { it.name == "onTransitionFinished" }
        // TransitionInfo is hidden API.
        val infoClass = start.parameterTypes[1]
        val getType = infoClass.getMethod("getType")
        val getChanges = infoClass.getMethod("getChanges")
        val changeClass = ctx.findClass("android.window.TransitionInfo\$Change")
        val getMode = changeClass.getMethod("getMode")
        val getLeash = changeClass.getMethod("getLeash")
        val getTaskInfo = changeClass.getMethod("getTaskInfo")
        val getEndAbsBounds = changeClass.getMethod("getEndAbsBounds")
        val getEndRelOffset = changeClass.getMethod("getEndRelOffset")
        ctx.module.hook(start).intercept { chain ->
            val info = chain.getArg(1)!!
            val at = wakeToGoneAt
            if (getType.invoke(info) != TRANSIT_WAKE || at == 0L || android.os.SystemClock.uptimeMillis() - at > WAKE_WINDOW_MS) {
                return@intercept chain.proceed()
            }
            wakeToGoneAt = 0L
            val change = (getChanges.invoke(info) as List<*>).firstOrNull {
                val mode = getMode.invoke(it) as Int
                getTaskInfo.invoke(it) != null && (getLeash.invoke(it) as SurfaceControl).isValid &&
                    (mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT)
            } ?: return@intercept chain.proceed()
            val startT = chain.getArg(2) as SurfaceControl.Transaction
            val realFinish = chain.getArg(4)!!
            val leash = getLeash.invoke(change) as SurfaceControl
            val b = getEndAbsBounds.invoke(change) as android.graphics.Rect
            val bounds = android.graphics.RectF(0f, 0f, b.width().toFloat(), b.height().toFloat())
            val offset = getEndRelOffset.invoke(change) as android.graphics.Point
            val corner = screenCorner()
            val m = Matrix()
            val values = FloatArray(9)
            val crop = android.graphics.Rect(0, 0, b.width(), b.height())

            fun frame(t: SurfaceControl.Transaction, e: Float) {
                val scale = START_SCALE + (1f - START_SCALE) * e
                m.setScale(scale, scale, bounds.width() / 2f, bounds.height() / 2f)
                m.postTranslate(offset.x.toFloat(), offset.y.toFloat())
                setMatrix.invoke(t, leash, m, values)
                if (e < 1f) {
                    t.setCrop(leash, crop)
                    setCornerRadius.invoke(t, leash, corner)
                } else {
                    setCornerRadius.invoke(t, leash, 0f)
                }
            }

            // The stock handler still plays the transition (it hides what goes away, restores
            // layers…); only its finish is held until the zoom is done. Skipping it left a closed
            // app's full-screen input sink above home, eating every touch.
            var stockDone = false
            var zoomDone = false
            var finishWct: Any? = null
            var finishedReal = false
            fun maybeFinish() {
                if (!stockDone || !zoomDone || finishedReal) return
                finishedReal = true
                runCatching { finished.invoke(realFinish, finishWct) }
                    .onFailure { ctx.logError("Unlock zoom: wake transition finish failed", it) }
            }
            val finishProxy = java.lang.reflect.Proxy.newProxyInstance(
                start.parameterTypes[4].classLoader, arrayOf(start.parameterTypes[4]),
            ) { proxy, method, args ->
                when (method.name) {
                    "onTransitionFinished" -> {
                        stockDone = true
                        finishWct = args?.getOrNull(0)
                        maybeFinish()
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    "toString" -> "NothingKit wake zoom finish"
                    else -> null
                }
            }
            runCatching { frame(startT, 0f) }.onFailure {
                ctx.logError("Unlock zoom: wake transition start failed", it)
                return@intercept chain.proceed()
            }
            val args = chain.args.toTypedArray()
            args[4] = finishProxy
            val handled = chain.proceed(args) as Boolean
            if (!handled) {
                // Another handler takes it: leave the surface as the stock path expects.
                runCatching { SurfaceControl.Transaction().also { frame(it, 1f) }.apply() }
                ctx.logError("Unlock zoom: stock handler declined the wake transition")
                return@intercept false
            }
            // The display is still powering on when this transition starts: hold the zoom at its
            // start until it is on, or the first part of it plays to a dark screen.
            val display = runCatching {
                (currentAppRef?.invoke() as? android.content.Context)
                    ?.getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            }.getOrNull()
            val begin = android.os.SystemClock.uptimeMillis()
            var started = false
            var frames = 0
            val choreographer = Choreographer.getInstance()
            var elapsed = 0f
            var last = 0L
            choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    val now = frameTimeNanos / 1_000_000
                    if (!started) {
                        val on = display == null || display.state == android.view.Display.STATE_ON ||
                            android.os.SystemClock.uptimeMillis() - begin > DISPLAY_ON_WAIT_MS
                        if (!on) {
                            choreographer.postFrameCallback(this)
                            return
                        }
                        started = true
                    }
                    if (last != 0L) {
                        val scale = ValueAnimator.getDurationScale().takeIf { it > 0f } ?: 1f
                        elapsed += min((now - last).toFloat(), WAKE_MAX_FRAME_MS) / scale
                    }
                    last = now
                    val p = min(1f, elapsed / DURATION_MS)
                    val done = p >= 1f || !leash.isValid
                    runCatching {
                        if (leash.isValid) {
                            val t = SurfaceControl.Transaction()
                            frame(t, if (done) 1f else CURVE.getInterpolation(p))
                            t.apply()
                        }
                    }.onFailure { ctx.logError("Unlock zoom: wake frame failed", it) }
                    frames++
                    if (done || android.os.SystemClock.uptimeMillis() - begin > WAKE_GIVE_UP_MS) {
                        if (!done) runCatching { SurfaceControl.Transaction().also { frame(it, 1f) }.apply() }
                        ctx.log("Unlock zoom: wake zoom took ${android.os.SystemClock.uptimeMillis() - begin}ms, $frames frames")
                        zoomDone = true
                        maybeFinish()
                    } else {
                        choreographer.postFrameCallback(this)
                    }
                }
            })
            ctx.log("Unlock zoom: wake to gone")
            true
        }
    }

    override fun install(ctx: HookContext) {
        val applier = ctx.findClass(APPLIER)
        fun field(name: String): Field = applier.getDeclaredField(name).apply { isAccessible = true }
        fun method(name: String): Method = applier.getDeclaredMethod(name).apply { isAccessible = true }
        val spring = field("translateYSpring")
        val springValue = field("animatedTranslationY")
        val animatingFrom = field("animatingFromTranslationY")
        val alphaAnimator = field("alphaAnimator")
        val animatedAlpha = field("animatedAlpha")
        val viewParams = field("viewParams")
        val surfacesBehind = field("surfacesBehind")
        val surfaceReleased = field("surfaceReleased")
        val cornerRadius = field("roundedCornerRadius")
        val interactorField = field("interactor")
        val startOrUpdate = method("startOrUpdateAnimators")
        val updateIsAnimating = method("updateIsAnimatingSurface")
        val applyToSurface = method("applyToSurfaceBehind")
        val applyLambda = applier.declaredMethods.single {
            it.name.startsWith("applyToSurfaceBehind\$lambda") && it.parameterCount == 2
        }.apply { isAccessible = true }

        val springClass = spring.type
        val isRunning = springClass.getMethod("isRunning")
        val holderValue = springValue.type.getMethod("getValue")
        val model = viewParams.type
        val getAlpha = model.getMethod("getAlpha")
        val getTranslationY = model.getMethod("getTranslationY")
        val setAnimatingSurface = interactorField.type.getMethod("setAnimatingSurface", Boolean::class.javaPrimitiveType)

        val surfaceClass = applyLambda.parameterTypes[1]
        val leashField = surfaceClass.getField("leash")
        val endStateField = surfaceClass.getField("endState")
        val boundsField = endStateField.type.getField("bounds")
        // Hidden Transaction API, as used by the stock lambda.
        val tx = SurfaceControl.Transaction::class.java
        val setMatrix = tx.getMethod("setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java)
        val setCornerRadius = tx.getMethod("setCornerRadius", SurfaceControl::class.java, Float::class.javaPrimitiveType)

        val currentApp = Class.forName("android.app.ActivityThread").getMethod("currentApplication")

        // The screen's corner radius: the surface's own (stock) radius only applies inside a crop,
        // and an app's task leash has none, so it is cropped to its bounds and rounded like the screen.
        val screenCorner by lazy {
            runCatching {
                val app = currentApp.invoke(null) as android.content.Context
                val display = app.getSystemService(android.hardware.display.DisplayManager::class.java)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY)
                display.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: 0f
            }.getOrDefault(0f)
        }

        // The lambda and the small private helpers are called from synthetic lambdas and
        // listeners; keep them from being inlined there.
        listOf("\$\$ExternalSyntheticLambda0", "\$\$ExternalSyntheticLambda1", "\$\$ExternalSyntheticLambda2",
            "\$\$ExternalSyntheticLambda3", "\$translateYSpring\$1\$1", "\$translateYSpring\$1\$2",
            "\$alphaAnimator\$1\$1", "\$alphaAnimator\$1\$2")
            .mapNotNull { ctx.findClassOrNull("$APPLIER$it") }
            .flatMap { it.declaredMethods.toList() }
            .forEach { ctx.deoptimize(it) }
        applier.declaredMethods.filter { it.name.contains("lambda") || it.name == "startOrUpdateAnimators" }
            .forEach { ctx.deoptimize(it) }

        fun springRunning(self: Any) = isRunning.invoke(spring.get(self)) as Boolean
        fun stockAlpha(self: Any): Float = if ((alphaAnimator.get(self) as ValueAnimator).isRunning) {
            animatedAlpha.getFloat(self)
        } else {
            getAlpha.invoke(viewParams.get(self)) as Float
        }
        fun stockTranslationY(self: Any): Float = if (springRunning(self)) {
            holderValue.invoke(springValue.get(self)) as Float
        } else {
            getTranslationY.invoke(viewParams.get(self)) as Float
        }

        fun startClock(self: Any, a: Anim) {
            val choreographer = Choreographer.getInstance()
            choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (anim !== a) return
                    val now = frameTimeNanos / 1_000_000
                    if (a.lastFrameMs != 0L) {
                        val scale = ValueAnimator.getDurationScale().takeIf { it > 0f } ?: 1f
                        a.elapsed += min((now - a.lastFrameMs).toFloat(), MAX_FRAME_MS) / scale
                    }
                    a.lastFrameMs = now
                    a.progress = min(1f, a.elapsed / DURATION_MS)
                    runCatching { applyToSurface.invoke(self) }
                        .onFailure { ctx.logError("Unlock zoom frame failed", it) }
                    if (a.progress >= 1f && !springRunning(self)) {
                        anim = null
                        updateIsAnimating.invoke(self)
                    } else {
                        choreographer.postFrameCallback(this)
                    }
                }
            })
        }

        ctx.module.hook(startOrUpdate).intercept { chain ->
            val self = chain.thisObject
            val wasRunning = springRunning(self)
            val result = chain.proceed()
            val target = getTranslationY.invoke(viewParams.get(self)) as Float
            if (anim != null && target != 0f) {
                // Retargeted away from fully shown (an unlock that was called off): hand back.
                anim = null
                updateIsAnimating.invoke(self)
            } else if (anim == null && !wasRunning && springRunning(self) && target == 0f) {
                val a = if (lastAlpha > 0.01f) Anim(lastScale, lastTranslationY) else Anim(START_SCALE, 0f)
                anim = a
                startClock(self, a)
                updateIsAnimating.invoke(self)
            }
            result
        }

        // Waking straight to GONE (fingerprint from screen off / AOD) skips the going-away remote
        // animation: SystemUI calls `setLockscreenShowing(false, "can wake directly to gone…")`
        // and WM's following WAKE transition, with the app / home task coming to front, is played
        // by Shell's DefaultTransitionHandler without animation, under the wake light-reveal scrim.
        // That transition is taken over and zoomed the same way.
        val visibility = ctx.findClassOrNull("com.android.systemui.keyguard.WindowManagerLockscreenVisibilityManager")
        val defaultHandler = ctx.findClassOrNull("com.android.wm.shell.transition.DefaultTransitionHandler")
        if (visibility != null && defaultHandler != null) runCatching {
            installWakeZoom(ctx, visibility, defaultHandler, setMatrix, setCornerRadius) { screenCorner }
            currentAppRef = { currentApp.invoke(null) }
        }.onFailure { ctx.logError("Unlock zoom: wake-to-gone path not hooked", it) }

        ctx.module.hook(updateIsAnimating).intercept { chain ->
            if (anim == null) return@intercept chain.proceed()
            setAnimatingSurface.invoke(interactorField.get(chain.thisObject), true)
            null
        }

        ctx.module.hook(applier.getDeclaredMethod("notifySurfaceReleased")).intercept { chain ->
            anim = null
            lastAlpha = 0f
            chain.proceed()
        }

        // applyToSurfaceBehind$lambda(applier, surface)
        ctx.module.hook(applyLambda).intercept { chain ->
            val self = chain.getArg(0)
            val surface = chain.getArg(1)
            val leash = leashField.get(surface) as? SurfaceControl
            val a = anim
            if (a == null || leash == null || !leash.isValid || surfacesBehind.get(self) == null ||
                surfaceReleased.getBoolean(self)
            ) {
                val result = chain.proceed()
                runCatching {
                    // What stock just applied, for a reveal that continues a drag.
                    val ty = stockTranslationY(self)
                    val from = animatingFrom.getFloat(self)
                    val f = (1f - ty / from).coerceIn(0f, 1f)
                    lastScale = if (f.isNaN()) 1f else 0.95f + 0.05f * f
                    lastTranslationY = ty
                    lastAlpha = stockAlpha(self)
                }
                return@intercept result
            }
            val bounds = boundsField.get(endStateField.get(surface)) as android.graphics.RectF
            val e = CURVE.getInterpolation(a.progress)
            val scale = a.fromScale + (1f - a.fromScale) * e
            val translationY = a.fromTranslationY * (1f - e)
            val alpha = stockAlpha(self)
            matrix.setScale(scale, scale, bounds.width() / 2f, bounds.height() / 2f)
            matrix.postTranslate(bounds.left, bounds.top + translationY)
            try {
                val t = SurfaceControl.Transaction()
                setMatrix.invoke(t, leash, matrix, tmp)
                t.setAlpha(leash, alpha)
                val corner = maxOf(cornerRadius.getFloat(self), screenCorner)
                t.setCrop(leash, android.graphics.Rect(0, 0, bounds.width().toInt(), bounds.height().toInt()))
                setCornerRadius.invoke(t, leash, corner)
                t.apply()
            } catch (e: Exception) {
                surfaceReleased.setBoolean(self, true)
            }
            lastScale = scale
            lastTranslationY = translationY
            lastAlpha = alpha
            null
        }
    }
}
