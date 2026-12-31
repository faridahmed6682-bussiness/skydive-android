package com.farid.divepilot

/**
 * Developer-Options power, pure logic (no Android types, unit-testable).
 *
 * What a task gets, and only for the task's duration:
 *  - Animation scales forced to 0 via Shizuku shell (window / transition /
 *    animator), originals snapshotted first and restored after — a
 *    still, deterministic screen makes settle/verification exact instead
 *    of chasing moving targets. Restore is exact: a value that was set
 *    goes back verbatim; a value that was unset is deleted, not
 *    rewritten to a guessed default.
 *  - UI tree-first fallback: when the accessibility tree is sparse
 *    (some apps expose almost nothing to it), one `uiautomator dump`
 *    through Shizuku is parsed into the same [ScreenElement] shape the
 *    loop already consumes. Password node text is never carried over.
 *  - Stay-awake and read-back verification live in [DevPowerGuard]
 *    (wake lock + Settings.Global read-back; the
 *    stay_on_while_plugged_in setting does nothing unplugged).
 *
 * Every argv here is exact-shape and re-validated by [ShellPolicy] in
 * both the app and the privileged Shizuku process.
 */
object DevPower {
    val ANIMATION_KEYS: List<String> = listOf(
        "window_animation_scale",
        "transition_animation_scale",
        "animator_duration_scale"
    )

    /** Fixed dump file: the only path cat/rm/uiautomator may ever touch. */
    const val UI_DUMP_PATH = "/data/local/tmp/divepilot_ui.xml"

    /** Dump is slow (idle-wait floor ~1s): sparse tree only, rate-capped. */
    const val DUMP_SPARSE_BELOW = 4
    const val DUMP_COOLDOWN_MS = 15_000L
    const val DUMP_MAX_PER_TASK = 3
    const val DUMP_MAX_ELEMENTS = 180

    fun settingsPutArgv(key: String, value: String): List<String>? =
        if (key in ANIMATION_KEYS && isValidAnimationScale(value)) {
            listOf("settings", "put", "global", key, value)
        } else {
            null
        }

    fun settingsDeleteArgv(key: String): List<String>? =
        if (key in ANIMATION_KEYS) listOf("settings", "delete", "global", key) else null

    fun uiDumpArgv(): List<String> = listOf("uiautomator", "dump", UI_DUMP_PATH)
    fun uiDumpCatArgv(): List<String> = listOf("cat", UI_DUMP_PATH)
    fun uiDumpRmArgv(): List<String> = listOf("rm", UI_DUMP_PATH)

    /**
     * Animation scale value: ONLY the canonical Developer-options set
     * (audit-hardened). No sign, exponent, leading zeros or free floats:
     * a custom original like 0.25 fails closed (animation-off is
     * skipped for that task) rather than being restored to a wrong
     * value, and nothing can write a UI-freezing custom scale.
     */
    val ANIMATION_SCALE_VALUES: Set<String> = setOf(
        "0", "0.0", "0.5", "1", "1.0", "1.5", "2", "2.0", "5", "5.0", "10", "10.0"
    )

    fun isValidAnimationScale(value: String): Boolean =
        value in ANIMATION_SCALE_VALUES

    /** Numeric equality for read-back: "0", "0.0" and "0.00" are all off. */
    fun isAnimationOff(value: String?): Boolean {
        val v = value?.trim()?.toDoubleOrNull() ?: return false
        return v == 0.0
    }

    /**
     * Originals snapshot encode/decode for durable storage (crash-safe
     * restore). One line per key: `key=value`, or `key=` when the key
     * was unset (null). Values are validated scales, so no escaping.
     */
    fun encodeOriginals(originals: Map<String, String?>): String =
        ANIMATION_KEYS.joinToString("\n") { key -> "$key=${originals[key].orEmpty()}" }

    fun decodeOriginals(raw: String?): Map<String, String?>? {
        if (raw.isNullOrBlank()) return null
        val out = LinkedHashMap<String, String?>()
        for (line in raw.lines()) {
            val eq = line.indexOf('=')
            if (eq <= 0) return null
            val key = line.substring(0, eq)
            if (key !in ANIMATION_KEYS) return null
            val value = line.substring(eq + 1)
            out[key] = when {
                value.isEmpty() -> null
                isValidAnimationScale(value) -> value
                else -> return null
            }
        }
        return if (out.keys.containsAll(ANIMATION_KEYS)) out else null
    }

