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
 * minted automatically via POST /api/auth/visitor-session when the app
 * opens — no code or token entry. Completions go to POST /api/free/chat/completions
 * with model "free:<laneId>" and the x-nexus-pairing header.
 */
object ServerFreeClient {
    const val DEFAULT_BASE = "https://website-builder-agent-1vp3.onrender.com/api/free"

    /** laneId -> (label, priority). Direct vision lanes first, server backup next, caution last. */
    val lanes: List<Triple<String, String, Int>> = listOf(
        Triple("zai", "Server Z.ai GLM", 60),
        Triple("freeai", "Server FreeAI", 61),
        Triple("bazaarlink", "Server BazaarLink", 62),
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

    /**
     * Direct connection, no code/token entry: the server mints a
     * non-owner visitor pairing (POST /api/auth/visitor-session).
     * Free-lane keys stay on the server; this pairing only spends
     * the visitor free-tier caps, never owner access.
     * Blocking; run on a background thread. Returns pairingId or throws.
     */
    fun autoPair(base: String): String {
        val req = Request.Builder()
            .url(originOf(base) + "/api/auth/visitor-session")
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (resp.code !in 200..299) {
                throw ModelException(
                    if (resp.code == 429) "Server ব্যস্ত — একটু পরে আবার চেষ্টা হবে"
                    else "Server connect ব্যর্থ (HTTP ${resp.code})", resp.code
                )
            }
            val json = JSONObject(text)
            // Visitor mint must never hand back owner access.
            if (json.optBoolean("isOwner", false)) {
                throw ModelException("Server owner pairing দিয়েছে — নিরাপত্তার জন্য নেওয়া হলো না")
            }
            val id = json.optString("pairingId")
            if (id.isBlank()) throw ModelException("Server pairing id দেয়নি")
            return id
        }
    }

    /**
     * Validate a stored pairing: Triple(registered, revoked, isOwner),
     * or null when the server cannot be reached (keep the pairing).
     * Blocking; run on a background thread.
     */
    fun checkPairing(base: String, pairingId: String): Triple<Boolean, Boolean, Boolean>? {
        return try {
            val req = Request.Builder()
                .url(originOf(base) + "/api/auth/me")
                .header("x-nexus-pairing", pairingId)
                .get().build()
            http.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return null
                val json = JSONObject(resp.body?.string() ?: "")
                Triple(
                    json.optBoolean("registered", false),
                    json.optBoolean("revoked", false),
                    json.optBoolean("isOwner", false)
                )
            }
        } catch (_: Exception) { null }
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
