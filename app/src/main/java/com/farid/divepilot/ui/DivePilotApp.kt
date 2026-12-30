package com.farid.divepilot.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.farid.divepilot.DisplayModeManager
import com.farid.divepilot.McpApprovalCoordinator
import com.farid.divepilot.WebRtcSessionController
import com.farid.divepilot.WorkDisplayMode
import com.farid.divepilot.ui.theme.CockpitBg
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.DivePilotTheme
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotMuted
import com.farid.divepilot.ui.theme.PilotOnAccent

/**
 * Root Freedive-style UI shell for DivePilot:
 * - Single clean Home screen (no bottom navigation bar).
 * - All secondary tools/panels live inside the top-right Settings icon hub.
 * - Renders compact PipCompactScreen when Android enters Picture-in-Picture mode.
 * - Keys the content tree by DisplayModeManager.renderEpoch so returning from PiP
 *   cleanly re-renders without a black frame.
 */
@Composable
fun DivePilotApp(
    state: DivePilotUiState,
    actions: DivePilotActions,
    isInPip: Boolean = false,
    onEnterPip: () -> Unit = {},
    onTogglePause: () -> Unit = {},
    onToggleVoice: () -> Unit = {},
    onOpenCommand: () -> Unit = {},
    onSendToMuseQuick: (String) -> Unit = {}
) {
    DivePilotTheme {
        val context = LocalContext.current
        val displaySnap by DisplayModeManager.state.collectAsState()
        val pendingMcpApproval by McpApprovalCoordinator.pending.collectAsState()

        var destination by remember { mutableStateOf(SettingsDestination.HOME) }
        var showDisplayPicker by remember { mutableStateOf(false) }

        if (isInPip) {
            PipCompactScreen(
                state = state,
                onTogglePause = onTogglePause,
                onToggleVoice = onToggleVoice,
                onOpenCommand = onOpenCommand,
                onStop = {
                    DisplayModeManager.setPaused(false)
                    WebRtcSessionController.stop()
                    actions.onStopAll()
                }
            )
            return@DivePilotTheme
        }

        Scaffold(
            containerColor = CockpitBg,
            contentWindowInsets = WindowInsets.safeDrawing
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(CockpitBg)
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                // Re-key on renderEpoch after returning from PiP to avoid black surface frames.
                key(displaySnap.renderEpoch) {
                    val constrained = Modifier
                        .fillMaxSize()
                        .widthIn(max = 640.dp)

                    when (destination) {
                        SettingsDestination.HOME -> FreediveHomeScreen(
                            state = state,
                            actions = actions,
                            onOpenSettings = { destination = SettingsDestination.SETTINGS_HUB },
                            onOpenModels = { destination = SettingsDestination.MODELS },
                            onOpenMuse = { destination = SettingsDestination.MUSE_HANDOFF },
                            onOpenMcpBridge = { destination = SettingsDestination.MCP_BRIDGE },
                            onEnterPip = onEnterPip,
                            onOpenDisplayPicker = { showDisplayPicker = true },
                            onSendToMuseQuick = onSendToMuseQuick,
                            modifier = constrained
                        )

                        SettingsDestination.SETTINGS_HUB -> SettingsHubScreen(
                            state = state,
                            actions = actions,
                            onBack = { destination = SettingsDestination.HOME },
                            onNavigate = { target ->
                                if (target == SettingsDestination.DISPLAY_PIP) {
                                    showDisplayPicker = true
                                } else {
                                    destination = target
                                }
                            },
                            onOpenDisplayPicker = { showDisplayPicker = true },
                            modifier = constrained
                        )

                        SettingsDestination.DISPLAY_PIP -> FreediveHomeScreen(
                            state = state,
                            actions = actions,
                            onOpenSettings = { destination = SettingsDestination.SETTINGS_HUB },
                            onOpenModels = { destination = SettingsDestination.MODELS },
                            onOpenMuse = { destination = SettingsDestination.MUSE_HANDOFF },
                            onOpenMcpBridge = { destination = SettingsDestination.MCP_BRIDGE },
                            onEnterPip = onEnterPip,
                            onOpenDisplayPicker = { showDisplayPicker = true },
                            onSendToMuseQuick = onSendToMuseQuick,
                            modifier = constrained
                        )

                        SettingsDestination.MUSE_HANDOFF -> MuseHandoffScreen(
                            initialPrompt = state.goalText,
                            onBack = { destination = SettingsDestination.SETTINGS_HUB },
                            modifier = constrained
                        )

                        SettingsDestination.MCP_BRIDGE -> McpBridgeScreen(
                            onBack = { destination = SettingsDestination.SETTINGS_HUB },
                            modifier = constrained
                        )

                        SettingsDestination.WEBRTC_LIVE -> WebRtcLiveScreen(
                            onBack = { destination = SettingsDestination.SETTINGS_HUB },
                            modifier = constrained
                        )

                        SettingsDestination.PHONE_CONTROL -> {
                            BackHandler { destination = SettingsDestination.SETTINGS_HUB }
                            Column(modifier = constrained) {
                                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                    SubScreenHeader(
                                        title = "Phone control",
                                        onBack = { destination = SettingsDestination.SETTINGS_HUB }
                                    )
                                }
                                SetupTab(
                                    state = state,
                                    actions = actions,
                                    onOpenMcpBridge = { destination = SettingsDestination.MCP_BRIDGE },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        SettingsDestination.SKILLS_MEMORY -> {
                            BackHandler { destination = SettingsDestination.SETTINGS_HUB }
                            Column(modifier = constrained) {
                                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                    SubScreenHeader(
                                        title = "Skills & memory",
                                        onBack = { destination = SettingsDestination.SETTINGS_HUB }
                                    )
                                }
                                ActivityTab(
                                    state = state,
                                    actions = actions,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        SettingsDestination.MODELS -> {
                            BackHandler { destination = SettingsDestination.SETTINGS_HUB }
                            Column(modifier = constrained) {
                                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                    SubScreenHeader(
                                        title = "Model",
                                        onBack = { destination = SettingsDestination.SETTINGS_HUB }
                                    )
                                }
                                ModelsTab(
                                    state = state,
                                    actions = actions,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showDisplayPicker) {
            WhereDivePilotWorksDialog(
                onDismiss = { showDisplayPicker = false },
                onChooseOnScreen = {
                    DisplayModeManager.selectMode(context, WorkDisplayMode.ON_SCREEN)
                    showDisplayPicker = false
                },
                onChoosePip = {
                    DisplayModeManager.selectMode(context, WorkDisplayMode.PIP)
                    showDisplayPicker = false
                    onEnterPip()
                },
                onChooseBackground = {
                    val resolution = DisplayModeManager.selectMode(context, WorkDisplayMode.BACKGROUND)
                    showDisplayPicker = false
                    if (resolution.fellBackFromBackground) {
                        // Safe Galaxy A07 DeX/missing-display fallback: enter PiP and keep Bengali notice.
                        onEnterPip()
                    }
                },
                onOpenDeveloperOptions = {
                    showDisplayPicker = false
                    DisplayModeManager.openDeveloperOptions(context)
                }
            )
        }

        pendingMcpApproval?.let { req ->
            McpApprovalDialog(
                request = req,
                onApprove = { McpApprovalCoordinator.resolve(req.id, true) },
                onDeny = { McpApprovalCoordinator.resolve(req.id, false) },
                onAllowSession = {
                    McpApprovalCoordinator.resolveDecision(
                        req.id,
                        McpApprovalCoordinator.ApprovalDecision.ALLOW_APP_10_MIN
                    )
                }
            )
        }

        if (!state.onboardingDone) {
            OnboardingDialog(
                onFinish = {
                    actions.onFinishOnboarding()
                    if (state.readinessCount < state.totalChecks) {
                        destination = SettingsDestination.PHONE_CONTROL
                    }
                }
            )
        }
    }
}

@Composable
private fun OnboardingDialog(onFinish: () -> Unit) {
    AlertDialog(
        onDismissRequest = onFinish,
        containerColor = CockpitSurfaceHigh,
        title = {
            Text(
                text = "Welcome to DivePilot",
                style = MaterialTheme.typography.headlineSmall,
                color = PilotCyan
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OnboardingStep(
                    icon = Icons.Rounded.CheckCircle,
                    title = "1. Enable permissions once",
                    detail = "Turn on Accessibility, Overlay, and Mic from Settings → Phone control."
                )
                OnboardingStep(
                    icon = Icons.Rounded.Mic,
                    title = "2. Voice, PiP & Muse MCP",
                    detail = "Use On screen or PiP while working, or send prompts directly to Muse with MCP Bridge."
                )
                OnboardingStep(
                    icon = Icons.Rounded.Security,
                    title = "3. Privacy & bright red STOP",
                    detail = "Password, OTP, bKash, and Nagad screens are never streamed or read aloud. STOP is always red."
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onFinish,
                colors = ButtonDefaults.buttonColors(
                    containerColor = PilotCyan,
                    contentColor = PilotOnAccent
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("onboarding_start_button")
            ) {
                Text("Get started")
            }
        }
    )
}

@Composable
private fun OnboardingStep(icon: ImageVector, title: String, detail: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = PilotEmerald, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
        }
    }
}