    /** Exact restore argv for one key: unset -> delete, set -> put back. */
    fun restoreArgv(key: String, original: String?): List<String>? =
        if (original == null) settingsDeleteArgv(key) else settingsPutArgv(key, original)

    /**
     * Dump fallback gate: only a sparse accessibility tree earns a dump,
     * never more than [DUMP_MAX_PER_TASK] per task, never twice inside
     * the cooldown, and never a repeat for the same package back-to-back
     * (a canvas/WebView screen stays sparse; re-dumping it only burns
     * seconds). Screenshot/vision remains the next fallback.
     */
    fun shouldDumpTree(
        elementCount: Int,
        nowMs: Long,
        lastDumpMs: Long,
        dumpsThisTask: Int,
        pkg: String,
        lastDumpPkg: String
    ): Boolean {
        if (elementCount >= DUMP_SPARSE_BELOW) return false
        if (dumpsThisTask >= DUMP_MAX_PER_TASK) return false
        if (lastDumpMs > 0L && nowMs - lastDumpMs < DUMP_COOLDOWN_MS) return false
        if (pkg.isNotBlank() && pkg == lastDumpPkg && dumpsThisTask > 0) return false
        return true
    }

    /** Shizuku exec returns "exitCode\noutput"; split + success check. */
    fun execBody(raw: String?): String? {
        if (raw == null) return null
        val nl = raw.indexOf('\n')
        if (nl < 0) return null
        val code = raw.substring(0, nl).trim().toIntOrNull() ?: return null
        return if (code == 0) raw.substring(nl + 1) else null
    }

    private val nodeTag = Regex("<node\\b([^>]*)>")
    private val attr = Regex("([a-zA-Z][a-zA-Z0-9_-]*)=\"([^\"]*)\"")
    private val boundsRe = Regex("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]")

