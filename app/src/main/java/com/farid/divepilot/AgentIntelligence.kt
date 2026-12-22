package com.farid.divepilot

/**
 * Pure agent intelligence inspired by:
 * - Mobile-Agent-v3 / Mobile-Agent-E (hierarchical sub-goal planning + self-reflection)
 * - droidrun / mobile-harness (per-app skill & recovery cards)
 */

enum class ReflectionVerdict {
    APP_SWITCHED,
    PROGRESSED,
    SMALL_CHANGE,
    NO_CHANGE
}

data class ScreenReflection(
    val verdict: ReflectionVerdict,
    val note: String,
    val addedCount: Int,
    val removedCount: Int,
    val packageChanged: Boolean
)

object ActionReflector {
    private fun tokens(elements: List<ScreenElement>): Set<String> =
        elements.mapNotNull { el ->
            val key = el.label.ifBlank { el.resId }.trim().lowercase()
            if (key.length >= 2) key else null
        }.toSet()

    private fun roleCounts(elements: List<ScreenElement>): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (el in elements) {
            val raw = el.label.ifBlank { el.resId }.trim().lowercase()
            if (raw.length < 2) continue
            val key = "${el.kind}:$raw"
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts
    }

    private fun stateTokens(elements: List<ScreenElement>): Set<String> =
        elements.mapNotNull { el ->
            val s = el.state.trim().lowercase()
            if (s.isNotEmpty()) {
                val idKey = el.resId.ifBlank { el.label }.trim().lowercase().take(30)
                "$idKey=$s"
            } else null
        }.toSet()

    private fun layoutPositions(elements: List<ScreenElement>): Map<String, Pair<Int, Int>> {
        val map = HashMap<String, Pair<Int, Int>>()
        for (el in elements) {
            val k = el.label.trim().lowercase()
            if (k.length >= 3 && k !in map) {
                map[k] = (el.cx / 35) to (el.cy / 35)
            }
        }
        return map
    }

    /**
     * Compare screen state before & after an action with zero extra LLM calls.
     * Detects package switches, label deltas (including multi-row duplicate button toggles),
     * focus/checked/selected toggles, typed input updates, and scroll position shifts.
     */
    fun reflect(
        action: AgentAction,
        beforePkg: String,
        afterPkg: String,
        beforeElems: List<ScreenElement>,
        afterElems: List<ScreenElement>,
        executedOk: Boolean
    ): ScreenReflection {
        if (!executedOk) {
            return ScreenReflection(
                verdict = ReflectionVerdict.NO_CHANGE,
                note = "[Reflection] ${action.action} FAILED to dispatch — try a different element/coordinate or scroll.",
                addedCount = 0,
                removedCount = 0,
                packageChanged = false
            )
        }
        val pkgChanged = beforePkg.isNotBlank() && afterPkg.isNotBlank() && beforePkg != afterPkg
        val beforeSet = tokens(beforeElems)
        val afterSet = tokens(afterElems)
        val added = (afterSet - beforeSet).size
        val removed = (beforeSet - afterSet).size
        val total = maxOf(beforeSet.size, afterSet.size, 1)
        val changeRatio = (added + removed).toDouble() / total.toDouble()

        val stateChanged = stateTokens(beforeElems) != stateTokens(afterElems)
        val beforePos = layoutPositions(beforeElems)
        val afterPos = layoutPositions(afterElems)
        val shiftedCount = beforePos.count { (k, pos) ->
            val next = afterPos[k]
            next != null && (kotlin.math.abs(next.first - pos.first) + kotlin.math.abs(next.second - pos.second) >= 2)
        }
        var countAdded = 0
        var countRemoved = 0
        if (added + removed == 0) {
            val bCounts = roleCounts(beforeElems)
            val aCounts = roleCounts(afterElems)
            val allKeys = bCounts.keys + aCounts.keys
            for (k in allKeys) {
                val d = (aCounts[k] ?: 0) - (bCounts[k] ?: 0)
                if (d > 0) countAdded += d
                else if (d < 0) countRemoved += -d
            }
        }

        if (pkgChanged) {
            val shortPkg = afterPkg.substringAfterLast('.')
            return ScreenReflection(
                verdict = ReflectionVerdict.APP_SWITCHED,
                note = "[Reflection] APP_SWITCHED -> $shortPkg (+$added/-$removed labels). Re-orient on the new screen.",
                addedCount = added,
                removedCount = removed,
                packageChanged = true
            )
        }
        if (added + removed == 0 && countAdded + countRemoved == 0 && !stateChanged && shiftedCount < 2) {
            return ScreenReflection(
                verdict = ReflectionVerdict.NO_CHANGE,
                note = "[Reflection] NO_CHANGE after ${action.action} (${action.targetId.ifBlank { "${action.x},${action.y}" }}). Do NOT repeat the exact same tap; try another control, scroll, or back.",
                addedCount = 0,
                removedCount = 0,
                packageChanged = false
            )
        }
        if (added + removed == 0 && (countAdded + countRemoved > 0 || stateChanged || shiftedCount >= 2)) {
            val detail = when {
                shiftedCount >= 2 -> "scrolled/shifted ($shiftedCount items)"
                countAdded + countRemoved > 0 -> "in-place list/button count updated (+$countAdded/-$countRemoved)"
                else -> "state/focus/toggle updated"
            }
            return ScreenReflection(
                verdict = ReflectionVerdict.SMALL_CHANGE,
                note = "[Reflection] SMALL_CHANGE ($detail). Continue toward the next sub-goal.",
                addedCount = countAdded,
                removedCount = countRemoved,
                packageChanged = false
            )
        }
        return if (changeRatio >= 0.35 || added >= 5 || removed >= 5) {
            ScreenReflection(
                verdict = ReflectionVerdict.PROGRESSED,
                note = "[Reflection] PROGRESSED (+$added/-$removed labels). Continue toward the next sub-goal.",
                addedCount = added,
                removedCount = removed,
                packageChanged = false
            )
        } else {
            ScreenReflection(
                verdict = ReflectionVerdict.SMALL_CHANGE,
                note = "[Reflection] SMALL_CHANGE (+$added/-$removed labels, possibly popup/keyboard/toggle/typed text).",
                addedCount = added,
                removedCount = removed,
                packageChanged = false
            )
        }
    }
}

/** Lightweight hierarchical sub-goal decomposition for multi-step commands. */
data class TaskPlan(
    val subgoals: List<String>,
    val currentIndex: Int = 0
) {
    val activeSubgoal: String? get() = subgoals.getOrNull(currentIndex)
    val isMultiStep: Boolean get() = subgoals.size > 1

    fun promptBlock(): String {
        if (!isMultiStep) return ""
        return buildString {
            append("Sub-goal plan:\n")
            subgoals.forEachIndexed { idx, s ->
                val mark = when {
                    idx < currentIndex -> "[done]"
                    idx == currentIndex -> "[active]"
                    else -> "[todo]"
                }
                append("  ").append(idx + 1).append(". ").append(mark).append(' ').append(s).append('\n')
            }
        }
    }

    fun advance(): TaskPlan =
        if (currentIndex + 1 < subgoals.size) copy(currentIndex = currentIndex + 1) else this
}

object HierarchicalPlanner {
    private val splitRegex = Regex(
        "(?i)\\s*(?:,|;|→|->|\\band\\s+then\\b|\\bthen\\b|\\bafter\\s+that\\b|তারপর|এরপর|এবং\\s*তারপর|খুলে|ওপেন\\s*করে|open\\s*করে|সার্চ\\s*করে|search\\s*করে|ক্লিক\\s*করে|click\\s*করে|ট্যাপ\\s*করে|tap\\s*করে)\\s*"
    )

    fun decompose(goal: String): TaskPlan {
        val cleaned = goal.trim()
        if (cleaned.isBlank()) return TaskPlan(emptyList())
        val rawParts = cleaned.split(splitRegex)
            .map { it.trim(' ', '-', '—', '.', '।') }
            .filter { it.length >= 2 }
        val parts = if (rawParts.size >= 2) rawParts.take(5) else listOf(cleaned)
        return TaskPlan(subgoals = parts, currentIndex = 0)
    }
}

/** Per-app skill & recovery playbooks inspired by droidrun/mobile-harness. */
data class AppSkill(
    val pkgPrefix: String,
    val name: String,
    val playbook: List<String>,
    val recoveryTips: List<String>
)

object AppSkillRegistry {
    private val skills: List<AppSkill> = listOf(
        AppSkill(
            pkgPrefix = "com.google.android.youtube",
            name = "YouTube",
            playbook = listOf(
                "Use top-right search icon (#menu_item_view) -> type into #search_edit_text -> enter.",
                "Avoid ad cards labeled 'Sponsored' when asked to play the first result."
            ),
            recoveryTips = listOf(
                "If playback controls are hidden, tap the video center once.",
                "Dismiss 'Try Premium' / 'Not now' / 'Skip' overlays before continuing."
            )
        ),
        AppSkill(
            pkgPrefix = "com.whatsapp",
            name = "WhatsApp",
            playbook = listOf(
                "Use search (#menuitem_search) to find chats instead of scrolling long lists.",
                "To reply: open the chat, read the thread, tap the message input, type the reply matching the language and tone, then tap Send."
            ),
            recoveryTips = listOf(
                "If keyboard covers the chat button, press enter or back once to hide keyboard."
            )
        ),
        AppSkill(
            pkgPrefix = "com.facebook.katana",
            name = "Facebook",
            playbook = listOf(
                "Prefer top search icon; feed layouts shift dynamically.",
                "When asked to add girls/boys/friends (e.g. 'মেয়ে'/'ছেলে'), NEVER search generic words like 'girl' or 'boy'. Search realistic Bangladeshi names instead (girls: Nusrat, Sadia, Farhana, Tasnim, Jannat, Mim, Tania, Riya; boys: Tanvir, Rakib, Fahim, Nafis, Sajid, Imran).",
                "After searching, tap the 'People' tab to show only profiles, then tap 'Add Friend' directly from the list (do NOT open each profile unless extra verification is needed). If fewer than target remain, scroll or search the next name."
            ),
            recoveryTips = listOf(
                "If feed stops responding, scroll down slightly or use Back to exit Reels/overlays."
            )
        ),
        AppSkill(
            pkgPrefix = "com.instagram.android",
            name = "Instagram",
            playbook = listOf(
                "Tap bottom Search tab -> search bar -> enter.",
                "When searching people/accounts, tap the 'Accounts' tab first, then tap 'Follow' directly from results when clearly matched."
            ),
            recoveryTips = listOf(
                "Use Back to exit Reels/Stories overlays or popups."
            )
        ),
        AppSkill(
            pkgPrefix = "com.android.chrome",
            name = "Chrome",
            playbook = listOf(
                "Tap #url_bar to enter a URL or query, then press enter.",
                "On web pages, tap the specific link/button element ID (e#) or exact centre directly; avoid broad page containers.",
                "Wait briefly after enter or link tap for pages to finish rendering."
            ),
            recoveryTips = listOf(
                "If a cookie banner or consent popup blocks content, scroll or dismiss 'Close'/'Reject'.",
                "If a web tap did not navigate, scroll slightly so the link sits cleanly away from headers/bars and tap again."
            )
        ),
        AppSkill(
            pkgPrefix = "com.google.android.apps.maps",
            name = "Google Maps",
            playbook = listOf(
                "Tap search omnibox (#search_omnibox_text_box), enter query, press enter."
            ),
            recoveryTips = listOf(
                "If map pins are unlabeled, request need_screenshot or use bottom-sheet Directions."
            )
        ),
        AppSkill(
            pkgPrefix = "com.android.settings",
            name = "Settings",
            playbook = listOf(
                "Use #search_action_bar to jump straight to buried toggles."
            ),
            recoveryTips = listOf(
                "Scroll down gently inside Settings; OEM layouts vary by brand."
            )
        ),
        AppSkill(
            pkgPrefix = "com.bKash.customerapp",
            name = "bKash",
            playbook = listOf(
                "SAFETY: Never enter PIN/OTP or confirm money transfers. Use action=takeover immediately on PIN/OTP/payment confirmation screens."
            ),
            recoveryTips = listOf(
                "Use takeover whenever login/PIN/verification appears."
            )
        ),
        AppSkill(
            pkgPrefix = "com.konasl.nagad",
            name = "Nagad",
            playbook = listOf(
                "SAFETY: Never enter PIN/OTP or confirm money transfers. Use action=takeover immediately on PIN/OTP/payment confirmation screens."
            ),
            recoveryTips = listOf(
                "Use takeover whenever login/PIN/verification appears."
            )
        ),
        AppSkill(
            pkgPrefix = "com.android.vending",
            name = "Play Store",
            playbook = listOf(
                "Use top search bar to find apps and tap Install step by step autonomously."
            ),
            recoveryTips = listOf(
                "If stuck on a promo modal, tap 'No thanks' or Back."
            )
        )
    )

    private val universalCore = listOf(
        "After searching in any app, tap the relevant filter tab first (People/Users/Accounts for people, Videos/Reels for video, Shop/Products for items, Places for maps) before scrolling mixed results.",
        "On lists with clear name/context and action buttons (Add Friend/Follow/Like/Subscribe), tap buttons directly without opening each profile unless extra profile verification is required.",
        "Dismiss promo/cookie/rating popups (Not now/Skip/Close) immediately when blocking content."
    )

    fun find(pkg: String): AppSkill? =
        if (pkg.isBlank()) null else skills.firstOrNull { pkg.startsWith(it.pkgPrefix) }

    fun promptFor(pkg: String, isStuck: Boolean, goal: String = ""): String {
        val skill = find(pkg)
        val lowGoal = goal.lowercase()
        val showSearchCore = lowGoal.isBlank() || listOf(
            "search", "find", "friend", "request", "follow", "add", "video", "buy", "order",
            "সার্চ", "খুঁজ", "ফ্রেন্ড", "রিকোয়েস্ট", "ফলো", "ভিডিও", "কিনুন", "আইডি", "মেয়ে", "ছেলে"
        ).any { it in lowGoal }
        return buildString {
            if (showSearchCore || isStuck) {
                append("Core workflow:\n")
                universalCore.take(if (isStuck) 3 else 2).forEach { append("- ").append(it).append('\n') }
            }
            if (skill != null) {
                append("App skill card (${skill.name}):\n")
                skill.playbook.forEach { append("- ").append(it).append('\n') }
                if (isStuck && skill.recoveryTips.isNotEmpty()) {
                    append("RECOVERY (previous step stalled):\n")
                    skill.recoveryTips.forEach { append("- ").append(it).append('\n') }
                }
            }
        }
    }
}

enum class LoopVerdict {
    OK,
    WARN_SWITCH_STRATEGY,
    STOP_STUCK
}

/**
 * Tracks failed (screenSig, action) pairs for the current task so the agent
 * never wastes turns repeatedly tapping a dead button or blocked region on the same screen.
 */
class FailedActionBlacklist(private val maxPerScreen: Int = 12) {
    private val map = LinkedHashMap<String, LinkedHashSet<String>>()
    private val readable = LinkedHashMap<String, LinkedHashMap<String, String>>()

    private fun actionKey(action: AgentAction): String = when {
        action.action in setOf("tap", "long_press") -> {
            val bx = if (action.x in 0..1000) action.x / 40 else -1
            val by = if (action.y in 0..1000) action.y / 40 else -1
            "${action.action}:@${bx},${by}"
        }
        action.action == "type" -> "type:${action.text.trim().lowercase().take(24)}"
        else -> action.action
    }

    private fun targetKey(action: AgentAction): String =
        if (action.targetId.isNotBlank() && action.action in setOf("tap", "long_press")) {
            "${action.action}:id=${action.targetId.trim().lowercase()}"
        } else actionKey(action)

    fun recordFailure(screenSig: String, action: AgentAction, label: String = "") {
        val sig = screenSig.ifBlank { "_global_" }
        val keys = map.getOrPut(sig) { LinkedHashSet() }
        val labels = readable.getOrPut(sig) { LinkedHashMap() }
        val k1 = actionKey(action)
        val k2 = targetKey(action)
        keys.add(k1)
        keys.add(k2)
        val desc = buildString {
            append(action.action)
            if (action.targetId.isNotBlank()) append(" ").append(action.targetId)
            if (action.x in 0..1000 && action.y in 0..1000) append(" (").append(action.x).append(',').append(action.y).append(')')
            if (label.isNotBlank()) append(" \"").append(label.take(24)).append('"')
        }
        labels[k1] = desc
        while (labels.size > maxPerScreen) {
            val oldest = labels.entries.first().key
            labels.remove(oldest)
        }
        while (keys.size > maxPerScreen * 2) {
            val oldest = keys.first()
            keys.remove(oldest)
        }
    }

    fun isBlacklisted(screenSig: String, action: AgentAction): Boolean {
        val sig = screenSig.ifBlank { "_global_" }
        val keys = map[sig] ?: return false
        return actionKey(action) in keys || targetKey(action) in keys
    }

    fun promptBlock(screenSig: String): String {
        val sig = screenSig.ifBlank { "_global_" }
        val labels = readable[sig]?.values ?: return ""
        if (labels.isEmpty()) return ""
        return "FAILED on this screen — DO NOT REPEAT:\n" +
            labels.joinToString("\n") { "- $it" } + "\n"
    }

    fun clear() {
        map.clear()
        readable.clear()
    }
}

/**
 * Distinguishes real stuck loops (same action repeated with NO screen change,
 * OR A->B->A->B oscillation including tap<->scroll bouncing) from legitimate
 * repetitive tasks (e.g. checking off list items where the screen genuinely progresses).
 */
