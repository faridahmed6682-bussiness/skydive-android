package com.farid.divepilot

/**
 * AutoGLM-style human handoff (Take_over) detection, deterministic and pure.
 *
 * Open-AutoGLM pauses for login / verification-code / CAPTCHA / payment and
 * resumes after the human finishes. DivePilot already had a model-chosen
 * "takeover" action; this layer adds a BEFORE-the-model detector so a
 * password/OTP/CAPTCHA/secure screen is handed to the user even if a weak
 * free model would have tried to type into it.
 *
 * Safety rules baked in:
 *  - Signals carry metadata only (hint/label/resId/bounds, plus autofill
 *    hints when a source can provide them — AccessibilityNodeInfo cannot). Password
 *    field VALUES are never read, stored, logged or put in a checkpoint.
 *  - Soft OTP wording needs an editable/button context, so an article that
 *    merely mentions "OTP" does not trigger a takeover.
 *  - A black (FLAG_SECURE-style) frame only hands off when there is no usable
 *    accessibility tree to work from.
 */

enum class HandoffKind { PASSWORD, OTP, CAPTCHA, SECURE_SCREEN }

enum class SubgoalRisk { NONE, CONFIRM_BEFORE, HUMAN_ONLY }

data class HandoffDecision(
    val kind: HandoffKind,
    val risk: SubgoalRisk,
    val reasonBn: String,
    val evidenceCode: String
) {
    /** Stable key used to avoid re-triggering the same handoff after resume. */
    fun signature(pkg: String, screenSig: String): String =
        "${kind.name}|$pkg|${screenSig.hashCode()}"
}

/**
 * Metadata-only view of one accessibility node. [label] must never contain a
 * password value: the accessibility layer only fills hint/contentDescription
 * for password nodes.
 */
data class HandoffNodeSignal(
    val label: String = "",
    val hint: String = "",
    val resId: String = "",
    val className: String = "",
    val autofillHints: List<String> = emptyList(),
    val isPassword: Boolean = false,
    val isEditable: Boolean = false,
    val isClickable: Boolean = false,
    val isFocused: Boolean = false,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val maxTextLength: Int = -1
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    fun haystack(): String =
        (label + " " + hint + " " + resId + " " + className + " " +
            autofillHints.joinToString(" ")).lowercase()
}

object HandoffDetector {
    private val passwordWords = listOf(
        "password", "passcode", "passwd", "pwd", "পাসওয়ার্ড", "পাসওয়ার্ড"
    )
    private val passwordAutofill = setOf(
        "password", "newpassword", "currentpassword", "new_password",
        "current_password", "one_time_code_password"
    )
    private val captchaWords = listOf(
        "captcha", "recaptcha", "hcaptcha", "turnstile",
        "i'm not a robot", "i am not a robot", "আমি রোবট নই", "রোবট নন"
    )
    private val otpStrongWords = listOf(
        "otp", "ওটিপি", "one-time code", "one time code", "one-time password",
        "verification code", "verify code", "sms code", "2fa",
        "two-factor", "two factor", "authenticator code",
        "যাচাই কোড", "ভেরিফিকেশন কোড", "এসএমএস কোড", "কোড পাঠানো হয়েছে",
        "কোড পাঠানো হয়েছে"
    )
    private val otpSoftWords = listOf(
        "enter code", "type code", "code here", "কোড দিন", "কোড লিখুন",
        "কোড বসান", "কোডটি দিন", "যাচাই করুন কোড"
    )
    private val otpAutofill = setOf("smsotp", "sms_otp", "otp", "one_time_code", "onetimecode")

    /** True when a node's text is worth collecting for handoff detection. */
    fun isRelevantText(raw: String): Boolean {
        val low = raw.lowercase()
        if (low.isBlank()) return false
        return hasAny(low, passwordWords) ||
            hasAny(low, captchaWords) ||
            hasAny(low, otpStrongWords) ||
            hasAny(low, otpSoftWords)
    }

