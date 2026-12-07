package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.ui.DexInit.State
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import io.github.kev1nweng.nothingkit.xposed.dex.DexQuery
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val packageTitles = mapOf(
    Packages.NOTHING_LAUNCHER to R.string.pkg_launcher,
    Packages.SETTINGS to R.string.pkg_settings,
    Packages.SYSTEM_UI to R.string.pkg_systemui,
    Packages.SYSTEM to R.string.pkg_system,
)

@Composable
private fun packageTitle(pkg: String) = packageTitles[pkg]?.let { stringResource(it) } ?: pkg

/**
 * Start-up analysis ([DexInit]): every hook target of every [DexQuery] is a cell, grouped by app;
 * grey while waiting, a pulsing sweep while its query runs, then green or red, rippling across
 * the query's cells. Tap a cell for what was found (dex descriptor) or why it failed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InitScreen(prefs: SharedPreferences, @StringRes reason: Int, onDone: () -> Unit) {
    val reason = remember { reason } // stays during the exit transition, when the caller clears it
    val context = LocalContext.current
    // On first run, hooked processes started before the results existed: only a reboot gives
    // every one of them the analyzed targets.
    val requireReboot = reason == R.string.init_reason_first
    var rebootFailed by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val states = remember { mutableStateMapOf<String, State>() }
    val results = remember { mutableStateMapOf<String, Map<String, String>>() }
    val errors = remember { mutableStateMapOf<String, String>() }
    var current by remember { mutableStateOf<DexQuery?>(null) }
    var selected by remember { mutableStateOf<Pair<DexQuery, String>?>(null) }
    var finished by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        delay(350) // let the grid settle in before the first query lights up
        DexInit.run(context, prefs) { q, state, found, error ->
            states[q.id] = state
            if (state == State.Running) current = q
            found?.let { results[q.id] = it }
            error?.let { errors[q.id] = it }
        }
        current = null
        finished = true
    }
    val total = DexQueries.all.sumOf { it.outputs.size }
    val done = DexQueries.all.filter { states[it.id] == State.Done }.sumOf { it.outputs.size }
    val failed = DexQueries.all.filter { states[it.id] == State.Failed }.sumOf { it.outputs.size }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        ) {
            Spacer(Modifier.height(48.dp))
            Text("NothingKit · DexKit", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            AnimatedContent(
                targetState = when {
                    !finished -> R.string.init_title_running
                    failed == 0 -> R.string.init_title_done
                    else -> R.string.init_title_failed
                },
                transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) },
                label = "title",
            ) { Text(stringResource(it), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.height(6.dp))
            Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(28.dp))

            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    "${done + failed}",
                    style = MaterialTheme.typography.displayMedium.copy(fontFamily = FontFamily.Monospace),
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    " / $total",
                    style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(bottom = 8.dp)) {
                    Legend(doneColor(), stringResource(R.string.init_passed, done))
                    Legend(MaterialTheme.colorScheme.error, stringResource(R.string.init_failed, failed))
                }
            }
            val progress by animateFloatAsState((done + failed) / total.toFloat(), tween(400, easing = FastOutSlowInEasing), label = "progress")
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            Spacer(Modifier.height(24.dp))

            var index = 0
            for ((pkg, queries) in DexQueries.all.groupBy { it.packageName }) {
                Text(
                    packageTitle(pkg),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(pkg, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.height(10.dp))
                androidx.compose.foundation.layout.BoxWithConstraints {
                // Fixed columns: a weighted last row would stretch its cells.
                // Minus a hair: rounding must not push the last column onto the next row.
                val cellWidth = (maxWidth - CELL_GAP * (COLUMNS - 1)) / COLUMNS - 0.5.dp
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(CELL_GAP),
                    verticalArrangement = Arrangement.spacedBy(CELL_GAP),
                    maxItemsInEachRow = COLUMNS,
                ) {
                    for (q in queries) {
                        q.outputs.forEachIndexed { i, output ->
                            Cell(
                                label = output,
                                state = states[q.id] ?: State.Waiting,
                                ripple = i,
                                appear = index++,
                                selected = selected?.let { it.first == q && it.second == output } == true,
                                modifier = Modifier.width(cellWidth),
                            ) { selected = q to output }
                        }
                    }
                }
                }
                Spacer(Modifier.height(22.dp))
            }

            Detail(selected, current, results, errors)
            Spacer(Modifier.height(20.dp))
            Spacer(Modifier.height(16.dp))
        }
        // Pinned below the scrolling grid.
        Column(Modifier.padding(horizontal = 24.dp, vertical = 16.dp)) {
            // Always there; loading until the analysis ends, so it is read rather than skipped.
            Button(
                onClick = {
                    if (!requireReboot) onDone()
                    else scope.launch { if (!RootShell.run("reboot")) rebootFailed = true }
                },
                enabled = finished,
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                AnimatedContent(finished, label = "enter") { ready ->
                    if (ready) {
                        Text(stringResource(if (requireReboot) R.string.init_reboot else R.string.init_enter))
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                            Spacer(Modifier.width(12.dp))
                            Text(stringResource(R.string.init_analyzing))
                        }
                    }
                }
            }
            AnimatedVisibility(finished && requireReboot) {
                Column {
                    Text(
                        stringResource(if (rebootFailed) R.string.init_reboot_failed else R.string.init_reboot_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (rebootFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    // Without root there is no reboot from here; don't lock the user out.
                    AnimatedVisibility(rebootFailed) {
                        TextButton(onClick = onDone) { Text(stringResource(R.string.init_reboot_later)) }
                    }
                }
            }
            AnimatedVisibility(finished && failed > 0) {
                Text(
                    stringResource(R.string.init_failed_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
        }
    }
}

private const val COLUMNS = 4
private val CELL_GAP = 6.dp

@Composable
internal fun doneColor() = if (isSystemInDarkTheme()) Color(0xFF4CD787) else Color(0xFF1E9E54)

@Composable
private fun Legend(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One hook target, Nothing-style: a hairline tile, a flat tint and a square status LED, no gloss
 * or bounce. Waiting is a dim LED, running blinks on a hard step, done / failed tint the tile and
 * light the LED; [ripple] steps the change across a query's tiles, [appear] the grid's entrance.
 */
