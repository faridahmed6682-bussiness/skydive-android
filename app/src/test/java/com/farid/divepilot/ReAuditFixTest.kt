package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the re-audit NO-GO findings (pure JVM). */
class ReAuditFixTest {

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

    // ---- P1 schedule grace -------------------------------------------------

    @Test fun rescheduleKeepsUiActionInsideGrace() {
        val now = 10_000_000L
        val dueFiveMinAgo = ScheduleSpec(
            id = "sched-1234567890abcdef", goal = "search cricket",
            triggerAtMs = now - 5 * 60_000L, kind = ScheduleKind.UI_ACTION
        )
        // Inside grace: not missed, re-arms for immediate fire, still runs.
        assertFalse(ScheduledAutomationPolicy.isMissedOneShot(dueFiveMinAgo, now))
        assertEquals(now, dueFiveMinAgo.nextTriggerAfter(now))
        assertEquals(
            ScheduleFireDecision.RUN_UI_ACTION,
            ScheduledAutomationPolicy.decideOnFire(dueFiveMinAgo, true, true, now)
        )
        // Beyond grace: missed and never re-armed.
        val stale = dueFiveMinAgo.copy(triggerAtMs = now - 31 * 60_000L)
        assertTrue(ScheduledAutomationPolicy.isMissedOneShot(stale, now))
        assertNull(stale.nextTriggerAfter(now))
    }

    @Test fun scheduleStructuralValidationForUpsert() {
        val now = 10_000_000L
        val repeatPastTrigger = ScheduleSpec(
            id = "sched-1234567890abcdef", goal = "search cricket",
            triggerAtMs = now - 3600_000L, repeatMinutes = 60,
            kind = ScheduleKind.NOTIFY
        )
        // Re-arming a repeat: structural ok even though trigger is past.
        assertNull(repeatPastTrigger.validateStructural())
        assertNotNull(repeatPastTrigger.validate(now))
        assertNotNull(repeatPastTrigger.copy(id = "weak").validateStructural())
        assertNotNull(repeatPastTrigger.copy(goal = "x").validateStructural())
        assertNotNull(
            repeatPastTrigger.copy(repeatMinutes = 5).validateStructural()
        )
    }

    // ---- P1 SecretMasker alpha / split --------------------------------------

    @Test fun secretMaskerAlphaAndSplitSecrets() {
        assertFalse("hunter" in SecretMasker.mask("notes password hunter"))
        assertFalse("hunter" in SecretMasker.mask("my password hunter2 ok"))
        assertFalse("482" in SecretMasker.mask("otp 482 913"))
        assertFalse("913" in SecretMasker.mask("code 482-913"))
        assertFalse("482913" in SecretMasker.mask("482 913"))
        assertFalse("4 8 2 9" in SecretMasker.mask("pin 4 8 2 9"))
        assertFalse("abcdef" in SecretMasker.mask("code abcdef"))
        // Prose survives.
        assertEquals("password field", SecretMasker.mask("password field"))
        assertEquals("code review meeting", SecretMasker.mask("code review meeting"))
        assertEquals("pin the post", SecretMasker.mask("pin the post"))
        assertEquals("tap Play button", SecretMasker.mask("tap Play button"))
    }

    // ---- P1/P2 stale guard: Omni vision + snapEl null -----------------------

    @Test fun staleGuardOmniVisionTargetByLabel() {
        val token = ScreenSnapshotToken("com.example", 1L, "sig", 0L)
        val omni = el(
            "v1", label = "Search", left = 100, top = 100, right = 900,
            bottom = 180, resId = "omniparser"
        )
        val live = el(
            "e3", kind = "input", label = "Search", left = 100, top = 300,
            right = 900, bottom = 380, resId = "search_box"
        )
        val verdict = StaleSnapshotGuard.revalidate(
            action = AgentAction("tap", 500, 140, targetId = "v1"),
            snapshotElement = omni, token = token,
            livePkg = "com.example", liveElements = listOf(live)
        )
        assertTrue(verdict is Revalidation.Fresh)
        assertEquals(340, (verdict as Revalidation.Fresh).action.y)
    }

    @Test fun staleGuardUnlabeledOmniByBoundsNotGenericRes() {
        val token = ScreenSnapshotToken("com.example", 1L, "sig", 0L)
        val omni = el(
            "v1", label = "", left = 800, top = 80, right = 920,
            bottom = 200, resId = "omniparser"
        )
        val liveSame = el(
            "e7", label = "", left = 802, top = 82, right = 922, bottom = 202
        )
        val liveOther = el(
            "e8", label = "", left = 40, top = 80, right = 160, bottom = 200,
            resId = "omniparser"
        )
        val verdict = StaleSnapshotGuard.revalidate(
            action = AgentAction("tap", 860, 140, targetId = "v1"),
            snapshotElement = omni, token = token,
            livePkg = "com.example",
            liveElements = listOf(liveSame, liveOther)
        )
        assertTrue(verdict is Revalidation.Fresh)
        assertEquals("e7", (verdict as Revalidation.Fresh).action.targetId)
    }

