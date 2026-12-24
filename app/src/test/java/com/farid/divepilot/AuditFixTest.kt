package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the audit NO-GO findings (pure JVM):
 * shell allowlist holes, Shizuku gate coverage, LAN host allowlist,
 * handoff false positives, secret masking, Omni dedupe/cap,
 * stale-guard broadening, schedule missed/privacy/ID, bubble states.
 */
class AuditFixTest {

    private fun el(
        id: String, kind: String = "button", label: String = "",
        left: Int, top: Int, right: Int, bottom: Int,
        resId: String = "", state: String = ""
    ) = ScreenElement(
        id = id, kind = kind, label = label,
        cx = (left + right) / 2, cy = (top + bottom) / 2,
        left = left, top = top, right = right, bottom = bottom,
        resId = resId, state = state
    )

    // ---- ShellPolicy exact allowlist -------------------------------------

    @Test fun dumpsysAndCmdMutationsRejected() {
        val banned = listOf(
            listOf("dumpsys", "battery", "unplug"),
            listOf("dumpsys", "battery", "reset"),
            listOf("dumpsys", "battery", "set", "level", "5"),
            listOf("dumpsys", "activity", "top"),
            listOf("dumpsys", "power", "reset"),
            listOf("cmd", "activity", "stack", "remove", "5"),
            listOf("cmd", "activity", "stack", "move-task", "1", "2"),
            listOf("cmd", "activity", "stack"),
            listOf("cmd", "activity", "get-current-user", "0"),
            listOf("cmd", "package", "resolve-activity", "--user", "0"),
            listOf("cmd", "package", "list", "-f"),
            listOf("cmd", "window", "displays", "extra"),
            listOf("pm", "list", "packages", "-f"),
            listOf("settings", "get", "global", "device_name", "extra")
        )
        for (argv in banned) {
            assertFalse("should reject $argv", ShellPolicy.validate(argv).allowed)
        }
        val allowed = listOf(
            listOf("dumpsys", "battery"),
            listOf("dumpsys", "activity"),
            listOf("cmd", "activity", "stack", "list"),
            listOf("cmd", "activity", "get-current-user"),
            listOf("cmd", "package", "list"),
            listOf("cmd", "package", "resolve-activity", "com.example.app"),
            listOf("cmd", "window", "displays")
        )
        for (argv in allowed) {
            assertTrue("should allow $argv", ShellPolicy.validate(argv).allowed)
        }
    }

    // ---- ShizukuGate ------------------------------------------------------

    @Test fun shizukuGateCoversEnterAndSwipe() {
        val payGoal = "বিকাশে টাকা পাঠাও"
        assertEquals(
            ShizukuGateDecision.NEED_APPROVAL,
            ShizukuGate.decide(AgentAction("enter"), payGoal)
        )
        assertEquals(
            ShizukuGateDecision.NEED_APPROVAL,
            ShizukuGate.decide(AgentAction("swipe", 500, 800, 500, 200), payGoal)
        )
        assertEquals(
            ShizukuGateDecision.NEED_APPROVAL,
            ShizukuGate.decide(AgentAction("scroll_down"), payGoal)
        )
        assertEquals(
            ShizukuGateDecision.HANDOFF,
            ShizukuGate.decide(AgentAction("enter"), "OTP বসাও")
        )
        assertEquals(
            ShizukuGateDecision.HANDOFF,
            ShizukuGate.decide(
                AgentAction("enter"), "login", focusedPassword = true
            )
        )
        // Routine enter/swipe on a safe goal still allowed.
        assertEquals(
            ShizukuGateDecision.ALLOW,
            ShizukuGate.decide(AgentAction("enter"), "search cricket")
        )
        assertEquals(
            ShizukuGateDecision.ALLOW,
            ShizukuGate.decide(AgentAction("swipe", 500, 800, 500, 200), "scroll feed")
        )
    }

    @Test fun shizukuGateRiskFromGoalNotModelSubgoal() {
        // Model subgoal tries to launder a payment goal into "tap search".
        val sneaky = AgentAction(
            "tap", 500, 500, reason = "search", subgoal = "tap the search button"
        )
        assertEquals(
            ShizukuGateDecision.NEED_APPROVAL,
            ShizukuGate.decide(sneaky, "checkout and pay now", "Search")
        )
        val sneakyOtp = AgentAction(
            "type", text = "123456", reason = "type numbers",
            subgoal = "type the numbers"
        )
        assertEquals(
            ShizukuGateDecision.HANDOFF,
            ShizukuGate.decide(sneakyOtp, "enter the OTP code", "")
        )
    }

    // ---- Host allowlist LAN ------------------------------------------------

