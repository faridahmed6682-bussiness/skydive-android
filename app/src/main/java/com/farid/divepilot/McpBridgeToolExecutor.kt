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

    fun resolveDecision(requestId: String, decision: ApprovalDecision) {
        val current = _pending.value
        if (current != null && current.id != requestId) return
        if (decision == ApprovalDecision.ALLOW_APP_10_MIN && current != null) {
            grantSessionApproval(current.pkg)
        }
        val cb = activeCallback
        activeCallback = null
        _pending.value = null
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
                if (decision == ApprovalDecision.ALLOW_APP_10_MIN) {
                    grantSessionApproval(pkg)
                }
                allowed.set(decision != ApprovalDecision.DENY)
                if (_pending.value?.id == id) {
                    _pending.value = null
                }
                activeCallback = null
                overlay?.hideApproval()
                latch.countDown()
            }
        }

        val startedAt = System.currentTimeMillis()
        activeCallback = complete
        _pending.value = McpApprovalRequest(
            id = id,
            toolName = toolName,
            title = title,
            detail = detail,
            pkg = pkg,
            expiresAtMs = startedAt + timeoutMs
        )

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
                "screenshot" -> execScreenshot()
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
                    attachObserve = { target, a11y, a, bp, bl -> attachAutoObserve(target, a11y, a, bp, bl) }
                )
                "device_status" -> McpProToolHandlers.execDeviceStatus(appCtx)
                "list_skills" -> McpProToolHandlers.execListSkills(appCtx, args)
                "run_skill" -> McpProToolHandlers.execRunSkill(appCtx, args, this)
                "press_back" -> execPressBack(args)
                "press_home" -> execPressHome(args)
                "batch_actions" -> execBatchActions(args)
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

        // Record safe successful actions + semantic locator into Action Cache v2 when a Muse session is active.
        val succeeded = result.optString("status") == "success" &&
            !result.optBoolean("blocked", false) &&
            !result.optBoolean("denied", false)
        if (toolName !in setOf("batch_actions", "run_skill", "list_skills", "list_apps", "device_status", "wait_for_text")) {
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
        preFetchedSignals: List<HandoffNodeSignal>? = null
    ): Triple<Boolean, Boolean, List<String>> {
        val focusedSensitive = try { a11y.focusedIsPassword() } catch (_: Exception) { false }
        val signals = preFetchedSignals ?: try { a11y.handoffSignals(100) } catch (_: Exception) { emptyList() }
        val hasPassword = focusedSensitive || signals.any { it.isPassword }
        val hasOtp = signals.any { s ->
            if (!s.isEditable) return@any false
            val low = s.haystack()
            "otp" in low || "ওটিপি" in low || "verification code" in low || "one-time" in low || "sms code" in low
        } || HandoffDetector.looksLikeSplitOtp(signals)
        val labels = try {
            a11y.screenElements(60).map { it.label }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
        return Triple(hasPassword, hasOtp, labels)
    }

    private fun indexScreenElements(
        a11y: PilotAccessibilityService,
        limit: Int
    ): Pair<List<IndexedUiNode>, Map<String, ScreenElement>> {
        val elements = a11y.screenElements(limit)
        lastElements = elements
        val idMap = LinkedHashMap<String, ScreenElement>(elements.size * 2)
        val indexed = ArrayList<IndexedUiNode>(elements.size)

        for ((idx, el) in elements.withIndex()) {
            val shortId = "e${idx + 1}"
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

    private fun buildUiSummary(
        a11y: PilotAccessibilityService,
        beforePkg: String,
        beforeLabels: List<String>,
        limit: Int = FRESHNESS_ELEMENT_LIMIT
    ): JSONObject {
        val (indexed, _) = indexScreenElements(a11y, limit)
        val afterPkg = PilotAccessibilityService.currentPackage
        val afterLabels = indexed.map { it.safeLabel }.filter { it.isNotBlank() }
        val delta = McpUiFormatter.computeDelta(beforePkg, afterPkg, beforeLabels, afterLabels)
        val compact = McpUiFormatter.toCompactText(indexed, McpUiFormatter.MAX_COMPACT_LINES)
        val (hasPassword, hasOtp, _) = detectSensitiveState(a11y)
        val sensitive = McpBridgePolicy.isBlockedScreenshotPackage(afterPkg) || hasPassword || hasOtp
        lastObservedPkg = afterPkg
        lastObservedLabels = afterLabels
        val ver = currentScreenVersion(afterPkg, lastElements.take(FRESHNESS_ELEMENT_LIMIT))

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

    private fun attachAutoObserve(
        target: JSONObject,
        a11y: PilotAccessibilityService?,
        args: JSONObject,
        beforePkg: String,
        beforeLabels: List<String>,
        defaultObserve: Boolean = true
    ): JSONObject {
        val shouldObserve = args.optBoolean("observe", defaultObserve)
        if (!shouldObserve || a11y == null) return target
        val summary = buildUiSummary(a11y, beforePkg, beforeLabels, limit = FRESHNESS_ELEMENT_LIMIT)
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
        val (indexed, _) = indexScreenElements(a11y, limit)
        val (w, h) = a11y.realScreenSize()
        val afterPkg = PilotAccessibilityService.currentPackage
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
        val signals = try { a11y.handoffSignals(40) } catch (_: Exception) { emptyList() }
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
            .put("delta", delta)
            .put("compactText", McpUiFormatter.toCompactText(indexed, McpUiFormatter.MAX_COMPACT_LINES))
            .put("elements", arr)
            .put("redactedFields", redactedInputs)
            .put("message", "Returned ${arr.length()} UI elements (screenVersion=$ver); sensitive values redacted")
    }

    private fun execScreenshot(): JSONObject {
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
        return try {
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
            val outBmp = if (needsMasking) {
                val mutable = baseBmp.copy(Bitmap.Config.ARGB_8888, true)
                redactedBmp = mutable
                val canvas = Canvas(mutable)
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
                .put("imageBase64", b64)
                .put(
                    "message",
                    if (needsMasking) {
                        "Captured ${outBmp.width}x${outBmp.height} JPEG with ${maskBoxes.size} sensitive box(es) blacked out"
                    } else {
                        "Captured ${outBmp.width}x${outBmp.height} JPEG (${jpegBytes.size / 1024} KB)"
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
            val px = (found.cx * w / 1000).coerceIn(0, w - 1)
            val py = (found.cy * h / 1000).coerceIn(0, h - 1)
            return Triple(px, py, found.label.ifBlank { refOrId })
        }
        if (args.has("x") && args.has("y")) {
            val rawX = args.optInt("x", -1)
            val rawY = args.optInt("y", -1)
            if (rawX < 0 || rawY < 0) return null
            val px = if (rawX <= 1000 && rawY <= 1000 && (w > 1000 || h > 1000)) {
                (rawX * w / 1000).coerceIn(0, w - 1)
            } else {
                rawX.coerceIn(0, w - 1)
            }
            val py = if (rawX <= 1000 && rawY <= 1000 && (w > 1000 || h > 1000)) {
                (rawY * h / 1000).coerceIn(0, h - 1)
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
        extraFields: Map<String, Any> = emptyMap()
    ): JSONObject {
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val beforeEls = a11y.screenElements(FRESHNESS_ELEMENT_LIMIT)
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

        // Capture a safe semantic locator if not already populated by caller.
        if (lastStepSemantic == null) {
            val (w, h) = a11y.realScreenSize()
            val normX = (px * 1000 / w.coerceAtLeast(1)).coerceIn(0, 1000)
            val normY = (py * 1000 / h.coerceAtLeast(1)).coerceIn(0, 1000)
            val safeLbl = if (McpBridgePolicy.isSensitiveLabelOrHint(label)) "" else label.take(60)
            lastStepSemantic = SemanticLocator(
                label = safeLbl,
                zone = ActionCacheScreenFingerprint.zoneOf(normX, normY),
                cx = normX,
                cy = normY
            )
        }

        // Prefer node click when label is known, then gesture fallback (fast & accurate on Galaxy A07).
        val nodeClicked = label.length >= 2 && a11y.clickMatchingNode("", label, px, py, maxDistPx = 120)
        val dispatched = nodeClicked || runGestureBlocking { done ->
            a11y.tap(px.toFloat(), py.toFloat(), longPress = false, onDone = done)
        } || a11y.clickAt(px, py)

        if (dispatched) a11y.awaitUiEvent(beforeSeq, 800L)
        Thread.sleep(220L)

        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val afterEls = a11y.screenElements(FRESHNESS_ELEMENT_LIMIT)
        lastAfterFp = stableScreenSig(afterPkg, afterEls)
        val stuck = stuckBrake.recordAndCheck(afterPkg, afterSnap)
        val verify = McpBridgePolicy.evaluateActionResult(
            dispatched, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, toolName
        )
        val out = JSONObject()
            .put("status", if (stuck) "stuck" else verify.status)
            .put("tool", toolName)
            .put("screenChanged", verify.screenChanged)
            .put("stuckLoop", stuck)
            .put("x", px)
            .put("y", py)
            .put("label", SecretMasker.mask(label.take(60)))
            .put("package", afterPkg)
            .put("message", if (stuck) StuckLoopBrake.STUCK_MESSAGE_BN else verify.message)
        for ((k, v) in extraFields) out.put(k, v)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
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
        return performVerifiedTap(a11y, "tap_id", px, py, label, args, mapOf("id" to id))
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
        val px = (match.cx * w / 1000).coerceIn(0, w - 1)
        val py = (match.cy * h / 1000).coerceIn(0, h - 1)
        return performVerifiedTap(
            a11y = a11y,
            toolName = "tap_by_text",
            px = px,
            py = py,
            label = match.safeLabel,
            args = args,
            extraFields = mapOf("matchedId" to match.shortId, "query" to query)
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

        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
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

        if (result.ok) a11y.awaitUiEvent(beforeSeq, 500L)
        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            result.ok, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "type_text"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "type_text")
            .put("screenChanged", verify.screenChanged)
            .put("method", result.method)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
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

        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val dispatched = runGestureBlocking { done ->
            a11y.swipe(coords[0], coords[1], coords[2], coords[3], onDone = done)
        }
        if (dispatched) a11y.awaitUiEvent(beforeSeq, 850L)
        Thread.sleep(200L)
        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            dispatched, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "swipe"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "swipe")
            .put("screenChanged", verify.screenChanged)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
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
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val ok = a11y.back()
        if (ok) a11y.awaitUiEvent(beforeSeq, 750L)
        Thread.sleep(150L)
        val afterPkg = PilotAccessibilityService.currentPackage
        if (afterPkg != beforePkg) stuckBrake.reset()
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            ok, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "press_back"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "press_back")
            .put("screenChanged", verify.screenChanged)
            .put("package", afterPkg)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
    }

    private fun execPressHome(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_home")
                .put("error", "Accessibility service is not enabled")
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeLabels = lastIndexedNodes.map { it.safeLabel }
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val ok = a11y.home()
        if (ok) a11y.awaitUiEvent(beforeSeq, 850L)
        Thread.sleep(150L)
        val afterPkg = PilotAccessibilityService.currentPackage
        stuckBrake.reset()
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            ok, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "press_home"
        )
        val out = JSONObject()
            .put("status", verify.status)
            .put("tool", "press_home")
            .put("screenChanged", verify.screenChanged)
            .put("package", afterPkg)
            .put("message", verify.message)
        return attachAutoObserve(out, a11y, args, beforePkg, beforeLabels)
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
                    val px = (match.cx * w / 1000).coerceIn(0, w - 1)
                    val py = (match.cy * h / 1000).coerceIn(0, h - 1)
                    return performVerifiedTap(
                        a11y = a11y,
                        toolName = "scroll_until_text",
                        px = px,
                        py = py,
                        label = match.safeLabel,
                        args = args,
                        extraFields = mapOf("found" to true, "scrolls" to scrollsDone, "matchedId" to match.shortId)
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
            if (ok) a11y.awaitUiEvent(beforeSeq, 750L)
            Thread.sleep(220L)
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
            if (a11y != null) a11y.awaitUiEvent(beforeSeq, 1_800L)
            Thread.sleep(300L)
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
}
