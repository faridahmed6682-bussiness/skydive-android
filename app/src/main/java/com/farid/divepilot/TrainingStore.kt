package com.farid.divepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.util.Base64

data class LearnedSpot(
    val pkg: String, val label: String, val x: Int, val y: Int, var count: Int = 1
)

/** Privacy filter: never record secrets/private text. Pure + testable. */
object TrainingPrivacy {
    private val blocked = listOf(
        "password", "otp", "pin", "cvv", "secret", "verification code",
        "পাসওয়ার্ড", "কোড", "বিকাশ", "নগদ", "bank", "card number"
    )
    fun isSafeLabel(label: String): Boolean {
        val l = label.trim()
        if (l.length < 2 || l.length > 60) return false
        val low = l.lowercase()
        if (blocked.any { it in low }) return false
        // Long digit runs (phone/OTP/account) are private.
        if (Regex("\\d{5,}").containsMatchIn(l)) return false
        // Email-like text is private.
        if ("@" in l && "." in l) return false
        return true
    }
}

/**
 * Training mode store: learned element locations per app (label + normalized
 * centre + count) and screen-structure snapshots (labels only, no screenshot
 * image, no typed text). Saved in-app; optional GitHub upload by user token.
 */
class TrainingStore(context: Context) {
    private val file = File(context.filesDir, "divepilot-training.json")
    private val spots = LinkedHashMap<String, LearnedSpot>()
    private val screens = ArrayList<String>()

    init { load() }

    @Synchronized fun record(pkg: String, label: String, x: Int, y: Int) {
        if (pkg.isBlank() || pkg == "com.farid.divepilot") return
        if (!TrainingPrivacy.isSafeLabel(label)) return
        if (x !in 0..1000 || y !in 0..1000) return
        val key = "$pkg|${label.lowercase()}"
        val existing = spots[key]
        if (existing != null) {
            existing.count++
            spots[key] = existing.copy(x = x, y = y)
        } else {
            if (spots.size >= 2000) return
            spots[key] = LearnedSpot(pkg, label.trim(), x, y)
        }
        save()
    }

    @Synchronized fun recordScreen(pkg: String, elements: String) {
        if (pkg.isBlank() || pkg == "com.farid.divepilot") return
        val safe = elements.lines()
            .filter { TrainingPrivacy.isSafeLabel(it.substringAfter("] ").trim()) }
            .take(60).joinToString("\n")
        if (safe.isBlank()) return
        val entry = "[$pkg]\n$safe"
        if (screens.lastOrNull() == entry) return
        screens.add(entry)
        while (screens.size > 100) screens.removeAt(0)
        save()
    }

    @Synchronized fun spotsFor(pkg: String): List<LearnedSpot> =
        spots.values.filter { it.pkg == pkg }.sortedByDescending { it.count }

    @Synchronized fun summary(): String {
        val apps = spots.values.map { it.pkg }.distinct().size
        return "Training: ${spots.size}টা জায়গা, ${apps}টা app, ${screens.size}টা screen snapshot"
    }

    @Synchronized fun clear() { spots.clear(); screens.clear(); save(force = true) }

    @Synchronized fun exportJson(): String {
        val arr = JSONArray()
        for (s in spots.values) arr.put(JSONObject().apply {
            put("package", s.pkg); put("label", s.label)
            put("x", s.x); put("y", s.y); put("count", s.count)
        })
        return JSONObject().apply {
            put("app", "DivePilot training")
            put("note", "Element labels + normalized centres only. No passwords/OTP/private text/screenshots.")
            put("spots", arr)
            put("screens", JSONArray(screens))
        }.toString(2)
    }

    /** Optional GitHub upload (Contents API). Token is user-entered, encrypted at rest. */
    fun uploadToGitHub(repo: String, token: String): String {
        val cleanRepo = repo.trim().removePrefix("https://github.com/").trim('/')
        require(cleanRepo.count { it == '/' } == 1) { "repo লিখুন owner/name আকারে" }
        val path = "training/divepilot-training.json"
        val api = "https://api.github.com/repos/$cleanRepo/contents/$path"
        var sha: String? = null
        val get = (URL(api).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            connectTimeout = 20_000; readTimeout = 30_000
        }
        try {
            if (get.responseCode == 200) {
                sha = JSONObject(get.inputStream.bufferedReader().readText()).optString("sha")
                    .takeIf { it.isNotBlank() }
            }
        } finally { get.disconnect() }
        val body = JSONObject().apply {
            put("message", "DivePilot training data update")
            put("content", Base64.encodeToString(exportJson().toByteArray(), Base64.NO_WRAP))
            if (sha != null) put("sha", sha)
        }
        val put = (URL(api).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"; doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Content-Type", "application/json")
            connectTimeout = 20_000; readTimeout = 30_000
        }
        try {
            put.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = put.responseCode
            if (code !in 200..299) {
                val err = put.errorStream?.bufferedReader()?.readText()?.take(160) ?: ""
                throw Exception("GitHub HTTP $code $err")
            }
            return "✅ GitHub-এ training save হয়েছে: $cleanRepo/$path"
        } finally { put.disconnect() }
    }

    @Volatile private var lastSaveMs = 0L
    @Volatile private var flushScheduled = false

    @Synchronized private fun save(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveMs < 2000) {
            scheduleFlush()
            return
        }
        writeNow(now)
    }

    private fun writeNow(now: Long = System.currentTimeMillis()) {
        lastSaveMs = now
        flushScheduled = false
        try { file.writeText(exportJson()) } catch (_: Exception) {}
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        Thread {
            try { Thread.sleep(2100) } catch (_: InterruptedException) { return@Thread }
            flushIfDirty()
        }.apply { isDaemon = true; start() }
    }

    @Synchronized private fun flushIfDirty() {
        if (flushScheduled) writeNow()
    }

    companion object {
        @Volatile private var instance: TrainingStore? = null
        fun get(context: Context): TrainingStore =
            instance ?: synchronized(this) {
                instance ?: TrainingStore(context.applicationContext).also { instance = it }
            }
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("spots") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val spot = LearnedSpot(
                    o.optString("package"), o.optString("label"),
                    o.optInt("x"), o.optInt("y"), o.optInt("count", 1)
                )
                if (TrainingPrivacy.isSafeLabel(spot.label)) {
                    spots["${spot.pkg}|${spot.label.lowercase()}"] = spot
                }
            }
            val scr = root.optJSONArray("screens") ?: JSONArray()
            for (i in 0 until scr.length()) scr.optString(i).takeIf { it.isNotBlank() }
                ?.let { screens.add(it) }
        } catch (_: Exception) {}
    }
}
