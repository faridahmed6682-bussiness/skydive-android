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

class ModelException(message: String, val httpCode: Int = 0) : Exception(message)

data class ModelLane(val label: String, val baseUrl: String, val model: String, val apiKey: String)

data class LaneHealth(
    val label: String,
    val model: String,
    val baseUrl: String,
    val latencyMs: Long?,
    val cooldownSec: Long
)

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

    /** Prevent double "/chat/completions/chat/completions" when users paste the full endpoint. */
    fun chatCompletionsUrl(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return if (clean.endsWith("/chat/completions", ignoreCase = true)) clean
        else "$clean/chat/completions"
    }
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
    private val laneLatencyMs = java.util.concurrent.ConcurrentHashMap<String, Double>()

    private fun recordLatency(id: String, ms: Long) {
        val sample = ms.coerceAtLeast(1L).toDouble()
        laneLatencyMs.compute(id) { _, prev ->
            if (prev == null) sample else prev * 0.6 + sample * 0.4
        }
    }

    private fun laneScore(id: String): Double = laneLatencyMs[id] ?: 1200.0

    fun laneSnapshot(lanes: List<ModelLane>): List<LaneHealth> {
        val now = System.currentTimeMillis()
        return lanes.map { lane ->
            val id = laneId(lane)
            val measured = laneLatencyMs[id]?.toLong()
            val coolRem = ((cooldownUntil[id] ?: 0L) - now).coerceAtLeast(0L) / 1000L
            LaneHealth(
                label = lane.label,
                model = lane.model,
                baseUrl = lane.baseUrl,
                latencyMs = measured,
                cooldownSec = coolRem
            )
        }.sortedWith(
            compareBy<LaneHealth> { if (it.cooldownSec > 0L) 1 else 0 }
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

    private fun laneId(lane: ModelLane) =
        "${lane.baseUrl}|${lane.model}|${keyFingerprint(lane.apiKey)}"

    /**
     * Try lanes in order (healthy + fastest measured latency first); on failure
     * cool that lane down and switch to the next provider/model/key automatically.
     * Pass jpegBase64 = null for the fast text-only accessibility lane.
     */
    fun nextActionWithFailover(
        lanes: List<ModelLane>, goal: String, history: List<String>,
        screenText: String, jpegBase64: String?,
        log: (String) -> Unit, isStopped: () -> Boolean,
        onTiming: (String, Long) -> Unit = { _, _ -> },
        tokenSaver: Boolean = true
    ): AgentAction {
        if (lanes.isEmpty()) throw ModelException("কোনো API key নেই — Gemini/Groq/OpenRouter key বসান")
        val now = System.currentTimeMillis()
        val ordered = lanes.sortedWith(
            compareBy<ModelLane> { if ((cooldownUntil[laneId(it)] ?: 0L) > now) 1 else 0 }
                .thenBy { laneScore(laneId(it)) }
        )
        var lastError: Exception? = null
        for ((index, lane) in ordered.withIndex()) {
            if (isStopped()) throw ModelException("থামানো হয়েছে")
            val id = laneId(lane)
            val t0 = System.currentTimeMillis()
            try {
                val action = nextAction(
                    lane.baseUrl, lane.apiKey, lane.model, goal, history, screenText, jpegBase64,
                    tokenSaver = tokenSaver
                )
                val elapsed = System.currentTimeMillis() - t0
                recordLatency(id, elapsed)
                onTiming(lane.label, elapsed)
                if (index > 0) log("✅ Failover সফল: ${lane.label} (${elapsed}ms)")
                return action
            } catch (e: ModelException) {
                if (isStopped()) throw e
                lastError = e
                if (!FailoverPolicy.shouldFailover(e.httpCode)) throw e
                cooldownUntil[id] = System.currentTimeMillis() + FailoverPolicy.cooldownMs(e.httpCode)
                val next = ordered.getOrNull(index + 1)
                if (next != null) log("🔀 ${lane.label} ব্যর্থ (${e.message}) — ${next.label}-এ যাচ্ছি")
            } catch (e: Exception) {
                if (isStopped()) throw e
                lastError = e
                cooldownUntil[id] = System.currentTimeMillis() + FailoverPolicy.cooldownMs(0)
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

    fun screenshotBase64(
        bitmap: Bitmap,
        marks: List<ScreenElement> = emptyList(),
        maxDetail: Boolean = false
    ): String {
        val maxW = if (maxDetail) 540 else 460
        val quality = if (maxDetail) 55 else 44
        val scaled = if (bitmap.width > maxW) {
            val h = (bitmap.height.toFloat() * maxW / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxW, h, true)
        } else bitmap
        val target = if (marks.isNotEmpty()) drawSetOfMarks(scaled, marks) else scaled
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (target !== scaled) target.recycle()
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** Draw numbered Set-of-Marks boxes matching ScreenElement IDs (e1 -> badge "1"). */
    private fun drawSetOfMarks(src: Bitmap, elements: List<ScreenElement>): Bitmap {
        val canvasBmp = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val canvas = Canvas(canvasBmp)
        val w = canvasBmp.width.toFloat()
        val h = canvasBmp.height.toFloat()
        val interactive = elements.filter {
            it.kind == "button" || it.kind == "input" || it.id.startsWith("v") || it.id.startsWith("o")
        }.take(45).ifEmpty { elements.take(30) }
        val btnStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC22D3EE"); style = Paint.Style.STROKE; strokeWidth = 2f
        }
        val inpStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCF59E0B"); style = Paint.Style.STROKE; strokeWidth = 2f
        }
        val visualStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC34D399"); style = Paint.Style.STROKE; strokeWidth = 2f
        }
        val ocrStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCA78BFA"); style = Paint.Style.STROKE; strokeWidth = 2f
        }
        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DC0B1220"); style = Paint.Style.FILL
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 18f; isFakeBoldText = true
        }
        for (el in interactive) {
            val l = el.left * w / 1000f
            val t = el.top * h / 1000f
            val r = el.right * w / 1000f
            val b = el.bottom * h / 1000f
            if (r - l < 4f || b - t < 4f) continue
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
            val bw = tw + 10f
            val bh = 22f
            val bx = l.coerceIn(0f, (w - bw).coerceAtLeast(0f))
            val by = t.coerceIn(0f, (h - bh).coerceAtLeast(0f))
            canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), 5f, 5f, badgeBg)
            canvas.drawText(num, bx + 5f, by + 16f, badgeText)
        }
        return canvasBmp
    }

    private fun systemPrompt(compact: Boolean): String = if (compact) """
DivePilot Android agent. Reply ONE JSON only (no prose/fence):
{"action":"tap|long_press|type|enter|swipe|scroll_down|scroll_up|back|home|wait|done|ask|takeover|need_screenshot","id":"e1","x":0,"y":0,"x2":0,"y2":0,"text":"","reason":"","sensitive":false,"confidence":0.9}
Elements: "id kind x,y label" (b=button,i=input,t=text,v=visual,o=ocr). Prefer "id" over x,y. Screenshot boxes: cyan/amber=e#, green=v#, violet=o#.
Rules: type only into focused field. [Reflection] NO_CHANGE=>try other element/scroll/back. Never enter password/OTP/PIN; use takeover for login/OTP/CAPTCHA/payment. sensitive=true for money/send/delete/install. done only when visibly complete; keep reason brief Bengali only for done/ask/takeover/tap. need_screenshot only in text-only mode if visual info needed.
""".trimIndent() else """
You are DivePilot, an Android phone agent. Coordinates x and y are 0..1000, origin top-left. Reply with ONE JSON object only, no prose, no code fence:
{"action":"tap|long_press|type|enter|swipe|scroll_down|scroll_up|back|home|wait|done|ask|takeover|need_screenshot","id":"e1","x":0,"y":0,"x2":0,"y2":0,"text":"","reason":"short Bengali reason","subgoal":"optional active sub-goal","sensitive":false,"confidence":0.9}
Rules:
- Screen elements look like [e1 button @ x,y] Label #resourceId (state). Visual fallback elements (OmniParser) look like [v1 button @ x,y] label. On-device OCR fallback elements look like [o1 text @ x,y] text #ocr. PREFER returning "id":"e1", "id":"v1", or "id":"o1"; fallback to x,y only for unmarked targets.
- When a screenshot is attached, cyan/amber numbered boxes match e# IDs (badge "3" = "e3"), green boxes match v# visual IDs, and violet boxes match o# OCR text IDs.
- Pay attention to [Reflection] notes in history — if NO_CHANGE happened, try a DIFFERENT control, scroll, or back instead of repeating the same tap.
- type: first tap the field in an earlier step; when focused, use type with text. Include id or x,y of the field if listed.
- swipe: x,y start, x2,y2 end. scroll_down/scroll_up need no coordinates.
- done: goal achieved; reason says what was achieved in Bengali.
- ask: you need the user's decision; reason is the question in Bengali.
- takeover: pause cleanly and hand control to the user for login, CAPTCHA, OTP, PIN, 2FA, or payment confirmation; reason tells the user in Bengali what to finish before tapping Resume.
- need_screenshot: only when no screenshot was attached and Screen elements are insufficient.
- sensitive=true for money, sending/posting, deleting, login, password/OTP, installing, granting permission.
- Never type passwords, PINs, or OTPs yourself; use takeover.
- enter: submit/search from keyboard (IME action). Use after type when needed; sensitive sends still gate.
- Never say done unless the goal is visibly achieved.
""".trimIndent()

    /** Blocking call; run on a background thread. */
    fun nextAction(
        baseUrl: String, apiKey: String, model: String,
        goal: String, history: List<String>, screenText: String, jpegBase64: String?,
        tokenSaver: Boolean = true
    ): AgentAction {
        val url = FailoverPolicy.chatCompletionsUrl(baseUrl)
        val sys = systemPrompt(tokenSaver)
        val userText = buildString {
            append("Goal: ").append(goal).append('\n')
            if (history.isNotEmpty()) {
                append(if (tokenSaver) "Done:\n" else "Steps already done:\n")
                val limit = if (tokenSaver) 7 else 12
                history.takeLast(limit).forEach { append("- ").append(it).append('\n') }
            }
            if (screenText.isNotBlank()) {
                append(if (tokenSaver) "UI:\n" else "Screen elements (accessibility, exact centres):\n")
                append(screenText.take(if (tokenSaver) 3400 else 6000)).append('\n')
            }
            if (jpegBase64 != null) {
                append(if (tokenSaver) "Image attached. JSON only." else "Screenshot attached. Reply with the single JSON action now.")
            } else {
                append(if (tokenSaver) "Text-only. Use UI or need_screenshot. JSON only." else "Fast text-only mode (no screenshot). Use Screen elements above, or reply need_screenshot if visual info is required. Reply with the single JSON action now.")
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
            put("max_tokens", if (tokenSaver) 260 else 380)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system"); put("content", sys)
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
                val root = JSONObject(text)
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
                // Track real API token usage when provided; fallback to char-based estimate.
                val usage = root.optJSONObject("usage")
                val estImg = if (jpegBase64 != null) 258L else 0L
                val promptTok = usage?.optLong("prompt_tokens", 0L)?.takeIf { it > 0L }
                    ?: (TokenTracker.estimateTokens(sys + userText) + estImg)
                val completionTok = usage?.optLong("completion_tokens", 0L)?.takeIf { it > 0L }
                    ?: TokenTracker.estimateTokens(content)
                TokenTracker.recordCall(promptTok, completionTok)
                if (tokenSaver) {
                    val verbosePromptTok = TokenTracker.estimateTokens(systemPrompt(false))
                    TokenTracker.recordSaved((verbosePromptTok - TokenTracker.estimateTokens(sys)).coerceAtLeast(0L))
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
        if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
        val t0 = System.currentTimeMillis()
        testHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val text = resp.body?.string() ?: ""
            val elapsed = System.currentTimeMillis() - t0
            if (code in 200..299) {
                recordLatency(laneId(ModelLane("", baseUrl, model, apiKey)), elapsed)
                return "✅ Model কাজ করছে (${elapsed}ms)"
            }
            return "❌ HTTP $code (${elapsed}ms) — ${text.take(160)}"
        }
    }
}
