package io.github.kev1nweng.nothingkit.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.LauncherHealthContract
import io.github.kev1nweng.nothingkit.shared.Packages

/** What the launcher answered: its level, last violation and full report. */
private data class Health(val level: Int, val violation: String, val report: String)

/**
 * Home-page row: the launcher transition director's health (plan §8.3), asked from the launcher
 * when the page shows and on tap; tapping shows the full report.
 */
@Composable
fun LauncherHealthRow() {
    val context = LocalContext.current
    var health by remember { mutableStateOf<Health?>(null) }
    var open by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                health = Health(
                    intent.getIntExtra(LauncherHealthContract.EXTRA_LEVEL, 0),
                    intent.getStringExtra(LauncherHealthContract.EXTRA_VIOLATION).orEmpty(),
                    intent.getStringExtra(LauncherHealthContract.EXTRA_REPORT).orEmpty(),
                )
            }
        }
        context.registerReceiver(receiver, IntentFilter(LauncherHealthContract.ACTION_REPLY), Context.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    // Asked again whenever the page comes back (the launcher may have degraded meanwhile).
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) request(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val h = health
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = {
            request(context)
            if (h != null) open = true
        },
        shape = RoundedCornerShape(24.dp),
        color = scheme.surfaceContainer,
    ) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(start = 16.dp, top = 14.dp, bottom = 14.dp)) {
                Text(stringResource(R.string.health_title), style = MaterialTheme.typography.bodyLarge)
                Text(
                    when {
                        h == null -> stringResource(R.string.health_unknown)
                        h.violation.isNotEmpty() -> stringResource(R.string.health_degraded, h.level)
                        else -> stringResource(R.string.health_ok, h.level)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
            Box(Modifier.fillMaxHeight().aspectRatio(1f), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(
                        when {
                            h == null -> scheme.outline
                            h.violation.isNotEmpty() || h.level < 2 -> scheme.error
                            else -> doneColor()
                        },
                    ),
                )
            }
        }
    }
    if (open && h != null) {
        AlertDialog(
            onDismissRequest = { open = false },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.ok)) } },
            title = { Text(stringResource(R.string.health_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (h.violation.isNotEmpty()) {
                        Text(stringResource(R.string.health_last_violation, h.violation), color = scheme.error, style = MaterialTheme.typography.bodyMedium)
                        Box(Modifier.height(8.dp))
                    }
                    Text(h.report, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            },
        )
    }
}

private fun request(context: Context) {
    runCatching { context.sendBroadcast(Intent(LauncherHealthContract.ACTION_REQUEST).setPackage(Packages.NOTHING_LAUNCHER)) }
}
