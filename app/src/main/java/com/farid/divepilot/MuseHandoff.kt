package com.farid.divepilot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure JVM-testable helper for handing a prompt from DivePilot directly to Muse
 * (no unofficial APIs, no cookie/session scraping — user explicitly taps Send to Muse).
 */
object MuseHandoffPolicy {
    const val DEFAULT_MUSE_URL = "https://muse.ai"
    const val MAX_PROMPT_LENGTH = 2000

    data class Validation(val ok: Boolean, val prompt: String = "", val reason: String = "ok")

    fun validatePrompt(raw: String): Validation {
        val clean = raw.trim()
        if (clean.isEmpty()) return Validation(false, reason = "Prompt is empty")
        return Validation(true, prompt = clean.take(MAX_PROMPT_LENGTH))
    }

    /** Ensure a Muse target web URL is safe https:// (or empty). */
    fun sanitizeMuseUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("https://", ignoreCase = true)) trimmed else ""
    }
}

/**
 * Opens Muse (installed package or safe HTTPS URL), puts the prompt in the clipboard,
 * ensures MCP Bridge wakes up, and when Accessibility is active attempts to paste
 * and click Send so Muse immediately picks up the task and runs it via MCP.
 */
object MuseHandoff {
    private const val PREFS = "divepilot_muse_handoff"
    private const val KEY_PKG = "muse_package"
    private const val KEY_URL = "muse_url"
    private const val KEY_ROUTE_MUSE = "always_route_through_muse"

    private val _alwaysRouteFlow = MutableStateFlow(true)
    @Volatile private var alwaysRouteLoaded = false

    fun alwaysRouteFlow(context: Context): StateFlow<Boolean> {
        if (!alwaysRouteLoaded) {
            _alwaysRouteFlow.value = isAlwaysRouteThroughMuse(context)
            alwaysRouteLoaded = true
        }
        return _alwaysRouteFlow.asStateFlow()
    }

    fun isAlwaysRouteThroughMuse(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ROUTE_MUSE, true)

