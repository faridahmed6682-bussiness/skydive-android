package com.farid.divepilot

/**
 * Structured, allowlisted shell tools — NOT a general Linux shell.
 *
 * Re-Seek verdict applied here: the agent never gets `sh -c <anything>`.
 * Every privileged execution is an argv array (no shell interpretation)
 * whose program + subcommand + argument shapes are on a deny-default
 * allowlist: input injection (tap/swipe/key/text), read-only toybox
 * inspection, ONE exact UI-tree dump to a fixed tmp file (+ exact
 * cat/rm of that same file), and task-scoped Developer-Options writes
 * for exactly the three global animation-scale keys (bounded values,
 * see [DevPower]) so a task can run animation-free and restore the
 * user's original values afterwards. Stay-awake is a wake lock in the
 * app, not a setting: stay_on_while_plugged_in does nothing unplugged.
 * Destructive or
 * privilege-changing commands (rm, pm install/uninstall/clear, any other
 * settings put/delete, svc, reboot, kill, chmod, su…) are rejected even
 * if a model asks for them.
 */

data class ShellVerdict(val allowed: Boolean, val reason: String)

object ShellPolicy {
    const val MAX_ARGV = 8
    const val MAX_ARG_LEN = 240
    const val MAX_COORD_PX = 10000

    /** Keyevents the agent may inject (Android KeyEvent codes). */
    val allowedKeyCodes: Set<Int> = setOf(
        3,   // HOME
        4,   // BACK
        24, 25, // VOLUME_UP / DOWN
        26,  // POWER (wake/sleep toggle only via keyevent)
        61,  // TAB
        62,  // SPACE
        66,  // ENTER
        67,  // DEL (backspace)
        82,  // MENU
        111, // ESCAPE
        122, 123, // MOVE_HOME / MOVE_END
        187, // APP_SWITCH (recents)
        224, // WAKEUP
        223  // SLEEP
    )

    // EXACT argv shapes only. A program+subcommand prefix is not enough:
    // `dumpsys battery unplug|reset|set ...` mutates battery state and
    // `cmd activity stack remove|move-task ...` mutates the task stack,
    // so no free-form trailing argument is ever accepted for dumpsys/cmd.
    private val readOnlyPrograms: Map<String, Set<String>> = mapOf(
        "wm" to setOf("size", "density"),
        "getprop" to setOf(
            "ro.build.version.release", "ro.build.version.sdk",
            "ro.product.model", "ro.product.manufacturer"
        ),
        "pm" to setOf("list"),
        "dumpsys" to setOf("activity", "window", "power", "battery"),
        "cmd" to setOf("package", "activity", "window"),
        "date" to setOf(""),
        "id" to setOf(""),
        "uname" to setOf("-a", "-r", "-m", ""),
        "df" to setOf("-h", ""),
        "uptime" to setOf("")
    )

    private val sensitiveSettingsKeys = setOf(
        "android_id", "bluetooth_name", "wifi_ap_ssid", "device_name",
        "lock_screen_owner_info", "advertising_id", "serial", "imei",
        "phone_number", "subscriber_id", "sim_serial_number"
    )

    private val bannedPrograms = setOf(
        "sh", "bash", "su", "rm", "mv", "cp", "dd", "chmod", "chown", "kill",
        "killall", "reboot", "mount", "umount", "iptables", "svc", "setprop",
        "appops", "monkey", "am", "content", "sqlite3", "curl", "wget", "nc",
        "toybox", "busybox", "rmdir", "mkdir", "touch", "ln", "insmod"
    )

    private fun hasShellMeta(arg: String): Boolean =
        arg.any { it in ";|&><`\$\\\n\r\u0000" } || arg.contains("$(") || arg.contains("..")

    private fun isBoundedInt(arg: String, min: Int, max: Int): Boolean {
        val v = arg.toIntOrNull() ?: return false
        return v in min..max && arg == v.toString()
    }

