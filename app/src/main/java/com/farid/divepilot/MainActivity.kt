package com.farid.divepilot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var overlay: OverlayController
    private lateinit var engine: AgentEngine
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var goalInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var baseInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var presetSpinner: Spinner
    private lateinit var approveAll: CheckBox

    private val bg = Color.parseColor("#0B1220")
    private val card = Color.parseColor("#111827")
    private val ink = Color.WHITE
    private val dim = Color.parseColor("#94A3B8")
    private val accent = Color.parseColor("#22D3EE")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        overlay = OverlayController(this)
        engine = AgentEngine(this, settings, overlay, { line -> appendLog(line) }, { speak(it) })
        overlay.onStop = { engine.stop() }
        overlay.onBubbleTap = { runOnUiThread { startListening() } }
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val bn = Locale("bn", "BD")
                if ((tts?.isLanguageAvailable(bn) ?: -1) >= 0) tts?.language = bn
            }
        }
        setContentView(buildUi())
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        if (overlay.canDraw()) overlay.showBubble()
    }

    override fun onDestroy() {
        engine.stop()
        overlay.hideBubble()
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    // ---------- UI ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 15f, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
    }

    private fun input(hint: String, value: String = "", password: Boolean = false) =
        EditText(this).apply {
            this.hint = hint; setText(value)
            setTextColor(ink); setHintTextColor(dim)
            setBackgroundColor(card)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            if (password) inputType =
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

    private fun buildUi(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }
        root.addView(label("🪂 DivePilot", 26f, accent, true))
        root.addView(label(
            "কথা বলুন বা লিখুন — screen দেখে tap, type, scroll করবে। " +
                "টাকা/পাঠানো/মোছার মতো কাজে আগে আপনার অনুমতি চাইবে। Bubble long-press বা কাজ চলার সময় bubble tap = STOP।",
            14f, dim
        ))
        statusView = label("", 14f, Color.parseColor("#F59E0B"))
        root.addView(statusView)

        root.addView(label("১) Setup (একবার)", 17f, ink, true))
        root.addView(button("♿ Accessibility চালু করুন (tap/type-এর জন্য)") {
            startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("DivePilot খুঁজে চালু করুন")
        })
        root.addView(button("🫧 Overlay / bubble অনুমতি") {
            startActivity(
                Intent(
                    AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        })
        root.addView(button("🎙️ Mic অনুমতি") {
            if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            }
        })
        root.addView(button("📺 Screen দেখা চালু করুন") { requestCapture() })
        root.addView(button("⏹️ Screen দেখা বন্ধ") {
            CaptureService.stop(this); refreshStatus()
        })

        root.addView(label("২) Free model / API key", 17f, ink, true))
        presetSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                Presets.all.map { it.name }
            )
            setSelection(settings.presetIndex.coerceIn(0, Presets.all.lastIndex))
            var firstSelection = true
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long
                ) {
                    if (firstSelection) { firstSelection = false; return }
                    settings.presetIndex = pos
                    val preset = Presets.all[pos]
                    if (preset.baseUrl.isNotBlank()) {
                        baseInput.setText(preset.baseUrl); modelInput.setText(preset.model)
                        settings.baseUrl = preset.baseUrl; settings.model = preset.model
                    }
                    appendLog("ℹ️ ${preset.note}")
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        root.addView(presetSpinner)
        baseInput = input("Base URL", settings.baseUrl); root.addView(baseInput)
        modelInput = input("Model", settings.model); root.addView(modelInput)
        keyInput = input(
            if (settings.hasApiKey()) "API key সেভ আছে — বদলাতে নতুনটা বসান" else "API key বসান",
            "", password = true
        )
        root.addView(keyInput)
        root.addView(button("💾 Key + model সেভ করুন") {
            settings.baseUrl = baseInput.text.toString()
            settings.model = modelInput.text.toString()
            val key = keyInput.text.toString()
            if (key.isNotBlank()) {
                try { settings.saveApiKey(key); keyInput.setText("") }
                catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return@button }
            }
            toast("সেভ হয়েছে (key encrypted থাকে)")
            refreshStatus()
        })
        root.addView(button("🧪 Model test করুন") {
            settings.baseUrl = baseInput.text.toString()
            settings.model = modelInput.text.toString()
            val key = keyInput.text.toString()
            if (key.isNotBlank()) { settings.saveApiKey(key); keyInput.setText("") }
            appendLog("🧪 Test চলছে…")
            Thread {
                val result = try {
                    ModelClient.testConnection(settings.baseUrl, settings.apiKey(), settings.model)
                } catch (e: Exception) { "❌ ${e.message}" }
                runOnUiThread { appendLog(result) }
            }.start()
        })
        root.addView(label(
            "⚠️ Screenshot আপনার বেছে নেওয়া provider-এর কাছে যায়। Password/OTP/banking screen-এ চালাবেন না। " +
                "Gemini free tier-এ Google content review করতে পারে।",
            12f, Color.parseColor("#F59E0B")
        ))

        root.addView(label("৩) কাজ দিন", 17f, ink, true))
        goalInput = input("যেমন: YouTube খুলে cricket লিখে search করো")
        root.addView(goalInput)
        approveAll = CheckBox(this).apply {
            text = "প্রতিটা tap-এর আগে অনুমতি চাও (সবচেয়ে নিরাপদ)"
            setTextColor(ink); isChecked = settings.approveEveryTap
            setOnCheckedChangeListener { _, checked -> settings.approveEveryTap = checked }
        }
        root.addView(approveAll)
        root.addView(button("🎙️ কথা বলে কাজ দিন") { startListening() })
        root.addView(button("▶️ লেখা কাজ শুরু করুন") { startGoal(goalInput.text.toString()) })
        root.addView(button("🛑 STOP (সব থামাও)") { engine.stop() })

        root.addView(label("Log", 17f, ink, true))
        logView = label("", 13f, dim)
        root.addView(logView)
        return ScrollView(this).apply { addView(root) }
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val a11y = PilotAccessibilityService.instance != null
        val cap = CaptureService.instance != null
        val key = settings.hasApiKey()
        val ovl = overlay.canDraw()
        statusView.text = "Accessibility ${mark(a11y)}  •  Screen ${mark(cap)}  •  " +
            "Bubble ${mark(ovl)}  •  API key ${mark(key)}"
    }

    private fun mark(ok: Boolean) = if (ok) "✅" else "❌"

    private fun appendLog(line: String) {
        runOnUiThread {
            val old = logView.text.toString()
            logView.text = (line + "\n" + old).take(4000)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ---------- Actions ----------
    private fun startGoal(goal: String) {
        val g = goal.trim()
        if (g.isBlank()) { toast("আগে কাজটা লিখুন বা বলুন"); return }
        if (g.lowercase() in setOf("stop", "থামো", "বন্ধ করো", "থামাও")) { engine.stop(); return }
        // Save whatever is currently typed so an unsaved key/model is never ignored.
        settings.baseUrl = baseInput.text.toString()
        settings.model = modelInput.text.toString()
        val typedKey = keyInput.text.toString()
        if (typedKey.isNotBlank()) {
            try { settings.saveApiKey(typedKey); keyInput.setText("") }
            catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return }
        }
        if (!settings.hasApiKey()) { toast("আগে API key সেভ করুন"); return }
        if (PilotAccessibilityService.instance == null) {
            toast("Accessibility চালু করুন"); return
        }
        if (CaptureService.instance == null) {
            toast("আগে 'Screen দেখা চালু' করুন, তারপর আবার শুরু করুন")
            requestCapture(); return
        }
        if (overlay.canDraw()) overlay.showBubble()
        engine.start(g)
        // Move ourselves out of the way so the agent sees the target app.
        moveTaskToBack(true)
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
                // Give the service a moment to register before status refresh.
                statusView.postDelayed({ refreshStatus() }, 700)
            } else {
                toast("Screen অনুমতি দেওয়া হয়নি")
            }
        }
    }

    private fun startListening() {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            toast("Mic অনুমতি দিন, তারপর আবার চাপুন"); return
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
                }
                override fun onReadyForSpeech(params: Bundle?) { appendLog("🎙️ বলুন…") }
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
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "divepilot")
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_MIC = 1002
        private const val REQ_NOTIF = 1003
    }
}
