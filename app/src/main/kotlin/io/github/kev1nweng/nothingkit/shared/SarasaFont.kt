package io.github.kev1nweng.nothingkit.shared

/**
 * Sarasa Gothic SC as a system font, shared by the Settings and system_server hooks.
 *
 * The font files are installed by the `ksu-sarasa-font` KernelSU module into [DIR], labelled
 * `font_data_file` like updatable system fonts, because every app process mmaps them by path
 * (module mounts are unmounted in non-root apps). The choice lives in [PROP]: Settings
 * (`system_app`) may write `persist.sys.*`, and system_server can read it at boot.
 */
object SarasaFont {
    const val PROP = "persist.sys.nk_font"
    const val VALUE = "sarasa"
    const val DIR = "/data/fonts/nothingkit"
    const val DISPLAY_NAME = "Sarasa Gothic"

    /** File stem, weight, italic. */
    val FILES: List<Triple<String, Int, Boolean>> = listOf(
        Triple("SarasaGothicSC-ExtraLight", 200, false),
        Triple("SarasaGothicSC-ExtraLightItalic", 200, true),
        Triple("SarasaGothicSC-Light", 300, false),
        Triple("SarasaGothicSC-LightItalic", 300, true),
        Triple("SarasaGothicSC-Regular", 400, false),
        Triple("SarasaGothicSC-Italic", 400, true),
        Triple("SarasaGothicSC-SemiBold", 600, false),
        Triple("SarasaGothicSC-SemiBoldItalic", 600, true),
        Triple("SarasaGothicSC-Bold", 700, false),
        Triple("SarasaGothicSC-BoldItalic", 700, true),
    )

    const val REGULAR = "$DIR/SarasaGothicSC-Regular.ttf"
}
