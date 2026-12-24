package com.farid.divepilot

/**
 * 1-2s click "now-tier" layer (clean-room, concept-only).
 *
 * Inspired at the concept level by indexed-element phone agents (the model
 * picks a numbered element instead of guessing pixels; known routines run
 * locally with no model at all). No third-party code is copied here: every
 * rule below is original, deterministic, pure Kotlin (no Android, no
 * org.json) so it runs in JVM unit tests exactly as on device.
 *
 * Honest scope: this layer removes avoidable work (extra model calls,
 * screenshot round-trips, fixed sleeps, stale-coordinate taps, bloated
 * history). It cannot guarantee 1-2s end to end: a slow network lane, a
 * heavy app transition, or a human approval gate will still take longer.
 * [TimingRecorder] exists so the claim is measured, not asserted.
 *
 * Tiers:
 *  - TIER0_LOCAL: a known local routine / direct match, zero model calls.
 *  - TIER1_TREE_INDEXED: rich accessibility tree, ONE model call over a
 *    compact numbered index, no screenshot.
 *  - TIER2_VISION_BADGE: numbered badges on a screenshot, only when the
 *    tree cannot ground the target (sparse/unlabeled/canvas/stuck).
 *  - GATE_HUMAN: OTP / payment / password / delete style targets always
 *    stop for the user, whatever tier would otherwise apply.
 */

enum class ClickTier { TIER0_LOCAL, TIER1_TREE_INDEXED, TIER2_VISION_BADGE, GATE_HUMAN }

data class TierInputs(
    val localRoutineAvailable: Boolean = false,
    val richTree: Boolean = false,
    val labeledInteractiveCount: Int = 0,
    val interactiveCount: Int = 0,
    val canvasLikeScreen: Boolean = false,
    val explicitVisionRequested: Boolean = false,
    val screenshotAvailable: Boolean = true,
    val consecutiveNoChange: Int = 0,
    val stuck: Boolean = false,
    val sensitiveGate: Boolean = false
)

data class TierDecision(
    val tier: ClickTier,
    val modelCalls: Int,
    val needsScreenshot: Boolean,
    val reason: String
)

object ClickTierSelector {
    /**
     * Pure tier choice. Order matters: the human gate outranks speed, a
     * proven local routine outranks any model call, and vision is the
     * fallback for screens the tree cannot describe -- never the default
     * when a rich labeled tree is already in hand.
     */
    fun select(inputs: TierInputs): TierDecision {
        if (inputs.sensitiveGate) {
            return TierDecision(ClickTier.GATE_HUMAN, 0, false, "sensitive_gate")
        }
        if (inputs.localRoutineAvailable && !inputs.stuck && inputs.consecutiveNoChange == 0) {
            return TierDecision(ClickTier.TIER0_LOCAL, 0, false, "local_routine")
        }
        val treeCanGround = inputs.richTree && inputs.labeledInteractiveCount >= 2 &&
            !inputs.canvasLikeScreen
        if (treeCanGround && !inputs.explicitVisionRequested && !inputs.stuck &&
            inputs.consecutiveNoChange < 2
        ) {
            return TierDecision(ClickTier.TIER1_TREE_INDEXED, 1, false, "rich_tree_indexed")
        }
        if (inputs.screenshotAvailable) {
            val why = when {
                inputs.explicitVisionRequested -> "vision_requested"
                inputs.stuck -> "stuck_escalation"
                inputs.consecutiveNoChange >= 2 -> "no_change_escalation"
                inputs.canvasLikeScreen -> "canvas_like"
                else -> "sparse_tree"
            }
            return TierDecision(ClickTier.TIER2_VISION_BADGE, 1, true, why)
        }
        // No screenshot route (capture off / secure screen): the indexed
        // tree is still one call and strictly better than guessing pixels.
        return TierDecision(ClickTier.TIER1_TREE_INDEXED, 1, false, "tree_only_no_screenshot")
    }

