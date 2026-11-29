package io.github.kev1nweng.nothingkit.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

enum class LabMode { DISC, SF, SPIRAL, GAUSSIAN, ORIGINAL }

data class LabParams(
    val mode: LabMode = LabMode.DISC,
    /** Disc radius (Gaussian: blur radius) in full-resolution px; SystemUI/launcher use up to 90. */
    val radius: Float = 90f,
    val count: Int = 48,
    val factor: Int = 8,
    val boost: Float = 0.6f,
    val jitter: Boolean = false,
    val ca: Float = 0f,
    /** Sweeps the radius 0 → [radius] → 0 continuously, like a focus pull, to measure frame cost. */
    val rack: Boolean = false,
)

/** Draws [source] (center-cropped) through RackDefocus or Skia's Gaussian; GPU only, every frame. */
class BlurLabView(context: Context) : View(context) {
    var params = LabParams()
        set(value) {
            field = value
            invalidate()
        }

    var source: Bitmap? = null
        set(value) {
            field = value
            rescale()
            invalidate()
        }

    /** [source] center-cropped to the view. */
    var scaled: Bitmap? = null
        private set
    private val downShader = RuntimeShader(RackDefocusShaders.DOWNSAMPLE)
    private val bokehShader = RuntimeShader(RackDefocusShaders.BOKEH)
    private val pyramidShader = RuntimeShader(RackDefocusShaders.PYRAMID)
    /** [RackDefocusShaders.discFixed] per [RackDefocusShaders.DiscKey]: compiled once each. */
    private var settledRadius = -1f
    private var settledCa = -1f
    private var settledAt = 0L
    private val discShaders = HashMap<RackDefocusShaders.DiscKey, Pair<RackDefocusShaders.DiscLayout, RuntimeShader>>()
    private val downPaint = Paint().apply { shader = downShader }
    private val prefilterCache = HashMap<Int, BitmapShader>()
    private var cacheBoost = Float.NaN
    private val gatherPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var offscreen: Offscreen? = null
    private val upShader = RuntimeShader(RackDefocusShaders.UPSAMPLE)
    private val upPaint = Paint().apply { shader = upShader }

    /** Smoothed wall time of the gather pass, submission to GPU completion (ms). */
    var gatherMs = 0f
        private set
    private val gaussNode = RenderNode("gauss")
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rackStart = SystemClock.uptimeMillis()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rescale()

    private fun rescale() {
        val src = source ?: return
        if (width == 0 || height == 0) return
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val s = max(width / src.width.toFloat(), height / src.height.toFloat())
        val m = Matrix().apply {
            setScale(s, s)
            postTranslate((width - src.width * s) / 2f, (height - src.height * s) / 2f)
        }
        Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
        scaled = out
        prefilterCache.clear()
        downShader.setInputShader(
            "image",
            BitmapShader(out, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
            },
        )
    }

    override fun onDraw(canvas: Canvas) {
        val img = scaled ?: return
        val p = params
        val radius = if (p.rack) {
            val t = (SystemClock.uptimeMillis() - rackStart) % RACK_PERIOD_MS / RACK_PERIOD_MS.toFloat()
            p.radius * (0.5f - 0.5f * cos(2f * PI.toFloat() * t))
        } else p.radius
        when (p.mode) {
            LabMode.ORIGINAL -> canvas.drawBitmap(img, 0f, 0f, null)
            LabMode.GAUSSIAN -> drawGaussian(canvas, img, radius)
            LabMode.SPIRAL -> drawDefocus(canvas, img, p, radius)
            LabMode.DISC -> drawDisc(canvas, img, p, radius)
            LabMode.SF -> drawSf(canvas, img, radius)
        }
        if (p.rack) postInvalidateOnAnimation()
    }

