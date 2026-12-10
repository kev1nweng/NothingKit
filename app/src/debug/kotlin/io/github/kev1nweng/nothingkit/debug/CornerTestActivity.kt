package io.github.kev1nweng.nothingkit.debug

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.pow

/**
 * Debug builds only: a full-screen band along the screen's edge with adjustable corner radius
 * (bottom left / right halves: −/+ 2 px; above: circle or superellipse), to read the panel's
 * physical corner against.
 * `adb shell am start -n io.github.kev1nweng.nothingkit/.debug.CornerTestActivity`
 */
class CornerTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = Chart(this)
        setContentView(view)
        view.windowInsetsController?.hide(WindowInsets.Type.systemBars())
    }

    /**
     * One band of even width along the screen's edge, its corners of radius [radius]: when the
     * radius is the glass's, the band is as wide around the corners as along the sides.
     */
    private class Chart(context: Context) : View(context) {
        private var radius = 115f
        private var smooth = false
        private val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textAlign = Paint.Align.CENTER }

        init {
            setOnTouchListener { _, e ->
                if (e.action == android.view.MotionEvent.ACTION_UP) {
                    when {
                        e.y < height * 0.62f -> smooth = !smooth
                        e.x < width / 2f -> radius = (radius - 2f).coerceAtLeast(40f)
                        else -> radius = (radius + 2f).coerceAtMost(260f)
                    }
                    invalidate()
                }
                true
            }
        }

        /** The screen's outline inset by [d], corners of radius [r] (a circle, or a superellipse of exponent 2.6). */
        private fun outline(d: Float, r: Float): Path = Path().apply {
            val w = width.toFloat()
            val h = height.toFloat()
            val n = if (smooth) 2.6 else 2.0
            val steps = 64
            // Corner centers, and the quadrant each sweeps (start angle in quarter turns).
            val cx = floatArrayOf(w - d - r, w - d - r, d + r, d + r)
            val cy = floatArrayOf(d + r, h - d - r, h - d - r, d + r)
            val start = intArrayOf(3, 0, 1, 2)
            for (k in 0 until 4) {
                for (i in 0..steps) {
                    val a = (start[k] + i / steps.toDouble()) * Math.PI / 2
                    val c = Math.cos(a)
                    val sn = Math.sin(a)
                    val x = cx[k] + r * Math.signum(c) * Math.abs(c).pow(2.0 / n)
                    val y = cy[k] + r * Math.signum(sn) * Math.abs(sn).pow(2.0 / n)
                    if (k == 0 && i == 0) moveTo(x.toFloat(), y.toFloat()) else lineTo(x.toFloat(), y.toFloat())
                }
            }
            close()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.WHITE)
            val width = 18f
            val p = outline(0f, radius)
            p.fillType = Path.FillType.EVEN_ODD
            p.addPath(outline(width, (radius - width).coerceAtLeast(1f)))
            canvas.drawPath(p, band)
            val cx = this.width / 2f
            text.textSize = 150f
            canvas.drawText("${radius.toInt()}", cx, height * 0.36f, text)
            text.textSize = 44f
            canvas.drawText(if (smooth) "形状：连续曲率" else "形状：圆弧", cx, height * 0.36f + 80f, text)
            canvas.drawText("调到红边在四个角和直边一样宽", cx, height * 0.36f + 200f, text)
            canvas.drawText("点这片区域切换形状", cx, height * 0.36f + 270f, text)
            text.textSize = 120f
            canvas.drawText("−", this.width * 0.25f, height * 0.8f, text)
            canvas.drawText("+", this.width * 0.75f, height * 0.8f, text)
            text.textSize = 40f
            canvas.drawText("变小", this.width * 0.25f, height * 0.8f + 70f, text)
            canvas.drawText("变大", this.width * 0.75f, height * 0.8f + 70f, text)
        }
    }
}
