package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the Mobile-Agent / AutoGLM handoff / OmniParser
 * grounding / Skyfall bubble layers. No Android, no org.json.
 */

class MobileAgentLayerTest {
    @Test fun abcMappingMatchesMobileAgentSemantics() {
        assertEquals(
            ReflectionABC.A,
            ReflectionABC.fromVerdict(ReflectionVerdict.PROGRESSED, executedOk = true)
        )
        assertEquals(
            ReflectionABC.A,
            ReflectionABC.fromVerdict(ReflectionVerdict.SMALL_CHANGE, executedOk = true)
        )
        assertEquals(
            ReflectionABC.B,
            ReflectionABC.fromVerdict(
                ReflectionVerdict.APP_SWITCHED, executedOk = true, wrongPage = true
            )
        )
        assertEquals(
            ReflectionABC.C,
            ReflectionABC.fromVerdict(ReflectionVerdict.NO_CHANGE, executedOk = true)
        )
        assertEquals(
            ReflectionABC.C,
            ReflectionABC.fromVerdict(ReflectionVerdict.PROGRESSED, executedOk = false)
        )
        assertEquals(ReflectionABC.B, ReflectionABC.fromLetter("b"))
        assertNull(ReflectionABC.fromLetter("z"))
    }

    @Test fun subgoalStatesEvidenceAndCompletion() {
        val tracker = MobileAgentTracker(listOf("open app", "search cricket", "play video"))
        assertEquals(SubgoalStatus.ACTIVE, tracker.subgoals[0].status)
        assertEquals(SubgoalStatus.PENDING, tracker.subgoals[1].status)
        val r = tracker.recordReflection(
            ReflectionABC.A, evidence = "app opened", subgoalComplete = true
        )
        assertEquals(MobileAgentDecision.CONTINUE, r.decision)
        assertEquals(SubgoalStatus.DONE, tracker.subgoals[0].status)
        assertTrue(tracker.subgoals[0].evidence.any { "app opened" in it })
        assertEquals(SubgoalStatus.ACTIVE, tracker.subgoals[1].status)
        assertEquals(1, tracker.currentIndex)
        assertEquals(1, tracker.doneCount)
        assertTrue(tracker.promptBlock().contains("[done]"))
        assertTrue(tracker.promptBlock().contains("[active]"))
    }

    @Test fun twoConsecutiveFailuresEscalateToReplanOnce() {
        val tracker = MobileAgentTracker(listOf("open app", "search"))
        val first = tracker.recordReflection(ReflectionABC.C, evidence = "no change")
        assertEquals(MobileAgentDecision.CONTINUE, first.decision)
        assertEquals(1, first.consecutiveFailures)
        val second = tracker.recordReflection(ReflectionABC.B, evidence = "wrong page")
        assertEquals(MobileAgentDecision.REPLAN, second.decision)
        assertEquals(2, second.consecutiveFailures)
        assertEquals(SubgoalStatus.FAILED, tracker.subgoals[0].status)
        assertTrue(tracker.escalatedToReplan)
        // Third failure in the same streak does not spam another escalation.
        val third = tracker.recordReflection(ReflectionABC.C)
        assertEquals(MobileAgentDecision.CONTINUE, third.decision)
        // Success clears the streak and revives the failed subgoal.
        val ok = tracker.recordReflection(ReflectionABC.A)
        assertEquals(0, ok.consecutiveFailures)
        assertEquals(SubgoalStatus.ACTIVE, tracker.subgoals[0].status)
        assertFalse(tracker.escalatedToReplan)
    }

    @Test fun singleWrongPageReturnsToPrevious() {
        val tracker = MobileAgentTracker(listOf("open settings", "tap wifi"))
        val r = tracker.recordReflection(ReflectionABC.B)
        assertEquals(MobileAgentDecision.RETURN_TO_PREVIOUS, r.decision)
    }