    /**
     * Word-boundary match for ASCII words/phrases, substring for Bengali.
     * Plain substring made "hotpot" contain "otp" and "footpath"-style
     * labels hand off as OTP screens — a false takeover on a food menu.
     * A trailing plural "s" is allowed ("passwords", "codes").
     */
    private fun containsWord(hay: String, word: String): Boolean {
        if (word.any { it.code >= 128 }) return word in hay
        return Regex("(?<![a-z])" + Regex.escape(word) + "s?(?![a-z])")
            .containsMatchIn(hay)
    }

    private fun hasAny(hay: String, words: List<String>): Boolean =
        words.any { containsWord(hay, it) }

    private fun isPasswordSignal(s: HandoffNodeSignal): Boolean {
        if (s.isPassword) return true
        val hints = s.autofillHints.map { it.lowercase().replace("-", "_") }
        if (hints.any { it in passwordAutofill || it.endsWith("password") }) return true
        // Label-only password wording counts only on an editable field, so a
        // "Forgot password?" link does not hand off by itself.
        return s.isEditable && hasAny(s.haystack(), passwordWords)
    }

    private fun isCaptchaSignal(s: HandoffNodeSignal): Boolean =
        hasAny(s.haystack(), captchaWords)

    private fun isOtpAutofill(s: HandoffNodeSignal): Boolean =
        s.autofillHints.any {
            it.lowercase().replace("-", "_") in otpAutofill ||
                it.lowercase().contains("otp")
        }

    /** 4-8 small editable boxes in one row (classic split OTP entry). */
    fun looksLikeSplitOtp(signals: List<HandoffNodeSignal>): Boolean {
        val boxes = signals.filter {
            it.isEditable && it.width in 18..150 && it.height in 24..160 &&
                (it.maxTextLength == 1 || it.maxTextLength == 2 || it.width <= 110)
        }.sortedBy { it.left }
        if (boxes.size < 4) return false
        // Same row: tops within a small band for at least 4 boxes.
        for (anchor in boxes) {
            val row = boxes.filter { kotlin.math.abs(it.top - anchor.top) <= 36 }
            if (row.size >= 4) {
                val sorted = row.sortedBy { it.left }
                val span = sorted.last().right - sorted.first().left
                if (span in 120..980) return true
            }
        }
        return false
    }

