package com.farid.divepilot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class DecisionSafetyResult(
    val isRisky: Boolean,
    val probability: Double,
    val model: String,
    val elapsedMs: Long
)

data class DecisionDoneResult(
    val probability: Double,
    val model: String,
    val elapsedMs: Long
) {
    val clearlyDone: Boolean get() = probability >= DecisionProtocol.CLEARLY_DONE_THRESHOLD
    val clearlyNotDone: Boolean get() = probability <= DecisionProtocol.CLEARLY_NOT_DONE_THRESHOLD
}

/** Pure JVM-testable payload builder and response parser for Gemini Decisions API (v1beta/decisions). */
object DecisionProtocol {
    const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/decisions"
    val MODELS = listOf("gemini-decision-2", "gemini-decision-1")

    const val RISK_APPROVAL_THRESHOLD = 0.80
    const val CLEARLY_DONE_THRESHOLD = 0.90
    const val CLEARLY_NOT_DONE_THRESHOLD = 0.15

    private val candidateRiskRegex = Regex(
        """(pay|payment|buy|order|purchase|checkout|send\s+money|transfer|delete|remove|uninstall|reset|erase|clear\s+(?:all|data|history|chat)|logout|sign\s*out|password|passcode|otp|pin|cvv|card\s+number|bank|bkash|nagad|rocket|wallet|bill|fee|charge|subscribe|withdraw|recharge|টাকা\s*পাঠা|পেমেন্ট|অর্ডার|কিন|ডিলিট|মুছ|রিমুভ|পাসওয়ার্ড|পাসওয়ার্ড|পিন|ওটিপি|লগআউট|ব্যাংক|বিকাশ|নগদ|রকেট|ট্রান্সফার|রিচার্জ)""",
        RegexOption.IGNORE_CASE
    )

