package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Thread-safe ring buffer tracking real MCP click latency & execution tier for device_status and Micro-HUD. */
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
 * Coordinates user approval for sensitive banking/payment tap or type actions.
 * Exposes a StateFlow for in-app Compose dialogs AND falls back to OverlayController
 * when overlay permission is granted. Auto-denies after 90 seconds.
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
        val id = "mcp-appr-${System.nanoTime()}"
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
            // Single-slot fail-closed guard: never overwrite an active approval callback.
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
                detail = "${detail}\n(৯০ সেকেন্ডে জবাব না দিলে বাতিল হবে)",
                modeBadge = "MCP Bridge",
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

/**
 * Executes MCP Bridge tools on the Android device while enforcing screenshot privacy rules,
 * UI tree sanitization, and 90s banking approval gates.
 *
 * Performance & accuracy upgrades for large models (Muse):
 * - Short element IDs (`e1`, `e2`, ...) + compact text `ui_tree`
 * - `tap_id` & `tap_by_text` (no pixel guessing)
 * - `batch_actions` (run up to 8 steps in one round-trip, stop immediately on error/block/deny)
 * - Auto-Observe: actions return compact `uiSummary` + delta automatically when `observe=true`
 * - Records safe successful steps into `McpActionCache` for fast local replay on repeat tasks
 */
class McpBridgeToolExecutor(private val context: Context) {
    private val appCtx = context.applicationContext

    @Volatile
    private var lastElements: List<ScreenElement> = emptyList()

    @Volatile
    private var lastShortIdMap: Map<String, ScreenElement> = emptyMap()

    @Volatile
    private var lastIndexedNodes: List<IndexedUiNode> = emptyList()

    @Volatile
    private var lastObservedPkg: String = ""

    @Volatile
    private var lastObservedLabels: List<String> = emptyList()

    private val screenVersion = AtomicLong(1L)

    @Volatile
    private var lastVersionSig: String = ""

    private val stuckBrake = StuckLoopBrake(StuckLoopBrake.DEFAULT_THRESHOLD)

    @Volatile private var lastStepSemantic: SemanticLocator? = null
    @Volatile private var lastBeforeFp: String = ""
    @Volatile private var lastAfterFp: String = ""

    private fun stableScreenSig(pkg: String, elements: List<ScreenElement>): String {
        val act = PilotAccessibilityService.currentActivity
        val stable = ActionCacheScreenFingerprint.buildStable(pkg, act, elements)
        return if (stable.contains(':')) {
            "${pkg.trim().lowercase()}::$stable"
        } else {
            "${pkg.trim().lowercase()}::${ActionCacheScreenFingerprint.build(pkg, act, elements)}"
        }
    }

    private fun currentScreenVersion(pkg: String, elements: List<ScreenElement>): Long {
        val sig = stableScreenSig(pkg, elements)
        if (lastVersionSig.isEmpty()) {
            lastVersionSig = sig
        } else if (lastVersionSig != sig) {
            lastVersionSig = sig
            screenVersion.incrementAndGet()
        }
        return screenVersion.get()
    }

    private fun checkScreenFreshness(
        a11y: PilotAccessibilityService,
        toolName: String,
        args: JSONObject
    ): JSONObject? {
        if (!args.has("screen_version")) return null
        val expected = args.optLong("screen_version", -1L)
        if (expected <= 0L) return null
        val curPkg = PilotAccessibilityService.currentPackage
        val curElements = a11y.screenElements(FRESHNESS_ELEMENT_LIMIT)
        val curVersion = currentScreenVersion(curPkg, curElements)
        val check = ScreenVersionGuard.checkFreshness(expected, curVersion, toolName)
        if (check.ok) return null
        return attachAutoObserve(
            JSONObject()
                .put("status", "stale")
                .put("tool", toolName)
                .put("staleScreen", true)
                .put("expectedScreenVersion", expected)
                .put("currentScreenVersion", curVersion)
                .put("message", check.message),
            a11y,
            JSONObject().put("observe", true),
            curPkg,
            lastObservedLabels
        )
    }

    companion object {
        private const val FRESHNESS_ELEMENT_LIMIT = 100
    }

    fun execute(toolName: String, args: JSONObject): JSONObject {
        lastStepSemantic = null
        lastBeforeFp = ""
        lastAfterFp = ""
        val result = try {
            when (toolName) {
                "ping" -> execPing()
                "get_current_app" -> execGetCurrentApp()
                "wait" -> execWait(args)
                "ui_tree" -> execUiTree(args)
                "screenshot" -> execScreenshot(args)
                "tap" -> execTap(args)
                "tap_id" -> execTapId(args)
                "tap_by_text" -> execTapByText(args)
                "type_text" -> execTypeText(args)
                "swipe" -> execSwipe(args)
                "scroll_until_text" -> execScrollUntilText(args)
                "open_app" -> execOpenApp(args)
                "open_url" -> execOpenUrl(args)
                "open_settings_panel" -> McpProToolHandlers.execOpenSettingsPanel(
                    appCtx = appCtx,
                    args = args,
                    resetStuckBrake = { stuckBrake.reset() },
                    attachObserve = { target, a11y, a, bp, bl -> attachAutoObserve(target, a11y, a, bp, bl) }
                )
                "list_apps" -> McpProToolHandlers.execListApps(appCtx, args)
                "wait_for_text" -> McpProToolHandlers.execWaitForText(
                    args = args,
                    indexScreen = { a11y, lim -> indexScreenElements(a11y, lim).first },
                    attachObserve = { target, a11y, a, bp, bl -> attachAutoObserve(target, a11y, a, bp, bl) }
                )
                "press_key" -> McpProToolHandlers.execPressKey(
                    args = args,
                    resetStuckBrake = { stuckBrake.reset() },
                    attachObserve = { target, a11y, a, bp, bl -> attachAutoObserve(target, a11y, a, bp, bl) },
                    approveKey = { key, pkg, labels ->
                        val sessionApproved = McpApprovalCoordinator.isSessionApproved(pkg)
                        if (!McpBridgePolicy.requiresPressKeyApproval(key, pkg, labels, sessionApproved)) {
                            true
                        } else {
                            McpApprovalCoordinator.requestApprovalBlocking(
                                context = appCtx,
                                toolName = "press_key",
                                title = "সংবেদনশীল কীবোর্ড অ্যাকশন ($key)",
                                detail = "App: $pkg\nPress key: $key",
                                pkg = pkg,
                                timeoutMs = McpBridgePolicy.APPROVAL_TIMEOUT_MS
                            )
                        }
                    }
                )
                "device_status" -> McpProToolHandlers.execDeviceStatus(appCtx)
                "list_skills" -> McpProToolHandlers.execListSkills(appCtx, args)
                "run_skill" -> McpProToolHandlers.execRunSkill(appCtx, args, this)
                "press_back" -> execPressBack(args)
                "press_home" -> execPressHome(args)
                "batch_actions" -> execBatchActions(args)
                "draw_screen_art" -> execDrawScreenArt(args)
                "companion_perform" -> execCompanionPerform(args)
                "chrome_open" -> execChromeOpen(args)
                "chrome_tab_action" -> execChromeTabAction(args)
                "chrome_read_page" -> ChromeController.readPageInfo(appCtx, PilotAccessibilityService.instance)
                "chrome_find_in_page" -> ChromeController.findInPage(PilotAccessibilityService.instance, args.optString("query", ""))
                else -> JSONObject()
                    .put("status", "failed")
                    .put("tool", toolName)
                    .put("error", "Unknown tool: $toolName")
            }
        } catch (e: Exception) {
            JSONObject()
                .put("status", "failed")
                .put("tool", toolName)
                .put("error", e.message ?: e.javaClass.simpleName)
        }

        // Attach concise actionable recovery hint when any tool fails (MCP Builder best practice).
        if (result.optString("status") == "failed" && !result.has("hint")) {
            val errMsg = result.optString("error", result.optString("message", ""))
            McpActionableHints.suggest(
                toolName = toolName,
                errorMessage = errMsg,
                blocked = result.optBoolean("blocked", false),
                currentPkg = PilotAccessibilityService.currentPackage
            )?.let { h ->
                result.put("hint", h.hint)
                if (h.suggestedTool.isNotBlank()) result.put("suggestedTool", h.suggestedTool)
            }
        }

        // Record safe successful actions + semantic locator into Action Cache v2 when a Muse session is active.
        val succeeded = result.optString("status") == "success" &&
            !result.optBoolean("blocked", false) &&
            !result.optBoolean("denied", false)
        if (toolName !in setOf(
                "batch_actions", "run_skill", "list_skills", "list_apps",
                "device_status", "wait_for_text", "draw_screen_art", "companion_perform",
                "chrome_open", "chrome_tab_action", "chrome_read_page", "chrome_find_in_page"
            )
        ) {
            McpActionCache.recordSemanticStep(
                context = appCtx,
                toolName = toolName,
                args = args,
                currentPkg = PilotAccessibilityService.currentPackage,
                succeeded = succeeded,
                semantic = lastStepSemantic,
                screenFingerprint = lastBeforeFp,
                afterFingerprint = lastAfterFp
            )
        }
        return result
    }

