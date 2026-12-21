package com.farid.divepilot

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Externalizable Skydive-style Skill & Rule Store.
 * Keeps thousands of app-specific & universal workflow rules OUTSIDE the APK (remote JSON / GitHub Raw)
 * and injects only the top 3-5 relevant rules for the current app + goal into the LLM prompt.
 */
data class SkillRule(
    val id: String,
    val pkgPrefix: String,          // e.g. "com.facebook.katana" or "*" for all apps
    val intentTags: List<String>,   // e.g. ["friend", "people", "search"]
    val rule: String,               // concise 1-line guidance (6..180 chars)
    val source: String = "custom",  // "custom" | "remote" | "learned"
    val successCount: Int = 1,
    val enabled: Boolean = true,
    val updatedAtMs: Long = 0L
)

/** Privacy guard for workflow rules (never store passwords, OTP, PIN, emails, or account numbers). */
object SkillPrivacy {
    private val blocked = listOf(
        "password", "passcode", "otp", "pin", "cvv", "secret", "verification code",
        "পাসওয়ার্ড", "ওটিপি", "পিন", "কোড", "card number", "token", "api key", "bearer "
    )

    fun isSafeRule(raw: String): Boolean {
        val text = raw.trim().replace(Regex("\\s+"), " ")
        if (text.length !in 6..180) return false
        val low = text.lowercase()
        if (blocked.any { it in low }) return false
        if (Regex("\\d{6,}").containsMatchIn(text)) return false
        if (Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}").containsMatchIn(text)) return false
        return true
    }

    fun normalizeRule(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(180)

    fun normalizePkg(raw: String): String {
        val p = raw.trim().lowercase()
        if (p.isBlank() || p == "*" || p == "all" || p == "any") return "*"
        return p.replace(Regex("[^a-z0-9._-]"), "").ifBlank { "*" }
    }

    fun stableId(pkgPrefix: String, rule: String, source: String): String {
        val key = "${normalizePkg(pkgPrefix)}|${normalizeRule(rule).lowercase()}|$source"
        return "sk_${key.hashCode().toUInt().toString(16)}"
    }
}

/** Pure-Kotlin JSON codec & remote URL resolver (no org.json so JVM unit tests run directly). */
object SkillPackCodec {
    private fun esc(s: String): String = buildString(s.length + 4) {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }

    fun resolvePackUrl(raw: String): String? {
        val clean = raw.trim().trimEnd('/')
        if (clean.isBlank()) return null
        if (clean.startsWith("https://", ignoreCase = true)) return clean
        if (clean.startsWith("http://", ignoreCase = true)) return null // HTTPS only for safety
        // Allow owner/repo shorthand -> GitHub raw default path
        val repo = clean.removePrefix("github.com/").trim('/')
        if (repo.count { it == '/' } == 1 && !repo.contains(' ')) {
            return "https://raw.githubusercontent.com/$repo/main/skills/divepilot-skills.json"
        }
        return null
    }

    fun encode(rules: List<SkillRule>): String = buildString {
        append("{\"skills\":[")
        rules.forEachIndexed { idx, r ->
            if (idx > 0) append(',')
            append("{\"id\":\"").append(esc(r.id)).append('"')
            append(",\"pkg\":\"").append(esc(r.pkgPrefix)).append('"')
            append(",\"rule\":\"").append(esc(r.rule)).append('"')
            append(",\"source\":\"").append(esc(r.source)).append('"')
            append(",\"count\":").append(r.successCount)
            append(",\"enabled\":").append(r.enabled)
            append(",\"updated\":").append(r.updatedAtMs)
            append(",\"tags\":[")
            r.intentTags.forEachIndexed { tIdx, tag ->
                if (tIdx > 0) append(',')
                append('"').append(esc(tag)).append('"')
            }
            append("]}")
        }
        append("]}")
    }

