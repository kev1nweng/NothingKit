package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Matrix
import android.graphics.Rect
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.IdentityHashMap

/**
 * How fast the app window really moves on screen while a navigation gesture drags it, for the
 * release to carry on at that speed.
 *
 * The finger's velocity is not it: the window follows the finger scaled down (its center moved
 * ≈0.37× the finger's speed in a swipe home) and shrinks as it rises, so its size grows toward the
 * icon while its center still moves away from it. During a gesture each window layer gets its
 * transform from the launcher every frame as `SurfaceControl.Transaction.setMatrix` (scale and
 * translation) followed by `setWindowCrop`; each crop call records the layer's screen rect
 * (matrix × crop), and [velocity] fits a line through the last [WINDOW_MS] of samples (least
 * squares, like `VelocityTracker`), so one late frame doesn't skew it. Only recorded between
 * [begin] (`AbsSwipeUpHandler.onGestureStarted`) and [end] (`onGestureEnded`: the finger is up, and
 * the window holds still until the release animation starts). Main thread.
 */
internal object WindowVelocity {
    /** Samples older than this before the newest are ignored. */
    private const val WINDOW_MS = 50L
    private const val SAMPLES = 8

    /** Transforms of one layer closer than this belong to the same frame. */
    private const val SAME_FRAME_NS = 2_000_000L

    /** Layers recorded per gesture at most (a handful get transforms while one drags). */
    private const val MAX_LAYERS = 16

    private class Track {
        val s = FloatArray(1)
        val tx = FloatArray(1)
        val ty = FloatArray(1)
        var hasMatrix = false
        val time = LongArray(SAMPLES)
        val left = FloatArray(SAMPLES)
        val top = FloatArray(SAMPLES)
        val right = FloatArray(SAMPLES)
        val bottom = FloatArray(SAMPLES)
        var count = 0
        var head = 0 // next write index
    }

    private val tracks = IdentityHashMap<SurfaceControl, Track>()
    private var recording = false
    private var installed = false
    private val values = FloatArray(9)

    fun install(ctx: HookContext) {
        if (installed) return
        installed = true
        val tx = SurfaceControl.Transaction::class.java
        ctx.module.hook(tx.getMethod("setMatrix", SurfaceControl::class.java, Matrix::class.java, FloatArray::class.java))
            .intercept { chain ->
                if (recording) {
                    val sc = chain.getArg(0) as? SurfaceControl
                    val m = chain.getArg(1) as? Matrix
                    if (sc != null && m != null) {
                        m.getValues(values)
                        // Rotated or skewed layers aren't app windows dragged by a gesture.
                        if (values[Matrix.MSKEW_X] == 0f && values[Matrix.MSKEW_Y] == 0f && values[Matrix.MSCALE_X] == values[Matrix.MSCALE_Y]) {
                            val t = tracks[sc] ?: (if (tracks.size < MAX_LAYERS) Track().also { tracks[sc] = it } else null)
                                ?: return@intercept chain.proceed()
                            t.s[0] = values[Matrix.MSCALE_X]
                            t.tx[0] = values[Matrix.MTRANS_X]
                            t.ty[0] = values[Matrix.MTRANS_Y]
                            t.hasMatrix = true
                        }
                    }
                }
                chain.proceed()
            }
        ctx.module.hook(tx.getMethod("setWindowCrop", SurfaceControl::class.java, Rect::class.java)).intercept { chain ->
            if (recording) {
                val t = (chain.getArg(0) as? SurfaceControl)?.let { tracks[it] }
                val crop = chain.getArg(1) as? Rect
                if (t != null && t.hasMatrix && crop != null && !crop.isEmpty) {
                    val s = t.s[0]
                    val now = System.nanoTime()
                    // Each frame sets the layer twice, the first time still with the previous
                    // frame's transform (≈0.2ms apart): a frame keeps its last sample only, or the
                    // fit reads a frame's motion over no time.
                    val prev = (t.head + SAMPLES - 1) % SAMPLES
                    val sameFrame = t.count > 0 && now - t.time[prev] < SAME_FRAME_NS
                    val i = if (sameFrame) prev else t.head
                    t.time[i] = now
                    t.left[i] = t.tx[0] + s * crop.left
                    t.top[i] = t.ty[0] + s * crop.top
                    t.right[i] = t.tx[0] + s * crop.right
                    t.bottom[i] = t.ty[0] + s * crop.bottom
                    if (!sameFrame) {
                        t.head = (i + 1) % SAMPLES
                        if (t.count < SAMPLES) t.count++
                    }
                }
            }
            chain.proceed()
        }
    }

    /** A gesture starts dragging windows. */
    fun begin() {
        tracks.clear()
        recording = true
    }

    /** The gesture was released: stop recording (what was recorded stays until [begin]). */
    fun end() {
        recording = false
    }

    /**
     * The velocity (px/ms) of the left, top, right and bottom edges of the window the gesture
     * dragged: the recorded layer updated last (with 3 frames at least), or null. Not matched by
     * position: a fast swipe's release rect is a frame or more past the last sample (and snaps to
     * the finger), ≈80px off at 15 px/ms.
     */
    fun velocity(): FloatArray? {
        var best: Track? = null
        for (t in tracks.values) {
            if (t.count < 3) continue
            if (best == null || newest(t) > newest(best)) best = t
        }
        val t = best ?: return null
        return floatArrayOf(slope(t, t.left), slope(t, t.top), slope(t, t.right), slope(t, t.bottom))
    }

    /** The dragged window's last rect as written (left, top, right, bottom, display px), if at most [maxAgeNs] old at [now]. */
    fun lastRect(now: Long, maxAgeNs: Long): FloatArray? {
        val t = tracks.values.filter { it.count > 0 }.maxByOrNull { newest(it) } ?: return null
        if (now - newest(t) > maxAgeNs) return null
        val i = (t.head + SAMPLES - 1) % SAMPLES
        return floatArrayOf(t.left[i], t.top[i], t.right[i], t.bottom[i])
    }

    /** While recording: the width of the window the gesture drags (the layer updated last), else null. */
    fun width(): Float? {
        if (!recording) return null
        var best: Track? = null
        for (t in tracks.values) {
            if (t.count < 1) continue
            if (best == null || newest(t) > newest(best)) best = t
        }
        val t = best ?: return null
        val i = (t.head + SAMPLES - 1) % SAMPLES
        return t.right[i] - t.left[i]
    }

    private fun newest(t: Track) = t.time[(t.head + SAMPLES - 1) % SAMPLES]

    /** Least-squares slope (px/ms) of [v] over the samples within [WINDOW_MS] of the newest. */
    private fun slope(t: Track, v: FloatArray): Float {
        val last = (t.head + SAMPLES - 1) % SAMPLES
        val t0 = t.time[last]
        var n = 0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (k in 0 until t.count) {
            val i = (last - k + SAMPLES) % SAMPLES
            val x = (t.time[i] - t0) / 1e6 // ms, ≤ 0
            if (x < -WINDOW_MS) break
            val y = v[i].toDouble()
            n++
            sx += x
            sy += y
            sxx += x * x
            sxy += x * y
        }
        if (n < 2) return 0f
        val den = n * sxx - sx * sx
        if (den <= 1e-9) return 0f
        return ((n * sxy - sx * sy) / den).toFloat()
    }
}
