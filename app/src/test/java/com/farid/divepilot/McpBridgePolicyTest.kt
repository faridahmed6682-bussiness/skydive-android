package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests covering MCP bridge heartbeat classification, timeout boundaries,
 * endpoint TLS enforcement, screenshot blocking rules, UI tree sanitization, and verification.
 */
class McpBridgePolicyTest {

    // ---- Heartbeat classification ----

    @Test
    fun classifyHeartbeatAndToolCalls() {
        assertEquals(
            McpBridgePolicy.InboundKind.BRIDGE_PING,
            McpBridgePolicy.classifyInboundMessage("""{"jsonrpc":"2.0","method":"bridge/ping","params":{"ts":123}}""")
        )
        assertEquals(
            McpBridgePolicy.InboundKind.BRIDGE_PONG,
            McpBridgePolicy.classifyInboundMessage("""{"jsonrpc":"2.0","method":"bridge/pong","params":{"ts":123}}""")
        )
        assertEquals(
            McpBridgePolicy.InboundKind.TOOL_CALL,
            McpBridgePolicy.classifyInboundMessage("""{"jsonrpc":"2.0","id":"1","method":"tool/call","params":{"name":"ping","arguments":{}}}""")
        )
        assertEquals(
            McpBridgePolicy.InboundKind.UNKNOWN,
            McpBridgePolicy.classifyInboundMessage("""{"jsonrpc":"2.0","method":"other/event"}""")
        )
        assertEquals(
            McpBridgePolicy.InboundKind.INVALID_JSON,
            McpBridgePolicy.classifyInboundMessage("not-json")
        )
    }

    // ---- Timeout & backoff boundaries ----

    @Test
    fun pongAndIdleTimeoutBoundaries() {
        val base = 1_000_000L
        assertFalse(McpBridgePolicy.isPongTimedOut(base + 45_000L, base))
        assertTrue(McpBridgePolicy.isPongTimedOut(base + 45_001L, base))

        assertFalse(McpBridgePolicy.isSocketIdleTimedOut(base + 65_000L, base))
        assertTrue(McpBridgePolicy.isSocketIdleTimedOut(base + 65_001L, base))

        assertFalse(McpBridgePolicy.approvalTimedOut(base, base + 89_999L))
        assertTrue(McpBridgePolicy.approvalTimedOut(base, base + 90_000L))
    }

    @Test
    fun reconnectBackoffStartsAt2sAndCapsAt30s() {
        assertEquals(2_000L, McpBridgePolicy.nextBackoffMs(0))
        assertEquals(4_000L, McpBridgePolicy.nextBackoffMs(1))
        assertEquals(8_000L, McpBridgePolicy.nextBackoffMs(2))
        assertEquals(16_000L, McpBridgePolicy.nextBackoffMs(3))
        assertEquals(30_000L, McpBridgePolicy.nextBackoffMs(4))
        assertEquals(30_000L, McpBridgePolicy.nextBackoffMs(10))
    }

    // ---- Endpoint validation ----

    @Test
    fun publicEndpointRequiresWssWhileLanAllowsWs() {
        val okRender = McpBridgePolicy.validateEndpoint("wss://my-bridge.onrender.com/ws")
        assertTrue(okRender.allowed)
        assertEquals("wss://my-bridge.onrender.com/ws", okRender.normalizedWsUrl)
        assertEquals("https://my-bridge.onrender.com/health", okRender.healthUrl)

        val badPublicWs = McpBridgePolicy.validateEndpoint("ws://my-bridge.onrender.com/ws")
        assertFalse(badPublicWs.allowed)
        assertEquals("wss_required_for_public_host", badPublicWs.reason)

        val okLocal = McpBridgePolicy.validateEndpoint("ws://127.0.0.1:8000/ws")
        assertTrue(okLocal.allowed)
        assertEquals("http://127.0.0.1:8000/health", okLocal.healthUrl)

        val okLan = McpBridgePolicy.validateEndpoint("ws://192.168.1.50:8000/ws")
        assertTrue(okLan.allowed)

        val badCreds = McpBridgePolicy.validateEndpoint("wss://user:pass@my-bridge.onrender.com/ws")
        assertFalse(badCreds.allowed)
        assertEquals("credentials_not_allowed", badCreds.reason)
    }

    // ---- Screenshot block rules ----

