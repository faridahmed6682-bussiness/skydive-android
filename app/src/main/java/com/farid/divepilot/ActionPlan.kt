package com.farid.divepilot

/** One step the vision model wants the phone to take. Coordinates are 0..1000 normalized. */
data class AgentAction(
    val action: String,          // tap | long_press | type | swipe | scroll_down | scroll_up | back | home | wait | done | ask | takeover | need_screenshot
    val x: Int = -1,
    val y: Int = -1,
    val x2: Int = -1,
    val y2: Int = -1,
    val text: String = "",
    val reason: String = "",
    val sensitive: Boolean = false,
    val confidence: Double = 0.0,
    val targetId: String = "",
    val subgoal: String = "",
    val observe: String = "",
    val thought: String = ""
)

/** Grounded visible UI element with normalized 0..1000 bounds and short ID (e.g. e1). */
data class ScreenElement(
    val id: String,
    val kind: String,
    val label: String,
    val cx: Int,
    val cy: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val resId: String = "",
    val state: String = "",
    val context: String = ""
) {
    fun toPromptLine(): String = buildString {
        append('[').append(id).append(' ').append(kind).append(" @ ").append(cx).append(',').append(cy).append(']')
        if (label.isNotBlank()) append(' ').append(label)
        if (context.isNotBlank()) append(" {in: ").append(context).append('}')
        if (resId.isNotBlank()) append(" #").append(resId)
        if (state.isNotBlank()) append(" (").append(state).append(')')
    }
}