    private fun unescapeXml(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#10;", " ")
        .replace("&#13;", " ")
        .replace("&amp;", "&")

    /**
     * Parse a uiautomator hierarchy dump into loop-ready elements.
     * Mirrors the accessibility collector's rules: input/button/text
     * kinds, normalized 0..1000 bounds, huge unlabeled containers
     * dropped, duplicates dropped, password text NEVER included (only
     * its content-description may label the field). Malformed or
     * error output (idle-state failure, stale/empty file) yields an
     * empty list — the caller keeps its previous elements.
     */
    fun parseUiDump(
        xml: String?,
        screenW: Int,
        screenH: Int,
        limit: Int = DUMP_MAX_ELEMENTS
    ): List<ScreenElement> {
        if (xml.isNullOrBlank() || screenW <= 0 || screenH <= 0) return emptyList()
        if (!xml.contains("<hierarchy")) return emptyList()
        val out = ArrayList<ScreenElement>()
        val seen = HashSet<String>()
        for (match in nodeTag.findAll(xml)) {
            if (out.size >= limit) break
            val attrs = HashMap<String, String>()
            for (a in attr.findAll(match.groupValues[1])) {
                attrs[a.groupValues[1]] = unescapeXml(a.groupValues[2])
            }
            val b = boundsRe.matchEntire(attrs["bounds"].orEmpty()) ?: continue
            val left = b.groupValues[1].toIntOrNull() ?: continue
            val top = b.groupValues[2].toIntOrNull() ?: continue
            val right = b.groupValues[3].toIntOrNull() ?: continue
            val bottom = b.groupValues[4].toIntOrNull() ?: continue
            if (right <= 0 || bottom <= 0 || left >= screenW || top >= screenH) continue
            val className = attrs["class"].orEmpty()
            val clickable = attrs["clickable"] == "true" ||
                attrs["long-clickable"] == "true"
            val editable = className.endsWith("EditText")
            val password = attrs["password"] == "true"
            val desc = attrs["content-desc"].orEmpty().trim()
            // Password values are never carried into the model, even
            // though some toolkits leak them into dump text.
            val text = if (password) "" else attrs["text"].orEmpty().trim()
            val label = SecretMasker.mask(
                (if (text.isNotBlank()) text else desc)
                    .replace(Regex("\\s+"), " ")
            ).take(110)
            val hugeContainer = (right - left) > screenW * 0.85 &&
                (bottom - top) > screenH * 0.80
            if (hugeContainer && label.isBlank()) continue
            if (!clickable && !editable && label.isBlank()) continue
            val norm = ClickPrecisionGuard.visibleNormalizedBounds(
                left, top, right, bottom, screenW, screenH
            ) ?: continue
            val resId = attrs["resource-id"].orEmpty().substringAfterLast('/')
                .takeIf { it.length in 3..32 } ?: ""
            val state = buildList {
                if (password) add("password")
                if (attrs["focused"] == "true") add("focused")
                if (attrs["checked"] == "true") add("checked")
                if (attrs["selected"] == "true") add("selected")
                if (attrs["enabled"] == "false") add("disabled")
                if (attrs["scrollable"] == "true") add("scrollable")
            }.joinToString(",")
            val kind = when {
                editable -> "input"
                clickable -> "button"
                else -> "text"
            }
            val sig = "$kind|${norm[4]}|${norm[5]}|$label|$resId"
            if (!seen.add(sig)) continue
            out.add(
                ScreenElement(
                    id = "e${out.size + 1}",
                    kind = kind,
                    label = label,
                    cx = norm[4],
                    cy = norm[5],
                    left = norm[0],
                    top = norm[1],
                    right = norm[2],
                    bottom = norm[3],
                    resId = resId,
                    state = state
                )
            )
        }
        return out
    }

    enum class VerifyVerdict { CONFIRMED, CHANGED, NO_CHANGE, UNVERIFIABLE }

    private fun elementSig(elems: List<ScreenElement>): Set<String> =
        elems.map { "${it.kind}|${it.label}|${it.state}|${it.resId}" }.toSet()

    /**
     * Deterministic expected-state verification after an action —
     * stricter than generic screen-churn detection. CONFIRMED needs a
     * concrete signal: the app changed, or the tapped target is now
     * checked/selected/focused, or the target vanished while the
     * screen changed (navigation/dialog). Identical element sets are
     * NO_CHANGE. Anything else is CHANGED (something moved, expected
     * state unproven) or UNVERIFIABLE (no tree to judge from). This
     * never hard-fails a step; it tells the loop/model exactly how
     * much proof exists.
     */
    fun verifyExpected(
        action: String,
        targetLabel: String,
        beforePkg: String,
        afterPkg: String,
        beforeElems: List<ScreenElement>,
        afterElems: List<ScreenElement>,
        comparable: Boolean = true
    ): VerifyVerdict {
        if (beforePkg.isNotBlank() && afterPkg.isNotBlank() && beforePkg != afterPkg) {
            return VerifyVerdict.CONFIRMED
        }
        // Dump-sourced before-tree vs accessibility after-tree are not
        // comparable: their asymmetry would manufacture CONFIRMED /
        // hide NO_CHANGE. Package change above is still valid proof.
        if (!comparable) return VerifyVerdict.UNVERIFIABLE
        if (afterElems.isEmpty() && beforeElems.isEmpty()) {
            return VerifyVerdict.UNVERIFIABLE
        }
        // Signature ignores bounds: a working scroll/swipe over the
        // same labels, or typing into a hint-labelled field, is not
        // NO_CHANGE. Those actions are unverifiable by signature.
        if (action in setOf(
                "scroll_down", "scroll_up", "scroll_left", "scroll_right",
                "swipe", "wait", "type", "enter"
            )
        ) {
            return VerifyVerdict.UNVERIFIABLE
        }
        val beforeSig = elementSig(beforeElems)
        val afterSig = elementSig(afterElems)
        if (beforeSig == afterSig) return VerifyVerdict.NO_CHANGE
        val target = targetLabel.trim().lowercase()
        if (target.isNotBlank() && action in setOf("tap", "long_press")) {
            val beforeTarget = beforeElems.firstOrNull {
                it.label.trim().lowercase() == target
            }
            val afterTarget = afterElems.firstOrNull {
                it.label.trim().lowercase() == target
            }
            fun marked(el: ScreenElement?): Boolean = el != null &&
                (el.state.contains("checked") ||
                    el.state.contains("selected") ||
                    el.state.contains("focused"))
            // Only a NEWLY marked target is proof; already-checked
            // before the tap proves nothing.
            if (marked(afterTarget) && !marked(beforeTarget)) {
                return VerifyVerdict.CONFIRMED
            }
            if (beforeTarget != null && afterTarget == null) {
                return VerifyVerdict.CONFIRMED
            }
        }
        return VerifyVerdict.CHANGED
    }
}