    /**
     * Detect a human-only screen. Returns null when the agent may proceed.
     *
     * [requireFocusedOrHumanSubgoal] keeps ordinary navigation working: a
     * login screen that merely SHOWS a password field (goal: tap
     * "Create account") is left to the model + SafetyGate, while a focused
     * password/OTP field, a CAPTCHA, split OTP boxes, a secure screen, or a
     * human-only active subgoal hands off immediately.
     */
    fun detect(
        signals: List<HandoffNodeSignal>,
        blackFrame: Boolean = false,
        hasUsableElements: Boolean = true,
        activeSubgoal: String = "",
        requireFocusedOrHumanSubgoal: Boolean = true
    ): HandoffDecision? {
        val subgoalRisk = subgoalRisk(activeSubgoal)
        val humanSubgoal = subgoalRisk == SubgoalRisk.HUMAN_ONLY

        if (blackFrame && !hasUsableElements) {
            return HandoffDecision(
                HandoffKind.SECURE_SCREEN, SubgoalRisk.HUMAN_ONLY,
                "এই স্ক্রিনটা নিরাপত্তার জন্য লুকানো (FLAG_SECURE) — নিজে সম্পন্ন করে ‘চালিয়ে যাও’ চাপুন।",
                "black_frame_no_elements"
            )
        }

        val captcha = signals.firstOrNull { isCaptchaSignal(it) }
        if (captcha != null && (captcha.isClickable || captcha.isEditable || humanSubgoal ||
                !requireFocusedOrHumanSubgoal)
        ) {
            return HandoffDecision(
                HandoffKind.CAPTCHA, SubgoalRisk.HUMAN_ONLY,
                "CAPTCHA যাচাই এসেছে — নিজে সম্পন্ন করে ‘চালিয়ে যাও’ চাপুন।",
                "captcha_signal"
            )
        }

        if (looksLikeSplitOtp(signals)) {
            return HandoffDecision(
                HandoffKind.OTP, SubgoalRisk.HUMAN_ONLY,
                "OTP কোডের ঘর এসেছে — নিজে কোড বসিয়ে ‘চালিয়ে যাও’ চাপুন।",
                "split_otp_boxes"
            )
        }

        val password = signals.firstOrNull { isPasswordSignal(it) }
        if (password != null && (password.isFocused || humanSubgoal ||
                !requireFocusedOrHumanSubgoal)
        ) {
            return HandoffDecision(
                HandoffKind.PASSWORD, SubgoalRisk.HUMAN_ONLY,
                "পাসওয়ার্ডের ঘর এসেছে — নিজে পাসওয়ার্ড দিয়ে ‘চালিয়ে যাও’ চাপুন।",
                if (password.isPassword) "is_password_node" else "password_autofill_or_label"
            )
        }

        val hasEditableOrButton = signals.any { it.isEditable || it.isClickable }
        val otpSignal = signals.firstOrNull { s ->
            isOtpAutofill(s) && s.isEditable ||
                (hasAny(s.haystack(), otpStrongWords) &&
                    (s.isEditable || s.isClickable || hasEditableOrButton)) ||
                (hasAny(s.haystack(), otpSoftWords) && (s.isEditable || s.isClickable))
        }
        // Strong OTP wording + an editable/button context is specific enough
        // to hand off even before the field gains focus (unlike a password
        // field sitting on a general login screen).
        if (otpSignal != null) {
            return HandoffDecision(
                HandoffKind.OTP, SubgoalRisk.HUMAN_ONLY,
                "যাচাই কোডের ঘর এসেছে — নিজে কোড বসিয়ে ‘চালিয়ে যাও’ চাপুন।",
                if (isOtpAutofill(otpSignal)) "otp_autofill_hint" else "otp_wording_with_context"
            )
        }
        return null
    }

    /** Classify a subgoal's risk before it is attempted. */
    fun subgoalRisk(subgoal: String): SubgoalRisk {
        val low = subgoal.lowercase()
        if (low.isBlank()) return SubgoalRisk.NONE
        val humanOnly = listOf(
            "otp", "captcha", "pin code", "enter pin",
            "biometric", "fingerprint", "face id",
            "ওটিপি", "ক্যাপচা", "পিন দিন", "পিন বসান", "পিন বসাও",
            "যাচাই কোড", "ভেরিফিকেশন কোড"
        )
        if (hasAny(low, humanOnly)) return SubgoalRisk.HUMAN_ONLY
        // Bare "password"/"pin"/"code" only when paired with an entry verb
        // (avoid "forgot password" / "pin the post" / "promo code" traps).
        val entryVerb = listOf(
            "enter", "entered", "type", "typing", "input", "fill",
            "দিন", "লিখুন", "লিখো", "বসান", "বসাও", "টাইপ"
        )
        if (hasAny(low, passwordWords) &&
            (hasAny(low, entryVerb) || containsWord(low, "login") || "লগইন" in low || "দিয়ে" in low || "দিয়ে" in low)
        ) {
            return SubgoalRisk.HUMAN_ONLY
        }
        if ((Regex("(?<![a-z])pin(?![a-z])").containsMatchIn(low) ||
                Regex("(?<![a-z])code(?![a-z])").containsMatchIn(low) ||
                "কোড" in low) && hasAny(low, entryVerb)
        ) {
            return SubgoalRisk.HUMAN_ONLY
        }
        val confirm = listOf(
            "pay", "payment", "buy", "purchase", "checkout", "transfer",
            "send money", "delete", "uninstall", "place order", "confirm order",
            "টাকা পাঠা", "পেমেন্ট", "কিনুন", "কিনে", "ডিলিট", "মুছে ফেল", "অর্ডার করুন"
        )
        if (confirm.any { w ->
                if (w.all { it.code < 128 }) {
                    Regex("(?<![a-z])" + Regex.escape(w) + "(?![a-z])").containsMatchIn(low)
                } else w in low
            }
        ) {
            return SubgoalRisk.CONFIRM_BEFORE
        }
        return SubgoalRisk.NONE
    }

