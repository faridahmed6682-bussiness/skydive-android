package com.farid.divepilot

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Real Shizuku control (official API 13.1.5: dev.rikka.shizuku:api +
 * :provider, ShizukuProvider in the manifest, typed AIDL UserService).
 *
 * Flow: pingBinder() gate -> checkSelfPermission() / requestPermission() ->
 * bindUserService(UserServiceArgs(daemon=false, tag, version)) -> typed
 * tap/swipe/keyEvent/text + allowlisted exec. Any failure returns
 * false/null and the engine falls back to accessibility. The approval /
 * handoff gates live in [ShizukuGate] and are checked by the engine BEFORE
 * this controller is ever called for an action.
 *
 * Reboot reality: on non-rooted phones Shizuku stops at reboot and must be
 * restarted by the user (wireless debugging -> Shizuku app -> Start).
 * [restartGuidanceBn] is the Bengali walkthrough shown in Setup.
 */
object ShizukuController {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 7311

    enum class Status {
        NOT_INSTALLED,
        INSTALLED_NOT_RUNNING,
        RUNNING_NO_PERMISSION,
        READY,
        UNSUPPORTED_OLD_VERSION
    }

    @Volatile private var service: IShizukuShellService? = null
    @Volatile private var binding = false
    private var binderListenerRegistered = false
    // Replaceable callback: registering an Activity-capturing lambda once
    // forever leaked the first Activity and starved later ones. The
    // Shizuku listeners are registered once and delegate to this var;
    // MainActivity replaces it on create and clears it on destroy.
    @Volatile private var onBinderReady: (() -> Unit)? = null
    @Volatile private var activeConnection: ServiceConnection? = null
    @Volatile private var activeArgs: Shizuku.UserServiceArgs? = null

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    /** Register sticky binder listeners once (binder may arrive after start). */
    fun ensureBinderListener(onReady: () -> Unit = {}) {
        onBinderReady = onReady
        if (binderListenerRegistered) return
        binderListenerRegistered = true
        try {
            Shizuku.addBinderReceivedListenerSticky {
                // Binder (re)appeared — a stale UserService binding is
                // dead. Clearing activeConnection also makes any late
                // onServiceConnected from that binding a no-op.
                service = null
                activeConnection = null
                activeArgs = null
                onBinderReady?.invoke()
            }
            Shizuku.addBinderDeadListener {
                service = null
                activeConnection = null
                activeArgs = null
            }
        } catch (_: Exception) {
            binderListenerRegistered = false
        }
    }

    /** Drop the Activity-capturing callback (call from onDestroy). */
    fun clearBinderCallback() {
        onBinderReady = null
    }

    fun status(context: Context): Status {
        if (!isInstalled(context)) return Status.NOT_INSTALLED
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
        if (!alive) return Status.INSTALLED_NOT_RUNNING
        return try {
            if (Shizuku.isPreV11()) {
                Status.UNSUPPORTED_OLD_VERSION
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                Status.READY
            } else {
                Status.RUNNING_NO_PERMISSION
            }
        } catch (_: Exception) {
            Status.INSTALLED_NOT_RUNNING
        }
    }

    fun isReady(context: Context): Boolean = status(context) == Status.READY

