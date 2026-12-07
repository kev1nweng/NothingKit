package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Matrix
import android.graphics.Rect
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ReleaseSpring
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.exp

/**
 * A swipe up that interrupts an app launch (Nothing's smooth transitions): the launch stops and
 * stores its window's last transform (`TransitionSmoothHelper.putData`: matrix, crop, radius), and
 * `AbsSwipeUpHandler.mOpenSmoothToRecents` blends from that snapshot to where the gesture puts the
 * window (`TaskViewSimulator.needAnimation(f)`, a lerp of the matrix and crop) with a
 * `LinearInterpolator` over half the launch's remaining time. The window, still growing at up to
 * ≈6 px/ms, stopped dead and moved at a constant speed toward the finger, then stopped again: a
 * visible jolt at both ends.
 *
 * The handoff now carries the launch's motion: the snapshot keeps moving at the launch's last
 * velocity (fitted over its last frames from the layer's `setMatrix` / `setWindowCrop`), decaying
 * like a critically damped spring, while the blend toward the gesture is the release spring from
 * rest ([ReleaseSpring], 95% there with easeOutExpo) over [LauncherAnimExpoHook.DURATION_MS].
 * The blend starts with zero slope, so the window leaves at the launch's speed and settles under
 * the finger. Matrix values per second; main thread except the layer history (locked).
 */
internal object LaunchHandoff {
    private const val SAMPLES = 6
    private const val SAME_FRAME_NS = 2_000_000L
    private const val FIT_MS = 50L

    /** A snapshot whose last frame is older than this has no launch motion to carry. */
    private const val STALE_MS = 60L

    /** The fitted launch frame must match the snapshot within this (px), or the velocity is dropped. */
    private const val MATCH_PX = 40f

    private class Hist {
        var tx = 0f
        var ty = 0f
        var s = 0f
        var hasMatrix = false
        val time = LongArray(SAMPLES)
        val v = Array(SAMPLES) { FloatArray(VALUES) }
        var count = 0
        var head = 0
    }

    /** tx, ty, scale, crop left, top, right, bottom. */
    private const val VALUES = 7

    private val history = WeakHashMap<SurfaceControl, Hist>()
    private var latest: Hist? = null
    private val lock = Any()
    private val values = FloatArray(9)

    /** A snapshot's start values and the launch's velocity (per second), by TransitionData. */
    private class Handoff(val matrix: FloatArray, val crop: Rect, val velocity: FloatArray?, val since: Long)

    private val handoffs = IdentityHashMap<Any, Handoff>()

    private var installed = false