    /** Classify a step the engine already ran, for the timing receipt. */
    fun classifyExecuted(plannerTier: String, hasScreenshot: Boolean, sensitiveGate: Boolean): ClickTier =
        when {
            sensitiveGate -> ClickTier.GATE_HUMAN
            plannerTier in setOf(
                "Skydive", "ActionCache", "SkillExec", "AutoTier0", "PageSweep", "RankFast"
            ) -> ClickTier.TIER0_LOCAL
            hasScreenshot -> ClickTier.TIER2_VISION_BADGE
            else -> ClickTier.TIER1_TREE_INDEXED
        }
}

/**
 * OTP / payment / password gate, retained above every tier. Delegates to
 * the existing [SafetyGate] (target-label based) and adds explicit
 * secret-entry detection so an indexed/vision reply can never type or tap
 * through a credential or money confirmation on its own.
 */
object SensitiveGatePolicy {
    private val secretRe = Regex(
        """(?i)\b(otp|one[-\s]?time\s*(code|password)|verification\s*code|password|passcode|pin)\b""" +
            """|ওটিপি|পাসওয়ার্ড|পাসওয়ার্ড|যাচাই.*কোড"""
    )
    private val moneyRe = Regex(
        """(?i)\b(pay|payment|checkout|send\s*money|transfer|withdraw|bkash|nagad|rocket|upay)\b""" +
            """|পেমেন্ট|টাকা\s*পাঠা|বিকাশ|নগদ"""
    )

    fun reason(
        action: AgentAction,
        goal: String,
        targetLabel: String = "",
        focusedIsPassword: Boolean = false
    ): String? {
        if (action.action == "type" && focusedIsPassword) return "password_field"
        val hay = "$targetLabel ${action.reason} ${action.text}"
        if (action.action in setOf("tap", "long_press", "type")) {
            if (secretRe.containsMatchIn(hay)) return "otp_or_password"
            if (moneyRe.containsMatchIn(targetLabel)) return "payment_target"
        }
        if (SafetyGate.needsApproval(action, goal, targetLabel)) return "safety_gate"
        return null
    }

    fun requiresHuman(
        action: AgentAction,
        goal: String,
        targetLabel: String = "",
        focusedIsPassword: Boolean = false
    ): Boolean = reason(action, goal, targetLabel, focusedIsPassword) != null
}

/** One numbered candidate the operator may pick by index alone. */
data class IndexedElement(
    val index: Int,
    val element: ScreenElement,
    val score: Int
)

data class IndexedScreen(
    val entries: List<IndexedElement>,
    val text: String
) {
    fun resolve(index: Int): ScreenElement? =
        entries.firstOrNull { it.index == index }?.element
}

/**
 * Indexed screen format + candidate ranking (pure).
 *
 * The operator sees `#3 [e7] button "Search" @500,120` lines ranked by goal
 * relevance and answers with one number. Ranking is deterministic: exact
 * label match > token overlap > resId/context hits, interactive before
 * passive, focused first, disabled and invalid boxes excluded outright.
 * Original element ids are preserved so a reply can also be resolved
 * against the live tree by id.
 */
object IndexedCandidates {
    private val nonWordRe = Regex("""[^\p{L}\p{M}\p{N}\s]+""")
    private val wsRe = Regex("""\s+""")
    private val stopWords = setOf(
        "the", "a", "an", "to", "on", "of", "for", "and", "please", "tap",
        "click", "press", "open", "button", "করো", "করুন", "চাপো", "ট্যাপ",
        "ক্লিক", "বাটন", "খোলো", "তারপর", "এবং"
    )

    fun normalize(raw: String): String =
        wsRe.replace(nonWordRe.replace(raw.lowercase(), " "), " ").trim()

    fun goalTokens(goal: String): Set<String> =
        normalize(goal).split(' ')
            .filter { it.length >= 2 && it !in stopWords }
            .toSet()

    private fun isInteractive(el: ScreenElement): Boolean =
        el.kind == "button" || el.kind == "input" ||
            el.id.startsWith("v") || el.id.startsWith("o")

    private fun isUsable(el: ScreenElement): Boolean =
        el.right > el.left && el.bottom > el.top &&
            el.right > 0 && el.bottom > 0 && el.left < 1000 && el.top < 1000 &&
            !el.state.contains("disabled", ignoreCase = true)

