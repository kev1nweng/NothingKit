package io.github.kev1nweng.nothingkit.debug

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.opengl.GLUtils
import kotlin.math.ceil

/**
 * GPU time per pass from GPU timestamp queries (`GL_EXT_disjoint_timer_query`, TIME_ELAPSED) in
 * its own GLES 3 context: no sync, present or scheduling noise in the numbers. The AGSL shaders of
 * [RackDefocusShaders] are ported one to one (`child.eval(p)` → `texture(child, p / size)`), each
 * pass renders into its own RGBA8 target and reads the previous pass's output, as a real frame
 * does. The source rotates through [SOURCES] copies so the full-resolution input is not left in
 * the system cache between iterations. The pipelines run [WARMUP] times (GPU clocks ramp up),
 * then [ITERATIONS] times; each pass reports its median. Run off the main thread.
 */
internal object BlurBench {
    private const val SOURCES = 3
    private const val WARMUP = 40
    private const val ITERATIONS = 40
    private const val TIME_ELAPSED = 0x88BF
    private const val GPU_DISJOINT = 0x8FBB

    fun run(src: Bitmap, boost: Float): String {
        val egl = Egl()
        try {
            val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
            check("GL_EXT_disjoint_timer_query" in ext) { "no GL_EXT_disjoint_timer_query" }
            val renderer = GLES30.glGetString(GLES30.GL_RENDERER)
            val sources = List(SOURCES) { Target.fromBitmap(src) }
            return buildString {
                appendLine("$renderer，${src.width}×${src.height}，GPU 计时中位数")
                for (radius in listOf(40f, 90f)) {
                    appendLine("R=${radius.toInt()}  圆盘 " + disc(sources, radius, boost))
                    appendLine("      Dual Kawase " + kawase(sources, if (radius > 60f) 4 else 3))
                }
                appendLine("R=40 通用 fp32 " + disc(sources, 40f, boost, half = false))
                appendLine("R=40 通用 fp16 " + disc(sources, 40f, boost))
                appendLine("R=40 精确 fp16 " + disc(sources, 40f, boost, exact = true))
                appendLine("R=40 色差 0.1 通用 fp32 " + disc(sources, 40f, boost, 0.1f, half = false))
                appendLine("R=40 色差 0.1 精确 fp16 " + disc(sources, 40f, boost, 0.1f, exact = true))
            }.trimEnd().also { sources.forEach { it.release() } }
        } finally {
            egl.release()
        }
    }

    /** Runs [pipeline] (which calls [Timer.pass] per pass) and returns each pass's median ms. */
    private fun measure(pipeline: (Timer, Int) -> Unit): List<Pair<String, Float>> {
        val warm = Timer(record = false)
        repeat(WARMUP) { pipeline(warm, it) }
        GLES30.glFinish()
        val timer = Timer(record = true)
        repeat(ITERATIONS) { pipeline(timer, it) }
        GLES30.glFinish()
        return timer.medians()
    }

    private fun format(passes: List<Pair<String, Float>>, label: String): String {
        val total = passes.sumOf { it.second.toDouble() }.toFloat()
        return "%.3f ms（%s：%s）".format(total, label, passes.joinToString(" + ") { "%s %.3f".format(it.first, it.second) })
    }

    private fun disc(sources: List<Target>, radius: Float, boost: Float, ca: Float = 0f, exact: Boolean = false, half: Boolean = true): String {
        val w = sources[0].w
        val h = sources[0].h
        val key = RackDefocusShaders.discKey(radius, ca, exact)
        val f = key.f
        val layout = RackDefocusShaders.discLayout(key)
        val weights = RackDefocusShaders.discWeights(layout, radius / f, ca)
        val gw = ceil(w / f.toFloat()).toInt()
        val gh = ceil(h / f.toFloat()).toInt()
        // Pyramid levels 1/2 … 1/f, then the quad average at 1/f.
        val levels = mutableListOf<Target>()
        run {
            var lw = w
            var lh = h
            var l = 1
            while (l < f) {
                lw = (lw + 1) / 2
                lh = (lh + 1) / 2
                levels += Target(lw, lh)
                l *= 2
            }
        }
        val quad = Target(gw, gh)
        val block = Target(gw, gh)
        val gather = Target(gw, gh)
        val out = Target(w, h)
        val pyramid = Program(GlslShaders.PYRAMID)
        val disc = Program(GlslShaders.discFixed(layout, half))
        val up = Program(GlslShaders.UPSAMPLE)
        try {
            val passes = measure { t, i ->
                var input = sources[i % SOURCES]
                levels.forEachIndexed { k, target ->
                    t.pass("下${k + 1}") {
                        pyramid.draw(target, "child" to input) { u1("boost", boost); u1("scale", 2f); u1("bias", -0.5f); u1("stride", 1f) }
                    }
                    input = target
                }
                t.pass("块平均") {
                    pyramid.draw(quad, "child" to input) { u1("boost", boost); u1("scale", 1f); u1("bias", 0f); u1("stride", 1f) }
                }
                t.pass("4×4 块") {
                    pyramid.draw(block, "child" to quad) { u1("boost", boost); u1("scale", 1f); u1("bias", 0f); u1("stride", 2f) }
                }
                t.pass("取样") {
                    disc.draw(gather, "child" to quad, "block" to block) {
                        u1("boost", boost)
                        GLES30.glUniform3fv(loc("w"), layout.taps, weights, 0)
                    }
                }
                t.pass("放大") {
                    up.draw(out, "src" to gather) { u1("scale", f.toFloat()); u1("shift", 0.5f) }
                }
            }
            return format(passes, "1/$f，${layout.taps} 次取样（${layout.blocks.size / 2} 块）")
        } finally {
            (levels + listOf(quad, block, gather, out)).forEach { it.release() }
            listOf(pyramid, disc, up).forEach { it.release() }
        }
    }

