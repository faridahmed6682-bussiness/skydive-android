package com.farid.divepilot

/**
 * Pure JVM-testable security and privacy rules for DivePilot WebRTC Live Voice & Screen Streaming.
 *
 * Guarantees:
 * - Zero hardcoded Render/MCP bridge signaling hosts.
 * - Signaling connects ONLY to user-configured own HTTPS/WSS endpoint, localhost, or LAN.
 * - Free public STUN servers only (no paid TURN servers or cards required).
 * - Password, OTP, bKash, Nagad, Rocket, Upay, bank & PIN screens are NEVER streamed.
 * - Sensitive text (password/OTP/PIN/banking) is NEVER read aloud via voice.
 */
object WebRtcPolicy {
    const val STREAM_MAX_WIDTH = 720
    const val STREAM_MIN_INTERVAL_MS = 350L

    /** Free public STUN servers only — zero paid TURN or card-backed relay. */
    val PUBLIC_STUN_SERVERS: List<String> = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun1.l.google.com:19302"
    )

    /**
     * Allow WebRTC signaling ONLY to an explicitly user-configured HTTPS/WSS host
     * or localhost/LAN (for local dev/self-hosted free signaling).
     * Hardcoded Render MCP bridge hosts are NEVER trusted by default.
     */
    fun isAllowedSignalingEndpoint(rawUrl: String, configuredOwnHosts: Set<String> = emptySet()): Boolean {
        val raw = rawUrl.trim()
        if (raw.isEmpty()) return false
        val normalized = when {
            raw.startsWith("wss://", ignoreCase = true) -> "https://" + raw.substring(6)
            raw.startsWith("ws://", ignoreCase = true) -> "http://" + raw.substring(5)
            raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true) -> raw
            else -> return false
        }
        val parsed = HostAllowlist.parse(normalized) ?: return false
        if (parsed.hasCredentials) return false
        val isLocal = HostAllowlist.isLocalhost(parsed.host)
        val isLan = HostAllowlist.isLanIp(parsed.host) || HostAllowlist.isLanHostname(parsed.host)
        if (parsed.scheme != "https" && !isLocal && !isLan) return false

        val ownNormalized = configuredOwnHosts
            .map { it.trim().lowercase().trimEnd('.') }
            .filter { it.isNotEmpty() }
            .toSet()

        return isLocal || isLan || parsed.host in ownNormalized
    }

    /** Convert an HTTP(S) signaling URL to its WS(S) counterpart; keep WS(S) unchanged. */
    fun toWebSocketUrl(rawUrl: String): String {
        val raw = rawUrl.trim()
        return when {
            raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
            raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.substring(7)
            else -> raw
        }
    }

    /**
     * Reuse strict banking/PIN/OTP/password blocking rules so WebRTC screen streaming
     * NEVER emits frames from sensitive screens.
     */
    fun shouldBlockStreamFrame(
        pkg: String,
        hasPasswordField: Boolean,
        hasOtpSignal: Boolean,
        visibleLabels: Collection<String> = emptyList()
    ): String? = McpBridgePolicy.shouldBlockScreenshot(
        pkg = pkg,
        hasPasswordField = hasPasswordField,
        hasOtpSignal = hasOtpSignal,
        visibleLabels = visibleLabels
    )

    /**
     * Ensure live voice NEVER reads aloud passwords, OTPs, PINs, or banking screen content.
     */
    fun sanitizeVoiceOutput(
        text: String,
        pkg: String,
        hasPasswordField: Boolean,
        hasOtpSignal: Boolean
    ): String {
        if (McpBridgePolicy.isBlockedScreenshotPackage(pkg) || hasPasswordField || hasOtpSignal) {
            return "Privacy mode active — sensitive screen details will not be read aloud."
        }
        return SecretMasker.mask(text)
    }
}
