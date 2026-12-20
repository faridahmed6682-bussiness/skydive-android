package com.farid.divepilot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class PilotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.let { if (it.isNotBlank()) currentPackage = it }
    }

    override fun onInterrupt() { /* user/system interrupted feedback */ }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float, longPress: Boolean = false, onDone: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, if (longPress) 650 else 90)
        val queued = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, null)
        if (!queued) onDone(false)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, onDone: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 380)
        val queued = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, null)
        if (!queued) onDone(false)
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /** True when the focused field looks like a password/OTP/PIN field. */
    fun focusedIsPassword(): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return isSensitiveField(node)
    }

    fun isSensitiveField(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val label = listOfNotNull(
            node.hintText?.toString(), node.contentDescription?.toString(),
            node.viewIdResourceName
        ).joinToString(" ").lowercase()
        return listOf("password", "passcode", "otp", "pin", "cvv", "secret",
            "পাসওয়ার্ড", "কোড").any { it in label }
    }

    /** Real label of the deepest clickable/editable element under a point. */
    fun nodeTextAt(px: Int, py: Int): String {
        val root = rootInActiveWindow ?: return ""
        val node = deepestAt(root, px, py) ?: return ""
        return listOfNotNull(
            node.text?.toString(), node.contentDescription?.toString(),
            node.hintText?.toString()
        ).joinToString(" ").trim()
    }

    fun isEditableAt(px: Int, py: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        return deepestAt(root, px, py)?.isEditable == true
    }

    private fun deepestAt(node: AccessibilityNodeInfo, px: Int, py: Int): AccessibilityNodeInfo? {
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(px, py)) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            deepestAt(child, px, py)?.let { if (it.isClickable || it.isEditable) return it }
        }
        return if (node.isClickable || node.isEditable) node else null
    }

    /** Set text on the focused editable node; falls back to click-then-set on any editable node. */
    fun typeText(text: String): Boolean {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            if (isSensitiveField(focused)) return false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        }
        val root = rootInActiveWindow ?: return false
        val editable = findEditable(root) ?: return false
        if (isSensitiveField(editable)) return false
        editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child -> findEditable(child)?.let { return it } }
        }
        return null
    }

    /** Compact visible-text dump to ground the model alongside the screenshot. */
    fun screenText(limit: Int = 60): String {
        val root = rootInActiveWindow ?: return ""
        val out = ArrayList<String>()
        collect(root, out, limit)
        return out.distinct().joinToString("\n")
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<String>, limit: Int) {
        if (out.size >= limit) return
        if (node.isPassword) return // never send password text to the provider
        val t = node.text?.toString()?.trim()
        val d = node.contentDescription?.toString()?.trim()
        if (!t.isNullOrEmpty()) out.add(if (node.isClickable) "[button] $t" else t)
        else if (!d.isNullOrEmpty() && node.isClickable) out.add("[button] $d")
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, out, limit) }
            if (out.size >= limit) return
        }
    }

    companion object {
        @Volatile var instance: PilotAccessibilityService? = null
        @Volatile var currentPackage: String = ""
    }
}
