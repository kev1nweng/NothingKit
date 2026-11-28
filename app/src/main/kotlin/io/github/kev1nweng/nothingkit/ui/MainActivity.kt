package io.github.kev1nweng.nothingkit.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.libxposed.service.XposedService

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                val service by FrameworkState.service.collectAsStateWithLifecycle()
                SettingsScreen(service)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(service: XposedService?) {
    Scaffold(topBar = { TopAppBar(title = { Text("NothingKit") }) }) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { StatusCard(service) }
            items(Features.all, key = { it.key }) { feature ->
                FeatureRow(feature, service)
            }
        }
    }
}

@Composable
private fun StatusCard(service: XposedService?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (service == null) {
                Text("Framework not connected", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Enable NothingKit in LSPosed 2 / Vector, then reopen this app.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text("Active", style = MaterialTheme.typography.titleMedium)
                Text(
                    "${service.frameworkName} ${service.frameworkVersion} · API ${service.apiVersion}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("Scope: ${service.scope.joinToString()}", style = MaterialTheme.typography.bodySmall)
            }
            Text("Module ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun FeatureRow(feature: Feature, service: XposedService?) {
    val prefs = remember(service) { service?.getRemotePreferences(ModulePrefs.GROUP) }
    var checked by remember(prefs) {
        mutableStateOf(prefs?.getBoolean(feature.key, feature.defaultEnabled) ?: feature.defaultEnabled)
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(feature.title, style = MaterialTheme.typography.titleMedium)
                Text(feature.summary, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Restart ${feature.targets.joinToString()} to apply",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = checked,
                enabled = prefs != null,
                onCheckedChange = {
                    checked = it
                    prefs?.edit()?.putBoolean(feature.key, it)?.apply()
                },
            )
        }
    }
}
