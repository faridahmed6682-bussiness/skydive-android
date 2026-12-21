package com.farid.divepilot

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.Reader
import java.io.Writer
import java.net.HttpURLConnection
import java.net.URL

/**
 * Externalizable Skydive-style Skill & Rule Store.
 * Supports up to 1,000,000 rules across 200 category/app packs OUTSIDE the APK (remote JSON / GitHub Raw)
 * with On-Demand lazy loading, disk-sharded pack caching, O(1) package buckets, and top-5 RAG prompt injection.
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

/** Per-pack disk shard metadata so up to 1,000,000 skills never overload RAM or rewrite on every edit. */
data class PackCacheMeta(
    val url: String,
    val fileName: String,
    val ruleCount: Int,
    val pkgs: List<String> = emptyList(),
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

    fun encodeToWriter(rules: Iterable<SkillRule>, writer: Writer) {
        writer.write("{\"skills\":[")
        var first = true
        for (r in rules) {
            if (!first) writer.write(",") else first = false
            writer.write("{\"id\":\"")
            writer.write(esc(r.id))
            writer.write("\",\"pkg\":\"")
            writer.write(esc(r.pkgPrefix))
            writer.write("\",\"rule\":\"")
            writer.write(esc(r.rule))
            writer.write("\",\"source\":\"")
            writer.write(esc(r.source))
            writer.write("\",\"count\":")
            writer.write(r.successCount.toString())
            writer.write(",\"enabled\":")
            writer.write(r.enabled.toString())
            writer.write(",\"updated\":")
            writer.write(r.updatedAtMs.toString())
            writer.write(",\"tags\":[")
            r.intentTags.forEachIndexed { tIdx, tag ->
                if (tIdx > 0) writer.write(",")
                writer.write("\"")
                writer.write(esc(tag))
                writer.write("\"")
            }
            writer.write("]}")
        }
        writer.write("]}")
    }

    fun encodePackIndex(items: Collection<PackCacheMeta>): String = buildString {
        append("{\"packs\":[")
        items.forEachIndexed { idx, p ->
            if (idx > 0) append(',')
            append("{\"url\":\"").append(esc(p.url)).append('"')
            append(",\"file\":\"").append(esc(p.fileName)).append('"')
            append(",\"count\":").append(p.ruleCount)
            append(",\"updated\":").append(p.updatedAtMs)
            append(",\"pkgs\":[")
            p.pkgs.forEachIndexed { pIdx, pkg ->
                if (pIdx > 0) append(',')
                append('"').append(esc(pkg)).append('"')
            }
            append("]}")
        }
        append("]}")
    }

    fun decodePackIndex(json: String?): List<PackCacheMeta> {
        if (json.isNullOrBlank()) return emptyList()
        val body = extractArrayBody(json, "packs") ?: return emptyList()
        val out = ArrayList<PackCacheMeta>()
        for (obj in extractObjects(body)) {
            val url = ActionParser.stringField(obj, "url")?.trim().orEmpty()
            val file = ActionParser.stringField(obj, "file")?.trim().orEmpty()
            if (url.isBlank() || file.isBlank() || file.contains('/') || file.contains('\\') || file.contains("..")) continue
            val count = (ActionParser.intField(obj, "count") ?: 0).coerceAtLeast(0)
            val updated = ActionParser.doubleField(obj, "updated")?.toLong() ?: 0L
            val pkgs = parseStringArray(extractArrayBody(obj, "pkgs"), maxLength = 120, maxItems = 5000, lowercase = true)
            out.add(PackCacheMeta(url, file, count, pkgs, updated))
        }
        return out
    }

    private fun parseRuleObject(obj: String, defaultSource: String, now: Long): SkillRule? {
        val rawRule = ActionParser.stringField(obj, "rule")
            ?: ActionParser.stringField(obj, "tip")
            ?: return null
        val cleanRule = SkillPrivacy.normalizeRule(rawRule)
        if (!SkillPrivacy.isSafeRule(cleanRule)) return null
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
        return SkillRule(
            id = id,
            pkgPrefix = pkg,
            intentTags = tags,
            rule = cleanRule,
            source = src,
            successCount = (ActionParser.intField(obj, "count") ?: 1).coerceAtLeast(1),
            enabled = ActionParser.boolField(obj, "enabled") ?: true,
            updatedAtMs = ActionParser.doubleField(obj, "updated")?.toLong() ?: now
        )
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
            parseRuleObject(obj, defaultSource, now)?.let { out.add(it) }
        }
        return out
    }

    /**
     * Streaming skill JSON decoder: parses one `{...}` rule object at a time directly from a `Reader`
     * so 10-25 MB remote packs never duplicate full JSON strings in RAM.
     */
    fun decodeStream(
        reader: Reader,
        defaultSource: String = "remote",
        maxRules: Int = SkillPackStore.MAX_REMOTE_RULES
    ): List<SkillRule> {
        if (maxRules <= 0) return emptyList()
        val br = if (reader is BufferedReader) reader else BufferedReader(reader, 16 * 1024)
        val out = ArrayList<SkillRule>()
        val now = System.currentTimeMillis()

        var topDepth = 0
        var inString = false
        var escape = false
        var readingTopKey = false
        val keyBuf = StringBuilder(32)
        var lastTopKey = ""
        var expectingColon = false
        var expectingSkillsArray = false
        var skipArrayDepth = 0

        var inSkillsArray = false
        var objDepth = 0
        val objBuf = StringBuilder(512)

        while (true) {
            val code = br.read()
            if (code < 0) break
            val c = code.toChar()

            if (!inSkillsArray) {
                if (inString) {
                    if (escape) {
                        if (readingTopKey && keyBuf.length < 40) keyBuf.append(c)
                        escape = false
                    } else if (c == '\\') {
                        escape = true
                    } else if (c == '"') {
                        inString = false
                        if (readingTopKey) {
                            lastTopKey = keyBuf.toString()
                            readingTopKey = false
                            expectingColon = true
                        }
                    } else if (readingTopKey && keyBuf.length < 40) {
                        keyBuf.append(c)
                    }
                    continue
                }

                if (skipArrayDepth > 0) {
                    when (c) {
                        '"' -> inString = true
                        '[' -> skipArrayDepth++
                        ']' -> skipArrayDepth--
                    }
                    continue
                }

                if (c == '"') {
                    inString = true
                    if (topDepth == 1 && !expectingSkillsArray) {
                        readingTopKey = true
                        keyBuf.setLength(0)
                    }
                    expectingColon = false
                    continue
                }

                if (c.isWhitespace()) continue

                if (expectingColon) {
                    if (c == ':') {
                        expectingColon = false
                        expectingSkillsArray = (lastTopKey == "skills")
                        continue
                    }
                    expectingColon = false
                }

                if (expectingSkillsArray) {
                    expectingSkillsArray = false
                    if (c == '[') {
                        inSkillsArray = true
                        continue
                    }
                }

                when (c) {
                    '[' -> {
                        if (topDepth == 0) {
                            inSkillsArray = true
                        } else {
                            skipArrayDepth = 1
                        }
                    }
                    '{' -> topDepth++
                    '}' -> if (topDepth > 0) topDepth--
                }
            } else {
                if (objDepth == 0) {
                    if (c.isWhitespace() || c == ',') continue
                    if (c == ']') break
                    if (c == '{') {
                        objDepth = 1
                        inString = false
                        escape = false
                        objBuf.setLength(0)
                        objBuf.append('{')
                    }
                    continue
                }

                if (objBuf.length < 8192) objBuf.append(c)
                if (inString) {
                    if (escape) {
                        escape = false
                    } else if (c == '\\') {
                        escape = true
                    } else if (c == '"') {
                        inString = false
                    }
                } else {
                    when (c) {
                        '"' -> inString = true
                        '{' -> objDepth++
                        '}' -> {
                            objDepth--
                            if (objDepth == 0) {
                                parseRuleObject(objBuf.toString(), defaultSource, now)?.let { out.add(it) }
                                objBuf.setLength(0)
                                if (out.size >= maxRules) break
                            }
                        }
                    }
                }
            }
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

/**
 * Matches the active Android package & goal to the right lazy-loaded skill pack(s),
 * using explicit manifest `routes` first and smart category filename matching as fallback.
 */
object AppPackRouter {
    private val pkgToCategoryTokens: List<Pair<List<String>, List<String>>> = listOf(
        listOf("facebook", "instagram", "threads", "twitter", "linkedin", "snapchat", "reddit", "pinterest", "discord", "quora", "bluesky", "tumblr", "mastodon") to listOf("social", "comment"),
        listOf("youtube", "tiktok", "musically", "netflix", "hoichoi", "chorki", "toffee", "bongo", "twitch", "vimeo", "snackvideo", "likee", "primevideo", "disney") to listOf("video", "stream"),
        listOf("whatsapp", "orca", "mlite", "messenger", "telegram", "imoim", "viber", "signal", "line", "wechat", "zoom", "teams", "truecaller", "dialer", "contacts", "messaging", "sms") to listOf("chat", "messag", "call", "etiquette"),
        listOf("chrome", "firefox", "edge", "brave", "opera", "duckduckgo", "browser", "emmx", "quicksearchbox", "wikipedia") to listOf("browser", "search", "web", "form"),
        listOf("daraz", "amazon", "aliexpress", "ebay", "shopee", "lazada", "flipkart", "meesho", "myntra", "chaldal", "bikroy", "rokomari", "temu", "shein", "etsy", "alibaba") to listOf("ecom", "shop"),
        listOf("foodpanda", "pathao", "ubercab", "uber", "bolt", "grab", "swiggy", "zomato", "doordash", "shohoz", "obhai", "indrive", "hungrynaki") to listOf("food", "ride", "delivery"),
        listOf("maps", "waze", "booking", "airbnb", "agoda", "tripadvisor", "skyscanner", "flightradar") to listOf("map", "travel"),
        listOf("gmail", "outlook", "yahoo", "docs", "drive", "sheets", "slides", "keep", "calendar", "notion", "obsidian", "todoist", "trello", "slack", "office", "acrobat", "camscanner") to listOf("prod", "doc", "mail", "chat"),
        listOf("capcut", "lemon.lv", "inshot", "canva", "picsart", "snapseed", "lightroom", "photos", "kinemaster", "frontrow.vlog", "vneditor", "alight", "remini", "pixellab", "photoroom") to listOf("photo", "edit"),
        listOf("android.settings", "vending", "nbu.files", "deskclock", "calculator", "camera", "gallery", "gboard", "weather", "translate", "shareit", "zapya") to listOf("system", "util", "keyboard"),
        listOf("duolingo", "coursera", "udemy", "khan", "quizlet", "kindle", "medium", "substack", "bbc", "prothom", "shikho", "tenminuteschool", "10minute") to listOf("learn", "news", "book"),
        listOf("spotify", "soundcloud", "shazam", "deezer", "jiosaavn", "mxtech", "vlc", "play.games") to listOf("entertain", "music", "game"),
        listOf("bkash", "nagad", "rocket", "upay", "paypal", "wise", "revolut", "splitwise", "wallet", "gpay", "paisa") to listOf("finance", "bangladesh", "south_asia"),
        listOf("mygp", "myrobi", "mybl", "banglalink", "teletalk", "bdjobs", "riddmik", "daraz", "pathao", "chaldal", "rokomari", "bikroy", "hoichoi", "chorki", "toffee", "shikho") to listOf("bangladesh", "south_asia")
    )

    private val goalToPackTokens: List<Pair<List<String>, List<String>>> = listOf(
        listOf("chat", "reply", "message", "dm", "inbox", "চ্যাট", "রিপ্লাই", "মেসেজ", "ইনবক্স", "পাঠাও") to listOf("chat", "messag", "etiquette"),
        listOf("comment", "কমেন্ট", "পোস্ট", "post", "like", "share", "শেয়ার") to listOf("comment", "social"),
        listOf("form", "apply", "ফর্ম", "পূরণ", "type", "টাইপ") to listOf("form", "recovery", "core")
    )

    fun selectPacksForApp(
        manifest: SkillPackManifest?,
        pkg: String,
        goal: String = "",
        maxToLoad: Int = 3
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

        // 2. Category keyword fallback from package name + goal intent tokens against pack filename
        val lowGoal = goal.lowercase()
        val haystack = "$lowPkg $lowGoal"
        val matchedCategoryTokens = LinkedHashSet<String>()
        for ((appKeys, catTokens) in pkgToCategoryTokens) {
            if (appKeys.any { it in haystack }) matchedCategoryTokens.addAll(catTokens)
        }
        for ((goalKeys, catTokens) in goalToPackTokens) {
            if (goalKeys.any { it in lowGoal }) matchedCategoryTokens.addAll(catTokens)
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
    private val packIndexFile = File(context.filesDir, "divepilot-skill-pack-index.json")
    private val packsDir = File(context.filesDir, "skill_packs").apply { mkdirs() }

    private val rules = LinkedHashMap<String, SkillRule>()
    private val pkgBuckets = HashMap<String, LinkedHashMap<String, SkillRule>>()
    private val packMeta = LinkedHashMap<String, PackCacheMeta>()
    private val hydratedPacks = LinkedHashMap<String, MutableList<String>>(16, 0.75f, true)
    private var inRamRemoteNonCoreCount = 0
    private var manifest: SkillPackManifest? = null
    private val inFlightUrls = HashSet<String>()
    private val failedUrlAtMs = HashMap<String, Long>()

    init { load() }

    private fun putInMemory(r: SkillRule) {
        val prev = rules.put(r.id, r)
        if (prev != null && prev.pkgPrefix != r.pkgPrefix) {
            pkgBuckets[prev.pkgPrefix]?.let { b ->
                b.remove(r.id)
                if (b.isEmpty()) pkgBuckets.remove(prev.pkgPrefix)
            }
        }
        pkgBuckets.getOrPut(r.pkgPrefix) { LinkedHashMap() }[r.id] = r
        if (prev == null && r.source == "remote" && r.pkgPrefix != "*") {
            inRamRemoteNonCoreCount++
        } else if (prev != null) {
            val wasNonCoreRemote = prev.source == "remote" && prev.pkgPrefix != "*"
            val isNonCoreRemote = r.source == "remote" && r.pkgPrefix != "*"
            if (wasNonCoreRemote && !isNonCoreRemote) inRamRemoteNonCoreCount--
            if (!wasNonCoreRemote && isNonCoreRemote) inRamRemoteNonCoreCount++
        }
    }

    private fun removeFromMemory(id: String): SkillRule? {
        val old = rules.remove(id) ?: return null
        pkgBuckets[old.pkgPrefix]?.let { b ->
            b.remove(id)
            if (b.isEmpty()) pkgBuckets.remove(old.pkgPrefix)
        }
        if (old.source == "remote" && old.pkgPrefix != "*") {
            inRamRemoteNonCoreCount = (inRamRemoteNonCoreCount - 1).coerceAtLeast(0)
        }
        return old
    }

    private fun packFileName(url: String): String =
        "pack_${url.hashCode().toUInt().toString(16)}.json"

    private fun savePackShard(fileName: String, packRules: List<SkillRule>) {
        try {
            packsDir.mkdirs()
            val outFile = File(packsDir, fileName)
            outFile.bufferedWriter(Charsets.UTF_8).use { w ->
                SkillPackCodec.encodeToWriter(packRules, w)
            }
        } catch (_: Exception) {}
    }

    private fun loadPackShard(fileName: String, maxRules: Int): List<SkillRule> {
        return try {
            val f = File(packsDir, fileName)
            if (!f.exists()) emptyList()
            else f.bufferedReader(Charsets.UTF_8).use { r ->
                SkillPackCodec.decodeStream(r, defaultSource = "remote", maxRules = maxRules)
            }
        } catch (_: Exception) { emptyList() }
    }

    private fun evictColdRemotePacksLocked() {
        if (inRamRemoteNonCoreCount <= MAX_RAM_REMOTE_RULES) return
        val coreSet = manifest?.coreUrls?.toSet().orEmpty()
        val it = hydratedPacks.entries.iterator()
        while (it.hasNext() && inRamRemoteNonCoreCount > MAX_RAM_REMOTE_RULES) {
            val entry = it.next()
            if (entry.key in coreSet) continue
            for (id in entry.value) {
                val cur = rules[id]
                if (cur != null && cur.source == "remote" && cur.pkgPrefix != "*") {
                    removeFromMemory(id)
                }
            }
            it.remove()
        }
    }

    private fun hydrateMatchingDiskPacksLocked(pkg: String) {
        if (packMeta.isEmpty()) return
        val lowPkg = pkg.trim().lowercase()
        val toHydrate = ArrayList<PackCacheMeta>()
        for (meta in packMeta.values) {
            if (meta.url in hydratedPacks) {
                hydratedPacks[meta.url] // refresh LRU order
                continue
            }
            val matches = meta.pkgs.any { p ->
                p == "*" || (lowPkg.isNotBlank() && lowPkg.startsWith(p, ignoreCase = true))
            }
            if (matches) toHydrate.add(meta)
        }
        for (meta in toHydrate) {
            val loaded = loadPackShard(meta.fileName, MAX_REMOTE_RULES)
            if (loaded.isEmpty()) continue
            val nonCoreIds = ArrayList<String>()
            for (r in loaded) {
                putInMemory(r)
                if (r.pkgPrefix != "*") nonCoreIds.add(r.id)
            }
            hydratedPacks[meta.url] = nonCoreIds
        }
        if (toHydrate.isNotEmpty()) evictColdRemotePacksLocked()
    }

    private fun candidateRulesForLocked(pkg: String): List<SkillRule> {
        val lowPkg = pkg.trim().lowercase()
        val out = ArrayList<SkillRule>(128)
        pkgBuckets["*"]?.values?.let { out.addAll(it) }
        if (lowPkg.isNotBlank()) {
            pkgBuckets[lowPkg]?.values?.let { out.addAll(it) }
            for ((prefix, bucket) in pkgBuckets) {
                if (prefix != "*" && prefix != lowPkg && lowPkg.startsWith(prefix, ignoreCase = true)) {
                    out.addAll(bucket.values)
                }
            }
        }
        return out
    }

    @Synchronized fun previewRules(limit: Int = 40): List<SkillRule> {
        if (limit <= 0) return emptyList()
        val custom = ArrayList<SkillRule>()
        val learned = ArrayList<SkillRule>()
        val remote = ArrayList<SkillRule>()
        for (r in rules.values) {
            when (r.source) {
                "custom" -> custom.add(r)
                "learned" -> learned.add(r)
                else -> if (remote.size < limit) remote.add(r)
            }
        }
        custom.sortByDescending { it.updatedAtMs }
        learned.sortByDescending { it.updatedAtMs }
        remote.sortByDescending { it.updatedAtMs }
        return (custom + learned + remote).take(limit)
    }

    @Synchronized fun all(): List<SkillRule> = previewRules(250)

    @Synchronized fun counts(): Triple<Int, Int, Int> {
        var custom = 0; var inRamRemote = 0; var learned = 0
        for (r in rules.values) when (r.source) {
            "custom" -> custom++
            "learned" -> learned++
            else -> inRamRemote++
        }
        val shardedRemote = packMeta.values.sumOf { it.ruleCount }
        return Triple(custom, maxOf(inRamRemote, shardedRemote), learned)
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
        putInMemory(item)
        persistUserRules()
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
                putInMemory(
                    existing.copy(
                        successCount = existing.successCount + 1,
                        updatedAtMs = now,
                        intentTags = (existing.intentTags + item.intentTags).distinct().take(12)
                    )
                )
            } else {
                putInMemory(item.copy(updatedAtMs = now))
                added++
            }
        }
        persistUserRules()
        return added
    }

    @Synchronized fun remove(id: String): Boolean {
        val removed = removeFromMemory(id) ?: return false
        if (removed.source != "remote") persistUserRules()
        return true
    }

    @Synchronized fun cachedPacksCount(): Int =
        maxOf(manifest?.loadedUrls?.size ?: 0, packMeta.size)

    @Synchronized fun pendingPacksCount(): Int {
        val m = manifest ?: return 0
        return m.allPackUrls.count { it !in m.loadedUrls }
    }

    @Synchronized fun clearRemote() {
        val remoteIds = rules.values.filter { it.source == "remote" }.map { it.id }
        for (id in remoteIds) removeFromMemory(id)
        manifest = null
        packMeta.clear()
        hydratedPacks.clear()
        inFlightUrls.clear()
        failedUrlAtMs.clear()
        try { if (manifestFile.exists()) manifestFile.delete() } catch (_: Exception) {}
        try { if (packIndexFile.exists()) packIndexFile.delete() } catch (_: Exception) {}
        try { packsDir.listFiles()?.forEach { it.delete() } } catch (_: Exception) {}
        persistUserRules()
    }

    @Synchronized fun clearAll() {
        rules.clear()
        pkgBuckets.clear()
        inRamRemoteNonCoreCount = 0
        manifest = null
        packMeta.clear()
        hydratedPacks.clear()
        inFlightUrls.clear()
        failedUrlAtMs.clear()
        try { if (manifestFile.exists()) manifestFile.delete() } catch (_: Exception) {}
        try { if (packIndexFile.exists()) packIndexFile.delete() } catch (_: Exception) {}
        try { packsDir.listFiles()?.forEach { it.delete() } } catch (_: Exception) {}
        persistUserRules()
    }

    @Synchronized fun promptBlock(pkg: String, goal: String, maxRules: Int = 5): String {
        hydrateMatchingDiskPacksLocked(pkg)
        val candidates = candidateRulesForLocked(pkg)
        val selected = SkillRetriever.selectForPrompt(candidates, pkg, goal, maxRules)
        return SkillRetriever.formatPromptBlock(selected)
    }

    private fun downloadHttpsToTempFile(url: String, maxBytes: Int): Pair<File?, String?> {
        if (!url.startsWith("https://", ignoreCase = true)) {
            return null to "❌ কেবল HTTPS লিংক অনুমোদিত"
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            connectTimeout = 12_000
            readTimeout = 25_000
        }
        var tmpFile: File? = null
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                null to "❌ স্কিল প্যাক নামানো যায়নি (HTTP $code)"
            } else {
                packsDir.mkdirs()
                tmpFile = File.createTempFile("dp_dl_", ".tmp", packsDir)
                val stream = conn.inputStream
                val buf = ByteArray(16 * 1024)
                var total = 0
                tmpFile.outputStream().use { fos ->
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            tmpFile.delete()
                            return null to "❌ ফাইলটি অনেক বড় (সর্বোচ্চ ${maxBytes / (1024 * 1024)} MB)"
                        }
                        fos.write(buf, 0, n)
                    }
                }
                tmpFile to null
            }
        } catch (e: Exception) {
            try { tmpFile?.delete() } catch (_: Exception) {}
            null to "❌ নেটওয়ার্ক ত্রুটি: ${e.message?.take(100) ?: "unknown"}"
        } finally {
            conn.disconnect()
        }
    }

    private fun parseTempPackFile(tmp: File, url: String, maxRules: Int): Pair<SkillPackManifest?, List<SkillRule>> {
        val len = tmp.length()
        if (len <= 512L * 1024L) {
            val text = tmp.readText(Charsets.UTF_8)
            val m = SkillPackCodec.decodeManifest(text, url, MAX_PACK_FILES)
            if (m != null) return m to emptyList()
        }
        val parsed = tmp.bufferedReader(Charsets.UTF_8).use { r ->
            SkillPackCodec.decodeStream(r, defaultSource = "remote", maxRules = maxRules)
        }
        return null to parsed
    }

    /**
     * Hybrid sync supporting up to 1,000,000 rules across 200 packs:
     * - Streams each download via temp files & saves sharded pack files on disk (`skill_packs/`).
     * - In On-Demand mode, fetches only `core` packs immediately and indexes up to 200 packs for lazy load.
     * - In Full Sync mode, downloads all packs up to 1,000,000 rules and keeps up to 120,000 hot rules in RAM.
     */
    fun syncFromRemote(rawUrlOrRepo: String, onDemand: Boolean = true): String {
        val seeds = SkillPackCodec.resolvePackUrls(rawUrlOrRepo)
        if (seeds.isEmpty()) {
            return "❌ সঠিক HTTPS URL অথবা owner/repo লিখুন"
        }
        val loadedPackUrls = LinkedHashSet<String>()
        val newMeta = LinkedHashMap<String, PackCacheMeta>()
        val newCoreRules = ArrayList<Pair<String, List<SkillRule>>>()
        var totalRemoteSaved = 0
        var totalBytes = 0L
        var lastError: String? = null

        val queue = ArrayDeque<String>()
        val visited = LinkedHashSet<String>()
        val allManifestPacks = LinkedHashSet<String>()
        val allManifestCore = LinkedHashSet<String>()
        val allManifestRoutes = LinkedHashMap<String, List<String>>()

        fun handlePackDownload(url: String, allowManifest: Boolean) {
            val remainingBytes = (MAX_TOTAL_BYTES - totalBytes).coerceAtLeast(0L)
            if (remainingBytes < 1024L) return
            val cap = minOf(MAX_PACK_BYTES.toLong(), remainingBytes).toInt()
            val (tmp, err) = downloadHttpsToTempFile(url, cap)
            if (err != null || tmp == null) {
                lastError = err ?: "❌ স্কিল প্যাক নামানো যায়নি"
                return
            }
            try {
                totalBytes += tmp.length()
                val room = (MAX_REMOTE_RULES - totalRemoteSaved).coerceAtLeast(0)
                val (m, parsed) = parseTempPackFile(tmp, url, room)
                if (allowManifest && m != null) {
                    allManifestPacks.addAll(m.allPackUrls)
                    allManifestCore.addAll(m.coreUrls)
                    allManifestRoutes.putAll(m.routes)
                    val toFetch = if (onDemand) m.coreUrls else m.allPackUrls
                    for (u in toFetch) {
                        if (u !in visited && queue.size + visited.size < MAX_PACK_FILES) queue.addLast(u)
                    }
                } else if (parsed.isNotEmpty()) {
                    val fName = packFileName(url)
                    savePackShard(fName, parsed)
                    val pkgs = parsed.map { it.pkgPrefix }.distinct()
                    newMeta[url] = PackCacheMeta(url, fName, parsed.size, pkgs, System.currentTimeMillis())
                    loadedPackUrls.add(url)
                    totalRemoteSaved += parsed.size
                    newCoreRules.add(url to parsed)
                }
            } finally {
                try { tmp.delete() } catch (_: Exception) {}
            }
        }

        for (seed in seeds) {
            if (!visited.add(seed)) continue
            handlePackDownload(seed, allowManifest = true)
        }
        while (queue.isNotEmpty() && loadedPackUrls.size < MAX_PACK_FILES && totalRemoteSaved < MAX_REMOTE_RULES) {
            val url = queue.removeFirst()
            if (!visited.add(url)) continue
            handlePackDownload(url, allowManifest = false)
        }

        val combinedManifest = if (allManifestPacks.isNotEmpty()) {
            SkillPackManifest(
                coreUrls = allManifestCore.toList(),
                allPackUrls = allManifestPacks.toList(),
                routes = allManifestRoutes,
                loadedUrls = loadedPackUrls.toSet(),
                updatedAtMs = System.currentTimeMillis()
            )
        } else null

        if (totalRemoteSaved == 0) {
            return lastError ?: "⚠️ কোনো বৈধ নিরাপদ স্কিল পাওয়া যায়নি"
        }
        synchronized(this) {
            val oldIds = rules.values.filter { it.source == "remote" }.map { it.id }
            for (id in oldIds) removeFromMemory(id)
            hydratedPacks.clear()
            packMeta.clear()
            // Remove stale shard files no longer in newMeta
            val keepFiles = newMeta.values.mapTo(HashSet()) { it.fileName }
            try {
                packsDir.listFiles()?.forEach { f ->
                    if (f.name.startsWith("pack_") && f.name !in keepFiles) f.delete()
                }
            } catch (_: Exception) {}
            packMeta.putAll(newMeta)
            manifest = combinedManifest
            inFlightUrls.clear()
            failedUrlAtMs.clear()

            for ((url, packRules) in newCoreRules) {
                val nonCoreIds = ArrayList<String>()
                for (r in packRules) {
                    putInMemory(r)
                    if (r.pkgPrefix != "*") nonCoreIds.add(r.id)
                }
                hydratedPacks[url] = nonCoreIds
            }
            evictColdRemotePacksLocked()
            persistUserRules()
            persistManifest()
            persistPackIndex()
        }
        val pendingCount = combinedManifest?.let { m -> m.allPackUrls.count { it !in m.loadedUrls } } ?: 0
        return when {
            onDemand && pendingCount > 0 ->
                "✅ ${totalRemoteSaved}টি কোর স্কিল সিঙ্ক হয়েছে • ${pendingCount}টি অ্যাপ প্যাক দরকারে অটো-লোড হবে"
            loadedPackUrls.size > 1 ->
                "✅ ${totalRemoteSaved}টি রিমোট স্কিল (${loadedPackUrls.size}টি প্যাক) সিঙ্ক ও ক্যাশ হয়েছে"
            else ->
                "✅ ${totalRemoteSaved}টি রিমোট স্কিল সিঙ্ক ও ক্যাশ হয়েছে"
        }
    }

    /**
     * Non-blocking lazy loader: when an app is opened and a matching pack is not yet cached,
     * downloads ONLY that pack in a background daemon thread and caches it as a disk shard.
     */
    fun ensurePackForApp(pkg: String, goal: String = "", onLoaded: ((String) -> Unit)? = null) {
        val now = System.currentTimeMillis()
        val toFetch: List<String> = synchronized(this) {
            val m = manifest ?: return
            val candidates = AppPackRouter.selectPacksForApp(m, pkg, goal, maxToLoad = 3)
            candidates.filter { url ->
                if (url in inFlightUrls) return@filter false
                val lastFail = failedUrlAtMs[url] ?: 0L
                now - lastFail > FAILED_RETRY_COOLDOWN_MS
            }.also { inFlightUrls.addAll(it) }
        }
        if (toFetch.isEmpty()) return

        Thread({
            for (url in toFetch) {
                val (tmp, err) = downloadHttpsToTempFile(url, MAX_PACK_BYTES)
                if (err != null || tmp == null) {
                    synchronized(this) {
                        inFlightUrls.remove(url)
                        failedUrlAtMs[url] = System.currentTimeMillis()
                    }
                    continue
                }
                val parsed = try {
                    val room = synchronized(this) {
                        (MAX_REMOTE_RULES - packMeta.values.sumOf { it.ruleCount }).coerceAtLeast(0)
                    }
                    tmp.bufferedReader(Charsets.UTF_8).use { r ->
                        SkillPackCodec.decodeStream(r, defaultSource = "remote", maxRules = room)
                    }
                } finally {
                    try { tmp.delete() } catch (_: Exception) {}
                }
                val fileName = url.substringAfterLast('/')
                synchronized(this) {
                    inFlightUrls.remove(url)
                    if (parsed.isNotEmpty()) {
                        val shardName = packFileName(url)
                        savePackShard(shardName, parsed)
                        val pkgs = parsed.map { it.pkgPrefix }.distinct()
                        packMeta[url] = PackCacheMeta(url, shardName, parsed.size, pkgs, System.currentTimeMillis())
                        val nonCoreIds = ArrayList<String>()
                        for (r in parsed) {
                            putInMemory(r)
                            if (r.pkgPrefix != "*") nonCoreIds.add(r.id)
                        }
                        hydratedPacks[url] = nonCoreIds
                        evictColdRemotePacksLocked()
                        val cur = manifest
                        if (cur != null) {
                            manifest = cur.copy(
                                loadedUrls = cur.loadedUrls + url,
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                        persistManifest()
                        persistPackIndex()
                    }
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
                file.bufferedReader(Charsets.UTF_8).use { r ->
                    SkillPackCodec.decodeStream(r, defaultSource = "custom", maxRules = MAX_LOAD_RULES)
                }.forEach { putInMemory(it) }
            }
        } catch (_: Exception) {}
        try {
            if (manifestFile.exists()) {
                manifest = SkillPackCodec.decodeManifest(
                    manifestFile.readText(Charsets.UTF_8),
                    basePackUrl = "https://local.cache/skills/divepilot-skills.json",
                    maxPacks = MAX_PACK_FILES
                )
            }
        } catch (_: Exception) {}
        try {
            if (packIndexFile.exists()) {
                val metas = SkillPackCodec.decodePackIndex(packIndexFile.readText(Charsets.UTF_8))
                for (m in metas) packMeta[m.url] = m
                // Always hydrate core / universal ("*") packs + recent packs within RAM cap
                val ordered = metas.sortedByDescending { "*" in it.pkgs }
                for (m in ordered) {
                    if (inRamRemoteNonCoreCount >= MAX_RAM_REMOTE_RULES && "*" !in m.pkgs) continue
                    val loaded = loadPackShard(m.fileName, MAX_REMOTE_RULES)
                    if (loaded.isNotEmpty()) {
                        val nonCoreIds = ArrayList<String>()
                        for (r in loaded) {
                            putInMemory(r)
                            if (r.pkgPrefix != "*") nonCoreIds.add(r.id)
                        }
                        hydratedPacks[m.url] = nonCoreIds
                    }
                }
                evictColdRemotePacksLocked()
            }
        } catch (_: Exception) {}
    }

    private fun persistUserRules() {
        try {
            val keepInMain = if (packMeta.isEmpty()) {
                rules.values
            } else {
                rules.values.filter { it.source != "remote" }
            }
            file.bufferedWriter(Charsets.UTF_8).use { w ->
                SkillPackCodec.encodeToWriter(keepInMain, w)
            }
        } catch (_: Exception) {}
    }

    private fun persistManifest() {
        try {
            val m = manifest
            if (m == null) {
                if (manifestFile.exists()) manifestFile.delete()
            } else {
                manifestFile.writeText(SkillPackCodec.encodeManifest(m), Charsets.UTF_8)
            }
        } catch (_: Exception) {}
    }

    private fun persistPackIndex() {
        try {
            if (packMeta.isEmpty()) {
                if (packIndexFile.exists()) packIndexFile.delete()
            } else {
                packIndexFile.writeText(SkillPackCodec.encodePackIndex(packMeta.values), Charsets.UTF_8)
            }
        } catch (_: Exception) {}
    }

    companion object {
        const val MAX_PACK_BYTES = 25 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 250L * 1024L * 1024L
        const val MAX_REMOTE_RULES = 1_000_000
        const val MAX_LOAD_RULES = 1_050_000
        const val MAX_RAM_REMOTE_RULES = 120_000
        const val MAX_PACK_FILES = 200
        const val FAILED_RETRY_COOLDOWN_MS = 10 * 60_000L

        @Volatile private var instance: SkillPackStore? = null
        fun get(context: Context): SkillPackStore =
            instance ?: synchronized(this) {
                instance ?: SkillPackStore(context.applicationContext).also { instance = it }
            }
    }
}