    /** Validate an argv array against the allowlist. Deny by default. */
    fun validate(argv: List<String>): ShellVerdict {
        if (argv.isEmpty() || argv.size > MAX_ARGV) {
            return ShellVerdict(false, "argv_size")
        }
        if (argv.any { it.length > MAX_ARG_LEN || hasShellMeta(it) }) {
            return ShellVerdict(false, "arg_shape")
        }
        val program = argv[0].substringAfterLast('/')
        if (program != argv[0]) return ShellVerdict(false, "program_path")
        // UI-dump exact shapes first: `rm` is otherwise banned, and only
        // the one fixed tmp-file argv below may ever run it.
        if (program == "uiautomator" || program == "cat" || program == "rm") {
            // Exact shapes only, one fixed tmp file: Shizuku has no tty
            // for `dump /dev/tty`, and a free path argument would let the
            // privileged process write/read/delete anywhere shell can.
            // rm of the fixed file runs BEFORE each dump so a failed
            // dump can never leave a stale tree that looks valid.
            val ok = argv == DevPower.uiDumpArgv() ||
                argv == DevPower.uiDumpCatArgv() ||
                argv == DevPower.uiDumpRmArgv()
            return if (ok) ShellVerdict(true, "ui_dump:$program")
            else ShellVerdict(false, "ui_dump_shape:$program")
        }
        if (program in bannedPrograms) return ShellVerdict(false, "banned:$program")
        if (program == "input") return validateInput(argv)
        if (program == "settings") return validateSettings(argv)

        val allowedSubs = readOnlyPrograms[program]
            ?: return ShellVerdict(false, "not_allowlisted:$program")
        val sub = argv.getOrNull(1).orEmpty()
        if (sub !in allowedSubs) return ShellVerdict(false, "subcommand:$program $sub")
        // Extra argument shapes per read-only tool.
        val rest = argv.drop(2)
        val ok = when (program) {
            "pm" -> rest.isEmpty() || rest == listOf("packages") ||
                (rest.size == 2 && rest[0] == "packages" &&
                    rest[1].matches(Regex("[a-zA-Z][a-zA-Z0-9_.]*")))
            // dumpsys takes NO trailing args at all: battery/activity/power
            // services interpret them as mutating commands (unplug, reset,
            // set level, ...), never as read filters we need.
            "dumpsys" -> rest.isEmpty()
            "cmd" -> when (sub) {
                // Only exact read shapes; no flags (a leading '-' arg could
                // smuggle options like --user), one package/activity token.
                "package" -> (rest.size == 1 && rest[0] == "list") ||
                    (rest.size == 2 &&
                        rest[0] in setOf("resolve-activity", "query-activities") &&
                        rest[1].matches(Regex("[a-zA-Z0-9_.]+(/[a-zA-Z0-9_.]+)?")))
                // `cmd activity stack` alone lists; any further token
                // (remove, move-task, resize...) is a mutation. Likewise
                // get-current-user takes no argument.
                "activity" -> rest == listOf("get-current-user") ||
                    rest == listOf("stack", "list")
                "window" -> rest.size == 1 && rest[0] in setOf("displays", "windows")
                else -> false
            }
            "wm" -> rest.isEmpty()
            "getprop" -> rest.isEmpty()
            else -> rest.isEmpty()
        }
        return if (ok) ShellVerdict(true, "read_only:$program")
        else ShellVerdict(false, "arg_shape:$program")
    }

    private fun validateInput(argv: List<String>): ShellVerdict {
        val sub = argv.getOrNull(1) ?: return ShellVerdict(false, "input_subcommand")
        val args = argv.drop(2)
        val ok = when (sub) {
            "tap" -> args.size == 2 && args.all { isBoundedInt(it, 0, MAX_COORD_PX) }
            "swipe" -> (args.size == 4 || args.size == 5) &&
                args.take(4).all { isBoundedInt(it, 0, MAX_COORD_PX) } &&
                (args.size == 4 || isBoundedInt(args[4], 50, 3000))
            "draganddrop" -> args.size == 5 &&
                args.take(4).all { isBoundedInt(it, 0, MAX_COORD_PX) } &&
                isBoundedInt(args[4], 50, 3000)
            "keyevent" -> args.size == 1 &&
                (args[0].toIntOrNull() in allowedKeyCodes)
            // Encoded form: spaces already %s; any other '%' escape is
            // refused, and decoding must round-trip through the encoder.
            "text" -> args.size == 1 && isEncodedInputText(args[0])
            "roll" -> args.size == 2 && args.all { isBoundedInt(it, -2000, 2000) }
            else -> false
        }
        return if (ok) ShellVerdict(true, "input:$sub")
        else ShellVerdict(false, "input_shape:$sub")
    }

    /**
     * settings: read is broad-but-privacy-filtered; write is exactly the
     * three global animation scales with a bounded numeric value, and
     * delete is exactly those keys (restoring an originally-unset key).
     * Every other namespace/key/value shape is refused — a model can
     * never reach android_id, screen_off_timeout, adb_enabled, etc.
     */
    private fun validateSettings(argv: List<String>): ShellVerdict {
        val sub = argv.getOrNull(1) ?: return ShellVerdict(false, "settings_subcommand")
        val rest = argv.drop(2)
        val ok = when (sub) {
            // Identifier/privacy keys are never readable through the
            // privileged path (android_id is a stable device identifier;
            // bluetooth/wifi names identify the owner).
            "get" -> rest.size == 2 &&
                rest[0] in setOf("system", "secure", "global") &&
                rest[1].matches(Regex("[a-z0-9_]+")) &&
                rest[1] !in sensitiveSettingsKeys
            "put" -> rest.size == 3 &&
                rest[0] == "global" &&
                rest[1] in DevPower.ANIMATION_KEYS &&
                DevPower.isValidAnimationScale(rest[2])
            "delete" -> rest.size == 2 &&
                rest[0] == "global" &&
                rest[1] in DevPower.ANIMATION_KEYS
            else -> false
        }
        return if (ok) ShellVerdict(true, "settings:$sub")
        else ShellVerdict(false, "settings_shape:$sub")
    }

    // --- Structured builders (the only way the engine builds argv) ---

