package com.farid.divepilot

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Semantic UI locator saved alongside cached actions so replay works across
 * layout tweaks, screen resolutions, and minor app updates (never relies solely on raw x,y or e1..eN).
 */
data class SemanticLocator(
    val label: String = "",
    val resId: String = "",
    val kind: String = "",
    val zone: String = "",
    val cx: Int = -1,
    val cy: Int = -1,
    val iconDHash: String = ""
)

data class CachedToolStep(
    val tool: String,
    val argsJson: String,
    val semantic: SemanticLocator? = null,
    val screenFingerprint: String = "",
    val afterFingerprint: String = ""
)

data class CachedActionPlan(
    val key: String,
    val prompt: String,
    val startPkg: String,
    val steps: List<CachedToolStep>,
    val templatePattern: String = "",
    val appVersionCode: Long = 0L,
    val hitCount: Int = 1,
    val successCount: Int = 1,
    val failCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun confidenceScore(): Double {
        val total = successCount + failCount
        return if (total <= 0) 0.5 else successCount.toDouble() / total.toDouble()
    }
}

/**
 * Pure JVM-testable template extractor so similar tasks share ONE cached plan:
 * e.g. "YouTube-এ cats খোঁজো" and "YouTube-এ cricket খোঁজো" both map to template slot `{query}`.
 */
object McpTemplateMatcher {
    data class TemplateMatch(val pattern: String, val slotValue: String)

    private val quotedRe = Regex("""["“”']([^"“”']{2,60})["“”']""")
    private val enSearchRe = Regex("""^(.*?\b(?:search|find|lookup|play)\s+(?:for\s+)?)(.{2,60})$""", RegexOption.IGNORE_CASE)
    private val bnSearchRe = Regex("""^(.+?\s+)(.{2,60}?)(\s+(?:খোঁজো|খুজো|সার্চ করো|সার্চ|চালাও|প্লে করো))$""")

    private fun buildPattern(prefix: String, suffix: String = ""): String {
        val p = McpActionCachePolicy.normalizePrompt(prefix)
        val s = McpActionCachePolicy.normalizePrompt(suffix)
        return listOf(p, "{query}", s).filter { it.isNotBlank() }.joinToString(" ")
    }

    fun extract(rawPrompt: String): TemplateMatch? {
        val clean = rawPrompt.trim()
        if (clean.length < 6) return null

        quotedRe.find(clean)?.let { m ->
            val value = m.groupValues[1].trim()
            if (value.length >= 2) {
                val pattern = buildPattern(
                    clean.substring(0, m.range.first),
                    clean.substring(m.range.last + 1)
                )
                return TemplateMatch(pattern, value)
            }
        }
        bnSearchRe.find(clean)?.let { m ->
            val value = m.groupValues[2].trim()
            if (value.length >= 2) {
                val pattern = buildPattern(m.groupValues[1], m.groupValues[3])
                return TemplateMatch(pattern, value)
            }
        }
        enSearchRe.find(clean)?.let { m ->
            val value = m.groupValues[2].trim()
            if (value.length >= 2) {
                val pattern = buildPattern(m.groupValues[1])
                return TemplateMatch(pattern, value)
            }
        }
        return null
    }

    /** Pure JVM helper: replace typed query value with `{query}` placeholder. */
    fun parameterizeText(rawText: String, slotValue: String): String {
        if (slotValue.isBlank()) return rawText
        return if (rawText.contains(slotValue, ignoreCase = true)) {
            rawText.replace(slotValue, "{query}", ignoreCase = true)
        } else {
            rawText
        }
    }

    /** Pure JVM helper: substitute `{query}` slot with the new query value. */
    fun hydrateText(rawText: String, queryValue: String): String {
        if (queryValue.isBlank() || "{query}" !in rawText) return rawText
        return rawText.replace("{query}", queryValue)
    }

    /** Replace typed query values inside recorded `type_text` args with `{query}` placeholder. */
    fun parameterizeArgsJson(tool: String, argsJson: String, slotValue: String): String {
        if (tool != "type_text" || slotValue.isBlank()) return argsJson
        return try {
            val obj = JSONObject(argsJson)
            val txt = obj.optString("text", "")
            val replaced = parameterizeText(txt, slotValue)
            if (replaced != txt) obj.put("text", replaced).toString() else argsJson
        } catch (_: Exception) {
            argsJson
        }
    }

