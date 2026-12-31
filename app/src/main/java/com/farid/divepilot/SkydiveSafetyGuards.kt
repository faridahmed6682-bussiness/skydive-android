package com.farid.divepilot

import java.net.URI

/**
 * Pure JVM-testable real-Skydive reliability guards:
 * 1. ScreenVersionGuard: rejects stale tap/type commands created against an outdated screen.
 * 2. StuckLoopBrake: trips after 3 consecutive unchanged screen states so agents never loop blindly.
 * 3. OpenUrlPolicy: restricts fast-path open_url strictly to safe https:// URLs without credentials.
 */
data class StaleCheckResult(
    val ok: Boolean,
    val stale: Boolean = false,
    val message: String = "ok"
)

object ScreenVersionGuard {
    fun checkFreshness(
        expectedVersion: Long?,
        currentVersion: Long,
        actionName: String
    ): StaleCheckResult {
        if (expectedVersion == null || expectedVersion <= 0L) {
            return StaleCheckResult(ok = true)
        }
        if (expectedVersion != currentVersion) {
            return StaleCheckResult(
                ok = false,
                stale = true,
                message = "Stale screen for $actionName: expected screenVersion=$expectedVersion, current=$currentVersion. Use fresh uiSummary and retry."
            )
        }
        return StaleCheckResult(ok = true)
    }
}

class StuckLoopBrake(private val threshold: Int = DEFAULT_THRESHOLD) {
    private val recentSignatures = ArrayDeque<String>()

    @Synchronized
    fun recordAndCheck(pkg: String, snapshot: String): Boolean {
        val sig = "${pkg.trim().lowercase()}::${snapshot.hashCode()}"
        recentSignatures.addLast(sig)
        while (recentSignatures.size > threshold) {
            recentSignatures.removeFirst()
        }
        if (recentSignatures.size < threshold) return false
        val first = recentSignatures.first()
        return recentSignatures.all { it == first }
    }

    @Synchronized
    fun reset() {
        recentSignatures.clear()
    }

    @Synchronized
    fun currentCount(): Int = recentSignatures.size

    companion object {
        const val DEFAULT_THRESHOLD = 3
        const val STUCK_MESSAGE_BN =
            "একই screen-এ পরপর ৩ বার আটকে গেছে — ভুল ক্লিক থামাতে কাজটি বিরতি দেওয়া হয়েছে। Back চেষ্টা করুন বা স্ক্রিন দেখুন।"
    }
}

data class SafeUrlCheck(
    val allowed: Boolean,
    val normalizedUrl: String = "",
    val reason: String = "ok"
)

object OpenUrlPolicy {
    fun validate(rawUrl: String): SafeUrlCheck {
        val raw = rawUrl.trim()
        if (raw.isEmpty()) return SafeUrlCheck(false, reason = "empty_url")
        if (raw.any { it == '\\' || it.code < 0x20 || it.code == 0x7F }) {
            return SafeUrlCheck(false, reason = "invalid_chars")
        }
        val lower = raw.lowercase()
        if (!lower.startsWith("https://")) {
            return SafeUrlCheck(false, reason = "https_only_required")
        }
        val parsed = HostAllowlist.parse(raw) ?: return SafeUrlCheck(false, reason = "invalid_url")
        if (parsed.hasCredentials) {
            return SafeUrlCheck(false, reason = "credentials_not_allowed")
        }
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            return SafeUrlCheck(false, reason = "malformed_uri")
        }
        if (uri.host.isNullOrBlank()) {
            return SafeUrlCheck(false, reason = "missing_host")
        }
        return SafeUrlCheck(true, normalizedUrl = raw, reason = "ok")
    }
}
