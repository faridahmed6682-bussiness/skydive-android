package com.farid.divepilot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class ModelException(message: String, val httpCode: Int = 0, val retryAfterMs: Long? = null) : Exception(message)

data class ModelLane(val label: String, val baseUrl: String, val model: String, val apiKey: String,
                     val priority: Int = 0, val vision: Boolean = true, val pairingId: String = "")

data class LaneHealth(
    val label: String,
    val model: String,
    val baseUrl: String,
    val latencyMs: Long?,
    val cooldownSec: Long,
    val verified: Boolean = false,
    val quotaNote: String = "",
    val statusNote: String = ""
)

data class QuotaInfo(
    val remainingRequests: Int? = null,
    val remainingTokens: Int? = null,
    val resetAfterMs: Long? = null,
    val retryAfterMs: Long? = null,
    val updatedAtMs: Long = 0L
)

data class OpenRouterKeyInfo(
    val limitUsd: Double? = null,
    val limitRemainingUsd: Double? = null,
    val usageUsd: Double = 0.0,
    val usageDailyUsd: Double = 0.0,
    val isFreeTier: Boolean = true,
    val freeDailyLimit: Int? = null,
    val freeDailyRemaining: Int? = null,
    val updatedAtMs: Long = 0L
) {
    val hasPaidCredits: Boolean
        get() = !isFreeTier && (limitRemainingUsd == null || limitRemainingUsd > 0.005)

    val isPaidCreditExhausted: Boolean
        get() = limitRemainingUsd != null && limitRemainingUsd <= 0.0005

    fun formatCompact(): String {
        limitRemainingUsd?.let { rem ->
            val fmt = java.lang.String.format(java.util.Locale.US, "$%.2f left", rem.coerceAtLeast(0.0))
            return if (freeDailyRemaining != null && rem <= 0.0005) {
                "$fmt · Free ${freeDailyRemaining}/d"
            } else fmt
        }
        if (!isFreeTier) return "Paid"
        if (freeDailyRemaining != null) {
            return if (freeDailyLimit != null) "Free ${freeDailyRemaining}/${freeDailyLimit}/d"
            else "Free ${freeDailyRemaining}/d"
        }
        return "Free tier"
    }
}

/** Pure JVM-testable parser for OpenRouter GET /api/v1/auth/key responses. */
object OpenRouterCreditParser {
    private fun numField(json: String, key: String): Double? {
        val m = Regex(""""$key"\s*:\s*(-?\d+(?:\.\d+)?)""").find(json) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    private fun intField(json: String, key: String): Int? {
        val m = Regex(""""$key"\s*:\s*(\d+)""").find(json) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun boolField(json: String, key: String): Boolean? {
        val m = Regex(""""$key"\s*:\s*(true|false)\b""", RegexOption.IGNORE_CASE).find(json) ?: return null
        return m.groupValues[1].equals("true", ignoreCase = true)
    }

    fun parse(rawJson: String, nowMs: Long = System.currentTimeMillis()): OpenRouterKeyInfo? {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return null
        if (!trimmed.contains("\"data\"") && !trimmed.contains("\"is_free_tier\"") && !trimmed.contains("\"limit_remaining\"")) {
            return null
        }
        val limit = numField(trimmed, "limit")
        val limitRem = numField(trimmed, "limit_remaining")
        val usage = numField(trimmed, "usage") ?: 0.0
        val usageDaily = numField(trimmed, "usage_daily") ?: 0.0
        val isFree = boolField(trimmed, "is_free_tier") ?: (limitRem == null)
        val freeBlockIdx = trimmed.indexOf("\"free_model_daily_requests\"")
        var freeLimit: Int? = null
        var freeRem: Int? = null
        if (freeBlockIdx >= 0) {
            val end = (freeBlockIdx + 160).coerceAtMost(trimmed.length)
            val slice = trimmed.substring(freeBlockIdx, end)
            freeLimit = intField(slice, "limit")
            freeRem = intField(slice, "remaining")
        }
        return OpenRouterKeyInfo(
            limitUsd = limit,
            limitRemainingUsd = limitRem,
            usageUsd = usage,
            usageDailyUsd = usageDaily,
            isFreeTier = isFree,
            freeDailyLimit = freeLimit,
            freeDailyRemaining = freeRem,
            updatedAtMs = nowMs
        )
    }
}

enum class RateLimitKind {
    AUTH_KEY,
    MODEL_MISSING,
    CREDIT_EMPTY,
    DAILY_QUOTA,
    BURST_RATE_LIMIT,
    PAYLOAD_TOO_LARGE,
    SERVER_ERROR,
    BAD_REQUEST,
    NETWORK
}

/** Classifies HTTP error codes and JSON bodies to avoid mis-banning healthy keys on 413/429 bursts. */
object RateLimitClassifier {
    private val dailyQuotaRe = Regex(
        """(?i)(per\s*day|perday|tokens per day|requests per day|\btpd\b|\brpd\b|daily[_ ]limit|free-models-per-day|generativelanguage\.googleapis\.com/generate_content_free_tier_requests)"""
    )
    private val creditEmptyRe = Regex(
        """(?i)(insufficient credits|credit balance|more credits|payment required|afford|top up)"""
    )
    private val payloadLargeRe = Regex(
        """(?i)(payload too large|request too large|context_length_exceeded|maximum context length|tokens? exceed|input too long|request entity too large)"""
    )

    fun classify(httpCode: Int, bodyText: String = ""): RateLimitKind {
        val body = bodyText.take(800)
        return when {
            httpCode == 401 || httpCode == 403 -> RateLimitKind.AUTH_KEY
            httpCode == 402 || creditEmptyRe.containsMatchIn(body) -> RateLimitKind.CREDIT_EMPTY
            httpCode == 404 -> RateLimitKind.MODEL_MISSING
            httpCode == 413 || payloadLargeRe.containsMatchIn(body) -> RateLimitKind.PAYLOAD_TOO_LARGE
            httpCode == 429 -> if (dailyQuotaRe.containsMatchIn(body)) RateLimitKind.DAILY_QUOTA else RateLimitKind.BURST_RATE_LIMIT
            httpCode in 500..599 -> RateLimitKind.SERVER_ERROR
            httpCode == 400 -> RateLimitKind.BAD_REQUEST
            httpCode == 0 -> RateLimitKind.NETWORK
            else -> RateLimitKind.SERVER_ERROR
        }
    }

    fun statusBadgeBn(kind: RateLimitKind): String = when (kind) {
        RateLimitKind.CREDIT_EMPTY -> "402 Credit Empty"
        RateLimitKind.DAILY_QUOTA -> "Daily Limit"
        RateLimitKind.BURST_RATE_LIMIT -> "Rate Limit"
        RateLimitKind.PAYLOAD_TOO_LARGE -> "Payload Too Large"
        RateLimitKind.AUTH_KEY -> "Key Invalid"
        RateLimitKind.MODEL_MISSING -> "404 Missing"
        RateLimitKind.SERVER_ERROR -> "Server Busy"
        RateLimitKind.BAD_REQUEST -> "400 Error"
        RateLimitKind.NETWORK -> "Network Error"
    }
}

/** Prevents wasting 500ms+ HTTP calls against low-TPM or nearly empty lanes when payload won't fit. */
object PreRequestBudgetGuard {
    fun estimateInputTokens(
        goal: String,
        history: List<String>,
        screenText: String,
        hasImage: Boolean
    ): Int {
        val chars = goal.length + history.sumOf { it.length } + screenText.length + 520
        val textTok = (chars / 3.5).toInt()
        val imgTok = if (hasImage) 280 else 0
        return textTok + imgTok
    }

    fun shouldDefer(
        model: String,
        baseUrl: String,
        quota: QuotaInfo?,
        estInputTokens: Int,
        hasImage: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (TierLaneSelector.isLowTpmModel(model, baseUrl)) {
            if (hasImage && estInputTokens > 7_500) return true
            if (estInputTokens > 12_000) return true
        }
        if (quota != null && (nowMs - quota.updatedAtMs) <= 60_000L) {
            val remTok = quota.remainingTokens
            if (remTok != null && remTok > 0 && remTok < (estInputTokens + 120)) {
                return true
            }
        }
        return false
    }
}

data class KeyScanSummary(
    val total: Int,
    val active: Int,
    val invalid: Int,
    val rateLimited: Int,
    val skipped: Int
)

/** Parses real OpenAI-compatible rate-limit headers (Groq, OpenRouter, Gemini 429 Retry-After). */
object RateLimitParser {
    private val goDurationRe = Regex("""(?:(\d+(?:\.\d+)?)h)?(?:(\d+(?:\.\d+)?)m(?!s))?(?:(\d+(?:\.\d+)?)s)?(?:(\d+(?:\.\d+)?)ms)?""")

    fun parseDurationMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        s.toDoubleOrNull()?.let { sec ->
            return if (sec >= 0.0) (sec * 1000.0).toLong() else null
        }
        val m = goDurationRe.matchEntire(s) ?: return null
        val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val min = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val sec = m.groupValues[3].toDoubleOrNull() ?: 0.0
        val ms = m.groupValues[4].toDoubleOrNull() ?: 0.0
        val total = (h * 3_600_000.0 + min * 60_000.0 + sec * 1000.0 + ms).toLong()
        return total.takeIf { it > 0L }
    }

    fun parse(
        remainingRequests: String?,
        remainingTokens: String?,
        resetRequests: String?,
        resetTokens: String?,
        retryAfter: String?,
        nowMs: Long = System.currentTimeMillis()
    ): QuotaInfo? {
        val remReq = remainingRequests?.trim()?.toIntOrNull()
        val remTok = remainingTokens?.trim()?.toIntOrNull()
        val resetReqMs = parseDurationMs(resetRequests)
        val resetTokMs = parseDurationMs(resetTokens)
        val retryMs = parseDurationMs(retryAfter)
        if (remReq == null && remTok == null && resetReqMs == null && resetTokMs == null && retryMs == null) {
            return null
        }
        val resetMs = maxOf(resetReqMs ?: 0L, resetTokMs ?: 0L).takeIf { it > 0L }
        return QuotaInfo(remReq, remTok, resetMs, retryMs, nowMs)
    }

    fun formatCompact(q: QuotaInfo?): String {
        if (q == null) return ""
        val parts = ArrayList<String>(2)
        q.remainingTokens?.let { tok ->
            parts.add(if (tok >= 1000) "${tok / 1000}k tok" else "$tok tok")
        }
        q.remainingRequests?.let { req -> parts.add("$req req") }
        return parts.joinToString(" · ")
    }
}

object FailoverPolicy {
    const val MAX_ATTEMPTS_PER_STEP = 18
    const val MAX_CONSECUTIVE_PER_PROVIDER = 3
    const val HEDGE_DELAY_MS = 750L

    /**
     * Adapts parallel hedge delay from primary lane's EWMA latency so healthy fast lanes avoid
     * duplicate calls while slower lanes trigger backup faster (380..680ms instead of fixed 750ms).
     */
    fun dynamicHedgeDelayMs(primaryLatencyMs: Double?): Long {
        if (primaryLatencyMs == null || primaryLatencyMs <= 0.0) return 580L
        return kotlin.math.round(primaryLatencyMs * 1.15).toLong().coerceIn(380L, 680L)
    }

    /**
     * Quota & tier-aware hedge gate: never burn 2x paid credits or scarce remaining quota on
     * speculative 2nd requests when the primary lane is already fast or paid/funded.
     */
    fun shouldHedge(
        primaryQuota: QuotaInfo?,
        isPaidOrFunded: Boolean,
        primaryLatencyMs: Double?,
        isRetryOrStuck: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (primaryQuota != null && (nowMs - primaryQuota.updatedAtMs) <= 5 * 60_000L) {
            if (primaryQuota.remainingRequests != null && primaryQuota.remainingRequests in 1..4) return false
            if (primaryQuota.remainingTokens != null && primaryQuota.remainingTokens in 1..1500) return false
        }
        if (isPaidOrFunded && !isRetryOrStuck) {
            // Fast verified paid lanes run single-shot; only hedge if untested or slow (> 1.1s).
            if (primaryLatencyMs == null || primaryLatencyMs <= 1100.0) return false
        }
        return true
    }

