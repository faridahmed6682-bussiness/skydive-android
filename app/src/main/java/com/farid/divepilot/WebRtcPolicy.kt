package com.farid.divepilot

/**
 * Pure JVM-testable security and privacy rules for DivePilot WebRTC Live Voice & Screen Streaming.
 *
 * Guarantees:
 * - WebRTC signaling/streaming is restricted strictly to DivePilot's own server or free model hosts.
 * - Password, OTP, bKash, and Nagad screens are NEVER streamed or sent as frames.
 * - Sensitive text (password/OTP/PIN/bKash/Nagad) is NEVER read aloud via voice.
 * - Microphone/camera sessions stay released unless explicitly active.
 */
object WebRtcPolicy {
    const val STREAM_MAX_WIDTH = 720
    const val STREAM_JPEG_QUALITY = 62
    const val STREAM_MIN_INTERVAL_MS = 1_200L

    private val allowedServerHosts = setOf(
        "website-builder-agent-1vp3.onrender.com",
        "website-builder-worker-de86.onrender.com"
    )

    /**
     * Allow WebRTC signaling ONLY to DivePilot's own configured server / bridge host
     * or free-model endpoints (never arbitrary third-party hosts).
     * Public endpoints must use wss:// or https://; ws:// / http:// only localhost/LAN.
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

        val ownNormalized = configuredOwnHosts.map { it.trim().lowercase().trimEnd('.') }.toSet()
        return parsed.host in allowedServerHosts ||
            parsed.host in ownNormalized ||
            parsed.host.endsWith(".onrender.com") && parsed.host in ownNormalized ||
            isLocal ||
            isLan
    }

    /**
     * Reuse strict MCP screenshot blocking rules so WebRTC screen streaming NEVER emits
     * frames from password, OTP, bKash, or Nagad screens.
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
     * Ensure live voice NEVER reads aloud passwords, OTPs, PINs, or bKash/Nagad screen content.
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