    fun tapArgv(xPx: Int, yPx: Int): List<String>? =
        if (xPx in 0..MAX_COORD_PX && yPx in 0..MAX_COORD_PX) {
            listOf("input", "tap", xPx.toString(), yPx.toString())
        } else null

    fun swipeArgv(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 350): List<String>? =
        if (listOf(x1, y1, x2, y2).all { it in 0..MAX_COORD_PX }) {
            listOf(
                "input", "swipe", x1.toString(), y1.toString(),
                x2.toString(), y2.toString(), durationMs.coerceIn(50, 3000).toString()
            )
        } else null

    fun longPressArgv(xPx: Int, yPx: Int, durationMs: Int = 650): List<String>? =
        swipeArgv(xPx, yPx, xPx, yPx, durationMs)

    fun keyArgv(keyCode: Int): List<String>? =
        if (keyCode in allowedKeyCodes) listOf("input", "keyevent", keyCode.toString())
        else null

    /**
     * `input text` encoding: ASCII only. Bengali (and any non-ASCII) text
     * must go through the accessibility/IME path, which handles Unicode
     * correctly — shell input mangles it. Spaces become %s per Android's
     * input command; shell metacharacters are refused, not escaped-and-hoped.
     */
    fun encodeInputText(text: String): String? {
        if (text.isEmpty() || text.length > 200) return null
        if (text.any { it.code < 32 || it.code > 126 }) return null
        // '%' is refused outright: a literal "%s" in user text would be
        // decoded by `input text` into a space, silently changing what
        // gets typed (and "%" escapes are how that command encodes).
        if (text.any { it in ";|&><`\$\\\"'(){}[]!#*?~%" }) return null
        return text.replace(" ", "%s")
    }

    fun textArgv(text: String): List<String>? =
        encodeInputText(text)?.let { listOf("input", "text", it) }

    /** True only for text already in `input text` encoded form. */
    fun isEncodedInputText(encoded: String): Boolean {
        if (encoded.isEmpty() || encoded.length > 240) return false
        var i = 0
        while (i < encoded.length) {
            if (encoded[i] == '%') {
                if (i + 1 >= encoded.length || encoded[i + 1] != 's') return false
                i += 2
            } else i++
        }
        val decoded = encoded.replace("%s", " ")
        return encodeInputText(decoded) == encoded
    }
}

enum class ShizukuGateDecision { ALLOW, NEED_APPROVAL, HANDOFF }

/**
 * Shizuku must never bypass the existing gates. The engine only uses the
 * Shizuku path for ALLOW actions; NEED_APPROVAL / HANDOFF actions fall back
 * to the accessibility path, where the approval card / takeover already ran
 * (or blocks typing into a password field).
 */
object ShizukuGate {
    // Actions that can submit/confirm, not just tap: Enter submits forms
    // (payment/OTP), swipe/scroll can be swipe-to-pay / pull-to-confirm.
    private val confirmableActions = setOf(
        "tap", "long_press", "type", "enter", "swipe",
        "scroll_down", "scroll_up", "scroll_left", "scroll_right",
        // Navigation can abandon/confirm a payment or OTP flow just as
        // surely as a tap; on a sensitive goal it gates the same way.
        "back", "home", "recents"
    )

    private fun maxRisk(a: SubgoalRisk, b: SubgoalRisk): SubgoalRisk =
        if (a.ordinal >= b.ordinal) a else b

    fun decide(
        action: AgentAction,
        goal: String,
        targetText: String = "",
        approveEveryTap: Boolean = false,
        focusedPassword: Boolean = false
    ): ShizukuGateDecision {
        if (focusedPassword && action.action in setOf("type", "enter")) {
            return ShizukuGateDecision.HANDOFF
        }
        // Risk comes from the USER GOAL first: a model-written subgoal must
        // never launder a payment/OTP goal into a benign-looking step.
        // Subgoal and target label can only raise the risk, never lower it.
        var risk = HandoffDetector.subgoalRisk(goal)
        risk = maxRisk(risk, HandoffDetector.subgoalRisk(action.subgoal))
        risk = maxRisk(risk, HandoffDetector.subgoalRisk(targetText))
        if (risk == SubgoalRisk.HUMAN_ONLY && action.action in confirmableActions) {
            return ShizukuGateDecision.HANDOFF
        }
        if (action.sensitive) return ShizukuGateDecision.NEED_APPROVAL
        if (approveEveryTap && action.action in confirmableActions) {
            return ShizukuGateDecision.NEED_APPROVAL
        }
        if (SafetyGate.needsApproval(action, goal, targetText)) {
            return ShizukuGateDecision.NEED_APPROVAL
        }
        // SafetyGate gates enter/scroll/swipe on a sensitive goal; for
        // the privileged path a broader confirm-risk goal (handoff
        // detector) still gates them too.
        if (risk == SubgoalRisk.CONFIRM_BEFORE && action.action in confirmableActions) {
            return ShizukuGateDecision.NEED_APPROVAL
        }
        return ShizukuGateDecision.ALLOW
    }
}
