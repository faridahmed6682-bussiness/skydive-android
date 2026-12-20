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
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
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
    private var live: GeminiLiveClient? = null
    @Volatile private var liveActive = false
    @Volatile private var liveFailedOnce = false

    private lateinit var statusView: TextView
    private lateinit var checkpointView: TextView
    private lateinit var resumeButton: Button
    private lateinit var clearCheckpointButton: Button
    private lateinit var logView: TextView
    private lateinit var goalInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var baseInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var presetSpinner: Spinner
    private lateinit var approveAll: CheckBox
    private lateinit var liveModelInput: EditText
    private lateinit var geminiKeyInput: EditText
    private lateinit var groqKeyInput: EditText
    private lateinit var openRouterKeyInput: EditText
    private lateinit var liveStatusView: TextView
    private lateinit var liveButton: Button
    private lateinit var bulkKeysInput: EditText
    private lateinit var poolStatusView: TextView
    private lateinit var trainingStatusView: TextView
    private lateinit var githubRepoInput: EditText
    private lateinit var githubTokenInput: EditText
    lateinit var trainingStore: TrainingStore

    private val bg = Color.parseColor("#0B1220")
    private val card = Color.parseColor("#111827")
    private val ink = Color.WHITE
    private val dim = Color.parseColor("#94A3B8")
    private val accent = Color.parseColor("#22D3EE")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        trainingStore = TrainingStore.get(this)
        overlay = retainedOverlay ?: OverlayController(applicationContext)
            .also { retainedOverlay = it }
        engine = retainedEngine ?: AgentEngine(
            applicationContext, settings, overlay,
            { line -> appendLog(line) }, { speak(it) }
        ).also { retainedEngine = it }
        engine.log = { line -> appendLog(line) }
        engine.speak = { speak(it) }
        engine.onFinished = {
            runOnUiThread { refreshCheckpoint(); refreshStatus(); maybeStopAgentService() }
        }
        AgentService.onStopAll = { engine.stop(); live?.stop() }
        overlay.onStop = { engine.stop(); live?.stop() }
        overlay.onBubbleTap = { runOnUiThread {
            if (engine.isRunning()) engine.stop()
            else if (liveActive) {
                val m = live?.toggleMute() ?: false
                appendLog(if (m) "🔇 Live mic mute" else "🎙️ Live mic চালু")
                overlay.showStatus(if (m) "🔇 Mic mute" else "🎙️ Mic চালু")
            } else startListening()
        } }
        val liveClient = retainedLive ?: GeminiLiveClient(
            applicationContext,
            log = { appendLog(it) },
            onState = { _, _ -> },
            onGoal = { "কাজ শুরু করা যায়নি" },
            onStopTask = {},
            onTraining = { "training unavailable" }
        ).also { retainedLive = it }
        live = liveClient
        liveClient.log = { appendLog(it) }
        liveClient.onState = { active, label -> runOnUiThread {
            if (active) liveFailedOnce = false
            else if (liveActive || label.contains("ব্যর্থ")) liveFailedOnce = true
            liveActive = active
            if (!active) { LiveVoiceService.stop(this); maybeStopAgentService() }
            if (::liveStatusView.isInitialized) liveStatusView.text =
                if (active) "🟢 Voice mode: $label (default)" else "⚪ Voice mode: fallback recognizer/TTS — $label"
            if (::liveButton.isInitialized) liveButton.text =
                if (active) "⏹️ Gemini Live বন্ধ করুন" else "🎙️ Gemini Live চালু করুন (default voice)"
            refreshStatus()
        } }
        liveClient.onGoal = { goal ->
            val latch = java.util.concurrent.CountDownLatch(1)
            var result = "কাজ শুরু করা যায়নি"
            runOnUiThread {
                try { goalInput.setText(goal); result = startGoal(goal) }
                finally { latch.countDown() }
            }
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            result
        }
        liveClient.onStopTask = { engine.stop() }
        liveClient.onTraining = { start -> setTraining(start) }
        liveActive = liveClient.isActive()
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
        refreshStatus(); refreshPoolStatus(); refreshCheckpoint()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshCheckpoint()
        if (settings.showBubble && overlay.canDraw()) overlay.showBubble()
    }

    private val stopReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            // AgentService handles ACTION_STOP_ALL when alive to avoid duplicate stops.
            if (AgentService.instance != null) return
            engine.stop(); live?.stop()
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        if (isFinishing) {
            live?.stop(); LiveVoiceService.stop(this)
            engine.stop(clearCheckpoint = false)
            if (trainingActive) setTraining(false)
            AgentService.stop(this)
            overlay.hideBubble()
            retainedLive = null; retainedEngine = null; retainedOverlay = null
        }
        // Not finishing (system reclaim): background voice/task keep
        // running in foreground services; callbacks rebind on recreate.
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun maybeStopAgentService() {
        if (!liveActive && !engine.isRunning() && !trainingActive) AgentService.stop(this)
    }

    private fun batteryExempt(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("Settings > Battery > DivePilot > Unrestricted করুন")
            }
        }
    }

    private fun refreshCheckpoint() {
        if (!::checkpointView.isInitialized) return
        val cp = try { CheckpointStore(this).load() } catch (_: Exception) { null }
        val show = cp != null && !engine.isRunning()
        checkpointView.visibility = if (show) View.VISIBLE else View.GONE
        resumeButton.visibility = if (show) View.VISIBLE else View.GONE
        clearCheckpointButton.visibility = if (show) View.VISIBLE else View.GONE
        if (show && cp != null) {
            checkpointView.text = "🔄 অসম্পূর্ণ কাজ: “${cp.goal.take(100)}” — " +
                "ধাপ ${cp.nextStep} থেকে resume হবে। Screen আবার দেখবে; " +
                "টাকা/পাঠানোর কাজে আবার অনুমতি চাইবে।"
        }
    }

    // ---------- UI ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 15f, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        }

    private fun rounded(fill: Int, radiusDp: Int = 14) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor("#1E293B"))
        }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false; textSize = 15f
        setTextColor(ink)
        background = rounded(Color.parseColor("#16233B"))
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
    }

    private fun input(hint: String, value: String = "", password: Boolean = false) =
        EditText(this).apply {
            this.hint = hint; setText(value)
            setTextColor(ink); setHintTextColor(dim)
            background = rounded(card)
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
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#0E2A3F"), Color.parseColor("#123B2A"))
            ).apply { cornerRadius = dp(20).toFloat() }
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        hero.addView(label("🪂 DivePilot", 28f, accent, true))
        hero.addView(label("Gemini Live voice • screen agent • API failover", 13f, dim))
        root.addView(hero)
        root.addView(label(
            "কথা বলুন বা লিখুন — screen দেখে tap, type, scroll করবে। " +
                "টাকা/পাঠানো/মোছার মতো কাজে আগে আপনার অনুমতি চাইবে। Bubble long-press বা কাজ চলার সময় bubble tap = STOP।",
            14f, dim
        ))
        statusView = label("", 14f, Color.parseColor("#F59E0B"))
        root.addView(statusView)
        checkpointView = label("", 14f, Color.parseColor("#F59E0B"))
        root.addView(checkpointView)
        resumeButton = button("▶️ অসম্পূর্ণ কাজ resume করুন") {
            val cp = CheckpointStore(this).load()
            if (cp != null) startGoal(cp.goal, cp)
        }
        root.addView(resumeButton)
        clearCheckpointButton = button("🗑️ অসম্পূর্ণ কাজ মুছুন") {
            CheckpointStore(this).clear(); refreshCheckpoint()
            toast("Checkpoint মোছা হয়েছে")
        }
        root.addView(clearCheckpointButton)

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
        root.addView(button("🔋 Battery Unrestricted করুন (background voice-এর জন্য)") {
            requestBatteryExemption()
        })
        root.addView(label(
            "Background-এ বন্ধ হলে Samsung-এ আরো করুন: Settings > Battery > " +
                "Background usage limits > Never sleeping apps > DivePilot; " +
                "Apps > DivePilot > Battery > Unrestricted; Recent apps-এ lock করুন।",
            13f, dim
        ))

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
        geminiKeyInput = input(
            if (settings.hasGeminiKey()) "Gemini key সেভ আছে (Live+vision) — বদলাতে নতুনটা" else "Gemini API key (Live-এর জন্য)",
            "", password = true); root.addView(geminiKeyInput)
        groqKeyInput = input(
            if (settings.groqKey().isNotBlank()) "Groq key সেভ আছে — বদলাতে নতুনটা" else "Groq API key (failover, optional)",
            "", password = true); root.addView(groqKeyInput)
        openRouterKeyInput = input(
            if (settings.openRouterKey().isNotBlank()) "OpenRouter key সেভ আছে — বদলাতে নতুনটা" else "OpenRouter API key (failover, optional)",
            "", password = true); root.addView(openRouterKeyInput)
        root.addView(button("💾 Key + model সেভ করুন") {
            settings.baseUrl = baseInput.text.toString()
            settings.model = modelInput.text.toString()
            val key = keyInput.text.toString()
            try {
                if (key.isNotBlank()) { settings.saveApiKey(key); keyInput.setText("") }
                saveExtraKeys()
            } catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return@button }
            toast("সেভ হয়েছে (key encrypted থাকে)")
            refreshPoolStatus(); refreshStatus()
        })
        root.addView(label("📥 API bulk upload (অনেক key একসাথে)", 16f, ink, true))
        root.addView(label(
            "প্রতি লাইনে একটা key paste করুন। Auto-detect: AIza=Gemini, gsk_=Groq, " +
                "sk-or=OpenRouter, nvapi=NVIDIA। অথবা লিখুন sambanova:KEY / zai:KEY। " +
                "সব key encrypted থাকে, একটা fail হলে পরের key/model/provider চলবে।",
            13f, dim))
        bulkKeysInput = input("Keys paste করুন (প্রতি লাইনে একটা)", "", password = false).apply {
            minLines = 4; gravity = Gravity.TOP
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        root.addView(bulkKeysInput)
        poolStatusView = label("", 13f, accent); root.addView(poolStatusView)
        root.addView(button("📥 Bulk keys import করুন") {
            val text = bulkKeysInput.text.toString()
            if (text.isBlank()) { toast("আগে keys paste করুন"); return@button }
            try {
                val counts = settings.importKeysBulk(text)
                bulkKeysInput.setText("")
                if (counts.isEmpty()) appendLog("❌ কোনো key চেনা যায়নি — format দেখুন")
                else appendLog("✅ Import: " + counts.entries.joinToString { "${it.key} ${it.value}টা" })
                refreshPoolStatus(); refreshStatus()
            } catch (e: Exception) { toast("Import হয়নি: ${e.message}") }
        })
        root.addView(button("🧪 সব API/model test করুন") { testAllLanes() })
        root.addView(button("🗑️ Bulk key pool মুছুন") {
            settings.clearKeyPools(); refreshPoolStatus(); appendLog("🗑️ Key pool মোছা হয়েছে")
        })
        root.addView(button("🧪 Model test করুন") {
            settings.baseUrl = baseInput.text.toString()
            settings.model = modelInput.text.toString()
            val key = keyInput.text.toString()
            if (key.isNotBlank()) {
                try { settings.saveApiKey(key); keyInput.setText("") }
                catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return@button }
            }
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

        root.addView(label("🎙️ Gemini Live voice (সবসময় default)", 17f, ink, true))
        root.addView(label(
            "পুরো live কথোপকথন: কথা শুনবে, বাংলায় বলবে, মাঝখানে থামিয়ে বলা যাবে। " +
                "কাজ বললে screen-agent চালাবে; অনুমতির card নিজে tap করতে হবে। " +
                "Live না চললে fallback recognizer/TTS। Audio Google-এর কাছে যায়।",
            13f, dim))
        liveModelInput = input("Live model", settings.liveModel); root.addView(liveModelInput)
        liveStatusView = label("⚪ Voice mode: fallback recognizer/TTS", 14f, accent)
        root.addView(liveStatusView)
        liveButton = button("🎙️ Gemini Live চালু করুন (default voice)") { toggleLive() }
        root.addView(liveButton)

        root.addView(label("৩) কাজ দিন", 17f, ink, true))
        goalInput = input("যেমন: YouTube খুলে cricket লিখে search করো")
        root.addView(goalInput)
        approveAll = CheckBox(this).apply {
            text = "প্রতিটা tap-এর আগে অনুমতি চাও (সবচেয়ে নিরাপদ)"
            setTextColor(ink); isChecked = settings.approveEveryTap
            setOnCheckedChangeListener { _, checked -> settings.approveEveryTap = checked }
        }
        root.addView(approveAll)
        root.addView(button("🎙️ কথা বলুন (Gemini Live default)") { startListening() })
        root.addView(button("▶️ লেখা কাজ শুরু করুন") { startGoal(goalInput.text.toString()) })
        root.addView(button("🛑 STOP (কাজ + Live mic সব থামাও)") { engine.stop(); live?.stop() })
        val bubbleToggle = CheckBox(this).apply {
            text = "Floating bubble/icon দেখাও (default: লুকানো)"
            setTextColor(ink); isChecked = settings.showBubble
            setOnCheckedChangeListener { _, checked ->
                settings.showBubble = checked
                if (checked && this@MainActivity.overlay.canDraw()) this@MainActivity.overlay.showBubble() else this@MainActivity.overlay.hideBubble()
            }
        }
        root.addView(bubbleToggle)
        root.addView(label(
            "Bubble লুকানো থাকলেও STOP পাবেন: notification-এর STOP বাটন, app-এর STOP বাটন, " +
                "Live-এ মুখে 'থামো'। Approval card প্রয়োজনে নিজে আসবে।",
            13f, dim))

        root.addView(label("🎓 Training mode (app শেখা)", 17f, ink, true))
        root.addView(label(
            "চালু করে নিজে app ব্যবহার করুন — কোথায় click করেন, কোন screen-এ কী আছে শিখবে; " +
                "পরে দ্রুত কাজ করবে। Password/OTP/private লেখা/screenshot save হয় না, শুধু button-এর নাম+জায়গা। " +
                "Voice: Live-এ বলুন 'training scan শুরু করো'।",
            13f, dim))
        trainingStatusView = label(trainingStore.summary(), 13f, accent)
        root.addView(trainingStatusView)
        root.addView(button("🎓 Training scan শুরু/বন্ধ") { setTraining(!trainingActive) })
        root.addView(button("🗑️ Training data মুছুন") {
            trainingStore.clear(); refreshTrainingStatus(); appendLog("🗑️ Training data মোছা")
        })
        githubRepoInput = input("GitHub repo (owner/name, optional)", settings.githubRepo)
        root.addView(githubRepoInput)
        githubTokenInput = input(
            if (settings.hasGithubToken()) "GitHub token সেভ আছে — বদলাতে নতুনটা" else "GitHub token (optional)",
            "", password = true)
        root.addView(githubTokenInput)
        root.addView(button("⬆️ Training GitHub-এ save করুন") {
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
            }.start()
        })

        root.addView(label("Log", 17f, ink, true))
        logView = label("", 13f, dim)
        root.addView(logView)
        return ScrollView(this).apply { addView(root) }
    }

    private fun refreshPoolStatus() {
        if (!::poolStatusView.isInitialized) return
        val counts = settings.poolCounts()
        poolStatusView.text = if (counts.isEmpty()) "Key pool: খালি"
            else "Key pool: " + counts.entries.joinToString { "${it.key} ${it.value}টা" } +
                " • মোট lane ${settings.lanes().size}টা"
    }

    /** API test system: ping every lane (provider × model × key), report each. */
    private fun testAllLanes() {
        try { saveExtraKeys() } catch (_: Exception) {}
        val lanes = settings.lanes().take(40)
        if (lanes.isEmpty()) { toast("কোনো API key নেই"); return }
        appendLog("🧪 ${lanes.size}টা lane test শুরু…")
        Thread {
            var ok = 0
            for (lane in lanes) {
                val result = try {
                    ModelClient.testConnection(lane.baseUrl, lane.apiKey, lane.model)
                } catch (e: Exception) { "❌ ${e.message}" }
                if (result.startsWith("✅")) ok++
                appendLog("${if (result.startsWith("✅")) "✅" else "❌"} ${lane.label} — ${result.take(90)}")
            }
            appendLog("🧪 Test শেষ: $ok/${lanes.size} lane কাজ করছে")
        }.start()
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val a11y = PilotAccessibilityService.instance != null
        val cap = CaptureService.instance != null
        val key = settings.lanes().isNotEmpty()
        val ovl = overlay.canDraw()
        statusView.text = "Accessibility ${mark(a11y)}  •  Screen ${mark(cap)}  •  " +
            "Bubble ${mark(ovl)}  •  API key ${mark(key)}  •  Battery ${mark(batteryExempt())}  •  " +
            if (liveActive) "Voice: Gemini Live 🟢" else "Voice: fallback ⚪"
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
    fun setTraining(start: Boolean): String {
        if (start && PilotAccessibilityService.instance == null) {
            val msg = "🎓 Training চালু হয়নি — আগে Accessibility চালু করুন"
            appendLog(msg); return msg
        }
        trainingActive = start
        val gen = trainingGen.incrementAndGet()
        if (start) AgentService.start(this, "Training scan") else maybeStopAgentService()
        PilotAccessibilityService.trainingListener = if (start) { pkg, label, x, y ->
            trainingStore.record(pkg, label, x, y)
        } else null
        if (start) {
            // Background scan: snapshot current screen structure periodically.
            Thread {
                while (trainingActive && gen == trainingGen.get()) {
                    val a11y = PilotAccessibilityService.instance
                    if (a11y != null) {
                        trainingStore.recordScreen(
                            PilotAccessibilityService.currentPackage, a11y.screenText())
                    }
                    refreshTrainingStatus()
                    try { Thread.sleep(4000) } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
        }
        refreshTrainingStatus()
        val msg = if (start) "🎓 Training scan চালু — app ব্যবহার করুন, background-এ শিখছে"
            else "🎓 Training scan বন্ধ — ${trainingStore.summary()}"
        appendLog(msg)
        return msg
    }

    private fun refreshTrainingStatus() {
        runOnUiThread {
            if (::trainingStatusView.isInitialized) {
                trainingStatusView.text = (if (trainingActive) "🟢 Scan চলছে • " else "") +
                    trainingStore.summary()
            }
        }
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
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            toast("Mic অনুমতি দিন, তারপর আবার Live চালু করুন"); return
        }
        try { saveExtraKeys() } catch (e: Exception) { toast("Key সেভ হয়নি"); return }
        val typed = keyInput.text.toString()
        if (typed.isNotBlank()) {
            try { settings.saveApiKey(typed); keyInput.setText("") }
            catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return }
        }
        settings.baseUrl = baseInput.text.toString(); settings.model = modelInput.text.toString()
        if (!settings.hasGeminiKey()) {
            toast("Gemini API key বসান — Live-এর জন্য লাগবে"); appendLog("❌ Gemini key নেই, Live চালু হয়নি")
            return
        }
        recognizer?.destroy(); recognizer = null
        AgentService.start(this, "Gemini Live")
        try { LiveVoiceService.start(this) } catch (e: Exception) {
            maybeStopAgentService()
            appendLog("⚠️ Background-এ Live চালু করা যায় না — app খুলে Live চালু করুন, fallback voice ব্যবহার হচ্ছে")
            startRecognizer(); return
        }
        live?.start(settings.geminiKey(), settings.liveModel)
    }

    private fun startGoal(goal: String, resume: TaskCheckpoint? = null): String {
        val g = goal.trim()
        if (g.isBlank()) { toast("আগে কাজটা লিখুন বা বলুন"); return "কাজ খালি" }
        if (g.lowercase() in setOf("stop", "থামো", "বন্ধ করো", "থামাও")) { engine.stop(); return "থামানো হয়েছে" }
        val gl = g.lowercase()
        if (isTrainingCommand(gl)) {
            return setTraining(!("বন্ধ" in gl || "stop" in gl || "off" in gl || "disable" in gl))
        }
        // Save whatever is currently typed so an unsaved key/model is never ignored.
        settings.baseUrl = baseInput.text.toString()
        settings.model = modelInput.text.toString()
        val typedKey = keyInput.text.toString()
        if (typedKey.isNotBlank()) {
            try { settings.saveApiKey(typedKey); keyInput.setText("") }
            catch (e: Exception) { toast("Key সেভ হয়নি: ${e.message}"); return "key সেভ হয়নি" }
        }
        try { saveExtraKeys() } catch (_: Exception) {}
        if (settings.lanes().isEmpty()) { toast("আগে API key সেভ করুন"); return "API key নেই" }
        if (PilotAccessibilityService.instance == null) {
            toast("Accessibility চালু করুন"); return "Accessibility চালু নেই, ব্যবহারকারীকে চালু করতে বলো"
        }
        if (CaptureService.instance == null) {
            toast("আগে 'Screen দেখা চালু' করুন, তারপর আবার শুরু করুন")
            requestCapture(); return "Screen দেখা চালু নেই, ব্যবহারকারীকে অনুমতি দিতে বলো"
        }
        if (!overlay.canDraw()) {
            toast("Overlay/bubble অনুমতি দিন — অনুমতির card-এর জন্য লাগবে")
            return "Overlay অনুমতি নেই, ব্যবহারকারীকে দিতে বলো"
        }
        if (engine.isRunning()) return "আগের কাজ চলছে — আগে থামাতে হবে"
        if (settings.showBubble) overlay.showBubble()
        AgentService.start(this, "কাজ চলছে")
        // Background ourselves FIRST so the first screenshot is not DivePilot.
        moveTaskToBack(true)
        val started = if (resume != null) engine.start(g, resume.history, resume.nextStep)
            else engine.start(g)
        if (!started) {
            maybeStopAgentService()
            return "আগের কাজ চলছে — আগে থামাতে হবে"
        }
        return "কাজ শুরু হয়েছে: $g"
    }

    private fun isTrainingCommand(gl: String): Boolean {
        val hasTraining = "training" in gl || "ট্রেনিং" in gl
        if (!hasTraining) return false
        val scanKeywords = listOf("scan", "mode", "স্ক্যান", "মোড")
        val controlWords = listOf("শুরু", "বন্ধ", "চালু", "অফ", "start", "stop", "off", "on", "enable", "disable", "toggle")
        if (scanKeywords.any { it in gl } && controlWords.any { it in gl }) return true
        val words = gl.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size <= 4 && (scanKeywords.any { it in gl } || controlWords.any { it in gl })) return true
        return gl == "training" || gl == "ট্রেনিং"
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
        // Gemini Live is the permanent default voice mode.
        if (liveActive) { appendLog("🎙️ Live শুনছে — কথা বলুন"); return }
        try { saveExtraKeys() } catch (_: Exception) {}
        if (settings.hasGeminiKey() && !liveFailedOnce) { startLive(); return }
        if (liveFailedOnce) {
            liveFailedOnce = false
            appendLog("⚪ Live ব্যর্থ হয়েছিল — এবার fallback recognizer, পরেরবার আবার Live")
        } else {
            appendLog("⚪ Gemini key নেই — fallback recognizer ব্যবহার হচ্ছে")
        }
        startRecognizer()
    }

    private fun startRecognizer() {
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
        if (liveActive) live?.sendStatus(text)
        else tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "divepilot")
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_MIC = 1002
        private const val REQ_NOTIF = 1003
        const val ACTION_STOP_ALL = "com.farid.divepilot.STOP_ALL"
        @Volatile private var retainedLive: GeminiLiveClient? = null
        @Volatile private var retainedEngine: AgentEngine? = null
        @Volatile private var retainedOverlay: OverlayController? = null
        @Volatile private var trainingActive: Boolean = false
        private val trainingGen = java.util.concurrent.atomic.AtomicInteger(0)
    }
}
