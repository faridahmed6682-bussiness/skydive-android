package com.farid.divepilot

/**
 * Central secret masking for anything that is stored (checkpoint), resent
 * to a model (history prompt), logged, spoken, or shown in a notification.
 *
 * One implementation so checkpoint/history/handoff/schedule surfaces cannot
 * drift apart: labelled secret values (otp/pin/password/code ...), bare
 * 4+ digit runs (OTP/PIN/card-shaped), split digit groups ("482 913",
 * "4 8 2 9"), alpha-only labelled secrets ("notes password hunter"),
 * bearer tokens, Bengali-digit secrets (০-৯: "ওটিপি ৪৮২৯১৩", bare
 * "৪৮২ ৯১৩"), and key-shaped tokens (sk-…, AIza…, ghp_…, long
 * hex/base64/alpha blobs) are all masked. Ordinary words and Bengali text
 * pass through; a few prose followers ("password field", "code review")
 * are exempt so routine UI talk stays readable.
 */
object SecretMasker {
    const val MASK = "••••"

    // Strong labels: the following value is a secret even when it is
    // alpha-only and separated by a bare space ("password hunter").
    private val strongLabels = setOf(
        "otp", "password", "passcode", "passwd", "pwd", "secret", "token"
    )
    // Prose followers that are not secret values.
    private val proseFollowers = setOf(
        "field", "fields", "manager", "reset", "screen", "page", "input",
        "box", "button", "change", "recovery", "policy", "strength",
        "visible", "hidden", "required", "incorrect", "wrong", "expired",
        "login", "review", "the", "this", "that", "your", "please", "enter",
        "type", "tap", "click", "is", "was", "for", "and", "with", "from",
        // Bengali prose followers after পাসওয়ার্ড/কোড ("পাসওয়ার্ড ফিল্ডে")।
        "ফিল্ড", "ফিল্ডে", "স্ক্রিন", "বক্স", "বাটন", "ভুল", "দাও", "লিখো",
        "লিখুন", "বসাও", "চাপো", "দিন"
    )

    // label + separator + value (digits or word). The value may carry
    // split digit groups ("otp 482 913") via the continuation below.
    // Separator may combine a copula AND punctuation: "password is:
    // hunter2" / "password is = hunter2" must not leak by falling
    // between the "is" branch and the ":" branch. "is" only counts as a
    // separator when followed by space/:/= ("password island" is prose).
    // Digit classes include Bengali digits ০-৯ (U+09E6..U+09EF): Java's
    // \d is ASCII-only, so a Bengali OTP otherwise sailed through.
    private val labelledRe = Regex(
        """(?i)\b(otp|pin|password|passcode|passwd|pwd|code|token|secret|api[-\s]?key)""" +
            """(\s*(?:is(?=[\s:=])\s*)?[:=\-–]?\s*)""" +
            """([A-Za-z0-9০-৯][A-Za-z0-9০-৯._\-]{2,}(?:[ -][0-9০-৯]{1,4})*)""" +
            """|(ওটিপি|পাসওয়ার্ড|পাসওয়ার্ড|কোড)""" +
            """(\s*(?:হলো(?=[\s:=])\s*)?[:=\-–]?\s*)""" +
            """([0-9০-৯A-Za-zঀ-৿]{3,}(?:[ -][0-9০-৯]{1,4})*)"""
    )
    private val bearerRe = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]+""")
    private val keyShapeRe = Regex(
        """\b(?:sk-[A-Za-z0-9_\-]{8,}|AIza[A-Za-z0-9_\-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}""" +
            """|github_pat_[A-Za-z0-9_]{8,}|xox[baprs]-[A-Za-z0-9\-]{8,})"""
    )
    // Long hex (32+), long mixed base64-ish blob (40+ digit+letter), or a
    // long alpha-only blob (40+ letters: an alpha secret/token shape).
    private val hexBlobRe = Regex("""\b[0-9a-fA-F]{32,}\b""")
    private val longBlobRe = Regex("""\b(?=[A-Za-z0-9_\-]*\d)(?=[A-Za-z0-9_\-]*[A-Za-z])[A-Za-z0-9_\-]{40,}\b""")
    private val alphaBlobRe = Regex("""\b[A-Za-z]{40,}\b""")
    // Split digit groups: "482 913", "12-34-56", "4 8 2 9 1 3". Total
    // digits >= 4 (checked in code); dates/coordinate pairs masking is
    // acceptable, an OTP leaking is not.
    // No \b here: Bengali digits are not ASCII word chars, so \b would
    // never anchor next to them. Lookarounds on the digit class itself
    // keep a longer run from being matched in pieces.
    private val splitDigitRe = Regex(
        """(?<![0-9০-৯])[0-9০-৯]{1,4}(?:[ -][0-9০-৯]{1,4})+(?![0-9০-৯])"""
    )
    private val digitRunRe = Regex("""[0-9০-৯]{4,}""")

    fun mask(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = bearerRe.replace(raw) { "Bearer $MASK" }
        out = keyShapeRe.replace(out) { MASK }
        out = labelledRe.replace(out) { m ->
            val english = m.groupValues[1].isNotEmpty()
            val label = if (english) m.groupValues[1] else m.groupValues[4]
            val sep = if (english) m.groupValues[2] else m.groupValues[5]
            val value = if (english) m.groupValues[3] else m.groupValues[6]
            val explicitSep = sep.any { it == ':' || it == '=' } ||
                sep.contains("is", ignoreCase = true) || sep.contains("হলো")
            val firstWord = value.substringBefore(' ').substringBefore('-')
                .lowercase()
            val hasDigit = value.any { it.isDigit() }
            val strong = !english ||
                label.lowercase().replace("-", "").replace(" ", "") in strongLabels ||
                label.lowercase().startsWith("api")
            val prose = !hasDigit && !explicitSep && firstWord in proseFollowers
            // Weak labels (code/pin) with a bare space: mask digit-bearing
            // values and long alpha values, keep short prose ("code review"
            // is exempt above, "pin the post" by length).
            val weakAlpha = !strong && !hasDigit && !explicitSep &&
                firstWord.length < 6
            if (prose || weakAlpha) m.value else "$label$sep$MASK"
        }
        out = splitDigitRe.replace(out) { m ->
            if (m.value.count { it.isDigit() } >= 4) MASK else m.value
        }
        out = hexBlobRe.replace(out) { MASK }
        out = longBlobRe.replace(out) { MASK }
        out = alphaBlobRe.replace(out) { MASK }
        out = digitRunRe.replace(out) { MASK }
        return out
    }

    /** Mask + truncate for notifications/logs (goal text is private). */
    fun maskShort(raw: String, maxChars: Int = 48): String =
        mask(raw.trim().replace(Regex("\\s+"), " ")).take(maxChars)
}
