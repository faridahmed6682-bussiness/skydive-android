package com.farid.divepilot

/**
 * Lightweight on-device evaluation harness inspired by AndroidWorld & ScreenSpot-Pro.
 * Measures real correctness and latency of DivePilot's Bengali/English local intelligence
 * pipelines (direct intents, planner, parser, safety gates, reflection, OCR mapper, macros, grounding).
 */
data class BenchmarkCaseResult(
    val name: String,
    val passed: Boolean,
    val durationUs: Long,
    val detail: String
)

data class BenchmarkReport(
    val passed: Int,
    val total: Int,
    val totalMs: Double,
    val avgMs: Double,
    val results: List<BenchmarkCaseResult>
)

object BenchmarkRunner {
    private data class Case(val name: String, val check: () -> Pair<Boolean, String>)

    private val cases: List<Case> = listOf(
        Case("Intent: YouTube বাংলা সার্চ") {
            val r = IntentCommandParser.parse("ইউটিউবে নাটক সার্চ করো")
            (r == DirectCommand.YouTubeSearch("নাটক")) to (r?.toString() ?: "null")
        },
        Case("Intent: YouTube English search") {
            val r = IntentCommandParser.parse("search lo-fi music on youtube")
            (r == DirectCommand.YouTubeSearch("lo-fi music")) to (r?.toString() ?: "null")
        },
        Case("Intent: Maps search") {
            val r = IntentCommandParser.parse("Maps এ Dhaka Hospital search করো")
            (r == DirectCommand.MapsSearch("Dhaka Hospital")) to (r?.toString() ?: "null")
        },
        Case("Intent: Web search") {
            val r = IntentCommandParser.parse("Google এ weather dhaka search করো")
            (r == DirectCommand.WebSearch("weather dhaka")) to (r?.toString() ?: "null")
        },
        Case("Intent: Wi-Fi settings") {
            val r = IntentCommandParser.parse("wifi settings খোলো")
            (r == DirectCommand.SettingsPage("wifi")) to (r?.toString() ?: "null")
        },
        Case("Intent: টর্চ চালু") {
            val r = IntentCommandParser.parse("টর্চ চালু করো")
            (r == DirectCommand.Flashlight(true)) to (r?.toString() ?: "null")
        },
        Case("Intent: সাউন্ড মিউট") {
            val r = IntentCommandParser.parse("সাউন্ড মিউট করো")
            (r == DirectCommand.VolumeAdjust("mute")) to (r?.toString() ?: "null")
        },
        Case("Intent: Alarm 7:30 pm") {
            val r = IntentCommandParser.parse("set alarm 7:30 pm")
            (r == DirectCommand.SetAlarm(19, 30, "DivePilot alarm")) to (r?.toString() ?: "null")
        },
        Case("Intent: 5 মিনিট timer") {
            val r = IntentCommandParser.parse("5 মিনিট timer")
            (r == DirectCommand.SetTimer(300, "DivePilot timer")) to (r?.toString() ?: "null")
        },
        Case("Intent: Safe dial (no auto-call)") {
            val r = IntentCommandParser.parse("dial 01712345678")
            (r == DirectCommand.DialNumber("01712345678")) to (r?.toString() ?: "null")
        },
        Case("FastPath: নিচে স্ক্রল") {
            val r = FastLocalPlanner.matchSingleStep("নিচে স্ক্রল করো")
            (r?.action == "scroll_down") to (r?.action ?: "null")
        },
        Case("FastPath: Open-only detection") {
            val ok = FastLocalPlanner.isOpenOnlyGoal("YouTube খোলো") &&
                !FastLocalPlanner.isOpenOnlyGoal("YouTube খুলে cricket search করো")
            ok to "open-only split"
        },
        Case("Planner: Multi-step বাংলা split") {
            val p = HierarchicalPlanner.decompose("YouTube খুলে cricket search করে প্রথম ভিডিও চালাও")
            (p.isMultiStep && p.subgoals.size == 3) to "subgoals=${p.subgoals.size}"
        },
        Case("Parser: Takeover & o# resolve") {
            val a = ActionParser.parse("""{"action":"take_over","reason":"OTP"}""")
            val ocr = listOf(ScreenElement("o2", "text", "Play", 400, 300, 320, 260, 480, 340, "ocr"))
            val res = ActionParser.resolveTarget(AgentAction("tap", targetId = "o2"), ocr)
            (a?.action == "takeover" && res.x == 400 && res.y == 300) to "resolved=(${res.x},${res.y})"
        },
        Case("SafetyGate: Payment & OTP gated") {
            val pay = SafetyGate.needsApproval(AgentAction("tap", 10, 10, reason = "ok"), "buy", "Pay now")
            val otp = SafetyGate.needsApproval(AgentAction("type", text = "123456", reason = "কোড লিখি"), "login")
            val safe = !SafetyGate.needsApproval(AgentAction("scroll_down"), "news")
            (pay && otp && safe) to "pay=$pay otp=$otp safe=$safe"
        },
        Case("Reflector: NO_CHANGE & APP_SWITCHED") {
            val e1 = listOf(ScreenElement("e1", "button", "Home", 100, 900, 0, 850, 200, 950))
            val e2 = listOf(ScreenElement("e1", "button", "Search", 500, 100, 100, 50, 900, 150))
            val nc = ActionReflector.reflect(AgentAction("tap", 100, 900), "a", "a", e1, e1, true)
            val sw = ActionReflector.reflect(AgentAction("tap", 100, 900), "a", "b", e1, e2, true)
            (nc.verdict == ReflectionVerdict.NO_CHANGE && sw.verdict == ReflectionVerdict.APP_SWITCHED) to
                "${nc.verdict}/${sw.verdict}"
        },
        Case("OCR Mapper: normalize & dedupe") {
            val existing = listOf(ScreenElement("e1", "button", "Play", 200, 200, 100, 160, 300, 240))
            val mapped = OcrBoxMapper.mapLines(
                listOf(
                    OcrLine("Play", 100, 160, 300, 240),
                    OcrLine("Start Game", 400, 500, 700, 600)
                ),
                imageWidth = 1000, imageHeight = 1000, existingElements = existing
            )
            (mapped.size == 1 && mapped[0].id == "o1" && mapped[0].cx == 550) to "mapped=${mapped.size}"
        },
        Case("MacroMatcher: Bengali goal match") {
            val saved = SavedMacro(
                id = "m1",
                goal = "সকালের খবর খোলো",
                normalizedGoal = MacroMatcher.normalizeGoal("সকালের খবর খোলো"),
                steps = listOf(MacroStep("tap", 200, 300, targetLabel = "News"))
            )
            val hit = MacroMatcher.findMatch("সকালের খবর খোলো!", listOf(saved))
            (hit?.id == "m1") to (hit?.id ?: "null")
        },
        Case("GroundingParser: UI-TARS & JSON") {
            val a = GroundingParser.parsePoint("click(start_box='(512,340)')")
            val b = GroundingParser.parsePoint("""{"x":0.25,"y":0.75}""")
            (a?.x == 512 && a.y == 340 && b?.x == 250 && b.y == 750) to "a=$a b=$b"
        },
        Case("SkillRegistry: bKash safety card") {
            val s = AppSkillRegistry.promptFor("com.bKash.customerapp", isStuck = false)
            s.contains("takeover") to "bkashCard=${s.isNotBlank()}"
        },
        Case("TaskCounter: ৫ জনকে ফলো parse & track") {
            val c = TaskProgressCounter.fromGoal("৫ জনকে ফলো করো")
            val ok = c.targetCount == 5 && c.recordAttempt(AgentAction("tap", 800, 300), ok = true, noChange = false, targetLabel = "Follow", targetContext = "Alice")
            (ok && c.completed == 1 && c.remaining == 4) to "done=${c.completed}/${c.targetCount}"
        },
        Case("InputRecovery: Keyboard dismiss & clear verify") {
            val dismiss = InputAndKeyboardPolicy.needsKeyboardDismissForTap(500, 820, keyboardVisible = true, keyboardTopNorm = 600, reason = "Next button")
            val clean = InputAndKeyboardPolicy.verifyTypedTextMatches("cricket", "old query", "cricket")
            val appended = !InputAndKeyboardPolicy.verifyTypedTextMatches("cricket", "old query", "old querycricket")
            (dismiss && clean && appended) to "dismiss=$dismiss clean=$clean"
        },
        Case("SmartBoundRetry: Nested child & interior probes") {
            val row = ScreenElement("e1", "text", "Card", 500, 400, 100, 320, 900, 480)
            val child = ScreenElement("e2", "button", "Play", 220, 400, 140, 350, 300, 450)
            val pts = SmartBoundRetryPlanner.generateCandidates(AgentAction("tap", 500, 400, targetId = "e1"), row, listOf(row, child))
            (pts.isNotEmpty() && pts[0].x == 220 && pts[0].y == 400) to "pts=${pts.size}"
        },
        Case("CandidateRanker: Bilingual rank & SoM cap") {
            val elems = (1..30).map { i ->
                val lbl = if (i == 25) "Settings" else "Feed Item $i"
                ScreenElement("e$i", "button", lbl, 500, i * 30, 100, i * 30 - 10, 900, i * 30 + 10)
            }
            val som = CandidateRanker.selectSoMCandidates(elems, goal = "সেটিংস এ যাও", maxBadges = 18)
            val hit = CandidateRanker.tryHighConfidenceMatch("সেটিংস এ যাও", null, elems)
            (som.size == 18 && som.any { it.id == "e25" } && hit?.targetId == "e25") to "som=${som.size} hit=${hit?.targetId}"
        },
        Case("SseStreamParser: Early ID & complete JSON") {
            var early = ""
            val acc = SseStreamParser.Accumulator { early = it }
            val d1 = acc.onSseLine("""data: {"choices":[{"delta":{"content":"{\"action\":\"tap\","}}]}""")
            val d2 = acc.onSseLine("""data: {"choices":[{"delta":{"content":"\"id\":\"e7\"}"}}]}""")
            val parsed = ActionParser.parse(acc.text())
            (!d1 && d2 && early == "e7" && parsed?.targetId == "e7") to "early=$early"
        },
        Case("StepTelemetry: p50/p95 & accuracy") {
            val tel = StepTelemetry()
            listOf(400L, 900L, 1200L, 1500L, 2600L).forEachIndexed { idx, ms ->
                tel.record(StepTiming(idx + 1, "Worker", 10, 0, ms - 100, 30, 60, ms, isClick = true, firstTapAccurate = idx != 2, isZeroLlm = false))
            }
            (tel.p50TotalMs() == 1200L && tel.p95TotalMs() == 2600L && tel.firstTapAccuracyPct() == 80) to
                "p50=${tel.p50TotalMs()} p95=${tel.p95TotalMs()} acc=${tel.firstTapAccuracyPct()}%"
        }
    )

    fun runAll(): BenchmarkReport {
        val results = ArrayList<BenchmarkCaseResult>(cases.size)
        var totalNs = 0L
        var passed = 0
        for (c in cases) {
            val t0 = System.nanoTime()
            val (ok, detail) = try { c.check() } catch (e: Exception) { false to (e.message ?: "error") }
            val dt = (System.nanoTime() - t0).coerceAtLeast(0L)
            totalNs += dt
            if (ok) passed++
            results.add(BenchmarkCaseResult(c.name, ok, dt / 1000L, detail))
        }
        val totalMs = totalNs / 1_000_000.0
        val avgMs = if (cases.isNotEmpty()) totalMs / cases.size else 0.0
        return BenchmarkReport(passed, cases.size, totalMs, avgMs, results)
    }
}
