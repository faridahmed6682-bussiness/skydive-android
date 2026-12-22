package com.farid.divepilot

import android.content.Context
import java.io.File

/**
 * AppAgentX-inspired Macro Recorder & Shortcut Evolution.
 * Records successful, non-sensitive action traces so repeated tasks replay
 * in milliseconds with zero LLM calls (while still running SafetyGate on every step).
 */
data class MacroStep(
    val action: String,          // tap | long_press | type | enter | swipe | scroll_down | scroll_up | scroll_left | scroll_right | back | home
    val x: Int = -1,
    val y: Int = -1,
    val x2: Int = -1,
    val y2: Int = -1,
    val text: String = "",
    val targetLabel: String = "",
    val resId: String = "",
    val pkg: String = "",
    val strictLabelMatch: Boolean = false
) {
    fun toAgentAction(liveElements: List<ScreenElement> = emptyList()): AgentAction {
        // Resilient replay: prefer matching live element label/resId on the current screen.
        val liveMatch = if (action in setOf("tap", "long_press", "type") && liveElements.isNotEmpty()) {
            if (strictLabelMatch && targetLabel.isNotBlank()) {
                liveElements.firstOrNull {
                    it.label.equals(targetLabel, ignoreCase = true) ||
                        targetLabel.lowercase() in it.label.lowercase() ||
                        targetLabel.lowercase() in it.context.lowercase()
                }
            } else {
                liveElements.firstOrNull {
                    resId.isNotBlank() && it.resId.equals(resId, ignoreCase = true)
                } ?: liveElements.firstOrNull {
                    targetLabel.isNotBlank() && it.label.equals(targetLabel, ignoreCase = true)
                }
            }
        } else null
        val rx = if (strictLabelMatch) (liveMatch?.cx ?: -1) else (liveMatch?.cx ?: x)
        val ry = if (strictLabelMatch) (liveMatch?.cy ?: -1) else (liveMatch?.cy ?: y)
        return AgentAction(
            action = action,
            x = rx,
            y = ry,
            x2 = x2,
            y2 = y2,
            text = text,
            reason = if (targetLabel.isNotBlank()) "Macro: $targetLabel" else "Macro: $action",
            targetId = liveMatch?.id.orEmpty()
        )
    }
}

data class SavedMacro(
    val id: String,
    val goal: String,
    val normalizedGoal: String,
    val steps: List<MacroStep>,
    val runCount: Int = 1,
    val failCount: Int = 0,
    val lastDurationMs: Long = 0L,
    val lastUsedMs: Long = 0L,
    val enabled: Boolean = true
)

object MacroMatcher {
    private val stopWords = setOf(
        "the", "a", "an", "to", "for", "on", "in", "my", "please",
        "করো", "করে", "দাও", "এ", "তে", "এর", "একটু", "প্লিজ"
    )