    @Test fun unresolvedStaleTapBlocked() {
        val named = AgentAction("tap", 500, 500, targetId = "v9")
        assertTrue(
            StaleSnapshotGuard.mustBlockUnresolvedStaleTap(
                named, null, seqUnchanged = false, visuallyGrounded = false
            )
        )
        val rawCanvas = AgentAction("tap", 500, 500)
        assertFalse(
            StaleSnapshotGuard.mustBlockUnresolvedStaleTap(
                rawCanvas, null, seqUnchanged = false, visuallyGrounded = false
            )
        )
        assertTrue(
            StaleSnapshotGuard.mustBlockUnresolvedStaleTap(
                rawCanvas, null, seqUnchanged = false, visuallyGrounded = true
            )
        )
        assertFalse(
            StaleSnapshotGuard.mustBlockUnresolvedStaleTap(
                named, null, seqUnchanged = true, visuallyGrounded = true
            )
        )
    }

    // ---- P2 parseIndexReply ambiguity ---------------------------------------

    @Test fun parseIndexReplyAmbiguityRejected() {
        assertEquals(3, IndexedCandidates.parseIndexReply("3"))
        assertEquals(3, IndexedCandidates.parseIndexReply("#3"))
        assertEquals(3, IndexedCandidates.parseIndexReply("tap 3"))
        assertEquals(3, IndexedCandidates.parseIndexReply("{\"index\":3}"))
        assertNull(IndexedCandidates.parseIndexReply("index: 3 or 5"))
        assertNull(IndexedCandidates.parseIndexReply("#3 #5"))
        assertNull(IndexedCandidates.parseIndexReply("{\"index\":3,\"x\":500}"))
        assertNull(IndexedCandidates.parseIndexReply("index:-1"))
        assertNull(IndexedCandidates.parseIndexReply("3.5"))
        assertNull(IndexedCandidates.parseIndexReply("tap 3 then 4"))
        assertNull(IndexedCandidates.parseIndexReply("0"))
    }

    // ---- P2 host exact / IPv6 / decimal IP ----------------------------------

    @Test fun hostExactMatchOnly() {
        // Subdomains never inherit trust, built-in or user-configured.
        assertFalse(HostAllowlist.isAllowed("https://evil.github.com/"))
        assertFalse(HostAllowlist.isAllowed("https://api.openrouter.ai/"))
        assertTrue(HostAllowlist.isAllowed("https://github.com/"))
        assertFalse(
            HostAllowlist.isAllowed(
                "https://api.example.com/", setOf("example.com")
            )
        )
        assertTrue(
            HostAllowlist.isAllowed("https://example.com/", setOf("example.com"))
        )
        assertFalse(
            HostAllowlist.isAllowed(
                "http://sub.pc.local:8000/", setOf("pc.local")
            )
        )
    }

    @Test fun nonCanonicalAndIpv6HostsRefused() {
        val lan = setOf("127.0.0.1")
        // Decimal / hex / octal / short loopback forms.
        assertFalse(HostAllowlist.isAllowed("http://2130706433/", lan))
        assertFalse(HostAllowlist.isAllowed("http://0x7f000001/", lan))
        assertFalse(HostAllowlist.isAllowed("http://0177.0.0.1/", lan))
        assertFalse(HostAllowlist.isAllowed("http://127.1/", lan))
        assertFalse(HostAllowlist.isAllowed("http://127.0.0.256/", lan))
        // IPv6 loopback / link-local / mapped metadata.
        assertFalse(HostAllowlist.isAllowed("http://[::1]:8000/"))
        assertTrue(
            HostAllowlist.isAllowed("http://[::1]:8000/", setOf("::1"))
        )
        assertFalse(
            HostAllowlist.isAllowed(
                "http://[fe80::1]:8000/", setOf("fe80::1")
            )
        )
        assertFalse(
            HostAllowlist.isAllowed(
                "http://[::ffff:169.254.169.254]/",
                setOf("::ffff:169.254.169.254")
            )
        )
        assertFalse(
            HostAllowlist.isAllowed(
                "http://[::ffff:7f00:1]:8000/", setOf("::ffff:7f00:1")
            )
        )
        // ULA home LAN, exact user-configured: allowed over HTTP.
        assertTrue(
            HostAllowlist.isAllowed("http://[fd00::10]:8000/", setOf("fd00::10"))
        )
        // User-endpoint helper (model lanes): HTTP public refused.
        assertFalse(HostAllowlist.isUserEndpointAllowed("http://api.example.com/v1"))
        assertTrue(HostAllowlist.isUserEndpointAllowed("https://api.example.com/v1"))
        assertTrue(HostAllowlist.isUserEndpointAllowed("http://192.168.1.10:8000/v1"))
    }

