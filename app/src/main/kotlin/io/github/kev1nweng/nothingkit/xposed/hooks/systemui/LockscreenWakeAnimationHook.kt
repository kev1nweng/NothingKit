package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Picture
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Proxy
import kotlin.math.pow

/**
 * Wake / sleep animation of the lockscreen. Nothing OS runs one of three paths depending on the
 * AOD setting (`doze_always_on`, plus `aod_display_mode` all-day / scheduled / tap):
 *
 * - AOD off: LOCKSCREEN ↔ DOZING. On wake the content rises by the burn-in offset, which
 *   `AodBurnInViewModel.burnIn` lerps with FAST_OUT_SLOW_IN of the transition (so it starts late
 *   and accelerates); `DozingToLockscreenTransitionViewModel.translationY` is not used for it.
 * - AOD on but not shown (outside the schedule, battery saver, suppressed): LOCKSCREEN ↔ AOD,
 *   and `KeyguardRootViewVisibilityController` keeps the keyguard root INVISIBLE while asleep.
 * - AOD shown: LOCKSCREEN ↔ AOD with the AOD content visible.
 *
 * In all of them waking rises with easeOutExpo over 500ms; in the first two the content also
 * fades in from 0 with easeOutExpo (a visible AOD keeps its alpha).
 *
 * Waking right after locking from an app or home cuts into the GONE → AOD entry, where
 * `currentTranslationY` reads Nothing's entry offset (~550px) rather than what is on screen. So
 * AOD → LOCKSCREEN rises from the translation the burn-in layer last applied before the wake.
 * Some lockscreen views are also rebound then and subscribe mid-transition, missing `onStart`;
 * every subscriber of one transition therefore shares one start value. While they are rebound,
 * `AodBurnInViewModel.movement` emits the entry offset for a frame, so during AOD → LOCKSCREEN
 * the burn-in layer is pinned to our value. Nothing also starts that interrupting transition far
 * along (progress ~0.8, done in ~150ms), so the AOD rise runs on its own [DURATION_MS] clock from
 * the wake, re-running the layer every frame, instead of following the transition's progress.
 * That clock advances at most [MAX_FRAME_MS] per frame: SystemUI stalls while it rebinds the
 * lockscreen, and the rise should pause through a stall rather than jump ahead after it.
 *
 * Going to sleep, the clock, widgets, media, shortcuts and indication are each hidden by their
 * own doze-aware gate as soon as the transition starts. Instead of fighting every gate, when the
 * AOD won't show the lockscreen the notification shade window is snapshotted at
 * `WakefulnessLifecycle.dispatchStartedGoingToSleep` and the snapshot is drawn on top and faded
 * out over [FADE_OUT_MS] with easeOutExpo (dropped at once if the phone wakes first).
 *
 * The view models build their flows with `FlowBuilder.sharedFlow(WithState)(duration, onStep,
 * …, onStart, …)` and capture the step lambdas as D8 synthetics, so instead of hooking those, a
 * thread-local marks which view-model call is building a flow and the `onStep` argument is
 * swapped for our own.
 */
object LockscreenWakeAnimationHook : Hook {
    override val feature = Features.LOCKSCREEN_WAKE_ANIMATION

    private const val VIEWMODELS = "com.android.systemui.keyguard.ui.viewmodel"
    private const val FLOW_BUILDER = "com.android.systemui.keyguard.ui.KeyguardTransitionAnimationFlow\$FlowBuilder"

    const val DURATION_MS = 500L
    const val FADE_OUT_MS = 500L

    /** The most one frame advances our AOD rise clock. */
    private const val MAX_FRAME_MS = 20L

    /** How long after going to AOD / DOZING from an app or home a wake counts as interrupting it. */
    private const val ENTRY_WINDOW_MS = 1000L

    private fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    /** What the flow being built right now on this thread should do per step, or null. */
    private sealed interface Pending {
        /**
         * Translation from the value read by [current] at transition start to 0; [key] names the
         * view model and axis, whose subscribers share the start value.
         */
        class Translation(val key: String, val current: () -> Float, val fromDozing: Boolean) : Pending
        /** Fade in from 0, unconditionally or only if [onlyIfHidden] and the root was hidden. */
        class FadeIn(val onlyIfHidden: Boolean) : Pending
    }

    private val pending = ThreadLocal<Pending?>()

    /** Keyguard root visibility as last set by Nothing. */
    @Volatile private var rootHidden = false

    /** Whether the root was hidden when the phone last started waking up, and when that was. */
    @Volatile private var hiddenAtWake = false
    @Volatile private var wokeAt = 0L