    /** Substitute `{query}` slot into replay step arguments. */
    fun hydrateArgs(args: JSONObject, queryValue: String): JSONObject {
        if (queryValue.isBlank()) return args
        if (args.has("text")) {
            val raw = args.optString("text", "")
            val hydrated = hydrateText(raw, queryValue)
            if (hydrated != raw) args.put("text", hydrated)
        }
        return args
    }
}

object McpActionCachePolicy {
    const val MAX_PLANS = 50
    const val MAX_STEPS_PER_PLAN = 12
    const val MAX_CONSECUTIVE_FAILURES = 2

    private val allowedCacheTools = setOf(
        "tap",
        "tap_id",
        "tap_by_text",
        "type_text",
        "swipe",
        "scroll_until_text",
        "open_app",
        "press_back",
        "press_home",
        "wait"
    )

    private val forbiddenPromptMarkers = listOf(
        "password", "passwd", "passcode", "otp", "pin", "cvv", "cvc", "secret",
        "bkash", "nagad", "send money", "cash out", "payment", "pay ", "transfer",
        "delete", "uninstall", "format", "reset", "login", "sign in",
        "পাসওয়ার্ড", "পাসওয়ার্ড", "ওটিপি", "পিন", "বিকাশ", "নগদ", "টাকা", "পেমেন্ট", "মুছে"
    )

    private val digitCodeRegex = Regex("""\b\d{4,8}\b""")

