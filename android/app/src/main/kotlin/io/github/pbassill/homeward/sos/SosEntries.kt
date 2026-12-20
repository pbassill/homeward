package io.github.pbassill.homeward.sos

import android.app.Notification
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R

/** The ways to [SosActivity] from outside the app. They open it, and can do nothing else. */
object SosEntries {
    fun open(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, SosActivity.intent(context), PendingIntent.FLAG_IMMUTABLE)

    /** For the notification that is always there. Android may still ask for the PIN first. */
    fun notificationAction(context: Context): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_sos), context.getString(R.string.sos_button), open(context))
            .setAuthenticationRequired(false)
            .build()

    /** A parent's phone has no use for the widget and the tile. */
    fun offer(context: Context, onChildPhone: Boolean) {
        val state = if (onChildPhone) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        for (entry in listOf(SosWidget::class.java, SosTile::class.java)) {
            try {
                val name = ComponentName(context, entry)
                if (context.packageManager.getComponentEnabledSetting(name) != state) {
                    context.packageManager.setComponentEnabledSetting(name, state, PackageManager.DONT_KILL_APP)
                }
            } catch (e: RuntimeException) {
                Logs.warn("could not offer a way to the SOS", e)
            }
        }
    }
}

class SosWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_sos)
        views.setOnClickPendingIntent(R.id.widget_sos, SosEntries.open(context))
        manager.updateAppWidget(ids, views)
    }
}

/** It always looks switched off, so that it never shows that an SOS is active. */
class SosTile : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() = startActivityAndCollapse(SosEntries.open(this))
}
