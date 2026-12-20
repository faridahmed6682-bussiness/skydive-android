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
        assertTrue(SafetyGate.needsApproval(a, "delete photo", "Yes"))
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
