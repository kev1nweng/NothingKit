package io.github.kev1nweng.nothingkit.shared

import androidx.annotation.StringRes
import io.github.kev1nweng.nothingkit.R

/**
 * Metadata shared by the settings UI (module app process) and the hooks
 * (injected into target processes). Keep this file free of Xposed and UI imports.
 */
data class Feature(
    /** Remote-preferences key; also used as a stable id. Never rename once shipped. */
    val key: String,
    val category: Category,
    @param:StringRes val title: Int,
    @param:StringRes val summary: Int,
    /** Packages whose process this feature hooks. Must also be in META-INF/xposed/scope.list. */
    val targets: Set<String>,
    /** A fresh install turns every feature on except the debug ones. */
    val defaultEnabled: Boolean = category != Category.DEBUG,
)

enum class Category(@param:StringRes val title: Int) {
    // Shown in this order. The names are pref keys (see masterKey): never rename one.
    LOCKSCREEN(R.string.category_lockscreen),
    BOUNCER(R.string.category_bouncer),
    SHADE(R.string.category_shade),
    LAUNCHER(R.string.category_launcher),
    NAVIGATION(R.string.category_navigation),
    WALLPAPER(R.string.category_wallpaper),
    DISPLAY(R.string.category_display),
    SOUND(R.string.category_sound),
    FONT(R.string.category_font),
    DEBUG(R.string.category_debug),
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

    /** The scope's app processes, which the app's restart button kills (system_server needs a reboot). */
    val APPS = listOf(SYSTEM_UI, NOTHING_LAUNCHER, SETTINGS)

    /**
     * Target of hooks into input methods' processes (the framework's IME navigation bar runs
     * there): matches every scoped package not named above. scope.list recommends common IMEs;
     * the user adds their own keyboard to the scope.
     */
    const val INPUT_METHODS = "@input_methods"
    val NAMED = setOf(SYSTEM_UI, NOTHING_LAUNCHER, SETTINGS)
}

/** [Features.REFRESH_IDLE_TIMEOUT]: how long the screen stays at its high refresh rate after the last frame. */
object RefreshIdle {
    /** Int, milliseconds. Never rename once shipped. */
    const val KEY_MS = "refresh_idle_timeout_ms"
    const val DEFAULT_MS = 300
    const val MIN_MS = 100
    const val MAX_MS = 1000
    const val STEP_MS = 50

    fun clamp(ms: Int) = ms.coerceIn(MIN_MS, MAX_MS)
}

object LockscreenCarrier {
    /** String; empty keeps the stock name. Never rename once shipped. */
    const val KEY_TEXT = "lockscreen_carrier_text_value"
    const val MAX_LENGTH = 32
}

object ModulePrefs {
    /** Remote-preferences group written by the app and read by the hooks. */
    const val GROUP = "nothingkit"
}