    /** Ask Shizuku for permission; result arrives via the listener below. */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                onResult(false)
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                onResult(true)
                return
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                onResult(false)
                return
            }
            var delivered = false
            lateinit var listener: Shizuku.OnRequestPermissionResultListener
            fun deliver(granted: Boolean) {
                synchronized(this) {
                    if (delivered) return
                    delivered = true
                }
                try {
                    Shizuku.removeRequestPermissionResultListener(listener)
                } catch (_: Exception) {
                }
                onResult(granted)
            }
            listener = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != PERMISSION_REQUEST_CODE) return
                    deliver(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
            try {
                Shizuku.addRequestPermissionResultListener(listener)
                // Never leak the listener (it captures the caller) if
                // Shizuku never answers: drop it after 2 minutes.
                Handler(Looper.getMainLooper()).postDelayed({ deliver(false) }, 120_000L)
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            } catch (_: Exception) {
                deliver(false)
            }
        } catch (_: Exception) {
            onResult(false)
        }
    }

    private fun userServiceArgs(context: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shell")
            .tag("divepilot-shell-v1")
            .version(1)
            .debuggable(false)

    private fun liveService(): IShizukuShellService? {
        val svc = service ?: return null
        val alive = try {
            svc.asBinder()?.pingBinder() == true
        } catch (_: Exception) {
            false
        }
        if (!alive) service = null
        return if (alive) svc else null
    }

    /** Bind (once) and return the service, waiting briefly. Worker thread only. */
    fun ensureService(context: Context, timeoutMs: Long = 5000L): IShizukuShellService? {
        liveService()?.let { return it }
        if (!isReady(context)) return null
        synchronized(this) {
            liveService()?.let { return it }
            if (binding) {
                // Another thread is binding: wait for it instead of
                // failing straight to the accessibility fallback.
                val deadline = System.currentTimeMillis() + timeoutMs
                while (binding && service == null &&
                    System.currentTimeMillis() < deadline
                ) {
                    try {
                        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                        (this as Object).wait(100L)
                    } catch (_: Exception) {
                        break
                    }
                }
                return liveService()
            }
            binding = true
        }
        val latch = CountDownLatch(1)
        val args = userServiceArgs(context)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                // Stale callback guard: a connection that timed out, was
                // unbound, or lost its binder must not resurrect a
                // service nobody is waiting for.
                if (activeConnection === this) {
                    service = binder?.let {
                        IShizukuShellService.Stub.asInterface(it)
                    }
                }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // Release the latch: a disconnect during bind must not
                // hang the caller for the full timeout.
                if (activeConnection === this) {
                    service = null
                    activeConnection = null
                    activeArgs = null
                }
                latch.countDown()
            }
        }
        activeConnection = connection
        activeArgs = args
        return try {
            Shizuku.bindUserService(args, connection)
            val connected = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!connected || service == null) {
                // Timed out / disconnected: unbind so a late connection
                // cannot resurrect a service nobody is waiting for.
                try {
                    Shizuku.unbindUserService(args, connection, true)
                } catch (_: Exception) {
                }
                if (activeConnection === connection) {
                    activeConnection = null
                    activeArgs = null
                }
                service = null
                null
            } else {
                liveService()
            }
        } catch (_: Exception) {
            if (activeConnection === connection) {
                activeConnection = null
                activeArgs = null
                service = null
            }
            null
        } finally {
            synchronized(this) {
                binding = false
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (this as Object).notifyAll()
            }
        }
    }

    enum class ShizukuExecOutcome {
        DISPATCHED_OK,
        NOT_DISPATCHED,
        INDETERMINATE
    }

    fun tapOutcome(context: Context, xPx: Int, yPx: Int): ShizukuExecOutcome {
        if (ShellPolicy.tapArgv(xPx, yPx) == null) return ShizukuExecOutcome.NOT_DISPATCHED
        val svc = ensureService(context) ?: return ShizukuExecOutcome.NOT_DISPATCHED
        return try {
            if (svc.tap(xPx, yPx)) ShizukuExecOutcome.DISPATCHED_OK
            else ShizukuExecOutcome.INDETERMINATE
        } catch (_: Exception) {
            service = null
            ShizukuExecOutcome.INDETERMINATE
        }
    }

    fun tap(context: Context, xPx: Int, yPx: Int): Boolean =
        tapOutcome(context, xPx, yPx) == ShizukuExecOutcome.DISPATCHED_OK

    fun swipeOutcome(
        context: Context,
        x1: Int, y1: Int, x2: Int, y2: Int,
        durationMs: Int = 350
    ): ShizukuExecOutcome {
        if (ShellPolicy.swipeArgv(x1, y1, x2, y2, durationMs) == null) return ShizukuExecOutcome.NOT_DISPATCHED
        val svc = ensureService(context) ?: return ShizukuExecOutcome.NOT_DISPATCHED
        return try {
            if (svc.swipe(x1, y1, x2, y2, durationMs)) ShizukuExecOutcome.DISPATCHED_OK
            else ShizukuExecOutcome.INDETERMINATE
        } catch (_: Exception) {
            service = null
            ShizukuExecOutcome.INDETERMINATE
        }
    }

    fun swipe(
        context: Context,
        x1: Int, y1: Int, x2: Int, y2: Int,
        durationMs: Int = 350
    ): Boolean = swipeOutcome(context, x1, y1, x2, y2, durationMs) == ShizukuExecOutcome.DISPATCHED_OK

    fun keyEventOutcome(context: Context, keyCode: Int): ShizukuExecOutcome {
        if (keyCode !in ShellPolicy.allowedKeyCodes) return ShizukuExecOutcome.NOT_DISPATCHED
        val svc = ensureService(context) ?: return ShizukuExecOutcome.NOT_DISPATCHED
        return try {
            if (svc.keyEvent(keyCode)) ShizukuExecOutcome.DISPATCHED_OK
            else ShizukuExecOutcome.INDETERMINATE
        } catch (_: Exception) {
            service = null
            ShizukuExecOutcome.INDETERMINATE
        }
    }

    fun keyEvent(context: Context, keyCode: Int): Boolean =
        keyEventOutcome(context, keyCode) == ShizukuExecOutcome.DISPATCHED_OK

    /** ASCII-only; returns NOT_DISPATCHED for Bengali/non-ASCII so caller uses IME. */
    fun typeAsciiOutcome(context: Context, text: String): ShizukuExecOutcome {
        val encoded = ShellPolicy.encodeInputText(text) ?: return ShizukuExecOutcome.NOT_DISPATCHED
        val svc = ensureService(context) ?: return ShizukuExecOutcome.NOT_DISPATCHED
        return try {
            if (svc.text(encoded)) ShizukuExecOutcome.DISPATCHED_OK
            else ShizukuExecOutcome.INDETERMINATE
        } catch (_: Exception) {
            service = null
            ShizukuExecOutcome.INDETERMINATE
        }
    }

    /** ASCII-only; returns false for Bengali/non-ASCII so caller uses IME. */
    fun typeAscii(context: Context, text: String): Boolean =
        typeAsciiOutcome(context, text) == ShizukuExecOutcome.DISPATCHED_OK

    /** Allowlisted argv execution (read-only tools). Null when unavailable/blocked. */
    fun exec(context: Context, argv: List<String>, timeoutMs: Long = 8000L): String? {
        if (!ShellPolicy.validate(argv).allowed) return null
        return try {
            ensureService(context)?.exec(argv.toTypedArray(), timeoutMs)
        } catch (_: Exception) {
            service = null
            null
        }
    }

    fun statusBn(status: Status): String = when (status) {
        Status.NOT_INSTALLED ->
            "Shizuku ইনস্টল নেই — ঐচ্ছিক। Accessibility দিয়েই সব কাজ চলবে।"
        Status.INSTALLED_NOT_RUNNING ->
            "Shizuku ইনস্টল আছে কিন্তু চলছে না — ফোন রিস্টার্টের পর আবার চালু করতে হয়।"
        Status.RUNNING_NO_PERMISSION ->
            "Shizuku চলছে — DivePilot-কে অনুমতি দিলে উন্নত কন্ট্রোল চালু হবে।"
        Status.READY ->
            "Shizuku প্রস্তুত — অনুমতি আছে, উন্নত কন্ট্রোল ব্যবহার করা যাবে।"
        Status.UNSUPPORTED_OLD_VERSION ->
            "Shizuku-র পুরোনো সংস্করণ — নতুন সংস্করণ ইনস্টল করুন।"
    }

    /** Bengali restart walkthrough (wireless debugging, no computer/root). */
    fun restartGuidanceBn(): String =
        "ফোন রিস্টার্টের পর Shizuku বন্ধ হয়ে যায়। আবার চালু করতে:\n" +
            "১) Settings → Developer options → Wireless debugging চালু করুন (Wi-Fi লাগবে)।\n" +
            "২) Shizuku অ্যাপ খুলুন → ‘Start via Wireless debugging’ / Start চাপুন।\n" +
            "৩) প্রথমবার হলে Pairing code দিয়ে পেয়ার করুন (Developer options → Wireless debugging → Pair device with pairing code)।\n" +
            "৪) Shizuku চালু হলে DivePilot-এ ফিরে ‘Shizuku অনুমতি দিন’ চাপুন।\n" +
            "অনুমতি না দিলেও Accessibility দিয়ে কাজ চলবে — Shizuku শুধু বাড়তি শক্তি।"
}
