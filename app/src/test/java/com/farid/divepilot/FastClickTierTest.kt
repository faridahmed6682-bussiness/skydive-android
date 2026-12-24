package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the 1-2s click now-tier layer (FastClickTier.kt).
 * No Android, no org.json. Depends only on ActionPlan.kt types.
 */
class FastClickTierTest {

    private fun el(
        id: String,
        label: String,
        cx: Int,
        cy: Int,
        kind: String = "button",
        resId: String = "",
        state: String = "",
        context: String = ""
    ): ScreenElement = ScreenElement(
        id = id, kind = kind, label = label, cx = cx, cy = cy,
        left = (cx - 60).coerceAtLeast(0), top = (cy - 25).coerceAtLeast(0),
        right = (cx + 60).coerceAtMost(1000), bottom = (cy + 25).coerceAtMost(1000),
        resId = resId, state = state, context = context
    )

    // ---- Tier selector -------------------------------------------------

    @Test fun sensitiveGateOutranksEveryTier() {
        val d = ClickTierSelector.select(
            TierInputs(
                localRoutineAvailable = true, richTree = true,
                labeledInteractiveCount = 9, sensitiveGate = true
            )
        )
        assertEquals(ClickTier.GATE_HUMAN, d.tier)
        assertEquals(0, d.modelCalls)
        assertFalse(d.needsScreenshot)
    }

    @Test fun tier0LocalRoutineUsesNoModel() {
        val d = ClickTierSelector.select(
            TierInputs(localRoutineAvailable = true, richTree = true, labeledInteractiveCount = 5)
        )
        assertEquals(ClickTier.TIER0_LOCAL, d.tier)
        assertEquals(0, d.modelCalls)
        assertFalse(d.needsScreenshot)
    }

    @Test fun tier0NotUsedWhenStuckOrNoChange() {
        val stuck = ClickTierSelector.select(
            TierInputs(
                localRoutineAvailable = true, richTree = true,
                labeledInteractiveCount = 5, stuck = true
            )
        )
        assertEquals(ClickTier.TIER2_VISION_BADGE, stuck.tier)
        val noChange = ClickTierSelector.select(
            TierInputs(
                localRoutineAvailable = true, richTree = true,
                labeledInteractiveCount = 5, consecutiveNoChange = 1
            )
        )
        assertEquals(ClickTier.TIER1_TREE_INDEXED, noChange.tier)
    }

    @Test fun tier1RichTreeOneCallNoScreenshot() {
        val d = ClickTierSelector.select(
            TierInputs(richTree = true, labeledInteractiveCount = 4, interactiveCount = 12)
        )
        assertEquals(ClickTier.TIER1_TREE_INDEXED, d.tier)
        assertEquals(1, d.modelCalls)
        assertFalse(d.needsScreenshot)
    }

    @Test fun tier2OnlyWhenTreeCannotGround() {
        val sparse = ClickTierSelector.select(
            TierInputs(richTree = false, labeledInteractiveCount = 0, interactiveCount = 3)
        )
        assertEquals(ClickTier.TIER2_VISION_BADGE, sparse.tier)
        assertTrue(sparse.needsScreenshot)
        assertEquals(1, sparse.modelCalls)

        val canvas = ClickTierSelector.select(
            TierInputs(
                richTree = true, labeledInteractiveCount = 6,
                canvasLikeScreen = true
            )
        )
        assertEquals(ClickTier.TIER2_VISION_BADGE, canvas.tier)

        val noShot = ClickTierSelector.select(
            TierInputs(
                richTree = false, labeledInteractiveCount = 0,
                screenshotAvailable = false
            )
        )
        assertEquals(ClickTier.TIER1_TREE_INDEXED, noShot.tier)
        assertFalse(noShot.needsScreenshot)
    }