object Features {
    val LOCKSCREEN_MEDIA_STYLE = Feature(
        key = "lockscreen_media_style",
        category = Category.LOCKSCREEN,
        title = R.string.feature_lockscreen_media_style_title,
        summary = R.string.feature_lockscreen_media_style_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_SHORTCUT_SPACING = Feature(
        key = "lockscreen_shortcut_spacing",
        category = Category.LOCKSCREEN,
        title = R.string.feature_lockscreen_shortcut_spacing_title,
        summary = R.string.feature_lockscreen_shortcut_spacing_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_HIDE_NAV_HANDLE = Feature(
        key = "lockscreen_hide_nav_handle",
        category = Category.LOCKSCREEN,
        title = R.string.feature_lockscreen_hide_nav_handle_title,
        summary = R.string.feature_lockscreen_hide_nav_handle_summary,
        targets = setOf(Packages.SYSTEM_UI, Packages.NOTHING_LAUNCHER),
    )

    val LOCKSCREEN_CARRIER_TEXT = Feature(
        key = "lockscreen_carrier_text",
        category = Category.LOCKSCREEN,
        title = R.string.feature_lockscreen_carrier_text_title,
        summary = R.string.feature_lockscreen_carrier_text_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_WAKE_ANIMATION = Feature(
        key = "lockscreen_wake_animation",
        category = Category.LOCKSCREEN,
        title = R.string.feature_lockscreen_wake_animation_title,
        summary = R.string.feature_lockscreen_wake_animation_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LOCKSCREEN_WIDGET_AOD_CROSSFADE = Feature(
        key = "lockscreen_widget_aod_crossfade",
        category = Category.LOCKSCREEN,
        title = R.string.feature_lockscreen_widget_aod_crossfade_title,
        summary = R.string.feature_lockscreen_widget_aod_crossfade_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val AOD_WAKE_LEAN = Feature(
        key = "aod_wake_lean",
        category = Category.LOCKSCREEN,
        title = R.string.feature_aod_wake_lean_title,
        summary = R.string.feature_aod_wake_lean_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val LUCENT_LIVE_BLUR = Feature(
        key = "lucent_live_blur",
        category = Category.WALLPAPER,
        title = R.string.feature_lucent_live_blur_title,
        summary = R.string.feature_lucent_live_blur_summary,
        targets = setOf(Packages.SYSTEM_UI, Packages.NOTHING_LAUNCHER),
    )

    val LUCENT_ICONS = Feature(
        key = "lucent_icons",
        category = Category.WALLPAPER,
        title = R.string.feature_lucent_icons_title,
        summary = R.string.feature_lucent_icons_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val ICON_GLYPH_SIZE = Feature(
        key = "icon_glyph_size",
        category = Category.WALLPAPER,
        title = R.string.feature_icon_glyph_size_title,
        summary = R.string.feature_icon_glyph_size_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val UNLOCK_ZOOM_ANIMATION = Feature(
        key = "unlock_zoom_animation",
        category = Category.LOCKSCREEN,
        title = R.string.feature_unlock_zoom_animation_title,
        summary = R.string.feature_unlock_zoom_animation_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val UNLOCK_SOUND_ONCE = Feature(
        key = "unlock_sound_once",
        category = Category.LOCKSCREEN,
        title = R.string.feature_unlock_sound_once_title,
        summary = R.string.feature_unlock_sound_once_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val UNLOCK_KEEP_WALLPAPER = Feature(
        key = "unlock_keep_wallpaper",
        category = Category.LOCKSCREEN,
        title = R.string.feature_unlock_keep_wallpaper_title,
        summary = R.string.feature_unlock_keep_wallpaper_summary,
        targets = setOf(Packages.SYSTEM),
    )

    val BOUNCER_MESSAGE_SIZE = Feature(
        key = "bouncer_message_size",
        category = Category.BOUNCER,
        title = R.string.feature_bouncer_message_size_title,
        summary = R.string.feature_bouncer_message_size_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_PIN_PAD_STYLE = Feature(
        key = "bouncer_pin_pad_style",
        category = Category.BOUNCER,
        title = R.string.feature_bouncer_pin_pad_style_title,
        summary = R.string.feature_bouncer_pin_pad_style_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_EMERGENCY_ALIGN = Feature(
        key = "bouncer_emergency_align",
        category = Category.BOUNCER,
        title = R.string.feature_bouncer_emergency_align_title,
        summary = R.string.feature_bouncer_emergency_align_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_PIN_DOTS_POSITION = Feature(
        key = "bouncer_pin_dots_position",
        category = Category.BOUNCER,
        title = R.string.feature_bouncer_pin_dots_position_title,
        summary = R.string.feature_bouncer_pin_dots_position_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val BOUNCER_SWIPE_FOLLOW = Feature(
        key = "bouncer_swipe_follow",
        category = Category.BOUNCER,
        title = R.string.feature_bouncer_swipe_follow_title,
        summary = R.string.feature_bouncer_swipe_follow_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val NAV_HANDLE_AOSP_WIDTH = Feature(
        key = "nav_handle_aosp_width",
        category = Category.NAVIGATION,
        title = R.string.feature_nav_handle_aosp_width_title,
        summary = R.string.feature_nav_handle_aosp_width_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val NAV_HANDLE_FOLLOW = Feature(
        key = "nav_handle_follow",
        category = Category.NAVIGATION,
        title = R.string.feature_nav_handle_follow_title,
        summary = R.string.feature_nav_handle_follow_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val LAUNCHER_SYSTEM_DIMENS = Feature(
        key = "launcher_system_dimens",
        category = Category.NAVIGATION,
        title = R.string.feature_launcher_system_dimens_title,
        summary = R.string.feature_launcher_system_dimens_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val IME_HIDE_KEYBOARD_BUTTON = Feature(
        key = "ime_hide_keyboard_button",
        category = Category.NAVIGATION,
        title = R.string.feature_ime_hide_keyboard_button_title,
        summary = R.string.feature_ime_hide_keyboard_button_summary,
        targets = setOf(Packages.INPUT_METHODS),
    )

    val DRAWER_BLUR = Feature(
        key = "drawer_blur",
        category = Category.LAUNCHER,
        title = R.string.feature_drawer_blur_title,
        summary = R.string.feature_drawer_blur_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val DRAWER_BACK = Feature(
        key = "drawer_back",
        category = Category.LAUNCHER,
        title = R.string.feature_drawer_back_title,
        summary = R.string.feature_drawer_back_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val THUMB_REACH = Feature(
        key = "thumb_reach",
        category = Category.LAUNCHER,
        title = R.string.feature_thumb_reach_title,
        summary = R.string.feature_thumb_reach_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val PINYIN_APP_SEARCH = Feature(
        key = "pinyin_app_search",
        category = Category.LAUNCHER,
        title = R.string.feature_pinyin_app_search_title,
        summary = R.string.feature_pinyin_app_search_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val APP_TRANSITION_BLUR = Feature(
        key = "app_transition_blur",
        category = Category.LAUNCHER,
        title = R.string.feature_app_transition_blur_title,
        summary = R.string.feature_app_transition_blur_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val LAUNCHER_ANIM_EXPO = Feature(
        key = "launcher_anim_expo",
        category = Category.LAUNCHER,
        title = R.string.feature_launcher_anim_expo_title,
        summary = R.string.feature_launcher_anim_expo_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val LAUNCHER_FLUID_WINDOW = Feature(
        key = "launcher_fluid_window",
        category = Category.LAUNCHER,
        title = R.string.feature_launcher_fluid_window_title,
        summary = R.string.feature_launcher_fluid_window_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER, Packages.SYSTEM_UI, Packages.SYSTEM),
    )

    val LAUNCHER_GESTURE_LEAN = Feature(
        key = "launcher_gesture_lean",
        category = Category.LAUNCHER,
        title = R.string.feature_launcher_gesture_lean_title,
        summary = R.string.feature_launcher_gesture_lean_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val BACK_GESTURE_AOSP_STYLE = Feature(
        key = "back_gesture_aosp_style",
        category = Category.NAVIGATION,
        title = R.string.feature_back_gesture_aosp_style_title,
        summary = R.string.feature_back_gesture_aosp_style_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val AOSP_QUICK_SETTINGS = Feature(
        key = "aosp_quick_settings",
        category = Category.SHADE,
        title = R.string.feature_aosp_quick_settings_title,
        summary = R.string.feature_aosp_quick_settings_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val QQS_BRIGHTNESS = Feature(
        key = "qqs_brightness",
        category = Category.SHADE,
        title = R.string.feature_qqs_brightness_title,
        summary = R.string.feature_qqs_brightness_summary,
        targets = setOf(Packages.SYSTEM_UI),
        defaultEnabled = false,
    )

    val SHADE_BLUR = Feature(
        key = "shade_blur",
        category = Category.SHADE,
        title = R.string.feature_shade_blur_title,
        summary = R.string.feature_shade_blur_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val SHADE_QS_EXPO = Feature(
        key = "shade_qs_expo",
        category = Category.SHADE,
        title = R.string.feature_shade_qs_expo_title,
        summary = R.string.feature_shade_qs_expo_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val NOTIFICATION_CARD_BLUR = Feature(
        key = "notification_card_blur",
        category = Category.SHADE,
        title = R.string.feature_notification_card_blur_title,
        summary = R.string.feature_notification_card_blur_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val GLASS_RIM = Feature(
        key = "glass_rim",
        category = Category.WALLPAPER,
        title = R.string.feature_glass_rim_title,
        summary = R.string.feature_glass_rim_summary,
        targets = setOf(Packages.SYSTEM_UI, Packages.NOTHING_LAUNCHER),
    )

    val HEADS_UP_FLY = Feature(
        key = "heads_up_fly",
        category = Category.SHADE,
        title = R.string.feature_heads_up_fly_title,
        summary = R.string.feature_heads_up_fly_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val EMPTY_SHADE_FADE = Feature(
        key = "empty_shade_fade",
        category = Category.SHADE,
        title = R.string.feature_empty_shade_fade_title,
        summary = R.string.feature_empty_shade_fade_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val NOTIFICATION_POPUP_EXPO = Feature(
        key = "notification_popup_expo",
        category = Category.SHADE,
        title = R.string.feature_notification_popup_expo_title,
        summary = R.string.feature_notification_popup_expo_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val POPUP_DRAG_FULLSCREEN = Feature(
        key = "popup_drag_fullscreen",
        category = Category.LAUNCHER,
        title = R.string.feature_popup_drag_fullscreen_title,
        summary = R.string.feature_popup_drag_fullscreen_summary,
        targets = setOf(Packages.SYSTEM),
    )

    val VOLUME_DIALOG_BLUR = Feature(
        key = "volume_dialog_blur",
        category = Category.SOUND,
        title = R.string.feature_volume_dialog_blur_title,
        summary = R.string.feature_volume_dialog_blur_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val VOLUME_DIALOG_EXPO = Feature(
        key = "volume_dialog_expo",
        category = Category.SOUND,
        title = R.string.feature_volume_dialog_expo_title,
        summary = R.string.feature_volume_dialog_expo_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val AOSP_UI_SOUNDS = Feature(
        key = "aosp_ui_sounds",
        category = Category.SOUND,
        title = R.string.feature_aosp_ui_sounds_title,
        summary = R.string.feature_aosp_ui_sounds_summary,
        targets = setOf(Packages.SETTINGS, Packages.SYSTEM_UI),
    )

    val REFRESH_IDLE_TIMEOUT = Feature(
        key = "refresh_idle_timeout",
        category = Category.DISPLAY,
        title = R.string.feature_refresh_idle_timeout_title,
        summary = R.string.feature_refresh_idle_timeout_summary,
        targets = setOf(Packages.SYSTEM),
    )

    val HAPTIC_NO_THROTTLE = Feature(
        key = "haptic_no_throttle",
        category = Category.SOUND,
        title = R.string.feature_haptic_no_throttle_title,
        summary = R.string.feature_haptic_no_throttle_summary,
        targets = setOf(Packages.SYSTEM),
    )

    val SARASA_FONT = Feature(
        key = "sarasa_font",
        category = Category.FONT,
        title = R.string.feature_sarasa_font_title,
        summary = R.string.feature_sarasa_font_summary,
        targets = setOf(Packages.SETTINGS, Packages.SYSTEM_UI),
    )

    val DUAL_WALLPAPER = Feature(
        key = "dual_wallpaper",
        category = Category.WALLPAPER,
        title = R.string.feature_dual_wallpaper_title,
        summary = R.string.feature_dual_wallpaper_summary,
        targets = setOf(Packages.SYSTEM_UI, Packages.NOTHING_LAUNCHER),
    )

    val GLASS_CORNER_RADIUS = Feature(
        key = "glass_corner_radius",
        category = Category.DISPLAY,
        title = R.string.feature_glass_corner_radius_title,
        summary = R.string.feature_glass_corner_radius_summary,
        targets = setOf(Packages.SYSTEM, Packages.SYSTEM_UI, Packages.NOTHING_LAUNCHER),
    )

    val DEBUG_PROBE = Feature(
        key = "debug_probe",
        category = Category.DEBUG,
        title = R.string.feature_debug_probe_title,
        summary = R.string.feature_debug_probe_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val DEBUG_ALLOW_SECURE_CAPTURE = Feature(
        key = "debug_allow_secure_capture",
        category = Category.DEBUG,
        title = R.string.feature_debug_allow_secure_capture_title,
        summary = R.string.feature_debug_allow_secure_capture_summary,
        targets = setOf(Packages.SYSTEM_UI),
    )

    val DEBUG_MOTION_RECORDER = Feature(
        key = "debug_motion_recorder",
        category = Category.DEBUG,
        title = R.string.feature_debug_motion_recorder_title,
        summary = R.string.feature_debug_motion_recorder_summary,
        targets = setOf(Packages.NOTHING_LAUNCHER),
    )

    val DEBUG_SYSBAR_PROBE = Feature(
        key = "debug_sysbar_probe",
        category = Category.DEBUG,
        title = R.string.feature_debug_sysbar_probe_title,
        summary = R.string.feature_debug_sysbar_probe_summary,
        targets = setOf(Packages.SYSTEM),
    )

    val DEBUG_SF_FRAME_OVERLAY = Feature(
        key = "debug_sf_frame_overlay",
        category = Category.DEBUG,
        title = R.string.feature_debug_sf_frame_overlay_title,
        summary = R.string.feature_debug_sf_frame_overlay_summary,
        targets = setOf(Packages.SYSTEM),
    )

    /** Order here is the order shown in the settings screen (grouped by category). */
    val all: List<Feature> = listOf(
        // Lock screen
        LOCKSCREEN_MEDIA_STYLE,
        LOCKSCREEN_SHORTCUT_SPACING,
        LOCKSCREEN_HIDE_NAV_HANDLE,
        LOCKSCREEN_CARRIER_TEXT,
        LOCKSCREEN_WAKE_ANIMATION,
        LOCKSCREEN_WIDGET_AOD_CROSSFADE,
        AOD_WAKE_LEAN,
        UNLOCK_ZOOM_ANIMATION,
        UNLOCK_SOUND_ONCE,
        UNLOCK_KEEP_WALLPAPER,
        // Bouncer
        BOUNCER_MESSAGE_SIZE,
        BOUNCER_PIN_PAD_STYLE,
        BOUNCER_PIN_DOTS_POSITION,
        BOUNCER_EMERGENCY_ALIGN,
        BOUNCER_SWIPE_FOLLOW,
        // Notifications & Quick Settings
        SHADE_BLUR,
        NOTIFICATION_CARD_BLUR,
        HEADS_UP_FLY,
        EMPTY_SHADE_FADE,
        NOTIFICATION_POPUP_EXPO,
        AOSP_QUICK_SETTINGS,
        QQS_BRIGHTNESS,
        SHADE_QS_EXPO,
        // Home screen & recents
        LAUNCHER_FLUID_WINDOW,
        LAUNCHER_ANIM_EXPO,
        APP_TRANSITION_BLUR,
        LAUNCHER_GESTURE_LEAN,
        DRAWER_BLUR,
        DRAWER_BACK,
        THUMB_REACH,
        PINYIN_APP_SEARCH,
        POPUP_DRAG_FULLSCREEN,
        // Navigation
        NAV_HANDLE_AOSP_WIDTH,
        NAV_HANDLE_FOLLOW,
        LAUNCHER_SYSTEM_DIMENS,
        BACK_GESTURE_AOSP_STYLE,
        IME_HIDE_KEYBOARD_BUTTON,
        // Theme & wallpaper
        DUAL_WALLPAPER,
        LUCENT_LIVE_BLUR,
        LUCENT_ICONS,
        ICON_GLYPH_SIZE,
        GLASS_RIM,
        // Display
        REFRESH_IDLE_TIMEOUT,
        GLASS_CORNER_RADIUS,
        // Sound & haptics
        VOLUME_DIALOG_BLUR,
        VOLUME_DIALOG_EXPO,
        AOSP_UI_SOUNDS,
        HAPTIC_NO_THROTTLE,
        // Font
        SARASA_FONT,
        // Debug
        DEBUG_PROBE,
        DEBUG_ALLOW_SECURE_CAPTURE,
        DEBUG_SF_FRAME_OVERLAY,
        DEBUG_MOTION_RECORDER,
        DEBUG_SYSBAR_PROBE,
    )
}
