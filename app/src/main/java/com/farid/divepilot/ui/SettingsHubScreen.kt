package com.farid.divepilot.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.CallMade
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.farid.divepilot.DisplayModeManager
import com.farid.divepilot.McpBridgeClient
import com.farid.divepilot.WebRtcSessionController
import com.farid.divepilot.ui.theme.CockpitBg
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotInk
import com.farid.divepilot.ui.theme.PilotMuted

enum class SettingsDestination {
    HOME,
    SETTINGS_HUB,
    DISPLAY_PIP,
    MUSE_HANDOFF,
    MCP_BRIDGE,
    WEBRTC_LIVE,
    PHONE_CONTROL,
    SKILLS_MEMORY,
    MODELS
}

/**
 * Freedive-style Settings hub consolidating all secondary DivePilot panels
 * behind the Home screen's top-right Settings icon.
 */
@Composable
fun SettingsHubScreen(
    state: DivePilotUiState,
    actions: DivePilotActions,
    onBack: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
    onOpenDisplayPicker: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val displaySnap by DisplayModeManager.state.collectAsState()
    val mcpSnap by McpBridgeClient.state.collectAsState()
    val rtcSnap by WebRtcSessionController.state.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CockpitBg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp)
        ) {
            Surface(
                onClick = onBack,
                color = CockpitSurface,
                shape = CircleShape,
                border = BorderStroke(1.dp, CockpitBorder),
                modifier = Modifier
                    .size(48.dp)
                    .testTag("settings_back_btn")
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = PilotInk,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineLarge,
                color = PilotInk
            )
        }

        SettingsRowCard(
            icon = Icons.Rounded.PictureInPictureAlt,
            title = "Display & PiP",
            subtitle = "Active: ${displaySnap.effectiveMode.label} • DeX safety fallback",
            onClick = onOpenDisplayPicker,
            testTag = "settings_display_pip_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.Send,
            title = "Send to Muse",
            subtitle = "Open Muse & paste prompt, then run via MCP",
            onClick = { onNavigate(SettingsDestination.MUSE_HANDOFF) },
            testTag = "settings_muse_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.Link,
            title = "MCP Bridge",
            subtitle = "Status: ${mcpSnap.status.labelBn} • Render FastMCP",
            onClick = { onNavigate(SettingsDestination.MCP_BRIDGE) },
            testTag = "settings_mcp_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.GraphicEq,
            title = "WebRTC Live",
            subtitle = "${rtcSnap.phase.label} • Bengali voice & privacy-gated stream",
            onClick = { onNavigate(SettingsDestination.WEBRTC_LIVE) },
            testTag = "settings_webrtc_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.PhoneAndroid,
            title = "Phone control",
            subtitle = "Shizuku, overlay, keyboard, battery & schedules",
            onClick = { onNavigate(SettingsDestination.PHONE_CONTROL) },
            testTag = "settings_phone_control_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.Widgets,
            title = "Skills & memory",
            subtitle = "Macros, training data, skills & activity logs",
            onClick = { onNavigate(SettingsDestination.SKILLS_MEMORY) },
            testTag = "settings_skills_row"
        )

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Get started",
            style = MaterialTheme.typography.titleMedium,
            color = PilotInk,
            modifier = Modifier.padding(start = 6.dp, bottom = 2.dp)
        )

        SettingsRowCard(
            icon = Icons.Rounded.Layers,
            title = "Model",
            subtitle = if (state.model.isNotBlank()) "Active • ${state.model}" else "Free server models & API lanes",
            onClick = { onNavigate(SettingsDestination.MODELS) },
            testTag = "settings_model_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.AccessibilityNew,
            title = "Accessibility",
            subtitle = if (state.accessibilityReady) "Connected" else "Tap to enable",
            subtitlePositive = state.accessibilityReady,
            external = true,
            onClick = actions.onOpenAccessibility,
            testTag = "settings_accessibility_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.Mic,
            title = "Microphone",
            subtitle = if (state.micReady) "Allowed" else "Requested only when needed",
            subtitlePositive = state.micReady,
            external = true,
            onClick = actions.onRequestMic,
            testTag = "settings_mic_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.ScreenshotMonitor,
            title = "Screen capture",
            subtitle = if (state.captureReady) "Active" else "Start MediaProjection capture",
            subtitlePositive = state.captureReady,
            external = true,
            onClick = if (state.captureReady) actions.onStopCapture else actions.onStartCapture,
            testTag = "settings_capture_row"
        )
        SettingsRowCard(
            icon = Icons.Rounded.Settings,
            title = "Developer options",
            subtitle = "Simulate secondary displays → None (fix overlay)",
            external = true,
            onClick = { DisplayModeManager.openDeveloperOptions(context) },
            testTag = "settings_dev_options_row"
        )

        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun SettingsRowCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    subtitlePositive: Boolean = false,
    external: Boolean = false,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        color = CockpitSurface,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, CockpitBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = PilotCyan,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = PilotInk
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (subtitlePositive) PilotEmerald else PilotMuted
                )
            }
            Icon(
                imageVector = if (external) Icons.Rounded.CallMade else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = PilotMuted,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
