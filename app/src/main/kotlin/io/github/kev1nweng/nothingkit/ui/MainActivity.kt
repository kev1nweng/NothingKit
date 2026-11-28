package io.github.kev1nweng.nothingkit.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.nothingkit.ui.theme.NothingKitTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NothingKitTheme {
                val service by FrameworkState.service.collectAsStateWithLifecycle()
                HomeScreen(service) { startActivity(CategoryActivity.intent(this, it)) }
            }
        }
    }
}
