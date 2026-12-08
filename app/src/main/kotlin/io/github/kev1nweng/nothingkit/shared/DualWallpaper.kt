package io.github.kev1nweng.nothingkit.shared

/**
 * Light / dark wallpaper pair ([Features.DUAL_WALLPAPER]): the settings app writes each picture,
 * center-cropped to the display, as a libxposed remote file and bumps [KEY_VERSION] in
 * [ModulePrefs.GROUP]; SystemUI's ImageWallpaper keeps both decoded on the GPU, and the launcher blurs the shown
 * one into Lucent's frosted bitmap.
 */
object DualWallpaper {
    const val FILE_LIGHT = "wallpaper_light.png"
    const val FILE_DARK = "wallpaper_dark.png"

    /** Long, changed whenever either file is written or deleted. */
    const val KEY_VERSION = "dual_wallpaper_version"

    fun file(dark: Boolean) = if (dark) FILE_DARK else FILE_LIGHT

    /**
     * The part of a [bw] × [bh] picture drawn into a [dw] × [dh] surface: centered, cropped to the
     * surface's aspect (how SystemUI's wallpaper engine shows it, and what Lucent's frosted bitmap
     * must be blurred from).
     */
    fun centerCrop(bw: Int, bh: Int, dw: Int, dh: Int): android.graphics.Rect {
        if (dw <= 0 || dh <= 0) return android.graphics.Rect(0, 0, bw, bh)
        val destAspect = dw.toFloat() / dh
        return if (bw.toFloat() / bh > destAspect) {
            val w = (bh * destAspect).toInt()
            android.graphics.Rect((bw - w) / 2, 0, (bw - w) / 2 + w, bh)
        } else {
            val h = (bw / destAspect).toInt()
            android.graphics.Rect(0, (bh - h) / 2, bw, (bh - h) / 2 + h)
        }
    }
}
