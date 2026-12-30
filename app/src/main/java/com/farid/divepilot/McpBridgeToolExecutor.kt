package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private val _pending = MutableStateFlow<McpApprovalRequest?>(null)
    val pending: StateFlow<McpApprovalRequest?> = _pending.asStateFlow()

    @Volatile
    private var activeCallback: ((Boolean) -> Unit)? = null

    fun resolve(requestId: String, approved: Boolean) {
        val current = _pending.value
        if (current != null && current.id != requestId) return
        val cb = activeCallback
        activeCallback = null
        _pending.value = null
        cb?.invoke(approved)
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
        val decision = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val overlay = if (AndroidSettings.canDrawOverlays(context)) OverlayController(context.applicationContext) else null

        val complete: (Boolean) -> Unit = { approved ->
            if (finished.compareAndSet(false, true)) {
                decision.set(approved)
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
                onResult = { approved -> complete(approved) }
            )
        }

        val answered = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!answered || McpBridgePolicy.approvalTimedOut(startedAt, System.currentTimeMillis())) {
            complete(false)
            return false
        }
        return decision.get()
    }
}

/**
 * Executes the 11 MCP Bridge tools on the Android device while enforcing
 * screenshot privacy rules, UI tree sanitization, and 90s banking approval gates.
 */
class McpBridgeToolExecutor(private val context: Context) {
    private val appCtx = context.applicationContext

    @Volatile
    private var lastElements: List<ScreenElement> = emptyList()

