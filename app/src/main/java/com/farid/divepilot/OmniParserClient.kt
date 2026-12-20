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
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun parseEndpoint(serverUrl: String): String {
        val clean = serverUrl.trim().trimEnd('/')
        if (clean.isBlank()) return ""
        return if (clean.endsWith("/parse")) "$clean/" else "$clean/parse/"
    }

    /** Calls OmniParser server; returns visual ScreenElements (v1, v2, ...) or emptyList on error. */
    fun parseScreenshot(serverUrl: String, jpegBase64: String): List<ScreenElement> {
        val url = parseEndpoint(serverUrl)
        if (url.isBlank() || jpegBase64.isBlank()) return emptyList()
        if (!url.startsWith("https://") && !url.startsWith("http://")) return emptyList()
        return try {
            val escaped = jpegBase64.replace("\\", "\\\\").replace("\"", "\\\"")
            val payload = "{\"base64_image\":\"$escaped\"}"
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonType))
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                val body = res.body?.string().orEmpty()
                parseResponse(body)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Pure Kotlin parser (no org.json dependency) so it runs identically on Android and JVM tests. */
    fun parseResponse(jsonBody: String, limit: Int = 50): List<ScreenElement> {
        return try {
            val objRegex = Regex("\\{[^{}]*\"bbox\"\\s*:\\s*\\[[^\\]]+][^{}]*}")
            val bboxRegex = Regex("\"bbox\"\\s*:\\s*\\[\\s*([0-9.]+)\\s*,\\s*([0-9.]+)\\s*,\\s*([0-9.]+)\\s*,\\s*([0-9.]+)")
            val out = ArrayList<ScreenElement>()
            for (match in objRegex.findAll(jsonBody)) {
                if (out.size >= limit) break
                val chunk = match.value
                val bm = bboxRegex.find(chunk) ?: continue
                val rawL = bm.groupValues[1].toDoubleOrNull() ?: continue
                val rawT = bm.groupValues[2].toDoubleOrNull() ?: continue
                val rawR = bm.groupValues[3].toDoubleOrNull() ?: continue
                val rawB = bm.groupValues[4].toDoubleOrNull() ?: continue
                if (rawL < 0 || rawT < 0 || rawR <= rawL || rawB <= rawT) continue
                val isNormalized = rawR <= 1.01 && rawB <= 1.01
                val scale = if (isNormalized) 1000.0 else 1.0
                val left = (rawL * scale).toInt().coerceIn(0, 1000)
                val top = (rawT * scale).toInt().coerceIn(0, 1000)
                val right = (rawR * scale).toInt().coerceIn(0, 1000)
                val bottom = (rawB * scale).toInt().coerceIn(0, 1000)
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
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