@Composable
private fun Cell(
    label: String,
    state: State,
    ripple: Int,
    appear: Int,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val green = doneColor()
    val red = scheme.error
    val settled = state == State.Done || state == State.Failed
    val accent = when (state) {
        State.Done -> green
        State.Failed -> red
        State.Running -> scheme.onSurface
        State.Waiting -> scheme.onSurface.copy(alpha = 0.22f)
    }
    val step = tween<Color>(140, delayMillis = if (settled) ripple * 40 else 0, easing = LinearEasing)
    val led by animateColorAsState(accent, step, label = "led")
    val fill by animateColorAsState(
        if (settled) accent.copy(alpha = 0.12f) else scheme.onSurface.copy(alpha = 0.03f), step, label = "fill",
    )
    val line by animateColorAsState(
        when {
            selected -> scheme.onSurface
            settled -> accent.copy(alpha = 0.55f)
            state == State.Running -> scheme.onSurface.copy(alpha = 0.6f)
            else -> scheme.onSurface.copy(alpha = 0.14f)
        },
        step, label = "line",
    )
    val text by animateColorAsState(if (settled) accent else scheme.onSurfaceVariant, step, label = "text")

    val shown = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(appear * 14L)
        shown.animateTo(1f, tween(160, easing = LinearEasing))
    }
    // Hard 2-step blink, like a status light; no easing in between.
    val blink = rememberInfiniteTransition(label = "blink")
    val phase by blink.animateFloat(0f, 1f, infiniteRepeatable(tween(700, easing = LinearEasing)), label = "phase")
    val ledAlpha = if (state == State.Running && phase >= 0.5f) 0.15f else 1f
    val shape = RoundedCornerShape(6.dp)

    Box(
        modifier
            .height(58.dp)
            .graphicsLayer { alpha = shown.value }
            .clip(shape)
            .background(fill)
            .border(1.dp, line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
    ) {
        Box(
            Modifier.align(Alignment.TopEnd).size(6.dp)
                .graphicsLayer { alpha = ledAlpha }
                .background(led),
        )
        Text(
            label.uppercase(),
            fontSize = 9.sp,
            lineHeight = 11.sp,
            letterSpacing = 0.6.sp,
            fontFamily = FontFamily.Monospace,
            color = text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    }
}

/** What the selected cell found, or the running query. */
@Composable
private fun Detail(
    selected: Pair<DexQuery, String>?,
    current: DexQuery?,
    results: Map<String, Map<String, String>>,
    errors: Map<String, String>,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            val (q, output) = selected ?: (current to null)
            if (q == null) {
                Text(stringResource(R.string.init_tap_hint), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                return@Column
            }
            Text(
                listOfNotNull(packageTitle(q.packageName), stringResource(q.title), output).joinToString(" · "),
                style = MaterialTheme.typography.titleSmall,
            )
            Spacer(Modifier.height(6.dp))
            val error = errors[q.id]
            val text = when {
                error != null -> error
                output != null -> results[q.id]?.get(output) ?: stringResource(R.string.init_waiting)
                else -> stringResource(R.string.init_analyzing)
            }
            Text(
                text,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = if (error != null) scheme.error else scheme.onSurfaceVariant,
            )
        }
    }
}

/** Home-page row: last analysis result and a way to run it again. */
@Composable
fun AnalysisRow(summary: Pair<Int, Int>, onClick: () -> Unit) {
    val (passed, total) = summary
    val scheme = MaterialTheme.colorScheme
    Surface(onClick = onClick, shape = RoundedCornerShape(24.dp), color = scheme.surfaceContainer) {
        // The dot sits in a square as tall as the row, so its gaps to the top, bottom and right match.
        Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(start = 16.dp, top = 14.dp, bottom = 14.dp)) {
                Text(stringResource(R.string.analysis_title), style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (passed == total) stringResource(R.string.analysis_all, total) else stringResource(R.string.analysis_some, passed, total),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
            Box(Modifier.fillMaxHeight().aspectRatio(1f), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(10.dp).clip(RoundedCornerShape(3.dp))
                        .background(if (passed == total) doneColor() else scheme.error),
                )
            }
        }
    }
}
