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
    val updatedAtMs: Long = 0L,
    val tier: Int = 1,              // 0 = executable 0-LLM, 1 = core app rule, 2 = state-gated recovery
    val stateGate: String = "",     // "" | "keyboard_open" | "no_change" | "popup" | "stuck"
    val selectorResId: String = "", // exact Android view resource-id fragment
    val selectorLabel: String = "", // exact UI label / synonym
    val selectorKind: String = "",  // "button" | "input" | ""
    val actionType: String = "",    // "tap" | "deeplink" | ""
    val deeplink: String = "",      // safe optional URI template
    val failCount: Int = 0          // health counter; >= 2 quarantines remote/Tier-0 rules
) {
    val isQuarantined: Boolean get() = source == "remote" && failCount >= 2
}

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

    private val allowedDeeplinkSchemes = setOf(
        "https", "youtube", "fb", "whatsapp", "geo", "market", "tg", "instagram", "spotify", "mailto", "tel"
    )

    fun isSafeDeeplink(raw: String): Boolean {
        val uri = raw.trim()
        if (uri.isEmpty() || uri.length > 240) return false
        val colon = uri.indexOf(':')
        if (colon <= 0) return false
        val scheme = uri.substring(0, colon).lowercase()
        if (scheme !in allowedDeeplinkSchemes) return false
        if ("javascript:" in uri.lowercase() || ".." in uri) return false
        return true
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
            trimmed.startsWith("//") -> null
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
            if (r.tier != 1) append(",\"tier\":").append(r.tier)
            if (r.stateGate.isNotBlank()) append(",\"state\":\"").append(esc(r.stateGate)).append('"')
            if (r.selectorResId.isNotBlank()) append(",\"res\":\"").append(esc(r.selectorResId)).append('"')
            if (r.selectorLabel.isNotBlank()) append(",\"label\":\"").append(esc(r.selectorLabel)).append('"')
            if (r.selectorKind.isNotBlank()) append(",\"kind\":\"").append(esc(r.selectorKind)).append('"')
            if (r.actionType.isNotBlank()) append(",\"act\":\"").append(esc(r.actionType)).append('"')
            if (r.deeplink.isNotBlank()) append(",\"uri\":\"").append(esc(r.deeplink)).append('"')
            if (r.failCount > 0) append(",\"fails\":").append(r.failCount)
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

    fun decode(
        json: String?,
        defaultSource: String = "remote",
        maxRules: Int = SkillPackStore.MAX_REMOTE_RULES,
        blockBankingPackages: Boolean = false
    ): List<SkillRule> {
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
            val stateGate = ActionParser.stringField(obj, "state")?.trim()?.lowercase().orEmpty()
                .takeIf { it in SkillRetriever.VALID_STATE_GATES }.orEmpty()
            val rawTier = ActionParser.intField(obj, "tier")
                ?: if (stateGate.isNotBlank()) 2 else 1
            val tier = rawTier.coerceIn(0, 2)
            val selectorResId = ActionParser.stringField(obj, "res")?.trim().orEmpty().take(48)
            val selectorLabel = ActionParser.stringField(obj, "label")?.trim().orEmpty().take(60)
            val selectorKind = ActionParser.stringField(obj, "kind")?.trim()?.lowercase().orEmpty()
                .takeIf { it == "button" || it == "input" }.orEmpty()
            val actionType = ActionParser.stringField(obj, "act")?.trim()?.lowercase().orEmpty()
                .takeIf { it == "tap" || it == "deeplink" }.orEmpty()
            val rawUri = ActionParser.stringField(obj, "uri")?.trim().orEmpty()
            val deeplink = if (isSafeDeeplink(rawUri)) rawUri else ""
            val audit = SkillPackSecurityAuditor.auditRule(
                pkgPrefix = pkg,
                ruleText = cleanRule,
                deeplink = deeplink,
                selectorLabel = selectorLabel,
                blockBankingPackages = blockBankingPackages
            )
            if (!audit.safe) continue
            val failCount = (ActionParser.intField(obj, "fails") ?: 0).coerceAtLeast(0)
            out.add(
                SkillRule(
                    id = id,
                    pkgPrefix = pkg,
                    intentTags = tags,
                    rule = cleanRule,
                    source = src,
                    successCount = (ActionParser.intField(obj, "count") ?: 1).coerceAtLeast(1),
                    enabled = ActionParser.boolField(obj, "enabled") ?: true,
                    updatedAtMs = ActionParser.doubleField(obj, "updated")?.toLong() ?: now,
                    tier = tier,
                    stateGate = stateGate,
                    selectorResId = selectorResId,
                    selectorLabel = selectorLabel,
                    selectorKind = selectorKind,
                    actionType = actionType,
                    deeplink = deeplink,
                    failCount = failCount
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
    val VALID_STATE_GATES = setOf("keyboard_open", "no_change", "popup", "stuck")
    private val wordRegex = Regex("[\\p{L}\\p{M}\\p{N}_]{2,}")
    private val stopWords = setOf(
        "the", "and", "for", "with", "from", "this", "that", "into", "after", "then",
        "or", "in", "on", "to", "of", "by", "at", "is", "it", "be",
        "করো", "করে", "দাও", "যদি", "হলে", "থেকে", "দিয়ে", "দিয়ে", "জন্য", "এবং", "তারপর"
    )
    val noiseTags = setOf(
        "or", "fast", "context", "kb", "ui", "tap", "click", "anim", "row", "chip",
        "nav", "header", "dark", "strip", "grid", "sheet", "state", "verify"
    )
    private const val MAX_TOKEN_CACHE = 40_000
    private val ruleTokenCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    private val asciiWordRe = Regex("^[a-z]{3,14}$")

    fun tokenize(text: String): Set<String> =
        wordRegex.findAll(text.lowercase())
            .map { it.value }
            .filter { it !in stopWords }
            .toSet()

    /** Expands raw goal tokens with Banglish -> Bangla phonetic candidates for fast cross-script retrieval. */
    fun expandGoalTokens(goal: String): Set<String> {
        val base = tokenize(goal)
        if (base.isEmpty()) return emptySet()
        val expanded = LinkedHashSet<String>(base.size + 8)
        for (tok in base) {
            if (tok !in noiseTags) expanded.add(tok)
            if (asciiWordRe.matches(tok)) {
                BanglaPhonetic.candidates(tok).take(2).forEach { bn ->
                    val clean = bn.trim().lowercase()
                    if (clean.length >= 2 && clean !in stopWords) expanded.add(clean)
                }
            }
        }
        return if (expanded.isEmpty()) base else expanded
    }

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
        tokenize(text).filter { it !in noiseTags }.take(6).toList()

    fun matchesLiveElement(r: SkillRule, liveElements: List<ScreenElement>): Boolean {
        if (liveElements.isEmpty() || (r.selectorResId.isBlank() && r.selectorLabel.isBlank())) return false
        for (el in liveElements) {
            if (el.state.contains("disabled", ignoreCase = true)) continue
            if (r.selectorKind.isNotBlank() && el.kind != r.selectorKind) continue
            if (r.selectorResId.isNotBlank() && el.resId.equals(r.selectorResId, ignoreCase = true)) return true
            if (r.selectorLabel.length >= 2 && ClickPrecisionGuard.labelsCompatible(r.selectorLabel, el.label)) return true
        }
        return false
    }

    fun selectForPrompt(
        rules: List<SkillRule>,
        pkg: String,
        goal: String,
        maxRules: Int = 5,
        semanticScores: Map<String, Float> = emptyMap(),
        idfWeights: Map<String, Float> = emptyMap(),
        liveElements: List<ScreenElement> = emptyList(),
        activeStates: Set<String> = emptySet()
    ): List<SkillRule> {
        if (rules.isEmpty() || maxRules <= 0) return emptyList()
        val lowPkg = pkg.trim().lowercase()
        val goalTokens = expandGoalTokens(goal)
        val keepCap = (maxRules * 4).coerceAtLeast(16)
        val cmp = compareBy<Pair<SkillRule, Float>> { it.second }.thenBy { it.first.updatedAtMs }
        val minHeap = java.util.PriorityQueue(keepCap + 2, cmp)

        var minHeadScore = Float.NEGATIVE_INFINITY
        for (r in rules) {
            if (!r.enabled || r.isQuarantined || r.rule.isBlank()) continue
            val isWildcard = r.pkgPrefix == "*"
            if (!isWildcard && (lowPkg.isBlank() || !lowPkg.startsWith(r.pkgPrefix, ignoreCase = true))) {
                continue
            }
            // State-gated Tier-2 recovery rules only surface when that state is actually active.
            if (r.tier == 2 && r.stateGate.isNotBlank() && r.stateGate !in activeStates) {
                continue
            }
            var score = if (isWildcard) 2f else 12f
            score += when {
                r.source == "custom" -> 7f
                r.source == "learned" -> (5 + r.successCount.coerceAtMost(6)).toFloat()
                r.tier == 0 -> 4f + (r.successCount.coerceAtMost(4)).toFloat()
                r.tier == 2 && r.stateGate in activeStates -> 5f
                else -> 2f
            }
            if (r.deeplink.isNotBlank() && SkillPackCodec.isSafeDeeplink(r.deeplink)) score += 1.5f
            if (r.failCount > 0) score -= r.failCount * 3f
            if (goalTokens.isNotEmpty()) {
                var tagScore = 0f
                var tagHits = 0
                for (tag in r.intentTags) {
                    if (tag in noiseTags) continue
                    val idf = idfWeights[tag] ?: 1.2f
                    if (tag in goalTokens) {
                        tagScore += 5f * idf
                        tagHits++
                    } else if (tag.length >= 4) {
                        var subMatched = false
                        for (gt in goalTokens) {
                            if (gt.length >= 4 && (gt.contains(tag) || tag.contains(gt))) {
                                subMatched = true
                                break
                            }
                        }
                        if (subMatched) {
                            tagScore += 3.2f * idf
                            tagHits++
                        }
                    }
                }
                if (tagHits > 0) score += tagScore
                if (tagHits > 0 || r.source != "remote" || rules.size <= 4000) {
                    val ruleTokens = cachedRuleTokens(r)
                    var ruleMatches = 0
                    for (gt in goalTokens) {
                        if (gt in ruleTokens) ruleMatches++
                    }
                    if (ruleMatches > 0) score += ruleMatches * 1.8f
                }
            }
            if (liveElements.isNotEmpty() && matchesLiveElement(r, liveElements)) {
                score += 6.5f
            }
            semanticScores[r.id]?.let { score += it }
            if (minHeap.size >= keepCap && score < minHeadScore) continue
            val cand = r to score
            if (minHeap.size < keepCap) {
                minHeap.offer(cand)
                if (minHeap.size >= keepCap) {
                    minHeadScore = minHeap.peek()?.second ?: Float.NEGATIVE_INFINITY
                }
            } else {
                val head = minHeap.peek()
                if (head != null && cmp.compare(cand, head) > 0) {
                    minHeap.poll()
                    minHeap.offer(cand)
                    minHeadScore = minHeap.peek()?.second ?: Float.NEGATIVE_INFINITY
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
    private val tier0Buckets = HashMap<String, MutableList<SkillRule>>()
    private val pkgTokenIndex = HashMap<String, HashMap<String, MutableList<SkillRule>>>()
    private val idfWeights = HashMap<String, Float>()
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
        tier0Buckets.clear()
        pkgTokenIndex.clear()
        idfWeights.clear()
        priorityRules.clear()
        val df = HashMap<String, Int>()
        var activeCount = 0
        for (r in rules.values) {
            if (!r.enabled || r.isQuarantined) continue
            activeCount++
            pkgBuckets.getOrPut(r.pkgPrefix) { ArrayList() }.add(r)
            if (r.tier == 0 && (r.selectorResId.isNotBlank() || r.selectorLabel.isNotBlank() || r.deeplink.isNotBlank())) {
                tier0Buckets.getOrPut(r.pkgPrefix) { ArrayList(4) }.add(r)
            }
            if (r.source != "remote") {
                priorityRules.add(r)
            }
            val tokenMap = pkgTokenIndex.getOrPut(r.pkgPrefix) { HashMap() }
            val seenDocTags = HashSet<String>(r.intentTags.size)
            for (tag in r.intentTags) {
                val key = tag.lowercase()
                if (key.length >= 2 && key !in SkillRetriever.noiseTags) {
                    tokenMap.getOrPut(key) { ArrayList(2) }.add(r)
                    if (seenDocTags.add(key)) df[key] = (df[key] ?: 0) + 1
                }
            }
        }
        val n = activeCount.coerceAtLeast(1).toDouble()
        for ((tag, freq) in df) {
            // Smooth BM25-style IDF clamped to 0.7..3.5 so rare specific tags always outrank generic words.
            val w = (kotlin.math.ln((n + 1.0) / (freq.toDouble() + 1.0)) * 0.45 + 0.7).toFloat()
            idfWeights[tag] = w.coerceIn(0.7f, 3.5f)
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

        val goalTokens = if (goal.isNotBlank()) SkillRetriever.expandGoalTokens(goal) else emptySet()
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
            if (!r.isQuarantined && seenIds.add(r.id)) out.add(r)
        }
        for (r in priorityRules) {
            if (r.pkgPrefix == "*" || (lowPkg.isNotBlank() && lowPkg.startsWith(r.pkgPrefix, ignoreCase = true))) {
                addUnique(r)
            }
        }
        for (prefix in matchedPrefixes) {
            tier0Buckets[prefix]?.forEach(::addUnique)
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

    /**
     * 0-LLM deterministic Tier-0 executable skill matcher (< 1ms).
     * Fires ONLY when a verified, non-quarantined Tier-0 rule's trigger strongly matches
     * the user's goal AND its resource-id / label uniquely matches a live enabled element.
     */
    @Synchronized fun tryMatchExecutableSkill(
        pkg: String,
        goal: String,
        liveElements: List<ScreenElement>,
        recentHistory: List<String> = emptyList()
    ): Pair<SkillRule, AgentAction>? {
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isBlank() || goal.isBlank() || liveElements.isEmpty()) return null
        val goalTokens = SkillRetriever.expandGoalTokens(goal)
        if (goalTokens.isEmpty()) return null
        val candidates = ArrayList<SkillRule>()
        for ((prefix, list) in tier0Buckets) {
            if (prefix == "*" || lowPkg.startsWith(prefix, ignoreCase = true)) {
                candidates.addAll(list)
            }
        }
        if (candidates.isEmpty()) return null
        val explicitNav = ZeroLlmAntiLoop.isExplicitNavGoal(goal)
        val hasOpenSearch = ZeroLlmAntiLoop.hasOpenSearchInput(liveElements)
        var best: Triple<SkillRule, ScreenElement, Float>? = null
        for (r in candidates) {
            if (!r.enabled || r.isQuarantined || r.actionType != "tap") continue
            if (!SkydiveActionCache.isSafeToCache(goal, r.selectorLabel, r.selectorResId, sensitive = false)) continue
            if (!explicitNav && SkydiveActionCache.isTransientNavTarget(r.selectorLabel, r.selectorResId)) continue
            val isSearchRule = r.selectorLabel.contains("search", ignoreCase = true) ||
                r.selectorResId.contains("search", ignoreCase = true)
            if (isSearchRule && r.selectorKind != "input" && hasOpenSearch) continue
            val triggerTokens = r.intentTags.filter { it !in SkillRetriever.noiseTags }
            val actionMatches = triggerTokens.count { it in goalTokens && !isAppNameOnlyTag(it, r.pkgPrefix) }
            if (actionMatches == 0) continue
            val matchedTriggers = triggerTokens.count { it in goalTokens }
            val matches = liveElements.filter { el ->
                !el.state.contains("disabled", ignoreCase = true) &&
                    el.cx in 0..1000 && el.cy in 0..1000 &&
                    (r.selectorKind.isBlank() || el.kind == r.selectorKind) &&
                    (
                        (r.selectorResId.isNotBlank() && el.resId.equals(r.selectorResId, ignoreCase = true)) ||
                            (r.selectorLabel.length >= 2 && ClickPrecisionGuard.labelsCompatible(r.selectorLabel, el.label))
                        )
            }
            if (matches.size != 1) continue // strictly unambiguous
            val target = matches[0]
            if (!explicitNav && SkydiveActionCache.isTransientNavTarget(target.label, target.resId)) continue
            if (isSearchRule && target.kind == "button" && hasOpenSearch) continue
            if (ZeroLlmAntiLoop.wasRecentlyTapped(target.id, target.label.ifBlank { r.selectorLabel }, recentHistory, windowEntries = 12)) continue
            val score = matchedTriggers * 4f + (if (r.pkgPrefix == "*") 0f else 8f) +
                (if (r.selectorResId.isNotBlank() && target.resId.equals(r.selectorResId, ignoreCase = true)) 6f else 2f) +
                r.successCount.coerceAtMost(5) * 0.5f - r.failCount * 3f
            if (best == null || score > best.third) {
                best = Triple(r, target, score)
            }
        }
        val winner = best ?: return null
        if (winner.third < 10f) return null
        val (rule, el, _) = winner
        return rule to AgentAction(
            action = "tap",
            x = el.cx,
            y = el.cy,
            targetId = el.id,
            reason = "⚡ SkillExec: ${el.label.ifBlank { rule.selectorResId }.take(26)}",
            confidence = 0.95
        )
    }

    /**
     * Resolves a safe Tier-0 deeplink shortcut for direct ACTION_VIEW execution
     * (bypasses 2-4 UI clicks on supported apps). Never allows unsafe URI schemes.
     */
    @Synchronized fun tryMatchDeeplink(pkg: String, goal: String): Pair<SkillRule, String>? {
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isBlank() || goal.isBlank()) return null
        val goalTokens = SkillRetriever.expandGoalTokens(goal)
        if (goalTokens.isEmpty()) return null
        val query = extractSearchQuery(goal)
        var best: Triple<SkillRule, String, Float>? = null
        for ((prefix, list) in tier0Buckets) {
            if (prefix == "*" || !lowPkg.startsWith(prefix, ignoreCase = true)) continue
            for (r in list) {
                if (!r.enabled || r.isQuarantined || r.deeplink.isBlank()) continue
                if (!SkillPackCodec.isSafeDeeplink(r.deeplink)) continue
                if (!SkydiveActionCache.isSafeToCache(goal, r.selectorLabel.ifBlank { "deeplink" }, r.selectorResId, sensitive = false)) continue
                val triggerTokens = r.intentTags.filter { it !in SkillRetriever.noiseTags }
                val actionMatches = triggerTokens.count { it in goalTokens && !isAppNameOnlyTag(it, r.pkgPrefix) }
                if (actionMatches == 0) continue
                val resolvedUri = resolveDeeplinkUri(r.deeplink, goal, query) ?: continue
                val matched = triggerTokens.count { it in goalTokens }
                val queryTemplateBonus = if (query.isNotBlank() && isQueryTemplate(r.deeplink)) 10f else 0f
                val score = matched * 4f + queryTemplateBonus + r.successCount.coerceAtMost(4) * 0.5f - r.failCount * 3f
                if (best == null || score > best.third) best = Triple(r, resolvedUri, score)
            }
        }
        val winner = best ?: return null
        if (winner.third < 4f) return null
        return winner.first to winner.second
    }

    /** Runtime health loop: auto-promotes working skills and quarantines broken ones (failCount >= 2). */
    @Volatile private var healthDirty = false

    @Synchronized fun recordSkillOutcome(skillId: String, succeeded: Boolean) {
        val existing = rules[skillId] ?: return
        val updated = if (succeeded) {
            existing.copy(
                successCount = existing.successCount + 1,
                failCount = 0,
                updatedAtMs = System.currentTimeMillis()
            )
        } else {
            existing.copy(
                failCount = existing.failCount + 1,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        rules[skillId] = updated
        healthDirty = true
        if (!succeeded && updated.isQuarantined) {
            rebuildIndex()
        }
    }

    /** Flushes pending skill promotion/quarantine counts once per task (zero per-tap disk I/O). */
    @Synchronized fun flushHealthIfDirty() {
        if (!healthDirty) return
        persist()
        healthDirty = false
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
        if (!SkillPackSecurityAuditor.auditRule(pkg, cleanRule).safe) return null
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

    @Synchronized fun promptBlock(
        pkg: String,
        goal: String,
        maxRules: Int = 5,
        liveElements: List<ScreenElement> = emptyList(),
        activeStates: Set<String> = emptySet()
    ): String {
        val candidates = candidateRulesForLocked(pkg, goal)
        val selected = SkillRetriever.selectForPrompt(
            candidates, pkg, goal, maxRules,
            idfWeights = idfWeights,
            liveElements = liveElements,
            activeStates = activeStates
        )
        return SkillRetriever.formatPromptBlock(selected)
    }

    /**
     * Zero-blocking hybrid RAG retrieval:
     * - Uses BM25/IDF weights + Banglish phonetic expansion + state-gated Tier-2 filtering + live screen matching.
     * - Applies cached Gemini Embedding 2 / 1 scores synchronously (0 ms) and warms vectors asynchronously.
     */
    fun promptBlockWithEmbeddings(
        pkg: String,
        goal: String,
        geminiKey: String,
        maxRules: Int = 5,
        liveElements: List<ScreenElement> = emptyList(),
        activeStates: Set<String> = emptySet()
    ): String {
        val (snapshot, idfSnapshot) = synchronized(this) {
            candidateRulesForLocked(pkg, goal) to HashMap(idfWeights)
        }
        if (snapshot.isEmpty()) return ""
        val prefiltered = SkillRetriever.selectForPrompt(
            snapshot, pkg, goal, maxRules = 20,
            idfWeights = idfSnapshot,
            liveElements = liveElements,
            activeStates = activeStates
        )
        if (geminiKey.isBlank() || prefiltered.size <= maxRules || !GeminiEmbeddingClient.isAvailable()) {
            return SkillRetriever.formatPromptBlock(prefiltered.take(maxRules))
        }
        val cachedScores = GeminiEmbeddingClient.getCachedSkillScores(goal, prefiltered)
        if (cachedScores.isEmpty()) {
            GeminiEmbeddingClient.warmSkillScoresAsync(geminiKey, goal, prefiltered)
            return SkillRetriever.formatPromptBlock(prefiltered.take(maxRules))
        }
        val finalSelected = SkillRetriever.selectForPrompt(
            prefiltered, pkg, goal, maxRules = maxRules,
            semanticScores = cachedScores,
            idfWeights = idfSnapshot,
            liveElements = liveElements,
            activeStates = activeStates
        )
        return SkillRetriever.formatPromptBlock(finalSelected)
    }

    /**
     * Fetch with the deny-default host allowlist: built-in hosts (GitHub
     * raw) or the exact host(s) the user configured as the sync seed.
     * A remote manifest therefore cannot direct fetches to arbitrary
     * hosts, and redirects are re-checked hop by hop instead of being
     * followed blindly. HTTPS only, no credentials, no private IPs.
     */
    private fun downloadHttpsJson(
        url: String,
        maxBytes: Int,
        userConfiguredHosts: Set<String> = emptySet(),
        redirectsLeft: Int = 3
    ): Pair<String?, String?> {
        if (!url.startsWith("https://", ignoreCase = true)) {
            return null to "❌ কেবল HTTPS লিংক অনুমোদিত"
        }
        val rejection = HostAllowlist.rejectionReason(url, userConfiguredHosts)
        if (rejection != null) {
            return null to "❌ হোস্ট অনুমোদিত নয় ($rejection): " +
                (HostAllowlist.configuredHost(url) ?: "unknown")
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                conn = null
                if (location.isBlank() || redirectsLeft <= 0) {
                    return null to "❌ স্কিল প্যাক নামানো যায়নি (HTTP $code redirect)"
                }
                val resolved = try {
                    java.net.URI(url).resolve(location).toString()
                } catch (_: Exception) {
                    ""
                }
                if (resolved.isBlank()) {
                    return null to "❌ স্কিল প্যাক redirect লিংক অবৈধ"
                }
                return downloadHttpsJson(
                    resolved, maxBytes, userConfiguredHosts, redirectsLeft - 1
                )
            }
            if (code !in 200..299) {
                null to "❌ স্কিল প্যাক নামানো যায়নি (HTTP $code)"
            } else {
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                conn.inputStream.use { stream ->
                    while (true) {
                        val n = stream.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            return null to "❌ ফাইলটি অনেক বড় (সর্বোচ্চ ${maxBytes / (1024 * 1024)} MB)"
                        }
                        buf.write(chunk, 0, n)
                    }
                }
                buf.toString("UTF-8") to null
            }
        } catch (e: Exception) {
            null to "❌ নেটওয়ার্ক ত্রুটি: ${e.message?.take(100) ?: "unknown"}"
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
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

        // Only the seed host(s) the user typed (+ built-ins) may be fetched;
        // manifest-listed packs on other hosts are refused.
        val seedHosts = seeds.mapNotNull { HostAllowlist.configuredHost(it) }.toSet()
        for (seed in seeds) {
            if (!visited.add(seed)) continue
            val remainingBytes = (MAX_TOTAL_BYTES - totalBytes).coerceAtLeast(0)
            if (remainingBytes < 1024) break
            val (body, err) = downloadHttpsJson(
                seed, minOf(MAX_PACK_BYTES, remainingBytes), seedHosts
            )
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
                val parsed = SkillPackCodec.decode(body, defaultSource = "remote", maxRules = MAX_REMOTE_RULES - collected.size, blockBankingPackages = true)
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
            val (body, err) = downloadHttpsJson(
                url, minOf(MAX_PACK_BYTES, remainingBytes), seedHosts
            )
            if (err != null || body == null) {
                lastError = err ?: "❌ স্কিল প্যাক নামানো যায়নি"
                continue
            }
            totalBytes += body.toByteArray(Charsets.UTF_8).size
            val parsed = SkillPackCodec.decode(body, defaultSource = "remote", maxRules = MAX_REMOTE_RULES - collected.size, blockBankingPackages = true)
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

        // Lazy packs were vetted against the seed host at sync time; the
        // core/loaded URLs carry that host. Anything else is refused.
        val vettedHosts = synchronized(this) {
            val m = manifest
            ((m?.coreUrls ?: emptyList()) + (m?.loadedUrls ?: emptySet()))
                .mapNotNull { HostAllowlist.configuredHost(it) }.toSet()
        }
        Thread({
            for (url in toFetch) {
                val (body, err) = downloadHttpsJson(url, MAX_PACK_BYTES, vettedHosts)
                if (err != null || body == null) {
                    synchronized(this) {
                        inFlightUrls.remove(url)
                        failedUrlAtMs[url] = System.currentTimeMillis()
                    }
                    continue
                }
                val parsed = synchronized(this) {
                    val room = (MAX_REMOTE_RULES - rules.values.count { it.source == "remote" }).coerceAtLeast(0)
                    SkillPackCodec.decode(body, defaultSource = "remote", maxRules = room, blockBankingPackages = true)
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
                SkillPackCodec.decode(file.readText(), defaultSource = "custom", maxRules = MAX_LOAD_RULES, blockBankingPackages = true)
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

        private val appLeadRe = Regex(
            """(?i)^\s*(?:please\s+)?(?:youtube\s+music|play\s+store|youtube|yt|facebook\s+lite|fb\s+lite|facebook|fb|instagram|ig|tiktok|whatsapp|google\s+maps|google|maps|chrome|brave|firefox|edge|duckduckgo|daraz|rokomari|chaldal|bikroy|amazon|flipkart|aliexpress|ebay|foodpanda|spotify|reddit|twitter|x|linkedin|pinterest|wikipedia|github|telegram)\s*(?:এ|তে|-এ|-তে|on|in)?\s+"""
        )
        private val searchLeadRe = Regex(
            """(?i)^\s*(?:please\s+)?(?:search(?:\s+for)?|find|সার্চ\s+করো|সার্চ|খোঁজো|খুজো|খুঁজে\s+দাও|খুজে\s+দাও)\s+"""
        )
        private val searchTrailRe = Regex(
            """(?i)\s*(?:লিখে\s*সার্চ\s*করো|সার্চ\s*করো|সার্চ\s*কর|খোঁজো|খুজো|খুঁজে\s*দাও|খুজে\s*দাও|দেখাও|search\s*করো|search)\s*$"""
        )

        private val compoundClauseRe = Regex(
            """(?i)\b(and\s+play|and\s+open|then\s+|first\s+video|second\s+video|subscribe|download|like\s+it|comment)\b|তারপর|এরপর|প্রথম\s+ভিডিও|করে\s+প্লে|করে\s+চালা|করে\s+লাইক|সাবস্ক্রাইব"""
        )

        private val genericAppNameTags = setOf(
            "facebook", "fb", "katana", "instagram", "ig", "youtube", "yt", "tiktok", "musically",
            "whatsapp", "messenger", "orca", "telegram", "chrome", "brave", "firefox", "edge",
            "maps", "spotify", "daraz", "rokomari", "chaldal", "bikroy", "amazon", "flipkart",
            "aliexpress", "ebay", "foodpanda", "pathao", "uber", "netflix", "hoichoi", "chorki",
            "reddit", "twitter", "linkedin", "pinterest", "wikipedia", "github", "bkash", "nagad",
            "ফেসবুক", "ইউটিউব", "ইনস্টাগ্রাম", "হোয়াটসঅ্যাপ", "মেসেঞ্জার", "টেলিগ্রাম", "দারাজ",
            "রকমারি", "চালডাল", "বিক্রয়", "বিকাশ", "নগদ", "ম্যাপস", "স্পটিফাই", "গুগল"
        )

        internal fun isAppNameOnlyTag(tag: String, pkgPrefix: String): Boolean {
            val low = tag.trim().lowercase()
            if (low.isBlank()) return true
            if (low in genericAppNameTags) return true
            if (pkgPrefix != "*" && low.length >= 4 && pkgPrefix.lowercase().split('.').any { it == low }) {
                return true
            }
            return false
        }

        fun isQueryTemplate(template: String): Boolean =
            "{q}" in template || (template.contains("results") && "search_query=" !in template)

        private val fulfilledQueryParamRe = Regex(
            """(?i)(?:[?&](?:q|search_query|k|search|term|keywords|query|SearchText|_nkw)=[^&\s]+|spotify:search:[^\s]+|chaldal\.com/search/[^\s]+)"""
        )

        fun isQueryFulfilledDeeplink(uri: String): Boolean =
            fulfilledQueryParamRe.containsMatchIn(uri)

        /** Resolves `{q}` placeholder or YouTube `results` deeplink templates safely; returns null if missing required query. */
        fun resolveDeeplinkUri(template: String, goal: String, preExtractedQuery: String? = null): String? {
            if (!SkillPackCodec.isSafeDeeplink(template)) return null
            val query = preExtractedQuery ?: extractSearchQuery(goal)
            val resolved = when {
                "{q}" in template -> {
                    if (query.isBlank()) return null
                    if (!SkydiveActionCache.isSafeToCache(query, "deeplink", "", sensitive = false)) return null
                    val enc = java.net.URLEncoder.encode(query, "UTF-8")
                    template.replace("{q}", enc)
                }
                template.contains("results") && "search_query=" !in template -> {
                    if (query.isBlank()) return template
                    if (!SkydiveActionCache.isSafeToCache(query, "deeplink", "", sensitive = false)) return null
                    val enc = java.net.URLEncoder.encode(query, "UTF-8")
                    val sep = if ('?' in template) "&" else "?"
                    "${template}${sep}search_query=$enc"
                }
                else -> template
            }
            if ("{q}" in resolved || !SkillPackCodec.isSafeDeeplink(resolved)) return null
            return resolved
        }

        /** Extracts clean search query text when a user command requests a single search phrase. */
        fun extractSearchQuery(goal: String): String {
            val low = goal.lowercase()
            if (listOf("search", "find", "সার্চ", "খোঁজো", "খুজো", "খুঁজে", "খুজে").none { it in low }) return ""
            if (compoundClauseRe.containsMatchIn(low)) return ""
            val cleaned = goal.trim()
                .replace(appLeadRe, "")
                .replace(searchLeadRe, "")
                .replace(searchTrailRe, "")
                .trim(' ', '"', '\'', '।', '.', ',', '-')
            if (cleaned.length < 2 || cleaned.length > 64) return ""
            if (cleaned.lowercase() == low.trim()) return ""
            return cleaned
        }

        /**
         * Builds a composite 0-LLM search sequence (tap search -> type query -> enter)
         * when a Tier-0 search rule matches a live element and the user gave a clear query.
         * Leaves x/y/targetId empty on the type step when the tapped target is a button icon
         * so typing targets the newly opened focused EditText instead of the old icon corner.
         */
        fun buildCompositeSearchBatch(
            rule: SkillRule,
            tapAction: AgentAction,
            goal: String
        ): List<AgentAction> {
            val isSearchRule = rule.selectorLabel.contains("search", ignoreCase = true) ||
                rule.selectorResId.contains("search", ignoreCase = true)
            if (!isSearchRule) return listOf(tapAction)
            val query = extractSearchQuery(goal)
            if (query.isBlank() || !SkydiveActionCache.isSafeToCache(query, rule.selectorLabel, rule.selectorResId, false)) {
                return listOf(tapAction)
            }
            val keepCoords = rule.selectorKind == "input"
            val typeStep = AgentAction(
                action = "type",
                x = if (keepCoords) tapAction.x else -1,
                y = if (keepCoords) tapAction.y else -1,
                targetId = if (keepCoords) tapAction.targetId else "",
                text = query,
                reason = "⚡ SkillExec টাইপ: ${query.take(24)}",
                confidence = 0.92
            )
            val enterStep = AgentAction(
                action = "enter",
                reason = "⚡ SkillExec সার্চ সাবমিট",
                confidence = 0.92
            )
            return listOf(tapAction, typeStep, enterStep)
        }

        @Volatile private var instance: SkillPackStore? = null
        fun get(context: Context): SkillPackStore =
            instance ?: synchronized(this) {
                instance ?: SkillPackStore(context.applicationContext).also { instance = it }
            }
    }
}