    /** Nothing's visibility controller, captured from its first setVisibility call. */
    @Volatile private var visibilityController: Any? = null

    /** The notification shade window controller, captured from its first calls. */
    @Volatile private var shadeWindowController: Any? = null

    /** Last keyguard transition started (KeyguardState names). */
    @Volatile private var lastFrom: String? = null
    @Volatile private var lastTo: String? = null

    /** Counts keyguard transitions started, to tell one transition's subscribers from the next. */
    @Volatile private var transitionSeq = 0

    /** Where the phone last went to sleep (AOD / DOZING) from, and when. */
    @Volatile private var sleepFrom: String? = null
    @Volatile private var sleepAt = 0L

    /** Translation start per view model and axis, with the transition it belongs to. */
    private val translationStarts = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Float>>()

    /** Progress (0..1) of the running DOZING → LOCKSCREEN transition, or null. */
    @Volatile private var dozingWakeProgress: Float? = null

    /** Whether the burn-in layer hook is installed (so [layerX] / [layerY] are tracked). */
    @Volatile private var burnInHooked = false

    /** Progress (0..1) of our own AOD → LOCKSCREEN rise, or null when none runs. */
    @Volatile private var aodWakeProgress: Float? = null

    /** Drives [aodWakeProgress] frame by frame while set. Main thread. */
    private var aodWakeFrameCallback: Choreographer.FrameCallback? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** The snapshot fading out on top of the shade window, if any. Main thread. */
    private var fadeOut: ValueAnimator? = null

    /** True while waking from a state where the lockscreen content wasn't shown. */
    private fun wokeFromHidden(): Boolean =
        rootHidden || (hiddenAtWake && SystemClock.uptimeMillis() - wokeAt < DURATION_MS + 500)

    /** True when waking cuts into the entry to AOD / DOZING from an app or home. */
    private fun interruptedEntry(): Boolean =
        sleepFrom != "LOCKSCREEN" && SystemClock.uptimeMillis() - sleepAt < ENTRY_WINDOW_MS

    /** Translation the burn-in layer last applied to non-clock content, outside our override. */
    @Volatile private var layerX = 0f
    @Volatile private var layerY = 0f

    /** [layerX] / [layerY] when the current AOD → LOCKSCREEN transition started. */
    @Volatile private var aodWakeFrom: Pair<Float, Float>? = null

