package com.farid.divepilot

/**
 * Mobile-Agent-style state layer (concepts adapted from Alibaba Mobile-Agent-E /
 * Mobile-Agent-v3: Manager subgoals, ActionReflector A/B/C, Notetaker important
 * notes, error escalation after consecutive failures).
 *
 * Honest scope: this is a deterministic, pure-Kotlin state tracker layered on
 * DivePilot's existing planner/reflector. It does NOT bundle or claim the
 * GUI-Owl model; perception/grounding still come from the accessibility tree,
 * screenshots and whatever model lanes the user configured.
 */

enum class SubgoalStatus { PENDING, ACTIVE, DONE, FAILED }

/** One subgoal with its own progress evidence (Mobile-Agent "progress status"). */
data class SubgoalState(
    val text: String,
    val status: SubgoalStatus = SubgoalStatus.PENDING,
    val evidence: List<String> = emptyList(),
    val attempts: Int = 0,
    val consecutiveFailures: Int = 0
) {
    fun withEvidence(note: String): SubgoalState {
        val clean = note.trim().replace(Regex("\\s+"), " ").take(180)
        if (clean.isBlank() || clean in evidence) return this
        return copy(evidence = (evidence + clean).takeLast(4))
    }
}

/**
 * Mobile-Agent ActionReflector verdicts:
 *  A = successful or partially successful (result meets expectation)
 *  B = failed, landed on a wrong page (return to previous state)
 *  C = failed, produced no change
 */
enum class ReflectionABC(val letter: String, val meaning: String) {
    A("A", "successful or partially successful"),
    B("B", "failed: wrong page, return to previous state"),
    C("C", "failed: no change");

    companion object {
        fun fromLetter(raw: String): ReflectionABC? = when (raw.trim().uppercase().take(1)) {
            "A" -> A
            "B" -> B
            "C" -> C
            else -> null
        }

        /** Map DivePilot's deterministic screen-diff verdict onto A/B/C. */
        fun fromVerdict(
            verdict: ReflectionVerdict,
            executedOk: Boolean,
            wrongPage: Boolean = false
        ): ReflectionABC = when {
            wrongPage -> B
            !executedOk -> C
            verdict == ReflectionVerdict.NO_CHANGE -> C
            else -> A // APP_SWITCHED / PROGRESSED / SMALL_CHANGE all moved the task
        }
    }
}

enum class MobileAgentDecision {
    CONTINUE,
    RETURN_TO_PREVIOUS,
    REPLAN,
    ALL_DONE
}

data class MobileAgentStepResult(
    val outcome: ReflectionABC,
    val decision: MobileAgentDecision,
    val consecutiveFailures: Int,
    val activeSubgoal: String?
)

/**
 * Stateful subgoal tracker. Pure Kotlin (no Android / org.json) so it runs in
 * JVM unit tests exactly as on device.
 */