class ActionLoopGuard(
    private val warnAfterStuck: Int = 2,
    private val stopAfterStuck: Int = 4,
    private val blindSameScreenCap: Int = 10
) {
    private var lastSignature = ""
    private var lastScreenSig = ""
    private var stuckCount = 0
    private var blindSameScreenStreak = 0
    private var noProgressOnScreenStreak = 0
    private val recentTrace = ArrayDeque<String>()

    val isStuck: Boolean get() = stuckCount >= warnAfterStuck || oscillationDetected
    var oscillationDetected: Boolean = false
        private set

    fun evaluate(
        action: AgentAction,
        screenSig: String,
        lastStepNoChange: Boolean
    ): LoopVerdict {
        val bx = if (action.x in 0..1000) action.x / 35 else action.x
        val by = if (action.y in 0..1000) action.y / 35 else action.y
        val sig = "${action.action}:${action.targetId.ifBlank { "$bx,$by" }}:${action.text.take(20)}"
        val traceKey = "${screenSig.take(40)}|$sig"
        val sameAction = sig == lastSignature
        val sameScreen = screenSig.isNotBlank() && screenSig == lastScreenSig

        // Track A->B->A->B oscillation (catches tap<->scroll<->tap<->scroll loops!).
        recentTrace.addLast(traceKey)
        while (recentTrace.size > 8) recentTrace.removeFirst()
        oscillationDetected = recentTrace.size >= 4 && run {
            val n = recentTrace.size
            val d = recentTrace[n - 1]
            val c = recentTrace[n - 2]
            val b = recentTrace[n - 3]
            val a = recentTrace[n - 4]
            a == c && b == d && a != b
        }

        // Scroll/wait NEVER silently wipe stuckCount anymore when the screen isn't progressing.
        if (action.action == "wait") {
            if (lastStepNoChange) noProgressOnScreenStreak++
            lastSignature = sig
            lastScreenSig = screenSig
            return if (oscillationDetected || noProgressOnScreenStreak >= stopAfterStuck + 1) {
                LoopVerdict.STOP_STUCK
            } else LoopVerdict.OK
        }

        if (sameScreen && lastStepNoChange) {
            noProgressOnScreenStreak++
        } else if (!lastStepNoChange) {
            noProgressOnScreenStreak = 0
        }

        if (action.action in setOf("scroll_down", "scroll_up", "scroll_left", "scroll_right")) {
            if (sameScreen && lastStepNoChange) stuckCount++
            lastSignature = sig
            lastScreenSig = screenSig
            return when {
                oscillationDetected -> LoopVerdict.STOP_STUCK
                stuckCount >= stopAfterStuck -> LoopVerdict.STOP_STUCK
                stuckCount == warnAfterStuck -> LoopVerdict.WARN_SWITCH_STRATEGY
                else -> LoopVerdict.OK
            }
        }

        if (sameAction && lastStepNoChange) {
            stuckCount++
        } else if (!lastStepNoChange) {
            stuckCount = 0
        }

        if (sameAction && sameScreen) {
            blindSameScreenStreak++
        } else {
            blindSameScreenStreak = 0
        }

        lastSignature = sig
        lastScreenSig = screenSig

        return when {
            oscillationDetected -> LoopVerdict.STOP_STUCK
            stuckCount >= stopAfterStuck -> LoopVerdict.STOP_STUCK
            noProgressOnScreenStreak >= stopAfterStuck + 1 -> LoopVerdict.STOP_STUCK
            blindSameScreenStreak >= blindSameScreenCap -> LoopVerdict.STOP_STUCK
            stuckCount == warnAfterStuck -> LoopVerdict.WARN_SWITCH_STRATEGY
            else -> LoopVerdict.OK
        }
    }

    fun onStepResult(noChange: Boolean) {
        if (!noChange) {
            stuckCount = 0
            blindSameScreenStreak = 0
            noProgressOnScreenStreak = 0
        }
    }

    fun reset() {
        lastSignature = ""
        lastScreenSig = ""
        stuckCount = 0
        blindSameScreenStreak = 0
        noProgressOnScreenStreak = 0
        oscillationDetected = false
        recentTrace.clear()
    }
}

data class VerifierResult(
    val verified: Boolean,
    val reason: String = "",
    val nextHint: String = ""
)

object PlannerResponseParser {
    fun parseSubgoals(raw: String): List<String> {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        val body = if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
        val arrStart = body.indexOf('[')
        val arrEnd = body.lastIndexOf(']')
        if (arrStart < 0 || arrEnd <= arrStart) return emptyList()
        val arrText = body.substring(arrStart + 1, arrEnd)
        val out = ArrayList<String>()
        val re = Regex(""""((?:\\.|[^"\\])*)"""")
        for (m in re.findAll(arrText)) {
            val item = m.groupValues[1]
                .replace("\\\"", "\"")
                .replace("\\n", " ")
                .trim()
            if (item.length in 2..100) out.add(item)
            if (out.size >= 7) break
        }
        return out
    }

    fun parseVerifier(raw: String): VerifierResult? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = raw.substring(start, end + 1)
        val verified = ActionParser.boolField(json, "verified") ?: return null
        val reason = ActionParser.stringField(json, "reason").orEmpty().trim()
        val hint = ActionParser.stringField(json, "next_hint")
            ?: ActionParser.stringField(json, "hint")
            ?: ""
        return VerifierResult(verified, reason, hint.trim())
    }
}

data class RegroundResult(
    val action: AgentAction,
    val moved: Boolean,
    val matchedLabel: String = ""
)

/**
 * Re-grounds tap/long_press/type coordinates against the live accessibility tree
 * right before SafetyGate, pointer animation, and click execution so elements
 * that shifted during a slow cloud LLM call (e.g. keyboard closed or toast appeared)
 * are still hit dead-center.
 */
object LiveRegrounder {
    private const val SNAPSHOT_MATCH_RADIUS_SQ = 60 * 60
    private const val MOVE_THRESHOLD_SQ = 12 * 12

    fun reground(
        action: AgentAction,
        snapshotElems: List<ScreenElement>,
        liveElems: List<ScreenElement>
    ): RegroundResult {
        if (action.action !in setOf("tap", "long_press", "type")) {
            return RegroundResult(action, moved = false)
        }
        if (action.x !in 0..1000 || action.y !in 0..1000 || snapshotElems.isEmpty() || liveElems.isEmpty()) {
            return RegroundResult(action, moved = false)
        }
        val orig = findSnapshotElement(action, snapshotElems)
            ?: return RegroundResult(action, moved = false)

        val live = findUniqueLiveMatch(orig, liveElems)
            ?: return RegroundResult(action, moved = false)

        val dx = live.cx - action.x
        val dy = live.cy - action.y
        val moved = (dx * dx + dy * dy) > MOVE_THRESHOLD_SQ
        val updated = action.copy(x = live.cx, y = live.cy, targetId = live.id)
        return RegroundResult(
            action = updated,
            moved = moved,
            matchedLabel = live.label.ifBlank { live.resId }
        )
    }

    private fun findSnapshotElement(
        action: AgentAction,
        snapshotElems: List<ScreenElement>
    ): ScreenElement? {
        if (action.targetId.isNotBlank()) {
            val tid = action.targetId.trim()
            val byId = snapshotElems.firstOrNull {
                it.id.equals(tid, ignoreCase = true) ||
                    (tid.all(Char::isDigit) && it.id.equals("e$tid", ignoreCase = true))
            }
            if (byId != null) return byId
        }
        return snapshotElems.minByOrNull { el ->
            val dx = el.cx - action.x
            val dy = el.cy - action.y
            dx * dx + dy * dy
        }?.takeIf { el ->
            val dx = el.cx - action.x
            val dy = el.cy - action.y
            dx * dx + dy * dy <= SNAPSHOT_MATCH_RADIUS_SQ
        }
    }

    private fun findUniqueLiveMatch(
        orig: ScreenElement,
        liveElems: List<ScreenElement>
    ): ScreenElement? {
        val origRes = orig.resId.trim()
        val origLabel = orig.label.trim()

        // (a) Exact non-blank resId + matching label (strongest identity).
        if (origRes.isNotEmpty() && origLabel.isNotEmpty()) {
            val matches = liveElems.filter {
                it.resId.trim().equals(origRes, ignoreCase = true) &&
                    it.label.trim().equals(origLabel, ignoreCase = true)
            }
            pickUnique(matches, orig.kind)?.let { return it }
        }

        // (b) Unique non-blank resId (handles dynamic labels like counters/toggles).
        if (origRes.isNotEmpty()) {
            val matches = liveElems.filter {
                it.resId.trim().equals(origRes, ignoreCase = true)
            }
            pickUnique(matches, orig.kind)?.let { return it }
        }

        // (c) Unique non-blank label (length >= 2, avoids ambiguous duplicate buttons).
        if (origLabel.length >= 2) {
            val matches = liveElems.filter {
                it.label.trim().equals(origLabel, ignoreCase = true)
            }
            pickUnique(matches, orig.kind)?.let { return it }
        }

        return null
    }

    private fun pickUnique(matches: List<ScreenElement>, preferredKind: String): ScreenElement? {
        if (matches.size == 1) return matches[0]
        if (matches.size > 1) {
            val byKind = matches.filter { it.kind == preferredKind }
            if (byKind.size == 1) return byKind[0]
        }
        return null
    }
}

/**
 * Fast Tree-first hybrid perception policy:
 * - Always uses compact Accessibility Tree ONLY when the screen has a rich labeled tree
 *   (fast sub-2s steps, 0 image tokens, routes to 28.8K RPD Gemma 4 26B/31B).
 * - Captures Screenshot + Set-of-Marks only when tree is sparse/unlabeled, explicitly requested,
 *   stuck / repeated NO_CHANGE, or verifying final done.
 */
object TreePolicy {
    private val contentAppPrefixes = listOf(
        "com.android.chrome", "com.chrome.", "com.sec.android.app.sbrowser",
        "org.mozilla.", "com.brave.browser", "com.microsoft.emmx", "com.opera.",
        "com.google.android.youtube", "com.whatsapp", "com.facebook.",
        "com.instagram.", "org.telegram.", "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill", "com.twitter.", "com.google.android.apps.maps",
        "com.spotify.", "com.netflix.", "com.google.android.apps.photos",
        "com.daraz.", "com.bKash.", "com.konasl.nagad"
    )

    fun isContentDependentPackage(pkg: String): Boolean {
        val low = pkg.trim().lowercase()
        return low.isNotEmpty() && contentAppPrefixes.any { low.startsWith(it.lowercase()) }
    }

    fun isRichTree(elements: List<ScreenElement>): Boolean {
        if (elements.size < 2) return false
        val labeledOrId = elements.count { it.label.isNotBlank() || it.resId.isNotBlank() }
        if (labeledOrId >= 3) return true
        val interactiveLabeled = elements.count {
            (it.kind == "button" || it.kind == "input") && it.label.isNotBlank()
        }
        return interactiveLabeled >= 2
    }

    fun shouldCaptureScreenshot(
        richTree: Boolean,
        explicitRequested: Boolean,
        consecutiveNoChange: Int,
        isStuck: Boolean,
        firstStep: Boolean = false,
        contentApp: Boolean = false,
        verifyingDone: Boolean = false
    ): Boolean {
        if (!richTree) return true
        if (explicitRequested || verifyingDone) return true
        return consecutiveNoChange >= 2 || isStuck
    }
}

/**
 * Decides tap execution order per app/container:
 * Browsers (Chrome, Samsung Internet, Brave, Firefox, Edge, WebViews) frequently report
 * ACTION_CLICK=true on outer DOM wrappers without triggering JS/link navigation, so real touch
 * gestures must run first; native UI nodes still run ACTION_CLICK first and fall back to touch.
 */
object TapStrategy {
    private val browserPrefixes = listOf(
        "com.android.chrome",
        "com.chrome.",
        "com.sec.android.app.sbrowser",
        "org.mozilla.",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.opera.",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "com.vivaldi.browser",
        "com.UCMobile"
    )

    fun isBrowserPackage(pkg: String): Boolean {
        val low = pkg.trim().lowercase()
        return low.isNotEmpty() && browserPrefixes.any { low.startsWith(it) }
    }

    fun preferTouchGesture(pkg: String, insideWebView: Boolean): Boolean =
        insideWebView || isBrowserPackage(pkg)
}

enum class CounterActionKind {
    FOLLOW,
    ADD_FRIEND,
    LIKE,
    SEND_MESSAGE,
    COMMENT,
    SUBSCRIBE,
    DELETE,
    GENERIC
}

data class CounterSpec(
    val targetCount: Int,
    val kind: CounterActionKind,
    val unitLabel: String
)

/**
 * Extracts explicit repeat counts from Bengali/English commands
 * (e.g. "৫ জনকে ফলো করো", "like 5 posts", "৩টি মেসেজ পাঠাও") while ignoring
 * times (7:30), phone numbers (017...), money (500 tk), and timers (5 min).
 */
object TaskGoalCounterParser {
    private val wordNumbers = mapOf(
        "দুই" to 2, "দুইটা" to 2, "দুটি" to 2, "দুজন" to 2, "দুইজন" to 2, "দুজনকে" to 2, "দুইজনকে" to 2, "two" to 2,
        "তিন" to 3, "তিনটা" to 3, "তিনটি" to 3, "তিনজন" to 3, "তিনজনকে" to 3, "three" to 3,
        "চার" to 4, "চারটা" to 4, "চারটি" to 4, "চারজন" to 4, "চারজনকে" to 4, "four" to 4,
        "পাঁচ" to 5, "পাঁচটা" to 5, "পাঁচটি" to 5, "পাঁচজন" to 5, "পাঁচজনকে" to 5, "five" to 5,
        "ছয়" to 6, "ছয়" to 6, "ছয়টা" to 6, "ছয়টি" to 6, "ছয়জন" to 6, "ছয়জন" to 6, "ছয়জনকে" to 6, "ছয়জনকে" to 6, "six" to 6,
        "সাত" to 7, "সাতটা" to 7, "সাতটি" to 7, "সাতজন" to 7, "সাতজনকে" to 7, "seven" to 7,
        "আট" to 8, "আটটা" to 8, "আটটি" to 8, "আটজন" to 8, "আটজনকে" to 8, "eight" to 8,
        "নয়" to 9, "নয়" to 9, "নয়টা" to 9, "নয়টি" to 9, "নয়জন" to 9, "নয়জন" to 9, "নয়জনকে" to 9, "নয়জনকে" to 9, "nine" to 9,
        "দশ" to 10, "দশটা" to 10, "দশটি" to 10, "দশজন" to 10, "দশজনকে" to 10, "ten" to 10,
        "বারো" to 12, "twelve" to 12,
        "পনেরো" to 15, "পনের" to 15, "fifteen" to 15,
        "বিশ" to 20, "twenty" to 20
    )

    private val excludedAfterNumberRe = Regex(
        """^(?:টায়|টায়|টার|টা\s*বাজে|:\d+|মিনিট|মিন|সেকেন্ড|ঘণ্টা|ঘন্টা|দিন|টাকা|হাজার|লক্ষ|কোটি|am|pm|min|mins|minute|minutes|sec|secs|second|seconds|hr|hrs|hour|hours|day|days|tk|taka|bdt|usd|%\b)""",
        RegexOption.IGNORE_CASE
    )

    private val unitPattern =
        """(?:জনকে|জনের|জন|টা|টি|খানা|বার|people|persons?|users?|friends?|profiles?|accounts?|posts?|videos?|reels?|items?|messages?|msgs?|comments?|likes?|follows?|pages?|chats?)"""

    private val numThenUnitRe = Regex(
        """(?<![:\d])(\d{1,3})\s*-?\s*($unitPattern)(?![a-z0-9\u0980-\u09FF])""",
        RegexOption.IGNORE_CASE
    )

    private val verbThenNumRe = Regex(
        """(?<![a-z0-9])(follow|like|love|react|add|send|reply|comment|subscribe|delete|remove|ফলো|লাইক|অ্যাড|পাঠাও|পাঠা|কমেন্ট|সাবস্ক্রাইব|মুছ|ডিলিট)\s+(?:to\s+|at\s+|first\s+)?(\d{1,3})(?![:\d])""",
        RegexOption.IGNORE_CASE
    )

    private fun normalizeDigits(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            append(
                when (ch) {
                    in '০'..'৯' -> ('0'.code + (ch.code - '০'.code)).toChar()
                    else -> ch
                }
            )
        }
    }

    private fun detectKind(lowGoal: String): Pair<CounterActionKind, String> = when {
        "add friend" in lowGoal || "friend request" in lowGoal || "ফ্রেন্ড" in lowGoal || "রিকোয়েস্ট" in lowGoal || "রিকুয়েস্ট" in lowGoal ->
            CounterActionKind.ADD_FRIEND to "ফ্রেন্ড রিকোয়েস্ট"
        "follow" in lowGoal || "ফলো" in lowGoal ->
            CounterActionKind.FOLLOW to "ফলো"
        "like" in lowGoal || "react" in lowGoal || "লাইক" in lowGoal || "রিঅ্যাক্ট" in lowGoal ->
            CounterActionKind.LIKE to "লাইক"
        "comment" in lowGoal || "কমেন্ট" in lowGoal ->
            CounterActionKind.COMMENT to "কমেন্ট"
        "subscribe" in lowGoal || "সাবস্ক্রাইব" in lowGoal ->
            CounterActionKind.SUBSCRIBE to "সাবস্ক্রাইব"
        "delete" in lowGoal || "remove" in lowGoal || "মুছ" in lowGoal || "ডিলিট" in lowGoal ->
            CounterActionKind.DELETE to "ডিলিট"
        "send" in lowGoal || "message" in lowGoal || "reply" in lowGoal || "মেসেজ" in lowGoal || "রিপ্লাই" in lowGoal || "পাঠা" in lowGoal ->
            CounterActionKind.SEND_MESSAGE to "মেসেজ"
        else ->
            CounterActionKind.GENERIC to "আইটেম"
    }

    fun parse(goal: String): CounterSpec? {
        val norm = normalizeDigits(goal).trim()
        if (norm.isBlank()) return null
        val low = norm.lowercase()
        // Skip time/alarm/timer/dial commands immediately
        if (Regex("""\b(alarm|timer|dial|call)\b|এলার্ম|অ্যালার্ম|টাইমার|কল\s*কর""").containsMatchIn(low)) {
            return null
        }
        val (kind, unitLabel) = detectKind(low)

        for (m in numThenUnitRe.findAll(low)) {
            val n = m.groupValues[1].toIntOrNull() ?: continue
            val tail = low.substring(m.range.first + m.groupValues[1].length).trimStart()
            if (excludedAfterNumberRe.containsMatchIn(tail)) continue
            if (n in 2..100) return CounterSpec(n, kind, unitLabel)
        }

        for (m in verbThenNumRe.findAll(low)) {
            val n = m.groupValues[2].toIntOrNull() ?: continue
            val tail = low.substring(m.range.last + 1).trimStart()
            if (excludedAfterNumberRe.containsMatchIn(tail)) continue
            if (n in 2..100) return CounterSpec(n, kind, unitLabel)
        }

        val tokens = low.split(Regex("""[\s,।.!?]+""")).filter { it.isNotBlank() }
        for (i in tokens.indices) {
            val n = wordNumbers[tokens[i]] ?: continue
            val nextTok = tokens.getOrNull(i + 1).orEmpty()
            val prevTok = tokens.getOrNull(i - 1).orEmpty()
            if (excludedAfterNumberRe.containsMatchIn(nextTok)) continue
            val hasUnitOrVerb = nextTok.matches(Regex(unitPattern)) ||
                kind != CounterActionKind.GENERIC ||
                prevTok in setOf("follow", "like", "add", "send", "delete", "ফলো", "লাইক")
            if (hasUnitOrVerb && n in 2..100) {
                return CounterSpec(n, kind, unitLabel)
            }
        }
        return null
    }
}

