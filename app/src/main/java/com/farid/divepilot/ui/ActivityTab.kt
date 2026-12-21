package com.farid.divepilot.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.UploadFile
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.MonoFont
import com.farid.divepilot.ui.theme.PilotCoral
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotMuted

@Composable
fun ActivityTab(
    state: DivePilotUiState,
    actions: DivePilotActions,
    modifier: Modifier = Modifier
) {
    var search by remember { mutableStateOf("") }
    var githubExpanded by remember { mutableStateOf(false) }
    var skillsExpanded by remember { mutableStateOf(false) }
    var benchExpanded by remember { mutableStateOf(false) }
    var repo by remember(state.githubRepo) { mutableStateOf(state.githubRepo) }
    var skillPackInput by remember(state.skillPackUrl) { mutableStateOf(state.skillPackUrl) }
    var customPkg by remember { mutableStateOf("*") }
    var customRule by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }

    val importTrainingLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) actions.onImportTrainingUri(uri)
    }
    val exportTrainingLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) actions.onExportTrainingUri(uri)
    }

    val filteredSpots = remember(state.learnedSpots, search) {
        val q = search.trim().lowercase()
        if (q.isBlank()) state.learnedSpots.take(50)
        else state.learnedSpots.filter {
            it.label.lowercase().contains(q) ||
                it.pkg.lowercase().contains(q) ||
                it.resId.lowercase().contains(q)
        }.take(50)
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = PilotCyan,
        unfocusedBorderColor = CockpitBorder,
        focusedContainerColor = CockpitSurfaceHigh,
        unfocusedContainerColor = CockpitSurfaceHigh
    )

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("ট্রেনিং ও লগ", style = MaterialTheme.typography.headlineSmall)
        }

        // Training Scan Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(
                    1.dp,
                    if (state.trainingActive) PilotEmerald.copy(alpha = 0.5f) else CockpitBorder
                ),
                shape = MaterialTheme.shapes.large
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.School,
                            contentDescription = null,
                            tint = if (state.trainingActive) PilotEmerald else PilotCyan,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (state.trainingActive) "Training Scan চলছে…" else "Auto-Learn ও Training",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (state.trainingActive) PilotEmerald else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = state.trainingSummary.ifBlank { "Password/OTP ও screenshot কখনো save হয় না।" },
                                style = MaterialTheme.typography.bodySmall,
                                color = PilotMuted
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = actions.onToggleTraining,
                            colors = if (state.trainingActive) ButtonDefaults.buttonColors(
                                containerColor = PilotCoral.copy(alpha = 0.2f),
                                contentColor = PilotCoral
                            ) else ButtonDefaults.buttonColors(),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("toggle_training_button")
                        ) {
                            Text(if (state.trainingActive) "Scan বন্ধ করুন" else "Scan শুরু করুন")
                        }
                        OutlinedButton(
                            onClick = actions.onClearTraining,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("clear_training_button")
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "১-ক্লিক ডিলিট", modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("১-ক্লিক ডিলিট")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { importTrainingLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("import_training_button")
                        ) {
                            Icon(Icons.Rounded.UploadFile, contentDescription = "ট্রেনিং ইমপোর্ট", modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("ইমপোর্ট ফাইল")
                        }
                        OutlinedButton(
                            onClick = { exportTrainingLauncher.launch("divepilot-training.json") },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("export_training_button")
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = "ট্রেনিং এক্সপোর্ট", modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("এক্সপোর্ট")
                        }
                    }
                }
            }
        }

        // AppAgentX Macros / Shortcuts Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(
                    1.dp,
                    if (state.macrosEnabled && state.savedMacros.isNotEmpty())
                        PilotCyan.copy(alpha = 0.45f) else CockpitBorder
                ),
                shape = MaterialTheme.shapes.large
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Bolt, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Saved Macros (${state.savedMacros.size})", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "সফল নিরাপদ কাজগুলো অটো-সেভ হয় — পরেরবার LLM ছাড়াই দ্রুত চলে",
                                style = MaterialTheme.typography.bodySmall,
                                color = PilotMuted
                            )
                        }
                        Switch(
                            checked = state.macrosEnabled,
                            onCheckedChange = actions.onMacrosEnabledChange,
                            modifier = Modifier.testTag("macros_enabled_switch")
                        )
                    }
                    if (state.savedMacros.isEmpty()) {
                        Text(
                            "এখনও কোনো Macro তৈরি হয়নি। ২+ ধাপের নিরাপদ কাজ শেষ হলে স্বয়ংক্রিয়ভাবে এখানে যোগ হবে (password/OTP/payment কখনো সেভ হয় না)।",
                            style = MaterialTheme.typography.bodySmall,
                            color = PilotMuted
                        )
                    } else {
                        state.savedMacros.take(8).forEach { macro ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = CockpitSurfaceHigh,
                                border = BorderStroke(1.dp, CockpitBorder)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = macro.goal,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${macro.steps.size} ধাপ • ×${macro.runCount} বার • ${macro.lastDurationMs}ms",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = PilotMuted
                                        )
                                    }
                                    IconButton(
                                        onClick = { actions.onRunMacro(macro) },
                                        modifier = Modifier.testTag("run_macro_${macro.id}")
                                    ) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = "Macro চালান", tint = PilotEmerald)
                                    }
                                    Switch(
                                        checked = macro.enabled,
                                        onCheckedChange = { actions.onToggleMacro(macro, it) }
                                    )
                                    IconButton(onClick = { actions.onDeleteMacro(macro) }) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Macro মুছুন", tint = PilotMuted, modifier = Modifier.size(20.dp))
                                    }
                                }
                            }
                        }
                        if (state.savedMacros.size > 1) {
                            OutlinedButton(
                                onClick = actions.onClearMacros,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("clear_macros_button")
                            ) { Text("সব Macro মুছুন") }
                        }
                    }
                }
            }
        }

        // External Skill Pack & Custom/Learned Rules Card (Skydive-style lightweight retrieval)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(
                    1.dp,
                    if (state.customRulesCount + state.remoteRulesCount + state.learnedRulesCount > 0)
                        PilotCyan.copy(alpha = 0.45f) else CockpitBorder
                ),
                shape = MaterialTheme.shapes.large
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { skillsExpanded = !skillsExpanded }
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = PilotCyan,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("স্কিল প্যাক ও কাস্টম নিয়ম", style = MaterialTheme.typography.titleMedium)
                            val packSuffix = if (state.cachedPacksCount + state.pendingPacksCount > 0) {
                                " • ${state.cachedPacksCount}/${state.cachedPacksCount + state.pendingPacksCount} প্যাক"
                            } else ""
                            Text(
                                text = "${state.customRulesCount} কাস্টম • ${state.remoteRulesCount} রিমোট • ${state.learnedRulesCount} শেখা$packSuffix",
                                style = MaterialTheme.typography.bodySmall,
                                color = PilotMuted
                            )
                        }
                        Icon(
                            imageVector = if (skillsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = PilotMuted
                        )
                    }
                    AnimatedVisibility(visible = skillsExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "GitHub/HTTPS থেকে কোর প্যাক রেখে অ্যাপ-ভিত্তিক প্যাক দরকারে অটো-লোড করুন (সর্বোচ্চ ২৫ MB/প্যাক, ১০ লক্ষ নিয়ম, ২০০ প্যাক)। কাজ চলাকালীন কেবল সেরা ৫টি নিয়মই এআই-কে পাঠানো হয়।",
                                style = MaterialTheme.typography.bodySmall,
                                color = PilotMuted
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("প্রয়োজন অনুযায়ী অটো-লোড (On-Demand)", style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        text = if (state.skillOnDemand) "সিঙ্কে শুধু কোর প্যাক; অ্যাপ খুললে তার প্যাক নিজে নামবে" else "সিঙ্কের সময় সব প্যাক একসাথে ডাউনলোড হবে",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = PilotMuted
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Switch(
                                    checked = state.skillOnDemand,
                                    onCheckedChange = actions.onSkillOnDemandChange,
                                    modifier = Modifier.testTag("skill_on_demand_toggle")
                                )
                            }
                            OutlinedTextField(
                                value = skillPackInput,
                                onValueChange = { skillPackInput = it },
                                label = { Text("GitHub owner/repo বা HTTPS URL (কমা দিয়ে একাধিক প্যাক)") },
                                singleLine = true,
                                colors = fieldColors,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("skill_pack_url_input")
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { actions.onSyncSkillPack(skillPackInput) },
                                    enabled = !state.syncingSkills,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("sync_skill_pack_button")
                                ) {
                                    Text(if (state.syncingSkills) "সিঙ্ক হচ্ছে…" else "রিমোট সিঙ্ক")
                                }
                                if (state.remoteRulesCount > 0 || state.pendingPacksCount > 0) {
                                    OutlinedButton(
                                        onClick = actions.onClearRemoteSkills,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("clear_remote_skills_button")
                                    ) { Text("ক্যাশ মুছুন") }
                                }
                            }
                            OutlinedTextField(
                                value = customPkg,
                                onValueChange = { customPkg = it },
                                label = { Text("অ্যাপ package (সব অ্যাপের জন্য *)") },
                                singleLine = true,
                                colors = fieldColors,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("custom_skill_pkg_input")
                            )
                            OutlinedTextField(
                                value = customRule,
                                onValueChange = { customRule = it },
                                label = { Text("কাস্টম নিয়ম (যেমন: সার্চের পর People ট্যাবে যাও)") },
                                maxLines = 2,
                                colors = fieldColors,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("custom_skill_rule_input")
                            )
                            Button(
                                onClick = {
                                    if (customRule.isNotBlank()) {
                                        actions.onAddCustomSkill(customPkg, customRule)
                                        customRule = ""
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("add_custom_skill_button")
                            ) {
                                Text("কাস্টম নিয়ম যোগ করুন")
                            }
                            val visibleRules = remember(state.skillRules) { state.skillRules.take(8) }
                            visibleRules.forEach { rule ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = CockpitSurfaceHigh,
                                    border = BorderStroke(1.dp, CockpitBorder)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = rule.rule,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${rule.pkgPrefix} • ${rule.source}" +
                                                    (if (rule.source == "learned") " ×${rule.successCount}" else ""),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = PilotMuted
                                            )
                                        }
                                        IconButton(onClick = { actions.onDeleteSkillRule(rule) }) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                contentDescription = "নিয়ম মুছুন",
                                                tint = PilotMuted,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // On-Device Evaluation Benchmark Card (AndroidWorld-inspired)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(1.dp, CockpitBorder),
                shape = MaterialTheme.shapes.large
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Speed, contentDescription = null, tint = PilotEmerald, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Self-Check Benchmark (২০টি টাস্ক)", style = MaterialTheme.typography.titleMedium)
                            val rep = state.benchmarkReport
                            Text(
                                text = if (rep == null) "Intent, Planner, Safety, OCR ও Macro ইঞ্জিন যাচাই করুন"
                                else "${rep.passed}/${rep.total} পাস • গড় %.2fms • মোট %.1fms".format(rep.avgMs, rep.totalMs),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (rep != null && rep.passed == rep.total) PilotEmerald else PilotMuted
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                actions.onRunBenchmark()
                                benchExpanded = true
                            },
                            enabled = !state.runningBenchmark,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("run_benchmark_button")
                        ) {
                            Text(if (state.runningBenchmark) "চলছে…" else "Benchmark চালান")
                        }
                        if (state.benchmarkReport != null) {
                            OutlinedButton(
                                onClick = { benchExpanded = !benchExpanded },
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text(if (benchExpanded) "লুকান" else "বিস্তারিত")
                            }
                        }
                    }
                    AnimatedVisibility(visible = benchExpanded && state.benchmarkReport != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.benchmarkReport?.results?.forEach { r ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (r.passed) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                        contentDescription = if (r.passed) "পাস" else "ব্যর্থ",
                                        tint = if (r.passed) PilotEmerald else PilotCoral,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = r.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${r.durationUs}µs",
                                        fontFamily = MonoFont,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = PilotMuted
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Expandable GitHub Backup Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                border = BorderStroke(1.dp, CockpitBorder),
                shape = MaterialTheme.shapes.large
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { githubExpanded = !githubExpanded }
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.CloudUpload, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("GitHub ব্যাকআপ (ঐচ্ছিক)", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (state.githubRepo.isNotBlank()) state.githubRepo else "Training JSON নিজের repo-তে রাখুন",
                                style = MaterialTheme.typography.bodySmall,
                                color = PilotMuted
                            )
                        }
                        Icon(
                            imageVector = if (githubExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = PilotMuted
                        )
                    }
                    AnimatedVisibility(visible = githubExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = repo,
                                onValueChange = { repo = it },
                                label = { Text("owner/repo") },
                                singleLine = true,
                                colors = fieldColors,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = token,
                                onValueChange = { token = it },
                                label = { Text(if (state.hasGithubToken) "Token সেভ আছে (বদলাতে লিখুন)" else "GitHub Token") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = fieldColors,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        actions.onUploadGithub(repo, token)
                                        token = ""
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("github_upload_button")
                                ) {
                                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("আপলোড")
                                }
                                OutlinedButton(
                                    onClick = {
                                        actions.onImportGithub(repo, token)
                                        token = ""
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("github_import_button")
                                ) {
                                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("ইমপোর্ট")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Learned Spots Search
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "শেখা বাটন ও স্পট (${state.learnedSpots.size})",
                    style = MaterialTheme.typography.titleMedium
                )
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("অ্যাপ বা বাটনের নাম খুঁজুন…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    singleLine = true,
                    colors = fieldColors,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("training_search_input")
                )
            }
        }

        if (filteredSpots.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                    border = BorderStroke(1.dp, CockpitBorder),
                    shape = MaterialTheme.shapes.large
                ) {
                    Text(
                        text = if (search.isBlank())
                            "এখনও কোনো স্পট শেখা হয়নি। কাজ চালালে বা Training scan চালু করলে এখানে নিরাপদ UI স্পটগুলো দেখাবে।"
                        else "‘$search’ খুঁজে পাওয়া যায়নি।",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(
                items = filteredSpots,
                key = { "${it.pkg}|${it.label}|${it.screenSig}" }
            ) { spot ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = CockpitSurface),
                    border = BorderStroke(1.dp, CockpitBorder),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = spot.label,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = spot.pkg.substringAfterLast('.') +
                                    (if (spot.resId.isNotBlank()) " • #${spot.resId}" else "") +
                                    " • @${spot.x},${spot.y}",
                                style = MaterialTheme.typography.labelSmall,
                                color = PilotMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = PilotCyan.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = "×${spot.count}",
                                style = MaterialTheme.typography.labelSmall,
                                color = PilotCyan,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        IconButton(onClick = { actions.onDeleteSpot(spot) }) {
                            Icon(
                                Icons.Rounded.DeleteOutline,
                                contentDescription = "স্পট মুছুন",
                                tint = PilotMuted,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }

        // Activity Log Timeline
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Terminal, contentDescription = null, tint = PilotCyan, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("অ্যাক্টিভিটি লগ", style = MaterialTheme.typography.titleMedium)
                }
                if (state.logs.isNotEmpty()) {
                    OutlinedButton(
                        onClick = actions.onClearLogs,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("clear_logs_button")
                    ) { Text("মুছুন") }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CockpitSurfaceHigh),
                border = BorderStroke(1.dp, CockpitBorder),
                shape = MaterialTheme.shapes.large
            ) {
                if (state.logs.isEmpty()) {
                    Text(
                        "এখনও কোনো লগ নেই।",
                        style = MaterialTheme.typography.bodySmall,
                        color = PilotMuted,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        state.logs.take(40).forEach { line ->
                            Text(
                                text = line,
                                fontFamily = MonoFont,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f)
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(10.dp)) }
    }
}
