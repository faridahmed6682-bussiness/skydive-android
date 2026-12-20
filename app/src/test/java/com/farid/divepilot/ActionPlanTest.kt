package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionPlanTest {
    @Test fun parsesPlainJson() {
        val a = ActionParser.parse(
            """{"action":"tap","x":500,"y":250,"reason":"Search বাটন","sensitive":false,"confidence":0.9}"""
        )!!
        assertEquals("tap", a.action); assertEquals(500, a.x); assertEquals(250, a.y)
        assertEquals("Search বাটন", a.reason); assertFalse(a.sensitive)
    }

    @Test fun parsesFencedAndProse() {
        val a = ActionParser.parse(
            "Here is the action:\n```json\n{\"action\":\"type\",\"x\":10,\"y\":20,\"text\":\"cricket \\\"live\\\"\"}\n```"
        )!!
        assertEquals("type", a.action)
        assertEquals("cricket \"live\"", a.text)
    }

    @Test fun rejectsUnknownAction() {
        assertNull(ActionParser.parse("""{"action":"format_phone"}"""))
        assertNull(ActionParser.parse("no json here"))
    }

    @Test fun quotedNumbersTolerated() {
        val a = ActionParser.parse("""{"action":"swipe","x":"500","y":"800","x2":"500","y2":"300"}""")!!
        assertEquals(800, a.y); assertEquals(300, a.y2)
    }

    @Test fun ignoresQuotedKeysInsideReasonAndKeepsIntegerOne() {
        val a = ActionParser.parse(
            """{"reason":"text box \"x\": 999 \"action\": \"done\"","action":"tap","x":1,"y":0.5}"""
        )!!
        assertEquals("tap", a.action)
        assertEquals(1, a.x)
        assertEquals(500, a.y)
    }

    @Test fun sensitiveFlagGates() {
        val a = AgentAction("tap", 1, 1, reason = "ok", sensitive = true)
        assertTrue(SafetyGate.needsApproval(a, "anything"))
    }

    @Test fun moneyTapGates() {
        val a = AgentAction("tap", 1, 1, reason = "বিকাশে টাকা পাঠাও বাটন")
        assertTrue(SafetyGate.needsApproval(a, "send money"))
        val b = AgentAction("tap", 1, 1, reason = "Pay now")
        assertTrue(SafetyGate.needsApproval(b, "recharge"))
    }

    @Test fun harmlessActionsDoNotGate() {
        assertFalse(SafetyGate.needsApproval(AgentAction("scroll_down"), "read news"))
        assertFalse(SafetyGate.needsApproval(AgentAction("back"), "go back"))
        assertFalse(SafetyGate.needsApproval(
            AgentAction("tap", 1, 1, reason = "YouTube icon"), "open youtube"))
        assertFalse(SafetyGate.needsApproval(
            AgentAction("type", text = "cricket", reason = "search box"), "search cricket"))
    }

    @Test fun targetLabelGatesEvenWithVagueReason() {
        // Model says "blue button" but the real element is Pay — must gate.
        val a = AgentAction("tap", 500, 500, reason = "নীল বাটনে চাপ দিই")
        assertTrue(SafetyGate.needsApproval(a, "recharge", "Pay now"))
        assertFalse(SafetyGate.needsApproval(a, "delete photo", "Yes")) // entering/confirming alone never gates
        assertTrue(SafetyGate.needsApproval(a, "x", "Delete"))
        assertTrue(SafetyGate.needsApproval(a, "send", "Send"))
    }

    @Test fun otpTypingGates() {
        val a = AgentAction("type", text = "123456", reason = "কোডটা লিখি")
        assertTrue(SafetyGate.needsApproval(a, "login code"))
    }

    @Test fun substringFalsePositivesDoNotGate() {
        // "pin" inside "typing", "order" inside "border" must not gate.
        val a = AgentAction("tap", 1, 1, reason = "typing area border")
        assertFalse(SafetyGate.needsApproval(a, "open notes", "Notes"))
    }

    @Test fun passwordTypingGates() {
        val a = AgentAction("type", text = "secret", reason = "password field")
        assertTrue(SafetyGate.needsApproval(a, "login"))
    }
}