    fun execute(toolName: String, args: JSONObject): JSONObject {
        return try {
            when (toolName) {
                "ping" -> execPing()
                "get_current_app" -> execGetCurrentApp()
                "wait" -> execWait(args)
                "ui_tree" -> execUiTree(args)
                "screenshot" -> execScreenshot()
                "tap" -> execTap(args)
                "type_text" -> execTypeText(args)
                "swipe" -> execSwipe(args)
                "open_app" -> execOpenApp(args)
                "press_back" -> execPressBack()
                "press_home" -> execPressHome()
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
    }

    private fun execPing(): JSONObject = JSONObject()
        .put("status", "success")
        .put("tool", "ping")
        .put("message", "pong")
        .put("ts", System.currentTimeMillis())
        .put("accessibilityReady", PilotAccessibilityService.instance != null)
        .put("captureReady", CaptureService.instance != null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)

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

    private fun detectSensitiveState(a11y: PilotAccessibilityService): Triple<Boolean, Boolean, List<String>> {
        val focusedSensitive = try { a11y.focusedIsPassword() } catch (_: Exception) { false }
        val signals = try { a11y.handoffSignals(100) } catch (_: Exception) { emptyList() }
        val hasPassword = focusedSensitive || signals.any { it.isPassword }
        val hasOtp = signals.any { s ->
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

    private fun execUiTree(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "ui_tree")
                .put("error", "Accessibility service is not enabled on the phone")

        val limit = args.optInt("limit", 180).coerceIn(10, 300)
        val elements = a11y.screenElements(limit)
        lastElements = elements
        val (w, h) = a11y.realScreenSize()
        val arr = JSONArray()

        for (el in elements) {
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
            arr.put(
                JSONObject()
                    .put("ref", el.id)
                    .put("kind", el.kind)
                    .put("label", safeLabel)
                    .put("cx", el.cx)
                    .put("cy", el.cy)
                    .put("left", el.left)
                    .put("top", el.top)
                    .put("right", el.right)
                    .put("bottom", el.bottom)
                    .put("resId", el.resId)
                    .put("state", el.state)
            )
        }

        // Also expose metadata-only password/OTP field labels (NEVER actual text values)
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

        return JSONObject()
            .put("status", "success")
            .put("tool", "ui_tree")
            .put("package", PilotAccessibilityService.currentPackage)
            .put("activity", PilotAccessibilityService.currentActivity)
            .put("screenWidth", w)
            .put("screenHeight", h)
            .put("count", arr.length())
            .put("elements", arr)
            .put("redactedFields", redactedInputs)
            .put("message", "Returned ${arr.length()} UI elements (password/OTP values redacted)")
    }

    private fun execScreenshot(): JSONObject {
        val a11y = PilotAccessibilityService.instance
        val pkg = PilotAccessibilityService.currentPackage
        val (hasPassword, hasOtp, labels) = if (a11y != null) {
            detectSensitiveState(a11y)
        } else {
            Triple(false, false, emptyList())
        }

        val blockReason = McpBridgePolicy.shouldBlockScreenshot(
            pkg = pkg,
            hasPasswordField = hasPassword,
            hasOtpSignal = hasOtp,
            visibleLabels = labels
        )
        if (blockReason != null) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "screenshot")
                .put("blocked", true)
                .put("reason", blockReason)
                .put("package", pkg)
                .put("message", "Screenshot blocked for privacy/security ($blockReason)")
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
            val outBmp = if (rawBmp.width > targetW) {
                Bitmap.createScaledBitmap(rawBmp, targetW, targetH, true).also { scaled = it }
            } else {
                rawBmp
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
                .put("imageBase64", b64)
                .put("message", "Captured ${outBmp.width}x${outBmp.height} JPEG (${jpegBytes.size / 1024} KB)")
        } finally {
            try { scaled?.recycle() } catch (_: Exception) {}
            try { rawBmp.recycle() } catch (_: Exception) {}
        }
    }

    private fun resolveCoords(
        a11y: PilotAccessibilityService,
        args: JSONObject
    ): Triple<Int, Int, String>? {
        val (w, h) = a11y.realScreenSize()
        val ref = args.optString("ref", "").trim()
        if (ref.isNotEmpty()) {
            val found = lastElements.firstOrNull { it.id.equals(ref, ignoreCase = true) }
                ?: a11y.screenElements(200).also { lastElements = it }
                    .firstOrNull { it.id.equals(ref, ignoreCase = true) }
                ?: return null
            val px = (found.cx * w / 1000).coerceIn(0, w - 1)
            val py = (found.cy * h / 1000).coerceIn(0, h - 1)
            return Triple(px, py, found.label.ifBlank { ref })
        }
        if (args.has("x") && args.has("y")) {
            val rawX = args.optInt("x", -1)
            val rawY = args.optInt("y", -1)
            if (rawX < 0 || rawY < 0) return null
            // If values are within normalized 0..1000 and smaller than screen width, treat as pixel if > 1000 else normalized.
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
        labels: List<String>,
        detail: String
    ): Boolean {
        if (!McpBridgePolicy.isBankingOrPaymentApp(pkg, labels)) return true
        return McpApprovalCoordinator.requestApprovalBlocking(
            context = appCtx,
            toolName = toolName,
            title = "ব্যাংক/পেমেন্ট অ্যাপে দূরবর্তী $toolName",
            detail = "App: $pkg\n$detail",
            pkg = pkg,
            timeoutMs = McpBridgePolicy.APPROVAL_TIMEOUT_MS
        )
    }

    private fun execTap(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap")
                .put("error", "Accessibility service is not enabled")

        val resolved = resolveCoords(a11y, args)
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "tap")
                .put("error", "Provide valid (x, y) coordinates or element ref from ui_tree")

        val (px, py, label) = resolved
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val labels = listOf(label) + a11y.screenElements(25).map { it.label }

        if (!requireApprovalIfBanking("tap", beforePkg, labels, "Tap at ($px, $py) ${label.take(40)}")) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "tap")
                .put("denied", true)
                .put("message", "User denied or approval timed out (90s) for banking/payment app")
        }

        val dispatched = runGestureBlocking { done ->
            a11y.tap(px.toFloat(), py.toFloat(), longPress = false, onDone = done)
        } || a11y.clickAt(px, py)

        if (dispatched) a11y.awaitUiEvent(beforeSeq, 800L)
        Thread.sleep(150L)

        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            dispatched, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "tap"
        )
        return JSONObject()
            .put("status", verify.status)
            .put("tool", "tap")
            .put("screenChanged", verify.screenChanged)
            .put("x", px)
            .put("y", py)
            .put("label", SecretMasker.mask(label.take(60)))
            .put("package", afterPkg)
            .put("message", verify.message)
    }

    private fun execTypeText(args: JSONObject): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("error", "Accessibility service is not enabled")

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
        val labels = listOfNotNull(resolved?.third) + a11y.screenElements(25).map { it.label }

        if (a11y.focusedIsPassword()) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("blocked", true)
                .put("message", "Refused to type into a password/OTP field")
        }

        val maskedPreview = SecretMasker.maskShort(text, 40)
        if (!requireApprovalIfBanking("type_text", beforePkg, labels, "Type text: $maskedPreview")) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "type_text")
                .put("denied", true)
                .put("message", "User denied or approval timed out (90s) for banking/payment app")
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
        return JSONObject()
            .put("status", verify.status)
            .put("tool", "type_text")
            .put("screenChanged", verify.screenChanged)
            .put("method", result.method)
            .put("message", verify.message)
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
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val dispatched = runGestureBlocking { done ->
            a11y.swipe(coords[0], coords[1], coords[2], coords[3], onDone = done)
        }
        if (dispatched) a11y.awaitUiEvent(beforeSeq, 850L)
        Thread.sleep(150L)
        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            dispatched, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "swipe"
        )
        return JSONObject()
            .put("status", verify.status)
            .put("tool", "swipe")
            .put("screenChanged", verify.screenChanged)
            .put("message", verify.message)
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
        val status = when {
            current == pkg -> "success"
            beforePkg != current && current.isNotBlank() -> "unknown"
            a11y == null -> "unknown"
            else -> "unknown"
        }
        return JSONObject()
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
    }

    private fun execPressBack(): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_back")
                .put("error", "Accessibility service is not enabled")
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val ok = a11y.back()
        if (ok) a11y.awaitUiEvent(beforeSeq, 750L)
        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            ok, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "press_back"
        )
        return JSONObject()
            .put("status", verify.status)
            .put("tool", "press_back")
            .put("screenChanged", verify.screenChanged)
            .put("package", afterPkg)
            .put("message", verify.message)
    }

    private fun execPressHome(): JSONObject {
        val a11y = PilotAccessibilityService.instance
            ?: return JSONObject()
                .put("status", "failed")
                .put("tool", "press_home")
                .put("error", "Accessibility service is not enabled")
        val beforePkg = PilotAccessibilityService.currentPackage
        val beforeSeq = a11y.currentUiSeq()
        val beforeSnap = a11y.screenSnapshot(80)
        val ok = a11y.home()
        if (ok) a11y.awaitUiEvent(beforeSeq, 850L)
        val afterPkg = PilotAccessibilityService.currentPackage
        val afterSeq = a11y.currentUiSeq()
        val afterSnap = a11y.screenSnapshot(80)
        val verify = McpBridgePolicy.evaluateActionResult(
            ok, beforePkg, afterPkg, beforeSnap, afterSnap, beforeSeq, afterSeq, "press_home"
        )
        return JSONObject()
            .put("status", verify.status)
            .put("tool", "press_home")
            .put("screenChanged", verify.screenChanged)
            .put("package", afterPkg)
            .put("message", verify.message)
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
