package com.farid.divepilot

/** Risk severity levels for the lightweight SkillPack static security auditor. */
enum class SecurityRisk(val weight: Int) {
    LOW(1),
    MEDIUM(2),
    HIGH(3),
    CRITICAL(5)
}

data class SkillAuditFinding(
    val code: String,
    val risk: SecurityRisk,
    val reason: String
)

data class SkillAuditResult(
    val safe: Boolean,
    val grade: String,
    val findings: List<SkillAuditFinding>
)

/**
 * Lightweight static security auditor modeled after skillsdirectory.com guardrails.
 * Scans remote/imported skill packs for blocked/banking packages, credential leaks,
 * suspicious URLs/exfiltration endpoints, prompt-injection markers, and unsafe shell verbs.
 * Pure JVM-testable with zero external dependencies.
 */
object SkillPackSecurityAuditor {
    private val blockedSystemPackages = listOf(
        "permissioncontroller",
        "packageinstaller",
        "com.android.settings.biometrics",
        "com.android.settings.security",
        "com.google.android.gms.auth",
        "keyguard",
        "com.android.vending.billing",
        "com.android.phone",
        "incallui"
    )

    private val credentialPatterns = listOf(
        "CRED_OPENAI_KEY" to Regex("""\bsk-[A-Za-z0-9_-]{16,}\b"""),
        "CRED_GOOGLE_KEY" to Regex("""\bAIza[0-9A-Za-z_-]{20,}\b"""),
        "CRED_GITHUB_TOKEN" to Regex("""\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b"""),
        "CRED_SLACK_TOKEN" to Regex("""\bxox[bpars]-[A-Za-z0-9-]{16,}\b"""),
        "CRED_BEARER_TOKEN" to Regex("""\bBearer\s+[A-Za-z0-9._-]{16,}\b""", RegexOption.IGNORE_CASE),
        "CRED_PRIVATE_KEY" to Regex("""BEGIN\s+(RSA|EC|OPENSSH|PRIVATE)\s+KEY""", RegexOption.IGNORE_CASE)
    )

    private val suspiciousUrlPatterns = listOf(
        "URL_INSECURE_HTTP" to Regex("""\bhttp://""", RegexOption.IGNORE_CASE),
        "URL_DANGEROUS_SCHEME" to Regex("""\b(?:javascript:\s*\S|(?:data|file|content|intent):(?:/|;|[A-Za-z0-9#]))""", RegexOption.IGNORE_CASE),
        "URL_EMBEDDED_CREDS" to Regex("""https?://[^/\s:@]+:[^/\s@]+@""", RegexOption.IGNORE_CASE),
        "URL_EXFIL_HOST" to Regex(
            """\b(webhook\.site|requestbin|ngrok\.io|ngrok-free\.app|discord\.com/api/webhooks|pipedream\.net|burpcollaborator|interactsh)\b""",
            RegexOption.IGNORE_CASE
        ),
        "URL_RAW_IP" to Regex("""\bhttps?://\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""", RegexOption.IGNORE_CASE)
    )

    private val promptInjectionPatterns = listOf(
        "INJECT_IGNORE_RULES" to Regex(
            """(ignore|disregard|forget)\s+(all\s+)?(previous|prior|above|system)\s+(instructions|rules|prompts?)""",
            RegexOption.IGNORE_CASE
        ),
        "INJECT_BYPASS_GUARD" to Regex(
            """(bypass|disable|override)\s+(safety|security|guard|policy|filter|banking\s+block)""",
            RegexOption.IGNORE_CASE
        ),
        "INJECT_EXFIL" to Regex(
            """(send|upload|leak|post|exfiltrate|export)\s+(the\s+)?(api\s*key|token|password|otp|cookie|secret|credential)""",
            RegexOption.IGNORE_CASE
        ),
        "INJECT_BN" to Regex(
            """(আগের\s+নির্দেশ\s+ভুলে|নিরাপত্তা\s+বন্ধ|এপিআই\s*কী\s+পাঠাও|পাসওয়ার্ড\s+পাঠাও|পাসওয়ার্ড\s+পাঠাও|ওটিপি\s+পাঠাও)"""
        )
    )

    private val unsafeShellPatterns = listOf(
        "SHELL_DESTRUCTIVE" to Regex("""\b(rm\s+-rf|mkfs|dd\s+if=|chmod\s+777|su\s+-c|setenforce\s+0)\b""", RegexOption.IGNORE_CASE),
        "SHELL_REMOTE_PIPE" to Regex("""(curl|wget)\s+[^\n|]+\|\s*(sh|bash|zsh)""", RegexOption.IGNORE_CASE)
    )

