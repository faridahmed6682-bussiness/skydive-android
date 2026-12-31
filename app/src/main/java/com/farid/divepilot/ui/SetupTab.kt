package com.farid.divepilot.ui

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
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.PilotAmber
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotMuted

import androidx.compose.material.icons.rounded.Link
import androidx.compose.runtime.collectAsState
import com.farid.divepilot.McpBridgeClient
import com.farid.divepilot.McpBridgeStatus

@Composable
fun SetupTab(
    state: DivePilotUiState,
    actions: DivePilotActions,
    modifier: Modifier = Modifier,
    onOpenMcpBridge: () -> Unit = {}
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("সেটআপ চেকলিস্ট", style = MaterialTheme.typography.headlineSmall)

        // Overall readiness card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurfaceHigh),
            border = BorderStroke(
                1.dp,
                if (state.readinessCount == state.totalChecks) PilotEmerald.copy(alpha = 0.5f)
                else PilotCyan.copy(alpha = 0.4f)
            ),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (state.readinessCount == state.totalChecks) "সব অনুমতি প্রস্তুত!"
                        else "আরও ${state.totalChecks - state.readinessCount}টি ধাপ বাকি",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (state.readinessCount == state.totalChecks) PilotEmerald else PilotCyan
                    )
                    Text(
                        text = "${state.readinessCount}/${state.totalChecks}",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                LinearProgressIndicator(
                    progress = { state.readinessCount.toFloat() / state.totalChecks.coerceAtLeast(1) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = if (state.readinessCount == state.totalChecks) PilotEmerald else PilotCyan,
                    trackColor = CockpitBorder
                )
            }
        }

        SetupItemCard(
            icon = Icons.Rounded.AccessibilityNew,
            title = "Accessibility সেবা",
            subtitle = "Screen পড়ে tap, type ও scroll করার মূল অনুমতি",
            ready = state.accessibilityReady,
            actionLabel = if (state.accessibilityReady) "Settings" else "চালু করুন",
            onAction = actions.onOpenAccessibility,
            testTag = "setup_accessibility_btn"
        )
        SetupItemCard(
            icon = Icons.Rounded.Layers,
            title = "Overlay / Floating Bubble",
            subtitle = "কাজ চলাকালে STOP পিল ও অনুমতির কার্ড দেখাতে লাগে",
            ready = state.overlayReady,
            actionLabel = if (state.overlayReady) "খুলুন" else "অনুমতি দিন",
            onAction = actions.onOpenOverlay,
            testTag = "setup_overlay_btn"
        )
        SetupItemCard(
            icon = Icons.Rounded.Mic,
            title = "Microphone অনুমতি",
            subtitle = "বাংলা ও ইংরেজিতে সরাসরি ভয়েস কমান্ডের জন্য",
            ready = state.micReady,
            actionLabel = if (state.micReady) "প্রস্তুত" else "অনুমতি দিন",
            onAction = actions.onRequestMic,
            testTag = "setup_mic_btn"
        )
        // Screen capture card (start & stop)
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(
                1.dp,
                if (state.captureReady) PilotEmerald.copy(alpha = 0.4f) else CockpitBorder
            ),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.ScreenshotMonitor,
                        contentDescription = null,
                        tint = if (state.captureReady) PilotEmerald else PilotAmber,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Screen দেখা (Capture)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (state.captureReady) "চালু আছে — SoM screenshot নেওয়া যাবে"
                            else "দরকার হলে 'Entire screen' বেছে নিন",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    StatusDot(ready = state.captureReady)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = actions.onStartCapture,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_capture_start_btn")
                    ) { Text(if (state.captureReady) "পুনরায় চালু" else "চালু করুন") }
                    if (state.captureReady) {
                        OutlinedButton(
                            onClick = actions.onStopCapture,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("setup_capture_stop_btn")
                        ) { Text("বন্ধ") }
                    }
                }
            }
        }
        SetupItemCard(
            icon = Icons.Rounded.BatteryChargingFull,
            title = "Battery Unrestricted",
            subtitle = "Background-এ ভয়েস ও কাজ হঠাৎ বন্ধ হওয়া ঠেকাতে",
            ready = state.batteryExempt,
            actionLabel = if (state.batteryExempt) "ঠিক আছে" else "সেট করুন",
            onAction = actions.onRequestBattery,
            testTag = "setup_battery_btn"
        )

        // Quick Settings Tile tip card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.25f)),
            shape = MaterialTheme.shapes.large
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(Icons.Rounded.DashboardCustomize, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Quick Settings Tile (যেকোনো অ্যাপ থেকে ভয়েস)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "ফোনের ওপর থেকে নোটিফিকেশন বার নামিয়ে Edit/Pencil চাপুন এবং 'DivePilot' টাইল যোগ করুন — এক ট্যাপেই ভয়েস চালু হবে।",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
            }
        }

        // Optional DivePilot Agent Keyboard (IME) card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(
                1.dp,
                if (state.imeSelected) PilotEmerald.copy(alpha = 0.5f)
                else if (state.imeEnabled) PilotCyan.copy(alpha = 0.35f)
                else CockpitBorder
            ),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Keyboard,
                        contentDescription = null,
                        tint = if (state.imeSelected) PilotEmerald else PilotCyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("DivePilot Keyboard (বাংলা / EN + AI চ্যাট)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = when {
                                state.imeSelected -> "সক্রিয় — বাংলা Phonetic, সরাসরি বাংলা, English ও এক-ট্যাপ AI রিপ্লাই চালু"
                                state.imeEnabled -> "চালু আছে — চ্যাট করতে 'কীবোর্ড বাছুন' চাপুন"
                                else -> "সম্পূর্ণ বাংলা-ইংলিশ কীবোর্ড + আগের ও চলমান মেসেজ বুঝে অটো AI রিপ্লাই"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    StatusDot(ready = state.imeEnabled)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = actions.onOpenImeSettings,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_ime_settings_btn")
                    ) { Text(if (state.imeEnabled) "IME Settings" else "IME চালু করুন") }
                    if (state.imeEnabled) {
                        OutlinedButton(
                            onClick = actions.onShowImePicker,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("setup_ime_picker_btn")
                        ) { Text("কীবোর্ড বাছুন") }
                    }
                }
                if (state.imeEnabled) {
                    var testDraft by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = testDraft,
                        onValueChange = { testDraft = it },
                        label = { Text("এখানেই কীবোর্ড টেস্ট করুন (বাংলা / EN)") },
                        placeholder = { Text("ট্যাপ করে DivePilot Keyboard দিয়ে লিখুন…") },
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
                            .testTag("setup_ime_test_input")
                    )
                }
            }
        }

        // Shizuku control card: real status, permission request, restart guide.
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Terminal, contentDescription = null, tint = if (state.shizukuInstalled) PilotEmerald else PilotMuted, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Shizuku উন্নত কন্ট্রোল (ঐচ্ছিক)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            state.shizukuStatusBn.ifBlank {
                                if (state.shizukuInstalled) "Shizuku ইনস্টল পাওয়া গেছে।"
                                else "সাধারণ ব্যবহারে লাগে না — Accessibility দিয়েই কাজ চলবে।"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                }
                Text(
                    "টাকা/OTP/পাসওয়ার্ডের ধাপে Shizuku কখনো অনুমতি বা নিজে-করুন ধাপ এড়াতে পারবে না।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                Text(
                    "কাজ চলাকালে: animation বন্ধ (শেষে আগের মানে ফিরবে), পর্দা জেগে থাকবে, " +
                        "আর Accessibility tree ফাঁকা হলে UI tree dump দিয়ে element খুঁজবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = actions.onRequestShizukuPermission,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_shizuku_permission_btn")
                    ) { Text("Shizuku অনুমতি দিন") }
                    OutlinedButton(
                        onClick = { actions.onToggleShizuku(!state.shizukuEnabled) },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("setup_shizuku_toggle_btn")
                    ) { Text(if (state.shizukuEnabled) "বন্ধ করুন" else "চালু করুন") }
                }
                Text(
                    "ফোন রিস্টার্টের পর: Settings → Developer options → Wireless debugging চালু করুন, " +
                        "তারপর Shizuku অ্যাপ খুলে Start চাপুন। প্রথমবার pairing code লাগতে পারে। " +
                        "Shizuku চালু হলে এখানে এসে ‘Shizuku অনুমতি দিন’ চাপুন।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        }

        // Scheduled automation card (notify; UI-action goals stay gated).
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("সময়সূচি (Scheduled automation)", style = MaterialTheme.typography.titleSmall)
                Text(
                    state.scheduleSummaryBn,
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                Text(
                    "হোমে লেখা কাজটা ১ ঘণ্টা পর মনে করিয়ে দেবে। ফোন লক থাকলে বা টাকা/OTP-র কাজ হলে নিজে চালাবে না, শুধু জানাবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = actions.onScheduleReminder,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_schedule_reminder_btn")
                    ) { Text("১ ঘণ্টা পর মনে করাও") }
                    OutlinedButton(
                        onClick = actions.onCancelSchedules,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("setup_schedule_cancel_btn")
                    ) { Text("বাতিল") }
                }
            }
        }

        // Smart Cursor, Speed & Top-Docked PiP Overlay Controls
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.28f)),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Speed,
                        contentDescription = null,
                        tint = PilotCyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("স্মার্ট কার্সর ও টপ-ডকড PiP বার", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "চ্যাট UI ক্লিন রেখে PiP ও ভাসমান কন্ট্রোল থেকে ভয়েস ও কমান্ড চালান",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                }
                SetupToggleRow(
                    title = "টপ-ডকড PiP কন্ট্রোল বার",
                    subtitle = "স্ক্রিনের একদম উপরে ভয়েস অন/অফ, চ্যাট কমান্ড ও STOP বার",
                    checked = state.topPipOverlayEnabled,
                    onCheckedChange = actions.onTopPipOverlayChange,
                    testTag = "setup_top_pip_toggle"
                )
                if (state.topPipOverlayEnabled && state.overlayReady) {
                    OutlinedButton(
                        onClick = actions.onOpenTopPipComposer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("setup_open_top_composer_btn")
                    ) {
                        Text("এখনই চ্যাট কমান্ড বক্স খুলুন")
                    }
                }
                SetupToggleRow(
                    title = "Smooth Spring কার্সর ও Morphing",
                    subtitle = "Arrow / I-Beam / Grab অ্যানিমেশন ও Target-Lock বক্স",
                    checked = state.smoothCursorEnabled,
                    onCheckedChange = actions.onSmoothCursorChange,
                    testTag = "setup_smooth_cursor_toggle"
                )
                SetupToggleRow(
                    title = "MCP ভিজ্যুয়াল ওভারলে ও Micro-HUD",
                    subtitle = "MCP / Cache ক্লিকেও Target-Lock, রিপল ও স্পিড পিল দেখাবে",
                    checked = state.mcpVisualOverlayEnabled,
                    onCheckedChange = actions.onMcpVisualOverlayChange,
                    testTag = "setup_mcp_overlay_toggle"
                )
                SetupToggleRow(
                    title = "মাইক্রো-হ্যাপটিক ক্লিক ফিডব্যাক",
                    subtitle = "প্রতিটি ট্যাপে হালকা ভাইব্রেশন টিক",
                    checked = state.hapticClickEnabled,
                    onCheckedChange = actions.onHapticClickChange,
                    testTag = "setup_haptic_toggle"
                )
                SetupToggleRow(
                    title = "১.৫s সেফটি কাউন্টডাউন (Send/Pay/Confirm)",
                    subtitle = "ঝুঁকিপূর্ণ ক্লিকের আগে বাতিল করার সুযোগ দেবে",
                    checked = state.confirmCountdownEnabled,
                    onCheckedChange = actions.onConfirmCountdownChange,
                    testTag = "setup_confirm_countdown_toggle"
                )
            }
        }

        // Cute Skydive Cat AI Screen Companion card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.28f)),
            shape = MaterialTheme.shapes.large
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "🐾 কিউট স্কাইডাইভ বিড়াল (AI Companion)",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    "স্ক্রিনের ওপরে আঁকা, নাচ, অফলাইন গান ও Live লিপ-সিঙ্ক। ব্যাংক/OTP/পাসওয়ার্ডে অটো-লুকায়।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                SetupToggleRow(
                    title = "স্কাইডাইভ বিড়াল চালু রাখুন",
                    subtitle = "ট্যাপ = মিউ/আদর, ডাবল-ট্যাপ = কথা, লং-প্রেস = মিনি-মেনু",
                    checked = state.companionEnabled,
                    onCheckedChange = actions.onCompanionEnabledChange,
                    testTag = "setup_companion_toggle"
                )
                SetupToggleRow(
                    title = "অফলাইন গান ও মিউ সাউন্ড",
                    subtitle = "AudioTrack সিন্থ মেলোডি ও AudioFocus সাপোর্টসহ",
                    checked = state.companionSoundEnabled,
                    onCheckedChange = actions.onCompanionSoundChange,
                    testTag = "setup_companion_sound_toggle"
                )
                SetupToggleRow(
                    title = "Shimeji রোমিং মোড (হালকা হাঁটাচলা)",
                    subtitle = "অলস থাকলে কিনারা দিয়ে ধীরে ওপরে-নিচে ঘুরবে",
                    checked = state.companionRoamingEnabled,
                    onCheckedChange = actions.onCompanionRoamingChange,
                    testTag = "setup_companion_roaming_toggle"
                )
                SetupToggleRow(
                    title = "Shake Trigger (ফোন ঝাঁকালে উঁকি)",
                    subtitle = "ডিফল্টে OFF — শুধু স্ক্রিন ON ও বিড়াল চালু থাকলেই সেন্সর চলে",
                    checked = state.companionShakeEnabled,
                    onCheckedChange = actions.onCompanionShakeChange,
                    testTag = "setup_companion_shake_toggle"
                )
                SetupToggleRow(
                    title = "Chrome CDP Turbo (ঐচ্ছিক Pro)",
                    subtitle = "ডিফল্টে OFF — Shizuku ও local loopback port 9222 থাকলেই চালু হয়; না থাকলে সাধারণ Accessibility চলে",
                    checked = state.chromeCdpEnabled,
                    onCheckedChange = actions.onChromeCdpChange,
                    testTag = "setup_chrome_cdp_toggle"
                )
                Text("ক্যারেক্টার স্কিন", style = MaterialTheme.typography.labelMedium, color = PilotMuted)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("cat" to "🐱 বিড়াল", "pilot" to "🪂 পাইলট", "bot" to "🤖 বট").forEach { (id, lbl) ->
                        val selected = state.companionSkin == id
                        OutlinedButton(
                            onClick = { actions.onCompanionSkinChange(id) },
                            border = BorderStroke(1.dp, if (selected) PilotCyan else PilotMuted.copy(alpha = 0.3f)),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_skin_$id")
                        ) { Text(lbl, maxLines = 1) }
                    }
                }
                if (state.companionEnabled && state.overlayReady) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { actions.onCompanionPreview("heart") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_cat_preview_heart")
                        ) { Text("❤️ লাভ", maxLines = 1) }
                        OutlinedButton(
                            onClick = { actions.onCompanionPreview("dance") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_cat_preview_dance")
                        ) { Text("💃 নাচ", maxLines = 1) }
                        OutlinedButton(
                            onClick = { actions.onCompanionPreview("sing") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_cat_preview_sing")
                        ) { Text("🎵 গান", maxLines = 1) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { actions.onCompanionPreview("sparkles") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_cat_preview_sparkles")
                        ) { Text("✨ তারা", maxLines = 1) }
                        OutlinedButton(
                            onClick = { actions.onCompanionPreview("petals") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_cat_preview_petals")
                        ) { Text("🌸 পাপড়ি", maxLines = 1) }
                        OutlinedButton(
                            onClick = { actions.onCompanionPreview("laser") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("setup_cat_preview_laser")
                        ) { Text("🔴 খেলা", maxLines = 1) }
                    }
                }
                Text("হোম স্ক্রিন উইজেট যোগ করুন", style = MaterialTheme.typography.labelMedium, color = PilotMuted)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { actions.onPinWidget("cat") },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_pin_cat_widget")
                    ) { Text("🐾 বিড়াল", maxLines = 1) }
                    OutlinedButton(
                        onClick = { actions.onPinWidget("skills") },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_pin_skills_widget")
                    ) { Text("⚡ স্কিল", maxLines = 1) }
                    OutlinedButton(
                        onClick = { actions.onPinWidget("bar") },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("setup_pin_bar_widget")
                    ) { Text("🎙 বার", maxLines = 1) }
                }
            }
        }

        // MCP Bridge (Muse) entry card
        val mcpSnap by McpBridgeClient.state.collectAsState()
        SetupItemCard(
            icon = Icons.Rounded.Link,
            title = "MCP Bridge (Muse)",
            subtitle = "অবস্থা: ${mcpSnap.status.labelBn} • ${mcpSnap.detail}",
            ready = mcpSnap.status == McpBridgeStatus.ONLINE,
            actionLabel = "খুলুন",
            onAction = onOpenMcpBridge,
            testTag = "setup_mcp_bridge_btn"
        )

        // Samsung background tip
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, PilotAmber.copy(alpha = 0.25f)),
            shape = MaterialTheme.shapes.large
        ) {
            Text(
                text = "Samsung / Xiaomi টিপ: Settings > Battery > Background usage limits > Never sleeping apps-এ DivePilot যোগ করুন এবং Recent apps থেকে lock করে রাখুন।",
                style = MaterialTheme.typography.bodySmall,
                color = PilotMuted,
                modifier = Modifier.padding(14.dp)
            )
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun SetupItemCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ready: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    testTag: String
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CockpitSurface),
        border = BorderStroke(1.dp, if (ready) PilotEmerald.copy(alpha = 0.4f) else CockpitBorder),
        shape = MaterialTheme.shapes.large
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (ready) PilotEmerald else PilotAmber,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onAction,
                colors = if (ready) ButtonDefaults.buttonColors(
                    containerColor = PilotEmerald.copy(alpha = 0.16f),
                    contentColor = PilotEmerald
                ) else ButtonDefaults.buttonColors(),
                modifier = Modifier
                    .height(48.dp)
                    .testTag(testTag)
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun StatusDot(ready: Boolean) {
    Icon(
        imageVector = if (ready) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
        contentDescription = if (ready) "প্রস্তুত" else "বাকি",
        tint = if (ready) PilotEmerald else PilotAmber,
        modifier = Modifier.size(22.dp)
    )
}

@Composable
private fun SetupToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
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
