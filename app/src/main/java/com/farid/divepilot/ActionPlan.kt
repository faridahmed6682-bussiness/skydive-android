package com.farid.divepilot

/** One step the vision model wants the phone to take. Coordinates are 0..1000 normalized. */
data class AgentAction(
    val action: String,          // tap | long_press | type | swipe | scroll_down | scroll_up | back | home | wait | done | ask
    val x: Int = -1,
    val y: Int = -1,
    val x2: Int = -1,
    val y2: Int = -1,
    val text: String = "",
    val reason: String = "",
    val sensitive: Boolean = false,
    val confidence: Double = 0.0
)

object ActionParser {
    private val known = setOf(
        "tap", "long_press", "type", "enter", "swipe", "scroll_down", "scroll_up",
        "back", "home", "recents", "wait", "done", "ask"
    )

    /** Extract the first {...} object from model text (fences/prose tolerated) and parse fields. */
    fun parse(raw: String): AgentAction? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = raw.substring(start, end + 1)
        var action = stringField(json, "action")?.lowercase()?.trim() ?: return null
        action = when (action) {
            "click", "press", "touch" -> "tap"
            "input", "write" -> "type"
            "enter", "submit_search" -> "enter"
            else -> action
        }
        if (action !in known) return null
        return AgentAction(
            action = action,
            x = intField(json, "x") ?: -1,
            y = intField(json, "y") ?: -1,
            x2 = intField(json, "x2") ?: -1,
            y2 = intField(json, "y2") ?: -1,
            text = stringField(json, "text") ?: "",
            reason = stringField(json, "reason") ?: "",
            sensitive = boolField(json, "sensitive") ?: false,
            confidence = doubleField(json, "confidence") ?: 0.0
        )
    }

    private fun parseTopLevelFields(json: String): Map<String, String> {
        val fields = HashMap<String, String>()
        var i = 0
        val n = json.length
        fun skipWs() { while (i < n && json[i].isWhitespace()) i++ }
        fun readStringToken(): String? {
            if (i >= n || json[i] != '"') return null
            val sb = StringBuilder()
            i++
            while (i < n) {
                val c = json[i]
                when {
                    c == '\\' && i + 1 < n -> {
                        when (val next = json[i + 1]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'u' -> {
                                if (i + 6 <= n) {
                                    json.substring(i + 2, i + 6).toIntOrNull(16)
                                        ?.let { sb.append(it.toChar()) }
                                    i += 4
                                }
                            }
                            else -> sb.append(next)
                        }
                        i += 2
                    }
                    c == '"' -> { i++; return sb.toString() }
                    else -> { sb.append(c); i++ }
                }
            }
            return sb.toString()
        }
        fun skipNestedValue() {
            var depth = 0
            var inStr = false
            while (i < n) {
                val c = json[i]
                if (inStr) {
                    if (c == '\\') { i += 2; continue }
                    if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{', '[' -> depth++
                        '}', ']' -> { depth--; if (depth == 0) { i++; return } }
                    }
                }
                i++
            }
        }
        skipWs()
        if (i >= n || json[i] != '{') return fields
        i++
        while (i < n) {
            skipWs()
            if (i >= n || json[i] == '}') break
            if (json[i] == ',') { i++; continue }
            val key = readStringToken() ?: break
            skipWs()
            if (i >= n || json[i] != ':') break
            i++
            skipWs()
            if (i >= n) break
            when (json[i]) {
                '"' -> readStringToken()?.let { fields[key] = it }
                '{', '[' -> skipNestedValue()
                else -> {
                    val start = i
                    while (i < n && json[i] != ',' && json[i] != '}') i++
                    fields[key] = json.substring(start, i).trim()
                }
            }
        }
        return fields
    }

    fun stringField(json: String, name: String): String? = parseTopLevelFields(json)[name]

    fun intField(json: String, name: String): Int? {
        val raw = numberField(json, name) ?: return null
        val v = raw.toDoubleOrNull() ?: return null
        // Models sometimes return 0.0..1.0 decimal fractions instead of 0..1000.
        val isFraction = '.' in raw && v > 0.0 && v <= 1.0
        return if (isFraction) (v * 1000).toInt() else v.toInt()
    }

    fun doubleField(json: String, name: String): Double? =
        numberField(json, name)?.toDoubleOrNull()

    private fun numberField(json: String, name: String): String? {
        val raw = parseTopLevelFields(json)[name]?.trim()?.trim('"') ?: return null
        if (raw.isEmpty()) return null
        var i = 0
        while (i < raw.length && (raw[i].isDigit() || raw[i] in "-+.")) i++
        if (i == 0) return null
        return raw.substring(0, i)
    }

    fun boolField(json: String, name: String): Boolean? {
        val raw = parseTopLevelFields(json)[name]?.trim()?.trim('"')?.lowercase() ?: return null
        return when (raw) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }
}

/** Approval gate: sensitive actions always need the user's tap before running.
 *  Gated on the TARGET element's real label (hit-tested), not only model prose. */
object SafetyGate {
    // Approval ONLY for payment-type / irreversible actions. Entering apps,
    // OK/Continue/Allow/Yes/login screens never gate. OTP/password typing
    // stays blocked separately (secretWords + password-field check).
    private val sensitiveWords = listOf(
        "pay", "payment", "buy", "purchase", "checkout", "order", "send", "submit",
        "transfer", "delete", "remove", "install", "uninstall", "post", "publish",
        "bkash", "nagad", "rocket", "bank", "card", "withdraw", "recharge",
        "টাকা পাঠা", "পেমেন্ট", "কিনুন", "অর্ডার", "মুছে", "ডিলিট",
        "বিকাশ", "নগদ", "ব্যাংক", "পাঠাও", "পাঠান", "সেন্ড"
    )
    private val secretWords = listOf(
        "password", "otp", "pin", "code", "verification", "পাসওয়ার্ড", "কোড", "যাচাই"
    )

    private fun containsWord(hay: String, word: String): Boolean {
        if (word.all { it.code < 128 }) {
            return Regex("(?<![a-z])" + Regex.escape(word) + "(?![a-z])").containsMatchIn(hay)
        }
        return word in hay
    }

    fun needsApproval(action: AgentAction, goal: String, targetText: String = ""): Boolean {
        if (action.sensitive) return true
        val hay = (action.reason + " " + action.text + " " + targetText).lowercase()
        if (action.action == "type") {
            return secretWords.any { containsWord(hay, it) }
        }
        if (action.action in setOf("wait", "done", "ask", "scroll_down", "scroll_up", "back", "home", "recents")) {
            return false
        }
        // The real element label is the strongest signal.
        val target = targetText.lowercase()
        if (target.isNotBlank() && sensitiveWords.any { containsWord(target, it) }) return true
        return sensitiveWords.any { containsWord(hay, it) }
    }
}