    // ---- P2 negative bbox / point -------------------------------------------

    @Test fun negativeBboxClippedNotMisread() {
        val body = """{"parsed_content_list":[
            {"bbox":[-0.1,0.4,0.3,0.6],"content":"Edge","type":"icon"},
            {"bbox":[-0.9,-0.9,-0.5,-0.5],"content":"Gone","type":"icon"}
        ]}"""
        val out = OmniParserClient.parseResponse(body)
        assertEquals(1, out.size)
        assertEquals(0, out[0].left)
        assertEquals(300, out[0].right)
        assertEquals("Edge", out[0].label)
    }

    @Test fun negativeGroundingPointRejected() {
        assertNull(GroundingParser.parsePoint("{\"x\":-5,\"y\":100}"))
        assertNull(GroundingParser.parsePoint("(-5, 100)"))
        assertNull(GroundingParser.parsePoint("<point>-5 100</point>"))
        assertEquals(500, GroundingParser.parsePoint("{\"x\":500,\"y\":100}")?.x)
    }

    // ---- P2 Omni dedupe button priority -------------------------------------

    @Test fun dedupeKeepsButtonWithMergedLabel() {
        val text = el(
            "v1", kind = "text", label = "Pay", left = 400, top = 800,
            right = 700, bottom = 900, resId = "omniparser"
        )
        val button = el(
            "v2", kind = "button", label = "", left = 405, top = 805,
            right = 695, bottom = 895, resId = "omniparser"
        )
        val out = OmniGroundingValidator.dedupeAndCap(listOf(text, button))
        assertEquals(1, out.size)
        assertEquals("button", out[0].kind)
        assertEquals("Pay", out[0].label)
    }

    // ---- P2 ShellPolicy android_id / %s --------------------------------------

    @Test fun shellPolicyAndroidIdAndPercent() {
        assertFalse(
            ShellPolicy.validate(
                listOf("settings", "get", "secure", "android_id")
            ).allowed
        )
        assertTrue(
            ShellPolicy.validate(
                listOf("settings", "get", "system", "screen_brightness")
            ).allowed
        )
        assertNull(ShellPolicy.encodeInputText("100%sure"))
        assertNull(ShellPolicy.encodeInputText("a%sb"))
        assertEquals("hello%sworld", ShellPolicy.encodeInputText("hello world"))
        assertTrue(ShellPolicy.validate(listOf("input", "text", "hello%sworld")).allowed)
        assertFalse(ShellPolicy.validate(listOf("input", "text", "hello%20world")).allowed)
        assertFalse(ShellPolicy.validate(listOf("input", "text", "hello%")).allowed)
    }

    // ---- P2 gate back/home payment -------------------------------------------

    @Test fun backHomeGatedOnPaymentGoal() {
        assertTrue(
            SafetyGate.needsApproval(
                AgentAction("back"), "bkash payment confirm", ""
            )
        )
        assertTrue(
            SafetyGate.needsApproval(AgentAction("home"), "pay the bill", "")
        )
        assertFalse(
            SafetyGate.needsApproval(AgentAction("back"), "search cricket", "")
        )
        assertEquals(
            ShizukuGateDecision.NEED_APPROVAL,
            ShizukuGate.decide(AgentAction("back"), "checkout and pay now")
        )
        assertEquals(
            ShizukuGateDecision.HANDOFF,
            ShizukuGate.decide(AgentAction("home"), "enter the OTP code")
        )
        assertEquals(
            ShizukuGateDecision.ALLOW,
            ShizukuGate.decide(AgentAction("back"), "go back to feed")
        )
    }

    // ---- P2 Skyfall confirm during speaking ----------------------------------

    @Test fun skyfallConfirmDuringSpeaking() {
        val machine = BubbleStateMachine()
        machine.onEvent(BubbleEvent.WORK_STARTED)
        machine.onEvent(BubbleEvent.SPEAK_STARTED)
        assertEquals(BubbleState.SPEAKING, machine.state)
        machine.onEvent(BubbleEvent.CONFIRM_NEEDED)
        assertEquals(BubbleState.CONFIRM, machine.state)
        // Speech finishing must not drop CONFIRM back to WORKING/IDLE.
        machine.onEvent(BubbleEvent.SPEAK_FINISHED)
        assertEquals(BubbleState.CONFIRM, machine.state)
        machine.onEvent(BubbleEvent.CONFIRMED)
        assertEquals(BubbleState.WORKING, machine.state)
        // Speaking from CONFIRM returns to CONFIRM.
        machine.onEvent(BubbleEvent.CONFIRM_NEEDED)
        machine.onEvent(BubbleEvent.SPEAK_STARTED)
        assertEquals(BubbleState.SPEAKING, machine.state)
        machine.onEvent(BubbleEvent.SPEAK_FINISHED)
        assertEquals(BubbleState.CONFIRM, machine.state)
    }
}
