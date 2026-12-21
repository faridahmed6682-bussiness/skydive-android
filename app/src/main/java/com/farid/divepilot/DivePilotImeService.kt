package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicLong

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

private enum class KeyboardLayoutMode {
    EN,
    BN_PHONETIC,
    BN_DIRECT,
    SYMBOLS,
    EMOJI
}

/**
 * Full interactive DivePilot Keyboard (InputMethodService):
 * - English QWERTY (Shift / Caps), Bangla Phonetic (Avro-style live conversion), Direct Bangla letters,
 *   Numbers & Symbols, Emoji grid, cursor arrows, and Voice trigger.
 * - Built-in context-aware "AI রিপ্লাই" bar: reads previous & running messages on the screen,
 *   detects Bangla vs English and tone, and generates one-tap contextual replies right inside chats.
 *
 * Privacy guarantee: never logs, stores, or transmits user keystrokes; AI reply reading is strictly
 * blocked on password/PIN/OTP fields.
 */
class DivePilotImeService : InputMethodService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val replySeq = AtomicLong(0L)

    private var rootLayout: LinearLayout? = null
    private var stripContainer: LinearLayout? = null
    private var keysContainer: LinearLayout? = null
    private var modeChip: TextView? = null
    private var aiChip: TextView? = null
    private var enterKey: TextView? = null

    private var mode = KeyboardLayoutMode.EN
    private var lastAlphaMode = KeyboardLayoutMode.EN
    private var shifted = false
    private var capsLock = false
    private var lastShiftTapMs = 0L
    private var banglaDirectPage = 0

    private val phoneticBuffer = StringBuilder()
    private var aiReplies: List<String> = emptyList()
    private var selectedAiIdx = 0
    private var insertedAiReply = ""
    private var aiLoading = false
    private var aiStatusHint = ""

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        replySeq.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        rootLayout = null
        stripContainer = null
        keysContainer = null
        modeChip = null
        aiChip = null
        enterKey = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        instance = this
        clearComposingOnly()
        aiReplies = emptyList()
        selectedAiIdx = 0
        insertedAiReply = ""
        aiLoading = false
        aiStatusHint = ""
        val opts = info?.imeOptions ?: 0
        enterKey?.text = ImeInputHelper.actionLabel(opts)
        val isNum = info != null && (info.inputType and 0x0f) == 2
        if (isNum && mode != KeyboardLayoutMode.SYMBOLS) {
            mode = KeyboardLayoutMode.SYMBOLS
            rebuildKeys()
        } else if (!isNum && mode == KeyboardLayoutMode.SYMBOLS) {
            mode = lastAlphaMode
            rebuildKeys()
        }
        updateModeBadge()
        rebuildSuggestionStrip()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        replySeq.incrementAndGet()
        commitPhoneticTopIfNeeded(appendSpace = false)
        aiLoading = false
        super.onFinishInputView(finishingInput)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070D18"))
            setPadding(dp(4), dp(6), dp(4), dp(8))
        }
        rootLayout = root

        // Row 1: Utility + AI Reply + Language + Cursor + IME Switcher
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(4))
        }
        val aiBtn = pillButton("✨ AI রিপ্লাই", "#0F766E", "#CCFBF1", weight = 1.45f, desc = "চ্যাট দেখে রিপ্লাই তৈরি করুন") {
            fetchContextReplies()
        }
        aiChip = aiBtn

        val langBtn = pillButton(modeLabel(), "#1E293B", "#38BDF8", weight = 1.05f, desc = "ভাষা বদলান (EN / অভ্র / বাংলা)") {
            cycleAlphaMode()
        }
        modeChip = langBtn

        val micBtn = pillButton("🎙️", "#111C31", "#A5F3FC", weight = 0.7f, desc = "DivePilot ভয়েস") {
            launchVoice()
        }
        val leftBtn = pillButton("←", "#111C31", "#E2E8F0", weight = 0.65f, desc = "কার্সর বামে", repeatable = true) {
            commitPhoneticTopIfNeeded(false)
            moveCursor(-1)
        }
        val rightBtn = pillButton("→", "#111C31", "#E2E8F0", weight = 0.65f, desc = "কার্সর ডানে", repeatable = true) {
            commitPhoneticTopIfNeeded(false)
            moveCursor(1)
        }
        val switchBtn = pillButton("🌐", "#111C31", "#22D3EE", weight = 0.65f, desc = "কীবোর্ড বাছুন") {
            showPicker()
        }
        val hideBtn = pillButton("▾", "#111C31", "#94A3B8", weight = 0.65f, desc = "কীবোর্ড লুকান") {
            requestHideSelf(0)
        }
        listOf(aiBtn, langBtn, micBtn, leftBtn, rightBtn, switchBtn, hideBtn).forEach { header.addView(it) }
        root.addView(header)

        // Row 2: Dynamic Suggestion / AI Chat Reply / Quick Action Strip
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        stripContainer = strip
        scroll.addView(strip)
        root.addView(scroll)

        // Rows 3..6: Full Interactive Keyboard Keys
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        keysContainer = keys
        root.addView(keys)

        rebuildSuggestionStrip()
        rebuildKeys()
        return root
    }

    private fun modeLabel(): String = when (mode) {
        KeyboardLayoutMode.EN -> "EN"
        KeyboardLayoutMode.BN_PHONETIC -> "অভ্র"
        KeyboardLayoutMode.BN_DIRECT -> "বাংলা"
        KeyboardLayoutMode.SYMBOLS -> if (lastAlphaMode == KeyboardLayoutMode.EN) "123" else "১২৩"
        KeyboardLayoutMode.EMOJI -> "😊"
    }

    private fun updateModeBadge() {
        modeChip?.text = modeLabel()
        aiChip?.text = if (aiLoading) "⏳ পড়ছি…" else "✨ AI রিপ্লাই"
    }

    private fun cycleAlphaMode() {
        commitPhoneticTopIfNeeded(false)
        mode = when (mode) {
            KeyboardLayoutMode.EN -> KeyboardLayoutMode.BN_PHONETIC
            KeyboardLayoutMode.BN_PHONETIC -> KeyboardLayoutMode.BN_DIRECT
            KeyboardLayoutMode.BN_DIRECT -> KeyboardLayoutMode.EN
            KeyboardLayoutMode.SYMBOLS, KeyboardLayoutMode.EMOJI -> when (lastAlphaMode) {
                KeyboardLayoutMode.EN -> KeyboardLayoutMode.BN_PHONETIC
                KeyboardLayoutMode.BN_PHONETIC -> KeyboardLayoutMode.BN_DIRECT
                else -> KeyboardLayoutMode.EN
            }
        }
        if (mode in setOf(KeyboardLayoutMode.EN, KeyboardLayoutMode.BN_PHONETIC, KeyboardLayoutMode.BN_DIRECT)) {
            lastAlphaMode = mode
        }
        shifted = false
        capsLock = false
        updateModeBadge()
        rebuildSuggestionStrip()
        rebuildKeys()
    }

    private fun rebuildSuggestionStrip() {
        val strip = stripContainer ?: return
        strip.removeAllViews()

        if (phoneticBuffer.isNotEmpty() && mode == KeyboardLayoutMode.BN_PHONETIC) {
            val cands = BanglaPhonetic.candidates(phoneticBuffer.toString())
            cands.forEachIndexed { idx, word ->
                val bg = if (idx == 0) "#0E7490" else "#0F1A2E"
                val fg = if (idx == 0) "#ECFEFF" else "#E2E8F0"
                strip.addView(stripChip(word, bg, fg) {
                    commitTextDirect("$word ")
                    phoneticBuffer.clear()
                    rebuildSuggestionStrip()
                })
            }
            return
        }

        if (aiLoading) {
            strip.addView(stripChip("চ্যাট পড়ে উত্তর তৈরি হচ্ছে…", "#0F1A2E", "#38BDF8") {})
            return
        }

        if (aiReplies.isNotEmpty()) {
            aiReplies.forEachIndexed { idx, reply ->
                val isSelected = insertedAiReply == reply && idx == selectedAiIdx
                val label = if (isSelected) "✓ $reply" else reply
                val bg = if (isSelected) "#0F4C5C" else "#112238"
                val fg = if (isSelected) "#ECFEFF" else "#E2E8F0"
                strip.addView(stripChip(label, bg, fg, maxWidthDp = 240) {
                    if (insertedAiReply != reply) {
                        if (commitAgentText(reply, insertedAiReply)) {
                            insertedAiReply = reply
                        }
                    }
                    selectedAiIdx = idx
                    rebuildSuggestionStrip()
                })
            }
            strip.addView(stripChip("📤 পাঠান", "#0D9488", "#042F2E") {
                val chosen = aiReplies.getOrNull(selectedAiIdx) ?: aiReplies.firstOrNull()
                if (!chosen.isNullOrBlank() && insertedAiReply != chosen) {
                    commitAgentText(chosen, insertedAiReply)
                }
                aiReplies = emptyList()
                selectedAiIdx = 0
                insertedAiReply = ""
                rebuildSuggestionStrip()
                mainHandler.postDelayed({
                    val a11y = PilotAccessibilityService.instance
                    if (a11y != null) a11y.clickSendOrEnter { performEnterOrSearch() }
                    else performEnterOrSearch()
                }, 60L)
            })
            strip.addView(stripChip("🔄", "#1E293B", "#94A3B8") {
                fetchContextReplies()
            })
            return
        }

        if (aiStatusHint.isNotBlank()) {
            strip.addView(stripChip(aiStatusHint, "#1E293B", "#FBBF24") {
                aiStatusHint = ""
                rebuildSuggestionStrip()
            })
        }

        strip.addView(stripChip("📋 পেস্ট", "#0F1A2E", "#CBD5E1") {
            currentInputConnection?.performContextMenuAction(android.R.id.paste)
        })
        strip.addView(stripChip("সব সিলেক্ট", "#0F1A2E", "#CBD5E1") {
            currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
        })
        if (mode == KeyboardLayoutMode.BN_PHONETIC) {
            strip.addView(stripChip("Phonetic: kemon → কেমন", "#091322", "#64748B") {})
        } else if (mode == KeyboardLayoutMode.BN_DIRECT) {
            strip.addView(stripChip("সরাসরি বাংলা বর্ণ", "#091322", "#64748B") {})
        } else {
            strip.addView(stripChip("বাংলা / English চ্যাট মোড", "#091322", "#64748B") {})
        }
    }

    private fun rebuildKeys() {
        val container = keysContainer ?: return
        container.removeAllViews()
        enterKey = null

        when (mode) {
            KeyboardLayoutMode.EN -> buildAlphaQwerty(container, phonetic = false)
            KeyboardLayoutMode.BN_PHONETIC -> buildAlphaQwerty(container, phonetic = true)
            KeyboardLayoutMode.BN_DIRECT -> buildBanglaDirect(container)
            KeyboardLayoutMode.SYMBOLS -> buildSymbols(container)
            KeyboardLayoutMode.EMOJI -> buildEmoji(container)
        }
    }

    private fun buildAlphaQwerty(container: LinearLayout, phonetic: Boolean) {
        val r1 = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
        val r2 = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
        val r3 = listOf("z", "x", "c", "v", "b", "n", "m")

        container.addView(keyRow { row ->
            r1.forEach { ch ->
                val disp = if (shifted || capsLock) ch.uppercase() else ch
                row.addView(charKey(disp, weight = 1f) { onAlphaChar(disp) })
            }
        })
        container.addView(keyRow(sidePadDp = 14) { row ->
            r2.forEach { ch ->
                val disp = if (shifted || capsLock) ch.uppercase() else ch
                row.addView(charKey(disp, weight = 1f) { onAlphaChar(disp) })
            }
        })
        container.addView(keyRow { row ->
            val shiftLabel = when {
                capsLock -> "⇪"
                shifted -> "⬆"
                else -> "⇧"
            }
            val shiftBg = if (shifted || capsLock) "#0E7490" else "#1E293B"
            val shiftFg = if (shifted || capsLock) "#ECFEFF" else "#CBD5E1"
            row.addView(funcKey(shiftLabel, shiftBg, shiftFg, weight = 1.45f, desc = "Shift") {
                onShiftTap()
            })
            r3.forEach { ch ->
                val disp = if (shifted || capsLock) ch.uppercase() else ch
                row.addView(charKey(disp, weight = 1f) { onAlphaChar(disp) })
            }
            row.addView(funcKey("⌫", "#1E293B", "#FB7185", weight = 1.45f, desc = "মুছুন", repeatable = true) {
                onBackspacePressed()
            })
        })
        container.addView(bottomActionRow(
            leftLabel = if (phonetic) "১২৩" else "?123",
            spaceLabel = if (phonetic) "DivePilot • অভ্র বাংলা" else "DivePilot • English",
            periodChar = if (phonetic) "।" else "."
        ))
    }

    private fun buildBanglaDirect(container: LinearLayout) {
        val pageRows: List<List<String>> = if (banglaDirectPage == 0) {
            listOf(
                listOf("া", "ি", "ী", "ু", "ূ", "ে", "ৈ", "ো", "ৌ", "ং"),
                listOf("ক", "খ", "গ", "ঘ", "চ", "ছ", "জ", "ঝ", "ট", "ঠ"),
                listOf("ড", "ঢ", "ত", "থ", "দ", "ধ", "ন", "প", "ফ", "ব")
            )
        } else {
            listOf(
                listOf("১", "২", "৩", "৪", "৫", "৬", "৭", "৮", "৯", "০"),
                listOf("অ", "আ", "ই", "ঈ", "উ", "ঊ", "ঋ", "এ", "ঐ", "ও"),
                listOf("ঔ", "ঙ", "ঞ", "ণ", "ড়", "ঢ়", "য়", "ৎ", "ঃ", "ঁ")
            )
        }
        pageRows.forEach { chars ->
            container.addView(keyRow { row ->
                chars.forEach { ch ->
                    row.addView(charKey(ch, weight = 1f) { commitTextDirect(ch) })
                }
            })
        }
        val row4Chars = if (banglaDirectPage == 0) {
            listOf("ভ", "ম", "য", "র", "ল", "শ", "ষ", "স", "হ")
        } else {
            listOf("্", "ক্ষ", "জ্ঞ", "?", "!", ",", "-", ":", "\"")
        }
        container.addView(keyRow { row ->
            val toggleText = if (banglaDirectPage == 0) "অ-ঔ" else "ক-হ"
            row.addView(funcKey(toggleText, "#1E293B", "#38BDF8", weight = 1.35f, desc = "বাংলা পাতা বদলান") {
                banglaDirectPage = if (banglaDirectPage == 0) 1 else 0
                rebuildKeys()
            })
            row4Chars.forEach { ch ->
                row.addView(charKey(ch, weight = 1f) { commitTextDirect(ch) })
            }
            row.addView(funcKey("⌫", "#1E293B", "#FB7185", weight = 1.35f, desc = "মুছুন", repeatable = true) {
                onBackspacePressed()
            })
        })
        container.addView(bottomActionRow(
            leftLabel = "১২৩",
            spaceLabel = "DivePilot • বাংলা",
            periodChar = "।"
        ))
    }

    private fun buildSymbols(container: LinearLayout) {
        val digits = if (lastAlphaMode == KeyboardLayoutMode.EN) {
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        } else {
            listOf("১", "২", "৩", "৪", "৫", "৬", "৭", "৮", "৯", "০")
        }
        val r2 = listOf("@", "#", "$", "৳", "&", "-", "+", "(", ")", "/")
        val r3 = listOf("*", "\"", "'", ":", ";", "!", "?", "_", "=")
        container.addView(keyRow { row ->
            digits.forEach { ch -> row.addView(charKey(ch, weight = 1f) { commitTextDirect(ch) }) }
        })
        container.addView(keyRow { row ->
            r2.forEach { ch -> row.addView(charKey(ch, weight = 1f) { commitTextDirect(ch) }) }
        })
        container.addView(keyRow { row ->
            r3.forEach { ch -> row.addView(charKey(ch, weight = 1f) { commitTextDirect(ch) }) }
            row.addView(funcKey("⌫", "#1E293B", "#FB7185", weight = 1.3f, desc = "মুছুন", repeatable = true) {
                onBackspacePressed()
            })
        })
        container.addView(bottomActionRow(
            leftLabel = if (lastAlphaMode == KeyboardLayoutMode.EN) "ABC" else "কখগ",
            spaceLabel = "Space",
            periodChar = if (lastAlphaMode == KeyboardLayoutMode.EN) "." else "।",
            isSymbolOrEmoji = true
        ))
    }

    private fun buildEmoji(container: LinearLayout) {
        val emojiRows = listOf(
            listOf("😊", "😂", "❤️", "👍", "🙏", "😭", "😍", "🔥", "🎉", "👌"),
            listOf("🤔", "😅", "🤝", "👏", "🙌", "💯", "✅", "❌", "🥰", "✨"),
            listOf("😎", "🤗", "👋", "🤩", "🥳", "🥺", "💔", "🌟", "💬", "✔️")
        )
        emojiRows.forEach { emojis ->
            container.addView(keyRow { row ->
                emojis.forEach { em ->
                    row.addView(charKey(em, weight = 1f) { commitTextDirect(em) })
                }
            })
        }
        container.addView(keyRow { row ->
            row.addView(funcKey(
                if (lastAlphaMode == KeyboardLayoutMode.EN) "ABC" else "কখগ",
                "#1E293B", "#38BDF8", weight = 1.5f, desc = "অক্ষরে ফিরুন"
            ) {
                mode = lastAlphaMode
                updateModeBadge()
                rebuildSuggestionStrip()
                rebuildKeys()
            })
            row.addView(charKey(" ", weight = 4.2f, display = "Space") { onSpacePressed() })
            row.addView(funcKey("⌫", "#1E293B", "#FB7185", weight = 1.4f, desc = "মুছুন", repeatable = true) {
                onBackspacePressed()
            })
            val enter = funcKey(
                ImeInputHelper.actionLabel(currentInputEditorInfo?.imeOptions ?: 0),
                "#0D9488", "#042F2E", weight = 1.6f, desc = "Enter বা Send"
            ) { onEnterPressed() }
            enterKey = enter
            row.addView(enter)
        })
    }

    private fun bottomActionRow(
        leftLabel: String,
        spaceLabel: String,
        periodChar: String,
        isSymbolOrEmoji: Boolean = false
    ): LinearLayout = keyRow { row ->
        row.addView(funcKey(leftLabel, "#1E293B", "#CBD5E1", weight = 1.35f, desc = "সংখ্যা ও চিহ্ন") {
            commitPhoneticTopIfNeeded(false)
            mode = if (isSymbolOrEmoji) lastAlphaMode else KeyboardLayoutMode.SYMBOLS
            updateModeBadge()
            rebuildSuggestionStrip()
            rebuildKeys()
        })
        row.addView(funcKey("😊", "#111C31", "#FDE68A", weight = 1.0f, desc = "ইমোজি") {
            commitPhoneticTopIfNeeded(false)
            mode = if (mode == KeyboardLayoutMode.EMOJI) lastAlphaMode else KeyboardLayoutMode.EMOJI
            updateModeBadge()
            rebuildSuggestionStrip()
            rebuildKeys()
        })
        row.addView(charKey(",", weight = 0.85f) {
            commitPhoneticTopIfNeeded(false)
            commitTextDirect(",")
        })
        row.addView(charKey(spaceLabel, weight = 3.6f, isSpace = true) {
            onSpacePressed()
        })
        row.addView(charKey(periodChar, weight = 0.85f) {
            commitPhoneticTopIfNeeded(false)
            commitTextDirect(periodChar)
        })
        val enter = funcKey(
            ImeInputHelper.actionLabel(currentInputEditorInfo?.imeOptions ?: 0),
            "#0D9488", "#042F2E", weight = 1.55f, desc = "Enter বা Send"
        ) { onEnterPressed() }
        enterKey = enter
        row.addView(enter)
    }

    private fun onShiftTap() {
        val now = System.currentTimeMillis()
        if (!shifted && !capsLock) {
            shifted = true
            lastShiftTapMs = now
        } else if (shifted && !capsLock && now - lastShiftTapMs < 400L) {
            capsLock = true
            shifted = false
        } else {
            shifted = false
            capsLock = false
        }
        rebuildKeys()
    }

    private fun onAlphaChar(ch: String) {
        if (mode == KeyboardLayoutMode.BN_PHONETIC) {
            phoneticBuffer.append(ch)
            val top = BanglaPhonetic.candidates(phoneticBuffer.toString()).firstOrNull() ?: phoneticBuffer.toString()
            try { currentInputConnection?.setComposingText(top, 1) } catch (_: Exception) {}
            rebuildSuggestionStrip()
        } else {
            commitTextDirect(ch)
        }
        if (shifted && !capsLock) {
            shifted = false
            rebuildKeys()
        }
    }

    private fun onSpacePressed() {
        if (mode == KeyboardLayoutMode.BN_PHONETIC && phoneticBuffer.isNotEmpty()) {
            commitPhoneticTopIfNeeded(appendSpace = true)
        } else {
            commitTextDirect(" ")
        }
    }

    private fun onBackspacePressed() {
        if (mode == KeyboardLayoutMode.BN_PHONETIC && phoneticBuffer.isNotEmpty()) {
            phoneticBuffer.deleteCharAt(phoneticBuffer.length - 1)
            if (phoneticBuffer.isEmpty()) {
                clearComposingOnly()
            } else {
                val top = BanglaPhonetic.candidates(phoneticBuffer.toString()).firstOrNull() ?: phoneticBuffer.toString()
                try { currentInputConnection?.setComposingText(top, 1) } catch (_: Exception) {}
            }
            rebuildSuggestionStrip()
        } else {
            deleteBack()
        }
    }

    private fun onEnterPressed() {
        if (mode == KeyboardLayoutMode.BN_PHONETIC && phoneticBuffer.isNotEmpty()) {
            commitPhoneticTopIfNeeded(appendSpace = false)
            return
        }
        performEnterOrSearch()
    }

    private fun commitPhoneticTopIfNeeded(appendSpace: Boolean) {
        if (phoneticBuffer.isEmpty()) return
        val top = BanglaPhonetic.candidates(phoneticBuffer.toString()).firstOrNull() ?: phoneticBuffer.toString()
        phoneticBuffer.clear()
        try {
            currentInputConnection?.commitText(if (appendSpace) "$top " else top, 1)
        } catch (_: Exception) {}
        rebuildSuggestionStrip()
    }

    private fun commitTextDirect(text: String) {
        val ic = currentInputConnection ?: return
        try {
            phoneticBuffer.clear()
            ic.commitText(text, 1)
        } catch (_: Exception) {}
    }

    private fun clearComposingOnly() {
        phoneticBuffer.clear()
        try { currentInputConnection?.setComposingText("", 1) } catch (_: Exception) {}
    }

    private fun fetchContextReplies() {
        val info = currentInputEditorInfo
        val a11y = PilotAccessibilityService.instance
        if ((info != null && ImeInputHelper.isPasswordInputType(info.inputType)) ||
            a11y?.focusedIsPassword() == true
        ) {
            aiReplies = emptyList()
            aiStatusHint = "🔒 পাসওয়ার্ড ফিল্ড — AI রিপ্লাই বন্ধ"
            rebuildSuggestionStrip()
            return
        }
        val draft = try {
            val extracted = currentInputConnection?.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString().orEmpty()
            if (phoneticBuffer.isNotEmpty()) "$extracted ${phoneticBuffer}".trim() else extracted.trim()
        } catch (_: Exception) { "" }

        val elements = a11y?.screenElements() ?: emptyList()
        val digest = ChatContextAnalyzer.extractThread(elements, draftText = draft)
        val seq = replySeq.incrementAndGet()
        aiLoading = true
        aiStatusHint = ""
        selectedAiIdx = 0
        insertedAiReply = ""
        updateModeBadge()
        rebuildSuggestionStrip()

        Thread {
            val replies = try {
                val lanes = Settings(applicationContext).lanes()
                ModelClient.generateChatReplies(lanes, digest)
            } catch (_: Exception) {
                ChatContextAnalyzer.offlineFallbackReplies(digest)
            }
            mainHandler.post {
                if (replySeq.get() != seq || rootLayout == null) return@post
                aiLoading = false
                aiReplies = replies
                selectedAiIdx = 0
                insertedAiReply = ""
                updateModeBadge()
                rebuildSuggestionStrip()
            }
        }.apply { name = "divepilot-ime-reply"; start() }
    }

    private fun keyRow(sidePadDp: Int = 2, build: (LinearLayout) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(sidePadDp), dp(2), dp(sidePadDp), dp(2))
            build(this)
        }

    private fun charKey(
        label: String,
        weight: Float,
        display: String = label,
        isSpace: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = display
        setTextColor(Color.parseColor(if (isSpace) "#94A3B8" else "#F1F5F9"))
        textSize = if (isSpace) 12f else if (display.length >= 2) 15f else 18f
        if (!isSpace && display.length == 1) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(46)
        contentDescription = if (isSpace) "Space" else display
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor(if (isSpace) "#132036" else "#16243B"))
            setStroke(dp(1), Color.parseColor("#243652"))
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(46), weight).apply {
            marginStart = dp(2); marginEnd = dp(2)
        }
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun funcKey(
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
        textSize = if (label.length <= 2) 17f else 13f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(46)
        contentDescription = desc
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor("#2B3D5B"))
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(46), weight).apply {
            marginStart = dp(2); marginEnd = dp(2)
        }
        if (repeatable) attachRepeatableTouch(this, onClick)
        else setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun pillButton(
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
        textSize = if (label.length <= 2) 15f else 11.5f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(40)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        contentDescription = desc
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor("#233652"))
        }
        layoutParams = LinearLayout.LayoutParams(0, dp(40), weight).apply {
            marginStart = dp(2); marginEnd = dp(2)
        }
        if (repeatable) attachRepeatableTouch(this, onClick)
        else setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun stripChip(
        label: String,
        bgHex: String,
        fgHex: String,
        maxWidthDp: Int = 320,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(fgHex))
        textSize = 12.5f
        gravity = Gravity.CENTER_VERTICAL
        setSingleLine(true)
        maxWidth = dp(maxWidthDp)
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(38)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        contentDescription = label
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor("#243A59"))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(38)
        ).apply { marginStart = dp(3); marginEnd = dp(3) }
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun attachRepeatableTouch(view: View, onClick: () -> Unit) {
        val repeatRunnable = object : Runnable {
            override fun run() {
                onClick()
                mainHandler.postDelayed(this, 85L)
            }
        }
        view.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onClick()
                    mainHandler.postDelayed(repeatRunnable, 360L)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(repeatRunnable)
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(repeatRunnable)
                    true
                }
                else -> false
            }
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

    /** Direct Unicode/Bengali injection for DivePilot agent. Replaces [previousReply] if still before cursor. Strictly blocked on password fields. */
    fun commitAgentText(text: String, previousReply: String = ""): Boolean {
        if (text.isEmpty()) return false
        val info = currentInputEditorInfo
        if (info != null && ImeInputHelper.isPasswordInputType(info.inputType)) return false
        val ic = currentInputConnection ?: return false
        return try {
            clearComposingOnly()
            if (previousReply.isNotEmpty() && previousReply != text) {
                val before = ic.getTextBeforeCursor(previousReply.length, 0)?.toString()
                if (before == previousReply) {
                    ic.deleteSurroundingText(previousReply.length, 0)
                }
            }
            phoneticBuffer.clear()
            ic.commitText(text, 1)
        } catch (_: Exception) { false }
    }

    /** Clears existing non-password input text first, then commits [text] cleanly. */
    fun clearAndCommitAgentText(text: String): Boolean {
        if (text.isEmpty()) return false
        val info = currentInputEditorInfo
        if (info != null && ImeInputHelper.isPasswordInputType(info.inputType)) return false
        val ic = currentInputConnection ?: return false
        return try {
            ic.beginBatchEdit()
            try {
                clearComposingOnly()
                val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)?.text
                if (!extracted.isNullOrEmpty()) {
                    ic.setSelection(0, extracted.length)
                    ic.commitText("", 1)
                } else {
                    val beforeLen = ic.getTextBeforeCursor(2000, 0)?.length ?: 0
                    val afterLen = ic.getTextAfterCursor(2000, 0)?.length ?: 0
                    if (beforeLen > 0 || afterLen > 0) {
                        ic.deleteSurroundingText(beforeLen, afterLen)
                    }
                }
                phoneticBuffer.clear()
                ic.commitText(text, 1)
            } finally {
                ic.endBatchEdit()
            }
        } catch (_: Exception) { false }
    }

    fun hideKeyboard(): Boolean {
        return try {
            mainHandler.post {
                try { requestHideSelf(0) } catch (_: Exception) {}
            }
            true
        } catch (_: Exception) { false }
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
