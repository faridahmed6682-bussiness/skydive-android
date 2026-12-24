package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Final-audit NO-GO regressions: Bengali-digit masking, "password is:"
 *  separator, enter/scroll/swipe goal gate, MobileAgent note masking,
 *  exact-host model redirects, scheduled launch fallback, dedupe cap. */
class FinalAuditFixTest {

    // ---- SecretMasker: Bengali digits ------------------------------------

    @Test fun bengaliDigitSecretsMasked() {
        assertFalse("৪৮২৯১৩" in SecretMasker.mask("ওটিপি ৪৮২৯১৩ বসাও"))
        assertFalse("৪৮২৯১৩" in SecretMasker.mask("otp ৪৮২৯১৩"))
        assertFalse("৪৮২৯১৩" in SecretMasker.mask("code ৪৮২৯১৩"))
        // Bare Bengali-digit run / split groups / mixed scripts.
        assertFalse("৪৮২৯১৩" in SecretMasker.mask("নম্বর ৪৮২৯১৩"))
        assertFalse("৪৮২" in SecretMasker.mask("৪৮২ ৯১৩"))
        assertFalse("৯১৩" in SecretMasker.mask("482 ৯১৩"))
        assertFalse("৪ ৮ ২ ৯" in SecretMasker.mask("pin ৪ ৮ ২ ৯"))
        assertFalse("১২৩৪" in SecretMasker.mask("পাসওয়ার্ড ১২৩৪"))
        // Ordinary Bengali prose / small numbers stay readable.
        assertEquals("দাম ৪৫০ টাকা", SecretMasker.mask("দাম ৪৫০ টাকা"))
        assertEquals("পাসওয়ার্ড ফিল্ডে লিখো", SecretMasker.mask("পাসওয়ার্ড ফিল্ডে লিখো"))
    }

    // ---- SecretMasker: "password is:" separator --------------------------

    @Test fun passwordIsColonSeparatorMasked() {
        assertFalse("hunter2" in SecretMasker.mask("password is: hunter2"))
        assertFalse("hunter2" in SecretMasker.mask("password is = hunter2"))
        assertFalse("hunter2" in SecretMasker.mask("password is:hunter2 ok"))
        assertFalse("482913" in SecretMasker.mask("otp is: 482913"))
        assertFalse("৪৮২৯১৩" in SecretMasker.mask("ওটিপি হলো: ৪৮২৯১৩"))
        // Prose exemptions still hold.
        assertEquals("password field", SecretMasker.mask("password field"))
        assertEquals("code review meeting", SecretMasker.mask("code review meeting"))
    }

    // ---- SafetyGate: enter/scroll/swipe goal gate ------------------------

    @Test fun enterScrollSwipeGatedOnSensitiveGoal() {
        for (action in listOf(
            "enter", "swipe",
            "scroll_down", "scroll_up", "scroll_left", "scroll_right"
        )) {
            assertTrue(
                "$action on payment goal must gate",
                SafetyGate.needsApproval(AgentAction(action), "bkash payment confirm")
            )
            assertTrue(
                "$action on OTP goal must gate",
                SafetyGate.needsApproval(AgentAction(action), "enter the OTP code")
            )
            assertTrue(
                "$action on delete goal must gate",
                SafetyGate.needsApproval(AgentAction(action), "delete the photo")
            )
            assertFalse(
                "$action on benign goal stays free",
                SafetyGate.needsApproval(AgentAction(action), "search cricket")
            )
        }
        assertTrue(SafetyGate.needsApproval(AgentAction("enter"), "বিকাশে টাকা পাঠাও"))
        assertFalse(SafetyGate.needsApproval(AgentAction("scroll_down"), "read news"))
        assertFalse(SafetyGate.needsApproval(AgentAction("enter"), "search cricket"))
        // Sensitive target label gates even on a benign goal.
        assertTrue(
            SafetyGate.needsApproval(AgentAction("enter"), "continue", "Pay now")
        )
    }

    // ---- MobileAgent notes mask / refuse ---------------------------------

