package io.github.kev1nweng.nothingkit.shared

/**
 * Metadata shared by the settings UI (module app process) and the hooks
 * (injected into target processes). Keep this file free of Xposed and UI imports.
 */
data class Feature(
    /** Remote-preferences key; also used as a stable id. Never rename once shipped. */
    val key: String,
    val category: Category,
    val title: String,
    val summary: String,
    /** Packages whose process this feature hooks. Must also be in META-INF/xposed/scope.list. */
    val targets: Set<String>,
    val defaultEnabled: Boolean = false,
)

enum class Category(val title: String) {
    LOCKSCREEN("锁屏"),
    DEBUG("调试"),
}

object Packages {
    const val SYSTEM_UI = "com.android.systemui"
    const val NOTHING_LAUNCHER = "com.nothing.launcher"
}

object ModulePrefs {
    /** Remote-preferences group written by the app and read by the hooks. */
    const val GROUP = "nothingkit"
}

object Features {
    val LOCKSCREEN_MEDIA_STYLE = Feature(
        key = "lockscreen_media_style",
        category = Category.LOCKSCREEN,
        title = "锁屏媒体播放器样式优化",
        summary = "加大媒体播放器与上方小组件、下方通知之间的间距，与小组件网格的行距保持一致",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_SHORTCUT_SPACING = Feature(
        key = "lockscreen_shortcut_spacing",
        category = Category.LOCKSCREEN,
        title = "统一锁屏快捷按钮边距",
        summary = "让手电筒和相机按钮到屏幕底部的距离与到屏幕两侧的距离相同",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_HIDE_NAV_HANDLE = Feature(
        key = "lockscreen_hide_nav_handle",
        category = Category.LOCKSCREEN,
        title = "锁屏隐藏小白条",
        summary = "在锁屏界面隐藏手势导航条（上滑手势不受影响），并把底部提示文字下移到指纹与屏幕底边的正中间",
        targets = setOf(Packages.SYSTEM_UI, Packages.NOTHING_LAUNCHER),
    )

    val DEBUG_PROBE = Feature(
        key = "debug_probe",
        category = Category.DEBUG,
        title = "注入探针",
        summary = "SystemUI 启动时写一条日志，用来确认模块已注入",
        targets = setOf(Packages.SYSTEM_UI),
    )

    /** Order here is the order shown in the settings screen (grouped by category). */
    val all: List<Feature> = listOf(
        LOCKSCREEN_MEDIA_STYLE,
        LOCKSCREEN_SHORTCUT_SPACING,
        LOCKSCREEN_HIDE_NAV_HANDLE,
        DEBUG_PROBE,
    )
}