    @Test fun classifyExecutedMapsEngineTiers() {
        assertEquals(
            ClickTier.TIER0_LOCAL,
            ClickTierSelector.classifyExecuted("ActionCache", hasScreenshot = false, sensitiveGate = false)
        )
        assertEquals(
            ClickTier.TIER1_TREE_INDEXED,
            ClickTierSelector.classifyExecuted("Worker", hasScreenshot = false, sensitiveGate = false)
        )
        assertEquals(
            ClickTier.TIER2_VISION_BADGE,
            ClickTierSelector.classifyExecuted("Worker", hasScreenshot = true, sensitiveGate = false)
        )
        assertEquals(
            ClickTier.GATE_HUMAN,
            ClickTierSelector.classifyExecuted("Worker", hasScreenshot = true, sensitiveGate = true)
        )
    }

    // ---- Sensitive gate ------------------------------------------------

    @Test fun otpAndPaymentTargetsAreGated() {
        assertTrue(
            SensitiveGatePolicy.requiresHuman(
                AgentAction("type", text = "123456"), "login", "Enter OTP"
            )
        )
        assertTrue(
            SensitiveGatePolicy.requiresHuman(
                AgentAction("tap", 500, 500), "buy", "Pay now"
            )
        )
        assertTrue(
            SensitiveGatePolicy.requiresHuman(
                AgentAction("type", text = "x"), "login", "",
                focusedIsPassword = true
            )
        )
        assertFalse(
            SensitiveGatePolicy.requiresHuman(
                AgentAction("tap", 500, 500), "play video", "Play"
            )
        )
    }

    // ---- Indexed format + ranking --------------------------------------

    @Test fun rankingPutsGoalMatchFirstAndExcludesDisabled() {
        val elements = listOf(
            el("e1", "Home", 100, 900),
            el("e2", "Search", 500, 120),
            el("e3", "Search", 500, 300, state = "disabled"),
            el("e4", "Profile", 900, 900),
            el("e5", "Long video title text", 500, 500, kind = "text")
        )
        val ranked = IndexedCandidates.rank(elements, "tap Search")
        assertEquals("e2", ranked[0].element.id)
        assertEquals(1, ranked[0].index)
        assertTrue(ranked.none { it.element.id == "e3" })
        assertTrue(ranked.none { it.element.id == "e5" })
    }

    @Test fun indexedFormatIsCompactAndResolvable() {
        val screen = IndexedCandidates.format(
            listOf(el("e7", "Search", 500, 120), el("e9", "Home", 100, 900)),
            "search"
        )
        assertTrue(screen.text.contains("#1 [e7] button \"Search\" @500,120"))
        assertEquals("e7", screen.resolve(1)?.id)
        assertNull(screen.resolve(99))
    }

    @Test fun parseIndexReplyAcceptsOnlyUnambiguous() {
        assertEquals(3, IndexedCandidates.parseIndexReply("3"))
        assertEquals(3, IndexedCandidates.parseIndexReply("#3"))
        assertEquals(12, IndexedCandidates.parseIndexReply("tap 12"))
        assertEquals(4, IndexedCandidates.parseIndexReply("""{"index": 4}"""))
        assertNull(IndexedCandidates.parseIndexReply("tap 3 or 4"))
        assertNull(IndexedCandidates.parseIndexReply("the third one"))
        assertNull(IndexedCandidates.parseIndexReply(""))
    }

    // ---- Stale guard ----------------------------------------------------

    @Test fun staleGuardUsesLiveCoordinatesWhenTargetMoved() {
        val snap = el("e2", "Search", 500, 120, resId = "search_btn")
        val live = el("e5", "Search", 520, 180, resId = "search_btn")
        val token = ScreenSnapshotToken("com.example", 10L, "sigA", 1000L)
        val verdict = StaleSnapshotGuard.revalidate(
            AgentAction("tap", 500, 120, targetId = "e2"),
            snap, token, "com.example", listOf(live, el("e6", "Home", 100, 900))
        )
        assertTrue(verdict is Revalidation.Fresh)
        val fresh = verdict as Revalidation.Fresh
        assertEquals(520, fresh.action.x)
        assertEquals(180, fresh.action.y)
        assertEquals("e5", fresh.action.targetId)
        assertTrue(fresh.moved)
    }

