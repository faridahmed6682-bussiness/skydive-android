package com.farid.divepilot

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** Pure snapshot of real + estimated token usage for UI telemetry. */
data class TokenStats(
    val sessionCalls: Int = 0,
    val sessionPromptTokens: Long = 0L,
    val sessionCompletionTokens: Long = 0L,
    val sessionSavedTokens: Long = 0L,
    val zeroLlmHits: Int = 0,
    val lastTaskCalls: Int = 0,
    val lastTaskTotalTokens: Long = 0L,
    val lastTaskSavedTokens: Long = 0L
) {
    val sessionTotalTokens: Long get() = sessionPromptTokens + sessionCompletionTokens
    val savedPercent: Int
        get() {
            val denom = sessionTotalTokens + sessionSavedTokens
            return if (denom <= 0L) 0 else ((sessionSavedTokens * 100.0) / denom).roundToInt().coerceIn(0, 99)
        }
    val lastTaskSavedPercent: Int
        get() {
            val denom = lastTaskTotalTokens + lastTaskSavedTokens
            return if (denom <= 0L) 0 else ((lastTaskSavedTokens * 100.0) / denom).roundToInt().coerceIn(0, 99)
        }
}

/** Thread-safe tracker of real API token usage and estimated savings from compression/fast-paths. */
object TokenTracker {
    private val sessionCalls = AtomicInteger(0)
    private val sessionPrompt = AtomicLong(0L)
    private val sessionCompletion = AtomicLong(0L)
    private val sessionSaved = AtomicLong(0L)
    private val zeroLlmHits = AtomicInteger(0)

    private val taskCalls = AtomicInteger(0)
    private val taskPrompt = AtomicLong(0L)
    private val taskCompletion = AtomicLong(0L)
    private val taskSaved = AtomicLong(0L)

    fun estimateTokens(text: String): Long =
        if (text.isEmpty()) 0L else ((text.length / 3.8) + 0.5).toLong().coerceAtLeast(1L)

    fun resetTask() {
        taskCalls.set(0)
        taskPrompt.set(0L)
        taskCompletion.set(0L)
        taskSaved.set(0L)
    }

    fun recordCall(promptTokens: Long, completionTokens: Long) {
        val p = promptTokens.coerceAtLeast(0L)
        val c = completionTokens.coerceAtLeast(0L)
        sessionCalls.incrementAndGet()
        sessionPrompt.addAndGet(p)
        sessionCompletion.addAndGet(c)
        taskCalls.incrementAndGet()
        taskPrompt.addAndGet(p)
        taskCompletion.addAndGet(c)
    }

    fun recordSaved(tokens: Long) {
        if (tokens <= 0L) return
        sessionSaved.addAndGet(tokens)
        taskSaved.addAndGet(tokens)
    }

    /** Record a task/step completed locally with 0 LLM calls (e.g. Direct Intent, Macro, Label Match). */
    fun recordZeroLlmHit(estimatedSavedTokens: Long = 650L) {
        zeroLlmHits.incrementAndGet()
        recordSaved(estimatedSavedTokens)
    }

    fun snapshot(): TokenStats = TokenStats(
        sessionCalls = sessionCalls.get(),
        sessionPromptTokens = sessionPrompt.get(),
        sessionCompletionTokens = sessionCompletion.get(),
        sessionSavedTokens = sessionSaved.get(),
        zeroLlmHits = zeroLlmHits.get(),
        lastTaskCalls = taskCalls.get(),
        lastTaskTotalTokens = taskPrompt.get() + taskCompletion.get(),
        lastTaskSavedTokens = taskSaved.get()
    )

    fun resetAll() {
        sessionCalls.set(0)
        sessionPrompt.set(0L)
        sessionCompletion.set(0L)
        sessionSaved.set(0L)
        zeroLlmHits.set(0)
        resetTask()
    }
}

