package com.farid.divepilot

/** One step the vision model wants the phone to take. Coordinates are 0..1000 normalized. */
data class AgentAction(
    val action: String,          // tap | long_press | type | swipe | scroll_down | scroll_up | scroll_left | scroll_right | back | home | wait | done | ask | takeover | need_screenshot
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

/**
 * Generates compact, honest positional hints for clickable elements that expose NO text,
 * contentDescription, hintText, tooltipText, or stateDescription.
 * Hints go into `context` (never `label`) so SafetyGate & ClickPrecisionGuard stay strict.
 */
object IconHintHelper {
    fun inferHint(
        cx: Int,
        cy: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        className: String = "",
        resId: String = "",
        nearInput: Boolean = false
    ): String {
        val w = (right - left).coerceAtLeast(0)
        val h = (bottom - top).coerceAtLeast(0)
        val isSmallIcon = w in 1..180 && h in 1..110
        val clsLow = className.lowercase()
        val isImageLike = "image" in clsLow || "button" in clsLow || "icon" in clsLow || resId.startsWith("ic", true)
        val pos = when {
            nearInput && cy >= 450 -> "near-input"
            cy <= 135 && cx <= 200 -> "top-left"
            cy <= 135 && cx >= 800 -> "top-right"
            cy <= 135 -> "top-bar"
            cy >= 875 && cx <= 250 -> "bottom-left"
            cy >= 875 && cx >= 750 -> "bottom-right"
            cy >= 875 -> "bottom-bar"
            cx >= 830 && isSmallIcon -> "row-end"
            else -> ""
        }
        if (pos.isEmpty() && !isSmallIcon && !isImageLike) return ""
        return if (pos.isNotEmpty()) "icon? $pos" else "icon?"
    }
}

object ActionParser {
    private val known = setOf(
        "tap", "long_press", "type", "enter", "swipe",
        "scroll_down", "scroll_up", "scroll_left", "scroll_right",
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
            "scroll down" -> "scroll_down"
            "scroll up" -> "scroll_up"
            "scroll left" -> "scroll_left"
            "scroll right" -> "scroll_right"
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
        val cap = maxSteps.coerceIn(1, 10)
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

/**
 * Pure Kotlin incremental SSE chunk parser & accumulator for OpenAI-compatible and Gemini
 * `text/event-stream` responses. Supports early target-ID extraction for zero-delay pointer
 * glide and stops reading the moment the root JSON action/batch object closes cleanly.
 */
object SseStreamParser {
    private val actionRe = Regex(""""action"\s*:\s*"([a-zA-Z_ ]+)"""")
    private val idRe = Regex(""""(?:id|target_id|element_id)"\s*:\s*"([a-zA-Z0-9]+)"""")
    private val sensitiveTrueRe = Regex(""""sensitive"\s*:\s*true\b""", RegexOption.IGNORE_CASE)

    /** Extract text delta from one SSE `data: {...}` JSON payload without Android `org.json`. */
    fun extractDeltaContent(dataJson: String): String {
        val trimmed = dataJson.trim()
        if (trimmed.isEmpty() || trimmed == "[DONE]") return ""
        // OpenAI / Groq / OpenRouter SSE: choices[0].delta.content
        findStringPropertyInside(trimmed, "delta", "content")?.let { return it }
        // Some OpenAI-compat proxies emit choices[0].message.content in SSE
        findStringPropertyInside(trimmed, "message", "content")?.let { return it }
        // Gemini native SSE fallback: candidates[0].content.parts[0].text
        findStringPropertyInside(trimmed, "parts", "text")?.let { return it }
        return ""
    }

    /** Extract optional prompt & completion token counts from trailing SSE usage chunk. */
    fun extractUsageTokens(dataJson: String): Pair<Long, Long>? {
        val usagePos = dataJson.indexOf("\"usage\"")
        if (usagePos < 0) return null
        val slice = dataJson.substring(usagePos)
        val p = Regex(""""prompt_tokens"\s*:\s*(\d+)""").find(slice)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val c = Regex(""""completion_tokens"\s*:\s*(\d+)""").find(slice)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return if (p > 0L || c > 0L) p to c else null
    }

    private fun findStringPropertyInside(json: String, containerKey: String, propKey: String): String? {
        val keyPat = "\"$containerKey\""
        var idx = json.indexOf(keyPat)
        while (idx >= 0) {
            var pos = idx + keyPat.length
            while (pos < json.length && json[pos].isWhitespace()) pos++
            if (pos < json.length && json[pos] == ':') {
                pos++
                while (pos < json.length && json[pos].isWhitespace()) pos++
                if (pos < json.length && (json[pos] == '{' || json[pos] == '[')) {
                    val container = extractBalancedBlock(json, pos)
                    if (container.isNotEmpty()) {
                        readDirectStringProp(container, propKey)?.let { return it }
                    }
                }
            }
            idx = json.indexOf(keyPat, idx + keyPat.length)
        }
        return null
    }

    private fun extractBalancedBlock(s: String, startPos: Int): String {
        var i = startPos
        var depth = 0
        var inStr = false
        while (i < s.length) {
            val c = s[i]
            if (inStr) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) return s.substring(startPos, i + 1)
                    }
                }
            }
            i++
        }
        return ""
    }

    private fun readDirectStringProp(block: String, propKey: String): String? {
        val pat = "\"$propKey\""
        var i = block.indexOf(pat)
        while (i >= 0) {
            var p = i + pat.length
            while (p < block.length && block[p].isWhitespace()) p++
            if (p < block.length && block[p] == ':') {
                p++
                while (p < block.length && block[p].isWhitespace()) p++
                if (p < block.length && block[p] == '"') {
                    p++
                    val sb = StringBuilder()
                    while (p < block.length) {
                        val c = block[p]
                        when {
                            c == '\\' && p + 1 < block.length -> {
                                when (val next = block[p + 1]) {
                                    'n' -> sb.append('\n')
                                    't' -> sb.append('\t')
                                    'r' -> sb.append('\r')
                                    '"' -> sb.append('"')
                                    '\\' -> sb.append('\\')
                                    '/' -> sb.append('/')
                                    'u' -> {
                                        if (p + 6 <= block.length) {
                                            block.substring(p + 2, p + 6).toIntOrNull(16)
                                                ?.let { sb.append(it.toChar()) }
                                            p += 4
                                        }
                                    }
                                    else -> sb.append(next)
                                }
                                p += 2
                            }
                            c == '"' -> return sb.toString()
                            else -> { sb.append(c); p++ }
                        }
                    }
                }
            }
            i = block.indexOf(pat, i + pat.length)
        }
        return null
    }

    /** Stateful accumulator that extracts early target IDs and detects complete root JSON objects. */
    class Accumulator(
        private val onEarlyTargetId: (String) -> Unit = {}
    ) {
        private val contentSb = StringBuilder()
        private var earlyIdFired = false
        var promptTokens: Long = 0L
            private set
        var completionTokens: Long = 0L
            private set
        var sawFirstContent: Boolean = false
            private set

        /** Feed one raw SSE line (or plain text chunk). Returns true once the root JSON object is complete. */
        fun onSseLine(line: String): Boolean {
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith(":") || trimmed.startsWith("event:")) return false
            val payload = if (trimmed.startsWith("data:")) trimmed.removePrefix("data:").trim() else return false
            if (payload == "[DONE]") return true
            extractUsageTokens(payload)?.let { (p, c) ->
                if (p > 0L) promptTokens = p
                if (c > 0L) completionTokens = c
            }
            val delta = extractDeltaContent(payload)
            if (delta.isNotEmpty()) {
                return appendContent(delta)
            }
            return false
        }

        fun appendContent(delta: String): Boolean {
            if (!sawFirstContent && delta.any { !it.isWhitespace() }) {
                sawFirstContent = true
            }
            contentSb.append(delta)
            val snapshot = contentSb.toString()
            if (!earlyIdFired && !sensitiveTrueRe.containsMatchIn(snapshot)) {
                val act = actionRe.find(snapshot)?.groupValues?.getOrNull(1)?.lowercase()?.trim()
                if (act in setOf("tap", "click", "press", "long_press", "type")) {
                    val rawId = idRe.find(snapshot)?.groupValues?.getOrNull(1)?.trim()?.lowercase()
                    if (!rawId.isNullOrBlank()) {
                        earlyIdFired = true
                        val normalizedId = if (rawId.all { it.isDigit() }) "e$rawId" else rawId
                        onEarlyTargetId(normalizedId)
                    }
                }
            }
            return isRootJsonObjectComplete(snapshot)
        }

        fun text(): String = contentSb.toString()

        private fun isRootJsonObjectComplete(raw: String): Boolean {
            val start = raw.indexOf('{')
            if (start < 0) return false
            var depth = 0
            var inStr = false
            var i = start
            while (i < raw.length) {
                val c = raw[i]
                if (inStr) {
                    if (c == '\\') { i += 2; continue }
                    if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return true
                        }
                    }
                }
                i++
            }
            return false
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
        if (action.action in setOf("wait", "done", "ask", "scroll_down", "scroll_up", "scroll_left", "scroll_right", "back", "home", "recents")) {
            return false
        }
        // The real element label is the strongest signal.
        val target = targetText.lowercase()
        if (target.isNotBlank() && sensitiveWords.any { containsWord(target, it) }) return true
        return sensitiveWords.any { containsWord(hay, it) }
    }
}

