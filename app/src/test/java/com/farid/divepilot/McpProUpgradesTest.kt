package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpProUpgradesTest {

    @Test
    fun bilingualMatcher_matchesBengaliToEnglishAndPrefersLiteral() {
        assertEquals(4, McpBilingualMatcher.matchScore("Search", "search"))
        assertEquals(2, McpBilingualMatcher.matchScore("Search", "খুঁজো"))
        assertEquals(2, McpBilingualMatcher.matchScore("Settings", "সেটিংস"))
        assertEquals(2, McpBilingualMatcher.matchScore("Send", "পাঠাও"))
        assertEquals(1, McpBilingualMatcher.matchScore("Search videos", "খুজো"))
        assertEquals(2, McpBilingualMatcher.matchScore("Search", "খুঁজো", exact = true))
        assertEquals(0, McpBilingualMatcher.matchScore("Search videos", "খুঁজো", exact = true))
        assertEquals(0, McpBilingualMatcher.matchScore("[REDACTED] Search password", "খুঁজো"))
    }

    @Test
    fun uiFormatter_findByTextUsesBilingualSynonymsAndKeepsExactFirst() {
        val nodes = listOf(
            IndexedUiNode("e1", "r1", "btn", "Search videos", 500, 150),
            IndexedUiNode("e2", "r2", "btn", "Search", 850, 120),
            IndexedUiNode("e3", "r3", "btn", "[REDACTED] Settings pin", 500, 500),
            IndexedUiNode("e4", "r4", "btn", "Settings", 200, 800)
        )
        val searchMatch = McpUiFormatter.findByText(nodes, "খুঁজো")
        assertNotNull(searchMatch)
        assertEquals("e2", searchMatch!!.shortId)

        val settingsMatch = McpUiFormatter.findByText(nodes, "সেটিংস")
        assertNotNull(settingsMatch)
        assertEquals("e4", settingsMatch!!.shortId)
    }

    @Test
    fun semanticLocator_supportsBilingualFallbackAndSkipsRedacted() {
        val nodes = listOf(
            IndexedUiNode("e1", "r1", "btn", "Send", 900, 850, resId = ""),
            IndexedUiNode("e2", "r2", "btn", "[REDACTED] Send OTP", 900, 850, resId = "")
        )
        val matched = McpActionCachePolicy.matchSemanticNode(
            nodes,
            SemanticLocator(label = "পাঠাও", kind = "btn", zone = "BR")
        )
        assertNotNull(matched)
        assertEquals("e1", matched!!.shortId)
    }

    @Test
    fun pressKeyPolicy_allowsSafeKeysAndRejectsArbitraryInput() {
        assertEquals("enter", PressKeyPolicy.normalize("ENTER"))
        assertEquals("search", PressKeyPolicy.normalize("Go"))
        assertEquals("delete", PressKeyPolicy.normalize("backspace"))
        assertEquals("back", PressKeyPolicy.normalize(" back "))
        assertEquals("home", PressKeyPolicy.normalize("home"))
        assertEquals("recents", PressKeyPolicy.normalize("overview"))
        assertNull(PressKeyPolicy.normalize("power"))
        assertNull(PressKeyPolicy.normalize("rm -rf"))
    }

    @Test
    fun openSettingsPanelPolicy_allowlistsKnownPanelsOnly() {
        val wifi = OpenSettingsPanelPolicy.resolve("Wi-Fi")
        assertNotNull(wifi)
        assertEquals("android.settings.WIFI_SETTINGS", wifi!!.action)
        assertFalse(wifi.requiresAppUri)

        val appInfo = OpenSettingsPanelPolicy.resolve("app_info")
        assertNotNull(appInfo)
        assertTrue(appInfo!!.requiresAppUri)

        val batteryOpt = OpenSettingsPanelPolicy.resolve("battery_optimization")
        assertNotNull(batteryOpt)
        assertEquals("android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS", batteryOpt!!.action)

        assertNull(OpenSettingsPanelPolicy.resolve("secret_admin_panel"))
        assertNull(OpenSettingsPanelPolicy.resolve("javascript:alert(1)"))
    }

    @Test
    fun skillMatchPolicy_blocksUnsafeSlots() {
        assertTrue(SkillMatchPolicy.validateRunSkill("youtube::search", "cricket highlights").first)
        assertFalse(SkillMatchPolicy.validateRunSkill("", "cats").first)
        assertFalse(SkillMatchPolicy.validateRunSkill("youtube::search", "482913").first)
        assertFalse(SkillMatchPolicy.validateRunSkill("youtube::search", "bkash pin").first)
    }
}