    fun install(ctx: HookContext) {
        if (installed) return
        installed = true
        val helper = ctx.findClass("com.android.quickstep.utils.TransitionSmoothHelper")
        val dataClass = ctx.findClass("com.android.quickstep.utils.TransitionSmoothHelper\$TransitionData")
        val getMatrix = dataClass.getMethod("getMatrix")
        val getCrop = dataClass.getMethod("getWindowCrop")
        val getData = helper.getMethod("getData", Int::class.javaPrimitiveType)
        val simulator = ctx.findClass("com.android.quickstep.util.TaskViewSimulator")
        val dataField = simulator.getDeclaredField("mTransitionData").apply { isAccessible = true }
        val release = ReleaseSpring(0f)
        val totalSec = LauncherAnimExpoHook.DURATION_MS / 1000f

        recordLayers(ctx)

        ctx.module.hook(
            helper.getMethod("putData", Int::class.javaPrimitiveType, Matrix::class.java, Rect::class.java,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType),
        ).intercept { chain ->
            // A fluid window's snapshot is the window on screen, not Nothing's mapping of its rect.
            val args = chain.args.toTypedArray()
            runCatching { FluidWindowHook.seamSwap(args) }.onFailure { ctx.logError("Fluid window: seam unavailable", it) }
            val result = chain.proceed(args)
            runCatching {
                val data = getData.invoke(null, chain.getArg(0) as Int) ?: return@runCatching
                val m = FloatArray(9).also { (getMatrix.invoke(data) as Matrix).getValues(it) }
                val crop = Rect(getCrop.invoke(data) as Rect)
                val (vel, at) = launchVelocity(m, crop)
                synchronized(handoffs) { handoffs[data] = Handoff(m, crop, vel, at) }
            }.onFailure { ctx.logError("Launch handoff velocity unavailable", it) }
            result
        }

        // The blend runs on its own clock: f (linear) is time over our duration.
        ctx.module.hook(helper.getMethod("getDuration")).intercept { LauncherAnimExpoHook.DURATION_MS }

        val m = Matrix()
        ctx.module.hook(simulator.getMethod("needAnimation", Float::class.javaPrimitiveType)).intercept { chain ->
            val data = dataField.get(chain.thisObject) ?: return@intercept chain.proceed()
            val h = synchronized(handoffs) {
                handoffs.getOrPut(data) {
                    Handoff(FloatArray(9).also { (getMatrix.invoke(data) as Matrix).getValues(it) }, Rect(getCrop.invoke(data) as Rect), null, System.nanoTime())
                }
            }
            val f = (chain.getArg(0) as Float).coerceIn(0f, 1f)
            // From the snapshot's frame: the blend's first frame comes a frame or more after it.
            val sec = ((System.nanoTime() - h.since) / 1e9f).coerceIn(0f, totalSec)
            val v = h.velocity
            if (v != null) {
                // The launch's motion, decaying at the blend's rate: ∫ e^(−ωt) dt.
                val g = (1f - exp(-release.w * sec)) / release.w
                val mv = h.matrix.copyOf()
                mv[Matrix.MTRANS_X] += v[0] * g
                mv[Matrix.MTRANS_Y] += v[1] * g
                mv[Matrix.MSCALE_X] += v[2] * g
                mv[Matrix.MSCALE_Y] += v[2] * g
                m.setValues(mv)
                (getMatrix.invoke(data) as Matrix).set(m)
                (getCrop.invoke(data) as Rect).set(
                    (h.crop.left + v[3] * g).toInt(), (h.crop.top + v[4] * g).toInt(),
                    (h.crop.right + v[5] * g).toInt(), (h.crop.bottom + v[6] * g).toInt(),
                )
            }
            val p = if (f >= 1f) 1f else release.progress(sec).coerceIn(0f, 1f)
            FluidWindowHook.seamProgress(p)
            val args = chain.args.toTypedArray()
            args[0] = p
            val result = chain.proceed(args)
            if (f >= 1f) synchronized(handoffs) { handoffs.remove(data) }
            result
        }
    }

