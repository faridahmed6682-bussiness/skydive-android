package com.farid.divepilot

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveSpeedTest {
    @After fun cleanup() {
        SkydiveActionCache.clear()
    }

    @Test fun actionCacheReplaysSafeVerifiedTapAndInvalidatesOnFailure() {
        val elems = listOf(
            ScreenElement("e1", "button", "Search", 860, 80, 790, 30, 930, 130, "menu_search"),
            ScreenElement("e2", "button", "Home", 140, 920, 40, 870, 240, 970, "tab_home")
        )
        val saved = SkydiveActionCache.recordSuccess(
            pkg = "com.google.android.youtube",
            screenSig = "sig_yt_home",
            goal = "find cricket highlights",
            resId = "menu_search",
            label = "Search",
            x = 860,
            y = 80,
            sensitive = false
        )
        assertTrue(saved)

        // Exact live element shifted slightly -> cache still re-anchors by resId cleanly
        val shifted = listOf(
            ScreenElement("e9", "button", "Search", 845, 92, 775, 42, 915, 142, "menu_search"),
            ScreenElement("e2", "button", "Home", 140, 920, 40, 870, 240, 970, "tab_home")
        )
        val hit = SkydiveActionCache.lookup(
            pkg = "com.google.android.youtube",
            screenSig = "sig_yt_home",
            goal = "find cricket highlights",
            elements = shifted
        )
        assertNotNull(hit)
        assertEquals("e9", hit!!.targetId)
        assertEquals(845, hit.x)
        assertEquals(92, hit.y)
        assertTrue(hit.reason.startsWith("⚡ ActionCache"))

        // Back-to-back repeat guard prevents looping on the same cached tap
        val repeatBlocked = SkydiveActionCache.lookup(
            pkg = "com.google.android.youtube",
            screenSig = "sig_yt_home",
            goal = "find cricket highlights",
            elements = shifted,
            recentHistory = listOf("tap ⚡ ActionCache: Search e9 -> ok")
        )
        assertNull(repeatBlocked)

        // Invalidating on NO_CHANGE removes entry immediately
        SkydiveActionCache.invalidate("com.google.android.youtube", "sig_yt_home", "find cricket highlights")
        assertNull(
            SkydiveActionCache.lookup("com.google.android.youtube", "sig_yt_home", "find cricket highlights", shifted)
        )
    }

    @Test fun actionCacheBlocksSensitiveDestructiveAndDisabledTargets() {
        assertFalse(
            SkydiveActionCache.recordSuccess(
                pkg = "com.bKash.customerapp",
                screenSig = "sig_pay",
                goal = "send money",
                resId = "btn_send",
                label = "Send Money",
                x = 500,
                y = 850,
                sensitive = false
            )
        )
        assertFalse(
            SkydiveActionCache.recordSuccess(
                pkg = "com.example.app",
                screenSig = "sig_del",
                goal = "delete account",
                resId = "btn_del",
                label = "Delete",
                x = 500,
                y = 800,
                sensitive = false
            )
        )
        assertFalse(
            SkydiveActionCache.recordSuccess(
                pkg = "com.example.app",
                screenSig = "sig_pw",
                goal = "open settings",
                resId = "btn_ok",
                label = "Continue",
                x = 500,
                y = 800,
                sensitive = true
            )
        )
        assertEquals(0, SkydiveActionCache.size())

        // Disabled live button must never be replayed
        assertTrue(
            SkydiveActionCache.recordSuccess(
                pkg = "com.example.app",
                screenSig = "sig_form",
                goal = "apply filter",
                resId = "btn_apply",
                label = "Apply",
                x = 500,
                y = 900,
                sensitive = false
            )
        )
        val disabledOnly = listOf(
            ScreenElement("e1", "button", "Apply", 500, 900, 300, 860, 700, 940, "btn_apply", state = "disabled")
        )
        assertNull(
            SkydiveActionCache.lookup("com.example.app", "sig_form", "apply filter", disabledOnly)
        )
    }

    @Test fun latencyPolicyTargetsOnlyFastGeminiFlashAndSafeHttpsOrigins() {
        assertEquals(
            "none",
            SkydiveLatencyPolicy.fastReasoningEffort(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "gemini-2.5-flash"
            )
        )
        assertEquals(
            "none",
            SkydiveLatencyPolicy.fastReasoningEffort(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "gemini-2.5-flash-lite"
            )
        )
        // Must NOT disable thinking on Pro or third-party endpoints
        assertNull(
            SkydiveLatencyPolicy.fastReasoningEffort(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "gemini-2.5-pro"
            )
        )
        assertNull(
            SkydiveLatencyPolicy.fastReasoningEffort(
                "https://api.groq.com/openai/v1",
                "llama-4-maverick"
            )
        )

        val origins = SkydiveLatencyPolicy.prewarmOrigins(
            listOf(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "https://generativelanguage.googleapis.com/v1beta/models",
                "https://api.groq.com/openai/v1",
                "http://insecure.example.com/v1",
                "https://openrouter.ai/api/v1",
                "https://extra.example.com/v1"
            ),
            maxOrigins = 3
        )
        assertEquals(
            listOf(
                "https://generativelanguage.googleapis.com",
                "https://api.groq.com",
                "https://openrouter.ai"
            ),
            origins
        )
    }
}