data class CompressedElements(
    val text: String,
    val keptCount: Int,
    val rawChars: Int,
    val compressedChars: Int,
    val estimatedSavedTokens: Long
)

/**
 * Bilingual (Bangla / English / Banglish) candidate scorer & pre-ranker:
 * - Expands goal words via [BanglaPhonetic] and bilingual UI synonyms
 * - Scores elements by label/context/resId/role/focused/nav-anchor/learned signals
 * - Lets [ElementCompressor] send top ~28-32 relevant elements to the LLM (slashing TTFT)
 * - Lets Set-of-Marks render only top ~18 high-relevance badges instead of cluttering 110 boxes
 */
object CandidateRanker {
    data class ScoredElement(
        val element: ScreenElement,
        val score: Int
    )

    private val nonWordRe = Regex("""[^\p{L}\p{M}\p{N}\s]+""")
    private val wsRe = Regex("""\s+""")
    private val stopWords = setOf(
        "the", "a", "an", "to", "in", "on", "of", "for", "and", "or", "at", "by", "from", "with", "into",
        "please", "tap", "click", "press", "hit", "open", "select", "go", "switch", "button", "tab", "icon",
        "করো", "কর", "করুন", "করে", "দাও", "দিন", "যাও", "যান", "খোলো", "খুলুন", "চাপো", "চাপ",
        "ট্যাপ", "ক্লিক", "বাটন", "বাটনে", "ট্যাব", "ট্যাবে", "আইকন", "আইকনে", "এখন", "তারপর", "এরপর",
        "এবং", "আর", "এই", "ওই", "একটু", "দয়া", "দয়া"
    )
    private val sensitiveRe = Regex(
        """(?i)\b(pay|payment|bkash|nagad|rocket|upay|send\s*money|transfer|delete|remove|uninstall|password|passcode|otp|pin|confirm\s*order|checkout|logout|sign\s*out)\b|টাকা|পেমেন্ট|ডিলিট|মুছ|আনইনস্টল|পাসওয়ার্ড|পাসওয়ার্ড|ওটিপি|পিন"""
    )
    private val complexIntentRe = Regex(
        """(?i)\b(type|write|enter\s+text|reply|comment|explain|describe|summarize|first|second|third|choose|pick|compare|install|download|all|every)\b|লিখ|টাইপ|রিপ্লাই|কমেন্ট|প্রথম|দ্বিতীয়|দ্বিতীয়|তৃতীয়|যদি|এবং|তারপর|এরপর|সবগুলো|সবাই|দিয়ে\s+সার্চ|দিয়ে\s+সার্চ|খুঁজে\s+বের"""
    )
    private val synonymGroups: List<Set<String>> = listOf(
        setOf("search", "find", "সার্চ", "খুঁজুন", "খোঁজ", "খোজ"),
        setOf("settings", "preferences", "সেটিংস", "সেটিং"),
        setOf("home", "হোম"),
        setOf("back", "ব্যাক", "পেছনে", "পিছনে"),
        setOf("close", "dismiss", "বন্ধ"),
        setOf("skip", "স্কিপ", "এড়িয়ে"),
        setOf("next", "continue", "পরবর্তী", "এগিয়ে", "নেক্সট"),
        setOf("done", "finish", "সম্পন্ন", "শেষ", "ডান"),
        setOf("save", "সেভ", "সংরক্ষণ"),
        setOf("share", "শেয়ার", "শেয়ার"),
        setOf("like", "লাইক"),
        setOf("follow", "ফলো"),
        setOf("add friend", "add", "এ্যাড ফ্রেন্ড", "অ্যাড ফ্রেন্ড", "ফ্রেন্ড"),
        setOf("subscribe", "সাবস্ক্রাইব"),
        setOf("download", "ডাউনলোড"),
        setOf("filter", "ফিল্টার"),
        setOf("comment", "comments", "কমেন্ট", "মন্তব্য"),
        setOf("post", "পোস্ট"),
        setOf("send", "সেন্ড", "পাঠাও", "পাঠান"),
        setOf("chat", "chats", "message", "messages", "inbox", "চ্যাট", "মেসেজ", "ইনবক্স"),
        setOf("notification", "notifications", "নোটিফিকেশন"),
        setOf("profile", "account", "প্রোফাইল", "অ্যাকাউন্ট"),
        setOf("people", "পিপল"),
        setOf("reels", "reel", "রিলস"),
        setOf("shorts", "short", "শর্টস"),
        setOf("video", "videos", "ভিডিও"),
        setOf("photo", "photos", "gallery", "ছবি", "ফটো", "গ্যালারি"),
        setOf("group", "groups", "গ্রুপ"),
        setOf("page", "pages", "পেজ"),
        setOf("allow", "অনুমতি"),
        setOf("cancel", "বাতিল", "ক্যানসেল"),
        setOf("retry", "আবার"),
        setOf("menu", "more", "মেনু", "আরও"),
        setOf("call", "কল"),
        setOf("play", "প্লে", "চালাও")
    )

