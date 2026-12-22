package com.farid.divepilot.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.farid.divepilot.Presets
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.PilotAmber
import com.farid.divepilot.ui.theme.PilotCoral
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotInk
import com.farid.divepilot.ui.theme.PilotMuted

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ModelsTab(
    state: DivePilotUiState,
    actions: DivePilotActions,
    modifier: Modifier = Modifier
) {
    var presetExpanded by remember { mutableStateOf(false) }
    var plannerExpanded by remember { mutableStateOf(false) }
    var workerExpanded by remember { mutableStateOf(false) }
    var keysExpanded by remember { mutableStateOf(false) }
    var omniExpanded by remember { mutableStateOf(false) }
    var groundingExpanded by remember { mutableStateOf(false) }

    var baseUrl by remember(state.baseUrl) { mutableStateOf(state.baseUrl) }
    var model by remember(state.model) { mutableStateOf(state.model) }
    var liveModel by remember(state.liveModel) { mutableStateOf(state.liveModel) }
    var omniUrl by remember(state.omniParserUrl) { mutableStateOf(state.omniParserUrl) }
    var groundingEnabled by remember(state.groundingEnabled) { mutableStateOf(state.groundingEnabled) }
    var groundingUrl by remember(state.groundingBaseUrl) { mutableStateOf(state.groundingBaseUrl) }
    var groundingModel by remember(state.groundingModel) { mutableStateOf(state.groundingModel) }
    var groundingKey by remember { mutableStateOf("") }
    var mainKey by remember { mutableStateOf("") }
    var groqKey by remember { mutableStateOf("") }
    var openRouterKey by remember { mutableStateOf("") }
    var bulkText by remember { mutableStateOf("") }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = PilotCyan,
        unfocusedBorderColor = CockpitBorder,
        focusedContainerColor = CockpitSurfaceHigh,
        unfocusedContainerColor = CockpitSurfaceHigh
    )

    val poolTotal = state.poolCounts.values.sum()
    val safeIdx = state.presetIndex.coerceIn(0, Presets.all.lastIndex)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("API Keys ও মডেল", style = MaterialTheme.typography.headlineSmall)
            Text(
                "একটি জায়গা থেকেই প্রভাইডার বেছে ১টি বা অনেক key সেভ করুন",
                style = MaterialTheme.typography.bodySmall,
                color = PilotMuted
            )
        }

        // At-a-glance status ribbon
        KeyMetricsStrip(
            geminiReady = state.hasGeminiKey,
            laneCount = state.lanes.size,
            poolTotal = poolTotal
        )

        // Unified 3-Provider Key Upload Card (1 key OR bulk keys)
        BulkKeyPoolCard(
            poolCounts = state.poolCounts,
            laneCount = state.lanes.size,
            testingLanes = state.testingLanes,
            bulkText = bulkText,
            onBulkTextChange = { bulkText = it },
            onImportBulkKeys = actions.onImportBulkKeys,
            onClearKeyPools = actions.onClearKeyPools,
            onTestAllLanes = actions.onTestAllLanes,
            fieldColors = fieldColors
        )

        // Server free lanes: keys stay on the Website Builder server.
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, if (state.hasServerPairing) PilotEmerald.copy(alpha = 0.45f) else CockpitBorder),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Server Free Lane (key server-এ)", style = MaterialTheme.typography.titleMedium, color = PilotCyan)
                Text(
                    if (state.hasServerPairing)
                        "সরাসরি connected — provider: Z.ai, FreeAI, BazaarLink, AI Horde, SEA-LION, Kilo, xKiro, Agnes, NaraRouter। API key server-এই থাকে। Server free limit সবার সঙ্গে ভাগ করা, মাঝে মাঝে ব্যস্ত থাকতে পারে; কাজের screen-এর লেখা server lane-এ যায়, সতর্ক provider (Kilo/xKiro/Agnes/NaraRouter) prompt শিখতে পারে।"
                    else
                        "App খুললেই server-এর সঙ্গে সরাসরি connect হবে — কোনো code/token বসাতে হবে না। ৯টা provider: Z.ai, FreeAI, BazaarLink, AI Horde, SEA-LION, Kilo, xKiro, Agnes, NaraRouter। API key server-এই থাকবে।",
                    style = MaterialTheme.typography.bodySmall, color = PilotMuted
                )
                if (state.hasServerPairing) {
                    OutlinedButton(
                        onClick = actions.onUnpairServer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.height(48.dp).testTag("server_unpair_button")
                    ) { Text("Server pairing মুছুন") }
                } else {
                    Button(
                        onClick = { actions.onPairServer("") },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("server_pair_button")
                    ) { Text("Server-এ সরাসরি Connect করুন") }
                }
            }
        }

        // Gemini Live Voice Model quick selector
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "ভয়েস Live মডেল",
                        style = MaterialTheme.typography.titleMedium,
                        color = PilotCyan
                    )
                    Text(
                        if (state.liveActive) "চালু" else "অটো ফলব্যাক সহ",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.liveActive) PilotEmerald else PilotMuted
                    )
                }
                Text(
                    "একটা কাজ না করলে অন্য Live মডেলে (4 Live → 3.8 Live → 3.8 Thinking → 2.5 Native Audio → Live 1) নিজে থেকে সুইচ করবে।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
                val activeLive = state.liveModel.trim().removePrefix("models/")
                    .ifBlank { com.farid.divepilot.LiveProtocol.DEFAULT_MODEL }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    com.farid.divepilot.LiveProtocol.SUPPORTED_MODELS.forEach { m ->
                        val selected = activeLive == m
                        val chipLabel = when (m) {
                            "gemini-4-live" -> "4 Live"
                            "gemini-3.8-live" -> "3.8 Live"
                            "gemini-3.8-live-extended-thinking" -> "3.8 Thinking"
                            "gemini-2.5-flash-native-audio-preview-12-2025" -> "2.5 Native Audio (1M)"
                            "gemini-live-1" -> "Live 1 (20/day)"
                            else -> m.removePrefix("gemini-")
                        }
                        FilterChip(
                            selected = selected,
                            onClick = { actions.onSelectLiveModel(m) },
                            label = {
                                Text(
                                    text = chipLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier.testTag("live_model_chip_$m")
                        )
                    }
                }
            }
        }

        // Dual-Model Planner & Worker Routing card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Visibility,
                            contentDescription = null,
                            tint = PilotCyan,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Planner ও Worker মডেল রাউটিং", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        if (state.strictVisionRouting) "Vision Only" else "Flexible",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.strictVisionRouting) PilotEmerald else PilotAmber
                    )
                }
                Text(
                    "প্ল্যানিং, লুপ থেকে বের হওয়া ও কাজ শেষ যাচাইয়ের জন্য শক্তিশালী ভিশন মডেল, আর সাধারণ দ্রুত ধাপের জন্য ফাস্ট ভিশন মডেল আলাদাভাবে বেছে নিন।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )

                // Planner model dropdown
                Text("Planner মডেল (প্ল্যান ও ভেরিফিকেশন)", style = MaterialTheme.typography.labelMedium, color = PilotMuted)
                ExposedDropdownMenuBox(
                    expanded = plannerExpanded,
                    onExpandedChange = { plannerExpanded = !plannerExpanded }
                ) {
                    OutlinedTextField(
                        value = state.plannerModel.ifBlank { "Auto — সেরা শক্তিশালী ভিশন" },
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = plannerExpanded) },
                        colors = fieldColors,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                            .testTag("planner_model_dropdown")
                    )
                    ExposedDropdownMenu(
                        expanded = plannerExpanded,
                        onDismissRequest = { plannerExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Auto — সেরা শক্তিশালী ভিশন") },
                            onClick = {
                                plannerExpanded = false
                                actions.onPlannerModelChange("")
                            }
                        )
                        state.availableVisionModels.forEach { m ->
                            DropdownMenuItem(
                                text = { Text(m, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = {
                                    plannerExpanded = false
                                    actions.onPlannerModelChange(m)
                                }
                            )
                        }
                    }
                }

                // Worker model dropdown
                Text("Worker মডেল (দ্রুত প্রতিদিনের ধাপ)", style = MaterialTheme.typography.labelMedium, color = PilotMuted)
                ExposedDropdownMenuBox(
                    expanded = workerExpanded,
                    onExpandedChange = { workerExpanded = !workerExpanded }
                ) {
                    OutlinedTextField(
                        value = state.workerModel.ifBlank { "Auto — দ্রুত ভিশন মডেল" },
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = workerExpanded) },
                        colors = fieldColors,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                            .testTag("worker_model_dropdown")
                    )
                    ExposedDropdownMenu(
                        expanded = workerExpanded,
                        onDismissRequest = { workerExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Auto — দ্রুত ভিশন মডেল") },
                            onClick = {
                                workerExpanded = false
                                actions.onWorkerModelChange("")
                            }
                        )
                        state.availableVisionModels.forEach { m ->
                            DropdownMenuItem(
                                text = { Text(m, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = {
                                    workerExpanded = false
                                    actions.onWorkerModelChange(m)
                                }
                            )
                        }
                    }
                }

                // Strict Vision toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { actions.onStrictVisionRoutingChange(!state.strictVisionRouting) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Strict Vision গার্ড", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "স্ক্রিনশট থাকলে text-only মডেলে ছবি নষ্ট করে পাঠাবে না",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = state.strictVisionRouting,
                        onCheckedChange = actions.onStrictVisionRoutingChange,
                        modifier = Modifier.testTag("strict_vision_switch")
                    )
                }
            }
        }

        SectionLabel("অ্যাডভান্সড সেটিংস (ঐচ্ছিক)")

        // Preset selector card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = PilotCyan,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("মডেল প্রিসেট", style = MaterialTheme.typography.titleMedium)
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = CockpitSurfaceHigh,
                        border = BorderStroke(1.dp, CockpitBorder)
                    ) {
                        Text(
                            text = state.model.ifBlank { Presets.all[safeIdx].model }.take(22),
                            style = MaterialTheme.typography.labelSmall,
                            color = PilotCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                ExposedDropdownMenuBox(
                    expanded = presetExpanded,
                    onExpandedChange = { presetExpanded = !presetExpanded }
                ) {
                    OutlinedTextField(
                        value = Presets.all[safeIdx].name,
                        onValueChange = {},
                        readOnly = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = presetExpanded) },
                        colors = fieldColors,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                            .testTag("preset_dropdown")
                    )
                    ExposedDropdownMenu(
                        expanded = presetExpanded,
                        onDismissRequest = { presetExpanded = false }
                    ) {
                        Presets.all.forEachIndexed { idx, preset ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(preset.name, style = MaterialTheme.typography.bodyMedium)
                                        Text(preset.note, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
                                    }
                                },
                                onClick = {
                                    presetExpanded = false
                                    actions.onSelectPreset(idx)
                                }
                            )
                        }
                    }
                }
                Text(
                    text = Presets.all[safeIdx].note,
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted
                )
            }
        }

        // Expandable Other Providers & Advanced Config Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { keysExpanded = !keysExpanded }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("অন্যান্য Provider ও অ্যাডভান্সড", style = MaterialTheme.typography.titleMedium)
                        val savedSummary = listOfNotNull(
                            if (state.hasApiKey) "Primary" else null,
                            if (state.hasGroqKey) "Groq" else null,
                            if (state.hasOpenRouterKey) "OpenRouter" else null
                        ).joinToString(" • ")
                        Text(
                            if (savedSummary.isNotBlank()) "সেভ আছে: $savedSummary"
                            else "Groq, OpenRouter, Base URL ও Live মডেল",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (savedSummary.isNotBlank()) PilotEmerald else PilotMuted
                        )
                    }
                    Icon(
                        imageVector = if (keysExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (keysExpanded) "সংকুচিত করুন" else "বিস্তারিত দেখুন",
                        tint = PilotMuted
                    )
                }
                AnimatedVisibility(visible = keysExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = { Text("Base URL") },
                            singleLine = true,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = model,
                            onValueChange = { model = it },
                            label = { Text("Vision / Action Model") },
                            singleLine = true,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = liveModel,
                            onValueChange = { liveModel = it },
                            label = { Text("Gemini Live Voice Model") },
                            singleLine = true,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        SecretField(
                            value = mainKey,
                            onValueChange = { mainKey = it },
                            label = if (state.hasApiKey) "Primary Key (সেভ আছে — বদলাতে লিখুন)" else "Primary API Key (Custom/Provider)",
                            colors = fieldColors
                        )
                        SecretField(
                            value = groqKey,
                            onValueChange = { groqKey = it },
                            label = if (state.hasGroqKey) "Groq Key (সেভ আছে)" else "Groq Key (optional)",
                            colors = fieldColors
                        )
                        SecretField(
                            value = openRouterKey,
                            onValueChange = { openRouterKey = it },
                            label = if (state.hasOpenRouterKey) "OpenRouter Key (সেভ আছে)" else "OpenRouter Key (optional)",
                            colors = fieldColors
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    actions.onSaveModels(baseUrl, model, mainKey, "", groqKey, openRouterKey, liveModel)
                                    mainKey = ""; groqKey = ""; openRouterKey = ""
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("save_models_button")
                            ) { Text("সেভ করুন") }
                            OutlinedButton(
                                onClick = {
                                    actions.onTestSelectedModel(baseUrl, model, mainKey)
                                    mainKey = ""
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("test_selected_model_button")
                            ) { Text("Test") }
                        }
                    }
                }
            }
        }

        SectionLabel("ভিশন ও গ্রাউন্ডিং", accent = PilotEmerald)

        // On-Device ML Kit OCR Fallback Card (Zero-server, offline)
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(
                1.dp,
                if (state.ocrFallbackEnabled) PilotEmerald.copy(alpha = 0.45f) else CockpitBorder
            ),
            shape = RoundedCornerShape(20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { actions.onOcrFallbackChange(!state.ocrFallbackEnabled) }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.TextFields,
                    contentDescription = null,
                    tint = if (state.ocrFallbackEnabled) PilotEmerald else PilotMuted,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("On-Device OCR Fallback (ML Kit)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "সার্ভার ছাড়াই গেম/Flutter/Canvas স্ক্রিনের লেখা পড়ে (o# বক্স)",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = state.ocrFallbackEnabled,
                    onCheckedChange = actions.onOcrFallbackChange,
                    modifier = Modifier.testTag("ocr_fallback_switch")
                )
            }
        }

        // Optional OmniParser v2 Server Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(
                1.dp,
                if (state.omniParserUrl.isNotBlank()) PilotEmerald.copy(alpha = 0.45f) else CockpitBorder
            ),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { omniExpanded = !omniExpanded }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.Visibility,
                        contentDescription = null,
                        tint = if (state.omniParserUrl.isNotBlank()) PilotEmerald else PilotCyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("OmniParser Server (ঐচ্ছিক)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (state.omniParserUrl.isNotBlank()) "সংযুক্ত — গেম/Flutter স্ক্রিনে v# fallback চালু"
                            else "Accessibility খালি থাকলে visual আইকন শনাক্তের জন্য",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    Icon(
                        imageVector = if (omniExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (omniExpanded) "সংকুচিত করুন" else "বিস্তারিত দেখুন",
                        tint = PilotMuted
                    )
                }
                AnimatedVisibility(visible = omniExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "নিজের OmniParser v2 সার্ভার URL দিন (POST /parse/)। HTTP শুধু localhost/127.0.0.1-এ চালু, বাইরে HTTPS দিন।",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                        OutlinedTextField(
                            value = omniUrl,
                            onValueChange = { omniUrl = it },
                            label = { Text("https://your-omniparser-host") },
                            singleLine = true,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("omniparser_url_input")
                        )
                        Button(
                            onClick = { actions.onSaveOmniParserUrl(omniUrl) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("save_omniparser_button")
                        ) { Text("URL সেভ করুন") }
                    }
                }
            }
        }

        // Dual-Model Split (Planner + Grounding) Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(
                1.dp,
                if (state.groundingEnabled && state.groundingBaseUrl.isNotBlank())
                    PilotEmerald.copy(alpha = 0.45f) else CockpitBorder
            ),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { groundingExpanded = !groundingExpanded }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.CenterFocusStrong,
                        contentDescription = null,
                        tint = if (state.groundingEnabled && state.groundingBaseUrl.isNotBlank()) PilotEmerald else PilotCyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Dual-Model Grounding (Robotics ER 2 / UI-TARS)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (state.groundingEnabled)
                                "চালু — ${state.groundingModel.ifBlank { "gemini-robotics-er-2-preview" }}"
                            else "আনলেবেল্ড বাটন বা Canvas স্ক্রিনে নির্ভুল (x,y) ট্যাপ",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    }
                    Icon(
                        imageVector = if (groundingExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (groundingExpanded) "সংকুচিত করুন" else "বিস্তারিত দেখুন",
                        tint = PilotMuted
                    )
                }
                AnimatedVisibility(visible = groundingExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Grounding লেন সক্রিয় করুন", style = MaterialTheme.typography.bodyMedium)
                            Switch(
                                checked = groundingEnabled,
                                onCheckedChange = { groundingEnabled = it },
                                modifier = Modifier.testTag("grounding_enabled_switch")
                            )
                        }
                        Text(
                            "অনিশ্চিত ট্যাপ বা NO_CHANGE হলে আলাদা পয়েন্টিং মডেল (Gemini Robotics ER 2 বা UI-TARS) সঠিক x,y বের করবে। URL খালি রাখলে ও Gemini key থাকলে অটো Robotics ER 2 চলবে।",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                        OutlinedButton(
                            onClick = {
                                groundingEnabled = true
                                groundingUrl = "https://generativelanguage.googleapis.com/v1beta/openai"
                                groundingModel = "gemini-robotics-er-2-preview"
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("grounding_preset_robotics_button")
                        ) { Text("Gemini Robotics ER 2 সেট করুন") }
                        OutlinedTextField(
                            value = groundingUrl,
                            onValueChange = { groundingUrl = it },
                            label = { Text("Grounding Base URL (OpenAI-compatible)") },
                            singleLine = true,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("grounding_url_input")
                        )
                        OutlinedTextField(
                            value = groundingModel,
                            onValueChange = { groundingModel = it },
                            label = { Text("Model (e.g. UI-TARS-1.5-7B)") },
                            singleLine = true,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("grounding_model_input")
                        )
                        SecretField(
                            value = groundingKey,
                            onValueChange = { groundingKey = it },
                            label = if (state.hasGroundingKey) "Grounding Key (সেভ আছে)" else "Grounding Key (ঐচ্ছিক)",
                            colors = fieldColors
                        )
                        Button(
                            onClick = {
                                actions.onSaveGrounding(groundingEnabled, groundingUrl, groundingModel, groundingKey)
                                groundingKey = ""
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("save_grounding_button")
                        ) { Text("Grounding সেভ করুন") }
                    }
                }
            }
        }

        // Live Lane Health Section
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Speed, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Failover Lanes (${state.lanes.size})", style = MaterialTheme.typography.titleMedium)
            }
            OutlinedButton(
                onClick = actions.onTestAllLanes,
                enabled = !state.testingLanes && state.lanes.isNotEmpty(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("test_all_lanes_button")
            ) {
                Icon(Icons.Rounded.Science, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (state.testingLanes) "Test চলছে…" else "সব Test")
            }
        }

        if (state.lanes.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(1.dp, CockpitBorder),
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = null,
                        tint = PilotMuted,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        "এখনও কোনো API lane নেই। উপরে একটি Gemini key দিলেই Vision, Failover ও Gemini Live—সব চালু হয়ে যাবে।",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
            }
        } else {
            state.lanes.take(40).forEach { lane ->
                val cooling = lane.cooldownSec > 0
                val badgeColor = when {
                    cooling -> PilotCoral
                    lane.latencyMs != null && lane.latencyMs < 1100 -> PilotEmerald
                    lane.latencyMs != null -> PilotAmber
                    lane.quotaNote.isNotBlank() -> PilotCyan
                    else -> PilotMuted
                }
                val badgeText = when {
                    cooling && lane.statusNote.isNotBlank() ->
                        "${lane.statusNote} · ${lane.cooldownSec}s"
                    cooling -> "Cooldown ${lane.cooldownSec}s"
                    lane.latencyMs != null && lane.quotaNote.isNotBlank() ->
                        "${if (lane.verified) "✓ " else ""}${lane.latencyMs}ms · ${lane.quotaNote}"
                    lane.latencyMs != null ->
                        "${if (lane.verified) "✓ " else ""}${lane.latencyMs}ms"
                    lane.quotaNote.isNotBlank() ->
                        "${if (lane.verified) "✓ " else ""}${lane.quotaNote}"
                    else -> "Untested"
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                    border = BorderStroke(1.dp, if (cooling) PilotCoral.copy(alpha = 0.35f) else CockpitBorder),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(badgeColor)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = lane.label,
                                style = MaterialTheme.typography.titleSmall,
                                color = PilotInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = lane.model,
                                style = MaterialTheme.typography.labelSmall,
                                color = PilotMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = badgeColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }
            if (state.lanes.size > 40) {
                Text(
                    text = "…এবং আরও ${state.lanes.size - 40}টি lane ব্যাকগ্রাউন্ডে অটো-ফেইলওভারের জন্য সক্রিয়",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotMuted,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        }

        // Security footer
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = PilotAmber.copy(alpha = 0.08f),
            border = BorderStroke(1.dp, PilotAmber.copy(alpha = 0.28f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = PilotAmber,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    "Screenshot শুধু আপনার বেছে নেওয়া provider-এ যায়। Password/OTP/banking স্ক্রিনে চালাবেন না।",
                    style = MaterialTheme.typography.bodySmall,
                    color = PilotAmber
                )
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}
