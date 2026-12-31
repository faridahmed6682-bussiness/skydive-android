package com.farid.divepilot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.farid.divepilot.DisplayModeManager
import com.farid.divepilot.DisplayModePolicy
import com.farid.divepilot.McpBridgeClient
import com.farid.divepilot.McpBridgeStatus
import com.farid.divepilot.R
import com.farid.divepilot.WebRtcSessionController
import com.farid.divepilot.WorkDisplayMode
import com.farid.divepilot.ui.theme.CockpitBg
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotInk
import com.farid.divepilot.ui.theme.PilotMuted
import com.farid.divepilot.ui.theme.PilotOnAccent
import com.farid.divepilot.ui.theme.PilotStopRed
import java.util.Calendar

/**
 * Freedive-style flat dark plum Home screen tuned for Galaxy A07 (4GB RAM):
 * - Zero blur, zero frosted glass, zero infinite glow animations.
 * - All secondary panels live inside the top-right Settings icon.
 * - STOP button is always bright red (#DC2626) and large while work is active.
 */
@Composable
fun FreediveHomeScreen(
    state: DivePilotUiState,
    actions: DivePilotActions,
    onOpenSettings: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenMuse: () -> Unit,
    onOpenMcpBridge: () -> Unit,
    onEnterPip: () -> Unit,
    onOpenDisplayPicker: () -> Unit,
    onSendToMuseQuick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val displaySnap by DisplayModeManager.state.collectAsState()
    val mcpSnap by McpBridgeClient.state.collectAsState()
    val rtcSnap by WebRtcSessionController.state.collectAsState()

    val greeting = remember {
        when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
    }

    val isBusy = state.running || state.liveActive || rtcSnap.phase.name == "ACTIVE"
    val modelPillLabel = remember(state.model, state.hasServerPairing) {
        val m = state.model.trim()
        when {
            m.isNotBlank() -> m.take(18) + if (m.length > 18) "…" else ""
            state.hasServerPairing -> "free:auto"
            else -> "Select model"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CockpitBg)
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // ---- Top Bar (Menu, Share/Muse, Model Pill, Settings) ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("home_menu_btn")
                ) {
                    Icon(
                        Icons.Rounded.Menu,
                        contentDescription = "Menu",
                        tint = PilotInk,
                        modifier = Modifier.size(22.dp)
                    )
                }
                IconButton(
                    onClick = onOpenMuse,
                    modifier = Modifier.testTag("home_muse_share_btn")
                ) {
                    Icon(
                        Icons.Rounded.Share,
                        contentDescription = "Send to Muse",
                        tint = PilotInk,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Surface(
                onClick = onOpenModels,
                color = CockpitSurface,
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, CockpitBorder),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("home_model_pill")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = modelPillLabel,
                        style = MaterialTheme.typography.titleSmall,
                        color = PilotInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(
                        Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = PilotMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.testTag("home_settings_btn")
            ) {
                Icon(
                    Icons.Rounded.Tune,
                    contentDescription = "Settings",
                    tint = PilotInk,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        // ---- Center Content (Mascot Hero + Live Task / DeX Notice) ----
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // Optional DeX / secondary display fallback notice (Bengali)
            displaySnap.noticeBn?.let { notice ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                    border = BorderStroke(1.dp, PilotCyan),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotInk
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { DisplayModeManager.openDeveloperOptions(context) },
                                shape = RoundedCornerShape(22.dp),
                                border = BorderStroke(1.dp, CockpitBorder),
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("Developer options", color = PilotCyan)
                            }
                            TextButton(
                                onClick = { DisplayModeManager.clearNotice() },
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("Dismiss", color = PilotMuted)
                            }
                        }
                    }
                }
            }

            // Static crisp mascot (zero blur / glow for A07 4GB)
            Image(
                painter = painterResource(id = R.drawable.divepilot_mascot),
                contentDescription = "DivePilot mascot",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(164.dp)
                    .clip(RoundedCornerShape(22.dp))
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = greeting,
                style = MaterialTheme.typography.titleMedium,
                color = PilotCyan
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (isBusy) "Working on your task" else "What’s on your mind?",
                style = MaterialTheme.typography.headlineLarge,
                color = PilotInk,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(14.dp))

            // Quick status / Muse handoff pill
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = onOpenMcpBridge,
                    color = CockpitSurface,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, CockpitBorder),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("home_mcp_chip")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (mcpSnap.status == McpBridgeStatus.ONLINE) PilotEmerald
                                    else PilotMuted
                                )
                        )
                        Text(
                            text = if (mcpSnap.status == McpBridgeStatus.ONLINE) "MCP Online" else "MCP Bridge",
                            style = MaterialTheme.typography.labelLarge,
                            color = PilotInk
                        )
                    }
                }
                Surface(
                    onClick = {
                        if (state.goalText.isNotBlank()) onSendToMuseQuick(state.goalText)
                        else onOpenMuse()
                    },
                    color = CockpitSurface,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, CockpitBorder),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("home_muse_chip")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            tint = PilotCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Ask Muse",
                            style = MaterialTheme.typography.labelLarge,
                            color = PilotInk
                        )
                    }
                }
            }

            // Active task live card + ALWAYS-VISIBLE BIG BRIGHT RED STOP BUTTON
            if (isBusy) {
                Spacer(Modifier.height(16.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                    border = BorderStroke(1.dp, CockpitBorder),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = buildString {
                                if (state.activeStep > 0) append("Step ${state.activeStep}")
                                if (state.activeMaxSteps > 0) append("/${state.activeMaxSteps}")
                                if (state.activePhase.isNotBlank()) {
                                    if (isNotEmpty()) append(" • ")
                                    append(state.activePhase)
                                }
                                if (isEmpty()) append(if (state.liveActive) "Live voice active" else "Running")
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = PilotEmerald
                        )
                        if (state.activeGoal.isNotBlank()) {
                            Text(
                                text = state.activeGoal,
                                style = MaterialTheme.typography.bodySmall,
                                color = PilotMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val nowPaused = DisplayModeManager.togglePaused()
                                    WebRtcSessionController.setPaused(nowPaused)
                                },
                                shape = RoundedCornerShape(22.dp),
                                border = BorderStroke(1.dp, CockpitBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("home_pause_btn")
                            ) {
                                Icon(
                                    if (displaySnap.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                    contentDescription = null,
                                    tint = PilotInk,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (displaySnap.paused) "Resume" else "Pause", color = PilotInk)
                            }
                            OutlinedButton(
                                onClick = onEnterPip,
                                shape = RoundedCornerShape(22.dp),
                                border = BorderStroke(1.dp, CockpitBorder),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("home_enter_pip_btn")
                            ) {
                                Icon(
                                    Icons.Rounded.PictureInPictureAlt,
                                    contentDescription = null,
                                    tint = PilotCyan,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("PiP", color = PilotInk)
                            }
                        }
                    }
                }
            }
        }

        // ---- Bottom Controls ----
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Bright red, large STOP button always visible while active (NEVER pink!)
            if (isBusy) {
                Button(
                    onClick = {
                        DisplayModeManager.setPaused(false)
                        WebRtcSessionController.stop()
                        actions.onStopAll()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PilotStopRed,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("home_stop_button")
                ) {
                    Icon(
                        Icons.Rounded.Stop,
                        contentDescription = "STOP",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "STOP",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }

            // 3-Mode Segmented Pill (On my screen / PiP / Background)
            Surface(
                color = CockpitSurface,
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, CockpitBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ModeSegment(
                        icon = Icons.Rounded.Visibility,
                        label = "On screen",
                        selected = displaySnap.effectiveMode == WorkDisplayMode.ON_SCREEN,
                        onClick = { DisplayModeManager.selectMode(context, WorkDisplayMode.ON_SCREEN) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("mode_on_screen_btn")
                    )
                    ModeSegment(
                        icon = Icons.Rounded.PictureInPictureAlt,
                        label = "PiP",
                        selected = displaySnap.effectiveMode == WorkDisplayMode.PIP,
                        onClick = {
                            DisplayModeManager.selectMode(context, WorkDisplayMode.PIP)
                            onEnterPip()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("mode_pip_btn")
                    )
                    ModeSegment(
                        icon = Icons.Rounded.Layers,
                        label = "Background",
                        selected = displaySnap.effectiveMode == WorkDisplayMode.BACKGROUND,
                        onClick = onOpenDisplayPicker,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("mode_background_btn")
                    )
                }
            }

            // Bottom Composer Pill (30dp radius — spacious input + voice button)
            Surface(
                color = CockpitSurface,
                shape = RoundedCornerShape(30.dp),
                border = BorderStroke(1.dp, CockpitBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (state.goalText.isEmpty()) {
                            Text(
                                text = "Message DivePilot",
                                style = MaterialTheme.typography.bodyMedium,
                                color = PilotMuted
                            )
                        }
                        BasicTextField(
                            value = state.goalText,
                            onValueChange = actions.onGoalChange,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = PilotInk),
                            cursorBrush = SolidColor(PilotCyan),
                            maxLines = 3,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_composer_input")
                        )
                    }
                    IconButton(
                        onClick = actions.onVoiceTap,
                        modifier = Modifier.testTag("home_mic_btn")
                    ) {
                        Icon(
                            Icons.Rounded.Mic,
                            contentDescription = "Voice",
                            tint = if (state.liveActive) PilotEmerald else PilotInk,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            // Dual Action Row: Run with Own API (left) vs Send to Muse (right)
            val ownApiDesc = stringResource(R.string.home_run_own_api_desc)
            val sendMuseDesc = stringResource(R.string.home_send_to_muse_desc)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        actions.onStartGoalLocal(state.goalText)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PilotCyan,
                        contentColor = PilotOnAccent
                    ),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .semantics { contentDescription = ownApiDesc }
                        .testTag("home_send_api_btn")
                ) {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = null,
                        tint = PilotOnAccent,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.home_run_own_api),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = {
                        if (state.goalText.isNotBlank()) onSendToMuseQuick(state.goalText)
                        else onOpenMuse()
                    },
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = CockpitSurface,
                        contentColor = PilotInk
                    ),
                    border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.55f)),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .semantics { contentDescription = sendMuseDesc }
                        .testTag("home_send_muse_btn")
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        tint = PilotCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.home_send_to_muse),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Minimal caption
            val museFirst by com.farid.divepilot.MuseHandoff.alwaysRouteFlow(context).collectAsState()
            Text(
                text = if (museFirst) {
                    "Mode: ${displaySnap.effectiveMode.label} • Voice: Muse • Buttons: Choose"
                } else {
                    "Mode: ${displaySnap.effectiveMode.label} • Own API or Muse MCP"
                },
                style = MaterialTheme.typography.labelSmall,
                color = PilotMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 2.dp)
            )
        }
    }
}