    private fun normalize(s: String): String =
        wsRe.replace(nonWordRe.replace(s.lowercase(), " "), " ").trim()

    fun expandGoalTokens(goal: String): Set<String> {
        val norm = normalize(goal)
        if (norm.isBlank()) return emptySet()
        val out = LinkedHashSet<String>()
        val words = norm.split(' ').filter { it.length >= 2 && it !in stopWords }
        for (w in words) {
            out.add(w)
            // Strip common Bengali case suffixes like -এ, -তে, -কে, -ের
            for (suf in listOf("তে", "কে", "ের", "রা", "গুলো", "টা", "টি", "এ", "য়", "য়")) {
                if (w.endsWith(suf) && w.length - suf.length >= 2) {
                    out.add(w.removeSuffix(suf))
                }
            }
            if (w.all { it in 'a'..'z' } && w.length >= 3) {
                BanglaPhonetic.candidates(w).forEach { cand ->
                    val c = normalize(cand)
                    if (c.length >= 2 && c != w) out.add(c)
                }
            }
        }
        val snapshot = out.toList()
        for (tok in snapshot) {
            for (group in synonymGroups) {
                if (tok in group || group.any { it.contains(' ') && it in norm }) {
                    out.addAll(group)
                }
            }
        }
        return out
    }

    fun scoreElement(
        el: ScreenElement,
        goalTokens: Set<String>,
        goalPhrase: String = "",
        learnedLabels: Set<String> = emptySet()
    ): Int {
        val labelNorm = normalize(el.label)
        val ctxNorm = normalize(el.context)
        val resNorm = normalize(el.resId.replace('_', ' ').replace('-', ' '))
        val isActionable = el.kind == "button" || el.kind == "input" ||
            el.id.startsWith("v") || el.id.startsWith("o")
        val disabled = el.state.contains("disabled", ignoreCase = true)

        var score = when {
            el.state.contains("focused", ignoreCase = true) -> 28
            el.kind == "input" -> 18
            el.kind == "button" -> 12
            el.id.startsWith("v") -> 10
            el.id.startsWith("o") -> 8
            else -> 0
        }
        if (el.state.contains("scrollable", ignoreCase = true)) score += 6
        if (isActionable && (el.cy <= 170 || el.cy >= 850)) score += 4
        if (disabled) score -= 24
        if (!isActionable && labelNorm.length < 2) score -= 12

        if (goalPhrase.length >= 2 && labelNorm.isNotEmpty()) {
            if (labelNorm == goalPhrase) score += 62
            else if (goalPhrase in labelNorm || (labelNorm.length >= 4 && labelNorm in goalPhrase)) score += 42
        }

        if (goalTokens.isNotEmpty()) {
            val labelWords = if (labelNorm.isNotEmpty()) labelNorm.split(' ').toSet() else emptySet()
            val ctxWords = if (ctxNorm.isNotEmpty()) ctxNorm.split(' ').toSet() else emptySet()
            val resWords = if (resNorm.isNotEmpty()) resNorm.split(' ').toSet() else emptySet()
            var labelHits = 0
            var ctxHits = 0
            var resHits = 0
            for (tok in goalTokens) {
                if (tok.length < 2) continue
                when {
                    tok in labelWords -> { score += 44; labelHits++ }
                    tok.length >= 4 && labelNorm.isNotEmpty() && (tok in labelNorm || labelWords.any { it.startsWith(tok) || tok.startsWith(it) }) -> {
                        score += 24; labelHits++
                    }
                }
                if (ctxWords.isNotEmpty() && (tok in ctxWords || (tok.length >= 4 && tok in ctxNorm))) {
                    score += 18; ctxHits++
                }
                if (resWords.isNotEmpty() && (tok in resWords || (tok.length >= 4 && tok in resNorm))) {
                    score += 20; resHits++
                }
                if (labelHits >= 3 && ctxHits >= 1 && resHits >= 1) break
            }
        }

        if (learnedLabels.isNotEmpty()) {
            val learnedMatch = learnedLabels.any { l ->
                val ln = normalize(l)
                ln.length >= 2 && (ln == labelNorm || ln == resNorm)
            }
            if (learnedMatch) score += 20
        }
        return score
    }

