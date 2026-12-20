package com.farid.divepilot

import android.graphics.Bitmap
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class ModelException(message: String, val httpCode: Int = 0) : Exception(message)

object ModelClient {
    @Volatile private var activeConn: HttpURLConnection? = null

    /** Interrupt a hung model call immediately (STOP). */
    fun cancelActive() {
        try { activeConn?.disconnect() } catch (e: Exception) {}
    }

    fun screenshotBase64(bitmap: Bitmap): String {
        val maxW = 900
        val scaled = if (bitmap.width > maxW) {
            val h = (bitmap.height.toFloat() * maxW / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxW, h, true)
        } else bitmap
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun systemPrompt(): String = """
You are DivePilot, an Android phone agent. You see one screenshot (with a coordinate grid feel: x and y are 0..1000, origin top-left) and a user goal in Bengali or English. Reply with ONE JSON object only, no prose, no code fence:
{"action":"tap|long_press|type|swipe|scroll_down|scroll_up|back|home|wait|done|ask","x":0,"y":0,"x2":0,"y2":0,"text":"","reason":"short Bengali reason","sensitive":false,"confidence":0.9}
Rules:
- tap/long_press: x,y = centre of the exact element to touch.
- type: first tap the field in an earlier step; when the keyboard is open and field focused, use type with text. Include x,y of the field if visible.
- swipe: x,y start, x2,y2 end. scroll_down/scroll_up need no coordinates.
- done: goal achieved; reason says what was achieved in Bengali.
- ask: you are stuck or need the user's decision; reason is the question in Bengali.
- sensitive=true for anything involving money, sending/posting, deleting, login, password/OTP, installing, granting permission.
- Never type passwords or OTPs yourself; use ask.
- If a loading spinner is visible, wait.
- Prefer the smallest safe next step. Do not repeat a tap that clearly already worked.
""".trimIndent()

    /** Blocking call; run on a background thread. */
    fun nextAction(
        baseUrl: String, apiKey: String, model: String,
        goal: String, history: List<String>, screenText: String, jpegBase64: String
    ): AgentAction {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val userText = buildString {
            append("Goal: ").append(goal).append("\n")
            if (history.isNotEmpty()) {
                append("Steps already done:\n")
                history.takeLast(12).forEach { append("- ").append(it).append("\n") }
            }
            if (screenText.isNotBlank()) {
                append("Visible text on screen (accessibility):\n")
                append(screenText.take(2500)).append("\n")
            }
            append("Screenshot attached. Reply with the single JSON action now.")
        }
        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", 900)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system"); put("content", systemPrompt())
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply { put("type", "text"); put("text", userText) })
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply {
                                put("url", "data:image/jpeg;base64,$jpegBase64")
                            })
                        })
                    })
                })
            })
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30_000
            readTimeout = 90_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("X-Title", "DivePilot")
        }
        activeConn = conn
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                val hint = when (code) {
                    401, 403 -> "API key ঠিক নেই বা অনুমতি নেই"
                    404 -> "model পাওয়া যায়নি — model নাম চেক করুন"
                    429 -> "free limit শেষ/ব্যস্ত — একটু পরে বা অন্য preset"
                    else -> "provider error"
                }
                throw ModelException("$hint (HTTP $code)", code)
            }
            val content = JSONObject(text)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "")
            return ActionParser.parse(content)
                ?: throw ModelException("Model-এর উত্তর বোঝা যায়নি: ${content.take(120)}")
        } finally {
            if (activeConn === conn) activeConn = null
            conn.disconnect()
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
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 20_000; readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText() ?: ""
            if (code in 200..299) return "✅ Model কাজ করছে"
            return "❌ HTTP $code — ${text.take(160)}"
        } finally { conn.disconnect() }
    }
}
