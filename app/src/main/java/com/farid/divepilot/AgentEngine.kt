package com.farid.divepilot

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Skydive-like loop: screenshot -> vision model -> annotate -> (approval) -> act -> repeat.
 * Interrupt any time via stop() (bubble long-press, STOP button, or saying stop).
 */
class AgentEngine(
    private val context: Context,
    private val settings: Settings,
    private val overlay: OverlayController,
    @Volatile var log: (String) -> Unit,
    @Volatile var speak: (String) -> Unit,
    @Volatile var onFinished: () -> Unit = {},
    @Volatile var onStepUpdate: (step: Int, maxSteps: Int, detail: String, phase: String) -> Unit = { _, _, _, _ -> }
) {
    private val checkpoints = CheckpointStore(context)
    @Volatile private var outcome = "running" // running|done|paused|stopped
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    @Volatile private var stopRequested = true
    private var worker: Thread? = null

    fun isRunning(): Boolean = running.get()

    fun start(
        goal: String,
        resumeHistory: List<String> = emptyList(),
        resumeStep: Int = 1
    ): Boolean {
        if (!running.compareAndSet(false, true)) {
            log("আগের কাজ চলছে — আগে STOP করুন"); return false
        }
        stopRequested = false
        outcome = "running"
        worker = Thread { runLoop(goal, resumeHistory, resumeStep) }
            .apply { name = "divepilot-agent"; start() }
        return true
    }

    fun stop(clearCheckpoint: Boolean = true) {
        if (stopRequested && !running.get()) {
            if (clearCheckpoint) checkpoints.clear()
            return // idle STOP: no-op, no spam
        }
        stopRequested = true
        outcome = if (clearCheckpoint) "stopped" else "paused"
        if (clearCheckpoint) checkpoints.clear()
        ModelClient.cancelActive()
        overlay.hideMarker(); overlay.hidePointer(); overlay.hideApproval(); overlay.hideTakeover(); overlay.hideDebugElements()
        overlay.showStatus("🛑 থামানো হয়েছে", showStop = false)
        onStepUpdate(0, 0, "থামানো হয়েছে", "idle")
        log("🛑 STOP — কাজ থামানো হয়েছে")
        speak("থামিয়ে দিলাম")
        main.postDelayed({ overlay.hideStatus() }, 1600)
    }

    private fun saveCheckpoint(goal: String, nextStep: Int, history: List<String>, state: String) {
        try {
            checkpoints.save(TaskCheckpoint(goal, nextStep, history, System.currentTimeMillis(), state))
        } catch (_: Exception) {}
    }

    private fun runLoop(goal: String, resumeHistory: List<String>, resumeStep: Int) {
        val history = ArrayList<String>(resumeHistory)
        var currentStep = resumeStep
        val runStartMs = System.currentTimeMillis()
        val macroRecorder = if (resumeHistory.isEmpty() && settings.macrosEnabled) MacroRecorder(goal) else null
        TokenTracker.resetTask()
        try {
            if (resumeHistory.isNotEmpty()) {
                log("🔄 আগের কাজ resume হচ্ছে ধাপ $resumeStep থেকে: $goal")
                history.add(
                    "RESUMED after interruption at step $resumeStep. Re-observe the current " +
                        "screen first; earlier steps above may already be done — do not repeat " +
                        "payment/send/delete/post actions, and approval gates still apply."
                )
            } else {
                log("🎯 কাজ: $goal")
            }
            saveCheckpoint(goal, resumeStep, history, "running")
            // Fast local path: simple navigation/scroll commands execute with 0 LLM calls.
            if (resumeHistory.isEmpty()) {
                val quick = FastLocalPlanner.matchSingleStep(goal)
                val a11yQuick = PilotAccessibilityService.instance
                if (quick != null && a11yQuick != null && !SafetyGate.needsApproval(quick, goal)) {
                    val (qw, qh) = a11yQuick.realScreenSize()
                    log("⚡ Fast-path: ${describe(quick)}")
                    val qRes = execute(quick, a11yQuick, qw, qh)
                    if (qRes.ok) {
                        TokenTracker.recordZeroLlmHit(700L)
                        outcome = "done"
                        overlay.showStatus("✅ শেষ")
                        log("✅ ${quick.reason}")
                        speak("হয়ে গেছে")
                        main.postDelayed({ overlay.hideStatus() }, 1800)
                        return
                    }
                }
                // Zero-LLM direct label match (e.g. "Search চাপো", "tap Play") — still runs SafetyGate!
                if (a11yQuick != null) {
                    val liveElems = a11yQuick.screenElements()
                    val directTap = DirectLabelMatcher.match(goal, liveElems)
                    if (directTap != null && directTap.x in 0..1000 && directTap.y in 0..1000) {
                        val (dw, dh) = a11yQuick.realScreenSize()
                        val targetText = a11yQuick.nodeTextAt(directTap.x * dw / 1000, directTap.y * dh / 1000)
                        val needsGate = settings.approveEveryTap || SafetyGate.needsApproval(directTap, goal, targetText)
                        val approved = if (needsGate) awaitApproval(directTap, targetText) else true
                        overlay.hideMarker()
                        if (approved && !stopRequested) {
                            val dRes = execute(directTap, a11yQuick, dw, dh)
                            if (dRes.ok) {
                                TokenTracker.recordZeroLlmHit(850L)
                                outcome = "done"
                                overlay.showStatus("✅ ${directTap.reason}")
                                log("⚡ Direct Tap (0 LLM): ${directTap.reason} [${directTap.targetId}]")
                                speak("হয়ে গেছে")
                                main.postDelayed({ overlay.hideStatus() }, 1800)
                                return
                            }
                        } else if (!stopRequested) {
                            outcome = "stopped"
                            log("🛑 অনুমতি মেলেনি — থামলাম")
                            return
                        }
                    }
                }
            }
            val pkgBeforeLaunch = PilotAccessibilityService.currentPackage
            if (resumeHistory.isEmpty()) {
                AppLauncher.tryDirectIntent(context, goal)?.let { desc ->
                    log("⚡ Direct Intent: $desc")
                    history.add("executed direct Android intent: $desc")
                    waitForPackageChange(pkgBeforeLaunch, 1500L)
                    if (!hasFollowUpAction(goal)) {
                        TokenTracker.recordZeroLlmHit(1200L)
                        outcome = "done"
                        overlay.showStatus("✅ $desc")
                        log("✅ $desc")
                        speak("হয়ে গেছে")
                        main.postDelayed({ overlay.hideStatus() }, 1800)
                        return
                    }
                    Thread.sleep(220)
                }
            }
            val pkgBeforeAppLaunch = PilotAccessibilityService.currentPackage
            AppLauncher.tryLaunch(context, goal)?.let { app ->
                log("📱 $app খুললাম")
                history.add("opened app $app directly by package intent")
                waitForPackageChange(pkgBeforeAppLaunch, 1800L)
                log("📱 এখন screen: ${PilotAccessibilityService.currentPackage}")
                if (resumeHistory.isEmpty() && FastLocalPlanner.isOpenOnlyGoal(goal) &&
                    PilotAccessibilityService.currentPackage != pkgBeforeAppLaunch
                ) {
                    TokenTracker.recordZeroLlmHit(900L)
                    outcome = "done"
                    overlay.showStatus("✅ $app খোলা হয়েছে")
                    log("✅ $app খোলা হয়েছে")
                    speak("$app খুলে দিয়েছি")
                    main.postDelayed({ overlay.hideStatus() }, 1800)
                    return
                }
                Thread.sleep(180)
            }
            // AppAgentX Macro Replay: zero-LLM replay of previously learned safe multi-step workflows.
            if (resumeHistory.isEmpty() && settings.macrosEnabled) {
                val matchedMacro = macroStore.findMatch(goal)
                if (matchedMacro != null) {
                    val replayOk = replayMacro(matchedMacro, goal)
                    if (replayOk) return
                    if (stopRequested) return
                    history.add("macro replay did not complete; continue cleanly with the live model")
                }
            }
            overlay.showStatus("🪂 ভাবছি…", showStop = true)
            var plan = HierarchicalPlanner.decompose(goal)
            if (plan.isMultiStep) {
                log("🧭 Plan (${plan.subgoals.size} ধাপ): ${plan.subgoals.joinToString(" → ")}")
            }
            onStepUpdate(resumeStep, 0, goal, plan.activeSubgoal?.take(28) ?: "ভাবছি…")
            val loopGuard = ActionLoopGuard()
            var forceScreenshot = false
            var lastNoChange = false
            var consecutiveNoChange = 0
            var noCaptureNeedShotCount = 0
            var redundantNeedShotCount = 0
            var step = resumeStep
            while (!stopRequested) {
                currentStep = step
                if (stopRequested) return
                val a11y = PilotAccessibilityService.instance
                if (a11y == null) {
                    fail("Accessibility চালু নেই — Settings থেকে DivePilot চালু করুন"); return
                }
                // Hide stale annotation ring; keep PointerView attached so cursor glides smoothly step-to-step.
                overlay.hideMarker()
                Thread.sleep(if (step == resumeStep) 100 else 35)
                if (stopRequested) return

                val beforePkg = PilotAccessibilityService.currentPackage
                val screenElems = a11y.screenElements()
                val elementsText = screenElems.joinToString("\n") { it.toPromptLine() }
                val richTree = TreePolicy.isRichTree(screenElems)
                val screenSig = TrainingContext.signature(screenElems)
                val wantScreenshot = TreePolicy.shouldCaptureScreenshot(
                    richTree = richTree,
                    explicitRequested = forceScreenshot,
                    consecutiveNoChange = consecutiveNoChange,
                    isStuck = loopGuard.isStuck
                )
                val capture = CaptureService.instance
                val useTextOnly = !wantScreenshot || (capture == null && screenElems.isNotEmpty())
                if (wantScreenshot && capture == null && screenElems.isNotEmpty()) {
                    log("ℹ️ Screen capture বন্ধ — Accessibility Tree দিয়েই চেষ্টা করছি")
                }
                forceScreenshot = false

                var w: Int
                var h: Int
                var b64: String? = null
                var cleanJpegForGrounding: String? = null
                var blackFrame = false
                var combinedElems: List<ScreenElement> = screenElems

                if (useTextOnly) {
                    val size = a11y.realScreenSize()
                    w = size.first; h = size.second
                    if (settings.debugOverlay) overlay.showDebugElements(combinedElems)
                    val phaseLabel = plan.activeSubgoal?.let { "⚡ ${it.take(24)}" } ?: "দ্রুত দেখছি…"
                    overlay.showStatus("ধাপ $step", showStop = true)
                    onStepUpdate(step, 0, goal, phaseLabel)
                } else {
                    if (capture == null) {
                        fail("Screen capture চালু নেই — app থেকে 'Screen চালু' করুন"); return
                    }
                    // Hide our status pill/bubble/debug overlay/cursor bar synchronously out of the shot.
                    overlay.prepareForCapture()
                    var bitmap = capture.captureBitmap()
                    if (bitmap == null) { Thread.sleep(250); bitmap = capture.captureBitmap() }
                    overlay.restoreAfterCapture()
                    if (bitmap == null) {
                        fail("Screen পড়া যাচ্ছে না — Screen দেখা আবার চালু করে পুরো screen (entire screen) বেছে নিন")
                        return
                    }
                    // Coordinate scaling must match physical screen dimensions for accurate gestures.
                    val realSize = a11y.realScreenSize()
                    w = realSize.first; h = realSize.second
                    blackFrame = isNearBlack(bitmap)
                    val needCleanShot = !blackFrame && (
                        (!richTree && settings.omniParserUrl.isNotBlank()) ||
                            (settings.groundingEnabled && settings.groundingBaseUrl.isNotBlank())
                        )
                    val rawJpeg = if (needCleanShot) ModelClient.screenshotBase64(bitmap, emptyList()) else null
                    if (settings.groundingEnabled && settings.groundingBaseUrl.isNotBlank() && !blackFrame) {
                        cleanJpegForGrounding = rawJpeg
                    }
                    if (!blackFrame && !richTree) {
                        var extraElems: List<ScreenElement> = emptyList()
                        if (settings.omniParserUrl.isNotBlank() && rawJpeg != null) {
                            extraElems = OmniParserClient.parseScreenshot(settings.omniParserUrl, rawJpeg)
                            if (extraElems.isNotEmpty()) {
                                log("👁️ OmniParser: ${extraElems.size}টা visual element শনাক্ত")
                            }
                        }
                        if (extraElems.isEmpty() && settings.ocrFallbackEnabled) {
                            val ocrStart = System.currentTimeMillis()
                            extraElems = OcrFallback.recognize(bitmap, screenElems)
                            if (extraElems.isNotEmpty()) {
                                log("🔤 OCR (on-device): ${extraElems.size}টা লেখা (${System.currentTimeMillis() - ocrStart}ms)")
                            }
                        }
                        if (extraElems.isNotEmpty()) combinedElems = screenElems + extraElems
                    }
                    val maxDetailShot = !settings.tokenSaverEnabled || loopGuard.isStuck || lastNoChange
                    b64 = ModelClient.screenshotBase64(
                        bitmap,
                        if (blackFrame) emptyList() else combinedElems,
                        maxDetail = maxDetailShot
                    )
                    bitmap.recycle()
                    if (blackFrame && elementsText.isBlank()) {
                        fail("এই screen security-র জন্য লুকানো (FLAG_SECURE) — নিজে খুলে আবার কাজ দিন")
                        return
                    }
                    if (settings.debugOverlay && !blackFrame) overlay.showDebugElements(combinedElems)
                    val phaseLabel = plan.activeSubgoal?.let { "🪂 ${it.take(24)}" } ?: "স্ক্রিন দেখছি…"
                    overlay.showStatus("ধাপ $step", showStop = true)
                    onStepUpdate(step, 0, goal, phaseLabel)
                }
                val tokenSaver = settings.tokenSaverEnabled
                val uiPayload = if (tokenSaver) {
                    val comp = ElementCompressor.compress(combinedElems)
                    TokenTracker.recordSaved(comp.estimatedSavedTokens)
                    comp.text
                } else {
                    combinedElems.joinToString("\n") { it.toPromptLine() }
                }
                val (promptHistory, savedHistTok) = if (tokenSaver) {
                    HistoryPruner.prune(history, maxRecent = 6)
                } else {
                    history to 0L
                }
                if (savedHistTok > 0L) TokenTracker.recordSaved(savedHistTok)
                val skillBlock = AppSkillRegistry.promptFor(beforePkg, isStuck = loopGuard.isStuck || lastNoChange)
                val chatBlock = if (ChatContextAnalyzer.isChatGoal(goal, beforePkg, screenElems)) {
                    ChatContextAnalyzer.toPromptBlock(ChatContextAnalyzer.extractThread(screenElems))
                } else ""
                var usedLane = ""
                var usedMs = 0L
                val rawAction = try {
                    ModelClient.nextActionWithFailover(
                        settings.lanes(), goal, promptHistory,
                        "Pkg: $beforePkg\n" +
                            plan.promptBlock() +
                            skillBlock +
                            chatBlock +
                            (if (blackFrame) "NOTE: screenshot is black (secure/hidden content). Use ONLY the screen elements list below with exact IDs/centres; do not guess coordinates.\n" else "") +
                            learnedText(
                                goalQuery = plan.activeSubgoal ?: goal,
                                liveElems = screenElems,
                                screenSig = screenSig,
                                compact = tokenSaver
                            ) + uiPayload, b64,
                        log = { log(it) }, isStopped = { stopRequested },
                        onTiming = { laneLabel, ms -> usedLane = laneLabel; usedMs = ms },
                        tokenSaver = tokenSaver
                    )
                } catch (e: ModelException) {
                    fail("❌ ${e.message}"); return
                } catch (e: Exception) {
                    fail("❌ Network/model error: ${e.message}"); return
                }
                if (stopRequested) return
                var action = ActionParser.resolveTarget(rawAction, combinedElems)
                val timingTag = if (usedMs > 0) " [${usedMs}ms • $usedLane]" else ""
                // Dual-Model Split: optional dedicated Grounding lane (UI-TARS / AutoGLM) refines uncertain taps.
                var visuallyGrounded = false
                if (settings.groundingEnabled && settings.groundingBaseUrl.isNotBlank() &&
                    GroundingClient.shouldGround(action, lastNoChange)
                ) {
                    val shot = cleanJpegForGrounding ?: run {
                        val cap = CaptureService.instance
                        if (cap != null && !blackFrame) {
                            overlay.prepareForCapture()
                            val bmp = cap.captureBitmap()
                            overlay.restoreAfterCapture()
                            if (bmp != null) {
                                val j = ModelClient.screenshotBase64(bmp, emptyList())
                                bmp.recycle()
                                j
                            } else null
                        } else null
                    }
                    if (!shot.isNullOrBlank()) {
                        val instruction = action.reason.ifBlank { action.subgoal.ifBlank { goal } }
                        val grounded = GroundingClient.refineCoordinate(
                            baseUrl = settings.groundingBaseUrl,
                            apiKey = settings.groundingKey(),
                            model = settings.groundingModel,
                            instruction = instruction,
                            cleanJpegBase64 = shot
                        )
                        if (grounded != null) {
                            log("🎯 Grounding: (${action.x},${action.y}) → (${grounded.x},${grounded.y}) [${grounded.elapsedMs}ms]")
                            action = action.copy(x = grounded.x, y = grounded.y, targetId = "")
                            visuallyGrounded = true
                        }
                    }
                }
                if (action.subgoal.isNotBlank()) {
                    onStepUpdate(step, 0, goal, action.subgoal.take(30))
                }
                if (action.action == "need_screenshot") {
                    if (b64 == null) {
                        if (CaptureService.instance != null) {
                            noCaptureNeedShotCount = 0
                            forceScreenshot = true
                            log("🖼️ Visual info লাগবে — SoM screenshot নিয়ে আবার দেখছি$timingTag")
                            step++
                            continue
                        } else {
                            noCaptureNeedShotCount++
                            if (noCaptureNeedShotCount >= 3) {
                                fail("স্ক্রিনশট ছাড়া এই স্ক্রিন বোঝা যাচ্ছে না — app থেকে 'Screen চালু' করে আবার দিন")
                                return
                            }
                            history.add("Screen capture is OFF (no screenshot available). Choose the best action from the UI tree elements, scroll, back, or try another control.")
                            log("⚠️ Screen capture বন্ধ — Tree থেকেই বিকল্প চেষ্টা করছি")
                            step++
                            continue
                        }
                    } else {
                        redundantNeedShotCount++
                        if (redundantNeedShotCount >= 4) {
                            fail("মডেল স্ক্রিন থেকে পরবর্তী ধাপ বের করতে পারছে না — অন্য মডেল বা স্ক্রিন দেখুন")
                            return
                        }
                        history.add("screenshot was already attached; pick the best visible action now (do not return need_screenshot again)")
                        step++
                        continue
                    }
                }
                noCaptureNeedShotCount = 0
                redundantNeedShotCount = 0
                when (loopGuard.evaluate(action, screenSig, lastNoChange)) {
                    LoopVerdict.WARN_SWITCH_STRATEGY -> {
                        history.add("LOOP: same action repeated and screen did not change. " +
                            "Choose a DIFFERENT element from the list, or scroll, or back. Do not tap same coordinates.")
                        forceScreenshot = CaptureService.instance != null
                        log("🔁 একই tap-এ স্ক্রিন বদলায়নি — বিকল্প বাটন/স্ক্রল চেষ্টা করবে")
                    }
                    LoopVerdict.STOP_STUCK -> {
                        loopGuard.reset()
                        forceScreenshot = CaptureService.instance != null
                        history.add("CRITICAL LOOP RECOVERY: previous approach stalled several times. " +
                            "Do NOT repeat that tap. Completely change strategy NOW — scroll down/up, press back, dismiss popups, or pick another control.")
                        log("🔄 আটকে যাচ্ছিল — নতুন উপায়ে চালিয়ে যাচ্ছি")
                    }
                    LoopVerdict.OK -> {}
                }
                val idTag = if (action.targetId.isNotBlank()) " [${action.targetId}]" else ""
                log("ধাপ $step: ${describe(action)}$idTag$timingTag")
                if (action.action in setOf("tap", "long_press", "type") &&
                    (action.x !in 0..1000 || action.y !in 0..1000)
                ) {
                    history.add("invalid coordinates for ${action.action}; use screen element centre")
                    log("⚠️ Model ভুল জায়গা দিয়েছে — আবার দেখছি")
                    step++
                    continue
                }
                when (action.action) {
                    "done" -> {
                        outcome = "done"
                        macroRecorder?.buildIfSafe(System.currentTimeMillis() - runStartMs)?.let { saved ->
                            macroStore.saveOrUpdate(saved)
                            log("⚡ Macro সেভ হয়েছে (${saved.steps.size} ধাপ) — পরেরবার LLM ছাড়াই চলবে!")
                        }
                        val stats = TokenTracker.snapshot()
                        if (stats.lastTaskCalls > 0) {
                            log("📊 Token: ${stats.lastTaskTotalTokens} used • ~${stats.lastTaskSavedTokens} saved (${stats.lastTaskSavedPercent}%)")
                        }
                        overlay.showStatus("✅ শেষ")
                        log("✅ ${action.reason.ifBlank { "কাজ শেষ" }}")
                        speak("কাজ শেষ হয়েছে")
                        main.postDelayed({ overlay.hideStatus() }, 2000)
                        return
                    }
                    "ask" -> {
                        outcome = "paused"
                        history.add("ask: ${action.reason}")
                        saveCheckpoint(goal, step + 1, history, "paused")
                        overlay.showStatus("❓ ${action.reason}")
                        log("❓ ${action.reason}")
                        speak("আপনার সিদ্ধান্ত লাগবে, app-এ দেখুন")
                        return
                    }
                    "takeover" -> {
                        log("🖐️ Human Takeover: ${action.reason.ifBlank { "এই ধাপটি নিজে করুন" }}")
                        onStepUpdate(step, 0, goal, "Human Takeover অপেক্ষা করছে…")
                        overlay.showStatus("🖐️ নিজে সম্পন্ন করুন…", showStop = true)
                        speak("এই ধাপটা আপনি নিজে করে চালিয়ে যাও চাপুন")
                        val resumed = awaitTakeover(action.reason)
                        if (!resumed || stopRequested) {
                            if (!stopRequested) {
                                outcome = "paused"
                                history.add("user cancelled human takeover")
                                saveCheckpoint(goal, step + 1, history, "paused")
                            }
                            log("🛑 Takeover বাতিল — থামলাম")
                            overlay.hideStatus()
                            return
                        }
                        history.add("human takeover completed by user — re-observe the updated screen")
                        forceScreenshot = true
                        lastNoChange = false
                        step++
                        continue
                    }
                    "wait" -> {
                        overlay.showStatus("⏳ অপেক্ষা…", showStop = true)
                        history.add("wait: ${action.reason}")
                        Thread.sleep(1100)
                        step++
                        continue
                    }
                }
                // Live re-ground right before SafetyGate, pointer animation, and click so shifted
                // buttons (keyboard closed / banner appeared) still get hit dead-center.
                var execAction = action
                if (!visuallyGrounded && action.x in 0..1000 && action.y in 0..1000 &&
                    action.action in setOf("tap", "long_press", "type")
                ) {
                    val regrounded = LiveRegrounder.reground(action, screenElems, a11y.screenElements())
                    if (regrounded.moved) {
                        log("🎯 Live re-ground: ${regrounded.matchedLabel.ifBlank { "element" }} (${action.x},${action.y}) → (${regrounded.action.x},${regrounded.action.y})")
                    }
                    execAction = regrounded.action
                }
                // Approval gate — hit-test the REAL element label under the target.
                val targetText = if (execAction.x in 0..1000 && execAction.y in 0..1000)
                    a11y.nodeTextAt(execAction.x * w / 1000, execAction.y * h / 1000) else ""
                val needsGate = settings.approveEveryTap && execAction.action in setOf("tap", "long_press", "type") ||
                    SafetyGate.needsApproval(execAction, goal, targetText) ||
                    (execAction.action == "type" && a11y.focusedIsPassword())
                if (execAction.x in 0..1000 && execAction.y in 0..1000 &&
                    execAction.action in setOf("tap", "long_press", "type")
                ) {
                    val label = if (needsGate || settings.debugOverlay) execAction.reason.take(40) else ""
                    overlay.animatePointer(execAction.x * w / 1000, execAction.y * h / 1000, label)
                    Thread.sleep(if (needsGate) 100 else 115)
                }
                if (needsGate) {
                    val approved = awaitApproval(execAction, targetText)
                    overlay.hideMarker()
                    if (!approved || stopRequested) {
                        if (!stopRequested) {
                            outcome = "paused"
                            history.add("user DENIED this action; do not retry it on resume")
                            saveCheckpoint(goal, step + 1, history, "paused")
                        }
                        log("🛑 অনুমতি মেলেনি — থামলাম")
                        speak("অনুমতি না পেয়ে থামলাম")
                        overlay.hideStatus()
                        return
                    }
                }
                if (stopRequested) return
                if (execAction.action in setOf("tap", "long_press", "type") &&
                    execAction.x in 0..1000 && execAction.y in 0..1000
                ) overlay.pointerClick(execAction.x * w / 1000, execAction.y * h / 1000)
                if (execAction.action == "swipe" || execAction.action.startsWith("scroll")) {
                    val sx = if (execAction.action == "swipe") execAction.x * w / 1000 else w / 2
                    val sy = if (execAction.action == "swipe") execAction.y * h / 1000
                        else if (execAction.action == "scroll_down") (h * 0.72f).toInt() else (h * 0.30f).toInt()
                    val ex = if (execAction.action == "swipe") execAction.x2 * w / 1000 else w / 2
                    val ey = if (execAction.action == "swipe") execAction.y2 * h / 1000
                        else if (execAction.action == "scroll_down") (h * 0.30f).toInt() else (h * 0.72f).toInt()
                    overlay.animatePointer(sx, sy)
                    Thread.sleep(60)
                    overlay.animatePointer(ex, ey)
                }
                val beforeText = elementsText
                val res = execute(execAction, a11y, w, h)
                val ok = res.ok
                overlay.hideMarker()
                if (ok && execAction.action in setOf("tap", "long_press")) {
                    var finalChanged = waitForScreenChange(a11y, beforeText, 500L)
                    if (!finalChanged && beforeText.isNotBlank()) {
                        if (!res.viaNodeClick) {
                            // Gesture may have been swallowed (overlay/app quirk):
                            // retry via accessibility click on the real node.
                            val clicked = a11y.clickAt(execAction.x * w / 1000, execAction.y * h / 1000)
                            log(if (clicked) "🔁 Screen বদলায়নি — button click দিয়ে আবার চেষ্টা"
                                else "⚠️ Tap-এ screen বদলায়নি")
                            if (clicked) finalChanged = waitForScreenChange(a11y, beforeText, 500L)
                        } else if (!needsGate && !SafetyGate.needsApproval(execAction, goal, targetText)) {
                            // Custom views / embedded WebViews sometimes return ACTION_CLICK=true
                            // without triggering listeners; retry once with a real touch gesture.
                            val tapped = awaitGesture { done ->
                                a11y.tap(
                                    (execAction.x.coerceIn(0, 1000) * w / 1000f),
                                    (execAction.y.coerceIn(0, 1000) * h / 1000f),
                                    execAction.action == "long_press",
                                    done
                                )
                            }
                            log(if (tapped) "🔁 Node click-এ বদলায়নি — touch gesture দিয়ে আবার চেষ্টা"
                                else "⚠️ Tap-এ screen বদলায়নি")
                            if (tapped) finalChanged = waitForScreenChange(a11y, beforeText, 500L)
                        } else {
                            // Gated action: avoid double-tapping sensitive/payment controls.
                            log("⚠️ Tap-এ screen বদলায়নি (load হচ্ছে হতে পারে)")
                        }
                    }
                    // Passive auto-learn: record successful non-sensitive UI spots and prune repeated misses.
                    if (!execAction.sensitive && execAction.x in 0..1000 && execAction.y in 0..1000 &&
                        !a11y.focusedIsPassword()
                    ) {
                        val matched = screenElems.firstOrNull {
                            action.targetId.isNotBlank() &&
                                (it.id.equals(action.targetId, ignoreCase = true) ||
                                    it.id.removePrefix("e") == action.targetId.removePrefix("e"))
                        } ?: screenElems.minByOrNull { el ->
                            val dx = el.cx - action.x
                            val dy = el.cy - action.y
                            dx * dx + dy * dy
                        }?.takeIf { el ->
                            val dx = el.cx - action.x
                            val dy = el.cy - action.y
                            dx * dx + dy * dy <= 60 * 60
                        }
                        if (matched == null || !matched.state.contains("password", ignoreCase = true)) {
                            val nodeLabel = a11y.nodeTextAt(execAction.x * w / 1000, execAction.y * h / 1000)
                            val learnedLabel = matched?.label?.takeIf { it.isNotBlank() } ?: nodeLabel
                            if (learnedLabel.isNotBlank()) {
                                trainingStore.recordOutcome(
                                    pkg = PilotAccessibilityService.currentPackage,
                                    label = learnedLabel,
                                    resId = matched?.resId.orEmpty(),
                                    screenSig = screenSig,
                                    x = execAction.x,
                                    y = execAction.y,
                                    succeeded = finalChanged
                                )
                            }
                        }
                    }
                } else if (ok && execAction.action in setOf("swipe", "scroll_down", "scroll_up", "back", "enter")) {
                    waitForScreenChange(a11y, beforeText, 450L)
                } else if (ok && execAction.action == "type") {
                    waitForScreenChange(a11y, beforeText, 350L)
                }
                // Mobile-Agent-E style zero-LLM self-reflection on before vs after screen delta.
                val afterPkg = PilotAccessibilityService.currentPackage
                val afterElems = a11y.screenElements()
                val reflection = ActionReflector.reflect(execAction, beforePkg, afterPkg, screenElems, afterElems, ok)
                lastNoChange = reflection.verdict == ReflectionVerdict.NO_CHANGE
                loopGuard.onStepResult(lastNoChange)
                if (plan.isMultiStep && (reflection.verdict == ReflectionVerdict.APP_SWITCHED ||
                        (reflection.verdict == ReflectionVerdict.PROGRESSED && execAction.action in setOf("tap", "enter")))
                ) {
                    plan = plan.advance()
                }
                val matchedEl = combinedElems.firstOrNull {
                    action.targetId.isNotBlank() && it.id.equals(action.targetId, ignoreCase = true)
                }
                macroRecorder?.record(
                    action = execAction,
                    pkg = beforePkg,
                    targetLabel = matchedEl?.label?.ifBlank { targetText } ?: targetText,
                    resId = matchedEl?.resId.orEmpty(),
                    gatedOrSensitive = needsGate || a11y.focusedIsPassword(),
                    ok = ok
                )
                history.add("${execAction.action} ${execAction.reason} -> ${if (ok) "ok" else "failed"}")
                history.add(reflection.note)
                if (reflection.verdict == ReflectionVerdict.NO_CHANGE) {
                    consecutiveNoChange++
                    log("🪞 ${reflection.note}")
                    if (consecutiveNoChange >= 2 && CaptureService.instance != null) {
                        forceScreenshot = true
                    }
                } else {
                    consecutiveNoChange = 0
                }
                saveCheckpoint(goal, step + 1, history, "running")
                if (!ok) {
                    log("⚠️ ধাপটা কাজ করেনি, আবার দেখছি…")
                    Thread.sleep(120)
                }
                step++
            }
        } finally {
            if (outcome == "done" || outcome == "stopped") {
                try { checkpoints.clear() } catch (_: Exception) {}
            } else if (outcome == "running") {
                // Interrupted without a clean outcome (error/kill path):
                // keep the checkpoint so the task can resume.
                saveCheckpoint(goal, currentStep, history, "paused")
            }
            overlay.setBubbleVisible(true)
            running.set(false)
            overlay.hideMarker()
            overlay.hidePointer()
            overlay.hideTakeover()
            overlay.hideDebugElements()
            onStepUpdate(0, 0, "", "idle")
            try { onFinished() } catch (_: Exception) {}
        }
    }

    private fun waitForScreenChange(a11y: PilotAccessibilityService, before: String, maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (!stopRequested && System.currentTimeMillis() < deadline) {
            Thread.sleep(45)
            if (a11y.screenText() != before) return true
        }
        return false
    }

    private fun waitForPackageChange(beforePkg: String, maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (!stopRequested && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
            if (PilotAccessibilityService.currentPackage != beforePkg &&
                PilotAccessibilityService.currentPackage.isNotBlank()
            ) return true
        }
        return false
    }

    private fun isNearBlack(bitmap: android.graphics.Bitmap): Boolean {
        return try {
            var dark = 0; var total = 0
            val stepX = (bitmap.width / 16).coerceAtLeast(1)
            val stepY = (bitmap.height / 16).coerceAtLeast(1)
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    val px = bitmap.getPixel(x, y)
                    val lum = (android.graphics.Color.red(px) + android.graphics.Color.green(px) +
                        android.graphics.Color.blue(px)) / 3
                    if (lum < 12) dark++
                    total++; x += stepX
                }
                y += stepY
            }
            total > 0 && dark * 100 / total >= 92
        } catch (_: Exception) { false }
    }

    private fun hasFollowUpAction(goal: String): Boolean {
        val low = goal.lowercase()
        val markers = listOf(
            "তারপর", "then", "এরপর", "প্রথম", "দ্বিতীয়", "first", "second",
            "চালাও", "চালা", "play", "ক্লিক", "ট্যাপ", "click", "tap",
            "পাঠা", "send", "লাইক", "like", "subscribe", "সাবস্ক্রাইব",
            "download", "ডাউনলোড", "comment", "কমেন্ট", "call করে"
        )
        return markers.any { it in low }
    }

    private val trainingStore by lazy { TrainingStore.get(context) }
    private val macroStore by lazy { MacroStore.get(context) }

    /** Replay a previously learned non-sensitive macro with live element matching & full safety gating. */
    private fun replayMacro(macro: SavedMacro, goal: String): Boolean {
        val a11y = PilotAccessibilityService.instance ?: return false
        val t0 = System.currentTimeMillis()
        log("⚡ Macro চালু (${macro.steps.size} ধাপ): ${macro.goal}")
        overlay.showStatus("⚡ Macro: ${macro.goal.take(26)}", showStop = true)
        onStepUpdate(1, macro.steps.size, goal, "⚡ Macro replay")
        for ((idx, step) in macro.steps.withIndex()) {
            if (stopRequested) return false
            val liveElems = a11y.screenElements()
            val action = step.toAgentAction(liveElems)
            val (w, h) = a11y.realScreenSize()
            val targetText = if (action.x in 0..1000 && action.y in 0..1000)
                a11y.nodeTextAt(action.x * w / 1000, action.y * h / 1000) else ""
            val needsGate = settings.approveEveryTap && action.action in setOf("tap", "long_press", "type") ||
                SafetyGate.needsApproval(action, goal, targetText) ||
                (action.action == "type" && a11y.focusedIsPassword())
            if (needsGate) {
                val approved = awaitApproval(action, targetText)
                overlay.hideMarker()
                if (!approved || stopRequested) {
                    macroStore.recordReplayOutcome(macro.id, false, System.currentTimeMillis() - t0)
                    return false
                }
            }
            if (action.x in 0..1000 && action.y in 0..1000 &&
                action.action in setOf("tap", "long_press", "type")
            ) {
                val label = if (settings.debugOverlay) step.targetLabel.take(30) else ""
                overlay.animatePointer(action.x * w / 1000, action.y * h / 1000, label)
                Thread.sleep(30)
                overlay.pointerClick(action.x * w / 1000, action.y * h / 1000)
            }
            val before = a11y.screenText()
            onStepUpdate(idx + 1, macro.steps.size, goal, "⚡ ${step.targetLabel.ifBlank { step.action }}")
            val res = execute(action, a11y, w, h)
            overlay.hideMarker()
            if (!res.ok) {
                log("⚠️ Macro ধাপ ${idx + 1} ব্যর্থ — AI মোডে যাচ্ছি")
                macroStore.recordReplayOutcome(macro.id, false, System.currentTimeMillis() - t0)
                return false
            }
            waitForScreenChange(a11y, before, 750L)
            Thread.sleep(50)
        }
        val elapsed = System.currentTimeMillis() - t0
        macroStore.recordReplayOutcome(macro.id, true, elapsed)
        TokenTracker.recordZeroLlmHit(macro.steps.size * 650L)
        outcome = "done"
        overlay.showStatus("✅ Macro শেষ (${elapsed}ms)")
        log("✅ Macro সম্পন্ন (${elapsed}ms, 0 LLM call)")
        speak("হয়ে গেছে")
        main.postDelayed({ overlay.hideStatus() }, 1800)
        return true
    }
    private fun learnedText(
        goalQuery: String,
        liveElems: List<ScreenElement>,
        screenSig: String,
        compact: Boolean
    ): String {
        val pkg = PilotAccessibilityService.currentPackage
        val cap = if (compact) 8 else 24
        val spots = try {
            trainingStore.spotsFor(pkg, screenSig, goalQuery).take(cap)
        } catch (_: Exception) { emptyList() }
        val starter = try {
            trainingStore.starterHintsFor(pkg)
        } catch (_: Exception) { emptyList() }
        return buildString {
            if (starter.isNotEmpty()) {
                append(if (compact) "Hints: " else "App starter UI hints:\n")
                if (compact) append(starter.joinToString("; ")).append('\n')
                else starter.forEach { append("- ").append(it).append('\n') }
            }
            if (spots.isNotEmpty()) {
                append(if (compact) "Learned:\n" else "Learned locations in this app (live-synced):\n")
                spots.forEach { s ->
                    // Cross-check against live screen elements so saved spots never supply stale coordinates.
                    val live = (if (s.resId.isNotBlank() && s.label.isNotBlank()) {
                        liveElems.singleOrNull {
                            it.resId.equals(s.resId, ignoreCase = true) &&
                                it.label.equals(s.label, ignoreCase = true)
                        }
                    } else null) ?: liveElems.singleOrNull {
                        s.resId.isNotBlank() && it.resId.equals(s.resId, ignoreCase = true)
                    } ?: liveElems.singleOrNull {
                        s.label.isNotBlank() && it.label.equals(s.label, ignoreCase = true)
                    }
                    val cx = live?.cx ?: s.x
                    val cy = live?.cy ?: s.y
                    val idTag = if (live != null) "★ ${live.id} " else ""
                    if (compact) {
                        append("L ").append(idTag).append(cx).append(',').append(cy).append(' ').append(s.label.take(28)).append('\n')
                    } else {
                        val res = if (s.resId.isNotBlank()) " #${s.resId}" else ""
                        val ref = if (live != null) " [${live.id}]" else ""
                        append("[learned$ref @ $cx,$cy] ${s.label}$res (x${s.count})\n")
                    }
                }
            }
        }
    }

    private fun describe(a: AgentAction): String = when (a.action) {
        "tap" -> "👆 Tap (${a.x},${a.y}) ${a.reason}"
        "long_press" -> "👆 Long-press (${a.x},${a.y}) ${a.reason}"
        "type" -> "⌨️ লিখছি: \"${a.text.take(60)}\""
        "swipe" -> "↕️ Swipe ${a.reason}"
        "scroll_down" -> "⬇️ Scroll down"
        "scroll_up" -> "⬆️ Scroll up"
        "back" -> "⬅️ Back"
        "home" -> "🏠 Home"
        else -> "${a.action} ${a.reason}"
    }

    private fun awaitApproval(action: AgentAction, targetText: String): Boolean {
        val latch = CountDownLatch(1)
        var result = false
        speak("অনুমতি লাগবে")
        val detail = buildString {
            if (targetText.isNotBlank()) append("বাটন/জায়গা: \"$targetText\"\n")
            append(action.reason)
        }
        overlay.askApproval(describe(action), detail) { approved ->
            result = approved; latch.countDown()
        }
        // 60s timeout = deny; STOP also releases the gate.
        val deadline = System.currentTimeMillis() + 60_000
        while (!latch.await(300, TimeUnit.MILLISECONDS)) {
            if (stopRequested || System.currentTimeMillis() > deadline) {
                overlay.hideApproval(); return false
            }
        }
        return result
    }

    private data class ExecResult(val ok: Boolean, val viaNodeClick: Boolean = false)

    private fun execute(action: AgentAction, a11y: PilotAccessibilityService, w: Int, h: Int): ExecResult {
        fun px(v: Int, total: Int) = (v.coerceIn(0, 1000) * total / 1000f)
        return when (action.action) {
            "tap", "long_press" -> {
                if (action.x !in 0..1000 || action.y !in 0..1000) ExecResult(false)
                else {
                    val tx = action.x * w / 1000
                    val ty = action.y * h / 1000
                    val touchFirst = action.action == "long_press" || TapStrategy.preferTouchGesture(
                        PilotAccessibilityService.currentPackage,
                        a11y.isInsideWebViewAt(tx, ty)
                    )
                    if (!touchFirst && a11y.clickAt(tx, ty)) {
                        ExecResult(true, viaNodeClick = true)
                    } else {
                        ExecResult(awaitGesture { done ->
                            a11y.tap(px(action.x, w), px(action.y, h), action.action == "long_press", done)
                        })
                    }
                }
            }
            "type" -> {
                if (action.text.isBlank()) {
                    log("⌨️ খালি লেখা — field মুছব না"); return ExecResult(false)
                }
                // Only tap first when the target really is an editable field —
                // never let a "type" action press a Send/Submit button.
                if (action.x in 0..1000 && action.y in 0..1000 &&
                    a11y.isEditableAt((action.x * w / 1000), (action.y * h / 1000))
                ) {
                    awaitGesture { done -> a11y.tap(px(action.x, w), px(action.y, h), false, done) }
                    Thread.sleep(250)
                }
                if (a11y.focusedIsPassword()) {
                    log("🔒 Password field — নিজে লিখুন"); ExecResult(false)
                } else {
                    val viaIme = DivePilotImeService.instance?.commitAgentText(action.text) == true
                    if (viaIme) ExecResult(true) else ExecResult(a11y.typeText(action.text))
                }
            }
            "swipe" -> ExecResult(awaitGesture { done ->
                a11y.swipe(px(action.x, w), px(action.y, h), px(action.x2, w), px(action.y2, h), done)
            })
            "scroll_down" -> ExecResult(awaitGesture { done ->
                a11y.swipe(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.30f, done)
            })
            "scroll_up" -> ExecResult(awaitGesture { done ->
                a11y.swipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.72f, done)
            })
            "enter" -> ExecResult(
                a11y.enter() || DivePilotImeService.instance?.performEnterOrSearch() == true
            )
            "back" -> ExecResult(a11y.back())
            "home" -> ExecResult(a11y.home())
            "recents" -> ExecResult(a11y.recents())
            else -> ExecResult(false)
        }
    }

    private fun awaitGesture(block: ((Boolean) -> Unit) -> Unit): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        main.post { block { result -> ok = result; latch.countDown() } }
        latch.await(4, TimeUnit.SECONDS)
        return ok
    }

    private fun awaitTakeover(reason: String): Boolean {
        val latch = CountDownLatch(1)
        var resumed = false
        overlay.askTakeover(reason) { result ->
            resumed = result
            latch.countDown()
        }
        while (!stopRequested && !latch.await(400, TimeUnit.MILLISECONDS)) {
            // Wait patiently while user completes login/OTP/CAPTCHA.
        }
        if (stopRequested) overlay.hideTakeover()
        return resumed && !stopRequested
    }

    private fun fail(message: String) {
        if (outcome == "running") outcome = "paused"
        log(message)
        overlay.showStatus(message.take(90))
        speak("কাজটা হয়নি, app-এর log দেখুন")
        main.postDelayed({ overlay.hideStatus() }, 3000)
    }
}