    override fun install(ctx: HookContext) {
        val cl = ctx.classLoader
        val function0 = ctx.findClass("kotlin.jvm.functions.Function0")
        val function1 = ctx.findClass("kotlin.jvm.functions.Function1")

        fun function(type: Class<*>, body: (Any?) -> Any?): Any =
            Proxy.newProxyInstance(cl, arrayOf(type)) { proxy, m, args ->
                when (m.name) {
                    "invoke" -> body(args?.getOrNull(0))
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "NothingKit.LockscreenWakeAnimation"
                    else -> null
                }
            }

        // Track keyguard transitions, to know whether sleep starts from the lockscreen.
        val transitionInfo = ctx.findClass("com.android.systemui.keyguard.shared.model.TransitionInfo")
        val getFrom = transitionInfo.getMethod("getFrom")
        val getTo = transitionInfo.getMethod("getTo")
        ctx.findClass("com.android.systemui.keyguard.data.repository.KeyguardTransitionRepositoryImpl")
            .declaredMethods.filter { it.name == "startTransition" && it.parameterCount == 2 }
            .forEach { method ->
                ctx.module.hook(method).intercept { chain ->
                    val info = chain.getArg(0)
                    if (transitionInfo.isInstance(info)) {
                        lastFrom = getFrom.invoke(info)?.toString()
                        lastTo = getTo.invoke(info)?.toString()
                        transitionSeq++
                        val aodWake = lastFrom == "AOD" && lastTo == "LOCKSCREEN" && burnInHooked
                        aodWakeFrom = if (aodWake) layerX to layerY else null
                        if (aodWake) aodWakeProgress = 0f
                        mainHandler.post { restartAodWake(aodWake) }
                        if (lastTo == "AOD" || lastTo == "DOZING") {
                            sleepFrom = lastFrom
                            sleepAt = SystemClock.uptimeMillis()
                        }
                    }
                    chain.proceed()
                }
            }

        // 1. Mark the view-model calls whose flows we replace.
        fun mark(className: String, methodName: String, make: (Array<Any?>) -> Pending) {
            val method = ctx.findClass("$VIEWMODELS.$className").declaredMethods
                .single { it.name == methodName && it.parameterCount == 1 }
            ctx.module.hook(method).intercept { chain ->
                val outer = pending.get()
                pending.set(make(chain.args.toTypedArray()))
                try {
                    chain.proceed()
                } finally {
                    pending.set(outer)
                }
            }
        }

        val invoke0 = function0.getMethod("invoke")
        fun currentOf(args: Array<Any?>): () -> Float = {
            (runCatching { invoke0.invoke(args[0]) }.getOrNull() as? Float) ?: 0f
        }
        for (vm in listOf("DozingToLockscreenTransitionViewModel", "AodToLockscreenTransitionViewModel")) {
            val fromDozing = vm.startsWith("Dozing")
            mark(vm, "translationY") { Pending.Translation("$vm.y", currentOf(it), fromDozing) }
            mark(vm, "translationX") { Pending.Translation("$vm.x", currentOf(it), fromDozing) }
        }
        mark("DozingToLockscreenTransitionViewModel", "lockscreenAlpha") { Pending.FadeIn(onlyIfHidden = false) }
        mark("AodToLockscreenTransitionViewModel", "lockscreenAlpha") { Pending.FadeIn(onlyIfHidden = true) }

        // Track Nothing hiding the keyguard root while asleep without a visible AOD.
        val controllerClass = ctx.findClassOrNull("com.nothing.systemui.keyguard.KeyguardRootViewVisibilityController")
        val setVisibility = controllerClass?.declaredMethods
            ?.singleOrNull { it.name == "setVisibility" && it.parameterCount == 1 }
        if (setVisibility == null) {
            ctx.logError("KeyguardRootViewVisibilityController.setVisibility not found; no fade with hidden AOD")
        } else {
            ctx.module.hook(setVisibility).intercept { chain ->
                visibilityController = chain.thisObject
                rootHidden = chain.getArg(0) != View.VISIBLE
                chain.proceed()
            }
        }

        /** Whether the AOD will show the lockscreen while asleep; true (no fade) if unknown. */
        fun aodShown(): Boolean = runCatching {
            val controller = visibilityController!!
            val aod = controllerClass!!.getDeclaredField("mAodController").apply { isAccessible = true }.get(controller)!!
            aod.javaClass.getMethod("shouldShowAODView").invoke(aod) as Boolean
        }.getOrDefault(true)

        // 2. Swap onStep (and record the start value in onStart) while a marked call builds.
        // sharedFlow*-74qcysc$default(builder, duration, onStep, startTime, onStart, onCancel,
        //                             onFinish, interpolator, name, mask, marker)
        val builders = ctx.findClass(FLOW_BUILDER).declaredMethods.filter {
            it.name == "sharedFlow-74qcysc\$default" || it.name == "sharedFlowWithState-74qcysc\$default"
        }
        check(builders.size == 2) { "FlowBuilder.sharedFlow* not found: ${builders.map { it.name }}" }
        val invoke1 = function1.getMethod("invoke", Any::class.java)
        /** Called on every DOZING / AOD → LOCKSCREEN step; set up by step 3. */
        var onWakeStep: (Float) -> Unit = {}
        for (builder in builders) {
            ctx.module.hook(builder).intercept { chain ->
                val p = pending.get() ?: return@intercept chain.proceed()
                pending.set(null) // only the first flow built by the marked call
                val args = chain.args.toTypedArray()
                val originalStart = args[4]
                when (p) {
                    is Pending.FadeIn -> {
                        val originalStep = args[2]
                        var fade = !p.onlyIfHidden
                        args[4] = function(function0) {
                            val result = originalStart?.let { invoke0.invoke(it) }
                            if (p.onlyIfHidden) fade = wokeFromHidden() && !interruptedEntry()
                            result
                        }
                        args[2] = function(function1) { step ->
                            if (fade) easeOutExpo(step as Float) else invoke1.invoke(originalStep, step)
                        }
                    }
                    is Pending.Translation -> {
                        args[4] = function(function0) {
                            val result = originalStart?.let { invoke0.invoke(it) }
                            val seq = transitionSeq
                            // The first subscriber to start this transition decides for all.
                            if (translationStarts[p.key]?.first != seq) {
                                // From AOD: where the content is on screen. The burn-in layer
                                // only exists with the Compose lockscreen; else Nothing's value.
                                val shown = aodWakeFrom?.takeIf { !p.fromDozing && burnInHooked }
                                val start = when {
                                    shown != null -> if (p.key.endsWith(".x")) shown.first else shown.second
                                    else -> p.current()
                                }
                                translationStarts[p.key] = seq to start
                            }
                            if (p.fromDozing) dozingWakeProgress = 0f
                            result
                        }
                        args[2] = function(function1) { step ->
                            val t = step as Float
                            val start = translationStarts[p.key]?.takeIf { it.first == transitionSeq }?.second ?: 0f
                            if (p.fromDozing) {
                                dozingWakeProgress = if (t >= 1f) null else t
                                onWakeStep(t)
                            }
                            // From AOD our own clock drives the rise (see restartAodWake).
                            val progress = if (!p.fromDozing && aodWakeFrom != null) aodWakeProgress ?: 1f else t
                            start * (1f - easeOutExpo(progress))
                        }
                    }
                }
                chain.proceed(args)
            }
        }

        // 3. AOD off: the rise is the burn-in translation of the lockscreen root's graphicsLayer
        // (`BurnInModifiersKt.burnInAware`), lerped by FAST_OUT_SLOW_IN of the transition deep in
        // AodBurnInViewModel. Override the layer's translation with easeOutExpo of the DOZING →
        // LOCKSCREEN progress instead, starting from where the burn-in had put it.
        // burnInAware$lambda$0(isClock: Boolean, movement: BurnInMovementState, scope: GraphicsLayerScope)
        val burnInLayer = ctx.findClassOrNull("com.android.systemui.keyguard.ui.composable.modifier.BurnInModifiersKt")
            ?.declaredMethods?.singleOrNull { it.name == "burnInAware\$lambda\$0" && it.parameterCount == 3 }
        if (burnInLayer == null) {
            ctx.logError("BurnInModifiersKt.burnInAware lambda not found; AOD-off wake keeps its curve")
        } else {
            val scope = ctx.findClass("androidx.compose.ui.graphics.GraphicsLayerScope")
            val getTranslationX = scope.getMethod("getTranslationX")
            val getTranslationY = scope.getMethod("getTranslationY")
            val setTranslationX = scope.getMethod("setTranslationX", Float::class.javaPrimitiveType)
            val setTranslationY = scope.getMethod("setTranslationY", Float::class.javaPrimitiveType)
            val snapshotState = ctx.findClass("androidx.compose.runtime.SnapshotStateKt")
            val mutableState = ctx.findClass("androidx.compose.runtime.MutableState")
            val getValue = mutableState.getMethod("getValue")
            val setValue = mutableState.getMethod("setValue", Any::class.java)
            // Read inside the layer block, so every step re-runs it even when the burn-in value
            // doesn't change.
            val frame = snapshotState.getMethod(
                "mutableStateOf", Any::class.java, ctx.findClass("androidx.compose.runtime.SnapshotMutationPolicy"),
            ).invoke(null, 0f, snapshotState.getMethod("structuralEqualityPolicy").invoke(null))
            onWakeStep = { t -> runCatching { setValue.invoke(frame, t) } }
            onAodWakeFrame = onWakeStep

            var startX = 0f
            var startY = 0f
            var started = false
            ctx.deoptimize(burnInLayer)
            burnInHooked = true
            ctx.module.hook(burnInLayer).intercept { chain ->
                val aodProgress = aodWakeProgress
                if (aodProgress != null && lastFrom == "AOD" && lastTo == "LOCKSCREEN") {
                    // Nothing's movement flow updates sparsely while the lockscreen is rebound;
                    // reading the step state makes every step re-run this layer.
                    getValue.invoke(frame)
                    val result = chain.proceed()
                    val layer = chain.getArg(2)
                    val k = 1f - easeOutExpo(aodProgress)
                    val (fromX, fromY) = aodWakeFrom ?: (0f to 0f)
                    if (!(chain.getArg(0) as Boolean)) setTranslationX.invoke(layer, fromX * k)
                    setTranslationY.invoke(layer, fromY * k)
                    return@intercept result
                }
                val progress = dozingWakeProgress
                if (progress == null || lastFrom != "DOZING" || lastTo != "LOCKSCREEN") {
                    started = false
                    val result = chain.proceed()
                    if (!(chain.getArg(0) as Boolean)) {
                        val layer = chain.getArg(2)
                        layerX = getTranslationX.invoke(layer) as Float
                        layerY = getTranslationY.invoke(layer) as Float
                    }
                    return@intercept result
                }
                getValue.invoke(frame)
                val result = chain.proceed()
                val layer = chain.getArg(2)
                val isClock = chain.getArg(0) as Boolean
                if (!started && !isClock) {
                    startX = getTranslationX.invoke(layer) as Float
                    startY = getTranslationY.invoke(layer) as Float
                    started = true
                }
                if (started) {
                    val k = 1f - easeOutExpo(progress)
                    if (!isClock) setTranslationX.invoke(layer, startX * k)
                    setTranslationY.invoke(layer, startY * k)
                }
                result
            }
        }

        // 4. Going to sleep without a visible AOD: fade a snapshot of the lockscreen out.
        val shadeController = ctx.findClass("com.android.systemui.shade.NotificationShadeWindowControllerImpl")
        val rootViewField = shadeController.getDeclaredField("mWindowRootView").apply { isAccessible = true }
        shadeController.declaredMethods.filter { it.name == "attach" || it.name == "applyWindowLayoutParams" }
            .forEach { method ->
                ctx.module.hook(method).intercept { chain ->
                    shadeWindowController = chain.thisObject
                    chain.proceed()
                }
            }

        val wakefulness = ctx.findClass("com.android.systemui.keyguard.WakefulnessLifecycle")
        val startedSleeping = wakefulness.getMethod("dispatchStartedGoingToSleep", Int::class.javaPrimitiveType)
        val startedWaking = wakefulness.getMethod("dispatchStartedWakingUp", Int::class.javaPrimitiveType)
        val expo = TimeInterpolator { easeOutExpo(it) }
        ctx.module.hook(startedSleeping).intercept { chain ->
            val onLockscreen = lastTo == "LOCKSCREEN" ||
                (lastFrom == "LOCKSCREEN" && (lastTo == "AOD" || lastTo == "DOZING"))
            val root = shadeWindowController?.let { rootViewField.get(it) as? ViewGroup }
            if (onLockscreen && root != null && root.isAttachedToWindow && root.width > 0 && !aodShown()) {
                runCatching { startFadeOut(root, expo) }
                    .onFailure { ctx.logError("Lockscreen sleep fade failed", it) }
            }
            chain.proceed()
        }
        ctx.module.hook(startedWaking).intercept { chain ->
            // Before Nothing's own observer reveals a root hidden while asleep.
            hiddenAtWake = rootHidden
            wokeAt = SystemClock.uptimeMillis()
            fadeOut?.cancel()
            chain.proceed()
        }
    }

