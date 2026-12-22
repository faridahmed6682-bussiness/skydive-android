package com.farid.divepilot.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BubbleChart
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SmartDisplay
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.PilotAmber
import com.farid.divepilot.ui.theme.PilotCoral
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotMuted

private data class QuickShortcut(val label: String, val command: String, val icon: ImageVector)

private val quickShortcuts = listOf(
    QuickShortcut("YouTube", "YouTube খুলে cricket search করো", Icons.Rounded.SmartDisplay),
    QuickShortcut("Maps", "Maps এ ঢাকা সার্চ করো", Icons.Rounded.Map),
    QuickShortcut("Wi-Fi", "wifi settings খোলো", Icons.Rounded.Wifi),
    QuickShortcut("টর্চ চালু", "টর্চ চালু করো", Icons.Rounded.FlashlightOn),
    QuickShortcut("মিউট", "সাউন্ড মিউট করো", Icons.Rounded.VolumeOff),
    QuickShortcut("Alarm", "set alarm 7:00 am", Icons.Rounded.Alarm)
)

@Composable
fun HomeTab(
    state: DivePilotUiState,
    actions: DivePilotActions,
    onGoSetup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val scroll = rememberScrollState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "DivePilot",
                    style = MaterialTheme.typography.headlineLarge,
                    color = PilotCyan
                )
                Text(
                    text = if (state.liveActive) "Gemini Live চালু — সরাসরি কথা বলুন"
                    else "ভয়েস ও স্ক্রিন এজেন্ট",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.liveActive) PilotEmerald else PilotMuted
                )
            }
            Surface(
                onClick = onGoSetup,
                shape = RoundedCornerShape(20.dp),
                color = if (state.readinessCount == state.totalChecks)
                    PilotEmerald.copy(alpha = 0.14f) else PilotAmber.copy(alpha = 0.14f),
                border = BorderStroke(
                    1.dp,
                    if (state.readinessCount == state.totalChecks)
                        PilotEmerald.copy(alpha = 0.5f) else PilotAmber.copy(alpha = 0.5f)
                ),
                modifier = Modifier.testTag("readiness_badge")
            ) {
                Text(
                    text = "${state.readinessCount}/${state.totalChecks} প্রস্তুত",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (state.readinessCount == state.totalChecks) PilotEmerald else PilotAmber,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }

        // Hero Voice Orb Card
        VoiceOrbHero(
            liveActive = state.liveActive,
            running = state.running,
            statusLabel = state.liveStatusLabel,
            onPrimaryTap = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                if (state.running) actions.onStopAll() else actions.onVoiceTap()
            },
            onToggleLive = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                actions.onToggleLive()
            }
        )

        // Active Task Progress Card
        AnimatedVisibility(visible = state.running) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurfaceHigh),
                border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.45f)),
                shape = MaterialTheme.shapes.large
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.activePhase.ifBlank { "কাজ চলছে…" },
                            style = MaterialTheme.typography.titleSmall,
                            color = PilotCyan
                        )
                        Text(
                            text = if (state.activeMaxSteps > 0) {
                                "ধাপ ${state.activeStep}/${state.activeMaxSteps}"
                            } else {
                                "ধাপ ${state.activeStep} • চলমান"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = PilotMuted
                        )
                    }
                    if (state.activeGoal.isNotBlank()) {
                        Text(
                            text = state.activeGoal,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (state.activeMaxSteps > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (state.activeStep.toFloat() / state.activeMaxSteps).coerceIn(0f, 1f)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = PilotCyan,
                            trackColor = CockpitBorder
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = PilotCyan,
                            trackColor = CockpitBorder
                        )
                    }
                    Button(
                        onClick = actions.onStopAll,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PilotCoral.copy(alpha = 0.2f),
                            contentColor = PilotCoral
                        ),
                        border = BorderStroke(1.dp, PilotCoral.copy(alpha = 0.6f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("active_stop_button")
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("STOP — এখনই থামাও")
                    }
                }
            }
        }

        // Resumable Checkpoint Card
        AnimatedVisibility(visible = state.checkpoint != null && !state.running) {
            state.checkpoint?.let { cp ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = CockpitSurfaceHigh),
                    border = BorderStroke(1.dp, PilotAmber.copy(alpha = 0.5f)),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Restore, contentDescription = null, tint = PilotAmber, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "অসম্পূর্ণ কাজ (ধাপ ${cp.nextStep})",
                                style = MaterialTheme.typography.titleSmall,
                                color = PilotAmber
                            )
                        }
                        Text(
                            text = cp.goal,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = actions.onResumeCheckpoint,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("resume_checkpoint_button")
                            ) {
                                Text("Resume করুন")
                            }
                            OutlinedButton(
                                onClick = actions.onClearCheckpoint,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("clear_checkpoint_button")
                            ) {
                                Text("মুছুন")
                            }
                        }
                    }
                }
            }
        }

        // Quick Shortcut Chips
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "দ্রুত কমান্ড (Direct Intent)",
                style = MaterialTheme.typography.titleSmall,
                color = PilotMuted
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                quickShortcuts.forEach { sc ->
                    FilterChip(
                        selected = false,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            actions.onGoalChange(sc.command)
                            actions.onStartGoal(sc.command)
                        },
                        label = { Text(sc.label) },
                        leadingIcon = {
                            Icon(sc.icon, contentDescription = sc.label, modifier = Modifier.size(18.dp))
                        },
                        modifier = Modifier.testTag("quick_chip_${sc.label}")
                    )
                }
            }
        }

        // Goal Input Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "লিখে কাজ দিন",
                    style = MaterialTheme.typography.titleMedium
                )
                OutlinedTextField(
                    value = state.goalText,
                    onValueChange = actions.onGoalChange,
                    placeholder = { Text("যেমন: YouTube খুলে cricket search করো") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("goal_input"),
                    maxLines = 3,
                    shape = MaterialTheme.shapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PilotCyan,
                        unfocusedBorderColor = CockpitBorder,
                        focusedContainerColor = CockpitSurfaceHigh,
                        unfocusedContainerColor = CockpitSurfaceHigh
                    )
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            actions.onStartGoal(state.goalText)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("start_goal_button")
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("শুরু করুন")
                    }
                    OutlinedButton(
                        onClick = actions.onStopAll,
                        border = BorderStroke(1.dp, PilotCoral.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = PilotCoral),
                        modifier = Modifier
                            .height(50.dp)
                            .testTag("stop_all_button")
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "STOP", modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("STOP")
                    }
                }
            }
        }

        // Safety & Overlay Preferences Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ToggleRow(
                    icon = Icons.Rounded.Shield,
                    title = "প্রতিটা tap-এ অনুমতি চাও",
                    subtitle = "সবচেয়ে নিরাপদ — প্রতিটি অ্যাকশনের আগে card দেখাবে",
                    checked = state.approveEveryTap,
                    onCheckedChange = actions.onApproveEveryTapChange,
                    testTag = "approve_every_tap_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.BubbleChart,
                    title = "Floating bubble দেখাও",
                    subtitle = "Tap করলে কথা শুনবে, long-press করলে STOP",
                    checked = state.showBubble,
                    onCheckedChange = actions.onShowBubbleChange,
                    testTag = "show_bubble_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.Keyboard,
                    title = "Floating Cursor + AI চ্যাট Bar",
                    subtitle = "IME না বদলেও অন্য অ্যাপে ✨ AI রিপ্লাই ও ← → ⌫ ⏎ ভাসমান বার দেখাবে",
                    checked = state.showCursorBar,
                    onCheckedChange = actions.onShowCursorBarChange,
                    testTag = "show_cursor_bar_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.VisibilityOff,
                    title = "অদৃশ্য ব্যাকগ্রাউন্ড মোড (Stealth)",
                    subtitle = "চালু থাকলে স্ক্রিনে কার্সর, পিল বা মার্কার দেখাবে না — নোটিফিকেশনে ধাপ ও STOP থাকবে",
                    checked = state.stealthExecution,
                    onCheckedChange = actions.onStealthExecutionChange,
                    testTag = "stealth_execution_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.GridView,
                    title = "Portal UI Overlay (Debug)",
                    subtitle = if (state.stealthExecution) "Stealth চালু থাকায় স্ক্রিন ওভারলে লুকানো আছে"
                    else "বন্ধ রাখলে e# বক্স ও হলুদ লেখা দেখাবে না",
                    checked = state.debugOverlay,
                    onCheckedChange = actions.onDebugOverlayChange,
                    testTag = "debug_overlay_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.Bolt,
                    title = "ব্যাচ এক্সিকিউশন (Action Chunking)",
                    subtitle = "এক কলে ২–৩টি নিশ্চিত ধাপ চালাবে; স্ক্রিন বদলালে বা সংবেদনশীল হলে সাথে সাথে থামবে",
                    checked = state.actionChunkingEnabled,
                    onCheckedChange = actions.onActionChunkingChange,
                    testTag = "action_chunking_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.Visibility,
                    title = "প্রয়োজনমতো Live Vision ও Steering",
                    subtitle = "চাইলে বা গুরুত্বপূর্ণ ধাপে স্ক্রিন পাঠাবে ও কাজ চলাকালে ভয়েস নির্দেশ নেবে (কোটা সাশ্রয়ী)",
                    checked = state.liveVisionEnabled,
                    onCheckedChange = actions.onLiveVisionChange,
                    testTag = "live_vision_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.Savings,
                    title = "Token Saver মোড",
                    subtitle = "কমপ্যাক্ট UI ও সংক্ষিপ্ত prompt দিয়ে ~৫০–৭৫% টোকেন বাঁচায়",
                    checked = state.tokenSaverEnabled,
                    onCheckedChange = actions.onTokenSaverChange,
                    testTag = "token_saver_switch"
                )
                ToggleRow(
                    icon = Icons.Rounded.Map,
                    title = "অফলাইন অ্যাপ-ম্যাপ (মাউসে খোলা)",
                    subtitle = "চালু থাকলে আগে স্ক্যান করা হোম/ড্রয়ার থেকে API ছাড়াই স্ক্রল ও ক্লিক করে অ্যাপ খুলবে",
                    checked = state.visualLauncherMode,
                    onCheckedChange = actions.onVisualLauncherModeChange,
                    testTag = "visual_launcher_switch"
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 34.dp, top = 2.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = state.launcherIndexSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.launcherIndexCount > 0) PilotEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = actions.onScanLauncherIndex,
                            enabled = !state.scanningLauncher && !state.running,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("scan_launcher_button"),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Icon(
                                if (state.scanningLauncher) Icons.Rounded.Restore else Icons.Rounded.GridView,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (state.scanningLauncher) "স্ক্যান হচ্ছে…" else "হোম/ড্রয়ার স্ক্যান",
                                maxLines = 1
                            )
                        }
                        if (state.launcherIndexCount > 0) {
                            OutlinedButton(
                                onClick = actions.onClearLauncherIndex,
                                enabled = !state.scanningLauncher,
                                modifier = Modifier.testTag("clear_launcher_button"),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Text("মুছুন", maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        // Live Token Telemetry Card
        val tok = state.tokenStats
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(
                1.dp,
                if (tok.savedPercent > 0) PilotEmerald.copy(alpha = 0.35f) else CockpitBorder
            ),
            shape = MaterialTheme.shapes.large
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.Savings,
                    contentDescription = null,
                    tint = if (tok.savedPercent > 0) PilotEmerald else PilotCyan,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Token ব্যবহার ও সাশ্রয়", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = if (tok.sessionCalls == 0 && tok.zeroLlmHits == 0)
                            "কাজ চালালে এখানে আসল token ব্যবহার ও সাশ্রয় দেখাবে"
                        else "${tok.sessionTotalTokens} used • ~${tok.sessionSavedTokens} saved (${tok.savedPercent}%) • ${tok.zeroLlmHits}× 0-LLM",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (tok.savedPercent > 0) PilotEmerald else PilotMuted
                    )
                }
                if (tok.sessionCalls > 0 || tok.zeroLlmHits > 0) {
                    OutlinedButton(
                        onClick = actions.onResetTokenStats,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("reset_token_stats_button")
                    ) { Text("রিসেট") }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun VoiceOrbHero(
    liveActive: Boolean,
    running: Boolean,
    statusLabel: String,
    onPrimaryTap: () -> Unit,
    onToggleLive: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "orb")
    val pulse by transition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )
    val ringColor = when {
        running -> PilotAmber
        liveActive -> PilotEmerald
        else -> PilotCyan
    }

    Card(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = CockpitSurface),
        border = BorderStroke(1.dp, ringColor.copy(alpha = 0.35f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.radialGradient(
                        colors = listOf(ringColor.copy(alpha = 0.16f), Color.Transparent),
                        radius = 460f
                    )
                )
                .padding(vertical = 22.dp, horizontal = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(132.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onPrimaryTap)
                        .testTag("voice_orb_button")
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val base = size.minDimension / 2f
                        drawCircle(
                            color = ringColor.copy(alpha = if (liveActive || running) 0.22f else 0.12f),
                            radius = base * (if (liveActive || running) pulse else 0.95f)
                        )
                        drawCircle(
                            color = ringColor.copy(alpha = 0.65f),
                            radius = base * 0.76f,
                            style = Stroke(width = 3.dp.toPx())
                        )
                        drawCircle(
                            brush = Brush.linearGradient(
                                listOf(
                                    if (running) Color(0xFFB45309) else if (liveActive) Color(0xFF047857) else Color(0xFF0E7490),
                                    ringColor
                                )
                            ),
                            radius = base * 0.68f
                        )
                    }
                    Icon(
                        imageVector = if (running) Icons.Rounded.Stop else Icons.Rounded.Mic,
                        contentDescription = if (running) "STOP" else "কথা বলুন",
                        tint = Color(0xFF04131D),
                        modifier = Modifier.size(38.dp)
                    )
                }
                Text(
                    text = when {
                        running -> "চলছে — থামাতে tap করুন"
                        liveActive -> "শুনছি — সরাসরি কথা বলুন"
                        else -> "কথা বলতে tap করুন"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = when {
                        liveActive -> "Voice: $statusLabel"
                        statusLabel.isNotBlank() && statusLabel != "fallback recognizer/TTS" -> statusLabel
                        else -> "Default: Gemini Live • fallback প্রস্তুত"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (!liveActive && statusLabel.contains("ব্যর্থ")) PilotCoral else PilotMuted
                )
                OutlinedButton(
                    onClick = onToggleLive,
                    border = BorderStroke(1.dp, ringColor.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("toggle_live_button")
                ) {
                    Text(
                        text = if (liveActive) "Gemini Live বন্ধ করুন" else "Gemini Live চালু করুন",
                        color = ringColor
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
