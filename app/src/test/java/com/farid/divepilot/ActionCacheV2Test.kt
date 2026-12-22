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

    @Test
    fun coreV3_stableFingerprintHitsAfterDynamicFeedRefresh() {
        val chrome = listOf(
            ScreenElement("t1", "button", "Search", 860, 80, 800, 40, 920, 120, "top_search"),
            ScreenElement("b1", "button", "Home", 120, 920, 40, 880, 200, 960, "tab_home", state = "selected")
        )
        val feedDay1 = chrome + listOf(
            ScreenElement("p1", "text", "Cricket match score live", 500, 450, 50, 380, 950, 520),
            ScreenElement("p2", "button", "Follow Alice", 800, 620, 700, 590, 900, 650)
        )
        val feedDay2 = chrome + listOf(
            ScreenElement("p1", "text", "Breaking weather forecast", 500, 450, 50, 380, 950, 520),
            ScreenElement("p2", "button", "Follow Bob", 800, 620, 700, 590, 900, 650)
        )

        val rich1 = ActionCacheScreenFingerprint.build("com.facebook.katana", "MainActivity", feedDay1)
        val rich2 = ActionCacheScreenFingerprint.build("com.facebook.katana", "MainActivity", feedDay2)
        val stable1 = ActionCacheScreenFingerprint.buildStable("com.facebook.katana", "MainActivity", feedDay1)
        val stable2 = ActionCacheScreenFingerprint.buildStable("com.facebook.katana", "MainActivity", feedDay2)

        assertTrue(rich1 != rich2)
        assertEquals(stable1, stable2)

        // Learn twice on day 1 feed
        repeat(2) {
            assertTrue(
                SkydiveActionCache.recordSuccess(
                    pkg = "com.facebook.katana",
                    screenSig = rich1,
                    goal = "open search",
                    resId = "top_search",
                    label = "Search",
                    x = 860,
                    y = 80,
                    appVersion = 10L,
                    expectedOutcome = "search_opened",
                    stableSig = stable1
                )
            )
        }
        // Day 2 feed has totally different posts -> richSig misses, stableSig hits cleanly!
        val hit = SkydiveActionCache.lookup(
            pkg = "com.facebook.katana",
            screenSig = rich2,
            goal = "open search",
            elements = feedDay2,
            appVersion = 10L,
            requireVerifiedTrust = true,
            stableSig = stable2
        )
        assertNotNull(hit)
        assertEquals("t1", hit!!.targetId)
        assertTrue(hit.reason.startsWith("⚡ ActionCache S"))
    }

    @Test
    fun coreV3_unlabeledIconOnlyButtonAndContextAndDriftGuardAndOutcomeVerify() {
        val iconHash = "123456789abcdef0"
        val iconNear = "123456789abcdef1" // Hamming distance 1

        // 1) Completely unlabeled, resId-less icon button IS cacheable with valid dHash
        assertTrue(SkydiveActionCache.isSafeToCache("open menu", "", "", sensitive = false, iconHash = iconHash))
        assertTrue(
            SkydiveActionCache.recordSuccess(
                pkg = "com.example.chat",
                screenSig = "sig_chat_home",
                goal = "open menu",
                resId = "",
                label = "",
                x = 920,
                y = 90,
                iconHash = iconHash,
                expectedOutcome = "ui_changed",
                stableSig = "act=main|tr:header",
                actionKind = "long_press"
            )
        )
        assertTrue(
            SkydiveActionCache.needsIconHashesForLookup(
                "com.example.chat", "sig_chat_home", "open menu", "act=main|tr:header"
            )
        )
        val unlabeledLive = listOf(
            ScreenElement("ic1", "button", "", 915, 92, 870, 50, 960, 134, "")
        )
        val iconHit = SkydiveActionCache.lookup(
            pkg = "com.example.chat",
            screenSig = "sig_chat_home",
            goal = "open menu",
            elements = unlabeledLive,
            liveIconHashes = mapOf("ic1" to iconNear)
        )
        assertNotNull(iconHit)
        assertEquals("long_press", iconHit!!.action)
        assertEquals("ic1", iconHit.targetId)

        // 2) Duplicate label uses context tie-breaking; far-away lone label is blocked by drift guard
        SkydiveActionCache.recordSuccess(
            pkg = "com.example.shop",
            screenSig = "sig_cart",
            goal = "open promo",
            resId = "",
            label = "Apply",
            x = 820,
            y = 500,
            context = "Promo Card",
            expectedOutcome = "kb_opened"
        )
        val dupCtxElems = listOf(
            ScreenElement("a1", "button", "Apply", 820, 500, 740, 470, 900, 530, context = "Coupon Row"),
            ScreenElement("a2", "button", "Apply", 820, 520, 740, 490, 900, 550, context = "Promo Card")
        )
        val ctxHit = SkydiveActionCache.lookup("com.example.shop", "sig_cart", "open promo", dupCtxElems)
        assertEquals("a2", ctxHit?.targetId)

        // Same lone label jumped to opposite corner (> 340 norm units) -> refuse blind click!
        val driftedLone = listOf(
            ScreenElement("far", "button", "Apply", 120, 120, 60, 90, 180, 150, context = "Other")
        )
        assertNull(SkydiveActionCache.lookup("com.example.shop", "sig_cart", "open promo", driftedLone))

        // 3) JSON round-trip preserves v3 fields + outcome verification penalizes mismatch
        val json = SkydiveActionCache.encodeJson()
        assertTrue(json.contains("\"ctx\":\"Promo Card\""))
        assertTrue(json.contains("\"out\":\"kb_opened\""))
        assertTrue(json.contains("\"act\":\"long_press\""))
        SkydiveActionCache.clear()
        assertTrue(SkydiveActionCache.decodeAndMerge(json) >= 2)

        assertTrue(
            !SkydiveActionCache.verifyOutcome(
                pkg = "com.example.shop",
                screenSig = "sig_cart",
                goal = "open promo",
                actualOutcome = "ui_changed",
                uiChanged = true
            )
        )
        assertTrue(SkydiveActionCache.stats().totalEntries >= 1)
    }
}