object ActionParser {
    private val known = setOf(
        "tap", "long_press", "type", "enter", "swipe", "scroll_down", "scroll_up",
        "back", "home", "recents", "wait", "done", "ask", "takeover", "need_screenshot"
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
            "take_over", "human_takeover" -> "takeover"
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
            confidence = doubleField(json, "confidence") ?: 0.0,
            targetId = (stringField(json, "id")
                ?: stringField(json, "target_id")
                ?: stringField(json, "element_id")
                ?: "").trim().lowercase(),
            subgoal = (stringField(json, "subgoal") ?: "").trim(),
            observe = (stringField(json, "observe") ?: stringField(json, "observation") ?: "").trim(),
            thought = (stringField(json, "thought") ?: stringField(json, "plan") ?: "").trim()
        )
    }

    /**
     * Parses a single action OR a short batch of up to [maxSteps] actions from:
     *  - {"steps": [ {...}, {...} ]}
     *  - {"action": "...", ..., "next_steps": [ {...}, {...} ]}
     */
    fun parseBatch(raw: String, maxSteps: Int = 3): List<AgentAction> {
        val cap = maxSteps.coerceIn(1, 4)
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        val json = raw.substring(start, end + 1)

        val stepsArray = extractTopLevelArray(json, "steps")
        if (stepsArray != null) {
            val parsed = extractJsonObjects(stepsArray).mapNotNull { parse(it) }.take(cap)
            if (parsed.isNotEmpty()) return parsed
        }

        val first = parse(json) ?: return emptyList()
        val nextRaw = extractTopLevelArray(json, "next_steps") ?: return listOf(first)
        val followUps = extractJsonObjects(nextRaw).mapNotNull { parse(it) }.take((cap - 1).coerceAtLeast(0))
        return if (followUps.isEmpty()) listOf(first) else listOf(first) + followUps
    }

    private fun extractTopLevelArray(json: String, targetKey: String): String? {
        var i = 0
        val n = json.length
        fun skipWs() { while (i < n && json[i].isWhitespace()) i++ }
        fun readStr(): String? {
            if (i >= n || json[i] != '"') return null
            val sb = StringBuilder()
            i++
            while (i < n) {
                val c = json[i]
                if (c == '\\' && i + 1 < n) { sb.append(json[i + 1]); i += 2; continue }
                if (c == '"') { i++; return sb.toString() }
                sb.append(c); i++
            }
            return sb.toString()
        }
        fun skipValue(): String {
            val start = i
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
                        '}', ']' -> { depth--; if (depth == 0) { i++; return json.substring(start, i) } }
                    }
                }
                i++
            }
            return json.substring(start, n)
        }
        skipWs()
        if (i >= n || json[i] != '{') return null
        i++
        while (i < n) {
            skipWs()
            if (i >= n || json[i] == '}') break
            if (json[i] == ',') { i++; continue }
            val key = readStr() ?: break
            skipWs()
            if (i >= n || json[i] != ':') break
            i++
            skipWs()
            if (i >= n) break
            when (json[i]) {
                '[' -> {
                    val raw = skipValue()
                    if (key == targetKey) return raw
                }
                '{' -> skipValue()
                '"' -> readStr()
                else -> while (i < n && json[i] != ',' && json[i] != '}') i++
            }
        }
        return null
    }

    private fun extractJsonObjects(arrayText: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        val n = arrayText.length
        while (i < n) {
            if (arrayText[i] == '{') {
                val start = i
                var depth = 0
                var inStr = false
                while (i < n) {
                    val c = arrayText[i]
                    if (inStr) {
                        if (c == '\\') { i += 2; continue }
                        if (c == '"') inStr = false
                    } else {
                        when (c) {
                            '"' -> inStr = true
                            '{' -> depth++
                            '}' -> {
                                depth--
                                if (depth == 0) {
                                    out.add(arrayText.substring(start, i + 1))
                                    break
                                }
                            }
                        }
                    }
                    i++
                }
            }
            i++
        }
        return out
    }

    /** Resolve an element ID (e.g. "e3", "v2", "o4", or "3") into exact normalized (x,y) coordinates. */
    fun resolveTarget(action: AgentAction, elements: List<ScreenElement>): AgentAction {
        if (action.targetId.isBlank()) return action
        val normalized = if (
            action.targetId.startsWith("e") ||
            action.targetId.startsWith("v") ||
            action.targetId.startsWith("o")
        ) action.targetId
        else if (action.targetId.all { it.isDigit() }) "e${action.targetId}"
        else action.targetId
        val match = elements.firstOrNull { it.id.equals(normalized, ignoreCase = true) }
            ?: return action
        return action.copy(x = match.cx, y = match.cy, targetId = match.id)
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
    // Approval ONLY for delete / payment-money actions (plus OTP/password typing
    // checked separately via secretWords + focusedIsPassword). Routine send/like/
    // post/navigation actions no longer interrupt with an approval card.
    private val sensitiveWords = listOf(
        "pay", "payment", "buy", "purchase", "checkout", "order", "send money",
        "transfer", "delete", "remove", "uninstall",
        "bkash", "nagad", "rocket", "bank", "card", "withdraw", "recharge",
        "টাকা পাঠা", "পেমেন্ট", "কিনুন", "অর্ডার", "মুছে", "ডিলিট",
        "বিকাশ", "নগদ", "ব্যাংক"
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

/**
 * Pure JVM-testable abort-on-change guard for Action Chunking.
 * Ensures chained follow-up steps only run when safe and grounded on the expected screen.
 */
object BatchSafetyGuard {
    private val safeChainableActions = setOf("tap", "type", "enter")

    fun canChainNext(
        prev: AgentAction,
        next: AgentAction,
        prevOk: Boolean,
        screenChanged: Boolean,
        pkgChanged: Boolean,
        prevNeedsGate: Boolean,
        nextNeedsGate: Boolean,
        steeringPending: Boolean = false
    ): Boolean {
        if (!prevOk || pkgChanged || prevNeedsGate || nextNeedsGate || steeringPending) return false
        if (next.action !in safeChainableActions) return false
        if (next.sensitive || prev.sensitive) return false
        // Never chain blindly after scrolling or navigation keys (coordinates shift / screen swaps).
        if (prev.action !in setOf("tap", "type")) return false
        return when {
            // Tapping an input box commonly opens the keyboard / changes focus state — safe to type next.
            prev.action == "tap" && next.action == "type" -> true
            // After typing text, submitting via enter or tapping a verified button on the same app is safe.
            prev.action == "type" && (next.action == "enter" || next.action == "tap") -> true
            // Two consecutive taps only proceed if the first did not change the screen layout.
            prev.action == "tap" && next.action == "tap" -> !screenChanged
            else -> false
        }
    }
}

/** Zero-LLM fast path for simple, unambiguous single-step commands (~0.1-0.3s). */
object FastLocalPlanner {
    private val followUpKeywords = listOf(
        "search", "find", "type", "write", "send", "click", "tap", "press", "play", "scroll",
        "call", "message", "post", "like", "comment", "share", "buy", "order", "pay", "delete",
        "সার্চ", "খুঁজ", "লিখ", "পাঠা", "ক্লিক", "ট্যাপ", "চাপ", "চালা", "স্ক্রল", "কল", "মেসেজ",
        "পোস্ট", "লাইক", "কমেন্ট", "শেয়ার", "কিন", "অর্ডার", "পে", "মুছ", "ডিলিট", "দেখ", "বাজা",
        "এ ", "তে ", "এবং", "তারপর", "then", "and"
    )

    fun matchSingleStep(goal: String): AgentAction? {
        val g = goal.trim().lowercase().replace(Regex("[।.!?]+$"), "").trim()
        val words = g.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 4) return null
        return when {
            g in setOf("back", "go back", "পেছনে", "পিছনে", "পিছনে যাও", "পেছনে যাও", "ফিরে যাও") ->
                AgentAction("back", reason = "দ্রুত Back")
            g in setOf("home", "go home", "হোম", "হোমে যাও", "হোম স্ক্রিন") ->
                AgentAction("home", reason = "দ্রুত Home")
            g in setOf("recents", "recent apps", "রিসেন্ট", "রিসেন্ট অ্যাপ") ->
                AgentAction("recents", reason = "দ্রুত Recents")
            g in setOf("scroll down", "নিচে যাও", "নিচে স্ক্রল", "নিচে স্ক্রল করো", "স্ক্রল ডাউন") ->
                AgentAction("scroll_down", reason = "দ্রুত Scroll down")
            g in setOf("scroll up", "উপরে যাও", "উপরে স্ক্রল", "উপরে স্ক্রল করো", "স্ক্রল আপ") ->
                AgentAction("scroll_up", reason = "দ্রুত Scroll up")
            else -> null
        }
    }

    /** True if the goal only asks to open an app with no follow-up action. */
    fun isOpenOnlyGoal(goal: String): Boolean {
        val g = goal.trim().lowercase().replace(Regex("[।.!?]+$"), "").trim()
        val words = g.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 3) return false
        return followUpKeywords.none { it in g }
    }
}
