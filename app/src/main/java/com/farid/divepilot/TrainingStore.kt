package com.farid.divepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.util.Base64

data class LearnedSpot(
    val pkg: String,
    val label: String,
    val x: Int,
    val y: Int,
    var count: Int = 1,
    val resId: String = "",
    val screenSig: String = "",
    var lastUsedMs: Long = 0L,
    var failCount: Int = 0
)

data class PendingLearnedSpot(
    val pkg: String,
    val label: String,
    val x: Int,
    val y: Int,
    val resId: String = "",
    val screenSig: String = ""
)

/**
 * Buffers candidate successful UI spots during an active task so failed/NO_CHANGE clicks
 * and wrong-tap -> Back detours are removed before committing on verified completion.
 */
class PendingSpotBuffer {
    private val candidates = ArrayList<PendingLearnedSpot>()

    fun recordCandidate(spot: PendingLearnedSpot) {
        if (spot.pkg.isBlank() || spot.pkg == "com.farid.divepilot") return
        if (!TrainingPrivacy.isSafeLabel(spot.label)) return
        if (spot.x !in 0..1000 || spot.y !in 0..1000) return
        candidates.add(spot)
    }

    /** Removes candidates added on or after a screen signature that Back returned to. */
    fun pruneBackTo(targetScreenSig: String, pkg: String = "", maxLookback: Int = 5): Int {
        if (targetScreenSig.isBlank() || candidates.isEmpty()) return 0
        val start = (candidates.size - maxLookback).coerceAtLeast(0)
        var matchIdx = -1
        for (i in candidates.size - 1 downTo start) {
            val c = candidates[i]
            val samePkg = pkg.isBlank() || c.pkg.isBlank() || c.pkg == pkg
            if (samePkg && c.screenSig.isNotBlank() &&
                c.screenSig.equals(targetScreenSig, ignoreCase = true)
            ) {
                matchIdx = i
                break
            }
        }
        if (matchIdx < 0) return 0
        val removed = candidates.size - matchIdx
        while (candidates.size > matchIdx) {
            candidates.removeAt(candidates.size - 1)
        }
        return removed
    }

    fun items(): List<PendingLearnedSpot> = candidates.toList()

    fun size(): Int = candidates.size

    fun clear() {
        candidates.clear()
    }

    fun commitTo(store: TrainingStore): Int {
        val toSave = candidates.toList()
        candidates.clear()
        for (s in toSave) {
            store.record(
                pkg = s.pkg,
                label = s.label,
                x = s.x,
                y = s.y,
                resId = s.resId,
                screenSig = s.screenSig
            )
        }
        return toSave.size
    }
}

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

/** Pure screen-context signature & matching so learned spots don't misfire on other screens. */
object TrainingContext {
    fun signature(elements: List<ScreenElement>): String {
        // Prioritize stable chrome/anchors (resIds, buttons/inputs, top/bottom bars) so scrolling feed text doesn't break screen recognition.
        val prioritized = elements.sortedBy { el ->
            when {
                el.resId.isNotBlank() -> 0
                el.kind == "button" || el.kind == "input" || el.cy <= 180 || el.cy >= 850 -> 1
                else -> 2
            }
        }
        val tokens = prioritized
            .mapNotNull { el ->
                val raw = el.resId.ifBlank { el.label }.trim().lowercase()
                if (raw.length in 2..28 && !Regex("\\d{3,}").containsMatchIn(raw) &&
                    TrainingPrivacy.isSafeLabel(raw)
                ) raw else null
            }
            .distinct()
            .take(5)
        return tokens.joinToString("|")
    }

    fun matchesScreen(spotSig: String, currentSig: String): Boolean {
        if (spotSig.isBlank() || currentSig.isBlank()) return true
        val a = spotSig.split('|').filter { it.isNotBlank() }.toSet()
        val b = currentSig.split('|').filter { it.isNotBlank() }.toSet()
        if (a.isEmpty() || b.isEmpty()) return true
        val overlap = a.intersect(b).size
        return overlap >= 2 || (a.size == 1 && overlap == 1)
    }

    fun overlapScore(spotSig: String, currentSig: String): Int {
        if (spotSig.isBlank() || currentSig.isBlank()) return 1
        return if (matchesScreen(spotSig, currentSig)) 3 else 0
    }

    fun goalRelevance(spot: LearnedSpot, goalQuery: String): Int {
        val q = goalQuery.trim().lowercase()
        if (q.isBlank()) return 0
        val hay = "${spot.label} ${spot.resId}".lowercase()
        val tokens = Regex("[\\p{L}\\p{N}_]{2,}").findAll(q).map { it.value }.toList()
        var score = 0
        for (tok in tokens) {
            if (tok in hay) score += if (spot.label.equals(tok, ignoreCase = true)) 3 else 1
        }
        return score
    }
}