    @Test fun adoptPlanPreservesProgressInsteadOfResettingToZero() {
        val tracker = MobileAgentTracker(listOf("open YouTube", "search cricket", "play"))
        tracker.recordReflection(ReflectionABC.A, subgoalComplete = true)
        assertEquals(1, tracker.currentIndex)
        // Async planner returns a reworded full plan with no textual overlap.
        tracker.adoptPlan(listOf("launch video app", "find cricket match", "start playback"))
        assertEquals(1, tracker.currentIndex)
        assertEquals(SubgoalStatus.DONE, tracker.subgoals[0].status)
        assertEquals(SubgoalStatus.ACTIVE, tracker.subgoals[1].status)
        assertEquals(1, tracker.toTaskPlan().currentIndex)
    }

    @Test fun adoptPlanCarriesMatchingSubgoalStateAndRevivesFailed() {
        val tracker = MobileAgentTracker(listOf("open app", "search cricket"))
        tracker.recordReflection(ReflectionABC.C)
        tracker.recordReflection(ReflectionABC.C)
        assertEquals(SubgoalStatus.FAILED, tracker.subgoals[0].status)
        tracker.adoptPlan(listOf("open app", "search cricket highlights", "play"))
        assertEquals(SubgoalStatus.ACTIVE, tracker.subgoals[0].status)
        assertEquals(0, tracker.consecutiveFailures)
        assertFalse(tracker.escalatedToReplan)
    }

    @Test fun importantNotesAreCappedDedupedAndSecretFree() {
        val tracker = MobileAgentTracker(listOf("shop"), maxNotes = 3, maxNotesChars = 120)
        assertTrue(tracker.addImportantNote("price is 450 taka"))
        assertFalse(tracker.addImportantNote("price is 450 taka"))
        assertFalse(tracker.addImportantNote("otp is 123456"))
        assertFalse(tracker.addImportantNote("password hunter2 99"))
        assertTrue(tracker.addImportantNote("shop closes at 10 pm"))
        assertTrue(tracker.addImportantNote("delivery charge 60 taka"))
        assertTrue(tracker.addImportantNote("seller name Rahim"))
        assertEquals(3, tracker.importantNotes.size)
        assertFalse(tracker.importantNotes.any { "123456" in it })
        assertTrue(tracker.importantNotes.sumOf { it.length } <= 120 + 160)
    }

    @Test fun trackerFromAdvancedTaskPlanKeepsIndex() {
        val tracker = MobileAgentTracker(TaskPlan(listOf("a step", "b step", "c step"), 2))
        assertEquals(2, tracker.currentIndex)
        assertEquals(2, tracker.doneCount)
        assertEquals("c step", tracker.activeSubgoal?.text)
    }
}

class AutoGlmHandoffTest {
    private fun signal(
        label: String = "",
        hint: String = "",
        resId: String = "",
        autofill: List<String> = emptyList(),
        isPassword: Boolean = false,
        isEditable: Boolean = false,
        isClickable: Boolean = false,
        isFocused: Boolean = false,
        left: Int = 100,
        top: Int = 400,
        right: Int = 900,
        bottom: Int = 470,
        maxTextLength: Int = -1
    ) = HandoffNodeSignal(
        label = label, hint = hint, resId = resId, autofillHints = autofill,
        isPassword = isPassword, isEditable = isEditable, isClickable = isClickable,
        isFocused = isFocused, left = left, top = top, right = right, bottom = bottom,
        maxTextLength = maxTextLength
    )

    @Test fun focusedPasswordNodeHandsOff() {
        val d = HandoffDetector.detect(
            listOf(signal(isPassword = true, isEditable = true, isFocused = true))
        )
        assertNotNull(d)
        assertEquals(HandoffKind.PASSWORD, d!!.kind)
        assertEquals("is_password_node", d.evidenceCode)
    }

    @Test fun unfocusedPasswordFieldDoesNotBlockNavigation() {
        // Login screen merely showing a password field: agent may still tap
        // "Create account" / "Forgot password" under SafetyGate.
        val d = HandoffDetector.detect(
            listOf(
                signal(isPassword = true, isEditable = true, isFocused = false),
                signal(label = "Create account", isClickable = true)
            ),
            activeSubgoal = "create account বাটনে চাপ দাও"
        )
        assertNull(d)
    }

