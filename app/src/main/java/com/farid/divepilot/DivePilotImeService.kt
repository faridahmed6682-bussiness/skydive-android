package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Pure JVM-testable helper for IME input-type safety checks and action resolution.
 * Uses Android numeric bitmask values directly so pure JVM unit tests need no Robolectric.
 */
object ImeInputHelper {
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_CLASS_TEXT = 0x00000001
    private const val TYPE_CLASS_NUMBER = 0x00000002
    private const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    private const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

    const val IME_MASK_ACTION = 0x000000ff
    const val IME_ACTION_UNSPECIFIED = 0
    const val IME_ACTION_NONE = 1
    const val IME_ACTION_GO = 2
    const val IME_ACTION_SEARCH = 3
    const val IME_ACTION_SEND = 4
    const val IME_ACTION_NEXT = 5
    const val IME_ACTION_DONE = 6

    fun isPasswordInputType(inputType: Int): Boolean {
        val cls = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        if (cls == TYPE_CLASS_TEXT) {
            return variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD
        }
        if (cls == TYPE_CLASS_NUMBER) {
            return variation == TYPE_NUMBER_VARIATION_PASSWORD
        }
        return false
    }

    /** Return an explicit IME editor action to execute, or null if KEYCODE_ENTER should be sent. */
    fun resolveEditorAction(imeOptions: Int): Int? {
        val action = imeOptions and IME_MASK_ACTION
        return when (action) {
            IME_ACTION_GO, IME_ACTION_SEARCH, IME_ACTION_SEND, IME_ACTION_NEXT, IME_ACTION_DONE -> action
            IME_ACTION_NONE, IME_ACTION_UNSPECIFIED -> null
            else -> null
        }
    }

    fun actionLabel(imeOptions: Int): String = when (imeOptions and IME_MASK_ACTION) {
        IME_ACTION_SEARCH -> "সার্চ"
        IME_ACTION_SEND -> "সেন্ড"
        IME_ACTION_GO -> "যাও"
        IME_ACTION_NEXT -> "পরবর্তী"
        IME_ACTION_DONE -> "সম্পন্ন"
        else -> "⏎"
    }

    /**
     * Return the start index of the Unicode code point immediately before [cursor],
     * so emojis / UTF-16 surrogate pairs are deleted whole instead of leaving broken chars.
     */
    fun previousCodePointStart(text: String, cursor: Int): Int {
        val safeCursor = cursor.coerceIn(0, text.length)
        if (safeCursor <= 0) return 0
        val prev = text[safeCursor - 1]
        if (prev.isLowSurrogate() && safeCursor >= 2 && text[safeCursor - 2].isHighSurrogate()) {
            return safeCursor - 2
        }
        return safeCursor - 1
    }
}

/**
 * Lightweight, optional DivePilot Agent Keyboard (InputMethodService).
 * NOT a replacement for Gboard/Ridmik: provides arrow cursor keys, Backspace,
 * Enter/Search, quick Mic trigger, keyboard switcher, and reliable direct
 * Bengali/Unicode commitText() injection for DivePilot inside stubborn apps
 * (WebViews, Flutter, custom editors).
 *
 * Privacy guarantee: never logs, stores, or transmits any user keystrokes.
 */
