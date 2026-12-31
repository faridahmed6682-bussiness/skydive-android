package com.farid.divepilot

import android.content.Context
import java.util.Calendar

/** Pure JVM-testable Tamagotchi state snapshot for widgets and companion reactions. */
data class PetStatus(
    val happiness: Int = 82,
    val energy: Int = 90,
    val tasksDoneToday: Int = 0,
    val petsToday: Int = 0,
    val lastFeedMs: Long = 0L,
    val lastActiveDayKey: Int = 0
) {
    fun moodEmoji(isCharging: Boolean = false, isNight: Boolean = false): String = when {
        isNight -> "😴"
        isCharging -> "⚡"
        happiness >= 80 -> "😻"
        happiness >= 50 -> "😺"
        happiness >= 25 -> "😼"
        else -> "😿"
    }

    fun speechBubbleBn(isCharging: Boolean = false, isNight: Boolean = false): String = when {
        isNight -> "রাত হয়েছে… একটু ঘুমাই 💤"
        isCharging -> "ইয়াহু! চার্জ হচ্ছে ⚡"
        tasksDoneToday > 0 -> "আজ ${tasksDoneToday}টা কাজ শেষ ⚡"
        happiness >= 85 -> "খেলা করবে? 🐾"
        happiness >= 55 -> "আমাকে একটু আদর দাও 🐟"
        else -> "ক্ষুধা পেয়েছে… মাছ দাও 😿"
    }
}

/** Pure JVM-testable decay/reward math so unit tests verify bounds deterministically. */
object PetMath {
    fun dayKey(nowMs: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
    }

    fun applyIdleDecay(current: PetStatus, nowMs: Long): PetStatus {
        val today = dayKey(nowMs)
        val sameDay = current.lastActiveDayKey == today
        val base = if (sameDay) current else current.copy(
            tasksDoneToday = 0,
            petsToday = 0,
            lastActiveDayKey = today
        )
        if (base.lastFeedMs <= 0L) return base.copy(lastActiveDayKey = today)
        val hoursPassed = ((nowMs - base.lastFeedMs).coerceAtLeast(0L) / 3_600_000L).toInt()
        if (hoursPassed < 2) return base
        val drop = (hoursPassed / 2).coerceAtMost(24)
        return base.copy(
            happiness = (base.happiness - drop).coerceIn(15, 100),
            energy = (base.energy - drop / 2).coerceIn(20, 100),
            lastActiveDayKey = today
        )
    }

    fun feedOrPet(current: PetStatus, nowMs: Long): PetStatus {
        val decayed = applyIdleDecay(current, nowMs)
        return decayed.copy(
            happiness = (decayed.happiness + 12).coerceIn(0, 100),
            energy = (decayed.energy + 10).coerceIn(0, 100),
            petsToday = decayed.petsToday + 1,
            lastFeedMs = nowMs
        )
    }

    fun recordTaskDone(current: PetStatus, nowMs: Long): PetStatus {
        val decayed = applyIdleDecay(current, nowMs)
        return decayed.copy(
            happiness = (decayed.happiness + 6).coerceIn(0, 100),
            energy = (decayed.energy - 2).coerceIn(20, 100),
            tasksDoneToday = decayed.tasksDoneToday + 1,
            lastFeedMs = if (decayed.lastFeedMs == 0L) nowMs else decayed.lastFeedMs
        )
    }

    fun recordPlay(current: PetStatus, nowMs: Long): PetStatus {
        val decayed = applyIdleDecay(current, nowMs)
        return decayed.copy(
            happiness = (decayed.happiness + 8).coerceIn(0, 100),
            energy = (decayed.energy - 4).coerceIn(20, 100),
            lastFeedMs = nowMs
        )
    }
}

/** Lightweight SharedPreferences store for the Skydive Cat Tamagotchi state. */
object CompanionPetStore {
    private const val PREFS = "divepilot_pet"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadRaw(context: Context, nowMs: Long): PetStatus {
        val p = prefs(context)
        val lastFeed = p.getLong("lastFeedMs", nowMs)
        val lastDecay = p.getLong("lastDecayMs", lastFeed)
        return PetStatus(
            happiness = p.getInt("happiness", 82).coerceIn(0, 100),
            energy = p.getInt("energy", 90).coerceIn(0, 100),
            tasksDoneToday = p.getInt("tasksDone", 0).coerceAtLeast(0),
            petsToday = p.getInt("petsToday", 0).coerceAtLeast(0),
            lastFeedMs = maxOf(lastFeed, lastDecay),
            lastActiveDayKey = p.getInt("dayKey", PetMath.dayKey(nowMs))
        )
    }

    fun load(context: Context, nowMs: Long = System.currentTimeMillis()): PetStatus =
        PetMath.applyIdleDecay(loadRaw(context, nowMs), nowMs)

    private fun save(context: Context, s: PetStatus, lastDecayMs: Long, actualFeedMs: Long = s.lastFeedMs) {
        prefs(context).edit()
            .putInt("happiness", s.happiness)
            .putInt("energy", s.energy)
            .putInt("tasksDone", s.tasksDoneToday)
            .putInt("petsToday", s.petsToday)
            .putLong("lastFeedMs", actualFeedMs)
            .putLong("lastDecayMs", lastDecayMs)
            .putInt("dayKey", s.lastActiveDayKey)
            .apply()
    }

    fun feedOrPet(context: Context): PetStatus {
        val now = System.currentTimeMillis()
        val next = PetMath.feedOrPet(loadRaw(context, now), now)
        save(context, next, lastDecayMs = now, actualFeedMs = now)
        DivePilotWidgets.refreshAll(context)
        return next
    }

    fun recordTaskDone(context: Context): PetStatus {
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val actualFeed = p.getLong("lastFeedMs", now)
        val raw = loadRaw(context, now)
        val next = PetMath.recordTaskDone(raw, now)
        val elapsedMs = (now - raw.lastFeedMs).coerceAtLeast(0L)
        val twoHours = 2L * 3_600_000L
        val nextDecayMs = if (elapsedMs >= twoHours) now - (elapsedMs % twoHours) else raw.lastFeedMs
        save(context, next, lastDecayMs = nextDecayMs, actualFeedMs = actualFeed)
        DivePilotWidgets.refreshAll(context)
        return next
    }

    fun recordPlay(context: Context): PetStatus {
        val now = System.currentTimeMillis()
        val next = PetMath.recordPlay(loadRaw(context, now), now)
        save(context, next, lastDecayMs = now, actualFeedMs = now)
        DivePilotWidgets.refreshAll(context)
        return next
    }
}
