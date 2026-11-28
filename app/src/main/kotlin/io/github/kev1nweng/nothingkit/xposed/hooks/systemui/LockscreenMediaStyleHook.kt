package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.ComposeReflect
import io.github.kev1nweng.nothingkit.xposed.util.HostResources

/**
 * Nothing OS 5.0 lockscreen (Compose scene container): widget rows are two gutters (58px)
 * apart, but the media carousel sits one gutter (29px) below the widgets and only
 * `notification_section_divider_height_lockscreen` (4dp) above the notifications.
 * Pads the lockscreen instance of the `Media` composable so both gaps are two gutters.
 * (The extra bottom space is invisible when there are no notifications below.)
 *
 * Side padding is left alone on purpose: it is AOSP's default for the media card.
 */
object LockscreenMediaStyleHook : Hook {
    override val feature = Features.LOCKSCREEN_MEDIA_STYLE

    private const val MEDIA_KT = "com.android.systemui.media.remedia.ui.compose.MediaKt"
    private const val LOCATION = "com.android.systemui.media.remedia.ui.compose.Media\$Location"

    /** Nothing's lockscreen gutter (29px on phones); used as the grid unit. */
    private const val GUTTER_DIMEN = "keyguard_status_view_bottom_margin"
    private const val FALLBACK_GUTTER_DP = 29f / 3f
    private const val DIVIDER_DIMEN = "notification_section_divider_height_lockscreen"

    override fun install(ctx: HookContext) {
        val compose = ComposeReflect(ctx.classLoader)
        val locationClass = ctx.findClass(LOCATION)
        // `Media-<hash>(…, modifier: Modifier, …, location: Media.Location, …)`
        val media = ctx.findClass(MEDIA_KT).declaredMethods.single { m ->
            m.name.startsWith("Media-") && !m.name.contains('$') && locationClass in m.parameterTypes
        }
        val modifierIndex = media.parameterTypes.indexOfFirst { it.name == "androidx.compose.ui.Modifier" }
        val locationIndex = media.parameterTypes.indexOf(locationClass)
        check(modifierIndex >= 0) { "No Modifier parameter on ${media.name}" }

        val gutterDp by lazy {
            HostResources.dimenDp(GUTTER_DIMEN, Packages.SYSTEM_UI) ?: FALLBACK_GUTTER_DP
        }
        // SystemUI already pads the media element's bottom by the section divider height.
        val extraBottomDp by lazy {
            val divider = HostResources.dimenDp(DIVIDER_DIMEN, Packages.SYSTEM_UI) ?: 0f
            (2 * gutterDp - divider).coerceAtLeast(0f)
        }

        ctx.module.hook(media).intercept { chain ->
            val location = chain.getArg(locationIndex)
            val modifier = chain.getArg(modifierIndex)
            if ((location as? Enum<*>)?.name != "LOCKSCREEN" || !compose.isModifier(modifier)) {
                return@intercept chain.proceed()
            }
            val args = chain.args.toTypedArray()
            args[modifierIndex] = compose.padding(modifier!!, 0f, gutterDp, 0f, extraBottomDp)
            chain.proceed(args)
        }
    }
}
