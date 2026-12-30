package com.farid.divepilot

/**
 * Pure JVM-testable detector for when Muse's UI is asking permission to run an MCP tool
 * or access a capability.
 *
 * Security principle:
 * - Never auto-approve "Always allow" / blanket permissions.
 * - Never auto-approve anything mentioning payments, bKash, Nagad, password, OTP, PIN,
 *   deletion, login, or device permissions (mic/camera/location/contacts/SMS).
 * - Only single-use safe DivePilot/MCP tool calls classify as SAFE_TOOL_PROMPT.
 */
object MusePermissionPolicy {
    enum class PermissionRisk {
        NONE,
        SAFE_TOOL_PROMPT,
        SENSITIVE_NEEDS_USER
    }

    data class DetectionResult(
        val detected: Boolean,
        val risk: PermissionRisk,
        val buttonLabel: String = "",
        val reason: String = "none"
    )

    private val mcpContextMarkers = listOf(
        "divepilot", "mcp", "tool call", "run tool", "connector", "external tool",
        "use tool", "call tool", "execute tool", "অনুমতি"
    )

    private val approveButtonLabels = listOf(
        "allow once", "allow this time", "allow", "approve", "run", "permit", "continue", "অনুমোদন", "চালু করুন"
    )

    private val blanketAllowMarkers = listOf(
        "always allow", "allow all", "remember choice", "don't ask again", "do not ask again", "সবসময় অনুমতি"
    )

    private val sensitiveMarkers = listOf(
        "password", "passcode", "otp", "pin", "cvv", "bkash", "nagad", "bank", "payment",
        "send money", "cash out", "transfer", "wallet", "delete", "remove", "uninstall",
        "sign in", "log in", "login", "credential", "token", "secret", "camera",
        "microphone", "location", "contacts", "sms", "call log", "files and media",
        "পাসওয়ার্ড", "ওটিপি", "পিন", "বিকাশ", "নগদ", "টাকা", "পেমেন্ট", "মুছে"
    )

    fun inspectScreen(
        currentPkg: String,
        expectedMusePkg: String,
        visibleLabels: Collection<String>
    ): DetectionResult {
        if (visibleLabels.isEmpty()) {
            return DetectionResult(false, PermissionRisk.NONE, reason = "empty_screen")
        }
        val cleanMusePkg = expectedMusePkg.trim().lowercase()
        val cleanCurrent = currentPkg.trim().lowercase()
        if (cleanMusePkg.isNotEmpty() && cleanCurrent.isNotEmpty() && cleanCurrent != cleanMusePkg) {
            return DetectionResult(false, PermissionRisk.NONE, reason = "not_muse_package")
        }

        val joined = visibleLabels.joinToString(" | ").lowercase()
        val hasMcpContext = mcpContextMarkers.any { it in joined }
        val matchedBtn = visibleLabels.firstOrNull { label ->
            val trimmed = label.trim()
            val low = trimmed.lowercase()
            if (trimmed.length > 28 || trimmed.endsWith("?")) false
            else approveButtonLabels.any { btn -> low == btn || low.startsWith("$btn ") }
        }?.trim().orEmpty()

        val hasBlanket = blanketAllowMarkers.any { it in joined }
        if (!hasMcpContext && !hasBlanket) {
            return DetectionResult(false, PermissionRisk.NONE, reason = "no_permission_prompt")
        }

        if (matchedBtn.isEmpty() && !hasBlanket) {
            return DetectionResult(false, PermissionRisk.NONE, reason = "no_approval_button")
        }

        if (hasBlanket) {
            return DetectionResult(
                detected = true,
                risk = PermissionRisk.SENSITIVE_NEEDS_USER,
                buttonLabel = matchedBtn,
                reason = "blanket_permission_requires_user"
            )
        }

        if (sensitiveMarkers.any { it in joined }) {
            return DetectionResult(
                detected = true,
                risk = PermissionRisk.SENSITIVE_NEEDS_USER,
                buttonLabel = matchedBtn,
                reason = "sensitive_context_requires_user"
            )
        }

        return DetectionResult(
            detected = true,
            risk = PermissionRisk.SAFE_TOOL_PROMPT,
            buttonLabel = matchedBtn,
            reason = "single_use_mcp_tool_prompt"
        )
    }
}
