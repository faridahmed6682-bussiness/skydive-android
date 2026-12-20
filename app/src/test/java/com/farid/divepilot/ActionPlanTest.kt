package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(SafetyGate.needsApproval(a, "send", "Send"))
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
}



