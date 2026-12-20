package com.farid.divepilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Foreground service so Gemini Live mic streaming keeps working over other apps. */
class LiveVoiceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private fun notificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "DivePilot Live", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = notificationBuilder()
            .setContentTitle("🎙️ DivePilot Gemini Live")
            .setContentText("কথা শুনছে — বন্ধ করতে app থেকে Live বন্ধ করুন")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(android.app.PendingIntent.getActivity(
                this, 98,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            ))
            .addAction(android.R.drawable.ic_media_pause, "🛑 STOP",
                android.app.PendingIntent.getBroadcast(
                    this, 99,
                    Intent(MainActivity.ACTION_STOP_ALL).setPackage(packageName),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                ))
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            // Mic permission revoked / background-start refused: do not
            // crash the process; AgentService still holds the session.
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "divepilot_live"
        private const val NOTIF_ID = 4202
        fun start(context: Context) {
            val intent = Intent(context, LiveVoiceService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
        fun stop(context: Context) {
            context.stopService(Intent(context, LiveVoiceService::class.java))
        }
    }
}