    /** After a resume, do not immediately re-hand-off the identical screen. */
    fun shouldSuppress(decision: HandoffDecision, pkg: String, screenSig: String, lastSignature: String): Boolean =
        lastSignature.isNotBlank() && decision.signature(pkg, screenSig) == lastSignature
}

/**
 * Secret-free checkpoint for a handoff: goal/step/subgoal/kind/package plus a
 * sanitized history tail. Digit runs of 4+ (OTP/PIN-shaped) are masked in
 * every field before storage or prompting.
 */
data class HandoffCheckpoint(
    val goal: String,
    val step: Int,
    val subgoal: String,
    val kind: HandoffKind,
    val pkg: String,
    val historyTail: List<String>,
    val createdAtMs: Long
) {
    fun resumeNote(): String =
        "HANDOFF RESUME: the user manually completed the ${kind.name.lowercase()} step " +
            "at step $step${if (subgoal.isNotBlank()) " (subgoal: ${sanitize(subgoal).take(80)})" else ""}. " +
            "Re-observe the updated screen first; do not repeat the manual step and " +
            "never ask for or type the secret that was just entered."

    fun encode(): String {
        fun esc(s: String): String = sanitize(s)
            .replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")
        return listOf(
            kind.name, step.toString(), createdAtMs.toString(),
            esc(pkg), esc(goal), esc(subgoal)
        ).joinToString("\t") +
            historyTail.takeLast(6).joinToString("") { "\n" + esc(it.take(220)) }
    }

    companion object {
        fun sanitize(raw: String): String = SecretMasker.mask(raw)

        fun create(
            goal: String,
            step: Int,
            subgoal: String,
            kind: HandoffKind,
            pkg: String,
            history: List<String>,
            nowMs: Long
        ): HandoffCheckpoint = HandoffCheckpoint(
            goal = sanitize(goal).take(300),
            step = step,
            subgoal = sanitize(subgoal).take(160),
            kind = kind,
            pkg = pkg.take(120),
            historyTail = history.takeLast(6).map { sanitize(it).take(220) },
            createdAtMs = nowMs
        )

        fun decode(raw: String?): HandoffCheckpoint? {
            if (raw.isNullOrBlank()) return null
            fun unesc(s: String): String {
                val out = StringBuilder()
                var i = 0
                while (i < s.length) {
                    if (s[i] == '\\' && i + 1 < s.length) {
                        when (s[i + 1]) {
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            '\\' -> out.append('\\')
                            else -> { out.append(s[i]); out.append(s[i + 1]) }
                        }
                        i += 2
                    } else { out.append(s[i]); i++ }
                }
                return out.toString()
            }
            val lines = raw.split("\n")
            val head = lines.first().split("\t", limit = 6)
            if (head.size < 6) return null
            val kind = try {
                HandoffKind.valueOf(head[0])
            } catch (_: Exception) {
                return null
            }
            return HandoffCheckpoint(
                goal = unesc(head[4]),
                step = head[1].toIntOrNull() ?: 1,
                subgoal = unesc(head[5]),
                kind = kind,
                pkg = unesc(head[3]),
                historyTail = lines.drop(1).map { unesc(it) }.filter { it.isNotBlank() },
                createdAtMs = head[2].toLongOrNull() ?: 0L
            )
        }
    }
}