    fun rank(
        elements: List<ScreenElement>,
        goal: String,
        learnedLabels: Set<String> = emptySet()
    ): List<ScoredElement> {
        if (elements.isEmpty()) return emptyList()
        val tokens = expandGoalTokens(goal)
        val phrase = normalize(goal)
        return elements.map { el ->
            ScoredElement(el, scoreElement(el, tokens, phrase, learnedLabels))
        }.sortedWith(
            compareByDescending<ScoredElement> { it.score }
                .thenBy { it.element.cy }
                .thenBy { it.element.cx }
        )
    }

    /**
     * Pick the top [maxBadges] interactive/visual/OCR controls for Set-of-Marks drawing
     * so screenshots stay crisp (15-20 badges max instead of 110 overlapping boxes).
     */
    fun selectSoMCandidates(
        elements: List<ScreenElement>,
        goal: String = "",
        maxBadges: Int = 18
    ): List<ScreenElement> {
        val interactive = elements.filter {
            it.kind == "button" || it.kind == "input" || it.id.startsWith("v") || it.id.startsWith("o")
        }.ifEmpty { elements }
        val cap = maxBadges.coerceIn(6, 30)
        if (interactive.size <= cap) return interactive
        val ranked = rank(interactive, goal)
        return ranked.take(cap)
            .map { it.element }
            .sortedWith(compareBy<ScreenElement> { it.top / 35 }.thenBy { it.left })
    }

