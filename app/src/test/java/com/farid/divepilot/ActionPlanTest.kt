package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun ignoresQuotedKeysInsideReasonAndKeepsIntegerOne() {
        val a = ActionParser.parse(
            """{"reason":"text box \"x\": 999 \"action\": \"done\"","action":"tap","x":1,"y":0.5}"""
        )!!
        assertEquals("tap", a.action)
        assertEquals(1, a.x)
        assertEquals(500, a.y)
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
        assertFalse(SafetyGate.needsApproval(a, "delete photo", "Yes")) // entering/confirming alone never gates
        assertTrue(SafetyGate.needsApproval(a, "x", "Delete"))
        assertTrue(SafetyGate.needsApproval(a, "x", "Send money"))
        assertFalse(SafetyGate.needsApproval(a, "send", "Send"))
        assertFalse(SafetyGate.needsApproval(a, "like", "Send like"))
        assertFalse(SafetyGate.needsApproval(a, "post", "Post"))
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

class LiveAndFailoverTest {
    @Test fun liveDefaultIsGemini4Live() {
        assertEquals("gemini-4-live", LiveProtocol.DEFAULT_MODEL)
        val setup = LiveProtocol.setupJson("gemini-4-live")
        assertTrue(setup.contains("\"model\":\"models/gemini-4-live\""))
        assertTrue(setup.contains("run_phone_task"))
        assertTrue(setup.contains("stop_phone_task"))
        assertTrue(setup.contains("inputAudioTranscription"))
    }
    @Test fun liveSetupEscapesModelAndStripsPrefix() {
        assertTrue(LiveProtocol.setupJson("models/gemini-live-1").contains("models/gemini-live-1"))
        assertFalse(LiveProtocol.setupJson("x\"y").contains("\"x\"y\""))
    }
    @Test fun closeClassification() {
        assertTrue(LiveProtocol.classifyClose(401, "").contains("key"))
        assertTrue(LiveProtocol.classifyClose(404, "").contains("model"))
        assertTrue(LiveProtocol.classifyClose(429, "").contains("limit"))
        assertTrue(LiveProtocol.classifyClose(1007, "").contains("1007"))
    }
    @Test fun setupSchemaUppercaseAndResumption() {
        val setup = LiveProtocol.setupJson("gemini-4-live", "handle123")
        assertTrue(setup.contains("\"type\":\"OBJECT\""))
        assertTrue(setup.contains("\"type\":\"STRING\""))
        assertTrue(setup.contains("NON_BLOCKING"))
        assertTrue(setup.contains("sessionResumption"))
        assertTrue(setup.contains("handle123"))
        assertTrue(setup.contains("bn-BD"))
    }
    @Test fun liveModelCandidatesAndMinimalSetupAndWsAuth() {
        assertTrue("gemini-3.8-live" in LiveProtocol.SUPPORTED_MODELS)
        assertTrue("gemini-4-live" in LiveProtocol.SUPPORTED_MODELS)
        assertTrue("gemini-3.8-live-extended-thinking" in LiveProtocol.SUPPORTED_MODELS)
        assertTrue("gemini-2.5-flash-native-audio-preview-12-2025" in LiveProtocol.SUPPORTED_MODELS)
        assertTrue("gemini-live-1" in LiveProtocol.SUPPORTED_MODELS)
        assertEquals("gemini-live-1", LiveProtocol.SUPPORTED_MODELS.last())

        val from38 = LiveProtocol.modelCandidates("models/gemini-3.8-live")
        assertEquals("gemini-3.8-live", from38.first())
        assertEquals(from38.size, from38.distinct().size)
        assertTrue("gemini-4-live" in from38)

        val minimal = LiveProtocol.setupJson("gemini-3.8-live", minimal = true)
        assertTrue(minimal.contains("\"model\":\"models/gemini-3.8-live\""))
        assertFalse(minimal.contains("languageCode"))
        assertFalse(minimal.contains("NON_BLOCKING"))
        assertFalse(minimal.contains("contextWindowCompression"))
        assertTrue(minimal.contains("run_phone_task"))

        val url = LiveProtocol.wsUrl("AIza+Test/Key=")
        assertTrue(url.contains("BidiGenerateContent?key=AIza%2BTest%2FKey%3D"))
        val safe = LiveProtocol.sanitizeReason("failed key=AIzaSecret123 on socket", "AIzaSecret123")
        assertFalse(safe.contains("AIzaSecret123"))

        assertTrue(LiveProtocol.isModelFallbackClose(404, "not found"))
        assertTrue(LiveProtocol.isModelFallbackClose(1007, "invalid"))
    }
    @Test fun failoverCooldowns() {
        assertTrue(FailoverPolicy.cooldownMs(429) > FailoverPolicy.cooldownMs(500))
        assertTrue(FailoverPolicy.shouldFailover(429))
        assertTrue(FailoverPolicy.shouldFailover(401))
        assertTrue(FailoverPolicy.shouldFailover(400))
    }
}

class TrainingPrivacyTest {
    @Test fun safeLabelsPass() {
        assertTrue(TrainingPrivacy.isSafeLabel("Search"))
        assertTrue(TrainingPrivacy.isSafeLabel("ভিডিও"))
    }
    @Test fun secretsBlocked() {
        assertFalse(TrainingPrivacy.isSafeLabel("Password"))
        assertFalse(TrainingPrivacy.isSafeLabel("OTP code"))
        assertFalse(TrainingPrivacy.isSafeLabel("01712345678"))
        assertFalse(TrainingPrivacy.isSafeLabel("user@example.com"))
    }
}

class CheckpointTest {
    @org.junit.Test fun roundTrip() {
        val cp = TaskCheckpoint(
            "Facebook খুলে post করো\tএখনই", 7,
            listOf("tap ok", "type \"hello\nworld\" -> ok", "back\\slash"),
            123456L, "paused"
        )
        val decoded = CheckpointCodec.decode(CheckpointCodec.encode(cp))
        org.junit.Assert.assertEquals(cp.goal, decoded?.goal)
        org.junit.Assert.assertEquals(7, decoded?.nextStep)
        org.junit.Assert.assertEquals(cp.history, decoded?.history)
        org.junit.Assert.assertEquals("paused", decoded?.state)
    }

    @org.junit.Test fun rejectsBlankAndGarbage() {
        org.junit.Assert.assertNull(CheckpointCodec.decode(null))
        org.junit.Assert.assertNull(CheckpointCodec.decode(""))
        org.junit.Assert.assertNull(CheckpointCodec.decode("garbage"))
    }

    @org.junit.Test fun reconnectBackoffCaps() {
        org.junit.Assert.assertEquals(1000L, LiveProtocol.reconnectDelayMs(1))
        org.junit.Assert.assertEquals(30000L, LiveProtocol.reconnectDelayMs(100))
    }
}

class FastPathTest {
    @Test fun parsesNeedScreenshotAction() {
        val a = ActionParser.parse("""{"action":"need_screenshot","reason":"ছবি দরকার"}""")!!
        assertEquals("need_screenshot", a.action)
    }

    @Test fun matchesSimpleNavigationAndScroll() {
        assertEquals("back", FastLocalPlanner.matchSingleStep("back")?.action)
        assertEquals("home", FastLocalPlanner.matchSingleStep("হোমে যাও")?.action)
        assertEquals("scroll_down", FastLocalPlanner.matchSingleStep("নিচে স্ক্রল করো")?.action)
        assertEquals("scroll_up", FastLocalPlanner.matchSingleStep("scroll up")?.action)
        assertNull(FastLocalPlanner.matchSingleStep("YouTube খুলে cricket search করো"))
    }

    @Test fun distinguishesOpenOnlyGoals() {
        assertTrue(FastLocalPlanner.isOpenOnlyGoal("YouTube খোলো"))
        assertTrue(FastLocalPlanner.isOpenOnlyGoal("open WhatsApp"))
        assertFalse(FastLocalPlanner.isOpenOnlyGoal("YouTube খুলে cricket search করো"))
        assertFalse(FastLocalPlanner.isOpenOnlyGoal("Facebook-এ পোস্ট দেখো"))
    }

    @Test fun parsesAndResolvesElementId() {
        val elems = listOf(
            ScreenElement("e1", "button", "Home", 100, 900, 0, 850, 200, 950, "nav_home", "selected"),
            ScreenElement("e2", "input", "Search", 500, 120, 100, 90, 900, 150, "search_box")
        )
        assertEquals("[e1 button @ 100,900] Home #nav_home (selected)", elems[0].toPromptLine())
        val raw = ActionParser.parse("""{"action":"tap","id":"e2","reason":"সার্চ বক্স"}""")!!
        assertEquals("e2", raw.targetId)
        val resolved = ActionParser.resolveTarget(raw, elems)
        assertEquals(500, resolved.x)
        assertEquals(120, resolved.y)
        val numeric = ActionParser.resolveTarget(AgentAction("tap", targetId = "1"), elems)
        assertEquals(100, numeric.x)
        assertEquals(900, numeric.y)
    }
}

class DirectIntentAndTrainingTest {
    @Test fun parsesYouTubeSearchBengaliAndEnglish() {
        val bn = IntentCommandParser.parse("YouTube খুলে cricket highlights search করো")
        assertEquals(DirectCommand.YouTubeSearch("cricket highlights"), bn)

        val en = IntentCommandParser.parse("search lo-fi music on youtube")
        assertEquals(DirectCommand.YouTubeSearch("lo-fi music"), en)

        val bnName = IntentCommandParser.parse("ইউটিউবে নাটক সার্চ করো")
        assertEquals(DirectCommand.YouTubeSearch("নাটক"), bnName)
    }

    @Test fun parsesMapsWebSettingsAlarmAndDial() {
        assertEquals(
            DirectCommand.MapsSearch("Dhaka Hospital"),
            IntentCommandParser.parse("Maps এ Dhaka Hospital search করো")
        )
        assertEquals(
            DirectCommand.WebSearch("weather dhaka"),
            IntentCommandParser.parse("Google এ weather dhaka search করো")
        )
        assertEquals(
            DirectCommand.SettingsPage("wifi"),
            IntentCommandParser.parse("wifi settings খোলো")
        )
        assertEquals(
            DirectCommand.SetAlarm(19, 30, "DivePilot alarm"),
            IntentCommandParser.parse("set alarm 7:30 pm")
        )
        assertEquals(
            DirectCommand.DialNumber("01712345678"),
            IntentCommandParser.parse("dial 01712345678")
        )
        assertNull(IntentCommandParser.parse("Facebook এ নিউজফিড দেখো"))
        assertNull(IntentCommandParser.parse("YouTube খোলো"))
    }

    @Test fun buildsAndMatchesScreenContextSignature() {
        val elems = listOf(
            ScreenElement("e1", "button", "Home", 100, 900, 0, 850, 200, 950, "nav_home"),
            ScreenElement("e2", "text", "123456", 200, 100, 0, 80, 300, 120),
            ScreenElement("e3", "input", "Password", 500, 300, 100, 260, 900, 340),
            ScreenElement("e4", "button", "Search", 900, 80, 850, 40, 950, 120, "menu_search"),
            ScreenElement("e5", "button", "Shorts", 300, 900, 200, 850, 400, 950, "nav_shorts"),
            ScreenElement("e6", "button", "Profile", 700, 900, 600, 850, 800, 950, "nav_profile"),
            ScreenElement("e7", "button", "Subs", 500, 900, 400, 850, 600, 950, "nav_subs"),
            ScreenElement("e8", "button", "Extra", 800, 900, 750, 850, 850, 950, "nav_extra")
        )
        val sig = TrainingContext.signature(elems)
        assertEquals("nav_home|menu_search|nav_shorts|nav_profile|nav_subs", sig)
        assertTrue(TrainingContext.matchesScreen(sig, "nav_home|menu_search|other_tab"))
        assertFalse(TrainingContext.matchesScreen(sig, "totally_different|another_screen"))
        assertTrue(TrainingContext.matchesScreen("", sig))
        assertTrue(TrainingContext.matchesScreen(sig, ""))
    }

    @Test fun starterPackReturnsHintsForKnownAppsOnly() {
        assertTrue(StarterTrainingPack.hintsFor("com.google.android.youtube").isNotEmpty())
        assertTrue(StarterTrainingPack.hintsFor("com.whatsapp").isNotEmpty())
        assertTrue(StarterTrainingPack.hintsFor("com.android.chrome").isNotEmpty())
        assertTrue(StarterTrainingPack.hintsFor("com.google.android.apps.maps").isNotEmpty())
        assertTrue(StarterTrainingPack.hintsFor("com.android.settings").isNotEmpty())
        assertTrue(StarterTrainingPack.hintsFor("com.unknown.app").isEmpty())
    }

    @Test fun parsesDeviceShortcutsFlashlightVolumeMediaTimer() {
        assertEquals(DirectCommand.Flashlight(true), IntentCommandParser.parse("টর্চ চালু করো"))
        assertEquals(DirectCommand.Flashlight(false), IntentCommandParser.parse("flashlight off"))
        assertEquals(DirectCommand.VolumeAdjust("mute"), IntentCommandParser.parse("সাউন্ড মিউট করো"))
        assertEquals(DirectCommand.VolumeAdjust("up"), IntentCommandParser.parse("volume up"))
        assertEquals(DirectCommand.VolumeAdjust("down"), IntentCommandParser.parse("ভলিউম কমাও"))
        assertEquals(DirectCommand.MediaControl("next"), IntentCommandParser.parse("পরের গান"))
        assertEquals(DirectCommand.MediaControl("play_pause"), IntentCommandParser.parse("pause music"))
        assertEquals(DirectCommand.SetTimer(300, "DivePilot timer"), IntentCommandParser.parse("5 মিনিট timer"))
        assertEquals(DirectCommand.SetTimer(90, "DivePilot timer"), IntentCommandParser.parse("90 sec timer"))
        assertEquals(DirectCommand.SettingsPage("airplane"), IntentCommandParser.parse("airplane settings খোলো"))
    }

    @Test fun treePolicyKeepsTreeFirstUntilGenuineStallOrSparseUi() {
        val rich = listOf(
            ScreenElement("e1", "input", "Search", 500, 100, 100, 70, 900, 130, "search_box"),
            ScreenElement("e2", "button", "Go", 900, 100, 850, 70, 950, 130, "btn_go"),
            ScreenElement("e3", "text", "Results", 500, 220, 100, 200, 900, 250)
        )
        val dialog = listOf(
            ScreenElement("e1", "button", "Cancel", 300, 600, 100, 560, 480, 640),
            ScreenElement("e2", "button", "Allow", 700, 600, 520, 560, 900, 640)
        )
        val sparse = listOf(
            ScreenElement("e1", "button", "", 500, 500, 100, 200, 900, 800)
        )
        assertTrue(TreePolicy.isRichTree(rich))
        assertTrue(TreePolicy.isRichTree(dialog))
        assertFalse(TreePolicy.isRichTree(sparse))

        // Normal step & 1st isolated NO_CHANGE must stay Tree-only
        assertFalse(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 0, isStuck = false))
        assertFalse(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 1, isStuck = false))
        // 2+ consecutive NO_CHANGE, stuck, explicit need_screenshot, or sparse UI capture screenshot
        assertTrue(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 2, isStuck = false))
        assertTrue(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 0, isStuck = true))
        assertTrue(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = true, consecutiveNoChange = 0, isStuck = false))
        assertTrue(TreePolicy.shouldCaptureScreenshot(richTree = false, explicitRequested = false, consecutiveNoChange = 0, isStuck = false))
    }

    @Test fun trainingContextAnchorsStableChromeAndScoresGoalRelevance() {
        val elems = listOf(
            ScreenElement("e1", "text", "Random scrolling post 1", 500, 320, 50, 280, 950, 360),
            ScreenElement("e2", "text", "Random scrolling post 2", 500, 480, 50, 440, 950, 520),
            ScreenElement("e3", "button", "Home", 100, 930, 0, 890, 200, 970, "tab_home"),
            ScreenElement("e4", "input", "Search", 500, 90, 100, 60, 820, 120, "search_bar"),
            ScreenElement("e5", "button", "Profile", 900, 930, 800, 890, 990, 970)
        )
        val sig = TrainingContext.signature(elems)
        assertTrue(sig.startsWith("tab_home|search_bar|"))
        assertEquals(3, TrainingContext.overlapScore(sig, "tab_home|search_bar|other"))
        assertEquals(0, TrainingContext.overlapScore(sig, "checkout|confirm_pay"))

        val searchSpot = LearnedSpot("com.test", "Search", 500, 90, count = 4, resId = "search_bar")
        val homeSpot = LearnedSpot("com.test", "Home", 100, 930, count = 10, resId = "tab_home")
        assertTrue(
            TrainingContext.goalRelevance(searchSpot, "YouTube এ search করো") >
                TrainingContext.goalRelevance(homeSpot, "YouTube এ search করো")
        )
        assertTrue(StarterTrainingPack.hintsFor("com.facebook.orca").isNotEmpty())
    }
}