    /** Re-runs the burn-in layer for a frame of the AOD rise; set up with the layer hook. */
    private var onAodWakeFrame: (Float) -> Unit = {}

    /** Starts our own AOD → LOCKSCREEN rise clock if [start], else stops it. Main thread. */
    private fun restartAodWake(start: Boolean) {
        aodWakeFrameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        aodWakeFrameCallback = null
        if (!start) {
            aodWakeProgress = null
            return
        }
        val scale = ValueAnimator.getDurationScale().takeIf { it > 0f } ?: 1f
        var elapsed = 0f
        var lastFrame = 0L
        aodWakeProgress = 0f
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (aodWakeFrameCallback !== this) return
                if (lastFrame != 0L) {
                    val dt = ((frameTimeNanos - lastFrame) / 1_000_000L).coerceIn(0L, MAX_FRAME_MS)
                    elapsed += dt / scale
                }
                lastFrame = frameTimeNanos
                val t = (elapsed / DURATION_MS).coerceAtMost(1f)
                if (t >= 1f) {
                    aodWakeProgress = null
                    aodWakeFrameCallback = null
                    onAodWakeFrame(2f) // one last layer pass at rest
                } else {
                    aodWakeProgress = t
                    onAodWakeFrame(t)
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }
        aodWakeFrameCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    /** Draws [root] into a bitmap and fades that out on top of it. Main thread. */
    private fun startFadeOut(root: ViewGroup, interpolator: TimeInterpolator) {
        fadeOut?.cancel()
        // Lucent live blur regions can't be in the snapshot; they fade with it.
        val blurs = LucentLiveBlurHook.overlayBlurs(root, root, 0, 0, windowRect = true)
        val picture = Picture()
        root.draw(picture.beginRecording(root.width, root.height))
        picture.endRecording()
        val drawable = BitmapDrawable(root.resources, Bitmap.createBitmap(picture)).apply {
            setBounds(0, 0, root.width, root.height)
        }
        val overlay = root.overlay
        for ((blur, _) in blurs) overlay.add(blur)
        overlay.add(drawable)
        fadeOut = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = FADE_OUT_MS
            this.interpolator = interpolator
            addUpdateListener {
                val f = it.animatedValue as Float
                drawable.alpha = (f * 255).toInt()
                for ((blur, alpha) in blurs) blur.alpha = (f * alpha).toInt()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    overlay.remove(drawable)
                    for ((blur, _) in blurs) overlay.remove(blur)
                    if (fadeOut === animation) fadeOut = null
                }
            })
            start()
        }
    }
}
