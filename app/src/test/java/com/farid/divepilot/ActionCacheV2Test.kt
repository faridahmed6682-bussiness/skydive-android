package com.farid.divepilot

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionCacheV2Test {
    @After fun cleanup() {
        SkydiveActionCache.clear()
    }

    @Test
    fun screenFingerprint_distinguishesScreensSharingSameTopBar() {
        val sharedTopBar = listOf(
            ScreenElement("e1", "button", "Search", 860, 80, 800, 40, 920, 120, "top_search"),
            ScreenElement("e2", "button", "Menu", 950, 80, 920, 40, 980, 120, "top_menu")
        )
        val feedElems = sharedTopBar + ScreenElement(
            "e3", "button", "Home", 120, 920, 40, 880, 200, 960, "tab_home", state = "selected"
        )
        val reelsElems = sharedTopBar + ScreenElement(
            "e3", "button", "Reels", 360, 920, 280, 880, 440, 960, "tab_reels", state = "selected"
        )
        val searchOpenElems = sharedTopBar + ScreenElement(
            "e4", "input", "Search Facebook", 460, 80, 120, 40, 800, 120, "search_input", state = "focused"
        )

        val feedSig = ActionCacheScreenFingerprint.build("com.facebook.katana", "MainActivity", feedElems, kbOpen = false)
        val reelsSig = ActionCacheScreenFingerprint.build("com.facebook.katana", "MainActivity", reelsElems, kbOpen = false)
        val searchSig = ActionCacheScreenFingerprint.build("com.facebook.katana", "SearchActivity", searchOpenElems, kbOpen = true)

        assertTrue(feedSig.contains("act=mainactivity"))
        assertTrue(feedSig.contains("sel=tab_home"))
        assertTrue(reelsSig.contains("sel=tab_reels"))
        assertTrue(searchSig.contains("act=searchactivity"))
        assertTrue(searchSig.contains("kb=1"))
        assertTrue(searchSig.contains("srch=1"))
        assertTrue(feedSig != reelsSig)
        assertTrue(feedSig != searchSig)
    }

    @Test
    fun zoneOf_mapsUniversal3x3Grid() {
        assertEquals("TL", ActionCacheScreenFingerprint.zoneOf(80, 80))
        assertEquals("TR", ActionCacheScreenFingerprint.zoneOf(900, 80))
        assertEquals("MC", ActionCacheScreenFingerprint.zoneOf(500, 500))
        assertEquals("BL", ActionCacheScreenFingerprint.zoneOf(120, 920))
        assertEquals("BR", ActionCacheScreenFingerprint.zoneOf(880, 920))
        assertEquals("", ActionCacheScreenFingerprint.zoneOf(-1, 500))
    }

    @Test
    fun intentTemplate_generalizesSafeNavAndSearchButNeverCollapsesBatchOrMessages() {
        assertEquals("intent:search_query", ActionCacheIntentTemplate.toTemplateKey("tanvir কে search করো"))
        assertEquals("intent:search_query", ActionCacheIntentTemplate.toTemplateKey("find cricket highlights"))
        assertEquals("intent:open_people_tab", ActionCacheIntentTemplate.toTemplateKey("people ট্যাবে যাও"))
        assertEquals("intent:open_settings", ActionCacheIntentTemplate.toTemplateKey("open settings"))

        assertNull(ActionCacheIntentTemplate.toTemplateKey("১০ জনকে ফ্রেন্ড রিকোয়েস্ট পাঠাও"))
        assertNull(ActionCacheIntentTemplate.toTemplateKey("ali কে মেসেজ পাঠাও"))
        assertNull(ActionCacheIntentTemplate.toTemplateKey("delete my account"))
    }

    @Test
    fun actionCacheV2_requiresVerifiedTrustReusesIntentTemplatesAndRespectsAppVersion() {
        val elems = listOf(
            ScreenElement("e1", "button", "Search", 880, 90, 820, 40, 940, 140, "menu_search")
        )
        // 1st verified success -> trust=1, blocked when requireVerifiedTrust=true
        assertTrue(
            SkydiveActionCache.recordSuccess(
                pkg = "com.facebook.katana",
                screenSig = "sig_fb_home",
                goal = "tanvir কে search করো",
                resId = "menu_search",
                label = "Search",
                x = 880,
                y = 90,
                appVersion = 100L
            )
        )
        assertNull(
            SkydiveActionCache.lookup(
                pkg = "com.facebook.katana",
                screenSig = "sig_fb_home",
                goal = "tanvir কে search করো",
                elements = elems,
                appVersion = 100L,
                requireVerifiedTrust = true
            )
        )

        // 2nd verified success -> trust=2, unlocked for BOTH exact goal AND new intent-template query!
        assertTrue(
            SkydiveActionCache.recordSuccess(
                pkg = "com.facebook.katana",
                screenSig = "sig_fb_home",
                goal = "tanvir কে search করো",
                resId = "menu_search",
                label = "Search",
                x = 880,
                y = 90,
                appVersion = 100L
            )
        )
        val tmplHit = SkydiveActionCache.lookup(
            pkg = "com.facebook.katana",
            screenSig = "sig_fb_home",
            goal = "rakib খুঁজুন",
            elements = elems,
            appVersion = 100L,
            requireVerifiedTrust = true
        )
        assertNotNull(tmplHit)
        assertTrue(tmplHit!!.reason.startsWith("⚡ ActionCache T"))

        // App update (version 100 -> 101) blocks stale replay and resets trust back to 1
        assertNull(
            SkydiveActionCache.lookup(
                pkg = "com.facebook.katana",
                screenSig = "sig_fb_home",
                goal = "tanvir কে search করো",
                elements = elems,
                appVersion = 101L,
                requireVerifiedTrust = true
            )
        )
        assertTrue(
            SkydiveActionCache.recordSuccess(
                pkg = "com.facebook.katana",
                screenSig = "sig_fb_home",
                goal = "tanvir কে search করো",
                resId = "menu_search",
                label = "Search",
                x = 880,
                y = 90,
                appVersion = 101L
            )
        )
        assertNull(
            SkydiveActionCache.lookup(
                pkg = "com.facebook.katana",
                screenSig = "sig_fb_home",
                goal = "tanvir কে search করো",
                elements = elems,
                appVersion = 101L,
                requireVerifiedTrust = true
            )
        )
    }

    @Test
    fun actionCacheV2_zoneTieBreakIconDHashFallbackAndJsonRoundTrip() {
        val hashA = "0f0f0f0f0f0f0f0f"
        val hashClose = "0f0f0f0f0f0f0f0e" // Hamming distance 1
        val hashFar = "f0f0f0f0f0f0f0f0"

        // Record an unlabeled icon button in top-right zone with dHash
        assertTrue(
            SkydiveActionCache.recordSuccess(
                pkg = "com.example.media",
                screenSig = "sig_player",
                goal = "open equalizer",
                resId = "ic_eq",
                label = "",
                x = 900,
                y = 90,
                appVersion = 5L,
                iconHash = hashA
            )
        )
        // Round-trip v2 JSON fields (zone, hash, ver, trust)
        val json = SkydiveActionCache.encodeJson()
        assertTrue(json.contains("\"zone\":\"TR\""))
        assertTrue(json.contains("\"hash\":\"$hashA\""))
        assertTrue(json.contains("\"ver\":5"))
        SkydiveActionCache.clear()
        assertEquals(1, SkydiveActionCache.decodeAndMerge(json))

        // If resId/label changed on a custom skin, match via 64-bit dHash inside same zone!
        val unlabeledLive = listOf(
            ScreenElement("e1", "button", "", 910, 95, 860, 45, 960, 145, ""),
            ScreenElement("e2", "button", "", 80, 90, 30, 40, 130, 140, "")
        )
        val iconHit = SkydiveActionCache.lookup(
            pkg = "com.example.media",
            screenSig = "sig_player",
            goal = "open equalizer",
            elements = unlabeledLive,
            appVersion = 5L,
            liveIconHashes = mapOf("e1" to hashClose, "e2" to hashFar)
        )
        assertNotNull(iconHit)
        assertEquals("e1", iconHit!!.targetId)

        // Penalizing via recordFailure drops trust to 0 and removes entry
        SkydiveActionCache.recordFailure("com.example.media", "sig_player", "open equalizer")
        assertNull(
            SkydiveActionCache.lookup(
                pkg = "com.example.media",
                screenSig = "sig_player",
                goal = "open equalizer",
                elements = unlabeledLive,
                appVersion = 5L,
                liveIconHashes = mapOf("e1" to hashClose)
            )
        )

        // Zone tie-breaking picks duplicate button in the cached TR zone
        SkydiveActionCache.recordSuccess("com.example.app", "sig_dup", "open filter", "", "Filter", 900, 90)
        val dupElems = listOf(
            ScreenElement("b_left", "button", "Filter", 100, 90, 40, 40, 160, 140, ""),
            ScreenElement("b_right", "button", "Filter", 860, 110, 800, 60, 920, 160, "")
        )
        val zoneHit = SkydiveActionCache.lookup("com.example.app", "sig_dup", "open filter", dupElems)
        assertNotNull(zoneHit)
        assertEquals("b_right", zoneHit!!.targetId)
    }
}
