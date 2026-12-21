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

/**
 * Lightweight manifest index stored locally for hybrid On-Demand loading:
 * keeps only the small core pack(s) + index on device initially, and fetches
 * category/app-specific packs lazily the first time an app is used.
 */
data class SkillPackManifest(
    val coreUrls: List<String> = emptyList(),
    val allPackUrls: List<String> = emptyList(),
    val routes: Map<String, List<String>> = emptyMap(),
    val loadedUrls: Set<String> = emptySet(),
    val updatedAtMs: Long = 0L
)

/** Privacy guard for workflow rules (never store passwords, OTP, PIN, emails, or account numbers). */
object SkillPrivacy {
    // Whole-word matching avoids false rejections on normal words containing "pin" (e.g. tapping, typing, shopping).
    private val blockedEnglishRegex = Regex(
        """\b(passwords?|passcodes?|otps?|pins?|cvv|secrets?|verification\s+code|card\s+number|tokens?|api[\s_-]*key|bearer)\b""",
        RegexOption.IGNORE_CASE
    )
    private val blockedBengaliRegex = Regex(
        """(^|[^\p{L}\p{M}\p{N}_])(পাসওয়ার্ড|পাসওয়ার্ড|ওটিপি|পিন|কোড)($|[^\p{L}\p{M}\p{N}_])"""
    )

    fun isSafeRule(raw: String): Boolean {
        val text = raw.trim().replace(Regex("\\s+"), " ")
        if (text.length !in 6..180) return false
        if (blockedEnglishRegex.containsMatchIn(text)) return false
        if (blockedBengaliRegex.containsMatchIn(text)) return false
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
        if (clean.startsWith("http://", ignoreCase = true)) return null // HTTPS only for safety

        // Normalize GitHub web URLs (https://github.com/owner/repo, .git, /tree/branch, /blob/branch/path)
        val ghPrefix = Regex("^https?://(www\\.)?github\\.com/", RegexOption.IGNORE_CASE)
        if (ghPrefix.containsMatchIn(clean) || clean.startsWith("github.com/", ignoreCase = true)) {
            val path = clean.replace(ghPrefix, "")
                .removePrefix("github.com/")
                .removeSuffix(".git")
                .trim('/')
            val parts = path.split('/').filter { it.isNotBlank() }
            if (parts.size == 2) {
                return "https://raw.githubusercontent.com/${parts[0]}/${parts[1]}/main/skills/divepilot-skills.json"
            }
            if (parts.size >= 4 && parts[2] == "tree") {
                val branch = parts[3]
                val subPath = if (parts.size > 4) parts.drop(4).joinToString("/") else "skills/divepilot-skills.json"
                return "https://raw.githubusercontent.com/${parts[0]}/${parts[1]}/$branch/$subPath"
            }
            if (parts.size >= 5 && parts[2] == "blob") {
                val branch = parts[3]
                val filePath = parts.drop(4).joinToString("/")
                return "https://raw.githubusercontent.com/${parts[0]}/${parts[1]}/$branch/$filePath"
            }
            return null
        }

        if (clean.startsWith("https://", ignoreCase = true)) return clean
        // Allow owner/repo shorthand -> GitHub raw default path
        val repo = clean.removeSuffix(".git").trim('/')
        if (repo.count { it == '/' } == 1 && !repo.contains(' ')) {
            return "https://raw.githubusercontent.com/$repo/main/skills/divepilot-skills.json"
        }
        return null
    }

    /** Supports single URL/repo OR comma/newline-separated list of HTTPS URLs / owner/repo shorthands. */
    fun resolvePackUrls(raw: String, maxPacks: Int = SkillPackStore.MAX_PACK_FILES): List<String> =
        raw.split(',', '\n', ';')
            .mapNotNull { resolvePackUrl(it) }
            .distinct()
            .take(maxPacks)