/** Tracks counted goal progress across steps, resume checkpoints, and premature-done guards. */
class TaskProgressCounter(val spec: CounterSpec?) {
    var completed: Int = 0
        private set
    var prematureDoneRejects: Int = 0
        private set
    private val countedKeys = LinkedHashSet<String>()

    val isTracking: Boolean get() = spec != null
    val targetCount: Int get() = spec?.targetCount ?: 0
    val remaining: Int get() = (targetCount - completed).coerceAtLeast(0)
    val isComplete: Boolean get() = spec != null && completed >= spec.targetCount

    fun restoreFromHistory(history: List<String>) {
        if (spec == null) return
        val re = Regex("""\[Counter:\s*(\d+)\s*/\s*(\d+)]""")
        for (line in history) {
            val m = re.find(line) ?: continue
            val prevDone = m.groupValues[1].toIntOrNull() ?: continue
            val prevTarget = m.groupValues[2].toIntOrNull() ?: continue
            if (prevTarget == spec.targetCount && prevDone in completed..spec.targetCount) {
                completed = prevDone
            }
        }
    }

    fun matchesTargetAction(
        action: AgentAction,
        targetLabel: String,
        targetContext: String = ""
    ): Boolean {
        val s = spec ?: return false
        if (action.action !in setOf("tap", "enter")) return false
        if (action.action == "enter") {
            return s.kind == CounterActionKind.SEND_MESSAGE || s.kind == CounterActionKind.COMMENT
        }
        val label = targetLabel.trim().lowercase()
        val reason = action.reason.trim().lowercase()
        // Use label directly when present; only fall back to reason for unlabeled icon buttons
        // so tapping "Alice" with reason "open profile to follow" doesn't pre-count before tapping Follow.
        val signal = if (label.isNotBlank()) label else reason

        val navIgnore = setOf(
            "search", "সার্চ", "people", "users", "accounts", "posts", "videos",
            "home", "back", "close", "skip", "not now", "cancel", "allow", "dismiss", "menu"
        )
        if (label in navIgnore && s.kind != CounterActionKind.GENERIC) return false
        if (label.isBlank() && ("profile" in reason || "প্রোফাইল" in reason || "open" in reason || "খুল" in reason)) {
            return false
        }

        return when (s.kind) {
            CounterActionKind.FOLLOW ->
                ("follow" in signal && "following" !in signal && "unfollow" !in signal) ||
                    ("ফলো" in signal && "ফলোয়িং" !in signal)
            CounterActionKind.ADD_FRIEND ->
                ("add friend" in signal || "ফ্রেন্ড" in signal || "রিকোয়েস্ট" in signal || signal == "add") &&
                    "requested" !in signal && "cancel" !in signal
            CounterActionKind.LIKE ->
                ("like" in signal || "love" in signal || "react" in signal || "লাইক" in signal || "পছন্দ" in signal) &&
                    "unlike" !in signal && "liked" !in signal
            CounterActionKind.SEND_MESSAGE ->
                "send" in signal || "reply" in signal || "পাঠান" in signal || "সেন্ড" in signal
            CounterActionKind.COMMENT ->
                "post" in signal || "comment" in signal || "reply" in signal || "পাঠান" in signal || "কমেন্ট" in signal
            CounterActionKind.SUBSCRIBE ->
                ("subscribe" in signal || "সাবস্ক্রাইব" in signal) && "subscribed" !in signal
            CounterActionKind.DELETE ->
                "delete" in signal || "remove" in signal || "মুছ" in signal || "ডিলিট" in signal
            CounterActionKind.GENERIC ->
                label !in navIgnore && (label.isNotBlank() || targetContext.isNotBlank())
        }
    }

    fun recordAttempt(
        action: AgentAction,
        ok: Boolean,
        noChange: Boolean,
        targetLabel: String,
        targetContext: String = "",
        screenSig: String = ""
    ): Boolean {
        if (!isTracking || !ok || noChange || isComplete) return false
        if (!matchesTargetAction(action, targetLabel, targetContext)) return false
        val dedupKey = "${targetContext.trim().lowercase().take(28)}|${targetLabel.trim().lowercase().take(24)}|${screenSig.take(24)}|${action.x / 30},${action.y / 30}"
        if (!countedKeys.add(dedupKey)) return false
        completed++
        return true
    }

    fun shouldRejectPrematureDone(maxRejects: Int = 3): Boolean {
        if (!isTracking || isComplete) return false
        if (prematureDoneRejects >= maxRejects) return false
        prematureDoneRejects++
        return true
    }

    fun promptBlock(): String {
        val s = spec ?: return ""
        return if (isComplete) {
            "TASK COUNTER: $completed/${s.targetCount} ${s.unitLabel} COMPLETE! Do NOT perform another ${s.unitLabel} action — return action=\"done\" now.\n"
        } else {
            "TASK COUNTER: $completed/${s.targetCount} ${s.unitLabel} done ($remaining remaining). Keep going (scroll if needed) until $completed/${s.targetCount}, then return done.\n"
        }
    }

    fun historyNote(): String =
        if (spec != null) "[Counter: $completed/${spec.targetCount}]" else ""

    companion object {
        fun fromGoal(goal: String): TaskProgressCounter =
            TaskProgressCounter(TaskGoalCounterParser.parse(goal))
    }
}

/**
 * Pure JVM-testable decision logic for Auto-Clear input verification and
 * Soft-Keyboard overlap recovery.
 */
object InputAndKeyboardPolicy {
    private val imeKeyWords = listOf(
        "keyboard", "কীবোর্ড", "enter", "search key", "ime", "emoji", "backspace", "space"
    )

    /**
     * True when a tap targets an area covered by an open soft keyboard (so tapping directly
     * would press a random letter instead of the obscured button beneath it).
     */
    fun needsKeyboardDismissForTap(
        tapX: Int,
        tapY: Int,
        keyboardVisible: Boolean,
        keyboardTopNorm: Int,
        reason: String = "",
        targetId: String = "",
        targetLabel: String = ""
    ): Boolean {
        if (!keyboardVisible || tapX !in 0..1000 || tapY !in 0..1000) return false
        if (keyboardTopNorm !in 250..940) return false
        if (tapY < keyboardTopNorm - 8) return false
        if (targetId.startsWith("ime", ignoreCase = true)) return false
        val meta = "${reason.lowercase()} ${targetLabel.lowercase()}"
        if (imeKeyWords.any { it in meta }) return false
        return true
    }

    /**
     * Verifies that typing replaced stale content rather than leaving the box empty
     * or appending new text onto leftover text.
     */
    fun verifyTypedTextMatches(
        expected: String,
        observedBefore: String?,
        observedAfter: String?
    ): Boolean {
        val exp = expected.trim()
        if (exp.isEmpty()) return false
        val after = observedAfter?.trim().orEmpty()
        if (after.isEmpty()) return false
        if (after == exp) return true
        val before = observedBefore?.trim().orEmpty()
        if (before.isNotEmpty() && !before.equals(exp, ignoreCase = true) &&
            !exp.contains(before, ignoreCase = true) &&
            after.length > exp.length &&
            (after.startsWith(before) || after.endsWith(before))
        ) {
            return false // stale text remained and new text appended/prepended
        }
        return after.contains(exp)
    }
}

data class RetryPoint(val x: Int, val y: Int, val strategy: String)

/**
 * Computes safe interior & nested-child fallback coordinates inside an element's
 * bounds when an initial center tap produces NO_CHANGE.
 */
object SmartBoundRetryPlanner {
    private const val MIN_SEPARATION_SQ = 14 * 14

    fun resolveElementForAction(
        action: AgentAction,
        elements: List<ScreenElement>
    ): ScreenElement? {
        if (action.targetId.isNotBlank()) {
            val tid = action.targetId.trim()
            val byId = elements.firstOrNull {
                it.id.equals(tid, ignoreCase = true) ||
                    (tid.all(Char::isDigit) && it.id.equals("e$tid", ignoreCase = true))
            }
            if (byId != null) return byId
        }
        if (action.x !in 0..1000 || action.y !in 0..1000) return null
        return elements.minByOrNull { el ->
            val dx = el.cx - action.x
            val dy = el.cy - action.y
            dx * dx + dy * dy
        }?.takeIf { el ->
            val dx = el.cx - action.x
            val dy = el.cy - action.y
            dx * dx + dy * dy <= 60 * 60
        }
    }

    fun generateCandidates(
        action: AgentAction,
        targetElement: ScreenElement?,
        allElements: List<ScreenElement>,
        alreadyTried: Set<Pair<Int, Int>> = emptySet(),
        maxCandidates: Int = 2
    ): List<RetryPoint> {
        if (action.action != "tap" || action.x !in 0..1000 || action.y !in 0..1000) {
            return emptyList()
        }
        val candidates = ArrayList<RetryPoint>()
        val tried = HashSet(alreadyTried).apply { add(action.x to action.y) }

        fun farEnoughFromTried(px: Int, py: Int): Boolean =
            tried.none { (tx, ty) ->
                val dx = tx - px
                val dy = ty - py
                dx * dx + dy * dy < MIN_SEPARATION_SQ
            }

        fun landsInsideDifferentButton(px: Int, py: Int, owner: ScreenElement?): Boolean {
            return allElements.any { el ->
                if (owner != null && el.id == owner.id) return@any false
                if (owner != null && owner.label.isNotBlank() && el.label.equals(owner.label, ignoreCase = true)) {
                    return@any false
                }
                val inside = px in el.left..el.right && py in el.top..el.bottom
                if (!inside) return@any false
                if (owner != null) {
                    val elArea = (el.right - el.left).coerceAtLeast(1) * (el.bottom - el.top).coerceAtLeast(1)
                    val ownerArea = (owner.right - owner.left).coerceAtLeast(1) * (owner.bottom - owner.top).coerceAtLeast(1)
                    // Allow tapping an inner child inside a large owner, block colliding with unrelated sibling/external button
                    val contained = el.left >= owner.left - 8 && el.right <= owner.right + 8 &&
                        el.top >= owner.top - 8 && el.bottom <= owner.bottom + 8 && elArea < ownerArea
                    !contained
                } else {
                    el.kind == "button" || el.kind == "input"
                }
            }
        }

        if (targetElement != null &&
            targetElement.right > targetElement.left + 10 &&
            targetElement.bottom > targetElement.top + 10
        ) {
            val l = targetElement.left.coerceIn(0, 995)
            val t = targetElement.top.coerceIn(0, 995)
            val r = targetElement.right.coerceIn(l + 1, 1000)
            val b = targetElement.bottom.coerceIn(t + 1, 1000)
            val boxW = r - l
            val boxH = b - t
            val targetArea = boxW * boxH

            // 1) Smaller clickable/labeled child elements inside this container
            val nestedChildren = allElements.filter { el ->
                el.id != targetElement.id &&
                    el.cx in l..r && el.cy in t..b &&
                    (el.kind == "button" || el.kind == "input" || el.label.isNotBlank()) &&
                    ((el.right - el.left).coerceAtLeast(1) * (el.bottom - el.top).coerceAtLeast(1)) < (targetArea * 0.78)
            }.sortedWith(
                compareBy<ScreenElement> { if (it.kind == "button" || it.kind == "input") 0 else 1 }
                    .thenBy { (it.right - it.left).coerceAtLeast(1) * (it.bottom - it.top).coerceAtLeast(1) }
            )
            for (child in nestedChildren) {
                if (farEnoughFromTried(child.cx, child.cy)) {
                    candidates.add(RetryPoint(child.cx, child.cy, "ভেতরের চাইল্ড বাটন (${child.label.ifBlank { child.id }.take(18)})"))
                    tried.add(child.cx to child.cy)
                    if (candidates.size >= maxCandidates) return candidates
                }
            }

            // 2) Safe inset probes inside target bounds
            val padX = (boxW * 0.16f).toInt().coerceIn(4, (boxW / 3).coerceAtLeast(4))
            val padY = (boxH * 0.22f).toInt().coerceIn(4, (boxH / 3).coerceAtLeast(4))
            val rawProbes = ArrayList<RetryPoint>()
            if (targetElement.cy < 110) {
                rawProbes.add(RetryPoint(targetElement.cx.coerceIn(l + padX, r - padX), (b - padY).coerceIn(t, b), "টপ-বার এড়িয়ে নিচের অংশ"))
            } else if (targetElement.cy > 890) {
                rawProbes.add(RetryPoint(targetElement.cx.coerceIn(l + padX, r - padX), (t + padY).coerceIn(t, b), "বটম-বার এড়িয়ে উপরের অংশ"))
            }
            if (boxW >= 240) {
                rawProbes.add(RetryPoint((l + (boxW * 0.26f).toInt()).coerceIn(l + padX, r - padX), targetElement.cy.coerceIn(t, b), "বাউন্ডের বাম-তৃতীয়াংশ"))
                rawProbes.add(RetryPoint((r - (boxW * 0.18f).toInt()).coerceIn(l + padX, r - padX), targetElement.cy.coerceIn(t, b), "বাউন্ডের ডান অংশ"))
            }
            if (boxH >= 90) {
                rawProbes.add(RetryPoint(targetElement.cx.coerceIn(l, r), (t + (boxH * 0.30f).toInt()).coerceIn(t + padY, b - padY), "বাউন্ডের উপরের অংশ"))
                rawProbes.add(RetryPoint(targetElement.cx.coerceIn(l, r), (b - (boxH * 0.30f).toInt()).coerceIn(t + padY, b - padY), "বাউন্ডের নিচের অংশ"))
            }
            if (rawProbes.isEmpty()) {
                rawProbes.add(RetryPoint((l + padX).coerceIn(0, 1000), targetElement.cy.coerceIn(t, b), "বাউন্ডের বাম দিক"))
                rawProbes.add(RetryPoint((r - padX).coerceIn(0, 1000), targetElement.cy.coerceIn(t, b), "বাউন্ডের ডান দিক"))
            }

            for (p in rawProbes) {
                val px = p.x.coerceIn(l, r)
                val py = p.y.coerceIn(t, b)
                if (farEnoughFromTried(px, py) && !landsInsideDifferentButton(px, py, targetElement)) {
                    candidates.add(p.copy(x = px, y = py))
                    tried.add(px to py)
                    if (candidates.size >= maxCandidates) return candidates
                }
            }
        } else {
            // Unmarked visual tap fallback: small safe radial nudges around the coordinate
            val nudges = listOf(
                RetryPoint(action.x, (action.y - 22).coerceIn(10, 990), "সামান্য উপরে রিট্রাই"),
                RetryPoint(action.x, (action.y + 22).coerceIn(10, 990), "সামান্য নিচে রিট্রাই"),
                RetryPoint((action.x - 24).coerceIn(10, 990), action.y, "সামান্য বামে রিট্রাই"),
                RetryPoint((action.x + 24).coerceIn(10, 990), action.y, "সামান্য ডানে রিট্রাই")
            )
            for (p in nudges) {
                if (farEnoughFromTried(p.x, p.y) && !landsInsideDifferentButton(p.x, p.y, null)) {
                    candidates.add(p)
                    tried.add(p.x to p.y)
                    if (candidates.size >= maxCandidates) return candidates
                }
            }
        }
        return candidates
    }
}

data class SnapResult(
    val action: AgentAction,
    val snapped: Boolean,
    val reason: String = "",
    val matchedElement: ScreenElement? = null
)

/**
 * High-precision mouse & click guard preventing wrong taps caused by:
 * - Partially scrolled off-screen bounds clamping to screen edges
 * - Integer truncation drift on small icons
 * - Near-miss visual coordinates landing just outside a button
 * - Sudden layout shifts / popups replacing the intended button right before click
 */
object ClickPrecisionGuard {
    private val nonWordRe = Regex("""[^\p{L}\p{N}\s]+""")
    private val wsRe = Regex("""\s+""")

    /** Rounded normalized (0..1000) -> pixel conversion to eliminate truncation drift on small targets. */
    fun normToPx(v: Int, total: Int): Int =
        Math.round(v.coerceIn(0, 1000) * total / 1000f).coerceIn(0, (total - 1).coerceAtLeast(0))

