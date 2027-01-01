package com.farid.divepilot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.hardware.display.DisplayManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

object WindowFilter {
    /**
     * Exclude our own floating overlay chrome (status pill, STOP button, bubble,
     * cursor bar, approval card) and thin system status/navigation bars so the
     * model never sees or taps DivePilot's own UI instead of the target app.
     */
    fun shouldIncludeWindow(
        ownPackage: String,
        windowPkg: String,
        isAccessibilityOverlay: Boolean,
        isSystemWindow: Boolean,
        windowHeightPx: Int,
        screenHeightPx: Int
    ): Boolean {
        if (isAccessibilityOverlay) return false
        if (ownPackage.isNotBlank() && windowPkg == ownPackage) return false
        if (isSystemWindow && screenHeightPx > 0 && windowHeightPx < screenHeightPx / 2) return false
        return true
    }
}

class PilotAccessibilityService : AccessibilityService() {

    private fun nodeHint(node: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString() else null

    private fun nodeTooltip(node: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= 28) node.tooltipText?.toString() else null

    private fun nodeStateDesc(node: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= 30) node.stateDescription?.toString() else null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        DivePilotTileService.refresh(this)
        DivePilotWidgetProvider.refreshAll(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val eventDisplayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            event?.displayId ?: Display.DEFAULT_DISPLAY
        } else {
            Display.DEFAULT_DISPLAY
        }
        event?.packageName?.toString()?.let { pkg ->
            if (pkg.isNotBlank() && pkg != packageName && pkg != "com.android.systemui") {
                displayPackages[eventDisplayId] = pkg
                if (eventDisplayId == Display.DEFAULT_DISPLAY) {
                    if (pkg != currentPackage) currentActivity = ""
                    currentPackage = pkg
                }
                if (eventDisplayId == targetDisplayId || eventDisplayId == Display.DEFAULT_DISPLAY) {
                    val pwdFocused = try { event.isPassword || focusedIsPassword() } catch (_: Exception) { false }
                    SharedCompanionBus.updatePrivacy(pkg, focusedIsPassword = pwdFocused)
                }
            }
        }
        val type = event?.eventType ?: 0
        if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            if (eventDisplayId == targetDisplayId || eventDisplayId == Display.DEFAULT_DISPLAY) {
                val pwd = try { event?.isPassword == true || focusedIsPassword() } catch (_: Exception) { false }
                SharedCompanionBus.updatePrivacy(currentPackageFor(eventDisplayId), focusedIsPassword = pwd)
            }
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val evPkg = event?.packageName?.toString().orEmpty()
            val cls = event?.className?.toString().orEmpty()
            if (evPkg.isNotBlank() && evPkg != packageName && evPkg != "com.android.systemui" &&
                cls.isNotBlank() && !cls.startsWith("android.widget.") &&
                !cls.startsWith("android.view.") && !cls.startsWith("androidx.appcompat.app.AlertDialog")
            ) {
                if (eventDisplayId == Display.DEFAULT_DISPLAY) {
                    currentActivity = cls.substringAfterLast('.').take(48)
                }
            }
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            type == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        ) {
            uiChangeSeq.incrementAndGet()
            synchronized(uiChangeLock) { uiChangeLock.notifyAll() }
        }
        val listener = trainingListener ?: return
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val node = event?.source ?: return
        if (node.isPassword || isSensitiveField(node)) return
        val label = listOfNotNull(
            node.text?.toString(), node.contentDescription?.toString(), nodeHint(node)
        ).firstOrNull { !it.isNullOrBlank() }?.trim() ?: return
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        val (screenW, screenH) = realScreenSize()
        val x = (bounds.centerX() * 1000 / screenW).coerceIn(0, 1000)
        val y = (bounds.centerY() * 1000 / screenH).coerceIn(0, 1000)
        listener(currentPackageFor(eventDisplayId), label, x, y)
    }

    /** Package name observed on the currently targeted display (never leaks default display on secondary). */
    fun activePackage(): String = currentPackageFor(targetDisplayId)

    private fun targetWindows(): List<AccessibilityWindowInfo> {
        val targetId = targetDisplayId
        if (targetId != Display.DEFAULT_DISPLAY) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return try {
                    windowsOnAllDisplays.get(targetId) ?: emptyList()
                } catch (_: Exception) {
                    emptyList()
                }
            }
            return emptyList()
        }
        return try {
            windows ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun focusedInputOnTarget(): AccessibilityNodeInfo? {
        if (targetDisplayId == Display.DEFAULT_DISPLAY) {
            return findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        fun walkFocused(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isFocused && isEditableOrSettable(node)) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walkFocused(child)?.let { return it }
            }
            return null
        }
        return candidateRoots().firstNotNullOfOrNull { walkFocused(it) }
    }

    /** Current Accessibility event sequence number for event-driven settle waits. */
    fun currentUiSeq(): Long = uiChangeSeq.get()

    /** Blocks up to [maxWaitMs] until an Accessibility UI event advances past [sinceSeq]. */
    fun awaitUiEvent(sinceSeq: Long, maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs.coerceAtLeast(1L)
        synchronized(uiChangeLock) {
            while (uiChangeSeq.get() == sinceSeq) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) return false
                try { uiChangeLock.wait(rem) } catch (_: InterruptedException) { return false }
            }
            return true
        }
    }

    /**
     * Event-driven adaptive settle wait: stops waiting the moment UI changes settle quietly
     * (saving 150-350ms vs fixed Thread.sleep on fast screens).
     */
    fun awaitQuietSettle(sinceSeq: Long, policy: SettlePolicy): SettleDecision {
        val startMs = System.currentTimeMillis()
        var lastSeq = sinceSeq
        var lastChangeMs = startMs
        var sawChange = uiChangeSeq.get() != sinceSeq
        if (sawChange) {
            lastSeq = uiChangeSeq.get()
            lastChangeMs = startMs
        }
        while (true) {
            val now = System.currentTimeMillis()
            val curSeq = uiChangeSeq.get()
            if (curSeq != lastSeq) {
                lastSeq = curSeq
                lastChangeMs = now
                sawChange = true
            }
            val decision = AdaptiveSettlePolicy.decide(
                policy = policy,
                elapsedMs = now - startMs,
                msSinceLastChange = now - lastChangeMs,
                sawChange = sawChange
            )
            if (decision != SettleDecision.WAIT) return decision
            val remCap = (policy.capMs - (now - startMs)).coerceAtLeast(1L)
            val waitSlice = if (sawChange) {
                (policy.quietMs - (now - lastChangeMs)).coerceIn(1L, remCap)
            } else {
                remCap.coerceAtMost(80L)
            }
            synchronized(uiChangeLock) {
                if (uiChangeSeq.get() == lastSeq) {
                    try { uiChangeLock.wait(waitSlice) } catch (_: InterruptedException) {
                        return if (sawChange) SettleDecision.TIMED_OUT_CHANGED else SettleDecision.TIMED_OUT_NO_CHANGE
                    }
                }
            }
        }
    }

    override fun onInterrupt() { /* user/system interrupted feedback */ }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        DivePilotTileService.refresh(this)
        DivePilotWidgetProvider.refreshAll(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float, longPress: Boolean = false, onDone: (Boolean) -> Unit) {
        val targetId = targetDisplayId
        if (targetId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onDone(false)
            return
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, if (longPress) 650 else 48)
        val builder = GestureDescription.Builder().apply {
            if (targetId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setDisplayId(targetId)
            }
            addStroke(stroke)
        }
        val queued = dispatchGesture(builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, null)
        if (!queued) onDone(false)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, onDone: (Boolean) -> Unit) {
        val targetId = targetDisplayId
        if (targetId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onDone(false)
            return
        }
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 380)
        val builder = GestureDescription.Builder().apply {
            if (targetId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setDisplayId(targetId)
            }
            addStroke(stroke)
        }
        val queued = dispatchGesture(builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, null)
        if (!queued) onDone(false)
    }

    private fun candidateRoots(screenH: Int = realScreenSize().second): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        val h = screenH
        val targetId = targetDisplayId
        try {
            var topSecondaryPkg = ""
            targetWindows().sortedByDescending { it.layer }.forEach { win ->
                val root = win.root ?: return@forEach
                val pkg = root.packageName?.toString().orEmpty()
                val bounds = android.graphics.Rect()
                win.getBoundsInScreen(bounds)
                val include = WindowFilter.shouldIncludeWindow(
                    ownPackage = packageName,
                    windowPkg = pkg,
                    isAccessibilityOverlay = win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                    isSystemWindow = win.type == AccessibilityWindowInfo.TYPE_SYSTEM,
                    windowHeightPx = bounds.height(),
                    screenHeightPx = h
                )
                if (include) {
                    if (topSecondaryPkg.isEmpty() && pkg.isNotBlank() && pkg != "com.android.systemui") {
                        topSecondaryPkg = pkg
                    }
                    if (roots.none { it == root }) roots.add(root)
                }
            }
            if (targetId != Display.DEFAULT_DISPLAY && topSecondaryPkg.isNotEmpty()) {
                displayPackages[targetId] = topSecondaryPkg
            }
        } catch (_: Exception) {}
        if (targetId == Display.DEFAULT_DISPLAY) {
            rootInActiveWindow?.let { active ->
                if (active.packageName?.toString() != packageName && roots.none { it == active }) {
                    roots.add(active)
                }
            }
        }
        return roots
    }

    private fun hasClickAction(node: AccessibilityNodeInfo): Boolean =
        node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }

    private fun isWebViewNode(node: AccessibilityNodeInfo): Boolean =
        node.className?.toString()?.contains("WebView", ignoreCase = true) == true

    /** True when the target point lies inside a WebView container (e.g. Chrome/Custom Tab page). */
    fun isInsideWebViewAt(px: Int, py: Int): Boolean {
        fun walk(node: AccessibilityNodeInfo): Boolean {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.contains(px, py)) return false
            if (node.isVisibleToUser && isWebViewNode(node)) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (walk(child)) return true
            }
            return false
        }
        return candidateRoots().any { walk(it) }
    }

    /** Accessibility click on the real enabled clickable node under a point across active and popup windows. */
    fun clickAt(px: Int, py: Int): Boolean {
        for (root in candidateRoots()) {
            val node = deepestAt(root, px, py) ?: continue
            if (node.isEnabled && hasClickAction(node) && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        return false
    }

    /**
     * Clicks the exact live enabled clickable node matching [resId]/[label] closest to (px, py).
     * Immune to minor pixel drift, rounded edges, and adjacent sibling overlap.
     */
    fun clickMatchingNode(resId: String, label: String, px: Int, py: Int, maxDistPx: Int = 140): Boolean {
        val wantRes = resId.trim()
        val wantLabel = label.trim()
        if (wantRes.isEmpty() && wantLabel.length < 2) return false
        val (screenW, screenH) = realScreenSize()
        val maxDistSq = maxDistPx.toLong() * maxDistPx.toLong()
        var bestNode: AccessibilityNodeInfo? = null
        var bestDistSq = Long.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo) {
            if (!node.isPassword && node.isVisibleToUser && node.isEnabled && hasClickAction(node)) {
                val bounds = android.graphics.Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.intersect(0, 0, screenW, screenH) && bounds.width() > 0 && bounds.height() > 0) {
                    val hugeContainer = bounds.width() > screenW * 0.85 && bounds.height() > screenH * 0.80
                    if (!hugeContainer) {
                        val nodeRes = shortResId(node.viewIdResourceName)
                        val directLabel = listOfNotNull(
                            node.text?.toString()?.trim(),
                            node.contentDescription?.toString()?.trim(),
                            nodeHint(node)?.trim()
                        ).firstOrNull { !it.isNullOrEmpty() }.orEmpty()
                        val nodeLabel = directLabel.ifEmpty { firstDescendantLabel(node) }
                        val resOk = wantRes.isNotEmpty() && nodeRes.equals(wantRes, ignoreCase = true)
                        val labelOk = wantLabel.length >= 2 && ClickPrecisionGuard.labelsCompatible(wantLabel, nodeLabel)
                        val matched = when {
                            wantRes.isNotEmpty() && wantLabel.length >= 2 -> resOk && labelOk
                            wantRes.isNotEmpty() -> resOk
                            else -> labelOk
                        }
                        if (matched) {
                            val dx = (bounds.centerX() - px).toLong()
                            val dy = (bounds.centerY() - py).toLong()
                            val dSq = dx * dx + dy * dy
                            if (dSq <= maxDistSq && dSq < bestDistSq) {
                                bestDistSq = dSq
                                bestNode = node
                            }
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }
        for (root in candidateRoots(screenH)) {
            walk(root)
            bestNode?.let { if (it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true }
            bestNode = null
            bestDistSq = Long.MAX_VALUE
        }
        return false
    }

    /**
     * Climbs up from the hit-tested leaf/node to click a clickable parent container
     * (useful when a TextView/ImageView inside a card swallows taps without forwarding).
     */
    fun clickAncestorAt(px: Int, py: Int): Boolean {
        val (screenW, screenH) = realScreenSize()
        for (root in candidateRoots(screenH)) {
            var cur = deepestAt(root, px, py) ?: continue
            var depth = 0
            while (depth < 4) {
                val parent = cur.parent ?: break
                val bounds = android.graphics.Rect()
                parent.getBoundsInScreen(bounds)
                val hugeFullScreen = bounds.width() > screenW * 0.88 && bounds.height() > screenH * 0.82
                if (!hugeFullScreen && parent.isVisibleToUser && hasClickAction(parent)) {
                    if (parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                cur = parent
                depth++
            }
        }
        return false
    }

    /** Returns (isKeyboardVisible, topNormalizedY 0..1000) for any active IME window. */
    fun keyboardBoundsNorm(): Pair<Boolean, Int> {
        val (_, screenH) = realScreenSize()
        if (screenH <= 0) return false to 1000
        try {
            targetWindows().forEach { win ->
                if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && win.root != null) {
                    val b = android.graphics.Rect()
                    win.getBoundsInScreen(b)
                    if (!b.isEmpty && b.height() > screenH / 6 && b.top in 0 until screenH) {
                        val topNorm = (b.top * 1000 / screenH).coerceIn(0, 1000)
                        return true to topNorm
                    }
                }
            }
        } catch (_: Exception) {}
        return false to 1000
    }

    /** Hides the soft keyboard safely if open. */
    fun dismissKeyboard(): Boolean {
        val (visible, _) = keyboardBoundsNorm()
        if (!visible) return false
        val seq1 = currentUiSeq()
        DivePilotImeService.instance?.hideKeyboard()
        awaitUiEvent(seq1, 140L)
        if (!keyboardBoundsNorm().first) return true
        val seq2 = currentUiSeq()
        val backed = back()
        if (backed) awaitUiEvent(seq2, 220L)
        return backed || !keyboardBoundsNorm().first
    }

    fun enter(): Boolean {
        val focused = focusedInputOnTarget()
        if (focused != null && android.os.Build.VERSION.SDK_INT >= 30) {
            if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return true
        }
        return false
    }

    /** Tap the visible Send button in chat apps, or fall back to IME enter/search (non-blocking). */
    fun clickSendOrEnter(imeFallback: () -> Boolean = { false }) {
        val btn = SendButtonMatcher.findSendButton(screenElements())
        if (btn != null) {
            val (w, h) = realScreenSize()
            val tx = btn.cx * w / 1000
            val ty = btn.cy * h / 1000
            val touchFirst = TapStrategy.preferTouchGesture(activePackage(), isInsideWebViewAt(tx, ty))
            if (!touchFirst && clickAt(tx, ty)) return
            val runTap = {
                tap(tx.toFloat(), ty.toFloat(), longPress = false) { ok ->
                    if (!ok && (!touchFirst || !clickAt(tx, ty))) {
                        if (!enter()) imeFallback()
                    }
                }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) runTap()
            else android.os.Handler(android.os.Looper.getMainLooper()).post(runTap)
            return
        }
        if (!enter()) imeFallback()
    }

    /** Move text cursor left/right on the focused editable node (never touches password fields). */
    fun moveCursor(delta: Int): Boolean {
        val focused = focusedInputOnTarget() ?: return false
        if (!focused.isEditable || isSensitiveField(focused)) return false
        val len = focused.text?.length ?: return false
        val cur = focused.textSelectionEnd.takeIf { it >= 0 } ?: len
        val next = (cur + delta).coerceIn(0, len)
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    /** Delete one character (or selected range) on the focused editable node; never touches password fields. */
    fun deleteLastChar(): Boolean {
        val focused = focusedInputOnTarget() ?: return false
        if (!focused.isEditable || isSensitiveField(focused)) return false
        val raw = focused.text?.toString() ?: return false
        if (raw.isEmpty()) return false
        val selStart = focused.textSelectionStart.takeIf { it in 0..raw.length } ?: raw.length
        val selEnd = focused.textSelectionEnd.takeIf { it in selStart..raw.length } ?: selStart
        val (newText, newCursor) = if (selEnd > selStart) {
            raw.removeRange(selStart, selEnd) to selStart
        } else if (selStart > 0) {
            val delStart = ImeInputHelper.previousCodePointStart(raw, selStart)
            raw.removeRange(delStart, selStart) to delStart
        } else {
            return false
        }
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        if (ok) {
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
            }
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
        return ok
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /** True when the focused field looks like a password/OTP/PIN field. */
    fun focusedIsPassword(): Boolean {
        val node = focusedInputOnTarget() ?: return false
        return isSensitiveField(node)
    }

    fun isSensitiveField(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val label = listOfNotNull(
            nodeHint(node), node.contentDescription?.toString(),
            node.viewIdResourceName
        ).joinToString(" ").lowercase()
        return listOf("password", "passcode", "otp", "pin", "cvv", "secret",
            "পাসওয়ার্ড", "কোড").any { it in label }
    }

    /** Real label of the deepest clickable/editable element under a point,
     *  including non-password child labels inside clickable containers. */
    fun nodeTextAt(px: Int, py: Int): String {
        val node = candidateRoots().firstNotNullOfOrNull { deepestAt(it, px, py) } ?: return ""
        val parts = ArrayList<String>()
        var visited = 0
        fun collectLabels(n: AccessibilityNodeInfo) {
            if (visited >= 25 || n.isPassword) return
            visited++
            val label = listOfNotNull(
                n.text?.toString()?.trim(),
                n.contentDescription?.toString()?.trim(),
                nodeHint(n)?.trim(),
                nodeTooltip(n)?.trim(),
                nodeStateDesc(n)?.trim()
            ).filter { it.isNotEmpty() }.joinToString(" ")
            if (label.isNotEmpty() && label !in parts) parts.add(label)
            for (i in 0 until n.childCount) {
                if (visited >= 25) break
                n.getChild(i)?.let { collectLabels(it) }
            }
        }
        collectLabels(node)
        return parts.joinToString(" ").trim().take(150)
    }

    fun isEditableAt(px: Int, py: Int): Boolean =
        candidateRoots().firstNotNullOfOrNull { deepestAt(it, px, py) }?.isEditable == true

    private fun deepestAt(node: AccessibilityNodeInfo, px: Int, py: Int): AccessibilityNodeInfo? {
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(px, py)) return null
        val (screenW, screenH) = realScreenSize()
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val cand = deepestAt(child, px, py) ?: continue
            if (cand.isVisibleToUser && cand.isEnabled && (hasClickAction(cand) || cand.isEditable)) {
                val cb = android.graphics.Rect()
                cand.getBoundsInScreen(cb)
                if (!cb.intersect(0, 0, screenW, screenH)) continue
                val area = cb.width().toLong().coerceAtLeast(1L) * cb.height().toLong().coerceAtLeast(1L)
                if (area <= bestArea) {
                    best = cand
                    bestArea = area
                }
            }
        }
        if (best != null) return best
        return if (node.isVisibleToUser && node.isEnabled && (hasClickAction(node) || node.isEditable)) node else null
    }

    private fun isEditableOrSettable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || node.actionList.any {
            it.id == AccessibilityNodeInfo.ACTION_SET_TEXT || it.id == AccessibilityNodeInfo.ACTION_PASTE
        }

    data class TypeAttemptResult(
        val ok: Boolean,
        val observedBefore: String,
        val observedAfter: String,
        val cleared: Boolean,
        val method: String
    )

    private fun readNonSensitiveInputText(node: AccessibilityNodeInfo?): String {
        if (node == null || node.isPassword || isSensitiveField(node)) return ""
        if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) return ""
        return node.text?.toString().orEmpty()
    }

    fun focusedInputText(): String? {
        val focused = focusedInputOnTarget() ?: return null
        if (focused.isPassword || isSensitiveField(focused)) return null
        return readNonSensitiveInputText(focused)
    }

    private fun resolveTargetEditableNode(px: Int, py: Int): AccessibilityNodeInfo? {
        if (px >= 0 && py >= 0) {
            candidateRoots().firstNotNullOfOrNull { deepestAt(it, px, py) }?.let { node ->
                if (isEditableOrSettable(node)) return node
            }
        }
        focusedInputOnTarget()?.let { focused ->
            if (isEditableOrSettable(focused)) return focused
        }
        return candidateRoots().firstNotNullOfOrNull { findEditable(it) }
    }

    /**
     * Auto-clears existing non-password text cleanly, writes [text] via IME or Accessibility,
     * and reads back the resulting field text so callers can run Keyboard Recovery if needed.
     */
    fun clearInputAndType(
        text: String,
        px: Int = -1,
        py: Int = -1,
        preferIme: Boolean = true
    ): TypeAttemptResult {
        val target = resolveTargetEditableNode(px, py)
        if (target != null && (target.isPassword || isSensitiveField(target))) {
            return TypeAttemptResult(false, "", "", false, "blocked_sensitive")
        }
        val before = readNonSensitiveInputText(target)
        var cleared = before.isEmpty()

        // Step 1: If existing text is present, explicitly clear via Accessibility first so IME doesn't append
        if (target != null && before.isNotEmpty()) {
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)) {
                cleared = true
            }
        }

        // Step 2: Prefer DivePilot IME if active on the DEFAULT display only (never type into main screen IME during Background mode)
        val allowIme = preferIme && targetDisplayId == Display.DEFAULT_DISPLAY
        val ime = DivePilotImeService.instance
        if (allowIme && ime != null) {
            val imeSeq = currentUiSeq()
            if (ime.clearAndCommitAgentText(text)) {
                awaitUiEvent(imeSeq, 90L)
                val afterNode = resolveTargetEditableNode(px, py)
                val after = readNonSensitiveInputText(afterNode)
                val verified = if (afterNode == null || (after.isEmpty() && !afterNode.isEditable)) {
                    true // Opaque/non-editable custom view (e.g. WebView/Canvas) doesn't expose text back
                } else {
                    InputAndKeyboardPolicy.verifyTypedTextMatches(text, before, after)
                }
                if (verified) {
                    return TypeAttemptResult(true, before, after, cleared || true, "ime_clear_commit")
                }
            }
        }

        // Step 3: Accessibility node focus + ACTION_SET_TEXT / Clipboard Paste with full selection replace
        val node = target ?: return TypeAttemptResult(false, before, before, cleared, "no_editable_node")
        if (node.isPassword || isSensitiveField(node)) {
            return TypeAttemptResult(false, "", "", false, "blocked_sensitive")
        }
        val setSeq = currentUiSeq()
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val wrote = setTextOrPaste(node, text)
        if (wrote) awaitUiEvent(setSeq, 90L)
        val after = readNonSensitiveInputText(resolveTargetEditableNode(px, py) ?: node)
        return TypeAttemptResult(wrote, before, after, cleared || wrote, "a11y_set_or_paste")
    }

    /** Set text on the focused editable node; falls back to clipboard ACTION_PASTE,
     *  then click-then-set on any visible editable node across active and popup windows. */
    fun typeText(text: String): Boolean {
        val focused = focusedInputOnTarget()
        if (focused != null && isEditableOrSettable(focused)) {
            if (isSensitiveField(focused)) return false
            if (setTextOrPaste(focused, text)) return true
        }
        val editable = candidateRoots().firstNotNullOfOrNull { findEditable(it) } ?: return false
        if (isSensitiveField(editable)) return false
        editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return setTextOrPaste(editable, text)
    }

    private fun setTextOrPaste(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        return try {
            val cm = getSystemService(android.content.ClipboardManager::class.java) ?: return false
            val previous = cm.primaryClip
            cm.setPrimaryClip(android.content.ClipData.newPlainText("divepilot", text))
            val existingLen = node.text?.length ?: 0
            if (existingLen > 0) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
            val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    if (previous != null) cm.setPrimaryClip(previous)
                    else if (android.os.Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip()
                } catch (_: Exception) {}
            }, 350L)
            pasted
        } catch (_: Exception) {
            false
        }
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (isEditableOrSettable(node) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child -> findEditable(child)?.let { return it } }
        }
        return null
    }

    /**
     * Rich screen content for the model: every visible element with its
     * normalized centre (0..1000), kind and label, across ALL windows
     * (dialogs/keyboard included), so taps can be grounded exactly.
     * Password node text is never included.
     */
    fun realScreenSize(): Pair<Int, Int> {
        val targetId = targetDisplayId
        if (targetId != Display.DEFAULT_DISPLAY) {
            val dm = getSystemService(DisplayManager::class.java)
            val d = dm?.getDisplay(targetId)
            if (d != null) {
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION") d.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return metrics.widthPixels to metrics.heightPixels
                }
            }
        }
        val wm = getSystemService(android.view.WindowManager::class.java)
        if (wm != null) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val b = wm.maximumWindowMetrics.bounds
                return b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
            } else {
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
                return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
            }
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }

    fun screenElements(limit: Int = 180): List<ScreenElement> {
        val (w, h) = realScreenSize()
        val raw = ArrayList<ScreenElement>()
        val seen = HashSet<String>()
        // Scan up to 420 nodes so bottom toolbars / Send / Confirm CTAs aren't starved by long scroll lists above.
        for (root in candidateRoots(h)) collect(root, raw, seen, 420, w, h)
        if (raw.isEmpty()) return emptyList()
        // Disambiguate identical actionable labels (e.g. multiple "Play"/"Open"/"Follow" buttons)
        // by preserving parent/sibling context already collected during tree walk, then rank
        // interactive/focused/editable elements first so bottom Send buttons never get starved.
        val labelCounts = raw.filter { it.label.isNotBlank() && (it.kind == "button" || it.kind == "input") }
            .groupingBy { it.label.trim().lowercase() }
            .eachCount()
        val inputs = raw.filter { it.kind == "input" }
        val enriched = raw.map { el ->
            val nearInput = el.kind == "button" && el.label.isBlank() &&
                el.context.startsWith("icon?") &&
                inputs.any { inp ->
                    kotlin.math.abs(inp.cy - el.cy) <= 65 && el.cx >= inp.right - 20
                }
            val baseCtx = if (nearInput) "icon? near-input" else el.context
            val needCtx = baseCtx.isNotBlank() && (
                el.label.isBlank() || (labelCounts[el.label.trim().lowercase()] ?: 0) > 1
            )
            if (needCtx) {
                if (baseCtx != el.context) el.copy(context = baseCtx) else el
            } else el.copy(context = "")
        }
        val ranked = enriched.sortedWith(
            compareBy<ScreenElement> {
                when {
                    it.state.contains("focused") -> 0
                    it.kind == "input" -> 1
                    it.kind == "button" -> 2
                    it.state.contains("scrollable") -> 3
                    else -> 4
                }
            }.thenBy { it.cy }.thenBy { it.cx }
        ).take(limit)
        // Re-sort kept elements visually top-to-bottom, left-to-right and assign clean sequential IDs.
        return ranked
            .sortedWith(compareBy<ScreenElement> { it.top / 35 }.thenBy { it.left })
            .mapIndexed { idx, el -> el.copy(id = "e${idx + 1}") }
    }

    fun screenText(limit: Int = 180): String =
        screenElements(limit).joinToString("\n") { it.toPromptLine() }

    /**
     * Metadata-only signals for the AutoGLM handoff detector. Password node
     * VALUES are never read: a password node contributes only its hint /
     * contentDescription / resId / autofill hints / bounds. Only relevant
     * nodes (password, editable, autofill-tagged, or handoff-keyword) are
     * returned, so this stays a cheap filtered walk.
     */
    fun handoffSignals(limit: Int = 120): List<HandoffNodeSignal> {
        val (screenW, screenH) = realScreenSize()
        if (screenW <= 0 || screenH <= 0) return emptyList()
        val out = ArrayList<HandoffNodeSignal>()
        var visited = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (out.size >= limit || visited >= 600) return
            visited++
            try {
                if (node.isVisibleToUser) {
                    // AccessibilityNodeInfo does not expose autofill hints;
                    // the detector accepts them when another source provides
                    // them, but this layer honestly passes none.
                    val autofill: List<String> = emptyList()
                    val hint = nodeHint(node).orEmpty()
                    val desc = node.contentDescription?.toString().orEmpty()
                    // Never read text from a password node.
                    val text = if (node.isPassword) "" else node.text?.toString().orEmpty()
                    val resId = shortResId(node.viewIdResourceName)
                    val className = node.className?.toString().orEmpty()
                    val label = combineLabels(desc, hint, text)
                    val relevant = node.isPassword || node.isEditable ||
                        autofill.isNotEmpty() ||
                        HandoffDetector.isRelevantText("$label $resId $className")
                    if (relevant) {
                        val bounds = android.graphics.Rect()
                        node.getBoundsInScreen(bounds)
                        val norm = ClickPrecisionGuard.visibleNormalizedBounds(
                            bounds.left, bounds.top, bounds.right, bounds.bottom, screenW, screenH
                        )
                        if (norm != null) {
                            out.add(
                                HandoffNodeSignal(
                                    label = if (node.isPassword) combineLabels(desc, hint) else label,
                                    hint = hint,
                                    resId = resId,
                                    className = className.substringAfterLast('.'),
                                    autofillHints = autofill,
                                    isPassword = node.isPassword,
                                    isEditable = node.isEditable,
                                    isClickable = hasClickAction(node),
                                    isFocused = node.isFocused || node.isAccessibilityFocused,
                                    left = norm[0],
                                    top = norm[1],
                                    right = norm[2],
                                    bottom = norm[3],
                                    maxTextLength = node.maxTextLength
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {
            }
            for (i in 0 until node.childCount) {
                if (out.size >= limit || visited >= 600) return
                node.getChild(i)?.let { walk(it) }
            }
        }
        for (root in candidateRoots(screenH)) {
            walk(root)
            if (out.size >= limit) break
        }
        return out
    }

    /** Single-pass frame combining elements, semantic snapshot, uiSeq, and pkg from one tree scan. */
    data class ScreenFrame(
        val elements: List<ScreenElement>,
        val snapshot: String,
        val seq: Long,
        val pkg: String
    )

    fun screenFrame(limit: Int = 180, snapshotLimit: Int = 120): ScreenFrame {
        val seq = currentUiSeq()
        val pkg = activePackage()
        val elems = screenElements(limit)
        val focused = focusedInputOnTarget()
        val focusedSig = if (focused != null && !focused.isPassword && !isSensitiveField(focused)) {
            "${focused.viewIdResourceName.orEmpty().substringAfterLast('/')}:${focused.text?.toString().orEmpty().take(120)}"
        } else ""
        val snap = buildSnapshot(pkg, elems, focusedSig, snapshotLimit)
        return ScreenFrame(elems, snap, seq, pkg)
    }

    /** Fast semantic snapshot used to detect UI settle, typing, focus, scroll, and toggle changes. */
    fun screenSnapshot(limit: Int = 120): String =
        screenFrame(limit = limit, snapshotLimit = limit).snapshot

    private fun shortResId(raw: String?): String {
        val id = raw?.substringAfterLast('/')?.trim() ?: return ""
        if (id.length < 3 || id.length > 32) return ""
        val low = id.lowercase()
        if (low in setOf("text1", "text2", "title", "content", "container", "root", "layout", "icon", "image")) {
            return ""
        }
        return id
    }

    private fun nodeState(node: AccessibilityNodeInfo): String {
        val flags = ArrayList<String>(5)
        if (node.isFocused || node.isAccessibilityFocused) flags.add("focused")
        if (node.isCheckable && node.isChecked) flags.add("checked")
        if (node.isSelected) flags.add("selected")
        if (!node.isEnabled) flags.add("disabled")
        if (node.isScrollable) flags.add("scrollable")
        return flags.joinToString(",")
    }

    private fun combineLabels(vararg rawParts: String?): String {
        val clean = ArrayList<String>(3)
        for (raw in rawParts) {
            val part = raw?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
            if (part.isEmpty()) continue
            val low = part.lowercase()
            if (clean.any { it.lowercase() == low || low in it.lowercase() }) continue
            clean.removeAll { existing -> existing.lowercase() in low }
            clean.add(part)
        }
        if (clean.isEmpty()) return ""
        return clean.joinToString(" · ").take(110)
    }

    private fun firstDescendantLabel(node: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 2 || node.isPassword) return ""
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (child.isPassword) continue
            val direct = combineLabels(
                child.text?.toString(),
                child.contentDescription?.toString(),
                nodeHint(child),
                nodeTooltip(child),
                nodeStateDesc(child)
            )
            if (direct.isNotEmpty()) return direct
            val nested = firstDescendantLabel(child, depth + 1)
            if (nested.isNotEmpty()) return nested
        }
        return ""
    }

    private fun collect(
        node: AccessibilityNodeInfo, out: MutableList<ScreenElement>, seen: MutableSet<String>,
        limit: Int, screenW: Int, screenH: Int, inheritedContext: String = ""
    ) {
        if (out.size >= limit) return
        var nextContext = inheritedContext
        if (!node.isPassword) {
            val directLabel = combineLabels(
                node.text?.toString(),
                node.contentDescription?.toString(),
                nodeHint(node),
                nodeTooltip(node),
                nodeStateDesc(node)
            )
            val resId = shortResId(node.viewIdResourceName)
            val state = nodeState(node)
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val hasClick = hasClickAction(node)
            val hugeContainer = bounds.width() > screenW * 0.85 && bounds.height() > screenH * 0.80
            val clickable = hasClick && !(hugeContainer && directLabel.isEmpty() && resId.isEmpty())
            val label = if (directLabel.isNotEmpty() || (!clickable && !node.isEditable)) {
                directLabel
            } else {
                firstDescendantLabel(node)
            }
            val visible = node.isVisibleToUser &&
                bounds.width() > 0 && bounds.height() > 0 &&
                bounds.right > 0 && bounds.bottom > 0 &&
                bounds.left < screenW && bounds.top < screenH
            val isRowLike = !hugeContainer && bounds.height() in (screenH / 25)..(screenH / 3) &&
                bounds.width() >= screenW / 2 && node.childCount >= 2
            if (visible && isRowLike && nextContext.isBlank()) {
                val ctx = firstDescendantLabel(node, depth = 1).trim().take(36)
                if (ctx.length >= 2) nextContext = ctx
            } else if (visible && !clickable && !node.isEditable && directLabel.length in 2..36 &&
                bounds.width() < screenW * 0.85 && nextContext.isBlank()
            ) {
                nextContext = directLabel
            }
            if (visible && (label.isNotEmpty() || clickable || node.isEditable)) {
                val norm = ClickPrecisionGuard.visibleNormalizedBounds(
                    bounds.left, bounds.top, bounds.right, bounds.bottom, screenW, screenH
                )
                if (norm != null) {
                    val left = norm[0]
                    val top = norm[1]
                    val right = norm[2]
                    val bottom = norm[3]
                    val cx = norm[4]
                    val cy = norm[5]
                    val kind = when {
                        node.isEditable -> "input"
                        clickable -> "button"
                        else -> "text"
                    }
                    val rawCtx = if ((clickable || node.isEditable) &&
                        nextContext.isNotBlank() &&
                        !nextContext.equals(label, ignoreCase = true)
                    ) nextContext.take(36) else ""
                    val ctx = if (rawCtx.isBlank() && kind == "button" && label.isBlank()) {
                        IconHintHelper.inferHint(
                            cx = cx,
                            cy = cy,
                            left = left,
                            top = top,
                            right = right,
                            bottom = bottom,
                            className = node.className?.toString().orEmpty(),
                            resId = resId,
                            nearInput = false
                        )
                    } else rawCtx
                    val sig = "$kind|$cx|$cy|$label|$resId"
                    if (seen.add(sig)) {
                        val id = "e${out.size + 1}"
                        out.add(ScreenElement(id, kind, label, cx, cy, left, top, right, bottom, resId, state, ctx))
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, out, seen, limit, screenW, screenH, nextContext) }
            if (out.size >= limit) return
        }
    }

    /**
     * Dialog-free screenshot capture via AccessibilityService.takeScreenshot() (Android 11+/14+),
     * inspired by Freedive. Returns null cleanly on pre-R devices, FLAG_SECURE screens, or OS
     * screenshot rate-limits so AgentEngine falls back to text-only mode without stalling.
     */
    fun captureScreenshotBitmap(timeoutMs: Long = 650L, displayId: Int = targetDisplayId): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val now = System.currentTimeMillis()
        if (now - lastA11yShotMs < 350L) return null
        lastA11yShotMs = now
        val latch = CountDownLatch(1)
        val timedOut = AtomicBoolean(false)
        val outRef = AtomicReference<Bitmap?>(null)
        return try {
            takeScreenshot(
                displayId,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hw = screenshot.hardwareBuffer
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                            if (wrapped != null) {
                                val soft = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                wrapped.recycle()
                                if (timedOut.get()) {
                                    soft?.recycle()
                                } else {
                                    outRef.set(soft)
                                    if (timedOut.get()) {
                                        outRef.getAndSet(null)?.recycle()
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { hw.close() } catch (_: Exception) {}
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
            if (latch.await(timeoutMs.coerceIn(150L, 1200L), TimeUnit.MILLISECONDS)) {
                outRef.getAndSet(null)
            } else {
                timedOut.set(true)
                outRef.getAndSet(null)?.recycle()
                null
            }
        } catch (_: Exception) {
            timedOut.set(true)
            outRef.getAndSet(null)?.recycle()
            null
        }
    }

    companion object {
        @Volatile var instance: PilotAccessibilityService? = null
        @Volatile var targetDisplayId: Int = Display.DEFAULT_DISPLAY
        @Volatile var currentPackage: String = ""
        @Volatile var currentActivity: String = ""
        private val displayPackages = ConcurrentHashMap<Int, String>()
        @Volatile var trainingListener: ((String, String, Int, Int) -> Unit)? = null
        private val uiChangeSeq = AtomicLong(0L)
        private val uiChangeLock = Object()
        private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "divepilot-a11y-shot").apply { isDaemon = true }
        }
        @Volatile private var lastA11yShotMs = 0L

        fun setTargetDisplay(displayId: Int) {
            targetDisplayId = if (displayId > 0) displayId else Display.DEFAULT_DISPLAY
        }

        fun currentPackageFor(displayId: Int = targetDisplayId): String =
            if (displayId == Display.DEFAULT_DISPLAY) currentPackage
            else displayPackages[displayId].orEmpty()

        /** Build a compact semantic snapshot directly from already-collected elements (0 extra tree scans). */
        fun buildSnapshot(
            pkg: String,
            elems: List<ScreenElement>,
            focusedSig: String = "",
            snapshotLimit: Int = 120
        ): String = buildString {
            append(pkg).append('|').append(focusedSig).append('\n')
            val cap = minOf(elems.size, snapshotLimit)
            for (i in 0 until cap) {
                val el = elems[i]
                append(el.kind).append('@').append(el.cx / 15).append(',').append(el.cy / 15)
                    .append(':').append(el.label.take(40))
                    .append(':').append(el.state).append('\n')
            }
        }
    }
}