data class ZoomCropRect(val left: Int, val top: Int, val width: Int, val height: Int)

/** Pure JVM-testable crop-and-remap math for zoomed visual grounding on tiny buttons/icons. */
object ZoomCropHelper {
    fun computeCropRect(
        cxNorm: Int,
        cyNorm: Int,
        imgW: Int,
        imgH: Int,
        halfSpanNorm: Int = 160
    ): ZoomCropRect? {
        if (imgW < 20 || imgH < 20) return null
        val span = halfSpanNorm.coerceIn(80, 350)
        val cx = cxNorm.coerceIn(0, 1000)
        val cy = cyNorm.coerceIn(0, 1000)
        val cropW = (imgW * (span * 2) / 1000).coerceIn(16, imgW)
        val cropH = (imgH * (span * 2) / 1000).coerceIn(16, imgH)
        val left = (cx * imgW / 1000 - cropW / 2).coerceIn(0, imgW - cropW)
        val top = (cy * imgH / 1000 - cropH / 2).coerceIn(0, imgH - cropH)
        return ZoomCropRect(left, top, cropW, cropH)
    }

    /** Map a 0..1000 coordinate inside [crop] back to full-screen 0..1000 coordinates. */
    fun mapCropPointToScreen(
        crop: ZoomCropRect,
        localXNorm: Int,
        localYNorm: Int,
        imgW: Int,
        imgH: Int
    ): Pair<Int, Int> {
        if (imgW <= 0 || imgH <= 0) return 500 to 500
        val px = crop.left + crop.width * localXNorm.coerceIn(0, 1000) / 1000f
        val py = crop.top + crop.height * localYNorm.coerceIn(0, 1000) / 1000f
        val sx = (px * 1000f / imgW).toInt().coerceIn(0, 1000)
        val sy = (py * 1000f / imgH).toInt().coerceIn(0, 1000)
        return sx to sy
    }