class LiveAndFailoverTest {
    @Test fun liveDefaultIsGemini4Live() {
        assertEquals("gemini-4-live", LiveProtocol.DEFAULT_MODEL)
        val setup = LiveProtocol.setupJson("gemini-4-live")
        assertTrue(setup.contains("\"model\":\"models/gemini-4-live\""))
        assertTrue(setup.contains("run_phone_task"))
        assertTrue(setup.contains("stop_phone_task"))
        assertTrue(setup.contains("inputAudioTranscription"))
    }
    @Test fun liveSetupEscapesModelAndStripsPrefix() {
        assertTrue(LiveProtocol.setupJson("models/gemini-live-1").contains("models/gemini-live-1"))
        assertFalse(LiveProtocol.setupJson("x\"y").contains("\"x\"y\""))
    }
    @Test fun closeClassification() {
        assertTrue(LiveProtocol.classifyClose(401, "").contains("key"))
        assertTrue(LiveProtocol.classifyClose(404, "").contains("model"))
        assertTrue(LiveProtocol.classifyClose(429, "").contains("limit"))
        assertTrue(LiveProtocol.classifyClose(1007, "").contains("1007"))
    }
    @Test fun setupSchemaUppercaseAndResumption() {
        val setup = LiveProtocol.setupJson("gemini-4-live", "handle123")
        assertTrue(setup.contains("\"type\":\"OBJECT\""))
        assertTrue(setup.contains("\"type\":\"STRING\""))
        assertTrue(setup.contains("NON_BLOCKING"))
        assertTrue(setup.contains("sessionResumption"))
        assertTrue(setup.contains("handle123"))
        assertTrue(setup.contains("bn-BD"))
    }
    @Test fun failoverCooldowns() {
        assertTrue(FailoverPolicy.cooldownMs(429) > FailoverPolicy.cooldownMs(500))
        assertTrue(FailoverPolicy.shouldFailover(429))
        assertTrue(FailoverPolicy.shouldFailover(401))
        assertTrue(FailoverPolicy.shouldFailover(400))
    }
}

class TrainingPrivacyTest {
    @Test fun safeLabelsPass() {
        assertTrue(TrainingPrivacy.isSafeLabel("Search"))
        assertTrue(TrainingPrivacy.isSafeLabel("ভিডিও"))
    }
    @Test fun secretsBlocked() {
        assertFalse(TrainingPrivacy.isSafeLabel("Password"))
        assertFalse(TrainingPrivacy.isSafeLabel("OTP code"))
        assertFalse(TrainingPrivacy.isSafeLabel("01712345678"))
        assertFalse(TrainingPrivacy.isSafeLabel("user@example.com"))
    }
}

class CheckpointTest {
    @org.junit.Test fun roundTrip() {
        val cp = TaskCheckpoint(
            "Facebook খুলে post করো\tএখনই", 7,
            listOf("tap ok", "type \"hello\nworld\" -> ok", "back\\slash"),
            123456L, "paused"
        )
        val decoded = CheckpointCodec.decode(CheckpointCodec.encode(cp))
        org.junit.Assert.assertEquals(cp.goal, decoded?.goal)
        org.junit.Assert.assertEquals(7, decoded?.nextStep)
        org.junit.Assert.assertEquals(cp.history, decoded?.history)
        org.junit.Assert.assertEquals("paused", decoded?.state)
    }

    @org.junit.Test fun rejectsBlankAndGarbage() {
        org.junit.Assert.assertNull(CheckpointCodec.decode(null))
        org.junit.Assert.assertNull(CheckpointCodec.decode(""))
        org.junit.Assert.assertNull(CheckpointCodec.decode("garbage"))
    }

    @org.junit.Test fun reconnectBackoffCaps() {
        org.junit.Assert.assertEquals(1000L, LiveProtocol.reconnectDelayMs(1))
        org.junit.Assert.assertEquals(30000L, LiveProtocol.reconnectDelayMs(100))
    }
}

class FastPathTest {
    @Test fun parsesNeedScreenshotAction() {
        val a = ActionParser.parse("""{"action":"need_screenshot","reason":"ছবি দরকার"}""")!!
        assertEquals("need_screenshot", a.action)
    }

    @Test fun matchesSimpleNavigationAndScroll() {
        assertEquals("back", FastLocalPlanner.matchSingleStep("back")?.action)
        assertEquals("home", FastLocalPlanner.matchSingleStep("হোমে যাও")?.action)
        assertEquals("scroll_down", FastLocalPlanner.matchSingleStep("নিচে স্ক্রল করো")?.action)
        assertEquals("scroll_up", FastLocalPlanner.matchSingleStep("scroll up")?.action)
        assertNull(FastLocalPlanner.matchSingleStep("YouTube খুলে cricket search করো"))
    }

    @Test fun distinguishesOpenOnlyGoals() {
        assertTrue(FastLocalPlanner.isOpenOnlyGoal("YouTube খোলো"))
        assertTrue(FastLocalPlanner.isOpenOnlyGoal("open WhatsApp"))
        assertFalse(FastLocalPlanner.isOpenOnlyGoal("YouTube খুলে cricket search করো"))
        assertFalse(FastLocalPlanner.isOpenOnlyGoal("Facebook-এ পোস্ট দেখো"))
    }

    @Test fun parsesAndResolvesElementId() {
        val elems = listOf(
            ScreenElement("e1", "button", "Home", 100, 900, 0, 850, 200, 950, "nav_home", "selected"),
            ScreenElement("e2", "input", "Search", 500, 120, 100, 90, 900, 150, "search_box")
        )
        assertEquals("[e1 button @ 100,900] Home #nav_home (selected)", elems[0].toPromptLine())
        val raw = ActionParser.parse("""{"action":"tap","id":"e2","reason":"সার্চ বক্স"}""")!!
        assertEquals("e2", raw.targetId)
        val resolved = ActionParser.resolveTarget(raw, elems)
        assertEquals(500, resolved.x)
        assertEquals(120, resolved.y)
        val numeric = ActionParser.resolveTarget(AgentAction("tap", targetId = "1"), elems)
        assertEquals(100, numeric.x)
        assertEquals(900, numeric.y)
    }
}