    @Test fun passwordAutofillHintHandsOffForHumanSubgoal() {
        val d = HandoffDetector.detect(
            listOf(signal(autofill = listOf("password"), isEditable = true)),
            activeSubgoal = "password দিয়ে login করো"
        )
        assertEquals(HandoffKind.PASSWORD, d?.kind)
    }

    @Test fun forgotPasswordLinkAloneDoesNotHandOff() {
        val d = HandoffDetector.detect(
            listOf(signal(label = "Forgot password?", isClickable = true)),
            activeSubgoal = "forgot password চাপ দাও"
        )
        assertNull(d)
    }

    @Test fun otpWordingNeedsEditableOrButtonContext() {
        // Article mentioning OTP, nothing to type into: no handoff.
        assertNull(
            HandoffDetector.detect(
                listOf(signal(label = "What is an OTP verification code?"))
            )
        )
        // Same wording with an editable field: handoff.
        val d = HandoffDetector.detect(
            listOf(
                signal(label = "Enter verification code"),
                signal(hint = "code", isEditable = true, isFocused = true)
            )
        )
        assertEquals(HandoffKind.OTP, d?.kind)
    }

    @Test fun bengaliOtpWordingHandsOff() {
        val d = HandoffDetector.detect(
            listOf(signal(label = "যাচাই কোড দিন", isEditable = true, isFocused = true))
        )
        assertEquals(HandoffKind.OTP, d?.kind)
    }

    @Test fun smsOtpAutofillHandsOff() {
        val d = HandoffDetector.detect(
            listOf(signal(autofill = listOf("smsOTP"), isEditable = true))
        )
        assertEquals(HandoffKind.OTP, d?.kind)
        assertEquals("otp_autofill_hint", d?.evidenceCode)
    }

    @Test fun splitOtpBoxesHandOff() {
        val boxes = (0 until 6).map { i ->
            signal(
                isEditable = true,
                left = 120 + i * 120, right = 210 + i * 120,
                top = 420, bottom = 500, maxTextLength = 1
            )
        }
        assertTrue(HandoffDetector.looksLikeSplitOtp(boxes))
        assertEquals(HandoffKind.OTP, HandoffDetector.detect(boxes)?.kind)
        // Three boxes is not a split OTP row.
        assertFalse(HandoffDetector.looksLikeSplitOtp(boxes.take(3)))
    }

    @Test fun captchaHandsOff() {
        val d = HandoffDetector.detect(
            listOf(signal(label = "I'm not a robot", isClickable = true))
        )
        assertEquals(HandoffKind.CAPTCHA, d?.kind)
        val bn = HandoffDetector.detect(
            listOf(signal(label = "আমি রোবট নই", isClickable = true))
        )
        assertEquals(HandoffKind.CAPTCHA, bn?.kind)
    }

    @Test fun blackSecureFrameHandsOffOnlyWithoutUsableTree() {
        val d = HandoffDetector.detect(
            emptyList(), blackFrame = true, hasUsableElements = false
        )
        assertEquals(HandoffKind.SECURE_SCREEN, d?.kind)
        // Black screenshot but a usable accessibility tree: keep working.
        assertNull(
            HandoffDetector.detect(
                listOf(signal(label = "Balance", isClickable = true)),
                blackFrame = true, hasUsableElements = true
            )
        )
    }

