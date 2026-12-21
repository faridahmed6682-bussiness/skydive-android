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

    @Test fun skillCodecRoundTripsTier0FieldsAndRejectsUnsafeDeeplinks() {
        val safeRule = SkillRule(
            id = "sk_tier0_test",
            pkgPrefix = "com.google.android.youtube",
            intentTags = listOf("search", "video", "youtube"),
            rule = "Tap the Search icon on YouTube home bar.",
            source = "remote",
            successCount = 3,
            enabled = true,
            updatedAtMs = 1766348000000L,
            tier = 0,
            stateGate = "",
            selectorResId = "menu_item_view",
            selectorLabel = "Search",
            selectorKind = "button",
            actionType = "tap",
            deeplink = "https://www.youtube.com/results?search_query=news",
            failCount = 1
        )
        val encoded = SkillPackCodec.encode(listOf(safeRule))
        val decoded = SkillPackCodec.decode(encoded, defaultSource = "remote")
        assertEquals(1, decoded.size)
        val r = decoded.first()
        assertEquals(0, r.tier)
        assertEquals("menu_item_view", r.selectorResId)
        assertEquals("Search", r.selectorLabel)
        assertEquals("button", r.selectorKind)
        assertEquals("tap", r.actionType)
        assertEquals("https://www.youtube.com/results?search_query=news", r.deeplink)
        assertEquals(1, r.failCount)
        assertFalse(r.isQuarantined)

        // Unsafe deeplinks must be stripped while safe schemes stay allowed
        assertFalse(SkillPackCodec.isSafeDeeplink("javascript:alert(1)"))
        assertFalse(SkillPackCodec.isSafeDeeplink("file:///etc/passwd"))
        assertFalse(SkillPackCodec.isSafeDeeplink("https://example.com/../secret"))
        assertTrue(SkillPackCodec.isSafeDeeplink("youtube://results?search_query=music"))

        val unsafeJson = """{"skills":[{"id":"sk_bad","pkg":"com.example","rule":"Open target page cleanly.","tier":0,"act":"deeplink","uri":"javascript:alert(1)","fails":2}]}"""
        val unsafeDecoded = SkillPackCodec.decode(unsafeJson, defaultSource = "remote")
        assertEquals(1, unsafeDecoded.size)
        assertEquals("", unsafeDecoded.first().deeplink)
        assertTrue(unsafeDecoded.first().isQuarantined)
    }

    @Test fun skillRetrieverHandlesStateGatesIdfNoiseTagsLiveElementsAndQuarantine() {
        val tier2Keyboard = SkillRule(
            id = "sk_kb",
            pkgPrefix = "*",
            intentTags = listOf("keyboard", "search", "type"),
            rule = "Dismiss the keyboard or press the IME search action.",
            source = "remote",
            tier = 2,
            stateGate = "keyboard_open"
        )
        val quarantined = SkillRule(
            id = "sk_bad_remote",
            pkgPrefix = "com.example.app",
            intentTags = listOf("search", "cricket"),
            rule = "Tap the obsolete search button on top left.",
            source = "remote",
            failCount = 2
        )
        val liveMatchRule = SkillRule(
            id = "sk_live_match",
            pkgPrefix = "com.example.app",
            intentTags = listOf("search", "fast"),
            rule = "Tap the live search button directly.",
            source = "remote",
            tier = 0,
            selectorResId = "btn_search_live",
            selectorLabel = "Search",
            selectorKind = "button",
            actionType = "tap"
        )
        val noisyOnlyRule = SkillRule(
            id = "sk_noise",
            pkgPrefix = "com.example.app",
            intentTags = listOf("fast", "or", "context", "kb"),
            rule = "Generic layout hint for general navigation.",
            source = "remote"
        )
        val pool = listOf(tier2Keyboard, quarantined, liveMatchRule, noisyOnlyRule)
        val liveElems = listOf(
            ScreenElement("e1", "button", "Search", 860, 80, 790, 30, 930, 130, "btn_search_live")
        )
        val idf = mapOf("cricket" to 3.4f, "search" to 1.8f, "keyboard" to 2.2f)

        // Without keyboard_open state, Tier-2 rule and quarantined rule must NOT appear
        val idle = SkillRetriever.selectForPrompt(
            rules = pool,
            pkg = "com.example.app",
            goal = "fast search cricket",
            maxRules = 5,
            idfWeights = idf,
            liveElements = liveElems,
            activeStates = emptySet()
        )
        assertTrue(idle.none { it.id == "sk_kb" })
        assertTrue(idle.none { it.id == "sk_bad_remote" })
        assertEquals("sk_live_match", idle.first().id)

        // With keyboard_open active, Tier-2 recovery rule surfaces cleanly
        val withKb = SkillRetriever.selectForPrompt(
            rules = pool,
            pkg = "com.example.app",
            goal = "keyboard search",
            maxRules = 5,
            idfWeights = idf,
            activeStates = setOf("keyboard_open")
        )
        assertTrue(withKb.any { it.id == "sk_kb" })
        assertTrue(withKb.none { it.id == "sk_bad_remote" })

        // Banglish goal expands to include Bengali phonetic candidates safely
        val expanded = SkillRetriever.expandGoalTokens("gan search")
        assertTrue("gan" in expanded)
        assertTrue("search" in expanded)
        assertTrue(expanded.any { ch -> ch.any { it in '\u0980'..'\u09FF' } })
    }

    @Test fun cleanSkillPacksHaveZeroBoilerplateExpandedTier0AndManifestV5() {
        val manifestFile = listOf(
            java.io.File("../skills/divepilot-skills.json"),
            java.io.File("skills/divepilot-skills.json")
        ).firstOrNull { it.isFile }
        assertNotNull("skills/divepilot-skills.json should exist", manifestFile)
        val manifestText = manifestFile!!.readText()
        assertEquals(5, ActionParser.intField(manifestText, "version"))
        val expectedTotal = ActionParser.intField(manifestText, "total_skills") ?: 0
        val tier0Expected = ActionParser.intField(manifestText, "tier0_executable") ?: 0
        val tier2Expected = ActionParser.intField(manifestText, "tier2_state_gated") ?: 0
        assertTrue("Expected clean total in 5000..8000, got $expectedTotal", expectedTotal in 5_000..8_000)
        assertTrue("Expected >= 300 Tier-0 executable rules, got $tier0Expected", tier0Expected >= 300)
        assertTrue("Expected Tier-2 rules > 0", tier2Expected > 0)

        val skillsDir = manifestFile.parentFile!!
        val packFiles = skillsDir.listFiles { f ->
            f.isFile && f.extension == "json" && f.name != "divepilot-skills.json"
        }?.sortedBy { it.name }.orEmpty()
        assertEquals(18, packFiles.size)

        var total = 0
        var tier0 = 0
        var tier2 = 0
        var noiseTagHits = 0
        var unsafeUris = 0
        var invalidStateGates = 0
        var boilerplateHits = 0
        val uniqueIds = HashSet<String>(8_000)

        for (file in packFiles) {
            val rules = SkillPackCodec.decode(file.readText(), defaultSource = "remote", maxRules = 35_000)
            total += rules.size
            for (r in rules) {
                uniqueIds.add(r.id)
                if (" — " in r.rule || r.rule.startsWith("Core '") || r.rule.startsWith("Fast skydive rule [") || (r.rule.startsWith("[") && " • " in r.rule)) {
                    boilerplateHits++
                }
                if (r.tier == 0) {
                    tier0++
                    assertTrue(
                        "Tier-0 rule ${r.id} missing selector",
                        r.selectorResId.isNotBlank() || r.selectorLabel.isNotBlank()
                    )
                    assertTrue(
                        "Tier-0 rule ${r.id} must be safe for 0-LLM execution",
                        SkydiveActionCache.isSafeToCache(r.rule, r.selectorLabel, r.selectorResId, sensitive = false) ||
                            r.pkgPrefix == "com.bkash.customerapp" || r.pkgPrefix == "com.konasl.nagad"
                    )
                }
                if (r.tier == 2) {
                    tier2++
                    if (r.stateGate.isNotBlank() && r.stateGate !in SkillRetriever.VALID_STATE_GATES) {
                        invalidStateGates++
                    }
                }
                if (r.deeplink.isNotBlank() && !SkillPackCodec.isSafeDeeplink(r.deeplink)) {
                    unsafeUris++
                }
                noiseTagHits += r.intentTags.count { it in SkillRetriever.noiseTags }
            }
        }
        assertEquals(expectedTotal, total)
        assertEquals(total, uniqueIds.size)
        assertEquals(tier0Expected, tier0)
        assertEquals(tier2Expected, tier2)
        assertEquals("Zero boilerplate clones allowed", 0, boilerplateHits)
        assertEquals("Noise tags must be fully cleaned", 0, noiseTagHits)
        assertEquals("All deeplinks must pass safety check", 0, unsafeUris)
        assertEquals("All Tier-2 state gates must be valid", 0, invalidStateGates)
    }

    @Test fun actionCachePersistsAndReloadsSafelyAcrossRestarts() {
        val tmpFile = java.io.File.createTempFile("dp-action-cache-", ".json")
        try {
            SkydiveActionCache.clear()
            assertTrue(
                SkydiveActionCache.recordSuccess(
                    pkg = "com.google.android.youtube",
                    screenSig = "sig_yt",
                    goal = "open search",
                    resId = "menu_item_view",
                    label = "Search",
                    x = 880,
                    y = 82
                )
            )
            SkydiveActionCache.saveIfDirty(tmpFile)
            assertTrue(tmpFile.isFile && tmpFile.length() > 10)

            // Simulate fresh app restart
            SkydiveActionCache.clear()
            assertEquals(0, SkydiveActionCache.size())
            SkydiveActionCache.loadOnce(tmpFile)
            assertEquals(1, SkydiveActionCache.size())

            val elems = listOf(
                ScreenElement("e5", "button", "Search", 875, 85, 810, 35, 940, 135, "menu_item_view")
            )
            val hit = SkydiveActionCache.lookup("com.google.android.youtube", "sig_yt", "open search", elems)
            assertNotNull(hit)
            assertEquals("e5", hit!!.targetId)

            // Unsafe entries must be rejected during decode
            val badCount = SkydiveActionCache.decodeAndMerge(
                """{"entries":[{"key":"com.bkash.customerapp|s|send money","pkg":"com.bkash.customerapp","res":"btn_send","label":"Send Money","x":500,"y":800,"hits":3,"ts":1000}]}"""
            )
            assertEquals(0, badCount)
        } finally {
            tmpFile.delete()
        }
    }

    @Test fun compositeSearchBatchExtractsQueryAndBlocksSensitiveQueries() {
        assertEquals("cricket highlights", SkillPackStore.extractSearchQuery("youtube search cricket highlights"))
        assertEquals("নতুন নাটক", SkillPackStore.extractSearchQuery("youtube এ নতুন নাটক সার্চ করো"))
        assertEquals("", SkillPackStore.extractSearchQuery("open home"))
        // Regression: compound follow-up instructions must NOT be stuffed into a search query
        assertEquals("", SkillPackStore.extractSearchQuery("youtube search cricket and play first video"))
        assertEquals("", SkillPackStore.extractSearchQuery("youtube এ ক্রিকেট সার্চ করে প্রথম ভিডিও চালাও"))

        val searchRule = SkillRule(
            id = "sk_yt_search",
            pkgPrefix = "com.google.android.youtube",
            intentTags = listOf("youtube", "search"),
            rule = "YouTube Search: tap Search icon.",
            source = "remote",
            tier = 0,
            selectorResId = "menu_item_view",
            selectorLabel = "Search",
            selectorKind = "button",
            actionType = "tap"
        )
        val tap = AgentAction(action = "tap", x = 860, y = 80, targetId = "e1", reason = "⚡ SkillExec: Search")
        val batch = SkillPackStore.buildCompositeSearchBatch(searchRule, tap, "youtube search bangla news")
        assertEquals(3, batch.size)
        assertEquals("tap", batch[0].action)
        assertEquals("type", batch[1].action)
        assertEquals("bangla news", batch[1].text)
        // Regression: button icon tap opens a NEW EditText, so type step must NOT reuse the old icon corner coords
        assertEquals(-1, batch[1].x)
        assertEquals(-1, batch[1].y)
        assertEquals("", batch[1].targetId)
        assertEquals("enter", batch[2].action)

        // When tapping an editable input directly, preserve its coordinates & targetId
        val inputBatch = SkillPackStore.buildCompositeSearchBatch(searchRule.copy(selectorKind = "input"), tap, "youtube search bangla news")
        assertEquals(3, inputBatch.size)
        assertEquals(860, inputBatch[1].x)
        assertEquals(80, inputBatch[1].y)
        assertEquals("e1", inputBatch[1].targetId)

        // Sensitive query must never auto-batch type+enter
        val blocked = SkillPackStore.buildCompositeSearchBatch(searchRule, tap, "youtube search otp password")
        assertEquals(1, blocked.size)

        // Non-search button must stay single tap
        val tabRule = searchRule.copy(selectorResId = "", selectorLabel = "Shorts")
        assertEquals(1, SkillPackStore.buildCompositeSearchBatch(tabRule, tap, "youtube search shorts").size)
    }

    @Test fun macroMatcherReusesSingleSlotParameterizedWorkflowSafely() {
        val original = SavedMacro(
            id = "m_yt_search",
            goal = "search cricket on youtube",
            normalizedGoal = MacroMatcher.normalizeGoal("search cricket on youtube"),
            steps = listOf(
                MacroStep("tap", 860, 80, targetLabel = "Search", resId = "menu_item_view", pkg = "com.google.android.youtube"),
                MacroStep("type", 420, 80, text = "cricket", targetLabel = "Search YouTube", pkg = "com.google.android.youtube"),
                MacroStep("enter", pkg = "com.google.android.youtube")
            ),
            runCount = 3
        )
        val matched = MacroMatcher.findMatch("search bangla news on youtube", listOf(original))
        assertNotNull(matched)
        assertEquals("bangla news", matched!!.steps[1].text)
        // Original macro must remain unmutated
        assertEquals("cricket", original.steps[1].text)

        // Regression: slot appearing inside another word ("cat" inside "category") must NOT match
        val midWord = original.copy(
            id = "m_mid",
            goal = "open category page",
            normalizedGoal = "open category page",
            steps = listOf(MacroStep("type", 420, 80, text = "cat", pkg = "com.example"))
        )
        assertNull(MacroMatcher.findMatch("open dogegory page", listOf(midWord)))

        // Regression: repeated slot occurrence must NOT substitute ambiguously
        val repeated = original.copy(
            id = "m_dup",
            goal = "search news for news",
            normalizedGoal = "search news for news",
            steps = listOf(MacroStep("type", 420, 80, text = "news", pkg = "com.example"))
        )
        assertNull(MacroMatcher.findMatch("search sports for music", listOf(repeated)))

        // Sensitive slot or unrelated goal must never match
        assertNull(MacroMatcher.findMatch("search bank password on youtube", listOf(original)))
        assertNull(MacroMatcher.findMatch("open maps directions home", listOf(original)))
    }
}


