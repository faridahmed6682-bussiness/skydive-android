package com.farid.divepilot

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Home-screen widget: one tap starts DivePilot voice (same entry as the
 * Quick Settings tile). Clean-room implementation inspired by the Joyride
 * one-tap start idea; no third-party code.
 *
 * The tap uses a direct activity PendingIntent, so no custom broadcast
 * action exists for other apps to spoof.
 */
class DivePilotWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        // Exported receiver: a spoofed update with bogus IDs must not crash.
        try {
            for (id in appWidgetIds) {
                appWidgetManager.updateAppWidget(id, buildViews(context))
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        /** Refreshes every placed widget; safe to call when none exist. */
        fun refreshAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context) ?: return
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, DivePilotWidgetProvider::class.java)
                )
                if (ids.isEmpty()) return
                val views = buildViews(context)
                for (id in ids) manager.updateAppWidget(id, views)
            } catch (_: Exception) {
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_divepilot)
            val status = QuickStartPolicy.status(
                agentRunning = AgentService.instance != null,
                accessibilityReady = PilotAccessibilityService.instance != null
            )
            views.setTextViewText(
                R.id.widget_status,
                context.getString(
                    when (status) {
                        QuickStartStatus.RUNNING -> R.string.quick_tile_running
                        QuickStartStatus.READY -> R.string.quick_tile_ready
                        QuickStartStatus.SETUP_NEEDED -> R.string.quick_tile_setup
                    }
                )
            )
            val intent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_QUICK_VOICE
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pending = PendingIntent.getActivity(
                context, 43, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            return views
        }
    }
}