class AgentIntelligenceTest {
    @Test fun parsesTakeoverAndSubgoalAndResolvesVisualId() {
        val a = ActionParser.parse(
            """{"action":"take_over","reason":"OTP লিখুন","subgoal":"লগইন সম্পন্ন"}"""
        )!!
        assertEquals("takeover", a.action)
        assertEquals("OTP লিখুন", a.reason)
        assertEquals("লগইন সম্পন্ন", a.subgoal)

        val visual = listOf(ScreenElement("v1", "button", "Play", 420, 310, 360, 260, 480, 360, "omniparser"))
        val resolved = ActionParser.resolveTarget(AgentAction("tap", targetId = "v1"), visual)
        assertEquals(420, resolved.x)
        assertEquals(310, resolved.y)
    }

    @Test fun actionReflectorDetectsNoChangeAppSwitchAndProgress() {
        val e1 = listOf(ScreenElement("e1", "button", "Home", 100, 900, 0, 850, 200, 950))
        val e2 = listOf(
            ScreenElement("e1", "button", "Results", 200, 200, 0, 150, 400, 250),
            ScreenElement("e2", "button", "Video 1", 500, 400, 100, 300, 900, 500)
        )
        val noChange = ActionReflector.reflect(AgentAction("tap", 100, 900), "com.a", "com.a", e1, e1, true)
        assertEquals(ReflectionVerdict.NO_CHANGE, noChange.verdict)

        val switched = ActionReflector.reflect(AgentAction("tap", 100, 900), "com.a", "com.b", e1, e2, true)
        assertEquals(ReflectionVerdict.APP_SWITCHED, switched.verdict)

        val progressed = ActionReflector.reflect(AgentAction("tap", 100, 900), "com.a", "com.a", e1, e2, true)
        assertEquals(ReflectionVerdict.PROGRESSED, progressed.verdict)
    }

    @Test fun loopGuardAllowsProgressingRepeatsAndStopsStuckLoops() {
        val guard = ActionLoopGuard()
        val tapSame = AgentAction("tap", 500, 420, reason = "Next item")
        // 10 consecutive taps at the same slot where screen keeps changing must NEVER abort.
        repeat(10) {
            assertEquals(LoopVerdict.OK, guard.evaluate(tapSame, "list_sig", lastStepNoChange = false))
            guard.onStepResult(noChange = false)
        }
        assertFalse(guard.isStuck)

        // Repeated taps with NO screen change must warn at stuck=2 and stop at stuck=4.
        assertEquals(LoopVerdict.OK, guard.evaluate(tapSame, "stuck_sig", lastStepNoChange = false))
        guard.onStepResult(noChange = true)
        assertEquals(LoopVerdict.OK, guard.evaluate(tapSame, "stuck_sig", lastStepNoChange = true))
        guard.onStepResult(noChange = true)
        assertEquals(LoopVerdict.WARN_SWITCH_STRATEGY, guard.evaluate(tapSame, "stuck_sig", lastStepNoChange = true))
        assertTrue(guard.isStuck)
        guard.onStepResult(noChange = true)
        assertEquals(LoopVerdict.OK, guard.evaluate(tapSame, "stuck_sig", lastStepNoChange = true))
        guard.onStepResult(noChange = true)
        assertEquals(LoopVerdict.STOP_STUCK, guard.evaluate(tapSame, "stuck_sig", lastStepNoChange = true))

        // Resetting must clear stuck streak cleanly for unlimited autonomous recovery.
        guard.reset()
        assertFalse(guard.isStuck)
        assertEquals(LoopVerdict.OK, guard.evaluate(tapSame, "new_sig", lastStepNoChange = false))
    }

    @Test fun sendButtonMatcherPrefersComposerSendAndIgnoresVoiceOrMoney() {
        val voice = ScreenElement("e1", "button", "Voice message", 920, 910, 860, 870, 980, 950, resId = "voice_note_btn")
        val pay = ScreenElement("e2", "button", "Send money", 880, 910, 820, 870, 940, 950, resId = "send_money_btn")
        val send = ScreenElement("e3", "button", "পাঠান", 930, 920, 870, 880, 990, 960, resId = "send")
        assertEquals("e3", SendButtonMatcher.findSendButton(listOf(voice, pay, send))?.id)

        val enSend = ScreenElement("e4", "button", "Send", 925, 900, 870, 860, 980, 940)
        assertEquals("e4", SendButtonMatcher.findSendButton(listOf(voice, enSend))?.id)
        assertNull(SendButtonMatcher.findSendButton(listOf(voice, pay)))
    }

    @Test fun windowFilterExcludesOwnOverlayAndThinSystemBars() {
        assertFalse(
            WindowFilter.shouldIncludeWindow(
                ownPackage = "com.farid.divepilot",
                windowPkg = "com.farid.divepilot",
                isAccessibilityOverlay = false,
                isSystemWindow = false,
                windowHeightPx = 120,
                screenHeightPx = 2400
            )
        )
        assertFalse(
            WindowFilter.shouldIncludeWindow(
                ownPackage = "com.farid.divepilot",
                windowPkg = "com.android.systemui",
                isAccessibilityOverlay = false,
                isSystemWindow = true,
                windowHeightPx = 110,
                screenHeightPx = 2400
            )
        )
        assertFalse(
            WindowFilter.shouldIncludeWindow(
                ownPackage = "com.farid.divepilot",
                windowPkg = "com.facebook.katana",
                isAccessibilityOverlay = true,
                isSystemWindow = false,
                windowHeightPx = 2400,
                screenHeightPx = 2400
            )
        )
        // Normal foreground app window and expanded notification shade must stay included.
        assertTrue(
            WindowFilter.shouldIncludeWindow(
                ownPackage = "com.farid.divepilot",
                windowPkg = "com.facebook.katana",
                isAccessibilityOverlay = false,
                isSystemWindow = false,
                windowHeightPx = 2400,
                screenHeightPx = 2400
            )
        )
        assertTrue(
            WindowFilter.shouldIncludeWindow(
                ownPackage = "com.farid.divepilot",
                windowPkg = "com.android.systemui",
                isAccessibilityOverlay = false,
                isSystemWindow = true,
                windowHeightPx = 2000,
                screenHeightPx = 2400
            )
        )
    }

    @Test fun hierarchicalPlannerSplitsMultiStepGoals() {
        val plan = HierarchicalPlanner.decompose("YouTube খুলে cricket search করে প্রথম ভিডিও চালাও")
        assertTrue(plan.isMultiStep)
        assertEquals(3, plan.subgoals.size)
        assertTrue(plan.promptBlock().contains("[active]"))
        val next = plan.advance()
        assertEquals(1, next.currentIndex)
    }

    @Test fun appSkillRegistryInjectsRecoveryOnlyWhenStuck() {
        val normal = AppSkillRegistry.promptFor("com.google.android.youtube", isStuck = false)
        assertTrue(normal.contains("YouTube"))
        assertFalse(normal.contains("RECOVERY"))

        val stuck = AppSkillRegistry.promptFor("com.google.android.youtube", isStuck = true)
        assertTrue(stuck.contains("RECOVERY"))

        val bkash = AppSkillRegistry.promptFor("com.bKash.customerapp", isStuck = false)
        assertTrue(bkash.contains("takeover"))
    }

    @Test fun omniParserParsesNormalizedAndScaledBoxes() {
        val json = """
            {
              "parsed_content_list": [
                {"bbox": [0.1, 0.2, 0.5, 0.4], "content": "Search icon", "type": "icon"},
                {"bbox": [100, 500, 900, 620], "content": "Watch now", "type": "text"}
              ]
            }
        """.trimIndent()
        val elems = OmniParserClient.parseResponse(json)
        assertEquals(2, elems.size)
        assertEquals("v1", elems[0].id)
        assertEquals(300, elems[0].cx)
        assertEquals(300, elems[0].cy)
        assertEquals("button", elems[0].kind)
        assertEquals("v2", elems[1].id)
        assertEquals(500, elems[1].cx)
        assertEquals("text", elems[1].kind)
        assertEquals("https://example.com/parse/", OmniParserClient.parseEndpoint("https://example.com/"))
        assertEquals("https://example.com/parse/", OmniParserClient.parseEndpoint("https://example.com/parse"))
    }

    @Test fun liveRegrounderFollowsShiftedButtonAndIgnoresAmbiguousLabels() {
        val snapshot = listOf(
            ScreenElement("e1", "button", "Send like", 940, 515, 890, 480, 990, 550, ""),
            ScreenElement("e2", "button", "Old text", 500, 300, 400, 260, 600, 340, "btn_primary"),
            ScreenElement("e3", "button", "Add friend", 300, 400, 200, 360, 400, 440, "")
        )
        // 1) Keyboard closed: "Send like" moved down to y=945
        val liveShifted = listOf(
            ScreenElement("e9", "button", "Send like", 940, 945, 890, 910, 990, 980, "")
        )
        val r1 = LiveRegrounder.reground(AgentAction("tap", 940, 515, targetId = "e1"), snapshot, liveShifted)
        assertTrue(r1.moved)
        assertEquals(940, r1.action.x)
        assertEquals(945, r1.action.y)
        assertEquals("e9", r1.action.targetId)
        assertEquals("Send like", r1.matchedLabel)

        // 2) Unique resId match even when button label changes
        val liveRes = listOf(
            ScreenElement("e4", "button", "Updated label", 510, 680, 410, 640, 610, 720, "btn_primary")
        )
        val r2 = LiveRegrounder.reground(AgentAction("tap", 500, 300, targetId = "e2"), snapshot, liveRes)
        assertTrue(r2.moved)
        assertEquals(510, r2.action.x)
        assertEquals(680, r2.action.y)
        assertEquals("e4", r2.action.targetId)

        // 3) Ambiguous duplicate labels must NOT hijack click coordinates
        val liveAmbiguous = listOf(
            ScreenElement("e5", "button", "Add friend", 300, 600, 200, 560, 400, 640, ""),
            ScreenElement("e6", "button", "Add friend", 700, 600, 600, 560, 800, 640, "")
        )
        val r3 = LiveRegrounder.reground(AgentAction("tap", 300, 400, targetId = "e3"), snapshot, liveAmbiguous)
        assertFalse(r3.moved)
        assertEquals(300, r3.action.x)
        assertEquals(400, r3.action.y)

        // 4) Already aligned tap (within 12 units) stays unmoved
        val liveAligned = listOf(
            ScreenElement("e1", "button", "Send like", 942, 518, 892, 483, 992, 553, "")
        )
        val r4 = LiveRegrounder.reground(AgentAction("tap", 940, 515, targetId = "e1"), snapshot, liveAligned)
        assertFalse(r4.moved)

        // 5) Non-tap actions stay untouched
        val r5 = LiveRegrounder.reground(AgentAction("scroll_down"), snapshot, liveShifted)
        assertFalse(r5.moved)
    }
}

class ProUpgradeTest {
    @Test fun ocrBoxMapperNormalizesDedupesAndResolvesOId() {
        val existing = listOf(
            ScreenElement("e1", "button", "Play", 200, 200, 100, 160, 300, 240, "btn_play")
        )
        val lines = listOf(
            OcrLine("Play", 100, 160, 300, 240),           // overlaps e1 -> skipped
            OcrLine("a", 50, 50, 80, 80),                   // too short -> skipped
            OcrLine("Start Game", 400, 500, 700, 600),      // kept as o1
            OcrLine("Start Game", 402, 502, 702, 602),      // duplicate -> skipped
            OcrLine("Options", 400, 700, 650, 760)          // kept as o2
        )
        val mapped = OcrBoxMapper.mapLines(lines, 1000, 1000, existing)
        assertEquals(2, mapped.size)
        assertEquals("o1", mapped[0].id)
        assertEquals(550, mapped[0].cx)
        assertEquals(550, mapped[0].cy)
        assertEquals("o2", mapped[1].id)

        val resolved = ActionParser.resolveTarget(AgentAction("tap", targetId = "o2"), mapped)
        assertEquals(525, resolved.x)
        assertEquals(730, resolved.y)
    }

