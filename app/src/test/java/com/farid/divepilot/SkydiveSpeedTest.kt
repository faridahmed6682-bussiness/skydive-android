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

    @Test fun speculativePrefetchPolicyBlocksUnsafeAndSensitiveContexts() {
        val elems = listOf(
            ScreenElement("e1", "button", "Search", 860, 80, 790, 30, 930, 130, "menu_search")
        )
        assertTrue(
            SpeculativePrefetchPolicy.canPrefetch(
                actionOk = true,
                actionChanged = true,
                stepSensitive = false,
                hasFollowUps = false,
                steeringPending = false,
                isStuck = false,
                trackingCount = false,
                richTree = true,
                contentApp = false,
                afterPkg = "com.google.android.youtube",
                afterElements = elems
            )
        )
        // Must block banking/wallet, password fields, sensitive steps, NO_CHANGE, steering, stuck, or follow-up batches
        assertFalse(SpeculativePrefetchPolicy.canPrefetch(true, true, false, false, false, false, false, true, false, "com.bkash.customerapp", elems))
        assertFalse(SpeculativePrefetchPolicy.canPrefetch(true, true, true, false, false, false, false, true, false, "com.google.android.youtube", elems))
        assertFalse(SpeculativePrefetchPolicy.canPrefetch(true, false, false, false, false, false, false, true, false, "com.google.android.youtube", elems))
        assertFalse(SpeculativePrefetchPolicy.canPrefetch(true, true, false, true, false, false, false, true, false, "com.google.android.youtube", elems))
        assertFalse(SpeculativePrefetchPolicy.canPrefetch(true, true, false, false, true, false, false, true, false, "com.google.android.youtube", elems))
        val pwElems = listOf(ScreenElement("e1", "input", "Enter code", 500, 400, 200, 360, 800, 440, state = "password"))
        assertFalse(SpeculativePrefetchPolicy.canPrefetch(true, true, false, false, false, false, false, true, false, "com.example.app", pwElems))
    }

    @Test fun speculativePrefetcherReusesExactMatchAndRollsBackOnDrift() {
        val elems = listOf(
            ScreenElement("e1", "button", "Home", 150, 920, 50, 870, 250, 970, "tab_home")
        )
        val handoff = HandedOffScreen("com.google.android.youtube", elems, "sig_1", 12L, false, 1000)
        assertTrue(handoff.isReusable("com.google.android.youtube", 12L, steeringPending = false))
        assertFalse(handoff.isReusable("com.google.android.youtube", 13L, steeringPending = false))
        assertFalse(handoff.isReusable("com.android.settings", 12L, steeringPending = false))
        assertFalse(handoff.isReusable("com.google.android.youtube", 12L, steeringPending = true))

        val prefetcher = SpeculativePrefetcher<String>()
        prefetcher.start("com.google.android.youtube", "sig_1", 12L) { isCancelled ->
            if (isCancelled()) null else "prepared_plan"
        }
        val hit = prefetcher.takeMatching("com.google.android.youtube", "sig_1", 12L, steeringPending = false, waitMs = 500L)
        assertNotNull(hit)
        assertEquals("prepared_plan", hit!!.first)

        // Rollback guard: any drift in uiSeq/sig/pkg or pending steering discards speculative output immediately
        prefetcher.start("com.google.android.youtube", "sig_1", 15L) { "stale_plan" }
        assertNull(prefetcher.takeMatching("com.google.android.youtube", "sig_1", 16L, steeringPending = false, waitMs = 200L))
        prefetcher.start("com.google.android.youtube", "sig_2", 20L) { "steered_plan" }
        assertNull(prefetcher.takeMatching("com.google.android.youtube", "sig_2", 20L, steeringPending = true, waitMs = 200L))
    }

    @Test fun pointerMotionAdaptiveOverlapAndDriftGuard() {
        // Near-zero distance snaps with 0ms delay
        assertEquals(0L, PointerMotion.adaptiveDurationMs(2f, 3f, fastPath = true))
        assertEquals(0L, PointerMotion.adaptiveDurationMs(2f, 3f, fastPath = false))

        // Fast path is strictly bounded tighter than standard path
        val fastDur = PointerMotion.adaptiveDurationMs(1200f, 3f, fastPath = true)
        val normDur = PointerMotion.adaptiveDurationMs(1200f, 3f, fastPath = false)
        assertTrue(fastDur in 48L..95L)
        assertTrue(normDur in 85L..145L)
        assertTrue(fastDur < normDur)

        // Work overlapped with the glide subtracts from remaining wait (zero wasted time)
        assertEquals(0L, PointerMotion.remainingWaitMs(80L, elapsedOverlapMs = 95L, fastPath = true))
        assertEquals(45L, PointerMotion.remainingWaitMs(80L, elapsedOverlapMs = 35L, fastPath = true))
        assertEquals(90L, PointerMotion.remainingWaitMs(200L, elapsedOverlapMs = 0L, fastPath = true))
        assertEquals(135L, PointerMotion.remainingWaitMs(200L, elapsedOverlapMs = 0L, fastPath = false))

        // Ambient hover stays within gentle bounds and pulse stays normalized
        val (dx, dy) = PointerMotion.ambientOffset(350L, 3f)
        assertTrue(kotlin.math.abs(dx) <= 42.1f)
        assertTrue(kotlin.math.abs(dy) <= 25.6f)
        val pulse = PointerMotion.ambientPulse(350L)
        assertTrue(pulse in 0f..1f)

        // Click-ready drift guard: ignore harmless video/timer ticks unless popup collided or package changed
        assertFalse(PointerMotion.shouldAbortBeforeClick(startSeq = 10L, currentSeq = 10L, stopRequested = false, packageChanged = false, targetCollision = false))
        assertFalse(PointerMotion.shouldAbortBeforeClick(startSeq = 10L, currentSeq = 11L, stopRequested = false, packageChanged = false, targetCollision = false))
        assertTrue(PointerMotion.shouldAbortBeforeClick(startSeq = 10L, currentSeq = 11L, stopRequested = false, packageChanged = false, targetCollision = true))
        assertTrue(PointerMotion.shouldAbortBeforeClick(startSeq = 10L, currentSeq = 10L, stopRequested = false, packageChanged = true, targetCollision = false))
        assertTrue(PointerMotion.shouldAbortBeforeClick(startSeq = 10L, currentSeq = 10L, stopRequested = true))
        assertFalse(PointerMotion.shouldAbortBeforeClick(startSeq = 0L, currentSeq = 5L, stopRequested = false))
    }

    @Test fun dynamicHedgeDelayAdaptsToPrimaryLatency() {
        assertEquals(580L, FailoverPolicy.dynamicHedgeDelayMs(null))
        assertEquals(580L, FailoverPolicy.dynamicHedgeDelayMs(0.0))
        assertEquals(380L, FailoverPolicy.dynamicHedgeDelayMs(200.0))
        assertEquals(460L, FailoverPolicy.dynamicHedgeDelayMs(400.0))
        assertEquals(680L, FailoverPolicy.dynamicHedgeDelayMs(1500.0))
    }

    @Test fun autoTier0PromotesQuarantinesAndPersistsSafely() {
        AutoTier0Store.clear()
        val live = listOf(
            ScreenElement("e1", "button", "Skip", 880, 120, 810, 80, 950, 160, "skip_btn")
        )
        // 1st success should NOT promote yet
        assertFalse(AutoTier0Store.recordSuccess("com.google.android.youtube", "skip ad", "skip_btn", "Skip", sensitive = false))
        assertNull(AutoTier0Store.lookup("com.google.android.youtube", "skip ad", live))

        // 2nd consecutive identical success promotes to layout-independent Tier-0
        assertTrue(AutoTier0Store.recordSuccess("com.google.android.youtube", "skip ad", "skip_btn", "Skip", sensitive = false))
        val movedLive = listOf(
            ScreenElement("e9", "button", "Skip", 720, 240, 650, 200, 790, 280, "skip_btn")
        )
        val hit = AutoTier0Store.lookup("com.google.android.youtube", "skip ad", movedLive)
        assertNotNull(hit)
        assertEquals(720, hit!!.x)
        assertEquals(240, hit.y)
        assertEquals("e9", hit.targetId)

        // Ambiguous duplicate resource-id must NOT blind-click
        val dupLive = listOf(
            ScreenElement("e1", "button", "Skip", 200, 200, 120, 160, 280, 240, "skip_btn"),
            ScreenElement("e2", "button", "Skip", 800, 200, 720, 160, 880, 240, "skip_btn")
        )
        assertNull(AutoTier0Store.lookup("com.google.android.youtube", "skip ad", dupLive))

        // Banking/wallet & sensitive targets must NEVER promote
        assertFalse(AutoTier0Store.recordSuccess("com.bkash.customerapp", "send money", "btn_send", "Send", sensitive = false))
        assertFalse(AutoTier0Store.recordSuccess("com.bkash.customerapp", "send money", "btn_send", "Send", sensitive = false))
        assertFalse(AutoTier0Store.recordSuccess("com.example.app", "confirm payment", "btn_pay", "Pay", sensitive = false))
        assertFalse(AutoTier0Store.recordSuccess("com.example.app", "open tab", "btn_x", "Open", sensitive = true))

        // Persistence round-trip keeps promoted safe rules only
        val encoded = AutoTier0Store.encodeJson()
        AutoTier0Store.clear()
        assertEquals(1, AutoTier0Store.decodeAndMerge(encoded))
        assertNotNull(AutoTier0Store.lookup("com.google.android.youtube", "skip ad", movedLive))

        // Immediate quarantine on single failure
        AutoTier0Store.recordFailure("com.google.android.youtube", "skip ad")
        assertNull(AutoTier0Store.lookup("com.google.android.youtube", "skip ad", movedLive))
        AutoTier0Store.clear()
    }

    @Test fun appPolicyStoreEnforcesSafetyOnBankingAppsAndPersists() {
        AppPolicyStore.clear()
        // Normal app defaults to SMART and cycles SMART -> TRUST -> HARD -> SMART
        assertEquals(AppPolicyMode.SMART, AppPolicyStore.modeFor("com.google.android.youtube"))
        assertEquals(AppPolicyMode.TRUST, AppPolicyStore.cycleMode("com.google.android.youtube"))
        assertTrue(AppPolicyStore.shouldSkipCloudSafetyCheck("com.google.android.youtube"))
        assertEquals(AppPolicyMode.HARD, AppPolicyStore.cycleMode("com.google.android.youtube"))
        assertTrue(AppPolicyStore.requiresEveryTapApproval("com.google.android.youtube"))
        assertEquals(AppPolicyMode.SMART, AppPolicyStore.cycleMode("com.google.android.youtube"))

        // Sensitive/banking app can NEVER be set to TRUST even via JSON injection
        assertEquals(AppPolicyMode.HARD, AppPolicyStore.setMode("com.bkash.customerapp", AppPolicyMode.TRUST))
        assertFalse(AppPolicyStore.shouldSkipCloudSafetyCheck("com.bkash.customerapp"))
        AppPolicyStore.decodeAndMerge("""{"com.konasl.nagad":"TRUST","com.android.settings":"TRUST"}""")
        assertEquals(AppPolicyMode.HARD, AppPolicyStore.modeFor("com.konasl.nagad"))
        assertEquals(AppPolicyMode.TRUST, AppPolicyStore.modeFor("com.android.settings"))
        val saved = AppPolicyStore.encodeJson()
        AppPolicyStore.clear()
        assertEquals(3, AppPolicyStore.decodeAndMerge(saved))
        assertEquals(AppPolicyMode.HARD, AppPolicyStore.modeFor("com.bkash.customerapp"))
        assertEquals(AppPolicyMode.HARD, AppPolicyStore.modeFor("com.konasl.nagad"))
        assertEquals(AppPolicyMode.TRUST, AppPolicyStore.modeFor("com.android.settings"))
        AppPolicyStore.clear()
    }

    @Test fun userMemoryStoreFiltersSecretsAndCapsPromptLength() {
        UserMemoryStore.clear()
        assertTrue(UserMemoryStore.remember("lang", "bn"))
        UserMemoryStore.recordAppAffinity("com.google.android.youtube", "Shorts", sensitive = false)
        // Must block passwords/OTP/banking targets
        assertFalse(UserMemoryStore.remember("bank_pin", "1234"))
        assertFalse(UserMemoryStore.remember("otp", "998877"))
        UserMemoryStore.recordAppAffinity("com.bkash.customerapp", "Send Money", sensitive = false)

        val prompt = UserMemoryStore.promptBlock("com.google.android.youtube")
        assertTrue(prompt.startsWith("UserPrefs:"))
        assertTrue(prompt.contains("top_youtube=Shorts"))
        assertTrue(prompt.length <= 156)

        val raw = UserMemoryStore.encodeJson()
        UserMemoryStore.clear()
        assertTrue(UserMemoryStore.decodeAndMerge(raw) >= 2)
        assertTrue(UserMemoryStore.promptBlock("com.google.android.youtube").contains("Shorts"))
        UserMemoryStore.clear()
    }

    @Test fun intentCommandParserSupportsBengaliDigitsAndHourOnlyAlarms() {
        assertEquals("7:30", IntentCommandParser.normalizeDigits("৭:৩০"))
        val alarmBn = IntentCommandParser.parse("সকাল ৭টায় অ্যালার্ম দাও")
        assertTrue(alarmBn is DirectCommand.SetAlarm)
        assertEquals(7, (alarmBn as DirectCommand.SetAlarm).hour)
        assertEquals(0, alarmBn.minute)

        val alarmPm = IntentCommandParser.parse("রাত ৯:১৫ অ্যালার্ম")
        assertTrue(alarmPm is DirectCommand.SetAlarm)
        assertEquals(21, (alarmPm as DirectCommand.SetAlarm).hour)
        assertEquals(15, alarmPm.minute)

        val timerBn = IntentCommandParser.parse("৫ মিনিটের টাইমার দাও")
        assertTrue(timerBn is DirectCommand.SetTimer)
        assertEquals(300, (timerBn as DirectCommand.SetTimer).seconds)
    }

    @Test fun fourWayScrollSupportedAcrossParserSafetyFastPathAndGeometry() {
        val left = ActionParser.parse("""{"action":"scroll_left","id":"e2"}""")
        val right = ActionParser.parse("""{"action":"scroll_right","y":160}""")
        assertNotNull(left)
        assertNotNull(right)
        assertEquals("scroll_left", left!!.action)
        assertEquals("scroll_right", right!!.action)
        assertFalse(SafetyGate.needsApproval(left, "বামে স্ক্রল করো"))
        assertFalse(SafetyGate.needsApproval(right, "ডানে স্ক্রল করো"))

        assertEquals("scroll_left", FastLocalPlanner.matchSingleStep("বামে স্ক্রল করো")?.action)
        assertEquals("scroll_right", FastLocalPlanner.matchSingleStep("ডানে স্ক্রল করো")?.action)
        assertEquals("scroll_left", SkydiveFastPath.tryMatch(
            "scroll left", null, listOf(ScreenElement("e1", "text", "Hello", 500, 500, 100, 400, 900, 600)), emptyList(), false
        )?.action)
        assertEquals("scroll_right", SkydiveFastPath.tryMatch(
            "ডানে যাও", null, listOf(ScreenElement("e1", "text", "Hello", 500, 500, 100, 400, 900, 600)), emptyList(), false
        )?.action)

        // Geometry keeps horizontal swipes away from system edge-back (<140 / >860) and honors strip Y
        val stripElems = listOf(
            ScreenElement("e2", "button", "Reels", 480, 155, 360, 130, 600, 180)
        )
        val leftSwipe = ScrollGeometry.computeNormalizedSwipe(left, stripElems)
        assertTrue(leftSwipe[0] < leftSwipe[2]) // left -> right finger drag reveals left content
        assertEquals(155, leftSwipe[1])
        assertEquals(155, leftSwipe[3])
        assertTrue(leftSwipe[0] >= 140 && leftSwipe[2] <= 860)

        val rightSwipe = ScrollGeometry.computeNormalizedSwipe(right!!, stripElems)
        assertTrue(rightSwipe[0] > rightSwipe[2]) // right -> left finger drag reveals right content
        assertEquals(160, rightSwipe[1])
        assertTrue(rightSwipe[0] <= 860 && rightSwipe[2] >= 140)

        val downSwipe = ScrollGeometry.computeNormalizedSwipe(AgentAction("scroll_down"), stripElems)
        assertTrue(downSwipe[1] > downSwipe[3])
        val upSwipe = ScrollGeometry.computeNormalizedSwipe(AgentAction("scroll_up"), stripElems)
        assertTrue(upSwipe[1] < upSwipe[3])

        // parseBatch honors larger page-wide batches up to 10 actions
        val batchJson = """{"action":"tap","id":"e1","next_steps":[""" +
            (2..11).joinToString(",") { """{"action":"tap","id":"e$it"}""" } + "]}"
        val parsedBatch = ActionParser.parseBatch(batchJson, maxSteps = 10)
        assertEquals(10, parsedBatch.size)
    }

    @Test fun actionReflectorDetectsInPlaceMultiRowToggleCountChanges() {
        // Simulates Facebook People list where "Cancel" and multiple "Add friend" buttons already exist,
        // and tapping 1 "Add friend" turns it into "Cancel" (unique label set looks identical!).
        val before = listOf(
            ScreenElement("e1", "button", "Cancel", 560, 260, 480, 240, 640, 280, context = "Sadiya Afreen"),
            ScreenElement("e2", "button", "Add friend", 560, 415, 480, 395, 640, 435, context = "Syifa Syahda"),
            ScreenElement("e3", "button", "Follow", 560, 680, 480, 660, 640, 700, context = "Sadia Rahman"),
            ScreenElement("e4", "button", "Add friend", 560, 835, 480, 815, 640, 855, context = "Sadia Tasnim Onu")
        )
        val after = listOf(
            ScreenElement("e1", "button", "Cancel", 560, 260, 480, 240, 640, 280, context = "Sadiya Afreen"),
            ScreenElement("e2", "button", "Cancel", 560, 415, 480, 395, 640, 435, context = "Syifa Syahda"),
            ScreenElement("e3", "button", "Follow", 560, 680, 480, 660, 640, 700, context = "Sadia Rahman"),
            ScreenElement("e4", "button", "Add friend", 560, 835, 480, 815, 640, 855, context = "Sadia Tasnim Onu")
        )
        val ref = ActionReflector.reflect(
            AgentAction("tap", 560, 415, targetId = "e2"),
            "com.facebook.katana", "com.facebook.katana", before, after, executedOk = true
        )
        assertEquals(ReflectionVerdict.SMALL_CHANGE, ref.verdict)

        val counter = TaskProgressCounter.fromGoal("20 জনকে Add friend করো")
        assertTrue(
            counter.recordAttempt(
                action = AgentAction("tap", 560, 415, targetId = "e2"),
                ok = true,
                noChange = (ref.verdict == ReflectionVerdict.NO_CHANGE),
                targetLabel = "Add friend",
                targetContext = "Syifa Syahda",
                screenSig = "fb_people_1"
            )
        )
        assertEquals(1, counter.completed)
    }

    @Test fun pageBatchSweeperSelectsExactMatchingButtonsAndRejectsFollowCancelUnsafeOrConditional() {
        val peopleScreen = listOf(
            ScreenElement("e1", "button", "Cancel", 560, 260, 480, 240, 640, 280, context = "Sadiya Afreen"),
            ScreenElement("e2", "button", "Add friend", 560, 415, 480, 395, 640, 435, context = "Syifa Syahda"),
            ScreenElement("e3", "button", "Cancel", 560, 600, 480, 580, 640, 620, context = "Sadia Islam"),
            ScreenElement("e4", "button", "Follow", 560, 680, 480, 660, 640, 700, context = "Sadia Rahman"),
            ScreenElement("e5", "button", "Follow", 560, 760, 480, 740, 640, 780, context = "Saidah Ngasem"),
            ScreenElement("e6", "button", "Add friend", 560, 835, 480, 815, 640, 855, context = "Sadia Tasnim Onu"),
            ScreenElement("e7", "button", "Add friend", 560, 965, 480, 945, 640, 985, context = "Sa Dia") // bottom nav edge -> waits for scroll
        )
        val goal = "Sadia লিখে সার্চ করে ২০ জনকে Add friend করো"
        val counter = TaskProgressCounter.fromGoal(goal)
        val firstTap = AgentAction("tap", 560, 415, targetId = "e2")
        val seed = PageBatchSweeper.buildSeedIfEligible(
            goal = goal,
            pkg = "com.facebook.katana",
            counter = counter,
            tappedAction = firstTap,
            tappedElement = peopleScreen[1],
            tappedLabel = "Add friend",
            approveEveryTap = false,
            hasSensitiveOrPassword = false
        )
        assertNotNull(seed)
        assertEquals(PageBatchSweeper.SweepRole.ADD_FRIEND, seed!!.role)
        assertTrue(seed.allowAutoScroll)

        val clicked = linkedSetOf(PageBatchSweeper.rowKey(peopleScreen[1]))
        assertEquals(1, PageBatchSweeper.countVisibleMatches(peopleScreen, seed, clicked))
        val next = PageBatchSweeper.pickNextTarget(peopleScreen, seed, clicked)
        assertNotNull(next)
        assertEquals("e6", next!!.id) // Sadia Tasnim Onu Add friend; NEVER Follow (e4/e5) or Cancel (e1/e3) or edge (e7)

        clicked.add(PageBatchSweeper.rowKey(next))
        assertNull(PageBatchSweeper.pickNextTarget(peopleScreen, seed, clicked))

        // Follow role must NOT match "6K followers" or "Following" or "Add friend"
        val followSeed = PageBatchSweeper.SweepSeed(PageBatchSweeper.SweepRole.FOLLOW, "com.instagram.android", "Follow")
        val followerCountBtn = ScreenElement("e9", "button", "6K followers", 500, 400, 300, 380, 700, 420)
        assertFalse(PageBatchSweeper.matchesRole(followerCountBtn, followSeed))
        assertFalse(PageBatchSweeper.matchesRole(peopleScreen[1], followSeed))
        assertTrue(PageBatchSweeper.matchesRole(peopleScreen[3], followSeed))

        // Conditional per-row filter goal must NOT unlock blind 0-LLM sweeper
        val condGoal = "যাদের বাসা ঢাকা তাদের ২০ জনকে Add friend করো"
        assertTrue(PageBatchSweeper.hasRowFilterCondition(condGoal))
        assertNull(
            PageBatchSweeper.buildSeedIfEligible(
                goal = condGoal,
                pkg = "com.facebook.katana",
                counter = TaskProgressCounter.fromGoal(condGoal),
                tappedAction = firstTap,
                tappedElement = peopleScreen[1],
                tappedLabel = "Add friend",
                approveEveryTap = false,
                hasSensitiveOrPassword = false
            )
        )

        // Page-only sweep ("এই পেজের সব Add friend এ ক্লিক করো") works cleanly without auto-scroll
        val pageGoal = "এই পেজের সব Add friend বাটনে ক্লিক করো"
        val pageSeed = PageBatchSweeper.buildSeedIfEligible(
            goal = pageGoal,
            pkg = "com.facebook.katana",
            counter = TaskProgressCounter.fromGoal(pageGoal),
            tappedAction = firstTap,
            tappedElement = peopleScreen[1],
            tappedLabel = "Add friend",
            approveEveryTap = false,
            hasSensitiveOrPassword = false
        )
        assertNotNull(pageSeed)
        assertFalse(pageSeed!!.allowAutoScroll)

        // Banking package & blocking limit popup must block sweeper immediately
        assertNull(
            PageBatchSweeper.buildSeedIfEligible(
                goal = goal,
                pkg = "com.bKash.customerapp",
                counter = counter,
                tappedAction = firstTap,
                tappedElement = peopleScreen[1],
                tappedLabel = "Add friend",
                approveEveryTap = false,
                hasSensitiveOrPassword = false
            )
        )
        assertFalse(PageBatchSweeper.hasBlockingPopup(peopleScreen))
        assertTrue(
            PageBatchSweeper.hasBlockingPopup(
                peopleScreen + ScreenElement("e10", "text", "You're temporarily blocked from adding friends", 500, 500, 100, 420, 900, 580)
            )
        )
    }

    @Test fun candidateRankerBilingualPreRankTrimsPromptAndCapsSoMBadges() {
        val denseScreen = (1..55).map { i ->
            when (i) {
                42 -> ScreenElement("e42", "button", "Settings", 900, 910, 820, 880, 980, 940, resId = "btn_settings")
                43 -> ScreenElement("e43", "button", "Delete account", 500, 920, 300, 890, 700, 950, resId = "btn_delete")
                else -> ScreenElement("e$i", "button", "Card Item $i", 500, (i * 15).coerceAtMost(850), 80, (i * 15 - 10).coerceAtLeast(40), 920, (i * 15 + 10).coerceAtMost(870))
            }
        }
        val comp = ElementCompressor.compress(denseScreen, goal = "সেটিংস এ যাও")
        assertTrue(comp.keptCount in 25..34)
        assertTrue("e42" in comp.text && "Settings" in comp.text)

        val som = CandidateRanker.selectSoMCandidates(denseScreen, goal = "সেটিংস এ যাও", maxBadges = 18)
        assertEquals(18, som.size)
        assertTrue(som.any { it.id == "e42" })

        val fastTap = CandidateRanker.tryHighConfidenceMatch("সেটিংস এ যাও", null, denseScreen)
        assertNotNull(fastTap)
        assertEquals("e42", fastTap!!.targetId)

        val tied = listOf(
            ScreenElement("e1", "button", "Profile", 300, 400, 200, 380, 400, 420, context = "Sadia Afreen"),
            ScreenElement("e2", "button", "Profile", 300, 560, 200, 540, 400, 580, context = "Sadia Rahman")
        )
        assertNull(CandidateRanker.tryHighConfidenceMatch("Profile খোলো", null, tied))
        assertNull(CandidateRanker.tryHighConfidenceMatch("ডিলিট করো", null, denseScreen))
    }

    @Test fun sseStreamParserExtractsEarlyIdHandlesBatchAndBlocksSensitiveEarlyPreGlide() {
        val seenIds = ArrayList<String>()
        val acc = SseStreamParser.Accumulator { seenIds.add(it) }
        assertFalse(acc.onSseLine(": keep-alive"))
        assertFalse(acc.onSseLine("event: chunk"))
        assertFalse(acc.onSseLine("""data: {"choices":[{"delta":{"content":"{\"action\":\"tap\","}}]}"""))
        assertTrue(seenIds.isEmpty())
        assertFalse(acc.onSseLine("""data: {"choices":[{"delta":{"content":"\"id\":\"e9\","}}]}"""))
        assertEquals(listOf("e9"), seenIds)
        assertTrue(acc.onSseLine("""data: {"choices":[{"delta":{"content":"\"reason\":\"খুঁজি\"}"}}],"usage":{"prompt_tokens":120,"completion_tokens":11}}"""))
        val parsed = ActionParser.parse(acc.text())
        assertNotNull(parsed)
        assertEquals("tap", parsed!!.action)
        assertEquals("e9", parsed.targetId)
        assertEquals("খুঁজি", parsed.reason)
        assertEquals(120L, acc.promptTokens)
        assertEquals(11L, acc.completionTokens)

        val sensitiveIds = ArrayList<String>()
        val sensAcc = SseStreamParser.Accumulator { sensitiveIds.add(it) }
        assertFalse(sensAcc.onSseLine("""data: {"choices":[{"delta":{"content":"{\"sensitive\":true,\"action\":\"tap\",\"id\":\"e3\""}}]}"""))
        assertTrue(sensAcc.onSseLine("""data: {"choices":[{"delta":{"content":"}"}}]}"""))
        assertTrue(sensitiveIds.isEmpty())

        val batchAcc = SseStreamParser.Accumulator()
        assertFalse(batchAcc.onSseLine("""data: {"choices":[{"delta":{"content":"{\"action\":\"tap\",\"id\":\"e1\",\"next_steps\":[{\"action\":\"tap\",\"id\":\"e2\"}"}}]}"""))
        assertTrue(batchAcc.onSseLine("""data: {"choices":[{"delta":{"content":"]}"}}]}"""))
        assertEquals(2, ActionParser.parseBatch(batchAcc.text(), maxSteps = 10).size)
    }

    @Test fun stepTelemetryComputesPercentilesBreakdownAndFirstTapAccuracy() {
        val telemetry = StepTelemetry()
        telemetry.record(StepTiming(1, "Skydive", 12, 0, 0, 35, 180, 227, isClick = true, firstTapAccurate = true, isZeroLlm = true))
        telemetry.record(StepTiming(2, "Worker", 15, 0, 820, 42, 240, 1117, isClick = true, firstTapAccurate = true, isZeroLlm = false))
        telemetry.record(StepTiming(3, "PageSweep", 0, 0, 0, 28, 190, 218, isClick = true, firstTapAccurate = true, isZeroLlm = true))
        telemetry.record(StepTiming(4, "Planner", 20, 110, 1950, 50, 420, 2550, isClick = true, firstTapAccurate = false, isZeroLlm = false))
        telemetry.record(StepTiming(5, "Worker", 14, 0, 740, 30, 150, 934, isClick = false, firstTapAccurate = true, isZeroLlm = false))

        assertEquals(5, telemetry.count)
        assertEquals(934L, telemetry.p50TotalMs())
        assertEquals(2550L, telemetry.p95TotalMs())
        assertEquals(75, telemetry.firstTapAccuracyPct())
        assertEquals(40, telemetry.zeroLlmPct())
        assertTrue(telemetry.formatStepBreakdown(telemetry.snapshot()[1]).contains("llm:820"))
        val summary = telemetry.formatTaskSummaryBn()
        assertTrue("p50=934ms" in summary && "p95=2550ms" in summary && "75%" in summary)
    }

    @Test fun parameterizedMacroHandlesOneAndTwoSlotsWithStrictLiveTargetCheck() {
        val searchMacro = SavedMacro(
            id = "m_yt_search",
            goal = "YouTube এ cricket search করো",
            normalizedGoal = MacroMatcher.normalizeGoal("YouTube এ cricket search করো"),
            steps = listOf(
                MacroStep("tap", 880, 75, targetLabel = "Search", resId = "menu_search", pkg = "com.google.android.youtube"),
                MacroStep("type", 500, 90, text = "cricket", targetLabel = "Search YouTube", resId = "search_edit_text", pkg = "com.google.android.youtube"),
                MacroStep("enter", pkg = "com.google.android.youtube")
            ),
            runCount = 3
        )
        val newSearch = MacroMatcher.findMatch("YouTube এ natok search করো", listOf(searchMacro))
        assertNotNull(newSearch)
        assertEquals("natok", newSearch!!.steps[1].text)

        val oneSlotMsgMacro = SavedMacro(
            id = "m_msg_one_slot",
            goal = "Messenger এ Karim কে Hello পাঠাও",
            normalizedGoal = MacroMatcher.normalizeGoal("Messenger এ Karim কে Hello পাঠাও"),
            steps = listOf(
                MacroStep("tap", 500, 320, targetLabel = "Karim", resId = "thread_title", pkg = "com.facebook.orca"),
                MacroStep("type", 420, 920, text = "Hello", targetLabel = "Message", pkg = "com.facebook.orca"),
                MacroStep("tap", 930, 920, targetLabel = "Send", resId = "send_btn", pkg = "com.facebook.orca")
            ),
            runCount = 4
        )
        val swapped = MacroMatcher.findMatch("Messenger এ Karim কে Assalamu Alaikum পাঠাও", listOf(oneSlotMsgMacro))
        assertNotNull(swapped)
        assertEquals("assalamu alaikum", swapped!!.steps[1].text)

        val twoTypeMacro = SavedMacro(
            id = "m_two_type",
            goal = "Messenger এ Karim কে Hello পাঠাও",
            normalizedGoal = MacroMatcher.normalizeGoal("Messenger এ Karim কে Hello পাঠাও"),
            steps = listOf(
                MacroStep("type", 450, 120, text = "Karim", resId = "search_input", pkg = "com.facebook.orca"),
                MacroStep("tap", 500, 320, targetLabel = "Karim", resId = "row_title", pkg = "com.facebook.orca"),
                MacroStep("type", 420, 920, text = "Hello", resId = "msg_input", pkg = "com.facebook.orca"),
                MacroStep("tap", 930, 920, targetLabel = "Send", resId = "send_btn", pkg = "com.facebook.orca")
            ),
            runCount = 5
        )
        val matchedTwo = MacroMatcher.findMatch("Messenger এ Rahim কে কেমন আছো পাঠাও", listOf(twoTypeMacro))
        assertNotNull(matchedTwo)
        assertEquals("rahim", matchedTwo!!.steps[0].text)
        assertEquals("rahim", matchedTwo.steps[1].targetLabel)
        assertTrue(matchedTwo.steps[1].strictLabelMatch)
        assertEquals("কেমন আছো", matchedTwo.steps[2].text)

        // strictLabelMatch must NEVER blind-click stale coordinates if target person isn't on screen
        val missingLive = listOf(ScreenElement("e1", "button", "Other Person", 500, 320, 400, 300, 600, 340))
        val unresolvedAct = matchedTwo.steps[1].toAgentAction(missingLive)
        assertEquals(-1, unresolvedAct.x)
        assertEquals(-1, unresolvedAct.y)

        // When Rahim IS live at a new position, strictLabelMatch resolves exact coordinates
        val presentLive = listOf(ScreenElement("e7", "button", "Rahim Ahmed", 480, 460, 380, 440, 580, 480))
        val resolvedAct = matchedTwo.steps[1].toAgentAction(presentLive)
        assertEquals(480, resolvedAct.x)
        assertEquals(460, resolvedAct.y)
        assertEquals("e7", resolvedAct.targetId)
    }

    @Test fun personalMemoryParserAndUserMemoryResolveAliasesAndBlockSecrets() {
        UserMemoryStore.clear()
        val f1 = PersonalMemoryParser.tryParseRememberCommand("মনে রাখো আম্মু মানে নাজমা বেগম")
        assertNotNull(f1)
        assertTrue(f1!!.isAlias)
        assertTrue(UserMemoryStore.remember(f1.key, f1.value))

        val f2 = PersonalMemoryParser.tryParseRememberCommand("মনে রাখো আমার পছন্দের মিউজিক অ্যাপ হলো Spotify")
        assertNotNull(f2)
        assertFalse(f2!!.isAlias)
        assertEquals("pref_music", f2.key)
        assertTrue(UserMemoryStore.remember(f2.key, f2.value))

        // Strict secret & digit guard rejects PIN/OTP/password/phone numbers
        assertNull(PersonalMemoryParser.tryParseRememberCommand("মনে রাখো বিকাশ পিন হলো 12345"))
        assertNull(PersonalMemoryParser.tryParseRememberCommand("remember my password is mySecret99"))
        assertNull(PersonalMemoryParser.tryParseRememberCommand("remember otp means 445566"))
        assertNull(PersonalMemoryParser.tryParseRememberCommand("মনে রাখো আম্মু মানে 01712345678"))
        assertFalse(UserMemoryStore.remember("alias:ব্যাংক", "01712345678"))

        // Alias resolution expands Bengali suffix goals seamlessly
        val (hint, expanded) = UserMemoryStore.expandAliases("আম্মুকে হোয়াটসঅ্যাপে হ্যালো পাঠাও")
        assertTrue("আম্মু=নাজমা বেগম" in hint)
        assertEquals("নাজমা বেগমকে হোয়াটসঅ্যাপে হ্যালো পাঠাও", expanded)
        assertTrue("Aliases: আম্মু=নাজমা বেগম" in UserMemoryStore.aliasPromptBlock("আম্মুকে কল করো"))
        assertTrue("pref_music=Spotify" in UserMemoryStore.promptBlock("com.example.app"))
        UserMemoryStore.clear()
    }

    @Test fun appExperienceMemoryLearnsTouchBrokenAutoHealScrollAndBlocksSensitivePkgs() {
        AppExperienceMemory.clear()
        val pkg = "com.facebook.katana"
        val sig = "sig_fb_feed"
        val t0 = System.currentTimeMillis() - 5_000L

        // 1. Touch gesture preference after nodeClick fallback succeeded
        assertTrue(AppExperienceMemory.recordTouchGestureRequired(pkg, "btn_react", "Like", nowMs = t0))
        assertTrue(AppExperienceMemory.shouldPreferTouchGesture(pkg, "btn_react", "Like", nowMs = t0 + 1000L))

        // 2. Repeated failing control becomes known broken at count >= 2 and auto-heals on success
        assertTrue(AppExperienceMemory.recordControlFailure(pkg, sig, "btn_broken", "Share", nowMs = t0))
        assertFalse(AppExperienceMemory.isKnownBroken(pkg, sig, "btn_broken", "Share", nowMs = t0 + 1000L))
        assertTrue(AppExperienceMemory.recordControlFailure(pkg, sig, "btn_broken", "Share", nowMs = t0 + 1500L))
        assertTrue(AppExperienceMemory.isKnownBroken(pkg, sig, "btn_broken", "Share", nowMs = t0 + 2000L))

        // 3. Working scroll tip saved & included in compact promptBlock
        assertTrue(AppExperienceMemory.recordScrollTip(pkg, sig, "scroll_right", nowMs = t0 + 2200L))
        val prompt = AppExperienceMemory.promptBlock(pkg, sig, nowMs = t0 + 2500L)
        assertTrue("Avoid=Share(2x)" in prompt)
        assertTrue("Scroll=scroll_right" in prompt)
        assertTrue(prompt.length <= 160)

        // Auto-heal clears failure when control succeeds later
        AppExperienceMemory.recordControlSuccess(pkg, sig, "btn_broken", "Share")
        assertFalse(AppExperienceMemory.isKnownBroken(pkg, sig, "btn_broken", "Share", nowMs = t0 + 3000L))

        // JSON persistence round-trip
        val json = AppExperienceMemory.encodeJson()
        AppExperienceMemory.clear()
        assertEquals(0, AppExperienceMemory.size())
        assertTrue(AppExperienceMemory.decodeAndMerge(json) >= 2)
        assertTrue(AppExperienceMemory.shouldPreferTouchGesture(pkg, "btn_react", "Like"))
        // 15-day-old entries cleanly expire past 14-day TTL
        assertFalse(
            AppExperienceMemory.shouldPreferTouchGesture(
                pkg, "btn_react", "Like", nowMs = t0 + 15L * 24 * 60 * 60 * 1000L
            )
        )

        // Sensitive banking packages are completely excluded
        assertFalse(AppExperienceMemory.recordTouchGestureRequired("com.bKash.customerapp", "btn_ok", "Confirm"))
        assertFalse(AppExperienceMemory.recordControlFailure("com.nagad.app", "sig_pay", "btn_send", "Send Money"))
        assertFalse(AppExperienceMemory.recordScrollTip("com.dutchbangla.bank", "sig_acc", "scroll_down"))
        AppExperienceMemory.clear()
    }

    @Test fun openRouterCreditParserAndRateLimitClassifierHandlePaidEmptyDailyAnd413() {
        val paidJson = """{"data":{"limit":10.0,"limit_remaining":4.25,"usage":5.75,"usage_daily":0.18,"is_free_tier":false}}"""
        val paidInfo = OpenRouterCreditParser.parse(paidJson, nowMs = 1000L)
        assertNotNull(paidInfo)
        assertTrue(paidInfo!!.hasPaidCredits)
        assertFalse(paidInfo.isPaidCreditExhausted)
        assertEquals("$4.25 left", paidInfo.formatCompact())
        assertEquals(0, FailoverPolicy.openRouterCreditRank(paidInfo))

        val emptyJson = """{"data":{"limit":5.0,"limit_remaining":0.0,"usage":5.0,"is_free_tier":false,"free_model_daily_requests":{"limit":50,"remaining":12}}}"""
        val emptyInfo = OpenRouterCreditParser.parse(emptyJson, nowMs = 1000L)
        assertNotNull(emptyInfo)
        assertFalse(emptyInfo!!.hasPaidCredits)
        assertTrue(emptyInfo.isPaidCreditExhausted)
        assertEquals("$0.00 left · Free 12/d", emptyInfo.formatCompact())

        val freeExhausted = OpenRouterKeyInfo(limitUsd = 5.0, limitRemainingUsd = 0.0, isFreeTier = false, freeDailyRemaining = 0)
        assertEquals(2, FailoverPolicy.openRouterCreditRank(freeExhausted))
        assertNull(OpenRouterCreditParser.parse("not json"))

        // RateLimitClassifier distinguishes 402, daily 429 vs burst 429, 413 payload, and 401/403
        assertEquals(RateLimitKind.CREDIT_EMPTY, RateLimitClassifier.classify(402, "Insufficient credits"))
        assertEquals(RateLimitKind.DAILY_QUOTA, RateLimitClassifier.classify(429, "Rate limit reached: Tokens per day (TPD)"))
        assertEquals(RateLimitKind.BURST_RATE_LIMIT, RateLimitClassifier.classify(429, "Too many requests per minute (RPM)"))
        assertEquals(RateLimitKind.PAYLOAD_TOO_LARGE, RateLimitClassifier.classify(413, "Request Entity Too Large"))
        assertEquals(RateLimitKind.AUTH_KEY, RateLimitClassifier.classify(401, "Invalid API Key"))
        assertTrue(FailoverPolicy.smartCooldownMs(RateLimitKind.DAILY_QUOTA, null) > FailoverPolicy.smartCooldownMs(RateLimitKind.BURST_RATE_LIMIT, null))
        assertEquals(15_000L, FailoverPolicy.smartCooldownMs(RateLimitKind.PAYLOAD_TOO_LARGE, null))
    }

    @Test fun preRequestBudgetAndQuotaAwareHedgingProtectTokensAndPaidCredits() {
        val gemBase = "https://generativelanguage.googleapis.com/v1beta/openai"
        assertTrue(
            PreRequestBudgetGuard.shouldDefer(
                model = "gemma-4-31b-it",
                baseUrl = gemBase,
                quota = null,
                estInputTokens = 8_200,
                hasImage = true
            )
        )
        assertFalse(
            PreRequestBudgetGuard.shouldDefer(
                model = "gemini-3.5-flash-lite",
                baseUrl = gemBase,
                quota = QuotaInfo(remainingRequests = 20, remainingTokens = 50_000, updatedAtMs = 1_000L),
                estInputTokens = 2_000,
                hasImage = false,
                nowMs = 5_000L
            )
        )
        assertTrue(
            PreRequestBudgetGuard.shouldDefer(
                model = "qwen/qwen3.8-27b",
                baseUrl = "https://api.groq.com/openai/v1",
                quota = QuotaInfo(remainingRequests = 20, remainingTokens = 900, updatedAtMs = 1_000L),
                estInputTokens = 1_200,
                hasImage = false,
                nowMs = 5_000L
            )
        )

        // Never 2x-hedge fast paid OpenRouter lanes or near-empty quota buckets
        assertFalse(FailoverPolicy.shouldHedge(primaryQuota = null, isPaidOrFunded = true, primaryLatencyMs = 650.0, isRetryOrStuck = false))
        assertTrue(FailoverPolicy.shouldHedge(primaryQuota = null, isPaidOrFunded = true, primaryLatencyMs = 1600.0, isRetryOrStuck = false))
        assertFalse(
            FailoverPolicy.shouldHedge(
                primaryQuota = QuotaInfo(remainingRequests = 2, remainingTokens = 20_000, updatedAtMs = 1_000L),
                isPaidOrFunded = false,
                primaryLatencyMs = 500.0,
                nowMs = 5_000L
            )
        )
        assertEquals(1250L, FailoverPolicy.effectiveHedgeDelayMs(450.0, isPaidOrFunded = true))
    }

    @Test fun subSecondAccuracyImprovementsReasoningGroundingContainerSnapAndFastGroqText() {
        val gemBase = "https://generativelanguage.googleapis.com/v1beta/openai"
        val groqBase = "https://api.groq.com/openai/v1"
        val orBase = "https://openrouter.ai/api/v1"

        // Thinking disabled on newer Flash/Helium/Qwen3, preserved on Pro/Llama-4
        assertEquals("none", SkydiveLatencyPolicy.fastReasoningEffort(gemBase, "gemini-helium"))
        assertEquals("none", SkydiveLatencyPolicy.fastReasoningEffort(gemBase, "gemini-3.8-flash"))
        assertEquals("none", SkydiveLatencyPolicy.fastReasoningEffort(groqBase, "qwen/qwen3.8-27b"))
        assertEquals("none", SkydiveLatencyPolicy.fastReasoningEffort(orBase, "google/gemini-2.5-flash"))
        assertNull(SkydiveLatencyPolicy.fastReasoningEffort(gemBase, "gemini-2.5-pro"))
        assertNull(SkydiveLatencyPolicy.fastReasoningEffort(groqBase, "meta-llama/llama-4-maverick-17b-128e-instruct"))

        // Skip redundant 2nd cloud grounding when Vision Worker already gave confident coordinates
        assertFalse(
            GroundingClient.shouldGroundFast(
                AgentAction("tap", 500, 420, confidence = 0.85),
                lastNoChange = false,
                workerWasVision = true,
                dedicatedGroundingConfigured = false
            )
        )
        assertTrue(
            GroundingClient.shouldGroundFast(
                AgentAction("tap", 500, 420, confidence = 0.85),
                lastNoChange = true,
                workerWasVision = true,
                dedicatedGroundingConfigured = false
            )
        )
        assertTrue(
            GroundingClient.shouldGroundFast(
                AgentAction("tap", 500, 420),
                lastNoChange = false,
                workerWasVision = false,
                dedicatedGroundingConfigured = false
            )
        )

        // Container-child refinement: oversized row wrapper -> inner compatible button
        val container = ScreenElement("e1", "button", "Subscribe", 500, 300, 20, 200, 980, 420, "row_card")
        val innerSubscribe = ScreenElement("e2", "button", "Subscribe", 860, 310, 740, 275, 960, 345, "btn_sub")
        val snap = ClickPrecisionGuard.snapToExactLiveElement(
            AgentAction("tap", 500, 300, targetId = "e1"),
            expectedElement = container,
            liveElems = listOf(container, innerSubscribe)
        )
        assertTrue(snap.snapped)
        assertEquals("e2", snap.action.targetId)
        assertEquals(860, snap.action.x)
        assertEquals(310, snap.action.y)

        // Compact text worker mode prioritizes Groq Qwen3 / Scout alongside Gemini 3.5 Flash-Lite
        val groqQwen = ModelLane("Groq Qwen3", groqBase, "qwen/qwen3.8-27b", "g1", vision = true, priority = 15)
        val gemLite = ModelLane("Gemini 3.5 Lite", gemBase, "gemini-3.5-flash-lite", "k1", vision = true, priority = 5)
        val orPaidFlash = ModelLane("OR Paid Flash", orBase, "google/gemini-2.5-flash-lite", "o1", vision = true, priority = 8)
        val fastTextLanes = TierLaneSelector.selectWorkerLanes(
            listOf(orPaidFlash, gemLite, groqQwen),
            requireVision = false,
            hasImage = false,
            estimatedChars = 1_200,
            preferFastGroqForText = true
        )
        assertEquals("qwen/qwen3.8-27b", fastTextLanes.first().model)
        assertTrue(TierLaneSelector.isPaidOpenRouter(orBase, "google/gemini-2.5-flash-lite"))
        assertFalse(TierLaneSelector.isPaidOpenRouter(orBase, "google/gemma-4-31b-it:free"))
    }

    @Test fun latencyPolicyKeepsFirstStepCompactWidensFastGroqAndSkipsRedundantVisionSpriteProbe() {
        // Normal step 1 with Token-Saver stays at 720p unless dense/tiny, stuck, no-change, or Planner
        assertFalse(
            SkydiveLatencyPolicy.shouldUseMaxDetailShot(
                tokenSaverEnabled = true,
                isStuck = false,
                lastNoChange = false,
                usedPlanner = false,
                denseOrTinyScreen = false
            )
        )
        assertTrue(
            SkydiveLatencyPolicy.shouldUseMaxDetailShot(
                tokenSaverEnabled = true,
                isStuck = false,
                lastNoChange = false,
                usedPlanner = false,
                denseOrTinyScreen = true
            )
        )
        assertTrue(
            SkydiveLatencyPolicy.shouldUseMaxDetailShot(
                tokenSaverEnabled = true,
                isStuck = false,
                lastNoChange = true,
                usedPlanner = false,
                denseOrTinyScreen = false
            )
        )
        assertTrue(
            SkydiveLatencyPolicy.shouldUseMaxDetailShot(
                tokenSaverEnabled = false,
                isStuck = false,
                lastNoChange = false,
                usedPlanner = false,
                denseOrTinyScreen = false
            )
        )

        // Groq LPU stays eligible on normal compressed trees + skill blocks (up to 9,000 chars)
        assertTrue(
            SkydiveLatencyPolicy.shouldPreferFastGroqForText(
                hasImage = false,
                estimatedChars = 6_200,
                lastNoChange = false,
                isStuck = false
            )
        )
        assertFalse(
            SkydiveLatencyPolicy.shouldPreferFastGroqForText(
                hasImage = false,
                estimatedChars = 10_500,
                lastNoChange = false,
                isStuck = false
            )
        )
        assertFalse(
            SkydiveLatencyPolicy.shouldPreferFastGroqForText(
                hasImage = true,
                estimatedChars = 2_000,
                lastNoChange = false,
                isStuck = false
            )
        )

        // Vision steps skip extra blocking Sprite Strip Vision LLM call unless stuck or no-change
        assertFalse(SkydiveLatencyPolicy.shouldRunBlockingSpriteProbeOnVisionStep(isStuck = false, lastNoChange = false))
        assertTrue(SkydiveLatencyPolicy.shouldRunBlockingSpriteProbeOnVisionStep(isStuck = true, lastNoChange = false))
        assertTrue(SkydiveLatencyPolicy.shouldRunBlockingSpriteProbeOnVisionStep(isStuck = false, lastNoChange = true))
    }

    @Test fun freeApiFastVisionRoutingAndLatencyBucketDemoteSlowLanes() {
        val gemBase = "https://generativelanguage.googleapis.com/v1beta/openai"
        val groqBase = "https://api.groq.com/openai/v1"
        val helium = ModelLane("Helium", gemBase, "gemini-helium", "k1", vision = true, priority = 5)
        val gen4 = ModelLane("Gemini 4", gemBase, "gemini-4-hydrogen", "k2", vision = true, priority = 5)
        val flash36 = ModelLane("Gemini 3.6", gemBase, "gemini-3.6-flash", "k3", vision = true, priority = 5)
        val lite35 = ModelLane("Gemini 3.5 Lite", gemBase, "gemini-3.5-flash-lite", "k4", vision = true, priority = 5)
        val groqQwen = ModelLane("Groq Qwen3", groqBase, "qwen/qwen3.8-27b", "g1", vision = true, priority = 15)

        val fastVision = TierLaneSelector.selectWorkerLanes(
            listOf(helium, groqQwen, gen4, flash36, lite35),
            requireVision = true,
            strictVision = true,
            hasImage = true,
            preferFastSpeed = true
        ).map { it.model }

        assertEquals(
            listOf(
                "gemini-3.5-flash-lite",
                "gemini-3.6-flash",
                "gemini-4-hydrogen",
                "gemini-helium",
                "qwen/qwen3.8-27b"
            ),
            fastVision
        )

        // Default (preferFastSpeed = false) still preserves Planner-strength order for stuck/retry recovery
        val recoveryVision = TierLaneSelector.selectWorkerLanes(
            listOf(lite35, flash36, gen4, helium),
            requireVision = true,
            strictVision = true,
            hasImage = true,
            preferFastSpeed = false
        ).map { it.model }
        assertEquals("gemini-helium", recoveryVision.first())

        // Real-time congestion guard demotes lanes measured >= 2500ms
        assertEquals(0, FailoverPolicy.latencyBucket(null))
        assertEquals(0, FailoverPolicy.latencyBucket(850.0))
        assertEquals(0, FailoverPolicy.latencyBucket(2499.0))
        assertEquals(1, FailoverPolicy.latencyBucket(2500.0))
        assertEquals(1, FailoverPolicy.latencyBucket(4800.0))
    }

    @Test fun liveTapSnapHelperLocksDriftyFreeLiveTapsAndRespectsSafetyGuards() {
        val sendBtn = ScreenElement(
            id = "e1",
            kind = "button",
            label = "Send message",
            cx = 900,
            cy = 820,
            left = 850,
            top = 790,
            right = 950,
            bottom = 850
        )
        val iconBtn = ScreenElement(
            id = "e2",
            kind = "button",
            label = "",
            cx = 120,
            cy = 120,
            left = 90,
            top = 90,
            right = 150,
            bottom = 150
        )
        val disabledBtn = ScreenElement(
            id = "e3",
            kind = "button",
            label = "Submit",
            cx = 500,
            cy = 500,
            left = 440,
            top = 470,
            right = 560,
            bottom = 530,
            state = "disabled"
        )
        val giantContainer = ScreenElement(
            id = "e4",
            kind = "button",
            label = "",
            cx = 500,
            cy = 500,
            left = 50,
            top = 180,
            right = 950,
            bottom = 780
        )

        // 1. Drifty label match (~95 norm units off) snaps dead-center onto live button
        val labelSnap = LiveTapSnapHelper.snap(
            rawX = 805,
            rawY = 820,
            rawLabel = "Send message",
            liveElements = listOf(sendBtn, iconBtn)
        )
        assertTrue(labelSnap.snapped)
        assertEquals("e1", labelSnap.targetId)
        assertEquals(900, labelSnap.x)
        assertEquals(820, labelSnap.y)
        assertEquals("Send message", labelSnap.matchedLabel)

        // 2. Blank-label near-miss (~38 norm units outside small icon button) snaps magnetically
        val nearMiss = LiveTapSnapHelper.snap(
            rawX = 188,
            rawY = 120,
            rawLabel = "",
            liveElements = listOf(iconBtn)
        )
        assertTrue(nearMiss.snapped)
        assertEquals("e2", nearMiss.targetId)
        assertEquals(120, nearMiss.x)
        assertEquals(120, nearMiss.y)

        // 3. Disabled button and giant full-screen container are never magnetically snapped onto
        val noDisabledSnap = LiveTapSnapHelper.snap(
            rawX = 500,
            rawY = 445,
            rawLabel = "Submit",
            liveElements = listOf(disabledBtn)
        )
        assertFalse(noDisabledSnap.snapped)
        assertEquals(500, noDisabledSnap.x)
        assertEquals(445, noDisabledSnap.y)

        val noContainerSnap = LiveTapSnapHelper.snap(
            rawX = 500,
            rawY = 160,
            rawLabel = "",
            liveElements = listOf(giantContainer)
        )
        assertFalse(noContainerSnap.snapped)
        assertEquals(500, noContainerSnap.x)
        assertEquals(160, noContainerSnap.y)

        // 4. Blank-label tap already inside an enabled interactive button preserves exact coordinate
        val inside = LiveTapSnapHelper.snap(
            rawX = 110,
            rawY = 115,
            rawLabel = "",
            liveElements = listOf(iconBtn)
        )
        assertFalse(inside.snapped)
        assertEquals(110, inside.x)
        assertEquals(115, inside.y)
    }

    @Test fun skydivePointerMotionPhysicsCurvesStaySmoothAndBounded() {
        // Minimum-jerk S-curve: exact endpoints, gentle start/end, exact midpoint
        assertEquals(0f, PointerMotion.easeMinimumJerk(0f), 0.0001f)
        assertEquals(1f, PointerMotion.easeMinimumJerk(1f), 0.0001f)
        assertEquals(0.5f, PointerMotion.easeMinimumJerk(0.5f), 0.001f)
        assertTrue(PointerMotion.easeMinimumJerk(0.1f) < 0.02f) // soft launch (no robotic jerk)
        assertTrue(PointerMotion.easeMinimumJerk(0.9f) > 0.98f) // silky damped arrival

        // Asymmetric cubic Bézier starts/ends exact and curves more near launch than approach
        val (c1, c2) = PointerMotion.cubicControlPoints(100f, 300f, 900f, 300f, 3f)
        assertTrue(kotlin.math.abs(c1.second - 300f) > kotlin.math.abs(c2.second - 300f))
        val p0 = PointerMotion.cubicBezier(100f, 300f, c1.first, c1.second, c2.first, c2.second, 900f, 300f, 0f)
        val p1 = PointerMotion.cubicBezier(100f, 300f, c1.first, c1.second, c2.first, c2.second, 900f, 300f, 1f)
        assertEquals(100f, p0.first, 0.01f)
        assertEquals(300f, p0.second, 0.01f)
        assertEquals(900f, p1.first, 0.01f)
        assertEquals(300f, p1.second, 0.01f)

        // Tactile click scale presses down cleanly, rebounds subtly, and settles exact at 1.0
        assertEquals(1f, PointerMotion.clickScale(0f), 0.001f)
        assertTrue(PointerMotion.clickScale(0.24f) in 0.84f..0.87f)
        assertTrue(PointerMotion.clickScale(0.65f) in 1.02f..1.05f)
        assertEquals(1f, PointerMotion.clickScale(1f), 0.001f)

        // Dynamic banking tilt stays bounded during fast sweeps and settles dead-upright on arrival
        val rightTilt = PointerMotion.pointerTiltDeg(dxPx = 80f, dyPx = 5f, progress = 0.25f, density = 3f)
        val leftTilt = PointerMotion.pointerTiltDeg(dxPx = -80f, dyPx = 5f, progress = 0.25f, density = 3f)
        val settledTilt = PointerMotion.pointerTiltDeg(dxPx = 80f, dyPx = 5f, progress = 1f, density = 3f)
        assertTrue(rightTilt in 0.5f..6f)
        assertTrue(leftTilt in -6f..-0.5f)
        assertEquals(0f, settledTilt, 0.001f)
        assertTrue(PointerMotion.ambientTiltDeg(420L) in -3f..3f)
    }

    @Test fun launcherNavigationPlannerExtractsMatchesAndPlansSwipes() {
        val rawNodes = listOf(
            ScreenElement("e1", "button", "YouTube", 200, 320, 110, 240, 290, 400),
            ScreenElement("e2", "button", "Facebook", 500, 320, 410, 240, 590, 400),
            ScreenElement("e3", "button", "Search", 500, 140, 100, 100, 900, 180), // search bar chrome -> skip
            ScreenElement("e4", "button", "BigWidget", 500, 500, 60, 260, 940, 620), // oversized widget -> skip
            ScreenElement("e5", "button", "Status", 500, 25, 420, 10, 580, 40), // status bar -> skip
            ScreenElement("e6", "button", "Clock", 800, 320, 710, 240, 890, 400, state = "disabled") // disabled -> skip
        )
        val homeIcons = LauncherNavigationPlanner.extractIcons(rawNodes, LauncherZone.HOME, page = 1, nowMs = 1000L)
        assertEquals(listOf("youtube", "facebook"), homeIcons.map { it.normalizedLabel })
        assertTrue(LauncherNavigationPlanner.pageSignature(homeIcons).contains("youtube"))

        // Drawer copy + Home copy -> HOME preferred (fewer swipes)
        val drawerFb = IndexedAppIcon("Facebook", "facebook", LauncherZone.DRAWER, page = 2, cx = 300, cy = 400)
        val drawerWa = IndexedAppIcon("WhatsApp", "whatsapp", LauncherZone.DRAWER, page = 1, cx = 700, cy = 600)
        val allIcons = homeIcons + listOf(drawerFb, drawerWa)

        val fbMatch = LauncherNavigationPlanner.findMatch("ফেসবুক খোলো", allIcons, AppLauncher.aliases)
        assertEquals(LauncherZone.HOME, fbMatch?.zone)
        assertEquals(1, fbMatch?.page)

        val waMatch = LauncherNavigationPlanner.findMatch("open whatsapp", allIcons, AppLauncher.aliases)
        assertEquals(LauncherZone.DRAWER, waMatch?.zone)
        assertEquals(1, waMatch?.page)

        // Deterministic HOME scroll steps: GoHome + 1 horizontal swipe + Tap
        val homeSteps = LauncherNavigationPlanner.planSteps(fbMatch!!)
        assertEquals(3, homeSteps.size)
        assertTrue(homeSteps[0] is LauncherStep.GoHome)
        assertTrue(homeSteps[1] is LauncherStep.Swipe)
        assertTrue(homeSteps[2] is LauncherStep.Tap)

        // Deterministic DRAWER scroll steps (VERTICAL default)
        val drawerSteps = LauncherNavigationPlanner.planSteps(waMatch!!)
        assertEquals(4, drawerSteps.size)
        assertTrue(drawerSteps[0] is LauncherStep.GoHome)
        assertTrue(drawerSteps[1] is LauncherStep.OpenDrawer)
        val vSwipe = drawerSteps[2] as LauncherStep.Swipe
        assertEquals(500, vSwipe.x1)
        assertTrue(vSwipe.y1 > vSwipe.y2)
        assertTrue(drawerSteps[3] is LauncherStep.Tap)

        // Horizontal App Drawer auto-detection (Samsung/Oppo/Realme/Vivo) + left-right swipe plan
        assertEquals(
            DrawerAxis.HORIZONTAL,
            LauncherNavigationPlanner.detectDrawerAxis("a|b", "c|d", "home")
        )
        assertNull(LauncherNavigationPlanner.detectDrawerAxis("a|b", "a|b", "home"))
        assertNull(LauncherNavigationPlanner.detectDrawerAxis("a|b", "home", "home"))

        val horizWa = waMatch.copy(drawerAxis = DrawerAxis.HORIZONTAL, page = 2)
        val hSteps = LauncherNavigationPlanner.planSteps(horizWa)
        assertEquals(5, hSteps.size)
        val hSwipe = hSteps[2] as LauncherStep.Swipe
        assertEquals(520, hSwipe.y1)
        assertTrue(hSwipe.x1 > hSwipe.x2) // swipes right-to-left to advance horizontal drawer pages
    }
}




