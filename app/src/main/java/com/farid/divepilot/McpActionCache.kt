package com.farid.divepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM-testable policy & data models for caching repeated Muse MCP tool sequences.
 * Strictly blocks caching anything touching banking/payment apps, passwords, OTPs, PINs,
 * or destructive actions.
 */
data class CachedToolStep(
    val tool: String,
    val argsJson: String
)

data class CachedActionPlan(
    val key: String,
    val prompt: String,
    val startPkg: String,
    val steps: List<CachedToolStep>,
    val hitCount: Int = 1,
    val updatedAtMs: Long = System.currentTimeMillis()
)

object McpActionCachePolicy {
    const val MAX_PLANS = 50
    const val MAX_STEPS_PER_PLAN = 12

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

    fun serializeSteps(steps: List<CachedToolStep>): String {
        val arr = JSONArray()
        for (s in steps) {
            arr.put(
                JSONObject()
                    .put("tool", s.tool)
                    .put("args", JSONObject(s.argsJson.ifBlank { "{}" }))
            )
        }
        return arr.toString()
    }
}

/**
 * On-device persistent action cache for repeated Muse MCP workflows.
 * Also tracks an active prompt recording session so successful MCP tool calls
 * are automatically saved for fast local replay next time.
 */
object McpActionCache {
    private const val PREFS = "divepilot_mcp_action_cache"
    private const val KEY_PLANS = "plans_json"

    @Volatile private var activePrompt: String = ""
    @Volatile private var activeStartPkg: String = ""
    private val activeSteps = ArrayList<CachedToolStep>()
    private val activePkgs = LinkedHashSet<String>()
    private val lock = Any()

    fun beginSession(prompt: String, startPkg: String) {
        synchronized(lock) {
            activePrompt = prompt.trim()
            activeStartPkg = startPkg.trim()
            activeSteps.clear()
            activePkgs.clear()
            if (activeStartPkg.isNotBlank()) activePkgs.add(activeStartPkg)
        }
    }

    fun recordStep(
        context: Context,
        toolName: String,
        args: JSONObject,
        currentPkg: String,
        succeeded: Boolean
    ) {
        val toCommit: Triple<String, String, Pair<List<CachedToolStep>, Set<String>>>?
        synchronized(lock) {
            if (activePrompt.isBlank()) return
            if (!succeeded) return
            if (currentPkg.isNotBlank()) activePkgs.add(currentPkg)
            if (toolName !in setOf("ping", "ui_tree", "get_current_app", "screenshot", "batch_actions")) {
                if (activeSteps.size < McpActionCachePolicy.MAX_STEPS_PER_PLAN) {
                    activeSteps.add(CachedToolStep(toolName, args.toString()))
                }
            }
            toCommit = if (activeSteps.isNotEmpty()) {
                Triple(
                    activePrompt,
                    activeStartPkg,
                    activeSteps.toList() to activePkgs.toSet()
                )
            } else {
                null
            }
        }
        toCommit?.let { (prompt, startPkg, data) ->
            savePlan(context, prompt, startPkg, data.first, data.second)
        }
    }

    fun lookup(context: Context, prompt: String, startPkg: String = ""): CachedActionPlan? {
        val exactKey = McpActionCachePolicy.cacheKey(prompt, startPkg)
        val promptOnlyKey = McpActionCachePolicy.cacheKey(prompt, "")
        val plans = loadPlans(context)
        return plans.firstOrNull { it.key == exactKey }
            ?: plans.firstOrNull { it.key == promptOnlyKey }
            ?: plans.firstOrNull { McpActionCachePolicy.normalizePrompt(it.prompt) == promptOnlyKey }
    }

    fun savePlan(
        context: Context,
        prompt: String,
        startPkg: String,
        steps: List<CachedToolStep>,
        touchedPackages: Collection<String> = emptyList()
    ): Boolean {
        if (!McpActionCachePolicy.isCacheable(prompt, steps, touchedPackages)) return false
        val key = McpActionCachePolicy.cacheKey(prompt, startPkg)
        val existing = loadPlans(context).toMutableList()
        val prevIdx = existing.indexOfFirst { it.key == key }
        val prevHits = if (prevIdx >= 0) existing[prevIdx].hitCount else 0
        if (prevIdx >= 0) existing.removeAt(prevIdx)
        existing.add(
            0,
            CachedActionPlan(
                key = key,
                prompt = prompt.trim(),
                startPkg = startPkg.trim(),
                steps = steps,
                hitCount = prevHits + 1,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        while (existing.size > McpActionCachePolicy.MAX_PLANS) {
            existing.removeAt(existing.lastIndex)
        }
        persistPlans(context, existing)
        return true
    }

    fun replayCached(
        context: Context,
        plan: CachedActionPlan,
        executor: McpBridgeToolExecutor = McpBridgeToolExecutor(context)
    ): JSONObject {
        val stepsArr = JSONArray()
        for (s in plan.steps) {
            val stepArgs = try {
                JSONObject(s.argsJson)
            } catch (_: Exception) {
                JSONObject()
            }
            stepsArr.put(
                JSONObject()
                    .put("tool", s.tool)
                    .put("args", stepArgs)
            )
        }
        return executor.execute(
            "batch_actions",
            JSONObject()
                .put("steps", stepsArr)
                .put("stop_on_error", true)
                .put("observe_after", true)
        ).put("cacheHit", true).put("cacheKey", plan.key)
    }

    fun count(context: Context): Int = loadPlans(context).size

    fun clear(context: Context) {
        synchronized(lock) {
            activePrompt = ""
            activeStartPkg = ""
            activeSteps.clear()
            activePkgs.clear()
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_PLANS).apply()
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
                        steps.add(CachedToolStep(tool, so.optString("argsJson", "{}")))
                    }
                }
                if (steps.isNotEmpty()) {
                    out.add(
                        CachedActionPlan(
                            key = obj.optString("key", ""),
                            prompt = obj.optString("prompt", ""),
                            startPkg = obj.optString("startPkg", ""),
                            steps = steps,
                            hitCount = obj.optInt("hitCount", 1),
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
                stepsArr.put(JSONObject().put("tool", s.tool).put("argsJson", s.argsJson))
            }
            arr.put(
                JSONObject()
                    .put("key", p.key)
                    .put("prompt", p.prompt)
                    .put("startPkg", p.startPkg)
                    .put("hitCount", p.hitCount)
                    .put("updatedAtMs", p.updatedAtMs)
                    .put("steps", stepsArr)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PLANS, arr.toString()).apply()
    }
}
