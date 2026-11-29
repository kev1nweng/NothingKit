package io.github.kev1nweng.nothingkit.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.ui.theme.NothingKitTheme
import io.github.kev1nweng.nothingkit.xposed.dex.DexCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NothingKitTheme {
                val service by FrameworkState.service.collectAsStateWithLifecycle()
                val dexPrefs = remember(service) { service?.getRemotePreferences(DexCache.GROUP) }
                // Start-up analysis when a target app or the system changed since the last one.
                var initReason by rememberSaveable { mutableStateOf<Int?>(null) }
                var checked by rememberSaveable { mutableStateOf(false) }
                var summaryTick by remember { mutableStateOf(0) }
                LaunchedEffect(dexPrefs) {
                    if (dexPrefs != null && !checked) {
                        initReason = withContext(Dispatchers.IO) { DexInit.reason(this@MainActivity, dexPrefs) }
                        checked = true
                    }
                }
                val prefs = dexPrefs
                AnimatedContent(
                    targetState = initReason != null && prefs != null,
                    // Material shared axis Z (forward): the init page grows past the viewer and fades, home
                    // rises from 85% as it fades in, both on the emphasized easing.
                    transitionSpec = {
                        val emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
                        (fadeIn(tween(250, delayMillis = 100, easing = LinearOutSlowInEasing)) +
                            scaleIn(tween(500, easing = emphasized), initialScale = 0.85f)) togetherWith
                            (fadeOut(tween(100, easing = FastOutLinearInEasing)) +
                                scaleOut(tween(500, easing = emphasized), targetScale = 1.1f))
                    },
                    label = "init",
                ) { init ->
                    if (init && prefs != null) {
                        InitScreen(prefs, initReason ?: R.string.init_reason_manual) {
                            initReason = null
                            summaryTick++
                        }
                    } else {
                        val summary = remember(prefs, summaryTick) { prefs?.let { DexInit.summary(this@MainActivity, it) } }
                        HomeScreen(
                            service,
                            analysis = summary,
                            onAnalyze = { initReason = R.string.init_reason_manual },
                        ) { startActivity(CategoryActivity.intent(this@MainActivity, it)) }
                    }
                }
            }
        }
    }
}