    private fun extractObjects(arrayBody: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inStr = false
        var start = -1
        var i = 0
        while (i < arrayBody.length) {
            val c = arrayBody[i]
            if (inStr) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> { if (depth == 0) start = i; depth++ }
                    '}' -> {
                        depth--
                        if (depth == 0 && start >= 0) {
                            out.add(arrayBody.substring(start, i + 1))
                            start = -1
                        }
                    }
                }
            }
            i++
        }
        return out
    }

    private fun extractArrayBody(json: String, fieldName: String?): String? {
        val start = if (fieldName != null) {
            val keyIdx = json.indexOf("\"$fieldName\"")
            if (keyIdx < 0) return null
            json.indexOf('[', keyIdx)
        } else {
            json.indexOf('[')
        }
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var i = start
        while (i < json.length) {
            val c = json[i]
            if (inStr) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return json.substring(start + 1, i)
                    }
                }
            }
            i++
        }
        return null
    }

    private fun parseStringArray(body: String?): List<String> {
        if (body.isNullOrBlank()) return emptyList()
        val out = ArrayList<String>()
        var i = 0
        while (i < body.length) {
            val q1 = body.indexOf('"', i)
            if (q1 < 0) break
            val sb = StringBuilder()
            var j = q1 + 1
            while (j < body.length) {
                val c = body[j]
                if (c == '\\' && j + 1 < body.length) {
                    sb.append(body[j + 1])
                    j += 2
                    continue
                }
                if (c == '"') break
                sb.append(c)
                j++
            }
            val tag = sb.toString().trim().lowercase()
            if (tag.isNotBlank() && tag.length <= 28) out.add(tag)
            i = j + 1
        }
        return out.distinct().take(12)
    }

    fun decode(json: String?, defaultSource: String = "remote", maxRules: Int = 5000): List<SkillRule> {
        if (json.isNullOrBlank()) return emptyList()
        val trimmed = json.trim()
        val body = extractArrayBody(trimmed, "skills")
            ?: (if (trimmed.startsWith("[")) extractArrayBody(trimmed, null) else null)
            ?: return emptyList()
        val out = ArrayList<SkillRule>()
        val now = System.currentTimeMillis()
        for (obj in extractObjects(body)) {
            if (out.size >= maxRules) break
            val rawRule = ActionParser.stringField(obj, "rule")
                ?: ActionParser.stringField(obj, "tip")
                ?: continue
            val cleanRule = SkillPrivacy.normalizeRule(rawRule)
            if (!SkillPrivacy.isSafeRule(cleanRule)) continue
            val pkg = SkillPrivacy.normalizePkg(
                ActionParser.stringField(obj, "pkg")
                    ?: ActionParser.stringField(obj, "package")
                    ?: "*"
            )
            val src = ActionParser.stringField(obj, "source")
                ?.lowercase()
                ?.takeIf { it in setOf("custom", "remote", "learned") }
                ?: defaultSource
            val id = ActionParser.stringField(obj, "id")?.takeIf { it.isNotBlank() }
                ?: SkillPrivacy.stableId(pkg, cleanRule, src)
            val tags = parseStringArray(extractArrayBody(obj, "tags"))
                .ifEmpty { SkillRetriever.inferTags(cleanRule) }
            out.add(
                SkillRule(
                    id = id,
                    pkgPrefix = pkg,
                    intentTags = tags,
                    rule = cleanRule,
                    source = src,
                    successCount = (ActionParser.intField(obj, "count") ?: 1).coerceAtLeast(1),
                    enabled = ActionParser.boolField(obj, "enabled") ?: true,
                    updatedAtMs = ActionParser.doubleField(obj, "updated")?.toLong() ?: now
                )
            )
        }
        return out
    }
}

/**
 * Lightweight local RAG-style retriever: picks ONLY the top 3-5 most relevant skills
 * out of thousands for the active app + user goal so prompt tokens stay tiny.
 */
object SkillRetriever {
    private val wordRegex = Regex("[\\p{L}\\p{M}\\p{N}_]{2,}")
    private val stopWords = setOf(
        "the", "and", "for", "with", "from", "this", "that", "into", "after", "then",
        "করো", "করে", "দাও", "যদি", "হলে", "থেকে", "দিয়ে", "দিয়ে", "জন্য", "এবং", "তারপর"
    )

    fun tokenize(text: String): Set<String> =
        wordRegex.findAll(text.lowercase())
            .map { it.value }
            .filter { it !in stopWords }
            .toSet()

    fun inferTags(text: String): List<String> =
        tokenize(text).take(6).toList()

    fun selectForPrompt(
        rules: List<SkillRule>,
        pkg: String,
        goal: String,
        maxRules: Int = 5
    ): List<SkillRule> {
        if (rules.isEmpty() || maxRules <= 0) return emptyList()
        val lowPkg = pkg.trim().lowercase()
        val goalTokens = tokenize(goal)
        return rules
            .asSequence()
            .filter { it.enabled && it.rule.isNotBlank() }
            .filter { r ->
                r.pkgPrefix == "*" || (lowPkg.isNotBlank() && lowPkg.startsWith(r.pkgPrefix, ignoreCase = true))
            }
            .map { r ->
                var score = 0
                score += if (r.pkgPrefix == "*") 2 else 12
                score += when (r.source) {
                    "custom" -> 6
                    "learned" -> 4 + r.successCount.coerceAtMost(5)
                    else -> 2
                }
                if (goalTokens.isNotEmpty()) {
                    val tagMatches = r.intentTags.count { tag ->
                        goalTokens.any { gt -> gt == tag || gt.contains(tag) || tag.contains(gt) }
                    }
                    score += tagMatches * 5
                    val ruleTokens = tokenize(r.rule)
                    val ruleMatches = goalTokens.intersect(ruleTokens).size
                    score += ruleMatches * 2
                }
                r to score
            }
            .sortedWith(
                compareByDescending<Pair<SkillRule, Int>> { it.second }
                    .thenByDescending { it.first.updatedAtMs }
            )
            .map { it.first }
            .distinctBy { it.rule.lowercase() }
            .take(maxRules)
            .toList()
    }

