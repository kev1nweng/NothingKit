package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import androidx.annotation.DrawableRes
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import io.github.kev1nweng.nothingkit.shared.LockscreenCarrier
import io.github.kev1nweng.nothingkit.shared.RefreshIdle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableStateOf
import kotlin.math.roundToInt
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.material3.Slider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
 * Two-level settings, Android-Settings style, one activity per level so page transitions and
 * predictive back are the platform's own:
 * - home ([MainActivity]): framework status + one row per category (tap to open, trailing
 *   switch = master switch);
 * - category page ([CategoryActivity]): main switch on top, then that category's features.
 */
private val sections: Map<Category, List<Feature>> =
    Features.all.groupBy { it.category }.toSortedMap(compareBy { it.ordinal })

@Composable
fun HomeScreen(
    service: XposedService?,
    analysis: Pair<Int, Int>?,
    onAnalyze: () -> Unit,
    onOpen: (Category) -> Unit,
) {
    val store = rememberStore(service)
    HomePage(service, store, sections.keys.toList(), sections, analysis, onAnalyze, onOpen)
}

@Composable
fun CategoryScreen(service: XposedService?, category: Category, onBack: () -> Unit) {
    val store = rememberStore(service)
    CategoryPage(service, category, sections[category].orEmpty(), store, onBack)
}

@Composable
private fun rememberStore(service: XposedService?): SettingsStore {
    val prefs = remember(service) { service?.getRemotePreferences(ModulePrefs.GROUP) }
    return remember(prefs) { SettingsStore.of(prefs) }
}

/** Switch values backed by remote preferences, observable from both pages. */
private class SettingsStore private constructor(private val prefs: SharedPreferences?) {
    companion object {
        private var shared: SettingsStore? = null

        /** One store per preferences object, shared by both activities so counts stay current. */
        fun of(prefs: SharedPreferences?): SettingsStore =
            shared?.takeIf { it.prefs === prefs } ?: SettingsStore(prefs).also { if (prefs != null) shared = it }
    }

    private val values = mutableStateMapOf<String, Boolean>().apply {
        Category.entries.forEach { put(it.masterKey, prefs?.getBoolean(it.masterKey, it.masterDefault) ?: it.masterDefault) }
        Features.all.forEach { put(it.key, prefs?.getBoolean(it.key, it.defaultEnabled) ?: it.defaultEnabled) }
    }

    val editable: Boolean get() = prefs != null

    fun isOn(category: Category) = values[category.masterKey] == true
    fun isOn(feature: Feature) = values[feature.key] == true

    fun set(category: Category, on: Boolean) = write(category.masterKey, on)
    fun set(feature: Feature, on: Boolean) = write(feature.key, on)

    fun getString(key: String): String = prefs?.getString(key, "").orEmpty()
    fun putString(key: String, value: String) {
        prefs?.edit()?.putString(key, value)?.apply()
    }

