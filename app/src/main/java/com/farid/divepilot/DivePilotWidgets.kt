package com.farid.divepilot

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

/** Non-exported receiver for fast widget actions when the companion overlay is already live. */
class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        CompanionTrampolineActivity.handleAction(context, intent)
    }
}

/** 2x2 / 3x2 Living Skydive Cat Tamagotchi Widget. */
class LivingCatWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try {
            val views = DivePilotWidgets.buildLivingCatViews(context)
            for (id in appWidgetIds) appWidgetManager.updateAppWidget(id, views)
        } catch (_: Exception) {}
    }
}

/** 4x1 Fast Action & Skill Widget (top 3 safe cached skills + Bridge toggle + red STOP). */
class QuickSkillsWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try {
            val views = DivePilotWidgets.buildQuickSkillsViews(context)
            for (id in appWidgetIds) appWidgetManager.updateAppWidget(id, views)
        } catch (_: Exception) {}
    }
}

/** Shared builder & event-driven refresher for all 3 DivePilot home-screen widgets. */
object DivePilotWidgets {
    fun refreshAll(context: Context) {
        val appCtx = context.applicationContext
        try {
            val mgr = AppWidgetManager.getInstance(appCtx) ?: return
            DivePilotWidgetProvider.refreshAll(appCtx)
            val catIds = mgr.getAppWidgetIds(ComponentName(appCtx, LivingCatWidgetProvider::class.java))
            if (catIds.isNotEmpty()) {
                val views = buildLivingCatViews(appCtx)
                for (id in catIds) mgr.updateAppWidget(id, views)
            }
            val skillIds = mgr.getAppWidgetIds(ComponentName(appCtx, QuickSkillsWidgetProvider::class.java))
            if (skillIds.isNotEmpty()) {
                val views = buildQuickSkillsViews(appCtx)
                for (id in skillIds) mgr.updateAppWidget(id, views)
            }
        } catch (_: Exception) {}
    }

    /** Request launcher to pin a widget right from Settings (API 26+). */
    fun requestPinWidget(context: Context, providerClass: Class<out AppWidgetProvider>): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        return try {
            val mgr = AppWidgetManager.getInstance(context) ?: return false
            if (!mgr.isRequestPinAppWidgetSupported) return false
            mgr.requestPinAppWidget(ComponentName(context, providerClass), null, null)
        } catch (_: Exception) {
            false
        }
    }

    /** Safe trampoline PendingIntent (Android 14/15 cold-start proof + FLAG_IMMUTABLE). */
    fun trampolinePendingIntent(
        context: Context,
        requestCode: Int,
        action: String,
        skillKey: String? = null
    ): PendingIntent {
        val intent = Intent(context, CompanionTrampolineActivity::class.java).apply {
            this.action = action
            if (!skillKey.isNullOrBlank()) {
                putExtra(CompanionTrampolineActivity.EXTRA_SKILL_KEY, skillKey)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun voicePendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_QUICK_VOICE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun buildLivingCatViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_living_cat)
        val settings = Settings(context)
        val skin = CompanionSkin.fromId(settings.companionSkin)
        val pet = CompanionPetStore.load(context)
        val isNight = CompanionLocalQa.isNightSleepHour(
            java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        )
        val isCharging = SharedCompanionBus.get()?.currentCharging() ?: isDeviceCharging(context)

        views.setTextViewText(R.id.cat_widget_avatar, if (skin == CompanionSkin.CAT) pet.moodEmoji(isCharging, isNight) else skin.emoji)
        views.setTextViewText(R.id.cat_widget_title, "Skydive ${skin.labelBn}")
        views.setTextViewText(R.id.cat_widget_bubble, pet.speechBubbleBn(isCharging, isNight))
        views.setProgressBar(R.id.cat_widget_happy_bar, 100, pet.happiness, false)
        views.setProgressBar(R.id.cat_widget_energy_bar, 100, pet.energy, false)

        views.setOnClickPendingIntent(R.id.cat_widget_avatar, trampolinePendingIntent(context, 101, CompanionTrampolineActivity.ACTION_PET))
        views.setOnClickPendingIntent(R.id.cat_btn_heart, trampolinePendingIntent(context, 102, CompanionTrampolineActivity.ACTION_HEART))
        views.setOnClickPendingIntent(R.id.cat_btn_dance, trampolinePendingIntent(context, 103, CompanionTrampolineActivity.ACTION_DANCE))
        views.setOnClickPendingIntent(R.id.cat_btn_feed, trampolinePendingIntent(context, 104, CompanionTrampolineActivity.ACTION_FEED))
        views.setOnClickPendingIntent(R.id.cat_btn_voice, voicePendingIntent(context, 105))
        return views
    }

    fun buildQuickSkillsViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_quick_skills)
        val safeSkills = try {
            McpActionCache.listSkills(context, 6).filter {
                !McpBridgePolicy.isBlockedScreenshotPackage(it.startPkg) &&
                    !McpBridgePolicy.isBankingOrPaymentApp(it.startPkg)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val btnIds = listOf(R.id.skill_btn_1, R.id.skill_btn_2, R.id.skill_btn_3)
        val fallbacks = listOf(
            Triple("❤️ লাভ", 201, CompanionTrampolineActivity.ACTION_HEART),
            Triple("💃 নাচ", 202, CompanionTrampolineActivity.ACTION_DANCE),
            Triple("🎵 গান", 203, CompanionTrampolineActivity.ACTION_SING)
        )
        btnIds.forEachIndexed { idx, id ->
            val skill = safeSkills.getOrNull(idx)
            if (skill != null) {
                val rawLabel = skill.prompt.trim().take(12)
                val safeLabel = if (rawLabel.isNotEmpty() && Character.isHighSurrogate(rawLabel.last())) {
                    rawLabel.dropLast(1)
                } else rawLabel
                val label = "⚡ $safeLabel"
                views.setTextViewText(id, label)
                views.setOnClickPendingIntent(
                    id,
                    trampolinePendingIntent(context, 210 + idx, CompanionTrampolineActivity.ACTION_RUN_SKILL, skill.key)
                )
            } else {
                val (lbl, rc, act) = fallbacks[idx]
                views.setTextViewText(id, lbl)
                views.setOnClickPendingIntent(id, trampolinePendingIntent(context, rc, act))
            }
        }
        val bridgeOnline = McpBridgeClient.state.value.status == McpBridgeStatus.ONLINE
        views.setTextViewText(R.id.skill_btn_bridge, if (bridgeOnline) "🟢" else "⚡")
        views.setOnClickPendingIntent(
            R.id.skill_btn_bridge,
            trampolinePendingIntent(context, 220, CompanionTrampolineActivity.ACTION_BRIDGE_TOGGLE)
        )
        views.setOnClickPendingIntent(
            R.id.skill_btn_stop,
            trampolinePendingIntent(context, 221, CompanionTrampolineActivity.ACTION_STOP)
        )
        return views
    }

    private fun isDeviceCharging(context: Context): Boolean = try {
        val intent = context.applicationContext.registerReceiver(
            null,
            android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val status = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
    } catch (_: Exception) {
        false
    }
}