    fun score(el: ScreenElement, goal: String, tokens: Set<String> = goalTokens(goal)): Int {
        val label = normalize(el.label)
        val context = normalize(el.context)
        val res = normalize(el.resId.replace('_', ' ').replace('-', ' '))
        val phrase = normalize(goal)
        var score = when {
            el.state.contains("focused", ignoreCase = true) -> 40
            el.kind == "input" -> 24
            el.kind == "button" -> 20
            el.id.startsWith("v") || el.id.startsWith("o") -> 14
            else -> 0
        }
        if (label.isNotEmpty() && phrase.length >= 2) {
            if (label == phrase) score += 80
            else if (phrase in label || (label.length >= 4 && label in phrase)) score += 48
        }
        val labelWords = if (label.isEmpty()) emptySet() else label.split(' ').toSet()
        for (tok in tokens) {
            when {
                tok in labelWords -> score += 36
                tok.length >= 4 && label.isNotEmpty() && tok in label -> score += 18
            }
            if (tok in res.split(' ')) score += 14
            if (tok in context.split(' ')) score += 8
        }
        if (label.isBlank() && el.resId.isBlank()) score -= 10
        return score
    }

    fun rank(
        elements: List<ScreenElement>,
        goal: String,
        maxCandidates: Int = 40
    ): List<IndexedElement> {
        val tokens = goalTokens(goal)
        val usable = elements.filter { isUsable(it) }
            .mapNotNull { OmniGroundingValidator.clipToScreen(it) }
        val interactive = usable.filter { isInteractive(it) }
        // Passive text only fills the index when nothing is tappable, so the
        // operator is never offered a label it cannot act on by default.
        val pool = interactive.ifEmpty { usable.filter { it.label.isNotBlank() } }
        return pool
            .map { it to score(it, goal, tokens) }
            .sortedWith(
                compareByDescending<Pair<ScreenElement, Int>> { it.second }
                    .thenBy { it.first.cy }
                    .thenBy { it.first.cx }
                    .thenBy { it.first.id }
            )
            .take(maxCandidates.coerceIn(1, 80))
            .mapIndexed { i, (el, s) -> IndexedElement(i + 1, el, s) }
    }

    fun format(elements: List<ScreenElement>, goal: String, maxCandidates: Int = 40): IndexedScreen {
        val entries = rank(elements, goal, maxCandidates)
        val text = buildString {
            append("Indexed elements (reply with ONE index number only):\n")
            for (e in entries) {
                val el = e.element
                append('#').append(e.index)
                append(" [").append(el.id).append("] ").append(el.kind)
                val label = el.label.trim().replace(wsRe, " ").take(48)
                if (label.isNotEmpty()) append(" \"").append(label).append('"')
                append(" @").append(el.cx).append(',').append(el.cy)
                if (el.state.contains("focused", ignoreCase = true)) append(" (focused)")
                append('\n')
            }
        }.trimEnd()
        return IndexedScreen(entries, text)
    }

    /**
     * Parse an operator index reply: `3`, `#3`, `tap 3`, `{"index":3}`.
     * Ambiguous replies (two different numbers, prose with numbers) are
     * rejected rather than guessed.
     */
    fun parseIndexReply(raw: String): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // Ambiguity is rejection: more than one distinct number anywhere
        // ("index: 3 or 5", "#3 #5", "{\"index\":3,\"x\":500}"), a
        // negative, or a decimal is never guessed into a tap.
        if (text.contains('-') || text.contains('.')) return null
        val numbers = Regex("""\d+""").findAll(text)
            .map { it.value.toIntOrNull() }.toList()
        if (numbers.size != 1 || numbers[0] == null) return null
        val only = numbers[0]!!
        if (only !in 1..999) return null
        Regex("""(?i)"?(?:index|target|element)"?\s*[:=]\s*"?#?(\d{1,3})""")
            .find(text)?.let {
                return if (it.groupValues[1].toIntOrNull() == only) only else null
            }
        val stripped = text
            .replace(Regex("""(?i)^(tap|click|press|select|choose)\s+"""), "")
            .trim().removePrefix("#").trim()
        if (stripped.all { it.isDigit() } && stripped.isNotEmpty()) {
            return stripped.toIntOrNull()?.takeIf { it == only }
        }
        return null
    }
}

