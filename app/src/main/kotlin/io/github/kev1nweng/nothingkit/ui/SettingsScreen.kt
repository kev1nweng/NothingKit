package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.launch

/**
 * Two-level settings, Android-Settings style:
 * - home: framework status + one row per category (tap to open, trailing switch = master switch);
 * - category page: main switch on top, then that category's features.
 */
@Composable
fun SettingsScreen(service: XposedService?) {
    val prefs = remember(service) { service?.getRemotePreferences(ModulePrefs.GROUP) }
    val store = remember(prefs) { SettingsStore(prefs) }
    val sections = remember { Features.all.groupBy { it.category }.toSortedMap(compareBy { it.ordinal }) }
    var openName by rememberSaveable { mutableStateOf<String?>(null) }
    val open = openName?.let { Category.valueOf(it) }

    BackHandler(enabled = open != null) { openName = null }

    // Material shared-axis X: forward slides in from the right, back from the left.
    AnimatedContent(
        targetState = open,
        transitionSpec = {
            val forward = targetState != null
            val dir = if (forward) 1 else -1
            (slideInHorizontally(tween(300)) { dir * it / 10 } + fadeIn(tween(300, delayMillis = 60)))
                .togetherWith(slideOutHorizontally(tween(300)) { -dir * it / 10 } + fadeOut(tween(90)))
        },
        label = "settingsNav",
    ) { category ->
        if (category == null) {
            HomePage(service, store, sections.keys.toList(), sections) { openName = it.name }
        } else {
            CategoryPage(category, sections[category].orEmpty(), store) { openName = null }
        }
    }
}

/** Switch values backed by remote preferences, observable from both pages. */
private class SettingsStore(private val prefs: SharedPreferences?) {
    private val values = mutableStateMapOf<String, Boolean>().apply {
        Category.entries.forEach { put(it.masterKey, prefs?.getBoolean(it.masterKey, it.masterDefault) ?: it.masterDefault) }
        Features.all.forEach { put(it.key, prefs?.getBoolean(it.key, it.defaultEnabled) ?: it.defaultEnabled) }
    }

    val editable: Boolean get() = prefs != null

    fun isOn(category: Category) = values[category.masterKey] == true
    fun isOn(feature: Feature) = values[feature.key] == true

    fun set(category: Category, on: Boolean) = write(category.masterKey, on)
    fun set(feature: Feature, on: Boolean) = write(feature.key, on)

    private fun write(key: String, on: Boolean) {
        values[key] = on
        prefs?.edit()?.putBoolean(key, on)?.apply()
    }
}

@DrawableRes
private fun Category.icon(): Int = when (this) {
    Category.LOCKSCREEN -> R.drawable.ic_category_lockscreen
    Category.BOUNCER -> R.drawable.ic_category_bouncer
    Category.NAVIGATION -> R.drawable.ic_category_navigation
    Category.SHADE -> R.drawable.ic_category_shade
    Category.SOUND -> R.drawable.ic_category_sound
    Category.DEBUG -> R.drawable.ic_category_debug
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomePage(
    service: XposedService?,
    store: SettingsStore,
    categories: List<Category>,
    sections: Map<Category, List<Feature>>,
    onOpen: (Category) -> Unit,
) {
    SettingsScaffold(title = "NothingKit", onBack = null) {
        item { StatusCard(service) }
        item { Box(Modifier.height(8.dp)) }
        segmented(categories) { category, shape ->
            CategoryRow(category, sections[category].orEmpty(), store, shape) { onOpen(category) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryPage(category: Category, features: List<Feature>, store: SettingsStore, onBack: () -> Unit) {
    val masterOn = store.isOn(category)
    SettingsScaffold(title = category.title, onBack = onBack) {
        item {
            MainSwitch("使用${category.title}功能", masterOn, store.editable) { store.set(category, it) }
        }
        item { Box(Modifier.height(8.dp)) }
        segmented(features) { feature, shape ->
            FeatureRow(feature, store, enabled = masterOn, shape = shape)
        }
        item {
            Text(
                if (masterOn) "修改开关后需重启对应进程才会生效" else "已关闭，此分类下的功能都不会生效",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScaffold(title: String, onBack: (() -> Unit)?, content: LazyListScope.() -> Unit) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "返回")
                        }
                    }
                },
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
            content = content,
        )
    }
}

/** A Material 3 segmented list: rounded outer corners, small inner corners, 2dp gaps. */
private fun <T> LazyListScope.segmented(items: List<T>, row: @Composable (T, RoundedCornerShape) -> Unit) {
    itemsIndexed(items) { index, item ->
        val outer = 24.dp
        val inner = 4.dp
        val shape = RoundedCornerShape(
            topStart = if (index == 0) outer else inner,
            topEnd = if (index == 0) outer else inner,
            bottomStart = if (index == items.lastIndex) outer else inner,
            bottomEnd = if (index == items.lastIndex) outer else inner,
        )
        Box(Modifier.padding(bottom = if (index == items.lastIndex) 0.dp else 2.dp)) { row(item, shape) }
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

/** Home row: tap opens the category; the switch behind the divider is its master switch. */
@Composable
private fun CategoryRow(
    category: Category,
    features: List<Feature>,
    store: SettingsStore,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    val on = store.isOn(category)
    val enabledCount = features.count { store.isOn(it) }
    val summary = when {
        !on -> "已关闭"
        enabledCount == 0 -> "未开启任何功能"
        else -> "已开启 $enabledCount / ${features.size} 项功能"
    }
    Surface(onClick = onClick, shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
        ListItem(
            leadingContent = {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Icon(
                        painterResource(category.icon()),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(8.dp).size(24.dp),
                    )
                }
            },
            headlineContent = { Text(category.title) },
            supportingContent = { Text(summary) },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    VerticalDivider(Modifier.height(32.dp).padding(end = 16.dp))
                    Switch(checked = on, enabled = store.editable, onCheckedChange = { store.set(category, it) })
                }
            },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        )
    }
}

/** Android-Settings main switch: a filled pill that turns primary when on. */
@Composable
private fun MainSwitch(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        checked = checked,
        onCheckedChange = onChange,
        enabled = enabled,
        shape = RoundedCornerShape(28.dp),
        color = if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (checked) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(start = 24.dp, end = 16.dp, top = 20.dp, bottom = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Switch(checked = checked, enabled = enabled, onCheckedChange = null)
        }
    }
}

@Composable
private fun FeatureRow(feature: Feature, store: SettingsStore, enabled: Boolean, shape: RoundedCornerShape) {
    val on = store.isOn(feature)
    val canToggle = enabled && store.editable
    Surface(
        checked = on,
        onCheckedChange = { store.set(feature, it) },
        enabled = canToggle,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        ListItem(
            headlineContent = { Text(feature.title) },
            supportingContent = { Text(feature.summary) },
            trailingContent = { Switch(checked = on, enabled = canToggle, onCheckedChange = null) },
            colors = ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                headlineColor = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                supportingColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            ),
        )
    }
}
