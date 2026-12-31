package com.farid.divepilot

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.provider.Settings

/**
 * Task-scoped Developer-Options power (see [DevPower] for pure logic).
 *
 * acquire() at main-loop start, restore() in the loop's finally:
 *  - Stay-awake: SCREEN_BRIGHT wake lock for the task only. Works
 *    unplugged (unlike stay_on_while_plugged_in), needs no Shizuku,
 *    auto-releases on timeout / power-button press / restore().
 *  - Animation-off: only when Shizuku is ready. Originals are read
 *    app-side (Settings.Global is world-readable), persisted BEFORE
 *    the first write, written through the allowlisted shell argv, and
 *    verified by read-back. Any failure restores immediately and the
 *    task continues without it — never half-applied, never silent.
 *  - Crash safety: persisted originals survive process death;
 *    [recoverOnLaunch] (and acquire itself) restores them before a
 *    new snapshot could mistake forced-0 for the user's original.
 */
object DevPowerGuard {
    private const val PREFS = "devpower"
    private const val KEY_ORIGINALS = "animation_originals"
    private const val WAKE_LOCK_TIMEOUT_MS = 60L * 60L * 1000L

    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var acquired = false
    @Volatile private var animationApplied = false

    // Serializes acquire/restore/recover: the launch-recovery thread
    // must never restore over a just-started task's snapshot.
    private val lock = Any()

    private fun readGlobal(context: Context, key: String): String? = try {
        Settings.Global.getString(context.contentResolver, key)
            ?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    } catch (_: Exception) {
        null
    }

