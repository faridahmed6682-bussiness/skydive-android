package com.farid.divepilot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Optional HTTP client for self-hosted microsoft/OmniParser v2 servers.
 * Used as a visual fallback ONLY when Accessibility returns sparse elements
 * (games, Flutter/Canvas apps, custom WebViews).
 *
 * Expected endpoint: POST <serverUrl>/parse/ with {"base64_image": "..."}
 * Expected response: {"parsed_content_list": [{"bbox":[x1,y1,x2,y2], "content":"...", "type":"icon|text"}]}
 * (bbox may be normalized 0..1 floats or 0..1000 ints).
 */
object OmniParserClient {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        // Redirects are followed manually with an allowlist re-check per
        // hop: an auto-redirect could bounce the screenshot POST to a
        // host the user never configured.
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun parseEndpoint(serverUrl: String): String {
        val clean = serverUrl.trim().trimEnd('/')
        if (clean.isBlank()) return ""
        return if (clean.endsWith("/parse")) "$clean/" else "$clean/parse/"
    }

    /** Last allowlist rejection reason, for surfacing in the engine log. */
    @Volatile var lastBlockReason: String? = null
        private set

    fun clearBlockReason() {
        lastBlockReason = null
    }

    /** Calls OmniParser server; returns visual ScreenElements (v1, v2, ...) or emptyList on error. */
    fun parseScreenshot(serverUrl: String, jpegBase64: String): List<ScreenElement> {
        val url = parseEndpoint(serverUrl)
        if (url.isBlank() || jpegBase64.isBlank()) return emptyList()
        // Deny-default host allowlist: the exact host the user configured
        // (HTTPS, or HTTP for an exact localhost/LAN self-hosted box);
        // credentials and non-configured private IPs are refused. The
        // rejection is surfaced via [lastBlockReason], never silent.
        val configured = HostAllowlist.configuredHost(serverUrl)
        val rejection = if (configured == null) "bad_url"
            else HostAllowlist.rejectionReason(url, setOf(configured))
        lastBlockReason = rejection
        if (rejection != null) return emptyList()
        val configuredHost: String = configured ?: return emptyList()
        return try {
            val escaped = jpegBase64.replace("\\", "\\\\").replace("\"", "\\\"")
            val payload = "{\"base64_image\":\"$escaped\"}"
            var currentUrl = url
            var hops = 0
            var result: List<ScreenElement>? = null
            while (result == null) {
                val req = Request.Builder()
                    .url(currentUrl)
                    .post(payload.toRequestBody(jsonType))
                    .build()
                val outcome = client.newCall(req).execute().use { res ->
                    if (res.code in setOf(301, 302, 307, 308)) {
                        val location = res.header("Location").orEmpty()
                        val next = try {
                            java.net.URI(currentUrl).resolve(location).toString()
                        } catch (_: Exception) {
                            ""
                        }
                        // Re-check the redirect target against the same
                        // exact configured host before resending anything.
                        val hopRejection = if (next.isBlank()) "bad_redirect"
                            else HostAllowlist.rejectionReason(next, setOf(configuredHost))
                        if (hopRejection != null || hops >= 3) {
                            lastBlockReason = hopRejection ?: "too_many_redirects"
                            null
                        } else {
                            next
                        }
                    } else if (!res.isSuccessful) {
                        ""
                    } else {
                        parseResponse(res.body?.string().orEmpty())
                    }
                }
                when (outcome) {
                    is List<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        result = outcome as List<ScreenElement>
                    }
                    is String -> {
                        if (outcome.isEmpty()) result = emptyList()
                        else {
                            currentUrl = outcome
                            hops++
                        }
                    }
                    else -> result = emptyList()
                }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Pure Kotlin parser (no org.json dependency) so it runs identically on Android and JVM tests. */
    fun parseResponse(jsonBody: String, limit: Int = 50): List<ScreenElement> {
        return try {
            val objRegex = Regex("\\{[^{}]*\"bbox\"\\s*:\\s*\\[[^\\]]+][^{}]*}")
            // Signed values: a partially offscreen box may carry negative
            // left/top; it is clipped below, never misread as positive.
            val bboxRegex = Regex("\"bbox\"\\s*:\\s*\\[\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)")
            val out = ArrayList<ScreenElement>()
            for (match in objRegex.findAll(jsonBody)) {
                // Collect extra candidates; dedupe/cap below trims to [limit].
                if (out.size >= limit.coerceAtLeast(1) * 3) break
                val chunk = match.value
                val bm = bboxRegex.find(chunk) ?: continue
                val rawL = bm.groupValues[1].toDoubleOrNull() ?: continue
                val rawT = bm.groupValues[2].toDoubleOrNull() ?: continue
                val rawR = bm.groupValues[3].toDoubleOrNull() ?: continue
                val rawB = bm.groupValues[4].toDoubleOrNull() ?: continue
                if (rawR <= rawL || rawB <= rawT) continue
                val isNormalized = rawR <= 1.01 && rawB <= 1.01 &&
                    rawL >= -1.01 && rawT >= -1.01
                val scale = if (isNormalized) 1000.0 else 1.0
                val scaledL = rawL * scale
                val scaledT = rawT * scale
                val scaledR = rawR * scale
                val scaledB = rawB * scale
                // Fully offscreen boxes are dropped; partially offscreen
                // boxes are clipped to their visible part by dedupeAndCap.
                // A box wildly larger than the screen is not a control.
                if (scaledR <= 0.0 || scaledB <= 0.0 ||
                    scaledL >= 1000.0 || scaledT >= 1000.0 ||
                    scaledR - scaledL > 1200.0 || scaledB - scaledT > 1200.0
                ) continue
                val left = scaledL.toInt()
                val top = scaledT.toInt()
                val right = scaledR.toInt()
                val bottom = scaledB.toInt()
                if (right <= left || bottom <= top) continue
                val cx = (left + right) / 2
                val cy = (top + bottom) / 2
                val rawType = (ActionParser.stringField(chunk, "type") ?: "icon").lowercase()
                val kind = if ("text" in rawType) "text" else "button"
                val content = (ActionParser.stringField(chunk, "content")
                    ?: ActionParser.stringField(chunk, "label")
                    ?: "").trim().take(60)
                val id = "v${out.size + 1}"
                out.add(
                    ScreenElement(
                        id = id,
                        kind = kind,
                        label = content,
                        cx = cx,
                        cy = cy,
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                        resId = "omniparser"
                    )
                )
            }
            // OmniParser often emits icon+text duplicates for one control.
            OmniGroundingValidator.dedupeAndCap(out, limit)
                .mapIndexed { idx, el -> el.copy(id = "v${idx + 1}") }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
