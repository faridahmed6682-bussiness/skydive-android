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
 * Lossless-for-action element list compressor:
 * - Drops blank/1-char decorative text noise
 * - Deduplicates identical labels in the same screen bucket
 * - Prioritizes actionable elements (input, button, v#, o#)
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
        maxChars: Int = 4600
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

        val ordered = candidates
            .sortedWith(compareBy<ScreenElement> { priority(it) }.thenBy { it.cy }.thenBy { it.cx })
            .take(maxElements)

        val sb = StringBuilder()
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
