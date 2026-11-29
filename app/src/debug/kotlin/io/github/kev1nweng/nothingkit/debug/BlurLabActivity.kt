package io.github.kev1nweng.nothingkit.debug

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.kev1nweng.nothingkit.ui.theme.NothingKitTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Debug-only lab for RackDefocus (see [RackDefocusShaders]). Tap the image to hide the panel.
 * `adb shell am start -n io.github.kev1nweng.nothingkit/.debug.BlurLabActivity`
 */
class BlurLabActivity : ComponentActivity() {
    /** Rolling GPU time per frame (ms), from FrameMetrics.GPU_DURATION. */
    private val gpuMs = mutableFloatStateOf(0f)
    private val gpuSamples = FloatArray(60)
    private var gpuIndex = 0
    private val metricsThread = HandlerThread("blurLabMetrics").apply { start() }
    private val metricsListener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        gpuSamples[gpuIndex++ % gpuSamples.size] = metrics.getMetric(FrameMetrics.GPU_DURATION) / 1e6f
        if (gpuIndex % 15 == 0) gpuMs.floatValue = gpuSamples.sum() / gpuSamples.size
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addOnFrameMetricsAvailableListener(metricsListener, Handler(metricsThread.looper))
        setContent { NothingKitTheme { Lab() } }
    }

    override fun onDestroy() {
        window.removeOnFrameMetricsAvailableListener(metricsListener)
        metricsThread.quitSafely()
        super.onDestroy()
    }

    @Composable
    private fun Lab() {
        var params by remember { mutableStateOf(LabParams()) }
        var panel by remember { mutableStateOf(true) }
        var view by remember { mutableStateOf<BlurLabView?>(null) }
        val scope = rememberCoroutineScope()
        var bench by remember { mutableStateOf("") }
        val runBench = {
            view?.scaled?.let { src ->
                bench = "测试中…"
                scope.launch {
                    bench = withContext(Dispatchers.Default) {
                        runCatching { BlurBench.run(this@BlurLabActivity, src, params.boost) }.getOrElse { android.util.Log.e("BlurLab", "bench", it); "失败：$it" }
                    }
                    android.util.Log.i("BlurLab", "bench\n$bench")
                }
            }
            Unit
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) scope.launch {
                view?.source = withContext(Dispatchers.IO) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, _, _ ->
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
            }
        }

        Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    BlurLabView(ctx).also { v ->
                        view = v
                        v.setOnClickListener { panel = !panel }
                        v.source = loadAsset("alley.jpg")
                    }
                },
                update = { it.params = params },
                modifier = Modifier.fillMaxSize(),
            )
            if (panel) Surface(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp).navigationBarsPadding(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    // Keep the reading fresh while the GPU number is all that changes.
                    var gpuText by remember { mutableStateOf("") }
                    LaunchedEffect(Unit) {
                        while (true) {
                            gpuText = "帧 GPU %.1f · 取样 %.2f ms".format(gpuMs.floatValue, view?.gatherMs ?: 0f)
                            delay(250)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LabMode.entries.forEach { m ->
                            FilterChip(
                                selected = params.mode == m,
                                onClick = { params = params.copy(mode = m) },
                                label = { Text(when (m) { LabMode.DISC -> "圆盘"; LabMode.SF -> "SF"; LabMode.SPIRAL -> "螺旋"; LabMode.GAUSSIAN -> "高斯"; LabMode.ORIGINAL -> "原图" }) },
                            )
                        }
                        Text(gpuText, style = MaterialTheme.typography.labelMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = params.rack, onClick = { params = params.copy(rack = !params.rack) }, label = { Text("拉焦循环") })
                        FilterChip(selected = params.jitter, onClick = { params = params.copy(jitter = !params.jitter) }, label = { Text("抖动") })
                        listOf(2, 4, 8).forEach { f ->
                            FilterChip(selected = params.factor == f, onClick = { params = params.copy(factor = f) }, label = { Text("1/$f") })
                        }
                    }
                    LabSlider("半径", params.radius, 0f..200f, "%.0f px".format(params.radius)) { params = params.copy(radius = it) }
                    LabSlider("采样数", params.count.toFloat(), 8f..96f, "${params.count}") { params = params.copy(count = it.roundToInt()) }
                    LabSlider("高光", params.boost, 0f..0.95f, "%.2f".format(params.boost)) { params = params.copy(boost = it) }
                    LabSlider("色差", params.ca, 0f..0.2f, if (params.ca > 0f) "%.3f".format(params.ca) else "关") { params = params.copy(ca = it) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        REFERENCES.forEach { (name, file) ->
                            TextButton(onClick = { view?.source = loadAsset(file) }) { Text(name) }
                        }
                        TextButton(onClick = { scope.launch { view?.source = loadWallpaper() } }) { Text("壁纸") }
                        TextButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("相册") }
                        TextButton(onClick = { runBench() }) { Text("测性能") }
                    }
                    if (bench.isNotEmpty()) Text(bench, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }

    @Composable
    private fun LabSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, onChange: (Float) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.width(52.dp), style = MaterialTheme.typography.labelLarge)
            Slider(value = value, onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
            Text(shown, Modifier.width(64.dp).padding(start = 8.dp), style = MaterialTheme.typography.labelMedium)
        }
    }

    private fun loadAsset(name: String): Bitmap = assets.open("blurlab/$name").use { BitmapFactory.decodeStream(it) }

    /** The home wallpaper file, read with su (third-party apps can't read it on Android 14+). */
    private suspend fun loadWallpaper(): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = ProcessBuilder("su", "-c", "cat /data/system/users/0/wallpaper").start().inputStream.use { it.readBytes() }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val target = max(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private companion object {
        /** CC0 reference photos in debug assets (see assets/blurlab/SOURCES.md). */
        val REFERENCES = listOf("小巷" to "alley.jpg", "灯树" to "lights.jpg", "树叶" to "leaves.jpg")
    }
}
