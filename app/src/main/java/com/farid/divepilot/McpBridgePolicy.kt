package com.farid.divepilot

import java.net.URI
import kotlin.math.min

/**
 * Pure JVM-testable policies, validation, timing boundaries, and sensitive-screen
 * safeguards for the DivePilot MCP bridge.
 */
object McpBridgePolicy {
    const val HEARTBEAT_INTERVAL_MS = 15_000L
    const val PONG_TIMEOUT_MS = 45_000L
    const val SOCKET_IDLE_TIMEOUT_MS = 65_000L
    const val RECONNECT_BASE_MS = 2_000L
    const val RECONNECT_MAX_MS = 30_000L
    const val APPROVAL_TIMEOUT_MS = 90_000L
    const val SCREENSHOT_MAX_WIDTH = 720
    const val SCREENSHOT_JPEG_QUALITY = 70

    enum class InboundKind {
        BRIDGE_PING,
        BRIDGE_PONG,
        TOOL_CALL,
        UNKNOWN,
        INVALID_JSON
    }

    data class EndpointCheck(
        val allowed: Boolean,
        val normalizedWsUrl: String = "",
        val healthUrl: String = "",
        val reason: String = "ok"
    )

    data class VerificationResult(
        val status: String, // "success" | "failed" | "unknown"
        val screenChanged: Boolean,
        val message: String
    )

    // Packages where screenshots are ALWAYS blocked (strict bKash/Nagad + major BD MFS/banks).
    private val screenshotBlockedPackageMarkers = listOf(
        "com.bkash.",
        "bkash",
        "com.konasl.nagad",
        "nagad"
    )

    // Broader banking/payment markers requiring 90s user approval before tap/type.
    private val bankingPackageMarkers = listOf(
        "com.bkash.",
        "bkash",
        "com.konasl.nagad",
        "nagad",
        "dutchbangla",
        "rocket",
        "upay",
        "cellfin",
        "islamicbank",
        "bracbank",
        "citybank",
        "citytouch",
        "easternbank",
        "eblskybanking",
        "scb.",
        "nexuspay",
        "tap.",
        "okwallet",
        "surecash",
        "paypal",
        "payoneer",
        "wise",
        "revolut",
        "gpay",
        "paisa",
        "phonepe",
        "paytm",
        "wallet",
        "banking",
        "bank."
    )

    private val bankingTitleWords = listOf(
        "bkash", "nagad", "বিকাশ", "নগদ", "send money", "cash out", "make payment",
        "bank transfer", "netbanking", "mobile banking", "pin enter", "enter pin",
        "enter your pin", "পিন দিন", "টাকা পাঠান"
    )

    private val sensitiveFieldWords = listOf(
        "password", "passcode", "passwd", "pwd", "otp", "one-time", "verification code",
        "sms code", "pin", "cvv", "cvc", "secret", "পাসওয়ার্ড", "পাসওয়ার্ড", "ওটিপি", "পিন", "কোড"
    )

