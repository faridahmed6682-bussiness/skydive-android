package com.farid.divepilot

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Modular handlers for DivePilot's professional MCP Bridge tools:
 * `list_apps`, `wait_for_text`, `press_key`, `device_status`,
 * `open_settings_panel`, `list_skills`, and `run_skill`.
 */
object McpProToolHandlers {

    fun execListApps(appCtx: Context, args: JSONObject): JSONObject {
        val filter = args.optString("filter", "").trim().lowercase()
        val limit = args.optInt("limit", 60).coerceIn(1, 100)
        val pm = appCtx.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        } catch (e: Exception) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "list_apps")
                .put("error", e.message ?: "Could not query launchable apps")
        }

        val seen = LinkedHashSet<String>()
        val items = ArrayList<Pair<String, String>>()
        for (ri in resolveInfos) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || !seen.add(pkg)) continue
            val label = try {
                ri.loadLabel(pm).toString().trim()
            } catch (_: Exception) {
                pkg
            }
            if (filter.isNotEmpty() && !label.lowercase().contains(filter) && !pkg.lowercase().contains(filter)) {
                continue
            }
            items.add(label to pkg)
        }
        items.sortBy { it.first.lowercase() }

        val arr = JSONArray()
        for ((label, pkg) in items.take(limit)) {
            arr.put(
                JSONObject()
                    .put("name", label)
                    .put("package_name", pkg)
            )
        }
        return JSONObject()
            .put("status", "success")
            .put("tool", "list_apps")
            .put("count", arr.length())
            .put("totalMatched", items.size)
            .put("apps", arr)
            .put("message", "Listed ${arr.length()} launchable app(s)")
    }

    fun execWaitForText(
        args: JSONObject,
        indexScreen: (PilotAccessibilityService, Int) -> List<IndexedUiNode>,
        attachObserve: (JSONObject, PilotAccessibilityService?, JSONObject, String, List<String>) -> JSONObject
    ): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "wait_for_text")
                .put("error", "Accessibility service is not enabled")

        val query = args.optString("text", "").trim()
        if (query.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "wait_for_text")
                .put("error", "text is required")
        }
        val exact = args.optBoolean("exact", false)
        val waitGone = args.optBoolean("gone", false)
        val timeoutMs = args.optLong("timeout_ms", 6_000L).coerceIn(500L, 15_000L)
        val startMs = System.currentTimeMillis()
        val deadline = startMs + timeoutMs
        val beforePkg = PilotAccessibilityService.currentPackage
        var beforeLabels: List<String> = emptyList()

        while (true) {
            val indexed = indexScreen(a11y, 180)
            if (beforeLabels.isEmpty()) beforeLabels = indexed.map { it.safeLabel }
            val match = McpUiFormatter.findByText(indexed, query, exact = exact)
            val satisfied = if (waitGone) match == null else match != null
            if (satisfied) {
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                val out = JSONObject()
                    .put("status", "success")
                    .put("tool", "wait_for_text")
                    .put("satisfied", true)
                    .put("gone", waitGone)
                    .put("waitedMs", elapsed)
                    .put("package", PilotAccessibilityService.currentPackage)
                if (match != null) {
                    out.put("matchedId", match.shortId)
                        .put("label", SecretMasker.mask(match.safeLabel.take(60)))
                }
                out.put(
                    "message",
                    if (waitGone) "Text '$query' disappeared after ${elapsed}ms"
                    else "Found '$query' (${match?.shortId.orEmpty()}) after ${elapsed}ms"
                )
                return attachObserve(out, a11y, args, beforePkg, beforeLabels)
            }
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(300L)
        }

        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val out = JSONObject()
            .put("status", "failed")
            .put("tool", "wait_for_text")
            .put("satisfied", false)
            .put("gone", waitGone)
            .put("waitedMs", elapsed)
            .put(
                "message",
                if (waitGone) "Timed out waiting for '$query' to disappear (${elapsed}ms)"
                else "Timed out waiting for '$query' to appear (${elapsed}ms)"
            )
        return attachObserve(out, a11y, args, beforePkg, beforeLabels)
    }

    fun execPressKey(
        args: JSONObject,
        resetStuckBrake: () -> Unit,
        attachObserve: (JSONObject, PilotAccessibilityService?, JSONObject, String, List<String>) -> JSONObject,
        approveKey: (key: String, pkg: String, labels: List<String>) -> Boolean = { key, _, _ ->
            key != "enter" && key != "search"
        }
    ): JSONObject {
        val rawKey = args.optString("key", "")
        val key = PressKeyPolicy.normalize(rawKey)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_key")
                .put("error", "Unsupported key '$rawKey'. Allowed: ${PressKeyPolicy.supportedKeys().joinToString(", ")}")

        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_key")
                .put("error", "Accessibility service is not enabled")

        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = a11y.screenElements(40).map { it.label }.filter { it.isNotBlank() }
        val beforeSeq = a11y.currentUiSeq()

        if ((key == "enter" || key == "search") && !approveKey(key, beforePkg, beforeLabels)) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "press_key")
                .put("key", key)
                .put("denied", true)
                .put("message", "User denied or approval timed out (90s) for press_key '$key'")
        }

        val ok = when (key) {
            "enter", "search" -> {
                var performed = DivePilotImeService.instance?.performEnterOrSearch() == true
                if (!performed) {
                    performed = a11y.enter()
                }
                if (!performed) {
                    a11y.clickSendOrEnter {
                        DivePilotImeService.instance?.performEnterOrSearch() == true
                    }
                    a11y.awaitQuietSettle(
                        sinceSeq = beforeSeq,
                        policy = AdaptiveSettlePolicy.forAction(
                            action = "enter",
                            fastTier = false,
                            browser = false
                        )
                    )
                    performed = a11y.currentUiSeq() > beforeSeq
                }
                performed
            }
            "delete" -> {
                (DivePilotImeService.instance?.deleteBack() == true) || a11y.deleteLastChar()
            }
            "back" -> a11y.back()
            "home" -> a11y.home()
            "recents" -> a11y.recents()
            else -> false
        }
        if (ok) {
            a11y.awaitQuietSettle(
                sinceSeq = beforeSeq,
                policy = AdaptiveSettlePolicy.forAction(
                    action = if (key == "enter" || key == "search") "enter" else "tap",
                    fastTier = false,
                    browser = false
                )
            )
        }
        val afterPkg = PilotAccessibilityService.currentPackage
        if (key == "home" || key == "recents" || (key == "back" && afterPkg != beforePkg)) {
            resetStuckBrake()
        }

        val out = JSONObject()
            .put("status", if (ok) "success" else "failed")
            .put("tool", "press_key")
            .put("key", key)
            .put("package", afterPkg)
            .put("screenChanged", afterPkg != beforePkg || a11y.currentUiSeq() != beforeSeq)
            .put("message", if (ok) "Pressed key '$key'" else "Could not press key '$key'")
        return attachObserve(out, a11y, args, beforePkg, beforeLabels)
    }

    fun execDeviceStatus(appCtx: Context): JSONObject {
        val bm = appCtx.getSystemService(BatteryManager::class.java)
        val batteryPct = try { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1 } catch (_: Exception) { -1 }
        val charging = try { bm?.isCharging == true } catch (_: Exception) { false }

        val pm = appCtx.getSystemService(PowerManager::class.java)
        val screenOn = try { pm?.isInteractive == true } catch (_: Exception) { true }
        val ignoringBatteryOpt = try { pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true } catch (_: Exception) { false }

        val km = appCtx.getSystemService(KeyguardManager::class.java)
        val locked = try { km?.isKeyguardLocked == true } catch (_: Exception) { false }

        val cm = appCtx.getSystemService(ConnectivityManager::class.java)
        var networkType = "offline"
        try {
            val active = cm?.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            if (caps != null) {
                networkType = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "other"
                }
            }
        } catch (_: Exception) {}

        val a11yReady = PilotAccessibilityService.instance != null
        val curPkg = PilotAccessibilityService.currentPackage
        val curAct = PilotAccessibilityService.currentActivity
        val skillCount = McpActionCache.listSkills(appCtx).size
        val timing = McpTimingStats.snapshot()

        return JSONObject()
            .put("status", "success")
            .put("tool", "device_status")
            .put("batteryPercent", batteryPct)
            .put("charging", charging)
            .put("network", networkType)
            .put("screenOn", screenOn)
            .put("locked", locked)
            .put("batteryUnrestricted", ignoringBatteryOpt)
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("accessibilityReady", a11yReady)
            .put("currentPackage", curPkg)
            .put("currentActivity", curAct)
            .put("cachedSkills", skillCount)
            .put("timingLastMs", timing.lastMs)
            .put("timingP50Ms", timing.p50Ms)
            .put("timingLastTier", timing.lastTier)
            .put("timingSummary", timing.summary)
            .put(
                "message",
                "Battery ${batteryPct}% (${if (charging) "charging" else "discharging"}), " +
                    "network=$networkType, screen=${if (screenOn) "on" else "off"}, " +
                    "locked=$locked, a11y=$a11yReady, skills=$skillCount, ${timing.summary}"
            )
    }

    fun execOpenSettingsPanel(
        appCtx: Context,
        args: JSONObject,
        resetStuckBrake: () -> Unit,
        attachObserve: (JSONObject, PilotAccessibilityService?, JSONObject, String, List<String>) -> JSONObject
    ): JSONObject {
        val rawPanel = args.optString("panel", "main")
        val resolved = OpenSettingsPanelPolicy.resolve(rawPanel)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "open_settings_panel")
                .put(
                    "error",
                    "Unsupported panel '$rawPanel'. Allowed: ${OpenSettingsPanelPolicy.supportedPanels().joinToString(", ")}"
                )

        val a11y = PilotAccessibilityService.instance
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = a11y?.screenElements(30)?.map { it.label }.orEmpty()
        val beforeSeq = a11y?.currentUiSeq() ?: 0L

        return try {
            val intent = Intent(resolved.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (resolved.requiresAppUri) {
                intent.data = Uri.fromParts("package", appCtx.packageName, null)
            }
            appCtx.startActivity(intent)
            if (a11y != null) a11y.awaitUiEvent(beforeSeq, 1_500L)
            Thread.sleep(250L)
            resetStuckBrake()
            val out = JSONObject()
                .put("status", "success")
                .put("tool", "open_settings_panel")
                .put("panel", resolved.panel)
                .put("currentPackage", PilotAccessibilityService.currentPackage)
                .put("message", "Opened Settings panel '${resolved.panel}'")
            attachObserve(out, a11y, args, beforePkg, beforeLabels)
        } catch (e: Exception) {
            JSONObject()
                .put("status", "failed")
                .put("tool", "open_settings_panel")
                .put("panel", resolved.panel)
                .put("error", e.message ?: "Could not open Settings panel")
        }
    }

    fun execListSkills(appCtx: Context, args: JSONObject): JSONObject {
        val limit = args.optInt("limit", SkillMatchPolicy.MAX_SKILLS_RETURNED).coerceIn(1, 50)
        val skills = McpActionCache.listSkills(appCtx, limit)
        val arr = JSONArray()
        for (p in skills) {
            arr.put(
                JSONObject()
                    .put("key", p.key)
                    .put("prompt", p.prompt.take(120))
                    .put("templatePattern", p.templatePattern.take(120))
                    .put("startPkg", p.startPkg)
                    .put("steps", p.steps.size)
                    .put("hitCount", p.hitCount)
                    .put("confidence", Math.round(p.confidenceScore() * 100.0) / 100.0)
            )
        }
        return JSONObject()
            .put("status", "success")
            .put("tool", "list_skills")
            .put("count", arr.length())
            .put("skills", arr)
            .put("message", "Found ${arr.length()} reusable skill(s)")
    }

    fun execRunSkill(
        appCtx: Context,
        args: JSONObject,
        executor: McpBridgeToolExecutor
    ): JSONObject {
        val keyOrPrompt = args.optString("skill_key", "").ifBlank { args.optString("prompt", "") }.trim()
        val slotValue = args.optString("query", "").trim()
        val (valid, reason) = SkillMatchPolicy.validateRunSkill(keyOrPrompt, slotValue)
        if (!valid) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "run_skill")
                .put("blocked", reason.contains("safety policy", ignoreCase = true))
                .put("error", reason)
        }
        val match = McpActionCache.findSkill(appCtx, keyOrPrompt, PilotAccessibilityService.currentPackage)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "run_skill")
                .put("error", "No active cached skill matched '$keyOrPrompt'")
        val effectiveSlot = slotValue.ifBlank { match.slotValue }
        val res = McpActionCache.replayCached(appCtx, match.plan, effectiveSlot, executor)
        return res
            .put("tool", "run_skill")
            .put("skillKey", match.plan.key)
            .put("matchedViaTemplate", match.matchedViaTemplate || slotValue.isNotBlank())
    }
}