    private fun recordLayers(ctx: HookContext) {
        val tx = SurfaceControl.Transaction::class.java
        ctx.module.hook(tx.getMethod("setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java))
            .intercept { chain ->
                val sc = chain.getArg(0) as? SurfaceControl
                // A fluid window's deformation isn't motion: record the matrix before it.
                val mat = FluidWindowHook.undeformed ?: chain.getArg(1) as? Matrix
                if (sc != null && mat != null) synchronized(lock) {
                    mat.getValues(values)
                    if (values[Matrix.MSKEW_X] == 0f && values[Matrix.MSKEW_Y] == 0f && values[Matrix.MSCALE_X] == values[Matrix.MSCALE_Y]) {
                        val h = history.getOrPut(sc) { Hist() }
                        h.tx = values[Matrix.MTRANS_X]
                        h.ty = values[Matrix.MTRANS_Y]
                        h.s = values[Matrix.MSCALE_X]
                        h.hasMatrix = true
                    }
                }
                chain.proceed()
            }
        ctx.module.hook(tx.getMethod("setWindowCrop", SurfaceControl::class.java, Rect::class.java)).intercept { chain ->
            val sc = chain.getArg(0) as? SurfaceControl
            val crop = chain.getArg(1) as? Rect
            if (sc != null && crop != null && !crop.isEmpty) synchronized(lock) {
                val h = history[sc]
                if (h != null && h.hasMatrix) {
                    val now = System.nanoTime()
                    val prev = (h.head + SAMPLES - 1) % SAMPLES
                    // A frame sets each layer twice (the first time with the last frame's values).
                    val same = h.count > 0 && now - h.time[prev] < SAME_FRAME_NS
                    val i = if (same) prev else h.head
                    h.time[i] = now
                    val row = h.v[i]
                    row[0] = h.tx; row[1] = h.ty; row[2] = h.s
                    row[3] = crop.left.toFloat(); row[4] = crop.top.toFloat(); row[5] = crop.right.toFloat(); row[6] = crop.bottom.toFloat()
                    if (!same) {
                        h.head = (i + 1) % SAMPLES
                        if (h.count < SAMPLES) h.count++
                    }
                    latest = h
                }
            }
            chain.proceed()
        }
    }

    /**
     * The launch window's velocity (per second; tx, ty, scale, crop edges) when its snapshot
     * ([matrix], [crop]) was taken: the layer updated last, if its last frame is that snapshot.
     */
    private fun launchVelocity(matrix: FloatArray, crop: Rect): Pair<FloatArray?, Long> = synchronized(lock) {
        val none = null to System.nanoTime()
        val h = latest ?: return none
        if (h.count < 3) return none
        val last = (h.head + SAMPLES - 1) % SAMPLES
        if ((System.nanoTime() - h.time[last]) / 1_000_000 > STALE_MS) return none
        val row = h.v[last]
        if (abs(row[0] - matrix[Matrix.MTRANS_X]) > MATCH_PX || abs(row[1] - matrix[Matrix.MTRANS_Y]) > MATCH_PX ||
            abs(row[2] - matrix[Matrix.MSCALE_X]) > 0.05f || abs(row[4] - crop.top) > MATCH_PX / row[2].coerceAtLeast(0.1f)
        ) return none
        FloatArray(VALUES) { k -> slope(h, last, k) * 1000f } to h.time[last]
    }

    /**
     * The rate (per ms) of value [k] at the newest sample: a least-squares parabola through the
     * samples within [FIT_MS] (a line through a launch spring braking hard read its speed from the
     * middle of the window, ≈2× too fast), a line with only two.
     */
    private fun slope(h: Hist, last: Int, k: Int): Float {
        val t0 = h.time[last]
        val s = DoubleArray(5) // Σx^0..x^4
        val r = DoubleArray(3) // Σy·x^0..x^2
        var n = 0
        for (j in 0 until h.count) {
            val i = (last - j + SAMPLES) % SAMPLES
            val x = (h.time[i] - t0) / 1e6
            if (x < -FIT_MS) break
            val y = h.v[i][k].toDouble()
            var p = 1.0
            for (e in 0..4) { s[e] += p; if (e <= 2) r[e] += y * p; p *= x }
            n++
        }
        if (n < 2) return 0f
        if (n == 2) {
            val den = s[0] * s[2] - s[1] * s[1]
            return if (abs(den) < 1e-9) 0f else ((s[0] * r[1] - s[1] * r[0]) / den).toFloat()
        }
        // Normal equations for y = a + bx + cx², solved for b by Cramer's rule.
        val m = arrayOf(doubleArrayOf(s[0], s[1], s[2]), doubleArrayOf(s[1], s[2], s[3]), doubleArrayOf(s[2], s[3], s[4]))
        fun det(a: Array<DoubleArray>) = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
            a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])
        val d = det(m)
        if (abs(d) < 1e-9) return 0f
        val mb = arrayOf(doubleArrayOf(m[0][0], r[0], m[0][2]), doubleArrayOf(m[1][0], r[1], m[1][2]), doubleArrayOf(m[2][0], r[2], m[2][2]))
        return (det(mb) / d).toFloat()
    }
}
