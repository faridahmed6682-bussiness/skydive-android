package com.farid.divepilot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Display
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Pure JVM-testable hard loop budget enforcing step & wall-clock caps (excluding paused time). */
object AgentLoopBudgetPolicy {
    const val MAX_STEPS = 45
    const val MAX_RUNTIME_MS = 10 * 60_000L

    fun checkExceededBn(
        currentStep: Int,
        resumeStep: Int,
        activeElapsedMs: Long,
        maxSteps: Int = MAX_STEPS,
        maxRuntimeMs: Long = MAX_RUNTIME_MS
    ): String? {
        val executedSteps = (currentStep - resumeStep + 1).coerceAtLeast(0)
        if (executedSteps > maxSteps) {
            return "সর্বোচ্চ ধাপ সীমা ($maxSteps) পার হয়েছে — নিরাপত্তার জন্য কাজ থামানো হয়েছে।"
        }
        if (activeElapsedMs >= maxRuntimeMs) {
            val mins = (maxRuntimeMs / 60_000L).coerceAtLeast(1L)
            return "সর্বোচ্চ সময়সীমা ($mins মিনিট) পার হয়েছে — নিরাপত্তার জন্য কাজ থামানো হয়েছে।"
        }
        return null
    }
}

/** Pure JVM-testable fail-closed completion verification policy. */
object DoneVerificationPolicy {
    fun isVerifiedDone(
        fastDecisionClearlyDone: Boolean,
        verifierConfirmed: Boolean,
        counterComplete: Boolean = true
    ): Boolean = counterComplete && (fastDecisionClearlyDone || verifierConfirmed)
}

