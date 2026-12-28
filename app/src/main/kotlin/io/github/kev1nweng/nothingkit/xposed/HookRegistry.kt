package io.github.kev1nweng.nothingkit.xposed

import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.AppTransitionBlurHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.DrawerBlurHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.DrawerBackHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.ThumbReachHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.FluidWindowHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LauncherAnimExpoHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LauncherGestureLeanHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LauncherSystemDimensHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LockscreenNavHandleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.ime.ImeHideKeyboardButtonHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.NavHandleFollowHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.MotionRecorderHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.NavHandleWidthHook
import io.github.kev1nweng.nothingkit.xposed.hooks.settings.AospUiSoundsSettingsHook
import io.github.kev1nweng.nothingkit.xposed.hooks.settings.SarasaFontSettingsHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.CustomFontClockHook
import io.github.kev1nweng.nothingkit.xposed.hooks.system.HapticThrottleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.system.SfFrameOverlayHook
import io.github.kev1nweng.nothingkit.xposed.hooks.system.RefreshIdleTimeoutHook
import io.github.kev1nweng.nothingkit.xposed.hooks.system.HomeShowWithTransitionHook
import io.github.kev1nweng.nothingkit.xposed.hooks.system.UnlockKeepWallpaperHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.AllowSecureCaptureHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.AospQuickSettingsHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.QqsBrightnessHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.AospUiSoundsHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.BackGestureAospStyleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.BouncerMessageSizeHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.BouncerEmergencyAlignHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.BouncerPinDotsPositionHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.BouncerPinPadStyleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.BouncerSwipeFollowHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.DebugProbeHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenCarrierTextHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenIndicationOffsetHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.SleepDimSignalHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenMediaStyleHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenShortcutSpacingHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LockscreenWakeAnimationHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.ShadeBlurHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.ShadeQsExpoHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.NotificationPopUpExpoHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.HeadsUpFlyHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.VolumeDialogBlurHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.VolumeDialogExpoHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.NotificationCardBlurHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.GlassRimHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.UnlockSoundOnceHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.UnlockZoomHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.WidgetAodCrossfadeHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.AodWakeLeanHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.LucentLiveBlurHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.DualWallpaperFrostedHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.IconGlyphSizeHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LucentIconsHook
import io.github.kev1nweng.nothingkit.xposed.hooks.launcher.LucentLiveBlurLauncherHook
import io.github.kev1nweng.nothingkit.xposed.hooks.systemui.DualWallpaperHook

/**
 * Every hook the module ships. Add new hooks here. A feature may have several hooks
 * (e.g. one per target process); each is installed only when its feature is enabled.
 */
object HookRegistry {
    val hooks: List<Hook> = listOf(
        LockscreenMediaStyleHook,
        LockscreenShortcutSpacingHook,
        LockscreenNavHandleHook,
        LockscreenIndicationOffsetHook,
        SleepDimSignalHook,
        LockscreenCarrierTextHook,
        LockscreenWakeAnimationHook,
        WidgetAodCrossfadeHook,
        AodWakeLeanHook,
        LucentLiveBlurHook,
        LucentLiveBlurLauncherHook,
        LucentIconsHook,
        IconGlyphSizeHook,
        UnlockZoomHook,
        UnlockSoundOnceHook,
        UnlockKeepWallpaperHook,
        BouncerMessageSizeHook,
        BouncerPinPadStyleHook,
        BouncerEmergencyAlignHook,
        BouncerPinDotsPositionHook,
        BouncerSwipeFollowHook,
        NavHandleWidthHook,
        NavHandleFollowHook,
        LauncherSystemDimensHook,
        ImeHideKeyboardButtonHook,
        LauncherAnimExpoHook,
        FluidWindowHook,
        HomeShowWithTransitionHook,
        LauncherGestureLeanHook,
        BackGestureAospStyleHook,
        AospQuickSettingsHook,
        QqsBrightnessHook,
        ShadeQsExpoHook,
        NotificationPopUpExpoHook,
        io.github.kev1nweng.nothingkit.xposed.hooks.systemui.EmptyShadeFadeHook,
        NotificationCardBlurHook,
        GlassRimHook,
        HeadsUpFlyHook,
        VolumeDialogBlurHook,
        VolumeDialogExpoHook,
        ShadeBlurHook,
        DrawerBlurHook,
        DrawerBackHook,
        ThumbReachHook,
        io.github.kev1nweng.nothingkit.xposed.hooks.launcher.PinyinAppSearchHook,
        AppTransitionBlurHook,
        DualWallpaperHook,
        DualWallpaperFrostedHook,
        AospUiSoundsSettingsHook,
        AospUiSoundsHook,
        HapticThrottleHook,
        io.github.kev1nweng.nothingkit.xposed.hooks.system.PopUpDragFullscreenHook,
        SfFrameOverlayHook,
        io.github.kev1nweng.nothingkit.xposed.hooks.systemui.FluidStatusBarTintHook,
        io.github.kev1nweng.nothingkit.xposed.hooks.system.SysBarProbeHook,
        MotionRecorderHook,
        RefreshIdleTimeoutHook,
        io.github.kev1nweng.nothingkit.xposed.hooks.system.GlassCornerRadiusHook,
        SarasaFontSettingsHook,
        CustomFontClockHook,
        DebugProbeHook,
        AllowSecureCaptureHook,
    )
}