    fun effectiveHedgeDelayMs(primaryLatencyMs: Double?, isPaidOrFunded: Boolean): Long =
        if (isPaidOrFunded) maxOf(1250L, dynamicHedgeDelayMs(primaryLatencyMs))
        else dynamicHedgeDelayMs(primaryLatencyMs)

    /** Cooldown after a lane failure; 0 = do not retry other lanes for this error. */
    fun cooldownMs(httpCode: Int): Long = when (httpCode) {
        429 -> 10 * 60_000L
        402 -> 6 * 60 * 60_000L
        401, 403, 404 -> 60 * 60_000L
        in 500..599 -> 2 * 60_000L
        0 -> 60_000L // network / unparseable reply
        else -> 5 * 60_000L
    }

    /** Soft key cooldown after HTTP 429 so we jump to a fresh key before reusing the throttled key on another model. */
    fun softKeyCooldownMs(httpCode: Int): Long = if (httpCode == 429) 45_000L else 0L

    /** Prefer real server Retry-After (clamped 5s..30m) when provided on 429/503. */
    fun effectiveCooldownMs(httpCode: Int, retryAfterMs: Long?): Long =
        if (retryAfterMs != null && retryAfterMs > 0L && (httpCode == 429 || httpCode in 500..599)) {
            retryAfterMs.coerceIn(5_000L, 30 * 60_000L)
        } else cooldownMs(httpCode)

    /** Smart cooldown accounting for 402 credit exhaustion, daily vs burst 429s, and 413 payload size. */
    fun smartCooldownMs(kind: RateLimitKind, retryAfterMs: Long?): Long = when (kind) {
        RateLimitKind.CREDIT_EMPTY -> 6 * 60 * 60_000L
        RateLimitKind.AUTH_KEY, RateLimitKind.MODEL_MISSING -> 60 * 60_000L
        RateLimitKind.DAILY_QUOTA -> retryAfterMs?.coerceIn(15 * 60_000L, 6 * 60 * 60_000L) ?: (45 * 60_000L)
        RateLimitKind.BURST_RATE_LIMIT -> retryAfterMs?.coerceIn(5_000L, 10 * 60_000L) ?: 25_000L
        RateLimitKind.PAYLOAD_TOO_LARGE -> 15_000L // never poison key on small steps
        RateLimitKind.SERVER_ERROR -> retryAfterMs?.coerceIn(5_000L, 5 * 60_000L) ?: 90_000L
        RateLimitKind.BAD_REQUEST -> 60_000L
        RateLimitKind.NETWORK -> 45_000L
    }

    /** 0 = verified working by Test/live call, 1 = untested (fallback behind verified keys). */
    fun verifiedRank(isVerified: Boolean): Int = if (isVerified) 0 else 1

    /** 0 = healthy or unknown remaining quota, 1 = low remaining quota (save for fallback). */
    fun quotaRank(q: QuotaInfo?, nowMs: Long = System.currentTimeMillis()): Int {
        if (q == null || (nowMs - q.updatedAtMs) > 10 * 60_000L) return 0
        val lowReq = q.remainingRequests != null && q.remainingRequests <= 1
        val lowTok = q.remainingTokens != null && q.remainingTokens < 600
        return if (lowReq || lowTok) 1 else 0
    }

    /** 0 = OpenRouter paid/funded credit key, 1 = standard/unknown, 2 = OpenRouter exhausted key. */
    fun openRouterCreditRank(info: OpenRouterKeyInfo?): Int {
        if (info == null) return 1
        return when {
            info.hasPaidCredits -> 0
            info.isPaidCreditExhausted && (info.freeDailyRemaining == null || info.freeDailyRemaining <= 0) -> 2
            else -> 1
        }
    }

    fun isKeyAuthError(httpCode: Int): Boolean = httpCode == 401 || httpCode == 403
    fun isModelMissingError(httpCode: Int): Boolean = httpCode == 404
    fun isRateLimitError(httpCode: Int): Boolean = httpCode == 429
    fun isCreditExhaustedError(httpCode: Int, bodyText: String = ""): Boolean =
        RateLimitClassifier.classify(httpCode, bodyText) == RateLimitKind.CREDIT_EMPTY
    fun isPayloadTooLargeError(httpCode: Int, bodyText: String = ""): Boolean =
        RateLimitClassifier.classify(httpCode, bodyText) == RateLimitKind.PAYLOAD_TOO_LARGE

    fun shouldFailover(httpCode: Int): Boolean = true // 400 is often provider/model-specific

    /** Stable provider ID used for circuit-breaking across providers (Gemini -> Groq -> OpenRouter -> ...). */
    fun providerKeyOf(baseUrl: String): String {
        val low = baseUrl.lowercase()
        return when {
            "generativelanguage.googleapis.com" in low -> "gemini"
            "api.groq.com" in low -> "groq"
            "openrouter.ai" in low -> "openrouter"
            "sambanova.ai" in low -> "sambanova"
            "integrate.api.nvidia.com" in low -> "nvidia"
            "api.z.ai" in low -> "zai"
            else -> low.removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore(':')
        }
    }

    /**
     * Pick 1 representative lane per unique (provider, apiKey) interleaved across providers,
     * so "Test all" tests every Gemini, Groq, and OpenRouter key instead of starving later providers.
     */
    fun selectTestSample(lanes: List<ModelLane>, maxKeys: Int = 80): List<ModelLane> {
        val seenKeys = HashSet<String>()
        val byProvider = LinkedHashMap<String, MutableList<ModelLane>>()
        for (lane in lanes) {
            val provider = providerKeyOf(lane.baseUrl)
            // Keyless/server lanes have no key: sample each model once so
            // every provider name (Kilo, Server FreeAI, ...) is tested/shown.
            val uniq = if (lane.apiKey.isBlank()) "$provider|${lane.model}"
                       else "$provider|${lane.apiKey}"
            if (seenKeys.add(uniq)) {
                byProvider.getOrPut(provider) { ArrayList() }.add(lane)
            }
        }
        val out = ArrayList<ModelLane>()
        val queues = byProvider.values.toList()
        var round = 0
        while (out.size < maxKeys) {
            var addedAny = false
            for (q in queues) {
                if (round < q.size) {
                    out.add(q[round])
                    addedAny = true
                    if (out.size >= maxKeys) break
                }
            }
            if (!addedAny) break
            round++
        }
        return out
    }

    /** Prevent double "/chat/completions/chat/completions" when users paste the full endpoint. */
    fun chatCompletionsUrl(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return if (clean.endsWith("/chat/completions", ignoreCase = true)) clean
        else if (clean.contains("text.pollinations.ai", ignoreCase = true) &&
            clean.endsWith("/openai", ignoreCase = true)) clean
        else "$clean/chat/completions"
    }

    /** Zero-token auth/models URL for fast startup API key health probing without spending RPD quota. */
    fun keyProbeUrl(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/models")
            .trimEnd('/')
        return when {
            clean.contains("openrouter.ai", ignoreCase = true) -> "https://openrouter.ai/api/v1/auth/key"
            clean.endsWith("/openai", ignoreCase = true) -> "$clean/models"
            else -> "$clean/models"
        }
    }

    /** Auth headers for direct provider keys and Website Builder server pairing. */
    fun requestHeaders(apiKey: String, pairingId: String): List<Pair<String, String>> = buildList {
        if (apiKey.isNotBlank()) add("Authorization" to "Bearer $apiKey")
        if (pairingId.isNotBlank()) add("x-nexus-pairing" to pairingId)
    }

    /**
     * Cooldown/round-robin scope per credential.
     * Server proxy lanes share an empty apiKey, so scope them per upstream model
     * (free:<laneId>) to keep one failing upstream from cooling down all 9 lanes.
     */
    fun keyScope(baseUrl: String, model: String, keyFp: String, pairingFp: String, hasPairing: Boolean): String {
        val provider = providerKeyOf(baseUrl)
        return if (hasPairing) "$provider|$model|$pairingFp" else "$provider|$keyFp"
    }
}

object ModelClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val fastHttpClient = httpClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val testHttpClient = httpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    private val probeHttpClient = httpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val activeCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    private val cooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val keyCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val keySoftCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val modelCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val keyLastUsedSeq = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val roundRobinSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val laneLatencyMs = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val verifiedLanes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val verifiedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val keyQuotaMap = java.util.concurrent.ConcurrentHashMap<String, QuotaInfo>()
    private val openRouterKeyInfoMap = java.util.concurrent.ConcurrentHashMap<String, OpenRouterKeyInfo>()
    private val paidCreditEmptyKeys = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val laneStatusNotes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val keyScanInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val prewarmedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastKeyScanMs = 0L

