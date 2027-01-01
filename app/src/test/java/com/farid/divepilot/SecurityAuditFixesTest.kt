package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAuditFixesTest {

    // ---- 1. Real WebRTC installed & Muse MCP completely removed ----
    @Test
    fun realWebRtcController_andOrgWebRtc_exist() {
        val rtcController = try {
            Class.forName("com.farid.divepilot.WebRtcSessionController")
        } catch (_: ClassNotFoundException) {
            null
        }
        val peerConnection = try {
            Class.forName("org.webrtc.PeerConnection")
        } catch (_: ClassNotFoundException) {
            null
        }
        assertNotNull("Real WebRtcSessionController must exist", rtcController)
        assertNotNull("Real org.webrtc.PeerConnection library must be on classpath", peerConnection)
    }

    @Test
    fun museMcpBridgeClasses_areCompletelyRemoved() {
        val removedClasses = listOf(
            "com.farid.divepilot.McpBridgeClient",
            "com.farid.divepilot.McpBridgeService",
            "com.farid.divepilot.McpBridgeSettingsStore",
            "com.farid.divepilot.McpBridgeToolExecutor",
            "com.farid.divepilot.McpProToolHandlers",
            "com.farid.divepilot.MuseHandoff",
            "com.farid.divepilot.ui.McpBridgeScreenKt"
        )
        for (name in removedClasses) {
            val loaded = try {
                Class.forName(name)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
            assertFalse("Removed MCP/Muse class must not exist: $name", loaded)
        }
    }

    // ---- 2. High-risk tap self-retry disabled ----
    @Test
    fun tapSelfRetry_blockedForHighRiskAndBanking() {
        assertFalse(
            McpBridgePolicy.shouldAllowTapSelfRetry(
                highRiskConfirm = true,
                isHighRiskLabel = false,
                isBankingScreen = false,
                explicitNoSelfRetry = false
            )
        )
        assertFalse(
            McpBridgePolicy.shouldAllowTapSelfRetry(
                highRiskConfirm = false,
                isHighRiskLabel = true,
                isBankingScreen = false,
                explicitNoSelfRetry = false
            )
        )
        assertFalse(
            McpBridgePolicy.shouldAllowTapSelfRetry(
                highRiskConfirm = false,
                isHighRiskLabel = false,
                isBankingScreen = true,
                explicitNoSelfRetry = false
            )
        )
        assertFalse(
            McpBridgePolicy.shouldAllowTapSelfRetry(
                highRiskConfirm = false,
                isHighRiskLabel = false,
                isBankingScreen = false,
                explicitNoSelfRetry = true
            )
        )
        assertTrue(
            McpBridgePolicy.shouldAllowTapSelfRetry(
                highRiskConfirm = false,
                isHighRiskLabel = false,
                isBankingScreen = false,
                explicitNoSelfRetry = false
            )
        )
    }

    // ---- 3. press_key Enter/Search & swipe approval gates ----
    @Test
    fun pressKeyApproval_requiresGateForEnterSearchOnBankingOrRiskyScreens() {
        assertTrue(
            McpBridgePolicy.requiresPressKeyApproval(
                key = "enter",
                pkg = "com.bKash.customerapp",
                visibleLabels = listOf("Amount", "Next"),
                sessionApproved = false
            )
        )
        // Even with session approval, risky final action requires explicit approval.
        assertTrue(
            McpBridgePolicy.requiresPressKeyApproval(
                key = "enter",
                pkg = "com.bKash.customerapp",
                visibleLabels = listOf("Confirm", "Send Money"),
                sessionApproved = true
            )
        )
        assertTrue(
            McpBridgePolicy.requiresPressKeyApproval(
                key = "search",
                pkg = "com.konasl.nagad",
                visibleLabels = emptyList(),
                sessionApproved = false
            )
        )
        assertTrue(
            McpBridgePolicy.requiresPressKeyApproval(
                key = "enter",
                pkg = "com.example.shop",
                visibleLabels = listOf("Pay now"),
                sessionApproved = false
            )
        )
        assertFalse(
            McpBridgePolicy.requiresPressKeyApproval(
                key = "back",
                pkg = "com.bKash.customerapp",
                visibleLabels = listOf("Confirm"),
                sessionApproved = false
            )
        )
        assertFalse(
            McpBridgePolicy.requiresPressKeyApproval(
                key = "enter",
                pkg = "com.example.notes",
                visibleLabels = listOf("Search notes"),
                sessionApproved = false
            )
        )
    }

    @Test
    fun swipeApproval_requiresGateForBankingAndSlideToPay() {
        assertTrue(
            McpBridgePolicy.requiresSwipeApproval(
                pkg = "com.konasl.nagad",
                visibleLabels = listOf("Home"),
                sessionApproved = false
            )
        )
        // Slide to pay always requires approval even when session is approved.
        assertTrue(
            McpBridgePolicy.requiresSwipeApproval(
                pkg = "com.example.shop",
                visibleLabels = listOf("Slide to pay"),
                sessionApproved = true
            )
        )
        assertTrue(
            McpBridgePolicy.requiresSwipeApproval(
                pkg = "com.example.bankapp",
                visibleLabels = listOf("নিশ্চিত করতে স্লাইড করুন"),
                sessionApproved = true
            )
        )
        assertFalse(
            McpBridgePolicy.requiresSwipeApproval(
                pkg = "com.example.news",
                visibleLabels = listOf("Latest articles"),
                sessionApproved = false
            )
        )
    }

    // ---- 4 & 5. Approval coordinator kill-switch & session clearing ----
    @Test
    fun approvalCoordinator_clearAndCancelPending_isSafeAndResetsState() {
        McpApprovalCoordinator.clearSessionApprovals()
        McpApprovalCoordinator.grantSessionApproval("com.bkash.customerapp")
        assertTrue(McpApprovalCoordinator.isSessionApproved("com.bkash.customerapp"))
        McpApprovalCoordinator.cancelAllPending()
        McpApprovalCoordinator.clearSessionApprovals()
        assertFalse(McpApprovalCoordinator.isSessionApproved("com.bkash.customerapp"))
        assertNull(McpApprovalCoordinator.pending.value)
        assertEquals(0, McpApprovalCoordinator.activeSessionCount())
    }

    // ---- 6. Screenshot block list (bKash, Nagad, Rocket, Upay, banks, PIN pad) ----
    @Test
    fun screenshotBlock_blocksBkashNagadRocketUpayBanksAndPinPads() {
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.bKash.customerapp", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.konasl.nagad", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.dbbl.rocket", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.dutchbangla.nexuspay", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("bd.com.upay.customer", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.islamicbank.cellfin", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.bracbank.astha", false, false))
        assertNotNull(McpBridgePolicy.shouldBlockScreenshot("com.citybank.citytouch", false, false))
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot(
                pkg = "com.android.chrome",
                hasPasswordField = false,
                hasOtpSignal = false,
                visibleLabels = listOf("Enter your 5-digit PIN", "1", "2", "3")
            )
        )
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot(
                pkg = "",
                hasPasswordField = false,
                hasOtpSignal = false,
                visibleLabels = listOf("রকেট", "পিন দিন")
            )
        )
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot(
                pkg = "",
                hasPasswordField = false,
                hasOtpSignal = false,
                visibleLabels = listOf("উপায়", "Send Money")
            )
        )
        assertNull(
            McpBridgePolicy.shouldBlockScreenshot(
                pkg = "com.android.settings",
                hasPasswordField = false,
                hasOtpSignal = false,
                visibleLabels = listOf("Display", "Sound", "Apps")
            )
        )
    }

    // ---- 7. Approval TOCTOU drift check ----
    @Test
    fun toctouCheck_detectsPackageSwitchLabelCollisionAndBankScreenDrift() {
        assertTrue(
            McpBridgePolicy.isToctouViolation(
                beforePkg = "com.example.shop",
                afterPkg = "com.bkash.customerapp",
                expectedLabel = "Pay",
                liveLabelAtTarget = "Pay",
                highRiskOrBank = true,
                beforeScreenSig = "s1",
                afterScreenSig = "s1"
            )
        )
        assertTrue(
            McpBridgePolicy.isToctouViolation(
                beforePkg = "com.example.shop",
                afterPkg = "com.example.shop",
                expectedLabel = "Cancel",
                liveLabelAtTarget = "Confirm Pay",
                highRiskOrBank = false,
                beforeScreenSig = "s1",
                afterScreenSig = "s1"
            )
        )
        assertTrue(
            McpBridgePolicy.isToctouViolation(
                beforePkg = "com.bkash.customerapp",
                afterPkg = "com.bkash.customerapp",
                expectedLabel = "Confirm",
                liveLabelAtTarget = "Confirm",
                highRiskOrBank = true,
                beforeScreenSig = "sig-a",
                afterScreenSig = "sig-b"
            )
        )
        assertTrue(
            McpBridgePolicy.isToctouViolation(
                beforePkg = "com.bkash.customerapp",
                afterPkg = "com.bkash.customerapp",
                expectedLabel = "Confirm",
                liveLabelAtTarget = "",
                highRiskOrBank = true,
                beforeScreenSig = "sig-a",
                afterScreenSig = "sig-a"
            )
        )
        assertFalse(
            McpBridgePolicy.isToctouViolation(
                beforePkg = "com.bkash.customerapp",
                afterPkg = "com.bkash.customerapp",
                expectedLabel = "Confirm",
                liveLabelAtTarget = "Confirm",
                highRiskOrBank = true,
                beforeScreenSig = "sig-a",
                afterScreenSig = "sig-a"
            )
        )
    }

    // ---- 8. Agent loop hard step & time cap ----
    @Test
    fun agentLoopBudget_enforcesStepAndTimeCapsWithBengaliReport() {
        assertNull(
            AgentLoopBudgetPolicy.checkExceededBn(
                currentStep = 1,
                resumeStep = 1,
                activeElapsedMs = 0L
            )
        )
        assertNull(
            AgentLoopBudgetPolicy.checkExceededBn(
                currentStep = AgentLoopBudgetPolicy.MAX_STEPS,
                resumeStep = 1,
                activeElapsedMs = AgentLoopBudgetPolicy.MAX_RUNTIME_MS - 1L
            )
        )
        val stepExceeded = AgentLoopBudgetPolicy.checkExceededBn(
            currentStep = AgentLoopBudgetPolicy.MAX_STEPS + 1,
            resumeStep = 1,
            activeElapsedMs = 5_000L
        )
        assertNotNull(stepExceeded)
        assertTrue(stepExceeded!!.contains("ধাপ"))

        val timeExceeded = AgentLoopBudgetPolicy.checkExceededBn(
            currentStep = 3,
            resumeStep = 1,
            activeElapsedMs = AgentLoopBudgetPolicy.MAX_RUNTIME_MS
        )
        assertNotNull(timeExceeded)
        assertTrue(timeExceeded!!.contains("সময়সীমা"))
    }

    // ---- 9. Fail-closed done verification ----
    @Test
    fun doneVerification_isFailClosed() {
        assertFalse(DoneVerificationPolicy.isVerifiedDone(false, false, counterComplete = true))
        assertFalse(DoneVerificationPolicy.isVerifiedDone(true, false, counterComplete = false))
        assertFalse(DoneVerificationPolicy.isVerifiedDone(false, true, counterComplete = false))
        assertTrue(DoneVerificationPolicy.isVerifiedDone(true, false, counterComplete = true))
        assertTrue(DoneVerificationPolicy.isVerifiedDone(false, true, counterComplete = true))
    }

    // ---- 10. Shizuku indeterminate outcome prevents double execution ----
    @Test
    fun shizukuFallback_onlyAllowsFallbackWhenDefinitelyNotDispatched() {
        assertTrue(
            ShizukuFallbackPolicy.shouldFallbackToAccessibility(
                ShizukuController.ShizukuExecOutcome.NOT_DISPATCHED
            )
        )
        assertFalse(
            ShizukuFallbackPolicy.shouldFallbackToAccessibility(
                ShizukuController.ShizukuExecOutcome.INDETERMINATE
            )
        )
        assertFalse(
            ShizukuFallbackPolicy.shouldFallbackToAccessibility(
                ShizukuController.ShizukuExecOutcome.DISPATCHED_OK
            )
        )
    }

    // ---- Regression: existing PiP Pause/STOP and secondary display fallback remain intact ----
    @Test
    fun pipActionsAndFallback_remainIntact() {
        val actions = PipActionPolicy.buildActionOrder(4)
        assertEquals(
            listOf(
                PipActionKind.VOICE,
                PipActionKind.CHAT,
                PipActionKind.PAUSE,
                PipActionKind.STOP
            ),
            actions
        )
        assertTrue(
            BackgroundStopOverlayPolicy.shouldShowMainScreenStopOverlay(
                taskRunning = true,
                targetDisplayId = 2,
                stealthExecution = true
            )
        )
    }
}
