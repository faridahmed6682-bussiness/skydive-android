package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpUpgradesAndCacheTest {

    // ---- McpUiFormatter tests ----

    @Test
    fun compactText_formatsShortIdsAndSkipsEmptyStaticText() {
        val nodes = listOf(
            IndexedUiNode("e1", "r1", "btn", "Search", 500, 120),
            IndexedUiNode("e2", "r2", "text", "", 200, 300),
            IndexedUiNode("e3", "r3", "input", "Message", 500, 900, state = "focused")
        )
        val compact = McpUiFormatter.toCompactText(nodes)
        assertTrue(compact.contains("[e1] btn \"Search\" (500,120)"))
        assertFalse(compact.contains("[e2]"))
        assertTrue(compact.contains("[e3] input \"Message\" (500,900) {focused}"))
    }

    @Test
    fun findByText_prefersExactAndInteractiveAndSkipsRedacted() {
        val nodes = listOf(
            IndexedUiNode("e1", "r1", "text", "Search results", 500, 200),
            IndexedUiNode("e2", "r2", "btn", "Search", 800, 100),
            IndexedUiNode("e3", "r3", "input", "[REDACTED] Search password", 500, 500)
        )
        val best = McpUiFormatter.findByText(nodes, "search")
        assertNotNull(best)
        assertEquals("e2", best!!.shortId)

        val exactMissing = McpUiFormatter.findByText(nodes, "results", exact = true)
        assertNull(exactMissing)

        val redactedBlocked = McpUiFormatter.findByText(nodes, "password")
        assertNull(redactedBlocked)
    }

    @Test
    fun computeDelta_reportsAppSwitchAndAddedLabels() {
        val delta = McpUiFormatter.computeDelta(
            beforePkg = "com.android.launcher",
            afterPkg = "com.google.android.youtube",
            beforeLabels = listOf("YouTube", "Camera"),
            afterLabels = listOf("Home", "Shorts", "Subscriptions")
        )
        assertTrue(delta.contains("app: com.android.launcher -> com.google.android.youtube"))
        assertTrue(delta.contains("added:"))
        assertTrue(delta.contains("Home"))
    }

    // ---- McpActionCachePolicy tests ----

    @Test
    fun actionCache_allowsSafeNavigationAndNormalizesPrompt() {
        val key1 = McpActionCachePolicy.cacheKey("  Open YouTube, Search Cats! ", "com.android.launcher")
        val key2 = McpActionCachePolicy.cacheKey("open youtube search cats", "com.android.launcher")
        assertEquals(key1, key2)

        val steps = listOf(
            CachedToolStep("open_app", """{"package_name":"com.google.android.youtube"}"""),
            CachedToolStep("tap_by_text", """{"text":"Search"}""")
        )
        assertTrue(
            McpActionCachePolicy.isCacheable(
                prompt = "Open YouTube and tap Search",
                steps = steps,
                touchedPackages = listOf("com.google.android.youtube")
            )
        )
    }

    @Test
    fun actionCache_rejectsBankingPasswordsOtpDigitsAndDeletePrompts() {
        val okStep = listOf(CachedToolStep("tap_by_text", """{"text":"Send"}"""))
        assertFalse(McpActionCachePolicy.isCacheable("Send money via bKash", okStep))
        assertFalse(McpActionCachePolicy.isCacheable("Enter OTP 482913", okStep))
        assertFalse(McpActionCachePolicy.isCacheable("Delete my account", okStep))
        assertFalse(
            McpActionCachePolicy.isCacheable(
                prompt = "Open app and tap continue",
                steps = okStep,
                touchedPackages = listOf("com.konasl.nagad")
            )
        )
        assertFalse(
            McpActionCachePolicy.isCacheable(
                prompt = "Fill verification form",
                steps = listOf(CachedToolStep("type_text", """{"text":"123456"}"""))
            )
        )
        assertFalse(
            McpActionCachePolicy.isCacheable(
                prompt = "Open YouTube",
                steps = listOf(CachedToolStep("screenshot", "{}"))
            )
        )
    }

    // ---- MusePermissionPolicy tests ----

    @Test
    fun musePermissionDetector_classifiesSafeSingleUsePromptVsSensitiveOrBlanket() {
        val safe = MusePermissionPolicy.inspectScreen(
            currentPkg = "com.example.muse",
            expectedMusePkg = "com.example.muse",
            visibleLabels = listOf("Allow DivePilot MCP tool call?", "Allow once", "Deny")
        )
        assertTrue(safe.detected)
        assertEquals(MusePermissionPolicy.PermissionRisk.SAFE_TOOL_PROMPT, safe.risk)
        assertEquals("Allow once", safe.buttonLabel)

        val blanket = MusePermissionPolicy.inspectScreen(
            currentPkg = "com.example.muse",
            expectedMusePkg = "com.example.muse",
            visibleLabels = listOf("Allow DivePilot MCP tool call?", "Always allow", "Deny")
        )
        assertTrue(blanket.detected)
        assertEquals(MusePermissionPolicy.PermissionRisk.SENSITIVE_NEEDS_USER, blanket.risk)

        val sensitive = MusePermissionPolicy.inspectScreen(
            currentPkg = "com.example.muse",
            expectedMusePkg = "com.example.muse",
            visibleLabels = listOf("Run MCP tool for bKash payment?", "Allow", "Deny")
        )
        assertTrue(sensitive.detected)
        assertEquals(MusePermissionPolicy.PermissionRisk.SENSITIVE_NEEDS_USER, sensitive.risk)

        val wrongApp = MusePermissionPolicy.inspectScreen(
            currentPkg = "com.android.chrome",
            expectedMusePkg = "com.example.muse",
            visibleLabels = listOf("Allow DivePilot MCP tool call?", "Allow")
        )
        assertFalse(wrongApp.detected)
    }
}