    @Test fun staleGuardRejectsGoneAmbiguousAndWrongPackage() {
        val snap = el("e2", "Search", 500, 120)
        val token = ScreenSnapshotToken("com.example", 10L, "sigA", 1000L)
        val action = AgentAction("tap", 500, 120, targetId = "e2")

        val gone = StaleSnapshotGuard.revalidate(
            action, snap, token, "com.example",
            listOf(el("e6", "Home", 100, 900))
        )
        assertTrue(gone is Revalidation.Rejected)

        val ambiguous = StaleSnapshotGuard.revalidate(
            action, snap, token, "com.example",
            listOf(el("e8", "Search", 200, 200), el("e9", "Search", 800, 800))
        )
        assertTrue(ambiguous is Revalidation.Rejected)

        val wrongPkg = StaleSnapshotGuard.revalidate(
            action, snap, token, "com.other",
            listOf(el("e5", "Search", 500, 120))
        )
        assertTrue(wrongPkg is Revalidation.Rejected)
        assertEquals("package_changed", (wrongPkg as Revalidation.Rejected).reason)
    }

    @Test fun staleGuardRejectsFarDriftAndWeakIdentity() {
        val snap = el("e2", "Search", 100, 100, resId = "search_btn")
        val far = el("e5", "Search", 900, 900, resId = "search_btn")
        val drift = StaleSnapshotGuard.revalidate(
            AgentAction("tap", 100, 100, targetId = "e2"),
            snap, null, "com.example", listOf(far)
        )
        assertTrue(drift is Revalidation.Rejected)

        // Unlabeled icon still occupying the same bounds revalidates by
        // bounds identity; gone or ambiguous weak identity rejects.
        val weakSameBounds = StaleSnapshotGuard.revalidate(
            AgentAction("tap", 500, 500, targetId = "e3"),
            el("e3", "", 500, 500), null, "com.example",
            listOf(el("e3", "", 500, 500))
        )
        assertTrue(weakSameBounds is Revalidation.Fresh)
        val weakGone = StaleSnapshotGuard.revalidate(
            AgentAction("tap", 500, 500, targetId = "e3"),
            el("e3", "", 500, 500), null, "com.example",
            listOf(el("e9", "Home", 100, 900))
        )
        assertTrue(weakGone is Revalidation.Rejected)
    }

    @Test fun snapshotTokenReuseNeedsExactLiveMatch() {
        val token = ScreenSnapshotToken("com.example", 42L, "sigA", 1000L)
        assertTrue(token.matchesLive("com.example", 42L, "sigA"))
        assertFalse(token.matchesLive("com.example", 43L, "sigA"))
        assertFalse(token.matchesLive("com.example", 42L, "sigB"))
        assertFalse(token.matchesLive("com.other", 42L, "sigA"))
    }

    // ---- Refresh bundling ------------------------------------------------

    @Test fun refreshBundleCarriesResultAndNextScreenInOneTurn() {
        val bundle = RefreshBundling.bundle(
            action = AgentAction("tap", 500, 120, targetId = "e2"),
            actionOk = true,
            nextPkg = "com.example", nextSeq = 43L, nextSig = "sigB",
            nextElements = listOf(el("e1", "Play", 500, 500)),
            goal = "play", capturedAtMs = 2000L, note = "screen changed"
        )
        assertTrue(bundle != null)
        val text = bundle!!.nextTurnText("play the video")
        assertTrue(text.contains("Previous action: tap [e2] -> ok"))
        assertTrue(text.contains("#1 [e1] button \"Play\""))
        assertTrue(bundle.isReusable("com.example", 43L, "sigB", steeringPending = false))
        assertFalse(bundle.isReusable("com.example", 44L, "sigB", steeringPending = false))
        assertFalse(bundle.isReusable("com.example", 43L, "sigB", steeringPending = true))
    }

    @Test fun canBundleRejectsSensitiveQueuedAndSteering() {
        assertTrue(RefreshBundling.canBundle(true, false, 0, false, false))
        assertFalse(RefreshBundling.canBundle(true, true, 0, false, false))
        assertFalse(RefreshBundling.canBundle(true, false, 1, false, false))
        assertFalse(RefreshBundling.canBundle(true, false, 0, true, false))
        assertFalse(RefreshBundling.canBundle(false, false, 0, false, false))
        assertFalse(RefreshBundling.canBundle(true, false, 0, false, true))
    }

