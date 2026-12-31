package com.farid.divepilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat

/**
 * Long-running work keeper: foreground service (specialUse — user-started
 * screen agent) + partial wake lock while a task, Gemini Live, or training
 * scan is running, so Samsung/Android battery management does not kill
 * background voice commands mid-work. Notification carries STOP.
 *
 * Started only from the foreground (task/Live/training start in the app);
 * if Android refuses a background start, the existing microphone /
 * mediaProjection foreground services still keep the process alive.
 */
class AgentService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val heartbeat = Handler(Looper.getMainLooper())
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            // Re-acquire before the 2h cap expires during very long work.
            try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
            wakeLock = null
            acquireWakeLock()
            heartbeat.postDelayed(this, 30 * 60 * 1000L)
        }
    }
    private var stopReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // STOP from any DivePilot notification must work even if the
        // activity has been destroyed in the background.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { onStopAll?.invoke() }
        }
        stopReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(MainActivity.ACTION_STOP_ALL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "কাজ চলছে"
        try {
            startForegroundNotification(status)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        heartbeat.removeCallbacks(heartbeatRunnable)
        heartbeat.postDelayed(heartbeatRunnable, 30 * 60 * 1000L)
        instance = this
        DivePilotTileService.refresh(this)
        DivePilotWidgetProvider.refreshAll(this)
        return START_NOT_STICKY
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "DivePilot:agent"
            ).apply {
                setReferenceCounted(false)
                // Hard cap: a forgotten session must not drain the battery.
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {}
    }

    private fun startForegroundNotification(status: String) {
        val notification = buildNotification(status, "Background-এ কাজ চলছে — STOP চাপলে থামবে")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(titleStatus: String, bodyText: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "DivePilot কাজ", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 7,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return notificationBuilder()
            .setContentTitle("DivePilot — $titleStatus".take(64))
            .setContentText(bodyText.take(120))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "🛑 STOP",
                    PendingIntent.getBroadcast(
                        this, 99,
                        Intent(MainActivity.ACTION_STOP_ALL).setPackage(packageName),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                ).build()
            )
            .build()
    }

    private fun updateNotificationInternal(titleStatus: String, bodyText: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification(titleStatus, bodyText))
        } catch (_: Exception) {}
    }

    private fun notificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)

    override fun onDestroy() {
        heartbeat.removeCallbacks(heartbeatRunnable)
        try { stopReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        stopReceiver = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        if (instance === this) instance = null
        DivePilotTileService.refresh(this)
        DivePilotWidgetProvider.refreshAll(this)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "divepilot_agent"
        private const val NOTIF_ID = 4203
        private const val EXTRA_STATUS = "status"
        private const val WAKE_LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L // 2 hours
        @Volatile var instance: AgentService? = null
        /** Set by MainActivity; survives activity destruction. */
        @Volatile var onStopAll: (() -> Unit)? = null

        /** Returns false if Android refused the start (background restriction). */
        fun start(context: Context, status: String): Boolean {
            val intent = Intent(context, AgentService::class.java)
                .putExtra(EXTRA_STATUS, status)
            return try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun updateProgress(step: Int, phase: String, goal: String) {
            val svc = instance ?: return
            val title = if (step > 0) "ধাপ $step • ${phase.ifBlank { "চলছে" }}" else phase.ifBlank { "কাজ চলছে" }
            val body = goal.ifBlank { "Background-এ চলছে — STOP চাপলে থামবে" }
            svc.updateNotificationInternal(title, body)
        }

        fun stop(context: Context) {
            try { context.stopService(Intent(context, AgentService::class.java)) }
            catch (_: Exception) {}
        }
    }
}