    /** Non-blocking concurrent DNS/TCP/TLS warm-up so step 1 skips cold handshake latency (~250-600ms). */
    fun prewarmEndpoints(baseUrls: Collection<String>) {
        val origins = SkydiveLatencyPolicy.prewarmOrigins(baseUrls, maxOrigins = 4)
        if (origins.isEmpty()) return
        val now = System.currentTimeMillis()
        val due = origins.filter { origin ->
            val prev = prewarmedAtMs[origin] ?: 0L
            now - prev > 60_000L
        }
        if (due.isEmpty()) return
        due.forEach { prewarmedAtMs[it] = now }
        for (origin in due) {
            Thread({
                try {
                    val req = Request.Builder().url(origin).head().build()
                    probeHttpClient.newCall(req).execute().use { it.body?.close() }
                } catch (_: Exception) {
                    // Best-effort warm-up only; never blocks or fails agent tasks.
                }
            }, "DivePilot-Prewarm-$origin").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** True when this OpenRouter key has verified paid tier / positive USD balance and hasn't returned 402. */
    fun isOpenRouterPaidCapable(apiKey: String): Boolean {
        if (apiKey.isBlank()) return false
        val fp = keyFingerprint(apiKey)
        val kid = "openrouter|$fp"
        val emptyUntil = paidCreditEmptyKeys[kid] ?: 0L
        if (emptyUntil > System.currentTimeMillis()) return false
        val info = openRouterKeyInfoMap[kid] ?: return false
        return info.hasPaidCredits
    }

    fun openRouterCreditBadge(apiKey: String): String {
        if (apiKey.isBlank()) return ""
        val kid = "openrouter|${keyFingerprint(apiKey)}"
        val emptyUntil = paidCreditEmptyKeys[kid] ?: 0L
        if (emptyUntil > System.currentTimeMillis()) return "402 Credit Empty"
        return openRouterKeyInfoMap[kid]?.formatCompact().orEmpty()
    }

    fun resetCooldowns() {
        cooldownUntil.clear()
        keyCooldownUntil.clear()
        keySoftCooldownUntil.clear()
        modelCooldownUntil.clear()
        verifiedLanes.clear()
        verifiedKeys.clear()
        keyQuotaMap.clear()
        openRouterKeyInfoMap.clear()
        paidCreditEmptyKeys.clear()
        laneStatusNotes.clear()
        lastKeyScanMs = 0L
    }

    private fun recordLatency(id: String, ms: Long) {
        val sample = ms.coerceAtLeast(1L).toDouble()
        laneLatencyMs.compute(id) { _, prev ->
            if (prev == null) sample else prev * 0.6 + sample * 0.4
        }
    }

    private fun laneScore(id: String): Double = laneLatencyMs[id] ?: 1200.0

    private fun recordQuota(lane: ModelLane, headers: okhttp3.Headers): QuotaInfo? {
        val parsed = RateLimitParser.parse(
            remainingRequests = headers["x-ratelimit-remaining-requests"] ?: headers["x-ratelimit-remaining"],
            remainingTokens = headers["x-ratelimit-remaining-tokens"],
            resetRequests = headers["x-ratelimit-reset-requests"] ?: headers["x-ratelimit-reset"],
            resetTokens = headers["x-ratelimit-reset-tokens"],
            retryAfter = headers["retry-after"]
        ) ?: return null
        val kid = keyId(lane)
        if (parsed.remainingRequests != null || parsed.remainingTokens != null || parsed.resetAfterMs != null) {
            keyQuotaMap[kid] = parsed
            val exhausted = (parsed.remainingRequests != null && parsed.remainingRequests <= 0) ||
                (parsed.remainingTokens != null && parsed.remainingTokens < 250)
            if (exhausted) {
                val waitMs = (parsed.resetAfterMs ?: parsed.retryAfterMs ?: 60_000L).coerceIn(5_000L, 30 * 60_000L)
                keySoftCooldownUntil[kid] = System.currentTimeMillis() + waitMs
            }
        }
        return parsed
    }

    private fun isPaidOrFundedLane(lane: ModelLane): Boolean {
        val provider = FailoverPolicy.providerKeyOf(lane.baseUrl)
        if (provider == "openrouter" && !lane.model.endsWith(":free", ignoreCase = true) && lane.model != "openrouter/free") {
            return true
        }
        val kid = keyId(lane)
        return openRouterKeyInfoMap[kid]?.hasPaidCredits == true &&
            !lane.model.endsWith(":free", ignoreCase = true) &&
            lane.model != "openrouter/free"
    }

    private fun effectiveCooldownUntil(lane: ModelLane): Long {
        val lid = laneId(lane)
        val kid = keyId(lane)
        val mid = modelId(lane)
        var maxCool = maxOf(
            cooldownUntil[lid] ?: 0L,
            keyCooldownUntil[kid] ?: 0L,
            modelCooldownUntil[mid] ?: 0L
        )
        if (FailoverPolicy.providerKeyOf(lane.baseUrl) == "openrouter" &&
            !lane.model.endsWith(":free", ignoreCase = true) &&
            lane.model != "openrouter/free"
        ) {
            maxCool = maxOf(maxCool, paidCreditEmptyKeys[kid] ?: 0L)
        }
        return maxCool
    }

    fun laneSnapshot(lanes: List<ModelLane>): List<LaneHealth> {
        val now = System.currentTimeMillis()
        return lanes.map { lane ->
            val id = laneId(lane)
            val kid = keyId(lane)
            val measured = laneLatencyMs[id]?.toLong()
            val coolRem = (effectiveCooldownUntil(lane) - now).coerceAtLeast(0L) / 1000L
            val q = keyQuotaMap[kid]?.takeIf { now - it.updatedAtMs <= 10 * 60_000L }
            val orInfo = openRouterKeyInfoMap[kid]
            val qNote = buildList {
                orInfo?.formatCompact()?.takeIf { it.isNotBlank() }?.let { add(it) }
                RateLimitParser.formatCompact(q).takeIf { it.isNotBlank() }?.let { add(it) }
            }.joinToString(" · ")
            val sNote = if (coolRem > 0L) laneStatusNotes[id].orEmpty() else ""
            LaneHealth(
                label = lane.label,
                model = lane.model,
                baseUrl = lane.baseUrl,
                latencyMs = measured,
                cooldownSec = coolRem,
                verified = (id in verifiedLanes || (lane.apiKey.isNotBlank() && kid in verifiedKeys)) && coolRem == 0L,
                quotaNote = qNote,
                statusNote = sNote
            )
        }.sortedWith(
            compareBy<LaneHealth> { if (it.cooldownSec > 0L) 1 else 0 }
                .thenBy { FailoverPolicy.verifiedRank(it.verified) }
                .thenBy { it.latencyMs ?: Long.MAX_VALUE }
        )
    }

    private fun keyFingerprint(apiKey: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
        return buildString(12) {
            for (i in 0 until 6) append("%02x".format(digest[i]))
        }
    }

    private fun laneId(lane: ModelLane): String {
        val fp = if (lane.pairingId.isNotBlank()) keyFingerprint(lane.pairingId) else keyFingerprint(lane.apiKey)
        return "${lane.baseUrl}|${lane.model}|$fp"
    }

    private fun keyId(lane: ModelLane): String {
        val hasPairing = lane.pairingId.isNotBlank()
        return FailoverPolicy.keyScope(
            baseUrl = lane.baseUrl,
            model = lane.model,
            keyFp = keyFingerprint(lane.apiKey),
            pairingFp = if (hasPairing) keyFingerprint(lane.pairingId) else "",
            hasPairing = hasPairing
        )
    }

    private fun modelId(lane: ModelLane) =
        "${FailoverPolicy.providerKeyOf(lane.baseUrl)}|${lane.model}"

    private fun recordFailure(
        lane: ModelLane,
        httpCode: Int,
        retryAfterMs: Long? = null,
        bodyText: String = ""
    ) {
        val now = System.currentTimeMillis()
        val lid = laneId(lane)
        val kid = keyId(lane)
        val mid = modelId(lane)
        verifiedLanes.remove(lid)
        val kind = RateLimitClassifier.classify(httpCode, bodyText)
        val badge = RateLimitClassifier.statusBadgeBn(kind)
        laneStatusNotes[lid] = badge
        when (kind) {
            RateLimitKind.AUTH_KEY -> {
                verifiedKeys.remove(kid)
                keyCooldownUntil[kid] = now + FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
            }
            RateLimitKind.MODEL_MISSING -> {
                modelCooldownUntil[mid] = now + FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
            }
            RateLimitKind.CREDIT_EMPTY -> {
                val cd = FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
                paidCreditEmptyKeys[kid] = now + cd
                cooldownUntil[lid] = now + cd
            }
            RateLimitKind.PAYLOAD_TOO_LARGE -> {
                // Context/TPM size error for this large prompt only; NEVER poison the key for smaller steps.
                cooldownUntil[lid] = now + FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
            }
            RateLimitKind.DAILY_QUOTA -> {
                cooldownUntil[lid] = now + FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
                keySoftCooldownUntil[kid] = now + minOf(FailoverPolicy.smartCooldownMs(kind, retryAfterMs), 5 * 60_000L)
            }
            RateLimitKind.BURST_RATE_LIMIT -> {
                val waitMs = FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
                cooldownUntil[lid] = now + waitMs
                keySoftCooldownUntil[kid] = now + waitMs.coerceAtMost(45_000L)
            }
            else -> {
                cooldownUntil[lid] = now + FailoverPolicy.smartCooldownMs(kind, retryAfterMs)
            }
        }
    }

    private fun clearFailureOnSuccess(lane: ModelLane) {
        val lid = laneId(lane)
        val kid = keyId(lane)
        val mid = modelId(lane)
        cooldownUntil.remove(lid)
        keyCooldownUntil.remove(kid)
        keySoftCooldownUntil.remove(kid)
        modelCooldownUntil.remove(mid)
        laneStatusNotes.remove(lid)
        if (isPaidOrFundedLane(lane)) paidCreditEmptyKeys.remove(kid)
        verifiedLanes.add(lid)
        if (lane.apiKey.isNotBlank()) verifiedKeys.add(kid)
    }

    /**
     * Zero-token startup scanner: probes unique keyed API credentials in parallel using
     * each provider's /models (or OpenRouter /auth/key) endpoint so dead keys are cooled down
     * and active keys are prioritized before the user starts a task.
     */
    fun scanActiveKeysAsync(
        lanes: List<ModelLane>,
        force: Boolean = false,
        onComplete: (KeyScanSummary) -> Unit = {}
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastKeyScanMs) < 10 * 60_000L) return
        val keyed = lanes.filter {
            it.apiKey.isNotBlank() && it.pairingId.isBlank() && it.baseUrl.startsWith("http", ignoreCase = true)
        }
        val sample = FailoverPolicy.selectTestSample(keyed, maxKeys = 40)
        if (sample.isEmpty()) return
        if (!keyScanInFlight.compareAndSet(false, true)) return
        val t = Thread({
            val active = java.util.concurrent.atomic.AtomicInteger(0)
            val invalid = java.util.concurrent.atomic.AtomicInteger(0)
            val rateLimited = java.util.concurrent.atomic.AtomicInteger(0)
            val skipped = java.util.concurrent.atomic.AtomicInteger(0)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(6, sample.size))
            try {
                val futures = sample.map { lane ->
                    pool.submit {
                        when (probeKeyZeroToken(lane)) {
                            1 -> active.incrementAndGet()
                            -1 -> invalid.incrementAndGet()
                            -2 -> rateLimited.incrementAndGet()
                            else -> skipped.incrementAndGet()
                        }
                    }
                }
                for (f in futures) {
                    try { f.get(7, TimeUnit.SECONDS) } catch (_: Exception) { skipped.incrementAndGet() }
                }
                lastKeyScanMs = System.currentTimeMillis()
                onComplete(
                    KeyScanSummary(
                        total = sample.size,
                        active = active.get(),
                        invalid = invalid.get(),
                        rateLimited = rateLimited.get(),
                        skipped = skipped.get()
                    )
                )
            } finally {
                pool.shutdownNow()
                keyScanInFlight.set(false)
            }
        }, "divepilot-key-scan")
        t.isDaemon = true
        t.start()
    }

    /** Returns: 1 = active, -1 = invalid (401/403), -2 = rate-limited (429), 0 = skipped/network error. */
    private fun probeKeyZeroToken(lane: ModelLane): Int {
        val url = FailoverPolicy.keyProbeUrl(lane.baseUrl)
        val reqBuilder = Request.Builder().url(url).get()
        FailoverPolicy.requestHeaders(lane.apiKey, lane.pairingId).forEach { (k, v) ->
            reqBuilder.header(k, v)
        }
        val kid = keyId(lane)
        val t0 = System.currentTimeMillis()
        return try {
            probeHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - t0
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                recordQuota(lane, resp.headers)
                when {
                    code in 200..299 -> {
                        val trimmed = body.trimStart()
                        val looksJson = trimmed.startsWith("{") || trimmed.startsWith("[")
                        if (!looksJson) return 0
                        if (FailoverPolicy.providerKeyOf(lane.baseUrl) == "openrouter") {
                            OpenRouterCreditParser.parse(trimmed)?.let { info ->
                                openRouterKeyInfoMap[kid] = info
                                if (info.isPaidCreditExhausted && (info.freeDailyRemaining == null || info.freeDailyRemaining <= 0)) {
                                    paidCreditEmptyKeys[kid] = System.currentTimeMillis() + 30 * 60_000L
                                } else if (info.hasPaidCredits) {
                                    paidCreditEmptyKeys.remove(kid)
                                }
                            }
                        }
                        verifiedKeys.add(kid)
                        keyCooldownUntil.remove(kid)
                        keySoftCooldownUntil.remove(kid)
                        recordLatency(laneId(lane), elapsed)
                        1
                    }
                    FailoverPolicy.isCreditExhaustedError(code, body) -> {
                        paidCreditEmptyKeys[kid] = System.currentTimeMillis() + FailoverPolicy.smartCooldownMs(RateLimitKind.CREDIT_EMPTY, null)
                        laneStatusNotes[laneId(lane)] = "402 Credit Empty"
                        -2
                    }
                    FailoverPolicy.isKeyAuthError(code) -> {
                        verifiedKeys.remove(kid)
                        keyCooldownUntil[kid] = System.currentTimeMillis() + FailoverPolicy.cooldownMs(code)
                        -1
                    }
                    FailoverPolicy.isRateLimitError(code) -> {
                        val retryMs = RateLimitParser.parseDurationMs(resp.header("Retry-After"))
                            ?: RateLimitParser.parseDurationMs(resp.header("x-ratelimit-reset-requests"))
                        keySoftCooldownUntil[kid] = System.currentTimeMillis() +
                            (retryMs?.coerceIn(5_000L, 10 * 60_000L) ?: FailoverPolicy.softKeyCooldownMs(code))
                        -2
                    }
                    else -> 0
                }
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Try lanes across large multi-provider key pools (e.g. 30-40 Gemini + 11 Groq + 10 OpenRouter):
     * - Healthy lanes first; skips 401/403-dead keys and 404-dead models across the whole pool.
     * - Round-robins keys evenly so quota is spread instead of exhausting key #1.
     * - Jumps immediately to the next provider after 3 consecutive failures from one provider.
     */
    fun nextActionWithFailover(
        lanes: List<ModelLane>, goal: String, history: List<String>,
        screenText: String, jpegBase64: String?,
        log: (String) -> Unit, isStopped: () -> Boolean,
        onTiming: (String, Long) -> Unit = { _, _ -> },
        tokenSaver: Boolean = true,
        requireVision: Boolean = false,
        respectTierOrder: Boolean = false
    ): AgentAction = nextActionBatchWithFailover(
        lanes, goal, history, screenText, jpegBase64, log, isStopped, onTiming,
        tokenSaver = tokenSaver, requireVision = requireVision, respectTierOrder = respectTierOrder,
        allowChunking = false
    ).first()

    /**
     * Same failover/quota/tier logic as [nextActionWithFailover], but returns 1..3 actions
     * when [allowChunking] is enabled and the model emits `next_steps` or `steps`.
     */
    fun nextActionBatchWithFailover(
        lanes: List<ModelLane>, goal: String, history: List<String>,
        screenText: String, jpegBase64: String?,
        log: (String) -> Unit, isStopped: () -> Boolean,
        onTiming: (String, Long) -> Unit = { _, _ -> },
        tokenSaver: Boolean = true,
        requireVision: Boolean = false,
        respectTierOrder: Boolean = false,
        allowChunking: Boolean = true,
        minimalFastProtocol: Boolean = false,
        onEarlyTargetId: (String) -> Unit = {}
    ): List<AgentAction> {
        if (lanes.isEmpty()) throw ModelException("কোনো lane নেই — key বসান বা keyless lane চালু করুন")
        val now = System.currentTimeMillis()
        val eligible = if (requireVision && jpegBase64 != null) {
            lanes.filter { it.vision }.ifEmpty {
                log("⚠️ Vision-সক্ষম কোনো lane নেই — text-only lane দিয়ে চেষ্টা করছি")
                lanes
            }
        } else lanes
        val modelOrderMap = if (respectTierOrder) {
            val map = HashMap<String, Int>()
            eligible.forEachIndexed { idx, l ->
                map.putIfAbsent("${l.baseUrl}|${l.model}", idx)
            }
            map
        } else emptyMap()
        val estTokens = PreRequestBudgetGuard.estimateInputTokens(goal, history, screenText, jpegBase64 != null)
        val ordered = eligible.sortedWith(
            compareBy<ModelLane> { if (effectiveCooldownUntil(it) > now) 1 else 0 }
                .thenBy { if ((keySoftCooldownUntil[keyId(it)] ?: 0L) > now) 1 else 0 }
                .thenBy {
                    if (PreRequestBudgetGuard.shouldDefer(it.model, it.baseUrl, keyQuotaMap[keyId(it)], estTokens, jpegBase64 != null, now)) 1 else 0
                }
                .thenBy { if (respectTierOrder) modelOrderMap["${it.baseUrl}|${it.model}"] ?: Int.MAX_VALUE else it.priority }
                .thenBy {
                    val kid = keyId(it)
                    val verified = laneId(it) in verifiedLanes || (it.apiKey.isNotBlank() && kid in verifiedKeys)
                    FailoverPolicy.verifiedRank(verified)
                }
                .thenBy { FailoverPolicy.quotaRank(keyQuotaMap[keyId(it)], now) }
                .thenBy { FailoverPolicy.openRouterCreditRank(openRouterKeyInfoMap[keyId(it)]) }
                .thenBy { keyLastUsedSeq[keyId(it)] ?: 0L }
                .thenBy { if (respectTierOrder) 0.0 else laneScore(laneId(it)) }
        )

        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val failoverLock = Any()
        var lastError: Exception? = null
        val skippedKeysThisStep = HashSet<String>()
        val skippedModelsThisStep = HashSet<String>()
        val softSkippedKeysThisStep = HashSet<String>()
        val providerFailuresThisStep = HashMap<String, Int>()
        val deferredByProvider = ArrayList<ModelLane>()

        fun handleLaneError(lane: ModelLane, e: Exception) {
            val provider = FailoverPolicy.providerKeyOf(lane.baseUrl)
            val kid = keyId(lane)
            val mid = modelId(lane)
            if (e is ModelException) {
                synchronized(failoverLock) { lastError = e }
                if (!FailoverPolicy.shouldFailover(e.httpCode)) throw e
                val errBody = e.message.orEmpty()
                recordFailure(lane, e.httpCode, e.retryAfterMs, errBody)
                val kind = RateLimitClassifier.classify(e.httpCode, errBody)
                synchronized(failoverLock) {
                    when (kind) {
                        RateLimitKind.AUTH_KEY -> {
                            skippedKeysThisStep.add(kid)
                            log("🔑 ${lane.label} key বাতিল/অবৈধ (${e.httpCode}) — পরের key-তে যাচ্ছি")
                        }
                        RateLimitKind.CREDIT_EMPTY -> {
                            log("💳 ${lane.label} OpenRouter ক্রেডিট শেষ (402) — ফ্রি/অন্য key-তে যাচ্ছি")
                        }
                        RateLimitKind.MODEL_MISSING -> {
                            skippedModelsThisStep.add(mid)
                            log("🚫 ${lane.model} পাওয়া যায়নি (404) — পরের model/provider-এ যাচ্ছি")
                        }
                        RateLimitKind.PAYLOAD_TOO_LARGE -> {
                            log("📏 ${lane.label} কন্টেক্সট/TPM বড় (${e.httpCode}) — বড়-কন্টেক্সট মডেলে যাচ্ছি")
                        }
                        RateLimitKind.DAILY_QUOTA -> {
                            softSkippedKeysThisStep.add(kid)
                            providerFailuresThisStep[provider] = (providerFailuresThisStep[provider] ?: 0) + 1
                            log("📅 ${lane.label} দৈনিক লিমিট শেষ — পরের key/provider-এ যাচ্ছি")
                        }
                        RateLimitKind.BURST_RATE_LIMIT -> {
                            softSkippedKeysThisStep.add(kid)
                            providerFailuresThisStep[provider] = (providerFailuresThisStep[provider] ?: 0) + 1
                            log("🔀 ${lane.label} limit (429) — পরের key/provider-এ যাচ্ছি")
                        }
                        else -> {
                            providerFailuresThisStep[provider] = (providerFailuresThisStep[provider] ?: 0) + 1
                            log("🔀 ${lane.label} ব্যর্থ (${e.message}) — পরের lane-এ যাচ্ছি")
                        }
                    }
                }
            } else {
                recordFailure(lane, 0, bodyText = e.message.orEmpty())
                synchronized(failoverLock) {
                    lastError = e
                    providerFailuresThisStep[provider] = (providerFailuresThisStep[provider] ?: 0) + 1
                }
                log("🔀 ${lane.label} ব্যর্থ (${e.message}) — পরের lane-এ যাচ্ছি")
            }
        }

        fun tryLane(lane: ModelLane, allowSoftSkipped: Boolean): List<AgentAction>? {
            if (isStopped()) throw ModelException("থামানো হয়েছে")
            val lid = laneId(lane)
            val kid = keyId(lane)
            val mid = modelId(lane)
            synchronized(failoverLock) {
                if (kid in skippedKeysThisStep || mid in skippedModelsThisStep) return null
                if (!allowSoftSkipped && kid in softSkippedKeysThisStep) return null
            }
            val t0 = System.currentTimeMillis()
            val attemptIdx = attempts.incrementAndGet()
            keyLastUsedSeq[kid] = roundRobinSeq.incrementAndGet()
            return try {
                val batch = nextActionBatch(
                    lane.baseUrl, lane.apiKey, lane.model, goal, history, screenText,
                    if (lane.vision) jpegBase64 else null,
                    tokenSaver = tokenSaver, pairingId = lane.pairingId,
                    allowChunking = allowChunking,
                    minimalFastProtocol = minimalFastProtocol,
                    onHeaders = { headers -> recordQuota(lane, headers) },
                    onEarlyTargetId = onEarlyTargetId
                )
                val first = batch.first()
                if (first.action == "need_screenshot" && !lane.vision && jpegBase64 != null) {
                    throw ModelException("text lane screenshot চেয়েছে — vision lane-এ যাচ্ছি")
                }
                val elapsed = System.currentTimeMillis() - t0
                clearFailureOnSuccess(lane)
                recordLatency(lid, elapsed)
                onTiming(lane.label, elapsed)
                if (attemptIdx > 1) log("✅ Failover সফল: ${lane.label} (${elapsed}ms)")
                batch
            } catch (e: ModelException) {
                if (isStopped()) throw e
                handleLaneError(lane, e)
                null
            } catch (e: Exception) {
                if (isStopped()) throw e
                handleLaneError(lane, e)
                null
            }
        }

        fun tryHedgedPair(lane1: ModelLane, lane2: ModelLane): List<AgentAction>? {
            val winnerLock = Any()
            var winnerBatch: List<AgentAction>? = null
            var winnerLane: ModelLane? = null
            var winnerElapsed = 0L
            var fatalErr: ModelException? = null
            val lane1Call = java.util.concurrent.atomic.AtomicReference<Call?>(null)
            val lane2Call = java.util.concurrent.atomic.AtomicReference<Call?>(null)
            val lane1Canceled = java.util.concurrent.atomic.AtomicBoolean(false)
            val lane2Canceled = java.util.concurrent.atomic.AtomicBoolean(false)
            val phase1Latch = java.util.concurrent.CountDownLatch(1)
            val doneLatch = java.util.concurrent.CountDownLatch(1)
            val completedCount = java.util.concurrent.atomic.AtomicInteger(0)

            fun runWorker(
                lane: ModelLane,
                myCallRef: java.util.concurrent.atomic.AtomicReference<Call?>,
                myCanceled: java.util.concurrent.atomic.AtomicBoolean,
                otherCallRef: java.util.concurrent.atomic.AtomicReference<Call?>,
                otherCanceled: java.util.concurrent.atomic.AtomicBoolean,
                isPrimary: Boolean
            ) {
                val lid = laneId(lane)
                val kid = keyId(lane)
                val t0 = System.currentTimeMillis()
                attempts.incrementAndGet()
                keyLastUsedSeq[kid] = roundRobinSeq.incrementAndGet()
                try {
                    val batch = nextActionBatch(
                        lane.baseUrl, lane.apiKey, lane.model, goal, history, screenText,
                        if (lane.vision) jpegBase64 else null,
                        tokenSaver = tokenSaver, pairingId = lane.pairingId,
                        allowChunking = allowChunking,
                        minimalFastProtocol = minimalFastProtocol,
                        onHeaders = { headers -> recordQuota(lane, headers) },
                        onEarlyTargetId = { earlyId ->
                            val shouldEmit = synchronized(winnerLock) { winnerBatch == null } &&
                                !myCanceled.get() && !isStopped()
                            if (shouldEmit) onEarlyTargetId(earlyId)
                        },
                        onCallCreated = { c ->
                            myCallRef.set(c)
                            val shouldAbort = synchronized(winnerLock) { winnerBatch != null } || isStopped()
                            if (shouldAbort) {
                                myCanceled.set(true)
                                try { c.cancel() } catch (_: Exception) {}
                            }
                        }
                    )
                    val first = batch.first()
                    if (first.action == "need_screenshot" && !lane.vision && jpegBase64 != null) {
                        throw ModelException("text lane screenshot চেয়েছে — vision lane-এ যাচ্ছি")
                    }
                    val elapsed = System.currentTimeMillis() - t0
                    clearFailureOnSuccess(lane)
                    recordLatency(lid, elapsed)
                    synchronized(winnerLock) {
                        if (winnerBatch == null) {
                            winnerBatch = batch
                            winnerLane = lane
                            winnerElapsed = elapsed
                            otherCanceled.set(true)
                            try { otherCallRef.get()?.cancel() } catch (_: Exception) {}
                            doneLatch.countDown()
                        }
                    }
                } catch (e: Exception) {
                    if (!myCanceled.get() && !isStopped()) {
                        try {
                            handleLaneError(lane, e)
                        } catch (fatal: ModelException) {
                            synchronized(winnerLock) { if (fatalErr == null) fatalErr = fatal }
                        }
                    }
                } finally {
                    if (isPrimary) phase1Latch.countDown()
                    if (completedCount.incrementAndGet() >= 2) {
                        doneLatch.countDown()
                    }
                }
            }

            val t1 = Thread(
                { runWorker(lane1, lane1Call, lane1Canceled, lane2Call, lane2Canceled, isPrimary = true) },
                "divepilot-hedge-1"
            ).apply { isDaemon = true; start() }

            val primaryIsPaid = isPaidOrFundedLane(lane1)
            val hedgeDelayMs = FailoverPolicy.effectiveHedgeDelayMs(laneLatencyMs[laneId(lane1)], primaryIsPaid)
            val hedgeDeadline = System.currentTimeMillis() + hedgeDelayMs
            while (!isStopped()) {
                val rem = hedgeDeadline - System.currentTimeMillis()
                if (rem <= 0L) break
                if (phase1Latch.await(minOf(80L, rem), TimeUnit.MILLISECONDS)) break
            }

            synchronized(winnerLock) {
                winnerBatch?.let { batch ->
                    val wLane = winnerLane ?: lane1
                    onTiming(wLane.label, winnerElapsed)
                    return batch
                }
            }
            if (isStopped()) {
                lane1Canceled.set(true)
                try { lane1Call.get()?.cancel() } catch (_: Exception) {}
                throw ModelException("থামানো হয়েছে")
            }

            // Launch lane2 in parallel if lane1 failed early or exceeded its dynamic hedge window.
            val lane1StillRunning = phase1Latch.count > 0L
            if (lane1StillRunning) {
                log("⚡ প্যারালাল হেজ রেস (${hedgeDelayMs}ms+): ${lane1.label} এর সাথে ${lane2.label} চালু")
            }
            val t2 = Thread(
                { runWorker(lane2, lane2Call, lane2Canceled, lane1Call, lane1Canceled, isPrimary = false) },
                "divepilot-hedge-2"
            ).apply { isDaemon = true; start() }

            while (!isStopped() && !doneLatch.await(80L, TimeUnit.MILLISECONDS)) {
                synchronized(winnerLock) {
                    if (winnerBatch != null) break
                }
            }

            synchronized(winnerLock) {
                winnerBatch?.let { batch ->
                    val wLane = winnerLane ?: lane1
                    onTiming(wLane.label, winnerElapsed)
                    if (wLane != lane1 || lane1StillRunning) {
                        log("⚡ প্যারালাল জয়ী: ${wLane.label} (${winnerElapsed}ms)")
                    }
                    return batch
                }
                fatalErr?.let { throw it }
            }
            if (isStopped()) {
                lane1Canceled.set(true)
                lane2Canceled.set(true)
                try { lane1Call.get()?.cancel() } catch (_: Exception) {}
                try { lane2Call.get()?.cancel() } catch (_: Exception) {}
                throw ModelException("থামানো হয়েছে")
            }
            try { t1.join(120) } catch (_: Exception) {}
            try { t2.join(120) } catch (_: Exception) {}
            return null
        }

        val canHedgeFirstPair = ordered.size >= 2 &&
            effectiveCooldownUntil(ordered[0]) <= now &&
            effectiveCooldownUntil(ordered[1]) <= now &&
            (keySoftCooldownUntil[keyId(ordered[0])] ?: 0L) <= now &&
            (keySoftCooldownUntil[keyId(ordered[1])] ?: 0L) <= now &&
            (keyId(ordered[0]) != keyId(ordered[1]) ||
                modelId(ordered[0]) != modelId(ordered[1]) ||
                ordered[0].baseUrl != ordered[1].baseUrl) &&
            FailoverPolicy.shouldHedge(
                primaryQuota = keyQuotaMap[keyId(ordered[0])],
                isPaidOrFunded = isPaidOrFundedLane(ordered[0]),
                primaryLatencyMs = laneLatencyMs[laneId(ordered[0])],
                isRetryOrStuck = !minimalFastProtocol,
                nowMs = now
            )

        val remainingPass1 = if (canHedgeFirstPair) {
            val hedgedResult = tryHedgedPair(ordered[0], ordered[1])
            if (hedgedResult != null) return hedgedResult
            ordered.drop(2)
        } else {
            ordered
        }

        // Pass 1: healthy lanes across providers (jump to next provider after 3 consecutive failures).
        for (lane in remainingPass1) {
            if (attempts.get() >= FailoverPolicy.MAX_ATTEMPTS_PER_STEP) break
            val provider = FailoverPolicy.providerKeyOf(lane.baseUrl)
            val defer = synchronized(failoverLock) {
                (providerFailuresThisStep[provider] ?: 0) >= FailoverPolicy.MAX_CONSECUTIVE_PER_PROVIDER
            }
            if (defer) {
                deferredByProvider.add(lane)
                continue
            }
            val result = tryLane(lane, allowSoftSkipped = false)
            if (result != null) return result
        }

        // Pass 2: if primary passes didn't succeed, try deferred lanes up to the step budget.
        for (lane in deferredByProvider) {
            if (attempts.get() >= FailoverPolicy.MAX_ATTEMPTS_PER_STEP) break
            val result = tryLane(lane, allowSoftSkipped = true)
            if (result != null) return result
        }

        throw ModelException("সব provider/model ব্যর্থ (${attempts.get()} চেষ্টা) — শেষ error: ${lastError?.message}")
    }

    /** Interrupt any hung/hedged model calls immediately (STOP). */
    fun cancelActive() {
        for (c in activeCalls) {
            try { c.cancel() } catch (_: Exception) {}
        }
    }

    fun screenshotBase64(
        bitmap: Bitmap,
        marks: List<ScreenElement> = emptyList(),
        maxDetail: Boolean = false,
        goal: String = ""
    ): String {
        val maxW = if (maxDetail) 1280 else 720
        val quality = if (maxDetail) 82 else 72
        val scaled = if (bitmap.width > maxW) {
            val h = (bitmap.height.toFloat() * maxW / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxW, h, true)
        } else bitmap
        val target = if (marks.isNotEmpty()) drawSetOfMarks(scaled, marks, goal = goal) else scaled
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (target !== scaled) target.recycle()
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** Produce a zoomed clean JPEG crop around a normalized (0..1000) point for tiny-button grounding retries. */
    fun croppedZoomBase64(
        bitmap: Bitmap,
        cxNorm: Int,
        cyNorm: Int,
        halfSpanNorm: Int = 160
    ): Pair<ZoomCropRect, String>? {
        val crop = ZoomCropHelper.computeCropRect(cxNorm, cyNorm, bitmap.width, bitmap.height, halfSpanNorm)
            ?: return null
        val cropped = try {
            Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width, crop.height)
        } catch (_: Exception) {
            return null
        }
        val targetW = 720
        val scaled = if (cropped.width < targetW && cropped.width > 0) {
            val h = (cropped.height.toFloat() * targetW / cropped.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(cropped, targetW, h, true)
        } else if (cropped.width > 960) {
            val h = (cropped.height.toFloat() * 960 / cropped.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(cropped, 960, h, true)
        } else cropped
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 86, out)
        if (scaled !== cropped) scaled.recycle()
        cropped.recycle()
        return crop to Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** True when the screen contains many dense or tiny interactive targets needing sharper 1280px detail. */
    fun shouldUseHighDetail(elements: List<ScreenElement>): Boolean =
        ZoomCropHelper.isDenseOrTinyScreen(elements)

    /** Lightweight JPEG frame (~512px, q=55) for on-demand Gemini Live Vision without wasting quota. */
    fun compactScreenshotBase64(bitmap: Bitmap): String {
        val maxW = 512
        val scaled = if (bitmap.width > maxW) {
            val h = (bitmap.height.toFloat() * maxW / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxW, h, true)
        } else bitmap
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 55, out)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * Produce a tight ROI JPEG (up to 960px, q=82) with Set-of-Marks remapped to crop-local coordinates.
     * Cuts vision input size & sharpens small targets before calling the VLM.
     */
    fun croppedRegionBase64(
        bitmap: Bitmap,
        crop: ZoomCropRect,
        marks: List<ScreenElement> = emptyList(),
        goal: String = ""
    ): String? {
        if (crop.left < 0 || crop.top < 0 || crop.width < 20 || crop.height < 20 ||
            crop.left + crop.width > bitmap.width || crop.top + crop.height > bitmap.height
        ) {
            return null
        }
        val cropped = try {
            Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width, crop.height)
        } catch (_: Exception) {
            return null
        }
        val targetW = 960
        val scaled = if (cropped.width > targetW) {
            val h = (cropped.height.toFloat() * targetW / cropped.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(cropped, targetW, h, true)
        } else cropped
        val localMarks = if (marks.isNotEmpty()) {
            RoiCropPlanner.projectElementsToCrop(marks, crop, bitmap.width, bitmap.height)
        } else emptyList()
        val finalBmp = if (localMarks.isNotEmpty()) {
            drawSetOfMarks(scaled, localMarks, goal = goal, maxBadges = 14)
        } else scaled
        val out = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        if (finalBmp !== scaled) finalBmp.recycle()
        if (scaled !== cropped) scaled.recycle()
        cropped.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * Compute a fast 64-bit grayscale dHash on either the full screen (`cxNorm < 0`)
     * or a normalized target patch around `(cxNorm, cyNorm)` for zero-LLM pixel-change verification.
     */
    fun bitmapDHash(
        bitmap: Bitmap,
        cxNorm: Int = -1,
        cyNorm: Int = -1,
        halfSpanNorm: Int = 180
    ): String {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return ""
        return try {
            if (cxNorm in 0..1000 && cyNorm in 0..1000) {
                val crop = ZoomCropHelper.computeCropRect(cxNorm, cyNorm, bitmap.width, bitmap.height, halfSpanNorm)
                    ?: return ""
                val patch = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width, crop.height)
                try {
                    IconHash.computeFromBitmap(patch)
                } finally {
                    patch.recycle()
                }
            } else {
                IconHash.computeFromBitmap(bitmap)
            }
        } catch (_: Exception) {
            ""
        }
    }

    /** True when >=92% of sampled pixels are near black (typical FLAG_SECURE capture). */
    fun isNearBlack(bitmap: Bitmap): Boolean {
        return try {
            var dark = 0; var total = 0
            val stepX = (bitmap.width / 16).coerceAtLeast(1)
            val stepY = (bitmap.height / 16).coerceAtLeast(1)
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    val px = bitmap.getPixel(x, y)
                    val lum = (Color.red(px) + Color.green(px) + Color.blue(px)) / 3
                    if (lum < 12) dark++
                    total++; x += stepX
                }
                y += stepY
            }
            total > 0 && dark * 100 / total >= 92
        } catch (_: Exception) { false }
    }

    /** Draw sharp numbered Set-of-Marks boxes for the top ~18 candidate elements (avoids screen clutter). */
    private fun drawSetOfMarks(
        src: Bitmap,
        elements: List<ScreenElement>,
        goal: String = "",
        maxBadges: Int = 18
    ): Bitmap {
        val canvasBmp = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val canvas = Canvas(canvasBmp)
        val w = canvasBmp.width.toFloat()
        val h = canvasBmp.height.toFloat()
        val scale = (w / 620f).coerceIn(0.9f, 2f)
        val interactive = CandidateRanker.selectSoMCandidates(elements, goal = goal, maxBadges = maxBadges)
        val btnStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D922D3EE"); style = Paint.Style.STROKE; strokeWidth = 1.8f * scale
        }
        val inpStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D9F59E0B"); style = Paint.Style.STROKE; strokeWidth = 2f * scale
        }
        val visualStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D934D399"); style = Paint.Style.STROKE; strokeWidth = 1.8f * scale
        }
        val ocrStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D9A78BFA"); style = Paint.Style.STROKE; strokeWidth = 1.6f * scale
        }
        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6070D18"); style = Paint.Style.FILL
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 12f * scale; isFakeBoldText = true
        }
        for (el in interactive) {
            val l = el.left * w / 1000f
            val t = el.top * h / 1000f
            val r = el.right * w / 1000f
            val b = el.bottom * h / 1000f
            val boxW = r - l
            val boxH = b - t
            if (boxW < 2f || boxH < 2f) continue
            val isVisual = el.id.startsWith("v")
            val isOcr = el.id.startsWith("o")
            val paint = when {
                isVisual -> visualStroke
                isOcr -> ocrStroke
                el.kind == "input" -> inpStroke
                else -> btnStroke
            }
            canvas.drawRect(l, t, r, b, paint)
            val num = if (isVisual || isOcr) el.id else el.id.removePrefix("e")
            val tw = badgeText.measureText(num)
            val padX = 3.8f * scale
            val bw = tw + padX * 2
            val bh = 15f * scale
            val isTiny = boxW < bw * 1.45f || boxH < bh * 1.35f
            val bx = l.coerceIn(0f, (w - bw).coerceAtLeast(0f))
            // Keep tiny icon/text boxes readable by placing the badge just above the box when room allows.
            val by = if (isTiny && t - bh >= 0f) {
                t - bh
            } else {
                t.coerceIn(0f, (h - bh).coerceAtLeast(0f))
            }
            canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), 3.5f * scale, 3.5f * scale, badgeBg)
            canvas.drawText(num, bx + padX, by + bh - 3.6f * scale, badgeText)
        }
        return canvasBmp
    }

    private fun systemPrompt(
        compact: Boolean,
        allowChunking: Boolean = false,
        minimalFast: Boolean = false
    ): String {
        val chunkCompact = if (allowChunking) "\n- Action Chunking: when 2-10 steps are certain on the current screen (e.g. tap input -> type -> enter, OR tapping ALL visible matching list buttons like Add Friend / Follow / Like / Subscribe / checkboxes using their distinct \"id\"s), include ALL matching targets in \"next_steps\":[{...},...]. Prefer tapping directly from the list instead of opening each profile unless profile verification is required. NEVER batch sensitive/delete/pay/OTP/password/scroll-then-tap." else ""
        if (minimalFast) {
            return """
DivePilot fast executor. Reply ONE compact JSON object ONLY (no prose/fence, OMIT observe/thought/reason unless done/ask/takeover):
{"action":"tap|long_press|type|enter|swipe|scroll_down|scroll_up|scroll_left|scroll_right|back|home|wait|done|ask|takeover|need_screenshot","id":"e1"}
Rules:
- Put ONLY "action" and "id" ("text" only for type; "x","y" only if unmarked; "reason" ONLY for done/ask/takeover; "sensitive":true ONLY for pay/money/delete/password/OTP).
- NEVER repeat FAILED actions. Use {in:context} for duplicate rows. Use scroll_down|scroll_up|scroll_left|scroll_right (add "id"/"y" for horizontal bars).
- type only into focused fields. done ONLY when entire goal is visibly complete.$chunkCompact
""".trimIndent()
        }
        val chunkFull = if (allowChunking) "\n- Action Chunking (optional): when 2-10 follow-up actions are certain on the current screen (e.g. tap search box -> type query -> enter, OR clicking ALL visible matching Add Friend / Follow / Like / Subscribe / checkbox buttons using distinct element \"id\"s), include \"next_steps\":[{...},...] (max 9 extra steps). On list screens, tap matching buttons directly without opening each profile unless profile verification (e.g. gender/bio/city/mutuals) is needed. Abort-on-navigation/popup runs automatically. NEVER batch sensitive, payment, delete, password/OTP, or scroll-before-tap actions." else ""
        return (if (compact) """
DivePilot Android agent. Reply ONE JSON only (no prose/fence):
{"observe":"what is visible & if last step worked","thought":"why this exact target","action":"tap|long_press|type|enter|swipe|scroll_down|scroll_up|scroll_left|scroll_right|back|home|wait|done|ask|takeover|need_screenshot","id":"e1","x":0,"y":0,"x2":0,"y2":0,"text":"","reason":"","sensitive":false,"confidence":0.9}
Elements: "id kind x,y label {in:context} #resId (state)" (b=button,i=input,t=text,v=visual,o=ocr). ALWAYS prefer exact "id" over x,y. Screenshot boxes: cyan/amber=e#, green=v#, violet=o#.
Rules:
- First verify last action via observe; NEVER repeat anything listed under FAILED on this screen!
- Use {in:context} to pick the RIGHT duplicate button (e.g. correct video/chat/row).
- Scroll in any needed direction: scroll_down|scroll_up|scroll_left|scroll_right (add optional "id" or "y" if scrolling a specific horizontal strip/carousel).
- NO step limit — finish every sub-step autonomously. Pick best match if multiple. type only into focused field.
- If [Chat Context] present, match conversation language (Bangla or English) & tone, then tap Send.
- Never enter password/OTP/PIN; takeover ONLY for login/OTP/CAPTCHA/payment. sensitive=true ONLY for pay/money/delete/uninstall/password/OTP (never for routine message send/reply/like/post).
- done ONLY when every goal requirement is visibly complete. need_screenshot only in text-only mode.$chunkCompact
""".trimIndent() else """
You are DivePilot, a highly accurate autonomous Android phone agent. Coordinates x and y are 0..1000, origin top-left. Reply with ONE JSON object only, no prose, no code fence:
{"observe":"briefly describe the current screen and whether the previous action succeeded","thought":"brief step reasoning for picking this exact target","action":"tap|long_press|type|enter|swipe|scroll_down|scroll_up|scroll_left|scroll_right|back|home|wait|done|ask|takeover|need_screenshot","id":"e1","x":0,"y":0,"x2":0,"y2":0,"text":"","reason":"short Bengali reason","subgoal":"optional active sub-goal","sensitive":false,"confidence":0.9}
Rules:
- Screen elements look like [e1 button @ x,y] Label {in: card context} #resourceId (state). Visual fallback elements (OmniParser) look like [v1 button @ x,y] label. On-device OCR fallback elements look like [o1 text @ x,y] text #ocr. ALWAYS prefer returning "id":"e1", "id":"v1", or "id":"o1"; fallback to x,y only for unmarked targets.
- When a screenshot is attached, cyan/amber numbered boxes match e# IDs (badge "3" = "e3"), green boxes match v# visual IDs, and violet boxes match o# OCR text IDs.
- Use "observe" and "thought" to verify the previous step worked and confirm you picked the exact right button/card (use {in: context} to tell duplicate labels apart).
- NEVER repeat any action listed under "FAILED on this screen — DO NOT REPEAT". Pick a different control, scroll, or back.
- FULL AUTONOMY & NO STEP LIMIT: Keep going step by step until the ENTIRE goal is visibly complete. Never quit early, never offload routine taps/typing/sending/searching/selecting to the user.
- Pay attention to [Reflection] notes in history — if NO_CHANGE happened, change strategy immediately.
- When chatting/replying or when [Chat Context] is shown, carefully read previous messages and the other person's latest/running messages, type your reply in NATURAL BANGLA or NATURAL ENGLISH matching the conversation's language and formality (আপনি/তুমি/তুই/casual/formal), and then tap Send / press enter yourself.
- type: first tap the field in an earlier step; when focused, use type with text. Include id or x,y of the field if listed.
- swipe: x,y start, x2,y2 end. scroll_down|scroll_up|scroll_left|scroll_right need no coordinates (optional "id" or "y" targets a specific horizontal filter bar, carousel, or strip).
- done: ONLY when the entire goal is visibly achieved; reason says what was achieved in Bengali.
- ask: ONLY when genuinely ambiguous and impossible to infer safely; reason is the question in Bengali.
- takeover: ONLY for password, PIN, OTP, 2FA, CAPTCHA, or money payment confirmation; reason tells the user in Bengali what to finish before tapping Resume.
- need_screenshot: only when no screenshot was attached and Screen elements are insufficient.
- sensitive=true ONLY for pay/money, deleting/uninstalling, or password/OTP/PIN (not routine send/like/post).
- Never type passwords, PINs, or OTPs yourself; use takeover.
- enter: submit/search from keyboard (IME action). Use after type when needed; sensitive sends still gate.$chunkFull
""".trimIndent())
    }

    /** Blocking call; run on a background thread. */
    fun nextAction(
        baseUrl: String, apiKey: String, model: String,
        goal: String, history: List<String>, screenText: String, jpegBase64: String?,
        tokenSaver: Boolean = true, pairingId: String = "",
        onHeaders: (okhttp3.Headers) -> Unit = {}
    ): AgentAction = nextActionBatch(
        baseUrl, apiKey, model, goal, history, screenText, jpegBase64,
        tokenSaver = tokenSaver, pairingId = pairingId, allowChunking = false, onHeaders = onHeaders
    ).first()

    /** Blocking call returning 1..10 actions when [allowChunking] is enabled (SSE streamed when supported). */
    fun nextActionBatch(
        baseUrl: String, apiKey: String, model: String,
        goal: String, history: List<String>, screenText: String, jpegBase64: String?,
        tokenSaver: Boolean = true, pairingId: String = "",
        allowChunking: Boolean = true,
        minimalFastProtocol: Boolean = false,
        useStream: Boolean = true,
        onHeaders: (okhttp3.Headers) -> Unit = {},
        onEarlyTargetId: (String) -> Unit = {},
        onCallCreated: (Call) -> Unit = {}
    ): List<AgentAction> {
        val url = FailoverPolicy.chatCompletionsUrl(baseUrl)
        val minimalFast = minimalFastProtocol && tokenSaver && jpegBase64 == null
        val sys = systemPrompt(tokenSaver, allowChunking = allowChunking, minimalFast = minimalFast)
        val userText = buildString {
            append("Goal: ").append(goal).append('\n')
            if (history.isNotEmpty()) {
                append(if (tokenSaver) "Done:\n" else "Steps already done:\n")
                val limit = if (minimalFast) 6 else if (tokenSaver) 10 else 16
                history.takeLast(limit).forEach { append("- ").append(it).append('\n') }
            }
            if (screenText.isNotBlank()) {
                append(if (tokenSaver) "UI:\n" else "Screen elements (accessibility, exact centres):\n")
                append(screenText.take(if (minimalFast) 3200 else if (tokenSaver) 4600 else 8000)).append('\n')
            }
            if (jpegBase64 != null) {
                append(if (tokenSaver) "Image attached. Verify previous step then output ONE JSON." else "Screenshot attached. Output the Verify-Think-Act JSON action now.")
            } else {
                append(
                    when {
                        minimalFast -> "Reply minimal JSON now."
                        tokenSaver -> "Text-only. Use UI or need_screenshot. JSON only."
                        else -> "Fast text-only mode (no screenshot). Use Screen elements above, or reply need_screenshot if visual info is required. Reply with the single JSON action now."
                    }
                )
            }
        }
        val userContent: Any = if (jpegBase64 != null) {
            JSONArray().apply {
                put(JSONObject().apply { put("type", "text"); put("text", userText) })
                put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", "data:image/jpeg;base64,$jpegBase64")
                    })
                })
            }
        } else {
            userText
        }
        val wantStream = useStream && pairingId.isBlank()
        val fastReasoning = SkydiveLatencyPolicy.fastReasoningEffort(baseUrl, model)
        val providerKey = FailoverPolicy.providerKeyOf(baseUrl)
        val supportsJsonFormat = pairingId.isBlank() &&
            providerKey in setOf("gemini", "groq", "openrouter") &&
            "gemma-4" !in model.lowercase()
        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            if (wantStream) put("stream", true)
            if (supportsJsonFormat) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
            put("max_tokens", when {
                minimalFast -> if (allowChunking) 280 else 90
                jpegBase64 == null && tokenSaver -> if (allowChunking) 440 else 190
                tokenSaver -> if (allowChunking) 560 else 300
                else -> 720
            })
            if (fastReasoning != null) put("reasoning_effort", fastReasoning)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system"); put("content", sys)
                })
                put(JSONObject().apply {
                    put("role", "user"); put("content", userContent)
                })
            })
        }

        data class HttpResult(
            val code: Int,
            val bodyText: String,
            val headers: okhttp3.Headers,
            val streamed: Boolean,
            val promptTokens: Long = 0L,
            val completionTokens: Long = 0L
        )

        fun executeRequest(payload: JSONObject): HttpResult {
            val reqBuilder = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .header("X-Title", "DivePilot")
            if (payload.optBoolean("stream", false)) {
                reqBuilder.header("Accept", "text/event-stream")
            }
            FailoverPolicy.requestHeaders(apiKey, pairingId).forEach { (k, v) -> reqBuilder.header(k, v) }
            val client = when {
                pairingId.isNotBlank() -> testHttpClient // Render free-tier cold start can take >8s
                jpegBase64 == null -> fastHttpClient
                else -> httpClient
            }
            val call = client.newCall(reqBuilder.build())
            activeCalls.add(call)
            onCallCreated(call)
            return try {
                call.execute().use { resp ->
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (resp.code in 200..299 && "text/event-stream" in contentType) {
                        val acc = SseStreamParser.Accumulator(onEarlyTargetId = onEarlyTargetId)
                        val reader = resp.body?.charStream()?.buffered()
                        if (reader != null) {
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (acc.onSseLine(line)) break
                            }
                        }
                        HttpResult(
                            code = resp.code,
                            bodyText = acc.text(),
                            headers = resp.headers,
                            streamed = true,
                            promptTokens = acc.promptTokens,
                            completionTokens = acc.completionTokens
                        )
                    } else {
                        HttpResult(
                            code = resp.code,
                            bodyText = resp.body?.string() ?: "",
                            headers = resp.headers,
                            streamed = false
                        )
                    }
                }
            } finally {
                activeCalls.remove(call)
            }
        }
        try {
            var res = executeRequest(body)
            // Safe fallback if a specific Gemini/Groq snapshot rejects reasoning_effort="none".
            if (res.code == 400 && fastReasoning != null && res.bodyText.contains("reasoning", ignoreCase = true)) {
                if (fastReasoning == "none" && "gemini-3" in model.lowercase()) {
                    body.put("reasoning_effort", "minimal")
                    res = executeRequest(body)
                }
                if (res.code == 400 && res.bodyText.contains("reasoning", ignoreCase = true)) {
                    body.remove("reasoning_effort")
                    res = executeRequest(body)
                }
            }
            // Safe fallback if a provider/model rejects response_format json_object.
            if (res.code == 400 && body.has("response_format") &&
                (res.bodyText.contains("response_format", ignoreCase = true) ||
                    res.bodyText.contains("json_object", ignoreCase = true) ||
                    res.bodyText.contains("json mode", ignoreCase = true))
            ) {
                body.remove("response_format")
                res = executeRequest(body)
            }
            // Safe fallback if a custom proxy rejects stream=true with 400.
            if (res.code == 400 && body.optBoolean("stream", false) && res.bodyText.contains("stream", ignoreCase = true)) {
                body.remove("stream")
                res = executeRequest(body)
            }
            val code = res.code
            val headers = res.headers
            onHeaders(headers)
            if (code !in 200..299) {
                val errKind = RateLimitClassifier.classify(code, res.bodyText)
                val hint = when (errKind) {
                    RateLimitKind.AUTH_KEY -> "API key ঠিক নেই বা অনুমতি নেই"
                    RateLimitKind.CREDIT_EMPTY -> "OpenRouter ক্রেডিট শেষ (402)"
                    RateLimitKind.MODEL_MISSING -> "model পাওয়া যায়নি — model নাম চেক করুন"
                    RateLimitKind.PAYLOAD_TOO_LARGE -> "payload বড় (413) — অন্য মডেলে যাচ্ছে"
                    RateLimitKind.DAILY_QUOTA -> "দৈনিক ফ্রি লিমিট শেষ (RPD/TPD)"
                    RateLimitKind.BURST_RATE_LIMIT -> "rate limit ব্যস্ত — একটু পরে বা অন্য preset"
                    else -> "provider error"
                }
                val detail = res.bodyText.replace(Regex("\\s+"), " ").trim().take(120)
                val retryMs = RateLimitParser.parseDurationMs(headers["Retry-After"])
                    ?: RateLimitParser.parseDurationMs(headers["x-ratelimit-reset-requests"])
                throw ModelException("$hint (HTTP $code)${if (detail.isNotBlank()) ": $detail" else ""}", code, retryMs)
            }
            val content: String
            val promptTok: Long
            val completionTok: Long
            val estImg = if (jpegBase64 != null) 258L else 0L
            if (res.streamed) {
                content = res.bodyText
                if (content.isBlank()) {
                    throw ModelException("Model কোনো উত্তর দেয়নি (empty SSE stream)")
                }
                promptTok = res.promptTokens.takeIf { it > 0L }
                    ?: (TokenTracker.estimateTokens(sys + userText) + estImg)
                completionTok = res.completionTokens.takeIf { it > 0L }
                    ?: TokenTracker.estimateTokens(content)
            } else {
                val trimmedBody = res.bodyText.trimStart()
                if (trimmedBody.startsWith("data:")) {
                    // Some proxies emit SSE lines even with application/json Content-Type
                    val acc = SseStreamParser.Accumulator(onEarlyTargetId = onEarlyTargetId)
                    for (line in res.bodyText.lineSequence()) {
                        if (acc.onSseLine(line)) break
                    }
                    content = acc.text()
                    promptTok = acc.promptTokens.takeIf { it > 0L }
                        ?: (TokenTracker.estimateTokens(sys + userText) + estImg)
                    completionTok = acc.completionTokens.takeIf { it > 0L }
                        ?: TokenTracker.estimateTokens(content)
                } else {
                    val root = JSONObject(res.bodyText)
                    root.optJSONObject("error")?.let { err ->
                        val errMsg = err.optString("message").ifBlank { err.toString() }
                        throw ModelException("Provider error: ${errMsg.take(140)}")
                    }
                    val choices = root.optJSONArray("choices")
                    if (choices == null || choices.length() == 0) {
                        throw ModelException("Model কোনো উত্তর দেয়নি (empty choices)")
                    }
                    val message = choices.getJSONObject(0).optJSONObject("message")
                        ?: throw ModelException("Model-এর উত্তর ফরম্যাট ঠিক নেই")
                    content = when (val c = message.opt("content")) {
                        is String -> c
                        is JSONArray -> buildString {
                            for (i in 0 until c.length()) {
                                val part = c.optJSONObject(i) ?: continue
                                append(part.optString("text", ""))
                            }
                        }
                        else -> ""
                    }
                    val usage = root.optJSONObject("usage")
                    promptTok = usage?.optLong("prompt_tokens", 0L)?.takeIf { it > 0L }
                        ?: (TokenTracker.estimateTokens(sys + userText) + estImg)
                    completionTok = usage?.optLong("completion_tokens", 0L)?.takeIf { it > 0L }
                        ?: TokenTracker.estimateTokens(content)
                }
            }
            TokenTracker.recordCall(promptTok, completionTok)
            if (tokenSaver) {
                val verbosePromptTok = TokenTracker.estimateTokens(systemPrompt(false))
                TokenTracker.recordSaved((verbosePromptTok - TokenTracker.estimateTokens(sys)).coerceAtLeast(0L))
            }
            val batch = if (allowChunking) ActionParser.parseBatch(content, maxSteps = 10)
                else listOfNotNull(ActionParser.parse(content))
            if (batch.isEmpty()) {
                throw ModelException("Model-এর উত্তর বোঝা যায়নি: ${content.take(120)}")
            }
            return batch
        } catch (e: Exception) {
            throw e
        }
    }

    /** Tiny key/model check without a screenshot. Blocking. */
    fun testConnection(baseUrl: String, apiKey: String, model: String, pairingId: String = ""): String {
        val url = FailoverPolicy.chatCompletionsUrl(baseUrl)
        val body = JSONObject().apply {
            put("model", model); put("temperature", 0); put("max_tokens", 16)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user"); put("content", "Reply OK")
            }))
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonMediaType))
        FailoverPolicy.requestHeaders(apiKey, pairingId).forEach { (k, v) -> reqBuilder.header(k, v) }
        val t0 = System.currentTimeMillis()
        testHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val text = resp.body?.string() ?: ""
            val elapsed = System.currentTimeMillis() - t0
            val lane = ModelLane("", baseUrl, model, apiKey, pairingId = pairingId)
            val quota = recordQuota(lane, resp.headers)
            if (code in 200..299) {
                clearFailureOnSuccess(lane)
                recordLatency(laneId(lane), elapsed)
                val qNote = RateLimitParser.formatCompact(quota)
                return if (qNote.isNotBlank()) "✅ Model কাজ করছে (${elapsed}ms · $qNote)"
                else "✅ Model কাজ করছে (${elapsed}ms)"
            }
            val retryMs = RateLimitParser.parseDurationMs(resp.header("Retry-After"))
                ?: RateLimitParser.parseDurationMs(resp.header("x-ratelimit-reset-requests"))
            recordFailure(lane, code, retryMs, text)
            return "❌ HTTP $code (${elapsed}ms) — ${text.take(160)}"
        }
    }

    /** Generate 3 short context-aware chat replies matching previous & running messages and language (Bangla/English). */
    fun generateChatReplies(lanes: List<ModelLane>, digest: ChatThreadDigest): List<String> {
        if (lanes.isEmpty()) return ChatContextAnalyzer.offlineFallbackReplies(digest)
        val now = System.currentTimeMillis()
        val ordered = lanes.sortedWith(
            compareBy<ModelLane> { if (effectiveCooldownUntil(it) > now) 1 else 0 }
                .thenBy { if ((keySoftCooldownUntil[keyId(it)] ?: 0L) > now) 1 else 0 }
                .thenBy { if (it.priority >= 200) 1 else 0 }
                .thenBy { if (TierLaneSelector.isGeminiDirect(it.baseUrl)) 0 else 1 }
                .thenBy { TierLaneSelector.plannerStrengthRank(it.model) }
                .thenBy { it.priority }
                .thenBy { FailoverPolicy.verifiedRank(laneId(it) in verifiedLanes) }
                .thenBy { FailoverPolicy.quotaRank(keyQuotaMap[keyId(it)], now) }
                .thenBy { keyLastUsedSeq[keyId(it)] ?: 0L }
                .thenBy { laneScore(laneId(it)) }
        )
        val sys = """
            You are a smart phone keyboard assistant generating 3 short, natural chat reply suggestions.
            Read [Chat Context] carefully: follow the previous messages, respond directly to the other party's running/latest messages, and strictly match the conversation language (Bangla script OR English) and formality/tone (আপনি/তুমি/casual/formal).
            If the user already has a draft, continue or refine it naturally.
            Reply ONLY with a JSON array of 3 strings, e.g. ["reply 1","reply 2","reply 3"]. No prose, no markdown fences.
        """.trimIndent()
        val prompt = ChatContextAnalyzer.toPromptBlock(digest)
        val bodyJson = JSONObject().apply {
            put("temperature", 0.5)
            put("max_tokens", 180)
            put("messages", JSONArray().apply {
                put(JSONObject().apply { put("role", "system"); put("content", sys) })
                put(JSONObject().apply { put("role", "user"); put("content", prompt) })
            })
        }
        var attempts = 0
        for (lane in ordered) {
            if (attempts >= 6) break
            attempts++
            keyLastUsedSeq[keyId(lane)] = roundRobinSeq.incrementAndGet()
            val t0 = System.currentTimeMillis()
            try {
                val payload = JSONObject(bodyJson.toString()).put("model", lane.model)
                val reqBuilder = Request.Builder()
                    .url(FailoverPolicy.chatCompletionsUrl(lane.baseUrl))
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .header("X-Title", "DivePilot")
                FailoverPolicy.requestHeaders(lane.apiKey, lane.pairingId)
                    .forEach { (k, v) -> reqBuilder.header(k, v) }
                val client = if (lane.pairingId.isNotBlank()) testHttpClient else fastHttpClient
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val rawText = resp.body?.string() ?: ""
                    recordQuota(lane, resp.headers)
                    if (resp.code !in 200..299) {
                        val retryMs = RateLimitParser.parseDurationMs(resp.header("Retry-After"))
                            ?: RateLimitParser.parseDurationMs(resp.header("x-ratelimit-reset-requests"))
                        recordFailure(lane, resp.code, retryMs, rawText)
                        return@use
                    }
                    val root = JSONObject(rawText)
                    val choices = root.optJSONArray("choices") ?: return@use
                    if (choices.length() == 0) return@use
                    val msg = choices.getJSONObject(0).optJSONObject("message") ?: return@use
                    val content = when (val c = msg.opt("content")) {
                        is String -> c
                        is JSONArray -> buildString {
                            for (i in 0 until c.length()) {
                                append(c.optJSONObject(i)?.optString("text", "").orEmpty())
                            }
                        }
                        else -> ""
                    }
                    val replies = ChatContextAnalyzer.parseRepliesResponse(content)
                    if (replies.isNotEmpty()) {
                        clearFailureOnSuccess(lane)
                        recordLatency(laneId(lane), System.currentTimeMillis() - t0)
                        return replies
                    }
                }
            } catch (_: Exception) {
                recordFailure(lane, 0)
            }
        }
        return ChatContextAnalyzer.offlineFallbackReplies(digest)
    }

    private fun extractContent(root: JSONObject): String {
        val choices = root.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        val msg = choices.getJSONObject(0).optJSONObject("message") ?: return ""
        return when (val c = msg.opt("content")) {
            is String -> c
            is JSONArray -> buildString {
                for (i in 0 until c.length()) {
                    append(c.optJSONObject(i)?.optString("text", "").orEmpty())
                }
            }
            else -> ""
        }
    }

    private fun callPlannerText(
        plannerLanes: List<ModelLane>,
        systemText: String,
        userText: String,
        jpegBase64: String? = null,
        maxTokens: Int = 280,
        isStopped: () -> Boolean = { false }
    ): Pair<String, String>? {
        val now = System.currentTimeMillis()
        val pool = if (jpegBase64 != null) plannerLanes.filter { it.vision }.ifEmpty { plannerLanes } else plannerLanes
        val ordered = pool.sortedWith(
            compareBy<ModelLane> { if (effectiveCooldownUntil(it) > now) 1 else 0 }
                .thenBy { if ((keySoftCooldownUntil[keyId(it)] ?: 0L) > now) 1 else 0 }
                .thenBy {
                    val kid = keyId(it)
                    val verified = laneId(it) in verifiedLanes || (it.apiKey.isNotBlank() && kid in verifiedKeys)
                    FailoverPolicy.verifiedRank(verified)
                }
                .thenBy { FailoverPolicy.quotaRank(keyQuotaMap[keyId(it)], now) }
                .thenBy { FailoverPolicy.openRouterCreditRank(openRouterKeyInfoMap[keyId(it)]) }
                .thenBy { keyLastUsedSeq[keyId(it)] ?: 0L }
                .thenBy { laneScore(laneId(it)) }
        )
        val userContent: Any = if (jpegBase64 != null) {
            JSONArray().apply {
                put(JSONObject().apply { put("type", "text"); put("text", userText) })
                put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply { put("url", "data:image/jpeg;base64,$jpegBase64") })
                })
            }
        } else userText

        var attempts = 0
        for (lane in ordered) {
            if (isStopped() || attempts >= 5) break
            attempts++
            keyLastUsedSeq[keyId(lane)] = roundRobinSeq.incrementAndGet()
            val t0 = System.currentTimeMillis()
            try {
                val contentObj = if (lane.vision) userContent else userText
                val payload = JSONObject().apply {
                    put("model", lane.model)
                    put("temperature", 0)
                    put("max_tokens", maxTokens)
                    put("messages", JSONArray().apply {
                        put(JSONObject().apply { put("role", "system"); put("content", systemText) })
                        put(JSONObject().apply { put("role", "user"); put("content", contentObj) })
                    })
                }
                val reqBuilder = Request.Builder()
                    .url(FailoverPolicy.chatCompletionsUrl(lane.baseUrl))
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .header("X-Title", "DivePilot")
                FailoverPolicy.requestHeaders(lane.apiKey, lane.pairingId)
                    .forEach { (k, v) -> reqBuilder.header(k, v) }
                val client = if (lane.pairingId.isNotBlank()) testHttpClient else httpClient
                val call = client.newCall(reqBuilder.build())
                activeCalls.add(call)
                try {
                    call.execute().use { resp ->
                        val raw = resp.body?.string() ?: ""
                        recordQuota(lane, resp.headers)
                        if (resp.code !in 200..299) {
                            val retryMs = RateLimitParser.parseDurationMs(resp.header("Retry-After"))
                                ?: RateLimitParser.parseDurationMs(resp.header("x-ratelimit-reset-requests"))
                            recordFailure(lane, resp.code, retryMs, raw)
                            return@use
                        }
                        val root = JSONObject(raw)
                        val content = extractContent(root)
                        if (content.isNotBlank()) {
                            val usage = root.optJSONObject("usage")
                            val estImg = if (lane.vision && jpegBase64 != null) 258L else 0L
                            val pt = usage?.optLong("prompt_tokens", 0L)?.takeIf { it > 0L }
                                ?: (TokenTracker.estimateTokens(systemText + userText) + estImg)
                            val ct = usage?.optLong("completion_tokens", 0L)?.takeIf { it > 0L }
                                ?: TokenTracker.estimateTokens(content)
                            TokenTracker.recordCall(pt, ct)
                            clearFailureOnSuccess(lane)
                            recordLatency(laneId(lane), System.currentTimeMillis() - t0)
                            return content to lane.label
                        }
                    }
                } finally {
                    activeCalls.remove(call)
                }
            } catch (_: Exception) {
                if (isStopped()) return null
                recordFailure(lane, 0)
            }
        }
        return null
    }

    /** Planner Tier: break a complex goal into 2..6 concise executable sub-goals. */
    fun planTask(
        plannerLanes: List<ModelLane>,
        goal: String,
        currentPkg: String,
        isStopped: () -> Boolean = { false }
    ): List<String> {
        if (plannerLanes.isEmpty()) return emptyList()
        val sys = """
            You are an Android task planner. Break the user goal into 2 to 6 short, concrete step-by-step sub-goals in order.
            Reply ONLY with JSON: {"subgoals":["step 1","step 2",...]}. No prose or fences.
        """.trimIndent()
        val user = "Current app: $currentPkg\nGoal: $goal"
        val (reply, _) = callPlannerText(plannerLanes, sys, user, maxTokens = 220, isStopped = isStopped) ?: return emptyList()
        return PlannerResponseParser.parseSubgoals(reply)
    }

    /** Planner Tier: verify visibly whether the entire user goal is genuinely complete before accepting done. */
    fun verifyGoalCompletion(
        plannerLanes: List<ModelLane>,
        goal: String,
        planBlock: String,
        screenText: String,
        jpegBase64: String?,
        recentHistory: List<String>,
        isStopped: () -> Boolean = { false }
    ): VerifierResult? {
        if (plannerLanes.isEmpty()) return null
        val sys = """
            You are a strict Android task verifier. Check the screenshot & UI elements to decide if the ENTIRE user goal is visibly complete.
            Do NOT trust claims alone — look for real proof on screen (e.g. search results loaded, video playing, message sent in thread, setting toggled).
            Reply ONLY with ONE JSON object: {"verified":true,"reason":"short Bengali note","next_hint":"if false, exact next action to finish"}.
        """.trimIndent()
        val user = buildString {
            append("Goal: ").append(goal).append('\n')
            if (planBlock.isNotBlank()) append(planBlock)
            if (recentHistory.isNotEmpty()) {
                append("Recent steps:\n")
                recentHistory.takeLast(6).forEach { append("- ").append(it).append('\n') }
            }
            if (screenText.isNotBlank()) append("UI:\n").append(screenText.take(4500))
        }
        val (reply, _) = callPlannerText(plannerLanes, sys, user, jpegBase64 = jpegBase64, maxTokens = 220, isStopped = isStopped)
            ?: return null
        return PlannerResponseParser.parseVerifier(reply)
    }

    /**
     * Sprite Strip icon labeler: identifies unknown text-less UI icon buttons from ONE compact
     * labeled grid JPEG (far smaller & faster than sending a full screenshot).
     */
    fun labelIconStrip(
        lanes: List<ModelLane>,
        stripBase64: String,
        entries: List<IconSpriteBuilder.SpriteEntry>,
        isStopped: () -> Boolean = { false }
    ): Map<String, String> {
        val visionLanes = lanes.filter { it.vision }
        if (visionLanes.isEmpty() || stripBase64.isBlank() || entries.isEmpty()) return emptyMap()
        val allowedIds = entries.map { it.id.lowercase() }.toSet()
        val sys = """
            You are an Android UI icon identifier. The attached small grid image shows cropped mobile UI icons, each labeled on its yellow header bar (e.g. e4, e7).
            Return ONLY ONE compact JSON object mapping each visible ID to its short 1-2 word lowercase English function (e.g. {"e4":"search","e7":"more menu","e12":"send","e15":"back"}).
            Skip any ID you cannot recognize clearly. Do not add prose or markdown fences.
        """.trimIndent()
        val user = buildString {
            append("Identify these icons:\n")
            entries.forEach { e ->
                append(e.id)
                if (e.hint.isNotBlank()) append(" (").append(e.hint).append(')')
                if (e.resId.isNotBlank()) append(" #").append(e.resId)
                append('\n')
            }
        }
        val (reply, _) = callPlannerText(
            visionLanes, sys, user, jpegBase64 = stripBase64, maxTokens = 140, isStopped = isStopped
        ) ?: return emptyMap()
        return IconSpriteParser.parseLabels(reply, allowedIds)
    }
}
