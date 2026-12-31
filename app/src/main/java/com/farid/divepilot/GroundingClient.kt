package com.farid.divepilot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class GroundedPoint(val x: Int, val y: Int, val elapsedMs: Long = 0L)

/** Pure coordinate parser supporting JSON, UI-TARS start_box, and <point> formats. */
object GroundingParser {
    // Signed captures so a negative coordinate is REJECTED by
    // toNormalized instead of being silently read as its positive twin.
    private val pointTagRegex = Regex("<point>\\s*(-?[0-9.]+)\\s+(-?[0-9.]+)\\s*</point>", RegexOption.IGNORE_CASE)
    private val startBoxRegex = Regex("start_box\\s*=\\s*['\"]?\\(\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*\\)['\"]?", RegexOption.IGNORE_CASE)
    private val barePairRegex = Regex("\\(\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*\\)")

    private fun toNormalized(raw: String): Int? {
        val v = raw.toDoubleOrNull() ?: return null
        if (v < 0.0) return null
        val isFrac = '.' in raw && v > 0.0 && v <= 1.0
        val scaled = if (isFrac) (v * 1000.0).toInt() else v.toInt()
        return if (scaled in 0..1000) scaled else null
    }

    fun parsePoint(raw: String): GroundedPoint? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // 1. JSON {"x": ..., "y": ...}
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            val json = text.substring(start, end + 1)
            val x = ActionParser.intField(json, "x")
            val y = ActionParser.intField(json, "y")
            if (x != null && y != null) {
                // Explicit JSON point out of range (incl. negative): reject
                // outright, never fall through to a bare-pair guess.
                return if (x in 0..1000 && y in 0..1000) GroundedPoint(x, y)
                else null
            }
        }
        // 2. UI-TARS style: click(start_box='(512,340)') or <point>512 340</point>
        val match = startBoxRegex.find(text)
            ?: pointTagRegex.find(text)
            ?: barePairRegex.find(text)
            ?: return null
        val x = toNormalized(match.groupValues[1]) ?: return null
        val y = toNormalized(match.groupValues[2]) ?: return null
        return GroundedPoint(x, y)
    }
}

/**
 * Dual-Model Grounding lane (inspired by bytedance/UI-TARS-1.5 & simular-ai/Agent-S).
 * Separates reasoning/planning from pixel-accurate coordinate grounding when the
 * planner lacks a reliable Accessibility/OCR element ID or after a stalled tap.
 */
object GroundingClient {
    /** Last allowlist rejection reason, for surfacing in the engine log. */
    @Volatile var lastBlockReason: String? = null
        private set

    fun clearBlockReason() {
        lastBlockReason = null
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        // Manual redirects with allowlist re-check per hop (see below):
        // auto-redirect could resend the screenshot + Authorization to a
        // host the user never configured.
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    fun shouldGround(action: AgentAction, lastNoChange: Boolean): Boolean {
        if (action.action !in setOf("tap", "long_press", "type")) return false
        if (lastNoChange) return true
        if (action.targetId.isBlank()) return true
        return action.confidence > 0.0 && action.confidence < 0.65
    }

    /**
     * Sub-second click gate: when the primary Vision Worker already saw the screenshot and returned
     * a confident tap (or targetId), skip the extra ~700ms 2nd grounding round-trip unless [lastNoChange]
     * triggered zoom-crop recovery or the user explicitly configured a dedicated grounding endpoint.
     */
    fun shouldGroundFast(
        action: AgentAction,
        lastNoChange: Boolean,
        workerWasVision: Boolean,
        dedicatedGroundingConfigured: Boolean
    ): Boolean {
        if (!shouldGround(action, lastNoChange)) return false
        if (lastNoChange) return true
        if (workerWasVision && !dedicatedGroundingConfigured &&
            (action.confidence <= 0.0 || action.confidence >= 0.78)
        ) {
            return false
        }
        return true
    }

    fun refineCoordinate(
        baseUrl: String,
        apiKey: String,
        model: String,
        instruction: String,
        cleanJpegBase64: String
    ): GroundedPoint? {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isBlank() || model.isBlank() || cleanJpegBase64.isBlank()) return null
        // Deny-default host allowlist (built-in providers or the exact
        // user-configured host; HTTP only for exact localhost/LAN;
        // no credentials). Rejection is surfaced, never silent.
        val configured = HostAllowlist.configuredHost(cleanBase)
        val rejection = if (configured == null) "bad_url"
            else HostAllowlist.rejectionReason(cleanBase, setOf(configured))
        lastBlockReason = rejection
        if (rejection != null) return null
        val configuredHost: String = configured ?: return null
        val url = "$cleanBase/chat/completions"
        val prompt = """
Find the exact center of this UI target on the Android screenshot.
Target: $instruction
Reply with ONE JSON object only, coordinates 0..1000 from top-left:
{"x":0,"y":0}
        """.trimIndent()
        val body = JSONObject().apply {
            put("model", model.trim())
            put("temperature", 0)
            put("max_tokens", 64)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply { put("type", "text"); put("text", prompt) })
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply {
                                put("url", "data:image/jpeg;base64,$cleanJpegBase64")
                            })
                        })
                    })
                })
            })
        }
        val bodyText = body.toString()
        val t0 = System.currentTimeMillis()
        return try {
            var currentUrl = url
            var hops = 0
            var result: GroundedPoint? = null
            while (result == null) {
                val reqBuilder = Request.Builder()
                    .url(currentUrl)
                    .post(bodyText.toRequestBody(jsonMediaType))
                    .header("X-Title", "DivePilot-Grounding")
                if (apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer $apiKey")
                }
                val nextUrl = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    when {
                        resp.code in setOf(301, 302, 307, 308) -> {
                            val location = resp.header("Location").orEmpty()
                            val next = try {
                                java.net.URI(currentUrl).resolve(location).toString()
                            } catch (_: Exception) {
                                ""
                            }
                            val hopRejection = if (next.isBlank()) "bad_redirect"
                                else HostAllowlist.rejectionReason(next, setOf(configuredHost))
                            if (hopRejection != null || hops >= 3) {
                                lastBlockReason =
                                    hopRejection ?: "too_many_redirects"
                                null
                            } else {
                                next
                            }
                        }
                        resp.code !in 200..299 -> null
                        else -> {
                            val raw = resp.body?.string().orEmpty()
                            val msg = JSONObject(raw).optJSONArray("choices")
                                ?.optJSONObject(0)
                                ?.optJSONObject("message")
                                ?: return@use null
                            val content = when (val c = msg.opt("content")) {
                                is String -> c
                                is JSONArray -> buildString {
                                    for (i in 0 until c.length()) {
                                        c.optJSONObject(i)?.optString("text", "")
                                            ?.let { append(it) }
                                    }
                                }
                                else -> ""
                            }
                            val parsed = GroundingParser.parsePoint(content)
                            if (parsed != null) {
                                result = parsed.copy(
                                    elapsedMs = System.currentTimeMillis() - t0
                                )
                            }
                            null
                        }
                    }
                }
                if (nextUrl == null) break
                currentUrl = nextUrl
                hops++
            }
            result
        } catch (_: Exception) {
            null
        }
    }
}
