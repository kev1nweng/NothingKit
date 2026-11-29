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
    BOUNCER("密码界面"),
    NAVIGATION("导航"),
    SHADE("快捷设置"),
    SOUND("声音"),
    FONT("字体"),
    DEBUG("调试"),
    ;

    /**
     * Remote-preferences key of this category's master switch. A feature is active only when
     * both its own switch and its category's master switch are on. Never rename once shipped.
     */
    val masterKey: String get() = "category_${name.lowercase()}"

    /** On by default, so adding the master switch doesn't change anyone's existing setup. */
    val masterDefault: Boolean get() = true
}

object Packages {
    const val SYSTEM_UI = "com.android.systemui"
    const val NOTHING_LAUNCHER = "com.nothing.launcher"
    const val SETTINGS = "com.android.settings"

    /** system_server; the libxposed scope name of the system framework. */
    const val SYSTEM = "system"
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

    val LOCKSCREEN_WAKE_ANIMATION = Feature(
        key = "lockscreen_wake_animation",
        category = Category.LOCKSCREEN,
        title = "亮屏 / 熄屏动画优化",
        summary = "亮屏时锁屏元素以 500ms easeOutExpo 上浮并淡入，熄屏时淡出而不是瞬间消失；息屏显示关闭、定时未到和常亮三种模式分别适配，AOD 可见时不淡入淡出",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_WIDGET_AOD_CROSSFADE = Feature(
        key = "lockscreen_widget_aod_crossfade",
        category = Category.LOCKSCREEN,
        title = "AOD 小组件交叉渐变",
        summary = "进入或退出息屏显示时，小组件在正常样式和 AOD 样式之间以 500ms easeOutExpo 交叉渐变，而不是瞬间切换",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val UNLOCK_ZOOM_ANIMATION = Feature(
        key = "unlock_zoom_animation",
        category = Category.LOCKSCREEN,
        title = "解锁放大动画",
        summary = "解锁时应用或桌面从屏幕中心 80% 大小以 500ms easeOutExpo 放大到全屏，取代原来的上浮效果",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_MESSAGE_SIZE = Feature(
        key = "bouncer_message_size",
        category = Category.BOUNCER,
        title = "放大密码界面提示文字",
        summary = "把“输入数字密码”等提示从 14sp 放大到 20sp",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_PIN_PAD_STYLE = Feature(
        key = "bouncer_pin_pad_style",
        category = Category.BOUNCER,
        title = "密码键盘样式优化",
        summary = "数字键加上圆形背景，行列间距统一，键盘不再过宽",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_EMERGENCY_ALIGN = Feature(
        key = "bouncer_emergency_align",
        category = Category.BOUNCER,
        title = "紧急呼叫与指纹对齐",
        summary = "把数字密码界面的紧急呼叫按钮下移到与屏下指纹同一高度",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_PIN_DOTS_POSITION = Feature(
        key = "bouncer_pin_dots_position",
        category = Category.BOUNCER,
        title = "密码圆点紧跟提示文字",
        summary = "把输入的密码圆点移到“输入数字密码”正下方，而不是贴着键盘",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_SWIPE_FOLLOW = Feature(
        key = "bouncer_swipe_follow",
        category = Category.BOUNCER,
        title = "上滑密码界面跟手",
        summary = "上滑呼出密码界面时内容随手指 1:1 移动，松手后以 500ms easeOutExpo 收尾",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val NAV_HANDLE_AOSP_WIDTH = Feature(
        key = "nav_handle_aosp_width",
        category = Category.NAVIGATION,
        title = "小白条恢复 AOSP 宽度",
        summary = "把底部手势导航条从 Nothing 的 48dp 恢复到原生 Android 的宽度（手机上为 108dp）",
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val DRAWER_BLUR = Feature(
        key = "drawer_blur",
        category = Category.NAVIGATION,
        title = "毛玻璃应用抽屉",
        summary = "应用抽屉背景改为半透明并模糊壁纸，分类卡片和搜索结果略微半透明，与毛玻璃通知栏的层级一致",
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val DRAWER_BACK = Feature(
        key = "drawer_back",
        category = Category.NAVIGATION,
        title = "应用抽屉返回手势",
        summary = "关闭抽屉的预测性返回（拖动时不再跟手缩小），松手后抽屉以 easeOutExpo 快速收起，而不是 Nothing 先慢后快的加速曲线",
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val APP_TRANSITION_BLUR = Feature(
        key = "app_transition_blur",
        category = Category.NAVIGATION,
        title = "应用开闭与多任务模糊",
        summary = "打开、关闭应用和进入多任务时，桌面壁纸和图标随过渡逐渐模糊（AOSP 的景深模糊），多任务背景为模糊的壁纸",
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val LAUNCHER_ANIM_EXPO = Feature(
        key = "launcher_anim_expo",
        category = Category.NAVIGATION,
        title = "应用动画 easeOutExpo",
        summary = "打开应用、上滑回桌面、多任务（含划掉卡片后的补位）的动画统一改为 500ms easeOutExpo，桌面图标随之缩放（90%）；应用抽屉展开改为跟随松手速度的 easeOutExpo",
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val BACK_GESTURE_AOSP_STYLE = Feature(
        key = "back_gesture_aosp_style",
        category = Category.NAVIGATION,
        title = "返回手势 AOSP 样式",
        summary = "边缘返回时加上原生 Android 随手势伸缩变形的圆角背景（颜色跟随系统主题色），保留 Nothing 的点阵箭头，并按 Pixel 的比例放大背景、缩小箭头",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val AOSP_QUICK_SETTINGS = Feature(
        key = "aosp_quick_settings",
        category = Category.SHADE,
        title = "使用 AOSP 快捷设置",
        summary = "用 Android 17 原生的快捷设置面板替换 Nothing 的磁贴布局（实验性）",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val SHADE_BLUR = Feature(
        key = "shade_blur",
        category = Category.SHADE,
        title = "毛玻璃通知栏",
        summary = "启用 AOSP 原生的半透明通知栏和快捷设置，背景用系统的窗口模糊。需要重启 SystemUI",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val SHADE_QS_EXPO = Feature(
        key = "shade_qs_expo",
        category = Category.SHADE,
        title = "快捷设置展开收起 easeOutExpo",
        summary = "下拉通知栏后在快捷设置（QQS）和完整快捷设置（QS）之间切换时，松手或点击后的动画改为 500ms easeOutExpo",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val AOSP_UI_SOUNDS = Feature(
        key = "aosp_ui_sounds",
        category = Category.SOUND,
        title = "“使用 AOSP 音效”开关",
        summary = "在系统设置“声音与振动 → 系统提示音和振动”里加一个开关，把锁屏、充电、低电量、底座和截屏提示音换成原生 Android 音效。需要安装 ksu-aosp-sounds 模块，并为 SystemUI 关闭“卸载模块”",
        targets = setOf(Packages.SETTINGS, Packages.SYSTEM_UI),
    )

    val HAPTIC_NO_THROTTLE = Feature(
        key = "haptic_no_throttle",
        category = Category.SOUND,
        title = "快速连按不丢震动",
        summary = "去掉 Nothing 系统对按键震动的 65ms 节流，快速打字或连点时每次按键都会震动，而不是被系统悄悄丢掉一部分。需要重启手机",
        targets = setOf(Packages.SYSTEM),
    )

    val SARASA_FONT = Feature(
        key = "sarasa_font",
        category = Category.FONT,
        title = "“更纱黑体”系统字体",
        summary = "在系统设置“显示 → 默认字体”里加一个 Sarasa Gothic SC 选项，选中并重启后作为系统默认字体。需要安装 ksu-sarasa-font 模块",
        targets = setOf(Packages.SETTINGS),
    )

    val DEBUG_PROBE = Feature(
        key = "debug_probe",
        category = Category.DEBUG,
        title = "注入探针",
        summary = "SystemUI 启动时写一条日志，用来确认模块已注入",
        targets = setOf(Packages.SYSTEM_UI),
    )

    val DEBUG_ALLOW_SECURE_CAPTURE = Feature(
        key = "debug_allow_secure_capture",
        category = Category.DEBUG,
        title = "允许截取锁屏密码界面",
        summary = "去掉密码键盘界面的防截屏标记，方便调试布局。调试完请关闭",
        targets = setOf(Packages.SYSTEM_UI),
    )

    /** Order here is the order shown in the settings screen (grouped by category). */
    val all: List<Feature> = listOf(
        LOCKSCREEN_MEDIA_STYLE,
        LOCKSCREEN_SHORTCUT_SPACING,
        LOCKSCREEN_HIDE_NAV_HANDLE,
        LOCKSCREEN_WAKE_ANIMATION,
        LOCKSCREEN_WIDGET_AOD_CROSSFADE,
        UNLOCK_ZOOM_ANIMATION,
        BOUNCER_MESSAGE_SIZE,
        BOUNCER_PIN_PAD_STYLE,
        BOUNCER_EMERGENCY_ALIGN,
        BOUNCER_PIN_DOTS_POSITION,
        BOUNCER_SWIPE_FOLLOW,
        NAV_HANDLE_AOSP_WIDTH,
        LAUNCHER_ANIM_EXPO,
        BACK_GESTURE_AOSP_STYLE,
        AOSP_QUICK_SETTINGS,
        SHADE_QS_EXPO,
        SHADE_BLUR,
        DRAWER_BLUR,
        DRAWER_BACK,
        APP_TRANSITION_BLUR,
        AOSP_UI_SOUNDS,
        HAPTIC_NO_THROTTLE,
        SARASA_FONT,
        DEBUG_PROBE,
        DEBUG_ALLOW_SECURE_CAPTURE,
    )
}
