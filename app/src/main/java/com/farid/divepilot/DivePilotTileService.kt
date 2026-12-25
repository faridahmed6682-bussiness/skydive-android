package com.farid.divepilot

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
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
        // Never start listening behind the keyguard.
        if (isLocked) {
            try {
                unlockAndRun { launchQuickVoice() }
            } catch (_: Exception) {
            }
            return
        }
        launchQuickVoice()
    }

    private fun launchQuickVoice() {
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
        val status = QuickStartPolicy.status(
            agentRunning = AgentService.instance != null,
            accessibilityReady = PilotAccessibilityService.instance != null
        )
        tile.state = if (status == QuickStartStatus.RUNNING) {
            Tile.STATE_ACTIVE
        } else {
            Tile.STATE_INACTIVE
        }
        tile.label = getString(R.string.quick_tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = getString(
                when (status) {
                    QuickStartStatus.RUNNING -> R.string.quick_tile_running
                    QuickStartStatus.READY -> R.string.quick_tile_ready
                    QuickStartStatus.SETUP_NEEDED -> R.string.quick_tile_setup
                }
            )
        }
        tile.updateTile()
    }

    companion object {
        /** Asks the system to rebind the tile so its status text is fresh. */
        fun refresh(context: Context) {
            try {
                requestListeningState(
                    context,
                    ComponentName(context, DivePilotTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }
    }
}
