package io.github.kev1nweng.nothingkit.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.system.Os
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.DualWallpaper
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max

/** Light / dark picture slots of [io.github.kev1nweng.nothingkit.shared.Features.DUAL_WALLPAPER]. */
@Composable
fun DualWallpaperPicker(service: XposedService?, enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val thumbs = remember { mutableStateMapOf<Boolean, ImageBitmap?>() }
    var busy by remember { mutableStateOf<Boolean?>(null) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(service) {
        if (service == null) return@LaunchedEffect
        for (dark in listOf(false, true)) thumbs[dark] = withContext(Dispatchers.IO) { thumbnail(service, dark) }
    }

    fun change(dark: Boolean, work: (XposedService) -> Unit) {
        val s = service ?: return
        busy = dark
        failed = false
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    work(s)
                    s.getRemotePreferences(ModulePrefs.GROUP).edit()
                        .putLong(DualWallpaper.KEY_VERSION, System.currentTimeMillis()).apply()
                }.isSuccess
            }
            failed = !ok
            thumbs[dark] = withContext(Dispatchers.IO) { thumbnail(s, dark) }
            busy = null
        }
    }

    val pickers = listOf(false, true).associateWith { dark ->
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) change(dark) { save(context, it, uri, dark) }
        }
    }
    val canEdit = enabled && service != null && busy == null

    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            for (dark in listOf(false, true)) {
                val thumb = thumbs[dark]
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(
                        onClick = {
                            pickers.getValue(dark).launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        enabled = canEdit,
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth().aspectRatio(displayAspect(context)).alpha(if (enabled) 1f else 0.38f),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            when {
                                busy == dark -> CircularProgressIndicator()
                                thumb != null -> Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                else -> Text(
                                    stringResource(R.string.wallpaper_pick),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Text(
                        stringResource(if (dark) R.string.wallpaper_dark else R.string.wallpaper_light),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    TextButton(
                        onClick = { change(dark) { it.deleteRemoteFile(DualWallpaper.file(dark)) } },
                        enabled = canEdit && thumb != null,
                    ) { Text(stringResource(R.string.wallpaper_clear)) }
                }
            }
        }
        if (failed) {
            Text(
                stringResource(R.string.wallpaper_save_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp).height(20.dp),
            )
        }
    }
}

/** Portrait width / height of the display. */
private fun displayAspect(context: Context): Float {
    val (w, h) = displaySize(context)
    return w.toFloat() / h
}

private fun displaySize(context: Context): Pair<Int, Int> {
    val b = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    return minOf(b.width(), b.height()) to maxOf(b.width(), b.height())
}

/** Decodes [uri] center-cropped to the display and writes it as the [dark] / light remote file. */
private fun save(context: Context, service: XposedService, uri: Uri, dark: Boolean) {
    val (tw, th) = displaySize(context)
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
        val scale = max(tw.toFloat() / info.size.width, th.toFloat() / info.size.height)
        val sw = max(tw, ceil(info.size.width * scale).toInt())
        val sh = max(th, ceil(info.size.height * scale).toInt())
        d.setTargetSize(sw, sh)
        val left = (sw - tw) / 2
        val top = (sh - th) / 2
        d.crop = Rect(left, top, left + tw, top + th)
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    val name = DualWallpaper.file(dark)
    service.deleteRemoteFile(name)
    service.openRemoteFile(name).use { pfd ->
        Os.ftruncate(pfd.fileDescriptor, 0)
        FileOutputStream(pfd.fileDescriptor).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG encode failed" }
        }
    }
    bitmap.recycle()
}

private fun thumbnail(service: XposedService, dark: Boolean): ImageBitmap? = runCatching {
    val name = DualWallpaper.file(dark)
    if (name !in service.listRemoteFiles()) return null
    val bytes = service.openRemoteFile(name).use { pfd -> FileInputStream(pfd.fileDescriptor).use { it.readBytes() } }
    if (bytes.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 360) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        ?.asImageBitmap()
}.getOrNull()
