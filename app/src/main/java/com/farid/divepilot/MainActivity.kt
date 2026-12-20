package com.farid.divepilot

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Which setup step the user should do next (pure logic, unit-tested). */
object Readiness {
    const val READY = 0
    const val ACCESSIBILITY = 1
    const val SCREEN = 2
    const val OVERLAY = 3
    const val API_KEY = 4

    fun nextStep(accessibility: Boolean, screen: Boolean, overlay: Boolean, apiKey: Boolean): Int = when {
        !accessibility -> ACCESSIBILITY
        !screen -> SCREEN
        !overlay -> OVERLAY
        !apiKey -> API_KEY
        else -> READY
    }

    fun missingCount(accessibility: Boolean, screen: Boolean, overlay: Boolean, apiKey: Boolean): Int =
        listOf(accessibility, screen, overlay, apiKey).count { !it }
}

class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var overlay: OverlayController
    private lateinit var engine: AgentEngine
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var live: GeminiLiveClient? = null
    @Volatile private var liveActive = false
    @Volatile private var liveFailedOnce = false

    // Home
    private lateinit var statusView: TextView
    private lateinit var chipA11y: TextView
    private lateinit var chipScreen: TextView
    private lateinit var chipOverlay: TextView
    private lateinit var chipKey: TextView
    private lateinit var nextStepButton: Button
    private lateinit var livePill: Button
    private lateinit var liveStatusView: TextView
    private lateinit var liveButton: Button
    private lateinit var goalInput: EditText
    private lateinit var approveAll: Switch
    private lateinit var bubbleToggle: Switch
    // Setup dots
    private lateinit var dotA11y: TextView
    private lateinit var dotOverlay: TextView
    private lateinit var dotMic: TextView
    private lateinit var dotScreen: TextView
    private lateinit var screenButton: Button
    // API
    private lateinit var presetSpinner: Spinner
    private lateinit var presetNoteView: TextView
    private lateinit var baseInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var geminiKeyInput: EditText
    private lateinit var groqKeyInput: EditText
    private lateinit var openRouterKeyInput: EditText
    private lateinit var liveModelInput: EditText
    private lateinit var bulkKeysInput: EditText
    private lateinit var poolStatusView: TextView
    private lateinit var testAllButton: Button
    private lateinit var testModelButton: Button
    // Training / log
    private lateinit var trainingStatusView: TextView
    private lateinit var trainingButton: Button
    private lateinit var githubRepoInput: EditText
    private lateinit var githubTokenInput: EditText
    private lateinit var logView: TextView
    lateinit var trainingStore: TrainingStore
    @Volatile var trainingActive = false

    private val tabPages = ArrayList<View>()
    private val tabButtons = ArrayList<Button>()
    private var currentTab = 0

    // Design tokens (dark, high contrast, 360dp-friendly)
    private val bg = Color.parseColor("#0A0F1A")
    private val surface = Color.parseColor("#111A2B")
    private val surface2 = Color.parseColor("#182640")
    private val border = Color.parseColor("#24365A")
    private val ink = Color.parseColor("#F1F5F9")
    private val dim = Color.parseColor("#A9BCD3")
    private val accent = Color.parseColor("#22D3EE")
    private val accentInk = Color.parseColor("#06202B")
    private val success = Color.parseColor("#34D399")
    private val warning = Color.parseColor("#FBBF24")
    private val danger = Color.parseColor("#F87171")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        trainingStore = TrainingStore(this)
        overlay = OverlayController(this)
        engine = AgentEngine(this, settings, overlay, { line -> appendLog(line) }, { speak(it) })
        overlay.onStop = { engine.stop(); live?.stop() }
        overlay.onBubbleTap = { runOnUiThread {
            if (engine.isRunning()) engine.stop()
            else if (liveActive) {
                val m = live?.toggleMute() ?: false
                appendLog(if (m) "🔇 Live mic mute" else "🎙️ Live mic চালু")
                overlay.showStatus(if (m) "🔇 Mic mute" else "🎙️ Mic চালু")
            } else startListening()
        } }
        live = GeminiLiveClient(
            this,
            log = { appendLog(it) },
            onState = { active, label -> runOnUiThread {
                if (active) liveFailedOnce = false
                else if (liveActive || label.contains("ব্যর্থ")) liveFailedOnce = true
                liveActive = active
                if (!active) LiveVoiceService.stop(this)
                if (::liveStatusView.isInitialized) liveStatusView.text =
                    if (active) "🟢 Gemini Live চলছে — কথা বলুন, মাঝখানে থামিয়েও বলা যাবে"
                    else "⚪ Live বন্ধ — fallback voice (recognizer/TTS)"
                refreshLiveUi()
                refreshStatus()
            } },
            onGoal = { goal ->
                val latch = java.util.concurrent.CountDownLatch(1)
                var result = "কাজ শুরু করা যায়নি"
                runOnUiThread {
                    try { goalInput.setText(goal); result = startGoal(goal) }
                    finally { latch.countDown() }
                }
                latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                result
            },
            onStopTask = { engine.stop() },
            onTraining = { start -> setTraining(start) }
        )
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val bn = Locale("bn", "BD")
                if ((tts?.isLanguageAvailable(bn) ?: -1) >= 0) tts?.language = bn
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stopReceiver, android.content.IntentFilter(ACTION_STOP_ALL), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stopReceiver, android.content.IntentFilter(ACTION_STOP_ALL))
        }
        setContentView(buildUi())
        val uiPrefs = getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
        goalInput.setText(uiPrefs.getString("goalDraft", "") ?: "")
        showTab(uiPrefs.getInt("tab", 0).coerceIn(0, tabPages.lastIndex))
        refreshStatus(); refreshPoolStatus(); refreshTrainingStatus(); refreshLiveUi()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        if (settings.showBubble && overlay.canDraw()) overlay.showBubble()
    }

    override fun onPause() {
        super.onPause()
        if (::goalInput.isInitialized) {
            getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                .putString("goalDraft", goalInput.text.toString())
                .putInt("tab", currentTab)
                .apply()
        }
    }

    private val stopReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            engine.stop(); live?.stop()
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        live?.stop(); LiveVoiceService.stop(this)
        engine.stop()
        overlay.teardown()
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    // ---------- Design system ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, radiusDp: Int = 14, stroke: Int = border) =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun gradient(from: String, to: String, radiusDp: Int = 14) =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor(from), Color.parseColor(to))
        ).apply { cornerRadius = dp(radiusDp).toFloat() }

    private fun ripple(content: GradientDrawable): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
            content,
            GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(14).toFloat()
            }
        )

    private fun label(text: String, size: Float = 15f, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
        }

    private fun caption(text: String) = label(text, 13f, dim).apply {
        setPadding(0, dp(4), 0, 0)
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(surface, 18)
        setPadding(dp(16), dp(14), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
        elevation = dp(2).toFloat()
    }

    private fun cardTitle(text: String) = label(text, 16f, ink, true)

    private enum class BtnStyle { PRIMARY, SECONDARY, DANGER, GHOST }

    private fun button(
        text: String,
        style: BtnStyle = BtnStyle.SECONDARY,
        onClick: () -> Unit
    ) = Button(this).apply {
        this.text = text
        isAllCaps = false; textSize = 15f
        minHeight = dp(52)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        when (style) {
            BtnStyle.PRIMARY -> {
                setTextColor(accentInk); setTypeface(typeface, Typeface.BOLD)
                background = ripple(gradient("#22D3EE", "#2DD4BF"))
            }
            BtnStyle.SECONDARY -> {
                setTextColor(ink)
                background = ripple(rounded(surface2))
            }
            BtnStyle.DANGER -> {
                setTextColor(danger); setTypeface(typeface, Typeface.BOLD)
                background = ripple(rounded(Color.parseColor("#2A1218"), 14, Color.parseColor("#7F1D2D")))
            }
            BtnStyle.GHOST -> {
                setTextColor(dim)
                background = ripple(rounded(Color.TRANSPARENT, 14, Color.TRANSPARENT))
            }
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun compactButton(text: String, style: BtnStyle = BtnStyle.SECONDARY, onClick: () -> Unit) =
        button(text, style, onClick).apply {
            textSize = 14f; minHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) }
        }

    private fun input(hint: String, value: String = "", password: Boolean = false) =
        EditText(this).apply {
            this.hint = hint; setText(value)
            textSize = 15f
            setTextColor(ink); setHintTextColor(Color.parseColor("#7E93B0"))
            background = rounded(Color.parseColor("#0D1626"), 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minHeight = dp(52)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_NEXT
            if (password) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

    /** Label above the field, so the field's purpose survives typing. */
    private fun field(parent: LinearLayout, title: String, edit: EditText) {
        parent.addView(label(title, 13f, dim, true).apply { setPadding(0, dp(12), 0, 0) })
        parent.addView(edit)
    }

    private fun switchRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val sw = Switch(this).apply {
            isChecked = checked
            showText = false
            contentDescription = title
            setOnCheckedChangeListener { _, c -> onChange(c) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(label(title, 15f, ink))
        if (desc.isNotBlank()) texts.addView(caption(desc))
        row.addView(texts)
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        return row to sw
    }

    private fun chip(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 13f; gravity = Gravity.CENTER
        setPadding(dp(8), dp(8), dp(8), dp(8))
        minHeight = dp(40)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginEnd = dp(6); topMargin = dp(8) }
    }

    private fun styleChip(view: TextView, label: String, ok: Boolean) {
        view.text = (if (ok) "● " else "○ ") + label
        view.setTextColor(if (ok) success else warning)
        view.background = rounded(
            if (ok) Color.parseColor("#0C2B22") else Color.parseColor("#2B210C"), 20,
            if (ok) Color.parseColor("#14532D") else Color.parseColor("#713F12")
        )
        view.contentDescription = "$label: " + if (ok) "চালু" else "বাকি"
    }

    // ---------- Layout ----------
    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            fitsSystemWindows = true
        }
        root.addView(buildHeader())

        val pages = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        listOf(buildHomePage(), buildSetupPage(), buildApiPage(), buildTrainingPage(), buildLogPage())
            .forEach { page -> tabPages.add(page); pages.addView(page) }
        root.addView(pages)
        root.addView(buildBottomNav())
        return root
    }

    private fun pageScroll(content: LinearLayout): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        addView(content.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        })
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        val logo = TextView(this).apply {
            text = "🪂"; textSize = 22f; gravity = Gravity.CENTER
            background = gradient("#0E7490", "#0F766E", 14)
            contentDescription = "DivePilot"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        header.addView(logo)
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titles.addView(label("DivePilot", 22f, ink, true))
        titles.addView(label("Voice দিয়ে ফোন চালান", 13f, dim))
        header.addView(titles)
        livePill = compactButton("○ Live", BtnStyle.SECONDARY) { toggleLive() }.apply {
            minHeight = dp(44); textSize = 13f
            contentDescription = "Gemini Live চালু বা বন্ধ করুন"
        }
        header.addView(livePill)
        return header
    }

    private fun buildBottomNav(): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(surface)
            setPadding(dp(8), dp(8), dp(8), dp(10))
            elevation = dp(8).toFloat()
        }
        val tabs = listOf("🏠 কাজ", "⚙️ Setup", "🔑 API", "🎓 Training", "📜 Log")
        tabs.forEachIndexed { index, title ->
            val btn = Button(this).apply {
                text = title; isAllCaps = false; textSize = 12.5f
                minHeight = dp(52)
                setPadding(dp(2), dp(6), dp(2), dp(6))
                contentDescription = title
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(2); marginEnd = dp(2) }
                setOnClickListener { showTab(index) }
            }
            tabButtons.add(btn)
            nav.addView(btn)
        }
        return nav
    }

    private fun showTab(index: Int) {
        currentTab = index
        tabPages.forEachIndexed { i, page -> page.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { i, btn ->
            if (i == index) {
                btn.setTextColor(accentInk); btn.setTypeface(btn.typeface, Typeface.BOLD)
                btn.background = ripple(gradient("#22D3EE", "#2DD4BF", 16))
            } else {
                btn.setTextColor(dim); btn.setTypeface(btn.typeface, Typeface.NORMAL)
                btn.background = ripple(rounded(Color.TRANSPARENT, 16, Color.TRANSPARENT))
            }
        }
        if (index == 1) refreshStatus()
    }

    // ---------- Home ----------
    private fun buildHomePage(): View {
        val page = LinearLayout(this)

        val readyCard = card()
        statusView = label("", 16f, ink, true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        readyCard.addView(statusView)
        chipA11y = chip("Accessibility"); chipScreen = chip("Screen")
        chipOverlay = chip("Overlay"); chipKey = chip("API key")
        val chipRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipRow1.addView(chipA11y); chipRow1.addView(chipScreen)
        val chipRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipRow2.addView(chipOverlay); chipRow2.addView(chipKey)
        readyCard.addView(chipRow1); readyCard.addView(chipRow2)
        nextStepButton = button("", BtnStyle.PRIMARY) { doNextStep() }
        readyCard.addView(nextStepButton)
        page.addView(readyCard)

        val voiceCard = card()
        voiceCard.addView(cardTitle("🎙️ Gemini Live voice"))
        liveStatusView = caption("⚪ Live বন্ধ — fallback voice (recognizer/TTS)")
        voiceCard.addView(liveStatusView)
        liveButton = button("Gemini Live চালু করুন", BtnStyle.PRIMARY) { toggleLive() }
        voiceCard.addView(liveButton)
        voiceCard.addView(caption(
            "কথা শুনবে, বাংলায় বলবে, মাঝখানে থামিয়ে বলা যাবে। কাজ বললে screen-agent চালাবে। " +
                "Audio Google-এর কাছে যায়।"
        ))
        page.addView(voiceCard)

        val taskCard = card()
        taskCard.addView(cardTitle("▶️ কাজ দিন"))
        goalInput = input("যেমন: Facebook খুলে post করো").apply {
            isSingleLine = false; minLines = 2; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    startGoal(goalInput.text.toString()); true
                } else false
            }
        }
        taskCard.addView(goalInput)
        val suggestions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Facebook খুলো", "YouTube খুলে cricket search করো", "Settings খুলো").forEach { s ->
            suggestions.addView(compactButton(s) {
                goalInput.setText(s); goalInput.setSelection(s.length)
            }.apply {
                textSize = 13f; minHeight = dp(44)
                (layoutParams as LinearLayout.LayoutParams).apply {
                    marginStart = 0; marginEnd = dp(8); topMargin = dp(10)
                }
            })
        }
        taskCard.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(suggestions)
        })
        val (approveRow, approveSwitch) = switchRow(
            "প্রতিটা tap-এ অনুমতি চাও",
            "সবচেয়ে নিরাপদ। বন্ধ থাকলেও টাকা/পাঠানো/মোছার কাজে অনুমতি চাইবে।",
            settings.approveEveryTap
        ) { settings.approveEveryTap = it }
        approveAll = approveSwitch
        taskCard.addView(approveRow)
        taskCard.addView(button("▶️ কাজ শুরু করুন", BtnStyle.PRIMARY) {
            startGoal(goalInput.text.toString())
        })
        taskCard.addView(button("🛑 STOP — কাজ ও Live থামাও", BtnStyle.DANGER) {
            engine.stop(); live?.stop(); appendLog("🛑 STOP চাপা হয়েছে")
        })
        val (bubbleRow, bubbleSwitch) = switchRow(
            "Floating bubble দেখাও",
            "Default লুকানো। লুকানো থাকলেও notification ও এই STOP বাটনে থামানো যাবে, Live-এ মুখে “থামো” বললেও থামবে।",
            settings.showBubble
        ) { checked ->
            if (checked && !overlay.canDraw()) {
                toast("আগে Overlay অনুমতি দিন")
                startActivity(
                    Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
                bubbleToggle.isChecked = false
            } else {
                settings.showBubble = checked
                if (checked) overlay.showBubble() else overlay.hideBubble()
            }
        }
        bubbleToggle = bubbleSwitch
        taskCard.addView(bubbleRow)
        page.addView(taskCard)

        page.addView(caption(
            "⚠️ Screenshot আপনার বেছে নেওয়া provider-এর কাছে যায়। Password/OTP/banking screen-এ চালাবেন না।"
        ).apply { setPadding(dp(4), dp(14), dp(4), 0) })
        return pageScroll(page)
    }

    private fun doNextStep() {
        when (Readiness.nextStep(
            PilotAccessibilityService.instance != null,
            CaptureService.instance != null,
            overlay.canDraw(),
            settings.lanes().isNotEmpty()
        )) {
            Readiness.ACCESSIBILITY -> {
                showTab(1)
                startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
                toast("DivePilot খুঁজে চালু করুন")
            }
            Readiness.SCREEN -> requestCapture()
            Readiness.OVERLAY -> startActivity(
                Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            Readiness.API_KEY -> { showTab(2); geminiKeyInput.requestFocus() }
            else -> startListening()
        }
    }

    // ---------- Setup ----------
    private fun setupRow(
        icon: String, title: String, desc: String, action: String, onAction: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val dot = label("○", 18f, warning, true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        row.addView(dot)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(label("$icon $title", 15f, ink, true))
        texts.addView(caption(desc))
        row.addView(texts)
        row.addView(compactButton(action) { onAction() })
        return row to dot
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(border)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun buildSetupPage(): View {
        val page = LinearLayout(this)
        page.addView(label("Setup — একবারই লাগে", 18f, ink, true).apply {
            setPadding(dp(2), dp(10), 0, 0)
        })
        page.addView(caption("সবুজ ● মানে চালু। বাকি থাকলে ডানদিকের বাটনে চাপ দিন।"))

        val setupCard = card()
        val (rowA, dotA) = setupRow(
            "♿", "Accessibility", "Tap, type, scroll করার জন্য লাগে।", "চালু করুন"
        ) {
            startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("DivePilot খুঁজে চালু করুন")
        }
        dotA11y = dotA; setupCard.addView(rowA); setupCard.addView(divider())
        val (rowO, dotO) = setupRow(
            "🫧", "Overlay অনুমতি", "Mouse pointer, status ও অনুমতির card দেখানোর জন্য।", "অনুমতি দিন"
        ) {
            startActivity(
                Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        dotOverlay = dotO; setupCard.addView(rowO); setupCard.addView(divider())
        val (rowM, dotM) = setupRow(
            "🎙️", "Microphone", "Voice শোনার জন্য।", "অনুমতি দিন"
        ) {
            if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            }
        }
        dotMic = dotM; setupCard.addView(rowM); setupCard.addView(divider())
        val (rowS, dotS) = setupRow(
            "📺", "Screen দেখা", "প্রতিবার Android অনুমতি চাইবে — এটা Android-এর নিয়ম।", "চালু করুন"
        ) {
            if (CaptureService.instance != null) {
                CaptureService.stop(this); appendLog("📺 Screen দেখা বন্ধ")
                statusView.postDelayed({ refreshStatus() }, 400)
            } else requestCapture()
        }
        dotScreen = dotS
        screenButton = rowS.getChildAt(2) as Button
        setupCard.addView(rowS)
        page.addView(setupCard)

        val safetyCard = card()
        safetyCard.addView(cardTitle("🔒 নিরাপত্তা"))
        safetyCard.addView(caption(
            "• টাকা, পাঠানো, মোছা, post, install — এসব কাজে আগে আপনার অনুমতি চাইবে।\n" +
                "• Password/OTP নিজে type করে না, provider-এর কাছেও পাঠায় না।\n" +
                "• API key ফোনেই encrypted থাকে, APK-তে কোনো key নেই।\n" +
                "• যেকোনো সময় STOP: app-এর বাটন, notification, বা মুখে “থামো”।"
        ))
        page.addView(safetyCard)
        return pageScroll(page)
    }

    // ---------- API ----------
    private fun buildApiPage(): View {
        val page = LinearLayout(this)
        page.addView(label("Free model ও API key", 18f, ink, true).apply {
            setPadding(dp(2), dp(10), 0, 0)
        })
        page.addView(caption(
            "একটা API/model fail হলে নিজে নিজে পরেরটায় চলে যাবে (failover)। Key ফোনেই encrypted থাকে।"
        ))

        val modelCard = card()
        modelCard.addView(cardTitle("🤖 Model"))
        modelCard.addView(label("Preset বেছে নিন", 13f, dim, true).apply {
            setPadding(0, dp(12), 0, dp(6))
        })
        presetSpinner = Spinner(this).apply {
            background = rounded(surface2, 12)
            minimumHeight = dp(52)
            setPadding(dp(10), 0, dp(10), 0)
            adapter = object : ArrayAdapter<String>(
                this@MainActivity, android.R.layout.simple_spinner_item,
                Presets.all.map { it.name }
            ) {
                override fun getView(pos: Int, convert: View?, parent: ViewGroup): View =
                    (super.getView(pos, convert, parent) as TextView).apply {
                        setTextColor(ink); textSize = 15f
                    }
                override fun getDropDownView(pos: Int, convert: View?, parent: ViewGroup): View =
                    (super.getDropDownView(pos, convert, parent) as TextView).apply {
                        setTextColor(ink); textSize = 15f
                        setBackgroundColor(surface)
                        setPadding(dp(14), dp(14), dp(14), dp(14))
                    }
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(settings.presetIndex.coerceIn(0, Presets.all.lastIndex))
            var firstSelection = true
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long
                ) {
                    if (firstSelection) { firstSelection = false; return }
                    settings.presetIndex = pos
                    val preset = Presets.all[pos]
                    if (preset.baseUrl.isNotBlank()) {
                        baseInput.setText(preset.baseUrl); modelInput.setText(preset.model)
                        settings.baseUrl = preset.baseUrl; settings.model = preset.model
                    }
                    presetNoteView.text = preset.note
                    appendLog("ℹ️ ${preset.name}: ${preset.note}")
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        modelCard.addView(presetSpinner)
        presetNoteView = caption(
            Presets.all[settings.presetIndex.coerceIn(0, Presets.all.lastIndex)].note
        )
        modelCard.addView(presetNoteView)
        baseInput = input("https://…", settings.baseUrl).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        field(modelCard, "Base URL", baseInput)
        modelInput = input("model-এর নাম", settings.model).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        field(modelCard, "Model", modelInput)
        keyInput = input(
            if (settings.hasApiKey()) "সেভ আছে — বদলাতে নতুনটা বসান" else "এই provider-এর API key",
            "", password = true
        )
        field(modelCard, "API key", keyInput)
        liveModelInput = input("gemini-4-live", settings.liveModel)
        field(modelCard, "Gemini Live model (voice)", liveModelInput)
        modelCard.addView(button("💾 Save করুন", BtnStyle.PRIMARY) { saveModelAndKeys() })
        testModelButton = button("🧪 এই model test করুন") { testModel() }
        modelCard.addView(testModelButton)
        page.addView(modelCard)

        val keysCard = card()
        keysCard.addView(cardTitle("🔑 Failover key (optional)"))
        keysCard.addView(caption("Gemini key Live voice-এর জন্যও লাগে। বাকিগুলো backup হিসেবে কাজ করবে।"))
        geminiKeyInput = input(
            if (settings.hasGeminiKey()) "সেভ আছে — বদলাতে নতুনটা বসান" else "Gemini API key",
            "", password = true
        )
        field(keysCard, "Gemini (Live + vision)", geminiKeyInput)
        groqKeyInput = input(
            if (settings.groqKey().isNotBlank()) "সেভ আছে — বদলাতে নতুনটা বসান" else "Groq API key",
            "", password = true)
        field(keysCard, "Groq", groqKeyInput)
        openRouterKeyInput = input(
            if (settings.openRouterKey().isNotBlank()) "সেভ আছে — বদলাতে নতুনটা বসান" else "OpenRouter API key",
            "", password = true)
        field(keysCard, "OpenRouter", openRouterKeyInput)
        keysCard.addView(button("💾 Key save করুন", BtnStyle.PRIMARY) { saveModelAndKeys() })
        page.addView(keysCard)

        val bulkCard = card()
        bulkCard.addView(cardTitle("📥 অনেক key একসাথে (bulk)"))
        bulkCard.addView(caption(
            "প্রতি লাইনে একটা key paste করুন। নিজে চিনবে: AIza=Gemini, gsk_=Groq, " +
                "sk-or=OpenRouter, nvapi=NVIDIA। অথবা লিখুন sambanova:KEY / zai:KEY।"
        ))
        bulkKeysInput = input("Keys paste করুন — প্রতি লাইনে একটা", "", password = false).apply {
            isSingleLine = false; minLines = 4; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_NONE
        }
        bulkCard.addView(bulkKeysInput)
        poolStatusView = caption("")
        bulkCard.addView(poolStatusView)
        bulkCard.addView(button("📥 Bulk keys import করুন", BtnStyle.PRIMARY) { importBulk() })
        testAllButton = button("🧪 সব API/model test করুন") { testAllLanes() }
        bulkCard.addView(testAllButton)
        bulkCard.addView(button("🗑️ Bulk key pool মুছুন", BtnStyle.DANGER) {
            confirm("Key pool মুছবেন?", "Bulk import করা সব key মুছে যাবে। আলাদা করে save করা key থাকবে।") {
                settings.clearKeyPools(); refreshPoolStatus()
                appendLog("🗑️ Key pool মোছা হয়েছে"); toast("Key pool মোছা হয়েছে")
            }
        })
        page.addView(bulkCard)

        val warnCard = card().apply {
            background = rounded(Color.parseColor("#241A08"), 18, Color.parseColor("#713F12"))
        }
        warnCard.addView(label("⚠️ খেয়াল রাখুন", 15f, warning, true))
        warnCard.addView(caption(
            "Screenshot ও Live audio আপনার বেছে নেওয়া provider-এর কাছে যায়। " +
                "Gemini free tier-এ Google content review করতে পারে। " +
                "Password/OTP/banking screen-এ চালাবেন না।"
        ))
        page.addView(warnCard)
        return pageScroll(page)
    }

    private fun saveModelAndKeys() {
        settings.baseUrl = baseInput.text.toString()
        settings.model = modelInput.text.toString()
        try {
            val key = keyInput.text.toString()
            if (key.isNotBlank()) { settings.saveApiKey(key); keyInput.setText("") }
            saveExtraKeys()
        } catch (e: Exception) {
            toast("Save হয়নি: ${e.message}"); return
        }
        if (settings.hasApiKey()) keyInput.hint = "সেভ আছে — বদলাতে নতুনটা বসান"
        if (settings.hasGeminiKey()) geminiKeyInput.hint = "সেভ আছে — বদলাতে নতুনটা বসান"
        if (settings.groqKey().isNotBlank()) groqKeyInput.hint = "সেভ আছে — বদলাতে নতুনটা বসান"
        if (settings.openRouterKey().isNotBlank()) openRouterKeyInput.hint = "সেভ আছে — বদলাতে নতুনটা বসান"
        toast("✅ Save হয়েছে — key encrypted থাকে")
        appendLog("💾 Model/key save হয়েছে")
        refreshStatus(); refreshPoolStatus()
    }

    private fun importBulk() {
        val text = bulkKeysInput.text.toString()
        if (text.isBlank()) { toast("আগে keys paste করুন"); return }
        try {
            val counts = settings.importKeysBulk(text)
            bulkKeysInput.setText("")
            if (counts.isEmpty()) {
                toast("কোনো key চেনা যায়নি — format দেখুন")
                appendLog("❌ Bulk import: কোনো key চেনা যায়নি")
            } else {
                val summary = counts.entries.joinToString { "${it.key} ${it.value}টা" }
                toast("✅ Import হয়েছে: $summary")
                appendLog("✅ Bulk import: $summary")
            }
            refreshPoolStatus(); refreshStatus()
        } catch (e: Exception) { toast("Import হয়নি: ${e.message}") }
    }

    private fun confirm(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("হ্যাঁ, মুছুন") { _, _ -> onYes() }
            .setNegativeButton("না", null)
            .show()
    }

    // ---------- Training ----------
    private fun buildTrainingPage(): View {
        val page = LinearLayout(this)
        page.addView(label("Training — app শেখা", 18f, ink, true).apply {
            setPadding(dp(2), dp(10), 0, 0)
        })
        page.addView(caption(
            "Scan চালু করে নিজে app ব্যবহার করুন। কোথায় কোন button আছে শিখে রাখবে, " +
                "পরে দ্রুত ও ঠিক জায়গায় tap করবে।"
        ))

        val trainCard = card()
        trainingStatusView = label(trainingStore.summary(), 15f, accent, true)
        trainCard.addView(trainingStatusView)
        trainCard.addView(caption(
            "শুধু button-এর নাম আর জায়গা save হয়। Password/OTP/private লেখা/screenshot save হয় না। " +
                "Live voice-এ বলুন: “training scan শুরু করো”।"
        ))
        trainingButton = button("🎓 Training scan শুরু করুন", BtnStyle.PRIMARY) {
            setTraining(!trainingActive)
        }
        trainCard.addView(trainingButton)
        trainCard.addView(button("🗑️ Training data মুছুন", BtnStyle.DANGER) {
            confirm("Training data মুছবেন?", "শেখা সব app-এর জায়গা মুছে যাবে।") {
                trainingStore.clear(); refreshTrainingStatus()
                appendLog("🗑️ Training data মোছা হয়েছে"); toast("Training data মোছা হয়েছে")
            }
        })
        page.addView(trainCard)

        val ghCard = card()
        ghCard.addView(cardTitle("⬆️ GitHub-এ backup (optional)"))
        ghCard.addView(caption("Training data নিজের GitHub repo-তে রাখতে চাইলে। Token ফোনেই encrypted থাকে।"))
        githubRepoInput = input("owner/repo", settings.githubRepo).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        field(ghCard, "GitHub repo", githubRepoInput)
        githubTokenInput = input(
            if (settings.hasGithubToken()) "সেভ আছে — বদলাতে নতুনটা বসান" else "GitHub token",
            "", password = true
        )
        field(ghCard, "GitHub token", githubTokenInput)
        ghCard.addView(button("⬆️ GitHub-এ save করুন") {
            settings.githubRepo = githubRepoInput.text.toString()
            githubTokenInput.text.toString().takeIf { it.isNotBlank() }
                ?.let { settings.saveGithubToken(it); githubTokenInput.setText("") }
            if (settings.githubRepo.isBlank() || !settings.hasGithubToken()) {
                toast("Repo আর token বসান"); return@button
            }
            appendLog("⬆️ GitHub-এ training upload হচ্ছে…")
            Thread {
                val result = try {
                    trainingStore.uploadToGitHub(settings.githubRepo, settings.githubToken())
                } catch (e: Exception) { "❌ ${e.message}" }
                appendLog(result)
                runOnUiThread { toast(result.take(80)) }
            }.start()
        })
        page.addView(ghCard)
        return pageScroll(page)
    }

    // ---------- Log ----------
    private fun buildLogPage(): View {
        val page = LinearLayout(this)
        page.addView(label("Log", 18f, ink, true).apply { setPadding(dp(2), dp(10), 0, 0) })
        page.addView(caption("কাজের ধাপ আর error এখানে দেখা যাবে। সমস্যা হলে এই log পাঠালে বোঝা সহজ হবে।"))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        actions.addView(compactButton("📋 Copy করুন") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("DivePilot log", logView.text.toString()))
            toast("Log copy হয়েছে")
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).apply { marginStart = 0 }
        })
        actions.addView(compactButton("🗑️ Log মুছুন", BtnStyle.DANGER) {
            logView.text = EMPTY_LOG
        })
        page.addView(actions)
        val logCard = card()
        logView = label(EMPTY_LOG, 13f, dim).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.25f)
        }
        logCard.addView(logView)
        page.addView(logCard)
        return pageScroll(page)
    }

    // ---------- Status ----------
    private fun refreshLiveUi() {
        if (::liveButton.isInitialized) {
            liveButton.text = if (liveActive) "⏹️ Gemini Live বন্ধ করুন" else "🎙️ Gemini Live চালু করুন"
            liveButton.setTextColor(if (liveActive) danger else accentInk)
            liveButton.background = if (liveActive)
                ripple(rounded(Color.parseColor("#2A1218"), 14, Color.parseColor("#7F1D2D")))
            else ripple(gradient("#22D3EE", "#2DD4BF"))
        }
        if (::livePill.isInitialized) {
            livePill.text = if (liveActive) "● Live" else "○ Live"
            livePill.setTextColor(if (liveActive) success else dim)
        }
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val a11y = PilotAccessibilityService.instance != null
        val cap = CaptureService.instance != null
        val ovl = overlay.canDraw()
        val key = settings.lanes().isNotEmpty()
        val missing = Readiness.missingCount(a11y, cap, ovl, key)
        statusView.text = if (missing == 0) "✅ সব ready — কাজ দিন"
            else "⚙️ আরো ${missing}টা setup বাকি"
        styleChip(chipA11y, "Accessibility", a11y)
        styleChip(chipScreen, "Screen", cap)
        styleChip(chipOverlay, "Overlay", ovl)
        styleChip(chipKey, "API key", key)
        nextStepButton.text = when (Readiness.nextStep(a11y, cap, ovl, key)) {
            Readiness.ACCESSIBILITY -> "পরের ধাপ: Accessibility চালু করুন →"
            Readiness.SCREEN -> "পরের ধাপ: Screen দেখা চালু করুন →"
            Readiness.OVERLAY -> "পরের ধাপ: Overlay অনুমতি দিন →"
            Readiness.API_KEY -> "পরের ধাপ: API key বসান →"
            else -> "🎙️ কথা বলে কাজ দিন"
        }
        fun dot(view: TextView, ok: Boolean) {
            view.text = if (ok) "●" else "○"
            view.setTextColor(if (ok) success else warning)
        }
        if (::dotA11y.isInitialized) {
            dot(dotA11y, a11y); dot(dotOverlay, ovl); dot(dotScreen, cap)
            val mic = Build.VERSION.SDK_INT < 23 ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            dot(dotMic, mic)
            screenButton.text = if (cap) "বন্ধ করুন" else "চালু করুন"
        }
    }

    private fun refreshPoolStatus() {
        if (!::poolStatusView.isInitialized) return
        val counts = settings.poolCounts()
        poolStatusView.text = if (counts.isEmpty()) "Key pool: খালি"
            else "Key pool: " + counts.entries.joinToString { "${it.key} ${it.value}টা" } +
                " • মোট lane ${settings.lanes().size}টা"
    }

    private fun refreshTrainingStatus() {
        if (::trainingStatusView.isInitialized) {
            trainingStatusView.text = (if (trainingActive) "🟢 Scan চলছে • " else "") +
                trainingStore.summary()
        }
        if (::trainingButton.isInitialized) {
            trainingButton.text = if (trainingActive) "⏹️ Training scan বন্ধ করুন"
                else "🎓 Training scan শুরু করুন"
        }
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            if (!::logView.isInitialized) return@runOnUiThread
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val old = logView.text.toString()
            val base = if (old == EMPTY_LOG) "" else old
            logView.text = ("$time  $line\n" + base).take(6000)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ---------- Actions ----------
    fun setTraining(start: Boolean): String {
        if (start && PilotAccessibilityService.instance == null) {
            val msg = "🎓 Training চালু হয়নি — আগে Accessibility চালু করুন"
            appendLog(msg)
            runOnUiThread { toast("আগে Accessibility চালু করুন"); showTab(1) }
            return msg
        }
        trainingActive = start
        PilotAccessibilityService.trainingListener = if (start) { pkg, label, x, y ->
            trainingStore.record(pkg, label, x, y)
        } else null
        if (start) {
            // Background scan: snapshot current screen structure periodically.
            Thread {
                while (trainingActive) {
                    val a11y = PilotAccessibilityService.instance
                    if (a11y != null) {
                        trainingStore.recordScreen(
                            PilotAccessibilityService.currentPackage, a11y.screenText())
                    }
                    runOnUiThread { refreshTrainingStatus() }
                    Thread.sleep(4000)
                }
            }.apply { isDaemon = true; start() }
        }
        refreshTrainingStatus()
        val msg = if (start) "🎓 Training scan চালু — app ব্যবহার করুন, background-এ শিখছে"
            else "🎓 Training scan বন্ধ — ${trainingStore.summary()}"
        appendLog(msg)
        return msg
    }

    private fun saveExtraKeys() {
        geminiKeyInput.text.toString().takeIf { it.isNotBlank() }
            ?.let { settings.saveGeminiKey(it); geminiKeyInput.setText("") }
        groqKeyInput.text.toString().takeIf { it.isNotBlank() }
            ?.let { settings.saveGroqKey(it); groqKeyInput.setText("") }
        openRouterKeyInput.text.toString().takeIf { it.isNotBlank() }
            ?.let { settings.saveOpenRouterKey(it); openRouterKeyInput.setText("") }
        if (::liveModelInput.isInitialized) settings.liveModel = liveModelInput.text.toString()
    }

    private fun toggleLive() {
        if (liveActive || live?.isActive() == true) { live?.stop(); return }
        startLive()
    }

    private fun startLive() {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingMicAction = { startLive() }
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            toast("Mic অনুমতি দিন"); return
        }
        try { saveExtraKeys() } catch (e: Exception) { toast("Key save হয়নি"); return }
        val typed = keyInput.text.toString()
        if (typed.isNotBlank()) { settings.saveApiKey(typed); keyInput.setText("") }
        settings.baseUrl = baseInput.text.toString(); settings.model = modelInput.text.toString()
        if (!settings.hasGeminiKey()) {
            toast("Gemini API key বসান — Live-এর জন্য লাগবে")
            appendLog("❌ Gemini key নেই, Live চালু হয়নি")
            showTab(2); geminiKeyInput.requestFocus()
            return
        }
        recognizer?.destroy(); recognizer = null
        liveButton.isEnabled = false
        liveButton.text = "⏳ Live connect হচ্ছে…"
        liveButton.postDelayed({ liveButton.isEnabled = true; refreshLiveUi() }, 8000)
        try { LiveVoiceService.start(this) } catch (e: Exception) {
            appendLog("⚠️ Background-এ Live চালু করা যায় না — app খুলে Live চালু করুন, fallback voice ব্যবহার হচ্ছে")
            liveButton.isEnabled = true; refreshLiveUi()
            startRecognizer(); return
        }
        live?.start(settings.geminiKey(), settings.liveModel)
    }

    private fun startGoal(goal: String): String {
        val g = goal.trim()
        if (g.isBlank()) { toast("আগে কাজটা লিখুন বা বলুন"); return "কাজ খালি" }
        if (g.lowercase() in setOf("stop", "থামো", "বন্ধ করো", "থামাও")) { engine.stop(); return "থামানো হয়েছে" }
        val gl = g.lowercase()
        if ("training" in gl || "ট্রেনিং" in gl) {
            return setTraining(!("বন্ধ" in gl || "stop" in gl || "off" in gl))
        }
        if (engine.isRunning()) {
            toast("আগের কাজ চলছে — আগে STOP করুন")
            return "আগের কাজ চলছে — আগে থামাতে হবে"
        }
        // Save whatever is currently typed so an unsaved key/model is never ignored.
        settings.baseUrl = baseInput.text.toString()
        settings.model = modelInput.text.toString()
        val typedKey = keyInput.text.toString()
        if (typedKey.isNotBlank()) {
            try { settings.saveApiKey(typedKey); keyInput.setText("") }
            catch (e: Exception) { toast("Key save হয়নি: ${e.message}"); return "key save হয়নি" }
        }
        try { saveExtraKeys() } catch (_: Exception) {}
        if (settings.lanes().isEmpty()) {
            toast("আগে API key save করুন"); showTab(2)
            return "API key নেই, ব্যবহারকারীকে API tab-এ key বসাতে বলো"
        }
        if (PilotAccessibilityService.instance == null) {
            toast("Accessibility চালু করুন"); showTab(1)
            return "Accessibility চালু নেই, ব্যবহারকারীকে চালু করতে বলো"
        }
        if (CaptureService.instance == null) {
            toast("আগে 'Screen দেখা চালু' করুন, তারপর আবার শুরু করুন")
            requestCapture(); return "Screen দেখা চালু নেই, ব্যবহারকারীকে অনুমতি দিতে বলো"
        }
        if (!overlay.canDraw()) {
            toast("Overlay অনুমতি দিন — অনুমতির card-এর জন্য লাগবে"); showTab(1)
            return "Overlay অনুমতি নেই, ব্যবহারকারীকে দিতে বলো"
        }
        if (settings.showBubble) overlay.showBubble()
        // Background ourselves FIRST so the first screenshot is not DivePilot.
        moveTaskToBack(true)
        if (!engine.start(g)) {
            toast("আগের কাজ চলছে — আগে STOP করুন")
            return "আগের কাজ চলছে — আগে থামাতে হবে"
        }
        appendLog("▶️ কাজ শুরু: $g")
        return "কাজ শুরু হয়েছে: $g"
    }

    private fun requestCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("legacy")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                CaptureService.start(this, resultCode, data)
                appendLog("📺 Screen capture চালু")
                toast("✅ Screen দেখা চালু")
                statusView.postDelayed({ refreshStatus() }, 700)
            } else {
                toast("Screen অনুমতি দেওয়া হয়নি")
            }
        }
    }

    private var pendingMicAction: (() -> Unit)? = null

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            refreshStatus()
            if (granted) {
                toast("✅ Mic অনুমতি হয়েছে")
                val action = pendingMicAction; pendingMicAction = null
                action?.invoke()
            } else {
                pendingMicAction = null
                toast("Mic অনুমতি ছাড়া voice চলবে না")
            }
        }
    }

    private fun startListening() {
        // Gemini Live is the permanent default voice mode.
        if (liveActive) { appendLog("🎙️ Live শুনছে — কথা বলুন"); return }
        try { saveExtraKeys() } catch (_: Exception) {}
        if (settings.hasGeminiKey() && !liveFailedOnce) { startLive(); return }
        if (liveFailedOnce) { liveFailedOnce = false; appendLog("⚪ Live ব্যর্থ হয়েছিল — এবার fallback recognizer, পরেরবার আবার Live") }
        appendLog("⚪ Gemini key নেই — fallback recognizer ব্যবহার হচ্ছে")
        startRecognizer()
    }

    private fun startRecognizer() {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingMicAction = { startRecognizer() }
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            toast("Mic অনুমতি দিন"); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("এই ফোনে voice recognition নেই — লিখে কাজ দিন"); return
        }
        if (engine.isRunning()) { engine.stop(); return }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotBlank()) {
                        goalInput.setText(text)
                        appendLog("🎙️ শুনলাম: $text")
                        startGoal(text)
                    }
                }
                override fun onError(error: Int) {
                    appendLog("🎙️ শোনা যায়নি (error $error) — আবার বলুন বা লিখুন")
                    toast("শোনা যায়নি — আবার বলুন")
                }
                override fun onReadyForSpeech(params: Bundle?) {
                    appendLog("🎙️ বলুন…"); toast("🎙️ বলুন…")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        recognizer?.startListening(intent)
    }

    private fun speak(text: String) {
        if (text.isBlank()) return
        if (liveActive) live?.sendStatus(text)
        else tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "divepilot")
    }

    /** Single-model test with progress lockout. */
    private fun testModel() {
        saveModelAndKeys()
        testModelButton.isEnabled = false
        testModelButton.text = "⏳ Test চলছে…"
        appendLog("🧪 Model test চলছে…")
        Thread {
            val result = try {
                ModelClient.testConnection(settings.baseUrl, settings.apiKey(), settings.model)
            } catch (e: Exception) { "❌ ${e.message}" }
            runOnUiThread {
                appendLog(result); toast(result.take(90))
                testModelButton.isEnabled = true
                testModelButton.text = "🧪 এই model test করুন"
            }
        }.start()
    }

    /** API test system: ping every lane (provider × model × key), report each. */
    private fun testAllLanes() {
        saveModelAndKeys()
        val lanes = settings.lanes().take(40)
        if (lanes.isEmpty()) { toast("কোনো API key নেই"); return }
        testAllButton.isEnabled = false
        appendLog("🧪 ${lanes.size}টা lane test শুরু…")
        Thread {
            var ok = 0
            for ((i, lane) in lanes.withIndex()) {
                runOnUiThread { testAllButton.text = "⏳ Test চলছে ${i + 1}/${lanes.size}…" }
                val result = try {
                    ModelClient.testConnection(lane.baseUrl, lane.apiKey, lane.model)
                } catch (e: Exception) { "❌ ${e.message}" }
                if (result.startsWith("✅")) ok++
                appendLog("${if (result.startsWith("✅")) "✅" else "❌"} ${lane.label} — ${result.take(90)}")
            }
            appendLog("🧪 Test শেষ: $ok/${lanes.size} lane কাজ করছে")
            runOnUiThread {
                toast("🧪 $ok/${lanes.size} lane কাজ করছে")
                testAllButton.isEnabled = true
                testAllButton.text = "🧪 সব API/model test করুন"
            }
        }.start()
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_MIC = 1002
        private const val REQ_NOTIF = 1003
        private const val UI_PREFS = "divepilot_ui"
        private const val EMPTY_LOG = "এখনো কোনো log নেই। কাজ দিলে ধাপগুলো এখানে দেখা যাবে।"
        const val ACTION_STOP_ALL = "com.farid.divepilot.STOP_ALL"
    }
}
