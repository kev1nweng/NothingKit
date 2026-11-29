package io.github.kev1nweng.nothingkit.xposed.hooks.system

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Black flash at the start of an unlock (screen already on). A `CONFIG_ASSETS_PATHS` change (an
 * overlay re-applied, WebView / Play services updated, …) that reaches the launcher while it is
 * stopped behind the keyguard is applied only when it is visible again, so the launcher is
 * relaunched right as the unlock starts. While its new window has not drawn (~100–250ms), WM's
 * wallpaper target search finds nothing: `WallpaperController` goes from the keyguard window
 * (`NotificationShade`) to a null target, hides the wallpaper token, and the fading lockscreen shows
 * over black; the wallpaper fades back in after the home screen. Normally the old launcher window
 * takes over at once.
 *
 * In `updateWallpaperWindowsTarget`, a null new target keeps the previous one when that is the
 * keyguard window, still requested visible, and the home activity is relaunching. The keep is
 * sticky (the relaunch flag clears before the new window draws) until a real target appears or
 * [MAX_KEEP_MS] passes, and `updateWallpaperTokens` keeps the token visible meanwhile. Unlocking
 * into an app never starts a keep, so the wallpaper is never layered over an app being revealed.
 *
 * Reproduce: restart SystemUI (re-applies theme overlays → `CONFIG_ASSETS_PATHS`), then unlock;
 * `cmd protolog_configuration logcat enable WM_DEBUG_WALLPAPER` logs "New wallpaper target".
 */
object UnlockKeepWallpaperHook : Hook {
    override val feature = Features.UNLOCK_KEEP_WALLPAPER

    private const val CONTROLLER = "com.android.server.wm.WallpaperController"

    /** Longest a relaunch may keep the keyguard as the wallpaper target. */
    private const val MAX_KEEP_MS = 600L

    /** TYPE_NOTIFICATION_SHADE, the keyguard host window. */
    private const val TYPE_NOTIFICATION_SHADE = 2040

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass(CONTROLLER)
        val resultClass = ctx.findClass("$CONTROLLER\$FindWallpaperTargetResult")
        val windowState = ctx.findClass("com.android.server.wm.WindowState")
        val displayContent = ctx.findClass("com.android.server.wm.DisplayContent")
        val taskDisplayArea = ctx.findClass("com.android.server.wm.TaskDisplayArea")
        val task = ctx.findClass("com.android.server.wm.Task")
        val activityRecordClass = ctx.findClass("com.android.server.wm.ActivityRecord")

        val update = controller.getDeclaredMethod("updateWallpaperWindowsTarget", resultClass)
        val currentTarget = field(controller, "mWallpaperTarget")
        val display = field(controller, "mDisplayContent")
        val newTarget = field(resultClass, "wallpaperTarget")
        val activityRecord = field(windowState, "mActivityRecord")
        val attrs = field(windowState, "mAttrs")
        val isVisibleRequested = method(windowState, "isVisibleRequested")
        val defaultArea = method(displayContent, "getDefaultTaskDisplayArea")
        val homeTask = method(taskDisplayArea, "getRootHomeTask")
        val topActivity = method(task, "getTopNonFinishingActivity")
        val isRelaunching = method(activityRecordClass, "isRelaunching")

        fun homeRelaunching(dc: Any): Boolean {
            val home = homeTask.invoke(defaultArea.invoke(dc) ?: return false) ?: return false
            val top = topActivity.invoke(home) ?: return false
            return isRelaunching.invoke(top) == true
        }

        ctx.module.hook(update).intercept { chain ->
            runCatching {
                val result = chain.getArg(0)
                val previous = currentTarget.get(chain.thisObject)
                val now = android.os.SystemClock.uptimeMillis()
                if (newTarget.get(result) != null || previous == null || activityRecord.get(previous) != null ||
                    (attrs.get(previous) as android.view.WindowManager.LayoutParams).type != TYPE_NOTIFICATION_SHADE
                ) {
                    if (keepSince != 0L) ctx.log("Wallpaper keep ended after ${now - keepSince}ms: new target ${newTarget.get(result)}")
                    keepSince = 0L
                    return@runCatching
                }
                if (keepSince != 0L) {
                    // Sticky: the relaunch flag clears before the new window has drawn.
                    if (now - keepSince <= MAX_KEEP_MS) newTarget.set(result, previous)
                    else if (!timedOut) { timedOut = true; ctx.log("Wallpaper keep timed out") }
                    return@runCatching
                }
                if (isVisibleRequested.invoke(previous) == true && homeRelaunching(display.get(chain.thisObject)!!)) {
                    keepSince = now
                    timedOut = false
                    ctx.log("Home relaunching while the keyguard leaves: wallpaper target kept on $previous")
                    newTarget.set(result, previous)
                }
            }.onFailure { ctx.logError("Keep wallpaper check failed", it) }
            chain.proceed()
        }

        // The kept keyguard window may stop requesting visibility before the launcher draws; the
        // wallpaper stays shown until the keep ends.
        val tokens = controller.getDeclaredMethod(
            "updateWallpaperTokens", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        )
        ctx.module.hook(tokens).intercept { chain ->
            val keeping = keepSince != 0L && android.os.SystemClock.uptimeMillis() - keepSince <= MAX_KEEP_MS
            if (!keeping || chain.getArg(0) == true) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = true
            chain.proceed(args)
        }
    }

    /** uptime when the current keep started; 0 when not keeping. system_server WM lock. */
    private var keepSince = 0L
    private var timedOut = false

    private fun field(clazz: Class<*>, name: String) = generateSequence(clazz) { it.superclass }
        .firstNotNullOf { c -> runCatching { c.getDeclaredField(name) }.getOrNull() }
        .apply { isAccessible = true }

    private fun method(clazz: Class<*>, name: String) = generateSequence(clazz) { it.superclass }
        .firstNotNullOf { c -> runCatching { c.getDeclaredMethod(name) }.getOrNull() }
        .apply { isAccessible = true }
}