    private fun pendingOriginals(context: Context): Map<String, String?>? = try {
        DevPower.decodeOriginals(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ORIGINALS, null)
        )
    } catch (_: Exception) {
        null
    }

    @SuppressLint("ApplySharedPref")
    private fun persistOriginals(
        context: Context,
        originals: Map<String, String?>?
    ): Boolean = try {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (originals == null) editor.remove(KEY_ORIGINALS)
        else editor.putString(KEY_ORIGINALS, DevPower.encodeOriginals(originals))
        // commit(), not apply(): this must be durable before the
        // first settings write, or a crash loses the way back.
        editor.commit()
    } catch (_: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock(context: Context) {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "DivePilot:devpower"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    /**
     * Restore persisted originals. Returns true when nothing is left
     * pending (restored + verified, or nothing was pending). When
     * Shizuku is unavailable the snapshot stays persisted for the next
     * launch instead of being forgotten.
     */
    private fun restoreOriginals(context: Context, log: (String) -> Unit): Boolean {
        val originals = pendingOriginals(context) ?: return true
        if (!ShizukuController.isReady(context)) {
            log("⚠️ Animation আগের মানে ফেরানো বাকি — Shizuku চালু হলে ফেরানো হবে")
            return false
        }
        var allOk = true
        for (key in DevPower.ANIMATION_KEYS) {
            val argv = DevPower.restoreArgv(key, originals[key])
            val ran = argv != null &&
                DevPower.execBody(ShizukuController.exec(context, argv)) != null
            val now = readGlobal(context, key)
            val verified = if (originals[key] == null) {
                now == null
            } else {
                val a = now?.toDoubleOrNull()
                val b = originals[key]?.toDoubleOrNull()
                a != null && b != null && a == b
            }
            if (!ran || !verified) allOk = false
        }
        if (allOk) {
            persistOriginals(context, null)
            log("↩️ Animation আগের মানে ফিরিয়ে দিলাম (যাচাই হয়েছে)")
        } else {
            log("⚠️ Animation পুরোপুরি ফেরানো যায়নি — পরের চালুতে আবার চেষ্টা হবে")
        }
        return allOk
    }

    /** Call on app launch: undo a crashed/killed task's animation-off. */
    fun recoverOnLaunch(context: Context, log: (String) -> Unit = {}) {
        synchronized(lock) {
            if (acquired) return
            if (pendingOriginals(context) != null) restoreOriginals(context, log)
            // A crash mid-dump can leave the raw hierarchy file behind.
            if (ShizukuController.isReady(context)) {
                try {
                    ShizukuController.exec(context, DevPower.uiDumpRmArgv(), 4000L)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Begin task power. Wake lock always (cheap, call it early);
     * animation-off only with Shizuku ready and [animation] true (call
     * again at main-loop start — fast paths pay no shell latency).
     * Returns true when animation-off is verified on.
     */
    fun acquire(
        context: Context,
        useShizuku: Boolean,
        log: (String) -> Unit,
        animation: Boolean = true
    ): Boolean = synchronized(lock) {
        val firstAcquire = !acquired
        acquireWakeLock(context)
        acquired = true
        if (!animation) {
            if (firstAcquire) log("🔆 Stay-awake চালু (কাজ শেষে নিজে বন্ধ হবে)")
            return animationApplied
        }
        if (animationApplied) return true
        if (!useShizuku || !ShizukuController.isReady(context)) {
            if (firstAcquire) log("🔆 Stay-awake চালু (কাজ শেষে নিজে বন্ধ হবে)")
            return false
        }
        // A crashed task's forced-0 must never become the new snapshot:
        // restore pending originals first, abort if that fails.
        if (pendingOriginals(context) != null &&
            !restoreOriginals(context, log)
        ) {
            log("⚠️ আগের animation মান ফেরানো যায়নি — এবার animation বন্ধ করছি না")
            return false
        }
        val originals = DevPower.ANIMATION_KEYS.associateWith { readGlobal(context, it) }
        // Fail closed on a custom original (e.g. 0.25 via adb): it is
        // outside the write allowlist, so it could not be restored.
        if (originals.values.any { it != null && !DevPower.isValidAnimationScale(it) }) {
            log("ℹ️ Animation-এর নিজস্ব মান আছে — সেটা বদলাচ্ছি না, stay-awake শুধু")
            return false
        }
        if (!persistOriginals(context, originals)) {
            // No durable snapshot = no safe way back. Do not write.
            log("⚠️ Animation মান সংরক্ষণ করা যায়নি — animation বন্ধ করছি না")
            return false
        }
        var allOk = true
        for (key in DevPower.ANIMATION_KEYS) {
            val argv = DevPower.settingsPutArgv(key, "0")
            val ran = argv != null &&
                DevPower.execBody(ShizukuController.exec(context, argv)) != null
            if (!ran || !DevPower.isAnimationOff(readGlobal(context, key))) {
                allOk = false
            }
        }
        if (!allOk) {
            log("⚠️ Animation বন্ধ করা যায়নি — আগের মানে ফিরিয়ে কাজ চলছে")
            restoreOriginals(context, log)
            return false
        }
        animationApplied = true
        log("⚡ Animation বন্ধ + stay-awake চালু (Shizuku, যাচাই হয়েছে; কাজ শেষে ফিরবে)")
        return true
    }

    /** End task power: wake lock off, animation originals restored. */
    fun restore(context: Context, log: (String) -> Unit) {
        synchronized(lock) {
            releaseWakeLock()
            acquired = false
            animationApplied = false
            restoreOriginals(context, log)
        }
    }

    /**
     * One UI-tree dump through Shizuku (sparse-tree fallback). The fixed
     * file is removed first so a failed dump (idle-state error exits 0
     * and writes nothing) can never resurrect a stale tree. Returns
     * parsed elements, empty on any failure — never throws, never logs
     * the raw dump (it can contain on-screen text).
     */
    fun dumpTree(context: Context, screenW: Int, screenH: Int): List<ScreenElement> {
        if (!ShizukuController.isReady(context)) return emptyList()
        return try {
            ShizukuController.exec(context, DevPower.uiDumpRmArgv(), 4000L)
            val dumped = DevPower.execBody(
                // 7s cap: a successful dump lands in ~1.5-3s; the
                // idle-state failure would otherwise burn ~10s and
                // delay STOP. Killed dump = empty result, loop goes on.
                ShizukuController.exec(context, DevPower.uiDumpArgv(), 7_000L)
            )
            if (dumped == null || !dumped.contains("dumped to")) {
                emptyList()
            } else {
                val xml = DevPower.execBody(
                    ShizukuController.exec(context, DevPower.uiDumpCatArgv(), 6000L)
                )
                if (xml == null) emptyList()
                else DevPower.parseUiDump(xml, screenW, screenH)
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            // The raw hierarchy file holds full screen text at a
            // predictable path: never leave it behind, success or not.
            try {
                ShizukuController.exec(context, DevPower.uiDumpRmArgv(), 4000L)
            } catch (_: Exception) {
            }
        }
    }

    /** Extend the stay-awake window (call per step; cheap when held). */
    fun renewStayAwake(context: Context) {
        if (!acquired) return
        try {
            // Never fight the user: if they power-button-slept the
            // phone mid-task, renewal must not re-wake it every step.
            val pm = context.getSystemService(Context.POWER_SERVICE)
                as? PowerManager
            if (pm != null && !pm.isInteractive) return
            val lock = wakeLock
            if (lock != null && lock.isHeld) {
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            } else {
                acquireWakeLock(context)
            }
        } catch (_: Exception) {
        }
    }
}
