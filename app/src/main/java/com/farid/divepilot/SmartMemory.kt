package com.farid.divepilot

import java.io.File

/**
 * Pure-Kotlin parser for local user facts / personal aliases ("মনে রাখো ...", "remember ...")
 * and alias expansion so DivePilot resolves "আম্মু", "বস", "বাসা", or preferred apps without
 * cloud uploads or extra prompts. Strict secret filter blocks passwords/OTP/PIN/bank details.
 */
object PersonalMemoryParser {
    data class RememberedFact(
        val key: String,
        val value: String,
        val isAlias: Boolean,
        val displayBn: String
    )

    private val bnRememberPrefix = Regex(
        """^(?:দয়া\s*করে\s*|দয়া\s*করে\s*)?(?:মনে\s*রাখো|মনে\s*রেখো|সেভ\s*রাখো|সেভ\s*করো)(?:\s*যে)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val enRememberPrefix = Regex(
        """^(?:please\s+)?(?:remember|save)(?:\s+that)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val splitAssignRe = Regex(
        """^(.+?)\s*(?:=|মানে|হলো|হল|হচ্ছে|is|are|means|:)\s*(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val bnMyPrefix = Regex("""^(?:আমার|my)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val secretGuardRe = Regex(
        """(?i)\b(password|passwd|pin|otp|cvv|card|secret|token|nid|passport|bkash|nagad|rocket|bank|account\s*no|ifsc|routing)\b|পাসওয়ার্ড|পাসওয়ার্ড|ওটিপি|পিন|কার্ড|অ্যাকাউন্ট\s*নম্বর"""
    )

    private val aliasKeyMap: Map<String, String> = mapOf(
        "মামা" to "মামা",
        "মা" to "মা",
        "আম্মু" to "আম্মু",
        "আম্মা" to "আম্মা",
        "mom" to "mom",
        "mother" to "mom",
        "আব্বু" to "আব্বু",
        "আব্বা" to "আব্বা",
        "বাবা" to "বাবা",
        "dad" to "dad",
        "father" to "dad",
        "বস" to "বস",
        "boss" to "boss",
        "স্যার" to "স্যার",
        "sir" to "sir",
        "ম্যাম" to "ম্যাম",
        "mam" to "mam",
        "ভাই" to "ভাই",
        "আপু" to "আপু",
        "দিদি" to "দিদি",
        "দাদা" to "দাদা",
        "চাচা" to "চাচা",
        "খালা" to "খালা",
        "মামি" to "মামি",
        "বন্ধু" to "বন্ধু",
        "friend" to "friend",
        "wife" to "wife",
        "বউ" to "বউ"
    )

    fun tryParseRememberCommand(goal: String): RememberedFact? {
        val cleaned = goal.trim().trimEnd('।', '.', '!', '?').trim()
        if (cleaned.length !in 8..140) return null
        if (secretGuardRe.containsMatchIn(cleaned)) return null

        val body = bnRememberPrefix.find(cleaned)?.groupValues?.getOrNull(1)?.trim()
            ?: enRememberPrefix.find(cleaned)?.groupValues?.getOrNull(1)?.trim()
            ?: return null

        val m = splitAssignRe.find(body) ?: return null
        var rawKey = m.groupValues[1].trim().trim('"', '\'', '“', '”')
        val rawVal = m.groupValues[2].trim().trim('"', '\'', '“', '”')
        if (rawKey.length !in 2..40 || rawVal.length !in 2..48) return null
        if (secretGuardRe.containsMatchIn(rawKey) || secretGuardRe.containsMatchIn(rawVal)) return null
        // Reject raw phone/card-like digit sequences (>= 7 consecutive digits)
        if (Regex("""\d{7,}""").containsMatchIn(rawVal)) return null

        bnMyPrefix.find(rawKey)?.groupValues?.getOrNull(1)?.trim()?.let {
            if (it.length >= 2) rawKey = it
        }
        val keyLow = rawKey.lowercase()
        val aliasCanonical = aliasKeyMap[keyLow]
        val finalKey: String
        val isAlias: Boolean
        when {
            aliasCanonical != null -> {
                finalKey = "alias:$aliasCanonical"
                isAlias = true
            }
            keyLow.contains("মিউজিক") || keyLow.contains("music") || keyLow.contains("গান") -> {
                finalKey = "pref_music"
                isAlias = false
            }
            keyLow.contains("ভাষা") || keyLow.contains("language") -> {
                finalKey = "pref_lang"
                isAlias = false
            }
            keyLow.contains("শহর") || keyLow.contains("city") || keyLow.contains("বাসা") || keyLow.contains("address") || keyLow.contains("home") -> {
                finalKey = "pref_home"
                isAlias = false
            }
            keyLow.contains("ব্রাউজার") || keyLow.contains("browser") -> {
                finalKey = "pref_browser"
                isAlias = false
            }
            else -> {
                finalKey = "fact:${keyLow.replace(Regex("""\s+"""), "_").take(26)}"
                isAlias = false
            }
        }
        val display = if (isAlias) "মনে রাখলাম: $rawKey = $rawVal" else "মনে রাখলাম: $rawKey → $rawVal"
        return RememberedFact(finalKey, rawVal, isAlias, display)
    }

    /**
     * Finds stored aliases referenced inside [goal] (e.g. "আম্মু কে মেসেজ দাও" when `alias:আম্মু`
     * is stored), returning `(compactPromptHint, resolvedGoalForMacroOrSearch)`.
     */
    fun matchAliasesInGoal(goal: String, storedPrefs: Map<String, String>): Pair<String, String> {
        if (goal.isBlank() || storedPrefs.isEmpty()) return "" to goal
        val lowGoal = goal.lowercase()
        val hits = ArrayList<Pair<String, String>>(3)
        var rewritten = goal
        for ((k, v) in storedPrefs) {
            if (!k.startsWith("alias:") || v.isBlank()) continue
            val term = k.removePrefix("alias:").trim()
            if (term.length < 2) continue
            val termRegex = Regex("""(?<![\p{L}\p{N}])${Regex.escape(term)}(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
            val matched = if (term.all { it.code < 128 }) {
                termRegex.containsMatchIn(lowGoal)
            } else {
                // Handle Bengali attached suffixes like "আম্মুকে" or "আম্মু-কে"
                val bnRe = Regex("""(?<![\p{L}])${Regex.escape(term)}(?:কে|ের|র|তে|এ)?(?![\p{L}])""")
                bnRe.containsMatchIn(lowGoal)
            }
            if (matched) {
                hits.add(term to v)
                rewritten = if (term.all { it.code < 128 }) {
                    termRegex.replace(rewritten, Regex.escapeReplacement(v))
                } else {
                    Regex("""(?<![\p{L}])${Regex.escape(term)}(?=(?:কে|ের|র|তে|এ)?(?![\p{L}]))""")
                        .replace(rewritten, Regex.escapeReplacement(v))
                }
            }
        }
        if (hits.isEmpty()) return "" to goal
        val hint = "Aliases: " + hits.take(3).joinToString("; ") { "${it.first}=${it.second}" }
        return hint to rewritten
    }
}

/**
 * Cross-session persistent App Experience & Failure-Avoidance Memory (`divepilot-app-experience.json`):
 * 1. Remembers controls where Accessibility `nodeClick` fails and touch gesture works -> instant 1st-try touch.
 * 2. Remembers repeatedly failing controls per `(pkg, screenSig, control)` across runs -> avoids repeating traps.
 * 3. Remembers working scroll direction per `(pkg, screenSig)` when `scroll_down` stalls -> instant directional scroll.
 * Auto-heals when a previously broken element succeeds, and excludes all sensitive/banking packages.
 */
object AppExperienceMemory {
    private const val MAX_ENTRIES = 140
    private const val TTL_MS = 14L * 24 * 60 * 60 * 1000L // 14 days
    private val wsRe = Regex("""\s+""")

    data class Entry(
        val key: String,          // touch|pkg|target  OR  fail|pkg|sig|target  OR  scroll|pkg|sig
        val kind: String,         // "touch" | "fail" | "scroll"
        val pkg: String,
        val screenSig: String = "",
        val target: String = "",
        val value: String = "",   // working scroll direction or fail label
        val count: Int = 1,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }
    private var dirty = false
    private var loadedPath: String? = null

    private fun normTarget(resId: String, label: String): String {
        val cleanRes = resId.trim().lowercase()
        if (cleanRes.length >= 3) return "r:$cleanRes"
        val cleanLbl = wsRe.replace(label.trim().lowercase(), " ").take(44)
        return if (cleanLbl.length >= 2) "l:$cleanLbl" else ""
    }

    private fun isAllowed(pkg: String): Boolean =
        pkg.isNotBlank() && !SpeculativePrefetchPolicy.isSensitivePackage(pkg)

    @Synchronized fun recordTouchGestureRequired(
        pkg: String,
        resId: String,
        label: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isAllowed(pkg)) return false
        val target = normTarget(resId, label)
        if (target.isEmpty()) return false
        val p = pkg.trim().lowercase()
        val k = "touch|$p|$target"
        val prev = entries[k]
        entries[k] = Entry(
            key = k,
            kind = "touch",
            pkg = p,
            target = target,
            value = label.trim().take(32),
            count = (prev?.count ?: 0) + 1,
            updatedAtMs = nowMs
        )
        dirty = true
        return true
    }

    @Synchronized fun shouldPreferTouchGesture(
        pkg: String,
        resId: String,
        label: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isAllowed(pkg)) return false
        val p = pkg.trim().lowercase()
        val keys = ArrayList<String>(2)
        if (resId.trim().length >= 3) keys.add("touch|$p|r:${resId.trim().lowercase()}")
        val lbl = wsRe.replace(label.trim().lowercase(), " ").take(44)
        if (lbl.length >= 2) keys.add("touch|$p|l:$lbl")
        for (k in keys) {
            val e = entries[k] ?: continue
            if (nowMs - e.updatedAtMs <= TTL_MS && e.count >= 1) return true
        }
        return false
    }

    @Synchronized fun recordControlFailure(
        pkg: String,
        screenSig: String,
        resId: String,
        label: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isAllowed(pkg) || screenSig.isBlank()) return false
        val target = normTarget(resId, label)
        if (target.isEmpty()) return false
        val p = pkg.trim().lowercase()
        val s = screenSig.trim()
        val k = "fail|$p|$s|$target"
        val prev = entries[k]
        entries[k] = Entry(
            key = k,
            kind = "fail",
            pkg = p,
            screenSig = s,
            target = target,
            value = label.ifBlank { resId }.trim().take(32),
            count = (prev?.count ?: 0) + 1,
            updatedAtMs = nowMs
        )
        dirty = true
        return true
    }

    @Synchronized fun recordControlSuccess(pkg: String, screenSig: String, resId: String, label: String) {
        if (pkg.isBlank() || screenSig.isBlank()) return
        val p = pkg.trim().lowercase()
        val s = screenSig.trim()
        var removed = false
        if (resId.trim().length >= 3) {
            if (entries.remove("fail|$p|$s|r:${resId.trim().lowercase()}") != null) removed = true
        }
        val lbl = wsRe.replace(label.trim().lowercase(), " ").take(44)
        if (lbl.length >= 2) {
            if (entries.remove("fail|$p|$s|l:$lbl") != null) removed = true
        }
        if (removed) dirty = true
    }

    @Synchronized fun isKnownBroken(
        pkg: String,
        screenSig: String,
        resId: String,
        label: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isAllowed(pkg) || screenSig.isBlank()) return false
        val p = pkg.trim().lowercase()
        val s = screenSig.trim()
        val candidates = ArrayList<String>(2)
        if (resId.trim().length >= 3) candidates.add("fail|$p|$s|r:${resId.trim().lowercase()}")
        val lbl = wsRe.replace(label.trim().lowercase(), " ").take(44)
        if (lbl.length >= 2) candidates.add("fail|$p|$s|l:$lbl")
        for (k in candidates) {
            val e = entries[k] ?: continue
            if (nowMs - e.updatedAtMs <= TTL_MS && e.count >= 2) return true
        }
        return false
    }