@Composable
private fun ModeSegment(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        color = if (selected) CockpitSurfaceHigh else Color.Transparent,
        shape = RoundedCornerShape(20.dp),
        border = if (selected) BorderStroke(1.dp, CockpitBorder) else null,
        modifier = modifier.height(48.dp)
    ) {
        Row(
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 6.dp)
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (selected) PilotCyan else PilotMuted,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) PilotInk else PilotMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Freedive-style "Where DivePilot works" mode modal with Galaxy A07 DeX safety notice
 * and direct Developer options launcher.
 */
@Composable
fun WhereDivePilotWorksDialog(
    onDismiss: () -> Unit,
    onChooseOnScreen: () -> Unit,
    onChoosePip: () -> Unit,
    onChooseBackground: () -> Unit,
    onOpenDeveloperOptions: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Where DivePilot works",
                    style = MaterialTheme.typography.headlineSmall,
                    color = PilotInk
                )
                Text(
                    text = "Watch DivePilot work on this screen. Touch the app at any time to take over.",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )

                Button(
                    onClick = onChooseOnScreen,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PilotCyan,
                        contentColor = PilotOnAccent
                    ),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("modal_on_screen_btn")
                ) {
                    Text("On my screen", fontWeight = FontWeight.SemiBold)
                }

                OutlinedButton(
                    onClick = onChoosePip,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, CockpitBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("modal_pip_btn")
                ) {
                    Text("Picture-in-Picture (PiP)", color = PilotInk)
                }

                Text(
                    text = "Separate display",
                    style = MaterialTheme.typography.titleMedium,
                    color = PilotInk
                )
                Text(
                    text = DisplayModePolicy.DEVELOPER_OPTIONS_GUIDE_EN,
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                Text(
                    text = "Galaxy A07 notice: যদি DeX hijack হয়, অ্যাপ নিজে থেকেই PiP mode-এ ফিরে আসবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotCyan
                )

                OutlinedButton(
                    onClick = onChooseBackground,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, CockpitBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("modal_background_btn")
                ) {
                    Text("Try Background mode", color = PilotInk)
                }

                Button(
                    onClick = onOpenDeveloperOptions,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CockpitSurfaceHigh,
                        contentColor = PilotInk
                    ),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("modal_dev_options_btn")
                ) {
                    Text("Open Developer options")
                }

                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("modal_cancel_btn")
                ) {
                    Text("Cancel", color = PilotMuted)
                }
            }
        }
    }
}

