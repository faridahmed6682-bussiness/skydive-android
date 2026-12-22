package com.farid.divepilot

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Skydive-like loop: screenshot -> vision model -> annotate -> (approval) -> act -> repeat.
 * Supports safe batch Action Chunking (abort-on-change) and mid-task voice steering.
 * Interrupt any time via stop() (bubble long-press, STOP button, or saying stop).
 */
class AgentEngine(
    private val context: Context,
    private val settings: Settings,
    private val overlay: OverlayController,
    @Volatile var log: (String) -> Unit,
    @Volatile var speak: (String) -> Unit,
    @Volatile var onFinished: () -> Unit = {},
    @Volatile var onStepUpdate: (step: Int, maxSteps: Int, detail: String, phase: String) -> Unit = { _, _, _, _ -> },
    @Volatile var onLiveFrameEvent: (reason: String, force: Boolean) -> Unit = { _, _ -> }
) {
    private val checkpoints = CheckpointStore(context)
    @Volatile private var outcome = "running" // running|done|paused|stopped
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    @Volatile private var stopRequested = true
    private var worker: Thread? = null
    private val pendingSteering = ConcurrentLinkedQueue<String>()
    private class PrefetchedPrep(
        val skillBlock: String,
        val workerBatch: List<AgentAction>? = null,
        val laneLabel: String = ""
    )
    private val prefetcher = SpeculativePrefetcher<PrefetchedPrep>()

    fun isRunning(): Boolean = running.get()

    /** Redirect the currently running task without losing progress or bypassing safety gates. */
    fun steer(instruction: String): Boolean {
        val clean = instruction.trim()
        if (clean.isBlank() || !running.get() || stopRequested) return false
        pendingSteering.add(clean)
        prefetcher.cancel()
        log("🎙️ লাইভ নির্দেশ গ্রহণ: $clean")
        return true
    }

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

    private fun stealth(): Boolean = settings.stealthExecution

    private fun uiStatus(text: String, showStop: Boolean = false) {
        if (!stealth()) overlay.showStatus(text, showStop = showStop)
    }

    private fun notifyStep(step: Int, maxSteps: Int, detail: String, phase: String) {
        AgentService.updateProgress(step, phase, detail)
        onStepUpdate(step, maxSteps, detail, phase)
    }

    fun stop(clearCheckpoint: Boolean = true) {
        if (stopRequested && !running.get()) {
            if (clearCheckpoint) checkpoints.clear()
            return // idle STOP: no-op, no spam
        }
        stopRequested = true
        outcome = if (clearCheckpoint) "stopped" else "paused"
        if (clearCheckpoint) checkpoints.clear()
        prefetcher.cancel()
        ModelClient.cancelActive()
        overlay.hideMarker(); overlay.hidePointer(); overlay.hideApproval(); overlay.hideTakeover(); overlay.hideDebugElements()
        uiStatus("🛑 থামানো হয়েছে", showStop = false)
        notifyStep(0, 0, "থামানো হয়েছে", "idle")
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
        pendingSteering.clear()
        var currentStep = resumeStep
        val runStartMs = System.currentTimeMillis()
        val actionCacheFile = java.io.File(context.filesDir, "divepilot-action-cache.json")
        val autoTier0File = java.io.File(context.filesDir, "divepilot-auto-tier0.json")
        val appPolicyFile = java.io.File(context.filesDir, "divepilot-app-policy.json")
        val userMemoryFile = java.io.File(context.filesDir, "divepilot-user-memory.json")
        val appExpFile = java.io.File(context.filesDir, "divepilot-app-experience.json")
        val iconCacheFile = java.io.File(context.filesDir, "divepilot-icon-cache.json")
        SkydiveActionCache.loadOnce(actionCacheFile)
        AutoTier0Store.loadOnce(autoTier0File)
        AppPolicyStore.loadOnce(appPolicyFile)
        UserMemoryStore.loadOnce(userMemoryFile)
        AppExperienceMemory.loadOnce(appExpFile)
        IconLabelCache.loadOnce(iconCacheFile)
        val prewarmLanes = settings.lanes()
        if (prewarmLanes.isNotEmpty()) {
            ModelClient.prewarmEndpoints(prewarmLanes.map { it.baseUrl })
        }
        val macroRecorder = if (resumeHistory.isEmpty() && settings.macrosEnabled) MacroRecorder(goal) else null
        val telemetry = StepTelemetry()
        var telemetrySummaryLogged = false
        var initialQuickFrame: PilotAccessibilityService.ScreenFrame? = null
        fun emitTelemetrySummaryOnce() {
            if (!telemetrySummaryLogged && telemetry.count > 0) {
                telemetrySummaryLogged = true
                val report = telemetry.formatTaskSummaryBn()
                if (report.isNotBlank()) log(report)
            }
        }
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
            // Zero-LLM local personal memory ("মনে রাখো আম্মু মানে নাজমা বেগম" / "remember ..."):
            if (resumeHistory.isEmpty()) {
                val remembered = PersonalMemoryParser.tryParseRememberCommand(goal)
                if (remembered != null) {
                    if (UserMemoryStore.remember(remembered.key, remembered.value)) {
                        UserMemoryStore.saveIfDirty(userMemoryFile)
                        TokenTracker.recordZeroLlmHit(500L)
                        outcome = "done"
                        uiStatus("✅ ${remembered.displayBn}")
                        log("🧠 ${remembered.displayBn} (0 LLM)")
                        speak(remembered.displayBn)
                        main.postDelayed({ overlay.hideStatus() }, 1800)
                        return
                    }
                }
            }
            val (goalAliasHint, resolvedGoal) = if (resumeHistory.isEmpty()) {
                UserMemoryStore.expandAliases(goal)
            } else {
                "" to goal
            }
            if (goalAliasHint.isNotBlank()) {
                log("🧠 মেমোরি থেকে চিনলাম: ${goalAliasHint.removePrefix("Aliases: ")}")
            }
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
                        uiStatus("✅ শেষ")
                        log("✅ ${quick.reason}")
                        speak("হয়ে গেছে")
                        main.postDelayed({ overlay.hideStatus() }, 1800)
                        return
                    }
                }
                // Zero-LLM direct label match (e.g. "Search চাপো", "tap Play") — still runs SafetyGate!
                if (a11yQuick != null) {
                    val quickFrame = a11yQuick.screenFrame()
                    val directTap = DirectLabelMatcher.match(resolvedGoal, quickFrame.elements)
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
                                uiStatus("✅ ${directTap.reason}")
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
                    } else {
                        initialQuickFrame = quickFrame
                    }
                }
            }
            val pkgBeforeLaunch = PilotAccessibilityService.currentPackage
            if (resumeHistory.isEmpty()) {
                AppLauncher.tryDirectIntent(context, resolvedGoal)?.let { desc ->
                    log("⚡ Direct Intent: $desc")
                    history.add("executed direct Android intent: $desc")
                    waitForPackageChange(pkgBeforeLaunch, 1500L)
                    if (!hasFollowUpAction(goal)) {
                        TokenTracker.recordZeroLlmHit(1200L)
                        outcome = "done"
                        uiStatus("✅ $desc")
                        log("✅ $desc")
                        speak("হয়ে গেছে")
                        main.postDelayed({ overlay.hideStatus() }, 1800)
                        return
                    }
                    val seqAfterIntent = PilotAccessibilityService.instance?.currentUiSeq() ?: 0L
                    if (PilotAccessibilityService.instance != null) {
                        PilotAccessibilityService.instance?.awaitUiEvent(seqAfterIntent, 220L)
                    } else {
                        Thread.sleep(160)
                    }
                }
            }
            val pkgBeforeAppLaunch = PilotAccessibilityService.currentPackage
            AppLauncher.tryLaunch(context, resolvedGoal)?.let { app ->
                log("📱 $app খুললাম")
                history.add("opened app $app directly by package intent")
                waitForPackageChange(pkgBeforeAppLaunch, 1800L)
                log("📱 এখন screen: ${PilotAccessibilityService.currentPackage}")
                if (resumeHistory.isEmpty() && FastLocalPlanner.isOpenOnlyGoal(goal) &&
                    PilotAccessibilityService.currentPackage != pkgBeforeAppLaunch
                ) {
                    TokenTracker.recordZeroLlmHit(900L)
                    outcome = "done"
                    uiStatus("✅ $app খোলা হয়েছে")
                    log("✅ $app খোলা হয়েছে")
                    speak("$app খুলে দিয়েছি")
                    main.postDelayed({ overlay.hideStatus() }, 1800)
                    return
                }
                // Fire safe Tier-0 deeplink immediately after app launch when available (skips 2-4 clicks).
                val launchedPkg = PilotAccessibilityService.currentPackage
                if (resumeHistory.isEmpty() && launchedPkg != pkgBeforeAppLaunch) {
                    skillPackStore.tryMatchDeeplink(launchedPkg, resolvedGoal)?.let { (dlRule, dlUri) ->
                        try {
                            val dlIntent = android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(dlUri)
                            ).apply {
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                setPackage(launchedPkg)
                            }
                            if (dlIntent.resolveActivity(context.packageManager) != null) {
                                val preDlSeq = PilotAccessibilityService.instance?.currentUiSeq() ?: 0L
                                context.startActivity(dlIntent)
                                skillPackStore.recordSkillOutcome(dlRule.id, true)
                                PilotAccessibilityService.instance?.awaitUiEvent(preDlSeq, 320L)
                                history.add("opened Tier-0 deeplink shortcut cleanly")
                                log("⚡ ডিপলিঙ্ক শর্টকাট (0 LLM): ${dlUri.take(60)}")
                                TokenTracker.recordZeroLlmHit(1100L)
                                if (!hasFollowUpAction(goal) &&
                                    (FastLocalPlanner.isOpenOnlyGoal(goal) || SkillPackStore.isQueryFulfilledDeeplink(dlUri))
                                ) {
                                    outcome = "done"
                                    uiStatus("✅ দ্রুত খোলা হয়েছে")
                                    speak("হয়ে গেছে")
                                    main.postDelayed({ overlay.hideStatus() }, 1800)
                                    return
                                }
                            }
                        } catch (_: Exception) {
                            skillPackStore.recordSkillOutcome(dlRule.id, false)
                        }
                    }
                }
                val seqAfterLaunch = PilotAccessibilityService.instance?.currentUiSeq() ?: 0L
                if (PilotAccessibilityService.instance != null) {
                    PilotAccessibilityService.instance?.awaitUiEvent(seqAfterLaunch, 180L)
                } else {
                    Thread.sleep(140)
                }
            }
            // AppAgentX Macro Replay: zero-LLM replay of previously learned safe multi-step workflows
            // (including parameterized 1-2 slot macros and alias-resolved goals).
            if (resumeHistory.isEmpty() && settings.macrosEnabled) {
                val matchedMacro = macroStore.findMatch(resolvedGoal) ?: macroStore.findMatch(goal)
                if (matchedMacro != null) {
                    val replayOk = replayMacro(matchedMacro, resolvedGoal)
                    if (replayOk) return
                    if (stopRequested) return
                    history.add("macro replay did not complete; continue cleanly with the live model")
                }
            }
            uiStatus("🪂 ভাবছি…", showStop = true)
            val allLanes = settings.lanes()
            if (allLanes.isNotEmpty()) {
                ModelClient.prewarmEndpoints(allLanes.map { it.baseUrl })
            }
            val plannerLanes = TierLaneSelector.selectPlannerLanes(
                allLanes, settings.plannerModel, settings.strictVisionRouting
            )
            var plan = HierarchicalPlanner.decompose(goal)
            val asyncPlannedSubgoals = java.util.concurrent.atomic.AtomicReference<List<String>?>(null)
            var asyncPlanAdopted = false
            // Run LLM task decomposition in parallel so Step 1 clicks immediately without a +1-2.5s blocking wait.
            if (resumeHistory.isEmpty() && (plan.isMultiStep || (goal.length > 70 && hasFollowUpAction(goal))) && plannerLanes.isNotEmpty()) {
                if (plan.isMultiStep) {
                    log("🧭 Plan (${plan.subgoals.size} ধাপ): ${plan.subgoals.joinToString(" → ")}")
                }
                Thread({
                    try {
                        if (!stopRequested) {
                            val planned = ModelClient.planTask(
                                plannerLanes, goal, PilotAccessibilityService.currentPackage,
                                isStopped = { stopRequested }
                            )
                            if (planned.size >= 2 && !stopRequested) {
                                asyncPlannedSubgoals.set(planned)
                            }
                        }
                    } catch (_: Exception) {}
                }, "divepilot-async-planner").apply { isDaemon = true; start() }
            } else if (plan.isMultiStep) {
                log("🧭 Plan (${plan.subgoals.size} ধাপ): ${plan.subgoals.joinToString(" → ")}")
            }
            val taskCounter = TaskProgressCounter.fromGoal(goal).apply {
                if (resumeHistory.isNotEmpty()) restoreFromHistory(resumeHistory)
            }
            if (taskCounter.isTracking) {
                log("🔢 টাস্ক কাউন্টার চালু: লক্ষ্য ${taskCounter.targetCount}টি ${taskCounter.spec?.unitLabel}")
            }
            val startPhase = buildString {
                if (taskCounter.isTracking) append("🔢 ${taskCounter.completed}/${taskCounter.targetCount} • ")
                append(plan.activeSubgoal?.take(24) ?: "ভাবছি…")
            }
            notifyStep(resumeStep, 0, goal, startPhase)
            val loopGuard = ActionLoopGuard()
            val blacklist = FailedActionBlacklist()
            val pendingSpots = PendingSpotBuffer()
            var forceScreenshot = false
            var forcePlannerNext = false
            var lastNoChange = false
            var consecutiveNoChange = 0
            var noCaptureNeedShotCount = 0
            var redundantNeedShotCount = 0
            var verifyRejectCount = 0
            var lastVerifySig = ""
            var lastStalledScrollPkgSig: Pair<String, String>? = null
            var handedOffScreen: HandedOffScreen? = initialQuickFrame?.let { qf ->
                val (qKbOpen, qKbTop) = PilotAccessibilityService.instance?.keyboardBoundsNorm() ?: (false to 1000)
                HandedOffScreen(
                    pkg = qf.pkg,
                    elements = qf.elements,
                    screenSig = TrainingContext.signature(qf.elements),
                    uiSeq = qf.seq,
                    kbOpen = qKbOpen,
                    kbTop = qKbTop
                )
            }
            var activeSweepSeed: PageBatchSweeper.SweepSeed? = null
            val sweptRowKeys = LinkedHashSet<String>()
            val spriteTriedSigs = HashSet<String>()
            val firedCacheKeysThisRun = HashSet<String>()
            val pendingCachePromotions = ArrayList<Triple<String, String, String>>()
            val pendingCachePayloads = ArrayList<SkydiveActionCache.Entry>()
            var lastZeroLlmCacheTap: Triple<String, String, String>? = null
            var lastZeroLlmAutoTier0Key: Pair<String, String>? = null
            var lastPromptPkg = ""
            var lastPromptElems: List<ScreenElement> = emptyList()
            var lastTapPointForRoi: Pair<Int, Int>? = null
            var emptySweepScrolls = 0
            var step = resumeStep
            while (!stopRequested) {
                currentStep = step
                if (stopRequested) return
                val a11y = PilotAccessibilityService.instance
                if (a11y == null) {
                    fail("Accessibility চালু নেই — Settings থেকে DivePilot চালু করুন"); return
                }
                if (!stealth()) overlay.hideMarker()
                if (handedOffScreen == null) {
                    Thread.sleep(if (step == resumeStep) 40 else 15)
                }
                if (stopRequested) return

                // Apply any mid-task Live voice steering immediately before capturing/planning next step.
                val steers = ArrayList<String>()
                while (true) {
                    val s = pendingSteering.poll() ?: break
                    steers.add(s)
                }
                if (steers.isNotEmpty()) {
                    prefetcher.cancel()
                    asyncPlannedSubgoals.set(null)
                    asyncPlanAdopted = true
                    handedOffScreen = null
                    activeSweepSeed = null
                    sweptRowKeys.clear()
                    emptySweepScrolls = 0
                    steers.forEach { st ->
                        history.add("USER VOICE STEERING (HIGHEST PRIORITY): $st")
                        log("🧭 Steering প্রয়োগ হচ্ছে: $st")
                    }
                    forceScreenshot = CaptureService.instance != null
                    forcePlannerNext = true
                    notifyStep(step, 0, goal, "নির্দেশ বদলানো হচ্ছে…")
                } else if (!asyncPlanAdopted && step > resumeStep) {
                    asyncPlannedSubgoals.getAndSet(null)?.let { planned ->
                        if (planned.size >= 2) {
                            plan = TaskPlan(subgoals = planned, currentIndex = 0)
                            asyncPlanAdopted = true
                            log("🧭 Planner (${planned.size} ধাপ): ${planned.joinToString(" → ")}")
                        }
                    }
                }

                val tStepStart = System.currentTimeMillis()
                val deadlineRouter = StepDeadlineRouter(tStepStart)
                val prevStepNoChange = lastNoChange
                val beforePkg = PilotAccessibilityService.currentPackage
                val liveSeqNow = a11y.currentUiSeq()
                val reusedFrame = handedOffScreen?.takeIf {
                    it.isReusable(beforePkg, liveSeqNow, steers.isNotEmpty())
                }
                handedOffScreen = null
                val (kbOpenThisStep, kbTopThisStep) = if (reusedFrame != null) {
                    reusedFrame.kbOpen to reusedFrame.kbTop
                } else {
                    a11y.keyboardBoundsNorm()
                }
                val screenElems = reusedFrame?.elements ?: a11y.screenElements()
                val richTree = TreePolicy.isRichTree(screenElems)
                val screenSig = reusedFrame?.screenSig ?: TrainingContext.signature(screenElems)
                val richCacheSig = ActionCacheScreenFingerprint.build(
                    beforePkg,
                    PilotAccessibilityService.currentActivity,
                    screenElems,
                    kbOpenThisStep
                )
                val appVersionCode = AppVersionHelper.getVersionCode(context, beforePkg)
                val treeMs = (System.currentTimeMillis() - tStepStart).coerceAtLeast(0L)
                val contentApp = TreePolicy.isContentDependentPackage(beforePkg)
                val wantScreenshot = TreePolicy.shouldCaptureScreenshot(
                    richTree = richTree,
                    explicitRequested = forceScreenshot || forcePlannerNext,
                    consecutiveNoChange = consecutiveNoChange,
                    isStuck = loopGuard.isStuck,
                    firstStep = step == resumeStep,
                    contentApp = contentApp
                )
                val capture = CaptureService.instance
                val canA11yShot = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                val useTextOnly = !wantScreenshot || (capture == null && !canA11yShot && screenElems.isNotEmpty())
                if (wantScreenshot && capture == null && !canA11yShot && screenElems.isNotEmpty()) {
                    log("ℹ️ Screen capture বন্ধ — Accessibility Tree দিয়েই চেষ্টা করছি")
                }
                val usedPlannerThisStep = forcePlannerNext || loopGuard.isStuck || consecutiveNoChange >= 1
                forceScreenshot = false
                forcePlannerNext = false

                var w: Int
                var h: Int
                var b64: String? = null
                var cleanJpegForGrounding: String? = null
                var deferredGroundingBitmap: android.graphics.Bitmap? = null
                var blackFrame = false
                var preCallRoiCrop: ZoomCropRect? = null
                var preCallRoiImgSize: Pair<Int, Int> = 0 to 0
                var preStepGlobalHash = ""
                var preTapPatchHash = ""
                var combinedElems: List<ScreenElement> = screenElems
                var usedLane = ""
                var usedMs = 0L
                var shotMs = 0L

                val fastStartMs = System.currentTimeMillis()
                val fastCacheGoal = plan.activeSubgoal?.takeIf { it.isNotBlank() } ?: goal
                var activeTier0SkillId: String? = null
                var activeTier0Rule: SkillRule? = null
                val sweepSeedNow = activeSweepSeed
                val sweepAbort = sweepSeedNow != null && (
                    beforePkg != sweepSeedNow.pkg ||
                        PageBatchSweeper.hasBlockingPopup(screenElems) ||
                        taskCounter.isComplete ||
                        AppPolicyStore.requiresEveryTapApproval(beforePkg)
                    )
                if (sweepAbort) {
                    activeSweepSeed = null
                    if (!taskCounter.isComplete && beforePkg == sweepSeedNow?.pkg &&
                        PageBatchSweeper.hasBlockingPopup(screenElems)
                    ) {
                        forcePlannerNext = true
                        forceScreenshot = CaptureService.instance != null
                        log("🛡️ পপআপ/সীমা সতর্কতা — AI মোডে যাচাই করছি")
                    }
                }
                val activeSweepNow = activeSweepSeed
                val sweepFastCandidate = if (activeSweepNow != null &&
                    !usedPlannerThisStep &&
                    !lastNoChange &&
                    !taskCounter.isComplete
                ) {
                    val nextTarget = PageBatchSweeper.pickNextTarget(screenElems, activeSweepNow, sweptRowKeys)
                    if (nextTarget != null) {
                        AgentAction(
                            action = "tap",
                            x = nextTarget.cx,
                            y = nextTarget.cy,
                            targetId = nextTarget.id,
                            reason = "⚡ PageSweep: ${nextTarget.label.take(22)} (${nextTarget.context.ifBlank { nextTarget.id }.take(18)})",
                            confidence = 0.97
                        )
                    } else if (activeSweepNow.allowAutoScroll && taskCounter.remaining > 0 && emptySweepScrolls < 2 &&
                        !PageBatchSweeper.hasEndOfResults(screenElems)
                    ) {
                        AgentAction(
                            action = "scroll_down",
                            reason = "⚡ PageSweep পরবর্তী পাতা স্ক্রল",
                            confidence = 0.95
                        )
                    } else {
                        activeSweepSeed = null
                        if (!taskCounter.isComplete && !PageBatchSweeper.isCurrentPageOnlyGoal(goal)) {
                            forcePlannerNext = true
                            val ended = PageBatchSweeper.hasEndOfResults(screenElems)
                            history.add(
                                if (ended) "[PageSweep] Reached 'End of results' for this search query; search a different name or switch tabs."
                                else "[PageSweep] Visible list finished after scrolling; try scroll_up/scroll_left/scroll_right, switch tabs, or search next query."
                            )
                        }
                        null
                    }
                } else null

                val fastCandidate = sweepFastCandidate ?: if (!usedPlannerThisStep && !lastNoChange &&
                    !taskCounter.isTracking
                ) {
                    val currentCacheKey = SkydiveActionCache.intentCacheKey(beforePkg, richCacheSig, fastCacheGoal)
                        ?: SkydiveActionCache.cacheKey(beforePkg, richCacheSig, fastCacheGoal)
                    val directHit = SkydiveFastPath.tryMatch(
                        goal = goal,
                        activeSubgoal = plan.activeSubgoal,
                        elements = screenElems,
                        recentHistory = history,
                        lastNoChange = lastNoChange
                    ) ?: if (currentCacheKey !in firedCacheKeysThisRun) {
                        SkydiveActionCache.lookup(
                            pkg = beforePkg,
                            screenSig = richCacheSig,
                            goal = fastCacheGoal,
                            elements = screenElems,
                            recentHistory = history,
                            appVersion = appVersionCode,
                            requireVerifiedTrust = true
                        )
                    } else null
                    val resolved = directHit ?: skillPackStore.tryMatchExecutableSkill(
                        pkg = beforePkg,
                        goal = fastCacheGoal,
                        liveElements = screenElems,
                        recentHistory = history
                    )?.let { (rule, act) ->
                        activeTier0SkillId = rule.id
                        activeTier0Rule = rule
                        act
                    } ?: AutoTier0Store.lookup(
                        pkg = beforePkg,
                        goal = fastCacheGoal,
                        liveElements = screenElems,
                        recentHistory = history
                    ) ?: CandidateRanker.tryHighConfidenceMatch(
                        goal = goal,
                        activeSubgoal = plan.activeSubgoal,
                        elements = screenElems,
                        recentHistory = history,
                        lastNoChange = lastNoChange
                    )
                    resolved?.takeUnless { cand ->
                        val candEl = screenElems.firstOrNull { it.id == cand.targetId }
                        blacklist.isBlacklisted(screenSig, cand) ||
                            (cand.action in setOf("tap", "long_press") && candEl != null &&
                                AppExperienceMemory.isKnownBroken(beforePkg, screenSig, candEl.resId, candEl.label))
                    }
                } else null

                val rawBatch: List<AgentAction>
                var uiPayload = ""
                val plannerTier: String
                var parallelSkillBlock: String? = null
                if (fastCandidate != null) {
                    val isCacheHit = fastCandidate.reason.startsWith("⚡ ActionCache")
                    val isSkillHit = fastCandidate.reason.startsWith("⚡ SkillExec")
                    val isAutoTier0Hit = fastCandidate.reason.startsWith("⚡ AutoTier0")
                    val isSweepHit = fastCandidate.reason.startsWith("⚡ PageSweep")
                    val isRankHit = fastCandidate.reason.startsWith("⚡ দ্রুত র‍্যাংক")
                    if (!isSkillHit) {
                        activeTier0SkillId = null
                        activeTier0Rule = null
                    }
                    if (isCacheHit) {
                        val ck = SkydiveActionCache.intentCacheKey(beforePkg, richCacheSig, fastCacheGoal)
                            ?: SkydiveActionCache.cacheKey(beforePkg, richCacheSig, fastCacheGoal)
                        firedCacheKeysThisRun.add(ck)
                        lastZeroLlmCacheTap = Triple(beforePkg, richCacheSig, fastCacheGoal)
                    } else if (isAutoTier0Hit) {
                        lastZeroLlmAutoTier0Key = beforePkg to fastCacheGoal
                    }
                    val size = a11y.realScreenSize()
                    w = size.first; h = size.second
                    // Upgrade Tier-0 search tap into a composite 0-LLM (tap -> type -> enter) batch when query exists.
                    val tier0Rule = activeTier0Rule
                    rawBatch = if (isSkillHit && tier0Rule != null && !hasFollowUpAction(goal)) {
                        SkillPackStore.buildCompositeSearchBatch(tier0Rule, fastCandidate, fastCacheGoal)
                    } else {
                        listOf(fastCandidate)
                    }
                    usedLane = when {
                        isSweepHit -> "PageSweep (0 LLM)"
                        isCacheHit -> "ActionCache (0 LLM)"
                        isSkillHit && rawBatch.size > 1 -> "SkillExec Batch (0 LLM)"
                        isSkillHit -> "SkillExec Tier-0 (0 LLM)"
                        isAutoTier0Hit -> "AutoTier0 (0 LLM)"
                        isRankHit -> "CandidateRanker (0 LLM)"
                        else -> "Skydive FastPath (0 LLM)"
                    }
                    usedMs = (System.currentTimeMillis() - fastStartMs).coerceAtLeast(1L)
                    plannerTier = when {
                        isSweepHit -> "PageSweep"
                        isCacheHit -> "ActionCache"
                        isSkillHit -> "SkillExec"
                        isAutoTier0Hit -> "AutoTier0"
                        isRankHit -> "RankFast"
                        else -> "Skydive"
                    }
                    TokenTracker.recordZeroLlmHit(850L)
                    uiStatus(
                        if (taskCounter.isTracking) "ধাপ $step • ${taskCounter.completed}/${taskCounter.targetCount}"
                        else "⚡ ${fastCandidate.reason.take(26)}",
                        showStop = true
                    )
                    notifyStep(
                        step, 0, goal,
                        when {
                            isSweepHit -> if (taskCounter.isTracking) "🔢 ${taskCounter.completed}/${taskCounter.targetCount} • পেজ সুইপ" else "⚡ পেজ সুইপ (0 LLM)"
                            isCacheHit -> "⚡ ActionCache ক্লিক"
                            isSkillHit -> "⚡ স্কিল ফাস্ট ক্লিক"
                            isAutoTier0Hit -> "⚡ অটো-টিয়ার ০ ক্লিক"
                            isRankHit -> "⚡ র‍্যাংক ফাস্ট ক্লিক"
                            else -> "⚡ Skydive দ্রুত ক্লিক"
                        }
                    )
                } else {
                    if (useTextOnly) {
                        val size = a11y.realScreenSize()
                        w = size.first; h = size.second
                        // 1) Zero-ms local IconLabelCache lookup by (pkg, resId) for text-less icon buttons.
                        val cacheByRes = LinkedHashMap<String, String>()
                        for (el in IconCandidateSelector.selectUnlabeledIcons(combinedElems, 10)) {
                            IconLabelCache.lookupByResIdOnly(beforePkg, el.resId)?.let { lbl ->
                                cacheByRes[el.id] = lbl
                            }
                        }
                        if (cacheByRes.isNotEmpty()) {
                            combinedElems = IconSpriteBuilder.applyHints(combinedElems, cacheByRes)
                        }
                        // 2) Smart-gate Sprite Strip probe: NEVER stall fast voice commands when a clear labeled button already matches!
                        val remainingIcons = IconCandidateSelector.selectUnlabeledIcons(combinedElems, 10)
                        val spriteKey = "$beforePkg|$screenSig"
                        val shouldSpriteProbe = canA11yShot &&
                            deadlineRouter.allowExtraSpriteProbe() &&
                            !SpeculativePrefetchPolicy.isSensitivePackage(beforePkg) &&
                            IconCandidateSelector.shouldRunSpriteProbe(
                                goal = plan.activeSubgoal ?: goal,
                                elements = combinedElems,
                                remainingIcons = remainingIcons,
                                alreadyTriedThisScreen = spriteKey in spriteTriedSigs
                            )
                        if (shouldSpriteProbe && spriteTriedSigs.add(spriteKey) && !stopRequested) {
                            val needHideProbe = !stealth() || settings.showBubble
                            if (needHideProbe) overlay.prepareForCapture()
                            val probeBmp = try {
                                capture?.captureBitmap() ?: a11y.captureScreenshotBitmap(450L)
                            } finally {
                                if (needHideProbe) overlay.restoreAfterCapture()
                            }
                            if (probeBmp != null) {
                                try {
                                    if (!isNearBlack(probeBmp)) {
                                        val strip = IconSpriteBuilder.build(beforePkg, probeBmp, combinedElems)
                                        if (strip.cachedLabels.isNotEmpty()) {
                                            combinedElems = IconSpriteBuilder.applyHints(combinedElems, strip.cachedLabels)
                                        }
                                        if (strip.stripJpegBase64 != null && strip.unknownEntries.isNotEmpty() && !stopRequested) {
                                            val labeled = ModelClient.labelIconStrip(
                                                settings.lanes(), strip.stripJpegBase64, strip.unknownEntries,
                                                isStopped = { stopRequested }
                                            )
                                            if (labeled.isNotEmpty()) {
                                                strip.unknownEntries.forEach { entry ->
                                                    labeled[entry.id.lowercase()]?.let { name ->
                                                        IconLabelCache.put(beforePkg, entry.resId, entry.dHash, name)
                                                    }
                                                }
                                                combinedElems = IconSpriteBuilder.applyHints(
                                                    combinedElems,
                                                    strip.unknownEntries.mapNotNull { e ->
                                                        labeled[e.id.lowercase()]?.let { e.id to it }
                                                    }.toMap()
                                                )
                                                log("🧩 Sprite আইকন চেনা হয়েছে: ${labeled.size}টি (ক্যাশে সেভড)")
                                            }
                                        }
                                    }
                                } finally {
                                    probeBmp.recycle()
                                }
                            }
                        }
                        if (!stealth() && settings.debugOverlay) overlay.showDebugElements(combinedElems)
                        if (!stealth()) overlay.startPointerThinking()
                        val counterPrefix = if (taskCounter.isTracking) "🔢 ${taskCounter.completed}/${taskCounter.targetCount} • " else ""
                        val phaseLabel = counterPrefix + (plan.activeSubgoal?.let { "⚡ ${it.take(22)}" } ?: "দ্রুত দেখছি…")
                        uiStatus(if (taskCounter.isTracking) "ধাপ $step • ${taskCounter.completed}/${taskCounter.targetCount}" else "ধাপ $step", showStop = true)
                        notifyStep(step, 0, goal, phaseLabel)
                    } else {
                        val tShotStart = System.currentTimeMillis()
                        val useA11yFallbackShot = capture == null
                        if (useA11yFallbackShot && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
                            fail("Screen capture চালু নেই — app থেকে 'Screen চালু' করুন"); return
                        }
                        // Overlap skill pack lookup & embedding retrieval with screenshot capture/JPEG encoding.
                        val visionSkillGoal = plan.activeSubgoal ?: goal
                        val visionSkillStates = buildSet {
                            if (kbOpenThisStep) add("keyboard_open")
                            if (lastNoChange) add("no_change")
                            if (loopGuard.isStuck) add("stuck")
                        }
                        val visionSkillLatch = java.util.concurrent.CountDownLatch(1)
                        val visionSkillRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
                        Thread({
                            try {
                                skillPackStore.ensurePackForApp(beforePkg, visionSkillGoal) { }
                                visionSkillRef.set(
                                    AppSkillRegistry.promptFor(
                                        beforePkg,
                                        isStuck = loopGuard.isStuck || lastNoChange,
                                        goal = goal
                                    ) + skillPackStore.promptBlockWithEmbeddings(
                                        beforePkg,
                                        visionSkillGoal,
                                        settings.geminiKey(),
                                        liveElements = screenElems,
                                        activeStates = visionSkillStates
                                    )
                                )
                            } catch (_: Exception) {
                            } finally {
                                visionSkillLatch.countDown()
                            }
                        }, "divepilot-vision-skills").apply { isDaemon = true; start() }
                        // In stealth mode no chrome/pointer/status pill exists, avoiding capture flicker & delay.
                        val needHideChrome = !stealth() || settings.showBubble
                        if (needHideChrome) overlay.prepareForCapture()
                        var bitmap = if (capture != null) {
                            capture.captureBitmap()
                        } else {
                            // Freedive-style dialog-free fallback via AccessibilityService.takeScreenshot()
                            a11y.captureScreenshotBitmap()
                        }
                        if (bitmap == null && capture != null) {
                            Thread.sleep(200)
                            bitmap = capture.captureBitmap()
                        }
                        if (needHideChrome) overlay.restoreAfterCapture()
                        if (bitmap == null && useA11yFallbackShot && screenElems.isNotEmpty()) {
                            // Fallback cleanly to text-only if OS denied/rate-limited a11y screenshot.
                            val realSize = a11y.realScreenSize()
                            w = realSize.first; h = realSize.second
                            if (!stealth()) overlay.startPointerThinking()
                            if (visionSkillLatch.await(300L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                                parallelSkillBlock = visionSkillRef.get()
                            }
                            uiStatus("ধাপ $step", showStop = true)
                            notifyStep(step, 0, goal, "দ্রুত দেখছি…")
                        } else if (bitmap == null) {
                            fail("Screen পড়া যাচ্ছে না — Screen দেখা আবার চালু করে পুরো screen (entire screen) বেছে নিন")
                            return
                        } else {
                        // Coordinate scaling must match physical screen dimensions for accurate gestures.
                        val realSize = a11y.realScreenSize()
                        w = realSize.first; h = realSize.second
                        blackFrame = isNearBlack(bitmap)
                        if (!blackFrame) preStepGlobalHash = ModelClient.bitmapDHash(bitmap)
                        val effGroundingUrl = settings.effectiveGroundingBaseUrl()
                        val wantOmniShot = !blackFrame && !richTree && settings.omniParserUrl.isNotBlank()
                        val rawJpeg = if (wantOmniShot) ModelClient.screenshotBase64(bitmap, emptyList()) else null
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
                        // Enrich any text-less icon buttons from IconLabelCache (0ms) and optionally label new ones once via tiny Sprite Strip.
                        if (!blackFrame && !SpeculativePrefetchPolicy.isSensitivePackage(beforePkg)) {
                            val spriteKey = "$beforePkg|$screenSig"
                            val iconCands = IconCandidateSelector.selectUnlabeledIcons(combinedElems, 10)
                            if (iconCands.isNotEmpty()) {
                                val strip = IconSpriteBuilder.build(beforePkg, bitmap, combinedElems)
                                if (strip.cachedLabels.isNotEmpty()) {
                                    combinedElems = IconSpriteBuilder.applyHints(combinedElems, strip.cachedLabels)
                                }
                                val wantStripCall = deadlineRouter.allowExtraSpriteProbe() &&
                                    IconCandidateSelector.shouldRunSpriteProbe(
                                        goal = plan.activeSubgoal ?: goal,
                                        elements = combinedElems,
                                        remainingIcons = IconCandidateSelector.selectUnlabeledIcons(combinedElems, 10),
                                        alreadyTriedThisScreen = spriteKey in spriteTriedSigs
                                    )
                                if (wantStripCall && strip.stripJpegBase64 != null && strip.unknownEntries.isNotEmpty() &&
                                    spriteTriedSigs.add(spriteKey) && !stopRequested
                                ) {
                                    val labeled = ModelClient.labelIconStrip(
                                        settings.lanes(), strip.stripJpegBase64, strip.unknownEntries,
                                        isStopped = { stopRequested }
                                    )
                                    if (labeled.isNotEmpty()) {
                                        strip.unknownEntries.forEach { entry ->
                                            labeled[entry.id.lowercase()]?.let { name ->
                                                IconLabelCache.put(beforePkg, entry.resId, entry.dHash, name)
                                            }
                                        }
                                        combinedElems = IconSpriteBuilder.applyHints(
                                            combinedElems,
                                            strip.unknownEntries.mapNotNull { e ->
                                                labeled[e.id.lowercase()]?.let { e.id to it }
                                            }.toMap()
                                        )
                                        log("🧩 Sprite আইকন চেনা হয়েছে: ${labeled.size}টি (ক্যাশে সেভড)")
                                    }
                                }
                            }
                        }
                        val roiCandidate = if (!blackFrame && (!usedPlannerThisStep || lastNoChange)) {
                            RoiCropPlanner.selectRoiRect(
                                goal = fastCacheGoal,
                                elements = combinedElems,
                                imgW = bitmap.width,
                                imgH = bitmap.height,
                                lastNoChange = lastNoChange,
                                isStuck = loopGuard.isStuck,
                                lastTapX = lastTapPointForRoi?.first ?: -1,
                                lastTapY = lastTapPointForRoi?.second ?: -1,
                                richTree = richTree
                            )
                        } else null
                        val roiShot = roiCandidate?.let { crop ->
                            ModelClient.croppedRegionBase64(bitmap, crop, combinedElems, goal = fastCacheGoal)
                        }
                        if (roiShot != null && roiCandidate != null) {
                            b64 = roiShot
                            preCallRoiCrop = roiCandidate
                            preCallRoiImgSize = bitmap.width to bitmap.height
                        } else {
                            val maxDetailShot = !settings.tokenSaverEnabled || loopGuard.isStuck || lastNoChange ||
                                usedPlannerThisStep || step == resumeStep || ModelClient.shouldUseHighDetail(combinedElems)
                            b64 = ModelClient.screenshotBase64(
                                bitmap,
                                if (blackFrame) emptyList() else combinedElems,
                                maxDetail = maxDetailShot,
                                goal = fastCacheGoal
                            )
                        }
                        // Lazy-grounding optimization: keep bitmap only if needed for fallback grounding,
                        // avoiding eager double-JPEG compression on every step.
                        if (!blackFrame && settings.groundingEnabled && effGroundingUrl.isNotBlank()) {
                            deferredGroundingBitmap = bitmap
                        } else {
                            bitmap.recycle()
                        }
                        shotMs = (System.currentTimeMillis() - tShotStart).coerceAtLeast(0L)
                        if (blackFrame && combinedElems.isEmpty()) {
                            fail("এই screen security-র জন্য লুকানো (FLAG_SECURE) — নিজে খুলে আবার কাজ দিন")
                            return
                        }
                        if (!stealth() && settings.debugOverlay && !blackFrame) overlay.showDebugElements(combinedElems)
                        if (!stealth()) overlay.startPointerThinking()
                        if (visionSkillLatch.await(400L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            parallelSkillBlock = visionSkillRef.get()
                        }
                        val counterPrefix = if (taskCounter.isTracking) "🔢 ${taskCounter.completed}/${taskCounter.targetCount} • " else ""
                        val phaseLabel = counterPrefix + (plan.activeSubgoal?.let { "🪂 ${it.take(22)}" } ?: "স্ক্রিন দেখছি…")
                        uiStatus(if (taskCounter.isTracking) "ধাপ $step • ${taskCounter.completed}/${taskCounter.targetCount}" else "ধাপ $step", showStop = true)
                        notifyStep(step, 0, goal, phaseLabel)
                        }
                    }
                    val activeGoalForSkills = plan.activeSubgoal ?: goal
                    val tokenSaver = settings.tokenSaverEnabled
                    val learnedLabelSet = if (tokenSaver) {
                        try {
                            trainingStore.spotsFor(beforePkg, screenSig, activeGoalForSkills)
                                .mapNotNull { it.label.takeIf { s -> s.isNotBlank() } }
                                .toSet()
                        } catch (_: Exception) {
                            emptySet()
                        }
                    } else emptySet()
                    uiPayload = if (tokenSaver) {
                        val deltaComp = if (b64 == null && !usedPlannerThisStep && !lastNoChange &&
                            !loopGuard.isStuck && lastPromptPkg == beforePkg && lastPromptElems.isNotEmpty()
                        ) {
                            ElementCompressor.compressDelta(
                                previous = lastPromptElems,
                                current = combinedElems,
                                goal = activeGoalForSkills,
                                learnedLabels = learnedLabelSet
                            )
                        } else null
                        if (deltaComp != null) {
                            TokenTracker.recordSaved(deltaComp.estimatedSavedTokens)
                            deltaComp.text
                        } else {
                            val comp = ElementCompressor.compress(
                                combinedElems,
                                goal = activeGoalForSkills,
                                learnedLabels = learnedLabelSet
                            )
                            TokenTracker.recordSaved(comp.estimatedSavedTokens)
                            comp.text
                        }
                    } else {
                        combinedElems.joinToString("\n") { it.toPromptLine() }
                    }
                    lastPromptPkg = beforePkg
                    lastPromptElems = combinedElems
                    val (promptHistory, savedHistTok) = if (tokenSaver) {
                        HistoryPruner.prune(history, maxRecent = 10)
                    } else {
                        history to 0L
                    }
                    if (savedHistTok > 0L) TokenTracker.recordSaved(savedHistTok)
                    val activeStates = buildSet {
                        if (kbOpenThisStep) add("keyboard_open")
                        if (lastNoChange) add("no_change")
                        if (loopGuard.isStuck) add("stuck")
                    }
                    val prefetchedHit = if (!usedPlannerThisStep && b64 == null) {
                        prefetcher.takeMatching(
                            livePkg = beforePkg,
                            liveSig = screenSig,
                            liveSeq = liveSeqNow,
                            steeringPending = pendingSteering.isNotEmpty(),
                            waitMs = 1500L
                        )
                    } else {
                        prefetcher.cancel()
                        null
                    }
                    val prefetchedPrep = prefetchedHit?.first
                    val skillBlock = when {
                        prefetchedPrep != null && prefetchedPrep.skillBlock.isNotEmpty() -> prefetchedPrep.skillBlock
                        !parallelSkillBlock.isNullOrEmpty() -> parallelSkillBlock
                        else -> {
                            skillPackStore.ensurePackForApp(beforePkg, activeGoalForSkills) { msg -> log(msg) }
                            AppSkillRegistry.promptFor(
                                beforePkg,
                                isStuck = loopGuard.isStuck || lastNoChange,
                                goal = goal
                            ) + skillPackStore.promptBlockWithEmbeddings(
                                beforePkg,
                                activeGoalForSkills,
                                settings.geminiKey(),
                                liveElements = screenElems,
                                activeStates = activeStates
                            )
                        }
                    }
                    val chatBlock = if (ChatContextAnalyzer.isChatGoal(goal, beforePkg, screenElems)) {
                        ChatContextAnalyzer.toPromptBlock(ChatContextAnalyzer.extractThread(screenElems))
                    } else ""
                    val blacklistBlock = blacklist.promptBlock(screenSig)
                    val stepEstimatedChars = uiPayload.length + promptHistory.sumOf { it.length } + skillBlock.length + chatBlock.length
                    val stepLanes = if (usedPlannerThisStep) {
                        TierLaneSelector.selectPlannerLanes(
                            settings.lanes(), settings.plannerModel, settings.strictVisionRouting
                        )
                    } else {
                        val fastGroqOk = b64 == null && stepEstimatedChars <= 4_500 && !lastNoChange && !loopGuard.isStuck
                        TierLaneSelector.selectWorkerLanes(
                            settings.lanes(), settings.workerModel,
                            requireVision = b64 != null,
                            strictVision = settings.strictVisionRouting,
                            hasImage = b64 != null,
                            estimatedChars = stepEstimatedChars,
                            preferFastGroqForText = fastGroqOk
                        )
                    }
                    val specBatch = prefetchedPrep?.workerBatch
                    if (specBatch != null && specBatch.isNotEmpty() && !usedPlannerThisStep && b64 == null) {
                        plannerTier = "Prefetch"
                        usedLane = "${prefetchedPrep.laneLabel} [speculative]"
                        usedMs = prefetchedHit.second
                        rawBatch = specBatch
                    } else {
                        plannerTier = if (usedPlannerThisStep) "Planner" else "Worker"
                        val isChatTask = chatBlock.isNotBlank()
                        val useMinimalFast = tokenSaver && !usedPlannerThisStep && b64 == null &&
                            !lastNoChange && !loopGuard.isStuck && !isChatTask &&
                            !settings.approveEveryTap && !AppPolicyStore.requiresEveryTapApproval(beforePkg)
                        val allowEarlyPreGlide = !stealth() && !settings.approveEveryTap &&
                            !AppPolicyStore.requiresEveryTapApproval(beforePkg)
                        rawBatch = try {
                            ModelClient.nextActionBatchWithFailover(
                                stepLanes, goal, promptHistory,
                                "Pkg: $beforePkg\n" +
                                    plan.promptBlock() +
                                    taskCounter.promptBlock() +
                                    UserMemoryStore.promptBlock(beforePkg) +
                                    UserMemoryStore.aliasPromptBlock(goal) +
                                    AppExperienceMemory.promptBlock(beforePkg, screenSig) +
                                    (if (kbOpenThisStep) "Keyboard: OPEN covering bottom y>=$kbTopThisStep..1000. If your target is obscured beneath the keyboard, press enter or back to close keyboard.\n" else "") +
                                    skillBlock +
                                    blacklistBlock +
                                    chatBlock +
                                    (if (preCallRoiCrop != null) RoiCropPlanner.formatRoiPromptHint(preCallRoiCrop, preCallRoiImgSize.first, preCallRoiImgSize.second) else "") +
                                    (if (blackFrame) "NOTE: screenshot is black (secure/hidden content). Use ONLY the screen elements list below with exact IDs/centres; do not guess coordinates.\n" else "") +
                                    learnedText(
                                        goalQuery = plan.activeSubgoal ?: goal,
                                        liveElems = screenElems,
                                        screenSig = screenSig,
                                        compact = tokenSaver
                                    ) + uiPayload, b64,
                                log = { log(it) }, isStopped = { stopRequested },
                                onTiming = { laneLabel, ms -> usedLane = laneLabel; usedMs = ms },
                                tokenSaver = tokenSaver,
                                requireVision = b64 != null && settings.strictVisionRouting,
                                respectTierOrder = true,
                                allowChunking = settings.actionChunkingEnabled,
                                minimalFastProtocol = useMinimalFast,
                                onEarlyTargetId = { earlyId ->
                                    if (allowEarlyPreGlide && !stopRequested) {
                                        val earlyEl = combinedElems.firstOrNull { it.id.equals(earlyId, ignoreCase = true) }
                                        if (earlyEl != null && earlyEl.cx in 0..1000 && earlyEl.cy in 0..1000 &&
                                            !SafetyGate.needsApproval(
                                                AgentAction("tap", earlyEl.cx, earlyEl.cy, targetId = earlyEl.id),
                                                goal,
                                                earlyEl.label
                                            )
                                        ) {
                                            overlay.animatePointer(
                                                ClickPrecisionGuard.normToPx(earlyEl.cx, w),
                                                ClickPrecisionGuard.normToPx(earlyEl.cy, h),
                                                fastPath = true
                                            )
                                        }
                                    }
                                }
                            )
                        } catch (e: ModelException) {
                            deferredGroundingBitmap?.let { if (!it.isRecycled) it.recycle() }
                            deferredGroundingBitmap = null
                            fail("❌ ${e.message}"); return
                        } catch (e: Exception) {
                            deferredGroundingBitmap?.let { if (!it.isRecycled) it.recycle() }
                            deferredGroundingBitmap = null
                            fail("❌ Network/model error: ${e.message}"); return
                        }
                    }
                }
                if (stopRequested) {
                    deferredGroundingBitmap?.let { if (!it.isRecycled) it.recycle() }
                    deferredGroundingBitmap = null
                    return
                }
                val roiRemap = preCallRoiCrop
                val rawActionFirst = if (roiRemap != null && preCallRoiImgSize.first > 0 && preCallRoiImgSize.second > 0) {
                    val a0 = rawBatch.first()
                    if (a0.action in setOf("tap", "long_press", "type") && a0.targetId.isBlank() && a0.x in 0..1000 && a0.y in 0..1000) {
                        val (sx, sy) = ZoomCropHelper.mapCropPointToScreen(roiRemap, a0.x, a0.y, preCallRoiImgSize.first, preCallRoiImgSize.second)
                        a0.copy(x = sx, y = sy)
                    } else a0
                } else rawBatch.first()
                val rawAction = rawActionFirst
                val queuedFollowUps = if (settings.actionChunkingEnabled && rawBatch.size > 1) {
                    rawBatch.drop(1).map { ActionParser.resolveTarget(it, combinedElems) }
                } else emptyList()
                var action = ActionParser.resolveTarget(rawAction, combinedElems)
                val timingTag = if (usedMs > 0) " [$plannerTier • ${usedMs}ms • $usedLane]" else " [$plannerTier]"
                // Dual-Model Split: optional dedicated Grounding lane (Gemini Robotics ER 2 / UI-TARS / AutoGLM).
                var visuallyGrounded = false
                val groundingUrl = settings.effectiveGroundingBaseUrl()
                val groundingModelName = settings.effectiveGroundingModel()
                if (settings.groundingEnabled && groundingUrl.isNotBlank() &&
                    deadlineRouter.allowSecondaryGrounding(lastNoChange) &&
                    GroundingClient.shouldGroundFast(
                        action = action,
                        lastNoChange = lastNoChange,
                        workerWasVision = b64 != null,
                        dedicatedGroundingConfigured = settings.groundingBaseUrl.isNotBlank()
                    )
                ) {
                    val useZoomCrop = lastNoChange && action.x in 0..1000 && action.y in 0..1000
                    val cap = CaptureService.instance
                    var zoomCropInfo: ZoomCropRect? = null
                    var zoomImgW = 0
                    var zoomImgH = 0
                    val shot = if (useZoomCrop && !blackFrame) {
                        val cachedBmp = deferredGroundingBitmap?.takeIf { !it.isRecycled }
                        val bmp = cachedBmp ?: if (cap != null) {
                            val needHide = !stealth() || settings.showBubble
                            if (needHide) overlay.prepareForCapture()
                            val captured = cap.captureBitmap()
                            if (needHide) overlay.restoreAfterCapture()
                            captured
                        } else null
                        if (bmp != null) {
                            zoomImgW = bmp.width
                            zoomImgH = bmp.height
                            val cropped = ModelClient.croppedZoomBase64(bmp, action.x, action.y)
                            if (bmp !== deferredGroundingBitmap) bmp.recycle()
                            if (cropped != null) {
                                zoomCropInfo = cropped.first
                                cropped.second
                            } else null
                        } else null
                    } else cleanJpegForGrounding ?: deferredGroundingBitmap?.takeIf { !it.isRecycled }?.let {
                        ModelClient.screenshotBase64(it, emptyList(), maxDetail = true)
                    } ?: run {
                        if (cap != null && !blackFrame) {
                            val needHide = !stealth() || settings.showBubble
                            if (needHide) overlay.prepareForCapture()
                            val bmp = cap.captureBitmap()
                            if (needHide) overlay.restoreAfterCapture()
                            if (bmp != null) {
                                val j = ModelClient.screenshotBase64(bmp, emptyList(), maxDetail = true)
                                bmp.recycle()
                                j
                            } else null
                        } else null
                    }
                    if (!shot.isNullOrBlank()) {
                        val instruction = action.reason.ifBlank { action.subgoal.ifBlank { goal } }
                        val grounded = GroundingClient.refineCoordinate(
                            baseUrl = groundingUrl,
                            apiKey = settings.groundingKey(),
                            model = groundingModelName,
                            instruction = instruction,
                            cleanJpegBase64 = shot
                        )
                        if (grounded != null) {
                            val (finalX, finalY) = if (zoomCropInfo != null && zoomImgW > 0 && zoomImgH > 0) {
                                ZoomCropHelper.mapCropPointToScreen(
                                    zoomCropInfo, grounded.x, grounded.y, zoomImgW, zoomImgH
                                )
                            } else grounded.x to grounded.y
                            val tag = if (zoomCropInfo != null) "Zoom-Crop Grounding" else "Grounding"
                            log("🎯 $tag ($groundingModelName): (${action.x},${action.y}) → ($finalX,$finalY) [${grounded.elapsedMs}ms]")
                            action = action.copy(x = finalX, y = finalY, targetId = "")
                            visuallyGrounded = true
                        }
                    }
                }
                if (!blackFrame && action.action in setOf("tap", "long_press") && action.x in 0..1000 && action.y in 0..1000 &&
                    (!richTree || contentApp || action.targetId.isBlank())
                ) {
                    deferredGroundingBitmap?.takeIf { !it.isRecycled }?.let { bmp ->
                        if (preStepGlobalHash.isEmpty()) preStepGlobalHash = ModelClient.bitmapDHash(bmp)
                        preTapPatchHash = ModelClient.bitmapDHash(bmp, action.x, action.y)
                    }
                }
                deferredGroundingBitmap?.let { if (!it.isRecycled) it.recycle() }
                deferredGroundingBitmap = null
                if (action.subgoal.isNotBlank()) {
                    notifyStep(step, 0, goal, action.subgoal.take(30))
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
                if (blacklist.isBlacklisted(screenSig, action) &&
                    action.action in setOf("tap", "long_press", "type")
                ) {
                    history.add("BLOCKED: ${action.action} ${action.targetId.ifBlank { "(${action.x},${action.y})" }} already FAILED on this exact screen — choose a DIFFERENT element, scroll, or back.")
                    forceScreenshot = CaptureService.instance != null
                    forcePlannerNext = true
                    log("⛔ ব্ল্যাকলিস্টেড ব্যর্থ অ্যাকশন বাদ — Planner-কে নতুন পথ খুঁজতে বলছি")
                    step++
                    continue
                }
                when (loopGuard.evaluate(action, screenSig, lastNoChange)) {
                    LoopVerdict.WARN_SWITCH_STRATEGY -> {
                        history.add("LOOP WARNING: previous approach did NOT change the screen. " +
                            "Choose a DIFFERENT element from the list, scroll, or back. Do not repeat the same control.")
                        forceScreenshot = CaptureService.instance != null
                        forcePlannerNext = true
                        log("🔁 একই ধাপে স্ক্রিন বদলায়নি — Planner দিয়ে বিকল্প কৌশল নিচ্ছি")
                    }
                    LoopVerdict.STOP_STUCK -> {
                        val reasonTag = if (loopGuard.oscillationDetected) "oscillation (A↔B)" else "repeated stall"
                        // Self-heal poisoned zero-LLM cache/auto-tier0 entries whenever A<->B loop or stall hits.
                        lastZeroLlmCacheTap?.let { (cp, cs, cg) ->
                            SkydiveActionCache.recordFailure(cp, cs, cg)
                            lastZeroLlmCacheTap = null
                        }
                        lastZeroLlmAutoTier0Key?.let { (ap, ag) ->
                            AutoTier0Store.recordFailure(ap, ag)
                            lastZeroLlmAutoTier0Key = null
                        }
                        loopGuard.reset()
                        forceScreenshot = CaptureService.instance != null
                        forcePlannerNext = true
                        history.add("CRITICAL LOOP RECOVERY ($reasonTag): previous approach looped/stalled. " +
                            "Do NOT repeat recent taps or bouncing scrolls. Change strategy completely NOW — dismiss popup, use Search, press Back, or pick a different element.")
                        log("🔄 লুপ ($reasonTag) ধরা পড়েছে — Planner দিয়ে নতুন উপায়ে চালিয়ে যাচ্ছি")
                        onLiveFrameEvent("লুপ ধরা পড়েছে — নতুন কৌশল নিচ্ছি", false)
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
                        if (taskCounter.isTracking && !taskCounter.isComplete && taskCounter.shouldRejectPrematureDone()) {
                            forceScreenshot = CaptureService.instance != null
                            forcePlannerNext = true
                            history.add(
                                "COUNTER GUARD: only ${taskCounter.completed}/${taskCounter.targetCount} completed (${taskCounter.remaining} remaining). " +
                                    "Scroll or find the remaining items and complete ${taskCounter.targetCount} before returning done."
                            )
                            log("🔢 টাস্ক কাউন্টার: এখনও বাকি (${taskCounter.completed}/${taskCounter.targetCount}) — কাজ চালিয়ে যাচ্ছি")
                            step++
                            continue
                        }
                        // Fast zero-output-token pre-verifier (Gemini Decision 2/1, 20K RPD) before 20 RPD Planner.
                        val canVerify = !usedPlannerThisStep && plannerLanes.isNotEmpty() &&
                            (screenSig != lastVerifySig || verifyRejectCount < 2)
                        if (canVerify) {
                            val liveAfter = a11y.screenElements()
                            val liveAfterText = liveAfter.joinToString("\n") { it.toPromptLine() }
                            val gemKey = settings.geminiKey()
                            val fastDecision = if (gemKey.isNotBlank() && GeminiDecisionClient.isAvailable()) {
                                GeminiDecisionClient.evaluateDoneCheck(
                                    apiKey = gemKey,
                                    goal = goal,
                                    planBlock = plan.promptBlock(),
                                    screenSnippet = liveAfterText,
                                    recentHistory = history
                                )
                            } else null
                            if (fastDecision != null && fastDecision.clearlyNotDone && !stopRequested) {
                                lastVerifySig = screenSig
                                verifyRejectCount++
                                forceScreenshot = CaptureService.instance != null
                                forcePlannerNext = true
                                history.add("DECISION VERIFIER REJECTED done (prob=${"%.2f".format(fastDecision.probability)}): goal is NOT complete yet.")
                                log("⚡ Decision Verifier (${fastDecision.model}): কাজ বাকি (${(fastDecision.probability * 100).toInt()}%) • ${fastDecision.elapsedMs}ms")
                                step++
                                continue
                            }
                            if (fastDecision != null && fastDecision.clearlyDone) {
                                log("⚡ Decision Verifier (${fastDecision.model}): কাজ সম্পন্ন (${(fastDecision.probability * 100).toInt()}%) • ${fastDecision.elapsedMs}ms")
                            } else {
                                val verifyCap = if (!blackFrame) CaptureService.instance else null
                                val verifyShot = if (verifyCap != null) {
                                    val needHide = !stealth() || settings.showBubble
                                    if (needHide) overlay.prepareForCapture()
                                    val bmp = verifyCap.captureBitmap()
                                    if (needHide) overlay.restoreAfterCapture()
                                    if (bmp != null) {
                                        val j = ModelClient.screenshotBase64(bmp, liveAfter, maxDetail = true)
                                        bmp.recycle()
                                        j
                                    } else b64
                                } else b64
                                val verdict = ModelClient.verifyGoalCompletion(
                                    plannerLanes = TierLaneSelector.selectPlannerLanes(
                                        settings.lanes(), settings.plannerModel, settings.strictVisionRouting
                                    ),
                                    goal = goal,
                                    planBlock = plan.promptBlock(),
                                    screenText = liveAfterText,
                                    jpegBase64 = verifyShot,
                                    recentHistory = history,
                                    isStopped = { stopRequested }
                                )
                                if (verdict != null && !verdict.verified && !stopRequested) {
                                    lastVerifySig = screenSig
                                    verifyRejectCount++
                                    forceScreenshot = CaptureService.instance != null
                                    forcePlannerNext = true
                                    val hint = verdict.nextHint.ifBlank { verdict.reason }
                                    history.add("VERIFIER REJECTED done: goal NOT visibly complete yet. $hint")
                                    log("🔎 Verifier: কাজ এখনও বাকি — চালিয়ে যাচ্ছি ($hint)")
                                    step++
                                    continue
                                }
                            }
                        }
                        outcome = "done"
                        val learnedCount = pendingSpots.commitTo(trainingStore)
                        if (pendingCachePayloads.isNotEmpty()) {
                            for (i in pendingCachePayloads.indices) {
                                val (cp, cs, cg) = pendingCachePromotions[i]
                                val payload = pendingCachePayloads[i]
                                SkydiveActionCache.recordSuccess(
                                    pkg = cp,
                                    screenSig = cs,
                                    goal = cg,
                                    resId = payload.resId,
                                    label = payload.label,
                                    x = payload.x,
                                    y = payload.y,
                                    sensitive = false,
                                    appVersion = payload.appVersion,
                                    iconHash = payload.iconHash
                                )
                            }
                            pendingCachePromotions.clear()
                            pendingCachePayloads.clear()
                        }
                        if (learnedCount > 0) {
                            log("🧠 Verifier নিশ্চিত করেছে — $learnedCount টি পরিষ্কার UI ধাপ ট্রেনিং ডাটায় সেভ হলো")
                        }
                        macroRecorder?.buildIfSafe(System.currentTimeMillis() - runStartMs)?.let { saved ->
                            macroStore.saveOrUpdate(saved)
                            log("⚡ Macro সেভ হয়েছে (${saved.steps.size} ধাপ) — পরেরবার LLM ছাড়াই চলবে!")
                        }
                        val cleanWorkflowSteps = macroRecorder?.cleanStepsIfUntainted().orEmpty()
                        val learnedRules = SkillLearner.extractFromCleanSteps(cleanWorkflowSteps, goal)
                        if (learnedRules.isNotEmpty()) {
                            val newCount = skillPackStore.recordLearned(learnedRules)
                            val label = learnedRules.first().rule
                            log(
                                if (newCount > 0) "🧩 নতুন স্কিল শেখা হলো: $label"
                                else "🧩 স্কিল নিশ্চিত হলো (${learnedRules.size}টি)"
                            )
                        }
                        val stats = TokenTracker.snapshot()
                        if (stats.lastTaskCalls > 0) {
                            log("📊 Token: ${stats.lastTaskTotalTokens} used • ~${stats.lastTaskSavedTokens} saved (${stats.lastTaskSavedPercent}%)")
                        }
                        emitTelemetrySummaryOnce()
                        uiStatus("✅ শেষ")
                        notifyStep(0, 0, action.reason.ifBlank { "কাজ শেষ" }, "সম্পন্ন")
                        log("✅ ${action.reason.ifBlank { "কাজ শেষ" }}")
                        onLiveFrameEvent("কাজ শেষ হয়েছে", false)
                        speak("কাজ শেষ হয়েছে")
                        main.postDelayed({ overlay.hideStatus() }, 2000)
                        return
                    }
                    "ask" -> {
                        outcome = "paused"
                        history.add("ask: ${action.reason}")
                        saveCheckpoint(goal, step + 1, history, "paused")
                        uiStatus("❓ ${action.reason}")
                        notifyStep(step, 0, action.reason, "সিদ্ধান্ত লাগবে")
                        log("❓ ${action.reason}")
                        onLiveFrameEvent("ব্যবহারকারীর সিদ্ধান্ত দরকার", false)
                        speak("আপনার সিদ্ধান্ত লাগবে, app-এ দেখুন")
                        return
                    }
                    "takeover" -> {
                        log("🖐️ Human Takeover: ${action.reason.ifBlank { "এই ধাপটি নিজে করুন" }}")
                        notifyStep(step, 0, goal, "Human Takeover অপেক্ষা করছে…")
                        uiStatus("🖐️ নিজে সম্পন্ন করুন…", showStop = true)
                        onLiveFrameEvent("Human Takeover দরকার", false)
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
                        uiStatus("⏳ অপেক্ষা…", showStop = true)
                        history.add("wait: ${action.reason}")
                        val waitSeq = a11y.currentUiSeq()
                        a11y.awaitUiEvent(waitSeq, 900L)
                        step++
                        continue
                    }
                }
                // Live re-ground + magnetic snap right before SafetyGate, pointer animation, and click.
                // Skip redundant Accessibility tree rescan on fresh 0-LLM hits (just read < 5ms ago!).
                val tDispatchStart = System.currentTimeMillis()
                var execAction = action
                var liveElemsNow: List<ScreenElement> = emptyList()
                val snapshotTargetElem = SmartBoundRetryPlanner.resolveElementForAction(action, combinedElems)
                val isFreshZeroLlm = plannerTier in setOf("Skydive", "ActionCache", "SkillExec", "AutoTier0", "PageSweep", "RankFast")
                val seqUnchangedBeforeClick = isFreshZeroLlm ||
                    (a11y.currentUiSeq() == liveSeqNow && combinedElems.isNotEmpty())
                if (action.x in 0..1000 && action.y in 0..1000 &&
                    action.action in setOf("tap", "long_press", "type")
                ) {
                    liveElemsNow = if (seqUnchangedBeforeClick) combinedElems else a11y.screenElements()
                    if (!visuallyGrounded && !seqUnchangedBeforeClick) {
                        val regrounded = LiveRegrounder.reground(action, screenElems, liveElemsNow)
                        if (regrounded.moved) {
                            log("🎯 Live re-ground: ${regrounded.matchedLabel.ifBlank { "element" }} (${action.x},${action.y}) → (${regrounded.action.x},${regrounded.action.y})")
                        }
                        execAction = regrounded.action
                    }
                    val snap = ClickPrecisionGuard.snapToExactLiveElement(execAction, snapshotTargetElem, liveElemsNow)
                    if (snap.snapped) {
                        log("🧲 মাউস স্ন্যাপ: ${snap.reason.ifBlank { "বাটন" }} (${execAction.x},${execAction.y}) → (${snap.action.x},${snap.action.y})")
                    }
                    execAction = snap.action
                }
                // Keyboard Recovery: if a non-keyboard tap targets a button hidden behind an open IME window,
                // dismiss the keyboard cleanly first and re-ground onto the newly revealed button bounds.
                var targetElemPre = SmartBoundRetryPlanner.resolveElementForAction(execAction, liveElemsNow.ifEmpty { combinedElems })
                    ?: snapshotTargetElem
                val (kbOpenPre, kbTopPre) = if (seqUnchangedBeforeClick) (kbOpenThisStep to kbTopThisStep) else a11y.keyboardBoundsNorm()
                if (execAction.action in setOf("tap", "long_press") &&
                    InputAndKeyboardPolicy.needsKeyboardDismissForTap(
                        tapX = execAction.x,
                        tapY = execAction.y,
                        keyboardVisible = kbOpenPre,
                        keyboardTopNorm = kbTopPre,
                        reason = execAction.reason,
                        targetId = execAction.targetId,
                        targetLabel = targetElemPre?.label.orEmpty()
                    )
                ) {
                    log("⌨️ কীবোর্ড বাটন ঢেকে রেখেছে (y>=$kbTopPre) — কীবোর্ড নামিয়ে আবার টার্গেট নিচ্ছি")
                    val preKbSnap = a11y.screenSnapshot()
                    a11y.dismissKeyboard()
                    waitForScreenSettle(a11y, preKbSnap, 700L)
                    val afterKbElems = a11y.screenElements()
                    val postKb = LiveRegrounder.reground(execAction, screenElems, afterKbElems)
                    if (postKb.moved) {
                        log("🎯 কীবোর্ড সরানোর পর নতুন অবস্থান: (${postKb.action.x},${postKb.action.y})")
                    }
                    execAction = postKb.action
                    targetElemPre = SmartBoundRetryPlanner.resolveElementForAction(execAction, afterKbElems) ?: targetElemPre
                }
                // Approval gate & Wrong-Target Guard — reuse pre-matched label when uiSeq never moved, else live IPC hit-test.
                val targetPxX = if (execAction.x in 0..1000) ClickPrecisionGuard.normToPx(execAction.x, w) else -1
                val targetPxY = if (execAction.y in 0..1000) ClickPrecisionGuard.normToPx(execAction.y, h) else -1
                var targetText = if (seqUnchangedBeforeClick && targetElemPre != null && targetElemPre.label.isNotBlank()) {
                    targetElemPre.label
                } else if (targetPxX >= 0 && targetPxY >= 0) {
                    a11y.nodeTextAt(targetPxX, targetPxY)
                } else ""
                val expectedClickLabel = snapshotTargetElem?.label.orEmpty()
                if (execAction.action in setOf("tap", "long_press") &&
                    expectedClickLabel.isNotBlank() &&
                    ClickPrecisionGuard.isWrongTargetCollision(expectedClickLabel, targetText)
                ) {
                    val freshElems = a11y.screenElements()
                    val rescue = ClickPrecisionGuard.snapToExactLiveElement(execAction, snapshotTargetElem, freshElems)
                    val rescuePxX = ClickPrecisionGuard.normToPx(rescue.action.x, w)
                    val rescuePxY = ClickPrecisionGuard.normToPx(rescue.action.y, h)
                    val rescueText = a11y.nodeTextAt(rescuePxX, rescuePxY)
                    if (rescue.matchedElement != null &&
                        !ClickPrecisionGuard.isWrongTargetCollision(expectedClickLabel, rescueText)
                    ) {
                        log("🧲 ভুল ক্লিক এড়িয়ে সঠিক বাটনে স্ন্যাপ: ${rescue.reason.ifBlank { expectedClickLabel }}")
                        execAction = rescue.action
                        targetText = rescueText
                        targetElemPre = rescue.matchedElement
                    } else {
                        log("🛡️ ভুল ক্লিক আটকানো হয়েছে: '$expectedClickLabel' এর জায়গায় '$targetText' ছিল — আবার স্ক্রিন দেখছি")
                        history.add("BLOCKED wrong click: intended '$expectedClickLabel' but screen showed '$targetText' at (${execAction.x},${execAction.y}); re-inspect the fresh screen before tapping")
                        forceScreenshot = true
                        step++
                        continue
                    }
                }
                if (taskCounter.isTracking && taskCounter.isComplete &&
                    execAction.action in setOf("tap", "enter") &&
                    taskCounter.matchesTargetAction(execAction, targetText.ifBlank { targetElemPre?.label.orEmpty() }, targetElemPre?.context.orEmpty())
                ) {
                    history.add("TASK COUNTER REACHED (${taskCounter.completed}/${taskCounter.targetCount}): STOP adding extra items and return action=\"done\" immediately.")
                    log("🔢 টাস্ক কাউন্টার পূর্ণ (${taskCounter.completed}/${taskCounter.targetCount}) — অতিরিক্ত ধাপ থামানো হলো")
                    forcePlannerNext = true
                    step++
                    continue
                }
                var needsGate = (settings.approveEveryTap || AppPolicyStore.requiresEveryTapApproval(beforePkg)) &&
                    execAction.action in setOf("tap", "long_press", "type") ||
                    SafetyGate.needsApproval(execAction, goal, targetText) ||
                    (execAction.action == "type" && a11y.focusedIsPassword())
                val effectiveTargetLabel = targetText.ifBlank { targetElemPre?.label.orEmpty() }
                if (!needsGate &&
                    deadlineRouter.allowCloudDecisionVerify() &&
                    !AppPolicyStore.shouldSkipCloudSafetyCheck(beforePkg) &&
                    DecisionProtocol.shouldCheckSafety(execAction, goal, effectiveTargetLabel) &&
                    settings.geminiKey().isNotBlank() && GeminiDecisionClient.isAvailable()
                ) {
                    val decision = GeminiDecisionClient.evaluateSafetyGate(
                        apiKey = settings.geminiKey(),
                        goal = goal,
                        action = execAction,
                        targetText = effectiveTargetLabel,
                        screenSnippet = uiPayload
                    )
                    if (decision != null && decision.isRisky) {
                        needsGate = true
                        log("🛡️ Decision Guard (${decision.model}): ঝুঁকিপূর্ণ ধাপ শনাক্ত (${(decision.probability * 100).toInt()}%) — অনুমতি চাইছি")
                    }
                }
                val isPointerTarget = !stealth() && execAction.x in 0..1000 && execAction.y in 0..1000 &&
                    execAction.action in setOf("tap", "long_press", "type")
                val isFastTier = plannerTier in setOf("Skydive", "ActionCache", "SkillExec", "AutoTier0", "PageSweep", "RankFast")
                val targetPx = if (isPointerTarget) ClickPrecisionGuard.normToPx(execAction.x, w) else -1
                val targetPy = if (isPointerTarget) ClickPrecisionGuard.normToPx(execAction.y, h) else -1
                val glideStartSeq = a11y.currentUiSeq()
                val glideStartAt = System.currentTimeMillis()
                val glideMs = if (isPointerTarget) {
                    val label = if (needsGate || settings.debugOverlay) execAction.reason.take(40) else ""
                    overlay.animatePointer(targetPx, targetPy, label, fastPath = isFastTier && !needsGate)
                } else {
                    if (!stealth()) overlay.stopPointerThinking()
                    0L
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
                // Reuse already-collected elements for the pre-click snapshot (eliminates a redundant 420-node tree scan).
                val beforeSnap = PilotAccessibilityService.buildSnapshot(beforePkg, combinedElems)
                if (isPointerTarget && !needsGate) {
                    val waitLeft = PointerMotion.remainingWaitMs(
                        glideMs = glideMs,
                        elapsedOverlapMs = System.currentTimeMillis() - glideStartAt,
                        fastPath = isFastTier
                    )
                    if (waitLeft > 0L) Thread.sleep(waitLeft)
                    val seqNow = a11y.currentUiSeq()
                    val pkgNow = PilotAccessibilityService.currentPackage
                    val pkgDrifted = beforePkg.isNotBlank() && pkgNow.isNotBlank() && pkgNow != beforePkg
                    val labelCollision = if (seqNow != glideStartSeq && !pkgDrifted && execAction.action in setOf("tap", "long_press") && expectedClickLabel.isNotBlank()) {
                        val liveNowLabel = a11y.nodeTextAt(targetPx, targetPy)
                        ClickPrecisionGuard.isWrongTargetCollision(expectedClickLabel, liveNowLabel)
                    } else false
                    if (PointerMotion.shouldAbortBeforeClick(glideStartSeq, seqNow, stopRequested, packageChanged = pkgDrifted, targetCollision = labelCollision)) {
                        if (stopRequested) return
                        overlay.hideMarker()
                        telemetry.record(
                            StepTiming(
                                step = step,
                                tier = plannerTier,
                                treeMs = treeMs,
                                shotMs = shotMs,
                                llmMs = if (isFastTier) 0L else usedMs,
                                dispatchMs = (System.currentTimeMillis() - tDispatchStart).coerceAtLeast(0L),
                                settleMs = 0L,
                                totalMs = (System.currentTimeMillis() - tStepStart).coerceAtLeast(1L),
                                isClick = execAction.action in setOf("tap", "long_press"),
                                firstTapAccurate = false,
                                isZeroLlm = isFastTier,
                                staleAborted = true
                            )
                        )
                        log("↺ ক্লিকের আগেই স্ক্রিন বদলেছে — আবার যাচাই করছি")
                        step++
                        continue
                    }
                }
                if (isPointerTarget) {
                    overlay.pointerClick(targetPx, targetPy)
                }
                if (!stealth() && (execAction.action == "swipe" || ScrollGeometry.isScrollAction(execAction.action))) {
                    val seg = ScrollGeometry.computeNormalizedSwipe(execAction, combinedElems)
                    val sx = ClickPrecisionGuard.normToPx(seg[0], w)
                    val sy = ClickPrecisionGuard.normToPx(seg[1], h)
                    val ex = ClickPrecisionGuard.normToPx(seg[2], w)
                    val ey = ClickPrecisionGuard.normToPx(seg[3], h)
                    val startGlideMs = overlay.animatePointer(sx, sy, fastPath = true)
                    if (startGlideMs > 0L) Thread.sleep(PointerMotion.remainingWaitMs(startGlideMs, 0L, fastPath = true))
                    val sweepMs = overlay.animatePointer(ex, ey, fastPath = true)
                    if (sweepMs > 0L) Thread.sleep(PointerMotion.remainingWaitMs(sweepMs, 0L, fastPath = true))
                }
                if (!blackFrame && execAction.action in setOf("tap", "long_press") &&
                    execAction.x in 0..1000 && execAction.y in 0..1000 &&
                    (!richTree || contentApp || execAction.targetId.isBlank()) &&
                    preTapPatchHash.isEmpty()
                ) {
                    val verifyPreCap = CaptureService.instance
                    if (verifyPreCap != null) {
                        val needHidePre = !stealth() || settings.showBubble
                        if (needHidePre) overlay.prepareForCapture()
                        val preBmp = try { verifyPreCap.captureBitmap() } finally { if (needHidePre) overlay.restoreAfterCapture() }
                        if (preBmp != null) {
                            try {
                                if (!isNearBlack(preBmp)) {
                                    if (preStepGlobalHash.isEmpty()) preStepGlobalHash = ModelClient.bitmapDHash(preBmp)
                                    preTapPatchHash = ModelClient.bitmapDHash(preBmp, execAction.x, execAction.y)
                                }
                            } finally {
                                preBmp.recycle()
                            }
                        }
                    }
                }
                val seqBeforeExec = a11y.currentUiSeq()
                val res = execute(execAction, a11y, w, h, targetElemPre, combinedElems)
                val ok = res.ok
                val dispatchMs = (System.currentTimeMillis() - tDispatchStart).coerceAtLeast(0L)
                if (!stealth()) overlay.hideMarker()
                val tSettleStart = System.currentTimeMillis()
                var usedTapRetry = false
                val isBrowserNow = TapStrategy.isBrowserPackage(beforePkg)
                val rawSettleBudgetMs = when {
                    execAction.action == "enter" || (isBrowserNow && execAction.action == "tap") -> 1100L
                    ScrollGeometry.isScrollAction(execAction.action) -> 620L
                    execAction.action == "type" -> 320L
                    isFastTier || execAction.targetId.isNotBlank() -> 440L
                    else -> 560L
                }
                val settleBudgetMs = deadlineRouter.effectiveSettleBudgetMs(
                    baseMs = rawSettleBudgetMs,
                    isBrowser = isBrowserNow,
                    isEnter = execAction.action == "enter"
                )
                var tapFinalChanged = false
                var learnedTouchFallback = false
                var settleOutcome = SettleOutcome(changed = false, reacted = false, frame = null)
                if (ok && execAction.action in setOf("tap", "long_press")) {
                    settleOutcome = waitForScreenSettle(
                        a11y,
                        beforeSnap,
                        settleBudgetMs,
                        fastMode = isFastTier,
                        beforePkg = beforePkg,
                        initialSeq = seqBeforeExec
                    )
                    var finalChanged = settleOutcome.changed
                    // Skip risky blind double-tap when native ACTION_CLICK already triggered an Accessibility UI reaction.
                    if (!finalChanged && beforeSnap.isNotBlank() && !(res.viaNodeClick && settleOutcome.reacted)) {
                        usedTapRetry = true
                        if (!res.viaNodeClick) {
                            val clicked = a11y.clickAt(execAction.x * w / 1000, execAction.y * h / 1000)
                            log(if (clicked) "🔁 Screen বদলায়নি — button click দিয়ে আবার চেষ্টা"
                                else "⚠️ Tap-এ screen বদলায়নি")
                            if (clicked) {
                                settleOutcome = waitForScreenSettle(a11y, beforeSnap, 420L, fastMode = true, beforePkg = beforePkg, initialSeq = seqBeforeExec)
                                finalChanged = settleOutcome.changed
                            }
                        } else if (!needsGate && !SafetyGate.needsApproval(execAction, goal, targetText)) {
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
                            if (tapped) {
                                settleOutcome = waitForScreenSettle(a11y, beforeSnap, 420L, fastMode = true, beforePkg = beforePkg, initialSeq = seqBeforeExec)
                                finalChanged = settleOutcome.changed
                                if (finalChanged) learnedTouchFallback = true
                            }
                        } else {
                            log("⚠️ Tap-এ screen বদলায়নি (load হচ্ছে হতে পারে)")
                        }
                        // Smart Bound Retry: climb clickable ancestor, then try safe interior/child points within bounds
                        if (!finalChanged && execAction.action == "tap" && !stopRequested && !needsGate) {
                            val ancestorClicked = a11y.clickAncestorAt(execAction.x * w / 1000, execAction.y * h / 1000)
                            if (ancestorClicked) {
                                log("🔁 ক্লিকেবল প্যারেন্ট কন্টেইনার দিয়ে আবার চেষ্টা")
                                settleOutcome = waitForScreenSettle(a11y, beforeSnap, 380L, fastMode = true, beforePkg = beforePkg, initialSeq = seqBeforeExec)
                                finalChanged = settleOutcome.changed
                            }
                        }
                        if (!finalChanged && execAction.action == "tap" && !stopRequested && !needsGate) {
                            val retryElems = settleOutcome.frame?.elements?.ifEmpty { null }
                                ?: a11y.screenElements().ifEmpty { combinedElems }
                            val ownerEl = SmartBoundRetryPlanner.resolveElementForAction(execAction, retryElems)
                                ?: targetElemPre
                            val retryCap = if (ownerEl != null &&
                                (ownerEl.right - ownerEl.left) <= 260 &&
                                (ownerEl.bottom - ownerEl.top) <= 120
                            ) 1 else 2
                            val candidates = SmartBoundRetryPlanner.generateCandidates(
                                action = execAction,
                                targetElement = ownerEl,
                                allElements = retryElems,
                                maxCandidates = retryCap
                            )
                            for (cand in candidates) {
                                if (stopRequested) break
                                val candPxX = ClickPrecisionGuard.normToPx(cand.x, w)
                                val candPxY = ClickPrecisionGuard.normToPx(cand.y, h)
                                val candLabel = a11y.nodeTextAt(candPxX, candPxY)
                                if (settings.approveEveryTap ||
                                    SafetyGate.needsApproval(execAction.copy(x = cand.x, y = cand.y), goal, candLabel) ||
                                    (expectedClickLabel.isNotBlank() && ClickPrecisionGuard.isWrongTargetCollision(expectedClickLabel, candLabel))
                                ) {
                                    continue
                                }
                                log("🎯 স্মার্ট বাউন্ড রিট্রাই: ${cand.strategy} (${cand.x},${cand.y})")
                                val retried = awaitGesture { done ->
                                    a11y.tap(
                                        candPxX.toFloat(),
                                        candPxY.toFloat(),
                                        false,
                                        done
                                    )
                                }
                                if (retried) {
                                    settleOutcome = waitForScreenSettle(a11y, beforeSnap, 540L, fastMode = true, beforePkg = beforePkg, initialSeq = seqBeforeExec)
                                    finalChanged = settleOutcome.changed
                                    if (finalChanged) {
                                        execAction = execAction.copy(x = cand.x, y = cand.y)
                                        break
                                    }
                                }
                            }
                        }
                    }
                    tapFinalChanged = finalChanged
                } else if (ok && (execAction.action in setOf("swipe", "back", "enter") || ScrollGeometry.isScrollAction(execAction.action))) {
                    settleOutcome = waitForScreenSettle(a11y, beforeSnap, settleBudgetMs, fastMode = execAction.action == "back", beforePkg = beforePkg)
                } else if (ok && execAction.action == "type") {
                    settleOutcome = waitForScreenSettle(a11y, beforeSnap, settleBudgetMs, fastMode = true, beforePkg = beforePkg)
                }
                val settleMs = (System.currentTimeMillis() - tSettleStart).coerceAtLeast(0L)
                // Single-pass reuse: avoid re-scanning the Accessibility tree when uiSeq didn't move after settle.
                val liveSeqAfterSettle = a11y.currentUiSeq()
                val settledFrame = settleOutcome.frame?.takeIf { it.seq == liveSeqAfterSettle && it.pkg == PilotAccessibilityService.currentPackage }
                val afterPkg = settledFrame?.pkg ?: PilotAccessibilityService.currentPackage
                val afterSeq = settledFrame?.seq ?: liveSeqAfterSettle
                val (afterKbOpen, afterKbTop) = a11y.keyboardBoundsNorm()
                val afterElems = settledFrame?.elements ?: a11y.screenElements()
                val afterScreenSig = TrainingContext.signature(afterElems)
                handedOffScreen = HandedOffScreen(
                    pkg = afterPkg,
                    elements = afterElems,
                    screenSig = afterScreenSig,
                    uiSeq = afterSeq,
                    kbOpen = afterKbOpen,
                    kbTop = afterKbTop
                )
                val reflection = ActionReflector.reflect(execAction, beforePkg, afterPkg, screenElems, afterElems, ok)
                var lastNoChangeResolved = reflection.verdict == ReflectionVerdict.NO_CHANGE
                if (ok && lastNoChangeResolved && execAction.action in setOf("tap", "long_press") &&
                    (!richTree || contentApp || execAction.targetId.isBlank()) && !blackFrame && !stopRequested
                ) {
                    val verifyAfterCap = CaptureService.instance
                    if (verifyAfterCap != null && (preStepGlobalHash.isNotEmpty() || preTapPatchHash.isNotEmpty())) {
                        val needHideV = !stealth() || settings.showBubble
                        if (needHideV) overlay.prepareForCapture()
                        val afterBmp = try { verifyAfterCap.captureBitmap() } finally { if (needHideV) overlay.restoreAfterCapture() }
                        if (afterBmp != null) {
                            try {
                                if (!isNearBlack(afterBmp)) {
                                    val afterGlobal = if (preStepGlobalHash.isNotEmpty()) ModelClient.bitmapDHash(afterBmp) else ""
                                    val afterPatch = if (preTapPatchHash.isNotEmpty()) {
                                        ModelClient.bitmapDHash(afterBmp, execAction.x, execAction.y)
                                    } else ""
                                    val visDelta = LocalVisualVerifier.verifyVisualDelta(
                                        beforeGlobalHash = preStepGlobalHash,
                                        afterGlobalHash = afterGlobal,
                                        beforePatchHash = preTapPatchHash,
                                        afterPatchHash = afterPatch
                                    )
                                    if (visDelta.changed) {
                                        lastNoChangeResolved = false
                                        tapFinalChanged = true
                                        log("👁️‍🗨️ লোকাল পিক্সেল ভেরিফাই: পরিবর্তন নিশ্চিত (${visDelta.patchBits}b/${visDelta.globalBits}b)")
                                    }
                                }
                            } finally {
                                afterBmp.recycle()
                            }
                        }
                    }
                }
                lastNoChange = lastNoChangeResolved
                lastTapPointForRoi = if (execAction.action in setOf("tap", "long_press") &&
                    execAction.x in 0..1000 && execAction.y in 0..1000
                ) {
                    execAction.x to execAction.y
                } else null
                val stepLlmMs = if (isFastTier) 0L else usedMs
                val totalStepMs = (System.currentTimeMillis() - tStepStart).coerceAtLeast(1L)
                val stepMetric = StepTiming(
                    step = step,
                    tier = plannerTier,
                    treeMs = treeMs,
                    shotMs = shotMs,
                    llmMs = stepLlmMs,
                    dispatchMs = dispatchMs,
                    settleMs = settleMs,
                    totalMs = totalStepMs,
                    isClick = execAction.action in setOf("tap", "long_press"),
                    firstTapAccurate = ok && !lastNoChange && !usedTapRetry,
                    isZeroLlm = isFastTier,
                    recovered = ok && !lastNoChange && (usedTapRetry || prevStepNoChange)
                )
                telemetry.record(stepMetric)
                if (!isFastTier && stepLlmMs > 0L) {
                    log(telemetry.formatStepBreakdown(stepMetric))
                }
                loopGuard.onStepResult(lastNoChange)
                if (plan.isMultiStep && (reflection.verdict == ReflectionVerdict.APP_SWITCHED ||
                        (!lastNoChange && reflection.verdict == ReflectionVerdict.PROGRESSED && execAction.action in setOf("tap", "enter")))
                ) {
                    plan = plan.advance()
                }
                if (queuedFollowUps.isNotEmpty()) {
                    handedOffScreen = null
                }
                // Safe pipelined speculative pre-planning: prepare skills + optional text-only Worker plan
                // while step N finishes logging/checkpointing. Never executes any action blindly; guarded by exact screen match.
                val nextPlanSnap = plan
                val nextHistorySnap = ArrayList<String>(history.size + 2).apply {
                    addAll(history)
                    add("${execAction.action} ${execAction.reason} -> ${if (ok) "ok" else "failed"}")
                    add(reflection.note)
                }
                val nextCanPrefetch = !stopRequested &&
                    deadlineRouter.allowSpeculativePrefetch() &&
                    SpeculativePrefetchPolicy.canPrefetch(
                        actionOk = ok,
                        actionChanged = !lastNoChange,
                        stepSensitive = needsGate || execAction.sensitive,
                        hasFollowUps = queuedFollowUps.isNotEmpty(),
                        steeringPending = pendingSteering.isNotEmpty(),
                        isStuck = loopGuard.isStuck,
                        trackingCount = taskCounter.isTracking,
                        richTree = TreePolicy.isRichTree(afterElems),
                        contentApp = TreePolicy.isContentDependentPackage(afterPkg),
                        afterPkg = afterPkg,
                        afterElements = afterElems
                    )
                if (nextCanPrefetch) {
                    val prefGoalForSkills = nextPlanSnap.activeSubgoal ?: goal
                    val prefStates = if (afterKbOpen) setOf("keyboard_open") else emptySet()
                    val prefTokenSaver = settings.tokenSaverEnabled
                    val prefLanes = TierLaneSelector.selectWorkerLanes(
                        settings.lanes(), settings.workerModel,
                        requireVision = false,
                        strictVision = settings.strictVisionRouting,
                        hasImage = false,
                        estimatedChars = afterElems.size * 48
                    )
                    val prefRichCacheSig = ActionCacheScreenFingerprint.build(
                        afterPkg,
                        PilotAccessibilityService.currentActivity,
                        afterElems,
                        afterKbOpen
                    )
                    val prefAppVer = AppVersionHelper.getVersionCode(context, afterPkg)
                    val prefLikelyZeroLlm = SkydiveFastPath.tryMatch(
                        goal = goal,
                        activeSubgoal = nextPlanSnap.activeSubgoal,
                        elements = afterElems,
                        recentHistory = nextHistorySnap,
                        lastNoChange = false
                    ) != null || SkydiveActionCache.lookup(
                        pkg = afterPkg,
                        screenSig = prefRichCacheSig,
                        goal = nextPlanSnap.activeSubgoal?.takeIf { it.isNotBlank() } ?: goal,
                        elements = afterElems,
                        recentHistory = nextHistorySnap,
                        appVersion = prefAppVer,
                        requireVerifiedTrust = true
                    ) != null || skillPackStore.tryMatchExecutableSkill(
                        pkg = afterPkg,
                        goal = nextPlanSnap.activeSubgoal?.takeIf { it.isNotBlank() } ?: goal,
                        liveElements = afterElems,
                        recentHistory = nextHistorySnap
                    ) != null || AutoTier0Store.lookup(
                        pkg = afterPkg,
                        goal = nextPlanSnap.activeSubgoal?.takeIf { it.isNotBlank() } ?: goal,
                        liveElements = afterElems,
                        recentHistory = nextHistorySnap
                    ) != null
                    prefetcher.start(afterPkg, afterScreenSig, afterSeq) { isCancelled ->
                        if (isCancelled() || stopRequested) return@start null
                        skillPackStore.ensurePackForApp(afterPkg, prefGoalForSkills) { }
                        if (isCancelled() || stopRequested) return@start null
                        val prefSkillBlock = AppSkillRegistry.promptFor(
                            afterPkg, isStuck = false, goal = goal
                        ) + skillPackStore.promptBlockWithEmbeddings(
                            afterPkg, prefGoalForSkills, settings.geminiKey(),
                            liveElements = afterElems, activeStates = prefStates
                        )
                        if (isCancelled() || stopRequested || prefLikelyZeroLlm || prefLanes.isEmpty()) {
                            return@start PrefetchedPrep(skillBlock = prefSkillBlock)
                        }
                        val prefUi = if (prefTokenSaver) {
                            ElementCompressor.compress(afterElems, goal = prefGoalForSkills).text
                        } else {
                            afterElems.joinToString("\n") { it.toPromptLine() }
                        }
                        val prefHist = if (prefTokenSaver) HistoryPruner.prune(nextHistorySnap, maxRecent = 10).first else nextHistorySnap
                        var prefLane = ""
                        val specBatch = try {
                            ModelClient.nextActionBatchWithFailover(
                                prefLanes.take(1), goal, prefHist,
                                "Pkg: $afterPkg\n" +
                                    nextPlanSnap.promptBlock() +
                                    UserMemoryStore.aliasPromptBlock(goal) +
                                    AppExperienceMemory.promptBlock(afterPkg, afterScreenSig) +
                                    (if (afterKbOpen) "Keyboard: OPEN covering bottom y>=$afterKbTop..1000.\n" else "") +
                                    prefSkillBlock +
                                    learnedText(prefGoalForSkills, afterElems, afterScreenSig, prefTokenSaver) +
                                    prefUi,
                                null,
                                log = { },
                                isStopped = { stopRequested || isCancelled() },
                                onTiming = { l, _ -> prefLane = l },
                                tokenSaver = prefTokenSaver,
                                requireVision = false,
                                respectTierOrder = true,
                                allowChunking = settings.actionChunkingEnabled
                            )
                        } catch (_: Exception) {
                            null
                        }
                        PrefetchedPrep(skillBlock = prefSkillBlock, workerBatch = specBatch, laneLabel = prefLane)
                    }
                } else {
                    prefetcher.cancel()
                }
                val matchedEl = combinedElems.firstOrNull {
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
                val resolvedLabel = matchedEl?.label?.ifBlank { targetText } ?: targetText
                val stepGatedOrSensitive = needsGate || execAction.sensitive || a11y.focusedIsPassword() ||
                    (matchedEl?.state?.contains("password", ignoreCase = true) == true)
                // Passive auto-learn: buffer successful taps until Verifier confirms done; prune broken spots immediately.
                if (execAction.action in setOf("tap", "long_press") && !stepGatedOrSensitive &&
                    execAction.x in 0..1000 && execAction.y in 0..1000 && resolvedLabel.isNotBlank()
                ) {
                    val spotSucceeded = ok && tapFinalChanged && !lastNoChange
                    val activeGoalKey = plan.activeSubgoal?.takeIf { it.isNotBlank() } ?: goal
                    activeTier0SkillId?.let { skillId ->
                        skillPackStore.recordSkillOutcome(skillId, spotSucceeded)
                    }
                    if (learnedTouchFallback) {
                        AppExperienceMemory.recordTouchGestureRequired(
                            beforePkg,
                            matchedEl?.resId.orEmpty(),
                            resolvedLabel
                        )
                    }
                    if (spotSucceeded) {
                        val isTransientNav = SkydiveActionCache.isTransientNavTarget(
                            resolvedLabel,
                            matchedEl?.resId.orEmpty()
                        )
                        AppExperienceMemory.recordControlSuccess(
                            beforePkg,
                            screenSig,
                            matchedEl?.resId.orEmpty(),
                            resolvedLabel
                        )
                        if (!isTransientNav && !taskCounter.isTracking) {
                            // Outcome-aware: buffer candidate and promote trust only once goal completes (Verifier-checked).
                            pendingCachePromotions.add(Triple(beforePkg, richCacheSig, activeGoalKey))
                            pendingCachePayloads.add(
                                SkydiveActionCache.Entry(
                                    key = SkydiveActionCache.cacheKey(beforePkg, richCacheSig, activeGoalKey),
                                    pkg = beforePkg,
                                    resId = matchedEl?.resId.orEmpty(),
                                    label = resolvedLabel,
                                    x = execAction.x,
                                    y = execAction.y,
                                    appVersion = appVersionCode
                                )
                            )
                            val promoted = AutoTier0Store.recordSuccess(
                                pkg = beforePkg,
                                goal = activeGoalKey,
                                resId = matchedEl?.resId.orEmpty(),
                                label = resolvedLabel,
                                sensitive = stepGatedOrSensitive
                            )
                            if (promoted && plannerTier != "AutoTier0") {
                                log("⚡ AutoTier0 প্রোমোট হয়েছে: ${resolvedLabel.take(24)} (পরেরবার 0 LLM)")
                            }
                        }
                        UserMemoryStore.recordAppAffinity(beforePkg, resolvedLabel, stepGatedOrSensitive)
                        pendingSpots.recordCandidate(
                            PendingLearnedSpot(
                                pkg = beforePkg,
                                label = resolvedLabel,
                                x = execAction.x,
                                y = execAction.y,
                                resId = matchedEl?.resId.orEmpty(),
                                screenSig = screenSig
                            )
                        )
                    } else {
                        SkydiveActionCache.recordFailure(beforePkg, richCacheSig, activeGoalKey)
                        AutoTier0Store.recordFailure(beforePkg, activeGoalKey)
                        trainingStore.recordOutcome(
                            pkg = beforePkg,
                            label = resolvedLabel,
                            resId = matchedEl?.resId.orEmpty(),
                            screenSig = screenSig,
                            x = execAction.x,
                            y = execAction.y,
                            succeeded = false
                        )
                    }
                }
                val prunedSteps = macroRecorder?.record(
                    action = execAction,
                    pkg = beforePkg,
                    targetLabel = resolvedLabel,
                    resId = matchedEl?.resId.orEmpty(),
                    gatedOrSensitive = stepGatedOrSensitive,
                    ok = ok,
                    noChange = lastNoChange,
                    beforeScreenSig = screenSig,
                    afterScreenSig = afterScreenSig,
                    afterPkg = afterPkg
                ) ?: 0
                val prunedSpots = if (execAction.action == "back" && ok && !lastNoChange && afterScreenSig.isNotBlank()) {
                    // Back undid the previous step — drop buffered promotion & penalize any cached shortcut.
                    if (pendingCachePayloads.isNotEmpty()) {
                        pendingCachePayloads.removeAt(pendingCachePayloads.lastIndex)
                        pendingCachePromotions.removeAt(pendingCachePromotions.lastIndex)
                    }
                    lastZeroLlmCacheTap?.let { (cp, cs, cg) ->
                        SkydiveActionCache.recordFailure(cp, cs, cg)
                        lastZeroLlmCacheTap = null
                    }
                    lastZeroLlmAutoTier0Key?.let { (ap, ag) ->
                        AutoTier0Store.recordFailure(ap, ag)
                        lastZeroLlmAutoTier0Key = null
                    }
                    pendingSpots.pruneBackTo(afterScreenSig, afterPkg)
                } else 0
                if (prunedSteps > 0 || prunedSpots > 0) {
                    log("🧹 ভুল পথ (${maxOf(prunedSteps, prunedSpots)} ধাপ) ট্রেনিং ও ম্যাক্রো থেকে বাদ দেওয়া হলো")
                }
                val histIdTag = if (execAction.targetId.isNotBlank()) " [${execAction.targetId}]" else ""
                history.add("${execAction.action}$histIdTag ${execAction.reason} -> ${if (ok) "ok" else "failed"}")
                history.add(reflection.note)
                if (taskCounter.recordAttempt(
                        action = execAction,
                        ok = ok,
                        noChange = lastNoChange,
                        targetLabel = resolvedLabel,
                        targetContext = matchedEl?.context.orEmpty(),
                        screenSig = screenSig
                    )
                ) {
                    val cNote = taskCounter.historyNote()
                    if (cNote.isNotBlank()) history.add(cNote)
                    log("🔢 টাস্ক কাউন্টার: ${taskCounter.completed}/${taskCounter.targetCount} (${taskCounter.spec?.unitLabel})")
                    uiStatus("ধাপ $step • ${taskCounter.completed}/${taskCounter.targetCount}", showStop = true)
                    notifyStep(step, 0, goal, "🔢 ${taskCounter.completed}/${taskCounter.targetCount} সম্পন্ন")
                }
                if (reflection.verdict == ReflectionVerdict.APP_SWITCHED) {
                    onLiveFrameEvent("অ্যাপ বদলেছে: ${afterPkg.substringAfterLast('.')}", false)
                }
                if (lastNoChange) {
                    consecutiveNoChange++
                    blacklist.recordFailure(screenSig, execAction, matchedEl?.label?.ifBlank { targetText } ?: targetText)
                    if (execAction.action in setOf("tap", "long_press") && !stepGatedOrSensitive) {
                        AppExperienceMemory.recordControlFailure(
                            beforePkg,
                            screenSig,
                            matchedEl?.resId.orEmpty(),
                            resolvedLabel
                        )
                    } else if (ScrollGeometry.isScrollAction(execAction.action)) {
                        lastStalledScrollPkgSig = beforePkg to screenSig
                    }
                    log("🪞 ${reflection.note}")
                    if (consecutiveNoChange >= 1 && CaptureService.instance != null) {
                        forceScreenshot = true
                    }
                    if (consecutiveNoChange >= 2) {
                        forcePlannerNext = true
                    }
                } else {
                    consecutiveNoChange = 0
                    if (ScrollGeometry.isScrollAction(execAction.action) &&
                        lastStalledScrollPkgSig == (beforePkg to screenSig)
                    ) {
                        AppExperienceMemory.recordScrollTip(beforePkg, screenSig, execAction.action)
                    }
                    lastStalledScrollPkgSig = null
                }
                saveCheckpoint(goal, step + 1, history, "running")
                if (!ok) {
                    log("⚠️ ধাপটা কাজ করেনি, আবার দেখছি…")
                    val retrySeq = a11y.currentUiSeq()
                    a11y.awaitUiEvent(retrySeq, 120L)
                }

                // Unlock or advance PageBatchSweeper after a verified safe list-button tap or page scroll.
                if (execAction.action == "tap" && ok && !lastNoChange && !reflection.packageChanged) {
                    val rowElem = matchedEl ?: targetElemPre
                    if (activeSweepSeed == null) {
                        val candidateSeed = PageBatchSweeper.buildSeedIfEligible(
                            goal = goal,
                            pkg = afterPkg.ifBlank { beforePkg },
                            counter = taskCounter,
                            tappedAction = execAction,
                            tappedElement = rowElem,
                            tappedLabel = resolvedLabel,
                            approveEveryTap = settings.approveEveryTap,
                            hasSensitiveOrPassword = stepGatedOrSensitive
                        )
                        if (candidateSeed != null) {
                            activeSweepSeed = candidateSeed
                            emptySweepScrolls = 0
                            rowElem?.let { sweptRowKeys.add(PageBatchSweeper.rowKey(it)) }
                            val visRem = PageBatchSweeper.countVisibleMatches(afterElems, candidateSeed, sweptRowKeys)
                            if (visRem > 0) {
                                log("⚡ পেজ সুইপ চালু (${candidateSeed.targetLabel.ifBlank { candidateSeed.role.name }}): এই স্ক্রিনে আরও ${visRem}টি বাটন পাওয়া গেছে [0 extra LLM]")
                            }
                        }
                    } else if (afterPkg == activeSweepSeed?.pkg) {
                        rowElem?.let { sweptRowKeys.add(PageBatchSweeper.rowKey(it)) }
                        emptySweepScrolls = 0
                    } else {
                        activeSweepSeed = null
                    }
                } else if (ScrollGeometry.isScrollAction(execAction.action) && activeSweepSeed != null) {
                    val seedNow = activeSweepSeed!!
                    if (!ok || lastNoChange || afterPkg != seedNow.pkg) {
                        activeSweepSeed = null
                        if (lastNoChange && afterPkg == seedNow.pkg) {
                            forcePlannerNext = true
                            history.add("[PageSweep] ${execAction.action} reached end of list (NO_CHANGE). Switch scroll direction (scroll_left/right/up), pick another tab, or finish.")
                            log("📜 পেজের শেষ প্রান্তে পৌঁছেছে — নতুন দিক বা ধাপ খুঁজছি")
                        }
                    } else {
                        // Real scroll shifted the viewport: clear old screen-slot keys so new rows
                        // (even with identical names like "Tanvir Islam") are swept cleanly.
                        // Already-sent buttons are naturally skipped because apps flip them to Cancel/Requested/Following.
                        sweptRowKeys.clear()
                        if (PageBatchSweeper.countVisibleMatches(afterElems, seedNow, sweptRowKeys) == 0) {
                            emptySweepScrolls = if (PageBatchSweeper.hasEndOfResults(afterElems)) 2 else emptySweepScrolls + 1
                        } else {
                            emptySweepScrolls = 0
                        }
                    }
                }

                // Live Page-Wide Sweep: tap all remaining visible matching buttons on this screen (0 LLM)
                // using fresh live coordinates on each click so row shifts/removals never cause misclicks.
                val sweepRunSeed = activeSweepSeed
                val sweepCanContinue = sweepRunSeed != null &&
                    !stopRequested &&
                    pendingSteering.isEmpty() &&
                    !taskCounter.isComplete &&
                    afterPkg == sweepRunSeed.pkg &&
                    !PageBatchSweeper.hasBlockingPopup(afterElems) &&
                    execAction.action == "tap" &&
                    ok &&
                    !lastNoChange
                if (sweepCanContinue && sweepRunSeed != null) {
                    var sPrevElems = afterElems
                    var sPrevPkg = afterPkg
                    var sNoChangeStreak = 0
                    var sCount = 0
                    while (!stopRequested &&
                        sCount < 15 &&
                        pendingSteering.isEmpty() &&
                        !taskCounter.isComplete &&
                        !settings.approveEveryTap &&
                        !AppPolicyStore.requiresEveryTapApproval(sPrevPkg) &&
                        sPrevPkg == sweepRunSeed.pkg &&
                        !PageBatchSweeper.hasBlockingPopup(sPrevElems)
                    ) {
                        val nextEl = PageBatchSweeper.pickNextTarget(sPrevElems, sweepRunSeed, sweptRowKeys)
                            ?: break
                        val nextAction = AgentAction(
                            action = "tap",
                            x = nextEl.cx,
                            y = nextEl.cy,
                            targetId = nextEl.id,
                            reason = "⚡ PageSweep: ${nextEl.label.take(22)} (${nextEl.context.ifBlank { nextEl.id }.take(18)})",
                            confidence = 0.97
                        )
                        val sxPx = ClickPrecisionGuard.normToPx(nextAction.x, w)
                        val syPx = ClickPrecisionGuard.normToPx(nextAction.y, h)
                        val sTargetText = a11y.nodeTextAt(sxPx, syPx)
                        if (SafetyGate.needsApproval(nextAction, goal, sTargetText) ||
                            (nextEl.label.isNotBlank() &&
                                PageBatchSweeper.isWrongSweepTargetCollision(nextEl, sTargetText, sweepRunSeed.role))
                        ) {
                            log("🛡️ PageSweep থামানো হলো (বাটন মেলেনি/সংবেদনশীল: '$sTargetText')")
                            activeSweepSeed = null
                            break
                        }

                        step++
                        currentStep = step
                        sCount++
                        TokenTracker.recordZeroLlmHit(900L)
                        log("⚡ PageSweep ($sCount): ${describe(nextAction)} [0 extra LLM]")
                        uiStatus(
                            if (taskCounter.isTracking) "ধাপ $step • ${taskCounter.completed}/${taskCounter.targetCount}"
                            else "⚡ পেজ সুইপ • ধাপ $step",
                            showStop = true
                        )
                        val sGlideSeq = a11y.currentUiSeq()
                        val sBeforeSig = TrainingContext.signature(sPrevElems)
                        // Reuse already-collected sPrevElems instead of performing a redundant 420-node tree scan.
                        val sSnapBefore = PilotAccessibilityService.buildSnapshot(sPrevPkg, sPrevElems)
                        if (!stealth()) {
                            if (sCount == 1) {
                                val sGlideStart = System.currentTimeMillis()
                                val sGlideMs = overlay.animatePointer(sxPx, syPx, fastPath = true)
                                val waitLeft = PointerMotion.remainingWaitMs(sGlideMs, System.currentTimeMillis() - sGlideStart, fastPath = true)
                                if (waitLeft > 0L) Thread.sleep(waitLeft)
                            }
                            val sSeqNow = a11y.currentUiSeq()
                            val sPkgNow = PilotAccessibilityService.currentPackage
                            val sPkgDrifted = sPkgNow.isNotBlank() && sPkgNow != sPrevPkg
                            val sCollision = if (sSeqNow != sGlideSeq && !sPkgDrifted && nextEl.label.isNotBlank()) {
                                PageBatchSweeper.isWrongSweepTargetCollision(nextEl, a11y.nodeTextAt(sxPx, syPx), sweepRunSeed.role)
                            } else false
                            if (PointerMotion.shouldAbortBeforeClick(sGlideSeq, sSeqNow, stopRequested, packageChanged = sPkgDrifted, targetCollision = sCollision)) {
                                if (!stopRequested) {
                                    telemetry.record(
                                        StepTiming(
                                            step = step,
                                            tier = "PageSweep",
                                            treeMs = 0L,
                                            shotMs = 0L,
                                            llmMs = 0L,
                                            dispatchMs = 0L,
                                            settleMs = 0L,
                                            totalMs = 1L,
                                            isClick = true,
                                            firstTapAccurate = false,
                                            isZeroLlm = true,
                                            staleAborted = true
                                        )
                                    )
                                }
                                log("↺ PageSweep গ্লাইডের মধ্যে স্ক্রিন বদলেছে — আবার যাচাই করছি")
                                break
                            }
                            overlay.pointerClick(sxPx, syPx)
                        }
                        val sSubStart = System.currentTimeMillis()
                        val sRes = execute(nextAction, a11y, w, h, nextEl, sPrevElems)
                        if (!stealth()) overlay.hideMarker()
                        val sSettleStart = System.currentTimeMillis()
                        val sSettle = if (sRes.ok) {
                            waitForScreenSettle(a11y, sSnapBefore, 300L, fastMode = true, beforePkg = sPrevPkg)
                        } else {
                            SettleOutcome(changed = false, reacted = false, frame = null)
                        }
                        val sSettleMs = (System.currentTimeMillis() - sSettleStart).coerceAtLeast(0L)
                        // Safe minimum pacing so rapid social taps aren't dropped by the target app.
                        if (sRes.ok && sSettleMs < 65L && !stopRequested) {
                            Thread.sleep(65L - sSettleMs)
                        }
                        val sLiveSeq = a11y.currentUiSeq()
                        val sFrame = sSettle.frame?.takeIf { it.seq == sLiveSeq && it.pkg == PilotAccessibilityService.currentPackage }
                        val sAfterPkg = sFrame?.pkg ?: PilotAccessibilityService.currentPackage
                        val sAfterElems = sFrame?.elements ?: a11y.screenElements()
                        val sAfterSig = TrainingContext.signature(sAfterElems)
                        val sReflect = ActionReflector.reflect(nextAction, sPrevPkg, sAfterPkg, sPrevElems, sAfterElems, sRes.ok)
                        val sNoChange = sReflect.verdict == ReflectionVerdict.NO_CHANGE
                        telemetry.record(
                            StepTiming(
                                step = step,
                                tier = "PageSweep",
                                treeMs = 0L,
                                shotMs = 0L,
                                llmMs = 0L,
                                dispatchMs = (sSettleStart - sSubStart).coerceAtLeast(0L),
                                settleMs = sSettleMs,
                                totalMs = (System.currentTimeMillis() - sSubStart).coerceAtLeast(1L),
                                isClick = true,
                                firstTapAccurate = sRes.ok && !sNoChange,
                                isZeroLlm = true
                            )
                        )
                        val sLabel = nextEl.label.ifBlank { sTargetText }

                        sweptRowKeys.add(PageBatchSweeper.rowKey(nextEl))
                        // Also mark any overlapping parent/child matching node on the exact same row so it is never tapped twice.
                        for (dup in sPrevElems) {
                            if (dup.id != nextEl.id &&
                                kotlin.math.abs(dup.cy - nextEl.cy) <= 32 &&
                                dup.left <= nextEl.right && dup.right >= nextEl.left &&
                                dup.top <= nextEl.bottom && dup.bottom >= nextEl.top &&
                                PageBatchSweeper.matchesRole(dup, sweepRunSeed)
                            ) {
                                sweptRowKeys.add(PageBatchSweeper.rowKey(dup))
                            }
                        }
                        // Also mark any overlapping parent/child matching node on the exact same row so it is never tapped twice.
                        for (dup in sPrevElems) {
                            if (dup.id != nextEl.id &&
                                kotlin.math.abs(dup.cy - nextEl.cy) <= 32 &&
                                dup.left <= nextEl.right && dup.right >= nextEl.left &&
                                dup.top <= nextEl.bottom && dup.bottom >= nextEl.top &&
                                PageBatchSweeper.matchesRole(dup, sweepRunSeed)
                            ) {
                                sweptRowKeys.add(PageBatchSweeper.rowKey(dup))
                            }
                        }
                        history.add("${nextAction.action} ${nextAction.reason} [sweep] -> ${if (sRes.ok) "ok" else "failed"}")
                        history.add(sReflect.note)
                        if (taskCounter.recordAttempt(
                                action = nextAction,
                                ok = sRes.ok,
                                noChange = sNoChange,
                                targetLabel = sLabel,
                                targetContext = nextEl.context,
                                screenSig = sBeforeSig
                            )
                        ) {
                            val cNote = taskCounter.historyNote()
                            if (cNote.isNotBlank()) history.add(cNote)
                            log("🔢 টাস্ক কাউন্টার: ${taskCounter.completed}/${taskCounter.targetCount} (${taskCounter.spec?.unitLabel})")
                            uiStatus("ধাপ $step • ${taskCounter.completed}/${taskCounter.targetCount}", showStop = true)
                            notifyStep(step, 0, goal, "🔢 ${taskCounter.completed}/${taskCounter.targetCount} সম্পন্ন")
                        }
                        saveCheckpoint(goal, step + 1, history, "running")
                        handedOffScreen = HandedOffScreen(
                            pkg = sAfterPkg,
                            elements = sAfterElems,
                            screenSig = sAfterSig,
                            uiSeq = sLiveSeq,
                            kbOpen = afterKbOpen,
                            kbTop = afterKbTop
                        )
                        sPrevElems = sAfterElems
                        sPrevPkg = sAfterPkg
                        if (sReflect.packageChanged) {
                            activeSweepSeed = null
                            onLiveFrameEvent("অ্যাপ বদলেছে: ${sAfterPkg.substringAfterLast('.')}", false)
                            break
                        }
                        if (!sRes.ok || sNoChange) {
                            sNoChangeStreak++
                            if (sNoChangeStreak >= 2) {
                                activeSweepSeed = null
                                break
                            }
                        } else {
                            sNoChangeStreak = 0
                            emptySweepScrolls = 0
                        }
                    }
                    if (taskCounter.isComplete) {
                        activeSweepSeed = null
                    }
                } else if (queuedFollowUps.isNotEmpty() && !stopRequested) {
                    var prevActionForBatch = execAction
                    var prevOkForBatch = ok
                    var prevGateForBatch = needsGate
                    var prevChangedForBatch = reflection.verdict != ReflectionVerdict.NO_CHANGE
                    var prevVerdictForBatch = reflection.verdict
                    var prevPkgChangedForBatch = reflection.packageChanged
                    var prevElemsForBatch = afterElems
                    var prevPkgForBatch = afterPkg
                    val totalInBatch = 1 + queuedFollowUps.size

                    for ((bIdx, rawNext) in queuedFollowUps.withIndex()) {
                        if (stopRequested) break
                        if (taskCounter.isTracking && taskCounter.isComplete) {
                            log("🔢 লক্ষ্য ${taskCounter.completed}/${taskCounter.targetCount} পূর্ণ — ব্যাচ থামানো হলো")
                            break
                        }
                        val liveNow = a11y.screenElements()
                        val regroundedNext = if (rawNext.x in 0..1000 && rawNext.y in 0..1000 &&
                            rawNext.action in setOf("tap", "long_press", "type")
                        ) {
                            LiveRegrounder.reground(rawNext, combinedElems, liveNow).action
                        } else rawNext

                        val nextTargetText = if (regroundedNext.x in 0..1000 && regroundedNext.y in 0..1000)
                            a11y.nodeTextAt(regroundedNext.x * w / 1000, regroundedNext.y * h / 1000) else ""
                        val nextNeedsGate = ((settings.approveEveryTap || AppPolicyStore.requiresEveryTapApproval(prevPkgForBatch)) &&
                            regroundedNext.action in setOf("tap", "long_press", "type")) ||
                            SafetyGate.needsApproval(regroundedNext, goal, nextTargetText) ||
                            (regroundedNext.action == "type" && a11y.focusedIsPassword())

                        val smallChangeOnly = prevVerdictForBatch == ReflectionVerdict.SMALL_CHANGE ||
                            prevVerdictForBatch == ReflectionVerdict.NO_CHANGE
                        val listAnchored = if (prevActionForBatch.action == "tap" &&
                            regroundedNext.action == "tap" && prevChangedForBatch
                        ) {
                            ListBatchSafety.isTargetStillAnchored(
                                prevActionForBatch, regroundedNext, combinedElems, liveNow
                            )
                        } else true
                        val allowed = listAnchored && BatchSafetyGuard.canChainNext(
                            prev = prevActionForBatch,
                            next = regroundedNext,
                            prevOk = prevOkForBatch,
                            screenChanged = prevChangedForBatch,
                            pkgChanged = prevPkgChangedForBatch,
                            prevNeedsGate = prevGateForBatch,
                            nextNeedsGate = nextNeedsGate,
                            steeringPending = pendingSteering.isNotEmpty(),
                            smallLayoutChangeOnly = smallChangeOnly
                        )
                        if (!allowed) {
                            val why = when {
                                pendingSteering.isNotEmpty() -> "নতুন ভয়েস নির্দেশ এসেছে"
                                nextNeedsGate -> "সংবেদনশীল ধাপ"
                                prevPkgChangedForBatch -> "অ্যাপ বদলে গেছে"
                                !listAnchored -> "বাটনটি সরে গেছে"
                                else -> "স্ক্রিন বদলেছে"
                            }
                            log("🛑 Batch থামানো হলো ($why) — আবার স্ক্রিন দেখে নিচ্ছি")
                            break
                        }
                        if (regroundedNext.action in setOf("tap", "long_press") &&
                            (regroundedNext.x !in 0..1000 || regroundedNext.y !in 0..1000)
                        ) {
                            log("🛑 Batch থামানো হলো (ভুল coordinate) — আবার দেখছি")
                            break
                        }

                        step++
                        currentStep = step
                        TokenTracker.recordZeroLlmHit(900L)
                        log("⚡ Batch (${bIdx + 2}/$totalInBatch): ${describe(regroundedNext)} [0 extra LLM]")
                        val bPointerTarget = !stealth() && regroundedNext.x in 0..1000 && regroundedNext.y in 0..1000 &&
                            regroundedNext.action in setOf("tap", "long_press", "type")
                        val bGlideStartSeq = a11y.currentUiSeq()
                        val bGlideStartAt = System.currentTimeMillis()
                        val bTargetPx = if (bPointerTarget) regroundedNext.x * w / 1000 else -1
                        val bTargetPy = if (bPointerTarget) regroundedNext.y * h / 1000 else -1
                        val bGlideMs = if (bPointerTarget) overlay.animatePointer(bTargetPx, bTargetPy, fastPath = true) else 0L
                        val bBeforeScreenSig = TrainingContext.signature(prevElemsForBatch)
                        val snapBefore = a11y.screenSnapshot()
                        if (bPointerTarget) {
                            val waitLeft = PointerMotion.remainingWaitMs(bGlideMs, System.currentTimeMillis() - bGlideStartAt, fastPath = true)
                            if (waitLeft > 0L) Thread.sleep(waitLeft)
                            val bSeqNow = a11y.currentUiSeq()
                            val bPkgNow = PilotAccessibilityService.currentPackage
                            val bPkgDrifted = prevPkgForBatch.isNotBlank() && bPkgNow.isNotBlank() && bPkgNow != prevPkgForBatch
                            val bCollision = if (bSeqNow != bGlideStartSeq && !bPkgDrifted && regroundedNext.action in setOf("tap", "long_press") && nextTargetText.isNotBlank()) {
                                ClickPrecisionGuard.isWrongTargetCollision(nextTargetText, a11y.nodeTextAt(bTargetPx, bTargetPy))
                            } else false
                            if (PointerMotion.shouldAbortBeforeClick(bGlideStartSeq, bSeqNow, stopRequested, packageChanged = bPkgDrifted, targetCollision = bCollision)) {
                                if (!stopRequested) {
                                    telemetry.record(
                                        StepTiming(
                                            step = step,
                                            tier = "Batch",
                                            treeMs = 0L,
                                            shotMs = 0L,
                                            llmMs = 0L,
                                            dispatchMs = 0L,
                                            settleMs = 0L,
                                            totalMs = 1L,
                                            isClick = regroundedNext.action in setOf("tap", "long_press"),
                                            firstTapAccurate = false,
                                            isZeroLlm = true,
                                            staleAborted = true
                                        )
                                    )
                                }
                                log("↺ Batch গ্লাইডের মধ্যে স্ক্রিন বদলেছে — আবার দেখছি")
                                break
                            }
                            overlay.pointerClick(bTargetPx, bTargetPy)
                        }
                        val bSubStart = System.currentTimeMillis()
                        val bTargetElemPre = SmartBoundRetryPlanner.resolveElementForAction(regroundedNext, liveNow.ifEmpty { prevElemsForBatch })
                        val bRes = execute(regroundedNext, a11y, w, h, bTargetElemPre, liveNow.ifEmpty { prevElemsForBatch })
                        val bSettleStart = System.currentTimeMillis()
                        val bWaitMs = when (regroundedNext.action) {
                            "enter" -> 2200L
                            "type" -> 700L
                            else -> 1200L
                        }
                        val bSettle = if (bRes.ok) {
                            waitForScreenSettle(a11y, snapBefore, bWaitMs, fastMode = regroundedNext.action != "enter", beforePkg = prevPkgForBatch)
                        } else {
                            SettleOutcome(changed = false, reacted = false, frame = null)
                        }
                        val bSettleMs = (System.currentTimeMillis() - bSettleStart).coerceAtLeast(0L)
                        val bChanged = bSettle.changed
                        val bLiveSeq = a11y.currentUiSeq()
                        val bFrame = bSettle.frame?.takeIf { it.seq == bLiveSeq && it.pkg == PilotAccessibilityService.currentPackage }
                        val bAfterPkg = bFrame?.pkg ?: PilotAccessibilityService.currentPackage
                        val bAfterElems = bFrame?.elements ?: a11y.screenElements()
                        val bAfterScreenSig = TrainingContext.signature(bAfterElems)
                        val bReflect = ActionReflector.reflect(
                            regroundedNext, prevPkgForBatch, bAfterPkg, prevElemsForBatch, bAfterElems, bRes.ok
                        )
                        val bNoChange = bReflect.verdict == ReflectionVerdict.NO_CHANGE
                        telemetry.record(
                            StepTiming(
                                step = step,
                                tier = "Batch",
                                treeMs = 0L,
                                shotMs = 0L,
                                llmMs = 0L,
                                dispatchMs = (bSettleStart - bSubStart).coerceAtLeast(0L),
                                settleMs = bSettleMs,
                                totalMs = (System.currentTimeMillis() - bSubStart).coerceAtLeast(1L),
                                isClick = regroundedNext.action in setOf("tap", "long_press"),
                                firstTapAccurate = bRes.ok && !bNoChange,
                                isZeroLlm = true
                            )
                        )
                        val bMatchedEl = prevElemsForBatch.firstOrNull {
                            regroundedNext.targetId.isNotBlank() &&
                                (it.id.equals(regroundedNext.targetId, ignoreCase = true) ||
                                    it.id.removePrefix("e") == regroundedNext.targetId.removePrefix("e"))
                        } ?: prevElemsForBatch.minByOrNull { el ->
                            val dx = el.cx - regroundedNext.x
                            val dy = el.cy - regroundedNext.y
                            dx * dx + dy * dy
                        }?.takeIf { el ->
                            val dx = el.cx - regroundedNext.x
                            val dy = el.cy - regroundedNext.y
                            dx * dx + dy * dy <= 60 * 60
                        }
                        val bLabel = bMatchedEl?.label?.ifBlank { nextTargetText } ?: nextTargetText
                        val bSensitive = nextNeedsGate || regroundedNext.sensitive || a11y.focusedIsPassword() ||
                            (bMatchedEl?.state?.contains("password", ignoreCase = true) == true)
                        if (regroundedNext.action in setOf("tap", "long_press") && !bSensitive &&
                            regroundedNext.x in 0..1000 && regroundedNext.y in 0..1000 && bLabel.isNotBlank()
                        ) {
                            if (bRes.ok && bChanged && !bNoChange) {
                                pendingSpots.recordCandidate(
                                    PendingLearnedSpot(
                                        pkg = prevPkgForBatch,
                                        label = bLabel,
                                        x = regroundedNext.x,
                                        y = regroundedNext.y,
                                        resId = bMatchedEl?.resId.orEmpty(),
                                        screenSig = bBeforeScreenSig
                                    )
                                )
                            } else {
                                trainingStore.recordOutcome(
                                    pkg = prevPkgForBatch,
                                    label = bLabel,
                                    resId = bMatchedEl?.resId.orEmpty(),
                                    screenSig = bBeforeScreenSig,
                                    x = regroundedNext.x,
                                    y = regroundedNext.y,
                                    succeeded = false
                                )
                            }
                        }
                        val bPrunedSteps = macroRecorder?.record(
                            action = regroundedNext,
                            pkg = prevPkgForBatch,
                            targetLabel = bLabel,
                            resId = bMatchedEl?.resId.orEmpty(),
                            gatedOrSensitive = bSensitive,
                            ok = bRes.ok,
                            noChange = bNoChange,
                            beforeScreenSig = bBeforeScreenSig,
                            afterScreenSig = bAfterScreenSig,
                            afterPkg = bAfterPkg
                        ) ?: 0
                        val bPrunedSpots = if (regroundedNext.action == "back" && bRes.ok && !bNoChange && bAfterScreenSig.isNotBlank()) {
                            pendingSpots.pruneBackTo(bAfterScreenSig, bAfterPkg)
                        } else 0
                        if (bPrunedSteps > 0 || bPrunedSpots > 0) {
                            log("🧹 ভুল পথ (${maxOf(bPrunedSteps, bPrunedSpots)} ধাপ) ট্রেনিং ও ম্যাক্রো থেকে বাদ দেওয়া হলো")
                        }
                        history.add("${regroundedNext.action} ${regroundedNext.reason} [batch] -> ${if (bRes.ok) "ok" else "failed"}")
                        history.add(bReflect.note)
                        if (taskCounter.recordAttempt(
                                action = regroundedNext,
                                ok = bRes.ok,
                                noChange = bNoChange,
                                targetLabel = bLabel,
                                targetContext = bMatchedEl?.context.orEmpty(),
                                screenSig = bBeforeScreenSig
                            )
                        ) {
                            val cNote = taskCounter.historyNote()
                            if (cNote.isNotBlank()) history.add(cNote)
                            log("🔢 টাস্ক কাউন্টার: ${taskCounter.completed}/${taskCounter.targetCount} (${taskCounter.spec?.unitLabel})")
                        }
                        lastNoChange = bNoChange
                        loopGuard.onStepResult(lastNoChange)
                        if (bReflect.verdict == ReflectionVerdict.NO_CHANGE) {
                            consecutiveNoChange++
                            blacklist.recordFailure(bBeforeScreenSig, regroundedNext, bLabel)
                            if (!bSensitive && regroundedNext.action in setOf("tap", "long_press")) {
                                AppExperienceMemory.recordControlFailure(
                                    prevPkgForBatch,
                                    bBeforeScreenSig,
                                    bMatchedEl?.resId.orEmpty(),
                                    bLabel
                                )
                            }
                        } else {
                            consecutiveNoChange = 0
                            if (bRes.ok && bChanged && !bSensitive && regroundedNext.action in setOf("tap", "long_press")) {
                                AppExperienceMemory.recordControlSuccess(
                                    prevPkgForBatch,
                                    bBeforeScreenSig,
                                    bMatchedEl?.resId.orEmpty(),
                                    bLabel
                                )
                            }
                        }
                        saveCheckpoint(goal, step + 1, history, "running")
                        prevActionForBatch = regroundedNext
                        prevOkForBatch = bRes.ok
                        prevGateForBatch = nextNeedsGate
                        prevChangedForBatch = bReflect.verdict != ReflectionVerdict.NO_CHANGE
                        prevVerdictForBatch = bReflect.verdict
                        prevPkgChangedForBatch = bReflect.packageChanged
                        prevElemsForBatch = bAfterElems
                        prevPkgForBatch = bAfterPkg
                        if (bReflect.packageChanged) {
                            onLiveFrameEvent("অ্যাপ বদলেছে: ${bAfterPkg.substringAfterLast('.')}", false)
                        }
                        if (!bRes.ok) break
                    }
                }
                step++
            }
        } finally {
            prefetcher.cancel()
            emitTelemetrySummaryOnce()
            try { SkydiveActionCache.saveIfDirty(actionCacheFile) } catch (_: Exception) {}
            try { AutoTier0Store.saveIfDirty(autoTier0File) } catch (_: Exception) {}
            try { AppPolicyStore.saveIfDirty(appPolicyFile) } catch (_: Exception) {}
            try { UserMemoryStore.saveIfDirty(userMemoryFile) } catch (_: Exception) {}
            try { AppExperienceMemory.saveIfDirty(appExpFile) } catch (_: Exception) {}
            try { IconLabelCache.saveIfDirty(iconCacheFile) } catch (_: Exception) {}
            try { skillPackStore.flushHealthIfDirty() } catch (_: Exception) {}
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
            notifyStep(0, 0, "", "idle")
            try { onFinished() } catch (_: Exception) {}
        }
    }

    /**
     * Event-driven UI-settle wait: sleeps on Accessibility event signals instead of
     * polling snapshots blindly, returning immediately (~50-120ms) once a native screen settles.
     */
    private data class SettleOutcome(
        val changed: Boolean,
        val reacted: Boolean = changed,
        val frame: PilotAccessibilityService.ScreenFrame?
    )

    private fun waitForScreenSettle(
        a11y: PilotAccessibilityService,
        beforeSnap: String,
        maxWaitMs: Long,
        fastMode: Boolean = false,
        beforePkg: String = "",
        initialSeq: Long = -1L
    ): SettleOutcome {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var sawChange = false
        var lastSnap = beforeSnap
        var lastFrame: PilotAccessibilityService.ScreenFrame? = null
        var stableCount = 0
        val baseSeq = if (initialSeq >= 0L) initialSeq else a11y.currentUiSeq()
        var lastSeq = baseSeq
        var sawSeqMove = false
        val confirmSliceMs = if (fastMode) 30L else 44L
        while (!stopRequested) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            // Wake instantly on Accessibility UI events; use tighter confirm slice after change for snappier steps.
            val waitSlice = if (sawChange) remaining.coerceAtMost(confirmSliceMs) else remaining.coerceAtMost(95L)
            val gotEvent = a11y.awaitUiEvent(lastSeq, waitSlice)
            val frame = a11y.screenFrame()
            if (frame.seq != baseSeq) sawSeqMove = true
            lastSeq = frame.seq
            lastFrame = frame
            val pkgSwitched = beforePkg.isNotBlank() && frame.pkg.isNotBlank() && frame.pkg != beforePkg
            if (frame.snapshot != beforeSnap) {
                sawChange = true
                if (pkgSwitched && frame.elements.isNotEmpty()) {
                    return SettleOutcome(changed = true, reacted = true, frame = frame)
                }
                if (frame.snapshot == lastSnap) {
                    stableCount++
                    if (stableCount >= 1) return SettleOutcome(changed = true, reacted = true, frame = frame)
                } else {
                    stableCount = 0
                    lastSnap = frame.snapshot
                }
            } else if (!gotEvent && System.currentTimeMillis() >= deadline) {
                break
            }
        }
        return SettleOutcome(changed = sawChange, reacted = sawChange || sawSeqMove, frame = lastFrame)
    }

    /** Event-driven change detector for macro replay (replaces fixed 45ms polling + screenText scans). */
    private fun waitForScreenChange(a11y: PilotAccessibilityService, beforeSnap: String, maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastSeq = a11y.currentUiSeq()
        while (!stopRequested) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            a11y.awaitUiEvent(lastSeq, remaining.coerceAtMost(90L))
            lastSeq = a11y.currentUiSeq()
            if (a11y.screenSnapshot() != beforeSnap) return true
        }
        return false
    }

    private fun waitForPackageChange(beforePkg: String, maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        val a11yWait = PilotAccessibilityService.instance
        while (!stopRequested && System.currentTimeMillis() < deadline) {
            if (a11yWait != null) {
                val seq = a11yWait.currentUiSeq()
                a11yWait.awaitUiEvent(seq, (deadline - System.currentTimeMillis()).coerceIn(15L, 80L))
            } else {
                Thread.sleep(50)
            }
            if (PilotAccessibilityService.currentPackage != beforePkg &&
                PilotAccessibilityService.currentPackage.isNotBlank()
            ) return true
        }
        return false
    }

    private fun isNearBlack(bitmap: android.graphics.Bitmap): Boolean =
        ModelClient.isNearBlack(bitmap)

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
    private val skillPackStore by lazy { SkillPackStore.get(context) }

    /** Replay a previously learned non-sensitive macro with live element matching & full safety gating. */
    private fun replayMacro(macro: SavedMacro, goal: String): Boolean {
        val a11y = PilotAccessibilityService.instance ?: return false
        val t0 = System.currentTimeMillis()
        log("⚡ Macro চালু (${macro.steps.size} ধাপ): ${macro.goal}")
        uiStatus("⚡ Macro: ${macro.goal.take(26)}", showStop = true)
        notifyStep(1, macro.steps.size, goal, "⚡ Macro replay")
        for ((idx, step) in macro.steps.withIndex()) {
            if (stopRequested) return false
            var action = step.toAgentAction(a11y.screenElements())
            if (step.strictLabelMatch && (action.x !in 0..1000 || action.y !in 0..1000)) {
                val targetWaitDeadline = System.currentTimeMillis() + 650L
                while (!stopRequested && System.currentTimeMillis() < targetWaitDeadline) {
                    val waitSeq = a11y.currentUiSeq()
                    a11y.awaitUiEvent(waitSeq, 140L)
                    action = step.toAgentAction(a11y.screenElements())
                    if (action.x in 0..1000 && action.y in 0..1000) break
                }
                if (action.x !in 0..1000 || action.y !in 0..1000) {
                    log("⚠️ ভেরিয়েবল টার্গেট '${step.targetLabel}' স্ক্রিনে মেলেনি — AI মোডে যাচ্ছি")
                    return false
                }
            }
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
            val mPointerTarget = !stealth() && action.x in 0..1000 && action.y in 0..1000 &&
                action.action in setOf("tap", "long_press", "type")
            val mTargetPx = if (mPointerTarget) action.x * w / 1000 else -1
            val mTargetPy = if (mPointerTarget) action.y * h / 1000 else -1
            val mGlideStartAt = System.currentTimeMillis()
            val mGlideMs = if (mPointerTarget) {
                val label = if (settings.debugOverlay) step.targetLabel.take(30) else ""
                overlay.animatePointer(mTargetPx, mTargetPy, label, fastPath = true)
            } else 0L
            val beforeSnap = a11y.screenSnapshot()
            if (mPointerTarget) {
                val waitLeft = PointerMotion.remainingWaitMs(mGlideMs, System.currentTimeMillis() - mGlideStartAt, fastPath = true)
                if (waitLeft > 0L) Thread.sleep(waitLeft)
                if (stopRequested) {
                    macroStore.recordReplayOutcome(macro.id, false, System.currentTimeMillis() - t0)
                    return false
                }
                overlay.pointerClick(mTargetPx, mTargetPy)
            }
            notifyStep(idx + 1, macro.steps.size, goal, "⚡ ${step.targetLabel.ifBlank { step.action }}")
            val res = execute(action, a11y, w, h)
            if (!stealth()) overlay.hideMarker()
            if (!res.ok) {
                log("⚠️ Macro ধাপ ${idx + 1} ব্যর্থ — AI মোডে যাচ্ছি")
                macroStore.recordReplayOutcome(macro.id, false, System.currentTimeMillis() - t0)
                return false
            }
            waitForScreenChange(a11y, beforeSnap, 700L)
        }
        val elapsed = System.currentTimeMillis() - t0
        macroStore.recordReplayOutcome(macro.id, true, elapsed)
        TokenTracker.recordZeroLlmHit(macro.steps.size * 650L)
        outcome = "done"
        uiStatus("✅ Macro শেষ (${elapsed}ms)")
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
        "scroll_left" -> "⬅️ Scroll left"
        "scroll_right" -> "➡️ Scroll right"
        "back" -> "⬅️ Back"
        "home" -> "🏠 Home"
        else -> "${a.action} ${a.reason}"
    }

    private fun awaitApproval(action: AgentAction, targetText: String): Boolean {
        val latch = CountDownLatch(1)
        var result = false
        val pkg = PilotAccessibilityService.currentPackage
        speak("অনুমতি লাগবে")
        val detail = buildString {
            if (targetText.isNotBlank()) append("বাটন/জায়গা: \"$targetText\"\n")
            append(action.reason)
        }
        overlay.askApproval(
            title = describe(action),
            detail = detail,
            modeBadge = AppPolicyStore.modeFor(pkg).labelBn,
            onChangeMode = if (pkg.isNotBlank()) {
                {
                    val next = AppPolicyStore.cycleMode(pkg)
                    log("⚙ অ্যাপ মোড বদলানো হয়েছে (${pkg.substringAfterLast('.')}): ${next.labelBn}")
                    next.labelBn
                }
            } else null
        ) { approved ->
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

    private fun execute(
        action: AgentAction,
        a11y: PilotAccessibilityService,
        w: Int,
        h: Int,
        expectedElem: ScreenElement? = null,
        scrollContextElems: List<ScreenElement> = emptyList()
    ): ExecResult {
        fun px(v: Int, total: Int) = ClickPrecisionGuard.normToPx(v, total).toFloat()
        return when (action.action) {
            "tap", "long_press" -> {
                if (action.x !in 0..1000 || action.y !in 0..1000) ExecResult(false)
                else {
                    val tx = ClickPrecisionGuard.normToPx(action.x, w)
                    val ty = ClickPrecisionGuard.normToPx(action.y, h)
                    val touchFirst = action.action == "long_press" ||
                        TapStrategy.preferTouchGesture(
                            PilotAccessibilityService.currentPackage,
                            a11y.isInsideWebViewAt(tx, ty)
                        ) ||
                        AppExperienceMemory.shouldPreferTouchGesture(
                            PilotAccessibilityService.currentPackage,
                            expectedElem?.resId.orEmpty(),
                            expectedElem?.label.orEmpty()
                        )
                    if (!touchFirst && expectedElem != null &&
                        (expectedElem.resId.isNotBlank() || expectedElem.label.length >= 2) &&
                        a11y.clickMatchingNode(expectedElem.resId, expectedElem.label, tx, ty)
                    ) {
                        ExecResult(true, viaNodeClick = true)
                    } else if (!touchFirst && a11y.clickAt(tx, ty)) {
                        ExecResult(true, viaNodeClick = true)
                    } else {
                        ExecResult(awaitGesture { done ->
                            a11y.tap(tx.toFloat(), ty.toFloat(), action.action == "long_press", done)
                        })
                    }
                }
            }
            "type" -> {
                if (action.text.isBlank()) {
                    log("⌨️ খালি লেখা — field মুছব না"); return ExecResult(false)
                }
                val tx = if (action.x in 0..1000) ClickPrecisionGuard.normToPx(action.x, w) else -1
                val ty = if (action.y in 0..1000) ClickPrecisionGuard.normToPx(action.y, h) else -1
                // Only tap first when the target really is an editable field —
                // never let a "type" action press a Send/Submit button.
                if (tx >= 0 && ty >= 0 && a11y.isEditableAt(tx, ty)) {
                    val focusSeq = a11y.currentUiSeq()
                    awaitGesture { done -> a11y.tap(tx.toFloat(), ty.toFloat(), false, done) }
                    a11y.awaitUiEvent(focusSeq, 180L)
                }
                if (a11y.focusedIsPassword()) {
                    log("🔒 Password field — নিজে লিখুন"); ExecResult(false)
                } else {
                    var attempt = a11y.clearInputAndType(action.text, tx, ty, preferIme = true)
                    if (attempt.method == "blocked_sensitive") {
                        log("🔒 Password field — নিজে লিখুন")
                        return ExecResult(false)
                    }
                    val firstVerified = attempt.ok && (
                        attempt.observedAfter.isEmpty() ||
                            InputAndKeyboardPolicy.verifyTypedTextMatches(
                                expected = action.text,
                                observedBefore = attempt.observedBefore,
                                observedAfter = attempt.observedAfter
                            )
                        )
                    if (!firstVerified) {
                        log("⌨️ কীবোর্ড রিকভারি — ইনপুট বক্স ক্লিয়ার করে আবার লেখার চেষ্টা করছি")
                        if (tx >= 0 && ty >= 0) {
                            val retrySeq = a11y.currentUiSeq()
                            awaitGesture { done -> a11y.tap(px(action.x, w), px(action.y, h), false, done) }
                            a11y.awaitUiEvent(retrySeq, 220L)
                        }
                        attempt = a11y.clearInputAndType(
                            text = action.text,
                            px = tx,
                            py = ty,
                            preferIme = (attempt.method != "ime_clear_commit")
                        )
                    }
                    if (attempt.ok && attempt.observedBefore.isNotBlank()) {
                        log("🧹 আগের লেখা ক্লিয়ার করে নতুন লেখা হয়েছে")
                    }
                    ExecResult(attempt.ok)
                }
            }
            "swipe", "scroll_down", "scroll_up", "scroll_left", "scroll_right" -> ExecResult(awaitGesture { done ->
                val seg = ScrollGeometry.computeNormalizedSwipe(action, scrollContextElems)
                a11y.swipe(px(seg[0], w), px(seg[1], h), px(seg[2], w), px(seg[3], h), done)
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
        uiStatus(message.take(90))
        notifyStep(0, 0, message.take(90), "বিরতি")
        speak("কাজটা হয়নি, app-এর log দেখুন")
        main.postDelayed({ overlay.hideStatus() }, 3000)
    }
}
