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
 * and curve (two rows of − / +: the corner's extent in px, and a superellipse exponent, 2.0 = a
 * circle), to read the panel's physical corner against.
 * `adb shell am start -n io.github.kev1nweng.nothingkit/.debug.CornerTestActivity`
 */
class CornerTestActivity : Activity() {
    /** Immersive (a swipe from an edge shows the bars for a while); no effect without the focus. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        window.insetsController?.run {
            systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = Chart(this)
        setContentView(view)
    }

    /**
     * One band of even width along the screen's edge, its corners of radius [radius]: when the
     * shape is the glass's, the band is as wide around the corners as along the sides.
     */
    private class Chart(context: Context) : View(context) {
        private var radius = 127f

        /** Superellipse exponent ×10: 20 is a circle, more is squarer with a longer, gentler lead-in. */
        private var exponent = 20
        private val band = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textAlign = Paint.Align.CENTER }

        init {
            setOnTouchListener { _, e ->
                if (e.action == android.view.MotionEvent.ACTION_UP) {
                    val left = e.x < width / 2f
                    when {
                        e.y < height * 0.5f -> Unit
                        e.y < height * 0.72f -> radius = (radius + if (left) -1f else 1f).coerceIn(40f, 300f)
                        else -> exponent = (exponent + if (left) -1 else 1).coerceIn(20, 50)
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
            val n = exponent / 10.0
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
            text.textSize = 44f
            canvas.drawText("调到红边在四个角和直边一样宽", cx, height * 0.3f, text)
            canvas.drawText("先调大小，再调曲线；2.0 是正圆弧", cx, height * 0.3f + 70f, text)
            row(canvas, height * 0.61f, "大小", "${radius.toInt()}")
            row(canvas, height * 0.83f, "曲线", "${exponent / 10}.${exponent % 10}")
        }

        private fun row(canvas: Canvas, y: Float, name: String, value: String) {
            text.textSize = 130f
            canvas.drawText("−", width * 0.2f, y, text)
            canvas.drawText("+", width * 0.8f, y, text)
            canvas.drawText(value, width * 0.5f, y, text)
            text.textSize = 44f
            canvas.drawText(name, width * 0.5f, y + 70f, text)
        }
    }
}
