package com.farid.divepilot.ui

import com.farid.divepilot.LaneHealth
import com.farid.divepilot.LearnedSpot
import com.farid.divepilot.TaskCheckpoint

enum class DivePilotTab(val label: String) {
    HOME("হোম"),
    SETUP("সেটআপ"),
    MODELS("মডেল"),
    ACTIVITY("ট্রেনিং")
}

data class DivePilotUiState(
    val accessibilityReady: Boolean = false,
    val overlayReady: Boolean = false,
    val micReady: Boolean = false,
    val captureReady: Boolean = false,
    val batteryExempt: Boolean = false,
    val shizukuInstalled: Boolean = false,

    val hasApiKey: Boolean = false,
    val hasGeminiKey: Boolean = false,
    val hasGroqKey: Boolean = false,
    val hasOpenRouterKey: Boolean = false,
    val hasGithubToken: Boolean = false,

    val presetIndex: Int = 0,
    val baseUrl: String = "",
    val model: String = "",
    val liveModel: String = "",
    val githubRepo: String = "",

    val liveActive: Boolean = false,
    val liveStatusLabel: String = "fallback recognizer/TTS",
    val running: Boolean = false,
    val activeStep: Int = 0,
    val activeMaxSteps: Int = 25,
    val activePhase: String = "",
    val activeGoal: String = "",

    val goalText: String = "",
    val approveEveryTap: Boolean = false,
    val showBubble: Boolean = false,
    val debugOverlay: Boolean = false,
    val omniParserUrl: String = "",
    val onboardingDone: Boolean = true,

    val checkpoint: TaskCheckpoint? = null,
    val poolCounts: Map<String, Int> = emptyMap(),
    val lanes: List<LaneHealth> = emptyList(),
    val testingLanes: Boolean = false,

    val trainingActive: Boolean = false,
    val trainingSummary: String = "",
    val learnedSpots: List<LearnedSpot> = emptyList(),
    val logs: List<String> = emptyList()
) {
    val readinessCount: Int
        get() = listOf(accessibilityReady, overlayReady, micReady, captureReady, batteryExempt).count { it }
    val totalChecks: Int get() = 5
}

class DivePilotActions(
    val onGoalChange: (String) -> Unit,
    val onStartGoal: (String) -> Unit,
    val onStopAll: () -> Unit,
    val onVoiceTap: () -> Unit,
    val onToggleLive: () -> Unit,
    val onResumeCheckpoint: () -> Unit,
    val onClearCheckpoint: () -> Unit,
    val onApproveEveryTapChange: (Boolean) -> Unit,
    val onShowBubbleChange: (Boolean) -> Unit,
    val onDebugOverlayChange: (Boolean) -> Unit,
    val onSaveOmniParserUrl: (String) -> Unit,
    val onFinishOnboarding: () -> Unit,

    val onOpenAccessibility: () -> Unit,
    val onOpenOverlay: () -> Unit,
    val onRequestMic: () -> Unit,
    val onStartCapture: () -> Unit,
    val onStopCapture: () -> Unit,
    val onRequestBattery: () -> Unit,

    val onSelectPreset: (Int) -> Unit,
    val onSaveModels: (baseUrl: String, model: String, mainKey: String, geminiKey: String, groqKey: String, openRouterKey: String, liveModel: String) -> Unit,
    val onImportBulkKeys: (String) -> Unit,
    val onClearKeyPools: () -> Unit,
    val onTestSelectedModel: (baseUrl: String, model: String, mainKey: String) -> Unit,
    val onTestAllLanes: () -> Unit,

    val onToggleTraining: () -> Unit,
    val onClearTraining: () -> Unit,
    val onDeleteSpot: (LearnedSpot) -> Unit,
    val onUploadGithub: (repo: String, token: String) -> Unit,
    val onClearLogs: () -> Unit
)
