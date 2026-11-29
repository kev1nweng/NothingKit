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

enum class LabMode { DISC, SPIRAL, GAUSSIAN, ORIGINAL }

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

    private var scaled: Bitmap? = null
    private val downShader = RuntimeShader(RackDefocusShaders.DOWNSAMPLE)
    private val bokehShader = RuntimeShader(RackDefocusShaders.BOKEH)
    private val discShader = RuntimeShader(RackDefocusShaders.DISC)
    private val discTapBuffer = FloatArray(RackDefocusShaders.MAX_DISC_TAPS * 4)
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
        // The finest level that gives the disc ≥ MIN_DISC_TEXELS of radius (a coarser one draws it
        // as a blocky polygon), but no finer than 1/4 (cost grows as R²/f⁴), coarsened until the
        // disc fits the tap budget.
        var f = Integer.highestOneBit(max(1, (radius / MIN_DISC_TEXELS).toInt())).coerceAtLeast(4)
        var taps = RackDefocusShaders.discTaps(radius / f)
        while (taps == null) {
            f *= 2
            taps = RackDefocusShaders.discTaps(radius / f)
        }
        discTapBuffer.fill(0f)
        taps.copyInto(discTapBuffer)
        discShader.setInputShader("child", prefiltered(f, 2 * f, p.boost))
        discShader.setFloatUniform("boost", p.boost)
        discShader.setIntUniform("count", taps.size / 4)
        discShader.setFloatUniform("taps", discTapBuffer)
        discShader.setFloatUniform("ca", p.ca)
        discShader.setFloatUniform("maxXY", ceil(width / f.toFloat()) - 0.5f, ceil(height / f.toFloat()) - 0.5f)
        // The taps' disc is centered half a texel to the bottom right: output texel u shows the
        // content around u + 0.5, so it is drawn half a texel further along.
        drawGather(canvas, img, discShader, f, radius, 0.5f)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        offscreen?.destroy()
        offscreen = null
    }

    /** A GPU render target of exactly [w]×[h], rendered synchronously, read back as a bitmap. */
    private class Offscreen(val w: Int, val h: Int) {
        private val reader = ImageReader.newInstance(
            w, h, PixelFormat.RGBA_8888, 4,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        private val node = RenderNode("offscreen").apply { setPosition(0, 0, w, h) }
        private val renderer = HardwareRenderer().apply {
            setSurface(reader.surface)
            setContentRoot(node)
        }

        /** Images still drawn by recent frames; closed two frames later. */
        private val held = ArrayDeque<Image>()

        fun render(draw: (Canvas) -> Unit): Bitmap {
            val c = node.beginRecording()
            draw(c)
            node.endRecording()
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            val image = reader.acquireNextImage()
            held.addLast(image)
            while (held.size > 2) held.removeFirst().close()
            return Bitmap.wrapHardwareBuffer(image.hardwareBuffer!!, ColorSpace.get(ColorSpace.Named.SRGB))!!
        }

        fun destroy() {
            held.forEach { it.close() }
            held.clear()
            renderer.destroy()
            reader.close()
        }
    }

    companion object {
        private const val RACK_PERIOD_MS = 1600L

        /** Smallest disc radius, in gather-level texels, that still reads as round. */
        private const val MIN_DISC_TEXELS = 8f
    }
}