    /** Resolves category pack URLs from a manifest JSON containing `"packs": ["universal.json", "https://..."]`. */
    fun decodeManifestPackUrls(
        json: String?,
        basePackUrl: String,
        maxPacks: Int = SkillPackStore.MAX_PACK_FILES
    ): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        val body = extractArrayBody(json, "packs") ?: return emptyList()
        return resolveRelativePackList(body, basePackUrl, maxPacks)
    }

    private fun resolveRelativePackList(body: String, basePackUrl: String, maxPacks: Int): List<String> {
        val baseDir = basePackUrl.substringBefore('?').substringBeforeLast('/', "")
        val out = ArrayList<String>()
        for (entry in parseStringArray(body, maxLength = 240, maxItems = maxPacks, lowercase = false)) {
            val resolved = resolveEntryUrl(entry, baseDir)
            if (resolved != null && resolved !in out) out.add(resolved)
            if (out.size >= maxPacks) break
        }
        return out
    }

    private fun resolveEntryUrl(entry: String, baseDir: String): String? {
        val trimmed = entry.trim()
        if (trimmed.isBlank()) return null
        return when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> null
            trimmed.contains("..") -> null
            baseDir.startsWith("https://", ignoreCase = true) -> "$baseDir/${trimmed.trimStart('/')}"
            else -> null
        }
    }

    private fun extractObjectBody(json: String, fieldName: String): String? {
        val keyIdx = json.indexOf("\"$fieldName\"")
        if (keyIdx < 0) return null
        val start = json.indexOf('{', keyIdx)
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
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return json.substring(start + 1, i)
                    }
                }
            }
            i++
        }
        return null
    }

    private fun parseRoutesMap(json: String, basePackUrl: String, maxPacks: Int): Map<String, List<String>> {
        val routesBody = extractObjectBody(json, "routes") ?: return emptyMap()
        val baseDir = basePackUrl.substringBefore('?').substringBeforeLast('/', "")
        val out = LinkedHashMap<String, List<String>>()
        var i = 0
        while (i < routesBody.length) {
            val kStart = routesBody.indexOf('"', i)
            if (kStart < 0) break
            var kEnd = kStart + 1
            val keySb = StringBuilder()
            while (kEnd < routesBody.length) {
                val c = routesBody[kEnd]
                if (c == '\\' && kEnd + 1 < routesBody.length) { keySb.append(routesBody[kEnd + 1]); kEnd += 2; continue }
                if (c == '"') break
                keySb.append(c); kEnd++
            }
            val colon = routesBody.indexOf(':', kEnd + 1)
            if (colon < 0) break
            var vStart = colon + 1
            while (vStart < routesBody.length && routesBody[vStart].isWhitespace()) vStart++
            if (vStart >= routesBody.length) break
            val pkgKey = SkillPrivacy.normalizePkg(keySb.toString())
            val resolvedList: List<String>
            if (routesBody[vStart] == '[') {
                var depth = 0
                var inStr = false
                var j = vStart
                var closeIdx = -1
                while (j < routesBody.length) {
                    val c = routesBody[j]
                    if (inStr) {
                        if (c == '\\') { j += 2; continue }
                        if (c == '"') inStr = false
                    } else {
                        when (c) {
                            '"' -> inStr = true
                            '[' -> depth++
                            ']' -> { depth--; if (depth == 0) { closeIdx = j; break } }
                        }
                    }
                    j++
                }
                if (closeIdx < 0) break
                resolvedList = resolveRelativePackList(routesBody.substring(vStart + 1, closeIdx), basePackUrl, maxPacks)
                i = closeIdx + 1
            } else if (routesBody[vStart] == '"') {
                var j = vStart + 1
                val valSb = StringBuilder()
                while (j < routesBody.length) {
                    val c = routesBody[j]
                    if (c == '\\' && j + 1 < routesBody.length) { valSb.append(routesBody[j + 1]); j += 2; continue }
                    if (c == '"') break
                    valSb.append(c); j++
                }
                resolvedList = listOfNotNull(resolveEntryUrl(valSb.toString(), baseDir))
                i = j + 1
            } else {
                break
            }
            if (resolvedList.isNotEmpty()) out[pkgKey] = resolvedList
        }
        return out
    }

    /** Parses a remote manifest JSON with optional `"core"` and `"routes"` alongside `"packs"`. */
    fun decodeManifest(
        json: String?,
        basePackUrl: String,
        maxPacks: Int = SkillPackStore.MAX_PACK_FILES
    ): SkillPackManifest? {
        if (json.isNullOrBlank()) return null
        val allPacks = decodeManifestPackUrls(json, basePackUrl, maxPacks)
        if (allPacks.isEmpty()) return null
        val explicitCore = extractArrayBody(json, "core")
            ?.let { resolveRelativePackList(it, basePackUrl, maxPacks) }
            .orEmpty()
        val inferredCore = allPacks.filter { url ->
            val fileName = url.substringAfterLast('/').lowercase()
            "core" in fileName || "universal" in fileName
        }
        val coreUrls = explicitCore
            .ifEmpty { inferredCore }
            .ifEmpty { listOf(allPacks.first()) }
            .distinct()
        val routes = parseRoutesMap(json, basePackUrl, maxPacks)
        val loaded = extractArrayBody(json, "loaded")
            ?.let { resolveRelativePackList(it, basePackUrl, maxPacks).toSet() }
            .orEmpty()
        return SkillPackManifest(
            coreUrls = coreUrls,
            allPackUrls = allPacks,
            routes = routes,
            loadedUrls = loaded,
            updatedAtMs = ActionParser.doubleField(json, "updated")?.toLong() ?: System.currentTimeMillis()
        )
    }

    fun encodeManifest(manifest: SkillPackManifest): String = buildString {
        fun appendStrArr(items: Collection<String>) {
            append('[')
            items.forEachIndexed { idx, s ->
                if (idx > 0) append(',')
                append('"').append(esc(s)).append('"')
            }
            append(']')
        }
        append("{\"updated\":").append(manifest.updatedAtMs)
        append(",\"core\":"); appendStrArr(manifest.coreUrls)
        append(",\"packs\":"); appendStrArr(manifest.allPackUrls)
        append(",\"loaded\":"); appendStrArr(manifest.loadedUrls)
        append(",\"routes\":{")
        manifest.routes.entries.forEachIndexed { idx, (pkg, urls) ->
            if (idx > 0) append(',')
            append('"').append(esc(pkg)).append("\":")
            appendStrArr(urls)
        }
        append("}}")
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

    private fun parseStringArray(
        body: String?,
        maxLength: Int = 28,
        maxItems: Int = 12,
        lowercase: Boolean = true
    ): List<String> {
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
            val rawItem = sb.toString().trim()
            val item = if (lowercase) rawItem.lowercase() else rawItem
            if (item.isNotBlank() && item.length <= maxLength) out.add(item)
            i = j + 1
            if (out.size >= maxItems) break
        }
        return out.distinct().take(maxItems)
    }

    fun decode(json: String?, defaultSource: String = "remote", maxRules: Int = SkillPackStore.MAX_REMOTE_RULES): List<SkillRule> {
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
    private const val MAX_TOKEN_CACHE = 40_000
    private val ruleTokenCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    fun tokenize(text: String): Set<String> =
        wordRegex.findAll(text.lowercase())
            .map { it.value }
            .filter { it !in stopWords }
            .toSet()

    private fun cachedRuleTokens(r: SkillRule): Set<String> {
        val key = "${r.id}|${r.rule.hashCode()}"
        ruleTokenCache[key]?.let { return it }
        if (ruleTokenCache.size > MAX_TOKEN_CACHE) {
            ruleTokenCache.clear()
        }
        val computed = tokenize(r.rule)
        ruleTokenCache.putIfAbsent(key, computed)
        return computed
    }

    fun inferTags(text: String): List<String> =
        tokenize(text).take(6).toList()

    fun selectForPrompt(
        rules: List<SkillRule>,
        pkg: String,
        goal: String,
        maxRules: Int = 5,
        semanticScores: Map<String, Float> = emptyMap()
    ): List<SkillRule> {
        if (rules.isEmpty() || maxRules <= 0) return emptyList()
        val lowPkg = pkg.trim().lowercase()
        val goalTokens = tokenize(goal)
        val keepCap = (maxRules * 4).coerceAtLeast(16)
        val cmp = compareBy<Pair<SkillRule, Float>> { it.second }.thenBy { it.first.updatedAtMs }
        val minHeap = java.util.PriorityQueue(keepCap + 2, cmp)

        for (r in rules) {
            if (!r.enabled || r.rule.isBlank()) continue
            if (r.pkgPrefix != "*" && (lowPkg.isBlank() || !lowPkg.startsWith(r.pkgPrefix, ignoreCase = true))) {
                continue
            }
            var score = if (r.pkgPrefix == "*") 2f else 12f
            score += when (r.source) {
                "custom" -> 6f
                "learned" -> (4 + r.successCount.coerceAtMost(5)).toFloat()
                else -> 2f
            }
            if (goalTokens.isNotEmpty()) {
                var tagMatches = 0
                for (tag in r.intentTags) {
                    if (tag in goalTokens) {
                        tagMatches++
                    } else if (tag.length >= 4 && goalTokens.any { gt -> gt.length >= 4 && (gt.contains(tag) || tag.contains(gt)) }) {
                        tagMatches++
                    }
                }
                if (tagMatches > 0) score += tagMatches * 5f
                if (tagMatches > 0 || r.source != "remote" || rules.size <= 4000) {
                    val ruleTokens = cachedRuleTokens(r)
                    var ruleMatches = 0
                    for (gt in goalTokens) {
                        if (gt in ruleTokens) ruleMatches++
                    }
                    if (ruleMatches > 0) score += ruleMatches * 2f
                }
            }
            semanticScores[r.id]?.let { score += it }
            val cand = r to score
            if (minHeap.size < keepCap) {
                minHeap.offer(cand)
            } else {
                val head = minHeap.peek()
                if (head != null && cmp.compare(cand, head) > 0) {
                    minHeap.poll()
                    minHeap.offer(cand)
                }
            }
        }
        return minHeap
            .sortedWith(
                compareByDescending<Pair<SkillRule, Float>> { it.second }
                    .thenByDescending { it.first.updatedAtMs }
            )
            .asSequence()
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

/**
 * Matches the active Android package & goal to the right lazy-loaded skill pack(s),
 * using explicit manifest `routes` first and smart category filename matching as fallback.
 */
object AppPackRouter {
    private val pkgToCategoryTokens: List<Pair<List<String>, List<String>>> = listOf(
        listOf("facebook", "instagram", "threads", "twitter", "linkedin", "snapchat", "reddit", "pinterest", "discord", "quora", "bluesky", "tumblr") to listOf("social"),
        listOf("youtube", "tiktok", "musically", "netflix", "hoichoi", "chorki", "toffee", "bongo", "twitch", "vimeo", "snackvideo", "likee", "primevideo", "disney") to listOf("video", "stream"),
        listOf("whatsapp", "orca", "mlite", "messenger", "telegram", "imoim", "viber", "signal", "line", "wechat", "zoom", "teams", "truecaller", "dialer", "contacts") to listOf("messag", "call", "chat"),
        listOf("chrome", "firefox", "edge", "brave", "opera", "duckduckgo", "browser", "emmx", "quicksearchbox", "wikipedia") to listOf("browser", "search", "web"),
        listOf("daraz", "amazon", "aliexpress", "ebay", "shopee", "lazada", "flipkart", "meesho", "myntra", "chaldal", "bikroy", "rokomari", "temu", "shein", "etsy", "alibaba") to listOf("ecom", "shop"),
        listOf("foodpanda", "pathao", "ubercab", "uber", "bolt", "grab", "swiggy", "zomato", "doordash", "shohoz", "obhai", "indrive", "hungrynaki") to listOf("food", "ride", "delivery"),
        listOf("maps", "waze", "booking", "airbnb", "agoda", "tripadvisor", "skyscanner", "flightradar") to listOf("map", "travel"),
        listOf("gmail", "outlook", "yahoo", "docs", "drive", "sheets", "slides", "keep", "calendar", "notion", "obsidian", "todoist", "trello", "slack", "office", "acrobat", "camscanner") to listOf("prod", "doc", "mail"),
        listOf("capcut", "lemon.lv", "inshot", "canva", "picsart", "snapseed", "lightroom", "photos", "kinemaster", "frontrow.vlog", "vneditor", "alight", "remini", "pixellab", "photoroom") to listOf("photo", "edit"),
        listOf("android.settings", "vending", "nbu.files", "deskclock", "calculator", "camera", "gallery", "gboard", "weather", "translate", "shareit", "zapya") to listOf("system", "util"),
        listOf("duolingo", "coursera", "udemy", "khan", "quizlet", "kindle", "medium", "substack", "bbc", "prothom", "shikho", "tenminuteschool", "10minute") to listOf("learn", "news", "book"),
        listOf("spotify", "soundcloud", "shazam", "deezer", "jiosaavn", "mxtech", "vlc", "play.games") to listOf("entertain", "music", "game"),
        listOf("roblox", "freefire", "tencent.ig", "pubg", "ludo", "chess", "mobile.legends", "screenrecorder", "cloudflare", "torproject", "steam", "supercell", "mojang") to listOf("gaming", "game"),
        listOf("bkash", "nagad", "rocket", "upay", "cellfin", "paypal", "wise", "revolut", "splitwise", "wallet", "gpay", "paisa", "phonepe", "paytm", "tradingview", "binance", "coinbase") to listOf("finance_bank", "bangladesh", "south_asia"),
        listOf("mygp", "myrobi", "mybl", "banglalink", "teletalk", "bdjobs", "riddmik", "daraz", "pathao", "chaldal", "rokomari", "bikroy", "hoichoi", "chorki", "toffee", "shikho") to listOf("bangladesh", "south_asia"),
        listOf("chatgpt", "openai", "claude", "anthropic", "perplexity", "copilot", "notebooklm", "deepseek", "huggingface", "github", "termux", "bard") to listOf("ai_assistant", "cloud"),
        listOf("google.android.apps.fitness", "shealth", "strava", "myfitnesspal", "calm", "headspace", "medisafe", "smartthings", "homeworkout", "pedometer") to listOf("health_fit")
    )

    fun selectPacksForApp(
        manifest: SkillPackManifest?,
        pkg: String,
        goal: String = "",
        maxToLoad: Int = 2
    ): List<String> {
        if (manifest == null || manifest.allPackUrls.isEmpty() || maxToLoad <= 0) return emptyList()
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isBlank() || lowPkg == "com.farid.divepilot") return emptyList()
        val pending = manifest.allPackUrls.filter { it !in manifest.loadedUrls }
        if (pending.isEmpty()) return emptyList()

        val chosen = LinkedHashSet<String>()
        // 1. Explicit manifest route matches (highest priority)
        manifest.routes.entries
            .filter { (prefix, _) -> prefix != "*" && lowPkg.startsWith(prefix, ignoreCase = true) }
            .sortedByDescending { it.key.length }
            .forEach { (_, urls) ->
                for (u in urls) {
                    if (u !in manifest.loadedUrls) chosen.add(u)
                    if (chosen.size >= maxToLoad) return chosen.toList()
                }
            }

        // 2. Category keyword fallback from package name + goal tokens against pack filename
        val haystack = "$lowPkg ${goal.lowercase()}"
        val matchedCategoryTokens = LinkedHashSet<String>()
        for ((appKeys, catTokens) in pkgToCategoryTokens) {
            if (appKeys.any { it in haystack }) matchedCategoryTokens.addAll(catTokens)
        }
        if (matchedCategoryTokens.isNotEmpty()) {
            for (url in pending) {
                val fileName = url.substringAfterLast('/').lowercase()
                if (matchedCategoryTokens.any { it in fileName }) {
                    chosen.add(url)
                    if (chosen.size >= maxToLoad) return chosen.toList()
                }
            }
        }
        return chosen.toList()
    }
}

class SkillPackStore(context: Context) {
    private val file = File(context.filesDir, "divepilot-skills.json")
    private val manifestFile = File(context.filesDir, "divepilot-skill-manifest.json")
    private val rules = LinkedHashMap<String, SkillRule>()
    private val pkgBuckets = HashMap<String, MutableList<SkillRule>>()
    private val pkgTokenIndex = HashMap<String, HashMap<String, MutableList<SkillRule>>>()
    private val priorityRules = ArrayList<SkillRule>() // custom + learned (always scored first)
    private var manifest: SkillPackManifest? = null
    private val inFlightUrls = HashSet<String>()
    private val failedUrlAtMs = HashMap<String, Long>()

    init {
        load()
        rebuildIndex()
    }

    private fun rebuildIndex() {
        pkgBuckets.clear()
        pkgTokenIndex.clear()
        priorityRules.clear()
        for (r in rules.values) {
            if (!r.enabled) continue
            pkgBuckets.getOrPut(r.pkgPrefix) { ArrayList() }.add(r)
            if (r.source != "remote") {
                priorityRules.add(r)
            }
            val tokenMap = pkgTokenIndex.getOrPut(r.pkgPrefix) { HashMap() }
            for (tag in r.intentTags) {
                val key = tag.lowercase()
                if (key.length >= 2) {
                    tokenMap.getOrPut(key) { ArrayList(2) }.add(r)
                }
            }
        }
    }

    private fun candidateRulesForLocked(pkg: String, goal: String = ""): List<SkillRule> {
        val lowPkg = pkg.trim().lowercase()
        val matchedPrefixes = ArrayList<String>(3)
        if ("*" in pkgBuckets) matchedPrefixes.add("*")
        if (lowPkg.isNotBlank()) {
            for (prefix in pkgBuckets.keys) {
                if (prefix != "*" && lowPkg.startsWith(prefix, ignoreCase = true)) {
                    matchedPrefixes.add(prefix)
                }
            }
        }
        if (matchedPrefixes.isEmpty() && priorityRules.isEmpty()) return emptyList()

        val goalTokens = if (goal.isNotBlank()) SkillRetriever.tokenize(goal) else emptySet()
        // If total rules are modest or no goal tokens exist, scan the matched package buckets directly.
        if (goalTokens.isEmpty() || rules.size <= 4_000) {
            val out = ArrayList<SkillRule>()
            for (p in matchedPrefixes) pkgBuckets[p]?.let { out.addAll(it) }
            return out
        }

        // Fast inverted-index path for 10,000–35,000+ skills (< 2ms per step!)
        val seenIds = HashSet<String>(128)
        val out = ArrayList<SkillRule>(128)
        fun addUnique(r: SkillRule) {
            if (seenIds.add(r.id)) out.add(r)
        }
        for (r in priorityRules) {
            if (r.pkgPrefix == "*" || (lowPkg.isNotBlank() && lowPkg.startsWith(r.pkgPrefix, ignoreCase = true))) {
                addUnique(r)
            }
        }
        for (prefix in matchedPrefixes) {
            val tokenMap = pkgTokenIndex[prefix] ?: continue
            for (gt in goalTokens) {
                tokenMap[gt]?.forEach(::addUnique)
            }
        }
        // Keep app-specific top rules & core fallback if few exact token hits exist.
        if (out.size < 24) {
            for (prefix in matchedPrefixes) {
                if (prefix != "*") {
                    pkgBuckets[prefix]?.take(32)?.forEach(::addUnique)
                }
            }
            pkgBuckets["*"]?.take(24)?.forEach(::addUnique)
        }
        return out
    }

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
        rebuildIndex()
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
        rebuildIndex()
        persist()
        return added
    }

    @Synchronized fun remove(id: String): Boolean {
        val removed = rules.remove(id) != null
        if (removed) {
            rebuildIndex()
            persist()
        }
        return removed
    }

    @Synchronized fun cachedPacksCount(): Int = manifest?.loadedUrls?.size ?: 0

    @Synchronized fun pendingPacksCount(): Int {
        val m = manifest ?: return 0
        return m.allPackUrls.count { it !in m.loadedUrls }
    }

    @Synchronized fun clearRemote() {
        rules.entries.removeAll { it.value.source == "remote" }
        manifest = null
        inFlightUrls.clear()
        failedUrlAtMs.clear()
        rebuildIndex()
        try { if (manifestFile.exists()) manifestFile.delete() } catch (_: Exception) {}
        persist()
    }

    @Synchronized fun clearAll() {
        rules.clear()
        manifest = null
        inFlightUrls.clear()
        failedUrlAtMs.clear()
        rebuildIndex()
        try { if (manifestFile.exists()) manifestFile.delete() } catch (_: Exception) {}
        persist()
    }

    @Synchronized fun promptBlock(pkg: String, goal: String, maxRules: Int = 5): String {
        val candidates = candidateRulesForLocked(pkg, goal)
        val selected = SkillRetriever.selectForPrompt(candidates, pkg, goal, maxRules)
        return SkillRetriever.formatPromptBlock(selected)
    }

    /**
     * Zero-blocking hybrid RAG retrieval:
     * - Applies cached Gemini Embedding 2 / 1 scores synchronously (0 ms).
     * - If vectors aren't cached yet, warms them asynchronously in the background for the next step
     *   so the current step never stalls waiting on embedding HTTP calls.
     */
    fun promptBlockWithEmbeddings(
        pkg: String,
        goal: String,
        geminiKey: String,
        maxRules: Int = 5
    ): String {
        val snapshot = synchronized(this) { candidateRulesForLocked(pkg, goal) }
        if (snapshot.isEmpty()) return ""
        val prefiltered = SkillRetriever.selectForPrompt(snapshot, pkg, goal, maxRules = 20)
        if (geminiKey.isBlank() || prefiltered.size <= maxRules || !GeminiEmbeddingClient.isAvailable()) {
            return SkillRetriever.formatPromptBlock(prefiltered.take(maxRules))
        }
        val cachedScores = GeminiEmbeddingClient.getCachedSkillScores(goal, prefiltered)
        if (cachedScores.isEmpty()) {
            GeminiEmbeddingClient.warmSkillScoresAsync(geminiKey, goal, prefiltered)
            return SkillRetriever.formatPromptBlock(prefiltered.take(maxRules))
        }
        val finalSelected = SkillRetriever.selectForPrompt(
            prefiltered, pkg, goal, maxRules = maxRules, semanticScores = cachedScores
        )
        return SkillRetriever.formatPromptBlock(finalSelected)
    }

    private fun downloadHttpsJson(url: String, maxBytes: Int): Pair<String?, String?> {
        if (!url.startsWith("https://", ignoreCase = true)) {
            return null to "❌ কেবল HTTPS লিংক অনুমোদিত"
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            connectTimeout = 12_000
            readTimeout = 20_000
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                null to "❌ স্কিল প্যাক নামানো যায়নি (HTTP $code)"
            } else {
                val stream = conn.inputStream
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = stream.read(chunk)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        return null to "❌ ফাইলটি অনেক বড় (সর্বোচ্চ ${maxBytes / (1024 * 1024)} MB)"
                    }
                    buf.write(chunk, 0, n)
                }
                buf.toString("UTF-8") to null
            }
        } catch (e: Exception) {
            null to "❌ নেটওয়ার্ক ত্রুটি: ${e.message?.take(100) ?: "unknown"}"
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Hybrid sync:
     * - When `onDemand = true` and the URL points to a manifest (`"packs":[...]`), fetches ONLY the small
     *   core pack(s) immediately and caches the manifest index so app-specific packs lazy-load on first use.
     * - When `onDemand = false`, downloads all packs in the manifest up front (Full Sync).
     * - Direct single-pack JSON (`{"skills":[...]}`) works identically in both modes.
     */
    fun syncFromRemote(rawUrlOrRepo: String, onDemand: Boolean = true): String {
        val seeds = SkillPackCodec.resolvePackUrls(rawUrlOrRepo)
        if (seeds.isEmpty()) {
            return "❌ সঠিক HTTPS URL অথবা owner/repo লিখুন"
        }
        val collected = LinkedHashMap<String, SkillRule>()
        val loadedPackUrls = LinkedHashSet<String>()
        var combinedManifest: SkillPackManifest? = null
        var totalBytes = 0
        var lastError: String? = null

        val queue = ArrayDeque<String>()
        val visited = LinkedHashSet<String>()
        val allManifestPacks = LinkedHashSet<String>()
        val allManifestCore = LinkedHashSet<String>()
        val allManifestRoutes = LinkedHashMap<String, List<String>>()

        for (seed in seeds) {
            if (!visited.add(seed)) continue
            val remainingBytes = (MAX_TOTAL_BYTES - totalBytes).coerceAtLeast(0)
            if (remainingBytes < 1024) break
            val (body, err) = downloadHttpsJson(seed, minOf(MAX_PACK_BYTES, remainingBytes))
            if (err != null || body == null) {
                lastError = err ?: "❌ স্কিল প্যাক নামানো যায়নি"
                continue
            }
            totalBytes += body.toByteArray(Charsets.UTF_8).size
            val m = SkillPackCodec.decodeManifest(body, seed, MAX_PACK_FILES)
            if (m != null) {
                allManifestPacks.addAll(m.allPackUrls)
                allManifestCore.addAll(m.coreUrls)
                allManifestRoutes.putAll(m.routes)
                val toFetch = if (onDemand) m.coreUrls else m.allPackUrls
                for (u in toFetch) if (u !in visited && queue.size + visited.size < MAX_PACK_FILES) queue.addLast(u)
            } else {
                val parsed = SkillPackCodec.decode(body, defaultSource = "remote", maxRules = MAX_REMOTE_RULES - collected.size)
                if (parsed.isNotEmpty()) {
                    loadedPackUrls.add(seed)
                    for (r in parsed) collected[r.id] = r
                }
            }
        }

        while (queue.isNotEmpty() && loadedPackUrls.size < MAX_PACK_FILES && collected.size < MAX_REMOTE_RULES) {
            val url = queue.removeFirst()
            if (!visited.add(url)) continue
            val remainingBytes = (MAX_TOTAL_BYTES - totalBytes).coerceAtLeast(0)
            if (remainingBytes < 1024) break
            val (body, err) = downloadHttpsJson(url, minOf(MAX_PACK_BYTES, remainingBytes))
            if (err != null || body == null) {
                lastError = err ?: "❌ স্কিল প্যাক নামানো যায়নি"
                continue
            }
            totalBytes += body.toByteArray(Charsets.UTF_8).size
            val parsed = SkillPackCodec.decode(body, defaultSource = "remote", maxRules = MAX_REMOTE_RULES - collected.size)
            if (parsed.isNotEmpty()) {
                loadedPackUrls.add(url)
                for (r in parsed) collected[r.id] = r
            }
        }

        if (allManifestPacks.isNotEmpty()) {
            combinedManifest = SkillPackManifest(
                coreUrls = allManifestCore.toList(),
                allPackUrls = allManifestPacks.toList(),
                routes = allManifestRoutes,
                loadedUrls = loadedPackUrls.toSet(),
                updatedAtMs = System.currentTimeMillis()
            )
        }

        if (collected.isEmpty()) {
            return lastError ?: "⚠️ কোনো বৈধ নিরাপদ স্কিল পাওয়া যায়নি"
        }
        synchronized(this) {
            // Replace only remote rules; preserve all user custom & learned rules.
            rules.entries.removeAll { it.value.source == "remote" }
            for (r in collected.values) rules[r.id] = r
            manifest = combinedManifest
            inFlightUrls.clear()
            failedUrlAtMs.clear()
            rebuildIndex()
            persist()
            persistManifest()
        }
        val pendingCount = combinedManifest?.let { m -> m.allPackUrls.count { it !in m.loadedUrls } } ?: 0
        return when {
            onDemand && pendingCount > 0 ->
                "✅ ${collected.size}টি কোর স্কিল সিঙ্ক হয়েছে • ${pendingCount}টি অ্যাপ প্যাক দরকারে অটো-লোড হবে"
            loadedPackUrls.size > 1 ->
                "✅ ${collected.size}টি রিমোট স্কিল (${loadedPackUrls.size}টি প্যাক) সিঙ্ক ও ক্যাশ হয়েছে"
            else ->
                "✅ ${collected.size}টি রিমোট স্কিল সিঙ্ক ও ক্যাশ হয়েছে"
        }
    }

    /**
     * Non-blocking lazy loader: when an app is opened and a matching pack is not yet cached,
     * downloads ONLY that pack in a background daemon thread so memory & initial sync stay tiny.
     */
    fun ensurePackForApp(pkg: String, goal: String = "", onLoaded: ((String) -> Unit)? = null) {
        val now = System.currentTimeMillis()
        val toFetch: List<String> = synchronized(this) {
            val m = manifest ?: return
            val candidates = AppPackRouter.selectPacksForApp(m, pkg, goal, maxToLoad = 2)
            candidates.filter { url ->
                if (url in inFlightUrls) return@filter false
                val lastFail = failedUrlAtMs[url] ?: 0L
                now - lastFail > FAILED_RETRY_COOLDOWN_MS
            }.also { inFlightUrls.addAll(it) }
        }
        if (toFetch.isEmpty()) return

        Thread({
            for (url in toFetch) {
                val (body, err) = downloadHttpsJson(url, MAX_PACK_BYTES)
                if (err != null || body == null) {
                    synchronized(this) {
                        inFlightUrls.remove(url)
                        failedUrlAtMs[url] = System.currentTimeMillis()
                    }
                    continue
                }
                val parsed = synchronized(this) {
                    val room = (MAX_REMOTE_RULES - rules.values.count { it.source == "remote" }).coerceAtLeast(0)
                    SkillPackCodec.decode(body, defaultSource = "remote", maxRules = room)
                }
                val fileName = url.substringAfterLast('/')
                synchronized(this) {
                    inFlightUrls.remove(url)
                    for (r in parsed) rules[r.id] = r
                    val cur = manifest
                    if (cur != null) {
                        manifest = cur.copy(
                            loadedUrls = cur.loadedUrls + url,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    }
                    rebuildIndex()
                    persist()
                    persistManifest()
                }
                if (parsed.isNotEmpty()) {
                    onLoaded?.invoke("📦 অন-ডিমান্ড স্কিল প্যাক লোড হয়েছে: $fileName (${parsed.size}টি নিয়ম)")
                }
            }
        }, "DivePilot-SkillLazy").apply {
            isDaemon = true
            start()
        }
    }

    private fun load() {
        try {
            if (file.exists()) {
                SkillPackCodec.decode(file.readText(), defaultSource = "custom", maxRules = MAX_LOAD_RULES)
                    .forEach { rules[it.id] = it }
            }
        } catch (_: Exception) {}
        try {
            if (manifestFile.exists()) {
                manifest = SkillPackCodec.decodeManifest(
                    manifestFile.readText(),
                    basePackUrl = "https://local.cache/skills/divepilot-skills.json",
                    maxPacks = MAX_PACK_FILES
                )
            }
        } catch (_: Exception) {}
    }

    private fun persist() {
        try { file.writeText(SkillPackCodec.encode(rules.values.toList())) } catch (_: Exception) {}
    }

    private fun persistManifest() {
        try {
            val m = manifest
            if (m == null) {
                if (manifestFile.exists()) manifestFile.delete()
            } else {
                manifestFile.writeText(SkillPackCodec.encodeManifest(m))
            }
        } catch (_: Exception) {}
    }

    companion object {
        const val MAX_PACK_BYTES = 10 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 30 * 1024 * 1024
        const val MAX_REMOTE_RULES = 35_000
        const val MAX_LOAD_RULES = 36_000
        const val MAX_PACK_FILES = 24
        const val FAILED_RETRY_COOLDOWN_MS = 10 * 60_000L

        @Volatile private var instance: SkillPackStore? = null
        fun get(context: Context): SkillPackStore =
            instance ?: synchronized(this) {
                instance ?: SkillPackStore(context.applicationContext).also { instance = it }
            }
    }
}