    /** Classic Dual Kawase, [levels] downsamples and as many upsamples back to full resolution. */
    private fun kawase(sources: List<Target>, levels: Int): String {
        val w = sources[0].w
        val h = sources[0].h
        val chain = (1..levels).map { k -> Target(ceil(w / (1 shl k).toFloat()).toInt(), ceil(h / (1 shl k).toFloat()).toInt()) }
        val ups = (levels - 1 downTo 0).map { k -> Target(ceil(w / (1 shl k).toFloat()).toInt(), ceil(h / (1 shl k).toFloat()).toInt()) }
        val down = Program(GlslShaders.KAWASE_DOWN)
        val up = Program(GlslShaders.KAWASE_UP)
        try {
            val passes = measure { t, i ->
                var input = sources[i % SOURCES]
                chain.forEachIndexed { k, target ->
                    t.pass("下${k + 1}") { down.draw(target, "child" to input) { u1("offset", 1f) } }
                    input = target
                }
                ups.forEachIndexed { k, target ->
                    t.pass("上${levels - 1 - k}") { up.draw(target, "child" to input) { u1("offset", 1f) } }
                    input = target
                }
            }
            return format(passes, "$levels 级")
        } finally {
            (chain + ups).forEach { it.release() }
            listOf(down, up).forEach { it.release() }
        }
    }

    /** Wraps passes in TIME_ELAPSED queries; results are read after the run. */
    private class Timer(private val record: Boolean) {
        private val queries = LinkedHashMap<String, MutableList<Int>>()

        fun pass(name: String, body: () -> Unit) {
            if (!record) return body()
            val id = IntArray(1).also { GLES30.glGenQueries(1, it, 0) }[0]
            GLES30.glBeginQuery(TIME_ELAPSED, id)
            body()
            GLES30.glEndQuery(TIME_ELAPSED)
            queries.getOrPut(name) { mutableListOf() } += id
        }

        fun medians(): List<Pair<String, Float>> {
            val disjoint = IntArray(1).also { GLES30.glGetIntegerv(GPU_DISJOINT, it, 0) }[0]
            check(disjoint == 0) { "GPU timer disjoint (clock change), rerun" }
            return queries.map { (name, ids) ->
                val ns = ids.map { id ->
                    val r = IntArray(1)
                    GLES30.glGetQueryObjectuiv(id, GLES30.GL_QUERY_RESULT, r, 0)
                    r[0].toLong() and 0xFFFFFFFFL
                }.sorted()
                GLES30.glDeleteQueries(ids.size, ids.toIntArray(), 0)
                name to ns[ns.size / 2] / 1e6f
            }
        }
    }

    /** An RGBA8 texture with its framebuffer. */
    private class Target(val w: Int, val h: Int, init: Boolean = true) {
        val tex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]

        init {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            if (init) GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, w, h)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        fun attach() {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        }

        fun release() {
            GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        }

        companion object {
            fun fromBitmap(bmp: Bitmap) = Target(bmp.width, bmp.height, init = false).also {
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            }
        }
    }

    /** A full-screen-triangle program over one fragment shader. */
    private class Program(fragment: String) {
        private val id: Int = GLES30.glCreateProgram()

        init {
            fun compile(type: Int, src: String) = GLES30.glCreateShader(type).also { s ->
                GLES30.glShaderSource(s, src)
                GLES30.glCompileShader(s)
                val ok = IntArray(1).also { GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, it, 0) }[0]
                check(ok != 0) { GLES30.glGetShaderInfoLog(s) }
            }
            GLES30.glAttachShader(id, compile(GLES30.GL_VERTEX_SHADER, GlslShaders.VERTEX))
            GLES30.glAttachShader(id, compile(GLES30.GL_FRAGMENT_SHADER, fragment))
            GLES30.glLinkProgram(id)
            val ok = IntArray(1).also { GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, it, 0) }[0]
            check(ok != 0) { GLES30.glGetProgramInfoLog(id) }
        }

        fun loc(name: String) = GLES30.glGetUniformLocation(id, name)
        fun u1(name: String, v: Float) = GLES30.glUniform1f(loc(name), v)
        fun ui(name: String, v: Int) = GLES30.glUniform1i(loc(name), v)
        fun u2(name: String, x: Float, y: Float) = GLES30.glUniform2f(loc(name), x, y)

        /** Draws into [target] with [inputs] bound as samplers (each size as `<name>Size`). */
        fun draw(target: Target, vararg inputs: Pair<String, Target>, uniforms: Program.() -> Unit) {
            target.attach()
            GLES30.glViewport(0, 0, target.w, target.h)
            GLES30.glUseProgram(id)
            inputs.forEachIndexed { unit, (name, input) ->
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, input.tex)
                ui(name, unit)
                u2(name + "Size", input.w.toFloat(), input.h.toFloat())
            }
            uniforms()
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }

        fun release() = GLES30.glDeleteProgram(id)
    }

    /** A GLES 3 context on a 1×1 pbuffer, current on this thread. */
    private class Egl {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: android.opengl.EGLContext
        private val surface: android.opengl.EGLSurface

        init {
            EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)
            val configs = arrayOfNulls<EGLConfig>(1)
            EGL14.eglChooseConfig(
                display,
                intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE),
                0, configs, 0, 1, IntArray(1), 0,
            )
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
        }

        fun release() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
        }
    }
}