    @Test fun subgoalRiskClassification() {
        assertEquals(
            SubgoalRisk.HUMAN_ONLY,
            HandoffDetector.subgoalRisk("OTP কোড বসাও")
        )
        assertEquals(
            SubgoalRisk.HUMAN_ONLY,
            HandoffDetector.subgoalRisk("enter password")
        )
        assertEquals(
            SubgoalRisk.HUMAN_ONLY,
            HandoffDetector.subgoalRisk("পাসওয়ার্ড দিয়ে লগইন করো")
        )
        assertEquals(SubgoalRisk.NONE, HandoffDetector.subgoalRisk("forgot password চাপ দাও"))
        assertEquals(SubgoalRisk.NONE, HandoffDetector.subgoalRisk("pin the post"))
        assertEquals(
            SubgoalRisk.CONFIRM_BEFORE,
            HandoffDetector.subgoalRisk("টাকা পাঠাও বিকাশে")
        )
        assertEquals(
            SubgoalRisk.CONFIRM_BEFORE,
            HandoffDetector.subgoalRisk("delete the photo")
        )
        assertEquals(SubgoalRisk.NONE, HandoffDetector.subgoalRisk("search cricket"))
    }

    @Test fun checkpointIsSecretFreeAndRoundTrips() {
        val cp = HandoffCheckpoint.create(
            goal = "login with otp 123456",
            step = 4,
            subgoal = "enter code 987654",
            kind = HandoffKind.OTP,
            pkg = "com.example.app",
            history = listOf("tap login", "typed pin 4321"),
            nowMs = 1000L
        )
        val encoded = cp.encode()
        assertFalse(encoded.contains("123456"))
        assertFalse(encoded.contains("987654"))
        assertFalse(encoded.contains("4321"))
        val decoded = HandoffCheckpoint.decode(encoded)
        assertNotNull(decoded)
        assertEquals(HandoffKind.OTP, decoded!!.kind)
        assertEquals(4, decoded.step)
        assertEquals("com.example.app", decoded.pkg)
        assertTrue(cp.resumeNote().contains("HANDOFF RESUME"))
        assertFalse(cp.resumeNote().contains("987654"))
        assertNull(HandoffCheckpoint.decode("garbage"))
        assertNull(HandoffCheckpoint.decode(null))
    }

    @Test fun suppressionPreventsImmediateRetrigger() {
        val d = HandoffDecision(
            HandoffKind.PASSWORD, SubgoalRisk.HUMAN_ONLY, "reason", "code"
        )
        val sig = d.signature("com.example", "screen|3")
        assertTrue(HandoffDetector.shouldSuppress(d, "com.example", "screen|3", sig))
        assertFalse(HandoffDetector.shouldSuppress(d, "com.example", "other|5", sig))
        assertFalse(HandoffDetector.shouldSuppress(d, "com.example", "screen|3", ""))
    }
}

class OmniGroundingTest {
    private fun el(
        id: String,
        kind: String = "button",
        label: String = "",
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        state: String = ""
    ) = ScreenElement(
        id = id, kind = kind, label = label,
        cx = (left + right) / 2, cy = (top + bottom) / 2,
        left = left, top = top, right = right, bottom = bottom,
        state = state
    )

    @Test fun outOfRangeRejectedNeverClamped() {
        val v = OmniGroundingValidator.validateAndSnap(1400, 500, emptyList())
        assertTrue(v is GroundingVerdict.Rejected)
        assertTrue(
            OmniGroundingValidator.validateAndSnap(500, -5, emptyList())
                is GroundingVerdict.Rejected
        )
        assertTrue(OmniGroundingValidator.isValidPoint(0, 1000))
        assertFalse(OmniGroundingValidator.isValidPoint(1001, 0))
    }

    @Test fun pointInsideBoxSnapsToCentre() {
        val btn = el("e1", label = "Search", left = 800, top = 80, right = 960, bottom = 160)
        val v = OmniGroundingValidator.validateAndSnap(820, 95, listOf(btn))
        assertTrue(v is GroundingVerdict.Accepted)
        v as GroundingVerdict.Accepted
        assertEquals(880, v.x)
        assertEquals(120, v.y)
        assertEquals("e1", v.element?.id)
        assertTrue(v.snapped)
    }

