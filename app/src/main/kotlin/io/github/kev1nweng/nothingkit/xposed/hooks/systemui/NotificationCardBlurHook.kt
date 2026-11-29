package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Blurs what is behind each notification card, so heads-up banners (and lockscreen
 * notifications) are translucent over a blurred background instead of a solid card.
 *
 * AOSP's `com.android.systemui.lockscreen_blur_for_notifications` gives every row's
 * `NotificationBackgroundView` a `BackgroundBlurDrawable` (a SurfaceFlinger blur region the size
 * and corner radius of the card, tinted with the row's color) whenever the row uses its
 * translucent background (`ActivatableNotificationView.usesBlurredBackground`), and lets rows on
 * the lockscreen use the translucent color too. Nothing builds the flag as constant `false`; it is
 * turned on and its readers deoptimized. The translucent row color itself comes from
 * [ShadeBlurHook] (Nothing's is solid), so this needs the shade blur feature on.
 */
object NotificationCardBlurHook : Hook {
    override val feature = Features.NOTIFICATION_CARD_BLUR

    private val READERS = listOf(
        "com.android.systemui.statusbar.notification.row.NotificationBackgroundView",
        "com.android.systemui.statusbar.notification.row.ActivatableNotificationView",
        "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
    )

    override fun install(ctx: HookContext) {
        val flag = ctx.findClass("com.android.systemui.Flags").getDeclaredMethod("lockscreenBlurForNotifications")
        ctx.module.hook(flag).intercept { true }
        var count = 0
        for (name in READERS) {
            val cls = ctx.findClassOrNull(name) ?: run { ctx.logError("Card blur: $name not found"); continue }
            for (m in cls.declaredMethods) runCatching { ctx.deoptimize(m); count++ }
            for (c in cls.declaredConstructors) runCatching { ctx.deoptimize(c); count++ }
            for (inner in cls.declaredClasses) for (m in inner.declaredMethods) runCatching { ctx.deoptimize(m); count++ }
        }
        ctx.log("Notification card blur on; deoptimized $count methods")
        runCatching { hookHeadsUpTransparency(ctx) }.onFailure { ctx.logError("Card blur: heads-up rows stay opaque", it) }
    }

    /**
     * `ExpandableNotificationRow.usesTransparentBackground` is false while the row
     * `mustStayOnScreen()` (heads-up), so AOSP keeps banners opaque (`mOpaqueColor`, and no blur
     * drawable when blur support arrives while it is showing). Here that condition is dropped; the
     * rest (blur supported, group parent transparent, not in the heads-up disappear animation) is
     * AOSP's.
     */
    private fun hookHeadsUpTransparency(ctx: HookContext) {
        val anv = ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView")
        val row = ctx.findClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
        fun field(c: Class<*>, name: String) = c.getDeclaredField(name).apply { isAccessible = true }
        val blurSupported = field(anv, "mIsBlurSupported")
        val parent = field(row, "mNotificationParent")
        val disappearing = field(row, "mHeadsupDisappearRunning")
        val isChildInGroup = row.getMethod("isChildInGroup")
        val method = row.getDeclaredMethod("usesTransparentBackground")
        ctx.module.hook(method).intercept { chain ->
            if (chain.proceed() == true) return@intercept true
            val self = chain.thisObject
            // AOSP's super check with lockscreen blur on: just blur support.
            blurSupported.getBoolean(self) &&
                (isChildInGroup.invoke(self) != true || parent.get(self)?.let { method.invoke(it) } == true) &&
                !disappearing.getBoolean(self)
        }
    }
}