    fun formatPromptBlock(selected: List<SkillRule>): String {
        if (selected.isEmpty()) return ""
        return buildString {
            append("Retrieved Skills (highest priority):\n")
            selected.forEach { r ->
                val srcTag = when (r.source) {
                    "custom" -> "[User] "
                    "learned" -> "[Learned] "
                    else -> ""
                }
                append("- ").append(srcTag).append(r.rule).append('\n')
            }
        }
    }
}

/**
 * Extracts reusable navigation/filter-tab workflow rules ONLY from clean, Verifier-approved steps.
 * Example: search/type -> tap "People" tab -> tap "Add Friend" produces a durable app rule.
 */
object SkillLearner {
    private val filterTabs: Map<String, List<String>> = mapOf(
        "people" to listOf("people", "friend", "request", "profile", "id", "ফ্রেন্ড", "রিকোয়েস্ট", "পিপল", "আইডি", "মেয়ে", "ছেলে"),
        "accounts" to listOf("account", "people", "follow", "user", "ফলো", "অ্যাকাউন্ট", "আইডি"),
        "users" to listOf("user", "people", "follow", "friend", "ইউজার", "ফলো"),
        "profiles" to listOf("profile", "people", "friend", "প্রোফাইল"),
        "videos" to listOf("video", "watch", "play", "ভিডিও"),
        "reels" to listOf("reel", "reels", "short", "রিলস"),
        "shorts" to listOf("short", "shorts", "শর্টস"),
        "photos" to listOf("photo", "image", "pic", "ছবি", "ফটো"),
        "groups" to listOf("group", "join", "গ্রুপ"),
        "pages" to listOf("page", "পেজ"),
        "places" to listOf("place", "map", "near", "location", "জায়গা", "লোকেশন"),
        "shop" to listOf("buy", "shop", "order", "price", "কিনুন", "অর্ডার"),
        "products" to listOf("buy", "product", "order", "পণ্য", "কিনুন"),
        "contacts" to listOf("contact", "call", "number", "নম্বর", "কল"),
        "chats" to listOf("chat", "message", "reply", "মেসেজ", "চ্যাট"),
        "পিপল" to listOf("পিপল", "ফ্রেন্ড", "রিকোয়েস্ট", "people", "friend"),
        "ভিডিও" to listOf("ভিডিও", "video"),
        "গ্রুপ" to listOf("গ্রুপ", "group"),
        "পেজ" to listOf("পেজ", "page")
    )

    fun extractFromCleanSteps(steps: List<MacroStep>, goal: String): List<SkillRule> {
        if (steps.size < 2) return emptyList()
        val sawSearch = steps.any { it.action == "type" || it.action == "enter" || it.targetLabel.contains("search", ignoreCase = true) }
        if (!sawSearch) return emptyList()
        val now = System.currentTimeMillis()
        val out = ArrayList<SkillRule>()
        val seen = HashSet<String>()
        for (s in steps) {
            if (s.action != "tap" || s.pkg.isBlank() || s.pkg == "com.farid.divepilot") continue
            val labelClean = s.targetLabel.trim()
            if (labelClean.isBlank() || labelClean.length > 24) continue
            val lowLabel = labelClean.lowercase()
            val tags = filterTabs[lowLabel] ?: continue
            val dedupe = "${s.pkg}|$lowLabel"
            if (!seen.add(dedupe)) continue
            val ruleText = "After searching in this app, tap the '$labelClean' tab to narrow results directly."
            if (!SkillPrivacy.isSafeRule(ruleText)) continue
            val combinedTags = (tags + SkillRetriever.inferTags(goal)).distinct().take(10)
            out.add(
                SkillRule(
                    id = SkillPrivacy.stableId(s.pkg, ruleText, "learned"),
                    pkgPrefix = s.pkg.lowercase(),
                    intentTags = combinedTags,
                    rule = ruleText,
                    source = "learned",
                    successCount = 1,
                    enabled = true,
                    updatedAtMs = now
                )
            )
            if (out.size >= 2) break
        }
        return out
    }
}

class SkillPackStore(context: Context) {
    private val file = File(context.filesDir, "divepilot-skills.json")
    private val rules = LinkedHashMap<String, SkillRule>()

    init { load() }

    @Synchronized fun all(): List<SkillRule> =
        rules.values.sortedWith(
            compareBy<SkillRule> {
                when (it.source) {
                    "custom" -> 0
                    "learned" -> 1
                    else -> 2
                }
            }.thenByDescending { it.updatedAtMs }
        )

