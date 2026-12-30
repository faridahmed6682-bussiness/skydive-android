package com.farid.divepilot

/**
 * Pure JVM-testable compact UI formatting, short element indexing (e1, e2...),
 * text matching, and delta diffing so large models (Muse) receive smaller,
 * higher-accuracy screen snapshots in every MCP response.
 */
data class IndexedUiNode(
    val shortId: String,
    val originalRef: String,
    val kind: String,
    val safeLabel: String,
    val cx: Int,
    val cy: Int,
    val resId: String = "",
    val state: String = ""
)

object McpUiFormatter {
    const val MAX_BATCH_STEPS = 8
    const val MAX_COMPACT_LINES = 60

    /**
     * Format compact text lines for fast LLM consumption, e.g.:
     * `[e1] btn "Search" (540,120)`
     */
    fun toCompactText(nodes: List<IndexedUiNode>, maxLines: Int = MAX_COMPACT_LINES): String {
        val sb = StringBuilder()
        var shown = 0
        for (n in nodes) {
            if (shown >= maxLines) {
                sb.append("... (+${nodes.size - shown} more)")
                break
            }
            if (n.safeLabel.isBlank() && n.kind != "input") continue
            val statePart = if (n.state.isNotBlank()) " {${n.state.take(24)}}" else ""
            sb.append("[${n.shortId}] ${n.kind} \"${n.safeLabel.take(48)}\" (${n.cx},${n.cy})$statePart\n")
            shown++
        }
        return sb.toString().trim()
    }

    /**
     * Compute a concise delta summary describing what changed between two screens.
     */
    fun computeDelta(
        beforePkg: String,
        afterPkg: String,
        beforeLabels: List<String>,
        afterLabels: List<String>
    ): String {
        val beforeSet = beforeLabels.map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val afterSet = afterLabels.map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val added = (afterSet - beforeSet).take(5)
        val removed = (beforeSet - afterSet).take(3)
        val parts = ArrayList<String>()
        if (beforePkg.isNotBlank() && afterPkg.isNotBlank() && beforePkg != afterPkg) {
            parts.add("app: $beforePkg -> $afterPkg")
        }
        if (added.isNotEmpty()) {
            parts.add("added: ${added.joinToString(", ") { it.take(24) }}")
        }
        if (removed.isNotEmpty()) {
            parts.add("removed: ${removed.joinToString(", ") { it.take(20) }}")
        }
        return if (parts.isEmpty()) "no major label delta" else parts.joinToString(" | ")
    }

    /**
     * Pick the best matching element for `tap_by_text` / `wait_for_text`.
     * Preference order: exact literal > literal contains > exact bilingual synonym > synonym contains,
     * interactive kind first, shorter label first. Always skips `[REDACTED]` nodes.
     */
    fun findByText(
        nodes: List<IndexedUiNode>,
        query: String,
        exact: Boolean = false,
        index: Int = 0
    ): IndexedUiNode? {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return null
        val interactiveKinds = setOf("btn", "button", "tab", "link", "input", "check", "switch", "item")
        val scored = nodes.mapNotNull { node ->
            val score = McpBilingualMatcher.matchScore(node.safeLabel, needle, exact = exact)
            if (score > 0) node to score else null
        }.sortedWith(
            compareByDescending<Pair<IndexedUiNode, Int>> { it.second }
                .thenByDescending { it.first.kind.lowercase() in interactiveKinds }
                .thenBy { it.first.safeLabel.length }
        )
        if (scored.isEmpty()) return null
        return scored[index.coerceIn(0, scored.lastIndex)].first
    }
}
