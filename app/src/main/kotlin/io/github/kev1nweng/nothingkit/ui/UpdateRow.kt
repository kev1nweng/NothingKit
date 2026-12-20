package io.github.kev1nweng.nothingkit.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.update.Release
import io.github.kev1nweng.nothingkit.update.UpdateState
import io.github.kev1nweng.nothingkit.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Checks and downloads outlive the page that started them. */
private val updates = CoroutineScope(SupervisorJob() + Dispatchers.Main)

private const val KEY_ASKED = "asked_notifications"

/**
 * Home-page row: the module's own updates. Tap to check now; the switch turns the automatic check
 * and download ([Updater]) on or off. A found version adds its download / install button below.
 */
@Composable
fun UpdateRow() {
    val context = LocalContext.current
    val app = context.applicationContext
    val state by Updater.state.collectAsStateWithLifecycle()
    var auto by remember { mutableStateOf(Updater.auto(app)) }
    // A version found in the background is told by notification: asked for once, while that is on.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(auto) {
        val prefs = Updater.prefs(app)
        if (auto && !prefs.getBoolean(KEY_ASKED, false)) {
            prefs.edit { putBoolean(KEY_ASKED, true) }
            if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    LaunchedEffect(Unit) {
        updates.launch {
            Updater.restore(app)
            Updater.checkIfDue(app)
        }
    }
    val scheme = MaterialTheme.colorScheme
    val busy = state is UpdateState.Checking || state is UpdateState.Downloading
    Surface(
        onClick = { if (!busy) updates.launch { Updater.check(app) } },
        shape = RoundedCornerShape(24.dp),
        color = scheme.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
            Row(Modifier.padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.update_title), style = MaterialTheme.typography.bodyLarge)
                    Text(status(state), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                VerticalDivider(Modifier.height(32.dp).padding(horizontal = 16.dp))
                Switch(checked = auto, onCheckedChange = {
                    auto = it
                    Updater.setAuto(app, it)
                })
            }
            (state as? UpdateState.Downloading)?.let { s ->
                LinearProgressIndicator(
                    progress = { s.progress },
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
                )
            }
            val found: Release? = when (val s = state) {
                is UpdateState.Available -> s.release
                is UpdateState.Ready -> s.release
                is UpdateState.Failed -> s.release
                else -> null
            }
            if (found != null) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(found.page))) }
                    }) { Text(stringResource(R.string.update_notes)) }
                    if (state is UpdateState.Ready) {
                        Button(onClick = { updates.launch { Updater.install(app, found) } }) { Text(stringResource(R.string.update_install)) }
                    } else {
                        Button(onClick = { updates.launch { Updater.download(app, found) } }) { Text(stringResource(R.string.update_download)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun status(state: UpdateState): String = when (state) {
    is UpdateState.Idle -> {
        val last = Updater.lastCheck(LocalContext.current)
        if (last == 0L) stringResource(R.string.update_never)
        else stringResource(R.string.update_current, DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString())
    }
    is UpdateState.Checking -> stringResource(R.string.update_checking)
    is UpdateState.Available -> stringResource(R.string.update_available, state.release.version)
    is UpdateState.Downloading -> stringResource(R.string.update_downloading, state.release.version, (state.progress * 100).toInt())
    is UpdateState.Ready -> stringResource(R.string.update_ready, state.release.version)
    is UpdateState.Failed -> if (state.release == null) stringResource(R.string.update_check_failed)
    else stringResource(R.string.update_download_failed, state.release.version)
}
