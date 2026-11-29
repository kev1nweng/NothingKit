package io.github.kev1nweng.nothingkit.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

enum class LabMode { DEFOCUS, GAUSSIAN, ORIGINAL }

data class LabParams(
    val mode: LabMode = LabMode.DEFOCUS,
    /** Disc radius (Gaussian: blur radius) in full-resolution px; SystemUI/launcher use up to 90. */
    val radius: Float = 90f,
    val count: Int = 48,
    val factor: Int = 4,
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
    private val downPaint = Paint().apply { shader = downShader }
    private val prefilterNode = RenderNode("rackPrefilter")
    private val gatherNode = RenderNode("rackGather")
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
            LabMode.DEFOCUS -> drawDefocus(canvas, img, p, radius)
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

    private fun drawDefocus(canvas: Canvas, img: Bitmap, p: LabParams, radius: Float) {
        val f = p.factor
        // Small discs are below the low-res layers' resolution: cross-fade from the original.
        val fade = (radius / (f * 1.5f)).coerceIn(0f, 1f)
        if (fade < 1f) canvas.drawBitmap(img, 0f, 0f, null)
        if (fade <= 0f) return

        // Prefilter level ≈ the spiral's tap spacing, a power of two (layers resize only at steps).
        val spacing = radius * sqrt(PI.toFloat() / p.count)
        val pf = max(f, Integer.highestOneBit(max(1, spacing.toInt()))).coerceAtMost(32)
        val pw = ceil(width / pf.toFloat()).toInt()
        val ph = ceil(height / pf.toFloat()).toInt()
        val gw = ceil(width / f.toFloat()).toInt()
        val gh = ceil(height / f.toFloat()).toInt()

        downShader.setFloatUniform("boost", p.boost)
        downShader.setFloatUniform("factor", pf.toFloat())
        downShader.setIntUniform("taps", (pf / 2).coerceIn(4, 16))
        downShader.setFloatUniform("imageMax", width - 0.5f, height - 0.5f)
        bokehShader.setFloatUniform("boost", p.boost)
        bokehShader.setFloatUniform("radius", radius / f)
        bokehShader.setIntUniform("count", p.count)
        bokehShader.setFloatUniform("jitter", if (p.jitter) 1f else 0f)
        bokehShader.setFloatUniform("ca", p.ca)
        bokehShader.setFloatUniform("maxXY", gw - 0.5f, gh - 0.5f)

        prefilterNode.setPosition(0, 0, pw, ph)
        prefilterNode.setUseCompositingLayer(true, null)
        prefilterNode.beginRecording().drawRect(0f, 0f, pw.toFloat(), ph.toFloat(), downPaint)
        prefilterNode.endRecording()

        gatherNode.setPosition(0, 0, gw, gh)
        gatherNode.beginRecording().apply {
            scale(pf / f.toFloat(), pf / f.toFloat())
            drawRenderNode(prefilterNode)
        }
        gatherNode.endRecording()
        gatherNode.setRenderEffect(RenderEffect.createRuntimeShaderEffect(bokehShader, "child"))
        gatherNode.alpha = fade
        canvas.save()
        canvas.scale(f.toFloat(), f.toFloat())
        canvas.drawRenderNode(gatherNode)
        canvas.restore()
    }

    companion object {
        private const val RACK_PERIOD_MS = 1600L
    }
}