    /**
     * Validate remote WebSocket bridge URL.
     * - Public hosts MUST use wss://
     * - ws:// is allowed ONLY for localhost / loopback / RFC1918 LAN / .local / .lan / .home
     * - Embedded credentials are always rejected
     */
    fun validateEndpoint(rawUrl: String): EndpointCheck {
        val raw = rawUrl.trim()
        if (raw.isBlank()) return EndpointCheck(false, reason = "empty_endpoint")
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return EndpointCheck(false, reason = "missing_scheme")
        val scheme = raw.substring(0, schemeEnd).lowercase()
        if (scheme != "wss" && scheme != "ws") {
            return EndpointCheck(false, reason = "scheme_must_be_wss_or_ws")
        }

        // Reuse HostAllowlist's strict host/IP/credentials parser by mapping ws->http, wss->https.
        val httpEquivalent = if (scheme == "wss") "https" + raw.substring(schemeEnd)
        else "http" + raw.substring(schemeEnd)
        val parsed = HostAllowlist.parse(httpEquivalent)
            ?: return EndpointCheck(false, reason = "invalid_url")
        if (parsed.hasCredentials) {
            return EndpointCheck(false, reason = "credentials_not_allowed")
        }

        val isLocal = HostAllowlist.isLocalhost(parsed.host)
        val isLan = HostAllowlist.isLanIp(parsed.host) || HostAllowlist.isLanHostname(parsed.host)
        if (scheme == "ws" && !isLocal && !isLan) {
            return EndpointCheck(false, reason = "wss_required_for_public_host")
        }
        if (HostAllowlist.isPrivateIp(parsed.host) && !isLocal && !isLan) {
            return EndpointCheck(false, reason = "private_ip_blocked")
        }

        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            return EndpointCheck(false, reason = "malformed_uri")
        }
        val cleanPath = uri.rawPath.orEmpty().ifBlank { "/ws" }
        val portPart = if (parsed.port != null) ":${parsed.port}" else ""
        val hostPart = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
        val normalizedWs = "$scheme://$hostPart$portPart$cleanPath"
        val httpScheme = if (scheme == "wss") "https" else "http"
        val healthUrl = "$httpScheme://$hostPart$portPart/health"
        return EndpointCheck(
            allowed = true,
            normalizedWsUrl = normalizedWs,
            healthUrl = healthUrl,
            reason = "ok"
        )
    }

    /** Classify inbound JSON-RPC text frames for heartbeat & tool routing. */
    fun classifyInboundMessage(rawText: String): InboundKind {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return InboundKind.INVALID_JSON
        val methodMatch = Regex(""""method"\s*:\s*"([^"]+)"""").find(trimmed)
        val method = methodMatch?.groupValues?.get(1)
        return when (method) {
            "bridge/ping" -> InboundKind.BRIDGE_PING
            "bridge/pong" -> InboundKind.BRIDGE_PONG
            "tool/call" -> InboundKind.TOOL_CALL
            else -> InboundKind.UNKNOWN
        }
    }

    /** Exponential reconnect backoff starting at 2s, capped at 30s. */
    fun nextBackoffMs(attempt: Int): Long {
        val safeAttempt = attempt.coerceIn(0, 10)
        var delay = RECONNECT_BASE_MS
        repeat(safeAttempt) {
            delay = min(delay * 2L, RECONNECT_MAX_MS)
        }
        return delay
    }

    /** Watchdog checks: pong timeout (45s) and socket idle timeout (65s). */
    fun isPongTimedOut(nowMs: Long, lastPongOrOpenMs: Long): Boolean =
        (nowMs - lastPongOrOpenMs) > PONG_TIMEOUT_MS

    fun isSocketIdleTimedOut(nowMs: Long, lastInboundMs: Long): Boolean =
        (nowMs - lastInboundMs) > SOCKET_IDLE_TIMEOUT_MS

    /** True if the package is bKash or Nagad (strictly blocked from screenshots). */
    fun isBlockedScreenshotPackage(pkg: String): Boolean {
        val low = pkg.trim().lowercase()
        if (low.isEmpty()) return false
        return screenshotBlockedPackageMarkers.any { it in low }
    }

    /** True when the current app or screen looks like a banking/payment app. */
    fun isBankingOrPaymentApp(pkg: String, visibleLabels: Collection<String> = emptyList()): Boolean {
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isNotEmpty() && bankingPackageMarkers.any { it in lowPkg }) return true
        if (visibleLabels.isNotEmpty()) {
            val joined = visibleLabels.joinToString(" ").lowercase()
            if (bankingTitleWords.any { it in joined }) return true
        }
        return false
    }

    /**
     * Strict screenshot block rule:
     * - Password screen/field -> blocked
     * - OTP screen/field -> blocked
     * - bKash / Nagad -> blocked
     * - All other screens -> ALLOWED (returns null)
     */
    fun shouldBlockScreenshot(
        pkg: String,
        hasPasswordField: Boolean,
        hasOtpSignal: Boolean,
        visibleLabels: Collection<String> = emptyList()
    ): String? {
        if (isBlockedScreenshotPackage(pkg)) {
            return "blocked_sensitive_app:${pkg.ifBlank { "payment" }}"
        }
        if (hasPasswordField) {
            return "blocked_password_screen"
        }
        if (hasOtpSignal) {
            return "blocked_otp_screen"
        }
        // Extra safety check against visible bKash/Nagad labels even if package name is empty/webview.
        if (visibleLabels.isNotEmpty()) {
            val low = visibleLabels.joinToString(" ").lowercase()
            val hasMfs = ("bkash" in low || "বিকাশ" in low || "nagad" in low || "নগদ" in low) &&
                ("pin" in low || "পিন" in low || "otp" in low || "ওটিপি" in low || "send money" in low || "cash out" in low)
            if (hasMfs) return "blocked_sensitive_payment_screen"
        }
        return null
    }

    /**
     * Determine whether an element in ui_tree looks like a password/OTP input so
     * its actual typed text value is stripped and only the descriptive label is sent.
     */
    fun isSensitiveLabelOrHint(raw: String): Boolean {
        val low = raw.lowercase()
        return sensitiveFieldWords.any { word ->
            if (word.any { it.code >= 128 }) word in low
            else Regex("(?<![a-z])" + Regex.escape(word) + "(?![a-z])").containsMatchIn(low)
        }
    }

    /**
     * Return safe text for ui_tree: never emit password/OTP values; keep only label/hint.
     */
    fun sanitizeUiTreeText(
        isPasswordNode: Boolean,
        isSensitiveField: Boolean,
        labelOrHint: String,
        nodeText: String
    ): String {
        if (isPasswordNode || isSensitiveField) {
            val safeLabel = labelOrHint.trim().ifBlank { "password/otp field" }
            return "[REDACTED] $safeLabel".take(110)
        }
        return SecretMasker.mask(nodeText.trim().ifBlank { labelOrHint.trim() }).take(110)
    }

    /** True when approval timed out (default deny after 90s). */
    fun approvalTimedOut(startedAtMs: Long, nowMs: Long): Boolean =
        (nowMs - startedAtMs) >= APPROVAL_TIMEOUT_MS

    /** Evaluate whether an action actually changed the screen/app state. */
    fun evaluateActionResult(
        dispatched: Boolean,
        beforePkg: String,
        afterPkg: String,
        beforeSnapshot: String,
        afterSnapshot: String,
        beforeSeq: Long,
        afterSeq: Long,
        actionLabel: String
    ): VerificationResult {
        if (!dispatched) {
            return VerificationResult("failed", false, "$actionLabel could not be dispatched")
        }
        val pkgChanged = beforePkg.isNotBlank() && afterPkg.isNotBlank() && beforePkg != afterPkg
        val snapChanged = beforeSnapshot.isNotBlank() && afterSnapshot.isNotBlank() && beforeSnapshot != afterSnapshot
        val seqChanged = afterSeq > beforeSeq
        val changed = pkgChanged || snapChanged || seqChanged
        return if (changed) {
            val detail = when {
                pkgChanged -> "screen switched to $afterPkg"
                snapChanged -> "screen content changed"
                else -> "UI event observed after $actionLabel"
            }
            VerificationResult("success", true, "$actionLabel completed ($detail)")
        } else {
            VerificationResult(
                "unknown",
                false,
                "$actionLabel was dispatched, but no screen change was detected"
            )
        }
    }

    /** Mask token for UI display: show only last 4 chars when long enough. */
    fun maskTokenForDisplay(token: String): String {
        val t = token.trim()
        if (t.isEmpty()) return ""
        if (t.length <= 6) return "••••••"
        return "•".repeat((t.length - 4).coerceAtMost(16)) + t.takeLast(4)
    }

    /** Strip any bearer token occurrences before logging. */
    fun redactForLog(raw: String, activeToken: String = ""): String {
        var out = SecretMasker.mask(raw)
        val t = activeToken.trim()
        if (t.length >= 6) {
            out = out.replace(t, "[TOKEN]")
        }
        return out
    }
}
