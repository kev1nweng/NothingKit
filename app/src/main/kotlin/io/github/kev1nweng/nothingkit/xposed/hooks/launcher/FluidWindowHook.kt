package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.res.Resources
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.view.Choreographer
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.motion.SpringParams
import io.github.kev1nweng.nothingkit.xposed.motion.WindowMotion
import io.github.kev1nweng.nothingkit.xposed.motion.WindowParams
import io.github.kev1nweng.nothingkit.xposed.motion.WindowMotion.Companion.lerp
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * App window open / close on [WindowMotion] springs with iOS 26.1 SpringBoard's parameters.
 *
 * Every launcher window flight goes through Nothing's `RectFSpringAnim` (app launch, home / back
 * button close, swipe home, a tap turning a closing app around with `reverseToOpen`, a launch
 * during a close): three androidx springs (center x, tracked y, scale progress) mapped to a rect
 * and handed to its `OnUpdateListener`s, which turn it into the window's matrix / crop / radius /
 * alpha and the floating icon. Here the springs are built as usual but never started
 * (`SpringAnimation.start` is skipped for them, so end / skip / retarget calls stay valid);
 * one Choreographer callback evaluates every running [WindowMotion] at the frame time and feeds
 * its rect to the listeners through the class's own fields, so Nothing's state machine (end
 * listeners, `y8.e`, `TransitionSmoothHelper`) sees the same calls in the same order.
 *
 * Parameters (damping ratio / response s, iOS 26.1 `SBFluidSwitcherAnimationSettings`,
 * `SBGestureInitiatedIconZoomAnimationAttributesSwitcherModifier`, `SBHomeGestureSettings`):
 * - open (and a close turned around): genie zoom-up, critically damped, response 0.30 for an icon
 *   in the center row to 0.34 at the edge rows (the iPhone value sits in a table the dump didn't
 *   resolve; this is the home-gesture zoom-up's);
 * - swipe home: layout 1.1 / 0.425 (top row) – 0.375 (bottom row), shortened to 0.7× for fast
 *   flicks; position 0.8 / 0.45 – 0.86 / 0.55, lengthened to 1.2× for sideways flicks; scale
 *   0.84 / 0.55; the release carries the window's own velocity on screen ([WindowVelocity]:
 *   center and width, the width capped at the scale spring's pace), started a frame back so
 *   its first frame moves (Nothing starts these springs at rest; without a recording, iOS's
 *   share of the finger's: all of x, 30% of y, 1.4 · vy / height into the scale);
 * - other closes (home / back button): 1.0 / 0.336.
 */
object FluidWindowHook : Hook {
    override val feature = Features.LAUNCHER_FLUID_WINDOW
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    /**
     * A flight and the params it runs with (kept for retargets that don't change its kind).
     * [opening]: toward the app (the window stays visible, so its genie rows must land too).
     */
    private class Flight(val motion: WindowMotion, var params: WindowParams, var opening: Boolean, var startNanos: Long) {
        /** After a turnaround: progress then, and the width / center it had, to scale it down by. */
        var reverseProgress = -1f
        var reverseWidth = 0f
        var reverseX = 0f
        var reverseY = 0f

        /** The last frame, on the target: drawn plain (the genie and its full-window crop off). */
        var ending = false

        /** When the sink took its window ([dispatch]). */
        var takenNanos = 0L

        /**
         * A newer flight writes its window: this one runs to its end (Nothing's end callbacks
         * keep their order) but draws nothing ([dispatch]).
         */
        var superseded = false

        /** Its icon's bleed per side ([iconInset]; 0 for a folder, whose plate fills its rect, and a widget). */
        var inset = 9f / 236f

        /** It flies to / from a widget (`FloatingWidgetView`), not an app icon or folder (`FloatingIconView`). */
        var widget = false

        /** Closing: the icon's rect with the home screen at rest, before [WallpaperZoomFollow]'s zoom. */
        var restTarget: RectF? = null

        /** The home screen scale the target was last placed at. */
        var targetScale = 1f

        /**
         * M5 (`w`): a close landing on its slot at `S_ref` ([followSlot]): the home screen scale
         * at the start (the target's size), the scale `mTargetRect` was read at, the `S_ref` the
         * target is placed at, and the width the flight started from / lands at (for the size
         * factor).
         */
        var slotS0 = Float.NaN
        var readScale = 1f
        var slotRef = Float.NaN
        var slotFrom = 0f
        var slotIconW = 0f
        val slotTarget = RectF()

        /** M5 step 6: what this flight last put on screen (an interrupted launch's seam starts there). */
        val last = LastFrame()
        var hasLast = false

        /** M5 sink: the window's leash (one app target), found in the listeners at the first frame. */
        var leash: SurfaceControl? = null
        var leashLooked = false

        /** The icon's width (the small end), for [HomeDim]'s size progress. */
        var iconW = 0f

        /**
         * Set while the flight waits at its start for the gesture's first frame to be on screen
         * ([DragCatchup.awaitingFirstFrame]): starts its motion again at the given time.
         */
        var restart: ((Long) -> Unit)? = null
    }

    /** RectFSpringAnims we drive (read from any thread by the spring start hook). */
    private val flights = java.util.Collections.synchronizedMap(WeakHashMap<Any, Flight>())
    private val running = ArrayList<Any>()
    private var posted = false

    /**
     * While listeners build this frame's transaction: [deform] goes on top of every window matrix
     * they set (Nothing scales the window uniformly and crops, so the content itself never bent).
     */
    private var deforming = false
    private val deform = android.graphics.Matrix()
    private val deformed = android.graphics.Matrix()
    private val values = FloatArray(9)

    /**
     * SurfaceFlinger runs ksu-rackdefocus's patched stretch shader (a genie: rows of the window
     * narrow toward the icon at their own pace, which no layer matrix can draw). While listeners
     * build a frame with [genieActive], the flying window (the scaled one) gets the shape through
     * `Transaction.setStretchEffect` after Nothing set its crop and radius; the rect Nothing maps
     * it onto is the shape's envelope.
     */
    private var sfGenie = false
    /**
     * The launch icon's visible part inside the rect Nothing animates it to (an adaptive icon's
     * bleed around it), per side as a fraction of the rect's width; read from `ClipIconView`'s
     * `mStartRevealRect` (`LaunchWindowFade`). Under the genie the flight's icon end is the
     * visible icon, which is what Nothing shows when it takes over at the end (the 236 px rect
     * left a larger icon that snapped to the 218 px one).
     */
    @Volatile
    var iconInset = 9f / 236f

    private fun visibleIcon(r: RectF, inset: Float): RectF {
        val d = r.width() * inset
        return RectF(r.left + d, r.top + d, r.right - d, r.bottom - d)
    }

    /**
     * Whether the floating icon made last (`FloatingIconView.getFloatingIconView`) stands for a
     * folder, and when: the next flight takes its inset from it. A folder has no adaptive bleed
     * (its plate fills its rect): landed on the app inset, the window and the icon layer cut to it
     * were ≈8% small and the real plate jumped out around the preview at the hand-over.
     */
    @Volatile private var pendingFolder = false
    @Volatile private var pendingIcon = false
    @Volatile private var pendingNanos = 0L
    @Volatile private var iconsWatched = false

    /** A release's rect rate (1/s) from the finger's can't exceed this (its travel is a few px when it is released at once). */
    private const val UNDRAWN_MAX_RATE = 60.0
    private const val UNDRAWN_X_SHARE = 0.6

    /**
     * The next flight's bleed and whether it is a widget's. A widget has no adaptive bleed: inset
     * like an icon, the window landed 8% smaller than the widget and snapped to it at the end.
     * Told by the floating view made for it, not by its size: Nothing's 2 × 2 large app icons are
     * as wide as a widget, and taken for one they landed with no inset (the window and its genie
     * extension past the icon's square, a tall oval that snapped to the smaller circle).
     */
    private fun takeKind(from: RectF, to: RectF): Pair<Float, Boolean> {
        val fresh = System.nanoTime() - pendingNanos < 500_000_000L
        val folder = pendingFolder && fresh
        // Not consumed: an open starts two spring animations in a row (the second took the
        // widget's kind and jumped from the icon's full rect).
        val icon = pendingIcon && fresh
        val widget = if (iconsWatched) !icon else !iconSized(if (from.width() < to.width()) from else to)
        return (if (folder || widget) 0f else iconInset) to widget
    }

    private fun watchFloatingIcons(ctx: HookContext) {
        setIconVisible = runCatching {
            ctx.findClass("com.android.launcher3.BubbleTextView").getMethod("setIconVisible", Boolean::class.javaPrimitiveType)
        }.getOrNull()
        val floating = ctx.findClass("com.android.launcher3.views.FloatingIconView")
        floating.declaredMethods.filter { it.name == "getFloatingIconView" && java.lang.reflect.Modifier.isStatic(it.modifiers) }.forEach { m ->
            val viewArg = m.parameterTypes.indexOfFirst { it == android.view.View::class.java }
            if (viewArg < 0) return@forEach
            ctx.module.hook(m).intercept { chain ->
                val v = chain.getArg(viewArg)
                pendingFolder = v != null && v.javaClass.name.contains("Folder")
                pendingIcon = v != null
                pendingNanos = System.nanoTime()
                chain.proceed()
            }
        }
        // A widget's flight right after an icon's (within the freshness window) is still a widget's.
        ctx.findClassOrNull("com.android.quickstep.views.FloatingWidgetView")?.declaredMethods
            ?.filter { it.name == "getFloatingWidgetView" && java.lang.reflect.Modifier.isStatic(it.modifiers) }
            ?.forEach { m ->
                ctx.module.hook(m).intercept { chain ->
                    pendingFolder = false
                    pendingIcon = false
                    pendingNanos = System.nanoTime()
                    chain.proceed()
                }
            }
    }

    /** Whether [r] is an app or folder icon's rect rather than a widget's (two cells or more); only without [watchFloatingIcons]. */
    private fun iconSized(r: RectF): Boolean = r.width() < Resources.getSystem().displayMetrics.widthPixels * ICON_SIZED

    private const val ICON_SIZED = 0.26f

    /**
     * The launch icon is drawn the iOS way (a square, its last row extended): the genie is on and
     * only the lifted layer, which carries the genie, draws the icon. In the launcher window (the
     * first frames, before the layer drew it) the square showed unmasked for a frame.
     */
    fun iconUnderGenie(fiv: android.view.View): Boolean = genieActive && LaunchIconLift.drawnByLayer(fiv)

    /** The flight whose frame is being dispatched, and each flight's floating icon (several can fly). */
    private var dispatching: Any? = null
    private val flightIcon = java.util.WeakHashMap<Any, android.view.View>()

    /** True while a flight's frame is dispatched with the genie on (listeners read it). */
    var genieActive = false
        private set
    private val genieShape = FloatArray(4)
    private var genieSign = 1f

    /** Trace flag `G`: every frame's genie (rect, end rows, blend), read once per flight. */
    private var traceGenie = false
    private var genieSurface: SurfaceControl? = null
    private var genieScale = 1f

    /** The genie layer's translation this frame (with [genieScale], its matrix). */
    private var genieTx = 0f
    private var genieTy = 0f

    /** The patched shader takes the rect in the stretched layer's own px (`sf_genie` 2 or 3). */
    private var genieLocal = false

    /**
     * `sf_genie` 3: a window's rect goes in display px with its layer's display scale, and every
     * layer under it maps the rect through its own transform ([putWindowGenie]).
     */
    private var genieDisplay = false

    /**
     * `sf_genie` 4: a window's rect goes in its layer's own px, and the layer is marked with a
     * corner radius of 1 / (64 × its display scale): SurfaceFlinger maps a layer's rounded corners
     * (radius and crop) into every layer under it, and the shader reads each layer's scale and
     * offset under the window from that ([putWindowGenie]). In display px (3) each layer mapped
     * the rect with the window's scale, right only for children at the window's own scale:
     * Nothing's 0.7× starting snapshot (a child of the task, shown at 1 / 0.7) was cut at its
     * top-left and showed past the window's bottom, undeformed, on every warm launch.
     */
    private var genieMarked = false
    private val genieCrop = Rect()
    private val genieMatrix = android.graphics.Matrix()

    /** Nothing's own scale of the window this frame (its radius is in layer px at that scale). */
    private var nothingScale = 1f

    /**
     * M5 steps 1–4 (trace flag `w`, with `m`; plan §5.1 "飞行"): a flight's leash (open, close, turned around) is written by
     * us. While its frame is dispatched, `SurfaceTransaction.forSurface(leash)` hands Nothing its
     * own `MockProperties`, so Nothing's writes stay there (read back as the host's values); when
     * the transaction is taken to be applied (`getTransaction`), the window's matrix, crop, genie,
     * radius and alpha are written in it. Same frame, same transaction as the floating icon's.
     */
    @Volatile var sinkOn = false
    private var sinkFlight: Flight? = null

    /** A leash handed a mock in a transaction, with this frame's genie to write when it is applied. */
    private class Pending(
        val leash: SurfaceControl, val mock: Any, val envelope: RectF, val shape: FloatArray, val sign: Float,
        val icon: SurfaceControl?, val genie: Boolean, val runner: Any?,
        val flight: Flight? = null, val seam: Boolean = false,
    )
    private val pending = java.util.WeakHashMap<Any, ArrayList<Pending>>()
    private val ourMocks = java.util.WeakHashMap<Any, Boolean>()
    private lateinit var mockCtor: java.lang.reflect.Constructor<*>
    private lateinit var mockAlpha: Field
    private lateinit var mockRadius: Field
    private lateinit var mockMatrix: Field
    private lateinit var mockCrop: Field
    private val sinkValues = FloatArray(9)
    private val sinkMatrix = android.graphics.Matrix()
    private val txSetMatrix by lazy {
        SurfaceControl.Transaction::class.java.getMethod("setMatrix", SurfaceControl::class.java, android.graphics.Matrix::class.java, FloatArray::class.java)
    }
    private val txSetCrop by lazy { SurfaceControl.Transaction::class.java.getMethod("setWindowCrop", SurfaceControl::class.java, Rect::class.java) }
    private val sameSurface by lazy { SurfaceControl::class.java.getMethod("isSameSurface", SurfaceControl::class.java) }
    private val setCornerRadius by lazy {
        SurfaceControl.Transaction::class.java.getMethod("setCornerRadius", SurfaceControl::class.java, Float::class.javaPrimitiveType)
    }

    /** Surfaces given a genie this frame: a later clear in the same frame (another runner) is skipped. */
    private val setThisFrame = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SurfaceControl, Boolean>())

    /** Surfaces with a genie on them, cleared once a frame without one reaches them. */
    private val stretched = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SurfaceControl, Boolean>())
    private lateinit var propsSurface: Field
    private lateinit var propsOuter: Field
    private lateinit var outerTransaction: Field
    private lateinit var setStretch: Method

    /** The window matrix as Nothing set it, while its deformed copy is being applied ([LaunchHandoff]). */
    @JvmStatic
    var undeformed: android.graphics.Matrix? = null
        private set

    /** A swipe's velocity (px/ms) while `animateToProgressInternal` releases it toward home. */
    private var release: PointF? = null

    /** The finger's travel (px) at that release: the shift it is released at × the drag length. */
    private var releaseTravel = 0f

    private lateinit var startRect: Field
    private lateinit var targetRect: Field
    private lateinit var currentRect: Field
    private lateinit var centerX: Field
    private lateinit var trackedY: Field
    private lateinit var scaleProgress: Field
    private lateinit var endedFlags: List<Field>
    private lateinit var listeners: Field
    private lateinit var listenerUpdate: Method
    private lateinit var maybeOnEnd: Method
    private lateinit var logError: (String, Throwable) -> Unit

    private val frame = Choreographer.FrameCallback { now ->
        posted = false
        step(now)
    }

    /** Set once installed in this process: [LauncherAnimExpoHook] then gives the home screen iOS's springs. */
    @Volatile
    var active = false
        private set

    override fun install(ctx: HookContext) {
        logError = { msg, t -> ctx.logError(msg, t) }
        val anim = ctx.findClass("com.android.quickstep.util.RectFSpringAnim")
        fun field(name: String) = anim.getDeclaredField(name).apply { isAccessible = true }
        startRect = field("mStartRect")
        targetRect = field("mTargetRect")
        currentRect = field("mCurrentRect")
        centerX = field("mCurrentCenterX")
        trackedY = field("mCurrentY")
        scaleProgress = field("mCurrentScaleProgress")
        endedFlags = listOf("mRectXAnimEnded", "mRectYAnimEnded", "mRectScaleAnimEnded").map(::field)
        listeners = field("mOnUpdateListeners")
        maybeOnEnd = anim.getDeclaredMethod("maybeOnEnd").apply { isAccessible = true }
        hookTargetRelease(ctx)
        listenerUpdate = ctx.findClass("com.android.quickstep.util.RectFSpringAnim\$OnUpdateListener")
            .getMethod("onUpdate", RectF::class.java, Float::class.javaPrimitiveType)

        // Our flights' androidx springs are never started.
        val spring = ctx.findClass("androidx.dynamicanimation.animation.SpringAnimation")
        val springTarget = spring.superclass.getDeclaredField("mTarget").apply { isAccessible = true }
        ctx.module.hook(spring.getDeclaredMethod("start")).intercept { chain ->
            val target = springTarget.get(chain.thisObject)
            if (anim.isInstance(target) && flights.containsKey(target)) null else chain.proceed()
        }

        // The real transaction builder copies the matrix at once (its mock subclass keeps the
        // reference, and overrides this without calling it).
        val props = ctx.findClass("com.android.quickstep.util.SurfaceTransaction\$SurfaceProperties")
        sfGenie = runCatching {
            propsSurface = props.getDeclaredField("mSurface").apply { isAccessible = true }
            propsOuter = props.getDeclaredField("this\$0").apply { isAccessible = true }
            outerTransaction = ctx.findClass("com.android.quickstep.util.SurfaceTransaction")
                .getDeclaredField("mTransaction").apply { isAccessible = true }
            setStretch = SurfaceControl.Transaction::class.java.getDeclaredMethod(
                "setStretchEffect", SurfaceControl::class.java, *Array(10) { Float::class.javaPrimitiveType },
            ).apply { isAccessible = true }
            // 1: the shader works in display px; 2: in the stretched layer's own px (also right in
            // a screen recording's mirror, which scales the whole tree); 3: windows in display px
            // mapped by each layer itself, so children offset in the window get it right too; 4: own
            // px again, each layer's scale and offset from the window's marked corner radius.
            val v = systemProperty("debug.nothingkit.sf_genie")
            genieLocal = v == "2" || v == "3" || v == "4"
            genieDisplay = v == "3"
            genieMarked = v == "4"
            v == "1" || v == "2" || v == "3" || v == "4"
        }.onFailure { ctx.logError("Fluid window: no SF genie", it) }.getOrDefault(false)
        ctx.log("Fluid window: SF genie ${if (sfGenie) "on" else "off (stock stretch shader)"}")
        ctx.module.hook(props.getDeclaredMethod("setMatrix", android.graphics.Matrix::class.java)).intercept { chain ->
            val m = chain.getArg(0) as? android.graphics.Matrix
            if (genieActive && m != null) {
                m.getValues(values)
                val e = currentEnvelope
                if (!(abs(values[0] - 1f) < 1e-4f && values[1] == 0f && values[3] == 0f) && e.width() > 1f && e.height() > 1f) {
                    genieSurface = propsSurface.get(chain.thisObject) as? SurfaceControl
                    // The window laid out to cover the whole rect, scaled past 1 if need be
                    // (Nothing caps it at 1: a rect wider than the screen left its edges cut off
                    // by the layer's bounds), centered across and top anchored: the rect crops
                    // the rest (iOS's mask), and the shader samples through this transform.
                    val screen = screen()
                    val sc = maxOf(e.width() / screen.width(), e.height() / screen.height())
                    genieScale = sc
                    nothingScale = values[0]
                    genieMatrix.setScale(sc, sc)
                    genieTx = e.centerX() - sc * screen.width() / 2f
                    genieTy = e.top
                    genieMatrix.postTranslate(genieTx, genieTy)
                    undeformed = m
                    return@intercept try {
                        chain.proceed(arrayOf<Any?>(genieMatrix))
                    } finally {
                        undeformed = null
                    }
                }
            }
            if (genieActive && m != null && propsSurface.get(chain.thisObject) === genieSurface) {
                // Unscaled this frame (the matrix override skipped): the layer's own px follow it.
                m.getValues(values)
                genieScale = values[0]
                genieTx = values[2]
                genieTy = values[5]
            }
            if (!deforming || m == null) return@intercept chain.proceed()
            // Only the flying window's: it is scaled. Other targets in the same transaction (the
            // launcher's own leash during a launch) get a plain translation.
            m.getValues(values)
            if (abs(values[0] - 1f) < 1e-4f && abs(values[4] - 1f) < 1e-4f && values[1] == 0f && values[3] == 0f) {
                return@intercept chain.proceed()
            }
            if (!deformLogged) {
                deformLogged = true
                ctx.log("Fluid window: deforming window matrices")
            }
            deformed.set(m)
            deformed.postConcat(deform)
            undeformed = m
            try {
                chain.proceed(arrayOf<Any?>(deformed))
            } finally {
                undeformed = null
            }
        }
        if (sfGenie) {
            ctx.module.hook(props.getDeclaredMethod("setWindowCrop", Rect::class.java)).intercept { chain ->
                val crop = chain.getArg(0) as? Rect
                if (genieActive && crop != null && propsSurface.get(chain.thisObject) === genieSurface) {
                    genieCrop.set(crop)
                    // The genie shows the whole window squeezed into the rect (iOS), not its top:
                    // the layer must not be cut to Nothing's crop.
                    val sz = screen()
                    val full = Rect(0, 0, sz.width().toInt().coerceAtLeast(crop.right), sz.height().toInt().coerceAtLeast(crop.bottom))
                    chain.proceed(arrayOf<Any?>(full))
                } else {
                    chain.proceed()
                }
            }
            ctx.module.hook(props.getDeclaredMethod("setCornerRadius", Float::class.javaPrimitiveType)).intercept { chain ->
                // Display px: Nothing's radius at its scale; the layer now has ours.
                val display = (chain.getArg(0) as Float) * nothingScale
                val mine = genieActive && propsSurface.get(chain.thisObject) === genieSurface
                val result = if (mine) chain.proceed(arrayOf<Any?>(display / genieScale.coerceAtLeast(0.01f))) else chain.proceed()
                runCatching { applyGenie(chain.thisObject, display) }
                    .onFailure { ctx.logError("Fluid window: genie failed", it) }
                result
            }
        }
        if (sfGenie) runCatching { squareLaunchIcon(ctx) }.onFailure { ctx.logError("Fluid window: icon keeps the rect's shape", it) }
        runCatching { DragFollow.install(ctx) }.onFailure { ctx.logError("Fluid window: the drag shows the finger as of the frame", it) }
        runCatching { DragCatchup.install(ctx) }.onFailure { ctx.logError("Fluid window: a swipe's first frame jumps to the finger", it) }
        runCatching { LauncherKeepSurface.install(ctx) }.onFailure { ctx.logError("Fluid window: the home screen is redrawn after apps", it) }
        runCatching { WindowChannel.install(ctx) }.onFailure { ctx.logError("Fluid window: no window channel (our writes are applied directly)", it) }
        if (sfGenie) runCatching { watchFloatingIcons(ctx); iconsWatched = true }.onFailure { ctx.logError("Fluid window: folder flights keep the icon inset", it) }
        if (sfGenie && genieLocal && LauncherDirector.sink()) {
            runCatching { installSink(ctx) }.onFailure { ctx.logError("Fluid window: sink unavailable", it) }
        }

        // setMatrix is tiny: keep the runners that call it from inlining it past the hook.
        listOf(
            "com.android.launcher3.remoteanimations.SpringAnimRunner" to "onUpdate",
            "com.android.quickstep.SwipeUpAnimationLogic\$SpringAnimationRunner" to "onBuildTargetParams",
            "com.android.quickstep.NTLauncherSwipeHandlerV2\$NTSpringAnimationRunner" to "onBuildTargetParams",
            "com.android.quickstep.util.TaskViewSimulator" to "onBuildTargetParams",
        ).forEach { (cls, name) ->
            ctx.findClassOrNull(cls)?.declaredMethods?.filter { it.name == name }?.forEach { runCatching { ctx.deoptimize(it) } }
        }

        val start = anim.declaredMethods.single { it.name == "start" && it.parameterCount == 3 }
        ctx.module.hook(start).intercept { chain ->
            val self = chain.thisObject
            // Subclasses (PiP) keep their own motion.
            val flight = if (self.javaClass != anim) null else runCatching { newFlight(self) }
                .onFailure { ctx.logError("Fluid window: kept Nothing's springs", it) }.getOrNull()
            if (flight != null) flights[self] = flight else flights.remove(self)
            try {
                chain.proceed()
            } catch (t: Throwable) {
                flights.remove(self)
                throw t
            } finally {
                if (flight != null && flights.containsKey(self)) {
                    running.remove(self)
                    running.add(self)
                    post()
                }
            }
        }

        // Called by end() (and its springs, which never run here): hand the flight's rect over.
        ctx.module.hook(anim.getDeclaredMethod("onUpdate")).intercept { chain ->
            if (flights.containsKey(chain.thisObject)) {
                dispatch(chain.thisObject)
                null
            } else {
                chain.proceed()
            }
        }

        ctx.module.hook(anim.getDeclaredMethod("end")).intercept { chain ->
            runCatching { hideCutClose(chain.thisObject) }.onFailure { ctx.logError("Fluid window: hide a cut close", it) }
            try {
                chain.proceed()
            } finally {
                running.remove(chain.thisObject)
                if (sfGenie) runCatching { clearLeftovers() }
            }
        }

        // A tap on the closing app's icon: Nothing records the turnaround (fields, y8.e) and
        // retargets its springs to the app's rect; ours turn around with their velocity.
        ctx.module.hook(anim.getDeclaredMethod("reverseToOpen", RectF::class.java)).intercept { chain ->
            val self = chain.thisObject
            val before = scaleProgress.getFloat(self)
            val result = chain.proceed()
            flights[self]?.let { f ->
                runCatching {
                    // Nothing now measures progress from the app's rect: carry on from where it
                    // was instead of jumping (window alpha, radius, home fraction).
                    f.reverseProgress = before
                    f.reverseWidth = f.motion.window.width()
                    f.reverseX = f.motion.window.centerX()
                    f.reverseY = f.motion.window.centerY()
                    f.opening = true
                    f.startNanos = now()
                    val to = RectF(chain.getArg(0) as RectF)
                    val icon = targetRect.get(self) as RectF
                    val p = openParams(icon, screen())
                    f.params = p
                    // Opening now: the rows far from the icon lead.
                    f.motion.setGenie(-WindowMotion.genie(icon, screen()), to, now(), p, opening = true)
                    if (self !in running) running.add(self)
                    post()
                }.onFailure { ctx.logError("Fluid window: reverse failed", it) }
            }
            result
        }

        // The icon moved (e.g. the workspace page settling): follow it.
        ctx.module.hook(anim.getDeclaredMethod("onTargetPositionChanged")).intercept { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            flights[self]?.let { f ->
                val target = RectF(targetRect.get(self) as RectF)
                if (!f.opening && !f.slotS0.isNaN()) {
                    // A slot flight: re-aimed only if the rest slot moved (a button close reports
                    // its target every frame) ([followSlot]).
                    val rest = restSlot(target, DirectorDrive.homeViewScale() ?: 1f)
                    val old = f.restTarget
                    if (old == null || abs(old.centerX() - rest.centerX()) > 0.5f || abs(old.centerY() - rest.centerY()) > 0.5f ||
                        abs(old.width() - rest.width()) > 0.5f
                    ) {
                        f.restTarget = rest
                        f.slotRef = Float.NaN
                    }
                    (targetRect.get(self) as RectF).set(f.slotTarget)
                    return@intercept result
                }
                if (!f.opening) {
                    f.restTarget = RectF(target)
                    f.targetScale = 1f
                }
                if (self in running) f.motion.retarget(if (sfGenie && !f.opening) visibleIcon(target, f.inset) else target, now(), f.params)
            }
            result
        }

        // Nothing's launch AnimatorSet holds a 500 ms placeholder; when the set ends the launch is
        // finished and the shell puts the window on its final bounds, cutting a spring that is
        // still settling (a jump at the end). It lasts as long as the flight will.
        ctx.findClassOrNull("com.android.quickstep.NTQuickstepTransitionManager")?.declaredMethods
            ?.singleOrNull { it.name == "getOpeningWindowSpringAnim" && it.parameterCount == 5 }
            ?.let { m ->
                ctx.module.hook(m).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val set = chain.getArg(0) as android.animation.AnimatorSet
                        if (result != null && result.javaClass == anim) {
                            val ms = settleMillis(newFlight(result))
                            set.childAnimations.filterIsInstance<android.animation.ValueAnimator>()
                                .filter { it.duration == 500L }
                                .forEach { it.duration = maxOf(500L, ms + 32L) }
                        }
                    }.onFailure { ctx.logError("Fluid window: launch length unchanged", it) }
                    result
                }
            } ?: ctx.log("Fluid window: no launch placeholder to lengthen")

        // The status bar's icons take the app's colors `duration − 216` ms into a launch (AOSP's
        // 500ms launch: 284ms, as its window nears the bar; SystemUI then tints over 120ms). The
        // fluid window is under the bar by ≈240ms, so the bar kept the home screen's colors
        // over the app until the flight was over. [FluidStatusBarTintHook] lengthens the tint.
        runCatching {
            val adapter = Class.forName("android.view.RemoteAnimationAdapter").declaredConstructors
                .single { c -> c.parameterTypes.let { it.size == 3 && it[1] == Long::class.javaPrimitiveType && it[2] == Long::class.javaPrimitiveType } }
            ctx.module.hook(adapter).intercept { chain ->
                if (chain.getArg(1) == 500L && chain.getArg(2) == 284L) {
                    val args = chain.args.toTypedArray()
                    args[2] = STATUS_BAR_DELAY_MS
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            }
        }.onFailure { ctx.logError("Fluid window: status bar tint keeps the stock delay", it) }

        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val dragLength = ctx.findClass("com.android.quickstep.SwipeUpAnimationLogic")
            .getDeclaredField("mTransitionDragLength").apply { isAccessible = true }
        val toProgress = handler.declaredMethods.single { it.name == "animateToProgressInternal" && it.parameterCount == 6 }
        ctx.module.hook(toProgress).intercept { chain ->
            val home = (chain.getArg(4) as? Enum<*>)?.name == "HOME"
            release = if (home) (chain.getArg(5) as? PointF)?.let { PointF(it.x, it.y) } else null
            releaseTravel = if (home) runCatching { (chain.getArg(0) as Float) * dragLength.getFloat(chain.thisObject) }.getOrDefault(0f) else 0f
            try {
                chain.proceed()
            } finally {
                release = null
            }
        }

        // Small enough to inline the calls hooked above.
        listOf("start", "end", "cancel", "reverseToOpen", "onTargetPositionChanged").forEach { name ->
            anim.declaredMethods.filter { it.name == name }.forEach { runCatching { ctx.deoptimize(it) } }
        }
        spring.declaredMethods.filter { it.name == "animateToFinalPosition" }.forEach { runCatching { ctx.deoptimize(it) } }
        active = true
    }

    private fun installSink(ctx: HookContext) {
        val transaction = ctx.findClass("com.android.quickstep.util.SurfaceTransaction")
        val mock = ctx.findClass("com.android.quickstep.util.SurfaceTransaction\$MockProperties")
        mockCtor = mock.getDeclaredConstructor(transaction).apply { isAccessible = true }
        mockAlpha = mock.getField("alpha")
        mockRadius = mock.getField("cornerRadius")
        mockMatrix = mock.getField("matrix")
        mockCrop = mock.getField("windowCrop")
        val txField = transaction.getDeclaredField("mTransaction").apply { isAccessible = true }
        ctx.module.hook(transaction.getDeclaredMethod("forSurface", SurfaceControl::class.java)).intercept { chain ->
            val f = sinkFlight
            val leash = f?.leash
            val sc = chain.getArg(0) as? SurfaceControl
            val sm = seam
            val seamLeash = sm?.leash
            if (f == null && sc != null && seamLeash != null && sameAs(sc, seamLeash)) {
                // The interrupted launch's window under the gesture's blend ([writeSeam]).
                val m = mockCtor.newInstance(chain.thisObject)
                ourMocks[m] = true
                pending.getOrPut(chain.thisObject) { ArrayList() }
                    .add(Pending(sc, m, RectF(), FloatArray(4), 1f, null, false, null, null, seam = true))
                return@intercept m
            }
            if (f == null || leash == null || sc == null || !(sc === leash || runCatching { sameSurface.invoke(sc, leash) as Boolean }.getOrDefault(false))) {
                return@intercept chain.proceed()
            }
            val m = mockCtor.newInstance(chain.thisObject)
            ourMocks[m] = true
            val shape = genieShape.copyOf()
            val icon = LaunchIconLift.surfaceOf(dispatching?.let { flightIcon[it] })
            pending.getOrPut(chain.thisObject) { ArrayList() }.add(Pending(sc, m, RectF(currentEnvelope), shape, genieSign, icon, genieActive, dispatching, f))
            m
        }
        // The mock keeps the caller's Matrix / Rect, which Nothing reuses for its next target in
        // the same frame (a button close sets the home target's translation on the same Matrix):
        // ours keep a copy, as the real transaction copies the values.
        ctx.module.hook(mock.getDeclaredMethod("setMatrix", android.graphics.Matrix::class.java)).intercept { chain ->
            val arg = chain.getArg(0) as? android.graphics.Matrix
            if (arg != null && ourMocks.containsKey(chain.thisObject)) chain.proceed(arrayOf<Any?>(android.graphics.Matrix(arg))) else chain.proceed()
        }
        ctx.module.hook(mock.getDeclaredMethod("setWindowCrop", Rect::class.java)).intercept { chain ->
            val arg = chain.getArg(0) as? Rect
            if (arg != null && ourMocks.containsKey(chain.thisObject)) chain.proceed(arrayOf<Any?>(Rect(arg))) else chain.proceed()
        }
        ctx.module.hook(transaction.getDeclaredMethod("getTransaction")).intercept { chain ->
            val list = pending.remove(chain.thisObject)
            val t = chain.proceed() as SurfaceControl.Transaction
            if (list != null) {
                for (p in list) runCatching { if (p.seam) writeSeamFromMock(t, p) else writeSink(t, p) }.onFailure { ctx.logError("Fluid window: sink write failed", it) }
            }
            t
        }
        // Small: keep its callers from inlining it past the hook.
        listOf(
            "com.android.quickstep.util.SurfaceTransactionApplier" to "scheduleApply",
            "com.android.quickstep.util.TransformParams" to "applySurfaceParams",
        ).forEach { (cls, name) ->
            ctx.findClassOrNull(cls)?.declaredMethods?.filter { it.name == name }?.forEach { runCatching { ctx.deoptimize(it) } }
        }
        // The gesture's leash after an interrupted launch starts from the snapshot.
        runCatching {
            val helper = ctx.findClass("com.android.quickstep.utils.TransitionSmoothHelper")
            val start = helper.declaredMethods.single {
                it.name == "buildStartTransaction" && it.parameterCount == 4 && it.parameterTypes[0] == SurfaceControl.Transaction::class.java
            }
            ctx.module.hook(start).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val t = chain.getArg(0) as SurfaceControl.Transaction
                    val targets = chain.getArg(1) as Array<*>
                    seamStart(t, targets)
                }.onFailure { ctx.logError("Fluid window: seam start failed", it) }
                result
            }
        }.onFailure { ctx.logError("Fluid window: no seam start", it) }
        runCatching {
            val helper = ctx.findClass("com.android.quickstep.utils.TransitionSmoothHelper")
            val info = ctx.findClass("android.window.TransitionInfo")
            val finish = helper.getDeclaredMethod("buildFinishTransaction", info, SurfaceControl.Transaction::class.java)
            ctx.module.hook(finish).intercept { chain ->
                val result = chain.proceed()
                runCatching { seamFinish(chain.getArg(0) ?: return@runCatching, chain.getArg(1) as SurfaceControl.Transaction) }
                    .onFailure { ctx.logError("Fluid window: finish transaction not handled", it) }
                result
            }
        }.onFailure { ctx.logError("Fluid window: no finish transaction hook", it) }
        sinkOn = true
        ctx.log("Fluid window: window sink and icon layer on")
        IconLayer.install(ctx)
    }

    /**
     * The window as we draw it: covering the genie's rect (scaled about the screen to the rect's
     * width or height, centered across, top anchored), uncropped (the genie masks it), the genie
     * in the layer's own px, and Nothing's radius (display px at its scale) and alpha as it wrote
     * them into the mock (step 1: the host's values; later steps own them).
     */
    private fun writeSink(t: SurfaceControl.Transaction, p: Pending) {
        val leash = p.leash
        if (!leash.isValid) return
        val e = p.envelope
        val hostMatrix = mockMatrix.get(p.mock) as? android.graphics.Matrix
        val hostCrop = mockCrop.get(p.mock) as? Rect
        val alpha = mockAlpha.getFloat(p.mock)
        hostMatrix?.getValues(sinkValues)
        val hostScale = if (hostMatrix != null) sinkValues[0] else 1f
        val plainHost = hostMatrix == null ||
            (abs(sinkValues[0] - 1f) < 1e-4f && sinkValues[1] == 0f && sinkValues[3] == 0f)
        var radius = mockRadius.getFloat(p.mock) * hostScale
        if (alpha >= 0f) t.setAlpha(leash, alpha)
        t.setVisibility(leash, true)
        if (!p.genie || plainHost || e.width() <= 1f || e.height() <= 1f) {
            // Nothing's own frame (unscaled, or an opening's last frame): as it wrote it, plain.
            if (hostMatrix != null) txSetMatrix.invoke(t, leash, hostMatrix, FloatArray(9))
            if (hostCrop != null) txSetCrop.invoke(t, leash, hostCrop)
            setCornerRadius.invoke(t, leash, mockRadius.getFloat(p.mock))
            if (stretched.remove(leash)) clearGenie(t, leash)
            return
        }
        val screen = screen()
        // A flight that takes the window from a seam starts from what the seam showed: the
        // launch's mask stopped short of the window's bottom and had the launch's corners, and
        // the flight's rect is the whole window with the host's (its first frame showed the
        // app's bottom bar and near-square corners, then the flight's own shrink).
        seam?.let { s ->
            val sl = s.leash
            if (!s.flightOwned || sl == null || !sameAs(sl, leash)) return@let
            val q = seamQ(s)
            val l = s.last
            if (q >= 1f || l.cropH <= 0 || e.width() <= 1f) return@let
            val k = e.width() / screen.width()
            val shown = (l.mask.height() / l.cropH).coerceIn(0f, 1f)
            val full = screen.height() * k
            if (e.height() > full * shown) e.bottom = minOf(e.bottom, e.top + full * (shown + (1f - shown) * q))
            radius += (l.radius * k - radius) * (1f - q)
        }
        val sc = maxOf(e.width() / screen.width(), e.height() / screen.height()).coerceAtLeast(0.01f)
        val tx = e.centerX() - sc * screen.width() / 2f
        val ty = e.top
        sinkMatrix.setScale(sc, sc)
        sinkMatrix.postTranslate(tx, ty)
        // [LaunchHandoff] records this one (the matrix on screen): an interrupted launch's snapshot
        // is ours too ([seamSwap]).
        txSetMatrix.invoke(t, leash, sinkMatrix, FloatArray(9))
        txSetCrop.invoke(t, leash, Rect(
            0, 0,
            screen.width().toInt().coerceAtLeast(hostCrop?.right ?: 0), screen.height().toInt().coerceAtLeast(hostCrop?.bottom ?: 0),
        ))
        setCornerRadius.invoke(t, leash, radius / sc)
        val shape = genieShape.copyOf()
        val sign = genieSign
        p.shape.copyInto(genieShape)
        genieSign = p.sign
        if (seam != null) {
            val fade = seamResidual(t, leash, e, radius, genieShape, genieSign)
            if (fade < 1f && alpha >= 0f) t.setAlpha(leash, alpha * fade)
        }
        try {
            val local = RectF((e.left - tx) / sc, (e.top - ty) / sc, (e.right - tx) / sc, (e.bottom - ty) / sc)
            if (local.right < 4096f && local.bottom < 4096f) {
                putWindowGenie(t, leash, local, sc, tx, ty, radius / sc)
            }
            val clamp = ((e.width() - 2f) / e.height()).coerceIn(0f, 1f)
            val fiv = p.runner?.let { flightIcon[it] }
            p.flight?.let { f ->
                val l = f.last
                sinkMatrix.getValues(l.cover)
                l.cropW = screen.width().toInt().coerceAtLeast(hostCrop?.right ?: 0)
                l.cropH = screen.height().toInt().coerceAtLeast(hostCrop?.bottom ?: 0)
                l.mask.set(local)
                p.shape.copyInto(l.shape)
                l.sign = p.sign
                l.radius = radius / sc
                val a = if (alpha >= 0f) alpha else 1f
                val now = System.nanoTime()
                if (f.hasLast && now > l.nanos && a > l.alpha) l.fadeRate = (a - l.alpha) / ((now - l.nanos) / 1e9f)
                l.alpha = a
                l.fiv = fiv
                l.iconAlpha = if (fiv != null) 1f else 0f
                l.nanos = now
                f.hasLast = true
                if (f.opening) lastOpen = f
            }
            // The icon is opaque under the window for the whole flight, both ways: the app fades
            // over it. At Nothing's alpha (a close fades it in as the app fades out) the two
            // translucent layers showed the home screen through the card.
            val placed = if (fiv != null && IconLayer.has(fiv)) IconLayer.place(t, fiv, e, p.flight?.inset ?: iconInset, 1f) else null
            if (placed != null) {
                // In the icon layer's own px (its matrix is a uniform scale and a translation).
                val k = placed.scale
                val il = RectF((e.left - placed.left) / k, (e.top - placed.top) / k, (e.right - placed.left) / k, (e.bottom - placed.top) / k)
                putGenie(t, placed.sc, il, 1f, (radius / k).roundToInt().coerceIn(0, MAX_LOCAL_RADIUS), clamp)
            } else if (p.icon != null) {
                putGenie(t, p.icon, e, 1f, radius.roundToInt().coerceIn(0, 255), clamp)
            }
        } finally {
            shape.copyInto(genieShape)
            genieSign = sign
        }
    }

    /** A sink flight's window as last written: cover matrix, crop, genie (layer px), alpha, icon. */
    private class LastFrame {
        val cover = FloatArray(9)
        var cropW = 0
        var cropH = 0
        val mask = RectF()
        val shape = FloatArray(4)
        var sign = 1f
        var radius = 0f
        var alpha = 1f
        var fiv: android.view.View? = null
        var iconAlpha = 0f
        var nanos = 0L

        /** The window's fade-in speed (alpha per second) over its last frames. */
        var fadeRate = 0f

        fun copy() = LastFrame().also {
            cover.copyInto(it.cover); it.cropW = cropW; it.cropH = cropH; it.mask.set(mask); shape.copyInto(it.shape)
            it.sign = sign; it.radius = radius; it.alpha = alpha; it.fiv = fiv; it.iconAlpha = iconAlpha; it.nanos = nanos
            it.fadeRate = fadeRate
        }
    }

    /**
     * M5 step 6 (plan §5.1, "the seam"): a swipe up interrupting a launch. Nothing stores the
     * launch window's last transform ([seamSwap] makes it the one on screen: our cover matrix, not
     * Nothing's mapping of the genie's rect, which drew the window at the rect's size), starts the
     * gesture's leash from it (`TransitionSmoothHelper.buildStartTransaction`) and blends it into
     * the gesture's transform ([LaunchHandoff]). Over that blend ([p], the handoff's progress) the
     * window keeps the launch's genie, alpha and icon, easing into the host's plain rect: the
     * mask from the launch's rect to the host's crop, the rows to the full width, the alpha to the
     * host's, the icon (handed over by [IconLayer] instead of hidden) out.
     */
    private class Seam(val taskId: Int, val last: LastFrame) {
        var leash: SurfaceControl? = null
        var icon: Any? = null
        var p = 0f
        val startNanos = System.nanoTime()

        /** The task's own surface between the launch's leash and the gesture's ([seamFinish]). */
        @Volatile var gap: Gap? = null

        /** A flight has the window now: only the residual ([seamResidual]). */
        var flightOwned = false

        /** The gesture's own leash took the window ([seamStart]); until then [leash] is the launch's. */
        var handed = false
    }

    private var lastOpen: Flight? = null
    private var seam: Seam? = null

    private fun sameAs(a: SurfaceControl, b: SurfaceControl) =
        a === b || runCatching { sameSurface.invoke(a, b) as Boolean }.getOrDefault(false)

    /** `TransitionSmoothHelper.putData` args (taskId, matrix, crop, radius, scale): ours, if a sink launch was just on screen. */
    fun seamSwap(args: Array<Any?>) {
        try {
            seamSwapInner(args)
        } finally {
            // A held icon goes now, to the seam or landed as usual: held on, it stood where the
            // flight last placed it (full screen, opaque) until a timer let it go.
            held?.let { (v, d) ->
                held = null
                landHeld(v, d)
            }
        }
    }

    private fun seamSwapInner(args: Array<Any?>) {
        if (!sinkOn) return
        val f = lastOpen ?: return
        lastOpen = null
        // Nothing stores the snapshot at the end of every launch: a seam only for one cut short.
        if (f.ending || !f.hasLast || System.nanoTime() - f.last.nanos > SEAM_FRESH_NANOS) return
        val l = f.last.copy()
        endSeam("replaced", clearLeash = true)
        val taskId = args[0] as? Int ?: return
        // The launch's leash until a hand-over gives the gesture its own ([seamStart]). A launch
        // that took its window from a running gesture (a tap turning a close around) has none:
        // the gesture that interrupts it draws on the same leash, and with no leash the seam
        // wrote nothing (the window plain at the cover matrix: square, undeformed, off its icon).
        seam = Seam(taskId, l).also { it.leash = f.leash }
        args[1] = android.graphics.Matrix().apply { setValues(l.cover) }
        args[2] = Rect(0, 0, l.cropW, l.cropH)
        // The layer's own corners: the genie rounds the window ([writeSeam]).
        args[3] = 0f
        args[4] = l.cover[0]
        LauncherTrace.write("W seam from a launch: scale ${l.cover[0]} mask ${l.mask} alpha ${l.alpha} icon ${l.iconAlpha}")
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (seam != null && System.nanoTime() - (seam?.startNanos ?: 0L) > SEAM_MAX_NANOS) endSeam("late", clearLeash = true)
        }, SEAM_MAX_NANOS / 1_000_000L + 50L)
    }

    /** A launch icon Nothing finished while its flight still ran, and that finish ([holdForSeam]). */
    private var held: Pair<android.view.View, () -> Unit>? = null

    /**
     * Nothing finishes the launch's floating icon as a swipe starts, a frame or two before the
     * launch is cancelled and its snapshot stored ([seamSwap]): landed then, the icon layer was
     * gone before the seam could adopt it, and the app, still fading in, showed the home screen
     * through it. While [fiv]'s app is still fading in, its layer stays (placed by the flight's
     * frames) and [done] waits for [seamSwap], which hands it to the seam or lands it, or for
     * [SEAM_FRESH_NANOS] (no seam came).
     */
    fun holdForSeam(fiv: android.view.View, done: () -> Unit): Boolean {
        if (!sinkOn || landing === fiv) return false
        // Only while the app is still fading in over it: an opaque window hides the icon anyway,
        // and a launch long past its fade (its flight still settling) kept a full-screen icon
        // behind the app, showing at its corners.
        val flying = running.any { r ->
            flightIcon[r] === fiv && flights[r]?.let { it.opening && !it.ending && it.hasLast && it.last.alpha < 1f } == true
        }
        if (!flying) return false
        held?.let { (v, d) -> if (v !== fiv) { held = null; landHeld(v, d) } }
        held = fiv to done
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            val h = held
            if (h != null && h.first === fiv) {
                held = null
                landHeld(fiv, h.second)
            }
        }, SEAM_FRESH_NANOS / 1_000_000L + 50L)
        return true
    }

    /** Set while a held icon lands, so it is not held again. */
    private var landing: android.view.View? = null

    private fun landHeld(fiv: android.view.View, done: () -> Unit) {
        landing = fiv
        try {
            if (!IconLayer.land(fiv, done)) done()
        } finally {
            landing = null
        }
    }

    /** [fiv]'s launch was interrupted: its icon layer fades out under the seam instead of hiding. */
    fun seamAdopt(fiv: android.view.View): Boolean {
        val s = seam ?: return false
        // A seam a flight has since taken is an earlier launch's: the launcher recycles its
        // floating icon view, so the same view is the next launch's too, and its icon went to
        // the old seam, which was replaced a moment later (the new seam had none: the app
        // translucent over the home screen).
        if (s.icon != null || s.flightOwned || s.last.fiv !== fiv) return false
        val icon = IconLayer.orphan(fiv) ?: return false
        s.icon = icon
        // The icon only backs the app's fade-in, and frames hide it once the window is opaque:
        // with no frame to do it (a tap during the close that followed: the next launch takes
        // the window with no hand-over, or a gesture that never started) it stood where the
        // launch left it until the seam timed out. It goes when the fade's time is up, whoever
        // draws the window then.
        val l = s.last
        val left = 1f - l.alpha
        val ms = if (left <= 0f) 0L else (left / maxOf(l.fadeRate, left / SEAM_FADE_MAX_S) * 1000f).toLong()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (s.icon !== icon) return@postDelayed
            s.icon = null
            val t = SurfaceControl.Transaction()
            IconLayer.releaseOrphan(t, icon)
            // Still on the task's own surface (no gesture took it): the fade ends there too.
            s.gap?.let { if (!it.startCommitted && !it.ended && it.sc.isValid) t.setAlpha(it.sc, 1f) }
            WindowChannel.apply(t)
            LauncherTrace.write("W seam's icon goes at the fade's end")
        }, ms + 34L)
        return true
    }

    /** The handoff's blend progress (0 → 1, the release spring's). */
    fun seamProgress(p: Float) {
        seam?.p = p
    }

    /** The gesture's leash starts from the snapshot: the launch's look with it. */
    private fun seamStart(t: SurfaceControl.Transaction, targets: Array<*>) {
        val s = seam ?: return
        for (target in targets) {
            if (target == null || targetMode(target) != MODE_CLOSING) continue
            val info = remoteTarget.getField("taskInfo").get(target) ?: continue
            if (info.javaClass.getField("taskId").getInt(info) != s.taskId) continue
            val leash = targetLeash(target) ?: continue
            s.leash = leash
            s.handed = true
            // The task's own surface hands the look on in this transaction (Nothing resets the
            // rest of it here), and for good once this one is known committed ([seamFinish]).
            s.gap?.let { clearGenie(t, it.sc) }
            t.addTransactionCommittedListener({ it.run() }) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    val gap = s.gap ?: return@post
                    gap.startCommitted = true
                    LauncherTrace.write("W seam: the start transaction is committed")
                    if (gap.finishCommitted) gap.clear()
                }
            }
            writeSeam(t, leash, s.last.cover, Rect(0, 0, s.last.cropW, s.last.cropH), 1f, 0f)
            LauncherTrace.write("W seam takes the gesture's leash")
            return
        }
    }

    /**
     * Nothing's finish transaction of an interrupted launch (`TransitionSmoothHelper`) hands the
     * window from the launch's leash to the task's own surface (`Change.getLeash()`: what the
     * shell wraps in its transition leashes) at the stored snapshot, plain, and the gesture's
     * start transaction ([seamStart]) hands it on to the gesture's leash: in between (a few
     * frames) the window stood there as a square opaque rect. The task's surface takes the
     * launch's last look in that same transaction.
     *
     * That surface outlives every transition and nobody resets a stretch on it: one left there
     * masked the app for good, at rest and under every later flight's own genie (two masks: the
     * window cut short of its icon, the icon showing around the app). So it is taken off again
     * by the start transaction, by the seam's end, and (the shell applies both transactions
     * when it sees fit) once both are known committed, whichever comes last ([Gap]); the handle
     * is our own copy (the launcher releases the transition's). Every other surface this
     * transaction touches is cleared of any stretch.
     */
    private const val TRANSIT_CLOSE = 2
    private const val TRANSIT_TO_BACK = 4

    private fun seamFinish(info: Any, t: SurfaceControl.Transaction) {
        val s = seam
        val changes = info.javaClass.getMethod("getChanges").invoke(info) as? List<*> ?: return
        for (change in changes) {
            val sc = change?.javaClass?.getMethod("getLeash")?.invoke(change) as? SurfaceControl ?: continue
            if (!sc.isValid) continue
            val task = change.javaClass.getMethod("getTaskInfo").invoke(change)
            // A task going to the back: Nothing resets its alpha here but not its transform, so
            // the old app stood plain at its last flight frame (a cut close: small, mid-air) over
            // the next app until WM hid it, and flashed full screen as WM reset it. Hidden here;
            // WM shows it again when it opens (its alpha is left alone: nobody resets that).
            val mode = runCatching { change.javaClass.getMethod("getMode").invoke(change) as Int }.getOrDefault(0)
            // Only an app window one of our flights drew: the home task goes to the back under
            // every launch, and hiding it left a swipe home over the app, frozen, until WM
            // showed home again 1–2 s later.
            if (task != null && (mode == TRANSIT_CLOSE || mode == TRANSIT_TO_BACK) && flown.any { sameAs(it, sc) }) {
                t.setVisibility(sc, false)
                LauncherTrace.write("W finish hides task ${task.javaClass.getField("taskId").getInt(task)} going to the back")
            }
            val l = s?.last
            if (s == null || l == null || s.gap != null || s.handed || task == null ||
                task.javaClass.getField("taskId").getInt(task) != s.taskId || l.mask.isEmpty
            ) {
                clearGenie(t, sc)
                continue
            }
            val gap = Gap(copyOf(sc) ?: continue)
            s.gap = gap
            putWindowGenie(t, sc, RectF(l.mask), l.cover[0], l.cover[2], l.cover[5], l.radius, shape = l.shape, sign = l.sign, track = false)
            t.setAlpha(sc, l.alpha)
            t.addTransactionCommittedListener({ it.run() }) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    gap.finishCommitted = true
                    LauncherTrace.write("W seam: the finish transaction is committed")
                    if (gap.startCommitted || gap.ended) gap.clear()
                }
            }
            LauncherTrace.write("W seam on the task's surface")
        }
    }

    /**
     * The task's own surface while it carries the interrupted launch's look ([seamFinish]):
     * main thread, except [sc] itself.
     */
    private class Gap(val sc: SurfaceControl) {
        var finishCommitted = false
        var startCommitted = false
        var ended = false
        private var released = false

        /** The surface plain again, now. Its handle goes once nothing can write it any more. */
        fun clear() {
            if (released || !sc.isValid) return
            val t = SurfaceControl.Transaction()
            clearGenie(t, sc)
            // The mark with it: a task's surface has no corners of its own, and rounded ones
            // keep a layer out of the hardware composer.
            if (genieMarked) setCornerRadius.invoke(t, sc, 0f)
            t.setAlpha(sc, 1f)
            WindowChannel.apply(t)
            if (finishCommitted && ended) {
                released = true
                sc.release()
            }
        }
    }

    /** Our own handle of [sc]'s layer (the transition's is released with it). */
    private fun copyOf(sc: SurfaceControl): SurfaceControl? = runCatching {
        val p = android.os.Parcel.obtain()
        try {
            sc.writeToParcel(p, 0)
            p.setDataPosition(0)
            SurfaceControl.CREATOR.createFromParcel(p)
        } finally {
            p.recycle()
        }
    }.getOrNull()?.takeIf { it.isValid }

    private fun writeSeamFromMock(t: SurfaceControl.Transaction, p: Pending) {
        val leash = p.leash
        if (!leash.isValid) return
        val hostMatrix = mockMatrix.get(p.mock) as? android.graphics.Matrix
        val hostCrop = mockCrop.get(p.mock) as? Rect
        val alpha = mockAlpha.getFloat(p.mock)
        val radius = mockRadius.getFloat(p.mock)
        // Nothing's values as it wrote them, then ours over them.
        if (hostMatrix != null) txSetMatrix.invoke(t, leash, hostMatrix, FloatArray(9))
        if (hostCrop != null) txSetCrop.invoke(t, leash, hostCrop)
        if (radius >= 0f) setCornerRadius.invoke(t, leash, radius)
        if (alpha >= 0f) t.setAlpha(leash, alpha)
        val values = FloatArray(9)
        if (hostMatrix != null) hostMatrix.getValues(values) else android.graphics.Matrix().getValues(values)
        writeSeam(t, leash, values, hostCrop ?: Rect(0, 0, seam?.last?.cropW ?: 0, seam?.last?.cropH ?: 0),
            if (alpha >= 0f) alpha else 1f, radius.coerceAtLeast(0f))
    }

    /**
     * The seam's frame at its progress over the host's [matrix] (values), [crop], [alpha] and
     * corner [radius] (layer px): ends (genie cleared, icon gone) once the blend is done.
     */
    private fun writeSeam(t: SurfaceControl.Transaction, leash: SurfaceControl, matrix: FloatArray, crop: Rect, alpha: Float, radius: Float) {
        val s = seam ?: return
        val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val q = seamQ(s)
        if (q >= 1f || crop.isEmpty) {
            if (!main) return
            endSeam("done", clearLeash = false, t = t)
            if (stretched.remove(leash) && leash.isValid) clearGenie(t, leash)
            return
        }
        val l = s.last
        fun mix(a: Float, b: Float) = a + (b - a) * q
        t.setAlpha(leash, l.alpha + (alpha - l.alpha) * seamOpaque(s))
        val mask = RectF(mix(l.mask.left, crop.left.toFloat()), mix(l.mask.top, crop.top.toFloat()),
            mix(l.mask.right, crop.right.toFloat()), mix(l.mask.bottom, crop.bottom.toFloat()))
        val r = mix(l.radius, radius)
        val shape = FloatArray(4) { i -> mix(l.shape[i], if (i % 2 == 0) 1f else 0f) }
        if (mask.right < 4096f && mask.bottom < 4096f) {
            putWindowGenie(t, leash, mask, matrix[0], matrix[2], matrix[5], r, shape = shape, sign = l.sign, track = main)
            if (!main) android.os.Handler(android.os.Looper.getMainLooper()).post { stretched.add(leash) }
        }
        val icon = s.icon ?: return
        // The rect on screen: the host's matrix is a uniform scale and a translation.
        val k = matrix[android.graphics.Matrix.MSCALE_X]
        val tx = matrix[android.graphics.Matrix.MTRANS_X]
        val ty = matrix[android.graphics.Matrix.MTRANS_Y]
        // The window shows the genie's mask within the host's crop (a card's is shorter than the
        // window): the icon under it takes the same part, or it stood out above and beside it.
        val shown = RectF(mask)
        if (!shown.intersect(crop.left.toFloat(), crop.top.toFloat(), crop.right.toFloat(), crop.bottom.toFloat())) shown.setEmpty()
        val e = RectF(tx + shown.left * k, ty + shown.top * k, tx + shown.right * k, ty + shown.bottom * k)
        placeSeamIcon(t, icon, e, r * k, seamIconAlpha(s), shape, l.sign, main)
    }

    private fun placeSeamIcon(
        t: SurfaceControl.Transaction, icon: Any, e: RectF, radiusPx: Float, alpha: Float, shape: FloatArray, sign: Float, main: Boolean,
    ) {
        val placed = IconLayer.placeOrphan(t, icon, e, iconInset, alpha) ?: return
        val pk = placed.scale
        val il = RectF((e.left - placed.left) / pk, (e.top - placed.top) / pk, (e.right - placed.left) / pk, (e.bottom - placed.top) / pk)
        putGenie(t, placed.sc, il, 1f, (radiusPx / pk).roundToInt().coerceIn(0, MAX_LOCAL_RADIUS),
            ((e.width() - 2f) / e.height()).coerceIn(0f, 1f), shape = shape, sign = sign, track = main)
    }

    /** The seam's progress: the handoff's blend, or its spring by time once a flight has the window. */
    private fun seamQ(s: Seam): Float =
        maxOf(s.p, seamSpring.progress((System.nanoTime() - s.startNanos) / 1e9f)).coerceIn(0f, 1f)

    private val seamSpring = io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring(0f)

    /**
     * A flight took the window before the seam's blend ended (released mid-blend): what is left
     * of the seam (alpha, the rows' narrowing, the icon) keeps fading over the flight's frames.
     */
    private fun seamResidual(t: SurfaceControl.Transaction, leash: SurfaceControl, e: RectF, radiusPx: Float, shape: FloatArray, sign: Float): Float {
        val s = seam ?: return 1f
        val sl = s.leash ?: return 1f
        if (!s.flightOwned || !sameAs(sl, leash)) return 1f
        val q = seamQ(s)
        if (q >= 1f) {
            endSeam("settled under a flight", clearLeash = false, t = t)
            return 1f
        }
        val l = s.last
        for (i in 0 until 4) shape[i] += (l.shape[i] - (if (i % 2 == 0) 1f else 0f)) * (1f - q)
        s.icon?.let { placeSeamIcon(t, it, e, radiusPx, seamIconAlpha(s), shape, sign, true) }
        return l.alpha + (1f - l.alpha) * seamOpaque(s)
    }

    /** The seam ends: its icon layer goes (in [t], or applied now), and the window's genie if [clearLeash]. */
    private fun endSeam(reason: String, clearLeash: Boolean, t: SurfaceControl.Transaction? = null) {
        val s = seam ?: return
        seam = null
        val tx = t ?: SurfaceControl.Transaction()
        s.icon?.let { IconLayer.releaseOrphan(tx, it) }
        val leash = s.leash
        if (clearLeash && leash != null && leash.isValid && stretched.remove(leash)) clearGenie(tx, leash)
        if (t == null) WindowChannel.apply(tx)
        s.gap?.let {
            it.ended = true
            it.clear()
        }
        LauncherTrace.write("W seam ended ($reason) at ${"%.2f".format(s.p)} after ${(System.nanoTime() - s.startNanos) / 1_000_000}ms")
    }

    /** Whether [sc] is drawn by the seam (its genie stays until the seam ends). */
    private fun seamSurface(sc: SurfaceControl): Boolean {
        val s = seam ?: return false
        val leash = s.leash
        return (leash != null && sameAs(sc, leash)) || (s.icon != null && IconLayer.orphanSurface(s.icon) === sc)
    }

    /** The single app window [self]'s listeners move (null: none, or several, e.g. split). */
    private fun findLeash(self: Any): SurfaceControl? {
        val list = listeners.get(self) as? List<*> ?: return null
        val found = ArrayList<SurfaceControl>()
        for (l in list) {
            if (l == null) continue
            var c: Class<*>? = l.javaClass
            while (c != null && c != Any::class.java) {
                when (c.name) {
                    "com.android.launcher3.remoteanimations.SpringAnimRunner" -> {
                        val targets = c.getDeclaredField("appTargets").apply { isAccessible = true }.get(l) as? Array<*>
                        val mode = c.getDeclaredField("mode").apply { isAccessible = true }.getInt(l)
                        targets?.forEach { t -> if (t != null && targetMode(t) == mode) targetLeash(t)?.let(found::add) }
                    }
                    "com.android.quickstep.SwipeUpAnimationLogic\$SpringAnimationRunner" -> {
                        val params = c.getDeclaredField("mLocalTransformParams").apply { isAccessible = true }.get(l)
                        val set = params?.javaClass?.getMethod("getTargetSet")?.invoke(params)
                        val apps = set?.javaClass?.getField("apps")?.get(set) as? Array<*>
                        apps?.forEach { t -> if (t != null && targetMode(t) == MODE_CLOSING) targetLeash(t)?.let(found::add) }
                    }
                }
                c = c.superclass
            }
        }
        return found.singleOrNull()
    }

    private val remoteTarget by lazy { Class.forName("android.view.RemoteAnimationTarget") }
    private fun targetMode(t: Any): Int = remoteTarget.getField("mode").getInt(t)
    private fun targetLeash(t: Any): SurfaceControl? = remoteTarget.getField("leash").get(t) as? SurfaceControl
    private const val MODE_CLOSING = 1

    /**
     * The current frame's time while one is being drawn (locked by Choreographer), else now; same
     * monotonic clock as Choreographer's frame times.
     */
    private fun now(): Long = android.view.animation.AnimationUtils.currentAnimationTimeMillis() * 1_000_000L

    /** The display's frame interval (ns), 120 Hz if unknown. */
    private val frameIntervalMethod by lazy {
        runCatching { Choreographer::class.java.getMethod("getFrameIntervalNanos") }.getOrNull()
    }

    private fun frameInterval(): Long = runCatching {
        frameIntervalMethod?.invoke(Choreographer.getInstance()) as? Long
    }.getOrNull()?.takeIf { it in 4_000_000L..40_000_000L } ?: 8_333_333L

    private fun post() {
        if (posted || running.isEmpty()) return
        posted = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    /** A flight or an interrupted launch's seam has the window: it is not at rest for a new gesture ([DragCatchup]). */
    fun windowHeld(): Boolean = running.isNotEmpty() || seam != null

    private fun newFlight(self: Any): Flight {
        var from = RectF(startRect.get(self) as RectF)
        var to = RectF(targetRect.get(self) as RectF)
        val opening = to.width() * to.height() > from.width() * from.height()
        val (inset, widget) = takeKind(from, to)
        if (sfGenie) if (opening) from = visibleIcon(from, inset) else to = visibleIcon(to, inset)
        // iOS measures the icon's row, the genie and the release against the screen, not the
        // window (a released swipe has already shrunk it).
        val window = screen()
        val icon = if (opening) from else to
        val v = release
        val motion = WindowMotion()
        traceGenie = LauncherTrace.has('G')
        // A release is started between frames, and the next frame's time can predate it: its
        // first frame then drew the release rect again (a frame standing still, then the speed).
        // Start it a frame back, so the first frame moves.
        val t = if (v != null && !opening) now() - frameInterval() else now()
        val params: WindowParams
        var vx = 0.0
        var vy = 0.0
        var vw = 0.0
        when {
            opening -> params = openParams(icon, window)
            v != null -> {
                val density = Resources.getSystem().displayMetrics.density.toDouble()
                val vxS = v.x * 1000.0
                val vyS = v.y * 1000.0
                params = swipeHomeParams(icon, window, abs(vxS) / density, abs(vyS) / density)
                // The window carries on at its own speed on screen ([WindowVelocity]: the edges
                // it was drawn at while the finger dragged it), not a share of the finger's:
                // Nothing's tracking moves it at up to 0.9× the finger on a quick flick, and 30% of
                // the finger's speed stopped it dead, then sent it back to the icon.
                val tracked = DragCatchup.hostVelocity()
                if (tracked != null) LauncherTrace.log { "W release at the tracking's velocity ${tracked.joinToString { "%.2f".format(it) }} (drawn ${WindowVelocity.velocity()?.joinToString { "%.2f".format(it) }})" }
                val measured = tracked ?: WindowVelocity.velocity()
                val h = window.height().toDouble().coerceAtLeast(1.0)
                val raw: Double
                if (measured != null) {
                    val (vl, vt, vr, vb) = measured.toList()
                    vx = (vl + vr) * 500.0
                    vy = (vt + vb) * 500.0
                    raw = (vr - vl) * 1000.0
                } else {
                    // Too few frames under the finger to fit (a flick over in 20–40 ms is released
                    // before the recents animation starts, 20–110 ms after it): the rect moves
                    // the way the tracking was taking it from the full window, at the finger's pace.
                    val rate = if (releaseTravel > 1f) (-vyS / releaseTravel).coerceIn(0.0, UNDRAWN_MAX_RATE) else 0.0
                    // Sideways the tracking's rect has not moved yet at such a release (it read 0
                    // for a flick 270 px to the right): the finger's own speed, at the share the
                    // tracking gives the window once it moves (≈0.6, measured on drawn swipes).
                    vx = ((from.centerX() - window.centerX()) * rate).let { if (abs(it) < 1.0) vxS * UNDRAWN_X_SHARE else it }
                    vy = (from.centerY() - window.centerY()) * rate
                    raw = (from.width() - window.width()) * rate
                    LauncherTrace.log { "W unfitted release: travel $releaseTravel rate ${"%.1f".format(rate)} v ${vx.toInt()} ${vy.toInt()} w ${raw.toInt()}" }
                }
                // It leaves from where it is drawn: the host's start rect is the tracking's, and
                // the window may still be catching up with it ([DragCatchup]; not drawn at all,
                // it is the full window, and the first frame jumped from there to the host's rect).
                val drawn = DragCatchup.startRect(from, window)
                if (drawn !== from) {
                    LauncherTrace.log { "W release during catch-up: from ${drawn.toShortString()} not ${from.toShortString()}" }
                    from = RectF(drawn)
                }
                // No faster than the scale spring's own pace over what is left: the full push shot
                // the width well past the icon, then let it swell back.
                val cap = 2.0 * Math.PI / params.scale.response * abs(to.width() - from.width())
                vw = raw.coerceIn(-cap, cap)
            }
            else -> params = BUTTON_CLOSE
        }
        // iOS: the rows nearest the icon lead into it on a close; opening, the far rows lead out
        // and the near edge leaves the icon last.
        val g = WindowMotion.genie(icon, window)
        motion.start(from, to, vx, vy, vw, t, params, if (opening) -g else g, opening)
        return Flight(motion, params, opening, t).also {
            // A flick released before its recents animation started: our frames reach the screen
            // at once, the launcher's first one (its window, the blur and the dim with it) 20–80 ms
            // later behind the shell's sync barrier, and the window flew off over the bare, sharp
            // wallpaper meanwhile. It stays at its start until that frame is committed.
            if (v != null && !opening && DragCatchup.awaitingFirstFrame()) {
                val start = RectF(from)
                val end = RectF(to)
                it.restart = { at -> motion.start(start, end, vx, vy, vw, at, params, g, false) }
                LauncherTrace.log { "W flight waits for the gesture's first frame" }
            }
            it.inset = inset
            it.widget = widget
            LauncherTrace.log { "W kind ${if (opening) "open" else "close"} widget $widget inset ${"%.4f".format(inset)} icon ${icon.toShortString()}" }
            it.iconW = icon.width()
            // A close's landing rect is read with the views' transforms ignored
            // (`FloatingIconView.getLocationBoundsForView`, ignoreTransform = !isOpening): the
            // rest slot as it is, whatever the home screen's scale. Taken as read at the view's
            // scale, a swipe released before its recents animation started (no landing rest, the
            // home screen still at 0.88) got a slot 1 / 0.88 too large and as far off its icon.
            it.readScale = if (opening) DirectorDrive.homeViewScale() ?: 1f else 1f
            // The home screen is someone else's from here: icons still placed go back on their slot.
            if (sinkOn && opening) IconHandover.endAll("launch")
        }
    }

    /** How long [f] runs, by evaluating it ahead (8 ms steps, at most [MAX_FLIGHT_NANOS]). */
    private fun settleMillis(f: Flight): Long {
        var t = 0L
        while (t < MAX_FLIGHT_NANOS) {
            t += 8_000_000L
            f.motion.evaluate(f.startNanos + t)
            if (f.motion.isSettled()) break
        }
        return t / 1_000_000L
    }

    private fun step(now: Long) {
        setThisFrame.clear()
        for (self in running.toTypedArray()) {
            val f = flights[self]
            if (f == null) {
                running.remove(self)
                continue
            }
            try {
                f.restart?.let { restart ->
                    val waiting = DragCatchup.awaitingFirstFrame()
                    // Released: a frame back, so this frame already moves.
                    val at = if (waiting) now else now - frameInterval()
                    restart(at)
                    f.startNanos = at
                    f.slotRef = Float.NaN
                    if (!waiting) {
                        f.restart = null
                        LauncherTrace.log { "W flight leaves" }
                    }
                }
                if (!f.opening && !followSlot(self, f, now)) followIcon(self, f, now)
                if (!f.slotS0.isNaN()) slotFactor(f)
                f.motion.evaluate(now)
                val r = f.motion.rect
                val broken = r.left.isNaN() || r.top.isNaN() || r.right.isNaN() || r.bottom.isNaN()
                val settled = broken || now - f.startNanos > MAX_FLIGHT_NANOS || (f.motion.isSettled() && (!f.slotS0.isNaN() || onIcon(f)))
                if (settled) {
                    f.motion.snap()
                    f.ending = true
                }
                if (endedFlags.all { it.getBoolean(self) }) {
                    running.remove(self)
                    continue
                }
                writeState(self, f)
                dispatch(self)
                if (settled) finish(self)
            } catch (t: Throwable) {
                logError("Fluid window: frame failed, ending the flight", t)
                runCatching { finish(self) }
            }
        }
        post()
    }

    /**
     * iOS lands a closing window at its icon's slot with the icon's size as drawn: the home screen
     * is still zooming in (its own slower spring, [WallpaperZoomFollow]), so the window lands a few
     * percent small and then grows with the home screen, while its position goes to the slot the
     * icon has at rest, past it and back (measured on iOS 26: the glyph ≈11 px past its final
     * place, back over ≈190ms). Aimed at where the zooming icon is drawn, the target ran ahead of
     * the window in its own direction (icons move outward with the zoom, the window comes from the
     * middle) and took up the whole overshoot. So only the size follows the icons, [lead] ahead
     * (that spring is deterministic: a spring chasing a moving target trails it by ≈2/ω); the
     * center stays on the rest slot. `mTargetRect` follows for Nothing's progress. The flight ends
     * only once the window is on the icon as drawn now ([onIcon]), so the icon taking over is where
     * the window was.
     */
    private fun followIcon(self: Any, f: Flight, now: Long) {
        val rest = f.restTarget ?: RectF(targetRect.get(self) as RectF).also { f.restTarget = it }
        if (WallpaperZoomFollow.iconScale() == null) return
        // Only while the icons come home: when the next launch zooms them out again, a close still
        // landing chased them, never settled, and its floating icon stayed on its lifted layer
        // (sharp above the blur, unzoomed) until the next gesture. Its target stays where it was.
        // The lead fades out as the window closes in (within a quarter of the icon's width):
        // the flight ends where the icon is drawn now, which is where the launcher shows it next
        // frame. With the full lead it landed where the icon would be ≈0.1 s later, and the icon
        // taking over stood a few px off (it jumped at the hand-over).
        val lead = (f.params.position.response / Math.PI * 1e9 * leadShare(f, self)).toLong()
        val s = WallpaperZoomFollow.iconScaleAt(now + lead) ?: return
        if (abs(s - f.targetScale) < 1e-4f) return
        f.targetScale = s
        LauncherTrace.log { "flight target scale $s shown ${WallpaperZoomFollow.iconScale()}" }
        val hw = rest.width() * s / 2f
        val hh = rest.height() * s / 2f
        val sized = RectF(rest.centerX() - hw, rest.centerY() - hh, rest.centerX() + hw, rest.centerY() + hh)
        (targetRect.get(self) as RectF).set(sized)
        f.motion.retarget(if (sfGenie) visibleIcon(sized, f.inset) else sized, now, f.params)
    }

    /**
     * M5 (`w`, plan §5.1): a close heads for its icon's slot placed at `S_ref` (the home screen's
     * target scale: 1 heading home), re-aimed when that changes; its size is the slot's at the
     * scale drawn now, derived each frame ([slotFactor]) rather than a target the springs chase.
     * The real icon takes over where it lands with a counter-translation ([IconHandover]), so no
     * lead and no wait for the window to be on the icon as drawn.
     */
    private fun followSlot(self: Any, f: Flight, now: Long): Boolean {
        if (!sinkOn) return false
        val s = DirectorDrive.homeScaleNow() ?: return false
        val ref = DirectorDrive.iconScaleRef() ?: return false
        val c = screen()
        val rest = f.restTarget ?: restSlot(targetRect.get(self) as RectF, f.readScale).also { f.restTarget = it }
        if (f.slotS0.isNaN()) {
            f.slotS0 = s
            f.slotFrom = f.motion.width.toFloat()
        }
        if (f.slotRef.isNaN() || abs(ref - f.slotRef) > 1e-4f) {
            f.slotRef = ref
            val cx = c.centerX() + (rest.centerX() - c.centerX()) * ref
            val cy = c.centerY() + (rest.centerY() - c.centerY()) * ref
            val hw = rest.width() * f.slotS0 / 2f
            val hh = rest.height() * f.slotS0 / 2f
            val sized = RectF(cx - hw, cy - hh, cx + hw, cy + hh)
            (targetRect.get(self) as RectF).set(sized)
            f.slotTarget.set(sized)
            val to = if (sfGenie) visibleIcon(sized, f.inset) else sized
            f.slotIconW = to.width()
            f.motion.retarget(to, now, f.params)
            LauncherTrace.write("W slot at ref $ref (s0 ${f.slotS0}, read at ${f.readScale})")
        }
        return true
    }

    /** [measured] (an icon's rect as the launcher measured it at home screen scale [scale]) at rest. */
    private fun restSlot(measured: RectF, scale: Float): RectF {
        val c = screen()
        val k = 1f / scale.coerceAtLeast(0.01f)
        return RectF(
            c.centerX() + (measured.left - c.centerX()) * k, c.centerY() + (measured.top - c.centerY()) * k,
            c.centerX() + (measured.right - c.centerX()) * k, c.centerY() + (measured.bottom - c.centerY()) * k,
        )
    }

    /** The drawn size's share of the home screen's scale now: 1 at the start, s / s0 on the icon. */
    private fun slotFactor(f: Flight) {
        val s = DirectorDrive.homeScaleNow() ?: return
        val span = f.slotFrom - f.slotIconW
        val close = if (abs(span) < 1f) 1f else ((f.slotFrom - f.motion.width.toFloat()) / span).coerceIn(0f, 1f)
        f.motion.sizeFactor = 1.0 + (s / f.slotS0 - 1.0) * close
    }

    /**
     * Whether a closing [f]'s window is on its icon as the launcher draws it now (scaled about the
     * display center with the home screen), within [ON_ICON_PX]; true when not following.
     */
    private fun onIcon(f: Flight): Boolean {
        if (f.opening) return true
        val rest = f.restTarget ?: return true
        val s = WallpaperZoomFollow.iconScale() ?: return true
        val c = screen()
        val drawn = RectF(
            c.centerX() + (rest.left - c.centerX()) * s, c.centerY() + (rest.top - c.centerY()) * s,
            c.centerX() + (rest.right - c.centerX()) * s, c.centerY() + (rest.bottom - c.centerY()) * s,
        )
        val e = if (sfGenie) visibleIcon(drawn, f.inset) else drawn
        val w = f.motion.window
        return abs(w.left - e.left) < ON_ICON_PX && abs(w.top - e.top) < ON_ICON_PX &&
            abs(w.right - e.right) < ON_ICON_PX && abs(w.bottom - e.bottom) < ON_ICON_PX
    }

    private const val ON_ICON_PX = 0.6f

    /** [followIcon]'s lead, 1 far from the icon down to 0 on it (smoothstep). */
    private fun leadShare(f: Flight, self: Any): Double {
        val w = f.motion.window
        val e = targetRect.get(self) as RectF
        val near = (e.width() * LEAD_FADE).coerceAtLeast(1f)
        val d = kotlin.math.hypot((w.centerX() - e.centerX()).toDouble(), (w.centerY() - e.centerY()).toDouble()) +
            abs(w.width() - (if (sfGenie) visibleIcon(e, f.inset) else e).width())
        val x = (d / near).coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    /** [followIcon]'s lead fades out within this share of the icon's width. */
    private const val LEAD_FADE = 0.25f

    /** Nothing's own fields, for whoever reads them (end(), reverseToOpen). */
    private fun writeState(self: Any, f: Flight) {
        val r = f.motion.window
        centerX.setFloat(self, r.centerX())
        trackedY.setFloat(self, r.centerY())
        scaleProgress.setFloat(self, progress(self, f))
    }

    /**
     * How far from `mStartRect` to `mTargetRect` it is (0 after a turnaround): the lesser of the
     * size's and the center's share, so the window's fade into the icon (Nothing's, by this
     * progress) doesn't finish while the window is still on its way.
     */
    private fun progress(self: Any, f: Flight): Float {
        val s = startRect.get(self) as RectF
        val e = targetRect.get(self) as RectF
        val r = f.motion.window
        if (f.reverseProgress >= 0f) {
            // Back toward the app (`mStartRect`): the progress it had, shrinking with what's left.
            val ww = f.reverseWidth - s.width()
            val lw = if (abs(ww) < 1f) 0f else (r.width() - s.width()) / ww
            val cx = f.reverseX - s.centerX()
            val cy = f.reverseY - s.centerY()
            val c2 = cx * cx + cy * cy
            val lc = if (c2 < 1f) 0f else ((r.centerX() - s.centerX()) * cx + (r.centerY() - s.centerY()) * cy) / c2
            return (f.reverseProgress * maxOf(lw, lc).coerceIn(0f, 1f)).coerceIn(0f, 1f)
        }
        val dw = e.width() - s.width()
        val pw = if (abs(dw) < 1f) 1f else (f.motion.width.toFloat() - s.width()) / dw
        // Closing fades by size: by the center too, a flick that first carried the window away
        // (a swipe up to an icon above the middle) kept the app showing at the icon's size
        // (progress 0.7 there, the app ≈45% opaque, then the icon cut in).
        // Onto a widget the center counts again: a swipe's window is about a widget's size at the
        // release, so by size alone it was gone at once, far from the widget, and the widget's
        // floating copy flew the rest alone.
        if (!f.opening && !f.widget) return pw.coerceIn(0f, 1f)
        val dx = e.centerX() - s.centerX()
        val dy = e.centerY() - s.centerY()
        val d2 = dx * dx + dy * dy
        val pc = if (d2 < 1f) 1f else ((r.centerX() - s.centerX()) * dx + (r.centerY() - s.centerY()) * dy) / d2
        return minOf(pw, pc).coerceIn(0f, 1f)
    }

    private fun screen(): RectF {
        val dm = Resources.getSystem().displayMetrics
        return RectF(0f, 0f, dm.widthPixels.toFloat(), dm.heightPixels.toFloat())
    }

    /**
     * One window, one writer: an older flight still writing [leash] (a close the next launch
     * took the window from) stops drawing, and its icon goes. Both wrote it every frame before,
     * in turn: the old window's genie stood frozen where it was over the new one, and the old
     * flight's icon stayed on screen (its layer never landed).
     */
    private fun supersede(self: Any, f: Flight, leash: SurfaceControl) {
        for (r in running.toTypedArray()) {
            if (r === self) continue
            val g = flights[r] ?: continue
            val gl = g.leash ?: continue
            if (g.superseded || g.takenNanos > f.takenNanos || !sameAs(gl, leash)) continue
            g.superseded = true
            flightIcon[r]?.let { IconLayer.drop(it, "its flight was superseded") }
            LauncherTrace.write("W flight superseded: ${if (f.opening) "an open" else "a close"} writes the ${if (g.opening) "open" else "close"}'s window")
        }
    }

    /**
     * A close cut mid-air by the next launch (Nothing ends its flight as the launch takes the
     * input consumer): its window is going to the back, but it stood where the flight left it
     * (its genie cleared: a plain, half-faded rect of the old app) over the new app's opening.
     * It goes, with its icon layer and its genie, in one transaction; the finish transaction
     * keeps it hidden ([seamFinish]).
     */
    private fun hideCutClose(self: Any) {
        if (!sinkOn) return
        val f = flights[self] ?: return
        val leash = f.leash ?: return
        if (f.opening || f.ending || self !in running || !leash.isValid) return
        if (running.none { it !== self && flights[it]?.opening == true }) return
        f.superseded = true
        stretched.remove(leash)
        val fiv = flightIcon[self]
        // Its icon flies on alone, on the flight's springs: a layer of ours nobody else writes
        // (taken from the floating view, which Nothing recycles for the next launch).
        val token = if (iconFlightOn && fiv != null && f.hasLast) IconLayer.orphan(fiv) else null
        // Through the channel: behind the flight's last frame, which may still wait for the
        // launcher's next draw (applied directly, this hide reached SurfaceFlinger first and the
        // last frame put the window back, at its genie, over the next app until it was opened
        // again).
        val t = SurfaceControl.Transaction()
        t.setAlpha(leash, 0f)
        clearGenie(t, leash)
        if (token == null) fiv?.let { IconLayer.hideNow(t, it) }
        WindowChannel.apply(t)
        if (token != null && fiv != null) {
            val g = newIconFlight(self, f, fiv, token, System.nanoTime())
            iconFlights.add(g)
            if (iconFliesOn) {
                postIconFlight()
                LauncherTrace.write("W close cut by a launch: its window hidden, its icon flies on")
            } else {
                // ColorOS (`AnimationRecord.tryConnectExistingAnim`, a launch of another app):
                // the cut close ends here, its real icon shown on its slot in the frame that
                // hides the layer.
                landIconFlight(g)
                LauncherTrace.write("W close cut by a launch: its window hidden, its icon back on its slot")
            }
        } else {
            LauncherTrace.write("W close cut by a launch: its window hidden")
        }
    }

    /** Trace flag `0` off: a cut close's icon is hidden with its window. */
    private val iconFlightOn by lazy { !LauncherTrace.has('0') }

    /**
     * Trace flag `J` on: a cut close's icon flies on to its slot alone ([stepIconFlights]). Off
     * (default) it ends at the cut, as ColorOS ends a close a launch of another app interrupts.
     */
    private val iconFliesOn by lazy { LauncherTrace.has('J') }

    /**
     * The icon of a close cut by a launch, flying on to its slot alone (its window hidden). The
     * real icon is kept hidden until it is there; then the two swap in one launcher frame.
     */
    private class IconFlight(
        val f: Flight, val fiv: android.view.View, val token: Any, val original: android.view.View?,
        /** Center x, center y, side: in the home screen's own (unscaled) px, start / velocity (px/s) / target. */
        val x0: FloatArray, val v0: FloatArray, val to: FloatArray, val omega: Double,
    ) {
        val startNanos = System.nanoTime()
        var shownBack = false

        /**
         * Nothing's finish of [fiv] for this close came (right after the cut). From then on the
         * view is Nothing's again: it recycles it for the next launch, whose finish is not ours.
         */
        var finishSeen = false

        /** Component [i] at [t] s: critically damped, closed form. */
        fun at(i: Int, t: Double): Float {
            val d = (x0[i] - to[i]).toDouble()
            return (to[i] + (d + (v0[i] + omega * d) * t) * kotlin.math.exp(-omega * t)).toFloat()
        }
    }

    /** The home screen's scale as drawn now (1 at rest), about the display center. */
    private fun homeScaleDrawn(): Float = DirectorDrive.homeScaleNow() ?: WallpaperZoomFollow.iconScale() ?: 1f

    /**
     * A cut close's icon flies in the home screen's own coordinates, to its icon's rest slot, and
     * is drawn each frame through the home screen's scale as drawn then: where it lands is where
     * the real icon is drawn, whatever the home screen's zoom does meanwhile (the next launch
     * zooms it out, a close back in), so the hand-over needs no correction and nothing jumps.
     * Aimed in screen px it chased a slot whose reference scale flipped with every launch and
     * close, never settled, and landed at its timeout off the real icon.
     */
    private fun newIconFlight(self: Any, f: Flight, fiv: android.view.View, token: Any, now: Long): IconFlight {
        val original = IconLayer.orphanIcon(token)
        // Any earlier hand-over's offset off (the layer aims at the icon on its slot), its label
        // hidden until this one lands.
        original?.let { IconHandover.drop(it); IconHandover.hideLabel(it) }
        val c = screen()
        val s = homeScaleDrawn().coerceAtLeast(0.01f)
        fun home(x: Float, cx: Float) = cx + (x - cx) / s
        val e = RectF(f.motion.rect)
        f.motion.evaluate(now - VELOCITY_DT_NANOS)
        val b = RectF(f.motion.rect)
        f.motion.evaluate(now)
        val dt = VELOCITY_DT_NANOS / 1e9f
        val side = minOf(e.width(), e.height())
        val sideB = minOf(b.width(), b.height())
        val x0 = floatArrayOf(home(e.centerX(), c.centerX()), home(e.centerY(), c.centerY()), side / s)
        val v0 = floatArrayOf(
            (e.centerX() - b.centerX()) / s / dt, (e.centerY() - b.centerY()) / s / dt, (side - sideB) / s / dt,
        )
        val rest = f.restTarget ?: restSlot(RectF(targetRect.get(self) as RectF), f.readScale)
        val icon = if (sfGenie) visibleIcon(rest, f.inset) else rest
        val to = floatArrayOf(icon.centerX(), icon.centerY(), minOf(icon.width(), icon.height()))
        val omega = 2.0 * Math.PI / f.params.position.response
        return IconFlight(f, fiv, token, original, x0, v0, to, omega)
    }

    private const val VELOCITY_DT_NANOS = 8_000_000L

    private val iconFlights = ArrayList<IconFlight>()
    private var iconFramePosted = false
    private val iconFrame = Choreographer.FrameCallback { now ->
        iconFramePosted = false
        runCatching { stepIconFlights(now) }.onFailure {
            logError("Fluid window: icon flight failed", it)
            iconFlights.toList().forEach { landIconFlight(it) }
        }
    }

    private fun postIconFlight() {
        if (iconFramePosted || iconFlights.isEmpty()) return
        iconFramePosted = true
        Choreographer.getInstance().postFrameCallback(iconFrame)
    }

    private var setIconVisible: Method? = null

    private fun showOriginal(o: android.view.View?, visible: Boolean) {
        o ?: return
        val m = setIconVisible ?: return
        if (!m.declaringClass.isInstance(o)) return
        runCatching { m.invoke(o, visible) }
    }

    /**
     * Nothing finishes the cut close's floating view (showing the real icon) as it ends: while
     * that icon still flies, the real one is hidden again in the same main-thread pass.
     */
    fun iconFlightHolds(fiv: android.view.View, done: () -> Unit): Boolean {
        // Only this close's own finish: the recycled view's next launch lands its own layer (held
        // here, it stayed on screen with the open's square-topped mask, and hid this icon again).
        val g = iconFlights.firstOrNull { it.fiv === fiv && !it.shownBack && !it.finishSeen } ?: return false
        g.finishSeen = true
        done()
        showOriginal(g.original, false)
        return true
    }

    private fun stepIconFlights(now: Long) {
        val c = screen()
        val k = homeScaleDrawn()
        for (g in iconFlights.toTypedArray()) {
            val t = (now - g.startNanos).coerceAtLeast(0L) / 1e9
            val x = g.at(0, t)
            val y = g.at(1, t)
            val side = g.at(2, t)
            val settled = (0..2).all { i -> abs(g.at(i, t) - g.to[i]) < 0.5f && abs(g.at(i, t + 0.016) - g.to[i]) < 0.5f }
            val over = settled || System.nanoTime() - g.startNanos > ICON_FLIGHT_MAX_NANOS ||
                side <= 1f || g.original?.isAttachedToWindow == false
            if (over) {
                landIconFlight(g)
                continue
            }
            // Alone (no window over it) the layer shows as the icon itself: a square cut to the
            // icon's circle. Placed on the window's rect it showed the under-layer's stretched
            // plate (a tall white shape) the window had hidden.
            val cx = c.centerX() + (x - c.centerX()) * k
            val cy = c.centerY() + (y - c.centerY()) * k
            val h = side * k / 2f
            val sq = RectF(cx - h, cy - h, cx + h, cy + h)
            val tr = SurfaceControl.Transaction()
            IconLayer.placeOrphan(tr, g.token, sq, g.f.inset, 1f)?.let { placed ->
                val ks = placed.scale
                val il = RectF((sq.left - placed.left) / ks, (sq.top - placed.top) / ks, (sq.right - placed.left) / ks, (sq.bottom - placed.top) / ks)
                putGenie(tr, placed.sc, il, 1f, (h / ks).roundToInt().coerceIn(0, MAX_LOCAL_RADIUS), 1f)
            }
            WindowChannel.apply(tr)
        }
        postIconFlight()
    }

    /** [g] is on its slot: the real icon shown and the layer hidden in one launcher frame. */
    private fun landIconFlight(g: IconFlight) {
        if (!iconFlights.remove(g)) return
        g.shownBack = true
        // A launch from that icon flies now: it keeps it hidden ([dropIconFlightsTo]).
        val launching = g.original != null && running.any { r ->
            flights[r]?.let { it.opening && !it.ending } == true && flightIcon[r]?.let { IconLayer.iconOf(it) } === g.original
        }
        if (!launching) {
            // The layer is where the real icon is drawn ([newIconFlight]): shown as it is.
            showOriginal(g.original, true)
            // Its label only: the hand-over's landing is looked up by floating view, which by now
            // may be the next launch's.
            g.original?.let { runCatching { IconHandover.fadeInLabel(it) } }
        }
        val t = SurfaceControl.Transaction()
        IconLayer.releaseOrphan(t, g.token)
        val root = g.original?.takeIf { it.isAttachedToWindow }?.rootSurfaceControl
        if (!launching && HomeLayer.withContentFrame(t)) {
            // The icons drawn in the home layer: hidden with that layer's frame showing the icon
            // (with the launcher's, three frames showed neither).
            g.original?.invalidate()
        } else if (root != null) {
            root.applyTransactionOnDraw(t)
            g.original.invalidate()
        } else {
            WindowChannel.apply(t)
        }
        LauncherTrace.write("W cut close's icon landed after ${(System.nanoTime() - g.startNanos) / 1_000_000}ms")
    }

    /**
     * A launch from the icon a cut close's icon flies to: that flight ends without showing the
     * real icon (the launch hid it; shown again, it stood beside the launch's floating icon).
     */
    private fun dropIconFlightsTo(original: android.view.View) {
        for (g in iconFlights.filter { it.original === original }) {
            iconFlights.remove(g)
            g.shownBack = true
            val t = SurfaceControl.Transaction()
            IconLayer.releaseOrphan(t, g.token)
            WindowChannel.apply(t)
            LauncherTrace.write("W cut close's icon taken by a launch from it")
        }
    }

    /** A new close starts: icons still flying from cut closes land now (it may land on the same). */
    private fun landIconFlights() {
        iconFlights.toList().forEach { landIconFlight(it) }
    }

    private const val ICON_FLIGHT_MAX_NANOS = 700_000_000L

    /** Windows our flights drew lately (the finish transaction hides those going to the back). */
    private val flown = ArrayList<SurfaceControl>()

    /** [fiv] is the icon of a flight still drawing, or held for a seam: its layer stays. */
    fun iconInUse(fiv: android.view.View): Boolean =
        held?.first === fiv || running.any { flightIcon[it] === fiv && flights[it]?.superseded != true }

    /** `onUpdate()`'s job: the flight's rect and the progress field to every listener. */
    private fun dispatch(self: Any) {
        val f = flights[self] ?: return
        if (endedFlags.all { it.getBoolean(self) }) return
        if (f.superseded) return
        val list = listeners.get(self) as List<*>
        if (list.isEmpty()) return
        val rect = currentRect.get(self) as RectF
        val p = scaleProgress.getFloat(self)
        // The rect enclosing the genie: Nothing maps the window and the floating icon onto it.
        rect.set(f.motion.rect)
        HomeDim.flight(f.motion.window.width(), f.iconW, screen().width(), f.opening)
        if (sfGenie) {
            currentEnvelope.set(f.motion.rect)
            f.motion.genieShape(genieShape)
            // A close's last frame keeps it: the icon is drawn the same way to the end and its
            // layer keeps the mask until it is hidden with the launcher's frame showing the icon
            // in place (`LaunchIconLift.land`). Dropped here, the icon showed as Nothing draws it
            // (the rest rect taken for the whole icon, so ≈8% smaller) and then, its mask cleared
            // by [clearLeftovers], as a bare square for the frame before the layer hid.
            genieActive = !f.ending || !f.opening
            // The blend between the end rows that fits the mesh best ([WindowMotion.genieSign]).
            genieSign = f.motion.genieSign
            if (traceGenie) {
                val e = f.motion.rect
                val w = f.motion.window
                LauncherTrace.write(
                    "G ${if (f.opening) "open" else "close"} ${(now() - f.startNanos) / 100_000 / 10.0} rect ${e.left.toInt()} ${e.top.toInt()} ${e.right.toInt()} ${e.bottom.toInt()} " +
                        "rows ${"%.3f %.3f %.3f %.3f".format(genieShape[0], genieShape[1], genieShape[2], genieShape[3])} sign ${genieSign.toInt()} " +
                        "window ${w.left.toInt()} ${w.top.toInt()} ${w.right.toInt()} ${w.bottom.toInt()}",
                )
            }
            genieSurface = null
            genieCrop.setEmpty()
        }
        deforming = DEFORM && f.motion.deformation(deform)
        if (sinkOn) {
            if (!f.leashLooked) {
                f.leashLooked = true
                f.leash = runCatching { findLeash(self) }.onFailure { logError("Fluid window: no leash for the sink", it) }.getOrNull()
                LauncherTrace.write("W sink ${if (f.leash != null) "takes" else "skips"} ${if (f.opening) "an open" else "a close"}")
                if (f.opening) flightIcon[self]?.let { IconLayer.iconOf(it) }?.let { dropIconFlightsTo(it) }
                f.leash?.let { mine ->
                    f.takenNanos = System.nanoTime()
                    if (flown.none { it === mine }) {
                        flown.add(mine)
                        if (flown.size > 16) flown.removeAt(0)
                    }
                    supersede(self, f, mine)
                }
            }
            sinkFlight = f.takeIf { it.leash != null }
            // A flight of the window takes over from the seam (its frames write the genie; the
            // seam's remainder fades over them).
            seam?.let { s ->
                val leash = sinkFlight?.leash
                if (leash != null && !s.flightOwned) {
                    s.flightOwned = true
                    // No hand-over came first (a launch taken back by a tap during a close keeps
                    // the gesture's leash): the flight's window is the seam's.
                    if (!s.handed) s.leash = leash
                    LauncherTrace.write("W seam under a flight at ${"%.2f".format(seamQ(s))}")
                }
            }
        }
        try {
            dispatching = self
            for (l in list.toTypedArray()) listenerUpdate.invoke(l, rect, p)
        } finally {
            deforming = false
            genieActive = false
            genieSurface = null
            dispatching = null
            sinkFlight = null
        }
    }

    /**
     * After Nothing set a window's radius (last of matrix, crop, alpha, radius in every runner):
     * the genie on the flying window, or a clear on one that had it. The patched shader reads
     * `setStretchEffect(width, height, vecX, vecY, maxX, maxY, left, top, right, bottom)` as:
     * top / bottom row width (× crop width), their center offsets + 10 (so the vector is never
     * zero, which SF treats as no effect), −γ of the row blend (negative = genie), the blend's
     * side, and the crop, with the corner radius (2 px steps) and the AA width (¼ px) packed
     * above 4096 into right / bottom. All in the window's layer px.
     */
    private fun applyGenie(props: Any, radius: Float) {
        val sc = propsSurface.get(props) as? SurfaceControl ?: return
        val t = outerTransaction.get(propsOuter.get(props)) as SurfaceControl.Transaction
        val e = currentEnvelope
        val c = genieCrop
        if (genieActive && sc === genieSurface && !c.isEmpty && sc.isValid && e.width() > 1f && e.height() > 1f &&
            e.right < 4096f && e.bottom < 4096f
        ) {
            // Like iOS, the mask crops the content: the setMatrix override already scales it to
            // cover the rect (width-fit while the rect is wider than the screen's aspect), top
            // anchored and centered across, so the rows map 1:1 (k = 1) and the bottom is cut.
            if (genieLocal) {
                // In the window layer's own px: through the inverse of the matrix set above.
                val s = genieScale.coerceAtLeast(0.01f)
                val local = RectF((e.left - genieTx) / s, (e.top - genieTy) / s, (e.right - genieTx) / s, (e.bottom - genieTy) / s)
                if (local.right < 4096f && local.bottom < 4096f) {
                    putWindowGenie(t, sc, local, s, genieTx, genieTy, radius / s)
                }
            } else {
                putGenie(t, sc, e, 1f, radius.roundToInt().coerceIn(0, 255))
            }
            val r = radius.roundToInt().coerceIn(0, 255)
            val icon = LaunchIconLift.surfaceOf(dispatching?.let { flightIcon[it] })
            // The icon is drawn as a full square at the rect's top, unclipped (see the
            // FloatingIconView hook and `LaunchWindowFade`; the shader rounds the corners): rows
            // below the square repeat its last row.
            if (icon != null) putGenie(t, icon, e, 1f, r, ((e.width() - 2f) / e.height()).coerceIn(0f, 1f))
        } else if (sc !in setThisFrame && stretched.remove(sc) && sc.isValid) {
            clearGenie(t, sc)
            LaunchIconLift.surfaceOf(dispatching?.let { flightIcon[it] })
                ?.let { if (it !in setThisFrame && stretched.remove(it)) clearGenie(t, it) }
        }
    }

    /**
     * The patched shader works in display px for every layer under [sc] (it applies each layer's
     * own transform): `setStretchEffect(width, height, vecX, vecY, maxX, maxY, left, top, right,
     * bottom)` = top / bottom row width (× the rect's), their center offsets + 10 (the vector
     * must not be zero, SF's "no effect"), −k (the content's height over the rect's; −(k + 1000)
     * for the row blend leaning to the bottom), unused, the rect with the corner radius packed
     * above 4096 into right.
     */
    /**
     * A window's genie, [local] (and [radius]) in its layer's own px under the layer's display
     * transform (uniform [scale], translation [tx] / [ty]). `sf_genie` 3: sent in display px with
     * the scale in the content factor (100 + 100 × scale), and each layer under the window maps it
     * through its own transform: SurfaceFlinger hands children their parent's stretch unmapped, so
     * a child offset inside the window (Chrome's page, 162 px under the status bar) took the
     * own-px rect 162 px low and its rounded corners let the launch icon show through.
     */
    private fun putWindowGenie(
        t: SurfaceControl.Transaction, sc: SurfaceControl, local: RectF, scale: Float, tx: Float, ty: Float, radius: Float,
        shape: FloatArray = genieShape, sign: Float = genieSign, track: Boolean = true,
    ) {
        if (genieMarked) {
            // The layer needs a crop for the mark to count (every caller sets one from 0, 0: the
            // rect is taken from the crop's origin), and its own corners are the genie's anyway.
            val s = scale.coerceIn(0.011f, 3.9f)
            putGenie(t, sc, local, 100f + 100f * s, radius.roundToInt().coerceIn(0, MAX_LOCAL_RADIUS), shape = shape, sign = sign, track = track)
            setCornerRadius.invoke(t, sc, 1f / (MARK * s))
            return
        }
        if (!genieDisplay || scale <= 0.01f || scale > 3.9f) {
            putGenie(t, sc, local, 1f, radius.roundToInt().coerceIn(0, MAX_LOCAL_RADIUS), shape = shape, sign = sign, track = track)
            return
        }
        val d = RectF(local.left * scale + tx, local.top * scale + ty, local.right * scale + tx, local.bottom * scale + ty)
        if (d.right >= 4096f || d.bottom >= 4096f) return
        putGenie(t, sc, d, 100f + 100f * scale, (radius * scale).roundToInt().coerceIn(0, MAX_LOCAL_RADIUS), shape = shape, sign = sign, track = track)
    }

    private fun putGenie(
        t: SurfaceControl.Transaction, sc: SurfaceControl, e: RectF, k: Float, radius: Int, clamp: Float = -1f,
        shape: FloatArray = genieShape, sign: Float = genieSign, track: Boolean = true,
    ) {
        if (!sc.isValid) return
        val m = when {
            clamp >= 0f -> (if (sign > 0f) 2000f else 3000f) + clamp
            sign > 0f -> k
            else -> k + 1000f
        }
        setStretch.invoke(
            t, sc, shape[0], shape[2], shape[1] + 10f, shape[3] + 10f,
            -m, 1f, e.left, e.top, e.right + 4096f * radius, e.bottom,
        )
        if (!track) return
        stretched.add(sc)
        setThisFrame.add(sc)
    }

    /**
     * iOS draws the launch icon width-fit at the top of the window's shape and extends its bottom
     * row down the rest: the floating icon gets a square at the rect's top (its background no
     * longer stretched over a tall capsule, its glyph no longer centered in it), and the genie
     * shader repeats the square's last row below ([applyGenie]).
     */
    private fun squareLaunchIcon(ctx: HookContext) {
        val floating = ctx.findClass("com.android.launcher3.views.FloatingIconView")
        val f = Float::class.javaPrimitiveType
        val update = floating.getMethod(
            "update", f, RectF::class.java, f, f, f, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        ctx.module.hook(update).intercept { chain ->
            val r = chain.getArg(1) as? RectF
            val fiv = chain.thisObject as android.view.View
            dispatching?.let { if (genieActive) flightIcon[it] = fiv }
            // A sink flight's icon is a pre-rendered layer placed with the window ([IconLayer]).
            sinkFlight?.let { if (IconLayer.enabled) IconLayer.claim(fiv, !it.opening) }
            if (!iconUnderGenie(fiv) || r == null || r.width() <= 0f) return@intercept chain.proceed()
            // The icon's visible square spans the rect's width from its top; its bleed hangs
            // outside (the genie's mask cuts it).
            val inset = dispatching?.let { flights[it]?.inset } ?: iconInset
            val side = r.width() / (1f - 2f * inset)
            val left = r.centerX() - side / 2f
            val top = r.top - inset * side
            val args = chain.args.toTypedArray()
            args[1] = RectF(left, top, left + side, top + side)
            chain.proceed(args)
        }
    }

    /** The genie's rect this frame (Nothing's current rect). */
    private val currentEnvelope = RectF()

    /** The corner radius that marks a stretched layer is 1 / (MARK × its display scale) (`sf_genie.sksl`). */
    private const val MARK = 64f

    /** `sf_genie` 4: an icon layer's display scale [k] for the shader's antialiasing, as its corner radius. */
    fun markIconScale(t: SurfaceControl.Transaction, sc: SurfaceControl, k: Float) {
        if (genieMarked && k > 0f) setCornerRadius.invoke(t, sc, 1f / (MARK * k))
    }

    private fun clearGenie(t: SurfaceControl.Transaction, sc: SurfaceControl) {
        setStretch.invoke(t, sc, 1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f)
    }

    private fun systemProperty(key: String): String = Class.forName("android.os.SystemProperties")
        .getMethod("get", String::class.java).invoke(null, key) as String

    private var deformLogged = false

    /**
     * Off: an affine matrix can only make the window a parallelogram, which read as a plain
     * stretch, not iOS's genie (edge near the icon snapping to its width first).
     */
    private const val DEFORM = false

    /**
     * The interrupted launch's fade-in carries on at its own speed ([LastFrame.fadeRate], the
     * launch's alpha per second as it was cut), not with the gesture's blend: tied to the blend
     * (≈500ms), the window stayed translucent long after the launch would have been opaque, and
     * the icon under it had to stay as long. Never slower than [SEAM_FADE_MAX_S] for the rest.
     */
    private const val SEAM_FADE_MAX_S = 0.2f

    /** The window's way from the launch's alpha to the host's (1: opaque), by time. */
    private fun seamOpaque(s: Seam): Float {
        val l = s.last
        val left = 1f - l.alpha
        if (left <= 0f) return 1f
        val rate = maxOf(l.fadeRate, left / SEAM_FADE_MAX_S)
        return (rate * ((System.nanoTime() - s.startNanos) / 1e9f) / left).coerceIn(0f, 1f)
    }

    /**
     * The icon under the seam (iOS: no part of the app's fade-in is translucent over the home
     * screen): opaque while the window is not, gone in the frame the window is. The window's own
     * transparent parts (a splash screen's status bar strip) would otherwise show it after.
     */
    private fun seamIconAlpha(s: Seam) = if (seamOpaque(s) < 1f) 1f else 0f

    /** A launch's last frame older than this has no seam (it stood still or ended). */
    private const val SEAM_FRESH_NANOS = 100_000_000L

    /** A seam still on after this ends on its own (the blend never finished). */
    private const val SEAM_MAX_NANOS = 1_500_000_000L

    /** Corner radius packed above 4096 in the layer's own px: 1023 keeps right within ¼ px. */
    private const val MAX_LOCAL_RADIUS = 1023

    /** Longest a flight runs before it is snapped to its end (a stuck spring never holds the shell). */
    private const val MAX_FLIGHT_NANOS = 1_200_000_000L
    private const val STATUS_BAR_DELAY_MS = 100L

    private fun finish(self: Any) {
        running.remove(self)
        for (flag in endedFlags) flag.setBoolean(self, true)
        flights[self]?.let { f ->
            val rest = f.restTarget
            val fiv = flightIcon[self]
            if (!f.opening && !f.slotRef.isNaN() && rest != null && fiv != null) {
                val c = screen()
                IconHandover.expect(fiv, rest.centerX() - c.centerX(), rest.centerY() - c.centerY(), f.slotRef)
            }
        }
        // A launch's end releases its targets (`AnimatedSurfaces.release`, Nothing's
        // `configLaunchSpringAnim` end listener) a few ms before Shell finishes its transition. A
        // swipe in between takes over the launch with those same targets: released, its window
        // moved nothing and WM went home at the recents animation's end (the window frozen, then
        // a jump home). The release waits until no gesture can still take them.
        val opening = flights[self]?.opening == true
        if (opening) deferTargetRelease = true
        try {
            maybeOnEnd.invoke(self)
        } finally {
            deferTargetRelease = false
        }
        clearLeftovers()
    }

    private var deferTargetRelease = false
    private val releasingLate = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
    private const val TARGET_RELEASE_DELAY_MS = 1000L

    private fun hookTargetRelease(ctx: HookContext) {
        runCatching {
            val release = ctx.findClass("com.android.quickstep.AnimatedSurfaces").getDeclaredMethod("release")
            ctx.module.hook(release).intercept { chain ->
                val targets = chain.thisObject
                if (!deferTargetRelease || targets == null || releasingLate.contains(targets)) return@intercept chain.proceed()
                releasingLate.add(targets)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    runCatching { release.invoke(targets) }.onFailure { logError("Fluid window: late target release failed", it) }
                }, TARGET_RELEASE_DELAY_MS)
                LauncherTrace.write("W launch targets released late")
                null
            }
        }.onFailure { ctx.logError("Fluid window: launch target release not deferred", it) }
    }

    /**
     * No flight left but a surface still has a genie (a flight ended without a clean last frame):
     * clear it on its own, or the app would stay bent.
     */
    private fun clearLeftovers() {
        if (running.isNotEmpty() || stretched.isEmpty()) return
        // A launch cut short ends here before Nothing stores its snapshot ([seamSwap]) and the
        // gesture's leash takes the window ([seamStart]): cleared now, its window showed for a
        // frame at the cover matrix, uncropped (a large plain rect), and its icon unmasked.
        val open = lastOpen
        if (open != null && !open.ending && open.hasLast && System.nanoTime() - open.last.nanos < SEAM_FRESH_NANOS) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (lastOpen === open) lastOpen = null
                clearLeftovers()
            }, SEAM_FRESH_NANOS / 1_000_000L + 50L)
            return
        }
        val t = SurfaceControl.Transaction()
        // A lifted icon keeps its mask until its layer hides ([clearStretch]).
        // An icon layer's mask belongs to the layer: it goes when the layer is hidden or released
        // ([IconLayer]), never while it shows (a cut close's flying icon, cleared here when the
        // launch that cut it ended, showed as a bare square until its next frame).
        for (sc in stretched) if (sc.isValid && !LaunchIconLift.isLifted(sc) && !seamSurface(sc) && !IconLayer.owns(sc)) clearGenie(t, sc)
        WindowChannel.apply(t)
        // Kept in [stretched]: the last frame's transaction (with the genie at the old rect) may
        // still be waiting for the launcher's next draw and land after this one, leaving the
        // window clipped to that rect under a new gesture. The next frame that sets the surface's
        // radius clears it again, in order.
        stretched.removeAll { !it.isValid }
    }

    /** [sc]'s genie cleared in [t] (a lifted icon's layer, hidden in the same transaction). */
    fun clearStretch(t: SurfaceControl.Transaction, sc: SurfaceControl) {
        if (stretched.remove(sc) && sc.isValid) clearGenie(t, sc)
    }

    /**
     * Home-key close, critically damped. The closing responses here are iOS 26's decompiled values
     * × 0.8: iOS 27's recorded closes (docs/motion-research/19) fit them with a common factor of
     * 1.06, so the 0.8 is iOS 27's pace, not a speed-up of our own.
     */
    private val BUTTON_CLOSE = WindowParams(SpringParams(1.0, 0.269), SpringParams(1.0, 0.269), SpringParams(1.0, 0.269))

    /**
     * Genie zoom-up, critically damped, fitted to iOS 27 with the mesh (docs/motion-research/19:
     * six icon slots, edges of the mask per frame): position 0.255 s, scale 0.288 s, layout
     * 0.248 s, the icon's rows trail (`WindowMotion.M_OPEN`).
     */
    @Suppress("UNUSED_PARAMETER")
    private fun openParams(icon: RectF, window: RectF): WindowParams =
        WindowParams(SpringParams(1.0, 0.255), SpringParams(1.0, 0.288), SpringParams(1.0, 0.248))

    /** iOS's gesture-initiated icon zoom (iOS 27's pace, see [BUTTON_CLOSE]), by the icon's row and the flick's speed (dp/s). */
    private fun swipeHomeParams(icon: RectF, window: RectF, vxDp: Double, vyDp: Double): WindowParams {
        val row = if (window.height() > 0f) ((icon.centerY() - window.top) / window.height() - 0.12) / 0.78 else 0.5
        val flick = lerp(1.0, 0.7, (vyDp - 3000.0) / 2000.0)
        val sideways = lerp(1.0, 1.2, (vxDp - 1000.0) / 3000.0)
        return WindowParams(
            position = SpringParams(lerp(0.8, 0.86, row), lerp(0.36, 0.44, row) * sideways),
            scale = SpringParams(0.84, 0.44),
            layout = SpringParams(1.1, lerp(0.34, 0.30, row) * flick),
        )
    }
}