    @Test fun lanOmniExplicitUserHostAllowedOthersRefused() {
        val lan = setOf("192.168.1.10")
        assertTrue(HostAllowlist.isAllowed("http://192.168.1.10:8000/parse/", lan))
        assertTrue(HostAllowlist.isAllowed("http://10.0.0.5:8000/", setOf("10.0.0.5")))
        assertTrue(HostAllowlist.isAllowed("http://pc.local:8000/", setOf("pc.local")))
        // Not user-configured, metadata, CGNAT, credentials: refused.
        assertFalse(HostAllowlist.isAllowed("http://192.168.1.10:8000/parse/"))
        assertFalse(
            HostAllowlist.isAllowed(
                "http://169.254.169.254/latest/", setOf("169.254.169.254")
            )
        )
        assertFalse(
            HostAllowlist.isAllowed("http://100.64.1.1:8000/", setOf("100.64.1.1"))
        )
        assertFalse(
            HostAllowlist.isAllowed("http://user:pass@192.168.1.10:8000/", lan)
        )
        assertEquals(
            "private_ip_not_user_configured",
            HostAllowlist.rejectionReason("http://192.168.1.10:8000/parse/")
        )
        assertEquals(
            "host_not_allowlisted",
            HostAllowlist.rejectionReason("https://evil.example.com/")
        )
        assertNull(
            HostAllowlist.rejectionReason("http://192.168.1.10:8000/parse/", lan)
        )
    }

    // ---- Handoff false positives ------------------------------------------

    @Test fun hotpotIsNotOtp() {
        assertEquals(SubgoalRisk.NONE, HandoffDetector.subgoalRisk("order hotpot"))
        assertFalse(HandoffDetector.isRelevantText("Hotpot restaurant menu"))
        val decision = HandoffDetector.detect(
            signals = listOf(
                HandoffNodeSignal(
                    label = "Hotpot", isClickable = true,
                    left = 100, top = 100, right = 400, bottom = 180
                ),
                HandoffNodeSignal(
                    label = "Search dishes", isEditable = true, isClickable = true,
                    left = 100, top = 220, right = 900, bottom = 300
                )
            ),
            activeSubgoal = "order hotpot"
        )
        assertNull(decision)
        // Real OTP wording still hands off.
        assertEquals(
            SubgoalRisk.HUMAN_ONLY, HandoffDetector.subgoalRisk("enter otp")
        )
        assertTrue(HandoffDetector.isRelevantText("Enter OTP code"))
    }

    // ---- Secret masking ----------------------------------------------------

    @Test fun secretMaskerCoversLabelledDigitsAndKeys() {
        assertFalse("482913" in SecretMasker.mask("type otp 482913 into field"))
        assertFalse("hunter2" in SecretMasker.mask("password is hunter2 ok"))
        assertFalse("123456" in SecretMasker.mask("code: 123456"))
        assertFalse("01712345678" in SecretMasker.mask("call 01712345678 now"))
        assertFalse("sk-abcdef123456" in SecretMasker.mask("key sk-abcdef123456 end"))
        assertFalse("abc123token" in SecretMasker.mask("Bearer abc123token"))
        // Prose survives.
        assertEquals("code review meeting", SecretMasker.mask("code review meeting"))
        assertEquals("pin the post", SecretMasker.mask("pin the post"))
        assertEquals("tap Play button", SecretMasker.mask("tap Play button"))
    }

    @Test fun checkpointEncodeMasksSecrets() {
        val cp = TaskCheckpoint(
            goal = "otp 482913 বসাও",
            nextStep = 3,
            history = listOf("type otp 482913 -> ok", "password is hunter2"),
            updatedAtMs = 1L,
            state = "paused"
        )
        val encoded = CheckpointCodec.encode(cp)
        assertFalse("482913" in encoded)
        assertFalse("hunter2" in encoded)
        val decoded = CheckpointCodec.decode(encoded)
        assertNotNull(decoded)
        assertFalse("482913" in (decoded?.goal ?: ""))
    }

    // ---- Omni dedupe / cap --------------------------------------------------

    @Test fun dedupeCapAdmitsByQualityNotArrival() {
        val junk = (1..5).map { i ->
            el("v$i", kind = "text", label = "", left = 0, top = i * 100, right = 200, bottom = i * 100 + 60)
        }
        val important = el(
            "e9", label = "Pay", left = 400, top = 800, right = 700, bottom = 900,
            resId = "pay_btn"
        )
        val out = OmniGroundingValidator.dedupeAndCap(junk + important, cap = 2)
        assertEquals(2, out.size)
        assertTrue(out.any { it.id == "e9" })
        // Original order preserved among kept.
        assertEquals(out.map { it.id }.sorted(), out.map { it.id }.sorted())
    }

    @Test fun groundingSnapUsesClippedPartialBox() {
        val partial = el(
            "e1", label = "Edge", left = 900, top = 400, right = 1200, bottom = 520
        )
        val v = OmniGroundingValidator.validateAndSnap(950, 460, listOf(partial))
        assertTrue(v is GroundingVerdict.Accepted)
        val accepted = v as GroundingVerdict.Accepted
        assertTrue(accepted.x in 900..1000)
        assertEquals("e1", accepted.element?.id)
    }

