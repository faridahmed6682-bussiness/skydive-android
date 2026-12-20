package com.farid.divepilot.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.farid.divepilot.ui.theme.CockpitBg
import com.farid.divepilot.ui.theme.CockpitBorder
import com.farid.divepilot.ui.theme.CockpitSurface
import com.farid.divepilot.ui.theme.CockpitSurfaceHigh
import com.farid.divepilot.ui.theme.DivePilotTheme
import com.farid.divepilot.ui.theme.PilotCyan
import com.farid.divepilot.ui.theme.PilotEmerald
import com.farid.divepilot.ui.theme.PilotMuted

@Composable
fun DivePilotApp(
    state: DivePilotUiState,
    actions: DivePilotActions
) {
    DivePilotTheme {
        var currentTab by rememberSaveable { mutableStateOf(DivePilotTab.HOME) }

        Scaffold(
            containerColor = CockpitBg,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                Surface(
                    color = CockpitSurface,
                    tonalElevation = 2.dp,
                    border = BorderStroke(0.5.dp, CockpitBorder)
                ) {
                    NavigationBar(
                        containerColor = CockpitSurface,
                        tonalElevation = 0.dp
                    ) {
                        DivePilotTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            val icon = tabIcon(tab, selected)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = tab.label,
                                        modifier = Modifier.size(22.dp)
                                    )
                                },
                                label = { Text(tab.label, style = MaterialTheme.typography.labelLarge) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = PilotCyan,
                                    selectedTextColor = PilotCyan,
                                    indicatorColor = PilotCyan.copy(alpha = 0.14f),
                                    unselectedIconColor = PilotMuted,
                                    unselectedTextColor = PilotMuted
                                ),
                                modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                Crossfade(
                    targetState = currentTab,
                    animationSpec = tween(220),
                    label = "tab_switch",
                    modifier = Modifier.widthIn(max = 640.dp)
                ) { tab ->
                    when (tab) {
                        DivePilotTab.HOME -> HomeTab(
                            state = state,
                            actions = actions,
                            onGoSetup = { currentTab = DivePilotTab.SETUP }
                        )
                        DivePilotTab.SETUP -> SetupTab(state = state, actions = actions)
                        DivePilotTab.MODELS -> ModelsTab(state = state, actions = actions)
                        DivePilotTab.ACTIVITY -> ActivityTab(state = state, actions = actions)
                    }
                }
            }
        }

        if (!state.onboardingDone) {
            OnboardingDialog(
                onFinish = {
                    actions.onFinishOnboarding()
                    if (state.readinessCount < state.totalChecks) {
                        currentTab = DivePilotTab.SETUP
                    }
                }
            )
        }
    }
}

private fun tabIcon(tab: DivePilotTab, selected: Boolean): ImageVector = when (tab) {
    DivePilotTab.HOME -> if (selected) Icons.Rounded.Home else Icons.Outlined.Home
    DivePilotTab.SETUP -> if (selected) Icons.Rounded.VerifiedUser else Icons.Outlined.VerifiedUser
    DivePilotTab.MODELS -> if (selected) Icons.Rounded.Memory else Icons.Outlined.Memory
    DivePilotTab.ACTIVITY -> if (selected) Icons.Rounded.School else Icons.Outlined.School
}

@Composable
private fun OnboardingDialog(onFinish: () -> Unit) {
    AlertDialog(
        onDismissRequest = onFinish,
        containerColor = CockpitSurfaceHigh,
        title = {
            Text(
                text = "DivePilot-এ স্বাগতম",
                style = MaterialTheme.typography.headlineSmall,
                color = PilotCyan
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OnboardingStep(
                    icon = Icons.Rounded.CheckCircle,
                    title = "১. একবার অনুমতি চালু করুন",
                    detail = "Setup ট্যাব থেকে Accessibility, Overlay ও Mic চালু করলেই কাজ করতে প্রস্তুত।"
                )
                OnboardingStep(
                    icon = Icons.Rounded.Mic,
                    title = "২. ভয়েস বা কুইক কমান্ডে বলুন",
                    detail = "YouTube/Maps সার্চ, টর্চ, ভলিউম, Alarm — সরাসরি মুহূর্তেই হবে। Quick Settings টাইলও যোগ করতে পারবেন।"
                )
                OnboardingStep(
                    icon = Icons.Rounded.Security,
                    title = "৩. আপনার নিয়ন্ত্রণ ও নিরাপত্তা",
                    detail = "টাকা/মেসেজ/মোছার কাজে আগে অনুমতি চাইবে। Password/OTP কখনো ট্রেনিং-এ save হয় না।"
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onFinish,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("onboarding_start_button")
            ) {
                Text("শুরু করি")
            }
        }
    )
}

@Composable
private fun OnboardingStep(icon: ImageVector, title: String, detail: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = PilotEmerald, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = PilotMuted)
        }
    }
}