    /**
     * Conservative 0-LLM unambiguous bilingual tap matcher for goals like "সেটিংস এ যাও" or
     * "search icon এ চাপো" when one interactive candidate clearly dominates all others.
     */
    fun tryHighConfidenceMatch(
        goal: String,
        activeSubgoal: String?,
        elements: List<ScreenElement>,
        recentHistory: List<String> = emptyList(),
        lastNoChange: Boolean = false
    ): AgentAction? {
        if (lastNoChange || elements.isEmpty()) return null
        val query = (activeSubgoal?.takeIf { it.isNotBlank() } ?: goal).trim()
        if (query.length < 2 || query.length > 72) return null
        if (sensitiveRe.containsMatchIn(goal) || sensitiveRe.containsMatchIn(query)) return null
        if (complexIntentRe.containsMatchIn(query)) return null
        val tokens = expandGoalTokens(query)
        if (tokens.isEmpty()) return null

        val interactive = elements.filter { el ->
            (el.kind == "button" || el.kind == "input") &&
                !el.state.contains("disabled", ignoreCase = true) &&
                el.cx in 0..1000 && el.cy in 0..1000 &&
                el.label.isNotBlank()
        }
        if (interactive.isEmpty()) return null

        val ranked = rank(interactive, query)
        val best = ranked[0]
        val secondScore = ranked.getOrNull(1)?.score ?: Int.MIN_VALUE
        // Require a crisp bilingual/label match (52+) + wide margin over any runner-up
        if (best.score < 52 || (best.score - secondScore) < 24) return null

        if (!ZeroLlmAntiLoop.isExplicitNavGoal(query) &&
            SkydiveActionCache.isTransientNavTarget(best.element.label, best.element.resId)
        ) {
            return null
        }
        val isSearchEl = best.element.label.contains("search", ignoreCase = true) ||
            best.element.resId.contains("search", ignoreCase = true)
        if (isSearchEl && best.element.kind == "button" && ZeroLlmAntiLoop.hasOpenSearchInput(elements)) {
            return null
        }
        if (ZeroLlmAntiLoop.wasRecentlyTapped(best.element.id, best.element.label, recentHistory, windowEntries = 12)) {
            return null
        }

        return AgentAction(
            action = "tap",
            x = best.element.cx,
            y = best.element.cy,
            targetId = best.element.id,
            reason = "⚡ দ্রুত র‍্যাংক ক্লিক: ${best.element.label.take(28)}",
            confidence = 0.93
        )
    }
}

/**
 * Lossless-for-action element list compressor:
 * - Drops blank/1-char decorative text noise
 * - Deduplicates identical labels in the same screen bucket
 * - When [goal] is given, uses [CandidateRanker] to keep the top relevant controls + anchors
 * - Emits compact single-line format: `e1 b 900,80 Search`
 */
object ElementCompressor {
    private val keyStates = setOf("selected", "checked", "disabled", "password", "focused", "scrollable")

    private fun shortKind(el: ScreenElement): String = when {
        el.id.startsWith("v") -> "v"
        el.id.startsWith("o") -> "o"
        el.kind == "button" -> "b"
        el.kind == "input" -> "i"
        else -> "t"
    }

    private fun priority(el: ScreenElement): Int = when {
        el.state.contains("focused") -> -1
        el.kind == "input" -> 0
        el.kind == "button" -> 1
        el.id.startsWith("v") -> 2
        el.id.startsWith("o") -> 3
        else -> 4
    }

