package com.farid.divepilot

import android.content.Context
import android.provider.Settings as AndroidSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Pure JVM thread-safe ring buffer tracking action latency & execution tier. */
object McpTimingStats {
    data class Snapshot(
        val lastMs: Long,
        val p50Ms: Long,
        val lastTier: String,
        val count: Int,
        val summary: String
    )

    private const val CAP = 40
    private val samples = LongArray(CAP)
    private var idx = 0
    private var count = 0
    @Volatile private var lastMs: Long = 0L
    @Volatile private var lastTier: String = "idle"

    @Synchronized
    fun record(elapsedMs: Long, tier: String) {
        val ms = elapsedMs.coerceAtLeast(1L)
        samples[idx] = ms
        idx = (idx + 1) % CAP
        if (count < CAP) count++
        lastMs = ms
        lastTier = tier
    }

    @Synchronized
    fun snapshot(): Snapshot {
        if (count == 0) {
            return Snapshot(0L, 0L, "idle", 0, "timing=no_samples")
        }
        val copy = LongArray(count) { samples[it] }
        copy.sort()
        val p50 = copy[copy.size / 2]
        return Snapshot(
            lastMs = lastMs,
            p50Ms = p50,
            lastTier = lastTier,
            count = count,
            summary = "last=${lastMs}ms p50=${p50}ms tier=$lastTier"
        )
    }

    @Synchronized
    fun reset() {
        idx = 0
        count = 0
        lastMs = 0L
        lastTier = "idle"
    }
}

data class McpApprovalRequest(
    val id: String,
    val toolName: String,
    val title: String,
    val detail: String,
    val pkg: String,
    val expiresAtMs: Long
)

/**
 * Pure local in-memory single-slot approval coordinator for sensitive banking/payment
 * actions. Contains zero MCP bridge or remote networking code.
 * Auto-denies after [McpBridgePolicy.APPROVAL_TIMEOUT_MS].
 */
object McpApprovalCoordinator {
    enum class ApprovalDecision {
        DENY,
        ALLOW_ONCE,
        ALLOW_APP_10_MIN
    }

    private val _pending = MutableStateFlow<McpApprovalRequest?>(null)
    val pending: StateFlow<McpApprovalRequest?> = _pending.asStateFlow()

    private val sessionApprovals = ConcurrentHashMap<String, Long>()
    private val _sessionCount = MutableStateFlow(0)
    val sessionCount: StateFlow<Int> = _sessionCount.asStateFlow()

    private val slotLock = Any()

    @Volatile
    private var activeCallback: ((ApprovalDecision) -> Unit)? = null

    private fun pruneExpired(nowMs: Long = System.currentTimeMillis()): Int {
        val iter = sessionApprovals.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value <= nowMs) iter.remove()
        }
        val size = sessionApprovals.size
        _sessionCount.value = size
        return size
    }

    fun isSessionApproved(pkg: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = pkg.trim().lowercase()
        if (key.isEmpty()) return false
        pruneExpired(nowMs)
        val exp = sessionApprovals[key] ?: return false
        return exp > nowMs
    }

    fun grantSessionApproval(pkg: String, nowMs: Long = System.currentTimeMillis()) {
        val key = pkg.trim().lowercase()
        if (key.isEmpty()) return
        sessionApprovals[key] = nowMs + McpBridgePolicy.SESSION_APPROVAL_MS
        pruneExpired(nowMs)
    }

    fun activeSessionCount(nowMs: Long = System.currentTimeMillis()): Int = pruneExpired(nowMs)

    fun clearSessionApprovals() {
        sessionApprovals.clear()
        _sessionCount.value = 0
    }

    /** Kill-switch helper: deny and release any in-flight approval request immediately. */
    fun cancelAllPending() {
        val cb = synchronized(slotLock) {
            val current = activeCallback
            activeCallback = null
            _pending.value = null
            current
        }
        cb?.invoke(ApprovalDecision.DENY)
    }

    fun resolveDecision(requestId: String, decision: ApprovalDecision) {
        val cb = synchronized(slotLock) {
            val current = _pending.value
            if (current != null && current.id != requestId) return
            if (decision == ApprovalDecision.ALLOW_APP_10_MIN && current != null) {
                grantSessionApproval(current.pkg)
            }
            val currentCb = activeCallback
            activeCallback = null
            _pending.value = null
            currentCb
        }
        cb?.invoke(decision)
    }

    fun resolve(requestId: String, approved: Boolean) {
        resolveDecision(requestId, if (approved) ApprovalDecision.ALLOW_ONCE else ApprovalDecision.DENY)
    }

    fun requestApprovalBlocking(
        context: Context,
        toolName: String,
        title: String,
        detail: String,
        pkg: String,
        timeoutMs: Long = McpBridgePolicy.APPROVAL_TIMEOUT_MS
    ): Boolean {
        val id = "appr-${System.nanoTime()}"
        val latch = CountDownLatch(1)
        val allowed = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val overlay = if (AndroidSettings.canDrawOverlays(context)) OverlayController(context.applicationContext) else null

        val complete: (ApprovalDecision) -> Unit = { decision ->
            if (finished.compareAndSet(false, true)) {
                synchronized(slotLock) {
                    if (decision == ApprovalDecision.ALLOW_APP_10_MIN) {
                        grantSessionApproval(pkg)
                    }
                    allowed.set(decision != ApprovalDecision.DENY)
                    if (_pending.value?.id == id) {
                        _pending.value = null
                        activeCallback = null
                    }
                }
                overlay?.hideApproval()
                latch.countDown()
            }
        }

        val startedAt = System.currentTimeMillis()
        val acquired = synchronized(slotLock) {
            if (activeCallback != null || _pending.value != null) {
                false
            } else {
                activeCallback = complete
                _pending.value = McpApprovalRequest(
                    id = id,
                    toolName = toolName,
                    title = title,
                    detail = detail,
                    pkg = pkg,
                    expiresAtMs = startedAt + timeoutMs
                )
                true
            }
        }
        if (!acquired) return false

        if (overlay != null) {
            overlay.askApproval(
                title = title,
                detail = "$detail\n(৯০ সেকেন্ডে জবাব না দিলে বাতিল হবে)",
                modeBadge = "Safety",
                onResult = { approved ->
                    complete(if (approved) ApprovalDecision.ALLOW_ONCE else ApprovalDecision.DENY)
                }
            )
        }

        val answered = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!answered || McpBridgePolicy.approvalTimedOut(startedAt, System.currentTimeMillis())) {
            complete(ApprovalDecision.DENY)
            return false
        }
        return allowed.get()
    }
}