    private fun drawGaussian(canvas: Canvas, img: Bitmap, radius: Float) {
        gaussNode.setPosition(0, 0, width, height)
        gaussNode.beginRecording().drawBitmap(img, 0f, 0f, null)
        gaussNode.endRecording()
        val sigma = if (radius > 0f) 0.57735f * radius + 0.5f else 0f
        gaussNode.setRenderEffect(if (sigma > 0f) RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.CLAMP) else null)
        canvas.drawRenderNode(gaussNode)
    }

    /**
     * The HDR-weighted box prefilter of [scaled] at 1/[level], each texel averaging a [span]-px box
     * (the disc gather uses 2×level: its 2×2 quads, averaged here in HDR, since bilinear taps would
     * average the 8-bit encoded values before expansion, darkening and striping the result).
     * Rendered once on the GPU into a hardware bitmap; it depends only on the source, boost and
     * level, so it is cached across radii (its per-frame cost is not in the times shown).
     */
    private fun prefiltered(level: Int, span: Int, boost: Float): BitmapShader {
        if (boost != cacheBoost) {
            prefilterCache.clear()
            cacheBoost = boost
        }
        return prefilterCache.getOrPut(level * 1000 + span) {
            val w = ceil(width / level.toFloat()).toInt()
            val h = ceil(height / level.toFloat()).toInt()
            downShader.setFloatUniform("boost", boost)
            downShader.setFloatUniform("factor", level.toFloat())
            downShader.setFloatUniform("span", span.toFloat())
            downShader.setIntUniform("taps", (span / 2).coerceIn(4, 16))
            downShader.setFloatUniform("imageMax", width - 0.5f, height - 0.5f)
            val picture = Picture()
            picture.beginRecording(w, h).drawRect(0f, 0f, w.toFloat(), h.toFloat(), downPaint)
            picture.endRecording()
            BitmapShader(Bitmap.createBitmap(picture, w, h, Bitmap.Config.HARDWARE), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                .apply { filterMode = BitmapShader.FILTER_MODE_LINEAR }
        }
    }

    /**
     * The disc's input at 1/[level]: [scaled] halved step by step in HDR ([RackDefocusShaders.PYRAMID]),
     * then each texel averaged with its right/bottom neighbours (the gather's quads). Rendered on
     * the GPU into hardware bitmaps; cached like [prefiltered].
     */
    private fun pyramid(level: Int, boost: Float, block: Boolean = false): BitmapShader {
        if (boost != cacheBoost) {
            prefilterCache.clear()
            cacheBoost = boost
        }
        if (block) return prefilterCache.getOrPut(-1000 - level) {
            val quad = pyramid(level, boost)
            pyramidShader.setInputShader("child", quad)
            pyramidShader.setFloatUniform("scale", 1f)
            pyramidShader.setFloatUniform("bias", 0f)
            pyramidShader.setFloatUniform("stride", 2f)
            val w = ceil(width / level.toFloat()).toInt()
            val h = ceil(height / level.toFloat()).toInt()
            val picture = Picture()
            picture.beginRecording(w, h).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = pyramidShader })
            picture.endRecording()
            BitmapShader(Bitmap.createBitmap(picture, w, h, Bitmap.Config.HARDWARE), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        return prefilterCache.getOrPut(-level) {
            pyramidShader.setFloatUniform("boost", boost)
            fun step(input: Bitmap, w: Int, h: Int, scale: Float, bias: Float): Bitmap {
                pyramidShader.setInputShader("child", BitmapShader(input, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                pyramidShader.setFloatUniform("scale", scale)
                pyramidShader.setFloatUniform("bias", bias)
                pyramidShader.setFloatUniform("stride", 1f)
                val picture = Picture()
                picture.beginRecording(w, h).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = pyramidShader })
                picture.endRecording()
                return Bitmap.createBitmap(picture, w, h, Bitmap.Config.HARDWARE)
            }
            var input = scaled!!
            var w = width
            var h = height
            var l = 1
            while (l < level) {
                w = (w + 1) / 2
                h = (h + 1) / 2
                input = step(input, w, h, 2f, -0.5f)
                l *= 2
            }
            BitmapShader(step(input, w, h, 1f, 0f), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
    }

    /**
     * Runs [shader] over an explicit 1/[f] buffer and draws it upscaled, cross-faded over the
     * original. A RenderNode compositing layer is not guaranteed to rasterize at the node's size:
     * the shader ran per screen pixel, at arbitrary sub-texel phases, which broke the bilinear 2×2
     * taps into stripes and cost 64× the taps. The pass is timed synchronously (GPU included).
     */
    private fun drawGather(canvas: Canvas, img: Bitmap, shader: RuntimeShader, f: Int, radius: Float, shift: Float) {
        val fade = (radius / (f * 1.5f)).coerceIn(0f, 1f)
        if (fade < 1f) canvas.drawBitmap(img, 0f, 0f, null)
        if (fade <= 0f) return
        val gw = ceil(width / f.toFloat()).toInt()
        val gh = ceil(height / f.toFloat()).toInt()
        val target = offscreen?.takeIf { it.w == gw && it.h == gh } ?: run {
            offscreen?.destroy()
            Offscreen(gw, gh).also { offscreen = it }
        }
        gatherPaint.shader = shader
        val t0 = System.nanoTime()
        val result = target.render { it.drawRect(0f, 0f, gw.toFloat(), gh.toFloat(), gatherPaint) }
        gatherMs = gatherMs * 0.9f + (System.nanoTime() - t0) / 1e6f * 0.1f
        // B-spline bicubic upscale: bilinear from 1/8 shows the texel grid as blocks and diamonds.
        upShader.setInputShader(
            "src",
            BitmapShader(result, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { filterMode = BitmapShader.FILTER_MODE_LINEAR },
        )
        upShader.setFloatUniform("scale", f.toFloat())
        upShader.setFloatUniform("shift", shift)
        upPaint.alpha = (fade * 255).toInt()
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), upPaint)
    }

    private fun drawDefocus(canvas: Canvas, img: Bitmap, p: LabParams, radius: Float) {
        val f = p.factor
        // Prefilter level ≈ the spiral's tap spacing, a power of two.
        val spacing = radius * sqrt(PI.toFloat() / p.count)
        val pf = max(f, Integer.highestOneBit(max(1, spacing.toInt()))).coerceAtMost(32)
        bokehShader.setInputShader("child", prefiltered(pf, pf, p.boost))
        bokehShader.setFloatUniform("boost", p.boost)
        bokehShader.setFloatUniform("toInput", f / pf.toFloat())
        bokehShader.setFloatUniform("radius", radius / f)
        bokehShader.setIntUniform("count", p.count)
        bokehShader.setFloatUniform("jitter", if (p.jitter) 1f else 0f)
        bokehShader.setFloatUniform("ca", p.ca)
        bokehShader.setFloatUniform("maxXY", ceil(width / pf.toFloat()) - 0.5f, ceil(height / pf.toFloat()) - 0.5f)
        drawGather(canvas, img, bokehShader, f, radius, 0f)
    }

    private fun drawDisc(canvas: Canvas, img: Bitmap, p: LabParams, radius: Float) {
        // A radius that stays put gets a shader built for exactly it (fewer taps); while it moves
        // (rack loop, slider) the range shaders avoid a compile per frame.
        val now = SystemClock.uptimeMillis()
        if (radius != settledRadius || p.ca != settledCa) {
            settledRadius = radius
            settledCa = p.ca
            settledAt = now
        }
        val exact = !p.rack && now - settledAt >= SETTLE_MS
        if (!exact && !p.rack) postInvalidateDelayed(SETTLE_MS)
        val key = RackDefocusShaders.discKey(radius, p.ca, exact)
        if (exact && key !in discShaders) discShaders.keys.removeAll { it.exact >= 0f }
        val f = key.f
        val (layout, shader) = discShaders.getOrPut(key) {
            val l = RackDefocusShaders.discLayout(key)
            l to RuntimeShader(RackDefocusShaders.discFixed(l))
        }
        shader.setInputShader("child", pyramid(f, p.boost))
        shader.setInputShader("block", pyramid(f, p.boost, block = true))
        shader.setFloatUniform("boost", p.boost)
        shader.setFloatUniform("w", RackDefocusShaders.discWeights(layout, radius / f, p.ca))
        // The taps' disc is centered half a texel to the bottom right: output texel u shows the
        // content around u + 0.5, so it is drawn half a texel further along.
        drawGather(canvas, img, shader, f, radius, 0.5f)
    }

    private fun sksl(name: String) = context.assets.open(name).use { String(it.readBytes()) }
    private val sfQuarter by lazy { RuntimeShader(sksl("sf_quarter.sksl")) }
    private val sfHalf by lazy { RuntimeShader(sksl("sf_half.sksl")) }
    private val sfGather by lazy { RuntimeShader(sksl("sf_gather.sksl")) }

    private fun linear(b: Bitmap, m: Matrix? = null) = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
        filterMode = BitmapShader.FILTER_MODE_LINEAR
        if (m != null) setLocalMatrix(m)
    }

    private fun picture(w: Int, h: Int, draw: (Canvas) -> Unit): Bitmap {
        val picture = Picture()
        draw(picture.beginRecording(w, h))
        picture.endRecording()
        return Bitmap.createBitmap(picture, w, h, Bitmap.Config.HARDWARE)
    }

    /**
     * SurfaceFlinger's KawaseBlurDualFilterV2 as ksu-rackdefocus patches it: every surface at 1/4
     * (kScales all 4), one pass (filter depth capped at 1), and the three shaders replaced by the
     * sf_*.sksl assets. [radius] is the disc radius; SF's blur radius is radius × 102 / 48 (the
     * shade's 102 draws a 48 px disc). Uniforms are computed exactly as SF does.
     */
    private fun drawSf(canvas: Canvas, img: Bitmap, radius: Float) {
        val sfRadius = radius * 102f / 48f
        val r = sfRadius * 0.57735f
        val depth = kotlin.math.min(1f, r * 0.25f / 2.5f)
        if (depth <= 0f) return canvas.drawBitmap(img, 0f, 0f, null)
        val a = depth
        val sumR = (0.5f * a * sqrt(2f)).let { it * it }
        val step = sqrt(max(0f, (r * 0.25f) * (r * 0.25f) - sumR) / (a * a))
        val w = width / 4
        val h = height / 4
        sfQuarter.setInputShader("child", linear(img, Matrix().apply { setScale(0.25f, 0.25f) }))
        val s0 = picture(w, h) { it.drawPaint(Paint().apply { shader = sfQuarter }) }
        sfHalf.setInputShader("child", linear(s0))
        val s1 = picture(w, h) { it.drawPaint(Paint().apply { shader = sfHalf }) }
        val out = picture(w, h) { c ->
            c.drawBitmap(s0, 0f, 0f, null)
            val paint = Paint()
            if (step == 0f) {
                paint.shader = linear(s1)
                paint.alpha = (a * 255).toInt()
            } else {
                sfGather.setInputShader("child", linear(s1))
                sfGather.setFloatUniform("in_blurOffset", step)
                sfGather.setFloatUniform("in_crossFade", a)
                sfGather.setFloatUniform("in_weightedCrossFade", a * 0.125f)
                paint.shader = sfGather
            }
            if (a == 1f) paint.blendMode = android.graphics.BlendMode.SRC
            c.drawPaint(paint)
        }
        // BlurFilter::drawBlurRegion: bilinear ×4.
        canvas.drawBitmap(out, Matrix().apply { setScale(4f, 4f) }, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        offscreen?.destroy()
        offscreen = null
    }

    companion object {
        private const val RACK_PERIOD_MS = 1600L
        private const val SETTLE_MS = 300L

    }
}
