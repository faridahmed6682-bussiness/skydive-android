package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeAndBatchSpeedTest {

    @Test
    fun iconHintHelper_infersCompactPositionalHintsWithoutFakingLabels() {
        assertEquals(
            "icon? top-right",
            IconHintHelper.inferHint(920, 80, 870, 45, 970, 115, "android.widget.ImageButton", "ic_search")
        )
        assertEquals(
            "icon? top-left",
            IconHintHelper.inferHint(80, 80, 30, 45, 130, 115, "android.widget.ImageButton", "nav_back")
        )
        assertEquals(
            "icon? near-input",
            IconHintHelper.inferHint(910, 860, 860, 825, 960, 895, "android.widget.ImageButton", "send_btn", nearInput = true)
        )
        assertEquals(
            "icon? row-end",
            IconHintHelper.inferHint(920, 420, 875, 390, 965, 450, "android.widget.ImageView", "")
        )
        // Large unlabeled non-icon containers should not get noisy hints
        assertEquals(
            "",
            IconHintHelper.inferHint(500, 500, 50, 200, 950, 800, "android.widget.FrameLayout", "")
        )
    }

    @Test
    fun elementCompressor_preservesAndSummarizesTenRepeatedAddFriendButtons() {
        val elems = ArrayList<ScreenElement>()
        // 30 unrelated background/text/button nodes
        for (i in 1..30) {
            elems.add(
                ScreenElement(
                    id = "t$i",
                    kind = "text",
                    label = "Info line $i",
                    cx = 200,
                    cy = 100 + i * 20,
                    left = 50,
                    top = 90 + i * 20,
                    right = 400,
                    bottom = 110 + i * 20
                )
            )
        }
        // 10 visible Add friend buttons
        for (i in 1..10) {
            val y = 150 + i * 70
            elems.add(
                ScreenElement(
                    id = "e$i",
                    kind = "button",
                    label = "Add friend",
                    cx = 760,
                    cy = y,
                    left = 640,
                    top = y - 22,
                    right = 880,
                    bottom = y + 22,
                    context = "Person $i"
                )
            )
        }
        val compressed = ElementCompressor.compress(elems, goal = "সবাইকে অ্যাড ফ্রেন্ড দাও")
        assertTrue("Expected Repeat summary header in:\n${compressed.text}", compressed.text.contains("# Repeat: \"Add friend\" x10"))
        for (i in 1..10) {
            assertTrue("Expected button e$i preserved", compressed.text.contains("e$i b "))
        }
    }

    @Test
    fun pageBatchSweeper_recognizesNaturalBatchPhrases() {
        assertTrue(PageBatchSweeper.isCurrentPageOnlyGoal("সবাইকে অ্যাড ফ্রেন্ড দাও"))
        assertTrue(PageBatchSweeper.isCurrentPageOnlyGoal("add all visible friends"))
        assertTrue(PageBatchSweeper.isCurrentPageOnlyGoal("একবারে সব লাইক দাও"))
        assertFalse(PageBatchSweeper.isCurrentPageOnlyGoal("শুধু রহিমকে অ্যাড ফ্রেন্ড দাও"))
    }

    @Test
    fun liveProtocol_rotatesMultiKeyPoolForLiveWithoutDroppingKeys() {
        assertEquals(emptyList<String>(), LiveProtocol.orderPoolForLive(emptyList()))
        assertEquals(listOf("K1"), LiveProtocol.orderPoolForLive(listOf("K1")))
        assertEquals(
            listOf("K3", "K2", "K1"),
            LiveProtocol.orderPoolForLive(listOf("K1", "K2", "K3", "K1"))
        )
    }

    @Test
    fun buildSnapshot_producesStableCompactSignatureFromExistingElements() {
        val elems = listOf(
            ScreenElement("e1", "button", "Add friend", 760, 220, 640, 198, 880, 242),
            ScreenElement("e2", "input", "Search", 420, 90, 100, 65, 740, 115, state = "focused")
        )
        val snap = PilotAccessibilityService.buildSnapshot("com.facebook.katana", elems, "search:hi")
        assertTrue(snap.startsWith("com.facebook.katana|search:hi\n"))
        assertTrue(snap.contains("button@50,14:Add friend:"))
        assertTrue(snap.contains("input@28,6:Search:focused"))
    }

    @Test
    fun iconHash_computesDeterministicDHashAndHammingDistance() {
        val rowAscending = IntArray(72) { idx -> (idx % 9) * 10 }
        val rowDescending = IntArray(72) { idx -> 90 - (idx % 9) * 10 }
        val h1 = IconHash.dHashFromGray9x8(rowAscending)
        val h2 = IconHash.dHashFromGray9x8(rowDescending)
        assertEquals(16, h1.length)
        assertEquals(16, h2.length)
        assertEquals(0, IconHash.hammingDistance(h1, h1))
        assertEquals(64, IconHash.hammingDistance(h1, h2))
        // Flip 2 bits -> distance should be 2
        val flipped = (h1.toULong(16) xor 0b101UL).toString(16).padStart(16, '0')
        assertEquals(2, IconHash.hammingDistance(h1, flipped))
    }

    @Test
    fun iconLabelSanitizer_rejectsNoiseAndSensitiveWords() {
        assertEquals("search", IconLabelSanitizer.clean(" Search! "))
        assertEquals("more menu", IconLabelSanitizer.clean("More  Menu"))
        assertEquals("", IconLabelSanitizer.clean("unknown"))
        assertEquals("", IconLabelSanitizer.clean("icon"))
        assertEquals("", IconLabelSanitizer.clean("delete"))
        assertEquals("", IconLabelSanitizer.clean("pay now"))
        assertEquals("", IconLabelSanitizer.clean("this label has way too many words"))
    }

    @Test
    fun iconSpriteParser_extractsOnlyAllowedAndCleanLabels() {
        val reply = """```json
            {"e4":"search","e7":"more menu","e99":"hack","e12":"unknown"}
        ```"""
        val parsed = IconSpriteParser.parseLabels(reply, setOf("e4", "e7", "e12"))
        assertEquals(mapOf("e4" to "search", "e7" to "more menu"), parsed)
    }

    @Test
    fun iconLabelCache_supportsExactFuzzyPkgScopedAndResIdFallback() {
        IconLabelCache.clearForTest()
        val baseHash = "000000000000000f"
        val nearHash = "000000000000000e" // 1 bit away
        val farHash = "ffffffffffffffff"
        assertTrue(IconLabelCache.put("com.example.app", "ic_search", baseHash, "search"))
        assertEquals("search", IconLabelCache.lookup("com.example.app", "ic_search", baseHash))
        assertEquals("search", IconLabelCache.lookup("com.example.app", "", nearHash))
        assertEquals("search", IconLabelCache.lookupByResIdOnly("com.example.app", "ic_search"))
        // Different package must never collide
        assertEquals(null, IconLabelCache.lookup("com.other.app", "ic_search", baseHash))
        assertEquals(null, IconLabelCache.lookup("com.other.app", "", nearHash))
        // Different resId and far hash misses cleanly
        assertEquals(null, IconLabelCache.lookup("com.example.app", "ic_other", farHash))
        IconLabelCache.clearForTest()
    }

    @Test
    fun iconCandidateSelector_andApplyHints_preserveExistingOsLabels() {
        val elems = listOf(
            ScreenElement("e1", "button", "", 920, 80, 880, 50, 960, 110, resId = "ic_search", context = "icon? top-right"),
            ScreenElement("e2", "button", "Share", 800, 80, 740, 50, 860, 110, resId = "btn_share"),
            ScreenElement("e3", "button", "", 500, 500, 50, 200, 950, 800) // too big
        )
        val picked = IconCandidateSelector.selectUnlabeledIcons(elems)
        assertEquals(listOf("e1"), picked.map { it.id })
        val applied = IconSpriteBuilder.applyHints(elems, mapOf("e1" to "search", "e2" to "wrong"))
        assertEquals("icon:search", applied[0].context)
        assertEquals("", applied[0].label) // OS label stays honestly blank
        assertEquals("Share", applied[1].label) // existing label untouched
        assertTrue(IconCandidateSelector.goalMentionsIconTarget("সার্চ আইকনে চাপো"))
        assertFalse(IconCandidateSelector.goalMentionsIconTarget("স্ক্রল ডাউন"))
    }

    @Test
    fun iconSpriteProbe_isSkippedWhenStrongLabeledTargetAlreadyExists() {
        val searchBtn = ScreenElement("e1", "button", "Search", 880, 90, 810, 60, 950, 120)
        val unknownIcons = listOf(
            ScreenElement("e2", "button", "", 920, 200, 880, 175, 960, 225),
            ScreenElement("e3", "button", "", 920, 300, 880, 275, 960, 325),
            ScreenElement("e4", "button", "", 920, 400, 880, 375, 960, 425)
        )
        // Even though goal mentions "Search" and 3 unlabeled icons exist, the labeled Search button wins -> DO NOT stall!
        assertTrue(IconCandidateSelector.hasStrongLabeledMatch("Search চাপো", listOf(searchBtn) + unknownIcons))
        assertFalse(
            IconCandidateSelector.shouldRunSpriteProbe(
                goal = "Search চাপো",
                elements = listOf(searchBtn) + unknownIcons,
                remainingIcons = unknownIcons,
                alreadyTriedThisScreen = false
            )
        )
        // When NO matching labeled button exists, Sprite Strip probe SHOULD run.
        assertTrue(
            IconCandidateSelector.shouldRunSpriteProbe(
                goal = "সার্চ আইকনে চাপো",
                elements = unknownIcons,
                remainingIcons = unknownIcons,
                alreadyTriedThisScreen = false
            )
        )
        // Never repeat on the same screen signature.
        assertFalse(
            IconCandidateSelector.shouldRunSpriteProbe(
                goal = "সার্চ আইকনে চাপো",
                elements = unknownIcons,
                remainingIcons = unknownIcons,
                alreadyTriedThisScreen = true
            )
        )
    }

    @Test
    fun pageBatchSweeper_sweepsAllSixSameNameFacebookRowsAndSkipsCancel() {
        val screen = listOf(
            ScreenElement("e1", "button", "Add friend", 620, 210, 500, 188, 740, 232, context = "Tanvir Islam"),
            ScreenElement("e2", "text", "Tanvir Islam Rudro", 400, 300, 220, 280, 620, 320),
            ScreenElement("e3", "button", "Tanvir Islam · Cancel", 580, 390, 480, 368, 680, 412, context = "Tanvir Islam"),
            ScreenElement("e4", "button", "Tanvir Islam · Add friend", 620, 480, 500, 458, 740, 502, context = "Tanvir Islam"),
            ScreenElement("e5", "button", "Cancel Khan · Add friend", 620, 570, 500, 548, 740, 592, context = "Cancel Khan"),
            ScreenElement("e6", "button", "Add friend", 620, 660, 500, 638, 740, 682, context = "Tanvir Islam"),
            ScreenElement("e7", "button", "Add friend", 620, 750, 500, 728, 740, 772, context = "Tanvir Islam"),
            ScreenElement("e8", "button", "Message Page · Add friend", 620, 880, 500, 858, 740, 902, context = "Tanvir Islam")
        )
        val seed = PageBatchSweeper.SweepSeed(
            role = PageBatchSweeper.SweepRole.ADD_FRIEND,
            pkg = "com.facebook.katana",
            targetLabel = "Add friend"
        )
        val clicked = LinkedHashSet<String>()
        val pickedIds = ArrayList<String>()
        while (true) {
            val next = PageBatchSweeper.pickNextTarget(screen, seed, clicked) ?: break
            pickedIds.add(next.id)
            clicked.add(PageBatchSweeper.rowKey(next))
        }
        assertEquals(listOf("e1", "e4", "e5", "e6", "e7", "e8"), pickedIds)
    }

    @Test
    fun pageBatchSweeper_distinguishesTwoColumnGridRowsAtSameY() {
        val left = ScreenElement("e1", "button", "Follow", 260, 400, 160, 380, 360, 420, context = "Alex")
        val right = ScreenElement("e2", "button", "Follow", 740, 400, 640, 380, 840, 420, context = "Alex")
        assertTrue(PageBatchSweeper.rowKey(left) != PageBatchSweeper.rowKey(right))
    }

    @Test
    fun deeplinkTemplates_resolveEnglishAndBanglaQueriesAndRejectUnsafeOrEmpty() {
        val mapsUri = SkillPackStore.resolveDeeplinkUri("geo:0,0?q={q}", "maps এ dhanmondi সার্চ করো")
        assertEquals("geo:0,0?q=dhanmondi", mapsUri)
        assertTrue(SkillPackStore.isQueryFulfilledDeeplink(mapsUri!!))

        val spotifyUri = SkillPackStore.resolveDeeplinkUri("spotify:search:{q}", "spotify search warfaze")
        assertEquals("spotify:search:warfaze", spotifyUri)
        assertTrue(SkillPackStore.isQueryFulfilledDeeplink(spotifyUri!!))

        val darazUri = SkillPackStore.resolveDeeplinkUri(
            "https://www.daraz.com.bd/catalog/?q={q}",
            "daraz search wireless earbuds"
        )
        assertEquals("https://www.daraz.com.bd/catalog/?q=wireless+earbuds", darazUri)
        assertTrue(SkillPackStore.isQueryFulfilledDeeplink(darazUri!!))

        val ytUri = SkillPackStore.resolveDeeplinkUri(
            "https://www.youtube.com/results",
            "youtube এ নতুন নাটক সার্চ করো"
        )
        assertTrue(ytUri!!.startsWith("https://www.youtube.com/results?search_query="))
        assertTrue(SkillPackStore.isQueryFulfilledDeeplink(ytUri))

        // {q} template must NOT fire without a query or with sensitive terms
        assertNull(SkillPackStore.resolveDeeplinkUri("geo:0,0?q={q}", "open maps"))
        assertNull(SkillPackStore.resolveDeeplinkUri("https://www.google.com/search?q={q}", "chrome search otp password"))
        assertFalse(SkillPackStore.isQueryFulfilledDeeplink("fb://friends"))
    }

    @Test
    fun skillPacks_haveZeroDuplicateTier0TapsAndExpandedVerifiedDeeplinks() {
        val manifestFile = listOf(
            java.io.File("../skills/divepilot-skills.json"),
            java.io.File("skills/divepilot-skills.json")
        ).first { it.isFile }
        val skillsDir = manifestFile.parentFile!!
        val packs = skillsDir.listFiles { f ->
            f.isFile && f.extension == "json" && f.name != "divepilot-skills.json"
        }?.sortedBy { it.name }.orEmpty()
        assertEquals(18, packs.size)

        val seenTier0Tap = HashSet<Triple<String, String, String>>()
        var deeplinkCount = 0
        var coreHasInlineRule = false

        for (file in packs) {
            val rules = SkillPackCodec.decode(file.readText(), defaultSource = "remote", maxRules = 35_000)
            for (r in rules) {
                if (r.deeplink.isNotBlank()) {
                    assertTrue("Unsafe deeplink in ${file.name}: ${r.deeplink}", SkillPackCodec.isSafeDeeplink(r.deeplink))
                    deeplinkCount++
                }
                if (r.tier == 0 && r.actionType == "tap") {
                    val key = Triple(r.pkgPrefix.lowercase(), r.selectorLabel.trim().lowercase(), r.selectorKind.lowercase())
                    assertTrue("Duplicate Tier-0 tap rule found: $key in ${file.name}", seenTier0Tap.add(key))
                }
                if (file.name == "core_universal.json" && "Name · Add friend" in r.rule) {
                    coreHasInlineRule = true
                }
            }
        }
        assertTrue("Expected >= 30 verified deeplink shortcuts, got $deeplinkCount", deeplinkCount >= 30)
        assertTrue("core_universal.json should include inline action row guidance", coreHasInlineRule)
        assertTrue(SkillPackStore.isAppNameOnlyTag("facebook", "com.facebook.katana"))
        assertTrue(SkillPackStore.isAppNameOnlyTag("youtube", "com.google.android.youtube"))
        assertFalse(SkillPackStore.isAppNameOnlyTag("search", "com.google.android.youtube"))
        assertFalse(SkillPackStore.isAppNameOnlyTag("people", "com.facebook.katana"))
    }

    @Test
    fun pageBatchSweeper_toleratesBioChildTextInsideWideInlineRowButBlocksCancelAndDanger() {
        val wideInlineRow = ScreenElement(
            id = "e3",
            kind = "button",
            label = "Sumaiya Akther Nusrath · Add friend",
            cx = 520, cy = 360,
            left = 180, top = 310, right = 960, bottom = 415
        )
        // Child bio text hit at row center must NOT abort PageBatchSweeper
        assertFalse(
            PageBatchSweeper.isWrongSweepTargetCollision(
                wideInlineRow,
                "Islamia University College,Ctg · Lives in Anowara, Chittagong, Bangladesh",
                PageBatchSweeper.SweepRole.ADD_FRIEND
            )
        )
        // Opposite state or dangerous control MUST still abort immediately
        assertTrue(
            PageBatchSweeper.isWrongSweepTargetCollision(
                wideInlineRow,
                "Cancel request",
                PageBatchSweeper.SweepRole.ADD_FRIEND
            )
        )
        assertTrue(
            PageBatchSweeper.isWrongSweepTargetCollision(
                wideInlineRow,
                "Block user",
                PageBatchSweeper.SweepRole.ADD_FRIEND
            )
        )
        // Narrow button with completely unrelated text must still abort
        val narrowBtn = wideInlineRow.copy(label = "Add friend", left = 700, right = 920, cx = 810)
        assertTrue(
            PageBatchSweeper.isWrongSweepTargetCollision(
                narrowBtn,
                "Message",
                PageBatchSweeper.SweepRole.ADD_FRIEND
            )
        )
    }

    @Test
    fun pageBatchSweeper_prefersNarrowButtonOverWideContainerAndDetectsEndOfResults() {
        val wideRow = ScreenElement(
            id = "e1",
            kind = "button",
            label = "Nusrath Fariha (Sumaiya) · Add friend",
            cx = 500, cy = 490,
            left = 160, top = 450, right = 960, bottom = 530
        )
        val narrowBtn = ScreenElement(
            id = "e2",
            kind = "button",
            label = "Add friend",
            cx = 790, cy = 500,
            left = 680, top = 470, right = 900, bottom = 530
        )
        val endBanner = ScreenElement(
            id = "e9",
            kind = "text",
            label = "End of results",
            cx = 500, cy = 920,
            left = 300, top = 900, right = 700, bottom = 940
        )
        val seed = PageBatchSweeper.SweepSeed(
            role = PageBatchSweeper.SweepRole.ADD_FRIEND,
            pkg = "com.facebook.katana",
            targetLabel = "Add friend"
        )
        val picked = PageBatchSweeper.pickNextTarget(listOf(wideRow, narrowBtn, endBanner), seed, emptySet())
        assertEquals("e2", picked?.id)
        assertTrue(PageBatchSweeper.hasEndOfResults(listOf(wideRow, narrowBtn, endBanner)))
        assertFalse(PageBatchSweeper.hasEndOfResults(listOf(wideRow, narrowBtn)))

        // buildSeedIfEligible unlocks even when tapped container label only has the name while nodeTextAt has "Add friend"
        val nameOnlyContainer = ScreenElement(
            id = "e5",
            kind = "button",
            label = "Sumaiya Nusrath",
            cx = 500, cy = 280,
            left = 160, top = 230, right = 960, bottom = 330
        )
        val goal = "১০ জন মেয়েকে ফ্রেন্ড রিকোয়েস্ট পাঠাও"
        val unlocked = PageBatchSweeper.buildSeedIfEligible(
            goal = goal,
            pkg = "com.facebook.katana",
            counter = TaskProgressCounter.fromGoal(goal),
            tappedAction = AgentAction("tap", x = 760, y = 260, targetId = "e5"),
            tappedElement = nameOnlyContainer,
            tappedLabel = "Add friend",
            approveEveryTap = false,
            hasSensitiveOrPassword = false
        )
        assertEquals(PageBatchSweeper.SweepRole.ADD_FRIEND, unlocked?.role)
    }

    @Test
    fun liveProtocol_setupJsonIncludesSkydiveConfigOnlyInNonMinimalMode() {
        val full = LiveProtocol.setupJson("gemini-4-live", resumptionHandle = "", minimal = false)
        assertTrue(full.contains(""""mediaResolution":"MEDIA_RESOLUTION_LOW""""))
        assertTrue(full.contains(""""triggerTokens":"24000""""))
        assertTrue(full.contains(""""targetTokens":"8000""""))
        assertTrue(full.contains(""""name":"tap_screen""""))
        assertTrue(full.contains(""""name":"swipe_screen""""))
        assertTrue(full.contains(""""name":"press_nav""""))
        assertTrue(full.contains(""""name":"annotate_screen""""))

        val minimal = LiveProtocol.setupJson("gemini-4-live", resumptionHandle = "", minimal = true)
        assertFalse(minimal.contains("MEDIA_RESOLUTION_LOW"))
        assertFalse(minimal.contains("contextWindowCompression"))
        assertFalse(minimal.contains("tap_screen"))
        assertFalse(minimal.contains("annotate_screen"))
    }

    @Test
    fun liveVisionGovernor_shouldSendAdaptiveSkipsStaticFramesAndHonorsRates() {
        val gov = LiveVisionGovernor(
            minIntervalMs = 2500L,
            activeChangeIntervalMs = 900L,
            idleChangeIntervalMs = 1800L,
            minHashDelta = 4
        )
        val h0 = "0000000000000000"
        val hDiff3 = "0000000000000007" // hamming distance 3
        val hDiff4 = "000000000000000f" // hamming distance 4

        // Disabled or inactive never sends
        assertFalse(gov.shouldSendAdaptive(false, true, false, h0, false, 1000L))
        assertFalse(gov.shouldSendAdaptive(true, false, false, h0, false, 1000L))

        // First frame sends immediately
        assertTrue(gov.shouldSendAdaptive(true, true, false, h0, false, 1000L))
        gov.markSentFrame(h0, 1000L)

        // Identical or near-identical frame (hammingDistance = 3 < 4) is skipped even after a long gap
        assertFalse(gov.shouldSendAdaptive(true, true, false, h0, true, 5000L))
        assertFalse(gov.shouldSendAdaptive(true, true, false, hDiff3, true, 5000L))

        // Changed frame (hammingDistance = 4) respects active (900ms) vs idle (1800ms) cooldown
        assertFalse(gov.shouldSendAdaptive(true, true, false, hDiff4, true, 1800L))
        assertTrue(gov.shouldSendAdaptive(true, true, false, hDiff4, true, 1900L))
        assertFalse(gov.shouldSendAdaptive(true, true, false, hDiff4, false, 2700L))
        assertTrue(gov.shouldSendAdaptive(true, true, false, hDiff4, false, 2800L))

        // Force user request honors 600ms floor even when frame didn't change
        assertFalse(gov.shouldSendAdaptive(true, true, true, h0, false, 1500L))
        assertTrue(gov.shouldSendAdaptive(true, true, true, h0, false, 1600L))

        // Reset clears hash so next frame sends immediately again
        gov.reset()
        assertTrue(gov.shouldSendAdaptive(true, true, false, h0, false, 100L))
    }

    @Test
    fun liveAnnotationSpec_parseValidatesAndClampsFields() {
        val valid = LiveAnnotationSpec.parse(
            kind = "Arrow",
            x = 120,
            y = 240,
            x2 = 1500,
            y2 = -10,
            label = "x".repeat(120),
            durationMs = 500L
        )
        assertNotNull(valid)
        assertEquals("arrow", valid!!.kind)
        assertEquals(120, valid.x)
        assertEquals(240, valid.y)
        assertEquals(1000, valid.x2)
        assertEquals(0, valid.y2)
        assertEquals(80, valid.label.length)
        assertEquals(1200L, valid.durationMs)

        val cappedLong = LiveAnnotationSpec.parse("circle", 500, 500, durationMs = 20000L)
        assertEquals(6500L, cappedLong!!.durationMs)

        assertNull(LiveAnnotationSpec.parse("polygon", 500, 500))
        assertNull(LiveAnnotationSpec.parse("box", -1, 500))
        assertNull(LiveAnnotationSpec.parse("label", 500, 1001))
    }

    @Test
    fun liveDirectActionGuard_enforcesAllSafetyChecks() {
        // Safe button in normal app is allowed
        assertNull(
            LiveDirectActionGuard.checkTapAllowed(
                pkg = "com.android.settings",
                targetLabel = "Display",
                approveEveryTap = false,
                focusedIsPassword = false,
                x = 500,
                y = 400
            )
        )
        // Out-of-range coordinates blocked
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.android.settings", "Display", false, false, 1001, 400)
        )
        // approveEveryTap blocks direct tap
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.android.settings", "Display", true, false, 500, 400)
        )
        // Password field blocks direct tap
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.android.settings", "Display", false, true, 500, 400)
        )
        // Sensitive package (e.g. bKash) blocks direct tap
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.bkash.customerapp", "Next", false, false, 500, 400)
        )
        // Payment / destructive labels blocked
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.example.shop", "Send Money", false, false, 500, 400)
        )
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.example.app", "Delete account", false, false, 500, 400)
        )
        // Spoofed harmless model label ("Next") paired with real screen label ("Send Money") must still block
        assertNotNull(
            LiveDirectActionGuard.checkTapAllowed("com.example.app", "Send Money | Next", false, false, 500, 400)
        )
    }

    @Test
    fun zeroLlmAntiLoop_blocksSearchBackSearchAndIgnoresReflectionAndPartialIdMatches() {
        val realEngineHistory = listOf(
            "tap [e5] ⚡ ActionCache: Search -> ok",
            "[Reflection] PROGRESSED (+6/-3 labels). Continue toward the next sub-goal.",
            "back দ্রুত Back -> ok",
            "[Reflection] PROGRESSED (+3/-6 labels). Continue toward the next sub-goal."
        )
        // Must detect Search tapped 2 steps ago (across Reflection + Back!)
        assertTrue(ZeroLlmAntiLoop.wasRecentlyTapped("e5", "Search", realEngineHistory, windowEntries = 12))
        // Must detect even when history line lacks [e5] (label match!)
        val noIdHistory = listOf(
            "tap ⚡ ActionCache: Search -> ok",
            "[Reflection] PROGRESSED (+6/-3 labels)."
        )
        assertTrue(ZeroLlmAntiLoop.wasRecentlyTapped("e99", "Search", noIdHistory, windowEntries = 12))
        // Word-bounded ID check: "e1" must NOT falsely match "e12"
        val id12History = listOf(
            "tap [e12] Add friend -> ok",
            "[Reflection] SMALL_CHANGE (+1/-1 labels)."
        )
        assertFalse(ZeroLlmAntiLoop.wasRecentlyTapped("e1", "Home", id12History, windowEntries = 12))
        assertTrue(ZeroLlmAntiLoop.wasRecentlyTapped("e12", "Add friend", id12History, windowEntries = 12))
    }

    @Test
    fun actionCacheAndAutoTier0_blockAndPurgeTransientNavAndOpenSearchLoops() {
        SkydiveActionCache.clear()
        AutoTier0Store.clear()
        try {
            // Transient nav controls must NEVER be cached or promoted
            assertFalse(SkydiveActionCache.recordSuccess("com.facebook.katana", "sig1", "find friend", "btn_back", "Back", 60, 80))
            assertFalse(SkydiveActionCache.recordSuccess("com.facebook.katana", "sig1", "find friend", "navigate_up", "Navigate up", 60, 80))
            assertFalse(SkydiveActionCache.recordSuccess("com.facebook.katana", "sig1", "find friend", "", "ব্যাক", 60, 80))
            assertFalse(SkydiveActionCache.recordSuccess("com.facebook.katana", "sig1", "find friend", "search_close_btn", "Clear query", 900, 80))
            assertFalse(SkydiveActionCache.recordSuccess("com.facebook.katana", "sig1", "find friend", "btn_cancel", "Cancel", 500, 800))

            // Poisoned JSON entries saved on older installs must be purged on decode
            val purged = SkydiveActionCache.decodeAndMerge(
                """{"entries":[
                    {"key":"com.facebook.katana|sig1|find","pkg":"com.facebook.katana","res":"btn_back","label":"Back","x":60,"y":80,"hits":4,"ts":100},
                    {"key":"com.facebook.katana|sig1|close","pkg":"com.facebook.katana","res":"close_btn","label":"Close","x":900,"y":80,"hits":3,"ts":100}
                ]}"""
            )
            assertEquals(0, purged)

            // Search cache must NOT re-fire when an open search input is already visible on screen
            assertTrue(SkydiveActionCache.recordSuccess("com.facebook.katana", "sig_fb", "search tanvir", "fb_search", "Search", 900, 80))
            val searchScreenElems = listOf(
                ScreenElement("e1", "button", "Search", 900, 80, 840, 40, 960, 120, "fb_search"),
                ScreenElement("e2", "input", "Search Facebook", 460, 80, 120, 40, 800, 120, "search_input", state = "focused")
            )
            assertNull(SkydiveActionCache.lookup("com.facebook.katana", "sig_fb", "search tanvir", searchScreenElems))

            // And Search must NOT re-fire after Search -> Back -> Search ping-pong history
            val homeOnlyElems = listOf(
                ScreenElement("e1", "button", "Search", 900, 80, 840, 40, 960, 120, "fb_search")
            )
            val pingPongHistory = listOf(
                "tap [e1] ⚡ ActionCache: Search -> ok",
                "[Reflection] PROGRESSED (+5/-2 labels).",
                "back দ্রুত Back -> ok",
                "[Reflection] PROGRESSED (+2/-5 labels)."
            )
            assertNull(
                SkydiveActionCache.lookup("com.facebook.katana", "sig_fb", "search tanvir", homeOnlyElems, pingPongHistory)
            )

            // AutoTier0 must NEVER promote Back/Cancel AND must honor history across [Reflection] lines
            assertFalse(AutoTier0Store.recordSuccess("com.facebook.katana", "go", "btn_back", "Back", sensitive = false))
            assertFalse(AutoTier0Store.recordSuccess("com.facebook.katana", "go", "btn_back", "Back", sensitive = false))
            assertFalse(AutoTier0Store.recordSuccess("com.facebook.katana", "go", "btn_search", "Search", sensitive = false))
            assertTrue(AutoTier0Store.recordSuccess("com.facebook.katana", "go", "btn_search", "Search", sensitive = false))
            val autoElems = listOf(
                ScreenElement("e7", "button", "Search", 900, 80, 840, 40, 960, 120, "btn_search")
            )
            assertNotNull(AutoTier0Store.lookup("com.facebook.katana", "go", autoElems, emptyList()))
            assertNull(AutoTier0Store.lookup("com.facebook.katana", "go", autoElems, pingPongHistory))
        } finally {
            SkydiveActionCache.clear()
            AutoTier0Store.clear()
        }
    }
}