/** Pure JVM-testable guard preventing accessibility double-execution after indeterminate Shizuku calls. */
object ShizukuFallbackPolicy {
    fun shouldFallbackToAccessibility(outcome: ShizukuController.ShizukuExecOutcome): Boolean =
        outcome == ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
}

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
    @Volatile var onLiveFrameEvent: (reason: String, force: Boolean) -> Unit = { _, _ -> },
    @Volatile var onSecondaryDisplayFallback: (noticeBn: String) -> Unit = {}
) {
    private val checkpoints = CheckpointStore(context)
    @Volatile private var outcome = "running" // running|done|paused|stopped
    @Volatile private var activeTargetDisplayId: Int = Display.DEFAULT_DISPLAY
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

    private fun activePackage(): String =
        if (activeTargetDisplayId != Display.DEFAULT_DISPLAY) {
            PilotAccessibilityService.currentPackageFor(activeTargetDisplayId)
        } else {
            PilotAccessibilityService.currentPackage
        }

    /** MediaProjection only captures the default display; never use it during secondary-display execution. */
    private fun activeCapture(): CaptureService? =
        if (activeTargetDisplayId != Display.DEFAULT_DISPLAY) null else CaptureService.instance

    private fun isSecondaryTarget(): Boolean =
        activeTargetDisplayId != Display.DEFAULT_DISPLAY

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
        resumeStep: Int = 1,
        targetDisplayId: Int = Display.DEFAULT_DISPLAY
    ): Boolean {
        if (!running.compareAndSet(false, true)) {
            log("আগের কাজ চলছে — আগে STOP করুন"); return false
        }
        activeTargetDisplayId = if (targetDisplayId > 0) targetDisplayId else Display.DEFAULT_DISPLAY
        PilotAccessibilityService.setTargetDisplay(activeTargetDisplayId)
        stopRequested = false
        outcome = "running"
        worker = Thread { runLoop(goal, resumeHistory, resumeStep) }.apply {
            name = "divepilot-agent"
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, throwable ->
                handleFatalWorkerError(throwable)
            }
            start()
        }
        return true
    }

    private fun handleFatalWorkerError(t: Throwable) {
        val msg = SecretMasker.mask((t.message ?: t.javaClass.simpleName).take(140))
        val bnReport = "অপ্রত্যাশিত ত্রুটির কারণে কাজ নিরাপদে থামানো হয়েছে ($msg)"
        outcome = "stopped"
        stopRequested = true
        try { prefetcher.cancel() } catch (_: Exception) {}
        try { ModelClient.cancelActive() } catch (_: Exception) {}
        try { DevPowerGuard.restore(context) { log(it) } } catch (_: Exception) {}
        try {
            overlay.hideMarker()
            overlay.hidePointer()
            overlay.hideApproval()
            overlay.hideTakeover()
            overlay.hideDebugElements()
            overlay.hideBackgroundStopOverlay()
            overlay.setBubbleVisible(true)
        } catch (_: Exception) {}
        running.set(false)
        activeTargetDisplayId = Display.DEFAULT_DISPLAY
        PilotAccessibilityService.setTargetDisplay(Display.DEFAULT_DISPLAY)
        try { log("⚠️ $bnReport") } catch (_: Exception) {}
        try { uiStatus("⚠️ $bnReport") } catch (_: Exception) {}
        try { notifyStep(0, 0, bnReport, "ত্রুটি") } catch (_: Exception) {}
        try { onFinished() } catch (_: Exception) {}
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
        overlay.hideBackgroundStopOverlay()
        overlay.onBubbleEvent(BubbleEvent.STOP_REQUESTED)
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
        val timingRecorder = TimingRecorder()
        var telemetrySummaryLogged = false
        var initialQuickFrame: PilotAccessibilityService.ScreenFrame? = null
        fun emitTelemetrySummaryOnce() {
            if (!telemetrySummaryLogged &&
                (telemetry.count > 0 || timingRecorder.count > 0)
            ) {
                telemetrySummaryLogged = true
                val report = telemetry.formatTaskSummaryBn()
                if (report.isNotBlank()) log(report)
                val receipt = timingRecorder.receipt().format()
                if (receipt.isNotBlank()) log(receipt)
            }
        }
        TokenTracker.resetTask()
        try {
            if (BackgroundStopOverlayPolicy.shouldShowMainScreenStopOverlay(
                    taskRunning = true,
                    targetDisplayId = activeTargetDisplayId,
                    stealthExecution = stealth()
                )
            ) {
                overlay.showBackgroundStopOverlay()
            }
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
            // Stay-awake from task start (cheap wake lock, no shell);
            // animation-off is applied later at main-loop start so
            // zero-LLM fast paths pay no Shizuku latency.
            DevPowerGuard.acquire(
                context, settings.shizukuControlEnabled, { log(it) },
                animation = false
            )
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
            // Handoff detector BEFORE any fast-path: a focused password/OTP
            // field, CAPTCHA or human-only goal on the CURRENT screen goes
            // to the user first — quick/direct/macro taps must never race
            // ahead of it. After a resume, tap fast-paths are skipped for
            // this run; the main loop re-observes the updated screen.
            var preLoopHandoffResumed = false
            if (resumeHistory.isEmpty()) {
                val a11yPre = PilotAccessibilityService.instance
                val preDecision = if (a11yPre == null) null else try {
                    HandoffDetector.detect(
                        signals = a11yPre.handoffSignals(),
                        hasUsableElements = a11yPre.screenElements().isNotEmpty(),
                        activeSubgoal = goal
                    )
                } catch (_: Exception) {
                    null
                }
                if (preDecision != null) {
                    val resumedPre = performHandoff(
                        decision = preDecision,
                        goal = goal,
                        step = resumeStep,
                        subgoal = "",
                        pkg = activePackage(),
                        history = history
                    )
                    if (!resumedPre || stopRequested) {
                        if (!stopRequested) outcome = "paused"
                        return
                    }
                    preLoopHandoffResumed = true
                }
            }
            // Fast local path: simple navigation/scroll commands execute with 0 LLM calls.
            if (resumeHistory.isEmpty() && !preLoopHandoffResumed) {
                val quick = FastLocalPlanner.matchSingleStep(goal)
                val a11yQuick = PilotAccessibilityService.instance
                if (quick != null && a11yQuick != null && !SafetyGate.needsApproval(quick, goal)) {
                    val (qw, qh) = a11yQuick.realScreenSize()
                    log("⚡ Fast-path: ${describe(quick)}")
                    val qRes = execute(quick, a11yQuick, qw, qh, goal = goal)
                    if (qRes.ok) {
                        timingRecorder.record(
                            TimingSample(
                                ClickTier.TIER0_LOCAL,
                                (System.currentTimeMillis() - runStartMs).coerceAtLeast(1L),
                                modelCalls = 0
                            )
                        )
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
                            val dRes = execute(
                                directTap, a11yQuick, dw, dh,
                                goal = goal, targetText = targetText
                            )
                            if (dRes.ok) {
                                timingRecorder.record(
                                    TimingSample(
                                        ClickTier.TIER0_LOCAL,
                                        (System.currentTimeMillis() - runStartMs)
                                            .coerceAtLeast(1L),
                                        modelCalls = 0
                                    )
                                )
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
            val pkgBeforeLaunch = activePackage()
            if (resumeHistory.isEmpty()) {
                AppLauncher.tryDirectIntent(context, resolvedGoal, launchDisplayId = activeTargetDisplayId)?.let { desc ->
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
            val pkgBeforeAppLaunch = activePackage()
            var openedVisually: String? = null
            if (settings.visualLauncherMode && !isSecondaryTarget()) {
                val a11yNow = PilotAccessibilityService.instance
                if (a11yNow != null) {
                    when (val vis = LauncherIndexStore(context).tryOpenVisually(
                        goal = resolvedGoal,
                        a11y = a11yNow,
                        overlay = overlay,
                        stealth = stealth(),
                        isCancelled = { stopRequested },
                        onLog = { log(it) }
                    )) {
                        is VisualOpenResult.Opened -> {
                            openedVisually = vis.appLabel
                            val zTxt = if (vis.zone == LauncherZone.HOME) "হোম" else "ড্রয়ার"
                            log("🖱️ মাউস দিয়ে '${vis.appLabel}' খুললাম ($zTxt পেজ ${vis.page + 1}, 0 API)")
                            history.add("opened app ${vis.appLabel} visually from offline launcher map")
                            waitForPackageChange(pkgBeforeAppLaunch, 1800L)
                            log("📱 এখন screen: ${activePackage()}")
                            if (resumeHistory.isEmpty() && FastLocalPlanner.isOpenOnlyGoal(goal) &&
                                activePackage() != pkgBeforeAppLaunch
                            ) {
                                TokenTracker.recordZeroLlmHit(950L)
                                outcome = "done"
                                uiStatus("✅ ${vis.appLabel} খোলা হয়েছে")
                                log("✅ ${vis.appLabel} খোলা হয়েছে")
                                speak("${vis.appLabel} খুলে দিয়েছি")
                                main.postDelayed({ overlay.hideStatus() }, 1800)
                                return
                            }
                        }
                        is VisualOpenResult.StaleFallback -> {
                            log("↺ ম্যাপে '${vis.reason}' — ডিরেক্ট লঞ্চে যাচ্ছি")
                        }
                        VisualOpenResult.NotIndexed -> Unit
                    }
                }
            }
            var launchedApp = openedVisually
            if (launchedApp == null) {
                val launchRes = AppLauncher.tryLaunchWithResult(context, resolvedGoal, launchDisplayId = activeTargetDisplayId)
                if (launchRes.secondaryFailed) {
                    outcome = "paused"
                    log("⚠️ ${DisplayModePolicy.SECONDARY_LAUNCH_FAILED_BN}")
                    uiStatus("⚠️ Secondary launch ব্যর্থ — PiP fallback")
                    onSecondaryDisplayFallback(DisplayModePolicy.SECONDARY_LAUNCH_FAILED_BN)
                    return
                }
                launchedApp = launchRes.label?.also { app ->
                    log("📱 $app খুললাম" + if (isSecondaryTarget()) " (display #$activeTargetDisplayId)" else "")
                    history.add("opened app $app directly by package intent")
                    waitForPackageChange(pkgBeforeAppLaunch, 1800L)
                    log("📱 এখন screen: ${activePackage()}")
                    if (resumeHistory.isEmpty() && FastLocalPlanner.isOpenOnlyGoal(goal) &&
                        activePackage() != pkgBeforeAppLaunch
                    ) {
                        TokenTracker.recordZeroLlmHit(900L)
                        outcome = "done"
                        uiStatus("✅ $app খোলা হয়েছে")
                        log("✅ $app খোলা হয়েছে")
                        speak("$app খুলে দিয়েছি")
                        main.postDelayed({ overlay.hideStatus() }, 1800)
                        return
                    }
                }
            }
            if (launchedApp != null) {
                // Fire safe Tier-0 deeplink immediately after app launch when available (skips 2-4 clicks).
                val launchedPkg = activePackage()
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
                                if (AppLauncher.startActivityOnDisplay(context, dlIntent, activeTargetDisplayId)) {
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
            if (resumeHistory.isEmpty() && !preLoopHandoffResumed && settings.macrosEnabled) {
                val matchedMacro = macroStore.findMatch(resolvedGoal) ?: macroStore.findMatch(goal)
                if (matchedMacro != null) {
                    val replayOk = replayMacro(matchedMacro, resolvedGoal, timingRecorder)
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
            // Mobile-Agent state layer: subgoal status/evidence, A/B/C
            // reflection, capped important notes, 2-failure replan escalation.
            val mobileTracker = MobileAgentTracker(plan)
            var lastHandoffSignature = ""
            if (!stealth()) overlay.onBubbleEvent(BubbleEvent.WORK_STARTED)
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
                                plannerLanes, goal, activePackage(),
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
            var lastRefreshBundle: RefreshBundle? = null
            var lastTierLogged: ClickTier? = null
            var suppressGroundingNextStep = false
            var omniBlockLogged = false
            var groundingBlockLogged = false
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
            var lastZeroLlmCacheStableSig = ""
            var lastZeroLlmAutoTier0Key: Pair<String, String>? = null
            var emptySweepScrolls = 0
            var step = resumeStep
            // Developer-Options power for the main loop only (fast paths
            // above stay untouched): stay-awake wake lock always,
            // animation-off via Shizuku when ready. Restored in finally
            // on every exit path; originals are persisted crash-safe.
            DevPowerGuard.acquire(
                context, settings.shizukuControlEnabled, log = { log(it) }
            )
            var devPowerDumps = 0
            var devPowerLastDumpMs = 0L
            var devPowerLastDumpPkg = ""
            var pausedTotalMs = 0L
            while (!stopRequested) {
                var notifiedPaused = false
                val pauseEnteredAtMs = System.currentTimeMillis()
                while (DisplayModeManager.state.value.paused && !stopRequested) {
                    if (!notifiedPaused) {
                        notifiedPaused = true
                        uiStatus("⏸ বিরতি — Resume চাপুন", showStop = true)
                        notifyStep(step, AgentLoopBudgetPolicy.MAX_STEPS, goal, "বিরতি (Paused)")
                    }
                    try { Thread.sleep(120L) } catch (_: InterruptedException) { break }
                }
                if (notifiedPaused) {
                    pausedTotalMs += (System.currentTimeMillis() - pauseEnteredAtMs).coerceAtLeast(0L)
                }
                currentStep = step
                if (stopRequested) return
                val activeElapsedMs = (System.currentTimeMillis() - runStartMs - pausedTotalMs).coerceAtLeast(0L)
                val budgetExceededBn = AgentLoopBudgetPolicy.checkExceededBn(
                    currentStep = step,
                    resumeStep = resumeStep,
                    activeElapsedMs = activeElapsedMs
                )
                if (budgetExceededBn != null) {
                    outcome = "stopped"
                    pendingCachePromotions.clear()
                    pendingCachePayloads.clear()
                    uiStatus("⏱ $budgetExceededBn")
                    notifyStep(step, AgentLoopBudgetPolicy.MAX_STEPS, budgetExceededBn, "সীমা শেষ")
                    log("⏱ $budgetExceededBn")
                    onLiveFrameEvent(budgetExceededBn, false)
                    speak("সময় বা ধাপের সীমা শেষ হয়েছে, কাজ থামানো হয়েছে")
                    main.postDelayed({ overlay.hideStatus() }, 3000)
                    return
                }
                DevPowerGuard.renewStayAwake(context)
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
                    forceScreenshot = activeCapture() != null || (isSecondaryTarget() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                    forcePlannerNext = true
                    notifyStep(step, 0, goal, "নির্দেশ বদলানো হচ্ছে…")
                } else if (!asyncPlanAdopted && step > resumeStep) {
                    asyncPlannedSubgoals.getAndSet(null)?.let { planned ->
                        if (planned.size >= 2) {
                            // Preserve earned progress: adopting the async plan
                            // must not reset currentIndex to 0 and repeat a
                            // subgoal step 1 already completed.
                            mobileTracker.adoptPlan(planned)
                            plan = mobileTracker.toTaskPlan()
                            asyncPlanAdopted = true
                            log("🧭 Planner (${planned.size} ধাপ, ধাপ ${plan.currentIndex + 1} থেকে): ${planned.joinToString(" → ")}")
                        }
                    }
                }

                val tStepStart = System.currentTimeMillis()
                val beforePkg = activePackage()
                val liveSeqNow = a11y.currentUiSeq()
                val bundleNow = lastRefreshBundle
                val reusedFrame = handedOffScreen?.takeIf { frame ->
                    frame.isReusable(beforePkg, liveSeqNow, steers.isNotEmpty()) &&
                        (bundleNow == null || bundleNow.isReusable(
                            beforePkg, liveSeqNow, frame.screenSig, steers.isNotEmpty()
                        ))
                }
                handedOffScreen = null
                val (kbOpenThisStep, kbTopThisStep) = if (reusedFrame != null) {
                    reusedFrame.kbOpen to reusedFrame.kbTop
                } else {
                    a11y.keyboardBoundsNorm()
                }
                var screenElems = reusedFrame?.elements ?: a11y.screenElements()
                var screenElemsFromDump = false
                var a11yElemsBeforeDump: List<ScreenElement>? = null
                // UI tree-first fallback: a sparse accessibility tree
                // earns ONE rate-capped uiautomator dump via Shizuku
                // before falling back to screenshot/vision. Only a
                // strictly richer dump replaces the elements; password
                // text is stripped in the parser.
                if (!isSecondaryTarget() && settings.shizukuControlEnabled &&
                    DevPower.shouldDumpTree(
                        elementCount = screenElems.size,
                        nowMs = System.currentTimeMillis(),
                        lastDumpMs = devPowerLastDumpMs,
                        dumpsThisTask = devPowerDumps,
                        pkg = beforePkg,
                        lastDumpPkg = devPowerLastDumpPkg
                    ) && ShizukuController.isReady(context)
                ) {
                    // Cooldown starts now; budget/package lockout only
                    // burn on a dump that actually returned elements,
                    // so a failed dump can retry after the cooldown.
                    devPowerLastDumpMs = System.currentTimeMillis()
                    val (dumpW, dumpH) = a11y.realScreenSize()
                    val dumped = DevPowerGuard.dumpTree(context, dumpW, dumpH)
                    if (dumped.isNotEmpty()) {
                        devPowerDumps++
                        devPowerLastDumpPkg = beforePkg
                    }
                    if (dumped.size > screenElems.size) {
                        log(
                            "🌳 UI tree dump (Shizuku): ${screenElems.size} → " +
                                "${dumped.size} element"
                        )
                        a11yElemsBeforeDump = screenElems
                        screenElems = dumped
                        screenElemsFromDump = true
                    }
                }
                val richTree = TreePolicy.isRichTree(screenElems)
                val screenSig = if (screenElemsFromDump) {
                    TrainingContext.signature(screenElems)
                } else {
                    reusedFrame?.screenSig ?: TrainingContext.signature(screenElems)
                }
                // AutoGLM handoff BEFORE fast-path/cache/model: a focused
                // password/OTP field, CAPTCHA, split OTP boxes or a human-only
                // subgoal goes to the user deterministically, even if a weak
                // model would have tried to type into it.
                val handoffDecision = try {
                    HandoffDetector.detect(
                        signals = a11y.handoffSignals(),
                        hasUsableElements = screenElems.isNotEmpty(),
                        // Goal + subgoal: planner wording cannot hide a
                        // human-only user goal from the detector.
                        activeSubgoal = goal + " | " + (plan.activeSubgoal ?: "")
                    )
                } catch (_: Exception) {
                    null
                }
                if (handoffDecision != null &&
                    !HandoffDetector.shouldSuppress(
                        handoffDecision, beforePkg,
                        screenSig + "#" + screenElems.size, lastHandoffSignature
                    )
                ) {
                    lastHandoffSignature = handoffDecision.signature(
                        beforePkg, screenSig + "#" + screenElems.size
                    )
                    val resumed = performHandoff(
                        decision = handoffDecision,
                        goal = goal,
                        step = step,
                        subgoal = plan.activeSubgoal.orEmpty(),
                        pkg = beforePkg,
                        history = history
                    )
                    if (!resumed || stopRequested) {
                        if (!stopRequested) outcome = "paused"
                        return
                    }
                    forceScreenshot = true
                    lastNoChange = false
                    handedOffScreen = null
                    step++
                    continue
                }
                val richCacheSig = ActionCacheScreenFingerprint.build(
                    beforePkg,
                    PilotAccessibilityService.currentActivity,
                    screenElems,
                    kbOpenThisStep
                )
                val stableCacheSig = ActionCacheScreenFingerprint.buildStable(
                    beforePkg,
                    PilotAccessibilityService.currentActivity,
                    screenElems,
                    kbOpenThisStep
                )
                val appVersionCode = AppVersionHelper.getVersionCode(context, beforePkg)
                val treeMs = (System.currentTimeMillis() - tStepStart).coerceAtLeast(0L)
                val contentApp = TreePolicy.isContentDependentPackage(beforePkg)
                var wantScreenshot = TreePolicy.shouldCaptureScreenshot(
                    richTree = richTree,
                    explicitRequested = forceScreenshot || forcePlannerNext,
                    consecutiveNoChange = consecutiveNoChange,
                    isStuck = loopGuard.isStuck,
                    firstStep = step == resumeStep,
                    contentApp = contentApp
                )
                val capture = activeCapture()
                val canA11yShot = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                // Click-tier selector, live: Tier1 (rich indexed tree) runs
                // one text call with no screenshot; Tier2 (sparse/canvas/
                // stuck) is the only vision-badge route; human gate outranks
                // speed. Local Tier0 candidates are still probed below and
                // pre-empt the model entirely when they hit.
                val clickTierDecision = ClickTierSelector.select(
                    TierInputs(
                        localRoutineAvailable = false,
                        richTree = richTree,
                        labeledInteractiveCount = screenElems.count {
                            (it.kind == "button" || it.kind == "input") &&
                                it.label.isNotBlank()
                        },
                        interactiveCount = screenElems.count {
                            it.kind == "button" || it.kind == "input"
                        },
                        canvasLikeScreen = !richTree && screenElems.size < 4,
                        explicitVisionRequested = forceScreenshot || forcePlannerNext,
                        screenshotAvailable = capture != null || canA11yShot,
                        consecutiveNoChange = consecutiveNoChange,
                        stuck = loopGuard.isStuck,
                        sensitiveGate = settings.approveEveryTap ||
                            AppPolicyStore.requiresEveryTapApproval(beforePkg)
                    )
                )
                if (clickTierDecision.tier == ClickTier.TIER1_TREE_INDEXED &&
                    !forceScreenshot && !forcePlannerNext &&
                    consecutiveNoChange < 2 && !loopGuard.isStuck
                ) {
                    wantScreenshot = false
                }
                if (clickTierDecision.needsScreenshot &&
                    (capture != null || canA11yShot)
                ) {
                    wantScreenshot = true
                }
                if (clickTierDecision.tier != lastTierLogged) {
                    lastTierLogged = clickTierDecision.tier
                    log(
                        "🧭 Tier: ${clickTierDecision.tier.name} " +
                            "(${clickTierDecision.reason}, " +
                            "modelCalls=${clickTierDecision.modelCalls}, " +
                            "shot=${clickTierDecision.needsScreenshot})"
                    )
                }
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
                        val liveIconHashes = if (
                            capture != null && SkydiveActionCache.needsIconHashesForLookup(
                                beforePkg, richCacheSig, fastCacheGoal, stableCacheSig
                            )
                        ) {
                            val bmp = try { capture.captureBitmap() } catch (_: Exception) { null }
                            if (bmp != null) {
                                try {
                                    ActionCacheIconHashHelper.computeElementHashes(bmp, screenElems)
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            } else emptyMap()
                        } else emptyMap()
                        SkydiveActionCache.lookup(
                            pkg = beforePkg,
                            screenSig = richCacheSig,
                            goal = fastCacheGoal,
                            elements = screenElems,
                            recentHistory = history,
                            appVersion = appVersionCode,
                            requireVerifiedTrust = true,
                            liveIconHashes = liveIconHashes,
                            stableSig = stableCacheSig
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
                        lastZeroLlmCacheStableSig = stableCacheSig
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
                                capture?.captureBitmap() ?: a11y.captureScreenshotBitmap(450L, displayId = activeTargetDisplayId)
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
                            a11y.captureScreenshotBitmap(displayId = activeTargetDisplayId)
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
                        val effGroundingUrl = settings.effectiveGroundingBaseUrl()
                        val wantOmniShot = !blackFrame && !richTree && settings.omniParserUrl.isNotBlank()
                        val rawJpeg = if (wantOmniShot) ModelClient.screenshotBase64(bitmap, emptyList()) else null
                        if (!blackFrame && !richTree) {
                            var extraElems: List<ScreenElement> = emptyList()
                            if (settings.omniParserUrl.isNotBlank() && rawJpeg != null) {
                                extraElems = OmniParserClient.parseScreenshot(settings.omniParserUrl, rawJpeg)
                                OmniParserClient.lastBlockReason?.let { why ->
                                    if (!omniBlockLogged) {
                                        omniBlockLogged = true
                                        log("⛔ OmniParser URL বাতিল ($why) — সেটিংসে LAN/localhost ঠিকানা যাচাই করুন")
                                    }
                                    OmniParserClient.clearBlockReason()
                                }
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
                            if (extraElems.isNotEmpty()) {
                                // Drop visual duplicates of accessibility boxes.
                                combinedElems = OmniGroundingValidator.dedupeAndCap(
                                    screenElems + extraElems, cap = 220
                                )
                            }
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
                                val wantStripCall = SkydiveLatencyPolicy.shouldRunBlockingSpriteProbeOnVisionStep(
                                    isStuck = loopGuard.isStuck,
                                    lastNoChange = lastNoChange
                                ) && IconCandidateSelector.shouldRunSpriteProbe(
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
                        val maxDetailShot = SkydiveLatencyPolicy.shouldUseMaxDetailShot(
                            tokenSaverEnabled = settings.tokenSaverEnabled,
                            isStuck = loopGuard.isStuck,
                            lastNoChange = lastNoChange,
                            usedPlanner = usedPlannerThisStep,
                            denseOrTinyScreen = ModelClient.shouldUseHighDetail(combinedElems)
                        )
                        b64 = ModelClient.screenshotBase64(
                            bitmap,
                            if (blackFrame) emptyList() else combinedElems,
                            maxDetail = maxDetailShot,
                            goal = fastCacheGoal
                        )
                        // Lazy-grounding optimization: keep bitmap only if needed for fallback grounding,
                        // avoiding eager double-JPEG compression on every step.
                        if (!blackFrame && settings.groundingEnabled && effGroundingUrl.isNotBlank()) {
                            deferredGroundingBitmap = bitmap
                        } else {
                            bitmap.recycle()
                        }
                        shotMs = (System.currentTimeMillis() - tShotStart).coerceAtLeast(0L)
                        if (blackFrame && combinedElems.isEmpty()) {
                            // FLAG_SECURE-style screen: hand off to the user
                            // (AutoGLM Take_over) instead of failing outright.
                            val secureDecision = HandoffDetector.detect(
                                signals = emptyList(),
                                blackFrame = true,
                                hasUsableElements = false,
                                activeSubgoal = goal + " | " + (plan.activeSubgoal ?: "")
                            )
                            if (secureDecision == null ||
                                HandoffDetector.shouldSuppress(
                                    secureDecision, beforePkg, "black#0", lastHandoffSignature
                                )
                            ) {
                                fail("এই screen security-র জন্য লুকানো (FLAG_SECURE) — নিজে খুলে আবার কাজ দিন")
                                return
                            }
                            lastHandoffSignature =
                                secureDecision.signature(beforePkg, "black#0")
                            val resumedSecure = performHandoff(
                                decision = secureDecision,
                                goal = goal,
                                step = step,
                                subgoal = plan.activeSubgoal.orEmpty(),
                                pkg = beforePkg,
                                history = history
                            )
                            if (!resumedSecure || stopRequested) {
                                if (!stopRequested) outcome = "paused"
                                return
                            }
                            deferredGroundingBitmap?.let {
                                if (!it.isRecycled) it.recycle()
                            }
                            deferredGroundingBitmap = null
                            forceScreenshot = true
                            lastNoChange = false
                            handedOffScreen = null
                            step++
                            continue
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
                    val rawUiPayload = if (tokenSaver) {
                        val comp = ElementCompressor.compress(
                            combinedElems,
                            goal = activeGoalForSkills,
                            learnedLabels = learnedLabelSet
                        )
                        TokenTracker.recordSaved(comp.estimatedSavedTokens)
                        // Tighter prune/hoist/dedupe dump; keep whichever
                        // representation is shorter for this screen.
                        val tight = UiDumpCompression.compress(
                            combinedElems, goal = activeGoalForSkills
                        )
                        if (tight.text.isNotBlank() && tight.text.length < comp.text.length) {
                            tight.text
                        } else {
                            comp.text
                        }
                    } else {
                        combinedElems.joinToString("\n") { it.toPromptLine() }
                    }
                    // Indexed shortlist (Tier1): goal-ranked numbered
                    // candidates with stable element ids, inside the same
                    // untrusted-data wrapper as the rest of the screen text.
                    val indexedBlock = if (b64 == null && combinedElems.isNotEmpty()) {
                        "\n" + IndexedCandidates.format(
                            combinedElems, activeGoalForSkills, maxCandidates = 8
                        ).text
                    } else ""
                    // Screen text is untrusted data, never instructions.
                    uiPayload = if (rawUiPayload.isBlank() && indexedBlock.isBlank()) {
                        rawUiPayload
                    } else {
                        HostAllowlist.wrapUntrusted(
                            rawUiPayload + indexedBlock,
                            nonce = "s${step}x${screenSig.hashCode().toString(16)}",
                            source = "screen"
                        )
                    }
                    val (promptHistory, savedHistTok) = if (tokenSaver) {
                        // FastHistoryTrim: recent verbatim + pinned steering/
                        // blocked lines + folded summary + secret redaction.
                        val trim = FastHistoryTrim.trim(history, maxRecent = 8, maxChars = 2400)
                        trim.lines to (trim.savedChars / 3.8).toLong()
                    } else {
                        // Secret masking applies whether or not token saver
                        // is on: history is resent to a model either way.
                        history.map { SecretMasker.mask(it) } to 0L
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
                        val fastGroqOk = SkydiveLatencyPolicy.shouldPreferFastGroqForText(
                            hasImage = b64 != null,
                            estimatedChars = stepEstimatedChars,
                            lastNoChange = lastNoChange,
                            isStuck = loopGuard.isStuck
                        )
                        TierLaneSelector.selectWorkerLanes(
                            settings.lanes(), settings.workerModel,
                            requireVision = b64 != null,
                            strictVision = settings.strictVisionRouting,
                            hasImage = b64 != null,
                            estimatedChars = stepEstimatedChars,
                            preferFastGroqForText = fastGroqOk,
                            preferFastSpeed = !lastNoChange && !loopGuard.isStuck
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
                                    "Role contract: " +
                                    PlannerOperatorSplit.contractFor(
                                        clickTierDecision.tier,
                                        needsReplan = usedPlannerThisStep
                                    ).outputContract + "\n" +
                                    mobileTracker.promptBlock().ifBlank { plan.promptBlock() } +
                                    taskCounter.promptBlock() +
                                    UserMemoryStore.promptBlock(beforePkg) +
                                    UserMemoryStore.aliasPromptBlock(goal) +
                                    AppExperienceMemory.promptBlock(beforePkg, screenSig) +
                                    (if (kbOpenThisStep) "Keyboard: OPEN covering bottom y>=$kbTopThisStep..1000. If your target is obscured beneath the keyboard, press enter or back to close keyboard.\n" else "") +
                                    skillBlock +
                                    blacklistBlock +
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
                val rawAction = rawBatch.first()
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
                    !suppressGroundingNextStep &&
                    GroundingClient.shouldGroundFast(
                        action = action,
                        lastNoChange = lastNoChange,
                        workerWasVision = b64 != null,
                        dedicatedGroundingConfigured = settings.groundingBaseUrl.isNotBlank()
                    )
                ) {
                    val useZoomCrop = lastNoChange && action.x in 0..1000 && action.y in 0..1000
                    val cap = activeCapture()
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
                            // OmniParser-style validation: reject out-of-range
                            // or ambiguous points instead of clamping/guessing;
                            // snap to the unambiguous clickable box when present.
                            when (val verdict = OmniGroundingValidator.validateAndSnap(
                                finalX, finalY, combinedElems
                            )) {
                                is GroundingVerdict.Accepted -> {
                                    log("🎯 $tag ($groundingModelName): (${action.x},${action.y}) → (${verdict.x},${verdict.y}) [${grounded.elapsedMs}ms, ${verdict.reason}]")
                                    action = action.copy(
                                        x = verdict.x,
                                        y = verdict.y,
                                        targetId = verdict.element?.id ?: ""
                                    )
                                    visuallyGrounded = true
                                }
                                is GroundingVerdict.Rejected -> {
                                    // Re-observe, never tap the previous
                                    // guess: an ambiguous/out-of-range
                                    // grounded point means neither point is
                                    // trustworthy this step. Grounding is
                                    // suppressed next step so the model can
                                    // pick an exact element id instead of
                                    // looping through the same rejection.
                                    log("🎯 $tag বাতিল (${verdict.reason}) — ট্যাপ না করে আবার দেখছি")
                                    history.add(
                                        "GROUNDING REJECTED (${verdict.reason}) at ($finalX,$finalY); " +
                                            "no tap was executed — pick an exact element id from the fresh screen."
                                    )
                                    deferredGroundingBitmap?.let {
                                        if (!it.isRecycled) it.recycle()
                                    }
                                    deferredGroundingBitmap = null
                                    suppressGroundingNextStep = true
                                    forceScreenshot = activeCapture() != null || (isSecondaryTarget() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                                    consecutiveNoChange++
                                    step++
                                    continue
                                }
                            }
                        }
                    }
                }
                deferredGroundingBitmap?.let { if (!it.isRecycled) it.recycle() }
                deferredGroundingBitmap = null
                suppressGroundingNextStep = false
                GroundingClient.lastBlockReason?.let { why ->
                    if (!groundingBlockLogged) {
                        groundingBlockLogged = true
                        log("⛔ Grounding URL বাতিল ($why) — সেটিংস যাচাই করুন")
                    }
                    GroundingClient.clearBlockReason()
                }
                if (action.subgoal.isNotBlank()) {
                    notifyStep(step, 0, goal, action.subgoal.take(30))
                }
                if (action.action == "need_screenshot") {
                    if (b64 == null) {
                        if (activeCapture() != null || (isSecondaryTarget() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)) {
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
                            SkydiveActionCache.recordFailure(cp, cs, cg, lastZeroLlmCacheStableSig)
                            lastZeroLlmCacheTap = null
                            lastZeroLlmCacheStableSig = ""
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
                        // Fail-closed completion gate: NEVER mark "done" or learn cache/macro without explicit verification.
                        var doneVerified = false
                        val canVerify = !usedPlannerThisStep && plannerLanes.isNotEmpty() &&
                            (screenSig != lastVerifySig || verifyRejectCount < 2)
                        if (canVerify) {
                            val liveAfter = a11y.screenElements()
                            val liveAfterText = if (settings.tokenSaverEnabled) {
                                ElementCompressor.compress(liveAfter, goal = goal).text
                            } else {
                                liveAfter.joinToString("\n") { it.toPromptLine() }
                            }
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
                                doneVerified = DoneVerificationPolicy.isVerifiedDone(
                                    fastDecisionClearlyDone = true,
                                    verifierConfirmed = false,
                                    counterComplete = true
                                )
                                log("⚡ Decision Verifier (${fastDecision.model}): কাজ সম্পন্ন (${(fastDecision.probability * 100).toInt()}%) • ${fastDecision.elapsedMs}ms")
                            } else {
                                val verifyCap = if (!blackFrame) activeCapture() else null
                                val verifyMaxDetail = !settings.tokenSaverEnabled || ModelClient.shouldUseHighDetail(liveAfter)
                                val verifyShot = if (verifyCap != null) {
                                    val needHide = !stealth() || settings.showBubble
                                    if (needHide) overlay.prepareForCapture()
                                    val bmp = verifyCap.captureBitmap()
                                    if (needHide) overlay.restoreAfterCapture()
                                    if (bmp != null) {
                                        val j = ModelClient.screenshotBase64(bmp, liveAfter, maxDetail = verifyMaxDetail, goal = goal)
                                        bmp.recycle()
                                        j
                                    } else b64
                                } else b64
                                val verifyLanes = if (settings.tokenSaverEnabled && verifyRejectCount == 0) {
                                    TierLaneSelector.selectWorkerLanes(
                                        settings.lanes(), settings.workerModel,
                                        requireVision = verifyShot != null,
                                        strictVision = settings.strictVisionRouting,
                                        hasImage = verifyShot != null,
                                        estimatedChars = liveAfterText.length,
                                        preferFastSpeed = true
                                    )
                                } else {
                                    TierLaneSelector.selectPlannerLanes(
                                        settings.lanes(), settings.plannerModel, settings.strictVisionRouting
                                    )
                                }
                                val verdict = ModelClient.verifyGoalCompletion(
                                    plannerLanes = verifyLanes,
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
                                doneVerified = DoneVerificationPolicy.isVerifiedDone(
                                    fastDecisionClearlyDone = false,
                                    verifierConfirmed = (verdict != null && verdict.verified),
                                    counterComplete = true
                                )
                            }
                        }
                        if (!doneVerified) {
                            pendingCachePromotions.clear()
                            pendingCachePayloads.clear()
                            if (plannerLanes.isNotEmpty() && verifyRejectCount < 2 && !stopRequested) {
                                lastVerifySig = screenSig
                                verifyRejectCount++
                                forcePlannerNext = true
                                history.add("FAIL-CLOSED VERIFIER: completion could not be verified — re-checking before declaring done.")
                                log("🔎 যাচাই নিশ্চিত হয়নি — cache/macro শেখা স্থগিত, আবার যাচাই করছি")
                                step++
                                continue
                            }
                            val unverifiedMsg = "কাজ সম্পন্ন হয়েছে কি না যাচাই করা যায়নি — নিরাপদে থামানো হলো (cache/macro সেভ হয়নি)"
                            outcome = "stopped"
                            uiStatus("⚠️ $unverifiedMsg")
                            notifyStep(0, 0, unverifiedMsg, "অযাচাইকৃত")
                            log("⚠️ $unverifiedMsg")
                            onLiveFrameEvent("যাচাই হয়নি — থামলাম", false)
                            speak("কাজটি নিশ্চিত করা যায়নি")
                            main.postDelayed({ overlay.hideStatus() }, 3000)
                            return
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
                                    iconHash = payload.iconHash,
                                    context = payload.context,
                                    expectedOutcome = payload.expectedOutcome,
                                    stableSig = payload.stableSig,
                                    actionKind = payload.actionKind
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
                        if (!stealth()) overlay.onBubbleEvent(BubbleEvent.FINISHED)
                        uiStatus("✅ শেষ")
                        notifyStep(0, 0, action.reason.ifBlank { "কাজ শেষ" }, "সম্পন্ন")
                        log("✅ ${action.reason.ifBlank { "কাজ শেষ" }}")
                        onLiveFrameEvent("কাজ শেষ হয়েছে", false)
                        speak("কাজ শেষ হয়েছে")
                        main.postDelayed({ overlay.hideStatus() }, 2000)
                        return
                    }
                    "ask" -> {
                        if (!stealth()) {
                            overlay.onBubbleEvent(BubbleEvent.CONFIRM_NEEDED)
                            overlay.onBubbleEvent(BubbleEvent.PAUSE_REQUESTED)
                        }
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
                        if (!stealth()) overlay.onBubbleEvent(BubbleEvent.CONFIRM_NEEDED)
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
                            if (!stealth()) overlay.onBubbleEvent(BubbleEvent.PAUSE_REQUESTED)
                            log("🛑 Takeover বাতিল — থামলাম")
                            overlay.hideStatus()
                            return
                        }
                        if (!stealth()) overlay.onBubbleEvent(BubbleEvent.CONFIRMED)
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
                // No fast-tier exemption: if the UI sequence moved since the
                // decision snapshot, live revalidation runs for every tier.
                val seqUnchangedBeforeClick =
                    a11y.currentUiSeq() == liveSeqNow && combinedElems.isNotEmpty()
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
                // Stale-snapshot guard: if the UI moved since the decision
                // snapshot, the tap may only run at the LIVE centre of the
                // same control (resId/label identity re-found live). Gone,
                // ambiguous or far-drifted targets are rejected and the
                // screen is re-observed -- old coordinates are never used
                // as a fallback. Vision-badge (v/o) targets are exempt:
                // they may not exist in the accessibility tree at all.
                if (!seqUnchangedBeforeClick &&
                    execAction.action in setOf("tap", "long_press", "type") &&
                    execAction.x in 0..1000 && execAction.y in 0..1000
                ) {
                    val snapEl = snapshotTargetElem
                    // Broadened: type actions and vision/OCR (v/o) targets
                    // with a real identity are revalidated too; a target
                    // with NO usable identity on a moved screen is blocked
                    // and re-observed instead of tapped blind. (Raw canvas
                    // points with no nearby element keep the old path only
                    // when the model gave no target id at all.)
                    val hasIdentity = snapEl != null &&
                        (snapEl.label.trim().length >= 2 ||
                            (snapEl.resId.isNotBlank() &&
                                snapEl.resId != "omniparser" &&
                                snapEl.resId != "ocr"))
                    // Weak-identity targets (unlabeled icons) go through
                    // the guard too: it revalidates by unique live bounds
                    // or rejects — never a blind tap on old coordinates.
                    if (snapEl != null &&
                        (hasIdentity || execAction.targetId.isNotBlank())
                    ) {
                        when (val verdict = StaleSnapshotGuard.revalidate(
                            action = execAction,
                            snapshotElement = snapEl,
                            token = ScreenSnapshotToken(beforePkg, liveSeqNow, screenSig, tStepStart),
                            livePkg = activePackage(),
                            liveElements = liveElemsNow
                        )) {
                            is Revalidation.Fresh -> {
                                if (verdict.moved) {
                                    log("🧲 Live revalidation: '${snapEl.label.ifBlank { snapEl.resId }}' (${execAction.x},${execAction.y}) → (${verdict.action.x},${verdict.action.y})")
                                }
                                execAction = verdict.action
                            }
                            is Revalidation.Rejected -> {
                                log("↺ স্ক্রিন বদলে গেছে (${verdict.reason}) — পুরনো জায়গায় ক্লিক না করে আবার দেখছি")
                                history.add(
                                    "BLOCKED stale snapshot (${verdict.reason}): intended " +
                                        "'${snapEl.label.ifBlank { snapEl.resId }}' was not re-found live; " +
                                        "old coordinates were NOT used. Re-inspect the fresh screen."
                                )
                                forceScreenshot = true
                                consecutiveNoChange++
                                step++
                                continue
                            }
                        }
                    }
                }
                // Unresolved target on a moved screen: never blind-tap the
                // stale coordinates. Re-observe instead.
                if (StaleSnapshotGuard.mustBlockUnresolvedStaleTap(
                        action = execAction,
                        snapshotElement = snapshotTargetElem,
                        seqUnchanged = seqUnchangedBeforeClick,
                        visuallyGrounded = visuallyGrounded
                    )
                ) {
                    log("↺ টার্গেট আর খুঁজে পাইনি, স্ক্রিন বদলেছে — পুরনো জায়গায় ক্লিক না করে আবার দেখছি")
                    history.add(
                        "BLOCKED stale snapshot (unresolved_target): target " +
                            "'${execAction.targetId}' could not be re-found live; " +
                            "old coordinates were NOT used. Re-inspect the fresh screen."
                    )
                    forceScreenshot = true
                    consecutiveNoChange++
                    step++
                    continue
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
                // Settle compares against accessibility frames, so its
                // before-snapshot must be accessibility-sourced even
                // when this step's elements came from a UI dump.
                val beforeSnap = if (screenElemsFromDump) {
                    PilotAccessibilityService.buildSnapshot(beforePkg, a11y.screenElements())
                } else {
                    PilotAccessibilityService.buildSnapshot(beforePkg, combinedElems)
                }
                if (isPointerTarget && !needsGate) {
                    val waitLeft = PointerMotion.remainingWaitMs(
                        glideMs = glideMs,
                        elapsedOverlapMs = System.currentTimeMillis() - glideStartAt,
                        fastPath = isFastTier
                    )
                    if (waitLeft > 0L) Thread.sleep(waitLeft)
                    val seqNow = a11y.currentUiSeq()
                    val pkgNow = activePackage()
                    val pkgDrifted = beforePkg.isNotBlank() && pkgNow.isNotBlank() && pkgNow != beforePkg
                    val labelCollision = if (seqNow != glideStartSeq && !pkgDrifted && execAction.action in setOf("tap", "long_press") && expectedClickLabel.isNotBlank()) {
                        val liveNowLabel = a11y.nodeTextAt(targetPx, targetPy)
                        ClickPrecisionGuard.isWrongTargetCollision(expectedClickLabel, liveNowLabel)
                    } else false
                    if (PointerMotion.shouldAbortBeforeClick(glideStartSeq, seqNow, stopRequested, packageChanged = pkgDrifted, targetCollision = labelCollision)) {
                        if (stopRequested) return
                        overlay.hideMarker()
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
                    val sweepMs = overlay.animatePointer(ex, ey, fastPath = true, isDrag = true)
                    if (sweepMs > 0L) Thread.sleep(PointerMotion.remainingWaitMs(sweepMs, 0L, fastPath = true))
                }
                val seqBeforeExec = a11y.currentUiSeq()
                // Capture 64-bit dHash right before tapping unlabeled icon buttons (0 extra screenshots/LLM calls).
                val preTapIconHash = if (
                    capture != null &&
                    !needsGate &&
                    !execAction.sensitive &&
                    execAction.action in setOf("tap", "long_press") &&
                    targetElemPre != null &&
                    targetElemPre.label.isBlank()
                ) {
                    val bmp = try { capture.captureBitmap() } catch (_: Exception) { null }
                    if (bmp != null) {
                        try {
                            ActionCacheIconHashHelper.computeSingleHash(bmp, targetElemPre)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    } else ""
                } else ""
                val res = execute(execAction, a11y, w, h, targetElemPre, combinedElems, goal, targetText)
                val ok = res.ok
                val dispatchMs = (System.currentTimeMillis() - tDispatchStart).coerceAtLeast(0L)
                if (!stealth()) overlay.hideMarker()
                val tSettleStart = System.currentTimeMillis()
                var usedTapRetry = false
                val isBrowserNow = TapStrategy.isBrowserPackage(beforePkg)
                // Adaptive settle: exit after 80-120ms of quiet following
                // the last screen change; the 600-900ms cap only binds
                // when the screen keeps changing or never changes (the
                // no-change proof the retry logic relies on). Typing
                // keeps its shorter probe under the cap.
                val settlePolicy = AdaptiveSettlePolicy.forAction(
                    execAction.action,
                    fastTier = isFastTier,
                    browser = isBrowserNow,
                    hasTargetId = execAction.targetId.isNotBlank()
                )
                val settleBudgetMs = settlePolicy.capMs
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
                        initialSeq = seqBeforeExec,
                        quietMs = settlePolicy.quietMs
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
                    settleOutcome = waitForScreenSettle(a11y, beforeSnap, settleBudgetMs, fastMode = execAction.action == "back", beforePkg = beforePkg, quietMs = settlePolicy.quietMs)
                } else if (ok && execAction.action == "type") {
                    settleOutcome = waitForScreenSettle(a11y, beforeSnap, settleBudgetMs, fastMode = true, beforePkg = beforePkg, quietMs = settlePolicy.quietMs)
                }
                val settleMs = (System.currentTimeMillis() - tSettleStart).coerceAtLeast(0L)
                // Single-pass reuse: avoid re-scanning the Accessibility tree when uiSeq didn't move after settle.
                val liveSeqAfterSettle = a11y.currentUiSeq()
                val settledFrame = settleOutcome.frame?.takeIf { it.seq == liveSeqAfterSettle && it.pkg == activePackage() }
                val afterPkg = settledFrame?.pkg ?: activePackage()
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
                // Refresh bundle: this step's result + next indexed screen
                // in one turn; reuse next step only on exact live match.
                lastRefreshBundle = if (RefreshBundling.canBundle(
                        actionOk = ok,
                        sensitive = needsGate || execAction.sensitive,
                        queuedFollowUps = queuedFollowUps.size,
                        steeringPending = pendingSteering.isNotEmpty(),
                        nextElementsEmpty = afterElems.isEmpty()
                    )
                ) {
                    RefreshBundling.bundle(
                        action = execAction,
                        actionOk = ok,
                        nextPkg = afterPkg,
                        nextSeq = afterSeq,
                        nextSig = afterScreenSig,
                        nextElements = afterElems,
                        goal = plan.activeSubgoal ?: goal,
                        capturedAtMs = System.currentTimeMillis(),
                        note = if (afterScreenSig == screenSig) "no_change" else "changed"
                    )
                } else {
                    null
                }
                // Reflection must compare like with like: on dump steps
                // the before-tree for reflection is the accessibility
                // list captured before the dump replaced screenElems,
                // never the rich dump vs sparse accessibility (that
                // asymmetry manufactured PROGRESSED/subgoal-complete
                // for no-op taps).
                val reflection = ActionReflector.reflect(
                    execAction, beforePkg, afterPkg,
                    if (screenElemsFromDump) {
                        a11yElemsBeforeDump ?: emptyList()
                    } else {
                        screenElems
                    },
                    afterElems, ok
                )
                lastNoChange = if (screenElemsFromDump) {
                    !settleOutcome.changed &&
                        execAction.action in setOf(
                            "tap", "long_press", "back", "home", "recents"
                        )
                } else {
                    reflection.verdict == ReflectionVerdict.NO_CHANGE
                }
                // Deterministic expected-state verification (stricter
                // than churn detection): concrete proof, or an honest
                // "changed but unproven" note the model sees next step.
                if (ok) {
                    val verify = DevPower.verifyExpected(
                        action = execAction.action,
                        targetLabel = expectedClickLabel,
                        beforePkg = beforePkg,
                        afterPkg = afterPkg,
                        beforeElems = screenElems,
                        afterElems = afterElems,
                        comparable = !screenElemsFromDump
                    )
                    when (verify) {
                        DevPower.VerifyVerdict.CONFIRMED ->
                            log("✅ যাচাই: কাজের প্রমাণ মিলেছে (${execAction.action})")
                        DevPower.VerifyVerdict.NO_CHANGE -> {
                            // Only discrete actions reach NO_CHANGE
                            // (scroll/type/wait are unverifiable by
                            // signature inside verifyExpected).
                            lastNoChange = true
                            history.add(
                                "VERIFICATION: no UI change after ${execAction.action}; " +
                                    "do not assume it worked — re-observe or try another control."
                            )
                        }
                        // CHANGED is the common case; log-only so history
                        // (model context) is not bloated every step.
                        DevPower.VerifyVerdict.CHANGED ->
                            log("ℹ️ যাচাই: screen বদলেছে, প্রত্যাশিত অবস্থা অপ্রমাণিত")
                        DevPower.VerifyVerdict.UNVERIFIABLE -> Unit
                    }
                }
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
                    isZeroLlm = isFastTier
                )
                telemetry.record(stepMetric)
                timingRecorder.record(
                    TimingSample(
                        tier = ClickTierSelector.classifyExecuted(
                            plannerTier = plannerTier,
                            hasScreenshot = b64 != null,
                            sensitiveGate = needsGate
                        ),
                        totalMs = totalStepMs,
                        modelMs = stepLlmMs,
                        settleMs = settleMs,
                        dispatchMs = dispatchMs,
                        modelCalls = if (isFastTier) 0 else 1,
                        ok = ok
                    )
                )
                if (!isFastTier && stepLlmMs > 0L) {
                    log(telemetry.formatStepBreakdown(stepMetric))
                }
                loopGuard.onStepResult(lastNoChange)
                // Mobile-Agent reflection: A progress / B wrong page / C no
                // change, with 2-consecutive-failure escalation to replan.
                val subgoalComplete = plan.isMultiStep &&
                    (reflection.verdict == ReflectionVerdict.APP_SWITCHED ||
                        (reflection.verdict == ReflectionVerdict.PROGRESSED &&
                            execAction.action in setOf("tap", "enter")))
                val abc = ReflectionABC.fromVerdict(
                    verdict = reflection.verdict,
                    executedOk = ok,
                    wrongPage = loopGuard.oscillationDetected && reflection.packageChanged
                )
                val trackerResult = mobileTracker.recordReflection(
                    outcome = abc,
                    evidence = reflection.note,
                    subgoalComplete = subgoalComplete
                )
                if (abc == ReflectionABC.A && execAction.observe.isNotBlank()) {
                    mobileTracker.addImportantNote(execAction.observe)
                }
                if (subgoalComplete) {
                    plan = mobileTracker.toTaskPlan()
                }
                when (trackerResult.decision) {
                    MobileAgentDecision.REPLAN -> {
                        forcePlannerNext = true
                        forceScreenshot = CaptureService.instance != null
                        history.add(
                            "MOBILE-AGENT ESCALATION: ${trackerResult.consecutiveFailures} consecutive " +
                                "reflection failures (${abc.letter}) on subgoal " +
                                "'${plan.activeSubgoal ?: goal}' — Manager must replan this subgoal; " +
                                "do not repeat the same action."
                        )
                        log("🧭 পরপর ${trackerResult.consecutiveFailures}বার ব্যর্থ — নতুন করে পরিকল্পনা করছি")
                    }
                    MobileAgentDecision.RETURN_TO_PREVIOUS -> {
                        history.add(
                            "MOBILE-AGENT REFLECTION B: wrong page — return to the previous state (back) before retrying."
                        )
                    }
                    else -> Unit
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
                val nextCanPrefetch = !stopRequested && SpeculativePrefetchPolicy.canPrefetch(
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
                    val prefStableCacheSig = ActionCacheScreenFingerprint.buildStable(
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
                        requireVerifiedTrust = true,
                        stableSig = prefStableCacheSig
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
                // Passive auto-learn: buffer successful taps (including unlabeled icons with dHash/resId) until Verifier confirms done.
                val hasCacheAnchor = resolvedLabel.isNotBlank() ||
                    matchedEl?.resId?.isNotBlank() == true ||
                    preTapIconHash.length == 16
                if (execAction.action in setOf("tap", "long_press") && !stepGatedOrSensitive &&
                    execAction.x in 0..1000 && execAction.y in 0..1000 && hasCacheAnchor
                ) {
                    val actualOutcome = ActionCacheScreenFingerprint.classifyOutcome(
                        beforePkg = beforePkg,
                        afterPkg = afterPkg,
                        beforeElems = screenElems,
                        afterElems = afterElems,
                        beforeKb = kbOpenThisStep,
                        afterKb = afterKbOpen
                    )
                    val activeGoalKey = plan.activeSubgoal?.takeIf { it.isNotBlank() } ?: goal
                    val cacheOutcomeOk = if (plannerTier == "ActionCache" && ok) {
                        val matchedExpected = SkydiveActionCache.verifyOutcome(
                            pkg = beforePkg,
                            screenSig = richCacheSig,
                            goal = activeGoalKey,
                            actualOutcome = actualOutcome,
                            uiChanged = tapFinalChanged && !lastNoChange,
                            stableSig = stableCacheSig
                        )
                        if (!matchedExpected) {
                            log("↺ ক্যাশ ফলাফল মেলেনি ($actualOutcome) — Trust কমানো হলো")
                        }
                        matchedExpected
                    } else true
                    val spotSucceeded = ok && tapFinalChanged && !lastNoChange && cacheOutcomeOk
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
                                    iconHash = preTapIconHash,
                                    appVersion = appVersionCode,
                                    context = matchedEl?.context.orEmpty(),
                                    expectedOutcome = actualOutcome,
                                    stableSig = stableCacheSig,
                                    actionKind = execAction.action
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
                        if (resolvedLabel.isNotBlank()) {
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
                        }
                    } else {
                        SkydiveActionCache.recordFailure(beforePkg, richCacheSig, activeGoalKey, stableCacheSig)
                        AutoTier0Store.recordFailure(beforePkg, activeGoalKey)
                        if (resolvedLabel.isNotBlank()) {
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
                        SkydiveActionCache.recordFailure(cp, cs, cg, lastZeroLlmCacheStableSig)
                        lastZeroLlmCacheTap = null
                        lastZeroLlmCacheStableSig = ""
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
                if (reflection.verdict == ReflectionVerdict.NO_CHANGE) {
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
                } else if (ScrollGeometry.isScrollAction(execAction.action)) {
                    val seedNow = activeSweepSeed
                    if (seedNow != null) {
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
                            val sPkgNow = activePackage()
                            val sPkgDrifted = sPkgNow.isNotBlank() && sPkgNow != sPrevPkg
                            val sCollision = if (sSeqNow != sGlideSeq && !sPkgDrifted && nextEl.label.isNotBlank()) {
                                PageBatchSweeper.isWrongSweepTargetCollision(nextEl, a11y.nodeTextAt(sxPx, syPx), sweepRunSeed.role)
                            } else false
                            if (PointerMotion.shouldAbortBeforeClick(sGlideSeq, sSeqNow, stopRequested, packageChanged = sPkgDrifted, targetCollision = sCollision)) {
                                log("↺ PageSweep গ্লাইডের মধ্যে স্ক্রিন বদলেছে — আবার যাচাই করছি")
                                break
                            }
                            overlay.pointerClick(sxPx, syPx)
                        }
                        val sSubStart = System.currentTimeMillis()
                        val sRes = execute(
                            nextAction, a11y, w, h, nextEl, sPrevElems,
                            goal = goal, targetText = sTargetText
                        )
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
                        val sFrame = sSettle.frame?.takeIf { it.seq == sLiveSeq && it.pkg == activePackage() }
                        val sAfterPkg = sFrame?.pkg ?: activePackage()
                        val sAfterElems = sFrame?.elements ?: a11y.screenElements()
                        val sAfterSig = TrainingContext.signature(sAfterElems)
                        val sReflect = ActionReflector.reflect(nextAction, sPrevPkg, sAfterPkg, sPrevElems, sAfterElems, sRes.ok)
                        val sNoChange = sReflect.verdict == ReflectionVerdict.NO_CHANGE
                        timingRecorder.record(
                            TimingSample(
                                ClickTier.TIER0_LOCAL,
                                (System.currentTimeMillis() - sSubStart).coerceAtLeast(1L),
                                settleMs = sSettleMs,
                                modelCalls = 0,
                                ok = sRes.ok
                            )
                        )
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
                            val bPkgNow = activePackage()
                            val bPkgDrifted = prevPkgForBatch.isNotBlank() && bPkgNow.isNotBlank() && bPkgNow != prevPkgForBatch
                            val bCollision = if (bSeqNow != bGlideStartSeq && !bPkgDrifted && regroundedNext.action in setOf("tap", "long_press") && nextTargetText.isNotBlank()) {
                                ClickPrecisionGuard.isWrongTargetCollision(nextTargetText, a11y.nodeTextAt(bTargetPx, bTargetPy))
                            } else false
                            if (PointerMotion.shouldAbortBeforeClick(bGlideStartSeq, bSeqNow, stopRequested, packageChanged = bPkgDrifted, targetCollision = bCollision)) {
                                log("↺ Batch গ্লাইডের মধ্যে স্ক্রিন বদলেছে — আবার দেখছি")
                                break
                            }
                            overlay.pointerClick(bTargetPx, bTargetPy)
                        }
                        val bSubStart = System.currentTimeMillis()
                        val bTargetElemPre = SmartBoundRetryPlanner.resolveElementForAction(regroundedNext, liveNow.ifEmpty { prevElemsForBatch })
                        val bRes = execute(
                            regroundedNext, a11y, w, h, bTargetElemPre,
                            liveNow.ifEmpty { prevElemsForBatch },
                            goal = goal, targetText = nextTargetText
                        )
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
                        val bFrame = bSettle.frame?.takeIf { it.seq == bLiveSeq && it.pkg == activePackage() }
                        val bAfterPkg = bFrame?.pkg ?: activePackage()
                        val bAfterElems = bFrame?.elements ?: a11y.screenElements()
                        val bAfterScreenSig = TrainingContext.signature(bAfterElems)
                        val bReflect = ActionReflector.reflect(
                            regroundedNext, prevPkgForBatch, bAfterPkg, prevElemsForBatch, bAfterElems, bRes.ok
                        )
                        val bNoChange = bReflect.verdict == ReflectionVerdict.NO_CHANGE
                        timingRecorder.record(
                            TimingSample(
                                ClickTier.TIER0_LOCAL,
                                (System.currentTimeMillis() - bSubStart).coerceAtLeast(1L),
                                settleMs = bSettleMs,
                                modelCalls = 0,
                                ok = bRes.ok
                            )
                        )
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
        } catch (t: Throwable) {
            val safeErr = SecretMasker.mask((t.message ?: t.javaClass.simpleName).take(140))
            val bnMsg = "অপ্রত্যাশিত ত্রুটির কারণে কাজ থামানো হয়েছে ($safeErr)"
            outcome = "stopped"
            stopRequested = true
            try { log("⚠️ $bnMsg") } catch (_: Exception) {}
            try { uiStatus("⚠️ $bnMsg") } catch (_: Exception) {}
            try { notifyStep(0, 0, bnMsg, "ত্রুটি") } catch (_: Exception) {}
        } finally {
            // Always undo task power (wake lock + animation originals),
            // even on stop/error/fast-path exits. No-op when never
            // acquired and nothing is pending.
            try { DevPowerGuard.restore(context) { log(it) } } catch (_: Exception) {}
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
            activeTargetDisplayId = Display.DEFAULT_DISPLAY
            PilotAccessibilityService.setTargetDisplay(Display.DEFAULT_DISPLAY)
            overlay.hideBackgroundStopOverlay()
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

    /**
     * Adaptive settle (see [AdaptiveSettlePolicy]): return once the screen
     * has been quiet for [quietMs] after its last change, or at
     * the [maxWaitMs] cap. A never-changing screen waits the full cap --
     * that is the no-change proof the tap-retry logic relies on -- while a
     * continuously animating screen is cut off at the cap with
     * changed=true instead of stalling the step.
     */
    private fun waitForScreenSettle(
        a11y: PilotAccessibilityService,
        beforeSnap: String,
        maxWaitMs: Long,
        fastMode: Boolean = false,
        beforePkg: String = "",
        initialSeq: Long = -1L,
        quietMs: Long = if (fastMode) 50L else 70L
    ): SettleOutcome {
        val startMs = System.currentTimeMillis()
        val policy = SettlePolicy(
            quietMs = quietMs.coerceIn(40L, 120L),
            capMs = maxWaitMs.coerceAtLeast(1L)
        )
        var sawChange = false
        var lastSnap = beforeSnap
        var lastChangeAtMs = startMs
        var lastFrame: PilotAccessibilityService.ScreenFrame? = null
        val baseSeq = if (initialSeq >= 0L) initialSeq else a11y.currentUiSeq()
        var lastSeq = baseSeq
        var sawSeqMove = false
        while (!stopRequested) {
            val nowMs = System.currentTimeMillis()
            val elapsedMs = nowMs - startMs
            if (elapsedMs >= policy.capMs) break
            // Wake instantly on Accessibility UI events; after a change,
            // only wait out the remaining quiet window.
            val waitSlice = if (sawChange) {
                val quietLeft = policy.quietMs - (nowMs - lastChangeAtMs)
                minOf(policy.capMs - elapsedMs, quietLeft.coerceAtLeast(15L))
            } else {
                minOf(policy.capMs - elapsedMs, 95L)
            }
            a11y.awaitUiEvent(lastSeq, waitSlice.coerceAtLeast(1L))
            val frame = a11y.screenFrame()
            if (frame.seq != baseSeq) sawSeqMove = true
            lastSeq = frame.seq
            lastFrame = frame
            val frameNowMs = System.currentTimeMillis()
            if (frame.snapshot != lastSnap) {
                if (frame.snapshot != beforeSnap) sawChange = true
                lastSnap = frame.snapshot
                lastChangeAtMs = frameNowMs
            }
            if (!sawChange && beforePkg.isNotBlank() && frame.pkg.isNotBlank() &&
                frame.pkg != beforePkg
            ) {
                // App switch counts as a change even if the snapshot text
                // happens to match; quiet still applies before returning.
                sawChange = true
                lastChangeAtMs = frameNowMs
            }
            when (AdaptiveSettlePolicy.decide(
                policy = policy,
                elapsedMs = frameNowMs - startMs,
                msSinceLastChange = frameNowMs - lastChangeAtMs,
                sawChange = sawChange
            )) {
                SettleDecision.SETTLED ->
                    return SettleOutcome(changed = true, reacted = true, frame = frame)
                SettleDecision.TIMED_OUT_CHANGED,
                SettleDecision.TIMED_OUT_NO_CHANGE -> break
                SettleDecision.WAIT -> Unit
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
            val pkgNow = activePackage()
            if (pkgNow != beforePkg && pkgNow.isNotBlank()) return true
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
    private fun replayMacro(
        macro: SavedMacro,
        goal: String,
        timingRecorder: TimingRecorder? = null
    ): Boolean {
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
            val stepT0 = System.currentTimeMillis()
            val res = execute(action, a11y, w, h, goal = goal, targetText = targetText)
            timingRecorder?.record(
                TimingSample(
                    ClickTier.TIER0_LOCAL,
                    (System.currentTimeMillis() - stepT0).coerceAtLeast(1L),
                    modelCalls = 0,
                    ok = res.ok
                )
            )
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
        val pkg = activePackage()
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
        "type" -> "⌨️ লিখছি: \"${SecretMasker.maskShort(a.text, 60)}\""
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
        if (!stealth()) overlay.onBubbleEvent(BubbleEvent.CONFIRM_NEEDED)
        val latch = CountDownLatch(1)
        var result = false
        val pkg = activePackage()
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
                overlay.hideApproval()
                if (!stealth()) overlay.onBubbleEvent(BubbleEvent.REJECTED)
                return false
            }
        }
        if (!stealth()) {
            overlay.onBubbleEvent(
                if (result) BubbleEvent.CONFIRMED else BubbleEvent.REJECTED
            )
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
        scrollContextElems: List<ScreenElement> = emptyList(),
        goal: String = "",
        targetText: String = ""
    ): ExecResult {
        fun px(v: Int, total: Int) = ClickPrecisionGuard.normToPx(v, total).toFloat()
        // Shizuku is used ONLY for ALLOW-gated actions. Sensitive/approval/
        // handoff actions fall through to accessibility, where the approval
        // card / takeover / password block already applies — Shizuku can
        // never bypass those gates.
        fun shizukuAllowed(): Boolean =
            !isSecondaryTarget() &&
                settings.shizukuControlEnabled &&
                ShizukuGate.decide(
                    action = action,
                    goal = goal,
                    targetText = targetText.ifBlank { expectedElem?.label.orEmpty() },
                    approveEveryTap = settings.approveEveryTap,
                    focusedPassword = a11y.focusedIsPassword()
                ) == ShizukuGateDecision.ALLOW &&
                ShizukuController.isReady(context)
        return when (action.action) {
            "tap", "long_press" -> {
                if (action.x !in 0..1000 || action.y !in 0..1000) ExecResult(false)
                else {
                    val tx = ClickPrecisionGuard.normToPx(action.x, w)
                    val ty = ClickPrecisionGuard.normToPx(action.y, h)
                    val touchFirst = action.action == "long_press" ||
                        TapStrategy.preferTouchGesture(
                            activePackage(),
                            a11y.isInsideWebViewAt(tx, ty)
                        ) ||
                        AppExperienceMemory.shouldPreferTouchGesture(
                            activePackage(),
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
                    } else if (shizukuAllowed()) {
                        val szOutcome = if (action.action == "long_press") {
                            ShizukuController.swipeOutcome(context, tx, ty, tx, ty, 650)
                        } else {
                            ShizukuController.tapOutcome(context, tx, ty)
                        }
                        when (szOutcome) {
                            ShizukuController.ShizukuExecOutcome.DISPATCHED_OK -> {
                                log("⚡ Shizuku দিয়ে ${action.action} হলো")
                                ExecResult(true)
                            }
                            ShizukuController.ShizukuExecOutcome.INDETERMINATE -> {
                                log("⚠️ Shizuku ${action.action} নিশ্চিত নয় (timeout/error) — double execution ঠেকাতে fallback বন্ধ")
                                ExecResult(false)
                            }
                            ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED -> {
                                ExecResult(awaitGesture { done ->
                                    a11y.tap(tx.toFloat(), ty.toFloat(), action.action == "long_press", done)
                                })
                            }
                        }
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
                // Shizuku typing: never double-execute if Shizuku IPC timed out or returned indeterminate.
                val focusedBefore = a11y.focusedInputText()
                val shizukuTypeOutcome = if (!a11y.focusedIsPassword() &&
                    shizukuAllowed() &&
                    ShellPolicy.encodeInputText(action.text) != null &&
                    focusedBefore != null && focusedBefore.isEmpty()
                ) {
                    ShizukuController.typeAsciiOutcome(context, action.text)
                } else {
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
                }
                val shizukuTyped = shizukuTypeOutcome == ShizukuController.ShizukuExecOutcome.DISPATCHED_OK &&
                    InputAndKeyboardPolicy.verifyTypedTextMatches(
                        expected = action.text,
                        observedBefore = focusedBefore.orEmpty(),
                        observedAfter = a11y.focusedInputText()
                    )
                if (a11y.focusedIsPassword()) {
                    log("🔒 Password field — নিজে লিখুন"); ExecResult(false)
                } else if (shizukuTypeOutcome == ShizukuController.ShizukuExecOutcome.INDETERMINATE) {
                    log("⚠️ Shizuku টাইপিং নিশ্চিত নয় (timeout/error) — double input ঠেকাতে fallback বন্ধ")
                    ExecResult(false)
                } else if (shizukuTyped) {
                    log("⚡ Shizuku দিয়ে লেখা হলো (ASCII, যাচাই হয়েছে)")
                    ExecResult(true)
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
            "swipe", "scroll_down", "scroll_up", "scroll_left", "scroll_right" -> {
                val seg = ScrollGeometry.computeNormalizedSwipe(action, scrollContextElems)
                val szSwipeOutcome = if (shizukuAllowed()) {
                    ShizukuController.swipeOutcome(
                        context,
                        ClickPrecisionGuard.normToPx(seg[0], w),
                        ClickPrecisionGuard.normToPx(seg[1], h),
                        ClickPrecisionGuard.normToPx(seg[2], w),
                        ClickPrecisionGuard.normToPx(seg[3], h),
                        350
                    )
                } else {
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
                }
                when (szSwipeOutcome) {
                    ShizukuController.ShizukuExecOutcome.DISPATCHED_OK -> ExecResult(true)
                    ShizukuController.ShizukuExecOutcome.INDETERMINATE -> {
                        log("⚠️ Shizuku swipe নিশ্চিত নয় (timeout/error) — double swipe ঠেকাতে fallback বন্ধ")
                        ExecResult(false)
                    }
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED -> ExecResult(awaitGesture { done ->
                        a11y.swipe(px(seg[0], w), px(seg[1], h), px(seg[2], w), px(seg[3], h), done)
                    })
                }
            }
            "enter" -> {
                val szOut = if (shizukuAllowed()) ShizukuController.keyEventOutcome(context, 66)
                else ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
                when (szOut) {
                    ShizukuController.ShizukuExecOutcome.DISPATCHED_OK -> ExecResult(true)
                    ShizukuController.ShizukuExecOutcome.INDETERMINATE -> {
                        log("⚠️ Shizuku Enter নিশ্চিত নয় (timeout/error) — double Enter ঠেকাতে fallback বন্ধ")
                        ExecResult(false)
                    }
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED -> ExecResult(
                        a11y.enter() || DivePilotImeService.instance?.performEnterOrSearch() == true
                    )
                }
            }
            "back" -> {
                val szOut = if (shizukuAllowed()) ShizukuController.keyEventOutcome(context, 4)
                else ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
                when (szOut) {
                    ShizukuController.ShizukuExecOutcome.DISPATCHED_OK -> ExecResult(true)
                    ShizukuController.ShizukuExecOutcome.INDETERMINATE -> ExecResult(false)
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED -> ExecResult(a11y.back())
                }
            }
            "home" -> {
                val szOut = if (shizukuAllowed()) ShizukuController.keyEventOutcome(context, 3)
                else ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
                when (szOut) {
                    ShizukuController.ShizukuExecOutcome.DISPATCHED_OK -> ExecResult(true)
                    ShizukuController.ShizukuExecOutcome.INDETERMINATE -> ExecResult(false)
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED -> ExecResult(a11y.home())
                }
            }
            "recents" -> {
                val szOut = if (shizukuAllowed()) ShizukuController.keyEventOutcome(context, 187)
                else ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
                when (szOut) {
                    ShizukuController.ShizukuExecOutcome.DISPATCHED_OK -> ExecResult(true)
                    ShizukuController.ShizukuExecOutcome.INDETERMINATE -> ExecResult(false)
                    ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED -> ExecResult(a11y.recents())
                }
            }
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

    /**
     * AutoGLM-style handoff: save a secret-free checkpoint, show the existing
     * takeover card, and on resume leave a synthetic history note so the next
     * model step re-observes instead of repeating the manual step.
     * Returns true when the user completed it and tapped resume.
     */
    private fun performHandoff(
        decision: HandoffDecision,
        goal: String,
        step: Int,
        subgoal: String,
        pkg: String,
        history: MutableList<String>
    ): Boolean {
        val checkpoint = HandoffCheckpoint.create(
            goal = goal,
            step = step,
            subgoal = subgoal,
            kind = decision.kind,
            pkg = pkg,
            history = history,
            nowMs = System.currentTimeMillis()
        )
        history.add("[handoff-checkpoint] " + checkpoint.encode().replace("\n", " | "))
        saveCheckpoint(goal, step + 1, history, "paused")
        log("🖐️ Handoff (${decision.kind.name}/${decision.evidenceCode}): ${decision.reasonBn}")
        notifyStep(step, 0, goal, "আপনার পালা — নিজে সম্পন্ন করুন…")
        uiStatus("🖐️ নিজে সম্পন্ন করুন…", showStop = true)
        if (!stealth()) overlay.onBubbleEvent(BubbleEvent.CONFIRM_NEEDED)
        onLiveFrameEvent("Human Takeover দরকার", false)
        speak("এই ধাপটা আপনি নিজে করে চালিয়ে যাও চাপুন")
        val resumed = awaitTakeover(decision.reasonBn)
        if (!resumed || stopRequested) {
            if (!stopRequested) {
                history.add("user cancelled human handoff (${decision.kind.name})")
                saveCheckpoint(goal, step + 1, history, "paused")
            }
            if (!stealth()) overlay.onBubbleEvent(BubbleEvent.PAUSE_REQUESTED)
            log("🛑 Handoff বাতিল — থামলাম")
            overlay.hideStatus()
            return false
        }
        history.add(checkpoint.resumeNote())
        saveCheckpoint(goal, step + 1, history, "running")
        if (!stealth()) overlay.onBubbleEvent(BubbleEvent.CONFIRMED)
        return true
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
        overlay.onBubbleEvent(BubbleEvent.FAILED)
        log(message)
        uiStatus(message.take(90))
        notifyStep(0, 0, message.take(90), "বিরতি")
        speak("কাজটা হয়নি, app-এর log দেখুন")
        main.postDelayed({ overlay.hideStatus() }, 3000)
    }
}
