package com.farid.divepilot

import android.graphics.Bitmap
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

class ModelException(message: String, val httpCode: Int = 0) : Exception(message)

data class ModelLane(val label: String, val baseUrl: String, val model: String, val apiKey: String)

object FailoverPolicy {
    /** Cooldown after a lane failure; 0 = do not retry other lanes for this error. */
    fun cooldownMs(httpCode: Int): Long = when (httpCode) {
        429 -> 10 * 60_000L
        401, 403, 404 -> 60 * 60_000L
        in 500..599 -> 2 * 60_000L
        0 -> 60_000L // network / unparseable reply
        else -> 5 * 60_000L
    }
    fun shouldFailover(httpCode: Int): Boolean = true // 400 is often provider/model-specific
}

object ModelClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val testHttpClient = httpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var activeCall: Call? = null
    private val cooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun keyFingerprint(apiKey: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
        return buildString(12) {
            for (i in 0 until 6) append("%02x".format(digest[i]))
        }
    }

    private fun laneId(lane: ModelLane) =
        "${lane.baseUrl}|${lane.model}|${keyFingerprint(lane.apiKey)}"

    /**
     * Try lanes in order; on limit/auth/model/server/network failure cool that
     * lane down and switch to the next provider/model/key automatically.
     * Pass jpegBase64 = null for the fast text-only accessibility lane.
     */
    fun nextActionWithFailover(
        lanes: List<ModelLane>, goal: String, history: List<String>,
        screenText: String, jpegBase64: String?,
        log: (String) -> Unit, isStopped: () -> Boolean
    ): AgentAction {
        if (lanes.isEmpty()) throw ModelException("কোনো API key নেই — Gemini/Groq/OpenRouter key বসান")
        val now = System.currentTimeMillis()
        val ordered = lanes.sortedBy { if ((cooldownUntil[laneId(it)] ?: 0L) > now) 1 else 0 }
        var lastError: Exception? = null
        for ((index, lane) in ordered.withIndex()) {
            if (isStopped()) throw ModelException("থামানো হয়েছে")
            try {
                val action = nextAction(lane.baseUrl, lane.apiKey, lane.model, goal, history, screenText, jpegBase64)
                if (index > 0) log("✅ Failover সফল: ${lane.label}")
                return action
            } catch (e: ModelException) {
                if (isStopped()) throw e
                lastError = e
                if (!FailoverPolicy.shouldFailover(e.httpCode)) throw e
                cooldownUntil[laneId(lane)] = System.currentTimeMillis() + FailoverPolicy.cooldownMs(e.httpCode)
                val next = ordered.getOrNull(index + 1)
                if (next != null) log("🔀 ${lane.label} ব্যর্থ (${e.message}) — ${next.label}-এ যাচ্ছি")
            } catch (e: Exception) {
                if (isStopped()) throw e
                lastError = e
                cooldownUntil[laneId(lane)] = System.currentTimeMillis() + FailoverPolicy.cooldownMs(0)
                val next = ordered.getOrNull(index + 1)
                if (next != null) log("🔀 ${lane.label} ব্যর্থ (${e.message}) — ${next.label}-এ যাচ্ছি")
            }
        }
        throw ModelException("সব provider/model ব্যর্থ — শেষ error: ${lastError?.message}")
    }

    /** Interrupt a hung model call immediately (STOP). */
    fun cancelActive() {
        try { activeCall?.cancel() } catch (_: Exception) {}
    }

    fun screenshotBase64(bitmap: Bitmap): String {
        val maxW = 540
        val scaled = if (bitmap.width > maxW) {
            val h = (bitmap.height.toFloat() * maxW / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxW, h, true)
        } else bitmap
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 50, out)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun systemPrompt(): String = """
You are DivePilot, an Android phone agent. Coordinates x and y are 0..1000, origin top-left. Reply with ONE JSON object only, no prose, no code fence:
{"action":"tap|long_press|type|enter|swipe|scroll_down|scroll_up|back|home|wait|done|ask|need_screenshot","x":0,"y":0,"x2":0,"y2":0,"text":"","reason":"short Bengali reason","sensitive":false,"confidence":0.9}
Rules:
- tap/long_press: x,y = centre of the exact element to touch.
- type: first tap the field in an earlier step; when the keyboard is open and field focused, use type with text. Include x,y of the field if visible.
- swipe: x,y start, x2,y2 end. scroll_down/scroll_up need no coordinates.
- done: goal achieved; reason says what was achieved in Bengali.
- ask: you are stuck or need the user's decision; reason is the question in Bengali.
- need_screenshot: only when no screenshot was attached and the Screen elements list is insufficient to pick the right element.
- sensitive=true for anything involving money, sending/posting, deleting, login, password/OTP, installing, granting permission.
- Never type passwords or OTPs yourself; use ask.
- If a loading spinner is visible, wait.
- Prefer the smallest safe next step. Do not repeat a tap that clearly already worked.
- "Screen elements" lists real elements as [button @ x,y] label / [input @ x,y] label with exact 0..1000 centres. Always copy listed x,y exactly instead of estimating.
- enter: submit/search from keyboard (IME action). Use after type when a search/send key is needed; sensitive sends still gate.
- If the needed app is not on screen, tap its icon if listed/visible; otherwise scroll or use back/home to find it. Never say done unless the goal is visibly achieved.
""".trimIndent()

    /** Blocking call; run on a background thread. */
    fun nextAction(
        baseUrl: String, apiKey: String, model: String,
        goal: String, history: List<String>, screenText: String, jpegBase64: String?
    ): AgentAction {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val userText = buildString {
            append("Goal: ").append(goal).append("\n")
            if (history.isNotEmpty()) {
                append("Steps already done:\n")
                history.takeLast(12).forEach { append("- ").append(it).append("\n") }
            }
            if (screenText.isNotBlank()) {
                append("Screen elements (accessibility, exact centres):\n")
                append(screenText.take(6000)).append("\n")
            }
            if (jpegBase64 != null) {
                append("Screenshot attached. Reply with the single JSON action now.")
            } else {
                append("Fast text-only mode (no screenshot). Use Screen elements above, or reply need_screenshot if visual info is required. Reply with the single JSON action now.")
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
        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", 280)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system"); put("content", systemPrompt())
                })
                put(JSONObject().apply {
                    put("role", "user"); put("content", userContent)
                })
            })
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonMediaType))
            .header("X-Title", "DivePilot")
        if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
        val call = httpClient.newCall(reqBuilder.build())
        activeCall = call
        try {
            call.execute().use { resp ->
                val code = resp.code
                val text = resp.body?.string() ?: ""
                if (code !in 200..299) {
                    val hint = when (code) {
                        401, 403 -> "API key ঠিক নেই বা অনুমতি নেই"
                        404 -> "model পাওয়া যায়নি — model নাম চেক করুন"
                        429 -> "free limit শেষ/ব্যস্ত — একটু পরে বা অন্য preset"
                        else -> "provider error"
                    }
                    throw ModelException("$hint (HTTP $code)", code)
                }
                val message = JSONObject(text)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message")
                val content = when (val c = message.opt("content")) {
                    is String -> c
                    is JSONArray -> buildString {
                        for (i in 0 until c.length()) {
                            val part = c.optJSONObject(i) ?: continue
                            append(part.optString("text", ""))
                        }
                    }
                    else -> ""
                }
                return ActionParser.parse(content)
                    ?: throw ModelException("Model-এর উত্তর বোঝা যায়নি: ${content.take(120)}")
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    /** Tiny key/model check without a screenshot. Blocking. */
    fun testConnection(baseUrl: String, apiKey: String, model: String): String {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val body = JSONObject().apply {
            put("model", model); put("temperature", 0); put("max_tokens", 5)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user"); put("content", "Reply OK")
            }))
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonMediaType))
        if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
        testHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val text = resp.body?.string() ?: ""
            if (code in 200..299) return "✅ Model কাজ করছে"
            return "❌ HTTP $code — ${text.take(160)}"
        }
    }
}
