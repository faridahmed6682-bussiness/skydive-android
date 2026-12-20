package com.farid.divepilot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.farid.divepilot.ui.theme.CockpitBg
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.PilotAmber
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotInk
import com.farid.divepilot.ui.theme.PilotMuted

@Composable
internal fun KeyMetricsStrip(
    geminiReady: Boolean,
    laneCount: Int,
    poolTotal: Int
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        MetricTile(
            label = "Gemini Live",
            value = if (geminiReady) "চালু" else "বাকি",
            accent = if (geminiReady) PilotEmerald else PilotAmber,
            icon = Icons.Rounded.GraphicEq,
            modifier = Modifier.weight(1f)
        )
        MetricTile(
            label = "Failover Lane",
            value = "$laneCount",
            accent = if (laneCount > 0) PilotCyan else PilotMuted,
            icon = Icons.Rounded.AutoAwesome,
            modifier = Modifier.weight(1f)
        )
        MetricTile(
            label = "Encrypted Pool",
            value = "$poolTotal",
            accent = if (poolTotal > 0) PilotEmerald else PilotMuted,
            icon = Icons.Rounded.Lock,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    accent: Color,
    icon: ImageVector,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = CockpitSurface,
        border = BorderStroke(1.dp, accent.copy(alpha = if (accent == PilotMuted) 0.2f else 0.35f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accent)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = PilotMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = PilotInk,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
internal fun GeminiHeroKeyCard(
    geminiReady: Boolean,
    liveModel: String,
    geminiKeyInput: String,
    onGeminiKeyChange: (String) -> Unit,
    onSaveGemini: () -> Unit,
    onTestGemini: () -> Unit,
    fieldColors: TextFieldColors
) {
    val borderColor = if (geminiReady) PilotEmerald.copy(alpha = 0.55f) else PilotCyan.copy(alpha = 0.45f)
    val glowBrush = Brush.linearGradient(
        colors = if (geminiReady) {
            listOf(Color(0xFF0A2A2B), Color(0xFF0B1C30), CockpitSurface)
        } else {
            listOf(Color(0xFF0A2438), Color(0xFF0D1B31), CockpitSurface)
        }
    )

    Card(
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, borderColor),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(glowBrush)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            (if (geminiReady) PilotEmerald else PilotCyan).copy(alpha = 0.16f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = if (geminiReady) PilotEmerald else PilotCyan,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Gemini API Key",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = PilotInk
                    )
                    Text(
                        text = "একই key-তে Vision অ্যাকশন + Gemini Live ভয়েস",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = (if (geminiReady) PilotEmerald else PilotAmber).copy(alpha = 0.15f),
                    border = BorderStroke(
                        1.dp,
                        (if (geminiReady) PilotEmerald else PilotAmber).copy(alpha = 0.45f)
                    )
                ) {
                    Text(
                        text = if (geminiReady) "Live চালু" else "প্রয়োজন",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (geminiReady) PilotEmerald else PilotAmber,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            if (geminiReady) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = PilotEmerald.copy(alpha = 0.10f),
                    border = BorderStroke(1.dp, PilotEmerald.copy(alpha = 0.28f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = PilotEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Key সেভ আছে • Live মডেল: ${liveModel.ifBlank { "gemini-4-live" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            SecretField(
                value = geminiKeyInput,
                onValueChange = onGeminiKeyChange,
                label = if (geminiReady) "নতুন Gemini Key (বদলাতে লিখুন)" else "Google AI Studio Key (AIza…)",
                colors = fieldColors,
                testTag = "hero_gemini_key_input"
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onSaveGemini,
                    enabled = geminiKeyInput.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (geminiReady) PilotEmerald else PilotCyan,
                        contentColor = CockpitBg,
                        disabledContainerColor = CockpitSurfaceHigh,
                        disabledContentColor = PilotMuted
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1.35f)
                        .height(48.dp)
                        .testTag("save_gemini_hero_button")
                ) {
                    Text("সংরক্ষণ করুন", style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onTestGemini,
                    enabled = geminiReady || geminiKeyInput.isNotBlank(),
                    border = BorderStroke(
                        1.dp,
                        if (geminiReady || geminiKeyInput.isNotBlank()) PilotCyan.copy(alpha = 0.55f)
                        else CockpitBorder
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("test_gemini_hero_button")
                ) {
                    Text("Test করুন", style = MaterialTheme.typography.labelLarge)
                }
            }

            Text(
                text = "এই key-টি Android Keystore দিয়ে AES-GCM encrypted থাকে। আলাদা করে Live key দিতে হবে না।",
                style = MaterialTheme.typography.bodySmall,
                color = PilotMuted
            )
        }
    }
}

@Composable
internal fun SectionLabel(text: String, accent: Color = PilotCyan) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(16.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(accent)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = PilotMuted
        )
    }
}

@Composable
internal fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    colors: TextFieldColors,
    testTag: String? = null
) {
    var visible by remember { mutableStateOf(false) }
    val fieldModifier = if (testTag != null) {
        Modifier
            .fillMaxWidth()
            .testTag(testTag)
    } else {
        Modifier.fillMaxWidth()
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (visible) "Key লুকান" else "Key দেখুন",
                    tint = PilotMuted,
                    modifier = Modifier.size(20.dp)
                )
            }
        },
        colors = colors,
        shape = RoundedCornerShape(14.dp),
        modifier = fieldModifier
    )
}

@Composable
internal fun CloudProviderQuickCard(
    providerTitle: String,
    subtitle: String,
    keySaved: Boolean,
    keyHint: String,
    models: List<Pair<String, Int>>,
    selectedPresetIdx: Int,
    keyInput: String,
    onKeyChange: (String) -> Unit,
    onSelectModel: (Int) -> Unit,
    onSaveKey: () -> Unit,
    onTestModel: () -> Unit,
    accent: Color,
    fieldColors: TextFieldColors,
    tagPrefix: String
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CockpitSurface),
        border = BorderStroke(
            1.dp,
            if (keySaved) PilotEmerald.copy(alpha = 0.45f) else CockpitBorder
        )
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
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = providerTitle,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = PilotInk
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = (if (keySaved) PilotEmerald else PilotMuted).copy(alpha = 0.14f),
                    border = BorderStroke(
                        1.dp,
                        (if (keySaved) PilotEmerald else PilotMuted).copy(alpha = 0.35f)
                    )
                ) {
                    Text(
                        text = if (keySaved) "সেভ আছে" else "ঐচ্ছিক",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (keySaved) PilotEmerald else PilotMuted,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            // Clickable model selector pills (auto-selects preset & fills Base URL + Model)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                models.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        pair.forEach { (shortName, presetIdx) ->
                            val active = selectedPresetIdx == presetIdx
                            Surface(
                                onClick = { onSelectModel(presetIdx) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (active) accent.copy(alpha = 0.18f) else CockpitSurfaceHigh,
                                border = BorderStroke(
                                    1.dp,
                                    if (active) accent else CockpitBorder
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("${tagPrefix}_model_$presetIdx")
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp)
                                ) {
                                    Text(
                                        text = shortName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (active) accent else PilotInk,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }

            SecretField(
                value = keyInput,
                onValueChange = onKeyChange,
                label = if (keySaved) "নতুন Key (বদলাতে লিখুন)" else keyHint,
                colors = fieldColors,
                testTag = "${tagPrefix}_key_input"
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onSaveKey,
                    enabled = keyInput.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1.2f)
                        .height(48.dp)
                        .testTag("${tagPrefix}_save_btn")
                ) {
                    Text("Key সেভ করুন")
                }
                OutlinedButton(
                    onClick = onTestModel,
                    enabled = keySaved || keyInput.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("${tagPrefix}_test_btn")
                ) {
                    Text("Test করুন")
                }
            }
        }
    }
}