    @Test fun macroCodecRoundTripsAndMatcherFindsBengaliGoals() {
        val m = SavedMacro(
            id = "m_1",
            goal = "সকালের খবর খোলো",
            normalizedGoal = MacroMatcher.normalizeGoal("সকালের খবর খোলো"),
            steps = listOf(
                MacroStep("tap", 200, 300, targetLabel = "News", resId = "nav_news", pkg = "com.example.news"),
                MacroStep("scroll_down", pkg = "com.example.news")
            ),
            runCount = 3,
            failCount = 0,
            lastDurationMs = 420L,
            lastUsedMs = 999999L,
            enabled = true
        )
        val decoded = MacroCodec.decode(MacroCodec.encode(listOf(m)))
        assertEquals(1, decoded.size)
        assertEquals("m_1", decoded[0].id)
        assertEquals(2, decoded[0].steps.size)
        assertEquals("News", decoded[0].steps[0].targetLabel)
        assertEquals(3, decoded[0].runCount)
        assertEquals(420L, decoded[0].lastDurationMs)

        val hit = MacroMatcher.findMatch("সকালের খবর খোলো!", decoded)
        assertEquals("m_1", hit?.id)
        assertNull(MacroMatcher.findMatch("YouTube এ গান চালাও", decoded))

        // Resilient replay prefers live element coordinates when resId matches.
        val live = listOf(ScreenElement("e4", "button", "News", 810, 120, 750, 80, 870, 160, "nav_news"))
        val replayed = decoded[0].steps[0].toAgentAction(live)
        assertEquals(810, replayed.x)
        assertEquals(120, replayed.y)
        assertEquals("e4", replayed.targetId)
    }

    @Test fun macroRecorderRejectsSensitiveAndShortRuns() {
        val safeRec = MacroRecorder("YouTube ভিডিও খোঁজো")
        safeRec.record(AgentAction("tap", 900, 80), "com.google.android.youtube", "Search", "menu_search", false, true)
        safeRec.record(AgentAction("scroll_down"), "com.google.android.youtube", "", "", false, true)
        val saved = safeRec.buildIfSafe(650L)
        assertEquals(2, saved?.steps?.size)

        val taintedByGate = MacroRecorder("টাকা পাঠাও")
        taintedByGate.record(AgentAction("tap", 500, 500), "com.example.shop", "Buy", "", true, true)
        taintedByGate.record(AgentAction("tap", 500, 600), "com.example.shop", "Confirm", "", false, true)
        assertNull(taintedByGate.buildIfSafe(300L))

        val taintedByBank = MacroRecorder("Balance দেখো")
        taintedByBank.record(AgentAction("tap", 500, 500), "com.bKash.customerapp", "Balance", "", false, true)
        taintedByBank.record(AgentAction("scroll_down"), "com.bKash.customerapp", "", "", false, true)
        assertNull(taintedByBank.buildIfSafe(300L))

        val tooShort = MacroRecorder("এক ধাপের কাজ")
        tooShort.record(AgentAction("scroll_down"), "com.android.chrome", "", "", false, true)
        assertNull(tooShort.buildIfSafe(100L))
    }

    @Test fun groundingParserAndTriggerLogicWork() {
        val jsonPt = GroundingParser.parsePoint("""{"x": 420, "y": 680}""")
        assertEquals(420, jsonPt?.x); assertEquals(680, jsonPt?.y)

        val fracPt = GroundingParser.parsePoint("""{"x": 0.25, "y": 0.75}""")
        assertEquals(250, fracPt?.x); assertEquals(750, fracPt?.y)

        val uiTars = GroundingParser.parsePoint("Thought: tap search\nAction: click(start_box='(512,340)')")
        assertEquals(512, uiTars?.x); assertEquals(340, uiTars?.y)

        val tagPt = GroundingParser.parsePoint("<point>333 666</point>")
        assertEquals(333, tagPt?.x); assertEquals(666, tagPt?.y)

        assertTrue(GroundingClient.shouldGround(AgentAction("tap", 100, 200), lastNoChange = false))
        assertFalse(GroundingClient.shouldGround(AgentAction("tap", 100, 200, targetId = "e2", confidence = 0.9), lastNoChange = false))
        assertTrue(GroundingClient.shouldGround(AgentAction("tap", 100, 200, targetId = "e2", confidence = 0.4), lastNoChange = false))
        assertTrue(GroundingClient.shouldGround(AgentAction("tap", 100, 200, targetId = "e2", confidence = 0.95), lastNoChange = true))
        assertFalse(GroundingClient.shouldGround(AgentAction("scroll_down"), lastNoChange = true))
    }

    @Test fun benchmarkRunnerPassesAllBuiltInCases() {
        val report = BenchmarkRunner.runAll()
        assertEquals(26, report.total)
        val failedNames = report.results.filter { !it.passed }.map { "${it.name}: ${it.detail}" }
        assertTrue("Benchmark failures: $failedNames", failedNames.isEmpty())
    }
}

class TokenOptimizerTest {
    @Test fun elementCompressorShrinksAndPrioritizesControls() {
        val elems = listOf(
            ScreenElement("e1", "text", " ", 10, 10, 0, 0, 20, 20), // empty noise -> dropped
            ScreenElement("e2", "text", "Decorative", 200, 300, 100, 280, 300, 320, "lbl_deco"),
            ScreenElement("e3", "button", "Search", 900, 80, 850, 40, 950, 120, "menu_search"),
            ScreenElement("e4", "button", "Search", 902, 82, 852, 42, 952, 122, "menu_search_dup"), // duplicate -> dropped
            ScreenElement("e5", "input", "Query", 500, 120, 100, 90, 900, 150, "search_box", "focused"),
            ScreenElement("v1", "button", "Play", 400, 500, 340, 440, 460, 560, "omniparser")
        )
        val res = ElementCompressor.compress(elems)
        assertTrue(res.compressedChars < res.rawChars)
        assertTrue(res.estimatedSavedTokens > 0L)
        assertEquals(4, res.keptCount)
        assertTrue(res.text.lines().first().startsWith("e5 i 500,120 Query"))
        assertTrue(res.text.contains("e3 b 900,80 Search"))
        assertTrue(res.text.contains("v1 v 400,500 Play"))
        assertFalse(res.text.contains("e4 "))
    }

    @Test fun historyPrunerFoldsOldStepsAndKeepsRecent() {
        val history = (1..10).map { "tap item $it -> ok" } + listOf("[Reflection] NO_CHANGE after tap")
        val (pruned, saved) = HistoryPruner.prune(history, maxRecent = 6)
        assertEquals(7, pruned.size) // 1 summary + 6 recent
        assertTrue(pruned.first().startsWith("Earlier ("))
        assertTrue(pruned.last().contains("NO_CHANGE"))
        assertTrue(saved > 0L)
    }

    @Test fun directLabelMatcherMatchesOnlyUnambiguousSingleTap() {
        val elems = listOf(
            ScreenElement("e1", "button", "Search", 900, 80, 850, 40, 950, 120),
            ScreenElement("e2", "button", "Play", 400, 400, 350, 350, 450, 450),
            ScreenElement("e3", "button", "Open", 200, 500, 100, 450, 300, 550),
            ScreenElement("e4", "button", "Open", 600, 500, 500, 450, 700, 550) // ambiguous!
        )
        val hitBn = DirectLabelMatcher.match("Search চাপো", elems)
        assertEquals("e1", hitBn?.targetId)
        assertEquals(900, hitBn?.x)

        val hitEn = DirectLabelMatcher.match("tap Play", elems)
        assertEquals("e2", hitEn?.targetId)

        assertNull(DirectLabelMatcher.match("Open চাপো", elems)) // 2 matches -> let LLM decide
        assertNull(DirectLabelMatcher.match("Search চাপো তারপর Play চাপো", elems)) // multi-step
    }

    @Test fun tokenTrackerComputesRealSavingsPercentage() {
        TokenTracker.resetAll()
        TokenTracker.recordCall(promptTokens = 400, completionTokens = 50)
        TokenTracker.recordSaved(450)
        TokenTracker.recordZeroLlmHit(900)
        val snap = TokenTracker.snapshot()
        assertEquals(1, snap.sessionCalls)
        assertEquals(450L, snap.sessionTotalTokens)
        assertEquals(1350L, snap.sessionSavedTokens)
        assertEquals(75, snap.savedPercent)
        assertEquals(1, snap.zeroLlmHits)
    }
}

class ImeInputHelperTest {
    @Test fun detectsAllPasswordInputTypesAndAllowsPlainFields() {
        // Text passwords (with extra flags like no-suggestions bits)
        assertTrue(ImeInputHelper.isPasswordInputType(0x00000001 or 0x00000080)) // TYPE_TEXT_VARIATION_PASSWORD
        assertTrue(ImeInputHelper.isPasswordInputType(0x00000001 or 0x00000090)) // TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        assertTrue(ImeInputHelper.isPasswordInputType(0x00000001 or 0x000000e0)) // TYPE_TEXT_VARIATION_WEB_PASSWORD
        assertTrue(ImeInputHelper.isPasswordInputType(0x00000001 or 0x00000080 or 0x00080000))
        // Number password (PIN)
        assertTrue(ImeInputHelper.isPasswordInputType(0x00000002 or 0x00000010)) // TYPE_NUMBER_VARIATION_PASSWORD
        // Non-password fields must be allowed
        assertFalse(ImeInputHelper.isPasswordInputType(0x00000001)) // plain text
        assertFalse(ImeInputHelper.isPasswordInputType(0x00000001 or 0x00000020)) // email
        assertFalse(ImeInputHelper.isPasswordInputType(0x00000002)) // plain number
        assertFalse(ImeInputHelper.isPasswordInputType(0)) // unspecified
    }

    @Test fun resolvesEditorActionsAndIgnoresUnspecifiedOrNone() {
        assertEquals(ImeInputHelper.IME_ACTION_SEARCH, ImeInputHelper.resolveEditorAction(0x10000000 or 3))
        assertEquals(ImeInputHelper.IME_ACTION_SEND, ImeInputHelper.resolveEditorAction(4))
        assertEquals(ImeInputHelper.IME_ACTION_GO, ImeInputHelper.resolveEditorAction(2))
        assertEquals(ImeInputHelper.IME_ACTION_NEXT, ImeInputHelper.resolveEditorAction(5))
        assertEquals(ImeInputHelper.IME_ACTION_DONE, ImeInputHelper.resolveEditorAction(6))
        assertNull(ImeInputHelper.resolveEditorAction(0)) // UNSPECIFIED
        assertNull(ImeInputHelper.resolveEditorAction(1)) // NONE
        assertNull(ImeInputHelper.resolveEditorAction(99)) // unknown
    }

    @Test fun returnsLocalizedActionLabels() {
        assertEquals("সার্চ", ImeInputHelper.actionLabel(3))
        assertEquals("সেন্ড", ImeInputHelper.actionLabel(4))
        assertEquals("যাও", ImeInputHelper.actionLabel(2))
        assertEquals("পরবর্তী", ImeInputHelper.actionLabel(5))
        assertEquals("সম্পন্ন", ImeInputHelper.actionLabel(6))
        assertEquals("⏎", ImeInputHelper.actionLabel(0))
    }

    @Test fun deletesWholeUnicodeCodePoints() {
        assertEquals(0, ImeInputHelper.previousCodePointStart("", 0))
        assertEquals(0, ImeInputHelper.previousCodePointStart("a", 1))
        assertEquals(1, ImeInputHelper.previousCodePointStart("ab", 2))
        assertEquals(0, ImeInputHelper.previousCodePointStart("ক", 1))
        val withEmoji = "Hi😀" // H(0), i(1), high(2), low(3)
        assertEquals(4, withEmoji.length)
        assertEquals(2, ImeInputHelper.previousCodePointStart(withEmoji, 4))
        assertEquals("Hi", withEmoji.removeRange(ImeInputHelper.previousCodePointStart(withEmoji, 4), 4))
        assertEquals(0, ImeInputHelper.previousCodePointStart(withEmoji, 0))
        assertEquals(2, ImeInputHelper.previousCodePointStart(withEmoji, 99))
    }
}

class GeminiKeyResolverTest {
    @Test fun prefersDedicatedKeyFirst() {
        assertEquals(
            "AIzaDEDICATED",
            GeminiKeyResolver.resolve(
                dedicatedKey = " AIzaDEDICATED ",
                primaryKey = "AIzaPRIMARY",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                poolKeys = listOf("AIzaPOOL")
            )
        )
    }

    @Test fun fallsBackToPrimaryOnGeminiUrlOrAizaPrefix() {
        assertEquals(
            "custom-gem-key",
            GeminiKeyResolver.resolve(
                dedicatedKey = "",
                primaryKey = "custom-gem-key",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                poolKeys = emptyList()
            )
        )
        assertEquals(
            "AIzaFROMPRIMARY",
            GeminiKeyResolver.resolve(
                dedicatedKey = "",
                primaryKey = "AIzaFROMPRIMARY",
                baseUrl = "https://api.groq.com/openai/v1",
                poolKeys = emptyList()
            )
        )
        assertEquals(
            "",
            GeminiKeyResolver.resolve(
                dedicatedKey = "",
                primaryKey = "gsk_groq_only",
                baseUrl = "https://api.groq.com/openai/v1",
                poolKeys = emptyList()
            )
        )
    }

    @Test fun fallsBackToBulkPoolKeyForLive() {
        assertEquals(
            "AIzaPOOL1",
            GeminiKeyResolver.resolve(
                dedicatedKey = "",
                primaryKey = "gsk_groq",
                baseUrl = "https://api.groq.com/openai/v1",
                poolKeys = listOf("", " AIzaPOOL1 ", "AIzaPOOL2")
            )
        )
    }

