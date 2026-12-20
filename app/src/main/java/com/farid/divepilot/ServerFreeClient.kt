package com.farid.divepilot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Website Builder server free lanes: provider keys stay on the server
 * (Render env) and never reach this app. DivePilot only holds its own
 * pairing id (a credential — stored Keystore-encrypted, never logged),
 * minted once via POST /api/auth/pair with the server token the user
 * types in-app. Completions go to POST /api/free/chat/completions
 * with model "free:<laneId>" and the x-nexus-pairing header.
 */
object ServerFreeClient {
    const val DEFAULT_BASE = "https://website-builder-agent-1vp3.onrender.com/api/free"

    /** laneId -> (label, priority). Caution lanes (train on prompts) last. */
    val lanes: List<Triple<String, String, Int>> = listOf(
        Triple("zai", "Server Z.ai GLM", 11),
        Triple("freeai", "Server FreeAI", 21),
        Triple("bazaarlink", "Server BazaarLink", 48),
        Triple("aihorde", "Server AI Horde", 91),
        Triple("sealion", "Server SEA-LION", 98),
        Triple("kilo", "Server Kilo (সতর্ক)", 204),
        Triple("xkiro", "Server xKiro (সতর্ক)", 205),
        Triple("agnes", "Server Agnes (সতর্ক)", 206),
        Triple("nara", "Server NaraRouter (সতর্ক)", 207)
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS) // Render free tier wake-up
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    fun originOf(base: String): String =
        base.trim().trimEnd('/').removeSuffix("/api/free")

    /** Wake the Render free-tier server (sleeps after idle). Fire-and-forget. */
    fun wake(base: String) {
        Thread {
            try {
                val req = Request.Builder()
                    .url(originOf(base) + "/api/free-tier/status").get().build()
                http.newCall(req).execute().use { it.body?.string() }
            } catch (_: Exception) { /* wake is best-effort */ }
        }.start()
    }

    /** Blocking; run on a background thread. Returns pairingId or throws. */
    fun pair(base: String, serverToken: String): String {
        val v=serverToken.trim(); val body=JSONObject().put(if(v.matches(Regex("\\d{6}")))"code" else "token", v).toString()
        val req = Request.Builder()
            .url(originOf(base) + "/api/auth/pair")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (resp.code !in 200..299) {
                throw ModelException(
                    if (resp.code == 401) "Pairing code ঠিক নেই / মেয়াদ শেষ"
                    else "Pairing ব্যর্থ (HTTP ${resp.code})", resp.code
                )
            }
            val id = JSONObject(text).optString("pairingId")
            if (id.isBlank()) throw ModelException("Server pairing id দেয়নি")
            return id
        }
    }
}
