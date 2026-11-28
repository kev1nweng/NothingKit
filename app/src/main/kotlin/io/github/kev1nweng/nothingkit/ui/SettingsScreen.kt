package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(service: XposedService?) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val prefs = remember(service) { service?.getRemotePreferences(ModulePrefs.GROUP) }
    val sections = remember { Features.all.groupBy { it.category }.toSortedMap(compareBy { it.ordinal }) }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("NothingKit") },
                actions = {
                    TextButton(onClick = {
                        scope.launch {
                            val ok = RootShell.restart(Packages.SYSTEM_UI)
                            snackbar.showSnackbar(if (ok) "已重启 SystemUI" else "重启失败：需要 root 授权")
                        }
                    }) { Text("重启 SystemUI") }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { StatusCard(service) }
            sections.forEach { (category, features) ->
                item(key = category.name) { SectionHeader(category) }
                item(key = "${category.name}-items") { FeatureGroup(features, prefs) }
            }
            item {
                Text(
                    "修改开关后需重启对应进程才会生效",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusCard(service: XposedService?) {
    val active = service != null
    val colors = if (active) {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    } else {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), colors = colors) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (active) "已激活" else "未激活", style = MaterialTheme.typography.titleLarge)
            if (service != null) {
                Text(
                    "${service.frameworkName} ${service.frameworkVersion} · API ${service.apiVersion}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text("请在 Vector / LSPosed 2 中启用 NothingKit", style = MaterialTheme.typography.bodyMedium)
            }
            Text("模块版本 ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SectionHeader(category: Category) {
    Text(
        category.title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun FeatureGroup(features: List<Feature>, prefs: SharedPreferences?) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            features.forEachIndexed { index, feature ->
                if (index > 0) {
                    HorizontalDivider(
                        Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                FeatureRow(feature, prefs)
            }
        }
    }
}

@Composable
private fun FeatureRow(feature: Feature, prefs: SharedPreferences?) {
    var checked by remember(prefs) {
        mutableStateOf(prefs?.getBoolean(feature.key, feature.defaultEnabled) ?: feature.defaultEnabled)
    }
    val toggle: (Boolean) -> Unit = {
        checked = it
        prefs?.edit()?.putBoolean(feature.key, it)?.apply()
    }
    ListItem(
        headlineContent = { Text(feature.title) },
        supportingContent = { Text(feature.summary) },
        trailingContent = { Switch(checked = checked, enabled = prefs != null, onCheckedChange = toggle) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    )
}
