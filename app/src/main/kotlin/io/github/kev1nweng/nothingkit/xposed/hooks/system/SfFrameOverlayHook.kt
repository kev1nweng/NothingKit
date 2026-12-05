package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.io.FileInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Debug overlay: SurfaceFlinger's recent frame rate and frame times as a scrolling graph.
 *
 * SF's page-flip counter (transaction 1013) is gone on this build, so the data is SF's TimeStats
 * (`dumpsys SurfaceFlinger --timestats -dump -maxlayers 0`, ~9 KB): `totalFrames` counts every
 * composite and the global `presentToPresent` histogram (1ms buckets up to 34ms, coarser above)
 * every interval between two presents. system_server (uid system, DUMP) asks SF's binder for that
 * dump in process every [POLL_MS] and turns the deltas into frames: their order within one poll is
 * unknown, so they are laid out shortest first, ending at the poll.
 *
 * The overlay is a `TYPE_SECURE_SYSTEM_OVERLAY` window (like the pointer-location one), drawn on
 * its own thread. Each redraw is a composite too: it redraws only when other frames came, and a
 * poll that saw no more frames than its pending redraws counts them as its own and drops them, so
 * an idle screen stays idle (the graph then stops scrolling until something draws).
 *
 * Turning the feature on needs a reboot (system_server); off and on again apply at once.
 */
object SfFrameOverlayHook : Hook {
    override val feature = Features.DEBUG_SF_FRAME_OVERLAY

    private const val POLL_MS = 100L
    private const val IDLE_POLL_MS = 1000L
    private const val WINDOW_NS = 5_000_000_000L
    private const val MAX_FRAMES = 2048
    private const val GRAPH_MAX_MS = 50f
    private const val FPS_WINDOW_NS = 500_000_000L

    /** Hidden `WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY`. */
    private const val TYPE_SECURE_SYSTEM_OVERLAY = 2015

    private lateinit var ctx: HookContext
    private val worker by lazy { Handler(HandlerThread("NothingKitSfOverlay").apply { start() }.looper) }
    private var prefs: SharedPreferences? = null
    private var booted = false

    // Worker thread state.
    private var view: GraphView? = null
    private var sf: IBinder? = null
    private var display: Display? = null
    private var power: PowerManager? = null
    private var lastTotal = -1L
    private var lastHist: LongArray? = null
    private var bucketsMs: FloatArray = FloatArray(0)
    private var ownPending = 0

    /** Ring of frames: present time (uptime ns) and interval since the previous present (ms). */
    private val frameTime = LongArray(MAX_FRAMES)
    private val frameMs = FloatArray(MAX_FRAMES)
    private var frameHead = 0
    private var frameCount = 0

