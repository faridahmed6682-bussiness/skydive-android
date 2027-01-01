package com.farid.divepilot.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.farid.divepilot.McpApprovalRequest
import com.farid.divepilot.Settings
import com.farid.divepilot.WebRtcPhase
import com.farid.divepilot.WebRtcPolicy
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
 * Real WebRTC Live Voice & Screen streaming control screen backed by
 * io.getstream:stream-webrtc-android (PeerConnection + JavaAudioDeviceModule + VideoTrack).
 *
 * Uses free public STUN servers only and connects strictly to a user-provided
 * HTTPS/WSS (or localhost/LAN) signaling endpoint. No hardcoded keys or Render MCP bridge.
 */
@Composable
fun WebRtcLiveScreen(
    state: DivePilotUiState,
    actions: DivePilotActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val rtcSnap by WebRtcSessionController.state.collectAsState()

    var signalingUrl by remember { mutableStateOf(settings.webrtcSignalingUrl) }
    var voiceEnabled by remember { mutableStateOf(settings.webrtcVoiceEnabled) }
    var screenEnabled by remember { mutableStateOf(settings.webrtcScreenEnabled) }

    val statusColor = when (rtcSnap.phase) {
        WebRtcPhase.CONNECTED -> PilotEmerald
        WebRtcPhase.CONNECTING -> PilotCyan
        WebRtcPhase.BLOCKED, WebRtcPhase.ERROR -> PilotStopRed
        WebRtcPhase.IDLE, WebRtcPhase.PAUSED -> PilotMuted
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

        // Status Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, if (rtcSnap.connected) PilotEmerald else CockpitBorder),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Text(
                        text = rtcSnap.phase.label,
                        style = MaterialTheme.typography.titleMedium,
                        color = PilotInk,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("webrtc_status_label")
                    )
                }
                Text(
                    text = rtcSnap.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Frames sent: ${rtcSnap.framesSent}",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (rtcSnap.framesSent > 0) PilotEmerald else PilotInk,
                        modifier = Modifier.testTag("webrtc_frames_sent")
                    )
                    Text(
                        text = "Blocked: ${rtcSnap.framesBlocked}",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (rtcSnap.framesBlocked > 0) PilotStopRed else PilotMuted
                    )
                }
                Text(
                    text = "Mic track: ${if (rtcSnap.micActive) "Active (real AudioTrack)" else "Off"} • STUN: Public free only",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        }

        // Controls Card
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
                OutlinedTextField(
                    value = signalingUrl,
                    onValueChange = {
                        signalingUrl = it
                        settings.webrtcSignalingUrl = it
                    },
                    label = { Text("Signaling URL (WSS / HTTPS / LAN)") },
                    placeholder = { Text("wss://your-signaling-host/ws") },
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
                        .testTag("webrtc_signaling_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Mic Audio Track", style = MaterialTheme.typography.titleSmall, color = PilotInk)
                        Text(
                            text = if (state.micReady) "Real PeerConnection AudioTrack" else "Allow Microphone first",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    Switch(
                        checked = voiceEnabled,
                        onCheckedChange = {
                            voiceEnabled = it
                            settings.webrtcVoiceEnabled = it
                            if (it && !state.micReady) actions.onRequestMic()
                        },
                        modifier = Modifier.testTag("webrtc_voice_toggle")
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Screen Video Track", style = MaterialTheme.typography.titleSmall, color = PilotInk)
                        Text(
                            text = if (state.captureReady) "MediaProjection active • sensitive screens blocked" else "Start Screen capture first",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    Switch(
                        checked = screenEnabled,
                        onCheckedChange = {
                            screenEnabled = it
                            settings.webrtcScreenEnabled = it
                            if (it && !state.captureReady) actions.onStartCapture()
                        },
                        modifier = Modifier.testTag("webrtc_screen_toggle")
                    )
                }

                if (!WebRtcSessionController.isActive()) {
                    Button(
                        onClick = {
                            settings.webrtcSignalingUrl = signalingUrl.trim()
                            val ok = WebRtcSessionController.start(
                                context = context,
                                rawSignalingUrl = signalingUrl,
                                enableVoice = voiceEnabled,
                                enableScreenStream = screenEnabled
                            )
                            if (!ok) {
                                Toast.makeText(
                                    context,
                                    WebRtcSessionController.state.value.statusMessage,
                                    Toast.LENGTH_LONG
                                ).show()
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
                        Text("Connect WebRTC", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (rtcSnap.paused) WebRtcSessionController.resume()
                                else WebRtcSessionController.pause()
                            },
                            shape = RoundedCornerShape(22.dp),
                            border = BorderStroke(1.dp, CockpitBorder),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("webrtc_pause_btn")
                        ) {
                            Icon(
                                if (rtcSnap.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = null,
                                tint = PilotInk,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (rtcSnap.paused) "Resume" else "Pause", color = PilotInk)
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
                                .height(48.dp)
                                .testTag("webrtc_stop_btn")
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("STOP", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Text(
                    text = "Privacy: Password, OTP, bKash, Nagad, Rocket, Upay, bank & PIN screens are never sent. Frames sent counts only frames delivered while CONNECTED. Free STUN: ${WebRtcPolicy.PUBLIC_STUN_SERVERS.joinToString()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        }
    }
}

/**
 * Local in-app approval dialog for sensitive banking/payment actions (zero MCP networking).
 */
@Composable
fun McpApprovalDialog(
    request: McpApprovalRequest,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onAllowSession: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDeny,
        containerColor = CockpitSurfaceHigh,
        title = {
            Text(
                text = request.title,
                style = MaterialTheme.typography.titleMedium,
                color = PilotInk
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.detail, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
                Text(
                    text = "App: ${request.pkg.ifBlank { "unknown" }} • জবাব না দিলে বাতিল হবে",
                    style = MaterialTheme.typography.labelSmall,
                    color = PilotCyan
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onAllowSession,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("10m Allow", color = PilotInk)
                }
                Button(
                    onClick = onApprove,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PilotCyan,
                        contentColor = PilotOnAccent
                    ),
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Allow Once")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDeny,
                modifier = Modifier.height(48.dp)
            ) {
                Text("Deny", color = PilotStopRed)
            }
        }
    )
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
