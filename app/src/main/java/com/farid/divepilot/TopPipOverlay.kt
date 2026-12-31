package com.farid.divepilot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Modular top-docked always-on-top PiP mini-control bar, inline quick chat composer,
 * and 1.5s abort countdown safety banner (keeps Home/Chat UI completely uncluttered).
 */
class TopPipOverlay(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var topBar: LinearLayout? = null
    private var topBarParams: WindowManager.LayoutParams? = null
    private var topStatusView: TextView? = null
    private var topVoiceBtn: TextView? = null
    private var topCmdBtn: TextView? = null

    private var composerView: LinearLayout? = null
    private var composerInput: EditText? = null

    private var countdownView: LinearLayout? = null
    private var countdownAnimator: ValueAnimator? = null

    @Volatile private var lastStatus: String = "DivePilot Ready"
    @Volatile private var voiceActive: Boolean = false

    var onVoiceToggle: (() -> Unit)? = null
    var onQuickCommand: ((String) -> Unit)? = null
    var onStop: (() -> Unit)? = null
    var onCloseTopBar: (() -> Unit)? = null

    private fun canDraw(): Boolean = AndroidSettings.canDrawOverlays(context)
    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun overlayParams(w: Int, h: Int, focusable: Boolean): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return WindowManager.LayoutParams(w, h, type, flags, PixelFormat.TRANSLUCENT).apply {
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (focusable) {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        }
    }

    /** Show the compact draggable bar pinned right at the top of the screen over any app. */
    fun showTopBar() {
        main.post {
            if (!canDraw()) return@post
            if (topBar != null) {
                topBar?.visibility = View.VISIBLE
                applyVoiceUi()
                topStatusView?.text = lastStatus
                return@post
            }
            val bar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(2), dp(4), dp(2))
                elevation = dp(10).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.parseColor("#E614111E"))
                    setStroke(dp(1), Color.parseColor("#6622D3EE"))
                }
            }

            // Drag grip + live status readout
            val gripAndStatus = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(8), dp(8), dp(8))
                minimumHeight = dp(48)
                contentDescription = "টেনে সরান"
            }
            val grip = TextView(context).apply {
                text = "⋮⋮"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 13f
                setPadding(0, 0, dp(6), 0)
            }
            val statusTv = TextView(context).apply {
                text = lastStatus
                setTextColor(Color.WHITE)
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(120)
            }
            gripAndStatus.addView(grip)
            gripAndStatus.addView(statusTv)

            // Voice ON/OFF button (min 48dp touch target)
            val voiceBtn = makePillBtn(
                label = if (voiceActive) "🎙" else "🔇",
                contentDesc = if (voiceActive) "ভয়েস বন্ধ করুন" else "ভয়েস চালু করুন",
                bgHex = if (voiceActive) "#3322C55E" else "#1FFFFFFF",
                strokeHex = if (voiceActive) "#8822C55E" else "#33FFFFFF",
                textHex = if (voiceActive) "#4ADE80" else "#E2E8F0"
            ).apply {
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onVoiceToggle?.invoke()
                }
            }

            // Chat Command composer trigger (min 48dp touch target)
            val cmdBtn = makePillBtn(
                label = "💬",
                contentDesc = "চ্যাট কমান্ড দিন",
                bgHex = "#2922D3EE",
                strokeHex = "#6622D3EE",
                textHex = "#67E8F9"
            ).apply {
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (composerView != null) hideComposer() else showComposer()
                }
            }

            // Bright red STOP button (min 48dp touch target)
            val stopBtn = makePillBtn(
                label = "STOP",
                contentDesc = "সব কাজ থামান",
                bgHex = "#E11D48",
                strokeHex = "#FB7185",
                textHex = "#FFFFFF"
            ).apply {
                textSize = 10.5f
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    hideComposer()
                    onStop?.invoke()
                }
            }

            bar.addView(gripAndStatus)
            bar.addView(voiceBtn)
            bar.addView(cmdBtn)
            bar.addView(stopBtn)

            val lp = overlayParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                focusable = false
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(6)
            }

            // Smooth vertical/horizontal dragging pinned near top edge.
            var startX = 0; var startY = 0
            var touchX = 0f; var touchY = 0f
            var moved = false
            gripAndStatus.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x; startY = lp.y
                        touchX = ev.rawX; touchY = ev.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - touchX).toInt()
                        val dy = (ev.rawY - touchY).toInt()
                        if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                        val dm = context.resources.displayMetrics
                        val maxAbsX = (dm.widthPixels / 2 - dp(60)).coerceAtLeast(0)
                        lp.x = (startX + dx).coerceIn(-maxAbsX, maxAbsX)
                        lp.y = (startY + dy).coerceIn(dp(2), (dm.heightPixels - dp(120)).coerceAtLeast(dp(20)))
                        try { wm.updateViewLayout(bar, lp) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            // Quick tap on status area opens composer for ultra-fast commands.
                            if (composerView != null) hideComposer() else showComposer()
                        }
                        true
                    }
                    else -> false
                }
            }
            gripAndStatus.setOnLongClickListener {
                hideTopBar()
                onCloseTopBar?.invoke()
                true
            }

            try {
                wm.addView(bar, lp)
                topBar = bar
                topBarParams = lp
                topStatusView = statusTv
                topVoiceBtn = voiceBtn
                topCmdBtn = cmdBtn
            } catch (_: Exception) {}
        }
    }

    private fun makePillBtn(
        label: String,
        contentDesc: String,
        bgHex: String,
        strokeHex: String,
        textHex: String
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(Color.parseColor(textHex))
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minWidth = dp(48)
        minHeight = dp(48)
        setPadding(dp(8), dp(2), dp(8), dp(2))
        contentDescription = contentDesc
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(4) }
    }

    fun hideTopBar() {
        main.post {
            hideComposerNow()
            topBar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            topBar = null
            topBarParams = null
            topStatusView = null
            topVoiceBtn = null
            topCmdBtn = null
        }
    }

    fun setVisibleForCapture(visible: Boolean) {
        main.post {
            val v = if (visible) View.VISIBLE else View.INVISIBLE
            topBar?.visibility = v
            if (!visible) composerView?.visibility = View.INVISIBLE
            else composerView?.visibility = View.VISIBLE
        }
    }

    fun updateStatus(status: String) {
        lastStatus = status.trim().ifBlank { "DivePilot Ready" }.take(28)
        main.post { topStatusView?.text = lastStatus }
    }

    fun updateVoiceState(active: Boolean) {
        voiceActive = active
        main.post { applyVoiceUi() }
    }

    private fun applyVoiceUi() {
        val btn = topVoiceBtn ?: return
        btn.text = if (voiceActive) "🎙" else "🔇"
        btn.contentDescription = if (voiceActive) "ভয়েস বন্ধ করুন" else "ভয়েস চালু করুন"
        btn.setTextColor(Color.parseColor(if (voiceActive) "#4ADE80" else "#E2E8F0"))
        btn.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor(if (voiceActive) "#3322C55E" else "#1FFFFFFF"))
            setStroke(dp(1), Color.parseColor(if (voiceActive) "#8822C55E" else "#33FFFFFF"))
        }
    }

    /**
     * Opens a compact focusable chat command composer right at the top of the screen
     * so the user can type & send commands from PiP or over any app.
     */
    fun showComposer() {
        main.post {
            if (!canDraw()) return@post
            if (composerView != null) {
                composerInput?.requestFocus()
                return@post
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(6), dp(6), dp(6))
                elevation = dp(14).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.parseColor("#F514111E"))
                    setStroke(dp(1), Color.parseColor("#9922D3EE"))
                }
            }

            val input = EditText(context).apply {
                hint = "কমান্ড লিখুন (বাংলা / EN)…"
                setHintTextColor(Color.parseColor("#94A3B8"))
                setTextColor(Color.WHITE)
                textSize = 14f
                maxLines = 2
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = null
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val submit = {
                val cmd = input.text?.toString()?.trim().orEmpty()
                if (cmd.isNotEmpty()) {
                    input.setText("")
                    hideComposerNow()
                    onQuickCommand?.invoke(cmd)
                } else {
                    hideComposerNow()
                }
            }

            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submit()
                    true
                } else false
            }

            val sendBtn = makePillBtn(
                label = "➤",
                contentDesc = "কমান্ড পাঠান",
                bgHex = "#0EA5E9",
                strokeHex = "#38BDF8",
                textHex = "#FFFFFF"
            ).apply {
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    submit()
                }
            }

            val closeBtn = makePillBtn(
                label = "✕",
                contentDesc = "বন্ধ করুন",
                bgHex = "#1FFFFFFF",
                strokeHex = "#33FFFFFF",
                textHex = "#CBD5E1"
            ).apply {
                setOnClickListener { hideComposerNow() }
            }

            row.addView(input)
            row.addView(sendBtn)
            row.addView(closeBtn)

            val barY = topBarParams?.y ?: dp(6)
            val widthPx = (context.resources.displayMetrics.widthPixels - dp(20)).coerceAtMost(dp(560))
            val lp = overlayParams(widthPx, WindowManager.LayoutParams.WRAP_CONTENT, focusable = true).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = barY + if (topBar != null) dp(58) else dp(12)
            }
            try {
                wm.addView(row, lp)
                composerView = row
                composerInput = input
                input.requestFocus()
                input.postDelayed({
                    if (composerInput === input && input.isAttachedToWindow) {
                        val imm = context.getSystemService(InputMethodManager::class.java)
                        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                    }
                }, 80L)
            } catch (_: Exception) {}
        }
    }

    fun hideComposer() = main.post { hideComposerNow() }

    private fun hideComposerNow() {
        composerInput?.let { inp ->
            val imm = context.getSystemService(InputMethodManager::class.java)
            try { imm?.hideSoftInputFromWindow(inp.windowToken, 0) } catch (_: Exception) {}
        }
        composerView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        composerView = null
        composerInput = null
    }

    /**
     * Blocking 1.5s abort countdown banner shown before high-risk confirm/submit/pay taps.
     * Tapping anywhere on the banner cancels immediately and returns `false`.
     */
    fun showAbortCountdownBlocking(actionLabel: String, durationMs: Long = 1500L): Boolean {
        if (!canDraw()) return true
        val safeDur = durationMs.coerceIn(700L, 4000L)
        val latch = CountDownLatch(1)
        val proceed = AtomicBoolean(true)
        val done = AtomicBoolean(false)

        val finish: (Boolean) -> Unit = { allow ->
            if (done.compareAndSet(false, true)) {
                proceed.set(allow)
                main.post { hideCountdownNow() }
                latch.countDown()
            }
        }

        main.post {
            hideCountdownNow()
            if (!canDraw()) {
                finish(true)
                return@post
            }
            val banner = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                minimumHeight = dp(56)
                elevation = dp(16).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.parseColor("#F51E1019"))
                    setStroke(dp(1) + 1, Color.parseColor("#FB7185"))
                }
                contentDescription = "বাতিল করতে ট্যাপ করুন"
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    finish(false)
                }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cleanLbl = SecretMasker.maskShort(actionLabel, 28)
            val txt = TextView(context).apply {
                text = "⚠ ক্লিক হচ্ছে: $cleanLbl — বাতিল করতে ট্যাপ করুন"
                setTextColor(Color.WHITE)
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val cancelTag = TextView(context).apply {
                text = "বাতিল"
                setTextColor(Color.WHITE)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(56)
                minHeight = dp(48)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#E11D48"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
            }
            row.addView(txt)
            row.addView(cancelTag)

            val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = 1000
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(5)
                ).apply { topMargin = dp(8) }
            }
            banner.addView(row)
            banner.addView(bar)

            val w = (context.resources.displayMetrics.widthPixels - dp(24)).coerceAtMost(dp(520))
            val lp = overlayParams(w, WindowManager.LayoutParams.WRAP_CONTENT, focusable = false).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(44)
            }
            try {
                wm.addView(banner, lp)
                countdownView = banner
                countdownAnimator = ValueAnimator.ofInt(1000, 0).apply {
                    duration = safeDur
                    addUpdateListener { bar.progress = it.animatedValue as Int }
                    start()
                }
                main.postDelayed({ finish(true) }, safeDur)
            } catch (_: Exception) {
                finish(true)
            }
        }

        latch.await(safeDur + 600L, TimeUnit.MILLISECONDS)
        return proceed.get()
    }

    private fun hideCountdownNow() {
        countdownAnimator?.cancel()
        countdownAnimator = null
        countdownView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        countdownView = null
    }

    fun releaseAll() {
        main.post {
            hideCountdownNow()
            hideComposerNow()
            topBar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            topBar = null
            topBarParams = null
            topStatusView = null
            topVoiceBtn = null
            topCmdBtn = null
        }
    }
}