    // ---- Adaptive settle --------------------------------------------------

    @Test fun settlePoliciesStayInsideQuietAndCapBands() {
        val cases = listOf(
            AdaptiveSettlePolicy.forAction("tap", fastTier = true, browser = false),
            AdaptiveSettlePolicy.forAction("tap", fastTier = false, browser = false),
            AdaptiveSettlePolicy.forAction("tap", fastTier = false, browser = true),
            AdaptiveSettlePolicy.forAction("enter", fastTier = false, browser = false),
            AdaptiveSettlePolicy.forAction("type", fastTier = true, browser = false),
            AdaptiveSettlePolicy.forAction("scroll_down", fastTier = false, browser = false),
            AdaptiveSettlePolicy.forAction("back", fastTier = false, browser = false)
        )
        for (p in cases) {
            assertTrue("quiet ${p.quietMs}", p.quietMs in 40L..120L)
            assertTrue("cap ${p.capMs}", p.capMs in 320L..1100L)
        }
        // Caps restored to the pre-layer budgets: never slower than before.
        assertEquals(1100L, AdaptiveSettlePolicy.forAction("enter", false, false).capMs)
        assertEquals(1100L, AdaptiveSettlePolicy.forAction("tap", false, true).capMs)
        assertEquals(620L, AdaptiveSettlePolicy.forAction("scroll_down", false, false).capMs)
        assertEquals(320L, AdaptiveSettlePolicy.forAction("type", true, false).capMs)
        assertEquals(440L, AdaptiveSettlePolicy.forAction("tap", true, false).capMs)
        assertEquals(
            440L,
            AdaptiveSettlePolicy.forAction("tap", false, false, hasTargetId = true).capMs
        )
        assertEquals(560L, AdaptiveSettlePolicy.forAction("tap", false, false).capMs)
        assertEquals(560L, AdaptiveSettlePolicy.forAction("back", false, false).capMs)
    }

    @Test fun settleDecisionWaitsForQuietThenCaps() {
        val policy = SettlePolicy(quietMs = 100L, capMs = 750L)
        assertEquals(
            SettleDecision.WAIT,
            AdaptiveSettlePolicy.decide(policy, elapsedMs = 200, msSinceLastChange = 40, sawChange = true)
        )
        assertEquals(
            SettleDecision.SETTLED,
            AdaptiveSettlePolicy.decide(policy, elapsedMs = 300, msSinceLastChange = 100, sawChange = true)
        )
        assertEquals(
            SettleDecision.WAIT,
            AdaptiveSettlePolicy.decide(policy, elapsedMs = 300, msSinceLastChange = 300, sawChange = false)
        )
        assertEquals(
            SettleDecision.TIMED_OUT_NO_CHANGE,
            AdaptiveSettlePolicy.decide(policy, elapsedMs = 750, msSinceLastChange = 750, sawChange = false)
        )
        assertEquals(
            SettleDecision.TIMED_OUT_CHANGED,
            AdaptiveSettlePolicy.decide(policy, elapsedMs = 750, msSinceLastChange = 10, sawChange = true)
        )
    }

    // ---- History trim ------------------------------------------------------

    @Test fun historyTrimKeepsRecentPinsSteeringAndRedactsSecrets() {
        val history = ArrayList<String>()
        history.add("USER VOICE STEERING (HIGHEST PRIORITY): play cricket")
        for (i in 1..20) history.add("tap button$i -> ok")
        history.add("type otp 482913 into field")
        val result = FastHistoryTrim.trim(history, maxRecent = 6, maxChars = 2400)
        assertTrue(result.lines.any { "STEERING" in it })
        assertTrue(result.lines.any { it.startsWith("Earlier (") })
        assertTrue(result.lines.none { "482913" in it })
        assertTrue(result.dropped > 0)
        assertTrue(result.savedChars > 0)
        assertEquals("type otp •••• into field", result.lines.last())
    }

    @Test fun historyTrimRespectsCharBudget() {
        val history = (1..30).map { "tap " + "x".repeat(180) + " $it" }
        val result = FastHistoryTrim.trim(history, maxRecent = 10, maxChars = 900)
        assertTrue(result.lines.sumOf { it.length + 1 } <= 900 || result.lines.size <= 4)
    }