    fun normalizeGoal(goal: String): String =
        goal.trim()
            .lowercase()
            .replace(Regex("[।.!?,;:()\"'`]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun tokens(goal: String): Set<String> =
        normalizeGoal(goal)
            .split(' ')
            .filter { it.length >= 2 && it !in stopWords }
            .toSet()

    fun findMatch(goal: String, macros: List<SavedMacro>): SavedMacro? {
        val norm = normalizeGoal(goal)
        if (norm.length < 3) return null
        val eligible = macros.filter { it.enabled && it.failCount < 3 && it.steps.isNotEmpty() }
        // 1. Exact normalized match
        eligible.firstOrNull { it.normalizedGoal == norm }?.let { return it }
        // 2. High token overlap (>= 0.85 Jaccard and >= 2 shared tokens)
        val gTokens = tokens(goal)
        if (gTokens.size < 2) return null
        eligible
            .mapNotNull { macro ->
                val mTokens = tokens(macro.goal)
                if (mTokens.size < 2) return@mapNotNull null
                val inter = gTokens.intersect(mTokens).size
                val union = gTokens.union(mTokens).size
                val jaccard = inter.toDouble() / union.toDouble()
                if (inter >= 2 && jaccard >= 0.85) macro to jaccard else null
            }
            .maxByOrNull { it.second }
            ?.first
            ?.let { return it }
        // 3. Safe 1-2 slot parameterized variable macro replay (e.g. "youtube search X" or "messenger Y ke Z pathao")
        return findParameterizedMatch(norm, eligible)
    }

    private data class SlotOccurrence(
        val stepIndex: Int,
        val origNorm: String,
        val startPos: Int,
        val endPos: Int
    )

    /**
     * Reuses a learned macro that has 1 or 2 typed variable slots when the new goal preserves
     * the exact surrounding fixed phrasing, updating both `type` texts and any matching tapped
     * target labels (marking substituted taps as [MacroStep.strictLabelMatch] so they never blind-tap).
     */
    fun findParameterizedMatch(normGoal: String, eligible: List<SavedMacro>): SavedMacro? {
        if (normGoal.length !in 5..140) return null
        if (!SkydiveActionCache.isSafeToCache(normGoal, "macro", "macro", sensitive = false)) return null
        for (macro in eligible.sortedByDescending { it.runCount }) {
            val typeSteps = macro.steps.mapIndexedNotNull { idx, step ->
                if (step.action == "type" && step.text.trim().length in 2..48) idx to step else null
            }
            if (typeSteps.isEmpty() || typeSteps.size > 2) continue

            val occurrences = ArrayList<SlotOccurrence>(2)
            var invalid = false
            for ((idx, step) in typeSteps) {
                val origSlot = normalizeGoal(step.text)
                if (origSlot.length < 2) { invalid = true; break }
                val pos = macro.normalizedGoal.indexOf(origSlot)
                if (pos < 0 || pos != macro.normalizedGoal.lastIndexOf(origSlot)) { invalid = true; break }
                val beforeOk = pos == 0 || macro.normalizedGoal[pos - 1] == ' '
                val afterPos = pos + origSlot.length
                val afterOk = afterPos == macro.normalizedGoal.length || macro.normalizedGoal[afterPos] == ' '
                if (!beforeOk || !afterOk) { invalid = true; break }
                occurrences.add(SlotOccurrence(idx, origSlot, pos, afterPos))
            }
            if (invalid || occurrences.isEmpty()) continue
            occurrences.sortBy { it.startPos }
            // Disallow overlapping slots
            if (occurrences.size == 2 && occurrences[0].endPos >= occurrences[1].startPos) continue

            val segments = ArrayList<String>(occurrences.size + 1)
            var cursor = 0
            for (occ in occurrences) {
                segments.add(macro.normalizedGoal.substring(cursor, occ.startPos).trim())
                cursor = occ.endPos
            }
            segments.add(macro.normalizedGoal.substring(cursor).trim())

            val fixedCharSum = segments.sumOf { it.length }
            if (fixedCharSum < 3) continue
            // If 2 slots, the middle separator must be non-empty so slots split unambiguously.
            if (occurrences.size == 2 && segments[1].length < 2) continue

            val extractedSlots = ArrayList<String>(occurrences.size)
            val prefix = segments[0]
            var gPos = 0
            if (prefix.isNotEmpty()) {
                if (!normGoal.startsWith("$prefix ")) continue
                gPos = prefix.length + 1
            }

            var matchFailed = false
            for (sIdx in occurrences.indices) {
                val nextFixed = segments[sIdx + 1]
                val slotEnd = if (nextFixed.isEmpty()) {
                    if (sIdx == occurrences.lastIndex) normGoal.length else { matchFailed = true; break }
                } else {
                    if (sIdx == occurrences.lastIndex) {
                        if (!normGoal.endsWith(" $nextFixed")) { matchFailed = true; break }
                        normGoal.length - nextFixed.length - 1
                    } else {
                        val found = normGoal.indexOf(" $nextFixed ", gPos)
                        if (found < 0) { matchFailed = true; break }
                        found
                    }
                }
                if (slotEnd <= gPos) { matchFailed = true; break }
                val newVal = normGoal.substring(gPos, slotEnd).trim()
                if (newVal.length !in 2..64) { matchFailed = true; break }
                if (!SkydiveActionCache.isSafeToCache(newVal, "macro", "macro", sensitive = false)) {
                    matchFailed = true; break
                }
                extractedSlots.add(newVal)
                gPos = slotEnd + if (nextFixed.isEmpty()) 0 else nextFixed.length + 2
            }
            if (matchFailed || extractedSlots.size != occurrences.size) continue
            // Require at least one slot to actually differ from the original (otherwise exact match handles it)
            if (occurrences.indices.all { extractedSlots[it] == occurrences[it].origNorm }) continue

            val slotMap = occurrences.indices.associate { idx ->
                occurrences[idx].stepIndex to extractedSlots[idx]
            }
            val labelReplacementMap = occurrences.indices
                .filter { idx -> extractedSlots[idx] != occurrences[idx].origNorm }
                .associate { idx -> occurrences[idx].origNorm to extractedSlots[idx] }

            val patchedSteps = macro.steps.mapIndexed { idx, step ->
                val directSlot = slotMap[idx]
                when {
                    directSlot != null -> step.copy(text = directSlot)
                    step.action in setOf("tap", "long_press") && step.targetLabel.isNotBlank() -> {
                        val lblNorm = normalizeGoal(step.targetLabel)
                        val replacement = labelReplacementMap.entries.firstOrNull { (orig, _) ->
                            lblNorm == orig || (orig.length >= 3 && orig in lblNorm)
                        }?.value
                        if (replacement != null) {
                            step.copy(targetLabel = replacement, strictLabelMatch = true)
                        } else step
                    }
                    else -> step
                }
            }
            return macro.copy(steps = patchedSteps)
        }
        return null
    }
}

/** Pure-Kotlin JSON codec (avoids org.json so JVM unit tests work without Robolectric). */
object MacroCodec {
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

    fun encode(macros: List<SavedMacro>): String = buildString {
        append("{\"macros\":[")
        macros.forEachIndexed { idx, m ->
            if (idx > 0) append(',')
            append("{\"id\":\"").append(esc(m.id)).append('"')
            append(",\"goal\":\"").append(esc(m.goal)).append('"')
            append(",\"norm\":\"").append(esc(m.normalizedGoal)).append('"')
            append(",\"runs\":").append(m.runCount)
            append(",\"fails\":").append(m.failCount)
            append(",\"dur\":").append(m.lastDurationMs)
            append(",\"used\":").append(m.lastUsedMs)
            append(",\"enabled\":").append(m.enabled)
            append(",\"steps\":[")
            m.steps.forEachIndexed { sIdx, s ->
                if (sIdx > 0) append(',')
                append("{\"action\":\"").append(esc(s.action)).append('"')
                append(",\"x\":").append(s.x)
                append(",\"y\":").append(s.y)
                append(",\"x2\":").append(s.x2)
                append(",\"y2\":").append(s.y2)
                append(",\"text\":\"").append(esc(s.text)).append('"')
                append(",\"label\":\"").append(esc(s.targetLabel)).append('"')
                append(",\"res\":\"").append(esc(s.resId)).append('"')
                append(",\"pkg\":\"").append(esc(s.pkg)).append("\"}")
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

    private fun extractArrayBody(json: String, fieldName: String): String? {
        val keyIdx = json.indexOf("\"$fieldName\"")
        if (keyIdx < 0) return null
        val start = json.indexOf('[', keyIdx)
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

    fun decode(json: String?): List<SavedMacro> {
        if (json.isNullOrBlank()) return emptyList()
        val macrosBody = extractArrayBody(json, "macros") ?: return emptyList()
        val out = ArrayList<SavedMacro>()
        for (obj in extractObjects(macrosBody)) {
            val id = ActionParser.stringField(obj, "id") ?: continue
            val goal = ActionParser.stringField(obj, "goal") ?: continue
            val norm = ActionParser.stringField(obj, "norm") ?: MacroMatcher.normalizeGoal(goal)
            val stepsBody = extractArrayBody(obj, "steps") ?: ""
            val steps = extractObjects(stepsBody).mapNotNull { sObj ->
                val action = ActionParser.stringField(sObj, "action") ?: return@mapNotNull null
                MacroStep(
                    action = action,
                    x = ActionParser.intField(sObj, "x") ?: -1,
                    y = ActionParser.intField(sObj, "y") ?: -1,
                    x2 = ActionParser.intField(sObj, "x2") ?: -1,
                    y2 = ActionParser.intField(sObj, "y2") ?: -1,
                    text = ActionParser.stringField(sObj, "text").orEmpty(),
                    targetLabel = ActionParser.stringField(sObj, "label").orEmpty(),
                    resId = ActionParser.stringField(sObj, "res").orEmpty(),
                    pkg = ActionParser.stringField(sObj, "pkg").orEmpty()
                )
            }
            if (steps.isEmpty()) continue
            out.add(
                SavedMacro(
                    id = id,
                    goal = goal,
                    normalizedGoal = norm,
                    steps = steps,
                    runCount = (ActionParser.intField(obj, "runs") ?: 1).coerceAtLeast(1),
                    failCount = (ActionParser.intField(obj, "fails") ?: 0).coerceAtLeast(0),
                    lastDurationMs = ActionParser.doubleField(obj, "dur")?.toLong() ?: 0L,
                    lastUsedMs = ActionParser.doubleField(obj, "used")?.toLong() ?: 0L,
                    enabled = ActionParser.boolField(obj, "enabled") ?: true
                )
            )
        }
        return out
    }
}

/** Collects safe steps during an active agent run and decides whether the trace is safe to save. */
class MacroRecorder(private val goal: String) {
    private val steps = ArrayList<MacroStep>()
    private val stepScreenSigs = ArrayList<String>()
    private val stepPkgs = ArrayList<String>()
    private var tainted = false
    private val sensitivePackages = listOf("bkash", "nagad", "rocket", "bank", "wallet", "pay")
    private val recordableActions = setOf(
        "tap", "long_press", "type", "enter", "swipe",
        "scroll_down", "scroll_up", "scroll_left", "scroll_right", "back", "home"
    )

    /**
     * Records a step if safe and effective.
     * Skips NO_CHANGE / failed steps, and auto-cuts `wrong click -> Back` detours when Back
     * returns to a recent step's exact screen signature.
     * @return number of detour steps pruned (0 if none).
     */
    fun record(
        action: AgentAction,
        pkg: String,
        targetLabel: String,
        resId: String,
        gatedOrSensitive: Boolean,
        ok: Boolean,
        noChange: Boolean = false,
        beforeScreenSig: String = "",
        afterScreenSig: String = "",
        afterPkg: String = ""
    ): Int {
        if (gatedOrSensitive || action.sensitive || action.action in setOf("takeover", "ask")) {
            tainted = true
            return 0
        }
        val lowPkg = pkg.lowercase()
        val lowAfterPkg = afterPkg.lowercase()
        if (sensitivePackages.any { it in lowPkg } ||
            (lowAfterPkg.isNotBlank() && sensitivePackages.any { it in lowAfterPkg })
        ) {
            tainted = true
            return 0
        }
        if (tainted || !ok || noChange) return 0
        if (action.action !in recordableActions) return 0
        if (action.action == "type" && !TrainingPrivacy.isSafeLabel(action.text)) {
            tainted = true
            return 0
        }
        // Auto-cut wrong-path -> Back detours when Back brings us back to a recent exact screen.
        if (action.action == "back" && afterScreenSig.isNotBlank() && steps.isNotEmpty()) {
            val start = (steps.size - 5).coerceAtLeast(0)
            var matchIdx = -1
            for (i in steps.size - 1 downTo start) {
                val samePkg = afterPkg.isBlank() || stepPkgs[i].isBlank() || stepPkgs[i] == afterPkg
                if (samePkg && stepScreenSigs[i].isNotBlank() &&
                    stepScreenSigs[i].equals(afterScreenSig, ignoreCase = true)
                ) {
                    matchIdx = i
                    break
                }
            }
            if (matchIdx >= 0) {
                val pruned = steps.size - matchIdx
                while (steps.size > matchIdx) {
                    val last = steps.size - 1
                    steps.removeAt(last)
                    stepScreenSigs.removeAt(last)
                    stepPkgs.removeAt(last)
                }
                return pruned
            }
        }
        val safeLabel = if (TrainingPrivacy.isSafeLabel(targetLabel)) targetLabel.trim() else ""
        steps.add(
            MacroStep(
                action = action.action,
                x = action.x,
                y = action.y,
                x2 = action.x2,
                y2 = action.y2,
                text = action.text,
                targetLabel = safeLabel,
                resId = resId,
                pkg = pkg
            )
        )
        stepScreenSigs.add(beforeScreenSig)
        stepPkgs.add(pkg)
        return 0
    }

    fun stepCount(): Int = steps.size

    fun cleanStepsIfUntainted(): List<MacroStep> = if (tainted) emptyList() else steps.toList()

    fun buildIfSafe(durationMs: Long): SavedMacro? {
        if (tainted || steps.size < 2 || steps.size > 15) return null
        val norm = MacroMatcher.normalizeGoal(goal)
        if (norm.length < 4) return null
        return SavedMacro(
            id = "m_${norm.hashCode().toUInt().toString(16)}",
            goal = goal.trim(),
            normalizedGoal = norm,
            steps = steps.toList(),
            runCount = 1,
            failCount = 0,
            lastDurationMs = durationMs.coerceAtLeast(0L),
            lastUsedMs = System.currentTimeMillis(),
            enabled = true
        )
    }
}

class MacroStore(context: Context) {
    private val file = File(context.filesDir, "divepilot-macros.json")
    private val macros = LinkedHashMap<String, SavedMacro>()

    init { load() }

    @Synchronized fun all(): List<SavedMacro> =
        macros.values.sortedWith(
            compareByDescending<SavedMacro> { it.enabled }
                .thenByDescending { it.runCount }
                .thenByDescending { it.lastUsedMs }
        )

    @Synchronized fun findMatch(goal: String): SavedMacro? =
        MacroMatcher.findMatch(goal, macros.values.toList())

    /** Record success/failure against the original macro id even for parameterized copies. */
    @Synchronized fun hasMacro(id: String): Boolean = id in macros

    @Synchronized fun saveOrUpdate(macro: SavedMacro) {
        val existing = macros[macro.id]
        if (existing != null) {
            macros[macro.id] = existing.copy(
                goal = macro.goal,
                steps = macro.steps,
                runCount = existing.runCount + 1,
                failCount = 0,
                lastDurationMs = macro.lastDurationMs,
                lastUsedMs = System.currentTimeMillis(),
                enabled = existing.enabled
            )
        } else {
            if (macros.size >= 100) {
                val oldest = macros.entries.minByOrNull { it.value.lastUsedMs }
                if (oldest != null) macros.remove(oldest.key)
            }
            macros[macro.id] = macro
        }
        persist()
    }

    @Synchronized fun recordReplayOutcome(id: String, succeeded: Boolean, durationMs: Long) {
        val existing = macros[id] ?: return
        if (succeeded) {
            macros[id] = existing.copy(
                runCount = existing.runCount + 1,
                failCount = 0,
                lastDurationMs = durationMs.coerceAtLeast(0L),
                lastUsedMs = System.currentTimeMillis()
            )
        } else {
            val nextFails = existing.failCount + 1
            if (nextFails >= 3) macros.remove(id)
            else macros[id] = existing.copy(failCount = nextFails)
        }
        persist()
    }

    @Synchronized fun setEnabled(id: String, enabled: Boolean) {
        val existing = macros[id] ?: return
        macros[id] = existing.copy(enabled = enabled)
        persist()
    }

    @Synchronized fun remove(id: String): Boolean {
        val removed = macros.remove(id) != null
        if (removed) persist()
        return removed
    }

    @Synchronized fun clear() {
        macros.clear()
        persist()
    }

    private fun load() {
        try {
            if (!file.exists()) return
            MacroCodec.decode(file.readText()).forEach { macros[it.id] = it }
        } catch (_: Exception) {}
    }

    private fun persist() {
        try { file.writeText(MacroCodec.encode(macros.values.toList())) } catch (_: Exception) {}
    }

    companion object {
        @Volatile private var instance: MacroStore? = null
        fun get(context: Context): MacroStore =
            instance ?: synchronized(this) {
                instance ?: MacroStore(context.applicationContext).also { instance = it }
            }
    }
}