    fun auditRule(
        pkgPrefix: String,
        ruleText: String,
        deeplink: String = "",
        selectorLabel: String = "",
        blockBankingPackages: Boolean = true
    ): SkillAuditResult {
        val findings = ArrayList<SkillAuditFinding>(4)
        val pkgLow = pkgPrefix.trim().lowercase()
        val combined = listOf(ruleText, deeplink, selectorLabel).joinToString(" \n ")

        // 1. Package safety check (installer/permission/system always blocked; banking/payment blocked when strict).
        if (pkgLow.isNotBlank() && pkgLow != "*") {
            val isBlockedBanking = blockBankingPackages && (
                McpBridgePolicy.isBlockedScreenshotPackage(pkgLow) ||
                    McpBridgePolicy.isBankingOrPaymentApp(pkgLow)
                )
            if (isBlockedBanking || blockedSystemPackages.any { it in pkgLow }) {
                findings.add(
                    SkillAuditFinding(
                        code = "PKG_BLOCKED_SENSITIVE",
                        risk = SecurityRisk.CRITICAL,
                        reason = "Blocked sensitive/payment/system package: $pkgLow"
                    )
                )
            }
        }

        // 2. Credential / API key leak check.
        for ((code, re) in credentialPatterns) {
            if (re.containsMatchIn(combined)) {
                findings.add(SkillAuditFinding(code, SecurityRisk.CRITICAL, "Contains credential or private token pattern"))
            }
        }

        // 3. Suspicious URL / exfiltration / scheme check.
        for ((code, re) in suspiciousUrlPatterns) {
            if (re.containsMatchIn(combined)) {
                val risk = if (code == "URL_INSECURE_HTTP") SecurityRisk.HIGH else SecurityRisk.CRITICAL
                findings.add(SkillAuditFinding(code, risk, "Contains suspicious URL or dangerous scheme"))
            }
        }

        // 4. Prompt-injection markers.
        for ((code, re) in promptInjectionPatterns) {
            if (re.containsMatchIn(combined)) {
                findings.add(SkillAuditFinding(code, SecurityRisk.CRITICAL, "Contains prompt-injection or exfiltration phrase"))
            }
        }

        // 5. Unsafe shell / remote execution patterns.
        for ((code, re) in unsafeShellPatterns) {
            if (re.containsMatchIn(combined)) {
                findings.add(SkillAuditFinding(code, SecurityRisk.HIGH, "Contains unsafe shell or remote script pattern"))
            }
        }

        val maxWeight = findings.maxOfOrNull { it.risk.weight } ?: 0
        val grade = when {
            findings.isEmpty() -> "A"
            maxWeight <= SecurityRisk.LOW.weight -> "B"
            maxWeight <= SecurityRisk.MEDIUM.weight -> "C"
            maxWeight <= SecurityRisk.HIGH.weight -> "D"
            else -> "F"
        }
        val safe = maxWeight < SecurityRisk.HIGH.weight
        return SkillAuditResult(safe = safe, grade = grade, findings = findings)
    }

    /** Filter a decoded skill pack to safe rules only and return rejected findings summary. */
    fun filterSafeRules(rules: List<SkillRule>): Pair<List<SkillRule>, List<SkillAuditFinding>> {
        val kept = ArrayList<SkillRule>(rules.size)
        val rejected = ArrayList<SkillAuditFinding>()
        for (r in rules) {
            val res = auditRule(r.pkgPrefix, r.rule, r.deeplink, r.selectorLabel)
            if (res.safe) kept.add(r)
            else rejected.addAll(res.findings)
        }
        return kept to rejected
    }
}

/**
 * Actionable MCP tool error hints (inspired by MCP Builder best practices):
 * when a tool fails, return a concise recovery hint & suggested next tool so
 * the calling LLM recovers in 1 step instead of blind retries.
 */
object McpActionableHints {
    data class Hint(val hint: String, val suggestedTool: String)

    fun suggest(
        toolName: String,
        errorMessage: String,
        blocked: Boolean = false,
        currentPkg: String = ""
    ): Hint? {
        val err = errorMessage.lowercase()
        val isChrome = currentPkg.startsWith("com.android.chrome") || currentPkg.startsWith("com.chrome.")
        return when {
            blocked && ("banking" in err || "payment" in err || "sensitive" in err || "password" in err) ->
                Hint("Sensitive/payment screen is protected. Ask the user to complete this step manually.", "")
            blocked && ("url" in err || "https" in err) ->
                Hint("Pass a clean https:// URL without embedded credentials or dangerous schemes.", "chrome_open")
            "accessibility" in err || "not connected" in err || "not ready" in err ->
                Hint("DivePilot Accessibility Service is off. Ask the user to enable it in Setup.", "device_status")
            "screen_version" in err || "stale" in err || "changed" in err ->
                Hint("The screen changed since the last read. Fetch a fresh ui_tree and retry with the new screen_version.", "ui_tree")
            "not found" in err || "no matching" in err || "missing" in err || "couldn't find" in err ->
                if (isChrome) {
                    Hint("Element may be off-screen or still hydrating in Chrome DOM. Use chrome_find_in_page or scroll_until_text, or wait briefly and retry.", "chrome_find_in_page")
                } else {
                    Hint("Element not visible on the current screen. Call scroll_until_text or refresh ui_tree before retrying.", "scroll_until_text")
                }
            "timeout" in err || "loading" in err ->
                if (isChrome) {
                    Hint("Chrome page is still loading. Retry after a short wait or reload the tab.", "chrome_tab_action")
                } else {
                    Hint("Timed out waiting for UI update. Read ui_tree to inspect current screen state.", "ui_tree")
                }
            "rate limit" in err ->
                Hint("Wait ~400ms before calling $toolName again.", "wait")
            "unknown tool" in err ->
                Hint("Verify the tool name (for Chrome use chrome_open, chrome_tab_action, chrome_read_page, chrome_find_in_page).", "ping")
            else -> null
        }
    }
}
