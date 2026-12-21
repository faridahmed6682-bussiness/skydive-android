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

    /**
     * Compare screen state before & after an action with zero extra LLM calls.
     * Feeds a crisp self-reflection signal back into history so the model knows
     * whether the previous tap actually progressed the task.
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
        if (added + removed == 0) {
            return ScreenReflection(
                verdict = ReflectionVerdict.NO_CHANGE,
                note = "[Reflection] NO_CHANGE after ${action.action} (${action.targetId.ifBlank { "${action.x},${action.y}" }}). Do NOT repeat the exact same tap; try another control, scroll, or back.",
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
                note = "[Reflection] SMALL_CHANGE (+$added/-$removed labels, possibly popup/keyboard/toggle).",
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
                "Prefer top search magnifying glass; feed layouts shift dynamically."
            ),
            recoveryTips = listOf(
                "If feed stops responding, scroll down slightly or use Back to exit Reels/overlays."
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

    fun find(pkg: String): AppSkill? =
        if (pkg.isBlank()) null else skills.firstOrNull { pkg.startsWith(it.pkgPrefix) }

    fun promptFor(pkg: String, isStuck: Boolean): String {
        val skill = find(pkg) ?: return ""
        return buildString {
            append("App skill card (${skill.name}):\n")
            skill.playbook.forEach { append("- ").append(it).append('\n') }
            if (isStuck && skill.recoveryTips.isNotEmpty()) {
                append("RECOVERY (previous step stalled):\n")
                skill.recoveryTips.forEach { append("- ").append(it).append('\n') }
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
 * Distinguishes real stuck loops (same action repeated with NO screen change)
 * from legitimate repetitive tasks (e.g. tapping Next, checking off list items,
 * or acting on a scrolling feed where the next item moves into the same slot).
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

    val isStuck: Boolean get() = stuckCount >= warnAfterStuck

    fun evaluate(
        action: AgentAction,
        screenSig: String,
        lastStepNoChange: Boolean
    ): LoopVerdict {
        if (action.action in setOf("wait", "scroll_down", "scroll_up")) {
            stuckCount = 0
            blindSameScreenStreak = 0
            lastSignature = "${action.action}:${action.x},${action.y}:${action.text}"
            lastScreenSig = screenSig
            return LoopVerdict.OK
        }
        val sig = "${action.action}:${action.x},${action.y}:${action.text}"
        val sameAction = sig == lastSignature
        val sameScreen = screenSig.isNotBlank() && screenSig == lastScreenSig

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
            stuckCount >= stopAfterStuck -> LoopVerdict.STOP_STUCK
            blindSameScreenStreak >= blindSameScreenCap -> LoopVerdict.STOP_STUCK
            stuckCount == warnAfterStuck -> LoopVerdict.WARN_SWITCH_STRATEGY
            else -> LoopVerdict.OK
        }
    }

    fun onStepResult(noChange: Boolean) {
        if (!noChange) {
            stuckCount = 0
            blindSameScreenStreak = 0
        }
    }

    fun reset() {
        lastSignature = ""
        lastScreenSig = ""
        stuckCount = 0
        blindSameScreenStreak = 0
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
 * Decides when the accessibility tree alone is rich enough vs when MediaProjection
 * is genuinely required (sparse/unlabeled UI, explicit need_screenshot, or 2+ stalled turns).
 */
object TreePolicy {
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
        isStuck: Boolean
    ): Boolean {
        if (!richTree) return true
        if (explicitRequested) return true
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