    @Test fun fatalLiveCodesFailFastAndUrlsNeverDoubleAppend() {
        assertTrue(LiveProtocol.isFatalClose(401, ""))
        assertTrue(LiveProtocol.isFatalClose(403, "denied"))
        assertTrue(LiveProtocol.isFatalClose(404, ""))
        assertTrue(LiveProtocol.isFatalClose(1007, "invalid setup"))
        assertFalse(LiveProtocol.isFatalClose(1006, "network drop"))
        assertFalse(LiveProtocol.isFatalClose(1012, "audio send failed"))

        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            FailoverPolicy.chatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/openai/")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            FailoverPolicy.chatCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions/")
        )
    }

    @Test fun supportsAqAndAizaGeminiKeysAndProviderPresets() {
        assertTrue(GeminiKeyResolver.isGeminiKey("AIzaSyD1234567890"))
        assertTrue(GeminiKeyResolver.isGeminiKey("AQ.Ab8RN6abcdef123456"))
        assertFalse(GeminiKeyResolver.isGeminiKey("gsk_1234567890"))
        assertFalse(GeminiKeyResolver.isGeminiKey("sk-or-v1-12345"))

        // AQ. key placed in Primary slot on a non-Gemini URL still activates Gemini Live
        assertEquals(
            "AQ.Ab8RN6testKey999",
            GeminiKeyResolver.resolve(
                dedicatedKey = "",
                primaryKey = " AQ.Ab8RN6testKey999 ",
                baseUrl = "https://api.groq.com/openai/v1",
                poolKeys = emptyList()
            )
        )

        val geminiPresetModels = Presets.all.filter { it.baseUrl.contains("generativelanguage.googleapis.com") }.map { it.model }
        val expectedGeminiModels = listOf(
            "gemini-helium",
            "gemma-4-26b-a4b-it",
            "gemma-4-31b-it",
            "gemini-3-flash-preview",
            "gemini-2.5-flash-lite",
            "gemini-robotics-er-2-preview"
        )
        val geminiProvider = FreeProviders.all.first { it.id == "gemini" }
        expectedGeminiModels.forEach { m ->
            assertTrue("$m missing from Presets", m in geminiPresetModels)
            assertTrue("$m missing from FreeProviders", geminiProvider.models.any { it.second == m })
            assertTrue("$m missing from visionModels", m in geminiProvider.visionModels)
        }
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-helium") < TierLaneSelector.plannerStrengthRank("gemini-4-hydrogen"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-4-hydrogen") < TierLaneSelector.plannerStrengthRank("gemini-3.8-flash"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-3.8-flash") < TierLaneSelector.plannerStrengthRank("gemini-3-flash-preview"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-3-flash-preview") < TierLaneSelector.plannerStrengthRank("gemini-3.6-flash"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-3.6-flash") < TierLaneSelector.plannerStrengthRank("gemini-robotics-er-2-preview"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-robotics-er-2-preview") < TierLaneSelector.plannerStrengthRank("gemini-3.5-flash-lite"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-3.5-flash-lite") < TierLaneSelector.plannerStrengthRank("gemini-3.1-flash-lite"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-3.1-flash-lite") < TierLaneSelector.plannerStrengthRank("gemini-2.5-flash-lite"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemini-2.5-flash-lite") < TierLaneSelector.plannerStrengthRank("gemma-4-31b-it"))
        assertTrue(TierLaneSelector.plannerStrengthRank("gemma-4-31b-it") < TierLaneSelector.plannerStrengthRank("gemma-4-26b-a4b-it"))
        assertEquals(3, TierLaneSelector.workerSpeedRank("gemini-robotics-er-2-preview"))
        assertEquals(1, TierLaneSelector.workerSpeedRank("gemini-3-flash-preview"))
        assertEquals(0, TierLaneSelector.workerSpeedRank("gemma-4-26b-a4b-it"))
        assertEquals("gemini-3.5-flash-lite", Presets.all.first().model)

        val groqModels = Presets.all.filter { it.baseUrl.contains("api.groq.com") }.map { it.model }
        assertTrue("qwen/qwen3.8-27b" in groqModels)
        assertTrue("meta-llama/llama-4-maverick-17b-128e-instruct" in groqModels)
        assertTrue("meta-llama/llama-4-scout-17b-16e-instruct" in groqModels)

        val orModels = Presets.all.filter { it.baseUrl.contains("openrouter.ai") }.map { it.model }
        assertTrue("openrouter/free" in orModels)
        assertTrue("google/gemma-4-31b-it:free" in orModels)
        assertTrue("google/gemma-4-26b-a4b-it:free" in orModels)
        assertTrue("nvidia/nemotron-3.5-super-vl:free" in orModels)
    }

    @Test fun multiProviderFailoverSamplingAndKeyRotationRules() {
        val lanes = ArrayList<ModelLane>()
        repeat(40) { i ->
            lanes.add(ModelLane("Gemini A #$i", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite", "AIzaG$i"))
            lanes.add(ModelLane("Gemini B #$i", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.8-flash", "AIzaG$i"))
        }
        repeat(11) { i ->
            lanes.add(ModelLane("Groq #$i", "https://api.groq.com/openai/v1", "qwen/qwen3.8-27b", "gsk_Q$i"))
        }
        repeat(10) { i ->
            lanes.add(ModelLane("OR #$i", "https://openrouter.ai/api/v1", "openrouter/free", "sk-or-O$i"))
        }

        val sample = FailoverPolicy.selectTestSample(lanes, maxKeys = 80)
        assertEquals(61, sample.size)
        assertEquals(40, sample.count { FailoverPolicy.providerKeyOf(it.baseUrl) == "gemini" })
        assertEquals(11, sample.count { FailoverPolicy.providerKeyOf(it.baseUrl) == "groq" })
        assertEquals(10, sample.count { FailoverPolicy.providerKeyOf(it.baseUrl) == "openrouter" })
        // First 3 entries must span all 3 providers (interleaved, never starving Groq/OpenRouter)
        assertEquals(
            setOf("gemini", "groq", "openrouter"),
            sample.take(3).map { FailoverPolicy.providerKeyOf(it.baseUrl) }.toSet()
        )

        assertTrue(FailoverPolicy.isKeyAuthError(401))
        assertTrue(FailoverPolicy.isKeyAuthError(403))
        assertFalse(FailoverPolicy.isKeyAuthError(429))
        assertTrue(FailoverPolicy.isModelMissingError(404))
        assertTrue(FailoverPolicy.isRateLimitError(429))

        assertTrue(LiveProtocol.isKeyRotatableClose(429, "quota exceeded"))
        assertTrue(LiveProtocol.isKeyRotatableClose(401, "invalid key"))
        assertTrue(LiveProtocol.isKeyRotatableClose(403, "permission denied"))
        assertTrue(LiveProtocol.isKeyRotatableClose(1008, "RESOURCE_EXHAUSTED"))
        assertFalse(LiveProtocol.isKeyRotatableClose(404, "model not found"))
        assertFalse(LiveProtocol.isKeyRotatableClose(1007, "invalid setup"))
    }

    @Test fun parsesMixedBulkKeysWithDuplicatesAndUnknownLines() {
        val raw = """
            AIzaSyGeminiOne123456
            AQ.Ab8RN6GeminiTwo12345
            AIzaSyGeminiOne123456
            gsk_groqKeyOne123456
            sk-or-v1-openRouterKey12345
            nvapi-nvidiaKey123456
            sambanova:sambaKey1234567
            badline
            tiny
        """.trimIndent()

        val result = BulkKeyParser.parse(raw)
        assertEquals(6, result.totalValid)
        assertEquals(2, result.byProvider["gemini"]?.size)
        assertEquals(1, result.byProvider["groq"]?.size)
        assertEquals(1, result.byProvider["openrouter"]?.size)
        assertEquals(1, result.byProvider["nvidia"]?.size)
        assertEquals(1, result.byProvider["sambanova"]?.size)
        assertEquals(1, result.duplicateCount)
        assertEquals(2, result.unrecognizedCount)
    }

    @Test fun browserAndWebViewPreferTouchGesture() {
        assertTrue(TapStrategy.isBrowserPackage("com.android.chrome"))
        assertTrue(TapStrategy.isBrowserPackage("com.brave.browser"))
        assertTrue(TapStrategy.isBrowserPackage("com.sec.android.app.sbrowser"))
        assertFalse(TapStrategy.isBrowserPackage("com.whatsapp"))
        assertTrue(TapStrategy.preferTouchGesture("com.android.chrome", insideWebView = false))
        assertTrue(TapStrategy.preferTouchGesture("com.example.shop", insideWebView = true))
        assertFalse(TapStrategy.preferTouchGesture("com.android.settings", insideWebView = false))
    }

    @Test fun banglaPhoneticTransliteratesChatWords() {
        assertEquals("আমি", BanglaPhonetic.transliterate("ami"))
        assertEquals("কেমন?", BanglaPhonetic.transliterate("kemon?"))
        assertEquals("ভালো", BanglaPhonetic.transliterate("valo"))
        assertEquals("ধন্যবাদ", BanglaPhonetic.transliterate("dhonnobad"))
        val cands = BanglaPhonetic.candidates("acho")
        assertTrue("আছো" in cands)
        assertTrue("acho" in cands)
    }

    @Test fun chatContextAnalyzerDetectsThreadAndBanglaVsEnglish() {
        val banglaThread = listOf(
            ScreenElement("e1", "text", "আসসালামু আলাইকুম", 250, 250, 40, 220, 460, 280),
            ScreenElement("e2", "text", "ওয়ালাইকুম সালাম, কেমন আছেন?", 760, 340, 520, 310, 960, 370),
            ScreenElement("e3", "text", "ভালো আছি। কালকে কি অফিসে আসবেন?", 300, 460, 40, 420, 620, 500),
            ScreenElement("e4", "input", "Message", 420, 910, 80, 880, 760, 940)
        )
        val bnDigest = ChatContextAnalyzer.extractThread(banglaThread)
        assertEquals(ChatLang.BANGLA, bnDigest.language)
        assertTrue(bnDigest.usesBanglaScript)
        assertEquals(ChatTone.FORMAL, bnDigest.tone)
        assertEquals(2, bnDigest.previousMessages.size)
        assertEquals(1, bnDigest.runningIncoming.size)
        assertTrue(bnDigest.runningIncoming[0].text.contains("অফিসে আসবেন"))
        assertTrue(ChatContextAnalyzer.toPromptBlock(bnDigest).contains("BANGLA"))

        val englishThread = listOf(
            ScreenElement("e1", "text", "Hey, are we still meeting today?", 280, 300, 40, 270, 580, 330),
            ScreenElement("e2", "text", "Yes! Let me know when you leave.", 760, 400, 500, 370, 960, 430),
            ScreenElement("e3", "text", "Just left home, see you in 15 mins", 300, 520, 40, 490, 600, 550),
            ScreenElement("e4", "input", "Type a message", 420, 910, 80, 880, 760, 940)
        )
        val enDigest = ChatContextAnalyzer.extractThread(englishThread)
        assertEquals(ChatLang.ENGLISH, enDigest.language)
        assertEquals(1, enDigest.runningIncoming.size)
        assertTrue(ChatContextAnalyzer.offlineFallbackReplies(enDigest).all { it.any { c -> c in 'a'..'z' } })

        val parsed = ChatContextAnalyzer.parseRepliesResponse("""["হ্যাঁ অবশ্যই আসব","কালকে ১১টায় থাকব","হয়তো একটু দেরি হতে পারে"]""")
        assertEquals(3, parsed.size)
        assertEquals("হ্যাঁ অবশ্যই আসব", parsed[0])
    }

    @Test fun floatingReplyStripStaysOnScreenWhenBarDraggedHigh() {
        val screenH = 2400
        val barH = 168
        val stripH = 180
        val gap = 24
        val margin = 72
        // Bar near bottom: strip appears above bar
        val lowBarY = FloatingStripPositioner.computeReplyStripY(screenH, 288, barH, stripH, gap, margin)
        assertEquals(288 + barH + gap, lowBarY)
        assertTrue(lowBarY + stripH <= screenH - margin)

        // Bar dragged near top: strip flips below bar instead of clipping off the top edge
        val highBarY = FloatingStripPositioner.computeReplyStripY(screenH, 2150, barH, stripH, gap, margin)
        assertTrue(highBarY < 2150)
        assertTrue(highBarY >= margin)
        assertTrue(highBarY + stripH <= screenH - margin)
    }

    @Test fun failedActionBlacklistBlocksByIdAndQuantizedCoordsAndClears() {
        val bl = FailedActionBlacklist()
        val tap = AgentAction("tap", x = 510, y = 415, targetId = "e7")
        val sameBucketTap = AgentAction("tap", x = 515, y = 410)
        val sameIdMoved = AgentAction("tap", x = 120, y = 800, targetId = "e7")
        val otherTap = AgentAction("tap", x = 800, y = 800, targetId = "e9")

        assertFalse(bl.isBlacklisted("pkg:sig1", tap))
        bl.recordFailure("pkg:sig1", tap, label = "Submit")

        assertTrue(bl.isBlacklisted("pkg:sig1", sameBucketTap))
        assertTrue(bl.isBlacklisted("pkg:sig1", sameIdMoved))
        assertFalse(bl.isBlacklisted("pkg:sig1", otherTap))
        assertFalse(bl.isBlacklisted("pkg:sig2", tap))

        val prompt = bl.promptBlock("pkg:sig1")
        assertTrue(prompt.contains("DO NOT REPEAT"))
        assertTrue(prompt.contains("Submit"))

        bl.clear()
        assertFalse(bl.isBlacklisted("pkg:sig1", tap))
        assertEquals("", bl.promptBlock("pkg:sig1"))
    }

    @Test fun loopGuardDetectsOscillationAndDoesNotResetOnScroll() {
        val guard = ActionLoopGuard(warnAfterStuck = 2, stopAfterStuck = 4)
        val tapA = AgentAction("tap", x = 500, y = 300, targetId = "e3")
        val scrollB = AgentAction("scroll_down")

        assertEquals(LoopVerdict.OK, guard.evaluate(tapA, "s1", lastStepNoChange = false))
        assertEquals(LoopVerdict.OK, guard.evaluate(scrollB, "s1", lastStepNoChange = true))
        assertEquals(LoopVerdict.OK, guard.evaluate(tapA, "s1", lastStepNoChange = true))
        val fourth = guard.evaluate(scrollB, "s1", lastStepNoChange = true)
        assertEquals(LoopVerdict.STOP_STUCK, fourth)
        assertTrue(guard.oscillationDetected)

        guard.reset()
        assertFalse(guard.oscillationDetected)
        assertEquals(LoopVerdict.OK, guard.evaluate(scrollB, "same", lastStepNoChange = true))
        assertEquals(LoopVerdict.OK, guard.evaluate(scrollB, "same", lastStepNoChange = true))
        assertEquals(LoopVerdict.WARN_SWITCH_STRATEGY, guard.evaluate(scrollB, "same", lastStepNoChange = true))
        assertEquals(LoopVerdict.OK, guard.evaluate(scrollB, "same", lastStepNoChange = true))
        assertEquals(LoopVerdict.STOP_STUCK, guard.evaluate(scrollB, "same", lastStepNoChange = true))
    }

    @Test fun actionReflectorDetectsStateAndScrollShifts() {
        val beforeToggle = listOf(
            ScreenElement("e1", "button", "Wi-Fi", 500, 300, 50, 260, 950, 340, state = "unchecked"),
            ScreenElement("e2", "text", "Settings", 500, 100, 50, 60, 950, 140)
        )
        val afterToggle = listOf(
            ScreenElement("e1", "button", "Wi-Fi", 500, 300, 50, 260, 950, 340, state = "checked"),
            ScreenElement("e2", "text", "Settings", 500, 100, 50, 60, 950, 140)
        )
        val toggleRes = ActionReflector.reflect(
            AgentAction("tap", targetId = "e1"), "com.android.settings", "com.android.settings",
            beforeToggle, afterToggle, executedOk = true
        )
        assertEquals(ReflectionVerdict.SMALL_CHANGE, toggleRes.verdict)

        val beforeScroll = listOf(
            ScreenElement("e1", "text", "Alpha item", 500, 200, 50, 180, 950, 220),
            ScreenElement("e2", "text", "Beta item", 500, 350, 50, 330, 950, 370)
        )
        val afterScroll = listOf(
            ScreenElement("e1", "text", "Alpha item", 500, 500, 50, 480, 950, 520),
            ScreenElement("e2", "text", "Beta item", 500, 650, 50, 630, 950, 670)
        )
        val scrollRes = ActionReflector.reflect(
            AgentAction("scroll_down"), "com.example.list", "com.example.list",
            beforeScroll, afterScroll, executedOk = true
        )
        assertEquals(ReflectionVerdict.SMALL_CHANGE, scrollRes.verdict)
    }

    @Test fun plannerResponseParserParsesSubgoalsAndVerifierResult() {
        val subgoals = PlannerResponseParser.parseSubgoals(
            """{"subgoals":["Open Chrome","Search weather in Dhaka","Read today forecast"]}"""
        )
        assertEquals(3, subgoals.size)
        assertEquals("Open Chrome", subgoals[0])
        assertEquals("Read today forecast", subgoals[2])

        val rejected = PlannerResponseParser.parseVerifier(
            """{"verified":false,"reason":"Search results not loaded yet","next_hint":"Tap the search submit key"}"""
        )
        assertNotNull(rejected)
        assertFalse(rejected!!.verified)
        assertEquals("Search results not loaded yet", rejected.reason)
        assertEquals("Tap the search submit key", rejected.nextHint)

        val accepted = PlannerResponseParser.parseVerifier("""{"verified":true,"reason":"Message sent"}""")
        assertNotNull(accepted)
        assertTrue(accepted!!.verified)
    }

    @Test fun tierLaneSelectorSeparatesPlannerAndWorkerAndGuardsVision() {
        val textOnly = ModelLane("FreeAI", "https://www.freeai.com/api/v1", "nemotron-3.5-lightning-free", "k1", vision = false, priority = 20)
        val fastVision = ModelLane("Gemini Lite", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite", "k2", vision = true, priority = 5)
        val strongVision = ModelLane("Gemini 4", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen", "k3", vision = true, priority = 5)
        val all = listOf(textOnly, fastVision, strongVision)

        val plannerOrder = TierLaneSelector.selectPlannerLanes(all, strictVision = true)
        assertEquals("gemini-4-hydrogen", plannerOrder.first().model)
        assertTrue(plannerOrder.none { !it.vision })

        val workerOrder = TierLaneSelector.selectWorkerLanes(all, requireVision = true, strictVision = true)
        assertEquals("gemini-4-hydrogen", workerOrder.first().model)
        assertEquals("gemini-3.5-flash-lite", workerOrder[1].model)
        assertTrue(workerOrder.none { !it.vision })

        val pinnedPlanner = TierLaneSelector.selectPlannerLanes(all, preferredModel = "gemini-3.5-flash-lite", strictVision = true)
        assertEquals("gemini-3.5-flash-lite", pinnedPlanner.first().model)
    }

    @Test fun hybridTreePolicyAndObserveThoughtParsing() {
        assertTrue(TreePolicy.isContentDependentPackage("com.android.chrome"))
        assertTrue(TreePolicy.isContentDependentPackage("com.whatsapp"))
        assertFalse(TreePolicy.isContentDependentPackage("com.android.settings"))

        // Tree-first: rich tree stays fast (no screenshot) even on first step or social/content apps
        assertFalse(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 0, isStuck = false, firstStep = true))
        assertFalse(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 0, isStuck = false, contentApp = true))
        assertTrue(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 0, isStuck = false, verifyingDone = true))
        assertFalse(TreePolicy.shouldCaptureScreenshot(richTree = true, explicitRequested = false, consecutiveNoChange = 0, isStuck = false))

        val parsed = ActionParser.parse("""{"observe":"Chrome URL bar is visible","thought":"Focus bar first","action":"tap","id":"e4"}""")
        assertNotNull(parsed)
        assertEquals("Chrome URL bar is visible", parsed!!.observe)
        assertEquals("Focus bar first", parsed.thought)
        assertEquals("e4", parsed.targetId)
    }

    @Test fun actionBatchParserSupportsNextStepsAndStepsArrayWithCap() {
        val withNext = ActionParser.parseBatch(
            """{"action":"tap","id":"e4","reason":"Search box","next_steps":[{"action":"type","id":"e4","text":"weather","reason":"Type"},{"action":"enter","reason":"Submit"},{"action":"wait","reason":"Extra ignored"}]}""",
            maxSteps = 3
        )
        assertEquals(3, withNext.size)
        assertEquals("tap", withNext[0].action)
        assertEquals("type", withNext[1].action)
        assertEquals("weather", withNext[1].text)
        assertEquals("enter", withNext[2].action)

        val withSteps = ActionParser.parseBatch(
            """{"steps":[{"action":"tap","id":"e1"},{"action":"type","id":"e1","text":"hi"}]}""",
            maxSteps = 3
        )
        assertEquals(2, withSteps.size)
        assertEquals("tap", withSteps[0].action)
        assertEquals("hi", withSteps[1].text)

        val single = ActionParser.parseBatch("""{"action":"scroll_down"}""", maxSteps = 3)
        assertEquals(1, single.size)
        assertEquals("scroll_down", single[0].action)
    }

    @Test fun batchSafetyGuardAbortsOnChangeSensitivitySteeringAndScroll() {
        val tap = AgentAction("tap", x = 500, y = 200, targetId = "e1")
        val type = AgentAction("type", x = 500, y = 200, targetId = "e1", text = "cricket")
        val enter = AgentAction("enter")
        val scroll = AgentAction("scroll_down")
        val done = AgentAction("done")
        val sensitiveTap = AgentAction("tap", x = 500, y = 700, sensitive = true)

        // Safe chains
        assertTrue(BatchSafetyGuard.canChainNext(tap, type, prevOk = true, screenChanged = true, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
        assertTrue(BatchSafetyGuard.canChainNext(type, enter, prevOk = true, screenChanged = true, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
        assertTrue(BatchSafetyGuard.canChainNext(tap, tap, prevOk = true, screenChanged = false, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))

        // Unsafe chains must abort
        assertFalse(BatchSafetyGuard.canChainNext(tap, tap, prevOk = true, screenChanged = true, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
        assertFalse(BatchSafetyGuard.canChainNext(tap, type, prevOk = true, screenChanged = true, pkgChanged = true, prevNeedsGate = false, nextNeedsGate = false))
        assertFalse(BatchSafetyGuard.canChainNext(tap, type, prevOk = false, screenChanged = false, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
        assertFalse(BatchSafetyGuard.canChainNext(tap, type, prevOk = true, screenChanged = false, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false, steeringPending = true))
        assertFalse(BatchSafetyGuard.canChainNext(tap, sensitiveTap, prevOk = true, screenChanged = false, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
        assertFalse(BatchSafetyGuard.canChainNext(tap, type, prevOk = true, screenChanged = false, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = true))
        assertFalse(BatchSafetyGuard.canChainNext(scroll, tap, prevOk = true, screenChanged = true, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
        assertFalse(BatchSafetyGuard.canChainNext(type, done, prevOk = true, screenChanged = false, pkgChanged = false, prevNeedsGate = false, nextNeedsGate = false))
    }

    @Test fun liveVisionGovernorThrottlesAndProtocolExposesSteeringAndVision() {
        val gov = LiveVisionGovernor(minIntervalMs = 2500L)
        assertFalse(gov.shouldSend(enabled = false, isLiveActive = true, forceUserRequest = true, nowMs = 5000L))
        assertFalse(gov.shouldSend(enabled = true, isLiveActive = false, forceUserRequest = true, nowMs = 5000L))

        assertTrue(gov.shouldSend(enabled = true, isLiveActive = true, forceUserRequest = false, nowMs = 5000L))
        gov.markSent(5000L)
        assertFalse(gov.shouldSend(enabled = true, isLiveActive = true, forceUserRequest = false, nowMs = 6200L))
        assertTrue(gov.shouldSend(enabled = true, isLiveActive = true, forceUserRequest = true, nowMs = 6200L))
        assertTrue(gov.shouldSend(enabled = true, isLiveActive = true, forceUserRequest = false, nowMs = 7600L))

        val setup = LiveProtocol.setupJson("gemini-4-live", minimal = false)
        assertTrue(setup.contains("steer_phone_task"))
        assertTrue(setup.contains("look_at_screen"))
        val minSetup = LiveProtocol.setupJson("gemini-4-live", minimal = true)
        assertFalse(minSetup.contains("steer_phone_task"))

        val video = LiveProtocol.videoJson("AAAA")
        assertTrue(video.contains("\"mimeType\":\"image/jpeg\""))
        assertTrue(video.contains("\"data\":\"AAAA\""))
    }

    @Test fun macroRecorderSkipsNoChangeCutsDetoursAndPreservesTaint() {
        val rec = MacroRecorder("ভিডিও সার্চ করো")
        // Valid first tap on home -> search
        assertEquals(0, rec.record(
            AgentAction("tap", 900, 80), "com.example.app", "Search", "btn_search",
            gatedOrSensitive = false, ok = true, noChange = false,
            beforeScreenSig = "home|tabs", afterScreenSig = "search|box", afterPkg = "com.example.app"
        ))
        // Dead click (NO_CHANGE) must be skipped completely
        assertEquals(0, rec.record(
            AgentAction("tap", 100, 100), "com.example.app", "Empty", "",
            gatedOrSensitive = false, ok = true, noChange = true,
            beforeScreenSig = "search|box", afterScreenSig = "search|box", afterPkg = "com.example.app"
        ))
        // Wrong tap detour: search -> ad -> ad_detail -> back to search
        rec.record(
            AgentAction("tap", 500, 400), "com.example.app", "WrongAd", "ad_card",
            gatedOrSensitive = false, ok = true, noChange = false,
            beforeScreenSig = "search|box", afterScreenSig = "ad|promo", afterPkg = "com.example.app"
        )
        rec.record(
            AgentAction("tap", 500, 600), "com.example.app", "AdDetails", "ad_more",
            gatedOrSensitive = false, ok = true, noChange = false,
            beforeScreenSig = "ad|promo", afterScreenSig = "ad|details", afterPkg = "com.example.app"
        )
        val pruned = rec.record(
            AgentAction("back"), "com.example.app", "", "",
            gatedOrSensitive = false, ok = true, noChange = false,
            beforeScreenSig = "ad|details", afterScreenSig = "search|box", afterPkg = "com.example.app"
        )
        assertEquals(2, pruned)
        // Correct tap after returning to search
        rec.record(
            AgentAction("tap", 400, 300), "com.example.app", "Result", "item_ok",
            gatedOrSensitive = false, ok = true, noChange = false,
            beforeScreenSig = "search|box", afterScreenSig = "player|video", afterPkg = "com.example.app"
        )
        val saved = rec.buildIfSafe(1200L)
        assertNotNull(saved)
        assertEquals(2, saved!!.steps.size)
        assertEquals("Search", saved.steps[0].targetLabel)
        assertEquals("Result", saved.steps[1].targetLabel)

        // Sensitive step with NO_CHANGE still taints the entire macro
        val tainted = MacroRecorder("নিরাপদ নয়")
        tainted.record(AgentAction("tap", 100, 100), "com.example.app", "Open", "", false, true)
        tainted.record(AgentAction("tap", 200, 200), "com.example.app", "Confirm", "", true, true, noChange = true)
        tainted.record(AgentAction("scroll_down"), "com.example.app", "", "", false, true)
        assertNull(tainted.buildIfSafe(500L))

        // Transitioning into a sensitive finance app also taints the macro
        val bankRedirect = MacroRecorder("পেমেন্ট খোলো")
        bankRedirect.record(
            AgentAction("tap", 300, 300), "com.example.shop", "Pay", "",
            gatedOrSensitive = false, ok = true, noChange = false,
            beforeScreenSig = "checkout", afterScreenSig = "pin", afterPkg = "com.bKash.customerapp"
        )
        bankRedirect.record(AgentAction("scroll_down"), "com.example.shop", "", "", false, true)
        assertNull(bankRedirect.buildIfSafe(400L))

        // Back-pruned trace that temporarily exceeded 15 steps still saves if final clean count <= 15
        val longWithDetour = MacroRecorder("লম্বা পরিষ্কার কাজ")
        repeat(14) { i ->
            longWithDetour.record(
                AgentAction("tap", 100 + i, 200), "com.example.app", "Step$i", "s$i",
                gatedOrSensitive = false, ok = true, noChange = false,
                beforeScreenSig = "scr_$i", afterScreenSig = "scr_${i + 1}", afterPkg = "com.example.app"
            )
        }
        // Add a 2-step detour (total temporarily 16 > 15) then Back to scr_14
        longWithDetour.record(
            AgentAction("tap", 500, 500), "com.example.app", "Detour1", "d1",
            false, true, false, "scr_14", "detour_a", "com.example.app"
        )
        longWithDetour.record(
            AgentAction("tap", 500, 600), "com.example.app", "Detour2", "d2",
            false, true, false, "detour_a", "detour_b", "com.example.app"
        )
        assertEquals(2, longWithDetour.record(
            AgentAction("back"), "com.example.app", "", "",
            false, true, false, "detour_b", "scr_14", "com.example.app"
        ))
        assertEquals(14, longWithDetour.stepCount())
        assertNotNull(longWithDetour.buildIfSafe(2000L))
    }

    @Test fun pendingSpotBufferPrunesDetoursAndIgnoresUnsafeSpots() {
        val buf = PendingSpotBuffer()
        buf.recordCandidate(PendingLearnedSpot("com.example.app", "Search", 900, 80, "btn_search", "home|tabs"))
        // Unsafe / invalid candidates ignored
        buf.recordCandidate(PendingLearnedSpot("com.farid.divepilot", "Start", 500, 500, "", "main"))
        buf.recordCandidate(PendingLearnedSpot("com.example.app", "OTP 123456", 500, 500, "", "login"))
        buf.recordCandidate(PendingLearnedSpot("com.example.app", "OutOfBounds", 1200, 500, "", "home|tabs"))
        assertEquals(1, buf.size())

        // Wrong detour on search -> ad -> back to search
        buf.recordCandidate(PendingLearnedSpot("com.example.app", "WrongAd", 500, 400, "ad", "search|box"))
        buf.recordCandidate(PendingLearnedSpot("com.example.app", "AdDetails", 500, 600, "ad2", "ad|promo"))
        assertEquals(3, buf.size())

        assertEquals(2, buf.pruneBackTo("search|box", "com.example.app"))
        assertEquals(1, buf.size())
        assertEquals("Search", buf.items()[0].label)

        // Different screen with no match leaves buffer untouched
        assertEquals(0, buf.pruneBackTo("unknown|screen", "com.example.app"))
        assertEquals(1, buf.size())

        // Clear removes everything (e.g., cancelled/failed task)
        buf.clear()
        assertEquals(0, buf.size())
    }

    @Test fun pointerMotionComputesSmoothDurationArcAndBezier() {
        assertEquals(150L, PointerMotion.durationMs(0f, 3f))
        val midDur = PointerMotion.durationMs(900f, 3f) // 300dp -> ~234ms
        assertTrue(midDur in 180L..290L)
        assertEquals(300L, PointerMotion.durationMs(5000f, 3f))

        assertEquals(0f, PointerMotion.easeOutCubic(0f))
        assertEquals(1f, PointerMotion.easeOutCubic(1f))
        assertTrue(PointerMotion.easeOutCubic(0.5f) > 0.5f)

        val (cx, cy) = PointerMotion.controlPoint(100f, 200f, 700f, 200f, 3f)
        assertEquals(400f, cx, 0.5f)
        assertTrue(cy != 200f) // subtle curve perpendicular to horizontal line

        val start = PointerMotion.quadBezier(100f, 200f, cx, cy, 700f, 200f, 0f)
        val end = PointerMotion.quadBezier(100f, 200f, cx, cy, 700f, 200f, 1f)
        assertEquals(100f, start.first, 0.5f)
        assertEquals(200f, start.second, 0.5f)
        assertEquals(700f, end.first, 0.5f)
        assertEquals(200f, end.second, 0.5f)
    }

    @Test fun zoomCropAndTinyOcrHelpersWork() {
        val crop = ZoomCropHelper.computeCropRect(cxNorm = 500, cyNorm = 500, imgW = 1080, imgH = 2400, halfSpanNorm = 150)
        assertNotNull(crop)
        val mappedCenter = ZoomCropHelper.mapCropPointToScreen(crop!!, 500, 500, 1080, 2400)
        assertTrue(kotlin.math.abs(mappedCenter.first - 500) <= 2)
        assertTrue(kotlin.math.abs(mappedCenter.second - 500) <= 2)

        val edgeCrop = ZoomCropHelper.computeCropRect(cxNorm = 20, cyNorm = 990, imgW = 1080, imgH = 2400, halfSpanNorm = 160)
        assertNotNull(edgeCrop)
        assertEquals(0, edgeCrop!!.left)
        assertEquals(2400, edgeCrop.top + edgeCrop.height)

        val tinyButtons = (1..6).map { i ->
            ScreenElement("e$i", "button", "Icon$i", i * 100, 100, i * 100 - 20, 85, i * 100 + 20, 115)
        }
        assertTrue(ZoomCropHelper.isDenseOrTinyScreen(tinyButtons))
        assertFalse(ZoomCropHelper.isDenseOrTinyScreen(tinyButtons.take(2)))

        // Compact OCR keeps tiny 8x8 icon labels like "+" and "×"
        val ocrLines = listOf(
            OcrLine("+", 100, 100, 108, 108),
            OcrLine("×", 200, 100, 208, 108),
            OcrLine(".", 300, 100, 302, 102)
        )
        val mapped = OcrBoxMapper.mapLines(ocrLines, imageWidth = 1000, imageHeight = 1000)
        assertEquals(2, mapped.size)
        assertEquals("+", mapped[0].label)
        assertEquals("×", mapped[1].label)
    }

    @Test fun listBatchSafetyAndSmallChangeChainingWork() {
        val add1 = AgentAction("tap", x = 820, y = 260, targetId = "e1")
        val add2 = AgentAction("tap", x = 820, y = 420, targetId = "e2")
        val dup1 = AgentAction("tap", x = 820, y = 260, targetId = "e1")

        // Distinct list taps allowed when only an in-place button state toggled (SMALL_CHANGE)
        assertTrue(BatchSafetyGuard.canChainNext(
            add1, add2, prevOk = true, screenChanged = true, pkgChanged = false,
            prevNeedsGate = false, nextNeedsGate = false, smallLayoutChangeOnly = true
        ))
        // Blocked for full layout change or duplicate ID
        assertFalse(BatchSafetyGuard.canChainNext(
            add1, add2, prevOk = true, screenChanged = true, pkgChanged = false,
            prevNeedsGate = false, nextNeedsGate = false, smallLayoutChangeOnly = false
        ))
        assertFalse(BatchSafetyGuard.canChainNext(
            add1, dup1, prevOk = true, screenChanged = true, pkgChanged = false,
            prevNeedsGate = false, nextNeedsGate = false, smallLayoutChangeOnly = true
        ))

        val original = listOf(
            ScreenElement("e1", "button", "Add Friend", 820, 260, 700, 230, 940, 290, "btn_add"),
            ScreenElement("e2", "button", "Add Friend", 820, 420, 700, 390, 940, 450, "btn_add")
        )
        val liveAfterAdd1 = listOf(
            ScreenElement("e1", "button", "Requested", 820, 260, 700, 230, 940, 290, "btn_cancel"),
            ScreenElement("e2", "button", "Add Friend", 820, 425, 700, 395, 940, 455, "btn_add")
        )
        assertTrue(ListBatchSafety.isTargetStillAnchored(add1, add2, original, liveAfterAdd1))
        assertFalse(ListBatchSafety.isTargetStillAnchored(add1, dup1, original, liveAfterAdd1))

        val liveAfterScroll = listOf(
            ScreenElement("e2", "button", "Add Friend", 820, 700, 700, 670, 940, 730, "btn_add")
        )
        assertFalse(ListBatchSafety.isTargetStillAnchored(add1, add2, original, liveAfterScroll))
    }

    @Test fun skillPackCodecResolvesUrlsEnforcesPrivacyAndRoundTrips() {
        assertEquals(
            "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/divepilot-skills.json",
            SkillPackCodec.resolvePackUrl("farid/divepilot-skills")
        )
        assertEquals(
            "https://raw.githubusercontent.com/faridahmed6682-bussiness/divepilot-skills/main/skills/divepilot-skills.json",
            SkillPackCodec.resolvePackUrl("https://github.com/faridahmed6682-bussiness/divepilot-skills")
        )
        assertEquals(
            "https://raw.githubusercontent.com/faridahmed6682-bussiness/divepilot-skills/main/skills/divepilot-skills.json",
            SkillPackCodec.resolvePackUrl("https://github.com/faridahmed6682-bussiness/divepilot-skills.git")
        )
        assertEquals(
            "https://raw.githubusercontent.com/faridahmed6682-bussiness/divepilot-skills/main/skills/01_universal_core.json",
            SkillPackCodec.resolvePackUrl("https://github.com/faridahmed6682-bussiness/divepilot-skills/blob/main/skills/01_universal_core.json")
        )
        assertEquals(
            "https://example.com/skills.json",
            SkillPackCodec.resolvePackUrl("https://example.com/skills.json")
        )
        assertNull(SkillPackCodec.resolvePackUrl("http://insecure.example.com/skills.json"))
        assertNull(SkillPackCodec.resolvePackUrl("not a url"))

        val rules = listOf(
            SkillRule("sk_1", "com.facebook.katana", listOf("friend", "people"), "After searching, tap People tab first.", "custom", 2, true, 100L),
            SkillRule("sk_2", "*", listOf("popup", "close"), "Dismiss promo popups using Not now or Skip.", "remote", 1, true, 90L)
        )
        val decoded = SkillPackCodec.decode(SkillPackCodec.encode(rules))
        assertEquals(2, decoded.size)
        assertEquals("com.facebook.katana", decoded[0].pkgPrefix)
        assertEquals("custom", decoded[0].source)
        assertTrue(decoded[0].intentTags.contains("people"))

        // Top-level array format works and sensitive rules are rejected
        val rawArr = """[
            {"pkg":"com.instagram.android","tags":["follow"],"rule":"Tap Accounts tab after search before following."},
            {"pkg":"*","rule":"Enter your password 123456 on login."},
            {"pkg":"*","rule":"Send OTP code to user@example.com."}
        ]"""
        val parsed = SkillPackCodec.decode(rawArr, defaultSource = "remote")
        assertEquals(1, parsed.size)
        assertEquals("com.instagram.android", parsed[0].pkgPrefix)
    }

    @Test fun skillRetrieverSelectsTopRelevantRulesAcrossApps() {
        val pool = listOf(
            SkillRule("1", "com.other.app", listOf("friend"), "Other app rule that must be ignored.", "custom", 5),
            SkillRule("2", "*", listOf("popup"), "Close blocking promo modals.", "remote", 1),
            SkillRule("3", "com.facebook.katana", listOf("reels", "video"), "Open Reels tab for short videos.", "remote", 1),
            SkillRule("4", "com.facebook.katana", listOf("people", "ফ্রেন্ড"), "Search name then open People tab and tap Add Friend.", "learned", 3),
            SkillRule("5", "com.facebook.katana", listOf("friend", "people"), "Always prefer direct list Add Friend taps.", "custom", 1)
        )
        val picked = SkillRetriever.selectForPrompt(pool, "com.facebook.katana", "১০ জনকে ফ্রেন্ড রিকোয়েস্ট পাঠাও", maxRules = 3)
        assertEquals(3, picked.size)
        assertTrue(picked.none { it.pkgPrefix == "com.other.app" })
        val bnTokens = SkillRetriever.tokenize("১০ জনকে ফ্রেন্ড রিকোয়েস্ট পাঠাও")
        assertTrue(bnTokens.contains("ফ্রেন্ড"))
        assertTrue(bnTokens.contains("রিকোয়েস্ট"))
        // Facebook rule matching Bengali goal keyword ("ফ্রেন্ড") ranks first, followed by custom Facebook rule
        assertEquals("4", picked[0].id)
        assertEquals("5", picked[1].id)
    }

    @Test fun skillLearnerAndUniversalCoreWork() {
        val steps = listOf(
            MacroStep("tap", 900, 80, targetLabel = "Search", pkg = "com.example.social"),
            MacroStep("type", 500, 90, text = "Nusrat", pkg = "com.example.social"),
            MacroStep("enter", pkg = "com.example.social"),
            MacroStep("tap", 300, 170, targetLabel = "People", pkg = "com.example.social"),
            MacroStep("tap", 820, 320, targetLabel = "Add Friend", pkg = "com.example.social")
        )
        val learned = SkillLearner.extractFromCleanSteps(steps, "নুসরাত ফ্রেন্ড রিকোয়েস্ট পাঠাও")
        assertEquals(1, learned.size)
        assertEquals("com.example.social", learned[0].pkgPrefix)
        assertTrue(learned[0].rule.contains("People"))

        // Without a search/type step, nothing speculative is learned
        assertTrue(SkillLearner.extractFromCleanSteps(steps.drop(3), "Add friend").isEmpty())

        val fbPrompt = AppSkillRegistry.promptFor("com.facebook.katana", isStuck = false, goal = "ফ্রেন্ড রিকোয়েস্ট পাঠাও")
        assertTrue(fbPrompt.contains("Core workflow:"))
        assertTrue(fbPrompt.contains("People"))
        assertTrue(fbPrompt.contains("Add Friend"))
        assertTrue(fbPrompt.contains("Nusrat"))
    }

    @Test fun skillPrivacyWholeWordAndMultiPackManifestWork() {
        // Normal English words containing "pin" substring are now allowed
        assertTrue(SkillPrivacy.isSafeRule("After typing a name, tap People before tapping Add Friend."))
        assertTrue(SkillPrivacy.isSafeRule("Avoid swiping past the shopping cart button while skipping ads."))
        assertTrue(SkillPrivacy.isSafeRule("Keep pinned chats at the top when checking messages."))

        // Genuine secrets remain strictly blocked in English and Bengali
        assertFalse(SkillPrivacy.isSafeRule("Enter your password on the login screen."))
        assertFalse(SkillPrivacy.isSafeRule("Read the OTP code from SMS."))
        assertFalse(SkillPrivacy.isSafeRule("Type the 4-digit PIN to continue."))
        assertFalse(SkillPrivacy.isSafeRule("Paste your api key inside settings."))
        assertFalse(SkillPrivacy.isSafeRule("এখানে পিন নম্বর লিখে দিন।"))
        assertFalse(SkillPrivacy.isSafeRule("এসএমএস থেকে ওটিপি নিন।"))
        assertFalse(SkillPrivacy.isSafeRule("লগইনে পাসওয়ার্ড দিন।"))
        assertFalse(SkillPrivacy.isSafeRule("Call 123456 now for help."))
        assertFalse(SkillPrivacy.isSafeRule("Contact user@example.com for access."))

        // Raised limits for 30,000+ skill packs
        assertEquals(10 * 1024 * 1024, SkillPackStore.MAX_PACK_BYTES)
        assertEquals(30 * 1024 * 1024, SkillPackStore.MAX_TOTAL_BYTES)
        assertEquals(35_000, SkillPackStore.MAX_REMOTE_RULES)

        // Multi-pack comma/newline URL parsing (HTTPS only)
        val urls = SkillPackCodec.resolvePackUrls(
            "farid/divepilot-skills, https://example.com/social.json\nhttp://bad.example.com/x.json; farid/divepilot-skills"
        )
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/divepilot-skills.json",
                "https://example.com/social.json"
            ),
            urls
        )

        // Manifest expansion resolves safe relative HTTPS paths and drops http/traversal
        val manifest = """{"packs":["01_universal.json","https://cdn.example.com/video.json","http://insecure.example.com/a.json","../secret.json"]}"""
        val expanded = SkillPackCodec.decodeManifestPackUrls(
            manifest,
            "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/divepilot-skills.json"
        )
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/01_universal.json",
                "https://cdn.example.com/video.json"
            ),
            expanded
        )
    }

    @Test fun skillManifestAndOnDemandRouterWork() {
        val baseUrl = "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/divepilot-skills.json"
        val rawManifest = """{
            "core": ["01_universal_core.json"],
            "packs": [
                "01_universal_core.json",
                "02_social_networking.json",
                "03_short_video_streaming.json",
                "06_ecommerce_shopping.json",
                "15_bangladesh_south_asia_apps.json"
            ],
            "routes": {
                "com.custom.social": ["02_social_networking.json"],
                "com.insecure.app": "http://bad.example.com/x.json"
            }
        }"""
        val manifest = SkillPackCodec.decodeManifest(rawManifest, baseUrl)!!
        assertEquals(listOf("https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/01_universal_core.json"), manifest.coreUrls)
        assertEquals(5, manifest.allPackUrls.size)
        assertEquals(1, manifest.routes.size) // insecure http route dropped

        // Simulate core pack already cached locally
        val withCoreLoaded = manifest.copy(loadedUrls = manifest.coreUrls.toSet())

        // Explicit route match
        assertEquals(
            listOf("https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/02_social_networking.json"),
            AppPackRouter.selectPacksForApp(withCoreLoaded, "com.custom.social")
        )
        // Category fallback match for Facebook & YouTube & Daraz
        assertEquals(
            listOf("https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/02_social_networking.json"),
            AppPackRouter.selectPacksForApp(withCoreLoaded, "com.facebook.katana", "ফ্রেন্ড রিকোয়েস্ট")
        )
        assertEquals(
            listOf("https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/03_short_video_streaming.json"),
            AppPackRouter.selectPacksForApp(withCoreLoaded, "com.google.android.youtube")
        )
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/06_ecommerce_shopping.json",
                "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/15_bangladesh_south_asia_apps.json"
            ),
            AppPackRouter.selectPacksForApp(withCoreLoaded, "com.daraz.android")
        )
        // Already loaded pack is not re-requested
        val withFbLoaded = withCoreLoaded.copy(
            loadedUrls = withCoreLoaded.loadedUrls + "https://raw.githubusercontent.com/farid/divepilot-skills/main/skills/02_social_networking.json"
        )
        assertTrue(AppPackRouter.selectPacksForApp(withFbLoaded, "com.facebook.katana").isEmpty())

        // Round-trip encode/decode preserves loaded URLs & routes
        val reloaded = SkillPackCodec.decodeManifest(SkillPackCodec.encodeManifest(withFbLoaded), baseUrl)!!
        assertEquals(withFbLoaded.loadedUrls, reloaded.loadedUrls)
        assertEquals(withFbLoaded.routes, reloaded.routes)
        assertEquals(withFbLoaded.allPackUrls, reloaded.allPackUrls)
    }
}

class AccuracyUpgradesTest {
    @Test fun taskGoalCounterParsesBengaliEnglishAndIgnoresTimesOrMoney() {
        val followBn = TaskGoalCounterParser.parse("৫ জনকে ফলো করো")
        assertNotNull(followBn)
        assertEquals(5, followBn!!.targetCount)
        assertEquals(CounterActionKind.FOLLOW, followBn.kind)

        val likeEn = TaskGoalCounterParser.parse("like 3 posts in facebook")
        assertNotNull(likeEn)
        assertEquals(3, likeEn!!.targetCount)
        assertEquals(CounterActionKind.LIKE, likeEn.kind)

        val wordBn = TaskGoalCounterParser.parse("তিনজনকে ফ্রেন্ড রিকোয়েস্ট পাঠাও")
        assertNotNull(wordBn)
        assertEquals(3, wordBn!!.targetCount)
        assertEquals(CounterActionKind.ADD_FRIEND, wordBn.kind)

        val possessiveBn = TaskGoalCounterParser.parse("৫ জনের পোস্টে লাইক দাও")
        assertNotNull(possessiveBn)
        assertEquals(5, possessiveBn!!.targetCount)
        assertEquals(CounterActionKind.LIKE, possessiveBn.kind)

        // Must ignore non-repetition numbers (alarms, timers, money, single opens)
        assertNull(TaskGoalCounterParser.parse("set alarm 7:30 am"))
        assertNull(TaskGoalCounterParser.parse("5 মিনিট timer"))
        assertNull(TaskGoalCounterParser.parse("৫০০ টাকা রিচার্জ করো"))
        assertNull(TaskGoalCounterParser.parse("YouTube খুলে ১টা গান চালাও"))
    }

    @Test fun taskProgressCounterTracksDeduplicatesRestoresAndGuardsDone() {
        val counter = TaskProgressCounter.fromGoal("follow 3 people")
        assertTrue(counter.isTracking)
        assertFalse(counter.isComplete)

        // Search, scroll, or opening a profile ("Alice") must NOT prematurely increment counter
        assertFalse(counter.recordAttempt(AgentAction("tap", 900, 80, reason = "Search"), true, false, "Search", screenSig = "s1"))
        assertFalse(counter.recordAttempt(AgentAction("tap", 400, 300, reason = "Open Alice profile to follow"), true, false, "Alice", screenSig = "s1"))
        assertFalse(counter.recordAttempt(AgentAction("scroll_down"), true, false, "", screenSig = "s1"))

        // Successful Follow taps increment cleanly (and duplicate on same card/sig doesn't double-count)
        assertTrue(counter.recordAttempt(AgentAction("tap", 800, 300, reason = "Follow Alice"), true, false, "Follow", "Alice", "s1"))
        assertFalse(counter.recordAttempt(AgentAction("tap", 800, 300, reason = "Follow Alice"), true, false, "Follow", "Alice", "s1"))
        assertEquals(1, counter.completed)

        // NO_CHANGE must NOT count
        assertFalse(counter.recordAttempt(AgentAction("tap", 800, 500, reason = "Follow Bob"), true, true, "Follow", "Bob", "s1"))
        assertEquals(1, counter.completed)

        // Premature done must be rejected while remaining > 0
        assertTrue(counter.shouldRejectPrematureDone())
        assertTrue(counter.promptBlock().contains("1/3"))

        // Finish remaining 2
        assertTrue(counter.recordAttempt(AgentAction("tap", 800, 500, reason = "Follow Bob"), true, false, "Follow", "Bob", "s1"))
        assertTrue(counter.recordAttempt(AgentAction("tap", 800, 700, reason = "Follow Carol"), true, false, "Follow", "Carol", "s2"))
        assertTrue(counter.isComplete)
        assertFalse(counter.shouldRejectPrematureDone())
        assertTrue(counter.promptBlock().contains("COMPLETE"))

        // Checkpoint history restore works across pauses
        val resumed = TaskProgressCounter.fromGoal("follow 3 people")
        resumed.restoreFromHistory(listOf("tap Follow Alice -> ok", "[Counter: 2/3]"))
        assertEquals(2, resumed.completed)
        assertEquals(1, resumed.remaining)
    }

    @Test fun inputAndKeyboardPolicyDetectsObscuredTapsAndStaleText() {
        // Button hidden behind open soft keyboard -> must trigger dismiss
        assertTrue(
            InputAndKeyboardPolicy.needsKeyboardDismissForTap(
                tapX = 500,
                tapY = 820,
                keyboardVisible = true,
                keyboardTopNorm = 600,
                reason = "Next button",
                targetLabel = "Next"
            )
        )
        // Above keyboard -> safe to tap directly
        assertFalse(
            InputAndKeyboardPolicy.needsKeyboardDismissForTap(
                tapX = 500,
                tapY = 300,
                keyboardVisible = true,
                keyboardTopNorm = 600,
                reason = "Search result"
            )
        )
        // Explicit IME key -> do not dismiss keyboard
        assertFalse(
            InputAndKeyboardPolicy.needsKeyboardDismissForTap(
                tapX = 900,
                tapY = 920,
                keyboardVisible = true,
                keyboardTopNorm = 600,
                reason = "keyboard enter key",
                targetId = "ime_enter"
            )
        )

        // Verification of cleared & replaced input text vs un-cleared append
        assertTrue(InputAndKeyboardPolicy.verifyTypedTextMatches("cricket highlights", "old query", "cricket highlights"))
        assertFalse(InputAndKeyboardPolicy.verifyTypedTextMatches("cricket", "old query", "old querycricket"))
        assertFalse(InputAndKeyboardPolicy.verifyTypedTextMatches("cricket", "old query", "cricketold query"))
        assertFalse(InputAndKeyboardPolicy.verifyTypedTextMatches("cricket", "", ""))
    }

    @Test fun smartBoundRetryPrefersNestedChildrenAvoidsExternalButtonsAndNudgesUnmarked() {
        val card = ScreenElement("e1", "text", "Video card", 500, 400, 80, 300, 920, 500)
        val playChild = ScreenElement("e2", "button", "Play", 220, 400, 120, 340, 320, 460)
        val unrelatedNext = ScreenElement("e3", "button", "Next", 850, 400, 780, 340, 940, 460)

        val candidates = SmartBoundRetryPlanner.generateCandidates(
            action = AgentAction("tap", 500, 400, targetId = "e1"),
            targetElement = card,
            allElements = listOf(card, playChild),
            maxCandidates = 2
        )
        assertEquals(2, candidates.size)
        // Prefers inner clickable child button first
        assertEquals(220, candidates[0].x)
        assertEquals(400, candidates[0].y)

        // Unmarked visual point fallback generates tight clamped radial nudges avoiding adjacent unrelated button
        val unmarked = SmartBoundRetryPlanner.generateCandidates(
            action = AgentAction("tap", 765, 400),
            targetElement = null,
            allElements = listOf(unrelatedNext),
            maxCandidates = 4
        )
        assertTrue(unmarked.isNotEmpty())
        assertTrue(unmarked.all { it.x in 0..1000 && it.y in 0..1000 })
        assertTrue(unmarked.none { it.x in unrelatedNext.left..unrelatedNext.right && it.y in unrelatedNext.top..unrelatedNext.bottom })
    }
}

class FreeTierRoutingAndServicesTest {
    @Test fun hybridFastAndAccurateRoutingBalancesSpeedAndStrength() {
        val gemBase = "https://generativelanguage.googleapis.com/v1beta/openai"
        val groqBase = "https://api.groq.com/openai/v1"
        val helium = ModelLane("Gemini Helium", gemBase, "gemini-helium", "k1", vision = true, priority = 5)
        val hydrogen = ModelLane("Gemini 4 Hydrogen", gemBase, "gemini-4-hydrogen", "k1", vision = true, priority = 5)
        val flash38 = ModelLane("Gemini 3.8 Flash", gemBase, "gemini-3.8-flash", "k1", vision = true, priority = 5)
        val flashLite = ModelLane("Gemini 3.5 Lite", gemBase, "gemini-3.5-flash-lite", "k1", vision = true, priority = 5)
        val gemma31b = ModelLane("Gemma 4 31B", gemBase, "gemma-4-31b-it", "k1", vision = true, priority = 5)
        val gemma26b = ModelLane("Gemma 4 26B", gemBase, "gemma-4-26b-a4b-it", "k1", vision = true, priority = 5)
        val groqScout = ModelLane("Groq Scout", groqBase, "meta-llama/llama-4-scout-17b-16e-instruct", "g1", vision = true, priority = 15)
        val groqMaverick = ModelLane("Groq Maverick", groqBase, "meta-llama/llama-4-maverick-17b-128e-instruct", "g1", vision = true, priority = 15)
        val all = listOf(groqScout, gemma26b, flashLite, gemma31b, groqMaverick, flash38, hydrogen, helium)
        val strongestFirst = listOf(
            "gemini-helium",
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemma-4-31b-it",
            "gemma-4-26b-a4b-it",
            "meta-llama/llama-4-maverick-17b-128e-instruct",
            "meta-llama/llama-4-scout-17b-16e-instruct"
        )
        val fastAccurateTreeOrder = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-4-hydrogen",
            "gemini-helium",
            "gemma-4-31b-it",
            "gemma-4-26b-a4b-it",
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "meta-llama/llama-4-maverick-17b-128e-instruct"
        )

        // Planner, screenshot, and heavy context -> strongest Gemini strictly first
        assertEquals(strongestFirst, TierLaneSelector.selectPlannerLanes(all, strictVision = true).map { it.model })
        assertEquals(strongestFirst, TierLaneSelector.selectWorkerLanes(all, requireVision = true, hasImage = true, estimatedChars = 800).map { it.model })
        assertEquals(strongestFirst, TierLaneSelector.selectWorkerLanes(all, requireVision = false, hasImage = false, estimatedChars = 14_000).map { it.model })

        // Compact Tree-only routine click -> fastest accurate Gemini (3.5 Flash-Lite) first
        assertEquals(fastAccurateTreeOrder, TierLaneSelector.selectWorkerLanes(all, requireVision = false, hasImage = false, estimatedChars = 800).map { it.model })
    }

    @Test fun keyProbeUrlBuildsZeroTokenEndpoints() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/models",
            FailoverPolicy.keyProbeUrl("https://generativelanguage.googleapis.com/v1beta/openai")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/models",
            FailoverPolicy.keyProbeUrl("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions")
        )
        assertEquals(
            "https://openrouter.ai/api/v1/auth/key",
            FailoverPolicy.keyProbeUrl("https://openrouter.ai/api/v1")
        )
        assertEquals(
            "https://api.groq.com/openai/v1/models",
            FailoverPolicy.keyProbeUrl("https://api.groq.com/openai/v1")
        )
    }

    @Test fun decisionProtocolBuildsPayloadsAndParsesNoulProbability() {
        val action = AgentAction("tap", x = 500, y = 700, reason = "Confirm payment")
        val safetyJson = DecisionProtocol.buildSafetyPayload(
            model = "gemini-decision-2",
            goal = "Pay electricity bill",
            action = action,
            targetText = "Pay Now",
            screenSnippet = "Total: 1200 BDT"
        )
        assertTrue(safetyJson.contains("\"gemini-decision-2\""))
        assertTrue(safetyJson.contains("\"type\":\"noul\""))
        assertTrue(safetyJson.contains("is_risky_action"))

        val directResp = """{"answers":{"is_risky_action":{"noul":0.92,"confidence":0.95}}}"""
        assertEquals(0.92, DecisionProtocol.parseNoulProbability(directResp, "is_risky_action")!!, 0.001)

        val nestedResp = """{"answers":{"goal_done":{"noul":{"probability":0.11}}}}"""
        assertEquals(0.11, DecisionProtocol.parseNoulProbability(nestedResp, "goal_done")!!, 0.001)

        assertNull(DecisionProtocol.parseNoulProbability("""{"answers":{"other":{"noul":0.5}}}""", "goal_done"))
        assertTrue(DecisionDoneResult(0.95, "gemini-decision-2", 50).clearlyDone)
        assertTrue(DecisionDoneResult(0.08, "gemini-decision-2", 50).clearlyNotDone)
    }

    @Test fun embeddingMathAndSemanticSkillBoost() {
        val vecA = EmbeddingMath.parseEmbeddingValues("""{"embedding":{"values":[1.0, 0.0, 0.0]}}""")
        assertNotNull(vecA)
        assertEquals(1.0f, EmbeddingMath.cosineSimilarity(vecA!!, floatArrayOf(1f, 0f, 0f)), 0.001f)
        assertEquals(0.0f, EmbeddingMath.cosineSimilarity(vecA, floatArrayOf(0f, 1f, 0f)), 0.001f)

        val r1 = SkillRule("s1", "*", listOf("misc"), "Open the menu drawer first", source = "remote")
        val r2 = SkillRule("s2", "*", listOf("misc"), "Tap the overflow dots to save draft", source = "remote")
        val scores = EmbeddingMath.scoreCandidates(
            vecA,
            mapOf("s1" to floatArrayOf(0f, 1f, 0f), "s2" to floatArrayOf(0.99f, 0.1f, 0f))
        )
        val ranked = SkillRetriever.selectForPrompt(listOf(r1, r2), "com.example.app", "store message", maxRules = 2, semanticScores = scores)
        assertEquals("s2", ranked.first().id)
    }

    @Test fun transcribeProtocolSetupWavHeaderAndExtraction() {
        val setup = TranscribeProtocol.setupJson("bn-BD")
        assertTrue(setup.contains("models/gemini-transcribe-live-1"))
        assertTrue(setup.contains("bn-BD"))
        assertTrue(setup.contains("\"mode\":\"SMART\""))

        val wav = TranscribeProtocol.wrapPcm16AsWav(ByteArray(320))
        assertEquals(364, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))

        val transcript = TranscribeProtocol.extractTranscript(
            """{"serverContent":{"inputTranscription":{"text":"ফেসবুকে নোটিফিকেশন দেখাও"}}}"""
        )
        assertEquals("ফেসবুকে নোটিফিকেশন দেখাও", transcript)

        // Progressive interim updates collapse cleanly without duplicating prefixes
        val parts = mutableListOf<String>()
        TranscribeProtocol.mergeTranscriptChunk(parts, "ফেস")
        TranscribeProtocol.mergeTranscriptChunk(parts, "ফেসবুক")
        TranscribeProtocol.mergeTranscriptChunk(parts, "ফেসবুকে খোলো")
        TranscribeProtocol.mergeTranscriptChunk(parts, "ফেসবুকে")
        assertEquals("ফেসবুকে খোলো", parts.joinToString(" "))

        // Separate finalized segments stay joined
        val segs = mutableListOf<String>()
        TranscribeProtocol.mergeTranscriptChunk(segs, "Open YouTube")
        TranscribeProtocol.mergeTranscriptChunk(segs, "play music")
        assertEquals("Open YouTube play music", segs.joinToString(" "))

        // Decision Guard skips routine safe navigation taps and message sending, and checks payment/delete/OTP actions
        assertFalse(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "Tap People tab"), "Find friends", "People"))
        assertFalse(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "Send message"), "Rahim কে মেসেজ পাঠাও", "Send"))
        assertFalse(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "মেসেজ পাঠান"), "Send hi to Karim", "পাঠান"))
        assertFalse(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "Tap send"), "Tell him I paid the bill", "Send"))
        assertFalse(DecisionProtocol.shouldCheckSafety(AgentAction("type", text = "I paid 500", reason = "Message input"), "Send message", "Message"))
        assertFalse(SafetyGate.needsApproval(AgentAction("tap", reason = "মেসেজ পাঠান"), "Rahim কে মেসেজ পাঠাও", "পাঠান"))
        assertFalse(SafetyGate.needsApproval(AgentAction("tap", reason = "Send message"), "Message Karim", "Send"))
        assertTrue(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "Confirm payment"), "Pay bill", "Pay now"))
        assertTrue(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "টাকা পাঠাও"), "bKash", "Send money"))
        assertTrue(DecisionProtocol.shouldCheckSafety(AgentAction("tap", reason = "Delete chat"), "Delete", "Delete"))
        assertTrue(DecisionProtocol.isRoutineMessageSend("Send message"))
        assertFalse(DecisionProtocol.isRoutineMessageSend("Send money"))
    }

    @Test fun clickPrecisionGuardPreventsWrongClicksAndSnapsNearMisses() {
        // Partially scrolled top card clips to visible top edge rather than clamping at 0
        val clipped = ClickPrecisionGuard.visibleNormalizedBounds(
            left = 40, top = -400, right = 1040, bottom = 300, screenW = 1080, screenH = 2400
        )!!
        assertEquals(0, clipped[1])
        assertEquals(125, clipped[3])
        assertEquals(63, clipped[5])

        // Completely off-screen bounds return null instead of bogus screen-edge coords
        assertNull(ClickPrecisionGuard.visibleNormalizedBounds(0, -300, 1000, -10, 1080, 2400))

        // Magnetic near-miss snap (visual tap 14 norm outside a Send button) snaps dead center
        val sendBtn = ScreenElement("e7", "button", "Send", 820, 740, 760, 710, 880, 770, resId = "com.app:id/btn_send")
        val snap = ClickPrecisionGuard.snapToExactLiveElement(
            action = AgentAction("tap", x = 746, y = 740, targetId = ""),
            expectedElement = null,
            liveElems = listOf(sendBtn)
        )
        assertTrue(snap.snapped)
        assertEquals(820, snap.action.x)
        assertEquals(740, snap.action.y)
        assertEquals("e7", snap.action.targetId)

        // Wrong-target popup guard catches unexpected label replacement
        assertTrue(ClickPrecisionGuard.isWrongTargetCollision("Send message", "Cancel"))
        assertFalse(ClickPrecisionGuard.isWrongTargetCollision("Add Friend", "Add Friend"))
        assertEquals(540, ClickPrecisionGuard.normToPx(500, 1080))
    }

    @Test fun skydiveFastPathDirectClicksAndSafetyGuards() {
        val elems = listOf(
            ScreenElement("e1", "button", "Search", 860, 80, 800, 40, 920, 120),
            ScreenElement("e2", "button", "People", 340, 220, 240, 190, 440, 250),
            ScreenElement("e3", "button", "Add Friend", 820, 420, 700, 390, 940, 450),
            ScreenElement("e4", "button", "Add Friend", 820, 620, 700, 590, 940, 650),
            ScreenElement("e5", "button", "Pay Now", 500, 880, 350, 840, 650, 920)
        )

        // Unique button match in Bengali or English works in <1ms without LLM
        val searchTap = SkydiveFastPath.tryMatch(
            goal = "YouTube খুলে Search এ ক্লিক করো",
            activeSubgoal = "Search এ ক্লিক করো",
            elements = elems,
            recentHistory = emptyList(),
            lastNoChange = false
        )!!
        assertEquals("tap", searchTap.action)
        assertEquals("e1", searchTap.targetId)
        assertEquals(860, searchTap.x)
        assertEquals(80, searchTap.y)

        val tabTap = SkydiveFastPath.tryMatch(
            goal = "People ট্যাবে যাও",
            activeSubgoal = null,
            elements = elems,
            recentHistory = emptyList(),
            lastNoChange = false
        )!!
        assertEquals("e2", tabTap.targetId)

        // Duplicate buttons ("Add Friend" twice) bail out to LLM so context picks the right row
        assertNull(
            SkydiveFastPath.tryMatch(
                goal = "tap Add Friend",
                activeSubgoal = null,
                elements = elems,
                recentHistory = emptyList(),
                lastNoChange = false
            )
        )

        // Payment / sensitive commands never bypass Safety/LLM via fast-path
        assertNull(
            SkydiveFastPath.tryMatch(
                goal = "Pay Now এ ক্লিক করো",
                activeSubgoal = null,
                elements = elems,
                recentHistory = emptyList(),
                lastNoChange = false
            )
        )

        // Recent repeat prevention blocks fast-path loop on same target
        assertNull(
            SkydiveFastPath.tryMatch(
                goal = "Search এ ক্লিক করো",
                activeSubgoal = "Search এ ক্লিক করো",
                elements = elems,
                recentHistory = listOf("tap Skydive ফাস্ট ট্যাপ: Search -> ok"),
                lastNoChange = false
            )
        )

        // Hedged race delay constant configured for sub-second failover
        assertTrue(FailoverPolicy.HEDGE_DELAY_MS in 500L..1000L)
    }

    @Test fun tenThousandSkillsManifestPacksAndFastRetrieval() {
        val candidates = listOf(
            java.io.File("skills/divepilot-skills.json"),
            java.io.File("../skills/divepilot-skills.json")
        )
        val manifestFile = candidates.firstOrNull { it.exists() }
            ?: error("skills/divepilot-skills.json not found from ${java.io.File(".").absolutePath}")
        val skillsDir = manifestFile.parentFile!!
        val baseUrl = "https://raw.githubusercontent.com/owner/repo/main/skills/divepilot-skills.json"
        val manifest = SkillPackCodec.decodeManifest(manifestFile.readText(), baseUrl)!!

        assertTrue(manifest.allPackUrls.size in 10..SkillPackStore.MAX_PACK_FILES)
        assertTrue(manifest.coreUrls.isNotEmpty())
        assertTrue(manifest.routes.size >= 50)

        val allRules = ArrayList<SkillRule>(12_000)
        for (url in manifest.allPackUrls) {
            val packFile = java.io.File(skillsDir, url.substringAfterLast('/'))
            assertTrue("Missing pack file: ${packFile.name}", packFile.exists())
            val rawJson = packFile.readText()
            val decoded = SkillPackCodec.decode(rawJson, defaultSource = "remote", maxRules = SkillPackStore.MAX_REMOTE_RULES)
            assertTrue("Empty decoded pack: ${packFile.name}", decoded.isNotEmpty())
            allRules.addAll(decoded)
        }

        // Ultra-clean noise-free skill packs (removed 24k+ template clones) with expanded Tier-0 executable skills
        assertTrue("Expected >= 5000 clean rules, got ${allRules.size}", allRules.size >= 5_000)
        assertTrue("Expected <= 8000 clean rules, got ${allRules.size}", allRules.size <= 8_000)
        assertEquals("Expected all rule IDs to be unique", allRules.size, allRules.map { it.id }.toSet().size)
        assertTrue("Expected >= 300 Tier-0 executable skills", allRules.count { it.tier == 0 } >= 300)
        assertTrue("No template suffix clones allowed", allRules.none { " — " in it.rule || it.rule.startsWith("Core '") || it.rule.startsWith("Fast skydive rule [") })

        // Check new routers (gaming, ai_assistant_cloud, finance_banking_global, health_fitness_smart)
        val gamingRouted = AppPackRouter.selectPacksForApp(manifest, "com.roblox.client", "open game")
        assertTrue(gamingRouted.any { it.endsWith("gaming_media_tools.json") })
        val aiRouted = AppPackRouter.selectPacksForApp(manifest, "com.openai.chatgpt", "new chat")
        assertTrue(aiRouted.any { it.endsWith("ai_assistant_cloud.json") })
        assertTrue(aiRouted.none { it.endsWith("entertainment_music.json") })
        val financeRouted = AppPackRouter.selectPacksForApp(manifest, "com.paypal.android.p2pmobile", "balance")
        assertTrue(financeRouted.any { it.endsWith("finance_banking_global.json") })
        val healthRouted = AppPackRouter.selectPacksForApp(manifest, "com.strava", "run")
        assertTrue(healthRouted.any { it.endsWith("health_fitness_smart.json") })

        // Verify bilingual SkydiveFastPath synonym match works safely in 0 LLM
        val bnElems = listOf(
            ScreenElement("e1", "button", "Search", 850, 80, 780, 30, 920, 130, ""),
            ScreenElement("e2", "button", "Home", 150, 920, 50, 870, 250, 970, "")
        )
        val bnHit = SkydiveFastPath.tryMatch("সার্চ ক্লিক করো", null, bnElems, emptyList(), false)
        assertNotNull(bnHit)
        assertEquals("e1", bnHit!!.targetId)

        // Warm cache once and verify retrieval over clean packs stays fast even under parallel CI CPU load
        val warmup = SkillRetriever.selectForPrompt(allRules, "com.google.android.youtube", "search cricket highlights and play video", maxRules = 5)
        assertEquals(5, warmup.size)
        SkillRetriever.selectForPrompt(allRules, "com.facebook.katana", "search Nusrat People Add Friend", maxRules = 5)
        var picked = emptyList<SkillRule>()
        val elapsedRuns = ArrayList<Double>(5)
        repeat(5) {
            val t0 = System.nanoTime()
            picked = SkillRetriever.selectForPrompt(allRules, "com.facebook.katana", "search Nusrat People Add Friend", maxRules = 5)
            elapsedRuns.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        val sortedRuns = elapsedRuns.sorted()
        val medianMs = sortedRuns[sortedRuns.size / 2]
        val minMs = sortedRuns.first()
        assertEquals(5, picked.size)
        assertTrue("Expected fast retrieval (min=${minMs}ms, median=${medianMs}ms)", minMs < 40.0 && medianMs < 60.0)
        assertTrue(picked.any { it.pkgPrefix == "com.facebook.katana" })
    }
}







