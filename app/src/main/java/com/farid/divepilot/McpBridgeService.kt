package com.farid.divepilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Optional foreground service (dataSync) keeping the MCP Bridge alive when the
 * user explicitly enables "Allow Background Bridge" (default OFF).
 *
 * - Persistent notification includes a Pause/Disconnect button with FLAG_IMMUTABLE.
 * - Handles both Android 14 onTimeout(startId) and Android 15+ onTimeout(startId, fgsType).
 */
class McpBridgeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            McpBridgeClient.disconnect("নোটিফিকেশন থেকে বন্ধ করা হয়েছে")
            try {
                startForegroundCompat(buildNotification("বন্ধ হচ্ছে", "নোটিফিকেশন থেকে বন্ধ করা হয়েছে"))
            } catch (_: Exception) {}
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }

        val store = McpBridgeSettingsStore(this)
        if (!store.allowBackgroundBridge) {
            try {
                startForegroundCompat(buildNotification("বন্ধ হচ্ছে", "Background bridge বন্ধ আছে"))
            } catch (_: Exception) {}
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }

        val snap = McpBridgeClient.state.value
        val started = try {
            startForegroundCompat(buildNotification(snap.status.labelBn, snap.detail))
            true
        } catch (_: Exception) {
            false
        }
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        instance = this
        return START_NOT_STICKY
    }

    /** Android 14+ foreground service timeout handler. */
    override fun onTimeout(startId: Int) {
        handleServiceTimeout("dataSync time limit reached")
    }

    /** Android 15+ (API 35) two-argument foreground service timeout handler (no override on compileSdk 34). */
    @Suppress("unused")
    fun onTimeout(startId: Int, fgsType: Int) {
        handleServiceTimeout("dataSync time limit reached (type=$fgsType)")
    }

    private fun handleServiceTimeout(reason: String) {
        McpBridgeClient.disconnect("Background bridge timeout — আবার চালু করুন ($reason)")
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(status: String, detail: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "DivePilot MCP Bridge",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            501,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            502,
            Intent(this, McpBridgeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("MCP Bridge • $status".take(64))
            .setContentText(detail.take(120))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Pause / Disconnect",
                disconnectIntent
            )
            .build()
    }

    private fun updateNotif(status: String, detail: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification(status, detail))
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "divepilot_mcp_bridge"
        private const val NOTIF_ID = 4208
        const val ACTION_DISCONNECT = "com.farid.divepilot.MCP_BRIDGE_DISCONNECT"
        @Volatile var instance: McpBridgeService? = null

        fun start(context: Context): Boolean {
            val intent = Intent(context, McpBridgeService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun updateNotification(context: Context, status: String, detail: String) {
            instance?.updateNotif(status, detail)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, McpBridgeService::class.java))
            } catch (_: Exception) {}
        }
    }
}
