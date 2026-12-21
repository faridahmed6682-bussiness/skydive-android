package com.farid.divepilot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.farid.divepilot.BulkKeyParser
import com.farid.divepilot.ui.theme.CockpitBg
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.MonoFont
import com.farid.divepilot.ui.theme.PilotAmber
import com.farid.divepilot.ui.theme.PilotCoral
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotInk
import com.farid.divepilot.ui.theme.PilotMuted

private data class ProviderOption(
    val id: String,
    val title: String,
    val subtitle: String,
    val hint: String,
    val accent: Color
)

private val primaryProviders = listOf(
    ProviderOption(
        id = "gemini",
        title = "Gemini (Google AI Studio)",
        subtitle = "Vision + Gemini Live ভয়েস — AIza / AQ.",
        hint = "AIzaSy... (১টি অথবা প্রতি লাইনে ১টি করে অনেক key)",
        accent = PilotCyan
    ),
    ProviderOption(
        id = "groq",
        title = "Groq Cloud",
        subtitle = "অতি দ্রুত Qwen ও Llama 4 Vision — gsk_",
        hint = "gsk_... (১টি অথবা প্রতি লাইনে ১টি করে অনেক key)",
        accent = PilotAmber
    ),
    ProviderOption(
        id = "openrouter",
        title = "OpenRouter",
        subtitle = "Free Router, Gemma 4 ও Nemotron — sk-or-",
        hint = "sk-or-v1-... (১টি অথবা প্রতি লাইনে ১টি করে অনেক key)",
        accent = PilotEmerald
    ),
    ProviderOption("freeai", "FreeAI (free)", "Nemotron Lightning — freeai:KEY", "প্রতি লাইনে ১টি key", PilotEmerald),
    ProviderOption("bazaarlink", "BazaarLink (free)", "DeepSeek Flash free", "প্রতি লাইনে ১টি key", PilotCyan),
    ProviderOption("sealion", "SEA-LION (free)", "Qwen SEA-LION 27B, text-only", "প্রতি লাইনে ১টি key", PilotCyan),
    ProviderOption("zai", "Z.ai GLM (free)", "GLM Flash, প্রতিদিন reset", "প্রতি লাইনে ১টি key", PilotAmber),
    ProviderOption("sambanova", "SambaNova (free)", "Gemma 4 vision", "প্রতি লাইনে ১টি key", PilotCyan),
    ProviderOption("nvidia", "NVIDIA (free)", "Nemotron VL vision — nvapi-", "nvapi-... প্রতি লাইনে ১টি", PilotEmerald),
    ProviderOption("agnes", "Agnes AI (free, সতর্ক)", "Prompt শিখতে পারে — সবার শেষে", "প্রতি লাইনে ১টি key", PilotAmber),
    ProviderOption("xkiro", "xKiro (free, সতর্ক)", "Qwen Omni Flash — সবার শেষে", "প্রতি লাইনে ১টি key", PilotAmber),
    ProviderOption("nara", "NaraRouter (free, সতর্ক)", "GLM Flash — সবার শেষে", "প্রতি লাইনে ১টি key", PilotAmber)
)

private fun providerDisplayName(provider: String): String = when (provider.lowercase()) {
    "gemini" -> "Gemini"
    "groq" -> "Groq"
    "openrouter" -> "OpenRouter"
    "sambanova" -> "SambaNova"
    "nvidia" -> "NVIDIA"
    "zai" -> "Z.ai"
    "freeai" -> "FreeAI"
    "bazaarlink" -> "BazaarLink"
    "sealion" -> "SEA-LION"
    "agnes" -> "Agnes AI"
    "xkiro" -> "xKiro"
    "nara" -> "NaraRouter"
    "kilo" -> "Kilo (keyless)"
    "aihorde" -> "AI Horde (keyless)"
    else -> provider.replaceFirstChar { it.uppercase() }
}

