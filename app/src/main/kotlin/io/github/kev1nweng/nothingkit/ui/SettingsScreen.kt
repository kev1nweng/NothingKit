package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.PathEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.CancellationException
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
    val nav = remember { SeekableTransitionState(openName) }
    val scope = rememberCoroutineScope()
    val pages = rememberSaveableStateHolder()
    var backGesture by remember { mutableStateOf(false) }

    LaunchedEffect(openName) {
        if (nav.targetState != openName) {
            // Compose and draw the incoming page at fraction 0 before the clock starts: building
            // it takes a few frames, which would otherwise eat the fast first part of the curve.
            nav.seekTo(0f, openName)
            withFrameNanos {}
            withFrameNanos {}
        }
        nav.animateTo(openName)
        backGesture = false
    }

    // Predictive back: the page follows the back gesture and settles when it is released.
    PredictiveBackHandler(enabled = openName != null) { events ->
        backGesture = true
        try {
            events.collect { nav.seekTo(it.progress, targetState = null) }
            openName = null
        } catch (e: CancellationException) {
            val current = openName
            scope.launch {
                nav.animateTo(current)
                backGesture = false
            }
            throw e
        }
    }

    // The platform's activity transition (activity_open_* / activity_close_*): the page on top
    // turns opaque in 83ms while both pages slide 10% with fast_out_extra_slow_in over 450ms.
    rememberTransition(nav, label = "settingsNav").AnimatedContent(
        transitionSpec = {
            val slide = tween<IntOffset>(PAGE_MS, easing = FastOutExtraSlowIn)
            if (backGesture) {
                // Seeked by the finger: linear, the page shrinks and fades only near the end.
                val linear = tween<IntOffset>(PAGE_MS, easing = LinearEasing)
                (slideInHorizontally(linear) { -it / 10 })
                    .togetherWith(
                        slideOutHorizontally(linear) { it / 10 } +
                            scaleOut(tween(PAGE_MS, easing = LinearEasing), targetScale = 0.9f) +
                            fadeOut(keyframes { durationMillis = PAGE_MS; 1f at PAGE_MS * 6 / 10 }),
                    )
                    .apply { targetContentZIndex = -1f }
            } else if (targetState != null) {
                (slideInHorizontally(slide) { it / 10 } + fadeIn(tween(83, 50, LinearEasing)))
                    .togetherWith(slideOutHorizontally(slide) { -it / 10 })
            } else {
                (slideInHorizontally(slide) { -it / 10 })
                    .togetherWith(slideOutHorizontally(slide) { it / 10 } + fadeOut(tween(83, 35, LinearEasing)))
                    .apply { targetContentZIndex = -1f }
            }
        },
    ) { name ->
        pages.SaveableStateProvider(name ?: "home") {
            val category = name?.let { Category.valueOf(it) }
            if (category == null) {
                HomePage(service, store, sections.keys.toList(), sections) { openName = it.name }
            } else {
                CategoryPage(category, sections[category].orEmpty(), store) { openName = null }
            }
        }
    }
}

private const val PAGE_MS = 450

/** The platform's `fast_out_extra_slow_in` (Material emphasized). */
private val FastOutExtraSlowIn: Easing = PathEasing(
    Path().apply {
        moveTo(0f, 0f)
        cubicTo(0.05f, 0f, 0.133333f, 0.06f, 0.166666f, 0.4f)
        cubicTo(0.208333f, 0.82f, 0.25f, 1f, 1f, 1f)
    },
)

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
                        if (active) "已激活" else "未激活",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        if (active) "模块已在 Vector / LSPosed 2 中启用" else "请在 Vector / LSPosed 2 中启用 NothingKit",
                        style = MaterialTheme.typography.bodyMedium,
                        color = content.copy(alpha = 0.8f),
                    )
                }
            }
            if (service != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // frameworkVersion is e.g. "2.2 (3080) 88f8e1fa-JingMatrix-Vector".
                    val version = service.frameworkVersion.substringBefore(' ')
                    StatusTile("框架", "${service.frameworkName} $version", content, Modifier.weight(1.4f))
                    StatusTile("API 级别", service.apiVersion.toString(), content, Modifier.weight(1f))
                    StatusTile("模块", BuildConfig.VERSION_NAME, content, Modifier.weight(1f))
                }
            } else {
                Text("模块版本 ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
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
