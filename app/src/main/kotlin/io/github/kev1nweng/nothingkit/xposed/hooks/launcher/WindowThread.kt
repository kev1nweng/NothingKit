package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.Process
import android.view.Choreographer
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.motion.WindowMotion
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max

/**
 * P1 of docs/motion-research/20-window-thread.md: the window flight evaluated on a thread of its
 * own, in shadow (it writes nothing). Trace flag `v`.
 *
 * The main thread publishes each flight's state after evaluating it ([mainFrame]): a copy of the
 * [WindowMotion] made whenever it changed course (never touched on the main thread again: the
 * thread evaluates it), the size factor it used, its frame time and rect. The thread (nice −19, its own ADPF
 * session) ticks on app vsync like the launcher's own frames, re-evaluates the main thread's
 * frame on its copy (the rects must agree: the motion is closed form) and evaluates its own frame.
 * Logged per frame, so a run shows whether the thread keeps every vsync while the main thread
 * drops frames, how late its callbacks start, how long its work takes and whether the copies
 * stay exact:
 *
 * `V m <id> <t>`: a main-thread frame of flight id at frame time t (uptime ms mod 10⁶, 0.1 ms);
 * `V s <t> late <µs> work <µs> pres <ms> n <flights> d <px> v <version>`: a thread frame, its
 * callback's delay after the frame time, its work, the expected present after the frame time,
 * the largest edge difference to the main thread's latest frame and that frame's motion version.
 */
internal object WindowThread {
    private class Shot(
        val id: Int,
        val motion: WindowMotion,
        val version: Int,
        val sizeFactor: Double,
        val t: Long,
        val rect: RectF,
    )

    private class State {
        var motion: WindowMotion? = null
        var version = -1
        var checkedT = Long.MIN_VALUE
    }

    @Volatile
    var enabled = false
        private set

    private lateinit var ctx: HookContext
    private lateinit var handler: Handler
    private val shots = ConcurrentHashMap<Int, Shot>()

    /** Main thread only: the copy last handed over per flight (every shot carries it, so none is missed). */
    private val published = HashMap<Int, WindowMotion>()

    // Thread only.
    private val states = HashMap<Int, State>()
    private var choreographer: Choreographer? = null
    private var hint: PerformanceHintManager.Session? = null
    private var hintTarget = 0L
    private var ticking = false
    private var idleFrames = 0

    @Volatile
    private var wake = false

    fun install(ctx: HookContext) {
        this.ctx = ctx
        val thread = HandlerThread("nk.window")
        thread.start()
        handler = Handler(thread.looper)
        handler.post {
            val tid = Process.myTid()
            val nice = runCatching {
                Process.setThreadPriority(PRIORITY)
                Process.getThreadPriority(tid)
            }.getOrElse { ctx.logError("Window thread: priority", it); Int.MIN_VALUE }
            choreographer = Choreographer.getInstance()
            hint = runCatching {
                val app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as android.content.Context
                app.getSystemService(PerformanceHintManager::class.java)?.createHintSession(intArrayOf(tid), DEFAULT_TARGET)
            }.onFailure { ctx.logError("Window thread: hint session", it) }.getOrNull()
            hintTarget = DEFAULT_TARGET
            LauncherTrace.write("V thread tid $tid nice $nice hint ${hint != null}")
        }
        enabled = true
    }

    /** Main thread, after a flight's [motion] was evaluated at frame time [t]. */
    fun mainFrame(id: Int, motion: WindowMotion, t: Long) {
        if (!enabled) return
        val copy = published[id]?.takeIf { it.version == motion.version } ?: motion.copy().also { published[id] = it }
        shots[id] = Shot(id, copy, motion.version, motion.sizeFactor, t, RectF(motion.rect))
        LauncherTrace.write("V m $id ${tenths(t)}")
        if (!wake) {
            wake = true
            handler.post(start)
        }
    }

    /** Main thread: flight [id] ended. */
    fun ended(id: Int) {
        if (!enabled) return
        published.remove(id)
        shots.remove(id)
    }

    private val start = Runnable {
        wake = false
        idleFrames = 0
        if (!ticking) {
            ticking = true
            choreographer?.postVsyncCallback(frame)
        }
    }

    private val frame = object : Choreographer.VsyncCallback {
        override fun onVsync(data: Choreographer.FrameData) {
            val begin = System.nanoTime()
            val ft = data.frameTimeNanos
            var worst = 0f
            var version = -1
            var n = 0
            for (shot in shots.values) {
                val st = states.getOrPut(shot.id) { State() }
                if (shot.version != st.version) {
                    st.motion = shot.motion
                    st.version = shot.version
                    st.checkedT = Long.MIN_VALUE
                }
                val m = st.motion ?: continue
                n++
                if (st.version == shot.version && shot.t != st.checkedT) {
                    st.checkedT = shot.t
                    m.sizeFactor = shot.sizeFactor
                    m.evaluate(shot.t)
                    val r = m.rect
                    val e = shot.rect
                    worst = max(worst, max(max(abs(r.left - e.left), abs(r.right - e.right)), max(abs(r.top - e.top), abs(r.bottom - e.bottom))))
                    version = shot.version
                }
                // Its own frame, with the main thread's latest size factor (P5 makes it exact).
                m.sizeFactor = shot.sizeFactor
                m.evaluate(ft)
            }
            states.keys.retainAll(shots.keys)
            val work = System.nanoTime() - begin
            hint?.let { h ->
                runCatching {
                    val target = (data.preferredFrameTimeline.deadlineNanos - ft).coerceIn(MIN_TARGET, DEFAULT_TARGET * 2)
                    if (abs(target - hintTarget) > 500_000L) {
                        hintTarget = target
                        h.updateTargetWorkDuration(target)
                    }
                    h.reportActualWorkDuration(work.coerceAtLeast(1L))
                }
            }
            val late = begin - ft
            val pres = data.preferredFrameTimeline.expectedPresentationTimeNanos - ft
            LauncherTrace.write(
                "V s ${tenths(ft)} late ${late / 1000} work ${work / 1000} pres ${"%.1f".format(pres / 1e6)} n $n d ${"%.2f".format(worst)} v $version",
            )
            idleFrames = if (n == 0) idleFrames + 1 else 0
            if (idleFrames < IDLE_FRAMES) choreographer?.postVsyncCallback(this) else ticking = false
        }
    }

    private fun tenths(nanos: Long): String {
        val ms = nanos / 100_000L % 10_000_000L
        return "${ms / 10}.${ms % 10}"
    }

    /** Nice −19, as ColorOS's `launcher.anim` (an app may go down to −20: init's RLIMIT_NICE). */
    private const val PRIORITY = -19
    private const val DEFAULT_TARGET = 8_333_333L
    private const val MIN_TARGET = 4_000_000L

    /** Frames the thread keeps ticking with no flight before it stops. */
    private const val IDLE_FRAMES = 30
}