private fun providerAccentColor(provider: String): Color = when (provider.lowercase()) {
    "gemini" -> PilotCyan
    "groq" -> PilotAmber
    "openrouter" -> PilotEmerald
    "nvidia" -> PilotEmerald
    "sambanova" -> PilotCyan
    "zai" -> PilotAmber
    else -> PilotMuted
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BulkKeyPoolCard(
    poolCounts: Map<String, Int>,
    laneCount: Int,
    testingLanes: Boolean,
    bulkText: String,
    onBulkTextChange: (String) -> Unit,
    onImportBulkKeys: (String) -> Unit,
    onClearKeyPools: () -> Unit,
    onTestAllLanes: () -> Unit,
    fieldColors: TextFieldColors
) {
    val clipboard = LocalClipboardManager.current
    var dropdownExpanded by remember { mutableStateOf(false) }
    var selectedProviderIdx by remember { mutableIntStateOf(0) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val selectedProvider = primaryProviders[selectedProviderIdx]
    val poolTotal = poolCounts.values.sum()
    val preview = remember(bulkText, selectedProvider.id) {
        BulkKeyParser.parse(bulkText, defaultProvider = selectedProvider.id)
    }
    val previewTotal = preview.totalValid

    val borderColor = if (poolTotal > 0) PilotEmerald.copy(alpha = 0.50f) else selectedProvider.accent.copy(alpha = 0.50f)
    val cardBrush = Brush.linearGradient(
        colors = listOf(Color(0xFF0A2233), Color(0xFF0C1A2E), CockpitSurface)
    )

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = CockpitSurfaceHigh,
            titleContentColor = PilotInk,
            textContentColor = PilotMuted,
            title = { Text("সব API Key মুছে ফেলবেন?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "সংরক্ষিত $poolTotal টি encrypted key স্থায়ীভাবে মুছে যাবে। পরে আবার বসাতে হবে।",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearKeyPools()
                    },
                    modifier = Modifier.testTag("confirm_clear_pool_button")
                ) { Text("হ্যাঁ, মুছুন", color = PilotCoral) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("বাতিল", color = PilotInk)
                }
            }
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(cardBrush)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Simple header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(selectedProvider.accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = null,
                        tint = selectedProvider.accent,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "API Key যোগ করুন",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = PilotInk
                    )
                    Text(
                        text = "প্রভাইডার বেছে ১টি বা বাল্ক key পেস্ট করুন",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = (if (poolTotal > 0) PilotEmerald else PilotAmber).copy(alpha = 0.15f),
                    border = BorderStroke(
                        1.dp,
                        (if (poolTotal > 0) PilotEmerald else PilotAmber).copy(alpha = 0.45f)
                    )
                ) {
                    Text(
                        text = if (poolTotal > 0) "${poolTotal}টি সেভ" else "খালি",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (poolTotal > 0) PilotEmerald else PilotAmber,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            // Saved counts for the 3 main providers (+ any extras if present)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                primaryProviders.forEachIndexed { idx, opt ->
                    val count = poolCounts[opt.id] ?: 0
                    val isSelected = idx == selectedProviderIdx
                    Surface(
                        onClick = { selectedProviderIdx = idx },
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) opt.accent.copy(alpha = 0.18f) else CockpitSurfaceHigh,
                        border = BorderStroke(
                            1.dp,
                            when {
                                isSelected -> opt.accent
                                count > 0 -> opt.accent.copy(alpha = 0.35f)
                                else -> CockpitBorder
                            }
                        ),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("provider_chip_${opt.id}")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (count > 0) Icons.Rounded.CheckCircle else Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = if (count > 0 || isSelected) opt.accent else PilotMuted,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "${providerDisplayName(opt.id)}: $count",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (count > 0 || isSelected) PilotInk else PilotMuted
                            )
                        }
                    }
                }
            }

            // Unified 3-Provider Dropdown
            ExposedDropdownMenuBox(
                expanded = dropdownExpanded,
                onExpandedChange = { dropdownExpanded = !dropdownExpanded }
            ) {
                OutlinedTextField(
                    value = selectedProvider.title,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("প্রভাইডার সিলেক্ট করুন") },
                    supportingText = {
                        Text(selectedProvider.subtitle, color = PilotMuted)
                    },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                    colors = fieldColors,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth()
                        .testTag("provider_dropdown")
                )
                ExposedDropdownMenu(
                    expanded = dropdownExpanded,
                    onDismissRequest = { dropdownExpanded = false }
                ) {
                    primaryProviders.forEachIndexed { idx, opt ->
                        val count = poolCounts[opt.id] ?: 0
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = if (count > 0) "${opt.title} ($count)" else opt.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (idx == selectedProviderIdx) opt.accent else PilotInk
                                    )
                                    Text(
                                        text = opt.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = PilotMuted
                                    )
                                }
                            },
                            onClick = {
                                selectedProviderIdx = idx
                                dropdownExpanded = false
                            },
                            modifier = Modifier.testTag("provider_option_${opt.id}")
                        )
                    }
                }
            }

            // Paste & Clear quick row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        val clipText = clipboard.getText()?.text.orEmpty()
                        if (clipText.isNotBlank()) {
                            onBulkTextChange(if (bulkText.isBlank()) clipText else "$bulkText\n$clipText")
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, selectedProvider.accent.copy(alpha = 0.50f)),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("bulk_paste_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = null,
                        tint = selectedProvider.accent,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("পেস্ট করুন", color = selectedProvider.accent, style = MaterialTheme.typography.labelLarge)
                }
                Spacer(Modifier.weight(1f))
                if (bulkText.isNotBlank()) {
                    OutlinedButton(
                        onClick = { onBulkTextChange("") },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, CockpitBorder),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("bulk_clear_input_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Clear,
                            contentDescription = "খালি করুন",
                            tint = PilotMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // Single or Bulk Key input box
            OutlinedTextField(
                value = bulkText,
                onValueChange = onBulkTextChange,
                placeholder = {
                    Text(
                        selectedProvider.hint,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFont),
                        color = PilotMuted.copy(alpha = 0.65f)
                    )
                },
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = MonoFont,
                    color = PilotInk
                ),
                minLines = 4,
                maxLines = 8,
                colors = fieldColors,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bulk_keys_input")
            )

            // Live detection preview
            if (bulkText.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = CockpitSurfaceHigh,
                    border = BorderStroke(
                        1.dp,
                        if (previewTotal > 0) PilotEmerald.copy(alpha = 0.35f) else PilotAmber.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (previewTotal > 0) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = if (previewTotal > 0) PilotEmerald else PilotAmber,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = if (previewTotal > 0) "$previewTotal টি key সেভের জন্য প্রস্তুত"
                                else "সঠিক key পাওয়া যায়নি (কমপক্ষে ১২ অক্ষর)",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (previewTotal > 0) PilotEmerald else PilotAmber
                            )
                        }
                        if (preview.byProvider.isNotEmpty() || preview.duplicateCount > 0 || preview.unrecognizedCount > 0) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                preview.byProvider.forEach { (provider, keys) ->
                                    val accent = providerAccentColor(provider)
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = accent.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            text = "${providerDisplayName(provider)}: ${keys.size}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = accent,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                if (preview.duplicateCount > 0) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = PilotMuted.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            text = "ডুপ্লিকেট বাদ: ${preview.duplicateCount}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = PilotMuted,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                if (preview.unrecognizedCount > 0) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = PilotAmber.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            text = "বাদ: ${preview.unrecognizedCount}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = PilotAmber,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Save + Delete row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val prepared = BulkKeyParser.prepareForImport(bulkText, selectedProvider.id)
                        if (prepared.isNotBlank()) {
                            onImportBulkKeys(prepared)
                            onBulkTextChange("")
                        }
                    },
                    enabled = previewTotal > 0,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = selectedProvider.accent,
                        contentColor = CockpitBg,
                        disabledContainerColor = CockpitSurfaceHigh,
                        disabledContentColor = PilotMuted
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("bulk_import_button")
                ) {
                    Text(
                        text = if (previewTotal > 0) "সেভ করুন ($previewTotal টি)" else "সেভ করুন",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                if (poolTotal > 0) {
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        border = BorderStroke(1.dp, PilotCoral.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("clear_pool_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "সব key মুছুন",
                            tint = PilotCoral,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (laneCount > 0) {
                OutlinedButton(
                    onClick = onTestAllLanes,
                    enabled = !testingLanes,
                    border = BorderStroke(1.dp, PilotCyan.copy(alpha = 0.45f)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("bulk_test_all_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Science,
                        contentDescription = null,
                        tint = PilotCyan,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (testingLanes) "Test চলছে…" else "সব Key Test করুন",
                        color = PilotCyan,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            Text(
                text = "মডেল আলাদা করে বাছতে হবে না — কাজের ধরন ও speed অনুযায়ী অ্যাপ নিজেই সেরা মডেল ও key বেছে নেবে।",
                style = MaterialTheme.typography.bodySmall,
                color = PilotMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
