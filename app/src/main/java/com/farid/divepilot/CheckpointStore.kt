package com.farid.divepilot

import android.content.Context

data class TaskCheckpoint(
    val goal: String,
    val nextStep: Int,
    val history: List<String>,
    val updatedAtMs: Long,
    val state: String // running | paused
)

/** Pure encode/decode (unit-testable, no Android/org.json). */
object CheckpointCodec {
    private fun esc(s: String): String = s
        .replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")

    private fun unesc(s: String): String {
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

    fun encode(cp: TaskCheckpoint): String = buildString {
        // Stored goal/history are secret-masked: a typed OTP/PIN/password or
        // key-shaped token must never persist in SharedPreferences or be
        // resent to a model on resume. (Resume re-observes the screen; it
        // never needs the secret value.)
        append(cp.nextStep).append('\t').append(cp.updatedAtMs).append('\t')
            .append(esc(cp.state)).append('\t')
            .append(esc(SecretMasker.mask(cp.goal)))
        for (line in cp.history.takeLast(40)) {
            append('\n').append(esc(SecretMasker.mask(line).take(300)))
        }
    }

    fun decode(raw: String?): TaskCheckpoint? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.split("\n")
        val head = lines.first().split("\t", limit = 4)
        if (head.size < 4) return null
        val goal = unesc(head[3]).trim()
        if (goal.isBlank()) return null
        return TaskCheckpoint(
            goal = goal,
            nextStep = head[0].toIntOrNull()?.coerceAtLeast(1) ?: 1,
            history = lines.drop(1).map { unesc(it) }.filter { it.isNotBlank() },
            updatedAtMs = head[1].toLongOrNull() ?: 0L,
            state = unesc(head[2]).ifBlank { "paused" }
        )
    }
}

/**
 * Survives process death / app kill so an interrupted long task can resume
 * from its last completed step instead of starting over. Only secret-masked
 * goal + step history text is stored — never screenshots, and
 * [SecretMasker] strips OTP/PIN/password/key-shaped values on encode.
 */
class CheckpointStore(context: Context) {
    private val prefs = context.getSharedPreferences("divepilot_checkpoint", Context.MODE_PRIVATE)

    fun save(cp: TaskCheckpoint) {
        prefs.edit().putString(KEY, CheckpointCodec.encode(cp)).apply()
    }

    fun load(): TaskCheckpoint? = CheckpointCodec.decode(prefs.getString(KEY, null))

    fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private companion object { const val KEY = "task" }
}