    @Test fun nestedBoxesResolveToSmallest() {
        val card = el("e1", label = "Card", left = 50, top = 300, right = 950, bottom = 600)
        val btn = el("e2", label = "Play", left = 400, top = 420, right = 600, bottom = 500)
        val v = OmniGroundingValidator.validateAndSnap(500, 460, listOf(card, btn))
        assertTrue(v is GroundingVerdict.Accepted)
        assertEquals("e2", (v as GroundingVerdict.Accepted).element?.id)
    }

    @Test fun ambiguousSameSizeOverlapRejected() {
        val a = el("e1", label = "A", left = 100, top = 400, right = 500, bottom = 500)
        val b = el("e2", label = "B", left = 300, top = 400, right = 700, bottom = 500)
        val v = OmniGroundingValidator.validateAndSnap(400, 450, listOf(a, b))
        assertTrue(v is GroundingVerdict.Rejected)
    }

    @Test fun nearMissSnapsOnlyWhenUnambiguous() {
        val btn = el("e1", label = "Send", left = 820, top = 880, right = 960, bottom = 960)
        val v = OmniGroundingValidator.validateAndSnap(800, 920, listOf(btn))
        assertTrue(v is GroundingVerdict.Accepted)
        assertEquals("e1", (v as GroundingVerdict.Accepted).element?.id)

        val left = el("e1", label = "Left", left = 380, top = 400, right = 470, bottom = 480)
        val right = el("e2", label = "Right", left = 530, top = 400, right = 620, bottom = 480)
        val ambiguous = OmniGroundingValidator.validateAndSnap(500, 440, listOf(left, right))
        assertTrue(ambiguous is GroundingVerdict.Rejected)
    }

    @Test fun rawPointKeptForCanvasWhenNoBoxNear() {
        val btn = el("e1", label = "Menu", left = 0, top = 0, right = 100, bottom = 80)
        val v = OmniGroundingValidator.validateAndSnap(500, 600, listOf(btn))
        assertTrue(v is GroundingVerdict.Accepted)
        v as GroundingVerdict.Accepted
        assertEquals(500, v.x)
        assertNull(v.element)
        assertTrue(
            OmniGroundingValidator.validateAndSnap(
                500, 600, listOf(btn), allowRawPoint = false
            ) is GroundingVerdict.Rejected
        )
    }

    @Test fun dedupeAndCapDropsInvalidAndDuplicates() {
        val a = el("v1", label = "Search", left = 800, top = 80, right = 960, bottom = 160)
        val dup = el("v2", label = "Search", left = 802, top = 82, right = 958, bottom = 158)
        // Partially offscreen: clipped to the visible part, not dropped.
        val partial = el("v3", label = "Edge", left = 900, top = 300, right = 1400, bottom = 380)
        // Fully offscreen: dropped.
        val offscreen = el("v5", label = "Gone", left = 1100, top = 80, right = 1400, bottom = 160)
        val other = el("v4", label = "Home", left = 40, top = 900, right = 200, bottom = 970)
        val out = OmniGroundingValidator.dedupeAndCap(
            listOf(a, dup, partial, offscreen, other), cap = 10
        )
        assertEquals(3, out.size)
        assertEquals("v1", out[0].id)
        assertEquals("v3", out[1].id)
        assertEquals(1000, out[1].right)
        assertTrue(out[1].cx in out[1].left..out[1].right)
        assertEquals("v4", out[2].id)
        assertEquals(1, OmniGroundingValidator.dedupeAndCap(listOf(a, other), cap = 1).size)
    }

    @Test fun omniParserRejectsOutOfRangeBoxAndDedupes() {
        val json = """
            {"parsed_content_list": [
              {"bbox": [0.8, 0.08, 0.96, 0.16], "content": "Search", "type": "icon"},
              {"bbox": [0.802, 0.082, 0.958, 0.158], "content": "Search", "type": "icon"},
              {"bbox": [900, 80, 1400, 160], "content": "Edge", "type": "icon"}
            ]}
        """.trimIndent()
        val elems = OmniParserClient.parseResponse(json)
        // Search (deduped) + Edge clipped to the screen edge.
        assertEquals(2, elems.size)
        assertEquals("v1", elems[0].id)
        assertEquals("Search", elems[0].label)
        assertEquals("Edge", elems[1].label)
        assertEquals(1000, elems[1].right)
    }
}

