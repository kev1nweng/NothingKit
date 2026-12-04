package io.github.kev1nweng.nothingkit.shared

/**
 * Light / dark wallpaper pair ([Features.DUAL_WALLPAPER]): the settings app writes each picture,
 * center-cropped to the display, as a libxposed remote file and bumps [KEY_VERSION] in
 * [ModulePrefs.GROUP]; SystemUI's ImageWallpaper keeps both decoded on the GPU.
 */
object DualWallpaper {
    const val FILE_LIGHT = "wallpaper_light.png"
    const val FILE_DARK = "wallpaper_dark.png"

    /** Long, changed whenever either file is written or deleted. */
    const val KEY_VERSION = "dual_wallpaper_version"

    fun file(dark: Boolean) = if (dark) FILE_DARK else FILE_LIGHT
}