    fun compress(
        elements: List<ScreenElement>,
        maxElements: Int = 75,
        maxChars: Int = 4600,
        goal: String = "",
        learnedLabels: Set<String> = emptySet()
    ): CompressedElements {
        if (elements.isEmpty()) return CompressedElements("", 0, 0, 0, 0L)
        val rawChars = elements.sumOf { it.toPromptLine().length + 1 }
        val seen = HashSet<String>()
        val candidates = ArrayList<ScreenElement>(elements.size)

        for (el in elements) {
            val isActionable = el.kind == "button" || el.kind == "input" ||
                el.id.startsWith("v") || el.id.startsWith("o")
            val label = el.label.trim().replace(Regex("\\s+"), " ")
            // Drop purely decorative / empty non-interactive text noise.
            if (!isActionable && label.length < 2 && el.resId.isBlank()) continue
            if (!isActionable && el.right - el.left < 10 && el.bottom - el.top < 10) continue
            val dedupeKey = "${shortKind(el)}|${label.lowercase()}|${el.cx / 45}|${el.cy / 45}"
            if (label.isNotBlank() && !seen.add(dedupeKey)) continue
            candidates.add(el)
        }

        // Detect repeated actionable labels (e.g. 10 visible "Add friend" / "Follow" / "Like" buttons)
        // so list batching doesn't silently drop items 6-10 behind the 34-element compression cap.
        val repeatGroups = candidates
            .filter { (it.kind == "button" || it.kind == "input") && it.label.trim().length >= 2 }
            .groupBy { it.label.trim().lowercase() }
            .filterValues { it.size >= 3 }
        val hasRepeatList = repeatGroups.isNotEmpty()
        val ordered = if (goal.isNotBlank() && candidates.size > 24) {
            val baseCap = if (hasRepeatList) 54 else 34
            val effectiveCap = minOf(maxElements, baseCap)
            CandidateRanker.rank(candidates, goal, learnedLabels)
                .take(effectiveCap)
                .map { it.element }
                .sortedWith(compareBy<ScreenElement> { it.top / 35 }.thenBy { it.left })
        } else {
            candidates
                .sortedWith(compareBy<ScreenElement> { priority(it) }.thenBy { it.cy }.thenBy { it.cx })
                .take(maxElements)
        }

        val sb = StringBuilder()
        if (hasRepeatList) {
            val keptIds = ordered.map { it.id }.toHashSet()
            for ((_, items) in repeatGroups.entries.sortedByDescending { it.value.size }.take(3)) {
                val keptItems = items.filter { it.id in keptIds }
                if (keptItems.size >= 3) {
                    val sampleLabel = keptItems.first().label.trim().replace(Regex("\\s+"), " ").take(24)
                    val idList = keptItems.take(15).joinToString(",") { it.id }
                    val header = "# Repeat: \"$sampleLabel\" x${keptItems.size} [$idList]"
                    if (sb.length + header.length + 1 <= maxChars) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(header)
                    }
                }
            }
        }
        var kept = 0
        for (el in ordered) {
            val label = el.label.trim().replace(Regex("\\s+"), " ").take(56)
            val isActionable = el.kind == "button" || el.kind == "input"
            val line = buildString {
                append(el.id).append(' ').append(shortKind(el))
                append(' ').append(el.cx).append(',').append(el.cy)
                if (label.isNotBlank()) append(' ').append(label)
                if (el.context.isNotBlank()) {
                    append(" {in:").append(el.context.trim().take(28)).append('}')
                }
                if (el.resId.isNotBlank() && el.resId != "ocr" && el.resId != "omniparser" &&
                    (label.length < 3 || isActionable)
                ) {
                    append(" #").append(el.resId.take(24))
                }
                if (el.state.isNotBlank()) {
                    val lowStates = el.state.lowercase().split(',', ' ')
                        .map { it.trim() }
                        .filter { it in keyStates }
                    if (lowStates.isNotEmpty()) append(" (").append(lowStates.joinToString(",")).append(')')
                }
            }
            if (sb.length + line.length + 1 > maxChars) break
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(line)
            kept++
        }
        val out = sb.toString()
        val savedChars = (rawChars - out.length).coerceAtLeast(0)
        val savedTokens = (savedChars / 3.8).toLong()
        return CompressedElements(out, kept, rawChars, out.length, savedTokens)
    }

    /**
     * Delta-Only Tree Protocol: when continuing in the same app across steps, sends only
     * added/changed UI nodes, removed labels, and top live anchors instead of repeating
     * the entire element tree (cuts input tokens & TTFT when most controls are static).
     */
    fun compressDelta(
        previous: List<ScreenElement>,
        current: List<ScreenElement>,
        goal: String = "",
        learnedLabels: Set<String> = emptySet(),
        maxDeltaItems: Int = 18,
        maxAnchors: Int = 4,
        maxChars: Int = 2200
    ): CompressedElements? {
        if (previous.isEmpty() || current.size < 10) return null
        fun stableSig(el: ScreenElement): String {
            val lbl = el.label.trim().replace(Regex("\\s+"), " ").lowercase().take(40)
            val st = el.state.trim().lowercase()
            return "${shortKind(el)}|${el.resId.trim().lowercase()}|$lbl|${el.cx / 40}|${el.cy / 40}|$st"
        }

        val prevMap = HashMap<String, ScreenElement>(previous.size * 2)
        for (p in previous) {
            prevMap.putIfAbsent(stableSig(p), p)
        }
        val currSigs = HashSet<String>(current.size * 2)
        val addedOrChanged = ArrayList<ScreenElement>()
        var unchangedCount = 0

        for (c in current) {
            val isActionable = c.kind == "button" || c.kind == "input" ||
                c.id.startsWith("v") || c.id.startsWith("o")
            val cleanLbl = c.label.trim()
            if (!isActionable && cleanLbl.length < 2 && c.resId.isBlank()) continue
            val sig = stableSig(c)
            currSigs.add(sig)
            if (sig in prevMap) unchangedCount++ else addedOrChanged.add(c)
        }

        val removedLabels = previous.asSequence()
            .filter { p ->
                (p.kind == "button" || p.kind == "input" || p.label.trim().length >= 2) &&
                    stableSig(p) !in currSigs
            }
            .mapNotNull { it.label.trim().replace(Regex("\\s+"), " ").take(24).takeIf { s -> s.isNotBlank() } }
            .distinct()
            .take(6)
            .toList()

        // Require substantial static overlap; otherwise a full compressed tree is safer and clearer.
        if (unchangedCount < 6 || addedOrChanged.size > (current.size * 55) / 100) return null

        val full = compress(current, goal = goal, learnedLabels = learnedLabels)
        val rankedAdded = if (goal.isNotBlank() && addedOrChanged.size > maxDeltaItems) {
            CandidateRanker.rank(addedOrChanged, goal, learnedLabels)
                .take(maxDeltaItems)
                .map { it.element }
        } else {
            addedOrChanged.take(maxDeltaItems)
        }
        val addedIds = rankedAdded.map { it.id }.toHashSet()

        // Keep top goal-relevant/focused anchors with live current IDs so the model can still tap unchanged controls.
        val anchors = (if (goal.isNotBlank()) {
            CandidateRanker.rank(current, goal, learnedLabels).map { it.element }
        } else {
            current.sortedBy { priority(it) }
        }).filter {
            (it.kind == "button" || it.kind == "input" || it.state.contains("focused")) &&
                it.id !in addedIds
        }.take(maxAnchors)

        fun formatCompactLine(el: ScreenElement, prefix: String): String = buildString {
            append(prefix).append(el.id).append(' ').append(shortKind(el))
            append(' ').append(el.cx).append(',').append(el.cy)
            val label = el.label.trim().replace(Regex("\\s+"), " ").take(48)
            if (label.isNotBlank()) append(' ').append(label)
            if (el.resId.isNotBlank() && el.resId != "ocr" && el.resId != "omniparser" &&
                (label.length < 3 || el.kind == "button" || el.kind == "input")
            ) {
                append(" #").append(el.resId.take(22))
            }
            if (el.state.isNotBlank()) {
                val lowStates = el.state.lowercase().split(',', ' ')
                    .map { it.trim() }
                    .filter { it in keyStates }
                if (lowStates.isNotEmpty()) append(" (").append(lowStates.joinToString(",")).append(')')
            }
        }

        val sb = StringBuilder()
        sb.append("UI-Delta (unchanged=").append(unchangedCount)
        if (removedLabels.isNotEmpty()) {
            sb.append(", removed=[").append(removedLabels.joinToString(", ")).append(']')
        }
        sb.append("):")
        var kept = 0
        for (el in rankedAdded) {
            val line = formatCompactLine(el, "+ ")
            if (sb.length + line.length + 1 > maxChars) break
            sb.append('\n').append(line)
            kept++
        }
        for (el in anchors) {
            val line = formatCompactLine(el, "= ")
            if (sb.length + line.length + 1 > maxChars) break
            sb.append('\n').append(line)
            kept++
        }
        val deltaText = sb.toString()
        // Only switch to delta payload when it saves >= 30% over the full compressed tree.
        if (kept == 0 || deltaText.length >= (full.compressedChars * 72) / 100) return null
        val savedChars = (full.rawChars - deltaText.length).coerceAtLeast(0)
        return CompressedElements(
            text = deltaText,
            keptCount = kept,
            rawChars = full.rawChars,
            compressedChars = deltaText.length,
            estimatedSavedTokens = (savedChars / 3.8).toLong()
        )
    }
}

