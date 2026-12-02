package io.github.kev1nweng.nothingkit.shared

/**
 * System fonts the `ksu-sarasa-font` KernelSU module installs, chosen from Nothing's default-font
 * dialog.
 *
 * The font files live in [DIR], labelled like system fonts, because every app process mmaps them
 * by path (module mounts are unmounted in non-root apps). The choice lives in [PROP]: Settings
 * (`system_app`) may write `persist.sys.*`, and the module reads it before zygote starts.
 */
object CustomFonts {
    const val PROP = "persist.sys.nk_font"
    const val DIR = "/data/fonts/nothingkit"

    /** One choice: [value] is written to [PROP]; [preview] is the file the dialog's card draws with. */
    class Choice(val value: String, private val en: String, private val zh: String, val preview: String) {
        val displayName get() = HostText.pick(en, zh)
    }

    /** Sarasa Gothic SC for everything. */
    val SARASA = Choice("sarasa", "Sarasa Gothic", "更纱黑体", "$DIR/SarasaGothicSC-Regular.ttf")

    /** Geist Serif (Regular plus derived weights) for Latin, Noto Serif SC for Chinese. */
    val VELLUM = Choice("vellum", "Vellum", "素笺", "$DIR/GeistSerif-Regular.ttf")

    val ALL = listOf(SARASA, VELLUM)
}