    /** True when screen has many elements or several tiny buttons/icons needing sharper 1280px detail. */
    fun isDenseOrTinyScreen(elements: List<ScreenElement>): Boolean {
        if (elements.size >= 45) return true
        val tinyCount = elements.count { el ->
            (el.kind == "button" || el.id.startsWith("o") || el.id.startsWith("v")) &&
                ((el.right - el.left) in 1..85 || (el.bottom - el.top) in 1..42)
        }
        return tinyCount >= 6
    }
}

/**
 * Pure JVM-testable pre-call Region-of-Interest (ROI) planner.
 * Selects a tight screen crop when goal-matched candidates cluster in <=46% of the frame,
 * or zooms near a stalled tap on NO_CHANGE retries so tiny icons/labels stay sharp with fewer vision tokens.
 */
object RoiCropPlanner {
    private const val MAX_ROI_AREA_FRACTION = 0.46f

    fun selectRoiRect(
        goal: String,
        elements: List<ScreenElement>,
        imgW: Int,
        imgH: Int,
        lastNoChange: Boolean = false,
        isStuck: Boolean = false,
        lastTapX: Int = -1,
        lastTapY: Int = -1,
        richTree: Boolean = true
    ): ZoomCropRect? {
        if (imgW < 120 || imgH < 120) return null

        // 1) Candidate-cluster ROI when top goal-matched elements sit cleanly within <= 46% area.
        if (elements.isNotEmpty() && goal.isNotBlank()) {
            val ranked = CandidateRanker.rank(elements, goal = goal)
            val topScore = ranked.firstOrNull()?.score ?: 0
            if (topScore >= 34) {
                val strong = ranked
                    .filter { it.score >= 30 && it.element.cx in 0..1000 && it.element.cy in 0..1000 }
                    .take(6)
                    .map { it.element }
                if (strong.isNotEmpty()) {
                    var minL = 1000
                    var minT = 1000
                    var maxR = 0
                    var maxB = 0
                    for (el in strong) {
                        val l = if (el.right > el.left) el.left else (el.cx - 40).coerceAtLeast(0)
                        val t = if (el.bottom > el.top) el.top else (el.cy - 24).coerceAtLeast(0)
                        val r = if (el.right > el.left) el.right else (el.cx + 40).coerceAtMost(1000)
                        val b = if (el.bottom > el.top) el.bottom else (el.cy + 24).coerceAtMost(1000)
                        if (l < minL) minL = l
                        if (t < minT) minT = t
                        if (r > maxR) maxR = r
                        if (b > maxB) maxB = b
                    }
                    // Pad around cluster so nearby context & sibling controls remain visible.
                    var padL = (minL - 105).coerceIn(0, 1000)
                    var padT = (minT - 90).coerceIn(0, 1000)
                    var padR = (maxR + 105).coerceIn(0, 1000)
                    var padB = (maxB + 90).coerceIn(0, 1000)
                    if (padR - padL < 340) {
                        val midX = (padL + padR) / 2
                        padL = (midX - 170).coerceAtLeast(0)
                        padR = (padL + 340).coerceAtMost(1000)
                        padL = (padR - 340).coerceAtLeast(0)
                    }
                    if (padB - padT < 260) {
                        val midY = (padT + padB) / 2
                        padT = (midY - 130).coerceAtLeast(0)
                        padB = (padT + 260).coerceAtMost(1000)
                        padT = (padB - 260).coerceAtLeast(0)
                    }
                    val spanW = (padR - padL).coerceAtLeast(1)
                    val spanH = (padB - padT).coerceAtLeast(1)
                    val areaFrac = (spanW * spanH) / 1_000_000f
                    if (areaFrac <= MAX_ROI_AREA_FRACTION) {
                        val pxL = (padL * imgW / 1000).coerceIn(0, imgW - 20)
                        val pxT = (padT * imgH / 1000).coerceIn(0, imgH - 20)
                        val pxW = (spanW * imgW / 1000).coerceIn(20, imgW - pxL)
                        val pxH = (spanH * imgH / 1000).coerceIn(20, imgH - pxT)
                        if (pxW * pxH > 0) return ZoomCropRect(pxL, pxT, pxW, pxH)
                    }
                }
            }
        }

        // 2) Stall-zoom ROI around recent failed tap (skip when already stuck so Planner sees full screen).
        if (lastNoChange && !isStuck && lastTapX in 0..1000 && lastTapY in 0..1000) {
            if (!richTree || elements.any { kotlin.math.abs(it.cx - lastTapX) <= 240 && kotlin.math.abs(it.cy - lastTapY) <= 240 }) {
                return ZoomCropHelper.computeCropRect(lastTapX, lastTapY, imgW, imgH, halfSpanNorm = 260)
            }
        }
        return null
    }