class MobileAgentTracker(
    initialSubgoals: List<String>,
    private val maxNotes: Int = 8,
    private val maxNotesChars: Int = 600,
    private val replanAfterFailures: Int = 2
) {
    private val states = ArrayList<SubgoalState>()
    private val notes = ArrayList<String>()

    var consecutiveFailures: Int = 0
        private set
    var escalatedToReplan: Boolean = false
        private set

    init {
        resetSubgoals(initialSubgoals, carryFrom = emptyList(), preserveIndex = 0)
    }

    constructor(plan: TaskPlan) : this(plan.subgoals) {
        if (plan.currentIndex > 0) {
            // A plan that already advanced keeps its progress in the tracker.
            for (i in states.indices) {
                states[i] = when {
                    i < plan.currentIndex ->
                        states[i].copy(status = SubgoalStatus.DONE)
                            .withEvidence("carried progress from existing plan")
                    i == plan.currentIndex -> states[i].copy(status = SubgoalStatus.ACTIVE)
                    else -> states[i].copy(status = SubgoalStatus.PENDING)
                }
            }
        }
    }

    val subgoals: List<SubgoalState> get() = states.toList()
    val importantNotes: List<String> get() = notes.toList()
    val doneCount: Int get() = states.count { it.status == SubgoalStatus.DONE }
    val isComplete: Boolean
        get() = states.isNotEmpty() && states.all { it.status == SubgoalStatus.DONE }

    /** Index of the first ACTIVE/PENDING subgoal, or the last index when finished/failed. */
    val currentIndex: Int
        get() {
            val idx = states.indexOfFirst {
                it.status == SubgoalStatus.ACTIVE || it.status == SubgoalStatus.FAILED ||
                    it.status == SubgoalStatus.PENDING
            }
            return if (idx >= 0) idx else (states.size - 1).coerceAtLeast(0)
        }

    val activeSubgoal: SubgoalState?
        get() = states.firstOrNull { it.status == SubgoalStatus.ACTIVE }
            ?: states.firstOrNull { it.status == SubgoalStatus.FAILED }
            ?: states.firstOrNull { it.status == SubgoalStatus.PENDING }

    private fun normalize(text: String): String =
        text.trim().lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun resetSubgoals(
        newSubgoals: List<String>,
        carryFrom: List<SubgoalState>,
        preserveIndex: Int
    ) {
        val clean = newSubgoals.map { it.trim() }.filter { it.length >= 2 }.take(8)
        val carryByText = carryFrom.associateBy { normalize(it.text) }
        val anyCarriedMatch = clean.any { normalize(it) in carryByText }
        states.clear()
        clean.forEachIndexed { idx, text ->
            val carried = carryByText[normalize(text)]
            states.add(
                when {
                    carried != null -> if (carried.status == SubgoalStatus.FAILED) {
                        // Replanned: the failed subgoal is retryable, not skipped.
                        carried.copy(
                            text = text,
                            status = SubgoalStatus.ACTIVE,
                            consecutiveFailures = 0
                        )
                    } else {
                        carried.copy(text = text)
                    }
                    // Full-plan replacement with no textual overlap: keep the
                    // already-earned progress instead of restarting at 0.
                    !anyCarriedMatch && idx < preserveIndex ->
                        SubgoalState(text, SubgoalStatus.DONE)
                            .withEvidence("progress preserved across replan (index $preserveIndex)")
                    else -> SubgoalState(text)
                }
            )
        }
        activateFirstOpen()
    }

    private fun activateFirstOpen() {
        if (states.any {
                it.status == SubgoalStatus.ACTIVE || it.status == SubgoalStatus.FAILED
            }
        ) return
        val idx = states.indexOfFirst { it.status == SubgoalStatus.PENDING }
        if (idx >= 0) states[idx] = states[idx].copy(status = SubgoalStatus.ACTIVE)
    }

    /**
     * Adopt a replanned subgoal list (e.g. the async LLM planner finishing
     * after step 1 already ran) WITHOUT losing progress: matching subgoals
     * keep status/evidence/failure counts, and a full replacement keeps the
     * earned index instead of resetting currentIndex to 0.
     */
    fun adoptPlan(newSubgoals: List<String>) {
        if (newSubgoals.none { it.trim().length >= 2 }) return
        val old = states.toList()
        val oldIndex = currentIndex
        resetSubgoals(newSubgoals, carryFrom = old, preserveIndex = oldIndex)
        escalatedToReplan = false
        // Failure streak belongs to the old plan shape; a fresh plan restarts it
        // unless the active subgoal itself carried failures over.
        consecutiveFailures = activeSubgoal?.consecutiveFailures ?: 0
    }

    /** Record one reflected action against the active subgoal. */
    fun recordReflection(
        outcome: ReflectionABC,
        evidence: String = "",
        subgoalComplete: Boolean = false
    ): MobileAgentStepResult {
        val idx = states.indexOfFirst { it.status == SubgoalStatus.ACTIVE }
            .takeIf { it >= 0 }
            ?: states.indexOfFirst { it.status == SubgoalStatus.FAILED }
                .takeIf { it >= 0 }
            ?: states.indexOfFirst { it.status == SubgoalStatus.PENDING }
        if (idx < 0) {
            return MobileAgentStepResult(outcome, MobileAgentDecision.ALL_DONE, consecutiveFailures, null)
        }
        var cur = states[idx].copy(attempts = states[idx].attempts + 1)
        if (evidence.isNotBlank()) cur = cur.withEvidence(evidence)
        val decision: MobileAgentDecision
        when (outcome) {
            ReflectionABC.A -> {
                consecutiveFailures = 0
                escalatedToReplan = false
                cur = cur.copy(consecutiveFailures = 0)
                if (subgoalComplete) {
                    cur = cur.copy(status = SubgoalStatus.DONE)
                    states[idx] = cur
                    activateFirstOpen()
                    decision = if (isComplete) MobileAgentDecision.ALL_DONE
                    else MobileAgentDecision.CONTINUE
                } else {
                    cur = cur.copy(status = SubgoalStatus.ACTIVE)
                    states[idx] = cur
                    decision = MobileAgentDecision.CONTINUE
                }
            }
            ReflectionABC.B, ReflectionABC.C -> {
                consecutiveFailures += 1
                cur = cur.copy(consecutiveFailures = cur.consecutiveFailures + 1)
                if (consecutiveFailures >= replanAfterFailures.coerceAtLeast(1)) {
                    // Mobile-Agent error escalation: hand the plan back to the
                    // Manager instead of retrying the same subgoal forever.
                    // Escalate once per streak (anti-spam); further failures
                    // keep the subgoal FAILED until a replan or a success.
                    cur = cur.copy(status = SubgoalStatus.FAILED)
                    states[idx] = cur
                    decision = if (escalatedToReplan) {
                        MobileAgentDecision.CONTINUE
                    } else {
                        MobileAgentDecision.REPLAN
                    }
                    escalatedToReplan = true
                } else {
                    cur = cur.copy(status = SubgoalStatus.ACTIVE)
                    states[idx] = cur
                    decision = if (outcome == ReflectionABC.B) {
                        MobileAgentDecision.RETURN_TO_PREVIOUS
                    } else {
                        MobileAgentDecision.CONTINUE
                    }
                }
            }
        }
        return MobileAgentStepResult(outcome, decision, consecutiveFailures, activeSubgoal?.text)
    }

    fun markActiveDone(evidence: String = ""): Boolean {
        val idx = states.indexOfFirst { it.status == SubgoalStatus.ACTIVE }
            .takeIf { it >= 0 }
            ?: states.indexOfFirst { it.status == SubgoalStatus.FAILED }
                .takeIf { it >= 0 }
            ?: states.indexOfFirst { it.status == SubgoalStatus.PENDING }
        if (idx < 0) return false
        var cur = states[idx].copy(status = SubgoalStatus.DONE, consecutiveFailures = 0)
        if (evidence.isNotBlank()) cur = cur.withEvidence(evidence)
        states[idx] = cur
        consecutiveFailures = 0
        activateFirstOpen()
        return true
    }

    /**
     * Notetaker: keep a capped, de-duplicated list of important notes.
     * Notes are resent to the model in [promptBlock], so they get the
     * same treatment as history/checkpoint text:
     *  - a note naming a secret label (password/OTP/PIN/token/secret/
     *    api key, পাসওয়ার্ড/ওটিপি/কোড) is refused outright, digit or
     *    not — an alpha-only password ("password hunter") is still a
     *    password, and masking only its value would keep the label
     *    inviting the model to ask for it again;
     *  - any other note is stored MASKED ([SecretMasker]): a bare OTP,
     *    Bengali-digit code, bearer/key-shaped token the model observed
     *    on screen must not ride into the next prompt verbatim.
     */
    fun addImportantNote(note: String): Boolean {
        val clean = note.trim().replace(Regex("\\s+"), " ").take(160)
        if (clean.length < 3) return false
        val low = clean.lowercase()
        val secretLabelled = listOf(
            "password", "passcode", "passwd", "otp", "pin code", "secret",
            "token", "api key", "api-key", "পাসওয়ার্ড", "পাসওয়ার্ড", "ওটিপি", "কোড"
        ).any { it in low }
        if (secretLabelled) return false
        val masked = SecretMasker.mask(clean)
        if (notes.any { normalize(it) == normalize(masked) }) return false
        notes.add(masked)
        while (notes.size > maxNotes.coerceAtLeast(1)) notes.removeAt(0)
        while (notes.sumOf { it.length } > maxNotesChars.coerceAtLeast(80) && notes.size > 1) {
            notes.removeAt(0)
        }
        return true
    }

    fun toTaskPlan(): TaskPlan =
        TaskPlan(subgoals = states.map { it.text }, currentIndex = currentIndex)

    /** Compact prompt block: subgoal states + evidence + capped important notes. */
    fun promptBlock(): String {
        if (states.size <= 1 && notes.isEmpty()) return ""
        return buildString {
            if (states.size > 1) {
                append("Sub-goal plan (Mobile-Agent tracker):\n")
                states.forEachIndexed { idx, s ->
                    val mark = when (s.status) {
                        SubgoalStatus.DONE -> "[done]"
                        SubgoalStatus.ACTIVE -> "[active]"
                        SubgoalStatus.FAILED -> "[failed]"
                        SubgoalStatus.PENDING -> "[todo]"
                    }
                    append("  ").append(idx + 1).append(". ").append(mark).append(' ')
                        .append(SecretMasker.mask(s.text))
                    if (s.evidence.isNotEmpty()) {
                        append(" — evidence: ")
                            .append(SecretMasker.mask(s.evidence.last()).take(90))
                    }
                    append('\n')
                }
            }
            if (notes.isNotEmpty()) {
                append("Important notes:\n")
                notes.forEach {
                    append("  - ").append(SecretMasker.mask(it)).append('\n')
                }
            }
            if (escalatedToReplan) {
                append("ERROR ESCALATION: 2+ consecutive failures — replan the subgoal, do not repeat the same action.\n")
            }
        }
    }
}