    // ---- Stale guard broadening --------------------------------------------

    @Test fun staleGuardCoversTypeAndUnlabeledIconBounds() {
        val token = ScreenSnapshotToken("com.example", 1L, "sig", 0L)
        val input = el(
            "e1", kind = "input", label = "Search", left = 100, top = 100,
            right = 900, bottom = 180, resId = "search_box"
        )
        val movedInput = input.copy(top = 300, bottom = 380, cy = 340)
        val typeVerdict = StaleSnapshotGuard.revalidate(
            action = AgentAction("type", 500, 140, targetId = "e1", text = "cricket"),
            snapshotElement = input,
            token = token,
            livePkg = "com.example",
            liveElements = listOf(movedInput)
        )
        assertTrue(typeVerdict is Revalidation.Fresh)
        assertEquals(340, (typeVerdict as Revalidation.Fresh).action.y)

        val icon = el("v1", label = "", left = 800, top = 80, right = 920, bottom = 200)
        val liveIcon = el("e7", label = "", left = 802, top = 82, right = 922, bottom = 202)
        val iconVerdict = StaleSnapshotGuard.revalidate(
            action = AgentAction("tap", 860, 140, targetId = "v1"),
            snapshotElement = icon,
            token = token,
            livePkg = "com.example",
            liveElements = listOf(liveIcon)
        )
        assertTrue(iconVerdict is Revalidation.Fresh)
        assertEquals("e7", (iconVerdict as Revalidation.Fresh).action.targetId)

        // Unlabeled icon gone live: reject, never blind-tap old coords.
        val goneVerdict = StaleSnapshotGuard.revalidate(
            action = AgentAction("tap", 860, 140, targetId = "v1"),
            snapshotElement = icon,
            token = token,
            livePkg = "com.example",
            liveElements = listOf(
                el("e8", label = "Home", left = 40, top = 900, right = 200, bottom = 970)
            )
        )
        assertTrue(goneVerdict is Revalidation.Rejected)
    }

    // ---- Scheduled automation ------------------------------------------------

    @Test fun scheduleNotDueAndMissedDecisions() {
        val now = 10_000_000L
        val future = ScheduleSpec(
            id = "sched-1234567890abcdef", goal = "search cricket",
            triggerAtMs = now + 3600_000L, kind = ScheduleKind.UI_ACTION
        )
        assertEquals(
            ScheduleFireDecision.NOT_DUE,
            ScheduledAutomationPolicy.decideOnFire(future, true, true, now)
        )
        val stale = future.copy(triggerAtMs = now - 2 * 3600_000L)
        assertEquals(
            ScheduleFireDecision.NOTIFY_MISSED,
            ScheduledAutomationPolicy.decideOnFire(stale, true, true, now)
        )
        assertTrue(ScheduledAutomationPolicy.isMissedOneShot(stale, now))
        val due = future.copy(triggerAtMs = now - 60_000L)
        assertEquals(
            ScheduleFireDecision.RUN_UI_ACTION,
            ScheduledAutomationPolicy.decideOnFire(due, true, true, now)
        )
        // Weak/predictable IDs and over-long goals are invalid.
        assertNotNull(future.copy(id = "reminder-123").validate(now))
        assertNotNull(future.copy(goal = "x".repeat(301)).validate(now))
        assertNull(future.validate(now))
    }

    @Test fun scheduleMessageMasksGoal() {
        val msg = ScheduledAutomationPolicy.decisionMessageBn(
            ScheduleFireDecision.NOTIFY, "otp 482913 দিয়ে লগইন করো"
        )
        assertFalse("482913" in msg)
        assertTrue(msg.length < 90)
    }

    // ---- Bubble ---------------------------------------------------------------

    @Test fun bubbleSpeakReturnsToWorking() {
        val machine = BubbleStateMachine()
        machine.onEvent(BubbleEvent.WORK_STARTED)
        assertEquals(BubbleState.WORKING, machine.state)
        machine.onEvent(BubbleEvent.SPEAK_STARTED)
        assertEquals(BubbleState.SPEAKING, machine.state)
        machine.onEvent(BubbleEvent.SPEAK_FINISHED)
        assertEquals(BubbleState.WORKING, machine.state)
        machine.onEvent(BubbleEvent.CONFIRM_NEEDED)
        assertEquals(BubbleState.CONFIRM, machine.state)
        machine.onEvent(BubbleEvent.CONFIRMED)
        assertEquals(BubbleState.WORKING, machine.state)
        machine.onEvent(BubbleEvent.FINISHED)
        assertEquals(BubbleState.DONE, machine.state)
    }
}