    /** Project full-screen 0..1000 elements into crop-local 0..1000 coordinates for crisp SoM overlays. */
    fun projectElementsToCrop(
        elements: List<ScreenElement>,
        crop: ZoomCropRect,
        imgW: Int,
        imgH: Int
    ): List<ScreenElement> {
        if (imgW <= 0 || imgH <= 0 || crop.width <= 0 || crop.height <= 0) return emptyList()
        val cropR = crop.left + crop.width
        val cropB = crop.top + crop.height
        val out = ArrayList<ScreenElement>(elements.size)
        for (el in elements) {
            val lPx = el.left * imgW / 1000
            val tPx = el.top * imgH / 1000
            val rPx = el.right * imgW / 1000
            val bPx = el.bottom * imgH / 1000
            if (rPx <= crop.left || lPx >= cropR || bPx <= crop.top || tPx >= cropB) continue
            val nl = (((lPx.coerceIn(crop.left, cropR) - crop.left).toFloat() / crop.width) * 1000f).toInt().coerceIn(0, 1000)
            val nt = (((tPx.coerceIn(crop.top, cropB) - crop.top).toFloat() / crop.height) * 1000f).toInt().coerceIn(0, 1000)
            val nr = (((rPx.coerceIn(crop.left, cropR) - crop.left).toFloat() / crop.width) * 1000f).toInt().coerceIn(0, 1000)
            val nb = (((bPx.coerceIn(crop.top, cropB) - crop.top).toFloat() / crop.height) * 1000f).toInt().coerceIn(0, 1000)
            if (nr - nl < 4 || nb - nt < 4) continue
            val ncx = (((el.cx * imgW / 1000f - crop.left) / crop.width) * 1000f).toInt().coerceIn(nl, nr)
            val ncy = (((el.cy * imgH / 1000f - crop.top) / crop.height) * 1000f).toInt().coerceIn(nt, nb)
            out.add(el.copy(cx = ncx, cy = ncy, left = nl, top = nt, right = nr, bottom = nb))
        }
        return out
    }