    fun getInt(key: String, default: Int): Int = prefs?.getInt(key, default) ?: default
    fun putInt(key: String, value: Int) {
        prefs?.edit()?.putInt(key, value)?.apply()
    }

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
    Category.LAUNCHER -> R.drawable.ic_category_launcher
    Category.WALLPAPER -> R.drawable.ic_category_wallpaper
    Category.DISPLAY -> R.drawable.ic_category_display
    Category.SOUND -> R.drawable.ic_category_sound
    Category.FONT -> R.drawable.ic_category_font
    Category.DEBUG -> R.drawable.ic_category_debug
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomePage(
    service: XposedService?,
    store: SettingsStore,
    categories: List<Category>,
    sections: Map<Category, List<Feature>>,
    analysis: Pair<Int, Int>?,
    onAnalyze: () -> Unit,
    onOpen: (Category) -> Unit,
) {
    SettingsScaffold(title = "NothingKit", onBack = null) {
        item { StatusCard(service) }
        item { Box(Modifier.height(8.dp)) }
        if (analysis != null) {
            item { AnalysisRow(analysis, onAnalyze) }
            item { Box(Modifier.height(8.dp)) }
        }
        item { UpdateRow() }
        item { Box(Modifier.height(8.dp)) }
        item { LauncherHealthRow() }
        item { Box(Modifier.height(8.dp)) }
        segmented(categories) { category, shape ->
            CategoryRow(category, sections[category].orEmpty(), store, shape) { onOpen(category) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryPage(service: XposedService?, category: Category, features: List<Feature>, store: SettingsStore, onBack: () -> Unit) {
    val masterOn = store.isOn(category)
    SettingsScaffold(title = stringResource(category.title), onBack = onBack) {
        item {
            MainSwitch(stringResource(R.string.category_main_switch, stringResource(category.title)), masterOn, store.editable) { store.set(category, it) }
        }
        item { Box(Modifier.height(8.dp)) }
        segmented(features) { feature, shape ->
            FeatureRow(feature, store, enabled = masterOn, shape = shape)
        }
        if (category == Category.LOCKSCREEN) {
            item { Box(Modifier.height(8.dp)) }
            item { CarrierTextField(store, enabled = masterOn && store.editable && store.isOn(Features.LOCKSCREEN_CARRIER_TEXT)) }
        }
        if (category == Category.WALLPAPER) {
            item { Box(Modifier.height(8.dp)) }
            item { DualWallpaperPicker(service, enabled = masterOn && store.isOn(Features.DUAL_WALLPAPER)) }
        }
        if (category == Category.DISPLAY) {
            item { Box(Modifier.height(8.dp)) }
            item { RefreshIdleSlider(store, enabled = masterOn && store.editable && store.isOn(Features.REFRESH_IDLE_TIMEOUT)) }
        }
        item {
            Text(
                stringResource(if (masterOn) R.string.category_restart_hint else R.string.category_off_hint),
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
    val context = LocalContext.current
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                        }
                    }
                },
                actions = {
                    TextButton(onClick = {
                        scope.launch {
                            val ok = RootShell.restart(Packages.APPS)
                            snackbar.showSnackbar(context.getString(if (ok) R.string.restart_scope_done else R.string.restart_scope_failed))
                        }
                    }) { Text(stringResource(R.string.restart_scope)) }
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

/**
 * Framework status: a header (state icon, title, module version) and, when active, tiles for the
 * framework, its API level and the module version.
 */
@Composable
private fun StatusCard(service: XposedService?) {
    val active = service != null
    val scheme = MaterialTheme.colorScheme
    val container = if (active) scheme.primaryContainer else scheme.errorContainer
    val content = if (active) scheme.onPrimaryContainer else scheme.onErrorContainer
    // The card's own colors inverted: always contrasted, even with monochrome dynamic palettes
    // where primary is close to primaryContainer.
    val badge = content
    val onBadge = container
    Surface(shape = RoundedCornerShape(28.dp), color = container, contentColor = content, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = badge, contentColor = onBadge, modifier = Modifier.size(48.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painterResource(if (active) R.drawable.ic_check else R.drawable.ic_priority_high),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Column(Modifier.padding(start = 16.dp)) {
                    Text(
                        stringResource(if (active) R.string.status_active else R.string.status_inactive),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        stringResource(if (active) R.string.status_active_summary else R.string.status_inactive_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = content.copy(alpha = 0.8f),
                    )
                }
            }
            if (service != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // frameworkVersion is e.g. "2.2 (3080) 88f8e1fa-JingMatrix-Vector".
                    val version = service.frameworkVersion.substringBefore(' ')
                    StatusTile(stringResource(R.string.status_framework), "${service.frameworkName} $version", content, Modifier.weight(1.4f))
                    StatusTile(stringResource(R.string.status_api), service.apiVersion.toString(), content, Modifier.weight(1f))
                    StatusTile(stringResource(R.string.status_module), BuildConfig.VERSION_NAME, content, Modifier.weight(1f))
                }
            } else {
                Text(stringResource(R.string.status_module_version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun StatusTile(label: String, value: String, content: Color, modifier: Modifier) {
    Surface(shape = RoundedCornerShape(16.dp), color = content.copy(alpha = 0.08f), modifier = modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = content.copy(alpha = 0.7f), maxLines = 1)
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
        !on -> stringResource(R.string.category_off)
        enabledCount == 0 -> stringResource(R.string.category_none)
        else -> stringResource(R.string.category_count, enabledCount, features.size)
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
            headlineContent = { Text(stringResource(category.title)) },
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
            headlineContent = { Text(stringResource(feature.title)) },
            supportingContent = { Text(stringResource(feature.summary)) },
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

/** [Features.LOCKSCREEN_CARRIER_TEXT]'s text; SystemUI picks each change up at once. */
@Composable
private fun CarrierTextField(store: SettingsStore, enabled: Boolean) {
    var text by remember { mutableStateOf(store.getString(LockscreenCarrier.KEY_TEXT)) }
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            OutlinedTextField(
                value = text,
                onValueChange = {
                    val v = it.replace("\n", "").take(LockscreenCarrier.MAX_LENGTH)
                    text = v
                    store.putString(LockscreenCarrier.KEY_TEXT, v)
                },
                label = { Text(stringResource(R.string.lockscreen_carrier_text_label)) },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.lockscreen_carrier_text_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

/** [Features.REFRESH_IDLE_TIMEOUT]'s timeout; system_server picks a change up at once. */
@Composable
private fun RefreshIdleSlider(store: SettingsStore, enabled: Boolean) {
    var ms by remember { mutableFloatStateOf(RefreshIdle.clamp(store.getInt(RefreshIdle.KEY_MS, RefreshIdle.DEFAULT_MS)).toFloat()) }
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.refresh_idle_timeout_label),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                )
                Text(
                    stringResource(R.string.refresh_idle_timeout_value, ms.roundToInt()),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f),
                )
            }
            Slider(
                value = ms,
                onValueChange = { ms = it },
                onValueChangeFinished = { store.putInt(RefreshIdle.KEY_MS, ms.roundToInt()) },
                valueRange = RefreshIdle.MIN_MS.toFloat()..RefreshIdle.MAX_MS.toFloat(),
                steps = (RefreshIdle.MAX_MS - RefreshIdle.MIN_MS) / RefreshIdle.STEP_MS - 1,
                enabled = enabled,
            )
            Text(
                stringResource(R.string.refresh_idle_timeout_hint, RefreshIdle.DEFAULT_MS),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
            )
        }
    }
}