/** Identity of the screen a decision was made against. */
data class ScreenSnapshotToken(
    val pkg: String,
    val uiSeq: Long,
    val screenSig: String,
    val capturedAtMs: Long
) {
    /** Exact-match reuse only: any drift means recapture, never reuse. */
    fun matchesLive(livePkg: String, liveSeq: Long, liveSig: String): Boolean =
        pkg.isNotBlank() && pkg == livePkg && uiSeq == liveSeq &&
            screenSig.isNotBlank() && screenSig == liveSig
}

sealed class Revalidation {
    /** Target re-found live; [action] carries LIVE coordinates. */
    data class Fresh(val action: AgentAction, val liveElement: ScreenElement, val moved: Boolean) :
        Revalidation()

    /** Snapshot is stale/ambiguous. Caller must re-observe; there is
     *  deliberately no variant carrying the old coordinates. */
    data class Rejected(val reason: String) : Revalidation()
}

/**
 * Stale-snapshot guard with live revalidation (pure).
 *
 * A tap decided against an old snapshot may only run if the same control
 * (resId+label, unique resId, or unique label) is re-found in the live
 * tree, and then only at its live centre. Not found, ambiguous, disabled,
 * wrong package, or drifted beyond [maxDriftNorm] all reject. The old
 * coordinates are never returned as a fallback.
 */
object StaleSnapshotGuard {
    fun revalidate(
        action: AgentAction,
        snapshotElement: ScreenElement?,
        token: ScreenSnapshotToken?,
        livePkg: String,
        liveElements: List<ScreenElement>,
        maxDriftNorm: Int = 220
    ): Revalidation {
        if (action.action !in setOf("tap", "long_press", "type")) {
            return Revalidation.Rejected("not_a_point_action")
        }
        if (token != null && token.pkg.isNotBlank() && livePkg.isNotBlank() &&
            token.pkg != livePkg
        ) {
            return Revalidation.Rejected("package_changed")
        }
        val snap = snapshotElement
            ?: return Revalidation.Rejected("no_snapshot_identity")
        // Vision/OCR source tags are not element identity: every Omni
        // element shares resId "omniparser", so matching on it either
        // matches everything live or nothing. Such targets revalidate by
        // label, or by unique live bounds when unlabeled.
        val snapRes = snap.resId.trim()
            .takeUnless { it.equals("omniparser", true) || it.equals("ocr", true) }
            .orEmpty()
        val snapLabel = snap.label.trim()
        val enabled = liveElements.filter {
            !it.state.contains("disabled", ignoreCase = true) &&
                it.right > it.left && it.bottom > it.top
        }
        if (snapRes.isEmpty() && snapLabel.length < 2) {
            // Unlabeled icon: identity is its bounds+kind. Only a unique
            // live element occupying (nearly) the same box revalidates;
            // anything else is a guess and rejects.
            val boundsMatches = enabled.filter { el ->
                el.kind == snap.kind &&
                    OmniGroundingValidator.iou(
                        OmniGroundingValidator.clipToScreen(snap) ?: snap,
                        OmniGroundingValidator.clipToScreen(el) ?: el
                    ) >= 0.8
            }
            if (boundsMatches.size != 1) {
                return Revalidation.Rejected("weak_snapshot_identity")
            }
            val live = boundsMatches[0]
            val bdx = live.cx - action.x
            val bdy = live.cy - action.y
            val bDrift = maxDriftNorm.coerceIn(40, 500)
            if (bdx * bdx + bdy * bdy > bDrift * bDrift) {
                return Revalidation.Rejected("target_drifted_too_far")
            }
            return Revalidation.Fresh(
                action = action.copy(x = live.cx, y = live.cy, targetId = live.id),
                liveElement = live,
                moved = live.cx != action.x || live.cy != action.y
            )
        }
        fun identityMatches(el: ScreenElement): Boolean {
            val resOk = snapRes.isNotEmpty() &&
                el.resId.trim().equals(snapRes, ignoreCase = true)
            val labelOk = snapLabel.length >= 2 &&
                el.label.trim().equals(snapLabel, ignoreCase = true)
            return when {
                snapRes.isNotEmpty() && snapLabel.length >= 2 -> resOk && labelOk
                snapRes.isNotEmpty() -> resOk
                else -> labelOk
            }
        }
        val matches = enabled.filter { identityMatches(it) }
        if (matches.isEmpty()) return Revalidation.Rejected("target_gone_live")
        val live = when {
            matches.size == 1 -> matches[0]
            else -> {
                val sameKind = matches.filter { it.kind == snap.kind }
                val pool = sameKind.ifEmpty { matches }
                // Repeated identical controls (list rows): only the one the
                // action already pointed at, still in place, is unambiguous.
                val pointed = pool.filter {
                    action.x in it.left..it.right && action.y in it.top..it.bottom
                }
                if (pointed.size == 1) pointed[0]
                else return Revalidation.Rejected("ambiguous_live_matches:${matches.size}")
            }
        }
        val dx = live.cx - action.x
        val dy = live.cy - action.y
        val drift = maxDriftNorm.coerceIn(40, 500)
        if (dx * dx + dy * dy > drift * drift) {
            return Revalidation.Rejected("target_drifted_too_far")
        }
        return Revalidation.Fresh(
            action = action.copy(x = live.cx, y = live.cy, targetId = live.id),
            liveElement = live,
            moved = dx * dx + dy * dy > 12 * 12
        )
    }