    @Test
    fun screenshotBlockedOnlyOnPasswordOtpBkashNagad() {
        // Blocked cases
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot("com.bKash.customerapp", false, false)
        )
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot("com.konasl.nagad", false, false)
        )
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot("com.example.app", hasPasswordField = true, hasOtpSignal = false)
        )
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot("com.example.app", hasPasswordField = false, hasOtpSignal = true)
        )
        assertNotNull(
            McpBridgePolicy.shouldBlockScreenshot(
                "com.android.chrome",
                hasPasswordField = false,
                hasOtpSignal = false,
                visibleLabels = listOf("bKash Payment", "Enter PIN")
            )
        )

        // Allowed ordinary screens
        assertNull(
            McpBridgePolicy.shouldBlockScreenshot("com.google.android.youtube", false, false, listOf("Home", "Search"))
        )
        assertNull(
            McpBridgePolicy.shouldBlockScreenshot("com.android.chrome", false, false, listOf("Wikipedia", "News"))
        )
        assertNull(
            McpBridgePolicy.shouldBlockScreenshot("com.facebook.katana", false, false, listOf("Feed", "Like"))
        )
    }

    @Test
    fun bankingDetectionTriggersApproval() {
        assertTrue(McpBridgePolicy.isBankingOrPaymentApp("com.bKash.customerapp"))
        assertTrue(McpBridgePolicy.isBankingOrPaymentApp("com.konasl.nagad"))
        assertTrue(McpBridgePolicy.isBankingOrPaymentApp("com.dbbl.nexuspay"))
        assertTrue(McpBridgePolicy.isBankingOrPaymentApp("com.android.chrome", listOf("Send Money", "Enter PIN")))
        assertFalse(McpBridgePolicy.isBankingOrPaymentApp("com.google.android.youtube", listOf("Trending")))
    }

    // ---- UI tree sanitization & verification ----

    @Test
    fun uiTreeStripsPasswordAndOtpValues() {
        val redactedPw = McpBridgePolicy.sanitizeUiTreeText(
            isPasswordNode = true,
            isSensitiveField = true,
            labelOrHint = "Password",
            nodeText = "SuperSecret123"
        )
        assertFalse(redactedPw.contains("SuperSecret123"))
        assertTrue(redactedPw.contains("Password"))

        val redactedOtp = McpBridgePolicy.sanitizeUiTreeText(
            isPasswordNode = false,
            isSensitiveField = true,
            labelOrHint = "OTP code",
            nodeText = "482913"
        )
        assertFalse(redactedOtp.contains("482913"))
        assertTrue(redactedOtp.contains("OTP code"))
    }

    @Test
    fun actionVerificationDistinguishesSuccessFailedUnknown() {
        val failed = McpBridgePolicy.evaluateActionResult(
            dispatched = false,
            beforePkg = "a", afterPkg = "a",
            beforeSnapshot = "s1", afterSnapshot = "s1",
            beforeSeq = 1, afterSeq = 1,
            actionLabel = "tap"
        )
        assertEquals("failed", failed.status)
        assertFalse(failed.screenChanged)

        val unknown = McpBridgePolicy.evaluateActionResult(
            dispatched = true,
            beforePkg = "a", afterPkg = "a",
            beforeSnapshot = "s1", afterSnapshot = "s1",
            beforeSeq = 5, afterSeq = 5,
            actionLabel = "tap"
        )
        assertEquals("unknown", unknown.status)
        assertFalse(unknown.screenChanged)

        val success = McpBridgePolicy.evaluateActionResult(
            dispatched = true,
            beforePkg = "a", afterPkg = "a",
            beforeSnapshot = "s1", afterSnapshot = "s2",
            beforeSeq = 5, afterSeq = 7,
            actionLabel = "tap"
        )
        assertEquals("success", success.status)
        assertTrue(success.screenChanged)
    }

    @Test
    fun tokenMaskingAndLogRedactionNeverLeakSecret() {
        val tok = "dp_secret_token_987654321"
        val masked = McpBridgePolicy.maskTokenForDisplay(tok)
        assertFalse(masked.contains("dp_secret_token"))
        assertTrue(masked.endsWith("4321"))

        val log = McpBridgePolicy.redactForLog("Connecting with Bearer $tok failed", tok)
        assertFalse(log.contains(tok))
    }

    // ---- Smart false-positive fix, risk tiers, and selective masking ----

    @Test
    fun ordinaryAppsMentioningBkashOrNagadDoNotTriggerBankingApproval() {
        assertFalse(
            McpBridgePolicy.isBankingOrPaymentApp(
                "com.facebook.katana",
                listOf("News", "How to use bKash safely", "Comment")
            )
        )
        assertFalse(
            McpBridgePolicy.isBankingOrPaymentApp(
                "com.google.android.youtube",
                listOf("Nagad offer review", "Subscribe", "নগদ তথ্য")
            )
        )
        assertTrue(
            McpBridgePolicy.isBankingOrPaymentApp(
                "com.android.chrome",
                listOf("Send Money", "Enter PIN")
            )
        )
        assertTrue(
            McpBridgePolicy.isBankingOrPaymentApp("com.bKash.customerapp", listOf("Home"))
        )
    }

    @Test
    fun riskTieredRequiresApprovalAndSessionPassBehavior() {
        // Harmless navigation in ordinary app -> never asks
        assertFalse(
            McpBridgePolicy.requiresApproval(
                toolName = "tap",
                pkg = "com.google.android.youtube",
                actionLabel = "Search",
                visibleLabels = listOf("Home", "Subscriptions"),
                sessionApproved = false
            )
        )

        // High-risk irreversible button in ordinary app -> always asks even if session-approved
        assertTrue(
            McpBridgePolicy.requiresApproval(
                toolName = "tap",
                pkg = "com.android.settings",
                actionLabel = "Uninstall",
                visibleLabels = listOf("App info"),
                sessionApproved = false
            )
        )
        assertTrue(
            McpBridgePolicy.requiresApproval(
                toolName = "tap",
                pkg = "com.android.settings",
                actionLabel = "Delete",
                visibleLabels = listOf("Storage"),
                sessionApproved = true
            )
        )

        // Non-final tap in bank app -> asks before session pass, skipped during 10m pass
        assertTrue(
            McpBridgePolicy.requiresApproval(
                toolName = "tap",
                pkg = "com.bKash.customerapp",
                actionLabel = "Statements",
                visibleLabels = listOf("Home"),
                sessionApproved = false
            )
        )
        assertFalse(
            McpBridgePolicy.requiresApproval(
                toolName = "tap",
                pkg = "com.bKash.customerapp",
                actionLabel = "Statements",
                visibleLabels = listOf("Home"),
                sessionApproved = true
            )
        )

        // Final financial buttons in bank app ALWAYS ask even with 10m session pass
        for (btn in listOf("Pay", "Send Money", "Cash Out", "Transfer", "Confirm", "টাকা পাঠান", "নিশ্চিত")) {
            assertTrue(
                "Expected high-risk button '$btn' to match",
                McpBridgePolicy.isHighRiskAction(btn)
            )
            assertTrue(
                "Expected '$btn' in bank app to always require approval",
                McpBridgePolicy.requiresApproval(
                    toolName = "tap",
                    pkg = "com.bKash.customerapp",
                    actionLabel = btn,
                    visibleLabels = listOf("Amount"),
                    sessionApproved = true
                )
            )
        }

        // Typing in bank app respects 10m session pass
        assertTrue(
            McpBridgePolicy.requiresApproval("type_text", "com.dbbl.nexuspay", "Amount", emptyList(), sessionApproved = false)
        )
        assertFalse(
            McpBridgePolicy.requiresApproval("type_text", "com.dbbl.nexuspay", "Amount", emptyList(), sessionApproved = true)
        )
    }

    @Test
    fun selectiveMaskingAppliesOnlyToLocalizedPasswordOrOtpReasons() {
        assertTrue(McpBridgePolicy.isMaskOnlyBlockReason("blocked_password_screen"))
        assertTrue(McpBridgePolicy.isMaskOnlyBlockReason("blocked_otp_screen"))
        assertFalse(McpBridgePolicy.isMaskOnlyBlockReason("blocked_sensitive_app:com.bKash.customerapp"))
        assertFalse(McpBridgePolicy.isMaskOnlyBlockReason("blocked_sensitive_app:com.konasl.nagad"))
        assertFalse(McpBridgePolicy.isMaskOnlyBlockReason("blocked_sensitive_payment_screen"))
        assertFalse(McpBridgePolicy.isMaskOnlyBlockReason("secure_or_black_screen"))
    }
}