    /**
     * Clip element bounds to the visible screen rectangle and return normalized
     * [left, top, right, bottom, cx, cy] anchored to the VISIBLE center — never off-screen edges.
     */
    fun visibleNormalizedBounds(
        left: Int, top: Int, right: Int, bottom: Int,
        screenW: Int, screenH: Int
    ): IntArray? {
        if (screenW <= 0 || screenH <= 0) return null
        val vl = left.coerceIn(0, screenW)
        val vt = top.coerceIn(0, screenH)
        val vr = right.coerceIn(0, screenW)
        val vb = bottom.coerceIn(0, screenH)
        if (vr <= vl || vb <= vt) return null
        val nL = Math.round(vl * 1000f / screenW).coerceIn(0, 1000)
        val nT = Math.round(vt * 1000f / screenH).coerceIn(0, 1000)
        val nR = Math.round(vr * 1000f / screenW).coerceIn(0, 1000)
        val nB = Math.round(vb * 1000f / screenH).coerceIn(0, 1000)
        val nCx = Math.round(((vl + vr) * 0.5f) * 1000f / screenW).coerceIn(0, 1000)
        val nCy = Math.round(((vt + vb) * 0.5f) * 1000f / screenH).coerceIn(0, 1000)
        return intArrayOf(nL, nT, nR, nB, nCx, nCy)
    }

    private fun normalizeLabel(raw: String): String =
        wsRe.replace(nonWordRe.replace(raw.lowercase(), " "), " ").trim()

    internal fun hasMeaningfulText(raw: String): Boolean {
        val norm = normalizeLabel(raw)
        return norm.length >= 2 && norm.any { it.isLetterOrDigit() }
    }

    /** True when two element labels plausibly refer to the same UI target (supports Bengali + English). */
    fun labelsCompatible(expected: String, actual: String): Boolean {
        val e = normalizeLabel(expected)
        val a = normalizeLabel(actual)
        if (e.isEmpty() || a.isEmpty()) return true
        if (e == a || e in a || a in e) return true
        val eTokens = e.split(' ').filter { it.length >= 2 }.toSet()
        val aTokens = a.split(' ').filter { it.length >= 2 }.toSet()
        if (eTokens.isEmpty() || aTokens.isEmpty()) return false
        return eTokens.any { it in aTokens }
    }

    /**
     * True when a labeled tap is about to hit a completely different labeled control
     * (e.g. popup/ad/shift put "Cancel"/"Remove" where "Send"/"Add Friend" used to be).
     */
    fun isWrongTargetCollision(expectedLabel: String, actualLabel: String): Boolean {
        if (!hasMeaningfulText(expectedLabel) || !hasMeaningfulText(actualLabel)) return false
        return !labelsCompatible(expectedLabel, actualLabel)
    }

    /** Squared distance from point (px, py) to axis-aligned box [l..r, t..b] (0 if inside). */
    private fun distSqToBox(px: Int, py: Int, l: Int, t: Int, r: Int, b: Int): Int {
        val dx = when {
            px < l -> l - px
            px > r -> px - r
            else -> 0
        }
        val dy = when {
            py < t -> t - py
            py > b -> py - b
            else -> 0
        }
        return dx * dx + dy * dy
    }

    /**
     * Magnetically snap a tap/long_press/type coordinate to the exact live clickable/input node:
     * 1) If [expectedElement] has a resId/label, snap to the closest matching live control (<= 140 norm shift).
     * 2) If pure visual tap (no targetId) lands just outside (<= 26 norm) a small button/input on empty space,
     *    snap dead-center onto that button so near-miss clicks never hit dead background.
     */
    fun snapToExactLiveElement(
        action: AgentAction,
        expectedElement: ScreenElement?,
        liveElems: List<ScreenElement>,
        maxIdentityShiftNorm: Int = 140,
        maxMagneticGapNorm: Int = 26
    ): SnapResult {
        if (action.action !in setOf("tap", "long_press", "type") ||
            action.x !in 0..1000 || action.y !in 0..1000 || liveElems.isEmpty()
        ) {
            return SnapResult(action, snapped = false)
        }
        val interactive = liveElems.filter {
            (it.kind == "button" || it.kind == "input") && !it.state.contains("disabled")
        }
        if (interactive.isEmpty()) return SnapResult(action, snapped = false)

        val maxShiftSq = maxIdentityShiftNorm * maxIdentityShiftNorm
        if (expectedElement != null) {
            val expRes = expectedElement.resId.trim()
            val expLabel = expectedElement.label.trim()
            if (expRes.isNotEmpty() || expLabel.length >= 2) {
                val matches = interactive.filter { el ->
                    val resOk = expRes.isNotEmpty() && el.resId.trim().equals(expRes, ignoreCase = true)
                    val labelOk = expLabel.length >= 2 && labelsCompatible(expLabel, el.label)
                    when {
                        expRes.isNotEmpty() && expLabel.length >= 2 -> resOk && labelOk
                        expRes.isNotEmpty() -> resOk
                        else -> labelOk
                    }
                }
                val bestRaw = matches.minByOrNull { el ->
                    val dx = el.cx - action.x
                    val dy = el.cy - action.y
                    dx * dx + dy * dy
                }
                if (bestRaw != null) {
                    val bestW = (bestRaw.right - bestRaw.left).coerceAtLeast(1)
                    val bestH = (bestRaw.bottom - bestRaw.top).coerceAtLeast(1)
                    val bestArea = bestW.toLong() * bestH.toLong()
                    // Container-child refinement: if matched node is a giant row/card wrapper, snap to exact inner clickable button.
                    val refinedChild = if (bestArea > 120_000L || (bestW > 650 && bestH > 130)) {
                        interactive.filter { c ->
                            c.id != bestRaw.id &&
                                c.left >= bestRaw.left - 12 && c.right <= bestRaw.right + 12 &&
                                c.top >= bestRaw.top - 12 && c.bottom <= bestRaw.bottom + 12 &&
                                run {
                                    val cw = (c.right - c.left).coerceAtLeast(1)
                                    val ch = (c.bottom - c.top).coerceAtLeast(1)
                                    val cArea = cw.toLong() * ch.toLong()
                                    cArea in 100L until (bestArea * 45L / 100L)
                                } &&
                                (
                                    (expLabel.length >= 2 && hasMeaningfulText(c.label) && labelsCompatible(expLabel, c.label)) ||
                                        (action.x in c.left..c.right && action.y in c.top..c.bottom && hasMeaningfulText(c.label))
                                    )
                        }.minByOrNull { c ->
                            val dx = c.cx - action.x
                            val dy = c.cy - action.y
                            dx * dx + dy * dy
                        }
                    } else null
                    val best = refinedChild ?: bestRaw
                    val dx = best.cx - action.x
                    val dy = best.cy - action.y
                    if (dx * dx + dy * dy <= maxShiftSq || refinedChild != null) {
                        val insetX = if (best.right - best.left >= 8) 2 else 0
                        val insetY = if (best.bottom - best.top >= 8) 2 else 0
                        val safeX = best.cx.coerceIn(best.left + insetX, (best.right - insetX).coerceAtLeast(best.left))
                        val safeY = best.cy.coerceIn(best.top + insetY, (best.bottom - insetY).coerceAtLeast(best.top))
                        val moved = (safeX - action.x) * (safeX - action.x) + (safeY - action.y) * (safeY - action.y) > 16 || best.id != bestRaw.id
                        return SnapResult(
                            action = action.copy(x = safeX, y = safeY, targetId = best.id),
                            snapped = moved,
                            reason = best.label.ifBlank { best.resId },
                            matchedElement = best
                        )
                    }
                }
            }
        }

        // Pure visual coordinate tap: if already inside an enabled interactive button, keep exact target
        val alreadyInside = interactive.any { el ->
            action.x in el.left..el.right && action.y in el.top..el.bottom
        }
        if (alreadyInside) return SnapResult(action, snapped = false)

        // Near-miss magnetic snap onto closest small/medium interactive element within gap radius
        val maxGapSq = maxMagneticGapNorm * maxMagneticGapNorm
        val nearest = interactive
            .filter { el ->
                val bw = (el.right - el.left).coerceAtLeast(1)
                val bh = (el.bottom - el.top).coerceAtLeast(1)
                bw * bh < 180_000 // never magnetically snap onto giant full-screen containers
            }
            .map { el -> el to distSqToBox(action.x, action.y, el.left, el.top, el.right, el.bottom) }
            .filter { (_, dSq) -> dSq in 1..maxGapSq }
            .minByOrNull { (_, dSq) -> dSq }
            ?.first

        if (nearest != null) {
            return SnapResult(
                action = action.copy(x = nearest.cx, y = nearest.cy, targetId = nearest.id),
                snapped = true,
                reason = nearest.label.ifBlank { nearest.resId.ifBlank { nearest.id } },
                matchedElement = nearest
            )
        }
        return SnapResult(action, snapped = false)
    }
}

/**
 * Skydive-style 0-LLM instant local fast-path for unambiguous navigation commands and
 * crystal-clear single-target button/tab clicks inside the live loop (~2ms vs ~2000ms LLM).
 */
object SkydiveFastPath {
    private val sensitiveRe = Regex(
        """(?i)\b(pay|payment|bkash|nagad|rocket|upay|send\s*money|transfer|delete|remove|uninstall|password|passcode|otp|pin|confirm\s*order|checkout)\b|টাকা|পেমেন্ট|ডিলিট|মুছ|আনইনস্টল|পাসওয়ার্ড|পাসওয়ার্ড|ওটিপি|পিন"""
    )
    private val complexIntentRe = Regex(
        """(?i)\b(type|write|enter\s+text|reply|comment|explain|describe|summarize|first|second|third|choose|pick|compare|install|download)\b|লিখ|টাইপ|রিপ্লাই|কমেন্ট|প্রথম|দ্বিতীয়|দ্বিতীয়|তৃতীয়|যদি|এবং|তারপর|এরপর|দিয়ে\s+সার্চ|দিয়ে\s+সার্চ|খুঁজে\s+বের"""
    )
    private val navBackRe = Regex(
        """^(?:go\s+back|back|navigate\s+back|ব্যাক(?:\s+করো)?|পেছনে(?:\s+যাও)?|আগের\s+স্ক্রিনে(?:\s+যাও)?)$""",
        RegexOption.IGNORE_CASE
    )
    private val navHomeRe = Regex(
        """^(?:go\s+home|home(?:\s+screen)?|হোম(?:ে\s+যাও)?|হোম\s*স্ক্রিনে(?:\s+যাও)?)$""",
        RegexOption.IGNORE_CASE
    )
    private val navScrollDownRe = Regex(
        """^(?:scroll\s+down|swipe\s+up|নিচে\s*(?:স্ক্রল|যাও|নামো)(?:\s*করো)?)$""",
        RegexOption.IGNORE_CASE
    )
    private val navScrollUpRe = Regex(
        """^(?:scroll\s+up|swipe\s+down|উপরে\s*(?:স্ক্রল|যাও|ওঠো)(?:\s*করো)?)$""",
        RegexOption.IGNORE_CASE
    )
    private val navScrollLeftRe = Regex(
        """^(?:scroll\s+left|swipe\s+right|বামে\s*(?:স্ক্রল|যাও|সরাও)(?:\s*করো)?|বাম\s*দিকে\s*(?:স্ক্রল|যাও))$""",
        RegexOption.IGNORE_CASE
    )
    private val navScrollRightRe = Regex(
        """^(?:scroll\s+right|swipe\s+left|ডানে\s*(?:স্ক্রল|যাও|সরাও)(?:\s*করো)?|ডান\s*দিকে\s*(?:স্ক্রল|যাও))$""",
        RegexOption.IGNORE_CASE
    )
    private val explicitActionRe = Regex(
        """(?i)\b(tap|click|press|hit|open|select|go\s+to|switch\s+to)\b|ট্যাপ|ক্লিক|চাপ\s*দাও|চাপো|খোলো|যাও|ট্যাবে|বাটনে|আইকনে"""
    )
    private val stripPrefixRe = Regex(
        """^(?:please|দয়া\s*করে|দয়া\s*করে|এখন|তারপর|tap(?:\s+on)?|click(?:\s+on)?|press|hit|open|select|go\s+to|switch\s+to|the)\s+""",
        RegexOption.IGNORE_CASE
    )
    private val stripSuffixRe = Regex(
        """(?:\s+(?:button|tab|icon|menu|link|option|please|ক্লিক\s*করো|ট্যাপ\s*করো|চাপ\s*দাও|চাপো|খোলো|যাও|বাটনে|বাটন|ট্যাবে|ট্যাব|আইকনে|আইকন)|-(?:এ|তে|য়ে|য়)|(?:এ|তে|য়ে|য়)\s+(?:ক্লিক|ট্যাপ|চাপ|যাও|খোলো).*)$""",
        RegexOption.IGNORE_CASE
    )
    private val endOfResultsPhrases = listOf(
        "end of results", "no more results", "no results found", "that's all for now",
        "আর কোনো ফলাফল নেই", "ফলাফল শেষ"
    )
    private val inlineSplitRe = Regex("""\s*[·•|\n—–]\s*""")
    private val nonWordRe = Regex("""[^\p{L}\p{M}\p{N}\s]+""")
    private val wsRe = Regex("""\s+""")

    private val bilingualSynonyms: Map<String, Set<String>> = mapOf(
        "search" to setOf("search", "find", "সার্চ", "খুঁজুন", "খোঁজ"),
        "settings" to setOf("settings", "preferences", "সেটিংস"),
        "home" to setOf("home", "হোম"),
        "back" to setOf("back", "navigate up", "ব্যাক", "পেছনে", "পিছনে"),
        "close" to setOf("close", "dismiss", "বন্ধ", "বন্ধ করুন"),
        "skip" to setOf("skip", "স্কিপ", "এড়িয়ে যান"),
        "next" to setOf("next", "continue", "পরবর্তী", "এগিয়ে যান"),
        "done" to setOf("done", "finish", "সম্পন্ন", "শেষ"),
        "save" to setOf("save", "সেভ", "সংরক্ষণ"),
        "share" to setOf("share", "শেয়ার", "শেয়ার"),
        "like" to setOf("like", "লাইক"),
        "follow" to setOf("follow", "ফলো"),
        "subscribe" to setOf("subscribe", "সাবস্ক্রাইব"),
        "download" to setOf("download", "ডাউনলোড"),
        "filter" to setOf("filter", "ফিল্টার"),
        "sort" to setOf("sort", "সাজান"),
        "comment" to setOf("comment", "comments", "কমেন্ট", "মন্তব্য"),
        "post" to setOf("post", "পোস্ট"),
        "chats" to setOf("chat", "chats", "messages", "চ্যাট", "মেসেজ"),
        "notifications" to setOf("notification", "notifications", "নোটিফিকেশন"),
        "profile" to setOf("profile", "account", "প্রোফাইল", "অ্যাকাউন্ট"),
        "people" to setOf("people", "পিপল"),
        "reels" to setOf("reels", "reel", "রিলস"),
        "shorts" to setOf("shorts", "short", "শর্টস"),
        "videos" to setOf("videos", "video", "ভিডিও"),
        "photos" to setOf("photos", "photo", "gallery", "ছবি", "ফটো", "গ্যালারি"),
        "groups" to setOf("groups", "group", "গ্রুপ"),
        "pages" to setOf("pages", "page", "পেজ"),
        "allow" to setOf("allow", "অনুমতি", "অনুমতি দিন"),
        "cancel" to setOf("cancel", "বাতিল"),
        "retry" to setOf("retry", "try again", "আবার চেষ্টা")
    )

    private fun normalize(s: String): String =
        wsRe.replace(nonWordRe.replace(s.lowercase(), " "), " ").trim()

    private fun expandedTargets(targetNorm: String): Set<String> {
        for ((_, group) in bilingualSynonyms) {
            if (targetNorm in group) return group
        }
        return setOf(targetNorm)
    }

    private fun extractTargetPhrase(query: String): String {
        var cur = query.trim().trim('"', '\'', '“', '”', '.', '।', '!', '?')
        repeat(4) {
            val next = cur
                .replace(stripPrefixRe, "")
                .replace(stripSuffixRe, "")
                .trim(' ', '-', '—', '"', '\'', '“', '”')
            if (next == cur) return@repeat
            cur = next
        }
        // Handle Bengali attached suffix like "Search-এ" or "People-এ" or "Settingsএ"
        if (cur.endsWith("এ") && cur.length >= 3 && cur[cur.length - 2].isLetter() && cur[cur.length - 2].code < 128) {
            cur = cur.dropLast(1).trim()
        }
        return cur
    }

    fun tryMatch(
        goal: String,
        activeSubgoal: String?,
        elements: List<ScreenElement>,
        recentHistory: List<String>,
        lastNoChange: Boolean
    ): AgentAction? {
        if (lastNoChange || elements.isEmpty()) return null
        val query = (activeSubgoal?.takeIf { it.isNotBlank() } ?: goal).trim()
        if (query.length < 2 || query.length > 70) return null
        if (sensitiveRe.containsMatchIn(goal) || sensitiveRe.containsMatchIn(query)) return null
        if (complexIntentRe.containsMatchIn(query)) return null

        val lastLines = recentHistory.takeLast(8).filter { ZeroLlmAntiLoop.isActionLine(it) }
            .joinToString("\n").lowercase()

        when {
            navBackRe.matches(query) -> {
                if ("back " in lastLines) return null
                return AgentAction("back", reason = "দ্রুত Back", confidence = 0.96)
            }
            navHomeRe.matches(query) -> {
                if ("home " in lastLines) return null
                return AgentAction("home", reason = "হোম স্ক্রিনে যাচ্ছি", confidence = 0.96)
            }
            navScrollDownRe.matches(query) -> {
                return AgentAction("scroll_down", reason = "নিচে স্ক্রল", confidence = 0.95)
            }
            navScrollUpRe.matches(query) -> {
                return AgentAction("scroll_up", reason = "উপরে স্ক্রল", confidence = 0.95)
            }
            navScrollLeftRe.matches(query) -> {
                return AgentAction("scroll_left", reason = "বামে স্ক্রল", confidence = 0.95)
            }
            navScrollRightRe.matches(query) -> {
                return AgentAction("scroll_right", reason = "ডানে স্ক্রল", confidence = 0.95)
            }
        }

        val hasExplicitVerb = explicitActionRe.containsMatchIn(query)
        val rawPhrase = extractTargetPhrase(query)
        val targetNorm = normalize(rawPhrase)
        if (targetNorm.length < 2) return null
        val wordCount = targetNorm.split(' ').count { it.isNotBlank() }
        // Require either explicit tap/open phrasing OR short direct 1-3 word button name
        if (!hasExplicitVerb && wordCount > 3) return null

        val interactive = elements.filter { el ->
            (el.kind == "button" || el.kind == "input") &&
                !el.state.contains("disabled", ignoreCase = true) &&
                el.cx in 0..1000 && el.cy in 0..1000 &&
                el.label.isNotBlank()
        }
        if (interactive.isEmpty()) return null

        val synonyms = expandedTargets(targetNorm)
        val exactMatches = interactive.filter { normalize(it.label) in synonyms }
        val chosen = when {
            exactMatches.size == 1 -> exactMatches[0]
            exactMatches.size > 1 -> return null // ambiguous duplicates — let LLM pick using {in:context}
            wordCount == 1 && targetNorm.length >= 4 -> {
                val wordRe = Regex("""(?:^|\s)${Regex.escape(targetNorm)}(?:\s|$)""")
                val boundedMatches = interactive.filter { el ->
                    val elNorm = normalize(el.label)
                    elNorm.length <= targetNorm.length + 14 && wordRe.containsMatchIn(elNorm)
                }
                if (boundedMatches.size == 1) boundedMatches[0] else return null
            }
            else -> return null
        }

        // Prevent repeating the exact same fast-path tap in the recent step window
        if (ZeroLlmAntiLoop.wasRecentlyTapped(chosen.id, chosen.label, recentHistory, windowEntries = 12)) {
            return null
        }

        return AgentAction(
            action = "tap",
            x = chosen.cx,
            y = chosen.cy,
            targetId = chosen.id,
            reason = "Skydive ফাস্ট ট্যাপ: ${chosen.label.take(28)}",
            confidence = 0.96
        )
    }
}

