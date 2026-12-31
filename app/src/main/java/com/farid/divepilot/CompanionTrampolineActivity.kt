package com.farid.divepilot

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.widget.Toast

/**
 * Zero-flash translucent trampoline Activity so home-screen widget & App Icon Shortcut
 * taps reliably launch the Skydive Cat overlay, perform art/dance/sing/feed, toggle
 * MCP Bridge, run safe cached skills, or STOP everything on Android 14/15 without
 * hitting ForegroundServiceStartNotAllowedException.
 */
class CompanionTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleAction(this, intent)
        suppressTransition()
        finish()
        suppressTransition()
    }

    private fun suppressTransition() {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val ACTION_HEART = "com.farid.divepilot.WIDGET_HEART"
        const val ACTION_DANCE = "com.farid.divepilot.WIDGET_DANCE"
        const val ACTION_SING = "com.farid.divepilot.WIDGET_SING"
        const val ACTION_FEED = "com.farid.divepilot.WIDGET_FEED"
        const val ACTION_PET = "com.farid.divepilot.WIDGET_PET"
        const val ACTION_BRIDGE_TOGGLE = "com.farid.divepilot.WIDGET_BRIDGE_TOGGLE"
        const val ACTION_STOP = "com.farid.divepilot.WIDGET_STOP"
        const val ACTION_RUN_SKILL = "com.farid.divepilot.WIDGET_RUN_SKILL"
        const val EXTRA_SKILL_KEY = "skill_key"

        fun handleAction(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            val appCtx = context.applicationContext
            when (action) {
                ACTION_STOP -> {
                    appCtx.sendBroadcast(Intent(MainActivity.ACTION_STOP_ALL).setPackage(appCtx.packageName))
                    SharedCompanionBus.perform(CompanionAction.StopPerform)
                    DivePilotWidgets.refreshAll(appCtx)
                    return
                }
                ACTION_BRIDGE_TOGGLE -> {
                    val snap = McpBridgeClient.state.value
                    if (snap.status == McpBridgeStatus.ONLINE || snap.status == McpBridgeStatus.CONNECTING) {
                        McpBridgeService.stop(appCtx)
                        McpBridgeClient.disconnect()
                        toastMain(appCtx, "MCP Bridge বন্ধ করা হয়েছে")
                    } else {
                        val started = McpBridgeService.start(appCtx)
                        toastMain(appCtx, if (started) "MCP Bridge চালু হচ্ছে…" else "আগে Bridge URL সেট করুন")
                    }
                    DivePilotWidgets.refreshAll(appCtx)
                    return
                }
                ACTION_RUN_SKILL -> {
                    val key = intent.getStringExtra(EXTRA_SKILL_KEY).orEmpty()
                    if (key.isBlank()) return
                    val plan = McpActionCache.findSkill(appCtx, key)?.plan
                    if (plan == null) {
                        toastMain(appCtx, "স্কিলটি পাওয়া যায়নি")
                        return
                    }
                    // Safety rule: never auto-run banking/payment skills from a 1-tap widget.
                    if (McpBridgePolicy.isBlockedScreenshotPackage(plan.startPkg) ||
                        McpBridgePolicy.isBankingOrPaymentApp(plan.startPkg)
                    ) {
                        toastMain(appCtx, "নিরাপত্তার কারণে ব্যাংক/পেমেন্ট স্কিল উইজেট থেকে সরাসরি চলে না")
                        return
                    }
                    if (PilotAccessibilityService.instance == null) {
                        toastMain(appCtx, "আগে Setup থেকে Accessibility চালু করুন")
                        return
                    }
                    Thread {
                        val res = McpActionCache.replayCached(appCtx, plan)
                        val ok = res.optString("status") == "success"
                        if (ok) CompanionPetStore.recordTaskDone(appCtx)
                        toastMain(appCtx, if (ok) "⚡ হয়ে গেছে (${res.optLong("elapsedMs", 0L)}ms)" else "স্কিল চালানো যায়নি")
                        DivePilotWidgets.refreshAll(appCtx)
                    }.apply { name = "widget-skill-run"; isDaemon = true; start() }
                    return
                }
            }

            // Companion visual actions: ensure overlay is ready & unhidden.
            if (!AndroidSettings.canDrawOverlays(appCtx)) {
                toastMain(appCtx, "আগে DivePilot থেকে Overlay অনুমতি দিন")
                return
            }
            val settings = Settings(appCtx)
            if (settings.stealthExecution) {
                toastMain(appCtx, "Stealth মোড চালু — বিড়াল দেখতে Stealth বন্ধ করুন")
                return
            }
            val companion = SharedCompanionBus.get() ?: CompanionStageOverlay(appCtx).also { created ->
                created.onTalkRequested = {
                    try {
                        appCtx.startActivity(
                            Intent(appCtx, MainActivity::class.java).apply {
                                this.action = MainActivity.ACTION_QUICK_VOICE
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                        )
                    } catch (_: Exception) {}
                }
                SharedCompanionBus.attach(created)
            }
            companion.show()
            val compAction: CompanionAction = when (action) {
                ACTION_HEART -> CompanionAction.DrawArt(ArtPreset.HEART, colorHex = "#FFFB7185")
                ACTION_DANCE -> CompanionAction.Dance(DanceStyle.entries.random())
                ACTION_SING -> CompanionAction.Sing(SynthMelody.HAPPY_CHIME)
                ACTION_FEED -> CompanionAction.Feed
                ACTION_PET -> CompanionAction.Pet
                else -> return
            }
            val msg = companion.perform(compAction)
            DivePilotWidgets.refreshAll(appCtx)
            if (action == ACTION_FEED) toastMain(appCtx, msg)
        }

        private fun toastMain(context: Context, text: String) {
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {}
            }
        }
    }
}
