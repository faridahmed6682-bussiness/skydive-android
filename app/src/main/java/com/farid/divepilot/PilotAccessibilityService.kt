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

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float, longPress: Boolean = false, onDone: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, if (longPress) 650 else 90)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, onDone: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 380)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = onDone(true)
                override fun onCancelled(g: GestureDescription?) = onDone(false)
            }, null)
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /** True when the focused field looks like a password/OTP field. */
    fun focusedIsPassword(): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return node.isPassword
    }

    /** Set text on the focused editable node; falls back to click-then-set on any editable node. */
    fun typeText(text: String): Boolean {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            if (focused.isPassword) return false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        }
        val root = rootInActiveWindow ?: return false
        val editable = findEditable(root) ?: return false
        if (editable.isPassword) return false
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