/**
 * Shared pure JVM anti-repeat guard for all 0-LLM layers (ActionCache, SkillExec,
 * AutoTier0, SkydiveFastPath, CandidateRanker).
 * Properly ignores [Reflection]/system note lines, spans multiple steps (default 12 entries),
 * and checks both word-bounded element IDs (e.g. [e9]) and normalized action labels.
 */
object ZeroLlmAntiLoop {
    private val nonWordRe = Regex("""[^\p{L}\p{M}\p{N}\s]+""")
    private val wsRe = Regex("""\s+""")
    private val actionPrefixes = listOf("tap ", "long_press ", "type ", "back ", "home ", "scroll_", "swipe ")
    private val explicitNavAskRe = Regex(
        """(?i)\b(back|go\s+back|navigate\s+up|previous|close|cancel|clear|dismiss)\b|ব্যাক|পেছনে|পিছনে|বন্ধ|বাতিল|মুছে\s*ফেল"""
    )

    private fun norm(s: String): String =
        wsRe.replace(nonWordRe.replace(s.lowercase(), " "), " ").trim()

    fun isActionLine(line: String): Boolean {
        val low = line.trimStart().lowercase()
        if (low.startsWith("[")) return false
        return actionPrefixes.any { low.startsWith(it) }
    }

    fun isExplicitNavGoal(goal: String): Boolean = explicitNavAskRe.containsMatchIn(goal)

    fun wasRecentlyTapped(
        targetId: String,
        targetLabel: String,
        recentHistory: List<String>,
        windowEntries: Int = 12
    ): Boolean {
        val cleanId = targetId.trim().lowercase()
        val idRe = if (cleanId.isNotEmpty()) {
            Regex("""(?i)(?:^|[\s\[(=,])${Regex.escape(cleanId)}(?:$|[\s\])=,>:])""")
        } else null
        val lblNorm = norm(targetLabel)
        val lblRe = if (lblNorm.length >= 2) {
            Regex("""(?:^|\s)${Regex.escape(lblNorm)}(?:\s|$)""")
        } else null

        val slice = recentHistory.takeLast(windowEntries.coerceAtLeast(2))
        for (line in slice) {
            if (!isActionLine(line)) continue
            val low = line.lowercase()
            if (!low.startsWith("tap ") && !low.startsWith("long_press ")) continue
            if (idRe != null && idRe.containsMatchIn(low)) return true
            if (lblRe != null && lblRe.containsMatchIn(norm(line))) return true
        }
        return false
    }

    fun hasOpenSearchInput(elements: List<ScreenElement>): Boolean =
        elements.any { el ->
            el.kind == "input" && (
                el.state.contains("focused", ignoreCase = true) ||
                    el.label.contains("search", ignoreCase = true) ||
                    el.label.contains("সার্চ") ||
                    el.resId.contains("search", ignoreCase = true)
                )
        }
}

/**
 * Safe, bounded LRU Action Cache for 0-LLM sub-50ms replay of verified non-sensitive
 * taps keyed by (package, screenSig, normalizedGoal). Never stores password/OTP/PIN/payment
 * or destructive actions, and immediately invalidates any entry that causes NO_CHANGE.
 */
object SkydiveActionCache {
    data class Entry(
        val key: String,
        val pkg: String,
        val resId: String,
        val label: String,
        val x: Int,
        val y: Int,
        val hitCount: Int = 1,
        val lastUsedMs: Long = System.currentTimeMillis(),
        val zone: String = "",
        val iconHash: String = "",
        val appVersion: Long = 0L,
        val trust: Int = 1,
        val context: String = "",
        val expectedOutcome: String = "",
        val failCount: Int = 0,
        val stableSig: String = "",
        val actionKind: String = "tap"
    )

    data class CacheStats(
        val totalEntries: Int,
        val verifiedEntries: Int,
        val iconEntries: Int,
        val totalHits: Int,
        val totalFails: Int
    ) {
        val accuracyPercent: Int
            get() {
                val denom = totalHits + totalFails
                return if (denom <= 0) 100 else ((totalHits * 100) / denom).coerceIn(0, 100)
            }
    }