class DivePilotImeService : InputMethodService() {
    private var enterKey: TextView? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        enterKey = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        instance = this
        val opts = info?.imeOptions ?: 0
        enterKey?.text = ImeInputHelper.actionLabel(opts)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070D18"))
            setPadding(dp(8), dp(10), dp(8), dp(12))
        }

        // Row 1: Primary Agent + Cursor Controls
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val micBtn = keyCap("🎙️", "#0E7490", "#A5F3FC", weight = 1.1f, desc = "DivePilot ভয়েস") {
            launchVoice()
        }
        val leftBtn = keyCap("←", "#111C31", "#E2E8F0", weight = 1.15f, desc = "কার্সর বামে", repeatable = true) {
            moveCursor(-1)
        }
        val rightBtn = keyCap("→", "#111C31", "#E2E8F0", weight = 1.15f, desc = "কার্সর ডানে", repeatable = true) {
            moveCursor(1)
        }
        val delBtn = keyCap("⌫", "#1E293B", "#FB7185", weight = 1.15f, desc = "মুছুন", repeatable = true) {
            deleteBack()
        }
        val enter = keyCap(
            ImeInputHelper.actionLabel(currentInputEditorInfo?.imeOptions ?: 0),
            "#0D9488", "#042F2E", weight = 1.3f, desc = "Enter বা Search"
        ) { performEnterOrSearch() }
        enterKey = enter
        val switchBtn = keyCap("🌐", "#111C31", "#22D3EE", weight = 0.95f, desc = "কীবোর্ড বদলান") {
            showPicker()
        }
        listOf(micBtn, leftBtn, rightBtn, delBtn, enter, switchBtn).forEach { row1.addView(it) }
        root.addView(row1)

        // Row 2: Quick Edit Strip + Subtle Hint
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val selectAllBtn = smallChip("সব সিলেক্ট") {
            currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
        }
        val copyBtn = smallChip("কপি") {
            val info = currentInputEditorInfo
            if (info == null || !ImeInputHelper.isPasswordInputType(info.inputType)) {
                currentInputConnection?.performContextMenuAction(android.R.id.copy)
            }
        }
        val pasteBtn = smallChip("পেস্ট") {
            currentInputConnection?.performContextMenuAction(android.R.id.paste)
        }
        val hideBtn = smallChip("লুকান") {
            requestHideSelf(0)
        }
        listOf(selectAllBtn, copyBtn, pasteBtn, hideBtn).forEach { row2.addView(it) }
        root.addView(row2)

        root.addView(TextView(this).apply {
            text = "DivePilot Agent Keyboard • Gboard-এ ফিরতে 🌐 চাপুন (কোনো লেখা save হয় না)"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 10.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })
        return root
    }

    private fun keyCap(
        label: String,
        bgHex: String,
        fgHex: String,
        weight: Float,
        desc: String,
        repeatable: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(fgHex))
        textSize = if (label.length <= 2) 19f else 13.5f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(52)
        contentDescription = desc
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor("#24344D"))
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(52), weight).apply {
            marginStart = dp(3); marginEnd = dp(3)
        }
        if (repeatable) {
            val repeatRunnable = object : Runnable {
                override fun run() {
                    onClick()
                    handler?.postDelayed(this, 85L)
                }
            }
            setOnTouchListener { v, e ->
                when (e.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onClick()
                        handler?.postDelayed(repeatRunnable, 380L)
                        true
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        handler?.removeCallbacks(repeatRunnable)
                        true
                    }
                    else -> false
                }
            }
        } else {
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
    }

    private fun smallChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor("#CBD5E1"))
        textSize = 12f
        gravity = Gravity.CENTER
        minHeight = dp(48)
        contentDescription = label
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#0F1A2E"))
            setStroke(dp(1), Color.parseColor("#1E2F4A"))
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginStart = dp(3); marginEnd = dp(3)
        }
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun launchVoice() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_QUICK_VOICE
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun showPicker() {
        try {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showInputMethodPicker()
        } catch (_: Exception) {}
    }

    /** Direct Unicode/Bengali injection for DivePilot agent. Strictly blocked on password fields. */
    fun commitAgentText(text: String): Boolean {
        if (text.isEmpty()) return false
        val info = currentInputEditorInfo
        if (info != null && ImeInputHelper.isPasswordInputType(info.inputType)) return false
        val ic = currentInputConnection ?: return false
        return try { ic.commitText(text, 1) } catch (_: Exception) { false }
    }

    fun moveCursor(delta: Int): Boolean {
        val ic = currentInputConnection ?: return false
        val steps = kotlin.math.abs(delta).coerceIn(1, 20)
        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        return try {
            repeat(steps) {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
            true
        } catch (_: Exception) { false }
    }

    fun deleteBack(): Boolean {
        val ic = currentInputConnection ?: return false
        return try {
            val selected = ic.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                ic.commitText("", 1)
            } else {
                ic.deleteSurroundingTextInCodePoints(1, 0)
            }
        } catch (_: Exception) { false }
    }

    fun performEnterOrSearch(): Boolean {
        val ic = currentInputConnection ?: return false
        val opts = currentInputEditorInfo?.imeOptions ?: 0
        val action = ImeInputHelper.resolveEditorAction(opts)
        return try {
            if (action != null && ic.performEditorAction(action)) return true
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            true
        } catch (_: Exception) { false }
    }

    companion object {
        @Volatile var instance: DivePilotImeService? = null

        fun isEnabled(context: Context): Boolean {
            return try {
                val imm = context.getSystemService(InputMethodManager::class.java) ?: return false
                imm.enabledInputMethodList.any { it.packageName == context.packageName }
            } catch (_: Exception) { false }
        }

        fun isSelected(context: Context): Boolean {
            return try {
                val current = AndroidSettings.Secure.getString(
                    context.contentResolver, AndroidSettings.Secure.DEFAULT_INPUT_METHOD
                ).orEmpty()
                current.startsWith("${context.packageName}/")
            } catch (_: Exception) { false }
        }

        fun openSettings(context: Context) {
            try {
                context.startActivity(
                    Intent(AndroidSettings.ACTION_INPUT_METHOD_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {}
        }

        fun showPicker(context: Context) {
            try {
                context.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
            } catch (_: Exception) {}
        }
    }
}