    // Remote preferences hold listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == feature.key || key == feature.category.masterKey) worker.post(::applyPref)
    }

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }.getOrNull()
        prefs?.registerOnSharedPreferenceChangeListener(prefsListener)
        worker.post(bootCheck)
        ctx.log("SF frame overlay: waiting for boot")
    }

    /** Windows can be added once boot completed; system_server installs hooks long before. */
    private val bootCheck: Runnable = object : Runnable {
        override fun run() {
            val done = runCatching {
                Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                    .invoke(null, "sys.boot_completed") == "1"
            }.getOrDefault(false)
            if (!done) {
                worker.postDelayed(this, 2000)
                return
            }
            booted = true
            applyPref()
        }
    }

    private fun wanted(): Boolean {
        val p = prefs ?: return true
        return p.getBoolean(feature.category.masterKey, feature.category.masterDefault) &&
            p.getBoolean(feature.key, feature.defaultEnabled)
    }

    private fun applyPref() {
        if (!booted) return
        ctx.log("SF frame overlay: ${if (wanted()) "on" else "off"}")
        runCatching { if (wanted()) show() else hide() }
            .onFailure { ctx.logError("SF frame overlay: cannot ${if (wanted()) "show" else "hide"}", it) }
    }

    private fun show() {
        if (view != null) return
        val activityThread = Class.forName("android.app.ActivityThread")
        val thread = activityThread.getMethod("currentActivityThread").invoke(null)
        val context = activityThread.getMethod("getSystemUiContext").invoke(thread) as Context
        sf = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "SurfaceFlinger") as IBinder
        display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        power = context.getSystemService(PowerManager::class.java)
        dump("--timestats", "-enable")
        lastTotal = -1
        lastHist = null
        frameCount = 0
        ownPending = 0

        val density = context.resources.displayMetrics.density
        val v = GraphView(context, density)
        val lp = WindowManager.LayoutParams(
            (300 * density).toInt(), (132 * density).toInt(),
            TYPE_SECURE_SYSTEM_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (8 * density).toInt()
            y = (44 * density).toInt()
            title = "NothingKit SF frames"
            fitInsetsTypes = 0
            runCatching { WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(this) }
        }
        context.getSystemService(WindowManager::class.java).addView(v, lp)
        view = v
        ctx.log("SF frame overlay shown")
        worker.post(pollRunnable)
    }

    private fun hide() {
        val v = view ?: return
        view = null
        worker.removeCallbacks(pollRunnable)
        v.context.getSystemService(WindowManager::class.java).removeViewImmediate(v)
        ctx.log("SF frame overlay hidden")
    }

    /**
     * SF's dump for [args], read in process (system_server holds DUMP). Through a socket pair: SELinux
     * lets SF write to system_server's `unix_stream_socket`s but not to its pipes (`fifo_file`).
     */
    private fun dump(vararg args: String): String {
        val pipe = ParcelFileDescriptor.createSocketPair()
        try {
            pipe[1].use { sf!!.dump(it.fileDescriptor, arrayOf(*args)) }
            return FileInputStream(pipe[0].fileDescriptor).bufferedReader().readText()
        } finally {
            pipe[0].close()
        }
    }

    private val pollRunnable = Runnable { poll() }

    private fun poll() {
        val v = view ?: return
        if (power?.isInteractive == false) {
            worker.postDelayed(pollRunnable, IDLE_POLL_MS)
            return
        }
        val now = SystemClock.uptimeNanos()
        runCatching { sample(now) }.onFailure { ctx.logError("SF frame overlay: poll failed", it) }
        worker.postDelayed(pollRunnable, POLL_MS)
        if (v.dirty) {
            v.dirty = false
            ownPending++
            v.invalidate()
        }
    }

    private fun sample(now: Long) {
        val text = dump("--timestats", "-dump", "-maxlayers", "0")
        val total = Regex("""(?m)^totalFrames = (\d+)""").find(text)?.groupValues?.get(1)?.toLong() ?: return
        val histLine = text.substringAfter("presentToPresent histogram is as below:\n", "").substringBefore('\n')
        val pairs = histLine.trim().split(' ').mapNotNull {
            val (k, c) = it.split('=').takeIf { p -> p.size == 2 } ?: return@mapNotNull null
            k.removeSuffix("ms").toIntOrNull()?.let { ms -> ms to (c.toLongOrNull() ?: 0L) }
        }
        if (pairs.isEmpty()) return
        val hist = LongArray(pairs.size) { pairs[it].second }
        val prevTotal = lastTotal
        val prevHist = lastHist
        lastTotal = total
        lastHist = hist
        if (prevTotal < 0 || prevHist == null || prevHist.size != hist.size || total < prevTotal) {
            // First sample, or stats cleared (statsd pulls clear them): start over.
            bucketsMs = FloatArray(pairs.size) { i ->
                val lo = pairs[i].first.toFloat()
                val hi = pairs.getOrNull(i + 1)?.first?.toFloat() ?: (lo + 1f)
                (lo + hi) / 2f
            }
            return
        }
        val delta = (total - prevTotal).toInt()
        if (delta <= 0) return
        if (delta <= ownPending) {
            // Only our own redraws were composed.
            ownPending -= delta
            return
        }
        ownPending = 0
        // Frames by interval, shortest first, ending now.
        val intervals = ArrayList<Float>(delta)
        for (i in hist.indices) {
            val n = (hist[i] - prevHist[i]).coerceIn(0, MAX_FRAMES.toLong()).toInt()
            repeat(n) { intervals += bucketsMs[i] }
        }
        // totalFrames also counts presents the histogram skips (the first after the display turns on).
        while (intervals.size < delta) intervals.add(0, 0f)
        // Present times, newest last.
        val times = LongArray(intervals.size)
        var t = now
        for (i in intervals.indices.reversed()) {
            times[i] = t
            t -= (intervals[i] * 1_000_000).toLong()
        }
        for (i in intervals.indices) {
            frameTime[frameHead] = times[i]
            frameMs[frameHead] = intervals[i]
            frameHead = (frameHead + 1) % MAX_FRAMES
        }
        frameCount = min(MAX_FRAMES, frameCount + intervals.size)
        view?.dirty = true
    }

    private class GraphView(context: Context, private val density: Float) : View(context) {
        @Volatile var dirty = true

        private val bg = Paint().apply { color = Color.argb(210, 0, 0, 0) }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11 * density
            typeface = Typeface.MONOSPACE
        }
        private val grid = Paint().apply {
            color = Color.argb(110, 255, 255, 255)
            strokeWidth = density * 0.6f
        }
        private val bar = Paint().apply { strokeWidth = max(1f, density * 1.2f) }
        private val fpsLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(90, 200, 255)
            strokeWidth = density * 1.3f
            style = Paint.Style.STROKE
        }
        private val path = android.graphics.Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = 6 * density
            canvas.drawRoundRect(0f, 0f, w, h, 10 * density, 10 * density, bg)

            val now = SystemClock.uptimeNanos()
            val hz = display?.refreshRate ?: 60f
            val periodMs = 1000f / hz

            // Stats over the last second.
            // An interval longer than the refresh period is often just nothing to draw, not a missed
            // frame, so no jank count: frames, average and longest interval below the idle cap.
            var fps1s = 0
            var worst = 0f
            var sum = 0f
            var counted = 0
            forFrames { t, ms ->
                if (now - t <= 1_000_000_000L) {
                    fps1s++
                    if (ms < 100f) {
                        worst = max(worst, ms)
                        sum += ms
                        counted++
                    }
                }
            }
            val baseline = pad + text.textSize
            canvas.drawText(
                "%3.0fHz %3dfps avg %4.1f max %4.1fms".format(hz, fps1s, if (counted > 0) sum / counted else 0f, worst),
                pad, baseline, text,
            )

            val top = baseline + 4 * density
            val bottom = h - pad
            val left = pad
            val right = w - pad
            fun yMs(ms: Float) = bottom - (min(ms, GRAPH_MAX_MS) / GRAPH_MAX_MS) * (bottom - top)
            fun x(t: Long) = right - (now - t).toFloat() / WINDOW_NS * (right - left)

            for (ref in floatArrayOf(periodMs, 2 * periodMs, 33.3f)) canvas.drawLine(left, yMs(ref), right, yMs(ref), grid)
            canvas.drawText("%.1f".format(periodMs), left + 2 * density, yMs(periodMs) - 2 * density, text.apply { textSize = 8 * density })
            text.textSize = 11 * density

            forFrames { t, ms ->
                if (now - t > WINDOW_NS) return@forFrames
                bar.color = when {
                    ms >= 100f -> Color.argb(150, 160, 160, 160) // after idle
                    ms > periodMs * 2.5f -> Color.rgb(255, 80, 70)
                    ms > periodMs * 1.5f -> Color.rgb(255, 200, 60)
                    else -> Color.rgb(90, 220, 120)
                }
                val xx = x(t)
                canvas.drawLine(xx, bottom, xx, yMs(ms), bar)
            }

            // Frame rate over the previous FPS_WINDOW_NS, sampled every 50ms; 0..max(hz) on the full height.
            path.reset()
            val scale = max(hz, 120f)
            var first = true
            var s = now - WINDOW_NS
            while (s <= now) {
                var n = 0
                forFrames { t, _ -> if (t in (s - FPS_WINDOW_NS + 1)..s) n++ }
                val fps = n * 1e9f / FPS_WINDOW_NS
                val y = bottom - min(fps / scale, 1f) * (bottom - top)
                if (first) path.moveTo(x(s), y) else path.lineTo(x(s), y)
                first = false
                s += 50_000_000L
            }
            canvas.drawPath(path, fpsLine)
        }

        private inline fun forFrames(block: (Long, Float) -> Unit) {
            for (k in 0 until frameCount) {
                val i = (frameHead - 1 - k + MAX_FRAMES) % MAX_FRAMES
                block(frameTime[i], frameMs[i])
            }
        }
    }
}
