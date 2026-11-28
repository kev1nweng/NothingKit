package io.github.kev1nweng.nothingkit.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.ui.theme.NothingKitTheme

/** A category's page, as its own activity so opening and (predictive) back use the platform's transitions. */
class CategoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val category = intent.getStringExtra(EXTRA_CATEGORY)
            ?.let { name -> Category.entries.firstOrNull { it.name == name } }
        if (category == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        setContent {
            NothingKitTheme {
                val service by FrameworkState.service.collectAsStateWithLifecycle()
                CategoryScreen(service, category) { finish() }
            }
        }
    }

    companion object {
        private const val EXTRA_CATEGORY = "category"

        fun intent(context: Context, category: Category): Intent =
            Intent(context, CategoryActivity::class.java).putExtra(EXTRA_CATEGORY, category.name)
    }
}
