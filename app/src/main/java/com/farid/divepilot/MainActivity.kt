package com.farid.divepilot

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Rational
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.farid.divepilot.ui.DivePilotActions
import com.farid.divepilot.ui.DivePilotApp
import com.farid.divepilot.ui.DivePilotUiState
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {
    private lateinit var settings: Settings
    private lateinit var overlay: OverlayController
    private lateinit var engine: AgentEngine
    lateinit var trainingStore: TrainingStore
    private lateinit var macroStore: MacroStore
    private lateinit var skillPackStore: SkillPackStore
    private lateinit var launcherIndexStore: LauncherIndexStore
    private lateinit var companion: CompanionStageOverlay
    @Volatile private var scanningLauncher = false

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var live: GeminiLiveClient? = null
    @Volatile private var liveActive = false
    @Volatile private var liveFailedOnce = false
    @Volatile private var pendingCaptureAfterNotif = false
    @Volatile private var pendingVoiceAfterMic = false
    @Volatile private var isActivityResumed = false
    @Volatile private var serverConnectRunning = false
    private val liveVisionGovernor = LiveVisionGovernor(minIntervalMs = 2500L)
    private val liveVisionLoopRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var liveVisionThread: Thread? = null

    private val uiState = mutableStateOf(DivePilotUiState())
    private val isInPipState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        settings = Settings(this)
        DisplayModeManager.load(this)
        // Undo a crashed task's animation-off (persisted originals),
        // off the main thread: Shizuku exec blocks.
        Thread { DevPowerGuard.recoverOnLaunch(applicationContext) }
            .apply { isDaemon = true; name = "divepilot-devpower-recover"; start() }
        // Wake the Website Builder server immediately on open so server
        // free lanes are ready by the time a task starts.
        ServerFreeClient.wake(settings.serverBaseUrl)
        // Direct Render connection: no pairing code/token entry.
        // Auto-connect in the background when not paired yet; an
        // existing (owner) pairing is never overwritten.
        if (settings.hasServerPairing()) validateServerPairing()
        else connectServerFreeLane(manual = false)
        trainingStore = TrainingStore.get(this)
        macroStore = MacroStore.get(this)
        skillPackStore = SkillPackStore.get(this)
        launcherIndexStore = LauncherIndexStore(this)

        val appCtx = applicationContext
        overlay = retainedOverlay ?: OverlayController(appCtx)
            .also { retainedOverlay = it }
        engine = retainedEngine ?: AgentEngine(
            appCtx, settings, overlay,
            {}, {}
        ).also { retainedEngine = it }

        engine.log = { line -> appendLog(line) }
        engine.speak = { speak(it) }
        engine.onFinished = {
            runOnUiThread {
                CompanionPetStore.recordTaskDone(appCtx)
                refreshAllState()
                DivePilotWidgets.refreshAll(appCtx)
                maybeStopAgentServiceBackground(appCtx)
            }
        }
        engine.onStepUpdate = { step, maxSteps, detail, phase ->
            runOnUiThread {
                updateState {
                    it.copy(
                        running = engine.isRunning(),
                        activeStep = step,
                        activeMaxSteps = maxSteps.coerceAtLeast(0),
                        activeGoal = detail,
                        activePhase = phase
                    )
                }
            }
        }
        engine.onLiveFrameEvent = { reason, force ->
            sendLiveVisionSnapshot(reason, forceUserRequest = force)
        }
        engine.onSecondaryDisplayFallback = { noticeBn ->
            handleDisplayFallback(appCtx, noticeBn)
        }
        DisplayModeManager.registerDisplayListener(
            context = appCtx,
            isTaskRunning = {
                engine.isRunning() || liveActive || WebRtcSessionController.state.value.phase.name == "ACTIVE"
            },
            onInvalidated = { noticeBn ->
                handleDisplayFallback(appCtx, noticeBn)
            }
        )
        engine.onSecondaryDisplayFallback = { noticeBn ->
            handleDisplayFallback(appCtx, noticeBn)
        }
        DisplayModeManager.registerDisplayListener(
            context = appCtx,
            isTaskRunning = {
                engine.isRunning() || liveActive || WebRtcSessionController.state.value.phase.name == "ACTIVE"
            },
            onInvalidated = { noticeBn ->
                handleDisplayFallback(appCtx, noticeBn)
            }
        )

        AgentService.onStopAll = { stopAllBackground(appCtx) }
        SharedPointerHud.attach(overlay)
        companion = retainedCompanion ?: CompanionStageOverlay(appCtx)
            .also { retainedCompanion = it }
        SharedCompanionBus.attach(companion)
        companion.onTalkRequested = { runOnUiThread { startListening() } }
        companion.onSpeakRhyme = { rhyme ->
            runOnUiThread {
                val safe = SecretMasker.mask(rhyme)
                if (liveActive) {
                    live?.sendStatus(safe)
                } else {
                    try { tts?.setPitch(1.20f) } catch (_: Exception) {}
                    tts?.speak(safe, TextToSpeech.QUEUE_FLUSH, null, "cat-rhyme-" + System.nanoTime())
                }
            }
        }
        companion.onUserHiddenChanged = { hidden ->
            settings.companionEnabled = !hidden
            runOnUiThread {
                if (!isDestroyed && !isFinishing) updateState { it.copy(companionEnabled = !hidden) }
            }
        }
        overlay.onStop = { stopAllBackground(appCtx) }
        overlay.onVoiceToggle = {
            runOnUiThread {
                if (liveActive || live?.isActive() == true) {
                    val m = live?.toggleMute() ?: false
                    overlay.updateTopPipVoice(!m)
                    overlay.showStatus(if (m) "🔇 Mic mute" else "🎙️ Mic চালু", showStop = false)
                } else {
                    toggleLive()
                }
                updatePipParamsIfNeeded()
            }
        }
        overlay.onQuickCommand = { cmd ->
            runOnUiThread {
                updateState { it.copy(goalText = cmd) }
                startGoal(cmd)
            }
        }
        overlay.onTopPipClosed = {
            settings.topPipOverlayEnabled = false
            runOnUiThread {
                if (!isDestroyed && !isFinishing) updateState { it.copy(topPipOverlayEnabled = false) }
            }
        }
        bindOverlayCallbacks(
            appCtx = appCtx,
            overlay = overlay,
            onUiCursorBarClosed = {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) updateState { it.copy(showCursorBar = false) }
                }
            },
            onBubbleAction = {
                runOnUiThread {
                    if (engine.isRunning()) engine.stop()
                    else if (liveActive) {
                        val m = live?.toggleMute() ?: false
                        appendLog(if (m) "🔇 Live mic mute" else "🎙️ Live mic চালু")
                        overlay.showStatus(if (m) "🔇 Mic mute" else "🎙️ Mic চালু", showStop = false)
                    } else startListening()
                }
            }
        )

        val liveClient = retainedLive ?: GeminiLiveClient(
            applicationContext,
            log = { appendLog(it) },
            onState = { _, _ -> },
            onGoal = { "কাজ শুরু করা যায়নি" },
            onStopTask = {},
            onTraining = { "training unavailable" }
        ).also { retainedLive = it }
        live = liveClient
        liveClient.log = { appendLog(it) }
        liveClient.onState = { active, label ->
            if (!active) {
                stopLiveVisionLoop()
                LiveVoiceService.stop(appCtx)
                maybeStopAgentServiceBackground(appCtx)
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val wasFailedFallback = !active && label.contains("fallback voice")
                if (active) liveFailedOnce = false
                else if (label.contains("ব্যর্থ")) liveFailedOnce = true
                liveActive = active
                overlay.updateTopPipVoice(active)
                updateState { it.copy(liveActive = active, liveStatusLabel = label) }
                updatePipParamsIfNeeded()
                refreshAllState()
                if (wasFailedFallback && isActivityResumed &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    !engine.isRunning()
                ) {
                    startRecognizer()
                }
            }
        }
        liveClient.onGoal = { goal ->
            val latch = CountDownLatch(1)
            var result = "কাজ শুরু করা যায়নি"
            runOnUiThread {
                try {
                    updateState { it.copy(goalText = goal) }
                    result = startGoal(goal)
                } finally {
                    latch.countDown()
                }
            }
            latch.await(5, TimeUnit.SECONDS)
            result
        }
        liveClient.onStopTask = { engine.stop() }
        liveClient.onSteerTask = { instruction ->
            if (engine.isRunning() && engine.steer(instruction)) {
                "নির্দেশটা চলমান কাজে পাঠানো হয়েছে।"
            } else {
                val latch = CountDownLatch(1)
                var started = "কাজ শুরু করা যায়নি"
                runOnUiThread {
                    try {
                        updateState { it.copy(goalText = instruction) }
                        started = startGoal(instruction)
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(5, TimeUnit.SECONDS)
                "আগের কাজ চলছিল না, তাই নতুন কাজ শুরু করেছি: $started"
            }
        }
        liveClient.onRequestScreenFrame = {
            if (!settings.liveVisionEnabled) {
                "Live Vision বন্ধ আছে — হোম ট্যাব থেকে চালু করুন।"
            } else if (sendLiveVisionSnapshot("ব্যবহারকারী স্ক্রিন দেখতে চেয়েছেন", forceUserRequest = true)) {
                "বর্তমান স্ক্রিনটি পাঠানো হয়েছে।"
            } else {
                "স্ক্রিন ক্যাপচার চালু নেই বা সুরক্ষিত স্ক্রিন (password/FLAG_SECURE)।"
            }
        }
        liveClient.onTapScreen = { x, y, lbl ->
            val a11y = PilotAccessibilityService.instance
            if (a11y == null) {
                "Accessibility চালু নেই।"
            } else {
                val (w, h) = a11y.realScreenSize()
                val rawPx = ClickPrecisionGuard.normToPx(x, w)
                val rawPy = ClickPrecisionGuard.normToPx(y, h)
                val pkg = PilotAccessibilityService.currentPackage
                val screenLbl = a11y.nodeTextAt(rawPx, rawPy)
                val safetyLbl = listOf(screenLbl, lbl).filter { it.isNotBlank() }.joinToString(" | ")
                val focusedPw = a11y.focusedIsPassword()
                val rawBlock = LiveDirectActionGuard.checkTapAllowed(
                    pkg = pkg,
                    targetLabel = safetyLbl,
                    approveEveryTap = settings.approveEveryTap,
                    focusedIsPassword = focusedPw,
                    x = x,
                    y = y
                )
                if (rawBlock != null) {
                    appendLog("🛡️ Live 1-hop tap ব্লক: $rawBlock")
                    rawBlock
                } else {
                    val liveElems = a11y.screenElements()
                    val snapped = LiveTapSnapHelper.snap(x, y, lbl, liveElems)
                    val finalX = snapped.x
                    val finalY = snapped.y
                    val finalPx = ClickPrecisionGuard.normToPx(finalX, w)
                    val finalPy = ClickPrecisionGuard.normToPx(finalY, h)
                    val snappedLbl = if (snapped.snapped) a11y.nodeTextAt(finalPx, finalPy) else screenLbl
                    val postSafetyLbl = listOf(snappedLbl, snapped.matchedLabel, lbl)
                        .filter { it.isNotBlank() }.distinct().joinToString(" | ")
                    val postBlock = if (snapped.snapped) {
                        LiveDirectActionGuard.checkTapAllowed(
                            pkg = pkg,
                            targetLabel = postSafetyLbl,
                            approveEveryTap = settings.approveEveryTap,
                            focusedIsPassword = focusedPw,
                            x = finalX,
                            y = finalY
                        )
                    } else null
                    if (postBlock != null) {
                        appendLog("🛡️ Live snap নিরাপত্তা ব্লক: $postBlock")
                        postBlock
                    } else {
                        if (snapped.snapped) {
                            appendLog("🧲 Live স্ন্যাপ: ($x,$y) → ($finalX,$finalY) ${snapped.matchedLabel.take(24)}")
                        }
                        if (!settings.stealthExecution && overlay.canDraw()) {
                            overlay.pointerGlideAndClick(finalPx, finalPy, fastPath = true)
                        }
                        val matchLbl = snapped.matchedLabel.ifBlank { lbl }
                        val touchFirst = TapStrategy.preferTouchGesture(pkg, a11y.isInsideWebViewAt(finalPx, finalPy))
                        val runTouchTap = {
                            val latch = CountDownLatch(1)
                            var tapped = false
                            a11y.tap(finalPx.toFloat(), finalPy.toFloat(), longPress = false) { res ->
                                tapped = res; latch.countDown()
                            }
                            latch.await(900, TimeUnit.MILLISECONDS)
                            tapped
                        }
                        val ok = if (touchFirst) {
                            runTouchTap() ||
                                (matchLbl.length >= 2 && a11y.clickMatchingNode("", matchLbl, finalPx, finalPy, maxDistPx = 110)) ||
                                a11y.clickAt(finalPx, finalPy)
                        } else {
                            (matchLbl.length >= 2 && a11y.clickMatchingNode("", matchLbl, finalPx, finalPy, maxDistPx = 120)) ||
                                a11y.clickAt(finalPx, finalPy) ||
                                runTouchTap()
                        }
                        val displayLbl = snappedLbl.ifBlank { snapped.matchedLabel }.ifBlank { lbl }
                        if (ok) {
                            TokenTracker.recordZeroLlmHit(800L)
                            "ট্যাপ সম্পন্ন (${displayLbl.ifBlank { "$finalX,$finalY" }.take(24)})।"
                        } else {
                            "ট্যাপ কাজ করেনি — run_phone_task দিয়ে চেষ্টা করতে পারেন।"
                        }
                    }
                }
            }
        }
        liveClient.onSwipeScreen = { dir ->
            val a11y = PilotAccessibilityService.instance
            if (a11y == null) {
                "Accessibility চালু নেই।"
            } else {
                val (w, h) = a11y.realScreenSize()
                val (x1, y1, x2, y2) = when (dir) {
                    "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.78f)
                    "left" -> listOf(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
                    "right" -> listOf(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
                    else -> listOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.28f)
                }
                val latch = CountDownLatch(1)
                var swiped = false
                a11y.swipe(x1, y1, x2, y2) { res -> swiped = res; latch.countDown() }
                latch.await(900, TimeUnit.MILLISECONDS)
                if (swiped) "স্ক্রল ($dir) সম্পন্ন।" else "স্ক্রল ব্যর্থ।"
            }
        }
        liveClient.onPressNav = { btn ->
            val a11y = PilotAccessibilityService.instance
            if (a11y == null) {
                "Accessibility চালু নেই।"
            } else {
                val ok = when (btn) {
                    "home" -> a11y.home()
                    "recents", "recent" -> a11y.recents()
                    else -> a11y.back()
                }
                if (ok) "$btn চাপা হয়েছে।" else "$btn কাজ করেনি।"
            }
        }
        liveClient.onAnnotateScreen = { spec ->
            if (!overlay.canDraw()) {
                "Overlay অনুমতি চালু নেই।"
            } else {
                overlay.showAnnotation(spec, fromModel = true)
                "স্ক্রিনে দেখানো হয়েছে।"
            }
        }
        liveClient.onSetupReady = {
            if (settings.liveVisionEnabled) startLiveVisionLoop()
        }
        liveClient.onTraining = { start -> setTraining(start) }
        liveActive = liveClient.isActive()

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val bn = Locale("bn", "BD")
                if ((tts?.isLanguageAvailable(bn) ?: -1) >= 0) tts?.language = bn
                tts?.setOnUtteranceProgressListener(
                    object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            overlay.onBubbleEvent(BubbleEvent.SPEAK_STARTED)
                            SharedCompanionBus.setVoiceLevel(0.45f)
                        }
                        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                            SharedCompanionBus.setVoiceLevel(if ((start and 1) == 0) 0.85f else 0.50f)
                        }
                        override fun onDone(utteranceId: String?) {
                            overlay.onBubbleEvent(BubbleEvent.SPEAK_FINISHED)
                            SharedCompanionBus.setVoiceLevel(0f)
                            if (utteranceId?.startsWith("cat-rhyme-") == true) {
                                try { tts?.setPitch(1.0f) } catch (_: Exception) {}
                            }
                        }
                        @Deprecated("deprecated in API 21")
                        override fun onError(utteranceId: String?) {
                            overlay.onBubbleEvent(BubbleEvent.SPEAK_FINISHED)
                            SharedCompanionBus.setVoiceLevel(0f)
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            overlay.onBubbleEvent(BubbleEvent.SPEAK_FINISHED)
                            SharedCompanionBus.setVoiceLevel(0f)
                        }
                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            overlay.onBubbleEvent(BubbleEvent.SPEAK_FINISHED)
                            SharedCompanionBus.setVoiceLevel(0f)
                            if (utteranceId?.startsWith("cat-rhyme-") == true) {
                                try { tts?.setPitch(1.0f) } catch (_: Exception) {}
                            }
                        }
                    }
                )
            }
        }

        ContextCompat.registerReceiver(
            this,
            stopReceiver,
            IntentFilter(ACTION_STOP_ALL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            IntentFilter().apply {
                addAction(ACTION_PIP_PAUSE)
                addAction(ACTION_PIP_STOP)
                addAction(ACTION_PIP_VOICE)
                addAction(ACTION_PIP_COMMAND)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        ShizukuController.ensureBinderListener {
            runOnUiThread { if (!isDestroyed && !isFinishing) refreshAllState() }
        }
        val actions = buildActions()
        refreshAllState()
        setContent {
            DivePilotApp(
                state = uiState.value,
                actions = actions,
                isInPip = isInPipState.value,
                onEnterPip = { enterPipMode() },
                onTogglePause = { togglePauseAll() },
                onToggleVoice = { handlePipVoiceToggle() },
                onOpenCommand = { openTopPipCommandFromPip() },
                onSendToMuseQuick = { prompt ->
                    appendLog("🚀 Muse-এ পাঠানো হচ্ছে: ${SecretMasker.maskShort(prompt, 48)}")
                    MuseHandoff.sendPromptToMuse(this, prompt) { res ->
                        appendLog("🤖 Muse: ${res.message}")
                        toast(res.message)
                    }
                }
            )
        }

        // Handle a schedule-fire intent BEFORE rescheduleAll, and exclude
        // that schedule from rescheduleAll's missed-reaping: the lookup in
        // handleIncomingIntent is posted 400ms later, and a due UI action
        // inside its grace window must not be dropped before it runs.
        val pendingScheduleId = intent
            ?.getStringExtra(ScheduledAutomationReceiver.EXTRA_ID)
            ?.trim()?.takeIf { it.isNotBlank() }
        handleIncomingIntent(intent)
        ScheduledAutomationStore.rescheduleAll(this, excludeId = pendingScheduleId)
        autoScanActiveKeys(force = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    @Volatile private var lastQuickVoiceAtMs = 0L

    private fun handleIncomingIntent(intent: Intent?) {
        val incomingAction = intent?.action
        if (incomingAction == CompanionTrampolineActivity.ACTION_HEART ||
            incomingAction == CompanionTrampolineActivity.ACTION_DANCE ||
            incomingAction == CompanionTrampolineActivity.ACTION_STOP
        ) {
            intent.action = null
            CompanionTrampolineActivity.handleAction(this, Intent(incomingAction))
            return
        }
        if (incomingAction == ACTION_QUICK_VOICE) {
            // Consume the action so recents/process-death relaunch and
            // double taps cannot re-trigger listening; never start the
            // microphone behind the keyguard (tile/widget on lock screen,
            // or another app sending this exported action).
            intent.action = null
            val now = System.currentTimeMillis()
            val keyguard = getSystemService(android.app.KeyguardManager::class.java)
            if (keyguard?.isKeyguardLocked != true && now - lastQuickVoiceAtMs > 1500L) {
                lastQuickVoiceAtMs = now
                window.decorView.postDelayed({ startListening() }, 200)
            }
        }
        // Scheduled automation: the intent carries ONLY the schedule ID.
        // MainActivity is exported, so a goal extra would let any app
        // inject an agent goal. Look the spec up in the store and
        // re-decide (due / unlocked / sensitive / accessibility) here;
        // unknown, early, or non-runnable IDs run nothing.
        val scheduledId = intent?.getStringExtra(
            ScheduledAutomationReceiver.EXTRA_ID
        )?.trim().orEmpty()
        if (scheduledId.isNotBlank()) {
            intent?.removeExtra(ScheduledAutomationReceiver.EXTRA_ID)
            window.decorView.postDelayed({
                val spec = ScheduledAutomationStore.findById(this, scheduledId)
                if (spec != null) {
                    val keyguard = getSystemService(
                        android.app.KeyguardManager::class.java
                    )
                    val decision = ScheduledAutomationPolicy.decideOnFire(
                        spec = spec,
                        deviceUnlocked = keyguard?.isKeyguardLocked != true,
                        accessibilityReady = PilotAccessibilityService.instance != null,
                        nowMs = System.currentTimeMillis()
                    )
                    when (decision) {
                        ScheduleFireDecision.RUN_UI_ACTION -> {
                            ScheduledAutomationStore.cancelNotification(this, spec.id)
                            ScheduledAutomationStore.consumeAfterFire(this, spec)
                            updateState { it.copy(goalText = spec.goal) }
                            appendLog(
                                "⏰ সময়সূচির কাজ শুরু হচ্ছে: " +
                                    SecretMasker.maskShort(spec.goal, 48)
                            )
                            startGoal(spec.goal)
                        }
                        ScheduleFireDecision.NOT_DUE -> {
                            appendLog("⏰ সময়সূচি এখনো due নয় — চালাইনি")
                        }
                        else -> {
                            ScheduledAutomationStore.cancelNotification(this, spec.id)
                            ScheduledAutomationStore.consumeAfterFire(this, spec)
                            appendLog(
                                "⏰ " + ScheduledAutomationPolicy
                                    .decisionMessageBn(decision, spec.goal)
                            )
                        }
                    }
                }
            }, 400)
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        DisplayModeManager.refreshHardware(this)
        refreshAllState()
        McpBridgeClient.autoWakeAndConnectIfConfigured(applicationContext)
        // Stealth wins over the bubble toggle: no floating chrome at all.
        if (settings.showBubble && !settings.stealthExecution && overlay.canDraw()) {
            overlay.showBubble()
        }
        if (settings.showCursorBar && overlay.canDraw()) overlay.showCursorBar()
        if (settings.topPipOverlayEnabled && overlay.canDraw()) {
            overlay.updateTopPipVoice(liveActive)
            overlay.showTopPipBar()
        }
        companion.onSettingsChanged()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipState.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode) {
            // Cleanly re-render Compose tree & window after exiting PiP to avoid black screen.
            DisplayModeManager.notifyReturnedFromPip()
            window?.decorView?.postInvalidate()
            refreshAllState()
        }
    }

    private fun updatePipParamsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPipState.value) {
            try {
                setPictureInPictureParams(buildPipParams(DisplayModeManager.state.value.paused, liveActive))
            } catch (_: Exception) {}
        }
    }

    private fun handlePipVoiceToggle() {
        if (liveActive || live?.isActive() == true) {
            val muted = live?.toggleMute() ?: false
            overlay.updateTopPipVoice(!muted)
            overlay.showStatus(if (muted) "🔇 Mic mute" else "🎙️ Mic চালু", showStop = false)
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            if (settings.hasGeminiKey()) {
                startLive()
            } else {
                startListening()
            }
        } else {
            toast("Mic অনুমতি চালু নেই — অ্যাপ খুলে অনুমতি দিন")
        }
        updatePipParamsIfNeeded()
    }

    private fun openTopPipCommandFromPip() {
        if (overlay.canDraw()) {
            overlay.updateTopPipVoice(liveActive)
            overlay.showTopPipBar()
            overlay.openQuickCommandComposer()
        } else {
            toast("Setup > Overlay অনুমতি দিলে PiP থেকে চ্যাট কমান্ড পাঠানো যাবে")
        }
    }

    private fun togglePauseAll() {
        val paused = DisplayModeManager.togglePaused()
        WebRtcSessionController.setPaused(paused)
        updatePipParamsIfNeeded()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(paused: Boolean, voiceOn: Boolean = liveActive): PictureInPictureParams {
        val voiceIntent = PendingIntent.getBroadcast(
            this,
            2003,
            Intent(ACTION_PIP_VOICE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cmdIntent = PendingIntent.getBroadcast(
            this,
            2004,
            Intent(ACTION_PIP_COMMAND).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getBroadcast(
            this,
            2001,
            Intent(ACTION_PIP_PAUSE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getBroadcast(
            this,
            2002,
            Intent(ACTION_PIP_STOP).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val voiceAction = RemoteAction(
            Icon.createWithResource(
                this,
                if (voiceOn) android.R.drawable.ic_btn_speak_now else android.R.drawable.ic_lock_silent_mode
            ),
            if (voiceOn) "Mic On" else "Voice",
            if (voiceOn) "Toggle Voice Mute/Off" else "Turn Voice On",
            voiceIntent
        )
        val cmdAction = RemoteAction(
            Icon.createWithResource(this, android.R.drawable.ic_menu_edit),
            "Chat",
            "Send quick chat command",
            cmdIntent
        )
        val pauseAction = RemoteAction(
            Icon.createWithResource(
                this,
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
            ),
            PipActionPolicy.pauseLabel(paused),
            PipActionPolicy.pauseDescription(paused),
            pauseIntent
        )
        val stopAction = RemoteAction(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "STOP",
            "Stop DivePilot immediately",
            stopIntent
        )
        val maxActions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            maxNumPictureInPictureActions
        } else 4
        val orderedActions = PipActionPolicy.buildActionOrder(maxActions).map { kind ->
            when (kind) {
                PipActionKind.VOICE -> voiceAction
                PipActionKind.CHAT -> cmdAction
                PipActionKind.PAUSE -> pauseAction
                PipActionKind.STOP -> stopAction
            }
        }
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(orderedActions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun handleDisplayFallback(appCtx: android.content.Context, noticeBn: String) {
        runOnUiThread {
            if (isDestroyed || isFinishing) {
                stopAllBackground(appCtx)
                DisplayModeManager.fallbackToPip(noticeBn)
                return@runOnUiThread
            }
            if (engine.isRunning() || liveActive || WebRtcSessionController.state.value.phase.name == "ACTIVE") {
                stopAllBackground(appCtx)
            } else {
                PilotAccessibilityService.setTargetDisplay(android.view.Display.DEFAULT_DISPLAY)
                overlay.hideBackgroundStopOverlay()
            }
            DisplayModeManager.fallbackToPip(noticeBn)
            appendLog("⚠️ $noticeBn")
            toast(noticeBn)
            if (isActivityResumed && !isInPipState.value) {
                enterPipMode()
            }
            refreshAllState()
        }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            toast("PiP requires Android 8.0 or newer")
            return
        }
        try {
            val paused = DisplayModeManager.state.value.paused
            if (overlay.canDraw() && settings.topPipOverlayEnabled) {
                overlay.updateTopPipVoice(liveActive)
                overlay.showTopPipBar()
            }
            enterPictureInPictureMode(buildPipParams(paused, liveActive))
        } catch (e: Exception) {
            toast("PiP unavailable: ${e.message ?: "error"}")
        }
    }

    override fun onPause() {
        isActivityResumed = false
        super.onPause()
    }

    private val stopReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            if (AgentService.instance != null) return
            stopAllBackground(applicationContext)
        }
    }

    private val pipActionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            when (i?.action) {
                ACTION_PIP_PAUSE -> togglePauseAll()
                ACTION_PIP_VOICE -> handlePipVoiceToggle()
                ACTION_PIP_COMMAND -> openTopPipCommandFromPip()
                ACTION_PIP_STOP -> {
                    stopAllBackground(applicationContext)
                    refreshAllState()
                }
            }
        }
    }

    override fun onDestroy() {
        val appCtx = applicationContext
        isActivityResumed = false
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(pipActionReceiver) } catch (_: Exception) {}

        // Detach Activity-capturing callbacks so retained objects never leak this Activity.
        engine.log = {}
        engine.speak = {}
        engine.onStepUpdate = { _, _, _, _ -> }
        engine.onFinished = { maybeStopAgentServiceBackground(appCtx) }
        engine.onSecondaryDisplayFallback = { noticeBn ->
            DisplayModeManager.fallbackToPip(noticeBn)
            stopAllBackground(appCtx)
        }

        live?.log = {}
        live?.onState = { active, _ ->
            if (!active) {
                LiveVoiceService.stop(appCtx)
                maybeStopAgentServiceBackground(appCtx)
            }
        }
        live?.onGoal = { "অ্যাপটি বন্ধ আছে — আগে অ্যাপটি খুলে চেষ্টা করুন" }
        live?.onStopTask = { retainedEngine?.stop() }
        live?.onSteerTask = { "অ্যাপটি বন্ধ আছে — আগে অ্যাপটি খুলুন" }
        live?.onRequestScreenFrame = { "অ্যাপটি বন্ধ আছে — আগে অ্যাপটি খুলুন" }
        live?.onTraining = { "অ্যাপটি বন্ধ আছে — আগে অ্যাপটি খুলুন" }
        live?.onTapScreen = { _, _, _ -> "অ্যাপটি বন্ধ আছে" }
        live?.onSwipeScreen = { "অ্যাপটি বন্ধ আছে" }
        live?.onPressNav = { "অ্যাপটি বন্ধ আছে" }
        live?.onAnnotateScreen = { "অ্যাপটি বন্ধ আছে" }
        live?.onSetupReady = null
        stopLiveVisionLoop()

        val sessionActive = engine.isRunning() || liveActive || live?.isActive() == true || trainingActive
        if (isFinishing && !sessionActive) {
            DisplayModeManager.detachCallbacks(unregister = true)
            WebRtcSessionController.stop()
            live?.stop(); LiveVoiceService.stop(appCtx)
            engine.stop(clearCheckpoint = false)
            AgentService.stop(appCtx)
            overlay.hideBackgroundStopOverlay()
            overlay.hideBubble()
            companion.hideAll()
            overlay.onBubbleTap = null
            overlay.onCursorLeft = null
            overlay.onCursorRight = null
            overlay.onCursorBackspace = null
            overlay.onCursorEnter = null
            overlay.onCursorAiReply = null
            overlay.onCursorAiChipSelected = null
            overlay.onCursorBarClose = null
            AgentService.onStopAll = null
            overlay.onStop = null
            retainedLive = null; retainedEngine = null; retainedOverlay = null
        } else {
            DisplayModeManager.detachCallbacks(unregister = false)
            AgentService.onStopAll = { stopAllBackground(appCtx) }
            overlay.onStop = { stopAllBackground(appCtx) }
            bindOverlayCallbacks(appCtx = appCtx, overlay = overlay)
        }
        ShizukuController.clearBinderCallback()
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    private var lastTypingPrewarmMs = 0L

    private fun buildActions() = DivePilotActions(
        onGoalChange = { txt ->
            updateState { it.copy(goalText = txt) }
            val now = System.currentTimeMillis()
            if (txt.trim().length >= 3 && now - lastTypingPrewarmMs > 20_000L) {
                lastTypingPrewarmMs = now
                McpBridgeClient.autoWakeAndConnectIfConfigured(applicationContext)
            }
        },
        onStartGoal = { goal -> startGoal(goal) },
        onStartGoalLocal = { goal -> startGoal(goal, forceLocalApi = true) },
        onStopAll = { engine.stop(); live?.stop(); refreshAllState() },
        onVoiceTap = { startListening() },
        onToggleLive = { toggleLive() },
        onResumeCheckpoint = {
            CheckpointStore(this).load()?.let { cp -> startGoal(cp.goal, cp) }
        },
        onClearCheckpoint = {
            CheckpointStore(this).clear()
            refreshAllState()
            toast("Checkpoint মোছা হয়েছে")
        },
        onApproveEveryTapChange = { checked ->
            settings.approveEveryTap = checked
            updateState { it.copy(approveEveryTap = checked) }
        },
        onShowBubbleChange = { checked ->
            settings.showBubble = checked
            updateState { it.copy(showBubble = checked) }
            if (checked && !settings.stealthExecution && overlay.canDraw()) {
                overlay.showBubble()
            } else overlay.hideBubbleOnly()
        },
        onShowCursorBarChange = { checked ->
            settings.showCursorBar = checked
            updateState { it.copy(showCursorBar = checked) }
            if (checked) {
                if (overlay.canDraw()) overlay.showCursorBar()
                else toast("Setup ট্যাব থেকে আগে Overlay অনুমতি দিন")
            } else overlay.hideCursorBar()
        },
        onOpenImeSettings = { DivePilotImeService.openSettings(this) },
        onShowImePicker = { DivePilotImeService.showPicker(this) },
        onDebugOverlayChange = { checked ->
            settings.debugOverlay = checked
            updateState { it.copy(debugOverlay = checked) }
            if (!checked) {
                overlay.hideDebugElements()
                overlay.hidePointer()
                overlay.hideMarker()
            }
        },
        onOcrFallbackChange = { checked ->
            settings.ocrFallbackEnabled = checked
            updateState { it.copy(ocrFallbackEnabled = checked) }
            toast(if (checked) "On-Device OCR চালু" else "On-Device OCR বন্ধ")
        },
        onMacrosEnabledChange = { checked ->
            settings.macrosEnabled = checked
            updateState { it.copy(macrosEnabled = checked) }
            toast(if (checked) "Macro auto-save ও replay চালু" else "Macro বন্ধ")
        },
        onTokenSaverChange = { checked ->
            settings.tokenSaverEnabled = checked
            updateState { it.copy(tokenSaverEnabled = checked) }
            toast(if (checked) "Token Saver চালু (~৫০–৭৫% সাশ্রয়)" else "Token Saver বন্ধ (ফুল prompt)")
        },
        onStealthExecutionChange = { checked ->
            settings.stealthExecution = checked
            updateState { it.copy(stealthExecution = checked) }
            if (checked) {
                overlay.hideStatus()
                overlay.hidePointer()
                overlay.hideMarker()
                overlay.hideDebugElements()
                overlay.hideBubbleOnly()
                companion.hideAll()
            } else {
                if (settings.showBubble && overlay.canDraw()) overlay.showBubble()
                companion.onSettingsChanged()
            }
            toast(
                if (checked) "অদৃশ্য ব্যাকগ্রাউন্ড মোড চালু — নোটিফিকেশনে ধাপ দেখাবে"
                else "অদৃশ্য মোড বন্ধ — স্ক্রিনে ভিজ্যুয়াল স্ট্যাটাস দেখাবে"
            )
        },
        onStrictVisionRoutingChange = { checked ->
            settings.strictVisionRouting = checked
            updateState { it.copy(strictVisionRouting = checked) }
            toast(if (checked) "Strict Vision গার্ড চালু" else "Strict Vision গার্ড বন্ধ")
        },
        onPlannerModelChange = { picked ->
            settings.plannerModel = picked.trim()
            updateState { it.copy(plannerModel = settings.plannerModel) }
            toast(if (picked.isBlank()) "Planner মডেল: Auto (সেরা ভিশন)" else "Planner মডেল: ${picked.trim()}")
        },
        onWorkerModelChange = { picked ->
            settings.workerModel = picked.trim()
            updateState { it.copy(workerModel = settings.workerModel) }
            toast(if (picked.isBlank()) "Worker মডেল: Auto (দ্রুত ভিশন)" else "Worker মডেল: ${picked.trim()}")
        },
        onActionChunkingChange = { checked ->
            settings.actionChunkingEnabled = checked
            updateState { it.copy(actionChunkingEnabled = checked) }
            toast(if (checked) "Action Chunking চালু (এক কলে ২–৩ ধাপ)" else "Action Chunking বন্ধ")
        },
        onLiveVisionChange = { checked ->
            settings.liveVisionEnabled = checked
            updateState { it.copy(liveVisionEnabled = checked) }
            if (!checked) {
                stopLiveVisionLoop()
                liveVisionGovernor.reset()
            } else if (live?.isActive() == true) {
                startLiveVisionLoop()
            }
            toast(if (checked) "প্রয়োজনমতো Live Vision চালু" else "Live Vision বন্ধ")
        },
        onVisualLauncherModeChange = { checked ->
            settings.visualLauncherMode = checked
            updateState { it.copy(visualLauncherMode = checked) }
            val hint = if (checked && launcherIndexStore.count() == 0) {
                " — আগে 'হোম/ড্রয়ার স্ক্যান' চাপুন"
            } else ""
            toast((if (checked) "অফলাইন অ্যাপ-ম্যাপ চালু" else "ডিরেক্ট ইনটেন্ট লঞ্চ (দ্রুততম)") + hint)
        },
        onScanLauncherIndex = {
            val a11yNow = PilotAccessibilityService.instance
            if (a11yNow == null) {
                toast("আগে Accessibility চালু করুন")
            } else if (!scanningLauncher) {
                scanningLauncher = true
                updateState { it.copy(scanningLauncher = true, launcherIndexSummary = "স্ক্যান শুরু হচ্ছে…") }
                appendLog("🗺️ হোম স্ক্রিন ও অ্যাপ ড্রয়ার স্ক্যান শুরু (0 API)…")
                Thread {
                    val savedCount = try {
                        launcherIndexStore.scanLauncher(
                            a11y = a11yNow,
                            overlay = overlay,
                            stealth = settings.stealthExecution,
                            isCancelled = { !scanningLauncher },
                            onProgress = { msg ->
                                runOnUiThread {
                                    updateState { it.copy(launcherIndexSummary = msg) }
                                }
                            }
                        )
                    } catch (e: Exception) {
                        appendLog("❌ স্ক্যান ব্যর্থ: ${e.message}")
                        0
                    } finally {
                        scanningLauncher = false
                    }
                    runOnUiThread {
                        val summary = launcherIndexStore.summary()
                        appendLog("✅ অফলাইন ম্যাপ সেভ হয়েছে: $savedCount টি অ্যাপ")
                        toast(if (savedCount > 0) "$savedCount টি অ্যাপ ম্যাপে সেভ হয়েছে" else "কোনো আইকন পাওয়া যায়নি")
                        updateState {
                            it.copy(
                                scanningLauncher = false,
                                launcherIndexCount = launcherIndexStore.count(),
                                launcherIndexSummary = summary
                            )
                        }
                    }
                }.apply { name = "divepilot-launcher-scan"; start() }
            }
        },
        onClearLauncherIndex = {
            launcherIndexStore.clear()
            updateState {
                it.copy(
                    launcherIndexCount = 0,
                    launcherIndexSummary = launcherIndexStore.summary()
                )
            }
            toast("অফলাইন অ্যাপ-ম্যাপ মুছে ফেলা হয়েছে")
        },
        onResetTokenStats = {
            TokenTracker.resetAll()
            refreshAllState()
            toast("Token কাউন্টার রিসেট হয়েছে")
        },
        onSaveGrounding = { enabled, baseUrl, model, key ->
            val cleanUrl = baseUrl.trim()
            if (cleanUrl.isNotBlank() && !cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) {
                toast("সঠিক http:// বা https:// Grounding URL দিন")
            } else {
                settings.groundingEnabled = enabled
                settings.groundingBaseUrl = cleanUrl
                settings.groundingModel = model.trim().ifBlank { "gemini-robotics-er-2-preview" }
                if (key.isNotBlank()) {
                    try { settings.saveGroundingKey(key) }
                    catch (e: Exception) { toast("Grounding key সেভ হয়নি: ${e.message}") }
                }
                refreshAllState()
                if (isNonLoopbackHttp(cleanUrl)) {
                    toast("নিরাপত্তার জন্য HTTPS ব্যবহার করুন (HTTP শুধু নিজের localhost/LAN সার্ভারে চালু)")
                } else {
                    toast(if (enabled && cleanUrl.isNotBlank()) "Dual-Model Grounding সেভ হয়েছে" else "Grounding সেটিংস সেভ হয়েছে")
                }
            }
        },
        onSaveOmniParserUrl = { url ->
            val clean = url.trim()
            if (clean.isNotBlank() && !clean.startsWith("https://") && !clean.startsWith("http://")) {
                toast("সঠিক http:// বা https:// URL দিন")
            } else {
                settings.omniParserUrl = clean
                updateState { it.copy(omniParserUrl = clean) }
                if (isNonLoopbackHttp(clean)) {
                    toast("নিরাপত্তার জন্য HTTPS ব্যবহার করুন (HTTP শুধু নিজের localhost/LAN সার্ভারে চালু)")
                } else {
                    toast(if (clean.isBlank()) "OmniParser বন্ধ করা হয়েছে" else "OmniParser URL সেভ হয়েছে")
                }
            }
        },
        onFinishOnboarding = {
            settings.onboardingDone = true
            updateState { it.copy(onboardingDone = true) }
        },
        onOpenAccessibility = {
            startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("DivePilot খুঁজে চালু করুন")
        },
        onOpenOverlay = {
            startActivity(
                Intent(
                    AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        },
        onRequestMic = {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        },
        onStartCapture = { requestCapture() },
        onStopCapture = { CaptureService.stop(this); refreshAllState() },
        onRequestBattery = { requestBatteryExemption() },
        onSelectPreset = { pos ->
            settings.presetIndex = pos
            val preset = Presets.all[pos]
            if (preset.baseUrl.isNotBlank()) {
                settings.baseUrl = preset.baseUrl
                settings.model = preset.model
            }
            appendLog("ℹ️ ${preset.note}")
            refreshAllState()
        },
        onSelectLiveModel = { chosen ->
            val clean = chosen.trim().removePrefix("models/").ifBlank { LiveProtocol.DEFAULT_MODEL }
            settings.liveModel = clean
            liveFailedOnce = false
            live?.resetKeyCooldowns()
            appendLog("🎙️ Live মডেল নির্বাচিত: $clean")
            if (liveActive || live?.isActive() == true) {
                live?.stop()
                window.decorView.postDelayed({ if (!isFinishing && !isDestroyed) startLive() }, 250)
            }
            refreshAllState()
        },
        onSaveModels = { baseUrl, model, mainKey, geminiKey, groqKey, openRouterKey, liveModel ->
            settings.baseUrl = baseUrl
            settings.model = model
            settings.liveModel = liveModel
            liveFailedOnce = false
            live?.resetKeyCooldowns()
            try {
                if (mainKey.isNotBlank()) settings.savePrimaryKeyForUrl(baseUrl, mainKey)
                if (geminiKey.isNotBlank()) settings.saveGeminiKey(geminiKey)
                if (groqKey.isNotBlank()) settings.saveGroqKey(groqKey)
                if (openRouterKey.isNotBlank()) settings.saveOpenRouterKey(openRouterKey)
                val msg = if (geminiKey.isNotBlank() ||
                    (mainKey.isNotBlank() && ProviderKeyRouter.resolveProviderId(baseUrl, mainKey) == "gemini")
                ) {
                    "সেভ হয়েছে — একই key-তে Vision ও Gemini Live চালু!"
                } else {
                    "সেভ হয়েছে (key encrypted থাকে)"
                }
                toast(msg)
                refreshAllState()
                if (mainKey.isNotBlank() || geminiKey.isNotBlank() || groqKey.isNotBlank() || openRouterKey.isNotBlank()) {
                    autoScanActiveKeys(force = true)
                }
            } catch (e: Exception) {
                toast("Key সেভ হয়নি: ${e.message}")
            }
        },
        onImportBulkKeys = { text ->
            if (text.isBlank()) {
                toast("আগে keys paste করুন")
            } else {
                try {
                    val counts = settings.importKeysBulk(text)
                    if (counts.isEmpty()) appendLog("❌ কোনো key চেনা যায়নি — format দেখুন")
                    else {
                        ModelClient.resetCooldowns()
                        live?.resetKeyCooldowns()
                        liveFailedOnce = false
                        val liveHint = if (counts.containsKey("gemini")) " (Gemini Live-ও চালু!)" else ""
                        appendLog("✅ Import: " + counts.entries.joinToString { "${it.key} ${it.value}টা" } + liveHint)
                        autoScanActiveKeys(force = true)
                    }
                    refreshAllState()
                } catch (e: Exception) {
                    toast("Import হয়নি: ${e.message}")
                }
            }
        },
        onClearKeyPools = {
            settings.clearKeyPools()
            ModelClient.resetCooldowns()
            live?.resetKeyCooldowns()
            appendLog("🗑️ Key pool মোছা হয়েছে")
            refreshAllState()
        },
        onTestSelectedModel = { baseUrl, model, mainKey ->
            settings.baseUrl = baseUrl
            settings.model = model
            if (mainKey.isNotBlank()) {
                try {
                    settings.savePrimaryKeyForUrl(baseUrl, mainKey)
                } catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return@DivePilotActions }
            }
            val effectiveKey = mainKey.trim().ifBlank { settings.testKeyForUrl(baseUrl) }
            appendLog("🧪 Test চলছে…")
            Thread {
                val result = try {
                    ModelClient.testConnection(settings.baseUrl, effectiveKey, settings.model)
                } catch (e: Exception) { "❌ ${e.message}" }
                runOnUiThread { appendLog(result); refreshAllState() }
            }.start()
        },
        onTestAllLanes = { testAllLanes() },
        onPairServer = { connectServerFreeLane(manual = true) },
        onUnpairServer = {
            settings.saveServerPairing("")
            settings.serverPairingKind = ""
            // Opt-out: app open must not silently reconnect after this.
            settings.serverConnectOptOut = true
            appendLog("🔌 Server pairing মুছে ফেলা হয়েছে — নিজে Connect না করলে আবার connect হবে না")
            refreshAllState()
        },
        onToggleTraining = { setTraining(!trainingActive) },
        onClearTraining = {
            trainingStore.clear()
            appendLog("🗑️ Training data মোছা")
            refreshAllState()
        },
        onImportTrainingUri = { uri ->
            Thread {
                val msg = try {
                    val json = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    val (spotsAdded, screensAdded) = trainingStore.importJson(json, replaceExisting = false)
                    if (spotsAdded == 0 && screensAdded == 0) "⚠️ ফাইল থেকে কোনো নতুন training data পাওয়া যায়নি"
                    else "✅ Import সফল: ${spotsAdded}টা spot, ${screensAdded}টা screen যোগ হয়েছে"
                } catch (e: Exception) {
                    "❌ Import ব্যর্থ: ${e.message}"
                }
                runOnUiThread {
                    appendLog(msg)
                    toast(msg)
                    refreshAllState()
                }
            }.start()
        },
        onExportTrainingUri = { uri ->
            Thread {
                val msg = try {
                    val json = trainingStore.exportJson()
                    contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(json) }
                        ?: throw IllegalStateException("ফাইল খোলা যায়নি")
                    "✅ Training data export সম্পন্ন"
                } catch (e: Exception) {
                    "❌ Export ব্যর্থ: ${e.message}"
                }
                runOnUiThread {
                    appendLog(msg)
                    toast(msg)
                }
            }.start()
        },
        onDeleteSpot = { spot ->
            trainingStore.removeSpot(spot.pkg, spot.label, spot.screenSig)
            refreshAllState()
        },
        onRunMacro = { macro ->
            updateState { it.copy(goalText = macro.goal) }
            startGoal(macro.goal)
        },
        onToggleMacro = { macro, enabled ->
            macroStore.setEnabled(macro.id, enabled)
            refreshAllState()
        },
        onDeleteMacro = { macro ->
            macroStore.remove(macro.id)
            refreshAllState()
        },
        onClearMacros = {
            macroStore.clear()
            appendLog("🗑️ সব Macro মোছা হয়েছে")
            refreshAllState()
        },
        onSyncSkillPack = { rawUrl ->
            settings.skillPackUrl = rawUrl.trim()
            if (settings.skillPackUrl.isBlank()) {
                toast("GitHub repo (owner/repo) বা HTTPS URL দিন")
            } else {
                updateState { it.copy(syncingSkills = true) }
                appendLog(if (settings.skillOnDemand) "⬇️ কোর স্কিল ও ম্যানিফেস্ট সিঙ্ক হচ্ছে…" else "⬇️ সব স্কিল প্যাক সিঙ্ক হচ্ছে…")
                val useOnDemand = settings.skillOnDemand
                Thread {
                    val result = skillPackStore.syncFromRemote(settings.skillPackUrl, onDemand = useOnDemand)
                    runOnUiThread {
                        updateState { it.copy(syncingSkills = false) }
                        appendLog(result)
                        refreshAllState()
                    }
                }.start()
            }
        },
        onSkillOnDemandChange = { enabled ->
            settings.skillOnDemand = enabled
            appendLog(if (enabled) "📦 On-Demand স্কিল লোডিং চালু (দরকারে অ্যাপ প্যাক নামবে)" else "📦 Full Sync মোড চালু (সব প্যাক একসাথে নামবে)")
            refreshAllState()
        },
        onAddCustomSkill = { pkgPrefix, ruleText ->
            val saved = skillPackStore.addCustom(pkgPrefix, ruleText)
            if (saved == null) {
                toast("নিরাপদ ৬-১৮০ অক্ষরের নিয়ম লিখুন (পাসওয়ার্ড/OTP নয়)")
            } else {
                appendLog("🧩 কাস্টম স্কিল সেভ হয়েছে (${saved.pkgPrefix}): ${saved.rule}")
                refreshAllState()
            }
        },
        onDeleteSkillRule = { rule ->
            skillPackStore.remove(rule.id)
            refreshAllState()
        },
        onClearRemoteSkills = {
            skillPackStore.clearRemote()
            appendLog("🗑️ রিমোট স্কিল ক্যাশ মোছা হয়েছে")
            refreshAllState()
        },
        onRunBenchmark = {
            updateState { it.copy(runningBenchmark = true) }
            Thread {
                val report = BenchmarkRunner.runAll()
                runOnUiThread {
                    updateState { it.copy(runningBenchmark = false, benchmarkReport = report) }
                    appendLog("🏁 Benchmark: ${report.passed}/${report.total} পাস (গড় %.2fms)".format(report.avgMs))
                }
            }.start()
        },
        onUploadGithub = { repo, token ->
            settings.githubRepo = repo
            if (token.isNotBlank()) {
                try { settings.saveGithubToken(token) }
                catch (e: Exception) { toast("Token সেভ হয়নি: ${e.message}"); return@DivePilotActions }
            }
            if (settings.githubRepo.isBlank() || !settings.hasGithubToken()) {
                toast("Repo আর token বসান")
            } else {
                appendLog("⬆️ GitHub-এ training upload হচ্ছে…")
                Thread {
                    val result = try {
                        trainingStore.uploadToGitHub(settings.githubRepo, settings.githubToken())
                    } catch (e: Exception) { "❌ ${e.message}" }
                    runOnUiThread { appendLog(result); refreshAllState() }
                }.start()
            }
        },
        onImportGithub = { repo, token ->
            settings.githubRepo = repo
            if (token.isNotBlank()) {
                try { settings.saveGithubToken(token) }
                catch (e: Exception) { toast("Token সেভ হয়নি: ${e.message}"); return@DivePilotActions }
            }
            if (settings.githubRepo.isBlank()) {
                toast("GitHub repo (owner/repo) বসান")
            } else {
                appendLog("⬇️ GitHub থেকে training import হচ্ছে…")
                Thread {
                    val msg = try {
                        val effectiveToken = if (settings.hasGithubToken()) settings.githubToken() else ""
                        val (spotsAdded, screensAdded) = trainingStore.downloadFromGitHub(settings.githubRepo, effectiveToken)
                        "✅ GitHub থেকে import সফল: ${spotsAdded}টা spot, ${screensAdded}টা screen যোগ হয়েছে"
                    } catch (e: Exception) { "❌ ${e.message}" }
                    runOnUiThread {
                        appendLog(msg)
                        toast(msg)
                        refreshAllState()
                    }
                }.start()
            }
        },
        onClearLogs = {
            logBuffer.clear()
            updateState { it.copy(logs = emptyList()) }
        },
        onRequestShizukuPermission = {
            val status = ShizukuController.status(this)
            if (status == ShizukuController.Status.INSTALLED_NOT_RUNNING ||
                status == ShizukuController.Status.NOT_INSTALLED
            ) {
                toast(ShizukuController.restartGuidanceBn())
                appendLog("⚡ " + ShizukuController.statusBn(status))
            } else {
                ShizukuController.requestPermission { granted ->
                    runOnUiThread {
                        toast(
                            if (granted) "Shizuku অনুমতি পাওয়া গেছে — উন্নত কন্ট্রোল প্রস্তুত।"
                            else "Shizuku অনুমতি মেলেনি — Accessibility দিয়েই কাজ চলবে।"
                        )
                        refreshAllState()
                    }
                }
            }
            refreshAllState()
        },
        onToggleShizuku = { enabled ->
            settings.shizukuControlEnabled = enabled
            toast(if (enabled) "Shizuku কন্ট্রোল চালু" else "Shizuku কন্ট্রোল বন্ধ — Accessibility ব্যবহার হবে")
            refreshAllState()
        },
        onScheduleReminder = {
            val goal = uiState.value.goalText.trim()
            if (goal.length < 3) {
                toast("আগে হোমে কাজটা লিখুন, তারপর সময়সূচি দিন।")
            } else {
                val spec = ScheduleSpec(
                    id = ScheduledAutomationStore.newId(),
                    goal = goal,
                    triggerAtMs = System.currentTimeMillis() + 60 * 60 * 1000L,
                    kind = ScheduleKind.NOTIFY
                )
                val error = spec.validate(System.currentTimeMillis())
                if (error != null) {
                    toast("সময়সূচি দেওয়া যায়নি ($error)")
                } else if (!ScheduledAutomationStore.upsert(this, spec)) {
                    toast("সময়সূচি পূর্ণ — আগে কিছু বাতিল করুন।")
                } else {
                    toast("ঠিক আছে — ১ ঘণ্টা পর মনে করিয়ে দেব।")
                    appendLog(
                        "⏰ সময়সূচি: ১ ঘণ্টা পর মনে করাব — " +
                            SecretMasker.maskShort(goal, 48)
                    )
                }
            }
            refreshAllState()
        },
        onCancelSchedules = {
            ScheduledAutomationStore.loadAll(this).forEach {
                ScheduledAutomationStore.cancel(this, it.id)
            }
            toast("সব সময়সূচি বাতিল করা হয়েছে।")
            refreshAllState()
        },
        onSmoothCursorChange = { enabled ->
            settings.smoothCursorEnabled = enabled
            updateState { it.copy(smoothCursorEnabled = enabled) }
        },
        onHapticClickChange = { enabled ->
            settings.hapticClickEnabled = enabled
            updateState { it.copy(hapticClickEnabled = enabled) }
        },
        onMcpVisualOverlayChange = { enabled ->
            settings.mcpVisualOverlayEnabled = enabled
            updateState { it.copy(mcpVisualOverlayEnabled = enabled) }
        },
        onTopPipOverlayChange = { enabled ->
            settings.topPipOverlayEnabled = enabled
            updateState { it.copy(topPipOverlayEnabled = enabled) }
            if (enabled) {
                if (overlay.canDraw()) {
                    overlay.updateTopPipVoice(liveActive)
                    overlay.showTopPipBar()
                } else {
                    toast("আগে Overlay অনুমতি দিন")
                }
            } else {
                overlay.hideTopPipBar()
            }
        },
        onConfirmCountdownChange = { enabled ->
            settings.confirmCountdownEnabled = enabled
            updateState { it.copy(confirmCountdownEnabled = enabled) }
        },
        onOpenTopPipComposer = {
            openTopPipCommandFromPip()
        },
        onCompanionEnabledChange = { enabled ->
            settings.companionEnabled = enabled
            updateState { it.copy(companionEnabled = enabled) }
            if (enabled && !overlay.canDraw()) toast("আগে Overlay অনুমতি দিন")
            else if (enabled && settings.stealthExecution) toast("Stealth মোড চালু আছে — বিড়াল দেখতে Stealth বন্ধ করুন")
            companion.onSettingsChanged()
        },
        onCompanionSoundChange = { enabled ->
            settings.companionSoundEnabled = enabled
            updateState { it.copy(companionSoundEnabled = enabled) }
        },
        onCompanionRoamingChange = { enabled ->
            settings.companionRoamingEnabled = enabled
            updateState { it.copy(companionRoamingEnabled = enabled) }
            companion.onRoamingSettingChanged()
        },
        onCompanionSkinChange = { skinId ->
            val skin = CompanionSkin.fromId(skinId)
            settings.companionSkin = skin.id
            updateState { it.copy(companionSkin = skin.id) }
            companion.onSkinSettingChanged()
            toast("${skin.emoji} ${skin.labelBn} স্কিন চালু")
        },
        onCompanionShakeChange = { enabled ->
            settings.companionShakeEnabled = enabled
            updateState { it.copy(companionShakeEnabled = enabled) }
            companion.syncShakeState()
            toast(if (enabled) "Shake ট্রিগার চালু (স্ক্রিন বন্ধে auto-off)" else "Shake ট্রিগার বন্ধ")
        },
        onChromeCdpChange = { enabled ->
            settings.chromeCdpEnabled = enabled
            updateState { it.copy(chromeCdpEnabled = enabled) }
            toast(if (enabled) "Chrome CDP Turbo চালু (port 9222 না থাকলে Accessibility চলবে)" else "Chrome CDP Turbo বন্ধ")
        },
        onPinWidget = { kind ->
            val cls = when (kind) {
                "cat" -> LivingCatWidgetProvider::class.java
                "skills" -> QuickSkillsWidgetProvider::class.java
                else -> DivePilotWidgetProvider::class.java
            }
            val ok = DivePilotWidgets.requestPinWidget(this, cls)
            if (!ok) toast("আপনার লঞ্চারে Home Screen চেপে ধরে DivePilot উইজেট যোগ করুন")
        },
        onCompanionPreview = { kind ->
            if (!overlay.canDraw()) {
                toast("আগে Overlay অনুমতি দিন")
            } else {
                val action = when (kind) {
                    "heart" -> CompanionAction.DrawArt(ArtPreset.HEART, colorHex = "#FFFB7185")
                    "dance" -> CompanionAction.Dance(DanceStyle.entries.random())
                    "sing" -> CompanionAction.Sing(SynthMelody.HAPPY_CHIME)
                    "sparkles" -> CompanionAction.FestiveFx(FestiveKind.SPARKLE_RAIN)
                    "petals" -> CompanionAction.FestiveFx(FestiveKind.PETAL_SHOWER)
                    "laser" -> CompanionAction.PlayChase(ChaseKind.LASER_DOT)
                    else -> CompanionAction.Pet
                }
                toast(companion.perform(action))
            }
        }
    )

    private inline fun updateState(block: (DivePilotUiState) -> DivePilotUiState) {
        uiState.value = block(uiState.value)
    }

    private fun refreshAllState() {
        val lanes = settings.lanes()
        val micGranted =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val cp = try { CheckpointStore(this).load() } catch (_: Exception) { null }
        updateState {
            it.copy(
                accessibilityReady = PilotAccessibilityService.instance != null,
                overlayReady = overlay.canDraw(),
                micReady = micGranted,
                captureReady = CaptureService.instance != null,
                batteryExempt = batteryExempt(),
                shizukuInstalled = AppLauncher.isShizukuInstalled(this),
                shizukuStatusBn = ShizukuController.statusBn(ShizukuController.status(this)),
                shizukuEnabled = settings.shizukuControlEnabled,
                scheduleSummaryBn = ScheduledAutomationStore.loadAll(this).let { specs ->
                    if (specs.isEmpty()) "কোনো সময়সূচি নেই"
                    else specs.joinToString("\n") { spec ->
                        val mins = ((spec.triggerAtMs - System.currentTimeMillis()) / 60000L)
                            .coerceAtLeast(0L)
                        "⏰ ${SecretMasker.maskShort(spec.goal, 48)} — প্রায় $mins মিনিট পর"
                    }
                },
                imeEnabled = DivePilotImeService.isEnabled(this),
                imeSelected = DivePilotImeService.isSelected(this),
                hasApiKey = settings.hasApiKey(),
                hasGeminiKey = settings.hasGeminiKey(),
                hasGroqKey = settings.groqKey().isNotBlank(),
                hasOpenRouterKey = settings.openRouterKey().isNotBlank(),
                hasGithubToken = settings.hasGithubToken(),
                hasGroundingKey = settings.hasGroundingKey(),
                hasServerPairing = settings.hasServerPairing(),
                presetIndex = settings.presetIndex,
                baseUrl = settings.baseUrl,
                model = settings.model,
                liveModel = settings.liveModel,
                githubRepo = settings.githubRepo,
                skillPackUrl = settings.skillPackUrl,
                skillOnDemand = settings.skillOnDemand,
                liveActive = liveActive,
                running = engine.isRunning(),
                approveEveryTap = settings.approveEveryTap,
                showBubble = settings.showBubble,
                showCursorBar = settings.showCursorBar,
                debugOverlay = settings.debugOverlay,
                ocrFallbackEnabled = settings.ocrFallbackEnabled,
                macrosEnabled = settings.macrosEnabled,
                tokenSaverEnabled = settings.tokenSaverEnabled,
                stealthExecution = settings.stealthExecution,
                smoothCursorEnabled = settings.smoothCursorEnabled,
                hapticClickEnabled = settings.hapticClickEnabled,
                mcpVisualOverlayEnabled = settings.mcpVisualOverlayEnabled,
                topPipOverlayEnabled = settings.topPipOverlayEnabled,
                confirmCountdownEnabled = settings.confirmCountdownEnabled,
                companionEnabled = settings.companionEnabled,
                companionSoundEnabled = settings.companionSoundEnabled,
                companionRoamingEnabled = settings.companionRoamingEnabled,
                companionSkin = settings.companionSkin,
                companionShakeEnabled = settings.companionShakeEnabled,
                chromeCdpEnabled = settings.chromeCdpEnabled,
                strictVisionRouting = settings.strictVisionRouting,
                plannerModel = settings.plannerModel,
                workerModel = settings.workerModel,
                actionChunkingEnabled = settings.actionChunkingEnabled,
                liveVisionEnabled = settings.liveVisionEnabled,
                visualLauncherMode = settings.visualLauncherMode,
                launcherIndexCount = launcherIndexStore.count(),
                launcherIndexSummary = if (scanningLauncher) uiState.value.launcherIndexSummary else launcherIndexStore.summary(),
                scanningLauncher = scanningLauncher,
                availableVisionModels = settings.availableVisionModels(),
                tokenStats = TokenTracker.snapshot(),
                groundingEnabled = settings.groundingEnabled,
                groundingBaseUrl = settings.groundingBaseUrl,
                groundingModel = settings.groundingModel,
                omniParserUrl = settings.omniParserUrl,
                onboardingDone = settings.onboardingDone,
                checkpoint = cp,
                poolCounts = settings.poolCounts(),
                lanes = ModelClient.laneSnapshot(lanes),
                trainingActive = trainingActive,
                trainingSummary = trainingStore.summary(),
                learnedSpots = trainingStore.allSpots(),
                savedMacros = macroStore.all(),
                skillRules = skillPackStore.all(),
                customRulesCount = skillPackStore.counts().first,
                remoteRulesCount = skillPackStore.counts().second,
                learnedRulesCount = skillPackStore.counts().third,
                cachedPacksCount = skillPackStore.cachedPacksCount(),
                pendingPacksCount = skillPackStore.pendingPacksCount(),
                logs = logBuffer.toList()
            )
        }
    }

    private fun maybeStopAgentService() {
        if (!liveActive && !engine.isRunning() && !trainingActive) AgentService.stop(this)
    }

    /** Starts adaptive 480p frame-diff streaming (~1 FPS when UI changes, 0 FPS while static). */
    private fun startLiveVisionLoop() {
        if (!liveVisionLoopRunning.compareAndSet(false, true)) return
        liveVisionThread = Thread({
            while (liveVisionLoopRunning.get()) {
                val liveRef = live
                if (liveRef == null || !liveRef.isActive() || !settings.liveVisionEnabled) break
                if (engine.isRunning()) {
                    // Yield CaptureService lock & frame reader to AgentEngine during automated multi-step tasks.
                    try { Thread.sleep(400L) } catch (_: InterruptedException) { break }
                    continue
                }
                try {
                    val pkg = PilotAccessibilityService.currentPackage
                    val a11y = PilotAccessibilityService.instance
                    val safe = a11y?.focusedIsPassword() != true &&
                        (pkg.isBlank() || !SpeculativePrefetchPolicy.isSensitivePackage(pkg))
                    val capture = CaptureService.instance
                    if (safe && capture != null) {
                        // Never feed the model its own pen/annotation ink.
                        overlay.prepareAnnotationForCapture()
                        val frame = try {
                            capture.captureLiveFrame(maxWidth = 640, quality = 64)
                        } finally {
                            overlay.restoreAnnotationAfterCapture()
                        }
                        if (frame != null && liveVisionGovernor.shouldSendAdaptive(
                                enabled = settings.liveVisionEnabled,
                                isLiveActive = liveRef.isActive(),
                                forceUserRequest = false,
                                frameHash = frame.dHash,
                                taskRunning = false
                            )
                        ) {
                            val b64 = android.util.Base64.encodeToString(frame.jpegBytes, android.util.Base64.NO_WRAP)
                            if (liveRef.sendVisionFrame(b64, "")) {
                                liveVisionGovernor.markSentFrame(frame.dHash)
                            }
                        }
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(650L) } catch (_: InterruptedException) { break }
            }
            liveVisionLoopRunning.set(false)
        }, "divepilot-live-vision").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopLiveVisionLoop() {
        liveVisionLoopRunning.set(false)
        liveVisionThread?.interrupt()
        liveVisionThread = null
    }

    /** Sends one downscaled, privacy-checked JPEG frame to active Gemini Live Vision. */
    private fun sendLiveVisionSnapshot(reason: String, forceUserRequest: Boolean): Boolean {
        val liveRef = live ?: return false
        if (!liveVisionGovernor.shouldSend(settings.liveVisionEnabled, liveRef.isActive(), forceUserRequest)) {
            return false
        }
        val pkg = PilotAccessibilityService.currentPackage
        if (pkg.isNotBlank() && SpeculativePrefetchPolicy.isSensitivePackage(pkg)) {
            appendLog("🔒 সংবেদনশীল অ্যাপ — Live Vision ফ্রেম পাঠানো হয়নি")
            return false
        }
        if (PilotAccessibilityService.instance?.focusedIsPassword() == true) {
            appendLog("🔒 Password field সক্রিয় — Live Vision ফ্রেম পাঠানো হয়নি")
            return false
        }
        val capture = CaptureService.instance ?: return false
        overlay.prepareAnnotationForCapture()
        val frame = try {
            capture.captureLiveFrame(maxWidth = 720, quality = 68)
        } catch (_: Exception) {
            null
        } finally {
            overlay.restoreAnnotationAfterCapture()
        } ?: return false
        return try {
            val b64 = android.util.Base64.encodeToString(frame.jpegBytes, android.util.Base64.NO_WRAP)
            val sent = liveRef.sendVisionFrame(b64, reason)
            if (sent) {
                liveVisionGovernor.markSentFrame(frame.dHash)
                appendLog("👁️ Live Vision ফ্রেম পাঠানো হয়েছে: $reason")
            }
            sent
        } catch (_: Exception) {
            false
        }
    }

    private fun batteryExempt(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("Settings > Battery > DivePilot > Unrestricted করুন")
            }
        }
    }

    private fun testAllLanes() {
        val lanes = FailoverPolicy.selectTestSample(settings.lanes(), maxKeys = 80)
        if (lanes.isEmpty()) { toast("কোনো API key নেই"); return }
        updateState { it.copy(testingLanes = true) }
        appendLog("🧪 ${lanes.size}টা unique key (সব provider) test শুরু…")
        Thread {
            var ok = 0
            for (lane in lanes) {
                val result = try {
                    ModelClient.testConnection(lane.baseUrl, lane.apiKey, lane.model, lane.pairingId)
                } catch (e: Exception) { "❌ ${e.message}" }
                if (result.startsWith("✅")) ok++
                appendLog("${if (result.startsWith("✅")) "✅" else "❌"} ${lane.label} — ${result.take(90)}")
            }
            appendLog("🧪 Test শেষ: $ok/${lanes.size} lane কাজ করছে")
            runOnUiThread {
                updateState { it.copy(testingLanes = false) }
                refreshAllState()
            }
        }.start()
    }

    private fun autoScanActiveKeys(force: Boolean = false) {
        val lanes = settings.lanes()
        if (lanes.none { it.apiKey.isNotBlank() && it.pairingId.isBlank() }) return
        ModelClient.scanActiveKeysAsync(lanes, force = force) { summary ->
            val extra = buildList {
                if (summary.invalid > 0) add("${summary.invalid}টি নিষ্ক্রিয় বাদ")
                if (summary.rateLimited > 0) add("${summary.rateLimited}টি লিমিটে")
            }.joinToString(", ")
            val msg = if (extra.isNotBlank()) {
                "🔍 অটো কী স্ক্যান: ${summary.active}/${summary.total} সচল কী প্রস্তুত ($extra)"
            } else {
                "🔍 অটো কী স্ক্যান: ${summary.active}/${summary.total} সচল কী প্রস্তুত"
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                appendLog(msg)
                refreshAllState()
            }
        }
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            logBuffer.add(0, line)
            while (logBuffer.size > 120) logBuffer.removeAt(logBuffer.lastIndex)
            updateState { it.copy(logs = logBuffer.toList()) }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /**
     * Direct Render connection with no code/token entry: ask the
     * server for a non-owner visitor pairing and store it encrypted.
     * Runs at most once at a time; failure leaves the app usable on
     * its other lanes and the next open/manual tap retries.
     */
    /** Stored pairing revoked/unknown on the server: clear it and reconnect once. */
    private fun validateServerPairing() {
        Thread {
            val id = settings.serverPairing()
            if (id.isBlank()) return@Thread
            val check = ServerFreeClient.checkPairing(settings.serverBaseUrl, id)
                ?: return@Thread // server unreachable: keep the pairing
            val (registered, revoked, isOwner) = check
            if (registered && !revoked) {
                if (settings.serverPairingKind.isBlank()) {
                    settings.serverPairingKind = if (isOwner) "owner" else "visitor"
                }
                return@Thread
            }
            val wasOwner = settings.serverPairingKind != "visitor"
            settings.saveServerPairing("")
            settings.serverPairingKind = ""
            settings.serverConnectLastAttemptMs = 0L
            appendLog(
                if (wasOwner) "⚠️ আগের server pairing আর চলছে না — সরাসরি নতুন connect হচ্ছে (visitor limit-এ চলবে)"
                else "⚠️ Server pairing মেয়াদ শেষ — সরাসরি নতুন connect হচ্ছে"
            )
            runOnUiThread { refreshAllState(); connectServerFreeLane(manual = false) }
        }.start()
    }

    private fun connectServerFreeLane(manual: Boolean) {
        if (serverConnectRunning) return
        if (settings.hasServerPairing()) { if (manual) toast("Server free lane চালু আছে"); return }
        if (manual) settings.serverConnectOptOut = false
        else if (settings.serverConnectOptOut) return
        // Backoff: auto-connect at most once per 10 minutes.
        val now = System.currentTimeMillis()
        if (!manual && now - settings.serverConnectLastAttemptMs < 600_000L) return
        settings.serverConnectLastAttemptMs = now
        serverConnectRunning = true
        appendLog("🔗 Server-এর সঙ্গে সরাসরি connect হচ্ছে… (code লাগবে না, Render জাগতে সময় লাগতে পারে)")
        Thread {
            try {
                val id = ServerFreeClient.autoPair(settings.serverBaseUrl)
                // Re-check before saving: never overwrite a pairing
                // that appeared while the network call was in flight.
                if (settings.hasServerPairing()) return@Thread
                val saved = settings.saveServerPairing(id)
                if (saved) settings.serverPairingKind = "visitor"
                runOnUiThread {
                    if (saved) {
                        appendLog("✅ Server connect হয়েছে — ৯টা server free lane চালু (key server-এই থাকে)")
                        if (manual) toast("Server free lane চালু")
                    } else {
                        appendLog("❌ Server pairing encrypted করে সেভ করা যায়নি (Keystore error)")
                        if (manual) toast("Server connect সেভ হয়নি — আবার চেষ্টা করুন")
                    }
                    refreshAllState()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    appendLog("❌ Server connect ব্যর্থ: ${e.message} — app আবার খুললে নিজে চেষ্টা হবে")
                    refreshAllState()
                }
            } finally {
                serverConnectRunning = false
            }
        }.start()
    }

    fun setTraining(start: Boolean): String {
        if (start && PilotAccessibilityService.instance == null) {
            val msg = "🎓 Training চালু হয়নি — আগে Accessibility চালু করুন"
            appendLog(msg); return msg
        }
        trainingActive = start
        val gen = trainingGen.incrementAndGet()
        if (start) AgentService.start(this, "Training scan") else maybeStopAgentService()
        PilotAccessibilityService.trainingListener = if (start) { pkg, label, x, y ->
            trainingStore.record(pkg, label, x, y)
        } else null
        if (start) {
            Thread {
                while (trainingActive && gen == trainingGen.get()) {
                    val a11y = PilotAccessibilityService.instance
                    if (a11y != null) {
                        trainingStore.recordScreen(
                            PilotAccessibilityService.currentPackage, a11y.screenText()
                        )
                    }
                    runOnUiThread { refreshAllState() }
                    try { Thread.sleep(4000) } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
        }
        refreshAllState()
        val msg = if (start) "🎓 Training scan চালু — app ব্যবহার করুন, background-এ শিখছে"
        else "🎓 Training scan বন্ধ — ${trainingStore.summary()}"
        appendLog(msg)
        return msg
    }

    private fun toggleLive() {
        if (liveActive || live?.isActive() == true) { live?.stop(); return }
        startLive()
    }

    private fun startLive() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingVoiceAfterMic = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            toast("Mic অনুমতি দিন — সাথে সাথেই ভয়েস চালু হবে"); return
        }
        if (!settings.hasGeminiKey()) {
            toast("Model ট্যাবে Gemini API key বসান — Live-এর জন্য লাগবে")
            appendLog("❌ Gemini key নেই, Live চালু হয়নি")
            return
        }
        recognizer?.destroy(); recognizer = null
        AgentService.start(this, "Gemini Live")
        try {
            LiveVoiceService.start(this)
        } catch (_: Exception) {
            maybeStopAgentService()
            appendLog("⚠️ Background-এ Live চালু করা যায় না — fallback voice ব্যবহার হচ্ছে")
            startRecognizer(); return
        }
        live?.start(LiveProtocol.orderPoolForLive(settings.keyPool("gemini")), settings.liveModel)
    }

    private fun startGoal(
        goal: String,
        resume: TaskCheckpoint? = null,
        forceLocalApi: Boolean = false
    ): String {
        val g = goal.trim()
        if (g.isBlank()) { toast("আগে কাজটা লিখুন বা বলুন"); return "কাজ খালি" }
        if (g.lowercase() in setOf("stop", "থামো", "বন্ধ করো", "থামাও")) {
            engine.stop(); return "থামানো হয়েছে"
        }
        val gl = g.lowercase()
        if (isTrainingCommand(gl)) {
            return setTraining(!("বন্ধ" in gl || "stop" in gl || "off" in gl || "disable" in gl))
        }
        // 0.1s zero-LLM local router for Skydive Cat companion commands (draw heart/star/name, dance, sing, festive, laser, sleep, hide, mini Q&A).
        if (resume == null) {
            if (CompanionLocalQa.isBatteryQuery(g)) {
                val reply = companion.batteryReplyText()
                TokenTracker.recordZeroLlmHit(800L)
                companion.perform(CompanionAction.SpeakText(reply))
                appendLog("🐾 স্কাইডাইভ বিড়াল: $reply (0 LLM)")
                toast(reply)
                return reply
            }
            SharedCompanionBus.tryLocalIntent(g)?.let { msg ->
                TokenTracker.recordZeroLlmHit(900L)
                appendLog("🐾 স্কাইডাইভ বিড়াল: $msg (0 LLM)")
                toast(msg)
                return msg
            }
            ChromeIntentPlanner.tryParseVoiceCommand(g)?.let { cmd ->
                TokenTracker.recordZeroLlmHit(1000L)
                val appCtx = applicationContext
                Thread {
                    val res = when (cmd) {
                        is ChromeVoiceCommand.Open -> ChromeController.openSmart(appCtx, cmd.target, cmd.mode)
                        is ChromeVoiceCommand.TabAction -> ChromeController.performTabAction(appCtx, PilotAccessibilityService.instance, cmd.action, cmd.query)
                        is ChromeVoiceCommand.FindInPage -> ChromeController.findInPage(PilotAccessibilityService.instance, cmd.query)
                        is ChromeVoiceCommand.ReadPage -> ChromeController.readPageInfo(appCtx, PilotAccessibilityService.instance)
                    }
                    val msg = res.optString("message", res.optString("error", "ক্রোম কাজ সম্পন্ন"))
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            appendLog("🌐 Chrome: $msg (0 LLM)")
                            toast(msg)
                        }
                    }
                }.apply { name = "chrome-voice-cmd"; isDaemon = true; start() }
                return "ক্রোমে কাজ শুরু হয়েছে…"
            }
        }
        // Route goals through Muse when enabled, unless user explicitly tapped the Own API button.
        if (resume == null && !forceLocalApi && MuseHandoff.isAlwaysRouteThroughMuse(this)) {
            appendLog("🚀 Muse-এ পাঠানো হচ্ছে: ${SecretMasker.maskShort(g, 48)}")
            MuseHandoff.sendPromptToMuse(this, g) { res ->
                appendLog("🤖 Muse: ${res.message}")
                toast(res.message)
            }
            return "Muse-এ পাঠানো হয়েছে"
        }
        // Day-1 zero-LLM direct shortcut: works even before Accessibility/API keys are set.
        if (resume == null && !hasFollowUpAction(g)) {
            val shortcutDisplayId = if (DisplayModeManager.state.value.effectiveMode == WorkDisplayMode.BACKGROUND) {
                DisplayModeManager.activeSecondaryDisplayId()
            } else {
                android.view.Display.DEFAULT_DISPLAY
            }
            AppLauncher.tryDirectIntent(this, g, launchDisplayId = shortcutDisplayId)?.let { desc ->
                TokenTracker.recordZeroLlmHit(1200L)
                appendLog("⚡ Direct Intent: $desc")
                refreshAllState()
                speak("হয়ে গেছে")
                toast(desc)
                return desc
            }
            // Instant zero-LLM global navigation ("back", "home", "recents") before API/Capture gates.
            val a11yFast = PilotAccessibilityService.instance
            val quickNav = FastLocalPlanner.matchSingleStep(g)
            if (a11yFast != null && quickNav != null && quickNav.action in setOf("back", "home", "recents")) {
                val ok = when (quickNav.action) {
                    "back" -> a11yFast.back()
                    "home" -> a11yFast.home()
                    "recents" -> a11yFast.recents()
                    else -> false
                }
                if (ok) {
                    TokenTracker.recordZeroLlmHit(700L)
                    appendLog("⚡ Fast-path: ${quickNav.reason} (0 LLM)")
                    refreshAllState()
                    return quickNav.reason
                }
            }
        }
        if (settings.lanes().isEmpty()) {
            toast("আগে Model ট্যাবে API key সেভ করুন")
            return "API key নেই"
        }
        if (PilotAccessibilityService.instance == null) {
            toast("Setup ট্যাবে Accessibility চালু করুন")
            return "Accessibility চালু নেই, ব্যবহারকারীকে চালু করতে বলো"
        }
        val canA11yOnly = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        if (CaptureService.instance == null && !canA11yOnly) {
            if (isActivityResumed && !isFinishing && !isDestroyed) {
                toast("আগে 'Screen দেখা চালু' করুন, তারপর আবার শুরু করুন")
                requestCapture()
                return "Screen দেখা চালু নেই, ব্যবহারকারীকে অনুমতি দিতে বলো"
            } else {
                appendLog("📺 Screen অনুমতি দিতে DivePilot অ্যাপটি খুলুন")
                return "অ্যাপটি খুলে 'Screen দেখা চালু' করতে হবে, তারপর আবার চেষ্টা করো"
            }
        }
        if (!overlay.canDraw()) {
            toast("Overlay/bubble অনুমতি দিন — অনুমতির card-এর জন্য লাগবে")
            return "Overlay অনুমতি নেই, ব্যবহারকারীকে দিতে বলো"
        }
        if (engine.isRunning()) return "আগের কাজ চলছে — আগে থামাতে হবে"
        DisplayModeManager.refreshHardware(this)
        val snap = DisplayModeManager.state.value
        val targetDisplayId = if (snap.effectiveMode == WorkDisplayMode.BACKGROUND) {
            val secId = snap.activeSecondaryDisplayId
            if (secId == android.view.Display.DEFAULT_DISPLAY || snap.dexDetected ||
                !DisplayModePolicy.supportsIsolatedSecondaryExecution(Build.VERSION.SDK_INT)
            ) {
                val notice = when {
                    snap.dexDetected -> DisplayModePolicy.DEX_FALLBACK_MESSAGE_BN
                    !DisplayModePolicy.supportsIsolatedSecondaryExecution(Build.VERSION.SDK_INT) ->
                        DisplayModePolicy.API_UNSUPPORTED_FALLBACK_BN
                    else -> DisplayModePolicy.SECONDARY_LAUNCH_FAILED_BN
                }
                DisplayModeManager.fallbackToPip(notice)
                appendLog("⚠️ $notice")
                toast(notice)
                enterPipMode()
                refreshAllState()
                return notice
            }
            secId
        } else {
            android.view.Display.DEFAULT_DISPLAY
        }
        if (settings.showBubble && !settings.stealthExecution) overlay.showBubble()
        AgentService.start(this, "কাজ চলছে")
        val started = if (resume != null) {
            engine.start(g, resume.history, resume.nextStep, targetDisplayId = targetDisplayId)
        } else {
            engine.start(g, targetDisplayId = targetDisplayId)
        }
        if (!started) {
            maybeStopAgentService()
            return "আগের কাজ চলছে — আগে থামাতে হবে"
        }
        if (targetDisplayId != android.view.Display.DEFAULT_DISPLAY) {
            overlay.showBackgroundStopOverlay()
        } else if (DisplayModeManager.state.value.effectiveMode == WorkDisplayMode.PIP) {
            enterPipMode()
        } else {
            moveTaskToBack(true)
        }
        refreshAllState()
        return "কাজ শুরু হয়েছে: $g"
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

    private fun isTrainingCommand(gl: String): Boolean {
        val hasTraining = "training" in gl || "ট্রেনিং" in gl
        if (!hasTraining) return false
        val scanKeywords = listOf("scan", "mode", "স্ক্যান", "মোড")
        val controlWords = listOf("শুরু", "বন্ধ", "চালু", "অফ", "start", "stop", "off", "on", "enable", "disable", "toggle")
        if (scanKeywords.any { it in gl } && controlWords.any { it in gl }) return true
        val words = gl.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size <= 4 && (scanKeywords.any { it in gl } || controlWords.any { it in gl })) return true
        return gl == "training" || gl == "ট্রেনিং"
    }

    private fun requestCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingCaptureAfterNotif = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        launchCaptureIntent()
    }

    private fun launchCaptureIntent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("legacy")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                CaptureService.start(this, resultCode, data)
                appendLog("📺 Screen capture চালু")
                window.decorView.postDelayed({ refreshAllState() }, 700)
            } else {
                toast("Screen অনুমতি দেওয়া হয়নি")
            }
        }
    }

    @Deprecated("legacy")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF && pendingCaptureAfterNotif) {
            pendingCaptureAfterNotif = false
            window.decorView.postDelayed({ launchCaptureIntent() }, 180)
        }
        if (requestCode == REQ_MIC && pendingVoiceAfterMic) {
            pendingVoiceAfterMic = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                window.decorView.postDelayed({ startListening() }, 180)
            }
        }
        refreshAllState()
    }

    /** True for plain HTTP that HostAllowlist would refuse (anything but
     *  an exact user-configured localhost/LAN host). */
    private fun isNonLoopbackHttp(url: String): Boolean {
        if (!url.startsWith("http://", ignoreCase = true)) return false
        val host = HostAllowlist.configuredHost(url) ?: return true
        return HostAllowlist.rejectionReason(url, setOf(host)) != null
    }

    private fun fetchFloatingBarReplies() {
        fetchFloatingBarRepliesAsync(applicationContext, overlay)
    }

    private fun startListening() {
        if (liveActive) { appendLog("🎙️ Live শুনছে — কথা বলুন"); return }
        if (live?.isActive() == true) {
            toast("Gemini Live connect হচ্ছে — একটু অপেক্ষা করুন")
            appendLog("🎙️ Gemini Live connect হচ্ছে — একটু অপেক্ষা করুন")
            return
        }
        if (settings.hasGeminiKey() && !liveFailedOnce) { startLive(); return }
        if (liveFailedOnce) {
            liveFailedOnce = false
            appendLog("⚪ Live ব্যর্থ হয়েছিল — এবার fallback recognizer, পরেরবার আবার Live")
        } else {
            appendLog("⚪ Gemini key নেই — fallback recognizer ব্যবহার হচ্ছে")
        }
        startRecognizer()
    }

    private fun startRecognizer() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            toast("Mic অনুমতি দিন, তারপর আবার চাপুন"); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (settings.geminiKey().isNotBlank()) {
                fallbackToGeminiTranscribe()
            } else {
                toast("এই ফোনে voice recognition নেই — লিখে কাজ দিন")
            }
            return
        }
        if (engine.isRunning()) { engine.stop(); return }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    overlay.onBubbleEvent(BubbleEvent.VOICE_HEARD)
                    if (text.isNotBlank()) {
                        updateState { it.copy(goalText = text) }
                        appendLog("🎙️ শুনলাম: $text")
                        startGoal(text)
                    }
                }
                override fun onError(error: Int) {
                    val canTranscribeFallback = error in setOf(
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_CLIENT
                    ) && settings.geminiKey().isNotBlank() && !GeminiTranscribeClient.isRecording()
                    if (canTranscribeFallback) {
                        appendLog("🎙️ ফোন ভয়েস ব্যর্থ — Gemini Transcribe Live দিয়ে চেষ্টা করছি…")
                        fallbackToGeminiTranscribe()
                        return
                    }
                    val hint = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "মাইক/অডিও সমস্যা"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ইন্টারনেট সমস্যা"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "মাইক অনুমতি নেই"
                        SpeechRecognizer.ERROR_NO_MATCH -> "কথা বোঝা যায়নি"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "কোনো কথা শোনা যায়নি"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ভয়েস সার্ভিস ব্যস্ত"
                        SpeechRecognizer.ERROR_CLIENT -> "ভয়েস বন্ধ হয়েছে"
                        else -> "error $error"
                    }
                    overlay.onBubbleEvent(BubbleEvent.FAILED)
                    appendLog("🎙️ শোনা যায়নি ($hint) — আবার বলুন বা লিখুন")
                    toast("শোনা যায়নি: $hint")
                }
                override fun onReadyForSpeech(params: Bundle?) {
                    overlay.onBubbleEvent(BubbleEvent.TAP_TO_TALK)
                    appendLog("🎙️ বলুন…")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotBlank()) {
                        updateState { it.copy(goalText = partial) }
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 400L)
        }
        recognizer?.startListening(intent)
    }

    private fun fallbackToGeminiTranscribe() {
        val gemKey = settings.geminiKey()
        if (gemKey.isBlank()) {
            toast("Gemini key নেই — লিখে কাজ দিন")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        GeminiTranscribeClient.captureAndTranscribeAsync(
            apiKey = gemKey,
            languageCode = settings.voiceLang.ifBlank { "bn-BD" },
            onStatus = { status -> runOnUiThread { appendLog(status) } },
            onResult = { text ->
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    updateState { it.copy(goalText = text) }
                    appendLog("🎙️ (Transcribe Live) শুনলাম: $text")
                    startGoal(text)
                }
            },
            onError = { err ->
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    appendLog("🎙️ $err")
                    toast(err)
                }
            }
        )
    }

    private fun speak(text: String) {
        if (text.isBlank() || isDestroyed) return
        // Spoken text is a leak surface too (goal/reason may carry a
        // secret): mask before TTS or the live channel hears it.
        val safe = SecretMasker.mask(text)
        if (liveActive) live?.sendStatus(safe)
        else tts?.speak(
            safe, TextToSpeech.QUEUE_FLUSH, null,
            "divepilot-" + System.nanoTime()
        )
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_MIC = 1002
        private const val REQ_NOTIF = 1003
        const val ACTION_STOP_ALL = "com.farid.divepilot.STOP_ALL"
        const val ACTION_QUICK_VOICE = "com.farid.divepilot.QUICK_VOICE"
        const val ACTION_PIP_PAUSE = "com.farid.divepilot.PIP_PAUSE"
        const val ACTION_PIP_STOP = "com.farid.divepilot.PIP_STOP"
        const val ACTION_PIP_VOICE = "com.farid.divepilot.PIP_VOICE"
        const val ACTION_PIP_COMMAND = "com.farid.divepilot.PIP_COMMAND"
        @Volatile private var retainedLive: GeminiLiveClient? = null
        @Volatile private var retainedEngine: AgentEngine? = null
        @Volatile private var retainedOverlay: OverlayController? = null
        @Volatile private var retainedCompanion: CompanionStageOverlay? = null
        @Volatile private var trainingActive: Boolean = false
        private val trainingGen = AtomicInteger(0)
        private val logBuffer = ArrayList<String>()

        @Volatile private var lastCursorHintMs = 0L

        private fun showCursorUnsupportedHintBg(appCtx: android.content.Context) {
            val now = System.currentTimeMillis()
            if (now - lastCursorHintMs < 4000L) return
            lastCursorHintMs = now
            val msg = if (DivePilotImeService.instance == null) {
                "এই টেক্সট বক্সে কার্সর কাজ করতে Setup থেকে DivePilot Keyboard বাছুন"
            } else {
                "কোনো টেক্সট বক্স ফোকাস করা নেই"
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
            }
        }

        private fun fetchFloatingBarRepliesAsync(
            appCtx: android.content.Context,
            overlay: OverlayController
        ) {
            val a11y = PilotAccessibilityService.instance
            if (a11y == null) {
                overlay.showFloatingReplies(emptyList(), statusNote = "⚠️ আগে Accessibility চালু করুন")
                return
            }
            if (a11y.focusedIsPassword()) {
                overlay.showFloatingReplies(emptyList(), statusNote = "🔒 পাসওয়ার্ড ফিল্ড — AI রিপ্লাই বন্ধ")
                return
            }
            overlay.showFloatingReplies(emptyList(), loading = true)
            Thread {
                val elems = try { a11y.screenElements() } catch (_: Exception) { emptyList() }
                val digest = ChatContextAnalyzer.extractThread(elems)
                val replies = try {
                    ModelClient.generateChatReplies(Settings(appCtx).lanes(), digest)
                } catch (_: Exception) {
                    ChatContextAnalyzer.offlineFallbackReplies(digest)
                }
                overlay.showFloatingReplies(replies)
            }.apply { name = "divepilot-bar-reply"; start() }
        }

        /**
         * Bind floating bubble & cursor-bar callbacks using [appCtx] so floating controls
         * continue working even if MainActivity is destroyed in the background.
         */
        fun bindOverlayCallbacks(
            appCtx: android.content.Context,
            overlay: OverlayController,
            onUiCursorBarClosed: (() -> Unit)? = null,
            onBubbleAction: (() -> Unit)? = null
        ) {
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            overlay.onBubbleTap = onBubbleAction ?: {
                mainHandler.post {
                    val eng = retainedEngine
                    val lv = retainedLive
                    if (eng?.isRunning() == true) {
                        eng.stop()
                    } else if (lv?.isActive() == true) {
                        val m = lv.toggleMute()
                        overlay.showStatus(if (m) "🔇 Mic mute" else "🎙️ Mic চালু", showStop = false)
                    } else {
                        try {
                            appCtx.startActivity(
                                Intent(appCtx, MainActivity::class.java).apply {
                                    action = ACTION_QUICK_VOICE
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                }
                            )
                        } catch (_: Exception) {}
                    }
                }
            }
            overlay.onCursorLeft = {
                val ok = DivePilotImeService.instance?.moveCursor(-1) == true ||
                    PilotAccessibilityService.instance?.moveCursor(-1) == true
                if (!ok) showCursorUnsupportedHintBg(appCtx)
            }
            overlay.onCursorRight = {
                val ok = DivePilotImeService.instance?.moveCursor(1) == true ||
                    PilotAccessibilityService.instance?.moveCursor(1) == true
                if (!ok) showCursorUnsupportedHintBg(appCtx)
            }
            overlay.onCursorBackspace = {
                val ok = DivePilotImeService.instance?.deleteBack() == true ||
                    PilotAccessibilityService.instance?.deleteLastChar() == true
                if (!ok) showCursorUnsupportedHintBg(appCtx)
            }
            overlay.onCursorEnter = {
                val ok = PilotAccessibilityService.instance?.enter() == true ||
                    DivePilotImeService.instance?.performEnterOrSearch() == true
                if (!ok) showCursorUnsupportedHintBg(appCtx)
            }
            overlay.onCursorAiReply = {
                fetchFloatingBarRepliesAsync(appCtx, overlay)
            }
            overlay.onCursorAiChipSelected = { reply, autoSend, alreadyInserted, previousInserted ->
                if (autoSend) overlay.hideFloatingReplies()
                val a11y = PilotAccessibilityService.instance
                if (a11y?.focusedIsPassword() == true) {
                    overlay.hideFloatingReplies()
                    mainHandler.post {
                        Toast.makeText(appCtx, "🔒 পাসওয়ার্ড ফিল্ডে লেখা যাবে না", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val ok = if (alreadyInserted) true
                    else DivePilotImeService.instance?.commitAgentText(reply, previousInserted) == true ||
                        a11y?.typeText(reply) == true
                    if (!ok) {
                        mainHandler.post {
                            Toast.makeText(appCtx, "আগে মেসেজ লেখার বক্সে ট্যাপ করুন", Toast.LENGTH_SHORT).show()
                        }
                    } else if (autoSend && !SafetyGate.needsApproval(AgentAction("type", text = reply), reply)) {
                        mainHandler.postDelayed({
                            val svc = PilotAccessibilityService.instance
                            if (svc != null) {
                                svc.clickSendOrEnter { DivePilotImeService.instance?.performEnterOrSearch() == true }
                            } else {
                                DivePilotImeService.instance?.performEnterOrSearch()
                            }
                        }, 90L)
                    }
                }
            }
            overlay.onCursorBarClose = {
                Settings(appCtx).showCursorBar = false
                onUiCursorBarClosed?.invoke()
            }
        }

        private fun maybeStopAgentServiceBackground(appCtx: android.content.Context) {
            val engRunning = retainedEngine?.isRunning() == true
            val liveRunning = retainedLive?.isActive() == true
            if (!liveRunning && !engRunning && !trainingActive) {
                AgentService.stop(appCtx)
            }
        }

        private fun stopAllBackground(appCtx: android.content.Context) {
            DisplayModeManager.setPaused(false)
            WebRtcSessionController.stop()
            retainedEngine?.stop()
            retainedLive?.stop()
            PilotAccessibilityService.setTargetDisplay(android.view.Display.DEFAULT_DISPLAY)
            retainedOverlay?.hideBackgroundStopOverlay()
            if (trainingActive) {
                trainingActive = false
                trainingGen.incrementAndGet()
                PilotAccessibilityService.trainingListener = null
            }
            LiveVoiceService.stop(appCtx)
            AgentService.stop(appCtx)
        }
    }
}
