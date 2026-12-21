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
     * Detects package switches, label deltas, focus/checked/selected toggles,
     * typed input updates, and scroll position shifts.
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
        if (added + removed == 0 && !stateChanged && shiftedCount < 2) {
            return ScreenReflection(
                verdict = ReflectionVerdict.NO_CHANGE,
                note = "[Reflection] NO_CHANGE after ${action.action} (${action.targetId.ifBlank { "${action.x},${action.y}" }}). Do NOT repeat the exact same tap; try another control, scroll, or back.",
                addedCount = 0,
                removedCount = 0,
                packageChanged = false
            )
        }
        if (added + removed == 0 && (stateChanged || shiftedCount >= 2)) {
            val detail = if (shiftedCount >= 2) "scrolled/shifted ($shiftedCount items)" else "state/focus/toggle updated"
            return ScreenReflection(
                verdict = ReflectionVerdict.SMALL_CHANGE,
                note = "[Reflection] SMALL_CHANGE ($detail). Continue toward the next sub-goal.",
                addedCount = 0,
                removedCount = 0,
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
                "When searching people/names/friends, tap the 'People' tab to show only profiles, then tap 'Add Friend' directly from the list (open profiles only if extra verification is needed)."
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

        if (action.action in setOf("scroll_down", "scroll_up")) {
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
 * Smart hybrid perception policy:
 * - Fast Accessibility Tree only for clear native forms/settings/simple navigation
 * - High-resolution Screenshot + Set-of-Marks on first step, content/visual apps
 *   (browsers, chat, social, media, maps, shopping), sparse UI, NO_CHANGE, stuck,
 *   or final done verification.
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
        if (explicitRequested || firstStep || contentApp || verifyingDone) return true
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