    /**
     * Engine gate for a moved screen: a point action whose target could
     * not be resolved to a snapshot element must NOT fall through to a
     * blind tap on stale coordinates when the model named a target
     * (targetId given but unresolvable) or the point was visually
     * grounded. A raw canvas point with no target id at all keeps the
     * old path (games/canvas have no element identity to revalidate).
     */
    fun mustBlockUnresolvedStaleTap(
        action: AgentAction,
        snapshotElement: ScreenElement?,
        seqUnchanged: Boolean,
        visuallyGrounded: Boolean
    ): Boolean {
        if (seqUnchanged) return false
        if (action.action !in setOf("tap", "long_press", "type")) return false
        if (snapshotElement != null) return false
        return action.targetId.isNotBlank() || visuallyGrounded
    }
}

/**
 * Refresh-bundling contract: one turn carries the executed action's result
 * AND the next screen, so the operator never spends a separate turn just
 * to look. The bundled screen is reusable only on an exact live match
 * (package + uiSeq + signature); anything else must be recaptured.
 */
data class RefreshBundle(
    val action: AgentAction,
    val actionOk: Boolean,
    val nextToken: ScreenSnapshotToken,
    val nextScreen: IndexedScreen,
    val note: String = ""
) {
    fun isReusable(livePkg: String, liveSeq: Long, liveSig: String, steeringPending: Boolean): Boolean =
        !steeringPending && nextToken.matchesLive(livePkg, liveSeq, liveSig)

    /** The single next-turn operator input: result + indexed next screen. */
    fun nextTurnText(subgoal: String): String = buildString {
        append("Previous action: ").append(action.action)
        if (action.targetId.isNotBlank()) append(" [").append(action.targetId).append(']')
        append(" -> ").append(if (actionOk) "ok" else "failed")
        if (note.isNotBlank()) append(" (").append(note.take(120)).append(')')
        append('\n')
        if (subgoal.isNotBlank()) append("Subgoal: ").append(subgoal.take(160)).append('\n')
        append(nextScreen.text)
    }
}

object RefreshBundling {
    fun canBundle(
        actionOk: Boolean,
        sensitive: Boolean,
        queuedFollowUps: Int,
        steeringPending: Boolean,
        nextElementsEmpty: Boolean
    ): Boolean =
        actionOk && !sensitive && queuedFollowUps == 0 && !steeringPending &&
            !nextElementsEmpty

