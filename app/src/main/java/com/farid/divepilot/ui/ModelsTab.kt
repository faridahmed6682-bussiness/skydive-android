package com.farid.divepilot.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsTab(
    state: DivePilotUiState,
    actions: DivePilotActions,
    modifier: Modifier = Modifier
) {
    var presetExpanded by remember { mutableStateOf(false) }
    var keysExpanded by remember { mutableStateOf(false) }
    var bulkExpanded by remember { mutableStateOf(false) }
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
    var heroGeminiKey by remember { mutableStateOf("") }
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
            Text("মডেল ও API Keys", style = MaterialTheme.typography.headlineSmall)
            Text(
                "একটি Gemini key দিলেই Vision ও Gemini Live দুটোই স্বয়ংক্রিয়ভাবে চালু হয়",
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

        // Hero Card: Single Gemini Key for Vision + Gemini Live
        GeminiHeroKeyCard(
            geminiReady = state.hasGeminiKey,
            liveModel = state.liveModel,
            geminiKeyInput = heroGeminiKey,
            onGeminiKeyChange = { heroGeminiKey = it },
            onSaveGemini = {
                val gUrl = if (baseUrl.contains("generativelanguage.googleapis.com", true)) baseUrl
                else Presets.all[0].baseUrl
                val gModel = if (baseUrl.contains("generativelanguage.googleapis.com", true)) model
                else Presets.all[0].model
                actions.onSaveModels(gUrl, gModel, "", heroGeminiKey.trim(), "", "", liveModel)
                heroGeminiKey = ""
            },
            onTestGemini = {
                val gUrl = if (baseUrl.contains("generativelanguage.googleapis.com", true)) baseUrl
                else Presets.all[0].baseUrl
                val gModel = if (baseUrl.contains("generativelanguage.googleapis.com", true)) model
                else Presets.all[0].model
                actions.onTestSelectedModel(gUrl, gModel, heroGeminiKey.trim())
                heroGeminiKey = ""
            },
            fieldColors = fieldColors
        )

        val groqPresets = remember {
            Presets.all.mapIndexedNotNull { idx, p ->
                if (p.baseUrl.contains("api.groq.com")) {
                    p.name.substringAfter("• ").substringBefore(" (") to idx
                } else null
            }
        }
        val openRouterPresets = remember {
            Presets.all.mapIndexedNotNull { idx, p ->
                if (p.baseUrl.contains("openrouter.ai")) {
                    p.name.substringAfter("• ").substringBefore(" (") to idx
                } else null
            }
        }

        SectionLabel("Groq Cloud ও OpenRouter", accent = PilotCyan)

        CloudProviderQuickCard(
            providerTitle = "Groq Cloud (LPU Vision)",
            subtitle = "Qwen 3.8 27B ও Llama 4 Maverick/Scout — অতি দ্রুত",
            keySaved = state.hasGroqKey,
            keyHint = "Groq API Key (gsk_…)",
            models = groqPresets,
            selectedPresetIdx = safeIdx,
            keyInput = groqKey,
            onKeyChange = { groqKey = it },
            onSelectModel = { idx -> actions.onSelectPreset(idx) },
            onSaveKey = {
                actions.onSaveModels(baseUrl, model, "", "", groqKey.trim(), "", liveModel)
                groqKey = ""
            },
            onTestModel = {
                val targetIdx = if (groqPresets.any { it.second == safeIdx }) safeIdx
                else groqPresets.firstOrNull()?.second ?: safeIdx
                val preset = Presets.all[targetIdx]
                actions.onTestSelectedModel(preset.baseUrl, preset.model, groqKey.trim())
                groqKey = ""
            },
            accent = PilotCyan,
            fieldColors = fieldColors,
            tagPrefix = "groq"
        )

        CloudProviderQuickCard(
            providerTitle = "OpenRouter (Free Router & Gemma 4)",
            subtitle = "openrouter/free, Gemma 4 31B/26B ও Nemotron VL",
            keySaved = state.hasOpenRouterKey,
            keyHint = "OpenRouter Key (sk-or-…)",
            models = openRouterPresets,
            selectedPresetIdx = safeIdx,
            keyInput = openRouterKey,
            onKeyChange = { openRouterKey = it },
            onSelectModel = { idx -> actions.onSelectPreset(idx) },
            onSaveKey = {
                actions.onSaveModels(baseUrl, model, "", "", "", openRouterKey.trim(), liveModel)
                openRouterKey = ""
            },
            onTestModel = {
                val targetIdx = if (openRouterPresets.any { it.second == safeIdx }) safeIdx
                else openRouterPresets.firstOrNull()?.second ?: safeIdx
                val preset = Presets.all[targetIdx]
                actions.onTestSelectedModel(preset.baseUrl, preset.model, openRouterKey.trim())
                openRouterKey = ""
            },
            accent = PilotEmerald,
            fieldColors = fieldColors,
            tagPrefix = "openrouter"
        )

        SectionLabel("প্রাইমারি মডেল ও Failover")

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
                            .menuAnchor()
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

        // Expandable Bulk Key Import Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CockpitSurface),
            border = BorderStroke(1.dp, CockpitBorder),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { bulkExpanded = !bulkExpanded }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null, tint = PilotEmerald, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Bulk Key Pool Import", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (state.poolCounts.isEmpty()) "একাধিক key পেস্ট করলে অটো-ফেইলওভার ও Live চালু হবে"
                            else state.poolCounts.entries.joinToString(" • ") { "${it.key}: ${it.value}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.poolCounts.isEmpty()) PilotMuted else PilotEmerald
                        )
                    }
                    Icon(
                        imageVector = if (bulkExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (bulkExpanded) "সংকুচিত করুন" else "বিস্তারিত দেখুন",
                        tint = PilotMuted
                    )
                }
                AnimatedVisibility(visible = bulkExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "প্রতি লাইনে একটি key: AIza বা AQ.=Gemini (Live-সহ), gsk_=Groq Cloud, sk-or=OpenRouter, nvapi-=NVIDIA অথবা sambanova:KEY / zai:KEY",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                        if (state.poolCounts.isNotEmpty()) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                state.poolCounts.forEach { (provider, count) ->
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = CockpitSurfaceHigh,
                                        border = BorderStroke(1.dp, PilotEmerald.copy(alpha = 0.35f))
                                    ) {
                                        Text(
                                            text = "$provider ($count)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = PilotEmerald,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = bulkText,
                            onValueChange = { bulkText = it },
                            placeholder = { Text("এখানে keys paste করুন…") },
                            minLines = 3,
                            maxLines = 6,
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("bulk_keys_input")
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    actions.onImportBulkKeys(bulkText)
                                    bulkText = ""
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("bulk_import_button")
                            ) { Text("Import করুন") }
                            OutlinedButton(
                                onClick = actions.onClearKeyPools,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("clear_pool_button")
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Pool মুছুন", modifier = Modifier.size(18.dp))
                            }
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
                        Text("Dual-Model Grounding (UI-TARS)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (state.groundingEnabled && state.groundingBaseUrl.isNotBlank())
                                "চালু — ${state.groundingModel}"
                            else "Planner + আলাদা Grounding মডেলে নির্ভুল (x,y) ট্যাপ",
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
                            "অনিশ্চিত ট্যাপ বা NO_CHANGE হলে আলাদা ভিশন মডেল (UI-TARS-1.5 / AutoGLM-Phone-9B) সঠিক x,y বের করবে।",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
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
            state.lanes.take(15).forEach { lane ->
                val cooling = lane.cooldownSec > 0
                val badgeColor = when {
                    cooling -> PilotCoral
                    lane.latencyMs != null && lane.latencyMs < 1100 -> PilotEmerald
                    lane.latencyMs != null -> PilotAmber
                    else -> PilotMuted
                }
                val badgeText = when {
                    cooling -> "Cooldown ${lane.cooldownSec}s"
                    lane.latencyMs != null -> "${lane.latencyMs}ms"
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