    @Synchronized fun recordScrollTip(
        pkg: String,
        screenSig: String,
        workingDirection: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isAllowed(pkg) || screenSig.isBlank()) return false
        val dir = workingDirection.trim().lowercase()
        if (dir !in setOf("scroll_down", "scroll_up", "scroll_left", "scroll_right")) return false
        val p = pkg.trim().lowercase()
        val s = screenSig.trim()
        val k = "scroll|$p|$s"
        val prev = entries[k]
        entries[k] = Entry(
            key = k,
            kind = "scroll",
            pkg = p,
            screenSig = s,
            target = "scroll",
            value = dir,
            count = if (prev?.value == dir) prev.count + 1 else 1,
            updatedAtMs = nowMs
        )
        dirty = true
        return true
    }

    @Synchronized fun promptBlock(
        pkg: String,
        screenSig: String,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        if (!isAllowed(pkg) || screenSig.isBlank() || entries.isEmpty()) return ""
        val p = pkg.trim().lowercase()
        val s = screenSig.trim()
        val avoids = ArrayList<String>(2)
        var scrollTip = ""
        for (e in entries.values) {
            if (nowMs - e.updatedAtMs > TTL_MS) continue
            if (e.pkg != p || e.screenSig != s) continue
            when {
                e.kind == "fail" && e.count >= 2 && e.value.isNotBlank() && avoids.size < 2 -> {
                    avoids.add("${e.value}(${e.count}x)")
                }
                e.kind == "scroll" && e.value.isNotBlank() -> {
                    scrollTip = e.value
                }
            }
        }
        if (avoids.isEmpty() && scrollTip.isEmpty()) return ""
        val sb = StringBuilder("Exp:")
        if (avoids.isNotEmpty()) sb.append(" Avoid=").append(avoids.joinToString(","))
        if (scrollTip.isNotEmpty()) sb.append(" Scroll=").append(scrollTip)
        return sb.toString().take(156) + "\n"
    }

    private fun esc(s: String): String = buildString(s.length + 4) {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n', '\r' -> append(' ')
            else -> append(c)
        }
    }

    @Synchronized fun encodeJson(): String = buildString {
        append("{\"entries\":[")
        entries.values.forEachIndexed { idx, e ->
            if (idx > 0) append(',')
            append("{\"key\":\"").append(esc(e.key)).append('"')
            append(",\"kind\":\"").append(esc(e.kind)).append('"')
            append(",\"pkg\":\"").append(esc(e.pkg)).append('"')
            append(",\"sig\":\"").append(esc(e.screenSig)).append('"')
            append(",\"tgt\":\"").append(esc(e.target)).append('"')
            append(",\"val\":\"").append(esc(e.value)).append('"')
            append(",\"cnt\":").append(e.count)
            append(",\"ts\":").append(e.updatedAtMs).append('}')
        }
        append("]}")
    }

    @Synchronized fun decodeAndMerge(json: String?): Int {
        if (json.isNullOrBlank()) return 0
        val start = json.indexOf('[')
        val end = json.lastIndexOf(']')
        if (start < 0 || end <= start) return 0
        val body = json.substring(start + 1, end)
        var loaded = 0
        var depth = 0
        var inStr = false
        var objStart = -1
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (inStr) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> { if (depth == 0) objStart = i; depth++ }
                    '}' -> {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            val obj = body.substring(objStart, i + 1)
                            val key = ActionParser.stringField(obj, "key").orEmpty()
                            val kind = ActionParser.stringField(obj, "kind").orEmpty()
                            val pkg = ActionParser.stringField(obj, "pkg").orEmpty()
                            val sig = ActionParser.stringField(obj, "sig").orEmpty()
                            val tgt = ActionParser.stringField(obj, "tgt").orEmpty()
                            val value = ActionParser.stringField(obj, "val").orEmpty()
                            val cnt = (ActionParser.intField(obj, "cnt") ?: 1).coerceAtLeast(1)
                            val ts = ActionParser.doubleField(obj, "ts")?.toLong() ?: System.currentTimeMillis()
                            if (key.isNotBlank() && kind in setOf("touch", "fail", "scroll") && isAllowed(pkg)) {
                                entries[key] = Entry(key, kind, pkg, sig, tgt, value, cnt, ts)
                                loaded++
                            }
                            objStart = -1
                        }
                    }
                }
            }
            i++
        }
        return loaded
    }

    @Synchronized fun loadOnce(file: File) {
        val path = file.absolutePath
        if (loadedPath == path) return
        loadedPath = path
        try {
            if (file.isFile && file.length() in 2..(256 * 1024L)) {
                decodeAndMerge(file.readText())
                dirty = false
            }
        } catch (_: Exception) {}
    }

    @Synchronized fun saveIfDirty(file: File) {
        if (!dirty) return
        try {
            file.writeText(encodeJson())
            dirty = false
        } catch (_: Exception) {}
    }

    @Synchronized fun size(): Int = entries.size

    @Synchronized fun clear() {
        entries.clear()
        dirty = false
        loadedPath = null
    }
}