    fun bundle(
        action: AgentAction,
        actionOk: Boolean,
        nextPkg: String,
        nextSeq: Long,
        nextSig: String,
        nextElements: List<ScreenElement>,
        goal: String,
        capturedAtMs: Long,
        note: String = ""
    ): RefreshBundle? {
        if (nextPkg.isBlank() || nextElements.isEmpty()) return null
        return RefreshBundle(
            action = action,
            actionOk = actionOk,
            nextToken = ScreenSnapshotToken(nextPkg, nextSeq, nextSig, capturedAtMs),
            nextScreen = IndexedCandidates.format(nextElements, goal),
            note = note
        )
    }
}

enum class SettleDecision { WAIT, SETTLED, TIMED_OUT_CHANGED, TIMED_OUT_NO_CHANGE }

data class SettlePolicy(val quietMs: Long, val capMs: Long)

/**
 * Adaptive settle: wait until the screen has been quiet briefly after the
 * last change, capped at the SAME budgets the engine used before this
 * layer (enter/browser-tap 1100, scroll 620, type 320, fast/targeted 440,
 * other 560) — adaptive settle must never make a step slower than the
 * fixed budgets it replaced, in either the changed case (quiet exit) or
 * the no-change case (full cap is the no-change proof for tap retry).
 * A screen that keeps animating is cut off at the cap.
 */
object AdaptiveSettlePolicy {
    fun forAction(
        action: String,
        fastTier: Boolean,
        browser: Boolean,
        hasTargetId: Boolean = false
    ): SettlePolicy =
        when {
            action == "enter" || (browser && action == "tap") ->
                SettlePolicy(quietMs = 80L, capMs = 1100L)
            action.startsWith("scroll_") ->
                SettlePolicy(quietMs = 60L, capMs = 620L)
            action == "type" -> SettlePolicy(quietMs = 50L, capMs = 320L)
            fastTier || hasTargetId ->
                SettlePolicy(quietMs = 50L, capMs = 440L)
            else -> SettlePolicy(quietMs = 70L, capMs = 560L)
        }

    fun decide(
        policy: SettlePolicy,
        elapsedMs: Long,
        msSinceLastChange: Long,
        sawChange: Boolean
    ): SettleDecision = when {
        sawChange && msSinceLastChange >= policy.quietMs -> SettleDecision.SETTLED
        elapsedMs >= policy.capMs ->
            if (sawChange) SettleDecision.TIMED_OUT_CHANGED
            else SettleDecision.TIMED_OUT_NO_CHANGE
        else -> SettleDecision.WAIT
    }
}

data class HistoryTrimResult(
    val lines: List<String>,
    val dropped: Int,
    val savedChars: Int
)

/**
 * History trim for the operator prompt: keep the most recent steps
 * verbatim, pin steering / blocked / escalation lines that must not be
 * forgotten, fold the rest into one summary line, cap line and total
 * length, and redact secret-shaped digit runs so an OTP that leaked into
 * a history note is never resent to a model.
 */
object FastHistoryTrim {
    private val pinnedMarkers = listOf(
        "STEERING", "BLOCKED", "ESCALATION", "DENIED", "LOOP WARNING", "TAKEOVER"
    )
    fun redact(line: String): String = SecretMasker.mask(line)

    fun trim(
        history: List<String>,
        maxRecent: Int = 8,
        maxChars: Int = 2400,
        maxLineChars: Int = 220
    ): HistoryTrimResult {
        val rawChars = history.sumOf { it.length + 1 }
        if (history.isEmpty()) return HistoryTrimResult(emptyList(), 0, 0)
        val recentCount = maxRecent.coerceIn(2, 24)
        val recent = history.takeLast(recentCount)
        val older = history.dropLast(recentCount)
        val pinned = older.filter { line ->
            pinnedMarkers.any { it in line.uppercase() }
        }.takeLast(3)
        val folded = older.filter { it !in pinned }
        val lines = ArrayList<String>()
        if (folded.isNotEmpty()) {
            val counts = linkedMapOf<String, Int>()
            for (line in folded) {
                val verb = line.substringBefore(' ').trim().lowercase()
                if (verb.length in 2..14) counts[verb] = (counts[verb] ?: 0) + 1
            }
            lines.add(
                if (counts.isNotEmpty()) {
                    "Earlier (${folded.size} notes): " +
                        counts.entries.joinToString(", ") { "${it.key}×${it.value}" }
                } else {
                    "Earlier: ${folded.size} steps completed"
                }
            )
        }
        pinned.forEach { lines.add(redact(it).take(maxLineChars)) }
        recent.forEach { lines.add(redact(it).take(maxLineChars)) }
        // Char cap: drop oldest non-pinned lines first, keep at least the
        // last 4 lines so the operator always sees its latest context.
        val budget = maxChars.coerceAtLeast(400)
        while (lines.sumOf { it.length + 1 } > budget && lines.size > 4) {
            val idx = lines.indexOfFirst { line ->
                pinnedMarkers.none { it in line.uppercase() }
            }
            if (idx < 0) break
            lines.removeAt(idx)
        }
        val keptChars = lines.sumOf { it.length + 1 }
        return HistoryTrimResult(
            lines = lines,
            dropped = (history.size - recent.size - pinned.size).coerceAtLeast(0),
            savedChars = (rawChars - keptChars).coerceAtLeast(0)
        )
    }
}