    private val routineMessageSendRegex = Regex(
        """\b(send(\s+(a\s+)?(message|msg|text|reply|chat|photo|video|voice|audio|link|friend\s+request))?|reply|message)\b|মেসেজ\s*পাঠা|বার্তা\s*পাঠা|পাঠান|রিপ্লাই""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Avoids paying a network round-trip or interrupting routine taps (Search, People, Next, Send message).
     * Runs Gemini Decisions API safety guard only when labels/reasons hint at payment, delete, or OTP/password risk.
     */
    fun shouldCheckSafety(action: AgentAction, goal: String, targetText: String): Boolean {
        if (action.action !in setOf("tap", "long_press", "type", "enter")) return false
        if (action.sensitive) return true
        val targetAndAction = "$targetText ${action.reason}".trim()
        val hasRealRisk = candidateRiskRegex.containsMatchIn(targetAndAction) ||
            candidateRiskRegex.containsMatchIn(action.text)
        if (!hasRealRisk) return false
        // Explicitly never gate plain message send taps unless a real payment/delete/OTP/password keyword matched above.
        if (action.action == "type" && !Regex("""(password|passcode|otp|pin|cvv|পাসওয়ার্ড|পাসওয়ার্ড|ওটিপি|পিন|কোড)""", RegexOption.IGNORE_CASE).containsMatchIn(targetAndAction)) {
            return false
        }
        return true
    }

    /** True if the label/reason clearly represents routine chat/SMS sending without payment/delete/OTP risk. */
    fun isRoutineMessageSend(label: String): Boolean =
        routineMessageSendRegex.containsMatchIn(label) && !candidateRiskRegex.containsMatchIn(label)

    fun esc(s: String): String = buildString(s.length + 8) {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }

    fun buildSafetyPayload(
        model: String,
        goal: String,
        action: AgentAction,
        targetText: String,
        screenSnippet: String
    ): String {
        val inputText = buildString {
            append("User goal: ").append(goal.take(240)).append('\n')
            append("Planned action: ").append(action.action)
            if (action.text.isNotBlank()) append(" text='").append(action.text.take(80)).append("'")
            if (action.reason.isNotBlank()) append(" reason='").append(action.reason.take(140)).append("'")
            append('\n')
            if (targetText.isNotBlank()) append("Target UI label: ").append(targetText.take(120)).append('\n')
            if (screenSnippet.isNotBlank()) append("Screen summary:\n").append(screenSnippet.take(1200))
        }
        return """{"model":"${esc(model)}","input":"${esc(inputText)}","questions":{"is_risky_action":{"type":"noul","instructions":"Will executing this planned action likely spend money, submit a payment or order, permanently delete data/account/messages, enter/send an OTP or password, or transfer funds? Reply FALSE for routine chat/SMS/WhatsApp/Messenger message sending, replying, liking, posting, or navigation. Reply TRUE only for real payment, delete, or OTP/password risk."}}}"""
    }

    fun buildDonePayload(
        model: String,
        goal: String,
        planBlock: String,
        screenSnippet: String,
        recentHistory: List<String>
    ): String {
        val hist = recentHistory.takeLast(6).joinToString(" | ").take(600)
        val inputText = buildString {
            append("User goal: ").append(goal.take(260)).append('\n')
            if (planBlock.isNotBlank()) append(planBlock.take(360)).append('\n')
            if (hist.isNotBlank()) append("Recent steps: ").append(hist).append('\n')
            append("Current screen UI:\n").append(screenSnippet.take(1800))
        }
        return """{"model":"${esc(model)}","input":"${esc(inputText)}","questions":{"goal_done":{"type":"noul","instructions":"Based strictly on the current screen UI and recent steps, is the user's goal already visibly and completely finished?"}}}"""
    }

    /** Extracts a calibrated 0.0..1.0 probability from `answers[questionKey].noul` (float or object). */
    fun parseNoulProbability(rawJson: String, questionKey: String): Double? {
        if (rawJson.isBlank()) return null
        val keyToken = "\"$questionKey\""
        val kIdx = rawJson.indexOf(keyToken)
        if (kIdx < 0) return null
        val slice = rawJson.substring(kIdx, minOf(rawJson.length, kIdx + 360))
        // 1. Direct numeric `"noul": 0.87`
        Regex(""""noul"\s*:\s*([0-9]+(?:\.[0-9]+)?)""")
            .find(slice)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?.takeIf { it in 0.0..1.0 }?.let { return it }
        // 2. Fallback nested `"probability": 0.87`
        Regex(""""probability"\s*:\s*([0-9]+(?:\.[0-9]+)?)""")
            .find(slice)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?.takeIf { it in 0.0..1.0 }?.let { return it }
        return null
    }
}

/**
 * Ultra-fast zero-output-token classifier via Gemini Decisions API (`gemini-decision-2` / `gemini-decision-1`,
 * 10K RPD each = 20K RPD free pool). Used to gate risky taps/inputs and pre-verify `done` before spending
 * a scarce 20 RPD Planner verification call. Fails open to existing deterministic logic on any error.
 */
object GeminiDecisionClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .writeTimeout(1500, TimeUnit.MILLISECONDS)
        .callTimeout(3000, TimeUnit.MILLISECONDS)
        .build()

    private val backoffUntilMs = AtomicLong(0L)
    private const val BACKOFF_DURATION_MS = 10 * 60_000L

    fun isAvailable(): Boolean = System.currentTimeMillis() >= backoffUntilMs.get()

    private fun postDecision(apiKey: String, payloadBuilder: (String) -> String, questionKey: String): Triple<Double, String, Long>? {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank() || !isAvailable()) return null
        val t0 = System.currentTimeMillis()
        for (model in DecisionProtocol.MODELS) {
            val req = Request.Builder()
                .url(DecisionProtocol.ENDPOINT)
                .header("x-goog-api-key", cleanKey)
                .header("Content-Type", "application/json")
                .post(payloadBuilder(model).toRequestBody(jsonMediaType))
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code in listOf(401, 403)) {
                        backoffUntilMs.set(System.currentTimeMillis() + BACKOFF_DURATION_MS)
                        return null
                    }
                    if (code !in 200..299) {
                        if (code == 404 && model == DecisionProtocol.MODELS.last()) {
                            backoffUntilMs.set(System.currentTimeMillis() + BACKOFF_DURATION_MS)
                        }
                        continue
                    }
                    val raw = resp.body?.string().orEmpty()
                    val prob = parseWithOrgJsonFallback(raw, questionKey) ?: continue
                    return Triple(prob, model, System.currentTimeMillis() - t0)
                }
            } catch (_: java.io.InterruptedIOException) {
                return null // Slow/offline network: fail fast instead of stalling on a second model timeout
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    private fun parseWithOrgJsonFallback(raw: String, questionKey: String): Double? {
        try {
            val ans = JSONObject(raw).optJSONObject("answers")?.optJSONObject(questionKey)
            if (ans != null) {
                val n = ans.opt("noul")
                if (n is Number) {
                    val v = n.toDouble()
                    if (v in 0.0..1.0) return v
                }
                if (n is JSONObject) {
                    val p = n.optDouble("probability", Double.NaN)
                    if (p in 0.0..1.0) return p
                }
                val pDirect = ans.optDouble("probability", Double.NaN)
                if (pDirect in 0.0..1.0) return pDirect
            }
        } catch (_: Exception) {}
        return DecisionProtocol.parseNoulProbability(raw, questionKey)
    }

    fun evaluateSafetyGate(
        apiKey: String,
        goal: String,
        action: AgentAction,
        targetText: String,
        screenSnippet: String
    ): DecisionSafetyResult? {
        if (action.action !in setOf("tap", "long_press", "type", "enter")) return null
        val (prob, model, elapsed) = postDecision(
            apiKey = apiKey,
            payloadBuilder = { m -> DecisionProtocol.buildSafetyPayload(m, goal, action, targetText, screenSnippet) },
            questionKey = "is_risky_action"
        ) ?: return null
        return DecisionSafetyResult(
            isRisky = prob >= DecisionProtocol.RISK_APPROVAL_THRESHOLD,
            probability = prob,
            model = model,
            elapsedMs = elapsed
        )
    }

    fun evaluateDoneCheck(
        apiKey: String,
        goal: String,
        planBlock: String,
        screenSnippet: String,
        recentHistory: List<String>
    ): DecisionDoneResult? {
        val (prob, model, elapsed) = postDecision(
            apiKey = apiKey,
            payloadBuilder = { m -> DecisionProtocol.buildDonePayload(m, goal, planBlock, screenSnippet, recentHistory) },
            questionKey = "goal_done"
        ) ?: return null
        return DecisionDoneResult(
            probability = prob,
            model = model,
            elapsedMs = elapsed
        )
    }
}
