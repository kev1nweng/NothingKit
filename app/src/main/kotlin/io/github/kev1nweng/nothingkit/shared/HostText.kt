package io.github.kev1nweng.nothingkit.shared

import java.util.Locale

/**
 * Text the hooks show inside other apps (Nothing Settings), where the module's own string
 * resources aren't loaded: Chinese when the system language is Chinese, else English.
 */
object HostText {
    fun pick(en: String, zh: String): String = if (Locale.getDefault().language == "zh") zh else en
}