enum class AgentRole { PLANNER, OPERATOR, GATE }

data class RoleContract(
    val role: AgentRole,
    val modelCalls: Int,
    val mayExecute: Boolean,
    val mayReplan: Boolean,
    val outputContract: String
)

/**
 * Planner/operator split (pure roles). The planner owns subgoals and
 * replanning and never taps; the operator owns exactly one indexed action
 * per turn and never replans; the gate owns OTP/payment and never runs a
 * model. Tier0 needs neither role.
 */
object PlannerOperatorSplit {
    fun contractFor(tier: ClickTier, needsReplan: Boolean): RoleContract = when {
        tier == ClickTier.GATE_HUMAN ->
            RoleContract(AgentRole.GATE, 0, mayExecute = false, mayReplan = false,
                "human takeover; no model reply is executed")
        needsReplan ->
            RoleContract(AgentRole.PLANNER, 1, mayExecute = false, mayReplan = true,
                "subgoal list only; no tap coordinates")
        tier == ClickTier.TIER0_LOCAL ->
            RoleContract(AgentRole.OPERATOR, 0, mayExecute = true, mayReplan = false,
                "local routine; no model call")
        else ->
            RoleContract(AgentRole.OPERATOR, 1, mayExecute = true, mayReplan = false,
                "one index number (or back/scroll/done/takeover); no planning")
    }

    fun operatorPrompt(subgoal: String, screen: IndexedScreen, history: List<String>): String =
        buildString {
            append("You are the OPERATOR. Pick exactly ONE action for this subgoal; ")
            append("do not plan ahead and do not explain.\n")
            append("Subgoal: ").append(subgoal.take(200)).append('\n')
            if (history.isNotEmpty()) {
                append("Recent:\n")
                history.takeLast(8).forEach { append("- ").append(it.take(160)).append('\n') }
            }
            append(screen.text).append('\n')
            append("Reply with one index number, or: back, scroll_down, scroll_up, done, takeover.\n")
            append("OTP, password or payment screens: reply takeover, never type or confirm.")
        }

    fun plannerPrompt(goal: String, history: List<String>): String = buildString {
        append("You are the PLANNER. Split the goal into at most 8 short subgoals; ")
        append("never output tap coordinates or element indexes.\n")
        append("Goal: ").append(goal.take(300)).append('\n')
        if (history.isNotEmpty()) {
            append("Progress so far:\n")
            history.takeLast(8).forEach { append("- ").append(it.take(160)).append('\n') }
        }
    }

    sealed class OperatorReply {
        data class TapIndex(val index: Int, val element: ScreenElement) : OperatorReply()
        data class Command(val action: String) : OperatorReply()
        data class Invalid(val reason: String) : OperatorReply()
    }