    @Synchronized fun counts(): Triple<Int, Int, Int> {
        var custom = 0; var remote = 0; var learned = 0
        for (r in rules.values) when (r.source) {
            "custom" -> custom++
            "learned" -> learned++
            else -> remote++
        }
        return Triple(custom, remote, learned)
    }

    @Synchronized fun addCustom(pkgPrefix: String, ruleText: String, tags: List<String> = emptyList()): SkillRule? {
        val cleanRule = SkillPrivacy.normalizeRule(ruleText)
        if (!SkillPrivacy.isSafeRule(cleanRule)) return null
        val pkg = SkillPrivacy.normalizePkg(pkgPrefix)
        val id = SkillPrivacy.stableId(pkg, cleanRule, "custom")
        val item = SkillRule(
            id = id,
            pkgPrefix = pkg,
            intentTags = (tags + SkillRetriever.inferTags(cleanRule)).distinct().take(10),
            rule = cleanRule,
            source = "custom",
            successCount = 1,
            enabled = true,
            updatedAtMs = System.currentTimeMillis()
        )
        rules[id] = item
        persist()
        return item
    }

    @Synchronized fun recordLearned(learned: List<SkillRule>): Int {
        if (learned.isEmpty()) return 0
        var added = 0
        val now = System.currentTimeMillis()
        for (item in learned) {
            if (!SkillPrivacy.isSafeRule(item.rule)) continue
            val existing = rules[item.id]
            if (existing != null) {
                rules[item.id] = existing.copy(
                    successCount = existing.successCount + 1,
                    updatedAtMs = now,
                    intentTags = (existing.intentTags + item.intentTags).distinct().take(12)
                )
            } else {
                rules[item.id] = item.copy(updatedAtMs = now)
                added++
            }
        }
        persist()
        return added
    }

    @Synchronized fun remove(id: String): Boolean {
        val removed = rules.remove(id) != null
        if (removed) persist()
        return removed
    }

    @Synchronized fun clearRemote() {
        rules.entries.removeAll { it.value.source == "remote" }
        persist()
    }

    @Synchronized fun clearAll() {
        rules.clear()
        persist()
    }

    @Synchronized fun promptBlock(pkg: String, goal: String, maxRules: Int = 5): String {
        val selected = SkillRetriever.selectForPrompt(rules.values.toList(), pkg, goal, maxRules)
        return SkillRetriever.formatPromptBlock(selected)
    }

    /** Downloads a remote HTTPS / GitHub Raw JSON skill pack (max 2 MB) without overwriting custom/learned rules. */
    fun syncFromRemote(rawUrlOrRepo: String): String {
        val resolved = SkillPackCodec.resolvePackUrl(rawUrlOrRepo)
            ?: return "❌ সঠিক HTTPS URL অথবা owner/repo লিখুন"
        val conn = (URL(resolved).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            connectTimeout = 12_000
            readTimeout = 18_000
        }
        val body = try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return "❌ স্কিল প্যাক নামানো যায়নি (HTTP $code)"
            }
            val stream = conn.inputStream
            val maxBytes = 2 * 1024 * 1024
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val n = stream.read(chunk)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    return "❌ ফাইলটি অনেক বড় (সর্বোচ্চ 2 MB)"
                }
                buf.write(chunk, 0, n)
            }
            buf.toString("UTF-8")
        } catch (e: Exception) {
            return "❌ নেটওয়ার্ক ত্রুটি: ${e.message?.take(100) ?: "unknown"}"
        } finally {
            conn.disconnect()
        }
        val parsed = SkillPackCodec.decode(body, defaultSource = "remote", maxRules = 5000)
        if (parsed.isEmpty()) {
            return "⚠️ কোনো বৈধ নিরাপদ স্কিল পাওয়া যায়নি"
        }
        synchronized(this) {
            // Replace only remote rules; preserve all user custom & learned rules.
            rules.entries.removeAll { it.value.source == "remote" }
            for (r in parsed) {
                rules[r.id] = r
            }
            persist()
        }
        return "✅ ${parsed.size}টি রিমোট স্কিল সিঙ্ক ও ক্যাশ হয়েছে"
    }

    private fun load() {
        try {
            if (!file.exists()) return
            SkillPackCodec.decode(file.readText(), defaultSource = "custom", maxRules = 5500)
                .forEach { rules[it.id] = it }
        } catch (_: Exception) {}
    }

    private fun persist() {
        try { file.writeText(SkillPackCodec.encode(rules.values.toList())) } catch (_: Exception) {}
    }

    companion object {
        @Volatile private var instance: SkillPackStore? = null
        fun get(context: Context): SkillPackStore =
            instance ?: synchronized(this) {
                instance ?: SkillPackStore(context.applicationContext).also { instance = it }
            }
    }
}
