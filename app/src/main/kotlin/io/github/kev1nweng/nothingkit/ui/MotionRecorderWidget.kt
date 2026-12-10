package io.github.kev1nweng.nothingkit.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.MotionRecorderContract
import io.github.kev1nweng.nothingkit.shared.Packages
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A 2 × 2 home-screen widget: a tap asks the launcher's motion recorder
 * (`DEBUG_MOTION_RECORDER`) to save its last trace lines, and shows the answer.
 */
class MotionRecorderWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        show(context, context.getString(R.string.motion_recorder_widget_idle))
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TAP -> {
                context.sendBroadcast(Intent(MotionRecorderContract.ACTION_SAVE).setPackage(Packages.NOTHING_LAUNCHER))
                // Stays if the recorder is off (nobody answers).
                show(context, context.getString(R.string.motion_recorder_widget_no_answer))
            }
            MotionRecorderContract.ACTION_SAVED -> {
                val file = intent.getStringExtra(MotionRecorderContract.EXTRA_FILE).orEmpty()
                val lines = intent.getIntExtra(MotionRecorderContract.EXTRA_LINES, 0)
                val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                show(
                    context,
                    if (file.isEmpty()) context.getString(R.string.motion_recorder_widget_failed)
                    else context.getString(R.string.motion_recorder_widget_saved, time, lines),
                )
            }
            else -> super.onReceive(context, intent)
        }
    }

    private fun show(context: Context, status: String) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, MotionRecorderWidget::class.java))
        if (ids.isEmpty()) return
        val tap = PendingIntent.getBroadcast(
            context, 0, Intent(context, MotionRecorderWidget::class.java).setAction(ACTION_TAP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val views = RemoteViews(context.packageName, R.layout.widget_motion_recorder).apply {
            setTextViewText(R.id.motion_recorder_status, status)
            setOnClickPendingIntent(R.id.motion_recorder_root, tap)
        }
        manager.updateAppWidget(ids, views)
    }

    private companion object {
        const val ACTION_TAP = "io.github.kev1nweng.nothingkit.action.MOTION_WIDGET_TAP"
    }
}