    fun formatRoiPromptHint(crop: ZoomCropRect, imgW: Int, imgH: Int): String {
        if (imgW <= 0 || imgH <= 0) return ""
        val l = (crop.left * 1000 / imgW).coerceIn(0, 1000)
        val t = (crop.top * 1000 / imgH).coerceIn(0, 1000)
        val r = ((crop.left + crop.width) * 1000 / imgW).coerceIn(0, 1000)
        val b = ((crop.top + crop.height) * 1000 / imgH).coerceIn(0, 1000)
        return "ROI-Crop: image shows zoomed region x=$l..$r, y=$t..$b. Prefer exact element \"id\"; if giving raw (x,y), use coordinates inside this cropped image.\n"
    }
}

/**
 * Pure JVM-testable guard confirming a queued list-action button (e.g. Add Friend / Follow / Like)
 * is still anchored at roughly the same place after an in-place button-state update.
 */
object ListBatchSafety {
    fun isTargetStillAnchored(
        prevAction: AgentAction,
        nextAction: AgentAction,
        originalElems: List<ScreenElement>,
        liveElems: List<ScreenElement>,
        maxDriftNorm: Int = 45
    ): Boolean {
        if (nextAction.x !in 0..1000 || nextAction.y !in 0..1000) return false
        if (prevAction.targetId.isNotBlank() && prevAction.targetId.equals(nextAction.targetId, ignoreCase = true)) {
            return false
        }
        val orig = if (nextAction.targetId.isNotBlank()) {
            originalElems.firstOrNull { it.id.equals(nextAction.targetId, ignoreCase = true) }
        } else null
        val dxPrev = prevAction.x - nextAction.x
        val dyPrev = prevAction.y - nextAction.y
        if (prevAction.x in 0..1000 && prevAction.y in 0..1000 && dxPrev * dxPrev + dyPrev * dyPrev <= 20 * 20) {
            return false
        }
        val expectedX = orig?.cx ?: nextAction.x
        val expectedY = orig?.cy ?: nextAction.y
        val nearLive = liveElems.any { el ->
            val dx = kotlin.math.abs(el.cx - expectedX)
            val dy = kotlin.math.abs(el.cy - expectedY)
            if (dx > maxDriftNorm || dy > maxDriftNorm) return@any false
            if (orig != null && orig.resId.isNotBlank() && el.resId.isNotBlank()) {
                return@any el.resId.equals(orig.resId, ignoreCase = true)
            }
            if (orig != null && orig.label.isNotBlank() && el.label.isNotBlank()) {
                return@any el.label.equals(orig.label, ignoreCase = true)
            }
            el.kind == "button" || el.kind == "text"
        }
        return nearLive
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
        steeringPending: Boolean = false,
        smallLayoutChangeOnly: Boolean = false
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
            // Two consecutive taps proceed if screen didn't change OR only an in-place button state toggled
            // (e.g. "Add Friend" -> "Requested") on a distinct target ID.
            prev.action == "tap" && next.action == "tap" ->
                !screenChanged || (
                    smallLayoutChangeOnly &&
                        prev.targetId.isNotBlank() &&
                        next.targetId.isNotBlank() &&
                        !prev.targetId.equals(next.targetId, ignoreCase = true)
                    )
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
            g in setOf("scroll left", "বামে যাও", "বামে স্ক্রল", "বামে স্ক্রল করো", "স্ক্রল লেফট") ->
                AgentAction("scroll_left", reason = "দ্রুত Scroll left")
            g in setOf("scroll right", "ডানে যাও", "ডানে স্ক্রল", "ডানে স্ক্রল করো", "স্ক্রল রাইট") ->
                AgentAction("scroll_right", reason = "দ্রুত Scroll right")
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

/**
 * Pure JVM-testable 4-directional swipe geometry calculator (0..1000 normalized).
 * Keeps horizontal swipes inside 160..840 so Android edge-back system gestures are never triggered,
 * and honors optional target strip/container bounds or coordinates when supplied.
 */
object ScrollGeometry {
    fun isScrollAction(action: String): Boolean =
        action in setOf("scroll_down", "scroll_up", "scroll_left", "scroll_right")

    fun computeNormalizedSwipe(
        action: AgentAction,
        elements: List<ScreenElement> = emptyList()
    ): IntArray {
        if (action.action == "swipe") {
            return intArrayOf(
                action.x.coerceIn(20, 980),
                action.y.coerceIn(20, 980),
                action.x2.coerceIn(20, 980),
                action.y2.coerceIn(20, 980)
            )
        }
        val targetEl = if (action.targetId.isNotBlank()) {
            elements.firstOrNull { it.id.equals(action.targetId, ignoreCase = true) }
        } else null
        val bandX = (targetEl?.cx ?: action.x).takeIf { it in 80..920 } ?: 500
        val bandY = (targetEl?.cy ?: action.y).takeIf { it in 90..910 } ?: 500

        return when (action.action) {
            "scroll_down" -> {
                val (y1, y2) = if (targetEl != null && (targetEl.bottom - targetEl.top) >= 260) {
                    val top = (targetEl.top + 60).coerceIn(120, 420)
                    val bot = (targetEl.bottom - 60).coerceIn(580, 880)
                    bot to top
                } else 740 to 280
                intArrayOf(bandX, y1, bandX, y2)
            }
            "scroll_up" -> {
                val (y1, y2) = if (targetEl != null && (targetEl.bottom - targetEl.top) >= 260) {
                    val top = (targetEl.top + 60).coerceIn(120, 420)
                    val bot = (targetEl.bottom - 60).coerceIn(580, 880)
                    top to bot
                } else 280 to 740
                intArrayOf(bandX, y1, bandX, y2)
            }
            // Reveal content further RIGHT -> finger swipes right-to-left (avoiding system edge back).
            "scroll_right" -> {
                val xStart = if (targetEl != null && (targetEl.right - targetEl.left) >= 320) {
                    (targetEl.right - 60).coerceIn(620, 860)
                } else 820
                val xEnd = if (targetEl != null && (targetEl.right - targetEl.left) >= 320) {
                    (targetEl.left + 60).coerceIn(140, 380)
                } else 180
                intArrayOf(xStart, bandY, xEnd, bandY)
            }
            // Reveal content further LEFT -> finger swipes left-to-right (avoiding system edge back).
            "scroll_left" -> {
                val xStart = if (targetEl != null && (targetEl.right - targetEl.left) >= 320) {
                    (targetEl.left + 60).coerceIn(140, 380)
                } else 180
                val xEnd = if (targetEl != null && (targetEl.right - targetEl.left) >= 320) {
                    (targetEl.right - 60).coerceIn(620, 860)
                } else 820
                intArrayOf(xStart, bandY, xEnd, bandY)
            }
            else -> intArrayOf(500, 740, 500, 280)
        }
    }
}