    // ---- Planner / operator split -------------------------------------------

    @Test fun roleContractsSeparatePlanningFromTapping() {
        val planner = PlannerOperatorSplit.contractFor(ClickTier.TIER1_TREE_INDEXED, needsReplan = true)
        assertEquals(AgentRole.PLANNER, planner.role)
        assertFalse(planner.mayExecute)
        assertTrue(planner.mayReplan)

        val operator = PlannerOperatorSplit.contractFor(ClickTier.TIER1_TREE_INDEXED, needsReplan = false)
        assertEquals(AgentRole.OPERATOR, operator.role)
        assertTrue(operator.mayExecute)
        assertFalse(operator.mayReplan)
        assertEquals(1, operator.modelCalls)

        val local = PlannerOperatorSplit.contractFor(ClickTier.TIER0_LOCAL, needsReplan = false)
        assertEquals(0, local.modelCalls)

        val gate = PlannerOperatorSplit.contractFor(ClickTier.GATE_HUMAN, needsReplan = false)
        assertEquals(AgentRole.GATE, gate.role)
        assertFalse(gate.mayExecute)
    }

    @Test fun operatorReplyValidationGatesSensitiveIndex() {
        val screen = IndexedCandidates.format(
            listOf(el("e1", "Play", 500, 400), el("e2", "Pay now", 500, 600)),
            "play"
        )
        val playIndex = screen.entries.first { it.element.id == "e1" }.index
        val payIndex = screen.entries.first { it.element.id == "e2" }.index
        val ok = PlannerOperatorSplit.validateOperatorReply("$playIndex", screen, "play video")
        assertTrue(ok is PlannerOperatorSplit.OperatorReply.TapIndex)
        val gated = PlannerOperatorSplit.validateOperatorReply("$payIndex", screen, "play video")
        assertTrue(gated is PlannerOperatorSplit.OperatorReply.Invalid)
        val cmd = PlannerOperatorSplit.validateOperatorReply("takeover", screen, "play")
        assertTrue(cmd is PlannerOperatorSplit.OperatorReply.Command)
        val bad = PlannerOperatorSplit.validateOperatorReply("99", screen, "play")
        assertTrue(bad is PlannerOperatorSplit.OperatorReply.Invalid)
    }

    // ---- Timing receipt -------------------------------------------------------

    @Test fun timingReceiptComputesP50P95PerTier() {
        val recorder = TimingRecorder()
        listOf(100L, 200L, 300L, 400L, 1000L).forEach {
            recorder.record(TimingSample(ClickTier.TIER0_LOCAL, it, modelCalls = 0))
        }
        listOf(1500L, 2500L).forEach {
            recorder.record(TimingSample(ClickTier.TIER1_TREE_INDEXED, it, modelCalls = 1))
        }
        val receipt = recorder.receipt()
        assertEquals(7, receipt.count)
        assertEquals(400L, receipt.p50Ms)
        assertEquals(2500L, receipt.p95Ms)
        assertEquals(100L, receipt.minMs)
        assertEquals(2500L, receipt.maxMs)
        assertEquals(71, receipt.zeroModelPct)
        assertEquals(85, receipt.within2sPct)
        val tier0 = receipt.perTier.first { it.tier == ClickTier.TIER0_LOCAL }
        assertEquals(300L, tier0.p50Ms)
        assertEquals(1000L, tier0.p95Ms)
        assertTrue(receipt.format().contains("p50=400ms"))
    }

    @Test fun timingRecorderCapsAndIgnoresNegative() {
        val recorder = TimingRecorder(cap = 10)
        recorder.record(TimingSample(ClickTier.TIER0_LOCAL, -5L))
        assertEquals(0, recorder.count)
        repeat(15) { recorder.record(TimingSample(ClickTier.TIER0_LOCAL, 100L + it)) }
        assertEquals(10, recorder.count)
        assertEquals(105L, recorder.snapshot().first().totalMs)
        assertEquals("", TimingRecorder().receipt().format())
    }
}
