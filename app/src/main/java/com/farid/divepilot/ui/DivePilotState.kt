package com.farid.divepilot.ui

import com.farid.divepilot.BenchmarkReport
import com.farid.divepilot.LaneHealth
import com.farid.divepilot.LearnedSpot
import com.farid.divepilot.SavedMacro
import com.farid.divepilot.SkillRule
import com.farid.divepilot.TaskCheckpoint
import com.farid.divepilot.TokenStats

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
    val imeEnabled: Boolean = false,
    val imeSelected: Boolean = false,

    val hasApiKey: Boolean = false,
    val hasGeminiKey: Boolean = false,
    val hasGroqKey: Boolean = false,
    val hasOpenRouterKey: Boolean = false,
    val hasGithubToken: Boolean = false,
    val hasGroundingKey: Boolean = false,
    val hasServerPairing: Boolean = false,

    val presetIndex: Int = 0,
    val baseUrl: String = "",
    val model: String = "",
    val liveModel: String = "",
    val githubRepo: String = "",
    val skillPackUrl: String = "",
    val skillOnDemand: Boolean = true,
    val syncingSkills: Boolean = false,

    val liveActive: Boolean = false,
    val liveStatusLabel: String = "fallback recognizer/TTS",
    val running: Boolean = false,
    val activeStep: Int = 0,
    val activeMaxSteps: Int = 0,
    val activePhase: String = "",
    val activeGoal: String = "",

    val goalText: String = "",
    val approveEveryTap: Boolean = false,
    val showBubble: Boolean = false,
    val showCursorBar: Boolean = false,
    val debugOverlay: Boolean = false,
    val ocrFallbackEnabled: Boolean = true,
    val macrosEnabled: Boolean = true,
    val tokenSaverEnabled: Boolean = true,
    val stealthExecution: Boolean = true,
    val strictVisionRouting: Boolean = true,
    val plannerModel: String = "",
    val workerModel: String = "",
    val actionChunkingEnabled: Boolean = true,
    val liveVisionEnabled: Boolean = true,
    val visualLauncherMode: Boolean = false,
    val launcherIndexCount: Int = 0,
    val launcherIndexSummary: String = "এখনো স্ক্যান করা হয়নি",
    val scanningLauncher: Boolean = false,
    val availableVisionModels: List<String> = emptyList(),
    val tokenStats: TokenStats = TokenStats(),
    val groundingEnabled: Boolean = false,
    val groundingBaseUrl: String = "",
    val groundingModel: String = "UI-TARS-1.5-7B",
    val omniParserUrl: String = "",
    val onboardingDone: Boolean = true,

    val checkpoint: TaskCheckpoint? = null,
    val poolCounts: Map<String, Int> = emptyMap(),
    val lanes: List<LaneHealth> = emptyList(),
    val testingLanes: Boolean = false,

    val trainingActive: Boolean = false,
    val trainingSummary: String = "",
    val learnedSpots: List<LearnedSpot> = emptyList(),
    val savedMacros: List<SavedMacro> = emptyList(),
    val skillRules: List<SkillRule> = emptyList(),
    val customRulesCount: Int = 0,
    val remoteRulesCount: Int = 0,
    val learnedRulesCount: Int = 0,
    val cachedPacksCount: Int = 0,
    val pendingPacksCount: Int = 0,
    val benchmarkReport: BenchmarkReport? = null,
    val runningBenchmark: Boolean = false,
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
    val onShowCursorBarChange: (Boolean) -> Unit,
    val onOpenImeSettings: () -> Unit,
    val onShowImePicker: () -> Unit,
    val onDebugOverlayChange: (Boolean) -> Unit,
    val onOcrFallbackChange: (Boolean) -> Unit,
    val onMacrosEnabledChange: (Boolean) -> Unit,
    val onTokenSaverChange: (Boolean) -> Unit,
    val onStealthExecutionChange: (Boolean) -> Unit,
    val onStrictVisionRoutingChange: (Boolean) -> Unit,
    val onPlannerModelChange: (String) -> Unit,
    val onWorkerModelChange: (String) -> Unit,
    val onActionChunkingChange: (Boolean) -> Unit,
    val onLiveVisionChange: (Boolean) -> Unit,
    val onVisualLauncherModeChange: (Boolean) -> Unit,
    val onScanLauncherIndex: () -> Unit,
    val onClearLauncherIndex: () -> Unit,
    val onResetTokenStats: () -> Unit,
    val onSaveGrounding: (enabled: Boolean, baseUrl: String, model: String, key: String) -> Unit,
    val onSaveOmniParserUrl: (String) -> Unit,
    val onFinishOnboarding: () -> Unit,

    val onOpenAccessibility: () -> Unit,
    val onOpenOverlay: () -> Unit,
    val onRequestMic: () -> Unit,
    val onStartCapture: () -> Unit,
    val onStopCapture: () -> Unit,
    val onRequestBattery: () -> Unit,

    val onSelectPreset: (Int) -> Unit,
    val onSelectLiveModel: (String) -> Unit,
    val onSaveModels: (baseUrl: String, model: String, mainKey: String, geminiKey: String, groqKey: String, openRouterKey: String, liveModel: String) -> Unit,
    val onImportBulkKeys: (String) -> Unit,
    val onClearKeyPools: () -> Unit,
    val onTestSelectedModel: (baseUrl: String, model: String, mainKey: String) -> Unit,
    val onTestAllLanes: () -> Unit,
    val onPairServer: (String) -> Unit,
    val onUnpairServer: () -> Unit,

    val onToggleTraining: () -> Unit,
    val onClearTraining: () -> Unit,
    val onImportTrainingUri: (android.net.Uri) -> Unit,
    val onExportTrainingUri: (android.net.Uri) -> Unit,
    val onDeleteSpot: (LearnedSpot) -> Unit,
    val onRunMacro: (SavedMacro) -> Unit,
    val onToggleMacro: (SavedMacro, Boolean) -> Unit,
    val onDeleteMacro: (SavedMacro) -> Unit,
    val onClearMacros: () -> Unit,
    val onSyncSkillPack: (urlOrRepo: String) -> Unit,
    val onSkillOnDemandChange: (Boolean) -> Unit,
    val onAddCustomSkill: (pkgPrefix: String, ruleText: String) -> Unit,
    val onDeleteSkillRule: (SkillRule) -> Unit,
    val onClearRemoteSkills: () -> Unit,
    val onRunBenchmark: () -> Unit,
    val onUploadGithub: (repo: String, token: String) -> Unit,
    val onImportGithub: (repo: String, token: String) -> Unit,
    val onClearLogs: () -> Unit
)