    @Test fun mobileAgentNotesMaskedOrRefused() {
        val tracker = MobileAgentTracker(listOf("shop", "checkout"))
        // Alpha-only password: refused, digit or not.
        assertFalse(tracker.addImportantNote("password hunter"))
        assertFalse(tracker.addImportantNote("পাসওয়ার্ড হান্টার"))
        assertFalse(tracker.addImportantNote("otp is 482913"))
        // Bare secret observed on screen: stored masked, never verbatim.
        assertTrue(tracker.addImportantNote("screen shows 482913"))
        assertTrue(tracker.addImportantNote("নম্বর ৪৮২৯১৩ দেখা গেছে"))
        assertTrue(tracker.addImportantNote("price is 450 taka"))
        val notes = tracker.importantNotes.joinToString(" ")
        assertFalse("hunter" in notes)
        assertFalse("482913" in notes)
        assertFalse("৪৮২৯১৩" in notes)
        assertTrue("450" in notes)
        val block = tracker.promptBlock()
        assertFalse("482913" in block)
        assertFalse("৪৮২৯১৩" in block)
    }

    @Test fun mobileAgentPromptBlockMasksSubgoalSecret() {
        val tracker = MobileAgentTracker(
            listOf("login with password hunter2", "open inbox")
        )
        assertFalse("hunter2" in tracker.promptBlock())
    }

    // ---- ModelClient redirect: exact host --------------------------------

    @Test fun redirectExactHostOnly() {
        assertTrue(
            HostAllowlist.isRedirectAllowed(
                "https://api.groq.com", "https://api.groq.com/openai/v1"
            )
        )
        // Subdomain / other HTTPS host: refused even though HTTPS.
        assertFalse(
            HostAllowlist.isRedirectAllowed(
                "https://openrouter.ai", "https://sub.openrouter.ai/api"
            )
        )
        assertFalse(
            HostAllowlist.isRedirectAllowed(
                "https://api.groq.com", "https://evil.example.com/collect"
            )
        )
        // No downgrade; LAN http stays on the exact configured host.
        assertFalse(
            HostAllowlist.isRedirectAllowed(
                "https://api.groq.com", "http://api.groq.com/openai/v1"
            )
        )
        assertTrue(
            HostAllowlist.isRedirectAllowed(
                "http://192.168.1.10:8000", "http://192.168.1.10:8000/v1"
            )
        )
        assertFalse(
            HostAllowlist.isRedirectAllowed(
                "http://192.168.1.10:8000", "http://192.168.1.11:8000/v1"
            )
        )
        // Credentials in the redirect target are refused.
        assertFalse(
            HostAllowlist.isRedirectAllowed(
                "https://api.groq.com", "https://user:pass@api.groq.com/"
            )
        )
    }

    // ---- Scheduled UI launch fallback notification -----------------------

    @Test fun scheduledRunAlwaysNeedsLaunchFallback() {
        assertTrue(
            ScheduledAutomationPolicy.needsLaunchFallbackNotification(
                ScheduleFireDecision.RUN_UI_ACTION
            )
        )
        for (d in ScheduleFireDecision.values()) {
            if (d != ScheduleFireDecision.RUN_UI_ACTION) {
                assertFalse(
                    "$d must not post a launch fallback",
                    ScheduledAutomationPolicy.needsLaunchFallbackNotification(d)
                )
            }
        }
        val msg = ScheduledAutomationPolicy.launchFallbackMessageBn(
            "otp ৪৮২৯১৩ দিয়ে লগইন করো"
        )
        assertFalse("৪৮২৯১৩" in msg)
        assertTrue("tap" in msg)
    }

    // ---- Omni dedupe cap 220 ---------------------------------------------

    @Test fun dedupeCapHonours220() {
        val elems = (0 until 250).map { i ->
            val col = i % 25
            val row = i / 25
            ScreenElement(
                id = "e$i", kind = "button", label = "Item $i",
                cx = col * 40 + 15, cy = row * 100 + 40,
                left = col * 40, top = row * 100,
                right = col * 40 + 30, bottom = row * 100 + 80
            )
        }
        assertEquals(220, OmniGroundingValidator.dedupeAndCap(elems, cap = 220).size)
        // Ceiling is 220, not unbounded.
        assertEquals(220, OmniGroundingValidator.dedupeAndCap(elems, cap = 999).size)
        assertEquals(200, OmniGroundingValidator.dedupeAndCap(elems, cap = 200).size)
    }
}