class SkyfallBubbleTest {
    @Test fun bengaliLabelsForEveryState() {
        for (state in BubbleState.values()) {
            assertTrue(SkyfallBubble.statusBn(state).isNotBlank())
            assertTrue(SkyfallBubble.glyph(state).isNotBlank())
            assertTrue(SkyfallBubble.contentDescriptionBn(state).contains("বাবল"))
        }
        assertEquals("থামাও", SkyfallBubble.STOP_LABEL_BN)
        assertEquals("বিরতি", SkyfallBubble.PAUSE_LABEL_BN)
        assertEquals("চালিয়ে যাও", SkyfallBubble.RESUME_LABEL_BN)
        assertTrue(SkyfallBubble.statusBn(BubbleState.LISTENING).contains("শুনছি"))
        assertTrue(SkyfallBubble.statusBn(BubbleState.WORKING).contains("কাজ করছি"))
        assertTrue(SkyfallBubble.statusBn(BubbleState.CONFIRM).contains("অনুমতি"))
    }

    @Test fun voiceFlowTransitions() {
        var s = BubbleState.IDLE
        s = SkyfallBubble.transition(s, BubbleEvent.TAP_TO_TALK)
        assertEquals(BubbleState.LISTENING, s)
        s = SkyfallBubble.transition(s, BubbleEvent.VOICE_HEARD)
        assertEquals(BubbleState.WORKING, s)
        s = SkyfallBubble.transition(s, BubbleEvent.CONFIRM_NEEDED)
        assertEquals(BubbleState.CONFIRM, s)
        s = SkyfallBubble.transition(s, BubbleEvent.CONFIRMED)
        assertEquals(BubbleState.WORKING, s)
        s = SkyfallBubble.transition(s, BubbleEvent.SPEAK_STARTED)
        assertEquals(BubbleState.SPEAKING, s)
        s = SkyfallBubble.transition(s, BubbleEvent.SPEAK_FINISHED)
        assertEquals(BubbleState.IDLE, s)
    }

    @Test fun stopPauseResumeAndErrorPaths() {
        assertEquals(
            BubbleState.PAUSED,
            SkyfallBubble.transition(BubbleState.WORKING, BubbleEvent.STOP_REQUESTED)
        )
        assertEquals(
            BubbleState.LISTENING,
            SkyfallBubble.transition(BubbleState.PAUSED, BubbleEvent.RESUME_REQUESTED)
        )
        assertEquals(
            BubbleState.ERROR,
            SkyfallBubble.transition(BubbleState.WORKING, BubbleEvent.FAILED)
        )
        assertEquals(
            BubbleState.DONE,
            SkyfallBubble.transition(BubbleState.WORKING, BubbleEvent.FINISHED)
        )
        assertEquals(
            BubbleState.IDLE,
            SkyfallBubble.transition(BubbleState.ERROR, BubbleEvent.RESET)
        )
        // Invalid event keeps the current state instead of jumping.
        assertEquals(
            BubbleState.IDLE,
            SkyfallBubble.transition(BubbleState.IDLE, BubbleEvent.CONFIRMED)
        )
        assertTrue(SkyfallBubble.showsStop(BubbleState.WORKING))
        assertFalse(SkyfallBubble.showsStop(BubbleState.DONE))
        assertTrue(SkyfallBubble.showsResume(BubbleState.PAUSED))
    }

    @Test fun stateMachineWrapper() {
        val machine = BubbleStateMachine()
        assertEquals(BubbleState.IDLE, machine.state)
        machine.onEvent(BubbleEvent.TAP_TO_TALK)
        assertEquals(BubbleState.LISTENING, machine.state)
        machine.set(BubbleState.WORKING)
        assertEquals(BubbleState.WORKING, machine.state)
    }
}
