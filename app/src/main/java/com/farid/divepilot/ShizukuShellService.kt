package com.farid.divepilot

import java.io.File
import kotlin.system.exitProcess

/**
 * Shizuku UserService implementation. This class is instantiated by Shizuku
 * in ITS process (shell uid 2000 via ADB/wireless debugging, or root uid 0),
 * not in the DivePilot app process — so it must stay free of Android UI /
 * Context assumptions and only use plain Java/Kotlin + ProcessBuilder.
 *
 * Defense in depth: even though the app side builds argv through
 * [ShellPolicy], every call is re-validated here inside the privileged
 * process. There is deliberately no `sh -c` path.
 *
 * R8: kept by proguard-rules.pro (class name is the UserService component).
 */
class ShizukuShellService : IShizukuShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun tap(xPx: Int, yPx: Int): Boolean {
        val argv = ShellPolicy.tapArgv(xPx, yPx) ?: return false
        return runArgv(argv, 4000L).first == 0
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val argv = ShellPolicy.swipeArgv(x1, y1, x2, y2, durationMs) ?: return false
        return runArgv(argv, 6000L).first == 0
    }

    override fun keyEvent(keyCode: Int): Boolean {
        val argv = ShellPolicy.keyArgv(keyCode) ?: return false
        return runArgv(argv, 4000L).first == 0
    }

    override fun text(encodedAscii: String?): Boolean {
        val clean = encodedAscii ?: return false
        // Re-validate the exact encoded form; raw/unencoded text is refused.
        val argv = listOf("input", "text", clean)
        if (!ShellPolicy.validate(argv).allowed) return false
        return runArgv(argv, 6000L).first == 0
    }

    override fun exec(argv: Array<out String>?, timeoutMs: Long): String {
        val list = argv?.toList().orEmpty()
        val verdict = ShellPolicy.validate(list)
        if (!verdict.allowed) return "-1\nblocked:${verdict.reason}"
        // Only the fixed UI-dump file may return a large payload (the
        // hierarchy XML); every other command stays tightly capped.
        val cap = if (list == DevPower.uiDumpCatArgv()) {
            MAX_DUMP_CHARS
        } else {
            MAX_OUTPUT_CHARS
        }
        val (code, output) = runArgv(list, timeoutMs.coerceIn(500L, 15000L), cap)
        return "$code\n$output"
    }

    private fun runArgv(
        argv: List<String>,
        timeoutMs: Long,
        maxOutputChars: Int = MAX_OUTPUT_CHARS
    ): Pair<Int, String> {
        if (!ShellPolicy.validate(argv).allowed) return -1 to "blocked"
        return try {
            val process = ProcessBuilder(argv)
                .directory(File("/"))
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val reader = Thread {
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            synchronized(output) {
                                if (output.length < maxOutputChars) {
                                    output.append(line).append('\n')
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }

            // Process.waitFor(timeout, unit) and destroyForcibly() require
            // API 26+, while DivePilot supports API 24. Poll exitValue()
            // instead so the privileged service also works on older phones.
            val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1L)
            var exitCode: Int? = null
            while (exitCode == null) {
                exitCode = try {
                    process.exitValue()
                } catch (_: IllegalThreadStateException) {
                    null
                }
                if (exitCode == null) {
                    if (System.currentTimeMillis() >= deadlineMs) {
                        process.destroy()
                        reader.join(500L)
                        return -2 to "timeout"
                    }
                    Thread.sleep(10L)
                }
            }
            reader.join(500L)
            val captured = synchronized(output) { output.toString() }
            exitCode to captured.take(maxOutputChars)
        } catch (e: Exception) {
            -3 to (e.message ?: "exec_failed").take(200)
        }
    }

    private companion object {
        const val MAX_OUTPUT_CHARS = 8000

        // Hierarchy XML for a dense screen; still well under the Binder
        // transaction limit for the returned String.
        const val MAX_DUMP_CHARS = 262_144
    }
}
