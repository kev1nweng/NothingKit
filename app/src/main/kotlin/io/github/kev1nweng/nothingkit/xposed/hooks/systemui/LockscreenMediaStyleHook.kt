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
 *
 * On unlock Nothing hides the rest of the lockscreen at once (`hideByUnlockTransition`, keyguard
 * going away), but `MediaElementProvider.MediaCarouselElement` hides the media card through an
 * `AnimatedVisibility` whose exit is a `fadeOut` spring while `isFullyAwake`, so the card stayed
 * over the unlock animation for a few frames and then faded on its own. While one of those hide
 * signals is set, `isFullyAwake` reads false there, which makes the exit `ExitTransition.None`.
 */
object LockscreenMediaStyleHook : Hook {
    override val feature = Features.LOCKSCREEN_MEDIA_STYLE

    private const val MEDIA_KT = "com.android.systemui.media.remedia.ui.compose.MediaKt"
    private const val LOCATION = "com.android.systemui.media.remedia.ui.compose.Media\$Location"
    private const val MEDIA_VIEW_MODEL = "com.android.systemui.keyguard.ui.viewmodel.KeyguardMediaViewModel"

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

        installUnlockHide(ctx)
    }

    private fun installUnlockHide(ctx: HookContext) {
        val vm = ctx.findClassOrNull(MEDIA_VIEW_MODEL)
        val fullyAwake = vm?.declaredMethods?.singleOrNull { it.name == "isFullyAwake" && it.parameterCount == 0 }
        val hides = listOf("getHideByUnlockTransition", "isKeyguardGoingAway", "getHideByWakeToGoneTransition")
            .mapNotNull { name -> vm?.declaredMethods?.singleOrNull { it.name == name && it.parameterCount == 0 } }
        if (fullyAwake == null || hides.isEmpty()) {
            ctx.logError("KeyguardMediaViewModel not found; media keeps its unlock fade")
            return
        }
        ctx.module.hook(fullyAwake).intercept { chain ->
            val awake = chain.proceed()
            if (awake != true) return@intercept awake
            val hiding = runCatching { hides.any { it.invoke(chain.thisObject) == true } }.getOrDefault(false)
            !hiding
        }
    }
}