    private fun execPing(): JSONObject = JSONObject()
        .put("status", "success")
        .put("tool", "ping")
        .put("message", "pong")
        .put("ts", System.currentTimeMillis())
        .put("accessibilityReady", PilotAccessibilityService.instance != null)
        .put("captureReady", CaptureService.instance != null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        .put("cachedPlans", McpActionCache.count(appCtx))

    private fun execGetCurrentApp(): JSONObject {
        val pkg = PilotAccessibilityService.currentPackage
        val act = PilotAccessibilityService.currentActivity
        val a11yReady = PilotAccessibilityService.instance != null
        return JSONObject()
            .put("status", if (a11yReady) "success" else "unknown")
            .put("tool", "get_current_app")
            .put("package", pkg)
            .put("activity", act)
            .put("accessibilityReady", a11yReady)
            .put("captureReady", CaptureService.instance != null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            .put(
                "message",
                if (a11yReady) "Active app: ${pkg.ifBlank { "unknown" }}"
                else "Accessibility service is not enabled"
            )
    }

    private fun execWait(args: JSONObject): JSONObject {
        val ms = args.optLong("ms", 1000L).coerceIn(100L, 15_000L)
        Thread.sleep(ms)
        return JSONObject()
            .put("status", "success")
            .put("tool", "wait")
            .put("waitedMs", ms)
            .put("message", "Waited ${ms}ms")
    }

    private fun detectSensitiveState(
        a11y: PilotAccessibilityService,
        preFetchedSignals: List<HandoffNodeSignal>? = null,
        preFetchedLabels: List<String>? = null
    ): Triple<Boolean, Boolean, List<String>> {
        val focusedSensitive = try { a11y.focusedIsPassword() } catch (_: Exception) { false }
        val signals = preFetchedSignals ?: try { a11y.handoffSignals(100) } catch (_: Exception) { emptyList() }
        val hasPassword = focusedSensitive || signals.any { it.isPassword }
        val hasOtp = signals.any { s ->
            if (!s.isEditable) return@any false
            val low = s.haystack()
            "otp" in low || "ওটিপি" in low || "verification code" in low || "one-time" in low || "sms code" in low
        } || HandoffDetector.looksLikeSplitOtp(signals)
        val labels = preFetchedLabels ?: try {
            a11y.screenElements(60).map { it.label }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
        return Triple(hasPassword, hasOtp, labels)
    }

    private fun indexFromElements(elements: List<ScreenElement>): Pair<List<IndexedUiNode>, Map<String, ScreenElement>> {
        lastElements = elements
        val idMap = LinkedHashMap<String, ScreenElement>(elements.size * 2)
        val indexed = ArrayList<IndexedUiNode>(elements.size)

        for ((idx, el) in elements.withIndex()) {
            val shortId = if (el.id.startsWith("o")) el.id.lowercase() else "e${idx + 1}"
            idMap[shortId] = el
            idMap[el.id.lowercase()] = el
            val isSensitive = McpBridgePolicy.isSensitiveLabelOrHint(el.resId) ||
                McpBridgePolicy.isSensitiveLabelOrHint(el.label)
            val safeLabel = if (isSensitive && el.kind == "input") {
                McpBridgePolicy.sanitizeUiTreeText(
                    isPasswordNode = false,
                    isSensitiveField = true,
                    labelOrHint = el.resId.ifBlank { "sensitive input" },
                    nodeText = ""
                )
            } else {
                McpBridgePolicy.sanitizeUiTreeText(
                    isPasswordNode = false,
                    isSensitiveField = false,
                    labelOrHint = el.resId,
                    nodeText = el.label
                )
            }
            indexed.add(
                IndexedUiNode(
                    shortId = shortId,
                    originalRef = el.id,
                    kind = el.kind,
                    safeLabel = safeLabel,
                    cx = el.cx,
                    cy = el.cy,
                    resId = el.resId,
                    state = el.state
                )
            )
        }
        lastShortIdMap = idMap
        lastIndexedNodes = indexed
        return indexed to idMap
    }

    private fun indexScreenElements(
        a11y: PilotAccessibilityService,
        limit: Int
    ): Pair<List<IndexedUiNode>, Map<String, ScreenElement>> =
        indexFromElements(a11y.screenElements(limit))

    private fun buildUiSummaryFromFrame(
        a11y: PilotAccessibilityService,
        frame: PilotAccessibilityService.ScreenFrame,
        beforePkg: String,
        beforeLabels: List<String>
    ): JSONObject {
        val (indexed, _) = indexFromElements(frame.elements)
        val afterPkg = frame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        val afterLabels = indexed.map { it.safeLabel }.filter { it.isNotBlank() }
        val delta = McpUiFormatter.computeDelta(beforePkg, afterPkg, beforeLabels, afterLabels)
        val compact = McpUiFormatter.toCompactText(indexed, McpUiFormatter.MAX_COMPACT_LINES)
        // Reuse already-scanned labels (saves an extra screenElements(60) tree walk per tap!)
        val (hasPassword, hasOtp, _) = detectSensitiveState(a11y, preFetchedLabels = afterLabels)
        val sensitive = McpBridgePolicy.isBlockedScreenshotPackage(afterPkg) || hasPassword || hasOtp
        lastObservedPkg = afterPkg
        lastObservedLabels = afterLabels
        val ver = currentScreenVersion(afterPkg, frame.elements.take(FRESHNESS_ELEMENT_LIMIT))

        return JSONObject()
            .put("status", "success")
            .put("screenVersion", ver)
            .put("package", afterPkg)
            .put("activity", PilotAccessibilityService.currentActivity)
            .put("count", indexed.size)
            .put("sensitiveScreen", sensitive)
            .put("delta", delta)
            .put("compactText", compact)
    }

    private fun buildUiSummary(
        a11y: PilotAccessibilityService,
        beforePkg: String,
        beforeLabels: List<String>,
        limit: Int = FRESHNESS_ELEMENT_LIMIT
    ): JSONObject = buildUiSummaryFromFrame(
        a11y = a11y,
        frame = a11y.screenFrame(limit = limit, snapshotLimit = 80),
        beforePkg = beforePkg,
        beforeLabels = beforeLabels
    )

    private fun attachAutoObserve(
        target: JSONObject,
        a11y: PilotAccessibilityService?,
        args: JSONObject,
        beforePkg: String,
        beforeLabels: List<String>,
        defaultObserve: Boolean = true,
        cachedAfterFrame: PilotAccessibilityService.ScreenFrame? = null
    ): JSONObject {
        val shouldObserve = args.optBoolean("observe", defaultObserve)
        if (!shouldObserve || a11y == null) return target
        val summary = if (cachedAfterFrame != null) {
            buildUiSummaryFromFrame(a11y, cachedAfterFrame, beforePkg, beforeLabels)
        } else {
            buildUiSummary(a11y, beforePkg, beforeLabels, limit = FRESHNESS_ELEMENT_LIMIT)
        }
        return target.put("uiSummary", summary)
    }

    private fun execUiTree(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "ui_tree")
                .put("error", "Accessibility service is not enabled on the phone")

        val limit = args.optInt("limit", 180).coerceIn(10, 300)
        val compactOnly = args.optBoolean("compact", true)
        val prevPkg = lastObservedPkg
        val prevLabels = lastObservedLabels
        var elements = a11y.screenElements(limit)
        val afterPkg = PilotAccessibilityService.currentPackage
        val signals = try { a11y.handoffSignals(40) } catch (_: Exception) { emptyList() }
        val (hasPassword, hasOtp, _) = detectSensitiveState(a11y, signals, elements.map { it.label }.filter { it.isNotBlank() })
        val isSensitive = McpBridgePolicy.isBlockedScreenshotPackage(afterPkg) || hasPassword || hasOtp

        // On-device ML Kit OCR fallback (~60-180ms, fully offline) for sparse WebView/Flutter/Canvas screens
        var ocrAddedCount = 0
        val labeledInteractive = elements.count { it.label.isNotBlank() && it.kind in setOf("button", "input") }
        if (!isSensitive && labeledInteractive <= 2 && Settings(appCtx).ocrFallbackEnabled) {
            val bmp = try {
                CaptureService.instance?.captureBitmap() ?: a11y.captureScreenshotBitmap(timeoutMs = 700L)
            } catch (_: Exception) { null }
            if (bmp != null) {
                try {
                    if (!ModelClient.isNearBlack(bmp)) {
                        val ocrEls = OcrFallback.recognize(bmp, elements, timeoutMs = 1100L)
                        if (ocrEls.isNotEmpty()) {
                            elements = elements + ocrEls.mapIndexed { i, e -> e.copy(id = "o${i + 1}") }
                            ocrAddedCount = ocrEls.size
                        }
                    }
                } finally {
                    try { bmp.recycle() } catch (_: Exception) {}
                }
            }
        }

        val (indexed, _) = indexFromElements(elements)
        val (w, h) = a11y.realScreenSize()
        val afterLabels = indexed.map { it.safeLabel }.filter { it.isNotBlank() }
        val delta = McpUiFormatter.computeDelta(prevPkg, afterPkg, prevLabels, afterLabels)
        lastObservedPkg = afterPkg
        lastObservedLabels = afterLabels

        val arr = JSONArray()
        for ((idx, el) in lastElements.withIndex()) {
            val node = indexed[idx]
            val item = JSONObject()
                .put("id", node.shortId)
                .put("ref", el.id)
                .put("kind", node.kind)
                .put("label", node.safeLabel)
                .put("cx", node.cx)
                .put("cy", node.cy)
                .put("state", node.state)
            if (!compactOnly) {
                item.put("left", el.left)
                    .put("top", el.top)
                    .put("right", el.right)
                    .put("bottom", el.bottom)
                    .put("resId", el.resId)
            }
            arr.put(item)
        }

        // Metadata-only password/OTP field labels (NEVER actual text values)
        val redactedInputs = JSONArray()
        for (sig in signals) {
            if (sig.isPassword || McpBridgePolicy.isSensitiveLabelOrHint(sig.haystack())) {
                redactedInputs.put(
                    JSONObject()
                        .put("label", sig.hint.ifBlank { sig.resId }.ifBlank { "password/otp field" }.take(60))
                        .put("isPassword", sig.isPassword)
                        .put("isEditable", sig.isEditable)
                        .put("left", sig.left)
                        .put("top", sig.top)
                        .put("right", sig.right)
                        .put("bottom", sig.bottom)
                )
            }
        }

        val ver = currentScreenVersion(afterPkg, lastElements.take(FRESHNESS_ELEMENT_LIMIT))
        return JSONObject()
            .put("status", "success")
            .put("tool", "ui_tree")
            .put("screenVersion", ver)
            .put("package", afterPkg)
            .put("activity", PilotAccessibilityService.currentActivity)
            .put("screenWidth", w)
            .put("screenHeight", h)
            .put("count", arr.length())
            .put("ocrCount", ocrAddedCount)
            .put("delta", delta)
            .put("compactText", McpUiFormatter.toCompactText(indexed, McpUiFormatter.MAX_COMPACT_LINES))
            .put("elements", arr)
            .put("redactedFields", redactedInputs)
            .put(
                "message",
                if (ocrAddedCount > 0) "Returned ${arr.length()} UI elements (+$ocrAddedCount OCR, screenVersion=$ver); sensitive values redacted"
                else "Returned ${arr.length()} UI elements (screenVersion=$ver); sensitive values redacted"
            )
    }

    private fun drawSomBadges(bmp: Bitmap, elements: List<ScreenElement>, maskBoxes: List<HandoffNodeSignal>) {
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 14, 165, 233)
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 34, 211, 238)
            style = Paint.Style.STROKE
            strokeWidth = (w / 420f).coerceAtLeast(1.5f)
        }
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            isFakeBoldText = true
            textSize = (w / 34f).coerceIn(14f, 24f)
        }
        val cap = minOf(elements.size, 32)
        for (i in 0 until cap) {
            val el = elements[i]
            if (el.kind != "button" && el.kind != "input") continue
            val isMasked = maskBoxes.any { mb ->
                el.cx in mb.left..mb.right && el.cy in mb.top..mb.bottom
            }
            if (isMasked) continue
            val tag = if (el.id.startsWith("o")) el.id else "e${i + 1}"
            val l = (el.left * w / 1000f).coerceIn(0f, w)
            val t = (el.top * h / 1000f).coerceIn(0f, h)
            val r = (el.right * w / 1000f).coerceIn(0f, w)
            val b = (el.bottom * h / 1000f).coerceIn(0f, h)
            if (r - l < 12f || b - t < 12f) continue
            canvas.drawRoundRect(l, t, r, b, 6f, 6f, borderPaint)
            val tw = txtPaint.measureText(tag)
            val ph = txtPaint.textSize + 6f
            val pw = tw + 10f
            val pl = l.coerceIn(2f, (w - pw - 2f).coerceAtLeast(2f))
            val pt = (t - ph * 0.45f).coerceIn(2f, (h - ph - 2f).coerceAtLeast(2f))
            canvas.drawRoundRect(pl, pt, pl + pw, pt + ph, 5f, 5f, bgPaint)
            val base = pt + ph * 0.5f - (txtPaint.descent() + txtPaint.ascent()) * 0.5f
            canvas.drawText(tag, pl + 5f, base, txtPaint)
        }
    }

    private fun execScreenshot(args: JSONObject = JSONObject()): JSONObject {
        val a11y = PilotAccessibilityService.instance
        val pkg = PilotAccessibilityService.currentPackage
        val signals = if (a11y != null) {
            try { a11y.handoffSignals(100) } catch (_: Exception) { emptyList() }
        } else {
            emptyList()
        }
        val (hasPassword, hasOtp, labels) = if (a11y != null) {
            detectSensitiveState(a11y, signals)
        } else {
            Triple(false, false, emptyList())
        }

        val blockReason = McpBridgePolicy.shouldBlockScreenshot(
            pkg = pkg,
            hasPasswordField = hasPassword,
            hasOtpSignal = hasOtp,
            visibleLabels = labels
        )
        val needsMasking = blockReason != null && McpBridgePolicy.isMaskOnlyBlockReason(blockReason)
        if (blockReason != null && !needsMasking) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "screenshot")
                .put("blocked", true)
                .put("reason", blockReason)
                .put("package", pkg)
                .put("message", "Screenshot blocked for privacy/security ($blockReason)")
        }

        val isSplitOtp = needsMasking && HandoffDetector.looksLikeSplitOtp(signals)
        // HandoffNodeSignal bounds are normalized 0..1000 screen coordinates.
        val maskBoxes = if (needsMasking) {
            signals.filter { s ->
                val validBounds = s.right > s.left && s.bottom > s.top
                val sensitiveInput = s.isPassword ||
                    (s.isEditable && McpBridgePolicy.isSensitiveLabelOrHint(s.haystack())) ||
                    (isSplitOtp && s.isEditable && s.width in 18..150 && s.height in 24..160 &&
                        (s.maxTextLength == 1 || s.maxTextLength == 2 || s.width <= 110))
                validBounds && sensitiveInput
            }
        } else {
            emptyList()
        }
        // Fail closed when sensitive password/OTP state has no locatable bounding box to redact.
        if (needsMasking && maskBoxes.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "screenshot")
                .put("blocked", true)
                .put("reason", "${blockReason}_no_bounds")
                .put("package", pkg)
                .put("message", "Screenshot blocked because sensitive input bounds could not be isolated")
        }

        val rawBmp: Bitmap? = try {
            CaptureService.instance?.captureBitmap()
                ?: a11y?.captureScreenshotBitmap(timeoutMs = 1100L)
        } catch (_: Exception) {
            null
        }
        if (rawBmp == null) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "screenshot")
                .put("package", pkg)
                .put("error", "Screenshot unavailable (FLAG_SECURE or capture/accessibility not ready)")
        }

        var scaled: Bitmap? = null
        var redactedBmp: Bitmap? = null
        val wantSom = args.optBoolean("som", args.optBoolean("set_of_mark", true))
        return try {
            // Mandatory post-capture sensitive re-check (closes race where bank/PIN/OTP opens mid-capture).
            val postPkg = PilotAccessibilityService.currentPackage
            val postSignals = if (a11y != null) {
                try { a11y.handoffSignals(100) } catch (_: Exception) { emptyList() }
            } else {
                emptyList()
            }
            val (postHasPassword, postHasOtp, postLabels) = if (a11y != null) {
                detectSensitiveState(a11y, postSignals)
            } else {
                Triple(false, false, emptyList())
            }
            val postBlockReason = McpBridgePolicy.shouldBlockScreenshot(
                pkg = postPkg,
                hasPasswordField = postHasPassword,
                hasOtpSignal = postHasOtp,
                visibleLabels = postLabels
            )
            val pkgChangedDuringCapture = pkg.isNotBlank() && postPkg.isNotBlank() && postPkg != pkg
            if (pkgChangedDuringCapture || (postBlockReason != null && (!needsMasking || !McpBridgePolicy.isMaskOnlyBlockReason(postBlockReason)))) {
                return JSONObject()
                    .put("status", "failed")
                    .put("tool", "screenshot")
                    .put("blocked", true)
                    .put("reason", if (pkgChangedDuringCapture) "screen_changed_during_capture" else (postBlockReason ?: "blocked_post_capture"))
                    .put("package", postPkg)
                    .put("message", "Screenshot blocked after capture re-check for privacy/security")
            }

            if (ModelClient.isNearBlack(rawBmp)) {
                return JSONObject()
                    .put("status", "failed")
                    .put("tool", "screenshot")
                    .put("blocked", true)
                    .put("reason", "secure_or_black_screen")
                    .put("package", pkg)
                    .put("message", "Screen appears secure (FLAG_SECURE) or blank; screenshot skipped")
            }
            val targetW = rawBmp.width.coerceAtMost(McpBridgePolicy.SCREENSHOT_MAX_WIDTH)
            val targetH = ((rawBmp.height.toLong() * targetW) / rawBmp.width.coerceAtLeast(1))
                .toInt().coerceAtLeast(1)
            val baseBmp = if (rawBmp.width > targetW) {
                Bitmap.createScaledBitmap(rawBmp, targetW, targetH, true).also { scaled = it }
            } else {
                rawBmp
            }
            val shouldDrawSom = wantSom && lastElements.isNotEmpty()
            val outBmp = if (needsMasking || shouldDrawSom) {
                val mutable = baseBmp.copy(Bitmap.Config.ARGB_8888, true)
                redactedBmp = mutable
                val canvas = Canvas(mutable)
                if (needsMasking) {
                    val paint = Paint().apply {
                        color = Color.BLACK
                        style = Paint.Style.FILL
                        isAntiAlias = false
                    }
                    val outW = mutable.width.toFloat()
                    val outH = mutable.height.toFloat()
                    val padPx = 8f
                    for (box in maskBoxes) {
                        val leftPx = (box.left * outW / 1000f - padPx).coerceAtLeast(0f)
                        val topPx = (box.top * outH / 1000f - padPx).coerceAtLeast(0f)
                        val rightPx = (box.right * outW / 1000f + padPx).coerceAtMost(outW)
                        val bottomPx = (box.bottom * outH / 1000f + padPx).coerceAtMost(outH)
                        if (rightPx > leftPx && bottomPx > topPx) {
                            canvas.drawRect(leftPx, topPx, rightPx, bottomPx, paint)
                        }
                    }
                }
                if (shouldDrawSom) {
                    drawSomBadges(mutable, lastElements, maskBoxes)
                }
                mutable
            } else {
                baseBmp
            }

            val bos = ByteArrayOutputStream(48 * 1024)
            outBmp.compress(Bitmap.CompressFormat.JPEG, McpBridgePolicy.SCREENSHOT_JPEG_QUALITY, bos)
            val jpegBytes = bos.toByteArray()
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)

            JSONObject()
                .put("status", "success")
                .put("tool", "screenshot")
                .put("package", pkg)
                .put("mimeType", "image/jpeg")
                .put("width", outBmp.width)
                .put("height", outBmp.height)
                .put("sizeBytes", jpegBytes.size)
                .put("redacted", needsMasking)
                .put("redactedBoxes", maskBoxes.size)
                .put("somBadges", shouldDrawSom)
                .put("imageBase64", b64)
                .put(
                    "message",
                    if (needsMasking) {
                        "Captured ${outBmp.width}x${outBmp.height} JPEG with ${maskBoxes.size} sensitive box(es) blacked out"
                    } else {
                        "Captured ${outBmp.width}x${outBmp.height} JPEG (${jpegBytes.size / 1024} KB)${if (shouldDrawSom) " + SoM badges" else ""}"
                    }
                )
        } finally {
            try { redactedBmp?.recycle() } catch (_: Exception) {}
            try { scaled?.recycle() } catch (_: Exception) {}
            try { rawBmp.recycle() } catch (_: Exception) {}
        }
    }

    private fun resolveCoords(
        a11y: PilotAccessibilityService,
        args: JSONObject
    ): Triple<Int, Int, String>? {
        val (w, h) = a11y.realScreenSize()
        val refOrId = args.optString("id", "").ifBlank { args.optString("ref", "") }.trim()
        if (refOrId.isNotEmpty()) {
            val found = lastShortIdMap[refOrId.lowercase()]
                ?: lastElements.firstOrNull { it.id.equals(refOrId, ignoreCase = true) }
                ?: run {
                    indexScreenElements(a11y, 200)
                    lastShortIdMap[refOrId.lowercase()]
                }
                ?: return null
            val px = ClickPrecisionGuard.normToPx(found.cx, w)
            val py = ClickPrecisionGuard.normToPx(found.cy, h)
            return Triple(px, py, found.label.ifBlank { refOrId })
        }
        if (args.has("x") && args.has("y")) {
            val rawX = args.optInt("x", -1)
            val rawY = args.optInt("y", -1)
            if (rawX < 0 || rawY < 0) return null
            val px = if (rawX <= 1000 && rawY <= 1000 && (w > 1000 || h > 1000)) {
                ClickPrecisionGuard.normToPx(rawX, w)
            } else {
                rawX.coerceIn(0, w - 1)
            }
            val py = if (rawX <= 1000 && rawY <= 1000 && (w > 1000 || h > 1000)) {
                ClickPrecisionGuard.normToPx(rawY, h)
            } else {
                rawY.coerceIn(0, h - 1)
            }
            val lbl = a11y.nodeTextAt(px, py)
            return Triple(px, py, lbl)
        }
        return null
    }

    private fun requireApprovalIfBanking(
        toolName: String,
        pkg: String,
        actionLabel: String,
        labels: List<String>,
        detail: String
    ): Boolean {
        val sessionApproved = McpApprovalCoordinator.isSessionApproved(pkg)
        if (!McpBridgePolicy.requiresApproval(toolName, pkg, actionLabel, labels, sessionApproved)) {
            return true
        }
        val isBank = McpBridgePolicy.isBankingOrPaymentApp(pkg, labels)
        val title = if (isBank) {
            "ব্যাংক/পেমেন্ট অ্যাপে দূরবর্তী $toolName"
        } else {
            "সংবেদনশীল অ্যাকশন ($toolName)"
        }
        return McpApprovalCoordinator.requestApprovalBlocking(
            context = appCtx,
            toolName = toolName,
            title = title,
            detail = "App: $pkg\n$detail",
            pkg = pkg,
            timeoutMs = McpBridgePolicy.APPROVAL_TIMEOUT_MS
        )
    }

    private fun performVerifiedTap(
        a11y: PilotAccessibilityService,
        toolName: String,
        px: Int,
        py: Int,
        label: String,
        args: JSONObject,
        extraFields: Map<String, Any> = emptyMap(),
        matchedEl: ScreenElement? = null
    ): JSONObject {
        val stepStartMs = System.currentTimeMillis()
        val isCacheReplay = args.optBoolean("_cacheReplay", false)
        val tierLabel = if (isCacheReplay) "Cache" else if (matchedEl?.id?.startsWith("o") == true) "OCR" else "Tree"
        val (w, h) = a11y.realScreenSize()

        // Single-pass before frame (eliminates duplicate screenSnapshot + screenElements tree walks!)
        val beforeFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val beforePkg = beforeFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        val beforeSeq = beforeFrame.seq
        val beforeSnap = beforeFrame.snapshot
        val beforeEls = beforeFrame.elements
        lastBeforeFp = stableScreenSig(beforePkg, beforeEls)
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }.ifEmpty {
            beforeEls.take(30).map { it.label }
        }
        val labels = listOf(label) + beforeLabels

        if (!requireApprovalIfBanking(toolName, beforePkg, label, labels, "Tap at ($px, $py) ${label.take(40)}")) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", toolName)
                .put("denied", true)
                .put("message", "User denied or approval timed out (90s) for sensitive action")
        }

        // Re-read live frame after approval wait to close TOCTOU window (screen/target may have switched).
        val postApprovalFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val postApprovalPkg = postApprovalFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        val postApprovalEls = postApprovalFrame.elements
        val postApprovalFp = stableScreenSig(postApprovalPkg, postApprovalEls)
        val isBankAction = McpBridgePolicy.isBankingOrPaymentApp(beforePkg, labels)
        val isHighRiskLabel = McpBridgePolicy.isHighRiskAction(label)

        // Magnetic precision snap against live elements + wrong-target collision guard (popup safety!)
        val normX = (px * 1000 / w.coerceAtLeast(1)).coerceIn(0, 1000)
        val normY = (py * 1000 / h.coerceAtLeast(1)).coerceIn(0, 1000)
        val expectedAction = AgentAction("tap", x = normX, y = normY, reason = label)
        val snappedAction = ClickPrecisionGuard.snapToExactLiveElement(expectedAction, matchedEl, postApprovalEls).action
        val finalPx = if (snappedAction.x >= 0 && snappedAction.y >= 0) ClickPrecisionGuard.normToPx(snappedAction.x, w) else px
        val finalPy = if (snappedAction.x >= 0 && snappedAction.y >= 0) ClickPrecisionGuard.normToPx(snappedAction.y, h) else py
        val liveLabelAtTarget = a11y.nodeTextAt(finalPx, finalPy)
        if (McpBridgePolicy.isToctouViolation(
                beforePkg = beforePkg,
                afterPkg = postApprovalPkg,
                expectedLabel = label,
                liveLabelAtTarget = liveLabelAtTarget,
                highRiskOrBank = isBankAction || isHighRiskLabel,
                beforeScreenSig = lastBeforeFp,
                afterScreenSig = postApprovalFp
            )
        ) {
            return attachAutoObserve(
                JSONObject()
                    .put("status", "failed")
                    .put("tool", toolName)
                    .put("collision", true)
                    .put("toctou", true)
                    .put("x", finalPx)
                    .put("y", finalPy)
                    .put("expectedLabel", SecretMasker.mask(label.take(40)))
                    .put("liveLabel", SecretMasker.mask(liveLabelAtTarget.take(40)))
                    .put("message", "Safety stop (TOCTOU): screen or target changed — fresh ui_tree & approval required"),
                a11y,
                args,
                postApprovalPkg,
                beforeLabels,
                cachedAfterFrame = postApprovalFrame
            )
        }

        val resolvedEl = matchedEl ?: beforeEls.firstOrNull { el ->
            el.left <= snappedAction.x && snappedAction.x <= el.right &&
                el.top <= snappedAction.y && snappedAction.y <= el.bottom
        }
        val highRiskConfirm = PointerSpringPhysics.isHighRiskConfirmLabel(label.ifBlank { liveLabelAtTarget })

        // Show Target-Lock magnetic box + spring cursor glide via shared overlay bus
        if (resolvedEl != null) {
            SharedPointerHud.showMcpTargetAndGlide(
                context = appCtx,
                px = finalPx,
                py = finalPy,
                label = label.ifBlank { liveLabelAtTarget },
                leftPx = ClickPrecisionGuard.normToPx(resolvedEl.left, w),
                topPx = ClickPrecisionGuard.normToPx(resolvedEl.top, h),
                rightPx = ClickPrecisionGuard.normToPx(resolvedEl.right, w),
                bottomPx = ClickPrecisionGuard.normToPx(resolvedEl.bottom, h),
                mode = PointerMode.ARROW,
                highRisk = highRiskConfirm
            )
        } else {
            SharedPointerHud.showMcpTargetAndGlide(
                context = appCtx,
                px = finalPx,
                py = finalPy,
                label = label.ifBlank { liveLabelAtTarget },
                mode = PointerMode.ARROW,
                highRisk = highRiskConfirm
            )
        }

        // Optional 1.5s Abort countdown before risky confirm/submit/send/pay taps
        if (highRiskConfirm && !SharedPointerHud.showAbortCountdownIfRisky(appCtx, label.ifBlank { liveLabelAtTarget })) {
            SharedPointerHud.clickPulse(appCtx, finalPx, finalPy, clearLockAfterMs = 0L)
            return JSONObject()
                .put("status", "failed")
                .put("tool", toolName)
                .put("aborted", true)
                .put("message", "User cancelled risky action during 1.5s safety countdown")
        }

        // Re-verify right before dispatch after 1.5s countdown (prevents TOCTOU popup injection).
        if (highRiskConfirm) {
            val preDispatchFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
            val preDispatchPkg = preDispatchFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
            val preDispatchFp = stableScreenSig(preDispatchPkg, preDispatchFrame.elements)
            val preDispatchLabel = a11y.nodeTextAt(finalPx, finalPy)
            if (McpBridgePolicy.isToctouViolation(
                    beforePkg = postApprovalPkg,
                    afterPkg = preDispatchPkg,
                    expectedLabel = label.ifBlank { liveLabelAtTarget },
                    liveLabelAtTarget = preDispatchLabel,
                    highRiskOrBank = true,
                    beforeScreenSig = postApprovalFp,
                    afterScreenSig = preDispatchFp
                )
            ) {
                SharedPointerHud.clickPulse(appCtx, finalPx, finalPy, clearLockAfterMs = 0L)
                return JSONObject()
                    .put("status", "failed")
                    .put("tool", toolName)
                    .put("collision", true)
                    .put("toctou", true)
                    .put("message", "Safety stop (TOCTOU): screen changed during safety countdown — fresh approval required")
            }
        }

        // Capture a safe semantic locator if not already populated by caller.
        if (lastStepSemantic == null) {
            val safeLbl = if (McpBridgePolicy.isSensitiveLabelOrHint(label)) "" else label.take(60)
            lastStepSemantic = SemanticLocator(
                label = safeLbl,
                resId = resolvedEl?.resId.orEmpty(),
                kind = resolvedEl?.kind.orEmpty(),
                zone = ActionCacheScreenFingerprint.zoneOf(snappedAction.x, snappedAction.y),
                cx = snappedAction.x,
                cy = snappedAction.y
            )
        }

        // WebView/browser-aware tap strategy: touch-first in WebViews/browsers, node-first (with resId!) on native apps
        val insideWebView = a11y.isInsideWebViewAt(finalPx, finalPy)
        val preferTouch = TapStrategy.preferTouchGesture(beforePkg, insideWebView)
        val resId = resolvedEl?.resId.orEmpty()
        val dispatched = if (preferTouch) {
            runGestureBlocking { done ->
                a11y.tap(finalPx.toFloat(), finalPy.toFloat(), longPress = false, onDone = done)
            } || ((resId.isNotEmpty() || label.length >= 2) && a11y.clickMatchingNode(resId, label, finalPx, finalPy, maxDistPx = 120)) ||
                a11y.clickAt(finalPx, finalPy)
        } else {
            ((resId.isNotEmpty() || label.length >= 2) && a11y.clickMatchingNode(resId, label, finalPx, finalPy, maxDistPx = 120)) ||
                runGestureBlocking { done ->
                    a11y.tap(finalPx.toFloat(), finalPy.toFloat(), longPress = false, onDone = done)
                } || a11y.clickAt(finalPx, finalPy)
        }
        SharedPointerHud.clickPulse(appCtx, finalPx, finalPy)

        val settlePolicy = AdaptiveSettlePolicy.forAction(
            action = "tap",
            fastTier = isCacheReplay,
            browser = preferTouch,
            hasTargetId = resId.isNotEmpty()
        )
        if (dispatched) a11y.awaitQuietSettle(beforeSeq, settlePolicy)

        var afterFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        var verify = McpBridgePolicy.evaluateActionResult(
            dispatched, beforePkg, afterFrame.pkg, beforeSnap, afterFrame.snapshot, beforeSeq, afterFrame.seq, toolName
        )

        // 1 fast on-device self-retry when safe tap had zero visible effect (NEVER for high-risk/banking taps!)
        var selfRetried = false
        val allowSelfRetry = McpBridgePolicy.shouldAllowTapSelfRetry(
            highRiskConfirm = highRiskConfirm,
            isHighRiskLabel = isHighRiskLabel || McpBridgePolicy.isHighRiskAction(liveLabelAtTarget),
            isBankingScreen = isBankAction,
            explicitNoSelfRetry = args.optBoolean("_noSelfRetry", false)
        )
        if (!verify.screenChanged && dispatched && allowSelfRetry) {
            val preRetrySeq = afterFrame.seq
            val ancestorOk = a11y.clickAncestorAt(finalPx, finalPy)
            val retryOk = if (ancestorOk) {
                true
            } else {
                val cands = SmartBoundRetryPlanner.generateCandidates(
                    action = snappedAction,
                    targetElement = resolvedEl,
                    allElements = beforeEls
                )
                val alt = cands.firstOrNull { rp -> rp.x != snappedAction.x || rp.y != snappedAction.y }
                if (alt != null) {
                    val ax = ClickPrecisionGuard.normToPx(alt.x, w)
                    val ay = ClickPrecisionGuard.normToPx(alt.y, h)
                    val altLbl = a11y.nodeTextAt(ax, ay)
                    if (label.length >= 2 && altLbl.length >= 2 &&
                        ClickPrecisionGuard.isWrongTargetCollision(label, altLbl)
                    ) {
                        false
                    } else {
                        SharedPointerHud.clickPulse(appCtx, ax, ay)
                        runGestureBlocking { done -> a11y.tap(ax.toFloat(), ay.toFloat(), longPress = false, onDone = done) }
                    }
                } else false
            }
            if (retryOk) {
                selfRetried = true
                a11y.awaitQuietSettle(preRetrySeq, SettlePolicy(quietMs = 55L, capMs = 360L))
                afterFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
                verify = McpBridgePolicy.evaluateActionResult(
                    true, beforePkg, afterFrame.pkg, beforeSnap, afterFrame.snapshot, beforeSeq, afterFrame.seq, toolName
                )
            }
        }

        val afterPkg = afterFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        lastAfterFp = stableScreenSig(afterPkg, afterFrame.elements)
        val stuck = stuckBrake.recordAndCheck(afterPkg, afterFrame.snapshot)
        val elapsedMs = (System.currentTimeMillis() - stepStartMs).coerceAtLeast(1L)
        McpTimingStats.record(elapsedMs, tierLabel)
        SharedPointerHud.showStatusPill(
            appCtx,
            PointerSpringPhysics.formatHudPill(elapsedMs, tierLabel, label.ifBlank { toolName }),
            showStop = !isCacheReplay
        )

        val out = JSONObject()
            .put("status", if (stuck) "stuck" else verify.status)
            .put("tool", toolName)
            .put("screenChanged", verify.screenChanged)
            .put("stuckLoop", stuck)
            .put("selfRetried", selfRetried)
            .put("elapsedMs", elapsedMs)
            .put("tier", tierLabel)
            .put("x", finalPx)
            .put("y", finalPy)
            .put("label", SecretMasker.mask(label.take(60)))
            .put("package", afterPkg)
            .put("message", if (stuck) StuckLoopBrake.STUCK_MESSAGE_BN else verify.message)
        for ((k, v) in extraFields) out.put(k, v)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels, cachedAfterFrame = afterFrame)
    }

    private fun execTap(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap")
                .put("error", "Accessibility service is not enabled")

        checkScreenFreshness(a11y, "tap", args)?.let { return it }

        val resolved = resolveCoords(a11y, args)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap")
                .put("error", "Provide valid (x, y) coordinates, short id (e.g. e3), or element ref from ui_tree")

        val (px, py, label) = resolved
        return performVerifiedTap(a11y, "tap", px, py, label, args)
    }

    private fun execTapId(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap_id")
                .put("error", "Accessibility service is not enabled")

        checkScreenFreshness(a11y, "tap_id", args)?.let { return it }

        val id = args.optString("id", "").ifBlank { args.optString("element_id", "") }.trim()
        if (id.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "tap_id")
                .put("error", "id (e.g. e1, e2...) is required")
        }
        val wrapped = JSONObject(args.toString()).put("id", id)
        val resolved = resolveCoords(a11y, wrapped)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap_id")
                .put("error", "Element id '$id' not found on current screen. Run ui_tree to refresh.")
        val (px, py, label) = resolved
        val matchedEl = lastShortIdMap[id.lowercase()]
            ?: lastElements.firstOrNull { it.id.equals(id, ignoreCase = true) }
        if (matchedEl != null) {
            val safeLbl = if (McpBridgePolicy.isSensitiveLabelOrHint(matchedEl.label) ||
                McpBridgePolicy.isSensitiveLabelOrHint(matchedEl.resId)
            ) "" else matchedEl.label.take(60)
            lastStepSemantic = SemanticLocator(
                label = safeLbl,
                resId = matchedEl.resId,
                kind = matchedEl.kind,
                zone = ActionCacheScreenFingerprint.zoneOf(matchedEl.cx, matchedEl.cy),
                cx = matchedEl.cx,
                cy = matchedEl.cy
            )
        }
        return performVerifiedTap(a11y, "tap_id", px, py, label, args, mapOf("id" to id), matchedEl = matchedEl)
    }

    private fun execTapByText(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap_by_text")
                .put("error", "Accessibility service is not enabled")

        checkScreenFreshness(a11y, "tap_by_text", args)?.let { return it }

        val query = args.optString("text", "").trim()
        if (query.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "tap_by_text")
                .put("error", "text is required")
        }
        val exact = args.optBoolean("exact", false)
        val index = args.optInt("index", 0)
        val (indexed, _) = indexScreenElements(a11y, 200)

        // When replaying from Action Cache v2, prefer semantic locator ranking (resId/label/zone/kind).
        val semResId = args.optString("_semanticResId", "")
        val semKind = args.optString("_semanticKind", "")
        val semZone = args.optString("_semanticZone", "")
        val semanticMatch = if (semResId.isNotBlank() || semKind.isNotBlank() || semZone.isNotBlank()) {
            McpActionCachePolicy.matchSemanticNode(
                indexed,
                SemanticLocator(
                    label = query,
                    resId = semResId,
                    kind = semKind,
                    zone = semZone,
                    cx = args.optInt("_semanticCx", -1),
                    cy = args.optInt("_semanticCy", -1)
                )
            )
        } else null

        val match = semanticMatch
            ?: McpUiFormatter.findByText(indexed, query, exact = exact, index = index)
            ?: return attachAutoObserve(
                JSONObject()
                    .put("status", "failed")
                    .put("tool", "tap_by_text")
                    .put("error", "No visible element matched text '$query'"),
                a11y,
                args,
                PilotAccessibilityService.currentPackage,
                indexed.map { it.safeLabel }
            )

        lastStepSemantic = SemanticLocator(
            label = if (match.safeLabel.startsWith("[REDACTED]", ignoreCase = true)) "" else match.safeLabel.take(60),
            resId = match.resId,
            kind = match.kind,
            zone = ActionCacheScreenFingerprint.zoneOf(match.cx, match.cy),
            cx = match.cx,
            cy = match.cy
        )
        val (w, h) = a11y.realScreenSize()
        val px = ClickPrecisionGuard.normToPx(match.cx, w)
        val py = ClickPrecisionGuard.normToPx(match.cy, h)
        val matchedEl = lastShortIdMap[match.shortId.lowercase()]
        return performVerifiedTap(
            a11y = a11y,
            toolName = "tap_by_text",
            px = px,
            py = py,
            label = match.safeLabel,
            args = args,
            extraFields = mapOf("matchedId" to match.shortId, "query" to query),
            matchedEl = matchedEl
        )
    }

    private fun execTypeText(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("error", "Accessibility service is not enabled")

        checkScreenFreshness(a11y, "type_text", args)?.let { return it }

        val text = args.optString("text", "")
        if (text.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("error", "text argument is empty")
        }
        val clearFirst = args.optBoolean("clear_first", true)
        val resolved = resolveCoords(a11y, args)
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }.ifEmpty {
            a11y.screenElements(25).map { it.label }
        }
        val labels = listOfNotNull(resolved?.third) + beforeLabels

        if (a11y.focusedIsPassword()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("blocked", true)
                .put("message", "Refused to type into a password/OTP field")
        }

        val maskedPreview = SecretMasker.maskShort(text, 40)
        if (!requireApprovalIfBanking("type_text", beforePkg, resolved?.third.orEmpty(), labels, "Type text: $maskedPreview")) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("denied", true)
                .put("message", "User denied or approval timed out (90s) for sensitive action")
        }

        val beforeFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val beforeSeq = beforeFrame.seq
        val beforeSnap = beforeFrame.snapshot
        if (resolved != null) {
            SharedPointerHud.showMcpTargetAndGlide(appCtx, resolved.first, resolved.second, resolved.third, mode = PointerMode.I_BEAM)
        } else {
            SharedPointerHud.setMode(appCtx, PointerMode.I_BEAM)
        }
        val result = if (clearFirst || resolved != null) {
            a11y.clearInputAndType(
                text = text,
                px = resolved?.first ?: -1,
                py = resolved?.second ?: -1,
                preferIme = true
            )
        } else {
            val ok = a11y.typeText(text)
            PilotAccessibilityService.TypeAttemptResult(ok, "", a11y.focusedInputText().orEmpty(), false, "a11y_type")
        }

        if (result.method == "blocked_sensitive") {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("blocked", true)
                .put("message", "Target input is sensitive (password/OTP); typing blocked")
        }

        if (result.ok) {
            a11y.awaitQuietSettle(beforeSeq, AdaptiveSettlePolicy.forAction("type", fastTier = true, browser = false))
        }
        val afterFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val verify = McpBridgePolicy.evaluateActionResult(
            result.ok, beforePkg, afterFrame.pkg, beforeSnap, afterFrame.snapshot, beforeSeq, afterFrame.seq, "type_text"
        )
        SharedPointerHud.setMode(appCtx, PointerMode.ARROW)
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "type_text")
            .put("screenChanged", verify.screenChanged)
            .put("method", result.method)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels, cachedAfterFrame = afterFrame)
    }

    private fun execSwipe(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "swipe")
                .put("error", "Accessibility service is not enabled")

        val (w, h) = a11y.realScreenSize()
        val direction = args.optString("direction", "").trim().lowercase()
        val coords = if (direction.isNotEmpty()) {
            when (direction) {
                "up" -> listOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.25f)
                "down" -> listOf(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.78f)
                "left" -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
                "right" -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
                else -> return JSONObject()
                    .put("status", "failed")
                    .put("tool", "swipe")
                    .put("error", "Invalid direction: $direction (use up/down/left/right)")
            }
        } else if (args.has("x1") && args.has("y1") && args.has("x2") && args.has("y2")) {
            fun toPx(v: Int, axisMax: Int): Float =
                if (v in 0..1000 && axisMax > 1000) v * axisMax / 1000f else v.coerceIn(0, axisMax).toFloat()
            listOf(
                toPx(args.optInt("x1"), w),
                toPx(args.optInt("y1"), h),
                toPx(args.optInt("x2"), w),
                toPx(args.optInt("y2"), h)
            )
        } else {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "swipe")
                .put("error", "Provide direction or (x1, y1, x2, y2)")
        }

        val beforeFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val beforePkg = beforeFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }.ifEmpty { beforeFrame.elements.take(30).map { it.label } }
        val beforeFp = stableScreenSig(beforePkg, beforeFrame.elements)
        val swipeSessionApproved = McpApprovalCoordinator.isSessionApproved(beforePkg)
        if (McpBridgePolicy.requiresSwipeApproval(beforePkg, beforeLabels, swipeSessionApproved)) {
            val isBank = McpBridgePolicy.isBankingOrPaymentApp(beforePkg, beforeLabels)
            val approved = McpApprovalCoordinator.requestApprovalBlocking(
                context = appCtx,
                toolName = "swipe",
                title = if (isBank) "ব্যাংক/পেমেন্ট অ্যাপে দূরবর্তী swipe" else "সংবেদনশীল swipe অ্যাকশন",
                detail = "App: $beforePkg\nSwipe ${direction.ifBlank { "(${coords[0].toInt()},${coords[1].toInt()})→(${coords[2].toInt()},${coords[3].toInt()})" }}",
                pkg = beforePkg,
                timeoutMs = McpBridgePolicy.APPROVAL_TIMEOUT_MS
            )
            if (!approved) {
                return JSONObject()
                    .put("status", "failed")
                    .put("tool", "swipe")
                    .put("denied", true)
                    .put("message", "User denied or approval timed out (90s) for sensitive swipe")
            }
            val postFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
            val postPkg = postFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
            val postFp = stableScreenSig(postPkg, postFrame.elements)
            if (McpBridgePolicy.isToctouViolation(beforePkg, postPkg, "", "", true, beforeFp, postFp)) {
                return JSONObject()
                    .put("status", "failed")
                    .put("tool", "swipe")
                    .put("toctou", true)
                    .put("message", "Safety stop (TOCTOU): screen changed while awaiting swipe approval")
            }
        }
        SharedPointerHud.showMcpTargetAndGlide(appCtx, coords[0].toInt(), coords[1].toInt(), "Swipe", mode = PointerMode.GRAB)
        val dispatched = runGestureBlocking { done ->
            a11y.swipe(coords[0], coords[1], coords[2], coords[3], onDone = done)
        }
        SharedPointerHud.setMode(appCtx, PointerMode.ARROW)
        if (dispatched) {
            a11y.awaitQuietSettle(beforeFrame.seq, AdaptiveSettlePolicy.forAction("scroll_down", fastTier = false, browser = false))
        }
        val afterFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val verify = McpBridgePolicy.evaluateActionResult(
            dispatched, beforePkg, afterFrame.pkg, beforeFrame.snapshot, afterFrame.snapshot, beforeFrame.seq, afterFrame.seq, "swipe"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "swipe")
            .put("screenChanged", verify.screenChanged)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels, cachedAfterFrame = afterFrame)
    }

    private fun execOpenApp(args: JSONObject): JSONObject {
        val pkg = args.optString("package_name", "").trim()
        if (pkg.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "open_app")
                .put("error", "package_name is required")
        }
        val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(pkg)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "open_app")
                .put("error", "App not installed or not launchable: $pkg")

        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val a11y = PilotAccessibilityService.instance
        val beforeSeq = a11y?.currentUiSeq() ?: 0L
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appCtx.startActivity(launchIntent)

        // Wait up to 2.5s and verify foreground app changed to target package.
        val deadline = System.currentTimeMillis() + 2_500L
        var current = PilotAccessibilityService.currentPackage
        while (System.currentTimeMillis() < deadline && current != pkg) {
            if (a11y != null) a11y.awaitUiEvent(beforeSeq, 350L)
            else Thread.sleep(250L)
            current = PilotAccessibilityService.currentPackage
        }
        stuckBrake.reset()
        val status = when {
            current == pkg -> "success"
            beforePkg != current && current.isNotBlank() -> "unknown"
            a11y == null -> "unknown"
            else -> "unknown"
        }
        val out = JSONObject()
            .put("status", status)
            .put("tool", "open_app")
            .put("requestedPackage", pkg)
            .put("currentPackage", current)
            .put("screenChanged", current != beforePkg)
            .put(
                "message",
                if (status == "success") "Opened $pkg"
                else "Launch intent sent for $pkg (foreground reports: ${current.ifBlank { "unknown" }})"
            )
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
    }

    private fun execPressBack(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_back")
                .put("error", "Accessibility service is not enabled")
        val beforeFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val beforePkg = beforeFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val ok = a11y.back()
        if (ok) {
            a11y.awaitQuietSettle(beforeFrame.seq, AdaptiveSettlePolicy.forAction("tap", fastTier = false, browser = false))
        }
        val afterFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        if (afterFrame.pkg != beforePkg) stuckBrake.reset()
        val verify = McpBridgePolicy.evaluateActionResult(
            ok, beforePkg, afterFrame.pkg, beforeFrame.snapshot, afterFrame.snapshot, beforeFrame.seq, afterFrame.seq, "press_back"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "press_back")
            .put("screenChanged", verify.screenChanged)
            .put("package", afterFrame.pkg)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels, cachedAfterFrame = afterFrame)
    }

    private fun execPressHome(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_home")
                .put("error", "Accessibility service is not enabled")
        val beforeFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        val beforePkg = beforeFrame.pkg.ifBlank { PilotAccessibilityService.currentPackage }
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val ok = a11y.home()
        if (ok) {
            a11y.awaitQuietSettle(beforeFrame.seq, AdaptiveSettlePolicy.forAction("tap", fastTier = false, browser = false))
        }
        val afterFrame = a11y.screenFrame(limit = FRESHNESS_ELEMENT_LIMIT, snapshotLimit = 80)
        stuckBrake.reset()
        val verify = McpBridgePolicy.evaluateActionResult(
            ok, beforePkg, afterFrame.pkg, beforeFrame.snapshot, afterFrame.snapshot, beforeFrame.seq, afterFrame.seq, "press_home"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "press_home")
            .put("screenChanged", verify.screenChanged)
            .put("package", afterFrame.pkg)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels, cachedAfterFrame = afterFrame)
    }

    /**
     * Execute multiple action steps inside a single MCP round-trip (max 8 steps).
     * Stops immediately on privacy block, banking denial, or (when stop_on_error=true) failure.
     * Returns ONE compact `uiSummary` at the end to minimize round-trips & token usage.
     */
    private fun execBatchActions(args: JSONObject): JSONObject {
        val steps = args.optJSONArray("steps")
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "batch_actions")
                .put("error", "steps array is required")
        if (steps.length() == 0) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "batch_actions")
                .put("error", "steps array is empty")
        }
        val count = steps.length().coerceAtMost(McpUiFormatter.MAX_BATCH_STEPS)
        val stopOnError = args.optBoolean("stop_on_error", true)
        val observeAfter = args.optBoolean("observe_after", true)
        val a11y = PilotAccessibilityService.instance
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }

        val allowedBatchTools = setOf(
            "tap", "tap_id", "tap_by_text", "type_text", "swipe", "scroll_until_text",
            "wait_for_text", "press_key", "open_app", "open_url", "open_settings_panel",
            "chrome_open", "chrome_tab_action", "chrome_find_in_page",
            "press_back", "press_home", "wait"
        )
        val results = JSONArray()
        var aborted = false
        var overallStatus = "success"

        for (i in 0 until count) {
            val stepObj = steps.optJSONObject(i) ?: continue
            val tool = stepObj.optString("tool", "").ifBlank { stepObj.optString("name", "") }.trim()
            val stepArgs = JSONObject((stepObj.optJSONObject("args") ?: stepObj.optJSONObject("arguments") ?: JSONObject()).toString())
            // Skip intermediate auto-observe inside a batch; attach once at the end.
            stepArgs.put("observe", false)
            // Only enforce caller's screen_version on step 0; subsequent steps mutate the screen.
            if (i > 0) stepArgs.remove("screen_version")

            if (tool !in allowedBatchTools) {
                results.put(
                    JSONObject()
                        .put("step", i + 1)
                        .put("tool", tool)
                        .put("status", "failed")
                        .put("error", "Tool '$tool' is not allowed inside batch_actions")
                )
                overallStatus = "failed"
                if (stopOnError) {
                    aborted = true
                    break
                }
                continue
            }

            val stepRes = execute(tool, stepArgs)
            results.put(
                JSONObject()
                    .put("step", i + 1)
                    .put("tool", tool)
                    .put("status", stepRes.optString("status", "unknown"))
                    .put("message", stepRes.optString("message", stepRes.optString("error", "")))
            )
            val blocked = stepRes.optBoolean("blocked", false)
            val denied = stepRes.optBoolean("denied", false)
            val stale = stepRes.optBoolean("staleScreen", false)
            val stuck = stepRes.optBoolean("stuckLoop", false)
            val failed = stepRes.optString("status") == "failed"

            if (blocked || denied || stale || stuck) {
                overallStatus = if (stuck) "stuck" else if (stale) "stale" else "failed"
                aborted = true
                break
            }
            if (failed && stopOnError) {
                overallStatus = "failed"
                aborted = true
                break
            }
        }

        val out = JSONObject()
            .put("status", overallStatus)
            .put("tool", "batch_actions")
            .put("executedSteps", results.length())
            .put("totalRequested", count)
            .put("aborted", aborted)
            .put("results", results)
            .put(
                "message",
                if (aborted) "Batch stopped at step ${results.length()}/$count"
                else "Executed ${results.length()} batch step(s)"
            )
        if (observeAfter && a11y != null) {
            out.put("uiSummary", buildUiSummary(a11y, beforePkg, beforeLabels, limit = FRESHNESS_ELEMENT_LIMIT))
        }
        return out
    }

    /**
     * Fast-path tool: scroll on-device until target text appears (max 10 scrolls).
     * Stops early if scrolling reaches the end of the page (unchanged snapshot).
     */
    private fun execScrollUntilText(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "scroll_until_text")
                .put("error", "Accessibility service is not enabled")

        val query = args.optString("text", "").trim()
        if (query.isEmpty()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "scroll_until_text")
                .put("error", "text is required")
        }
        val exact = args.optBoolean("exact", false)
        val direction = args.optString("direction", "up").trim().lowercase().let {
            if (it in setOf("up", "down", "left", "right")) it else "up"
        }
        val maxScrolls = args.optInt("max_scrolls", 6).coerceIn(1, 10)
        val tapWhenFound = args.optBoolean("tap_when_found", false)
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val (w, h) = a11y.realScreenSize()

        val coords = when (direction) {
            "down" -> listOf(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.78f)
            "left" -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
            "right" -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.25f)
        }

        var scrollsDone = 0
        var lastSnap = ""
        var sameCount = 0

        for (attempt in 0..maxScrolls) {
            val (indexed, _) = indexScreenElements(a11y, 180)
            val match = McpUiFormatter.findByText(indexed, query, exact = exact)
            if (match != null) {
                if (tapWhenFound) {
                    val px = ClickPrecisionGuard.normToPx(match.cx, w)
                    val py = ClickPrecisionGuard.normToPx(match.cy, h)
                    return performVerifiedTap(
                        a11y = a11y,
                        toolName = "scroll_until_text",
                        px = px,
                        py = py,
                        label = match.safeLabel,
                        args = args,
                        extraFields = mapOf("found" to true, "scrolls" to scrollsDone, "matchedId" to match.shortId),
                        matchedEl = lastShortIdMap[match.shortId.lowercase()]
                    )
                }
                val out = JSONObject()
                    .put("status", "success")
                    .put("tool", "scroll_until_text")
                    .put("found", true)
                    .put("scrolls", scrollsDone)
                    .put("matchedId", match.shortId)
                    .put("label", SecretMasker.mask(match.safeLabel.take(60)))
                    .put("message", "Found '${query}' (${match.shortId}) after $scrollsDone scroll(s)")
                return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
            }
            if (attempt == maxScrolls) break
            val curSnap = a11y.screenSnapshot(80)
            if (curSnap.isNotBlank() && curSnap == lastSnap) {
                sameCount++
                if (sameCount >= 2) break
            } else {
                sameCount = 0
            }
            lastSnap = curSnap
            val beforeSeq = a11y.currentUiSeq()
            val ok = runGestureBlocking { done ->
                a11y.swipe(coords[0], coords[1], coords[2], coords[3], onDone = done)
            }
            scrollsDone++
            if (ok) {
                a11y.awaitQuietSettle(beforeSeq, AdaptiveSettlePolicy.forAction("scroll_down", fastTier = true, browser = false))
            }
        }

        val out = JSONObject()
            .put("status", "failed")
            .put("tool", "scroll_until_text")
            .put("found", false)
            .put("scrolls", scrollsDone)
            .put("stuckLoop", sameCount >= 2)
            .put("message", "Could not find '$query' after $scrollsDone scroll(s)")
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
    }

    /**
     * Fast-path tool: open a safe HTTPS URL directly (blocks http/javascript/file/content/credentials).
     */
    private fun execOpenUrl(args: JSONObject): JSONObject {
        val rawUrl = args.optString("url", "").trim()
        val check = OpenUrlPolicy.validate(rawUrl)
        if (!check.allowed) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "open_url")
                .put("blocked", true)
                .put("reason", check.reason)
                .put("message", "Blocked unsafe URL (${check.reason}). Only https:// URLs without credentials are allowed.")
        }
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val a11y = PilotAccessibilityService.instance
        val beforeSeq = a11y?.currentUiSeq() ?: 0L
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(check.normalizedUrl))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appCtx.startActivity(intent)
            if (a11y != null) {
                a11y.awaitQuietSettle(beforeSeq, SettlePolicy(quietMs = 110L, capMs = 1600L))
            }
            val afterPkg = PilotAccessibilityService.currentPackage
            stuckBrake.reset()
            val out = JSONObject()
                .put("status", "success")
                .put("tool", "open_url")
                .put("url", check.normalizedUrl)
                .put("currentPackage", afterPkg)
                .put("screenChanged", afterPkg != beforePkg)
                .put("message", "Opened URL in browser/app")
            attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
        } catch (e: Exception) {
            JSONObject()
                .put("status", "failed")
                .put("tool", "open_url")
                .put("error", e.message ?: "Could not open URL")
        }
    }

    private fun runGestureBlocking(block: ((Boolean) -> Unit) -> Unit): Boolean {
        val latch = CountDownLatch(1)
        val okRef = AtomicBoolean(false)
        val runner = Runnable {
            try {
                block { ok ->
                    okRef.set(ok)
                    latch.countDown()
                }
            } catch (_: Exception) {
                okRef.set(false)
                latch.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) runner.run()
        else Handler(Looper.getMainLooper()).post(runner)
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return okRef.get()
    }

    /** MCP tool: animate sanitized glowing pen art (heart/star/flower/butterfly/smiley/text/custom) over any screen. */
    private fun execDrawScreenArt(args: JSONObject): JSONObject {
        val presetRaw = args.optString("preset", "heart").trim().lowercase()
        val preset = ArtPreset.entries.firstOrNull { it.id == presetRaw } ?: ArtPreset.HEART
        val text = args.optString("text", "").trim().take(28)
        val colorHex = args.optString("color", "#FFFB7185").trim()
        val durationMs = args.optLong("duration_ms", 4000L).coerceIn(1800L, 6000L)
        val customStrokes = ArrayList<List<Int>>()
        args.optJSONArray("points")?.let { arr ->
            val flat = ArrayList<Int>(arr.length().coerceAtMost(CompanionArtGenerator.MAX_POINTS_PER_STROKE * 2))
            for (i in 0 until arr.length().coerceAtMost(CompanionArtGenerator.MAX_POINTS_PER_STROKE * 2)) {
                flat.add(arr.optInt(i, -1))
            }
            CompanionArtGenerator.sanitizeCustomPoints(flat)?.let { customStrokes.add(it) }
        }
        val effectivePreset = if (customStrokes.isNotEmpty()) ArtPreset.CUSTOM
        else if (text.isNotBlank() && presetRaw == "text") ArtPreset.TEXT
        else preset
        val msg = SharedCompanionBus.perform(
            CompanionAction.DrawArt(
                preset = effectivePreset,
                text = text,
                colorHex = colorHex,
                durationMs = durationMs,
                customStrokes = customStrokes
            ),
            fromMcp = true
        ) ?: return JSONObject()
            .put("status", "failed")
            .put("tool", "draw_screen_art")
            .put("error", "Skydive Cat companion is not attached yet. Open DivePilot once to enable.")
        val failed = msg.startsWith("Stealth ") || msg.startsWith("আগে Overlay") ||
            msg.startsWith("একটু অপেক্ষা") || msg.startsWith("আঁকার ডেটা")
        return JSONObject()
            .put("status", if (failed) "failed" else "success")
            .put("tool", "draw_screen_art")
            .put("preset", effectivePreset.id)
            .put(if (failed) "error" else "message", msg)
            .put("message", msg)
    }

    /** MCP tool: trigger Skydive Cat dance/sing/pet/sleep/wake/hide/show/stop performance. */
    private fun execCompanionPerform(args: JSONObject): JSONObject {
        val raw = args.optString("action", "dance").trim().lowercase()
        val action: CompanionAction = when (raw) {
            "dance" -> {
                val styleRaw = args.optString("style", "bounce").trim().lowercase()
                val style = DanceStyle.entries.firstOrNull { it.id == styleRaw } ?: DanceStyle.BOUNCE
                CompanionAction.Dance(style, args.optLong("duration_ms", 4500L).coerceIn(2200L, 7000L))
            }
            "sing", "lullaby" -> {
                val melody = if (raw == "lullaby" || args.optString("melody") == "lullaby") SynthMelody.LULLABY
                else SynthMelody.HAPPY_CHIME
                CompanionAction.Sing(melody = melody, speakRhyme = args.optBoolean("rhyme", false))
            }
            "pet", "meow" -> CompanionAction.Pet
            "feed", "fish" -> CompanionAction.Feed
            "festive", "sparkles", "confetti" -> CompanionAction.FestiveFx(
                FestiveKind.SPARKLE_RAIN,
                args.optLong("duration_ms", 4200L).coerceIn(2500L, 6500L)
            )
            "petals" -> CompanionAction.FestiveFx(
                FestiveKind.PETAL_SHOWER,
                args.optLong("duration_ms", 4200L).coerceIn(2500L, 6500L)
            )
            "chase", "laser" -> CompanionAction.PlayChase(
                ChaseKind.LASER_DOT,
                args.optLong("duration_ms", 6000L).coerceIn(3000L, 8000L)
            )
            "butterfly" -> CompanionAction.PlayChase(
                ChaseKind.BUTTERFLY,
                args.optLong("duration_ms", 6000L).coerceIn(3000L, 8000L)
            )
            "skin" -> {
                val skinId = args.optString("skin", "cat").trim().lowercase()
                CompanionAction.SwitchSkin(CompanionSkin.fromId(skinId))
            }
            "sleep" -> CompanionAction.Sleep
            "wake" -> CompanionAction.Wake
            "hide" -> CompanionAction.Hide
            "show" -> CompanionAction.Show
            "stop" -> CompanionAction.StopPerform
            else -> return JSONObject()
                .put("status", "failed")
                .put("tool", "companion_perform")
                .put("error", "Unsupported action '$raw'. Use dance/sing/lullaby/pet/feed/festive/sparkles/petals/chase/laser/butterfly/skin/sleep/wake/hide/show/stop.")
        }
        val msg = SharedCompanionBus.perform(action, fromMcp = true)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "companion_perform")
                .put("error", "Skydive Cat companion is not attached yet.")
        val failed = msg.startsWith("Stealth ") || msg.startsWith("আগে Overlay") ||
            msg.startsWith("একটু অপেক্ষা")
        return JSONObject()
            .put("status", if (failed) "failed" else "success")
            .put("tool", "companion_perform")
            .put("action", raw)
            .put(if (failed) "error" else "message", msg)
            .put("message", msg)
    }

    /** MCP tool: smart Chrome opener with tab reuse vs new tab & Chrome App-Link lock. */
    private fun execChromeOpen(args: JSONObject): JSONObject {
        val target = args.optString("url", args.optString("query", "")).trim()
        val modeRaw = args.optString("mode", "reuse").trim().lowercase()
        val mode = if (modeRaw == "new_tab" || modeRaw == "new") ChromeTabMode.NEW_TAB else ChromeTabMode.REUSE
        val preferChrome = args.optBoolean("prefer_chrome", true)
        val group = args.optString("group", "default")
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val a11y = PilotAccessibilityService.instance
        val out = ChromeController.openSmart(appCtx, target, mode, preferChrome, group, a11y)
        if (out.optString("status") == "success") {
            stuckBrake.reset()
            return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
        }
        return out
    }

    /** MCP tool: Chrome tab lifecycle & specialist actions (new/close/switch/reload/desktop_site/list_tabs/back/dismiss_popup/cdp_status). */
    private fun execChromeTabAction(args: JSONObject): JSONObject {
        val action = args.optString("action", "list_tabs").trim().lowercase()
        if (action == "cdp_status") {
            return ChromeCdpBridge.status(appCtx, Settings(appCtx).chromeCdpEnabled)
                .put("status", "success")
                .put("tool", "chrome_tab_action")
                .put("action", "cdp_status")
        }
        val query = args.optString("query", args.optString("tab", ""))
        val a11y = PilotAccessibilityService.instance
        val out = ChromeController.performTabAction(appCtx, a11y, action, query)
        if (out.optString("status") == "success" && action != "list_tabs") {
            stuckBrake.reset()
        }
        return out
    }
}