    fun normalizePrompt(raw: String): String {
        return raw.trim()
            .lowercase()
            .replace(Regex("""[.,!?;:'"`~()\[\]{}<>|/\\]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun cacheKey(prompt: String, startPkg: String = ""): String {
        val normPrompt = normalizePrompt(prompt)
        val normPkg = startPkg.trim().lowercase()
        return if (normPkg.isBlank()) normPrompt else "$normPkg::$normPrompt"
    }

    fun isSafeSlotValue(value: String): Boolean {
        val low = value.trim().lowercase()
        if (low.isEmpty()) return false
        if (forbiddenPromptMarkers.any { it in low }) return false
        if (digitCodeRegex.containsMatchIn(low)) return false
        return true
    }

    fun isCacheable(
        prompt: String,
        steps: List<CachedToolStep>,
        touchedPackages: Collection<String> = emptyList()
    ): Boolean {
        val normPrompt = normalizePrompt(prompt)
        if (normPrompt.length < 3) return false
        if (steps.isEmpty() || steps.size > MAX_STEPS_PER_PLAN) return false
        if (forbiddenPromptMarkers.any { it in normPrompt }) return false
        if (digitCodeRegex.containsMatchIn(normPrompt)) return false

        for (pkg in touchedPackages) {
            if (McpBridgePolicy.isBlockedScreenshotPackage(pkg) ||
                McpBridgePolicy.isBankingOrPaymentApp(pkg)
            ) {
                return false
            }
        }
        for (step in steps) {
            if (step.tool !in allowedCacheTools) return false
            val lowArgs = step.argsJson.lowercase()
            if (forbiddenPromptMarkers.any { it in lowArgs }) return false
            if (step.tool == "type_text" && digitCodeRegex.containsMatchIn(lowArgs)) return false
            if (step.tool == "open_app") {
                val pkgMatch = Regex(""""package_name"\s*:\s*"([^"]+)"""").find(lowArgs)?.groupValues?.get(1).orEmpty()
                if (McpBridgePolicy.isBankingOrPaymentApp(pkgMatch)) return false
            }
        }
        return true
    }

    /**
     * Auto-expire a cached plan after 2 consecutive failures OR when the target app version updated.
     */
    fun shouldExpire(plan: CachedActionPlan, currentAppVersionCode: Long = 0L): Boolean {
        if (plan.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return true
        if (plan.appVersionCode > 0L && currentAppVersionCode > 0L && plan.appVersionCode != currentAppVersionCode) {
            return true
        }
        return false
    }

    /**
     * Rank candidate UI nodes for a saved SemanticLocator during self-healing replay:
     * 1. Exact resource-id match (+100)
     * 2. Exact safe label match (+80) or substring match (+45)
     * 3. Same 3x3 universal screen zone (+25)
     * 4. Same element kind (+15)
     */
    fun matchSemanticNode(nodes: List<IndexedUiNode>, locator: SemanticLocator): IndexedUiNode? {
        if (nodes.isEmpty()) return null
        val wantRes = locator.resId.trim().lowercase()
        val wantLbl = locator.label.trim().lowercase()
        val wantKind = locator.kind.trim().lowercase()
        val wantZone = locator.zone.trim().uppercase()

        var best: IndexedUiNode? = null
        var bestScore = 0
        for (n in nodes) {
            if (n.safeLabel.startsWith("[REDACTED]", ignoreCase = true)) continue
            var score = 0
            val nodeRes = n.resId.trim().lowercase()
            val nodeLbl = n.safeLabel.trim().lowercase()
            val nodeZone = ActionCacheScreenFingerprint.zoneOf(n.cx, n.cy)

            if (wantRes.isNotEmpty() && nodeRes == wantRes) score += 100
            else if (wantRes.isNotEmpty() && nodeRes.substringAfterLast('/') == wantRes.substringAfterLast('/')) score += 85

            if (wantLbl.isNotEmpty() && nodeLbl == wantLbl) score += 80
            else if (wantLbl.length >= 2 && nodeLbl.contains(wantLbl)) score += 45
            else if (wantLbl.isNotEmpty()) {
                val bi = McpBilingualMatcher.matchScore(nodeLbl, wantLbl, exact = false)
                if (bi == 2) score += 65
                else if (bi == 1) score += 35
            }

            if (wantZone.isNotEmpty() && nodeZone == wantZone) score += 25
            if (wantKind.isNotEmpty() && n.kind.trim().lowercase() == wantKind) score += 15

            if (score > bestScore && score >= 45) {
                bestScore = score
                best = n
            }
        }
        return best
    }

    fun serializeSteps(steps: List<CachedToolStep>): String {
        val arr = JSONArray()
        for (s in steps) {
            val obj = JSONObject()
                .put("tool", s.tool)
                .put("args", JSONObject(s.argsJson.ifBlank { "{}" }))
            s.semantic?.let { sem ->
                obj.put(
                    "semantic",
                    JSONObject()
                        .put("label", sem.label)
                        .put("resId", sem.resId)
                        .put("kind", sem.kind)
                        .put("zone", sem.zone)
                        .put("cx", sem.cx)
                        .put("cy", sem.cy)
                )
            }
            if (s.screenFingerprint.isNotBlank()) obj.put("screenFp", s.screenFingerprint)
            if (s.afterFingerprint.isNotBlank()) obj.put("afterFp", s.afterFingerprint)
            arr.put(obj)
        }
        return arr.toString()
    }
}

/**
 * Persistent v2 Semantic Action Cache for Muse MCP workflows:
 * - Stores SemanticLocators (resId/label/kind/3x3 zone) instead of brittle e1..eN IDs.
 * - Supports `{query}` template reuse across similar prompts.
 * - Tracks confidence score, consecutive failure decay (auto-expire at 2), and appVersionCode drift.
 * - Automatically pauses recording during replay to prevent self-pollution.
 */
object McpActionCache {
    private const val PREFS = "divepilot_mcp_action_cache"
    private const val KEY_PLANS = "plans_v2_json"

    private val replaying = AtomicBoolean(false)

    @Volatile private var activePrompt: String = ""
    @Volatile private var activeTemplate: McpTemplateMatcher.TemplateMatch? = null
    @Volatile private var activeStartPkg: String = ""
    private val activeSteps = ArrayList<CachedToolStep>()
    private val activePkgs = LinkedHashSet<String>()
    private val lock = Any()

    data class LookupResult(
        val plan: CachedActionPlan,
        val slotValue: String = "",
        val matchedViaTemplate: Boolean = false
    )

    fun beginSession(prompt: String, startPkg: String) {
        synchronized(lock) {
            activePrompt = prompt.trim()
            activeTemplate = McpTemplateMatcher.extract(prompt)
            activeStartPkg = startPkg.trim()
            activeSteps.clear()
            activePkgs.clear()
            if (activeStartPkg.isNotBlank()) activePkgs.add(activeStartPkg)
        }
    }

    /** Backwards-compatible wrapper for recording a step without extra semantic fields. */
    fun recordStep(
        context: Context,
        toolName: String,
        args: JSONObject,
        currentPkg: String,
        succeeded: Boolean
    ) {
        recordSemanticStep(
            context = context,
            toolName = toolName,
            args = args,
            currentPkg = currentPkg,
            succeeded = succeeded,
            semantic = null,
            screenFingerprint = "",
            afterFingerprint = ""
        )
    }

    fun recordSemanticStep(
        context: Context,
        toolName: String,
        args: JSONObject,
        currentPkg: String,
        succeeded: Boolean,
        semantic: SemanticLocator?,
        screenFingerprint: String,
        afterFingerprint: String
    ) {
        if (replaying.get()) return
        val toCommit: Pair<CachedSessionSnapshot, Pair<List<CachedToolStep>, Set<String>>>?
        synchronized(lock) {
            if (activePrompt.isBlank() || !succeeded) return
            if (currentPkg.isNotBlank()) activePkgs.add(currentPkg)
            if (toolName !in setOf("ping", "ui_tree", "get_current_app", "screenshot", "batch_actions", "open_url")) {
                if (activeSteps.size < McpActionCachePolicy.MAX_STEPS_PER_PLAN) {
                    // Canonicalize brittle short IDs (`tap_id`) to semantic `tap_by_text` when label is known.
                    val (storedTool, storedArgs) = canonicalizeForStorage(toolName, args, semantic, activeTemplate)
                    if (storedTool.isNotBlank()) {
                        activeSteps.add(
                            CachedToolStep(
                                tool = storedTool,
                                argsJson = storedArgs,
                                semantic = semantic,
                                screenFingerprint = screenFingerprint,
                                afterFingerprint = afterFingerprint
                            )
                        )
                    }
                }
            }
            toCommit = if (activeSteps.isNotEmpty()) {
                CachedSessionSnapshot(activePrompt, activeTemplate?.pattern.orEmpty(), activeStartPkg) to
                    (activeSteps.toList() to activePkgs.toSet())
            } else {
                null
            }
        }
        toCommit?.let { (snap, data) ->
            val openedPkg = data.first.firstOrNull { it.tool == "open_app" }?.let { s ->
                try { JSONObject(s.argsJson).optString("package_name", "") } catch (_: Exception) { "" }
            }.orEmpty()
            val targetPkg = openedPkg.ifBlank {
                data.second.firstOrNull { it != context.packageName }.orEmpty()
            }
            val verCode = readAppVersionCode(context, targetPkg)
            savePlan(
                context = context,
                prompt = snap.prompt,
                startPkg = snap.startPkg,
                steps = data.first,
                touchedPackages = data.second,
                templatePattern = snap.templatePattern,
                appVersionCode = verCode
            )
        }
    }

    private data class CachedSessionSnapshot(
        val prompt: String,
        val templatePattern: String,
        val startPkg: String
    )

    private fun canonicalizeForStorage(
        toolName: String,
        args: JSONObject,
        semantic: SemanticLocator?,
        template: McpTemplateMatcher.TemplateMatch?
    ): Pair<String, String> {
        val cleanArgs = JSONObject(args.toString()).apply {
            remove("screen_version")
            remove("observe")
            remove("_semanticResId")
            remove("_semanticKind")
            remove("_semanticZone")
            remove("_semanticCx")
            remove("_semanticCy")
        }
        if ((toolName == "tap_id" || toolName == "tap") && semantic != null && semantic.label.isNotBlank() &&
            !semantic.label.startsWith("[REDACTED]", ignoreCase = true)
        ) {
            return "tap_by_text" to JSONObject()
                .put("text", semantic.label)
                .put("exact", false)
                .toString()
        }
        if (toolName == "tap_id" && (semantic == null || semantic.label.isBlank())) {
            // Do not cache brittle ephemeral `e1..eN` IDs without a semantic fallback.
            return "" to ""
        }
        val baseJson = cleanArgs.toString()
        val finalJson = if (template != null) {
            McpTemplateMatcher.parameterizeArgsJson(toolName, baseJson, template.slotValue)
        } else {
            baseJson
        }
        return toolName to finalJson
    }

    fun lookup(context: Context, prompt: String, startPkg: String = ""): CachedActionPlan? =
        lookupMatch(context, prompt, startPkg)?.plan

    fun lookupMatch(context: Context, prompt: String, startPkg: String = ""): LookupResult? {
        val exactKey = McpActionCachePolicy.cacheKey(prompt, startPkg)
        val promptOnlyKey = McpActionCachePolicy.cacheKey(prompt, "")
        val extracted = McpTemplateMatcher.extract(prompt)
        val plans = loadPlans(context)

        val candidates = plans.filter { plan ->
            val openedPkg = plan.steps.firstOrNull { it.tool == "open_app" }?.let { s ->
                try { JSONObject(s.argsJson).optString("package_name", "") } catch (_: Exception) { "" }
            }.orEmpty()
            val targetPkg = openedPkg.ifBlank { plan.startPkg }
            val curVer = if (targetPkg.isNotBlank()) readAppVersionCode(context, targetPkg) else 0L
            !McpActionCachePolicy.shouldExpire(plan, curVer)
        }

        // 1. Exact prompt + start package match
        candidates.firstOrNull { it.key == exactKey }?.let { return LookupResult(it) }
        // 2. Exact normalized prompt match
        candidates.firstOrNull {
            it.key == promptOnlyKey || McpActionCachePolicy.normalizePrompt(it.prompt) == promptOnlyKey
        }?.let { return LookupResult(it) }
        // 3. Parameterized `{query}` template match (only when new slot value passes safety guard!)
        if (extracted != null && McpActionCachePolicy.isSafeSlotValue(extracted.slotValue)) {
            candidates.firstOrNull {
                it.templatePattern.isNotBlank() && it.templatePattern == extracted.pattern
            }?.let {
                return LookupResult(it, slotValue = extracted.slotValue, matchedViaTemplate = true)
            }
        }
        return null
    }

    fun savePlan(
        context: Context,
        prompt: String,
        startPkg: String,
        steps: List<CachedToolStep>,
        touchedPackages: Collection<String> = emptyList(),
        templatePattern: String = "",
        appVersionCode: Long = 0L
    ): Boolean {
        if (!McpActionCachePolicy.isCacheable(prompt, steps, touchedPackages)) return false
        val key = McpActionCachePolicy.cacheKey(prompt, startPkg)
        val existing = loadPlans(context).toMutableList()
        val prevIdx = existing.indexOfFirst { it.key == key }
        val prev = if (prevIdx >= 0) existing.removeAt(prevIdx) else null
        existing.add(
            0,
            CachedActionPlan(
                key = key,
                prompt = prompt.trim(),
                startPkg = startPkg.trim(),
                steps = steps,
                templatePattern = templatePattern.ifBlank { prev?.templatePattern.orEmpty() },
                appVersionCode = if (appVersionCode > 0L) appVersionCode else (prev?.appVersionCode ?: 0L),
                hitCount = (prev?.hitCount ?: 0) + 1,
                successCount = (prev?.successCount ?: 0) + 1,
                failCount = prev?.failCount ?: 0,
                consecutiveFailures = 0,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        while (existing.size > McpActionCachePolicy.MAX_PLANS) {
            existing.removeAt(existing.lastIndex)
        }
        persistPlans(context, existing)
        return true
    }

    fun markSuccess(context: Context, key: String) {
        updatePlanStats(context, key, succeeded = true)
    }

    fun markFailure(context: Context, key: String) {
        updatePlanStats(context, key, succeeded = false)
    }

    private fun updatePlanStats(context: Context, key: String, succeeded: Boolean) {
        val plans = loadPlans(context).toMutableList()
        val idx = plans.indexOfFirst { it.key == key }
        if (idx < 0) return
        val p = plans[idx]
        val updated = if (succeeded) {
            p.copy(
                hitCount = p.hitCount + 1,
                successCount = p.successCount + 1,
                consecutiveFailures = 0,
                updatedAtMs = System.currentTimeMillis()
            )
        } else {
            p.copy(
                failCount = p.failCount + 1,
                consecutiveFailures = p.consecutiveFailures + 1,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        if (McpActionCachePolicy.shouldExpire(updated)) {
            plans.removeAt(idx)
        } else {
            plans[idx] = updated
        }
        persistPlans(context, plans)
    }

    fun replayCached(
        context: Context,
        plan: CachedActionPlan,
        slotValue: String = "",
        executor: McpBridgeToolExecutor = McpBridgeToolExecutor(context)
    ): JSONObject {
        if (!replaying.compareAndSet(false, true)) {
            return JSONObject().put("status", "failed").put("error", "Replay already running")
        }
        return try {
            val stepsArr = JSONArray()
            for (s in plan.steps) {
                val baseArgs = try { JSONObject(s.argsJson) } catch (_: Exception) { JSONObject() }
                val stepArgs = McpTemplateMatcher.hydrateArgs(baseArgs, slotValue)
                // If step has a semantic locator and is a tap without explicit text, attach semantic hints.
                val effectiveTool = if (s.tool == "tap" && s.semantic != null && s.semantic.label.isNotBlank()) {
                    stepArgs.put("text", s.semantic.label)
                    "tap_by_text"
                } else {
                    s.tool
                }
                s.semantic?.let { sem ->
                    stepArgs.put("_semanticResId", sem.resId)
                    stepArgs.put("_semanticKind", sem.kind)
                    stepArgs.put("_semanticZone", sem.zone)
                    stepArgs.put("_semanticCx", sem.cx)
                    stepArgs.put("_semanticCy", sem.cy)
                    if (sem.iconDHash.isNotBlank()) stepArgs.put("_semanticIconDHash", sem.iconDHash)
                }
                stepArgs.put("_cacheReplay", true)
                stepsArr.put(JSONObject().put("tool", effectiveTool).put("args", stepArgs))
            }
            val startMs = System.currentTimeMillis()
            SharedPointerHud.showStatusPill(context, "⚡ Cache • ${plan.steps.size} steps", showStop = true)
            val res = executor.execute(
                "batch_actions",
                JSONObject()
                    .put("steps", stepsArr)
                    .put("stop_on_error", true)
                    .put("observe_after", true)
            )
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val ok = res.optString("status") == "success"
            if (ok) {
                markSuccess(context, plan.key)
                SharedPointerHud.showStatusPill(
                    context,
                    PointerSpringPhysics.formatHudPill(elapsedMs, "Cache", "${plan.steps.size} steps"),
                    showStop = false
                )
            } else {
                markFailure(context, plan.key)
            }
            res.put("cacheHit", true).put("cacheKey", plan.key).put("elapsedMs", elapsedMs)
        } finally {
            replaying.set(false)
        }
    }

    fun count(context: Context): Int = loadPlans(context).size

    /** Expose non-expired cached plans as reusable MCP skills. */
    fun listSkills(context: Context, maxItems: Int = SkillMatchPolicy.MAX_SKILLS_RETURNED): List<CachedActionPlan> {
        return loadPlans(context).filter { plan ->
            val openedPkg = plan.steps.firstOrNull { it.tool == "open_app" }?.let { s ->
                try { JSONObject(s.argsJson).optString("package_name", "") } catch (_: Exception) { "" }
            }.orEmpty()
            val targetPkg = openedPkg.ifBlank { plan.startPkg }
            val curVer = if (targetPkg.isNotBlank()) readAppVersionCode(context, targetPkg) else 0L
            !McpActionCachePolicy.shouldExpire(plan, curVer)
        }.take(maxItems.coerceIn(1, 50))
    }

    /** Find a skill by exact key first, then by normalized prompt or `{query}` template match. */
    fun findSkill(context: Context, keyOrPrompt: String, startPkg: String = ""): LookupResult? {
        val needle = keyOrPrompt.trim()
        if (needle.isEmpty()) return null
        val active = listSkills(context, 50)
        active.firstOrNull { it.key == needle }?.let { return LookupResult(it) }
        return lookupMatch(context, needle, startPkg)
    }

    fun clear(context: Context) {
        synchronized(lock) {
            activePrompt = ""
            activeTemplate = null
            activeStartPkg = ""
            activeSteps.clear()
            activePkgs.clear()
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_PLANS).apply()
    }

    private fun readAppVersionCode(context: Context, pkg: String): Long {
        if (pkg.isBlank()) return 0L
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(pkg, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
    }

    private fun loadPlans(context: Context): List<CachedActionPlan> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PLANS, "[]") ?: "[]"
        val out = ArrayList<CachedActionPlan>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val stepsArr = obj.optJSONArray("steps") ?: continue
                val steps = ArrayList<CachedToolStep>()
                for (j in 0 until stepsArr.length()) {
                    val so = stepsArr.optJSONObject(j) ?: continue
                    val tool = so.optString("tool", "")
                    if (tool.isNotBlank()) {
                        val semObj = so.optJSONObject("semantic")
                        val sem = semObj?.let {
                            SemanticLocator(
                                label = it.optString("label", ""),
                                resId = it.optString("resId", ""),
                                kind = it.optString("kind", ""),
                                zone = it.optString("zone", ""),
                                cx = it.optInt("cx", -1),
                                cy = it.optInt("cy", -1),
                                iconDHash = it.optString("iconDHash", "")
                            )
                        }
                        steps.add(
                            CachedToolStep(
                                tool = tool,
                                argsJson = so.optString("argsJson", "{}"),
                                semantic = sem,
                                screenFingerprint = so.optString("screenFp", ""),
                                afterFingerprint = so.optString("afterFp", "")
                            )
                        )
                    }
                }
                if (steps.isNotEmpty()) {
                    out.add(
                        CachedActionPlan(
                            key = obj.optString("key", ""),
                            prompt = obj.optString("prompt", ""),
                            startPkg = obj.optString("startPkg", ""),
                            steps = steps,
                            templatePattern = obj.optString("templatePattern", ""),
                            appVersionCode = obj.optLong("appVersionCode", 0L),
                            hitCount = obj.optInt("hitCount", 1),
                            successCount = obj.optInt("successCount", 1),
                            failCount = obj.optInt("failCount", 0),
                            consecutiveFailures = obj.optInt("consecutiveFailures", 0),
                            updatedAtMs = obj.optLong("updatedAtMs", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun persistPlans(context: Context, plans: List<CachedActionPlan>) {
        val arr = JSONArray()
        for (p in plans) {
            val stepsArr = JSONArray()
            for (s in p.steps) {
                val so = JSONObject()
                    .put("tool", s.tool)
                    .put("argsJson", s.argsJson)
                    .put("screenFp", s.screenFingerprint)
                    .put("afterFp", s.afterFingerprint)
                s.semantic?.let { sem ->
                    so.put(
                        "semantic",
                        JSONObject()
                            .put("label", sem.label)
                            .put("resId", sem.resId)
                            .put("kind", sem.kind)
                            .put("zone", sem.zone)
                            .put("cx", sem.cx)
                            .put("cy", sem.cy)
                            .put("iconDHash", sem.iconDHash)
                    )
                }
                stepsArr.put(so)
            }
            arr.put(
                JSONObject()
                    .put("key", p.key)
                    .put("prompt", p.prompt)
                    .put("startPkg", p.startPkg)
                    .put("templatePattern", p.templatePattern)
                    .put("appVersionCode", p.appVersionCode)
                    .put("hitCount", p.hitCount)
                    .put("successCount", p.successCount)
                    .put("failCount", p.failCount)
                    .put("consecutiveFailures", p.consecutiveFailures)
                    .put("updatedAtMs", p.updatedAtMs)
                    .put("steps", stepsArr)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PLANS, arr.toString()).apply()
    }
}