/**
 * Compact flat dark plum Picture-in-Picture view: live status, Voice ON/OFF,
 * Quick Chat Command trigger (opens top-docked overlay composer), Pause, and bright red STOP.
 */
@Composable
fun PipCompactScreen(
    state: DivePilotUiState,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onToggleVoice: () -> Unit = {},
    onOpenCommand: () -> Unit = {}
) {
    val displaySnap by DisplayModeManager.state.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CockpitBg)
            .padding(8.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = when {
                displaySnap.paused -> "Paused"
                state.activeStep > 0 -> "Step ${state.activeStep} • ${state.activePhase.ifBlank { "Working" }}"
                state.liveActive -> "Live voice ON"
                state.running -> "Working…"
                else -> "DivePilot Ready"
            },
            style = MaterialTheme.typography.titleSmall,
            color = if (displaySnap.paused) PilotMuted else PilotEmerald,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                onClick = onToggleVoice,
                color = if (state.liveActive) PilotEmerald.copy(alpha = 0.22f) else CockpitSurface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, if (state.liveActive) PilotEmerald else CockpitBorder),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("pip_voice_btn")
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (state.liveActive) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                        contentDescription = if (state.liveActive) "Voice Off" else "Voice On",
                        tint = if (state.liveActive) PilotEmerald else PilotInk,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Surface(
                onClick = onOpenCommand,
                color = CockpitSurface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.65f)),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("pip_command_btn")
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.ChatBubbleOutline,
                        contentDescription = "Quick chat command",
                        tint = PilotCyan,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Surface(
                onClick = onTogglePause,
                color = CockpitSurface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, CockpitBorder),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("pip_pause_btn")
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (displaySnap.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = "Pause or Resume",
                        tint = PilotInk,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Surface(
                onClick = onStop,
                color = PilotStopRed,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1.3f)
                    .height(48.dp)
                    .testTag("pip_stop_btn")
            ) {
                Row(
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "STOP", tint = Color.White, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(2.dp))
                    Text("STOP", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