    fun setAlwaysRouteThroughMuse(context: Context, enabled: Boolean) {
        alwaysRouteLoaded = true
        _alwaysRouteFlow.value = enabled
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ROUTE_MUSE, enabled)
            .apply()
    }

    fun getTargetPackage(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PKG, "") ?: ""

    fun getTargetUrl(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_URL, MuseHandoffPolicy.DEFAULT_MUSE_URL)
            ?: MuseHandoffPolicy.DEFAULT_MUSE_URL

    fun saveTarget(context: Context, pkg: String, url: String) {
        val cleanUrl = MuseHandoffPolicy.sanitizeMuseUrl(url)
            .ifBlank { MuseHandoffPolicy.DEFAULT_MUSE_URL }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PKG, pkg.trim())
            .putString(KEY_URL, cleanUrl)
            .apply()
    }

    data class HandoffResult(val launched: Boolean, val autoTyped: Boolean, val message: String)

    fun sendPromptToMuse(
        context: Context,
        rawPrompt: String,
        useCache: Boolean = true,
        onComplete: (HandoffResult) -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val validation = MuseHandoffPolicy.validatePrompt(rawPrompt)
        if (!validation.ok) {
            onComplete(HandoffResult(false, false, validation.reason))
            return
        }
        val prompt = validation.prompt
        val startPkg = PilotAccessibilityService.currentPackage

        // 0. Fast local Action Cache v2 replay (supports exact + `{query}` template matches).
        if (useCache) {
            val match = McpActionCache.lookupMatch(appCtx, prompt, startPkg)
            if (match != null) {
                Thread {
                    val res = McpActionCache.replayCached(appCtx, match.plan, match.slotValue)
                    val ok = res.optString("status") == "success"
                    Handler(Looper.getMainLooper()).post {
                        if (ok) {
                            val modeNote = if (match.matchedViaTemplate) " (template match)" else ""
                            onComplete(
                                HandoffResult(
                                    launched = true,
                                    autoTyped = false,
                                    message = "Replayed from Action Cache v2$modeNote (${match.plan.steps.size} steps, 0 Muse calls)."
                                )
                            )
                        } else {
                            // Self-healing fallback: replayCached already recorded failure & auto-expired at 2 failures.
                            sendPromptToMuse(appCtx, prompt, useCache = false) { healRes ->
                                onComplete(
                                    healRes.copy(
                                        message = "Cached plan failed — auto-switched to Muse. ${healRes.message}"
                                    )
                                )
                            }
                        }
                    }
                }.apply { isDaemon = true; name = "divepilot-cache-replay"; start() }
                return
            }
        }

        // Start recording safe successful MCP actions for future cache replay.
        McpActionCache.beginSession(prompt, startPkg)

        // 1. Always wake/connect MCP Bridge so Muse can immediately call DivePilot tools.
        val bridgeStore = McpBridgeSettingsStore(appCtx)
        if (bridgeStore.endpoint.isNotBlank() && bridgeStore.hasToken()) {
            val snap = McpBridgeClient.state.value
            if (snap.status == McpBridgeStatus.OFFLINE || snap.status == McpBridgeStatus.ERROR) {
                McpBridgeClient.connect(appCtx)
            }
        }

        // 2. Copy prompt safely to clipboard as reliable handoff fallback.
        try {
            val cm = appCtx.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("DivePilot Muse Prompt", prompt))
        } catch (_: Exception) {}

        // 3. Open Muse app (if configured & installed) or configured HTTPS web URL.
        val configuredPkg = getTargetPackage(appCtx)
        val launched = launchMuse(appCtx, configuredPkg, getTargetUrl(appCtx))
        if (!launched) {
            onComplete(HandoffResult(false, false, "Could not open Muse app or browser. Prompt copied."))
            return
        }

        // 4. If Accessibility is active, wait for Muse to come forward, paste into input, and tap Send.
        val a11y = PilotAccessibilityService.instance
        if (a11y == null) {
            onComplete(
                HandoffResult(
                    launched = true,
                    autoTyped = false,
                    message = "Muse opened. Prompt copied — paste and send (enable Accessibility for auto-paste)."
                )
            )
            return
        }

        Thread {
            var typed = false
            var permissionNote = ""
            try {
                // Event-driven wait for Muse window to appear (zero 250ms polling waste).
                val startSeq = a11y.currentUiSeq()
                val deadline = System.currentTimeMillis() + 3_500L
                while (System.currentTimeMillis() < deadline) {
                    val cur = PilotAccessibilityService.currentPackage
                    if (cur.isNotBlank() && cur != appCtx.packageName) break
                    val rem = (deadline - System.currentTimeMillis()).coerceIn(1L, 350L)
                    a11y.awaitUiEvent(a11y.currentUiSeq(), rem)
                }
                a11y.awaitQuietSettle(startSeq, SettlePolicy(quietMs = 80L, capMs = 420L))
                val svc = PilotAccessibilityService.instance
                if (svc != null &&
                    PilotAccessibilityService.currentPackage != appCtx.packageName &&
                    !svc.focusedIsPassword()
                ) {
                    val beforeTypeSeq = svc.currentUiSeq()
                    val attempt = svc.clearInputAndType(prompt, preferIme = true)
                    typed = attempt.ok
                    if (typed) {
                        svc.awaitQuietSettle(beforeTypeSeq, AdaptiveSettlePolicy.forAction("type", fastTier = true, browser = false))
                        val beforeSendSeq = svc.currentUiSeq()
                        svc.clickSendOrEnter {
                            DivePilotImeService.instance?.performEnterOrSearch() == true
                        }
                        // Event-driven wait for immediate Muse MCP permission prompt (never auto-grants risky prompts).
                        svc.awaitQuietSettle(beforeSendSeq, SettlePolicy(quietMs = 110L, capMs = 750L))
                        val curPkg = PilotAccessibilityService.currentPackage
                        val labels = svc.screenElements(40).map { it.label }
                        val perm = MusePermissionPolicy.inspectScreen(curPkg, configuredPkg, labels)
                        if (perm.detected) {
                            permissionNote = when (perm.risk) {
                                MusePermissionPolicy.PermissionRisk.SENSITIVE_NEEDS_USER ->
                                    " Muse permission prompt detected (sensitive — please review & confirm)."
                                MusePermissionPolicy.PermissionRisk.SAFE_TOOL_PROMPT ->
                                    " Muse is asking to allow a DivePilot tool call ('${perm.buttonLabel}')."
                                MusePermissionPolicy.PermissionRisk.NONE -> ""
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            Handler(Looper.getMainLooper()).post {
                onComplete(
                    if (typed) {
                        HandoffResult(
                            true,
                            true,
                            "Prompt sent to Muse. MCP Bridge is ready for Muse tool calls.$permissionNote"
                        )
                    } else {
                        HandoffResult(true, false, "Muse opened and prompt copied. Tap Paste & Send.")
                    }
                )
            }
        }.apply { isDaemon = true; name = "divepilot-muse-handoff"; start() }
    }

    private fun launchMuse(context: Context, pkg: String, url: String): Boolean {
        if (pkg.isNotBlank()) {
            try {
                val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return true
                }
            } catch (_: Exception) {}
        }
        val safeUrl = MuseHandoffPolicy.sanitizeMuseUrl(url)
            .ifBlank { MuseHandoffPolicy.DEFAULT_MUSE_URL }
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: Exception) {
            false
        }
    }
}