    const val MIN_TRUST_FOR_AUTO_REPLAY = 2
    private const val MAX_ENTRIES = 350
    private val sensitiveRe = Regex(
        """(?i)\b(pay|payment|bkash|nagad|rocket|upay|send\s*money|transfer|delete|remove|uninstall|password|passcode|otp|pin|confirm\s*order|checkout|logout|sign\s*out|block|report)\b|টাকা|পেমেন্ট|ডিলিট|মুছ|আনইনস্টল|পাসওয়ার্ড|পাসওয়ার্ড|ওটিপি|পিন"""
    )
    private val wsRe = Regex("""\s+""")

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }
    @Volatile private var dirty = false
    @Volatile private var loadedPath: String? = null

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

    private fun normalizeGoal(goal: String): String =
        wsRe.replace(goal.trim().lowercase(), " ").take(96)

    fun cacheKey(pkg: String, screenSig: String, goal: String): String =
        "${pkg.trim().lowercase()}|${screenSig.trim()}|${normalizeGoal(goal)}"

    /** Secondary reusable intent-template key (e.g. "intent:search_query") when safe. */
    fun intentCacheKey(pkg: String, screenSig: String, goal: String): String? {
        val tmpl = ActionCacheIntentTemplate.toTemplateKey(goal) ?: return null
        return "${pkg.trim().lowercase()}|${screenSig.trim()}|$tmpl"
    }

    /** Structural chrome-only fallback key immune to dynamic feed posts/badges. */
    fun stableCacheKey(pkg: String, stableSig: String, goal: String): String? {
        val clean = stableSig.trim()
        if (clean.length < 4) return null
        return "${pkg.trim().lowercase()}|s:$clean|${normalizeGoal(goal)}"
    }

    fun stableIntentCacheKey(pkg: String, stableSig: String, goal: String): String? {
        val clean = stableSig.trim()
        if (clean.length < 4) return null
        val tmpl = ActionCacheIntentTemplate.toTemplateKey(goal) ?: return null
        return "${pkg.trim().lowercase()}|s:$clean|$tmpl"
    }

    private val transientNavLabelRe = Regex(
        """(?i)^(?:back|navigate\s*up|go\s*back|previous|close|cancel|clear|clear\s*text|clear\s*query|dismiss|not\s*now|maybe\s*later|ব্যাক|পেছনে|পিছনে|বন্ধ|বন্ধ\s*করুন|বাতিল|মুছে\s*ফেলুন|এখন\s*না)$"""
    )
    private val transientNavResIdRe = Regex(
        """(?i)(?:^|[/_.:])(?:back_btn|btn_back|nav_back|navigate_up|up_button|close_btn|btn_close|clear_btn|cancel_btn|btn_cancel|search_close_btn|search_clear_btn|action_bar_up_indicator|collapse_action_view)(?:$|[/_.:])"""
    )

    /** True for navigation/dismiss controls (Back, Navigate up, Close, Cancel, Clear) that must never be cached or auto-promoted. */
    fun isTransientNavTarget(label: String, resId: String): Boolean {
        val cleanLbl = label.trim()
        val cleanRes = resId.trim()
        if (cleanLbl.isNotEmpty() && transientNavLabelRe.matches(cleanLbl)) return true
        if (cleanRes.isNotEmpty() && transientNavResIdRe.containsMatchIn(cleanRes)) return true
        return false
    }

    private fun isValidIconHash(raw: String): Boolean {
        val h = raw.trim().lowercase()
        return h.length == 16 && h.toULongOrNull(16) != null
    }

    fun isSafeToCache(
        goal: String,
        label: String,
        resId: String,
        sensitive: Boolean,
        iconHash: String = ""
    ): Boolean {
        if (sensitive) return false
        if (label.isBlank() && resId.isBlank() && !isValidIconHash(iconHash)) return false
        if (sensitiveRe.containsMatchIn(goal) || sensitiveRe.containsMatchIn(label)) return false
        return true
    }

    private fun storeEntry(
        key: String,
        pkg: String,
        resId: String,
        label: String,
        x: Int,
        y: Int,
        zone: String,
        iconHash: String,
        appVersion: Long,
        context: String,
        expectedOutcome: String,
        stableSig: String,
        actionKind: String
    ) {
        val prev = entries[key]
        val sameTarget = prev != null && (
            (resId.isNotBlank() && prev.resId.equals(resId, ignoreCase = true)) ||
                (resId.isBlank() && prev.resId.isBlank() &&
                    label.isNotBlank() && prev.label.equals(label, ignoreCase = true)) ||
                (label.isBlank() && resId.isBlank() && isValidIconHash(iconHash) &&
                    prev.iconHash.isNotBlank() && IconHash.hammingDistance(prev.iconHash, iconHash) <= 6)
            )
        val versionChanged = prev != null && prev.appVersion > 0L && appVersion > 0L && prev.appVersion != appVersion
        val nextTrust = when {
            versionChanged -> 1 // App updated — require fresh re-verification
            sameTarget -> (prev!!.trust + 1).coerceAtMost(10)
            else -> 1
        }
        val cleanHash = iconHash.trim().lowercase().takeIf { isValidIconHash(it) }.orEmpty()
        val cleanAction = if (actionKind == "long_press") "long_press" else "tap"
        val cleanOutcome = expectedOutcome.trim().take(24)
        entries[key] = Entry(
            key = key,
            pkg = pkg.trim().lowercase(),
            resId = resId.trim(),
            label = label.trim().take(80),
            x = x,
            y = y,
            hitCount = (prev?.hitCount ?: 0) + 1,
            lastUsedMs = System.currentTimeMillis(),
            zone = zone.ifBlank { ActionCacheScreenFingerprint.zoneOf(x, y) },
            iconHash = cleanHash.ifBlank { prev?.iconHash.orEmpty() },
            appVersion = if (appVersion > 0L) appVersion else (prev?.appVersion ?: 0L),
            trust = nextTrust,
            context = context.trim().take(48).ifBlank { prev?.context.orEmpty() },
            expectedOutcome = cleanOutcome.ifBlank { prev?.expectedOutcome.orEmpty() },
            failCount = if (versionChanged || !sameTarget) 0 else (prev?.failCount ?: 0),
            stableSig = stableSig.trim().take(200).ifBlank { prev?.stableSig.orEmpty() },
            actionKind = cleanAction
        )
        dirty = true
    }

    @Synchronized fun recordSuccess(
        pkg: String,
        screenSig: String,
        goal: String,
        resId: String,
        label: String,
        x: Int,
        y: Int,
        sensitive: Boolean = false,
        appVersion: Long = 0L,
        iconHash: String = "",
        context: String = "",
        expectedOutcome: String = "",
        stableSig: String = "",
        actionKind: String = "tap"
    ): Boolean {
        if (pkg.isBlank() || screenSig.isBlank() || goal.isBlank()) return false
        if (x !in 0..1000 || y !in 0..1000) return false
        if (isTransientNavTarget(label, resId)) return false
        if (!isSafeToCache(goal, label, resId, sensitive, iconHash)) return false
        val zone = ActionCacheScreenFingerprint.zoneOf(x, y)
        val primaryKey = intentCacheKey(pkg, screenSig, goal) ?: cacheKey(pkg, screenSig, goal)
        storeEntry(
            primaryKey, pkg, resId, label, x, y, zone, iconHash, appVersion,
            context, expectedOutcome, stableSig, actionKind
        )
        // Mirror under stable structural chrome key so feed refreshes keep hitting cleanly
        val stableKey = stableIntentCacheKey(pkg, stableSig, goal) ?: stableCacheKey(pkg, stableSig, goal)
        if (stableKey != null && stableKey != primaryKey) {
            storeEntry(
                stableKey, pkg, resId, label, x, y, zone, iconHash, appVersion,
                context, expectedOutcome, stableSig, actionKind
            )
        }
        return true
    }

    /** True if a cached entry matching this goal exists and requires live icon dHash matching. */
    @Synchronized fun needsIconHashesForLookup(
        pkg: String,
        screenSig: String,
        goal: String,
        stableSig: String = ""
    ): Boolean {
        val candidates = listOfNotNull(
            cacheKey(pkg, screenSig, goal),
            intentCacheKey(pkg, screenSig, goal),
            stableCacheKey(pkg, stableSig, goal),
            stableIntentCacheKey(pkg, stableSig, goal)
        )
        return candidates.any { k -> entries[k]?.iconHash?.length == 16 }
    }

    private fun resolveCandidate(
        entry: Entry,
        elements: List<ScreenElement>,
        liveIconHashes: Map<String, String>
    ): ScreenElement? {
        val interactive = elements.filter { el ->
            (el.kind == "button" || el.kind == "input") &&
                !el.state.contains("disabled", ignoreCase = true) &&
                el.cx in 0..1000 && el.cy in 0..1000
        }
        val entryZone = entry.zone.ifBlank { ActionCacheScreenFingerprint.zoneOf(entry.x, entry.y) }
        val entryCtx = entry.context.trim().lowercase()

        fun preferContextAndZone(list: List<ScreenElement>, maxDistSq: Int, allowSingleFar: Boolean): ScreenElement? {
            if (list.isEmpty()) return null
            val ctxPool = if (entryCtx.length >= 2) {
                list.filter { it.context.trim().equals(entryCtx, ignoreCase = true) }.ifEmpty { list }
            } else list
            val sameZone = ctxPool.filter { ActionCacheScreenFingerprint.zoneOf(it.cx, it.cy) == entryZone }
            val pool = sameZone.ifEmpty { ctxPool }
            val best = pool.minByOrNull { dxDySq(it.cx, it.cy, entry.x, entry.y) } ?: return null
            val dSq = dxDySq(best.cx, best.cy, entry.x, entry.y)
            // Strict drift guard: never blindly click a same-labeled button in a totally different corner
            if (sameZone.isEmpty() && !allowSingleFar && dSq > 340 * 340) return null
            return best.takeIf { sameZone.size == 1 || allowSingleFar && list.size == 1 && dSq <= 420 * 420 || dSq <= maxDistSq }
        }

        // 1) Resource-ID match (device/resolution-independent)
        if (entry.resId.isNotBlank()) {
            val byRes = interactive.filter { it.resId.equals(entry.resId, ignoreCase = true) }
            preferContextAndZone(byRes, 150 * 150, allowSingleFar = true)?.let { return it }
        }
        // 2) Semantic label match with context + universal 3x3 zone tie-breaking
        if (entry.label.length >= 2) {
            val byLabel = interactive.filter { ClickPrecisionGuard.labelsCompatible(entry.label, it.label) }
            preferContextAndZone(byLabel, 115 * 115, allowSingleFar = false)?.let { return it }
        }
        // 3) Perceptual 64-bit dHash match for unlabeled icon buttons (same zone, Hamming <= 6, margin >= 2)
        if (isValidIconHash(entry.iconHash) && liveIconHashes.isNotEmpty()) {
            val iconMatches = interactive.mapNotNull { el ->
                val h = liveIconHashes[el.id] ?: return@mapNotNull null
                val dist = IconHash.hammingDistance(entry.iconHash, h)
                val zoneOk = entryZone.isBlank() || ActionCacheScreenFingerprint.zoneOf(el.cx, el.cy) == entryZone
                if (dist <= 6 && zoneOk) el to dist else null
            }.sortedBy { it.second }
            if (iconMatches.isNotEmpty()) {
                val best = iconMatches[0]
                val runnerUpDist = iconMatches.getOrNull(1)?.second ?: Int.MAX_VALUE
                if (runnerUpDist - best.second >= 2) return best.first
            }
        }
        return null
    }

    /**
     * Resolves a cached action against live [elements]. Priority order:
     * exact key -> intent-template key -> stable structural key -> stable intent-template key.
     */
    @Synchronized fun lookup(
        pkg: String,
        screenSig: String,
        goal: String,
        elements: List<ScreenElement>,
        recentHistory: List<String> = emptyList(),
        appVersion: Long = 0L,
        requireVerifiedTrust: Boolean = false,
        liveIconHashes: Map<String, String> = emptyMap(),
        stableSig: String = ""
    ): AgentAction? {
        if (pkg.isBlank() || screenSig.isBlank() || goal.isBlank() || elements.isEmpty()) return null
        val exactKey = cacheKey(pkg, screenSig, goal)
        val tmplKey = intentCacheKey(pkg, screenSig, goal)
        val stableKey = stableCacheKey(pkg, stableSig, goal)
        val stableTmplKey = stableIntentCacheKey(pkg, stableSig, goal)

        val keyPair = when {
            entries.containsKey(exactKey) -> exactKey to entries[exactKey]!!
            tmplKey != null && entries.containsKey(tmplKey) -> tmplKey to entries[tmplKey]!!
            stableKey != null && entries.containsKey(stableKey) -> stableKey to entries[stableKey]!!
            stableTmplKey != null && entries.containsKey(stableTmplKey) -> stableTmplKey to entries[stableTmplKey]!!
            else -> return null
        }
        val (key, entry) = keyPair
        if (isTransientNavTarget(entry.label, entry.resId) ||
            !isSafeToCache(goal, entry.label, entry.resId, sensitive = false, iconHash = entry.iconHash)
        ) {
            entries.remove(key)
            dirty = true
            return null
        }
        // Require at least 2 verified outcomes before autonomous replay when requested by engine.
        if (requireVerifiedTrust && entry.trust < MIN_TRUST_FOR_AUTO_REPLAY) return null
        // Auto-demote chronic misfires if failure rate grows high after multiple attempts
        if (requireVerifiedTrust && entry.failCount >= 3 && entry.failCount >= entry.hitCount) return null
        // Auto re-verify if the target app updated since this entry was learned.
        if (appVersion > 0L && entry.appVersion > 0L && entry.appVersion != appVersion) return null

        val chosen = resolveCandidate(entry, elements, liveIconHashes) ?: return null
        if (isTransientNavTarget(chosen.label, chosen.resId)) {
            entries.remove(key)
            dirty = true
            return null
        }

        // Prevent re-clicking Search icon when an active/open search input is already on screen.
        val isSearchEntry = entry.label.contains("search", ignoreCase = true) ||
            entry.resId.contains("search", ignoreCase = true) ||
            chosen.label.contains("search", ignoreCase = true)
        if (isSearchEntry && chosen.kind == "button" && ZeroLlmAntiLoop.hasOpenSearchInput(elements)) {
            return null
        }

        // Robust multi-step anti-repeat guard (ignores reflection notes, checks both word-bounded ID and label).
        if (ZeroLlmAntiLoop.wasRecentlyTapped(chosen.id, chosen.label.ifBlank { entry.resId }, recentHistory, windowEntries = 12)) {
            return null
        }

        val tag = when (key) {
            tmplKey -> "ActionCache T"
            stableKey, stableTmplKey -> "ActionCache S"
            else -> "ActionCache"
        }
        return AgentAction(
            action = if (entry.actionKind == "long_press") "long_press" else "tap",
            x = chosen.cx,
            y = chosen.cy,
            targetId = chosen.id,
            reason = "⚡ $tag: ${chosen.label.ifBlank { entry.resId }.ifBlank { "icon" }.take(26)}",
            confidence = if (entry.trust >= MIN_TRUST_FOR_AUTO_REPLAY) 0.96 else 0.92
        )
    }

    /** Returns the expected post-action outcome saved for a cache key (used for self-healing verification). */
    @Synchronized fun expectedOutcomeFor(
        pkg: String,
        screenSig: String,
        goal: String,
        stableSig: String = ""
    ): String {
        val candidates = listOfNotNull(
            cacheKey(pkg, screenSig, goal),
            intentCacheKey(pkg, screenSig, goal),
            stableCacheKey(pkg, stableSig, goal),
            stableIntentCacheKey(pkg, stableSig, goal)
        )
        return candidates.firstNotNullOfOrNull { entries[it]?.expectedOutcome?.takeIf { o -> o.isNotBlank() } }.orEmpty()
    }

    /** Verifies a fired cache entry against the actual post-tap outcome; penalizes immediately on mismatch. */
    @Synchronized fun verifyOutcome(
        pkg: String,
        screenSig: String,
        goal: String,
        actualOutcome: String,
        uiChanged: Boolean,
        stableSig: String = ""
    ): Boolean {
        val expected = expectedOutcomeFor(pkg, screenSig, goal, stableSig)
        val ok = ActionCacheScreenFingerprint.outcomeMatches(expected, actualOutcome, uiChanged)
        if (!ok) {
            recordFailure(pkg, screenSig, goal, stableSig)
        }
        return ok
    }

    @Synchronized fun invalidate(pkg: String, screenSig: String, goal: String) {
        if (entries.remove(cacheKey(pkg, screenSig, goal)) != null) {
            dirty = true
        }
        intentCacheKey(pkg, screenSig, goal)?.let { tmplKey ->
            if (entries.remove(tmplKey) != null) dirty = true
        }
    }

    @Synchronized fun recordFailure(pkg: String, screenSig: String, goal: String, stableSig: String = "") {
        fun penalize(k: String) {
            val prev = entries[k] ?: return
            val nextTrust = prev.trust - 1
            if (nextTrust <= 0) entries.remove(k)
            else entries[k] = prev.copy(trust = nextTrust, failCount = prev.failCount + 1)
            dirty = true
        }
        penalize(cacheKey(pkg, screenSig, goal))
        intentCacheKey(pkg, screenSig, goal)?.let { penalize(it) }
        stableCacheKey(pkg, stableSig, goal)?.let { penalize(it) }
        stableIntentCacheKey(pkg, stableSig, goal)?.let { penalize(it) }
    }

    @Synchronized fun stats(): CacheStats {
        var verified = 0
        var icons = 0
        var hits = 0
        var fails = 0
        for (e in entries.values) {
            if (e.trust >= MIN_TRUST_FOR_AUTO_REPLAY) verified++
            if (e.iconHash.length == 16) icons++
            hits += e.hitCount
            fails += e.failCount
        }
        return CacheStats(entries.size, verified, icons, hits, fails)
    }

    @Synchronized fun encodeJson(): String = buildString {
        append("{\"entries\":[")
        entries.values.forEachIndexed { idx, e ->
            if (idx > 0) append(',')
            append("{\"key\":\"").append(esc(e.key)).append('"')
            append(",\"pkg\":\"").append(esc(e.pkg)).append('"')
            append(",\"res\":\"").append(esc(e.resId)).append('"')
            append(",\"label\":\"").append(esc(e.label)).append('"')
            append(",\"x\":").append(e.x)
            append(",\"y\":").append(e.y)
            append(",\"hits\":").append(e.hitCount)
            append(",\"ts\":").append(e.lastUsedMs)
            if (e.zone.isNotBlank()) append(",\"zone\":\"").append(esc(e.zone)).append('"')
            if (e.iconHash.isNotBlank()) append(",\"hash\":\"").append(esc(e.iconHash)).append('"')
            if (e.appVersion > 0L) append(",\"ver\":").append(e.appVersion)
            append(",\"trust\":").append(e.trust)
            if (e.context.isNotBlank()) append(",\"ctx\":\"").append(esc(e.context)).append('"')
            if (e.expectedOutcome.isNotBlank()) append(",\"out\":\"").append(esc(e.expectedOutcome)).append('"')
            if (e.failCount > 0) append(",\"fails\":").append(e.failCount)
            if (e.stableSig.isNotBlank()) append(",\"ssig\":\"").append(esc(e.stableSig)).append('"')
            if (e.actionKind != "tap") append(",\"act\":\"").append(esc(e.actionKind)).append('"')
            append('}')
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
                            val pkg = ActionParser.stringField(obj, "pkg").orEmpty()
                            val res = ActionParser.stringField(obj, "res").orEmpty()
                            val label = ActionParser.stringField(obj, "label").orEmpty()
                            val x = ActionParser.intField(obj, "x") ?: -1
                            val y = ActionParser.intField(obj, "y") ?: -1
                            val hits = (ActionParser.intField(obj, "hits") ?: 1).coerceAtLeast(1)
                            val ts = ActionParser.doubleField(obj, "ts")?.toLong() ?: System.currentTimeMillis()
                            val zone = ActionParser.stringField(obj, "zone").orEmpty()
                            val hash = ActionParser.stringField(obj, "hash").orEmpty()
                            val ver = ActionParser.doubleField(obj, "ver")?.toLong()?.coerceAtLeast(0L) ?: 0L
                            val trust = (ActionParser.intField(obj, "trust") ?: 1).coerceIn(1, 10)
                            val ctx = ActionParser.stringField(obj, "ctx").orEmpty()
                            val out = ActionParser.stringField(obj, "out").orEmpty()
                            val fails = (ActionParser.intField(obj, "fails") ?: 0).coerceAtLeast(0)
                            val ssig = ActionParser.stringField(obj, "ssig").orEmpty()
                            val act = ActionParser.stringField(obj, "act").orEmpty().ifBlank { "tap" }
                            val goalPart = key.substringAfterLast('|', "")
                            if (key.isNotBlank() && pkg.isNotBlank() && x in 0..1000 && y in 0..1000 &&
                                !isTransientNavTarget(label, res) &&
                                isSafeToCache(goalPart, label, res, sensitive = false, iconHash = hash)
                            ) {
                                entries[key] = Entry(
                                    key, pkg, res, label.take(80), x, y, hits, ts,
                                    zone = zone.ifBlank { ActionCacheScreenFingerprint.zoneOf(x, y) },
                                    iconHash = hash,
                                    appVersion = ver,
                                    trust = trust,
                                    context = ctx.take(48),
                                    expectedOutcome = out.take(24),
                                    failCount = fails,
                                    stableSig = ssig.take(200),
                                    actionKind = if (act == "long_press") "long_press" else "tap"
                                )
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

    @Synchronized fun loadOnce(file: java.io.File) {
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

    @Synchronized fun saveIfDirty(file: java.io.File) {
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

    private fun dxDySq(x1: Int, y1: Int, x2: Int, y2: Int): Int {
        val dx = x1 - x2
        val dy = y1 - y2
        return dx * dx + dy * dy
    }
}

/** Speed-tuning helper for low-latency Gemini thinking disable & safe pre-warm URLs. */
object SkydiveLatencyPolicy {
    /**
     * Returns `"none"` ONLY for fast Gemini 2.5 Flash / Flash-Lite OpenAI-compat models
     * so thinking overhead drops to ~0ms on UI automation steps without breaking Pro or
     * third-party OpenAI-compat endpoints.
     */
    fun fastReasoningEffort(baseUrl: String, model: String): String? {
        val urlLow = baseUrl.trim().lowercase()
        val modelLow = model.trim().lowercase()
        val isExplicitDeep = "deep-think" in modelLow || "extended-thinking" in modelLow ||
            Regex("""(^|[-/])pro($|[-:])""").containsMatchIn(modelLow)
        if (isExplicitDeep) return null
        return when {
            "generativelanguage.googleapis.com" in urlLow -> {
                if ("2.5-flash" in modelLow || "flash-lite" in modelLow ||
                    "gemini-3" in modelLow || "gemini-4" in modelLow ||
                    "helium" in modelLow || "robotics-er" in modelLow
                ) "none" else null
            }
            "api.groq.com" in urlLow -> {
                if ("qwen3" in modelLow) "none" else null
            }
            "openrouter.ai" in urlLow -> {
                if ("gemini-2.5-flash" in modelLow || "flash-lite" in modelLow ||
                    "gemini-3" in modelLow || "qwen3" in modelLow
                ) "none" else null
            }
            else -> null
        }
    }

    /** Extract distinct HTTPS origins to pre-warm DNS/TCP/TLS before step 1. */
    fun prewarmOrigins(baseUrls: Collection<String>, maxOrigins: Int = 3): List<String> =
        baseUrls.mapNotNull { raw ->
            val clean = raw.trim()
            if (!clean.startsWith("https://", ignoreCase = true)) return@mapNotNull null
            val schemeEnd = clean.indexOf("://") + 3
            val hostEnd = clean.indexOf('/', schemeEnd).takeIf { it > schemeEnd } ?: clean.length
            clean.substring(0, hostEnd)
        }.distinct().take(maxOrigins)

    /**
     * Avoid forcing 1280px high-detail JPEGs unconditionally on Step 1 when Token-Saver is on
     * and the screen isn't dense or tiny — 720px cuts vision upload/TTFT latency significantly.
     */
    fun shouldUseMaxDetailShot(
        tokenSaverEnabled: Boolean,
        isStuck: Boolean,
        lastNoChange: Boolean,
        usedPlanner: Boolean,
        denseOrTinyScreen: Boolean
    ): Boolean = !tokenSaverEnabled || isStuck || lastNoChange || usedPlanner || denseOrTinyScreen

    /**
     * Allow ultra-fast Groq LPU (~0.4-0.8s) on compressed text-only Accessibility Trees up to ~9,000 chars
     * (~2,400 tokens) instead of disqualifying normal 4,500-9,000 char screens with skill blocks.
     */
    fun shouldPreferFastGroqForText(
        hasImage: Boolean,
        estimatedChars: Int,
        lastNoChange: Boolean,
        isStuck: Boolean
    ): Boolean = !hasImage && estimatedChars <= 9_000 && !lastNoChange && !isStuck

    /**
     * When a full Vision screenshot is already being sent to the main Worker/Planner model,
     * avoid stalling the step with a second synchronous Sprite Strip Vision LLM call unless recovery is needed.
     */
    fun shouldRunBlockingSpriteProbeOnVisionStep(
        isStuck: Boolean,
        lastNoChange: Boolean
    ): Boolean = isStuck || lastNoChange
}

/** Snapshot handed off from step N's post-action settle to step N+1 to avoid redundant A11y tree dumps. */
data class HandedOffScreen(
    val pkg: String,
    val elements: List<ScreenElement>,
    val screenSig: String,
    val uiSeq: Long,
    val kbOpen: Boolean,
    val kbTop: Int
) {
    fun isReusable(livePkg: String, liveSeq: Long, steeringPending: Boolean): Boolean =
        !steeringPending &&
            elements.isNotEmpty() &&
            pkg.isNotBlank() &&
            pkg == livePkg &&
            uiSeq == liveSeq
}

/** Safety and rollback guard for pipelined speculative pre-planning (never blinds-clicks!). */
object SpeculativePrefetchPolicy {
    private val blockedPkgRe = Regex(
        """(?i)(bkash|nagad|rocket|upay|cellfin|paypal|revolut|wise|wallet|bank|paytm|phonepe|paisa|gpay|authenticator|password|bitwarden|1password|keepass)"""
    )

    fun isSensitivePackage(pkg: String): Boolean = blockedPkgRe.containsMatchIn(pkg)

    fun canPrefetch(
        actionOk: Boolean,
        actionChanged: Boolean,
        stepSensitive: Boolean,
        hasFollowUps: Boolean,
        steeringPending: Boolean,
        isStuck: Boolean,
        trackingCount: Boolean,
        richTree: Boolean,
        contentApp: Boolean,
        afterPkg: String,
        afterElements: List<ScreenElement>
    ): Boolean {
        if (!actionOk || !actionChanged || stepSensitive || hasFollowUps || steeringPending) return false
        if (isStuck || trackingCount || !richTree || contentApp) return false
        if (afterPkg.isBlank() || afterElements.isEmpty()) return false
        if (blockedPkgRe.containsMatchIn(afterPkg)) return false
        if (afterElements.any { it.state.contains("password", ignoreCase = true) }) return false
        return true
    }

    /** Exact rollback guard: rejects prefetched plan if package, UI signature, or event seq drifted. */
    fun canReuse(
        prefetchPkg: String,
        prefetchSig: String,
        prefetchSeq: Long,
        livePkg: String,
        liveSig: String,
        liveSeq: Long,
        steeringPending: Boolean
    ): Boolean {
        if (steeringPending || prefetchPkg.isBlank() || prefetchSig.isBlank()) return false
        return prefetchPkg == livePkg && prefetchSig == liveSig && prefetchSeq == liveSeq
    }
}

/** Holds one cancellable in-flight speculative preparation/LLM result for step N+1. */
class SpeculativePrefetcher<T> {
    private class Slot<T>(
        val pkg: String,
        val screenSig: String,
        val uiSeq: Long,
        val latch: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(1)
    ) {
        @Volatile var value: T? = null
        @Volatile var cancelled: Boolean = false
        @Volatile var elapsedMs: Long = 0L
    }

    @Volatile private var activeSlot: Slot<T>? = null

    fun start(
        pkg: String,
        screenSig: String,
        uiSeq: Long,
        work: (isCancelled: () -> Boolean) -> T?
    ) {
        cancel()
        val slot = Slot<T>(pkg, screenSig, uiSeq)
        activeSlot = slot
        val startedAt = System.currentTimeMillis()
        Thread({
            try {
                if (!slot.cancelled) {
                    val res = work { slot.cancelled }
                    if (!slot.cancelled) {
                        slot.value = res
                        slot.elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    }
                }
            } catch (_: Exception) {
                // Speculative failures are silently discarded; main loop re-plans cleanly.
            } finally {
                slot.latch.countDown()
            }
        }, "divepilot-prefetch").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Takes the prefetched value only when its screen state matches the live screen exactly.
     * Returns null immediately on any mismatch (rollback guard) or timeout.
     */
    fun takeMatching(
        livePkg: String,
        liveSig: String,
        liveSeq: Long,
        steeringPending: Boolean,
        waitMs: Long = 1800L
    ): Pair<T, Long>? {
        val slot = activeSlot ?: return null
        if (!SpeculativePrefetchPolicy.canReuse(
                prefetchPkg = slot.pkg,
                prefetchSig = slot.screenSig,
                prefetchSeq = slot.uiSeq,
                livePkg = livePkg,
                liveSig = liveSig,
                liveSeq = liveSeq,
                steeringPending = steeringPending
            )
        ) {
            cancel()
            return null
        }
        return try {
            val done = slot.latch.await(waitMs.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS)
            val result = if (done && !slot.cancelled) slot.value else null
            activeSlot = null
            if (result != null) result to slot.elapsedMs else null
        } catch (_: InterruptedException) {
            cancel()
            null
        }
    }

    fun cancel() {
        activeSlot?.let {
            it.cancelled = true
            it.value = null
            it.latch.countDown()
        }
        activeSlot = null
    }
}

/**
 * Safe auto-promotion store (LLM -> 0-LLM Tier-0):
 * Once a non-sensitive tap for `(pkg, normalizedGoal)` succeeds 2 consecutive times on the
 * exact same `resId` or exact `label` (across any screen layout), it promotes to a layout-
 * independent Tier-0 shortcut. Any failure immediately quarantines the entry so stale rules
 * never cause repeated misclicks.
 */
object AutoTier0Store {
    const val PROMOTE_AFTER_SUCCESSES = 2
    private const val MAX_ENTRIES = 120

    data class Rule(
        val key: String,
        val pkg: String,
        val goalNorm: String,
        val resId: String,
        val label: String,
        val successes: Int = 1,
        val quarantined: Boolean = false,
        val updatedAtMs: Long = 0L
    ) {
        val promoted: Boolean get() = !quarantined && successes >= PROMOTE_AFTER_SUCCESSES
    }

    private val entries = LinkedHashMap<String, Rule>()
    private var dirty = false
    private var loadedPath: String? = null

    private fun normGoal(goal: String): String =
        goal.trim().lowercase().replace(Regex("""\s+"""), " ").take(96)

    private fun keyOf(pkg: String, goalNorm: String): String =
        "${pkg.trim().lowercase()}|$goalNorm"

    private fun isSafeTarget(pkg: String, goal: String, resId: String, label: String, sensitive: Boolean): Boolean {
        if (sensitive) return false
        if (pkg.isBlank() || SpeculativePrefetchPolicy.isSensitivePackage(pkg)) return false
        if (resId.isBlank() && label.trim().length < 2) return false
        if (SkydiveActionCache.isTransientNavTarget(label, resId)) return false
        return SkydiveActionCache.isSafeToCache(goal, label, resId, sensitive = false)
    }

    @Synchronized fun recordSuccess(
        pkg: String,
        goal: String,
        resId: String,
        label: String,
        sensitive: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanGoal = normGoal(goal)
        val cleanRes = resId.trim()
        val cleanLabel = label.trim().take(80)
        if (!isSafeTarget(pkg, cleanGoal, cleanRes, cleanLabel, sensitive)) return false
        val k = keyOf(pkg, cleanGoal)
        val prev = entries[k]
        val matchesPrev = prev != null && !prev.quarantined && (
            (cleanRes.isNotBlank() && prev.resId.equals(cleanRes, ignoreCase = true)) ||
                (cleanRes.isBlank() && prev.resId.isBlank() && prev.label.equals(cleanLabel, ignoreCase = true))
            )
        val nextCount = if (matchesPrev) (prev!!.successes + 1).coerceAtMost(20) else 1
        val rule = Rule(
            key = k,
            pkg = pkg.trim().lowercase(),
            goalNorm = cleanGoal,
            resId = cleanRes,
            label = cleanLabel,
            successes = nextCount,
            quarantined = false,
            updatedAtMs = nowMs
        )
        entries.remove(k)
        entries[k] = rule
        while (entries.size > MAX_ENTRIES) {
            val first = entries.keys.firstOrNull() ?: break
            entries.remove(first)
        }
        dirty = true
        return rule.promoted
    }

    @Synchronized fun recordFailure(pkg: String, goal: String, nowMs: Long = System.currentTimeMillis()) {
        val k = keyOf(pkg, normGoal(goal))
        val prev = entries[k] ?: return
        entries[k] = prev.copy(quarantined = true, successes = 0, updatedAtMs = nowMs)
        dirty = true
    }

    @Synchronized fun lookup(
        pkg: String,
        goal: String,
        liveElements: List<ScreenElement>,
        recentHistory: List<String> = emptyList()
    ): AgentAction? {
        if (pkg.isBlank() || SpeculativePrefetchPolicy.isSensitivePackage(pkg)) return null
        val rule = entries[keyOf(pkg, normGoal(goal))] ?: return null
        if (!rule.promoted) return null
        if (!isSafeTarget(pkg, rule.goalNorm, rule.resId, rule.label, sensitive = false)) return null

        val safeLive = liveElements.filter {
            !it.state.contains("password", ignoreCase = true) &&
                !it.state.contains("disabled", ignoreCase = true) &&
                it.cx in 1..999 && it.cy in 1..999
        }
        val matches = if (rule.resId.isNotBlank()) {
            val byRes = safeLive.filter { it.resId.equals(rule.resId, ignoreCase = true) }
            if (byRes.size == 1) byRes else emptyList()
        } else {
            val byLabel = safeLive.filter {
                it.label.trim().equals(rule.label, ignoreCase = true) &&
                    (it.kind == "button" || it.kind == "item" || it.kind == "tab")
            }
            if (byLabel.size == 1) byLabel else emptyList()
        }
        val target = matches.singleOrNull() ?: return null
        if (SkydiveActionCache.isTransientNavTarget(target.label, target.resId)) return null
        val isSearchRule = rule.label.contains("search", ignoreCase = true) ||
            rule.resId.contains("search", ignoreCase = true)
        if (isSearchRule && target.kind == "button" && ZeroLlmAntiLoop.hasOpenSearchInput(liveElements)) {
            return null
        }
        if (ZeroLlmAntiLoop.wasRecentlyTapped(target.id, rule.label.ifBlank { target.label }, recentHistory, windowEntries = 12)) {
            return null
        }
        return AgentAction(
            action = "tap",
            x = target.cx,
            y = target.cy,
            targetId = target.id,
            reason = "⚡ AutoTier0 (${rule.label.ifBlank { rule.resId }.take(20)})",
            sensitive = false
        )
    }

    @Synchronized fun encodeJson(): String {
        val sb = StringBuilder("[")
        var first = true
        for (e in entries.values) {
            if (!e.promoted) continue
            if (!first) sb.append(',')
            first = false
            sb.append('{')
                .append("\"pkg\":\"").append(esc(e.pkg)).append("\",")
                .append("\"goal\":\"").append(esc(e.goalNorm)).append("\",")
                .append("\"res\":\"").append(esc(e.resId)).append("\",")
                .append("\"label\":\"").append(esc(e.label)).append("\",")
                .append("\"ok\":").append(e.successes).append(',')
                .append("\"ts\":").append(e.updatedAtMs)
                .append('}')
        }
        return sb.append(']').toString()
    }

    @Synchronized fun decodeAndMerge(raw: String): Int {
        if (raw.isBlank() || raw.length > 192_000) return 0
        var loaded = 0
        val objRe = Regex("""\{[^{}]+\}""")
        val strRe = { key: String, obj: String ->
            Regex(""""$key"\s*:\s*"((?:\\.|[^"\\])*)"""").find(obj)?.groupValues?.get(1)
                ?.replace("\\\"", "\"")?.replace("\\\\", "\\").orEmpty()
        }
        val numRe = { key: String, obj: String ->
            Regex(""""$key"\s*:\s*(\d+)""").find(obj)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }
        for (m in objRe.findAll(raw)) {
            val obj = m.value
            val pkg = strRe("pkg", obj)
            val goal = normGoal(strRe("goal", obj))
            val res = strRe("res", obj)
            val label = strRe("label", obj)
            val okCount = numRe("ok", obj).toInt().coerceIn(0, 20)
            val ts = numRe("ts", obj)
            if (okCount >= PROMOTE_AFTER_SUCCESSES && isSafeTarget(pkg, goal, res, label, sensitive = false)) {
                val k = keyOf(pkg, goal)
                entries[k] = Rule(k, pkg, goal, res, label.take(80), okCount, false, ts)
                loaded++
            }
        }
        while (entries.size > MAX_ENTRIES) {
            val first = entries.keys.firstOrNull() ?: break
            entries.remove(first)
        }
        return loaded
    }

    @Synchronized fun loadOnce(file: java.io.File) {
        val path = file.absolutePath
        if (loadedPath == path) return
        loadedPath = path
        try {
            if (file.isFile && file.length() in 2..(192 * 1024L)) {
                decodeAndMerge(file.readText())
                dirty = false
            }
        } catch (_: Exception) {}
    }

    @Synchronized fun saveIfDirty(file: java.io.File) {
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

    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
}

/**
 * Per-app execution policy inspired by Buddy:
 * - TRUST: skips slow cloud risk checks on verified benign apps for sub-second taps
 *   (hard SafetyGate / password / sensitive-package checks ALWAYS remain active!).
 * - SMART: default balanced mode (cloud risk check on ambiguous actions).
 * - HARD: requires explicit user approval for every tap/type in that app.
 * Banking/wallet/password apps can NEVER be set to TRUST.
 */
enum class AppPolicyMode(val labelBn: String) {
    TRUST("Trust (দ্রুত)"),
    SMART("Smart (ভারসাম্য)"),
    HARD("Hard (কঠোর)")
}

object AppPolicyStore {
    private val modes = LinkedHashMap<String, AppPolicyMode>()
    private var dirty = false
    private var loadedPath: String? = null

    private fun normPkg(pkg: String): String = pkg.trim().lowercase()

    @Synchronized fun modeFor(pkg: String): AppPolicyMode {
        val clean = normPkg(pkg)
        if (clean.isBlank()) return AppPolicyMode.SMART
        val stored = modes[clean] ?: return AppPolicyMode.SMART
        if (stored == AppPolicyMode.TRUST && SpeculativePrefetchPolicy.isSensitivePackage(clean)) {
            return AppPolicyMode.HARD
        }
        return stored
    }

    @Synchronized fun setMode(pkg: String, mode: AppPolicyMode): AppPolicyMode {
        val clean = normPkg(pkg)
        if (clean.isBlank()) return AppPolicyMode.SMART
        val effective = if (mode == AppPolicyMode.TRUST && SpeculativePrefetchPolicy.isSensitivePackage(clean)) {
            AppPolicyMode.HARD
        } else mode
        if (effective == AppPolicyMode.SMART) {
            modes.remove(clean)
        } else {
            modes[clean] = effective
        }
        dirty = true
        return effective
    }

    @Synchronized fun cycleMode(pkg: String): AppPolicyMode {
        val clean = normPkg(pkg)
        val cur = modeFor(clean)
        val next = if (SpeculativePrefetchPolicy.isSensitivePackage(clean)) {
            if (cur == AppPolicyMode.HARD) AppPolicyMode.SMART else AppPolicyMode.HARD
        } else {
            when (cur) {
                AppPolicyMode.SMART -> AppPolicyMode.TRUST
                AppPolicyMode.TRUST -> AppPolicyMode.HARD
                AppPolicyMode.HARD -> AppPolicyMode.SMART
            }
        }
        return setMode(clean, next)
    }

    fun shouldSkipCloudSafetyCheck(pkg: String): Boolean =
        modeFor(pkg) == AppPolicyMode.TRUST && !SpeculativePrefetchPolicy.isSensitivePackage(pkg)

    fun requiresEveryTapApproval(pkg: String): Boolean =
        modeFor(pkg) == AppPolicyMode.HARD

    @Synchronized fun encodeJson(): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in modes) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(k.replace("\"", "")).append("\":\"").append(v.name).append('"')
        }
        return sb.append('}').toString()
    }

    @Synchronized fun decodeAndMerge(raw: String): Int {
        if (raw.isBlank() || raw.length > 64_000) return 0
        var count = 0
        val pairRe = Regex("\"([^\"]+)\"\\s*:\\s*\"(TRUST|SMART|HARD)\"")
        for (m in pairRe.findAll(raw)) {
            val pkg = normPkg(m.groupValues[1])
            val mode = try { AppPolicyMode.valueOf(m.groupValues[2]) } catch (_: Exception) { continue }
            val effective = if (mode == AppPolicyMode.TRUST && SpeculativePrefetchPolicy.isSensitivePackage(pkg)) {
                AppPolicyMode.HARD
            } else mode
            if (effective != AppPolicyMode.SMART && pkg.isNotBlank()) {
                modes[pkg] = effective
                count++
            }
        }
        return count
    }

    @Synchronized fun loadOnce(file: java.io.File) {
        val path = file.absolutePath
        if (loadedPath == path) return
        loadedPath = path
        try {
            if (file.isFile && file.length() in 2..(64 * 1024L)) {
                decodeAndMerge(file.readText())
                dirty = false
            }
        } catch (_: Exception) {}
    }

    @Synchronized fun saveIfDirty(file: java.io.File) {
        if (!dirty) return
        try {
            file.writeText(encodeJson())
            dirty = false
        } catch (_: Exception) {}
    }

    @Synchronized fun clear() {
        modes.clear()
        dirty = false
        loadedPath = null
    }
}

/**
 * Compact local user memory inspired by JARVIS (`USER.md` concept, zero cloud upload):
 * Tracks tiny non-sensitive app preferences & frequent target affinities (< 160 chars) so
 * Worker/Planner clicks the right target on the first try without asking repeat questions.
 */
object UserMemoryStore {
    private const val MAX_ITEMS = 36
    private const val MAX_PROMPT_CHARS = 155
    private val secretWordRe = Regex("""(?i)(password|passwd|pin|otp|cvv|card|secret|token|nid|passport|bank|bkash|nagad|rocket|wallet|pay|transfer|send\s+money)""")
    private val longDigitsRe = Regex("""\d{7,}""")
    private val prefs = LinkedHashMap<String, String>()
    private var dirty = false
    private var loadedPath: String? = null

    private fun isSafeEntry(key: String, value: String): Boolean {
        val k = key.trim()
        val v = value.trim()
        if (k.length < 2 || v.length < 2) return false
        if (secretWordRe.containsMatchIn(k) || secretWordRe.containsMatchIn(v)) return false
        if (longDigitsRe.containsMatchIn(v)) return false
        return SkydiveActionCache.isSafeToCache("$k $v", v, k, sensitive = false) &&
            !SpeculativePrefetchPolicy.isSensitivePackage(v)
    }

    @Synchronized fun remember(key: String, value: String): Boolean {
        val k = key.trim().lowercase().take(32)
        val v = value.trim().take(48)
        if (!isSafeEntry(k, v)) return false
        if (prefs[k] == v) return true
        prefs.remove(k)
        prefs[k] = v
        while (prefs.size > MAX_ITEMS) {
            val evictKey = prefs.keys.firstOrNull { it.startsWith("top_") } ?: prefs.keys.firstOrNull() ?: break
            prefs.remove(evictKey)
        }
        dirty = true
        return true
    }

    /** Records safe per-app top successful action label to bias first-try accuracy. */
    @Synchronized fun recordAppAffinity(pkg: String, label: String, sensitive: Boolean) {
        if (sensitive || pkg.isBlank() || SpeculativePrefetchPolicy.isSensitivePackage(pkg)) return
        val shortPkg = pkg.substringAfterLast('.').trim().lowercase().take(20)
        val cleanLabel = label.trim().take(32)
        if (shortPkg.length < 2 || cleanLabel.length < 2) return
        remember("top_$shortPkg", cleanLabel)
    }

    @Synchronized fun expandAliases(goal: String): Pair<String, String> =
        PersonalMemoryParser.matchAliasesInGoal(goal, prefs)

    @Synchronized fun aliasPromptBlock(goal: String): String {
        val (hint, _) = PersonalMemoryParser.matchAliasesInGoal(goal, prefs)
        return if (hint.isBlank()) "" else hint.take(MAX_PROMPT_CHARS) + "\n"
    }

    @Synchronized fun prefsSnapshot(): Map<String, String> = LinkedHashMap(prefs)

    @Synchronized fun promptBlock(activePkg: String = ""): String {
        if (prefs.isEmpty()) return ""
        val shortPkg = activePkg.substringAfterLast('.').trim().lowercase()
        val ordered = prefs.entries
            .filter { (k, _) -> !k.startsWith("alias:") }
            .sortedByDescending { (k, _) ->
                when {
                    shortPkg.isNotBlank() && k == "top_$shortPkg" -> 3
                    k.startsWith("pref_") -> 2
                    !k.startsWith("top_") -> 1
                    else -> 0
                }
            }
        val sb = StringBuilder("UserPrefs: ")
        var added = 0
        for ((k, v) in ordered) {
            val piece = "$k=$v"
            if (sb.length + piece.length + 2 > MAX_PROMPT_CHARS) break
            if (added > 0) sb.append("; ")
            sb.append(piece)
            added++
            if (added >= 5) break
        }
        return if (added > 0) sb.append('\n').toString() else ""
    }

    @Synchronized fun encodeJson(): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in prefs) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(esc(k)).append("\":\"").append(esc(v)).append('"')
        }
        return sb.append('}').toString()
    }

    @Synchronized fun decodeAndMerge(raw: String): Int {
        if (raw.isBlank() || raw.length > 64_000) return 0
        var loaded = 0
        val pairRe = Regex("\"((?:\\\\.|[^\"\\\\])+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])+)\"")
        for (m in pairRe.findAll(raw)) {
            val k = m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
            val v = m.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\")
            if (isSafeEntry(k, v)) {
                prefs[k.take(32)] = v.take(48)
                loaded++
            }
        }
        while (prefs.size > MAX_ITEMS) {
            val first = prefs.keys.firstOrNull() ?: break
            prefs.remove(first)
        }
        return loaded
    }

    @Synchronized fun loadOnce(file: java.io.File) {
        val path = file.absolutePath
        if (loadedPath == path) return
        loadedPath = path
        try {
            if (file.isFile && file.length() in 2..(64 * 1024L)) {
                decodeAndMerge(file.readText())
                dirty = false
            }
        } catch (_: Exception) {}
    }

    @Synchronized fun saveIfDirty(file: java.io.File) {
        if (!dirty) return
        try {
            file.writeText(encodeJson())
            dirty = false
        } catch (_: Exception) {}
    }

    @Synchronized fun clear() {
        prefs.clear()
        dirty = false
        loadedPath = null
    }

    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
}

/**
 * Pure JVM-testable Universal Page-Wide Batch Click Sweeper.
 * Once a repetitive/list button tap is verified (e.g. Facebook "Add friend", Instagram "Follow",
 * YouTube "Subscribe", post "Like", or explicit "this page all ..." goal) and there is NO per-row
 * profile-filtering condition, sweeps all visible matching buttons on screen at 0 extra LLM calls
 * without confusing neighboring buttons like "Follow" or "Cancel", then safely triggers page scrolls.
 */
object PageBatchSweeper {
    enum class SweepRole {
        ADD_FRIEND,
        FOLLOW,
        LIKE,
        SUBSCRIBE,
        GENERIC_BUTTON
    }

    data class SweepSeed(
        val role: SweepRole,
        val pkg: String,
        val targetLabel: String,
        val targetResId: String = "",
        val allowAutoScroll: Boolean = true
    )

    private val rowFilterRe = Regex(
        """(?i)\b(only|whose|who\s+(?:live|have|work|study|are)|living\s+in|lives\s+in|from\s+[a-z]{3,}|mutual|verified|followers|following|bio|open\s+profile|check\s+profile)\b|যাদের|যার|শুধু|কেবল|ঢাকায়|ঢাকায়|বাসা|থাকে|পড়ে|পড়ে|মিউচুয়াল|মিউচুয়াল|ভেরিফায়েড|ভেরিফাইড|প্রোফাইল\s*দেখে|চেক\s*করে|দেখে\s*দেখে"""
    )
    private val currentPageOnlyRe = Regex(
        """(?i)\b(this\s+page|current\s+page|this\s+screen|all\s+visible|all\s+on\s+page|every\s+visible|add\s+all|follow\s+all|like\s+all|subscribe\s+all)\b|এই\s*পেজ(?:ে|ের)|এই\s*স্ক্রিন(?:ে|ের)|এখনকার\s*সব|সামনে\s*যত|সবগুলোতে|সবগুলোয়|সবগুলো|সব\s*বাটনে|সবাইকে|সবাইরে|একবারে\s*সব|একসাথে\s*সব"""
    )
    private val blockedButtonWords = listOf(
        "delete", "remove", "block", "report", "pay", "payment", "buy", "purchase", "order",
        "send money", "transfer", "uninstall", "logout", "sign out", "cancel", "requested",
        "unfollow", "unlike", "unsubscribe", "following", "subscribed", "liked", "unfriend",
        "decline", "password", "otp", "pin", "টাকা", "পেমেন্ট", "মুছ", "ডিলিট", "বাতিল", "ব্লক"
    )
    private val popupAlertPhrases = listOf(
        "limit reached", "temporarily blocked", "you can't use this feature", "try again later",
        "suspicious activity", "verify your identity", "security check", "captcha",
        "account suspended", "action blocked", "limit exceeded", "সীমা শেষ", "আবার চেষ্টা করুন", "যাচাই করুন"
    )
    private val endOfResultsPhrases = listOf(
        "end of results", "no more results", "no results found", "that's all for now",
        "আর কোনো ফলাফল নেই", "ফলাফল শেষ"
    )
    private val inlineSplitRe = Regex("""\s*[·•|\n—–]\s*""")
    private val nonWordRe = Regex("""[^\p{L}\p{M}\p{N}\s]+""")
    private val wsRe = Regex("""\s+""")

    private fun norm(raw: String): String =
        wsRe.replace(nonWordRe.replace(raw.lowercase(), " "), " ").trim()

    fun hasRowFilterCondition(goal: String): Boolean =
        goal.isNotBlank() && rowFilterRe.containsMatchIn(goal)

    fun isCurrentPageOnlyGoal(goal: String): Boolean =
        goal.isNotBlank() && currentPageOnlyRe.containsMatchIn(goal)

    fun roleFromCounterKind(kind: CounterActionKind): SweepRole? = when (kind) {
        CounterActionKind.ADD_FRIEND -> SweepRole.ADD_FRIEND
        CounterActionKind.FOLLOW -> SweepRole.FOLLOW
        CounterActionKind.LIKE -> SweepRole.LIKE
        CounterActionKind.SUBSCRIBE -> SweepRole.SUBSCRIBE
        else -> null
    }

    fun buildSeedIfEligible(
        goal: String,
        pkg: String,
        counter: TaskProgressCounter,
        tappedAction: AgentAction,
        tappedElement: ScreenElement?,
        tappedLabel: String,
        approveEveryTap: Boolean,
        hasSensitiveOrPassword: Boolean
    ): SweepSeed? {
        if (approveEveryTap || hasSensitiveOrPassword) return null
        if (pkg.isBlank() || SpeculativePrefetchPolicy.isSensitivePackage(pkg)) return null
        if (AppPolicyStore.requiresEveryTapApproval(pkg)) return null
        if (tappedAction.action != "tap" || tappedAction.sensitive) return null
        if (hasRowFilterCondition(goal)) return null

        val effectiveLabel = when {
            tappedElement != null && tappedElement.label.isNotBlank() &&
                hasInlineOrDirectActionToken(tappedElement.label) -> tappedElement.label.trim()
            tappedLabel.isNotBlank() -> tappedLabel.trim()
            else -> tappedElement?.label.orEmpty().trim()
        }
        val effectiveResId = tappedElement?.resId.orEmpty().trim()
        val pageOnly = isCurrentPageOnlyGoal(goal) && !counter.isTracking

        val role: SweepRole = when {
            counter.isTracking -> {
                val spec = counter.spec ?: return null
                if (!counter.matchesTargetAction(tappedAction, effectiveLabel, tappedElement?.context.orEmpty())) {
                    return null
                }
                roleFromCounterKind(spec.kind) ?: return null
            }
            pageOnly -> {
                val low = effectiveLabel.lowercase()
                when {
                    "add friend" in low || "friend request" in low || "অ্যাড ফ্রেন্ড" in low || "এ্যাড ফ্রেন্ড" in low -> SweepRole.ADD_FRIEND
                    "follow" in low && "following" !in low && "unfollow" !in low -> SweepRole.FOLLOW
                    "subscribe" in low && "subscribed" !in low -> SweepRole.SUBSCRIBE
                    "like" in low && "liked" !in low && "unlike" !in low -> SweepRole.LIKE
                    effectiveLabel.length in 2..28 &&
                        !hasBlockedWord(low) &&
                        !SafetyGate.needsApproval(tappedAction, goal, effectiveLabel) -> SweepRole.GENERIC_BUTTON
                    else -> return null
                }
            }
            else -> return null
        }

        // Confirm the tapped button itself passes our strict role matcher before unlocking 0-LLM sweeps.
        if (tappedElement != null) {
            val checkEl = if (tappedElement.label.isBlank() || !hasInlineOrDirectActionToken(tappedElement.label)) {
                tappedElement.copy(label = effectiveLabel)
            } else tappedElement
            if (!matchesRoleInternal(checkEl, role, effectiveLabel, effectiveResId, checkViewport = false)) {
                return null
            }
        }
        return SweepSeed(
            role = role,
            pkg = pkg,
            targetLabel = effectiveLabel,
            targetResId = effectiveResId,
            allowAutoScroll = !pageOnly && counter.isTracking
        )
    }

    private fun extractActionLabel(rawLabel: String): String {
        val segments = rawLabel.trim().split(inlineSplitRe).map { norm(it) }.filter { it.isNotEmpty() }
        return if (segments.size >= 2) {
            segments.lastOrNull { seg ->
                seg in setOf(
                    "add friend", "add", "friend request", "follow", "follow back",
                    "like", "react", "subscribe", "অ্যাড ফ্রেন্ড", "এ্যাড ফ্রেন্ড",
                    "ফ্রেন্ড রিকোয়েস্ট", "ফলো", "লাইক", "সাবস্ক্রাইব"
                ) || seg.startsWith("add friend") || seg.startsWith("follow ")
            } ?: segments.last()
        } else {
            norm(rawLabel)
        }
    }

    private fun hasInlineOrDirectActionToken(rawLabel: String): Boolean {
        val a = extractActionLabel(rawLabel)
        return a == "add friend" || "add friend" in a || "friend request" in a ||
            "অ্যাড ফ্রেন্ড" in a || "এ্যাড ফ্রেন্ড" in a || "ফ্রেন্ড রিকোয়েস্ট" in a ||
            a == "follow" || a == "follow back" || a.startsWith("follow ") ||
            a == "like" || a == "react" || a == "subscribe" ||
            a == "ফলো" || a == "লাইক" || a == "সাবস্ক্রাইব" || a == "add"
    }

    private fun hasBlockedWord(raw: String): Boolean {
        val low = norm(raw)
        if (low.isEmpty()) return false
        return blockedButtonWords.any { bw ->
            if (bw.all { it.code < 128 }) Regex("""(?<![a-z])${Regex.escape(bw)}(?![a-z])""").containsMatchIn(low)
            else bw in low
        }
    }

    fun isInlineActionRow(el: ScreenElement, role: SweepRole): Boolean {
        val raw = el.label.trim()
        if (!inlineSplitRe.containsMatchIn(raw)) return false
        return matchesRoleInternal(el, role, raw, el.resId, checkViewport = false)
    }

    /**
     * Sweep-specific collision guard: still blocks opposite-state/destructive targets (Cancel, Block, Pay, etc.)
     * while preventing false aborts when nodeTextAt(cx, cy) lands on a sibling name/bio text inside a wide
     * inline social row like "Sumaiya Nusrath · Add friend".
     */
    fun isWrongSweepTargetCollision(
        nextEl: ScreenElement,
        actualNodeText: String,
        role: SweepRole
    ): Boolean {
        val actualClean = actualNodeText.trim()
        if (actualClean.isEmpty()) return false
        if (hasBlockedWord(actualClean)) return true
        if (!ClickPrecisionGuard.isWrongTargetCollision(nextEl.label, actualClean)) return false
        val width = nextEl.right - nextEl.left
        if (width >= 360 && isInlineActionRow(nextEl, role)) {
            return false
        }
        return true
    }

    fun hasEndOfResults(elements: List<ScreenElement>): Boolean =
        elements.any { el ->
            val txt = "${el.label} ${el.context}".lowercase()
            endOfResultsPhrases.any { it in txt }
        }

    fun matchesRole(el: ScreenElement, seed: SweepSeed): Boolean =
        matchesRoleInternal(el, seed.role, seed.targetLabel, seed.targetResId, checkViewport = true)

    private fun matchesRoleInternal(
        el: ScreenElement,
        role: SweepRole,
        seedLabel: String,
        seedResId: String,
        checkViewport: Boolean
    ): Boolean {
        if (el.kind != "button") return false
        if (el.state.contains("disabled", ignoreCase = true)) return false
        if (el.state.contains("password", ignoreCase = true)) return false
        if (checkViewport) {
            if (el.cx !in 40..960 || el.cy !in 85..935) return false
            if ((el.bottom - el.top) < 14 || (el.right - el.left) < 24) return false
        }
        val rawLabel = el.label.trim()
        // Facebook/social rows often combine name + action in one node ("Tanvir Islam · Add friend").
        // Check the trailing action segment so names/bios containing words like "Message" or "Cancel"
        // never suppress a real Add friend / Follow / Subscribe / Like button.
        val nLabel = extractActionLabel(rawLabel)
        if (nLabel.length < 2) return false
        if (hasBlockedWord(nLabel)) {
            return false
        }
        return when (role) {
            SweepRole.ADD_FRIEND -> {
                if ("follow" in nLabel || "message" in nLabel || "poke" in nLabel || "invite" in nLabel) return false
                nLabel == "add friend" ||
                    "add friend" in nLabel ||
                    "friend request" in nLabel ||
                    "অ্যাড ফ্রেন্ড" in nLabel ||
                    "এ্যাড ফ্রেন্ড" in nLabel ||
                    "ফ্রেন্ড রিকোয়েস্ট" in nLabel ||
                    (nLabel == "add" && (norm(seedLabel) == "add" || (seedResId.isNotBlank() && el.resId.equals(seedResId, true))))
            }
            SweepRole.FOLLOW -> {
                if ("add friend" in nLabel || "follower" in nLabel || "followers" in nLabel || "following" in nLabel) return false
                nLabel == "follow" || nLabel == "follow back" || nLabel == "ফলো" || nLabel == "ফলো করুন" ||
                    nLabel.startsWith("follow ")
            }
            SweepRole.LIKE -> {
                if ("likes" in nLabel || "liked" in nLabel || "unlike" in nLabel || "dislike" in nLabel ||
                    "comment" in nLabel || "share" in nLabel
                ) return false
                nLabel == "like" || nLabel == "react" || nLabel == "লাইক"
            }
            SweepRole.SUBSCRIBE -> {
                if ("subscribed" in nLabel || "subscribers" in nLabel || "unsubscribe" in nLabel) return false
                nLabel == "subscribe" || nLabel == "সাবস্ক্রাইব"
            }
            SweepRole.GENERIC_BUTTON -> {
                val nSeed = norm(seedLabel)
                if (nSeed.length < 2) return false
                if (seedResId.isNotBlank() && el.resId.isNotBlank() && !el.resId.equals(seedResId, ignoreCase = true)) {
                    return false
                }
                nLabel == nSeed || ClickPrecisionGuard.labelsCompatible(seedLabel, el.label)
            }
        }
    }

    fun hasBlockingPopup(elements: List<ScreenElement>): Boolean {
        return elements.any { el ->
            val txt = "${el.label} ${el.context}".lowercase()
            popupAlertPhrases.any { it in txt }
        }
    }

    fun rowKey(el: ScreenElement): String {
        val ctx = norm(el.context).take(32)
        val lbl = norm(el.label).take(24)
        val xBucket = el.cx / 120
        val yBucket = el.cy / 28
        return if (ctx.length >= 2) "ctx:$ctx@$xBucket,$yBucket" else "pos:$lbl@$xBucket,$yBucket"
    }

    fun pickNextTarget(
        elements: List<ScreenElement>,
        seed: SweepSeed,
        clickedRowKeys: Set<String>
    ): ScreenElement? {
        val candidates = elements
            .filter { matchesRole(it, seed) && rowKey(it) !in clickedRowKeys }
            .sortedWith(compareBy<ScreenElement> { it.cy }.thenBy { it.right - it.left }.thenBy { it.cx })
        val top = candidates.firstOrNull() ?: return null
        // Within the topmost row (within 36 norm px vertically), prefer the narrower dedicated
        // button node over a wide row container so taps never land on bio/profile text.
        return candidates
            .filter { kotlin.math.abs(it.cy - top.cy) <= 36 && it.left <= top.right && it.right >= top.left }
            .minWithOrNull(compareBy<ScreenElement> { it.right - it.left }.thenBy { it.cy }.thenBy { it.cx })
            ?: top
    }

    fun countVisibleMatches(
        elements: List<ScreenElement>,
        seed: SweepSeed,
        clickedRowKeys: Set<String>
    ): Int = elements.count { matchesRole(it, seed) && rowKey(it) !in clickedRowKeys }
}

/** Per-step phase latency & click-accuracy record for real p50/p95 telemetry. */
data class StepTiming(
    val step: Int,
    val tier: String,
    val treeMs: Long,
    val shotMs: Long,
    val llmMs: Long,
    val dispatchMs: Long,
    val settleMs: Long,
    val totalMs: Long,
    val isClick: Boolean,
    val firstTapAccurate: Boolean,
    val isZeroLlm: Boolean
)

/**
 * Pure JVM-testable rolling step telemetry collecting per-phase latency (`tree`, `shot`, `llm`,
 * `act`, `settle`), exact `p50` / `p95` step completion times, 0-LLM ratio, and first-tap accuracy.
 */
class StepTelemetry {
    private val items = ArrayList<StepTiming>()

    @Synchronized fun record(metric: StepTiming) {
        items.add(metric)
    }

    @Synchronized fun snapshot(): List<StepTiming> = items.toList()

    val count: Int @Synchronized get() = items.size

    @Synchronized fun p50TotalMs(): Long = percentile(items.map { it.totalMs }.sorted(), 50)

    @Synchronized fun p95TotalMs(): Long = percentile(items.map { it.totalMs }.sorted(), 95)

    @Synchronized fun avgLlmMs(): Long {
        val llm = items.filter { !it.isZeroLlm && it.llmMs > 0L }
        return if (llm.isEmpty()) 0L else llm.sumOf { it.llmMs } / llm.size
    }

    @Synchronized fun clickStepsCount(): Int = items.count { it.isClick }

    @Synchronized fun firstTapAccurateCount(): Int = items.count { it.isClick && it.firstTapAccurate }

    @Synchronized fun firstTapAccuracyPct(): Int {
        val clicks = items.count { it.isClick }
        if (clicks == 0) return 100
        val ok = items.count { it.isClick && it.firstTapAccurate }
        return (ok * 100) / clicks
    }

    @Synchronized fun zeroLlmPct(): Int {
        if (items.isEmpty()) return 0
        val z = items.count { it.isZeroLlm }
        return (z * 100) / items.size
    }

    fun formatStepBreakdown(m: StepTiming): String {
        val parts = ArrayList<String>(5)
        if (m.treeMs > 0L) parts.add("tree:${m.treeMs}")
        if (m.shotMs > 0L) parts.add("shot:${m.shotMs}")
        if (m.llmMs > 0L) parts.add("llm:${m.llmMs}")
        if (m.dispatchMs > 0L) parts.add("act:${m.dispatchMs}")
        if (m.settleMs > 0L) parts.add("settle:${m.settleMs}")
        return "⏱️ [${m.tier} ${m.totalMs}ms = ${parts.joinToString("+")}]"
    }

    @Synchronized fun formatTaskSummaryBn(): String {
        if (items.isEmpty()) return ""
        val p50 = p50TotalMs()
        val p95 = p95TotalMs()
        val clicks = clickStepsCount()
        val acc = firstTapAccuracyPct()
        val zPct = zeroLlmPct()
        return buildString {
            append("📊 স্পিড রিপোর্ট (${items.size} ধাপ): ")
            append("p50=${p50}ms · p95=${p95}ms")
            if (clicks > 0) append(" · ১ম ক্লিক নির্ভুলতা=${acc}% ($clicks)")
            append(" · 0-LLM=${zPct}%")
        }
    }

    companion object {
        fun percentile(sortedAsc: List<Long>, pct: Int): Long {
            if (sortedAsc.isEmpty()) return 0L
            val clamped = pct.coerceIn(0, 100)
            val idx = (((clamped / 100.0) * sortedAsc.size).let { kotlin.math.ceil(it).toInt() } - 1)
                .coerceIn(0, sortedAsc.size - 1)
            return sortedAsc[idx]
        }
    }
}
