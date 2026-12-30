package com.farid.divepilot.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.farid.divepilot.McpApprovalRequest
import com.farid.divepilot.McpBridgeClient
import com.farid.divepilot.McpBridgePolicy
import com.farid.divepilot.McpBridgeService
import com.farid.divepilot.McpBridgeSettingsStore
import com.farid.divepilot.McpBridgeStatus
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.PilotAmber
import com.farid.divepilot.ui.theme.PilotCoral
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotInk
import com.farid.divepilot.ui.theme.PilotMuted

/**
 * Dedicated MCP Bridge settings screen for connecting DivePilot to a Render-hosted
 * FastMCP bridge server so Muse can control the phone over Streamable HTTP -> WebSocket.
 */
@Composable
fun McpBridgeScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler { onBack() }

    val context = LocalContext.current
    val store = remember { McpBridgeSettingsStore(context) }
    val snap by McpBridgeClient.state.collectAsState()

    var endpoint by remember { mutableStateOf(store.endpoint) }
    var tokenInput by remember { mutableStateOf(store.getToken()) }
    var revealToken by remember { mutableStateOf(false) }
    var allowBackground by remember { mutableStateOf(store.allowBackgroundBridge) }
    var autoWake by remember { mutableStateOf(store.autoWakeServer) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val statusColor = when (snap.status) {
        McpBridgeStatus.ONLINE -> PilotEmerald
        McpBridgeStatus.CONNECTING -> PilotAmber
        McpBridgeStatus.ERROR -> PilotCoral
        McpBridgeStatus.OFFLINE -> PilotMuted
    }

    val isConnectedOrConnecting =
        snap.status == McpBridgeStatus.ONLINE || snap.status == McpBridgeStatus.CONNECTING

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("mcp_back_btn")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "ফিরে যান",
                    tint = PilotInk
                )
            }
            Spacer(Modifier.width(4.dp))
            Column {
                Text("MCP Bridge (Muse)", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Render FastMCP bridge দিয়ে দূরবর্তী কন্ট্রোল",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        }

        // Status Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurfaceHigh),
            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.55f)),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "অবস্থা: ${snap.status.labelBn}",
                        style = MaterialTheme.typography.titleMedium,
                        color = statusColor
                    )
                    if (snap.lastPongAtMs > 0L) {
                        val ageSec = ((System.currentTimeMillis() - snap.lastPongAtMs) / 1000L).coerceAtLeast(0L)
                        Text(
                            text = "pong ${ageSec}s আগে",
                            style = MaterialTheme.typography.labelSmall,
                            color = PilotMuted
                        )
                    }
                }
                Text(
                    text = snap.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotInk
                )
            }
        }

        // Connection Config Card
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
                Text("সার্ভার ও Token", style = MaterialTheme.typography.titleSmall)

                OutlinedTextField(
                    value = endpoint,
                    onValueChange = {
                        endpoint = it
                        validationError = null
                    },
                    label = { Text("Remote endpoint (wss://…/ws)") },
                    placeholder = { Text("wss://your-bridge.onrender.com/ws") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PilotCyan,
                        unfocusedBorderColor = CockpitBorder,
                        focusedContainerColor = CockpitSurfaceHigh,
                        unfocusedContainerColor = CockpitSurfaceHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_endpoint_input")
                )

                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = {
                        tokenInput = it
                        validationError = null
                    },
                    label = { Text("Bridge Token (AES-GCM encrypted)") },
                    placeholder = { Text("DIVEPILOT_BRIDGE_TOKEN বসান") },
                    singleLine = true,
                    visualTransformation = if (revealToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { revealToken = !revealToken },
                                modifier = Modifier.testTag("mcp_token_visibility_btn")
                            ) {
                                Icon(
                                    imageVector = if (revealToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (revealToken) "Token লুকান" else "Token দেখুন"
                                )
                            }
                            IconButton(
                                onClick = {
                                    copyTokenToClipboard(context, tokenInput.trim())
                                },
                                modifier = Modifier.testTag("mcp_token_copy_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Token কপি করুন"
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = PilotCyan,
                        unfocusedBorderColor = CockpitBorder,
                        focusedContainerColor = CockpitSurfaceHigh,
                        unfocusedContainerColor = CockpitSurfaceHigh
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_token_input")
                )

                if (tokenInput.isNotBlank() && !revealToken) {
                    Text(
                        text = "সংরক্ষিত: ${McpBridgePolicy.maskTokenForDisplay(tokenInput)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = PilotMuted
                    )
                }

                // Token rotation warning (explicit requirement)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = PilotAmber,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "সতর্কতা: Token বদলালে বা rotate করলে পুরনো Token সাথে সাথে অকেজো হবে। Render dashboard-এ DIVEPILOT_BRIDGE_TOKEN আপডেট করে এখানে নতুন Token সেভ করুন।",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotAmber
                    )
                }

                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotCoral
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val check = McpBridgePolicy.validateEndpoint(endpoint)
                            if (!check.allowed) {
                                validationError = "Public endpoint-এ অবশ্যই wss:// ব্যবহার করুন (ws:// শুধু localhost/LAN)।"
                                return@Button
                            }
                            val cleanToken = tokenInput.trim()
                            if (cleanToken.isEmpty()) {
                                validationError = "আগে DIVEPILOT_BRIDGE_TOKEN বসান।"
                                return@Button
                            }
                            val previousToken = store.getToken()
                            store.endpoint = check.normalizedWsUrl
                            endpoint = check.normalizedWsUrl
                            val saved = store.saveToken(cleanToken)
                            if (!saved) {
                                validationError = "Keystore-এ Token encrypted করে সেভ করা যায়নি।"
                                return@Button
                            }
                            if (previousToken.isNotBlank() && previousToken != cleanToken) {
                                McpBridgeClient.onTokenRotatedOrCleared()
                            }
                            McpBridgeClient.connect(context)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("mcp_connect_btn")
                    ) {
                        Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isConnectedOrConnecting) "Reconnect" else "Connect")
                    }

                    OutlinedButton(
                        onClick = {
                            McpBridgeClient.disconnect("ব্যবহারকারী Disconnect চেপেছেন")
                            McpBridgeService.stop(context)
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = PilotCoral),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("mcp_disconnect_btn")
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Disconnect")
                    }
                }
            }
        }

        // Toggles Card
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
                ToggleRow(
                    title = "Allow Background Bridge",
                    subtitle = "চালু করলে dataSync foreground service চলবে (নোটিফিকেশনে Pause/Disconnect বাটনসহ)। Default: OFF।",
                    checked = allowBackground,
                    onCheckedChange = { enabled ->
                        allowBackground = enabled
                        store.allowBackgroundBridge = enabled
                        if (enabled && isConnectedOrConnecting) {
                            McpBridgeService.start(context)
                        } else if (!enabled) {
                            McpBridgeService.stop(context)
                        }
                    },
                    testTag = "mcp_bg_toggle"
                )
                ToggleRow(
                    title = "Auto-wake Server",
                    subtitle = "App খুললে বা ফিরলে আগে GET /health পাঠিয়ে Render সার্ভার জাগাবে, তারপর WebSocket connect করবে।",
                    checked = autoWake,
                    onCheckedChange = { enabled ->
                        autoWake = enabled
                        store.autoWakeServer = enabled
                    },
                    testTag = "mcp_autowake_toggle"
                )
            }
        }

        // Privacy & Security Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, PilotEmerald.copy(alpha = 0.35f)),
            shape = MaterialTheme.shapes.large
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = PilotEmerald,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("নিরাপত্তা নিয়ম (সর্বদা চালু)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "• Password, OTP, bKash ও Nagad screen/app-এ screenshot কখনো পাঠানো হবে না।\n" +
                            "• ui_tree-তে password/OTP-র আসল লেখা যাবে না (শুধু label যাবে)।\n" +
                            "• ব্যাংক/পেমেন্ট অ্যাপে tap বা type করার আগে ফোনে approval dialog আসবে (৯০ সেকেন্ডে জবাব না দিলে বাতিল)।\n" +
                            "• Screenshot সর্বোচ্চ ~720px JPEG করে পাঠানো হয়।",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
            }
        }

        // Recent Logs Card
        if (snap.logs.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(1.dp, CockpitBorder),
                shape = MaterialTheme.shapes.large
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("সাম্প্রতিক Bridge লগ", style = MaterialTheme.typography.titleSmall)
                    snap.logs.take(10).forEach { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.labelSmall,
                            color = PilotMuted
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
fun McpApprovalDialog(
    request: McpApprovalRequest,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDeny,
        containerColor = CockpitSurfaceHigh,
        title = {
            Text(
                text = request.title,
                style = MaterialTheme.typography.titleMedium,
                color = PilotAmber
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.detail, style = MaterialTheme.typography.bodyMedium, color = PilotInk)
                Text(
                    "৯০ সেকেন্ডের মধ্যে জবাব না দিলে এটি স্বয়ংক্রিয়ভাবে বাতিল (deny) হবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onApprove,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("mcp_approval_allow_btn")
            ) {
                Text("অনুমতি দিন")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDeny,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("mcp_approval_deny_btn")
            ) {
                Text("বাতিল", color = PilotCoral)
            }
        }
    )
}

private fun copyTokenToClipboard(context: Context, token: String) {
    if (token.isEmpty()) {
        Toast.makeText(context, "কপি করার মতো কোনো Token নেই", Toast.LENGTH_SHORT).show()
        return
    }
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("DivePilot MCP Bridge Token", token))
    Toast.makeText(context, "Token ক্লিপবোর্ডে কপি হয়েছে", Toast.LENGTH_SHORT).show()
}
