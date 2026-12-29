package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Whether a recents card has the app's running window drawn with it (the live tile).
 *
 * The thumbnail's state says so for most tasks (`LiveTile`), but not for the ones Nothing masks
 * (camera, finance category): `TaskUiStateMapper` answers `AppLocked` for them before it looks at
 * the live tile, so their card is a mask from the swipe's first frame while the window still
 * moves with it. Taken for a plain card, it was moved on its own and parted from its window. For
 * a masked card the host's own condition is asked instead: the running task, its remote targets
 * alive, not switched to its screenshot (which the host does at a release into recents, hiding
 * the window in the same call).
 */
internal object LiveCard {
    private var containers: Method? = null
    private var snapshotView: Method? = null
    private var uiState: Field? = null
    private var runningTask: Method? = null
    private var recentsView: Class<*>? = null
    private var showsScreenshot: Field? = null

    fun install(ctx: HookContext) {
        if (uiState != null) return
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        val tv = ctx.findClass("com.android.quickstep.views.TaskView")
        containers = tv.getMethod("getTaskContainers")
        snapshotView = ctx.findClass("com.android.quickstep.views.TaskContainer").getMethod("getSnapshotView")
        runCatching {
            runningTask = tv.getMethod("isRunningTask")
            showsScreenshot = rv.getDeclaredField("mRunningTaskShowScreenshot").apply { isAccessible = true }
            recentsView = rv
        }.onFailure { ctx.logError("Masked recents cards (camera, finance) are not told from plain ones while live", it) }
        uiState = ctx.findClass("com.android.quickstep.task.thumbnail.TaskThumbnailView").getDeclaredField("uiState").apply { isAccessible = true }
    }

    fun isLive(card: View): Boolean = runCatching {
        @Suppress("UNCHECKED_CAST")
        val list = containers?.invoke(card) as List<Any>
        list.any {
            when (uiState?.get(snapshotView?.invoke(it))?.javaClass?.simpleName) {
                "LiveTile" -> true
                "AppLocked" -> maskedOverWindow(card)
                else -> false
            }
        }
    }.getOrDefault(true)

    /** [card] is a mask while its window is in the scene: the host shows it, elsewhere, as it hides the window. */
    fun isMasked(card: View): Boolean = runCatching { maskedOverWindow(card) && !hasLiveTile(card) }.getOrDefault(false)

    /** [card]'s thumbnail is a hole for its window (its picture not there yet). Not a task card: false. */
    fun hasLiveTile(card: View): Boolean {
        if (containers?.declaringClass?.isInstance(card) != true) return false
        @Suppress("UNCHECKED_CAST")
        val list = containers?.invoke(card) as List<Any>
        return list.any { uiState?.get(snapshotView?.invoke(it))?.javaClass?.simpleName == "LiveTile" }
    }

    private fun maskedOverWindow(card: View): Boolean {
        val rv = card.parent ?: return false
        return recentsView?.isInstance(rv) == true && runningTask?.invoke(card) == true && showsScreenshot?.getBoolean(rv) == false
    }
}
