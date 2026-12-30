package com.farid.divepilot

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews

/**
 * Upgraded 2x1 DivePilot control bar widget:
 * Voice, Pet (Skydive Cat), and MCP Bridge toggle + last click speed indicator.
 */
class DivePilotWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        // Exported receiver: a spoofed update with bogus IDs must not crash.
        try {
            val views = buildViews(context)
            for (id in appWidgetIds) {
                appWidgetManager.updateAppWidget(id, views)
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        /** Refreshes every placed 2x1 control widget; safe to call when none exist. */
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
            val timing = McpTimingStats.snapshot()
            val bridgeOn = McpBridgeClient.state.value.status == McpBridgeStatus.ONLINE
            val statusText = when {
                AgentService.instance != null -> context.getString(R.string.quick_tile_running)
                timing.count > 0 -> "⚡ ${"%.1fs".format(java.util.Locale.US, timing.lastMs / 1000.0)} • ${if (bridgeOn) "Bridge ON" else timing.lastTier}"
                PilotAccessibilityService.instance != null ->
                    if (bridgeOn) "🟢 Bridge ON • প্রস্তুত" else context.getString(R.string.quick_tile_ready)
                else -> context.getString(R.string.quick_tile_setup)
            }
            views.setTextViewText(R.id.widget_status, statusText)
            views.setTextViewText(R.id.widget_btn_bridge, if (bridgeOn) "🟢 On" else "⚡ Bridge")

            views.setOnClickPendingIntent(R.id.widget_btn_voice, DivePilotWidgets.voicePendingIntent(context, 43))
            views.setOnClickPendingIntent(
                R.id.widget_btn_pet,
                DivePilotWidgets.trampolinePendingIntent(context, 44, CompanionTrampolineActivity.ACTION_PET)
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_bridge,
                DivePilotWidgets.trampolinePendingIntent(context, 45, CompanionTrampolineActivity.ACTION_BRIDGE_TOGGLE)
            )
            return views
        }
    }
}
