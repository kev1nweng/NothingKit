package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.app.Activity
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceControl
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Device experiments for the transition director (docs/launcher-director.md, appendix B), run by
 * a digit in the trace property. They disturb what is on screen and exist to settle how the
 * director's adapters must be built; nothing here runs without the property.
 *
 * `3`: the two ways to commit a surface transaction from the launcher, following its next drawn
 * frame (`applyTransactionOnDraw`) or applying at once, in runs of each and alternating: a layer's
 * position is set to a rising number each frame and SurfaceFlinger's commit order is compared with
 * the order they were sent in.
 */
internal object M0Probe {
    private lateinit var ctx: HookContext

    fun install(ctx: HookContext, flags: String) {
        this.ctx = ctx
        val launcher = ctx.findClass("com.android.launcher3.Launcher")
        if ('3' in flags) {
            var ran = false
            ctx.module.hook(launcher.getDeclaredMethod("onResume")).intercept { chain ->
                val r = chain.proceed()
                if (!ran) {
                    ran = true
                    val decor = (chain.thisObject as Activity).window.decorView
                    decor.postDelayed({ runCatching { CommitOrder(decor).start() }.onFailure { ctx.logError("TRACE m0#3", it) } }, 3000)
                }
                r
            }
        }
    }

    private class CommitOrder(private val root: View) : Choreographer.FrameCallback {
        private val vri: Any = View::class.java.getMethod("getViewRootImpl").invoke(root)!!
        private val onDraw = vri.javaClass.getMethod("applyTransactionOnDraw", SurfaceControl.Transaction::class.java)
        private val layer: SurfaceControl = SurfaceControl.Builder()
            .setName("nk-m0-commit")
            .setParent(vri.javaClass.getMethod("getSurfaceControl").invoke(vri) as SurfaceControl)
            .setBufferSize(1, 1)
            .build()

        private val sentAt = LongArray(FRAMES)
        private val committedAt = LongArray(FRAMES)
        private val order = IntArray(FRAMES)
        private var committed = 0
        private var seq = 0

        fun start() {
            LauncherTrace.write("m0#3 start")
            Choreographer.getInstance().postFrameCallback(this)
        }

        /** 0: follows the drawn frame, 1: applied at once. */
        private fun mode(i: Int) = when {
            i < RUN -> 0
            i < 2 * RUN -> 1
            else -> i and 1
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (seq >= FRAMES) {
                root.postDelayed({ report() }, 500)
                return
            }
            val i = seq++
            val t = SurfaceControl.Transaction().setPosition(layer, i.toFloat(), 0f)
            t.addTransactionCommittedListener(root.context.mainExecutor) {
                committedAt[i] = SystemClock.uptimeMillis()
                if (committed < FRAMES) order[committed++] = i
            }
            sentAt[i] = SystemClock.uptimeMillis()
            if (mode(i) == 0) {
                onDraw.invoke(vri, t)
                root.invalidate()
            } else {
                t.apply()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }

        private fun report() {
            for ((name, from, to) in listOf(Triple("onDraw", 0, RUN), Triple("apply", RUN, 2 * RUN), Triple("mixed", 2 * RUN, FRAMES))) {
                val seen = (0 until committed).map { order[it] }.filter { it in from until to }
                var inversions = 0
                var high = -1
                for (s in seen) if (s < high) inversions++ else high = s
                val lag = (from until to).filter { committedAt[it] > 0 }.map { committedAt[it] - sentAt[it] }
                val byMode = (from until to).filter { committedAt[it] > 0 }.groupBy { mode(it) }
                    .map { (m, l) -> "mode$m avg ${l.map { committedAt[it] - sentAt[it] }.average().toInt()}ms" }
                LauncherTrace.write(
                    "m0#3 $name: sent ${to - from} committed ${seen.size} out-of-order $inversions " +
                        "lag avg ${lag.average().toInt()}ms max ${lag.maxOrNull()}ms $byMode",
                )
            }
            SurfaceControl.Transaction().reparent(layer, null).apply()
            layer.release()
        }
    }

    private const val RUN = 90
    private const val FRAMES = 360
}