/** Built-in Day-1 safe UI hints (labels/resource IDs only — no guessed coordinates or private data). */
object StarterTrainingPack {
    private val hints: Map<String, List<String>> = mapOf(
        "com.google.android.youtube" to listOf(
            "Search button (#menu_item_view / contentDesc 'Search')",
            "Search box (#search_edit_text) -> type query -> enter",
            "Bottom tabs: Home, Shorts, Subscriptions, You"
        ),
        "com.whatsapp" to listOf(
            "Search chats (#menuitem_search)",
            "Message input (#entry) — send button works directly",
            "Tabs: Chats, Updates, Calls"
        ),
        "com.facebook.orca" to listOf(
            "Message input (Hint 'Message') -> type -> Send/Send like",
            "Search bar at top; Back closes soft keyboard"
        ),
        "com.facebook.katana" to listOf(
            "Top search icon to find profiles/pages quickly",
            "Back closes Reels/popups if feed stalls"
        ),
        "com.instagram.android" to listOf(
            "Bottom Search tab -> tap #action_bar_search_edit_text -> enter"
        ),
        "com.android.chrome" to listOf(
            "Address/search bar (#url_bar) -> type query/URL -> enter",
            "Tabs button (#tab_switcher_button), Menu (#menu_button)"
        ),
        "com.google.android.apps.maps" to listOf(
            "Search bar ('Search here' / #search_omnibox_text_box)",
            "Directions / Start navigation buttons"
        ),
        "com.android.settings" to listOf(
            "Settings search bar (#search_action_bar)",
            "Categories: Network & internet, Connected devices, Apps, Battery, Display, Sound"
        ),
        "com.bKash.customerapp" to listOf(
            "Sensitive finance app: use takeover on PIN/OTP/Confirm screens"
        ),
        "com.android.vending" to listOf(
            "Top Search box to find apps; dismiss 'No thanks' modals"
        )
    )

    fun hintsFor(pkg: String): List<String> = hints[pkg].orEmpty()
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

    @Synchronized fun record(
        pkg: String, label: String, x: Int, y: Int,
        resId: String = "", screenSig: String = ""
    ) {
        if (pkg.isBlank() || pkg == "com.farid.divepilot") return
        if (!TrainingPrivacy.isSafeLabel(label)) return
        if (x !in 0..1000 || y !in 0..1000) return
        val now = System.currentTimeMillis()
        val key = "$pkg|${label.lowercase()}|$screenSig"
        val existing = spots[key]
        if (existing != null) {
            existing.count++
            existing.lastUsedMs = now
            existing.failCount = 0
            spots[key] = existing.copy(x = x, y = y, resId = resId.ifBlank { existing.resId })
        } else {
            pruneIfFull()
            spots[key] = LearnedSpot(pkg, label.trim(), x, y, 1, resId, screenSig, now, 0)
        }
        save()
    }

    /** Passive auto-learn from agent execution outcomes; prunes spots that repeatedly fail. */
    @Synchronized fun recordOutcome(
        pkg: String, label: String, resId: String, screenSig: String,
        x: Int, y: Int, succeeded: Boolean
    ) {
        if (pkg.isBlank() || pkg == "com.farid.divepilot") return
        if (succeeded) {
            record(pkg, label, x, y, resId, screenSig)
            return
        }
        val key = "$pkg|${label.lowercase()}|$screenSig"
        val existing = spots[key] ?: return
        existing.failCount++
        if (existing.failCount >= 3) spots.remove(key)
        save()
    }

    private fun pruneIfFull() {
        if (spots.size < 2000) return
        val worst = spots.entries.minByOrNull { (_, s) ->
            (s.count * 10L - s.failCount * 30L) + (s.lastUsedMs / 86_400_000L)
        }
        if (worst != null) spots.remove(worst.key)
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

    @Synchronized fun spotsFor(
        pkg: String,
        currentScreenSig: String = "",
        goalQuery: String = ""
    ): List<LearnedSpot> =
        spots.values
            .filter { spot ->
                spot.pkg == pkg && spot.failCount < 3 &&
                    (currentScreenSig.isBlank() || spot.screenSig.isBlank() ||
                        TrainingContext.matchesScreen(spot.screenSig, currentScreenSig))
            }
            .sortedWith(
                compareByDescending<LearnedSpot> { TrainingContext.goalRelevance(it, goalQuery) }
                    .thenByDescending { TrainingContext.overlapScore(it.screenSig, currentScreenSig) }
                    .thenByDescending { it.count * 2 - it.failCount * 3 }
                    .thenByDescending { it.lastUsedMs }
            )

    @Synchronized fun starterHintsFor(pkg: String): List<String> = StarterTrainingPack.hintsFor(pkg)

    @Synchronized fun allSpots(): List<LearnedSpot> =
        spots.values.sortedWith(
            compareByDescending<LearnedSpot> { it.count }
                .thenByDescending { it.lastUsedMs }
        )

    @Synchronized fun removeSpot(pkg: String, label: String, screenSig: String): Boolean {
        val key = "$pkg|${label.lowercase()}|$screenSig"
        val removed = spots.remove(key) != null
        if (removed) save(force = true)
        return removed
    }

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
            if (s.resId.isNotBlank()) put("resId", s.resId)
            if (s.screenSig.isNotBlank()) put("screenSig", s.screenSig)
            if (s.lastUsedMs > 0) put("lastUsedMs", s.lastUsedMs)
            if (s.failCount > 0) put("failCount", s.failCount)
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
                    pkg = o.optString("package"),
                    label = o.optString("label"),
                    x = o.optInt("x"),
                    y = o.optInt("y"),
                    count = o.optInt("count", 1),
                    resId = o.optString("resId", ""),
                    screenSig = o.optString("screenSig", ""),
                    lastUsedMs = o.optLong("lastUsedMs", 0L),
                    failCount = o.optInt("failCount", 0)
                )
                if (spot.failCount < 3 && TrainingPrivacy.isSafeLabel(spot.label)) {
                    spots["${spot.pkg}|${spot.label.lowercase()}|${spot.screenSig}"] = spot
                }
            }
            val scr = root.optJSONArray("screens") ?: JSONArray()
            for (i in 0 until scr.length()) scr.optString(i).takeIf { it.isNotBlank() }
                ?.let { screens.add(it) }
        } catch (_: Exception) {}
    }
}