/** Keeps the most recent steps verbatim and folds older history into one concise summary line. */
object HistoryPruner {
    fun prune(history: List<String>, maxRecent: Int = 6): Pair<List<String>, Long> {
        if (history.size <= maxRecent) return history to 0L
        val rawChars = history.sumOf { it.length + 1 }
        val older = history.dropLast(maxRecent)
        val recent = history.takeLast(maxRecent)
        val actionCounts = linkedMapOf<String, Int>()
        for (line in older) {
            if (line.startsWith("[Reflection]") || line.startsWith("LOOP:")) continue
            val verb = line.substringBefore(' ').trim().lowercase()
            if (verb.length in 2..14) {
                actionCounts[verb] = (actionCounts[verb] ?: 0) + 1
            }
        }
        val summary = if (actionCounts.isNotEmpty()) {
            "Earlier (${older.size} notes): " + actionCounts.entries.joinToString(", ") { "${it.key}×${it.value}" }
        } else {
            "Earlier: ${older.size} steps completed"
        }
        val pruned = listOf(summary) + recent
        val prunedChars = pruned.sumOf { it.length + 1 }
        val savedTokens = ((rawChars - prunedChars).coerceAtLeast(0) / 3.8).toLong()
        return pruned to savedTokens
    }
}

/**
 * Zero-LLM direct button/label matcher for unambiguous single-tap commands
 * (e.g. "Search চাপো", "tap Play", "Allow বাটনে ক্লিক করো").
 * Still passes through SafetyGate and approveEveryTap in AgentEngine!
 */
