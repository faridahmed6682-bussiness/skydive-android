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

    fun stringField(json: String, name: String): String? {
        val key = "\"$name\""
        var i = json.indexOf(key)
        if (i < 0) return null
        i = json.indexOf(':', i + key.length)
        if (i < 0) return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        val sb = StringBuilder()
        i++
        while (i < json.length) {
            val c = json[i]
            when {
                c == '\\' && i + 1 < json.length -> {
                    when (val n = json[i + 1]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                        'u' -> {
                            val hex = json.substring(i + 2, minOf(i + 6, json.length))
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            i += 4
                        }
                        else -> sb.append(n)
                    }
                    i += 2
                }
                c == '"' -> return sb.toString()
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    fun intField(json: String, name: String): Int? {
        val v = numberField(json, name)?.toDoubleOrNull() ?: return null
        // Models sometimes return 0..1 fractions instead of 0..1000.
        return if (v > 0.0 && v <= 1.0) (v * 1000).toInt() else v.toInt()
    }

    fun doubleField(json: String, name: String): Double? =
        numberField(json, name)?.toDoubleOrNull()

    private fun numberField(json: String, name: String): String? {
        val key = "\"$name\""
        var i = json.indexOf(key)
        if (i < 0) return null
        i = json.indexOf(':', i + key.length)
        if (i < 0) return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        // quoted number tolerated
        if (i < json.length && json[i] == '"') i++
        val start = i
        while (i < json.length && (json[i].isDigit() || json[i] in "-+.")) i++
        if (i == start) return null
        return json.substring(start, i)
    }

    fun boolField(json: String, name: String): Boolean? {
        val key = "\"$name\""
        var i = json.indexOf(key)
        if (i < 0) return null
        i = json.indexOf(':', i + key.length)
        if (i < 0) return null
        val rest = json.substring(i + 1).trimStart().trim('"')
        return when {
            rest.startsWith("true") -> true
            rest.startsWith("false") -> false
            else -> null
        }
    }
}

/** Approval gate: sensitive actions always need the user's tap before running.
 *  Gated on the TARGET element's real label (hit-tested), not only model prose. */
object SafetyGate {
    private val sensitiveWords = listOf(
        "pay", "payment", "buy", "purchase", "checkout", "order", "send", "submit",
        "confirm", "allow", "transfer", "delete", "remove",
        "password", "otp", "pin", "login", "sign in", "log in", "install", "uninstall",
        "grant", "post", "publish", "bkash", "nagad", "rocket", "bank", "card",
        "withdraw", "recharge", "code", "verification", "verify",
        "টাকা পাঠা", "পেমেন্ট", "কিনুন", "অর্ডার", "মুছে", "ডিলিট", "পাসওয়ার্ড", "লগইন",
        "বিকাশ", "নগদ", "ব্যাংক", "পাঠাও", "পাঠান", "সেন্ড", "নিশ্চিত", "হ্যাঁ", "অনুমতি",
        "কোড", "যাচাই", "চালিয়ে যান", "ঠিক আছে", "সম্মতি"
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
