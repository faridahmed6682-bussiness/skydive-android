package com.farid.divepilot

/**
 * Tighter UI-dump compression for the model prompt (pure Kotlin):
 * prune -> dedupe -> hoist repeats -> cap by goal relevance.
 *
 * Compared with a raw element dump this drops empty/decorative nodes,
 * collapses exact duplicates, hoists repeated list buttons ("Add friend"
 * x10) into one header line with all ids, truncates long labels, and keeps
 * interactive elements ahead of passive text when the char budget bites.
 * Element ids and centres are preserved verbatim so model replies still
 * resolve against the live tree.
 */
object UiDumpCompression {
    data class Result(
        val text: String,
        val kept: Int,
        val dropped: Int,
        val rawChars: Int
    )

    private fun shortKind(el: ScreenElement): String = when {
        el.id.startsWith("v") -> "v"
        el.id.startsWith("o") -> "o"
        el.kind == "button" -> "b"
        el.kind == "input" -> "i"
        else -> "t"
    }

    private fun isInteractive(el: ScreenElement): Boolean =
        el.kind == "button" || el.kind == "input" ||
            el.id.startsWith("v") || el.id.startsWith("o")

    private fun cleanLabel(raw: String, cap: Int = 48): String =
        raw.trim().replace(Regex("\\s+"), " ").take(cap)

    /** Prune + dedupe, preserving input order. */
    fun prune(elements: List<ScreenElement>): List<ScreenElement> {
        val seen = HashSet<String>()
        val out = ArrayList<ScreenElement>(elements.size)
        for (el in elements) {
            val label = cleanLabel(el.label)
            val interactive = isInteractive(el)
            if (!interactive && label.length < 2 && el.resId.isBlank()) continue
            if (!interactive && (el.right - el.left) < 10 && (el.bottom - el.top) < 10) continue
            if (el.right <= el.left || el.bottom <= el.top) continue
            // Dedupe: same kind+label in the same coarse cell, or same resId+centre.
            val key = if (el.resId.isNotBlank()) {
                "r|${el.resId.lowercase()}|${el.cx / 30}|${el.cy / 30}"
            } else {
                "${shortKind(el)}|${label.lowercase()}|${el.cx / 45}|${el.cy / 45}"
            }
            if ((label.isNotBlank() || el.resId.isNotBlank()) && !seen.add(key)) continue
            out.add(el)
        }
        return out
    }

    private fun line(el: ScreenElement): String = buildString {
        append('[').append(el.id).append(' ').append(shortKind(el))
        append(" @ ").append(el.cx).append(',').append(el.cy).append(']')
        val label = cleanLabel(el.label)
        if (label.isNotEmpty()) append(' ').append(label)
        if (el.context.isNotBlank() && label.isEmpty()) {
            append(" {").append(cleanLabel(el.context, 28)).append('}')
        }
        if (el.resId.isNotBlank()) append(" #").append(el.resId.take(28))
        val state = el.state.split(',').map { it.trim() }
            .filter { it in setOf("focused", "checked", "selected", "disabled", "scrollable") }
        if (state.isNotEmpty()) append(" (").append(state.joinToString(",")).append(')')
    }

    private fun relevance(el: ScreenElement, goalTokens: Set<String>): Int {
        var score = when {
            el.state.contains("focused") -> 100
            el.kind == "input" -> 80
            el.kind == "button" -> 70
            el.id.startsWith("v") || el.id.startsWith("o") -> 55
            else -> 30
        }
        if (goalTokens.isNotEmpty()) {
            val labelTokens = cleanLabel(el.label).lowercase()
                .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
            score += goalTokens.count { it in labelTokens } * 25
        }
        if (el.label.isNotBlank()) score += 5
        return score
    }

    fun compress(
        elements: List<ScreenElement>,
        goal: String = "",
        maxChars: Int = 4200,
        maxElements: Int = 70
    ): Result {
        val rawChars = elements.sumOf { it.toPromptLine().length + 1 }
        if (elements.isEmpty()) return Result("", 0, 0, 0)
        val pruned = prune(elements)
        val goalTokens = goal.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }.toSet()

        // Hoist repeated interactive labels into one header with every id.
        val repeatGroups = pruned
            .filter { isInteractive(it) && cleanLabel(it.label).length >= 2 }
            .groupBy { cleanLabel(it.label).lowercase() }
            .filterValues { it.size >= 3 }

        val ranked = pruned.sortedWith(
            compareByDescending<ScreenElement> { relevance(it, goalTokens) }
                .thenBy { it.cy }.thenBy { it.cx }
        )
        val kept = ArrayList<ScreenElement>()
        var budget = maxChars.coerceAtLeast(400)
        val headerLines = ArrayList<String>()
        for ((label, items) in repeatGroups.entries.sortedByDescending { it.value.size }.take(3)) {
            val ids = items.take(15).joinToString(",") { it.id }
            val header = "# Repeat: \"${label.take(24)}\" x${items.size} [$ids]"
            if (header.length + 1 <= budget) {
                headerLines.add(header)
                budget -= header.length + 1
            }
        }
        for (el in ranked) {
            if (kept.size >= maxElements.coerceAtLeast(1)) break
            val cost = line(el).length + 1
            if (cost > budget && kept.isNotEmpty()) {
                // Keep scanning: a shorter line may still fit.
                if (isInteractive(el)) continue else continue
            }
            kept.add(el)
            budget -= cost
        }
        val ordered = kept.sortedWith(
            compareBy<ScreenElement> { it.top / 35 }.thenBy { it.left }
        )
        val text = buildString {
            headerLines.forEach { append(it).append('\n') }
            ordered.forEach { append(line(it)).append('\n') }
        }.trimEnd()
        return Result(
            text = text,
            kept = kept.size,
            dropped = elements.size - kept.size,
            rawChars = rawChars
        )
    }

    /**
     * Compact diff between two dumps: what appeared / disappeared / moved.
     * Lets a follow-up prompt say "+[e9] Dialog, -[e3] Play" instead of
     * resending the whole tree when little changed.
     */
    fun diff(
        previous: List<ScreenElement>,
        current: List<ScreenElement>,
        maxLines: Int = 24
    ): String {
        fun key(el: ScreenElement): String =
            el.resId.ifBlank { cleanLabel(el.label).lowercase() }
                .ifBlank { el.id }
        val prevByKey = prune(previous).associateBy { key(it) }
        val currByKey = prune(current).associateBy { key(it) }
        val lines = ArrayList<String>()
        for ((k, el) in currByKey) {
            val old = prevByKey[k]
            when {
                old == null -> lines.add("+ ${line(el)}")
                kotlin.math.abs(old.cx - el.cx) > 35 ||
                    kotlin.math.abs(old.cy - el.cy) > 35 ->
                    lines.add("~ ${el.id} moved ${old.cx},${old.cy} -> ${el.cx},${el.cy}")
                old.state != el.state && el.state.isNotBlank() ->
                    lines.add("~ ${el.id} state ${el.state}")
            }
            if (lines.size >= maxLines) break
        }
        if (lines.size < maxLines) {
            for ((k, el) in prevByKey) {
                if (k !in currByKey) lines.add("- ${line(el)}")
                if (lines.size >= maxLines) break
            }
        }
        return lines.take(maxLines).joinToString("\n")
    }
}
