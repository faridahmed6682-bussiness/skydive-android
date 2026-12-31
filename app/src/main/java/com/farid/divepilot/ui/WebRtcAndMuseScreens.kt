package com.farid.divepilot.ui

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.farid.divepilot.McpActionCache
import com.farid.divepilot.MuseHandoff
import com.farid.divepilot.WebRtcPhase
import com.farid.divepilot.WebRtcSessionController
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

/**
 * WebRTC Live Voice & Screen Streaming panel.
 * Requests RECORD_AUDIO only when starting Live Voice; releases immediately on pause/stop.
 */
@Composable
fun WebRtcLiveScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val snap by WebRtcSessionController.state.collectAsState()
    var enableVoice by remember { mutableStateOf(true) }
    var enableScreen by remember { mutableStateOf(true) }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            WebRtcSessionController.start(context, enableVoice = true, enableScreenStream = enableScreen)
        } else {
            Toast.makeText(context, "Microphone permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    val isLive = snap.phase == WebRtcPhase.ACTIVE || snap.phase == WebRtcPhase.BLOCKED || snap.phase == WebRtcPhase.PAUSED
    val statusColor = when (snap.phase) {
        WebRtcPhase.ACTIVE -> PilotEmerald
        WebRtcPhase.PAUSED -> PilotCyan
        WebRtcPhase.BLOCKED, WebRtcPhase.ERROR -> PilotStopRed
        WebRtcPhase.IDLE -> PilotMuted
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CockpitBg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SubScreenHeader("WebRTC Live", onBack)

        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.65f)),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(snap.phase.label, style = MaterialTheme.typography.titleMedium, color = statusColor)
                Text(snap.lastStatus, style = MaterialTheme.typography.bodySmall, color = PilotInk)
                Text(
                    "Frames sent: ${snap.framesSent} • Blocked: ${snap.framesBlocked} • Mic open: ${snap.micOpen} • Latency: ${snap.latencyMs}ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = PilotMuted
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Live Bengali voice", style = MaterialTheme.typography.titleSmall, color = PilotInk)
                        Text("Mic opens only while Live is active", style = MaterialTheme.typography.bodySmall, color = PilotMuted)
                    }
                    Switch(
                        checked = enableVoice,
                        onCheckedChange = { enableVoice = it },
                        modifier = Modifier.testTag("webrtc_voice_toggle")
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Screen stream (max 720px)", style = MaterialTheme.typography.titleSmall, color = PilotInk)
                        Text("DivePilot server/free models only", style = MaterialTheme.typography.bodySmall, color = PilotMuted)
                    }
                    Switch(
                        checked = enableScreen,
                        onCheckedChange = { enableScreen = it },
                        modifier = Modifier.testTag("webrtc_stream_toggle")
                    )
                }

                if (!isLive) {
                    Button(
                        onClick = {
                            if (enableVoice && !WebRtcSessionController.hasMicPermission(context)) {
                                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                WebRtcSessionController.start(context, enableVoice, enableScreen)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PilotCyan,
                            contentColor = PilotOnAccent
                        ),
                        shape = RoundedCornerShape(22.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("webrtc_start_btn")
                    ) {
                        Icon(Icons.Rounded.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Start Live", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { WebRtcSessionController.setPaused(snap.phase != WebRtcPhase.PAUSED) },
                            shape = RoundedCornerShape(22.dp),
                            border = BorderStroke(1.dp, CockpitBorder),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("webrtc_pause_btn")
                        ) {
                            Icon(
                                if (snap.phase == WebRtcPhase.PAUSED) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = null,
                                tint = PilotInk,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (snap.phase == WebRtcPhase.PAUSED) "Resume" else "Pause", color = PilotInk)
                        }
                        Button(
                            onClick = { WebRtcSessionController.stop() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PilotStopRed,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(22.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("webrtc_stop_btn")
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("STOP", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, PilotEmerald.copy(alpha = 0.4f)),
            shape = RoundedCornerShape(22.dp)
        ) {
            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Rounded.Security, contentDescription = null, tint = PilotEmerald, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    "Password, OTP, bKash, and Nagad screens are never streamed or read aloud. Camera stays off unless explicitly needed, and mic releases immediately on Pause/Stop.",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        }
    }
}

/**
 * Muse Prompt Handoff screen: opens the real Muse app or HTTPS page, copies prompt,
 * wakes MCP Bridge, and pastes/sends via Accessibility when enabled.
 */
@Composable
fun MuseHandoffScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialPrompt: String = ""
) {
    BackHandler { onBack() }
    val context = LocalContext.current
    var targetPkg by remember { mutableStateOf(MuseHandoff.getTargetPackage(context)) }
    var targetUrl by remember { mutableStateOf(MuseHandoff.getTargetUrl(context)) }
    var prompt by remember { mutableStateOf(initialPrompt) }
    var statusMsg by remember { mutableStateOf("") }
    var alwaysRouteMuse by remember { mutableStateOf(MuseHandoff.isAlwaysRouteThroughMuse(context)) }
    var cacheCount by remember { mutableIntStateOf(McpActionCache.count(context)) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CockpitBg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SubScreenHeader("Send to Muse", onBack)

        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Always run tasks via Muse", style = MaterialTheme.typography.titleSmall, color = PilotInk)
                        Text("Applies to voice & shortcuts. Home buttons always let you pick Own API or Muse.", style = MaterialTheme.typography.bodySmall, color = PilotMuted)
                    }
                    Switch(
                        checked = alwaysRouteMuse,
                        onCheckedChange = { enabled ->
                            alwaysRouteMuse = enabled
                            MuseHandoff.setAlwaysRouteThroughMuse(context, enabled)
                        },
                        modifier = Modifier.testTag("muse_always_route_toggle")
                    )
                }
                Text(
                    "Uses your real Muse account (no API keys or cookie scraping). DivePilot checks Action Cache for safe repeat tasks, otherwise opens Muse, pastes your prompt, and wakes MCP Bridge.",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Prompt for Muse") },
                    placeholder = { Text("Open YouTube and search highlights") },
                    minLines = 3,
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PilotCyan,
                        unfocusedBorderColor = CockpitBorder,
                        focusedContainerColor = CockpitSurfaceHigh,
                        unfocusedContainerColor = CockpitSurfaceHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("muse_prompt_input")
                )
                OutlinedTextField(
                    value = targetPkg,
                    onValueChange = { targetPkg = it },
                    label = { Text("Muse app package (optional)") },
                    placeholder = { Text("com.example.muse") },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PilotCyan,
                        unfocusedBorderColor = CockpitBorder,
                        focusedContainerColor = CockpitSurfaceHigh,
                        unfocusedContainerColor = CockpitSurfaceHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("muse_package_input")
                )
                OutlinedTextField(
                    value = targetUrl,
                    onValueChange = { targetUrl = it },
                    label = { Text("Muse HTTPS URL fallback") },
                    placeholder = { Text("https://muse.ai") },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PilotCyan,
                        unfocusedBorderColor = CockpitBorder,
                        focusedContainerColor = CockpitSurfaceHigh,
                        unfocusedContainerColor = CockpitSurfaceHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("muse_url_input")
                )

                Button(
                    onClick = {
                        MuseHandoff.saveTarget(context, targetPkg, targetUrl)
                        MuseHandoff.sendPromptToMuse(context, prompt) { res ->
                            statusMsg = res.message
                            Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PilotCyan,
                        contentColor = PilotOnAccent
                    ),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("muse_send_btn")
                ) {
                    Icon(Icons.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open Muse & Send", fontWeight = FontWeight.SemiBold)
                }

                if (statusMsg.isNotBlank()) {
                    Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = PilotEmerald)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Action Cache: $cacheCount plan(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                    OutlinedButton(
                        onClick = {
                            McpActionCache.clear(context)
                            cacheCount = 0
                            Toast.makeText(context, "Action Cache cleared", Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, CockpitBorder),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("muse_clear_cache_btn")
                    ) {
                        Text("Clear cache", color = PilotInk)
                    }
                }
            }
        }
    }
}

@Composable
fun SubScreenHeader(title: String, onBack: () -> Unit) {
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
                .testTag("subscreen_back_btn")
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
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = PilotInk
        )
    }
}