object DirectLabelMatcher {
    private val multiStepMarkers = listOf(
        "তারপর", "এরপর", "then", "after", "and", "এবং", "সার্চ করে", "search করে",
        "খুলে", "open", "type", "লিখ", "write"
    )
    private val tapPrefixRegex = Regex("^(?:tap|click|press|চাপো|ক্লিক|ট্যাপ)\\s+(?:on\\s+|the\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val tapSuffixRegex = Regex("^(.+?)\\s+(?:বাটনে|বাটন|button|tab|আইকন)?\\s*(?:চাপো|চাপ|ক্লিক\\s*করো|ট্যাপ\\s*করো|ক্লিক|ট্যাপ|press|tap|click)$", RegexOption.IGNORE_CASE)

    fun extractTarget(goal: String): String? {
        val cleaned = goal.trim().replace(Regex("[।.!?]+$"), "").trim()
        if (cleaned.length < 3) return null
        val low = cleaned.lowercase()
        if (multiStepMarkers.any { it in low }) return null
        val raw = tapPrefixRegex.find(cleaned)?.groupValues?.getOrNull(1)
            ?: tapSuffixRegex.find(cleaned)?.groupValues?.getOrNull(1)
            ?: return null
        val target = raw.trim().trim('"', '\'', '“', '”')
            .removeSuffix("বাটনে").removeSuffix("বাটন").removeSuffix("button").trim()
        val words = target.split(Regex("\\s+")).filter { it.isNotBlank() }
        return if (words.size in 1..3 && target.length in 2..28) target else null
    }

    fun match(goal: String, elements: List<ScreenElement>): AgentAction? {
        val target = extractTarget(goal) ?: return null
        val normTarget = target.lowercase()
        val matches = elements.filter { el ->
            val actionable = el.kind == "button" || el.kind == "input" ||
                el.id.startsWith("v") || el.id.startsWith("o")
            actionable && el.label.trim().equals(normTarget, ignoreCase = true)
        }
        if (matches.size != 1) return null
        val el = matches[0]
        return AgentAction(
            action = "tap",
            x = el.cx,
            y = el.cy,
            targetId = el.id,
            reason = "দ্রুত ট্যাপ: ${el.label.take(30)}",
            confidence = 1.0
        )
    }
}
