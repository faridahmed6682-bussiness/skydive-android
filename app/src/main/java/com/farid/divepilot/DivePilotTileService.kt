package com.farid.divepilot

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings Tile so the user can trigger DivePilot voice directly
 * from the notification shade over any app.
 */
class DivePilotTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_QUICK_VOICE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this, 42, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {}
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val ready = PilotAccessibilityService.instance != null
        tile.state = if (AgentService.instance != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.quick_tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                AgentService.instance != null -> getString(R.string.quick_tile_running)
                ready -> getString(R.string.quick_tile_ready)
                else -> getString(R.string.quick_tile_setup)
            }
        }
        tile.updateTile()
    }
}