    /**
     * Validate an operator reply against the indexed screen it was shown.
     * An index pointing at an OTP/payment-labelled control is refused here
     * too (defense in depth under [SensitiveGatePolicy]).
     */
    fun validateOperatorReply(raw: String, screen: IndexedScreen, goal: String): OperatorReply {
        val text = raw.trim().lowercase()
        if (text in setOf("back", "scroll_down", "scroll_up", "done", "takeover", "wait")) {
            return OperatorReply.Command(text)
        }
        val index = IndexedCandidates.parseIndexReply(raw)
            ?: return OperatorReply.Invalid("unparseable_reply")
        val element = screen.resolve(index)
            ?: return OperatorReply.Invalid("index_out_of_range:$index")
        val probe = AgentAction("tap", element.cx, element.cy, targetId = element.id)
        if (SensitiveGatePolicy.requiresHuman(probe, goal, element.label)) {
            return OperatorReply.Invalid("sensitive_target_gated")
        }
        return OperatorReply.TapIndex(index, element)
    }
}

data class TimingSample(
    val tier: ClickTier,
    val totalMs: Long,
    val modelMs: Long = 0L,
    val settleMs: Long = 0L,
    val dispatchMs: Long = 0L,
    val modelCalls: Int = 0,
    val ok: Boolean = true
)

data class TierTimingStats(
    val tier: ClickTier,
    val count: Int,
    val p50Ms: Long,
    val p95Ms: Long
)

data class TimingReceipt(
    val count: Int,
    val p50Ms: Long,
    val p95Ms: Long,
    val minMs: Long,
    val maxMs: Long,
    val meanMs: Long,
    val zeroModelPct: Int,
    val within2sPct: Int,
    val perTier: List<TierTimingStats>
) {
    fun format(): String {
        if (count == 0) return ""
        val tiers = perTier.joinToString(" · ") {
            "${it.tier.name.removePrefix("TIER")} n=${it.count} p50=${it.p50Ms}ms p95=${it.p95Ms}ms"
        }
        return "🧾 Timing receipt ($count steps): p50=${p50Ms}ms · p95=${p95Ms}ms · " +
            "min=${minMs}ms · max=${maxMs}ms · 0-model=${zeroModelPct}% · " +
            "≤2s=${within2sPct}% [$tiers]"
    }
}

/**
 * Timing receipt recorder: pure p50/p95 statistics over recorded steps.
 * Measures only what was recorded -- it is evidence about this run on
 * this phone/network, never a 1-2s guarantee.
 */
class TimingRecorder(private val cap: Int = 200) {
    private val samples = ArrayList<TimingSample>()

    @Synchronized
    fun record(sample: TimingSample) {
        if (sample.totalMs < 0L) return
        samples.add(sample)
        while (samples.size > cap.coerceAtLeast(10)) samples.removeAt(0)
    }

    @Synchronized
    fun snapshot(): List<TimingSample> = samples.toList()

    val count: Int @Synchronized get() = samples.size

    @Synchronized
    fun receipt(): TimingReceipt {
        if (samples.isEmpty()) {
            return TimingReceipt(0, 0, 0, 0, 0, 0, 0, 0, emptyList())
        }
        val totals = samples.map { it.totalMs }.sorted()
        val perTier = samples.groupBy { it.tier }
            .entries.sortedBy { it.key.ordinal }
            .map { (tier, list) ->
                val sorted = list.map { it.totalMs }.sorted()
                TierTimingStats(tier, list.size, percentile(sorted, 50), percentile(sorted, 95))
            }
        return TimingReceipt(
            count = samples.size,
            p50Ms = percentile(totals, 50),
            p95Ms = percentile(totals, 95),
            minMs = totals.first(),
            maxMs = totals.last(),
            meanMs = totals.sum() / totals.size,
            zeroModelPct = samples.count { it.modelCalls == 0 } * 100 / samples.size,
            within2sPct = samples.count { it.totalMs <= 2000L } * 100 / samples.size,
            perTier = perTier
        )
    }

    companion object {
        /** Nearest-rank percentile, matching StepTelemetry. */
        fun percentile(sortedAsc: List<Long>, pct: Int): Long {
            if (sortedAsc.isEmpty()) return 0L
            val clamped = pct.coerceIn(0, 100)
            val idx = (((clamped / 100.0) * sortedAsc.size)
                .let { kotlin.math.ceil(it).toInt() } - 1)
                .coerceIn(0, sortedAsc.size - 1)
            return sortedAsc[idx]
        }
    }
}
