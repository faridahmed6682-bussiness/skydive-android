package com.farid.divepilot

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.UUID

/**
 * AlarmManager-backed scheduled automation (inexact alarms: no
 * SCHEDULE_EXACT_ALARM permission needed; may fire a few minutes late in
 * Doze, which is acceptable for reminders/agent goals).
 *
 * Security shape: MainActivity is exported (launcher), so an intent extra
 * must NEVER carry a goal to run — any app could inject one. Intents carry
 * only the unguessable schedule ID; the goal is looked up from this store
 * and re-decided with [ScheduledAutomationPolicy.decideOnFire] (due time,
 * locked, sensitive, accessibility) at the moment of use. A schedule is
 * consumed only after that decision, so an early/guessed intent cannot
 * burn or trigger it.
 */
object ScheduledAutomationStore {
    private const val PREFS = "divepilot_schedules"
    private const val KEY = "specs"

    /** Unguessable schedule ID (the exported-activity lookup key). */
    fun newId(): String = "sched-" + UUID.randomUUID().toString()

    fun loadAll(context: Context): List<ScheduleSpec> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { ScheduleSpec.decode(it) }
    }

    fun findById(context: Context, id: String): ScheduleSpec? =
        loadAll(context).firstOrNull { it.id == id }

    /** Synchronous commit: a schedule must survive an immediate process
     *  death / reboot, so apply()'s async write is not enough. */
    fun saveAll(context: Context, specs: List<ScheduleSpec>): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, specs.joinToString("\n") { it.encode() })
            .commit()

    /**
     * Returns false when the spec is structurally invalid (weak ID,
     * blank/over-long goal, bad repeat), the cap is reached (new ID only),
     * or the synchronous commit fails. Validation lives here, not only in
     * the UI caller, so no path can store an unusable/unsafe spec.
     */
    fun upsert(context: Context, spec: ScheduleSpec): Boolean {
        if (spec.validateStructural() != null) return false
        val existing = loadAll(context)
        if (existing.none { it.id == spec.id } &&
            existing.size >= ScheduleSpec.MAX_SPECS
        ) {
            return false
        }
        if (!saveAll(context, existing.filter { it.id != spec.id } + spec)) {
            return false
        }
        scheduleAlarm(context, spec)
        return true
    }

    fun cancel(context: Context, id: String) {
        saveAll(context, loadAll(context).filter { it.id != id })
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(pendingIntent(context, id))
    }

    /**
     * After a fire decision has been acted on: re-arm repeats for their
     * next occurrence, drop finished one-shots.
     */
    fun consumeAfterFire(context: Context, spec: ScheduleSpec) {
        if (spec.repeatMinutes > 0 &&
            spec.nextTriggerAfter(System.currentTimeMillis()) != null
        ) {
            upsert(context, spec)
        } else {
            cancel(context, spec.id)
        }
    }

    /**
     * Re-arm every stored schedule. [excludeId] is a schedule whose fire
     * intent MainActivity is about to handle: it must not be reaped as
     * missed or re-armed here before that lookup runs.
     */
    fun rescheduleAll(context: Context, excludeId: String? = null) {
        val now = System.currentTimeMillis()
        val allSpecs = loadAll(context)
        val specs = allSpecs.filter { it.id != excludeId }
        val excluded = allSpecs.filter { it.id == excludeId }
        // Past one-shots (phone off / app killed past the trigger) are
        // MISSED: tell the user once, then drop — never silently vanish
        // and never run a stale UI goal on next open.
        val missed = specs.filter {
            ScheduledAutomationPolicy.isMissedOneShot(it, now)
        }
        missed.forEach { spec ->
            notify(
                context, "DivePilot সময়সূচি",
                ScheduledAutomationPolicy.decisionMessageBn(
                    ScheduleFireDecision.NOTIFY_MISSED, spec.goal
                ),
                spec.id
            )
        }
        // Due-but-inside-grace one-shots stay alive: nextTriggerAfter
        // returns "now" for them, so scheduleAlarm fires immediately and
        // the receiver re-decides (locked/sensitive/grace) at fire time.
        val alive = specs.filter {
            it !in missed && it.nextTriggerAfter(now) != null
        }
        if (alive.size != specs.size) saveAll(context, excluded + alive)
        alive.forEach { scheduleAlarm(context, it) }
    }

    private fun pendingIntent(context: Context, id: String): PendingIntent {
        // Data URI makes PendingIntent identity unique per schedule
        // (extras do not count, and hashCode request codes can collide).
        val intent = Intent(context, ScheduledAutomationReceiver::class.java)
            .setAction("com.farid.divepilot.SCHEDULE_FIRE")
            .setData(Uri.parse("divepilot://schedule/" + Uri.encode(id)))
            .putExtra(ScheduledAutomationReceiver.EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAlarm(context: Context, spec: ScheduleSpec) {
        val next = spec.nextTriggerAfter(System.currentTimeMillis()) ?: return
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            alarm.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, next, pendingIntent(context, spec.id)
            )
        } catch (_: Exception) {
        }
    }

    fun notify(context: Context, title: String, body: String, id: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "DivePilot সময়সূচি",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        // ID ONLY (never the goal): tapping the fallback notification
        // lets MainActivity look the spec up and re-decide, exactly like
        // the alarm launch. Already-consumed schedules re-decide to
        // not-found / NOT_DUE there, so a stale tap cannot re-run them.
        val open = PendingIntent.getActivity(
            context, id.hashCode(),
            Intent(context, MainActivity::class.java)
                .setData(Uri.parse("divepilot://schedule-open/" + Uri.encode(id)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(ScheduledAutomationReceiver.EXTRA_ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Privacy: goal text is private on the lock screen — generic
        // public version, full (already masked/truncated) body only after
        // unlock.
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("DivePilot সময়সূচি")
            .setContentText("একটি সময়সূচির কাজ আছে")
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        try {
            manager.notify(id.hashCode(), notification)
        } catch (_: Exception) {
        }
    }

    /** Drop the fallback notification once MainActivity has taken the
     *  schedule over, so it does not linger as a stale tap target. */
    fun cancelNotification(context: Context, id: String) {
        try {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(id.hashCode())
        } catch (_: Exception) {
        }
    }

    private const val CHANNEL_ID = "divepilot_schedules"
}

class ScheduledAutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_ID) ?: return
        val spec = ScheduledAutomationStore.findById(context, id) ?: return
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val unlocked = keyguard?.isKeyguardLocked != true
        val decision = ScheduledAutomationPolicy.decideOnFire(
            spec = spec,
            deviceUnlocked = unlocked,
            accessibilityReady = PilotAccessibilityService.instance != null,
            nowMs = System.currentTimeMillis()
        )
        // Early/guessed fire: do not consume, do not notify, do not run.
        if (decision == ScheduleFireDecision.NOT_DUE) return
        val message = ScheduledAutomationPolicy.decisionMessageBn(decision, spec.goal)
        if (ScheduledAutomationPolicy.needsLaunchFallbackNotification(decision)) {
            // Fallback FIRST: a background launch blocked by Android
            // 10+ BAL restrictions throws nothing, so this notification
            // (tap = re-decide + run in MainActivity) is the only
            // guaranteed surface. MainActivity cancels it when it takes
            // the schedule over.
            ScheduledAutomationStore.notify(
                context, "DivePilot সময়সূচি",
                ScheduledAutomationPolicy.launchFallbackMessageBn(spec.goal),
                spec.id
            )
            // ID ONLY — MainActivity looks the goal up in the store and
            // re-decides before running; it consumes the schedule there.
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ID, spec.id)
            try {
                context.startActivity(launch)
            } catch (_: Exception) {
                // Launch refused outright: keep the schedule unconsumed
                // so tapping the fallback notification can still run it
                // inside the grace window (stale ones are reaped as
                // missed by rescheduleAll, never run late).
            }
            return
        }
        ScheduledAutomationStore.notify(context, "DivePilot সময়সূচি", message, spec.id)
        ScheduledAutomationStore.consumeAfterFire(context, spec)
    }

    companion object {
        const val EXTRA_ID = "schedule_id"
    }
}

class BootRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            ScheduledAutomationStore.rescheduleAll(context)
        }
    }
}
