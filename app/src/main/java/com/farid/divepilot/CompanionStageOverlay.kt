package com.farid.divepilot

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Dual-Overlay controller for the Cute Skydive Cat AI Screen Companion:
 * 1. Compact draggable Character Window (88x88dp) with edge snap, optional Shimeji roam,
 *    Tap = pet/meow/heart, Double-tap = voice talk, Long-press = quick mini-menu.
 * 2. Full-screen click-through Stage Art Layer (FLAG_NOT_TOUCHABLE) with Android 12+
 *    untrusted-touch alpha cap (0.8f) or TYPE_ACCESSIBILITY_OVERLAY when available.
 * Automatically hides over banking/payment/OTP/password/permission dialogs and during screenshots.
 */
class CompanionStageOverlay(private val context: Context) {
    private val appCtx = context.applicationContext
    private val wm = appCtx.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val settings = Settings(appCtx)
    private val brain = CompanionStateMachine()
    private val audio = SkydiveCatAudio(appCtx)
    private var shakeDetector: CompanionShakeDetector? = null
    private var batteryPct = 100

    private var catView: SkydiveCatView? = null
    private var catParams: WindowManager.LayoutParams? = null
    private var stageView: StageArtView? = null
    private var stageWmRef: WeakReference<WindowManager>? = null
    private var miniMenu: LinearLayout? = null
    private var miniMenuWmRef: WeakReference<WindowManager>? = null
    private var receiverRegistered = false
    private var captureHidden = false
    private var lastTapMs = 0L
    private var roamAnimator: ValueAnimator? = null
    private var perfClearRunnable: Runnable? = null
    private var sleepIdleRunnable: Runnable? = null
    private var menuDismissRunnable: Runnable? = null
    private var roamRunnable: Runnable? = null
    private var lastDrawAtMs = 0L
    private var isCharging = false

    var onTalkRequested: (() -> Unit)? = null
    var onSpeakRhyme: ((String) -> Unit)? = null
    var onUserHiddenChanged: ((Boolean) -> Unit)? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    audio.stop()
                    catView?.pauseLoop()
                    stageView?.stop()
                    cancelRoam()
                    shakeDetector?.stop()
                }
                Intent.ACTION_SCREEN_ON -> {
                    catView?.resumeLoopIfNeeded()
                    catView?.setNightCap(CompanionLocalQa.isNightSleepHour(currentHour24()))
                    scheduleRoamIfEnabled()
                    syncShakeState()
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    isCharging = true
                    if (isShowing() && !brain.isHidden()) {
                        brain.startPerformance(CompanionMood.CHARGING)
                        catView?.setMood(CompanionMood.CHARGING)
                        spawnCatBurst(Color.parseColor("#FF34D399"))
                        schedulePerfReset(2400L)
                    }
                    DivePilotWidgets.refreshAll(appCtx)
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    isCharging = false
                    DivePilotWidgets.refreshAll(appCtx)
                }
                Intent.ACTION_BATTERY_LOW -> {
                    if (isShowing() && !brain.isHidden()) {
                        brain.setSleeping(true)
                        catView?.setMood(CompanionMood.SLEEPING)
                    }
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    batteryPct = if (level >= 0) level * 100 / scale else batteryPct
                    if (batteryPct <= 15 && !isCharging && brain.mood == CompanionMood.IDLE) {
                        brain.setSleeping(true)
                        catView?.setMood(CompanionMood.SLEEPING)
                    }
                }
            }
        }
    }

    fun isShowing(): Boolean = catView != null

    fun canDraw(): Boolean = AndroidSettings.canDrawOverlays(appCtx)

    private fun reduceMotionEnabled(): Boolean = try {
        AndroidSettings.Global.getFloat(
            appCtx.contentResolver,
            AndroidSettings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    } catch (_: Exception) {
        false
    }

    private fun dp(v: Int): Int = (v * appCtx.resources.displayMetrics.density).toInt()

    private fun overlayParams(w: Int, h: Int, touchThrough: Boolean): WindowManager.LayoutParams {
        // Prefer TYPE_ACCESSIBILITY_OVERLAY for click-through art when Accessibility is active
        // so Android 12+ untrusted-touch occlusion never drops touches on underlying apps.
        val type = when {
            touchThrough && PilotAccessibilityService.instance != null ->
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= 26 ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (touchThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(w, h, type, flags, PixelFormat.TRANSLUCENT).apply {
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (touchThrough && type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY && Build.VERSION.SDK_INT >= 31) {
                // Critical Android 12–15 fix: window-level alpha <= max obscuring opacity (0.8f).
                val im = appCtx.getSystemService(InputManager::class.java)
                alpha = im?.maximumObscuringOpacityForTouch?.coerceIn(0.1f, 0.8f) ?: 0.8f
            }
        }
    }

    private fun addWindowSafe(view: View, lp: WindowManager.LayoutParams): WindowManager? {
        val targetWm = if (lp.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            PilotAccessibilityService.instance?.getSystemService(WindowManager::class.java) ?: wm
        } else wm
        return try {
            targetWm.addView(view, lp)
            targetWm
        } catch (_: Exception) {
            // Fallback to TYPE_APPLICATION_OVERLAY if Accessibility token isn't attached yet.
            if (lp.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY && Build.VERSION.SDK_INT >= 26) {
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                if (Build.VERSION.SDK_INT >= 31) {
                    val im = appCtx.getSystemService(InputManager::class.java)
                    lp.alpha = im?.maximumObscuringOpacityForTouch?.coerceIn(0.1f, 0.8f) ?: 0.8f
                }
                try {
                    wm.addView(view, lp)
                    wm
                } catch (_: Exception) {
                    null
                }
            } else null
        }
    }

    fun show() {
        main.post {
            if (!canDraw() || settings.stealthExecution) return@post
            brain.setUserHidden(false)
            ensureReceiver()
            if (catView != null) {
                applyVisibility()
                return@post
            }
            val size = dp(88)
            val dm = appCtx.resources.displayMetrics
            val view = SkydiveCatView(appCtx).apply {
                setReduceMotion(reduceMotionEnabled())
                setSkin(CompanionSkin.fromId(settings.companionSkin))
                setNightCap(CompanionLocalQa.isNightSleepHour(currentHour24()))
                setMood(brain.mood)
            }
            val lp = overlayParams(size, size, touchThrough = false).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (dm.widthPixels - size - dp(8)).coerceAtLeast(0)
                y = (dm.heightPixels * 0.28f).toInt().coerceAtLeast(dp(96))
            }
            wireTouch(view, lp, size)
            if (addWindowSafe(view, lp) != null) {
                catView = view
                catParams = lp
                applyVisibility()
                scheduleIdleSleep()
                scheduleRoamIfEnabled()
                syncShakeState()
            }
        }
    }

    fun hideAll() {
        main.post {
            audio.stop()
            shakeDetector?.stop()
            cancelPerfTimers()
            cancelRoam()
            hideMiniMenuNow()
            stageView?.let {
                it.stop()
                val owner = stageWmRef?.get()
                if (owner != null) {
                    try { owner.removeView(it) } catch (_: Exception) {}
                } else {
                    try { wm.removeView(it) } catch (_: Exception) {}
                    try { PilotAccessibilityService.instance?.getSystemService(WindowManager::class.java)?.removeView(it) } catch (_: Exception) {}
                }
            }
            stageView = null
            stageWmRef = null
            catView?.let {
                it.pauseLoop()
                try { wm.removeView(it) } catch (_: Exception) {}
            }
            catView = null
            catParams = null
            unregisterReceiverSafe()
        }
    }

    private fun ensureStageView(): StageArtView? {
        if (stageView != null) return stageView
        if (!canDraw()) return null
        val v = StageArtView(appCtx)
        val lp = overlayParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            touchThrough = true
        )
        val ownerWm = addWindowSafe(v, lp) ?: return null
        stageView = v
        stageWmRef = WeakReference(ownerWm)
        v.visibility = if (brain.isHidden() || captureHidden) View.INVISIBLE else View.VISIBLE
        return v
    }

    fun setCaptureHidden(hidden: Boolean) {
        captureHidden = hidden
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyVisibility()
        } else {
            main.post { applyVisibility() }
        }
    }

    fun updatePrivacyState(pkg: String, focusedIsPassword: Boolean = false, hasOtpSignal: Boolean = false) {
        val hide = CompanionPrivacyGuard.shouldAutoHide(pkg, focusedIsPassword, hasOtpSignal)
        if (hide == brain.isPrivacyHidden()) return
        brain.setPrivacyHidden(hide)
        main.post {
            if (hide) {
                audio.stop()
                shakeDetector?.stop()
                hideMiniMenuNow()
                stageView?.stop()
            } else {
                syncShakeState()
            }
            applyVisibility()
        }
    }

    fun onAgentState(state: BubbleState) {
        val next = brain.onAgentState(state)
        main.post {
            if (state in setOf(BubbleState.CONFIRM, BubbleState.LISTENING, BubbleState.WORKING)) {
                if (audio.isPlaying()) audio.stop()
                hideMiniMenuNow()
                cancelRoam()
            }
            catView?.setMood(next)
            if (state == BubbleState.IDLE) scheduleIdleSleep()
        }
    }

    fun setVoiceLevel(level: Float) {
        catView?.setVoiceLevel(level)
    }

    fun perform(action: CompanionAction, fromMcp: Boolean = false): String {
        if (settings.stealthExecution) return "Stealth মোড চালু আছে — বিড়াল লুকানো।"
        if (action is CompanionAction.Hide) {
            brain.setUserHidden(true)
            audio.stop()
            shakeDetector?.stop()
            hideMiniMenuNow()
            main.post { applyVisibility() }
            onUserHiddenChanged?.invoke(true)
            return "বিড়াল লুকিয়ে গেছে। আবার ডাকতে বলুন: 'বিড়াল দেখাও'।"
        }
        if (action is CompanionAction.Show) {
            brain.setUserHidden(false)
            show()
            syncShakeState()
            onUserHiddenChanged?.invoke(false)
            return "মিউ! আমি ফিরে এসেছি!"
        }
        if (action is CompanionAction.StopPerform) {
            audio.stop()
            main.post {
                cancelPerfTimers()
                stageView?.stop()
                brain.finishPerformance()
                catView?.setMood(brain.mood)
            }
            return "থামিয়ে দিয়েছি।"
        }
        if (!canDraw()) return "আগে Overlay অনুমতি চালু করুন।"
        if (!isShowing()) show()

        return when (action) {
            is CompanionAction.DrawArt -> {
                if (fromMcp) {
                    val now = System.currentTimeMillis()
                    if (now - lastDrawAtMs < 350L) return "একটু অপেক্ষা করুন (রেট লিমিট)।"
                    lastDrawAtMs = now
                }
                val strokes = if (action.preset == ArtPreset.CUSTOM) {
                    action.customStrokes
                        .take(CompanionArtGenerator.MAX_STROKES)
                        .mapNotNull { CompanionArtGenerator.sanitizeCustomPoints(it) }
                } else {
                    CompanionArtGenerator.generate(action.preset)
                }
                val color = CompanionArtGenerator.parseColorSafe(
                    action.colorHex,
                    Color.parseColor("#FFFB7185")
                )
                val isTextOnly = action.preset == ArtPreset.TEXT && action.text.isNotBlank()
                if (!isTextOnly && strokes.isEmpty()) return "আঁকার ডেটা পাওয়া যায়নি।"
                main.post {
                    if (brain.isHidden()) return@post
                    cancelIdleSleep()
                    hideMiniMenuNow()
                    brain.startPerformance(CompanionMood.DRAWING)
                    catView?.setMood(CompanionMood.DRAWING)
                    val stage = ensureStageView()
                    stage?.visibility = if (captureHidden) View.INVISIBLE else View.VISIBLE
                    stage?.startArtwork(
                        strokes = strokes,
                        color = color,
                        caption = if (isTextOnly) action.text else action.preset.labelBn,
                        textOnly = isTextOnly,
                        durationMs = action.durationMs.coerceIn(1800L, 6000L)
                    ) {
                        brain.finishPerformance()
                        catView?.setMood(brain.mood)
                        scheduleIdleSleep()
                    }
                }
                if (isTextOnly) "লিখে দিচ্ছি: ${action.text}" else "${action.preset.labelBn} আঁকছি ✨"
            }
            is CompanionAction.Dance -> {
                main.post {
                    if (brain.isHidden()) return@post
                    cancelIdleSleep()
                    hideMiniMenuNow()
                    brain.startPerformance(CompanionMood.DANCING)
                    catView?.setMood(CompanionMood.DANCING, action.style)
                    spawnCatBurst(Color.parseColor("#FF22D3EE"))
                    schedulePerfReset(action.durationMs.coerceIn(2200L, 7000L))
                }
                "দেখো আমি নাচছি! 💃"
            }
            is CompanionAction.Sing -> {
                main.post {
                    if (brain.isHidden()) return@post
                    cancelIdleSleep()
                    hideMiniMenuNow()
                    brain.startPerformance(CompanionMood.SINGING)
                    catView?.setMood(CompanionMood.SINGING)
                    spawnCatBurst(Color.parseColor("#FFF472B6"))
                }
                if (action.speakRhyme) {
                    val rhyme = SkydiveCatAudio.CUTE_BANGLA_RHYMES.random()
                    onSpeakRhyme?.invoke(rhyme)
                    main.post { schedulePerfReset(5200L) }
                    rhyme
                } else if (settings.companionSoundEnabled) {
                    audio.playMelody(
                        melody = action.melody,
                        onLevel = { lvl -> catView?.setVoiceLevel(lvl) },
                        onDone = {
                            main.post {
                                brain.finishPerformance()
                                catView?.setMood(brain.mood)
                                scheduleIdleSleep()
                            }
                        }
                    )
                    "${action.melody.labelBn} গাইছি ♪"
                } else {
                    main.post { schedulePerfReset(3600L) }
                    "নীরবে গুনগুন করছি ♪"
                }
            }
            is CompanionAction.Pet -> {
                CompanionPetStore.feedOrPet(appCtx)
                triggerPetVisuals()
                "মিউ! ♥"
            }
            is CompanionAction.Feed -> {
                val st = CompanionPetStore.feedOrPet(appCtx)
                triggerPetVisuals()
                "মাছ খেয়ে খুব খুশি! হ্যাপিনেস ${st.happiness}% 🐟"
            }
            is CompanionAction.FestiveFx -> {
                CompanionPetStore.recordPlay(appCtx)
                main.post {
                    if (brain.isHidden()) return@post
                    cancelIdleSleep()
                    brain.startPerformance(CompanionMood.DANCING)
                    catView?.setMood(CompanionMood.DANCING, DanceStyle.WAVE)
                    val stage = ensureStageView()
                    stage?.visibility = if (captureHidden) View.INVISIBLE else View.VISIBLE
                    stage?.startFestiveRain(action.kind, action.durationMs) {
                        brain.finishPerformance()
                        catView?.setMood(brain.mood)
                        scheduleIdleSleep()
                    }
                }
                action.kind.labelBn
            }
            is CompanionAction.PlayChase -> {
                CompanionPetStore.recordPlay(appCtx)
                main.post {
                    if (brain.isHidden()) return@post
                    cancelIdleSleep()
                    cancelRoam()
                    brain.startPerformance(CompanionMood.DANCING)
                    catView?.setMood(CompanionMood.DANCING, DanceStyle.BOUNCE)
                    val stage = ensureStageView()
                    stage?.visibility = if (captureHidden) View.INVISIBLE else View.VISIBLE
                    val size = dp(88)
                    stage?.startChaseTarget(
                        kind = action.kind,
                        durationMs = action.durationMs,
                        onTargetPos = { tx, ty ->
                            if (brain.isHidden()) return@startChaseTarget
                            val v = catView ?: return@startChaseTarget
                            val lp = catParams ?: return@startChaseTarget
                            val dm = appCtx.resources.displayMetrics
                            val nx = (tx - size * 0.5f).toInt()
                            val ny = (ty - size * 0.5f).toInt()
                            val dx = nx - lp.x
                            lp.x = (lp.x + (dx * 0.14f).toInt()).coerceIn(0, (dm.widthPixels - size).coerceAtLeast(0))
                            lp.y = (lp.y + ((ny - lp.y) * 0.14f).toInt()).coerceIn(dp(24), (dm.heightPixels - size - dp(24)).coerceAtLeast(dp(24)))
                            v.setFacingLeft(dx < 0)
                            try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
                        },
                        onComplete = {
                            val v = catView
                            val lp = catParams
                            if (v != null && lp != null) snapToNearestEdge(v, lp, size)
                            brain.finishPerformance()
                            v?.setMood(brain.mood)
                            scheduleIdleSleep()
                        }
                    )
                }
                "${action.kind.labelBn} ধাওয়া করছি! 🐾"
            }
            is CompanionAction.SwitchSkin -> {
                settings.companionSkin = action.skin.id
                main.post {
                    catView?.setSkin(action.skin)
                    catView?.triggerPetBounce()
                    spawnCatBurst(Color.parseColor("#FF22D3EE"))
                }
                DivePilotWidgets.refreshAll(appCtx)
                "${action.skin.emoji} ${action.skin.labelBn} স্কিন চালু!"
            }
            is CompanionAction.SpeakText -> {
                main.post {
                    if (brain.isHidden()) return@post
                    brain.startPerformance(CompanionMood.SPEAKING)
                    catView?.setMood(CompanionMood.SPEAKING)
                    schedulePerfReset(4000L)
                }
                onSpeakRhyme?.invoke(action.textBn)
                action.textBn
            }
            is CompanionAction.Sleep -> {
                audio.stop()
                main.post {
                    cancelPerfTimers()
                    brain.setSleeping(true)
                    catView?.setNightCap(CompanionLocalQa.isNightSleepHour(currentHour24()))
                    catView?.setMood(CompanionMood.SLEEPING)
                }
                "Zzz… ঘুমিয়ে গেলাম।"
            }
            is CompanionAction.Wake -> {
                main.post {
                    brain.setSleeping(false)
                    catView?.setMood(CompanionMood.IDLE)
                    catView?.triggerPetBounce()
                    scheduleIdleSleep()
                }
                "মিউ! জেগে আছি!"
            }
            else -> "হয়ে গেছে।"
        }
    }

    private fun triggerPetVisuals() {
        main.post {
            if (brain.isHidden()) return@post
            cancelIdleSleep()
            brain.startPerformance(CompanionMood.PETTED)
            catView?.setMood(CompanionMood.PETTED)
            catView?.triggerPetBounce()
            spawnCatBurst(Color.parseColor("#FFFB7185"))
            if (settings.companionSoundEnabled) {
                audio.playMelody(
                    melody = SynthMelody.MEOW_TRILL,
                    onLevel = { lvl -> catView?.setVoiceLevel(lvl) },
                    onDone = {}
                )
            }
            schedulePerfReset(1900L)
        }
    }

    private fun readBatterySticky() {
        try {
            val intent = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            if (level >= 0) batteryPct = (level * 100 / scale).coerceIn(0, 100)
            isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        } catch (_: Exception) {}
    }

    fun batteryReplyText(): String {
        readBatterySticky()
        return CompanionLocalQa.batteryReply(batteryPct, isCharging)
    }

    fun currentCharging(): Boolean {
        readBatterySticky()
        return isCharging
    }

    private fun currentHour24(): Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)

    fun syncShakeState() {
        main.post {
            val pm = appCtx.getSystemService(PowerManager::class.java)
            val screenOn = pm?.isInteractive != false
            if (settings.companionShakeEnabled && settings.companionEnabled && !brain.isHidden() && screenOn && isShowing()) {
                if (shakeDetector == null) {
                    shakeDetector = CompanionShakeDetector(appCtx) {
                        main.post {
                            if (isShowing() && !brain.isHidden()) {
                                perform(CompanionAction.Pet)
                            }
                        }
                    }
                }
                shakeDetector?.start()
            } else {
                shakeDetector?.stop()
            }
        }
    }

    fun onSkinSettingChanged() {
        main.post {
            catView?.setSkin(CompanionSkin.fromId(settings.companionSkin))
            DivePilotWidgets.refreshAll(appCtx)
        }
    }

    fun onRoamingSettingChanged() {
        main.post {
            if (settings.companionRoamingEnabled) scheduleRoamIfEnabled()
            else cancelRoam()
        }
    }

    fun onSettingsChanged() {
        main.post {
            if (settings.companionEnabled && !settings.stealthExecution && canDraw()) {
                show()
                catView?.setSkin(CompanionSkin.fromId(settings.companionSkin))
                onRoamingSettingChanged()
                syncShakeState()
            } else {
                hideAll()
            }
        }
    }

    private fun applyVisibility() {
        val visible = !brain.isHidden() && !captureHidden && !settings.stealthExecution
        val v = if (visible) View.VISIBLE else View.INVISIBLE
        catView?.visibility = v
        stageView?.visibility = v
        if (!visible) hideMiniMenuNow()
    }

    private fun spawnCatBurst(color: Int) {
        val lp = catParams ?: return
        val stage = ensureStageView() ?: return
        stage.spawnAmbientNotes(
            cx = lp.x + dp(44).toFloat(),
            cy = lp.y + dp(34).toFloat(),
            color = color
        )
    }

    private fun wireTouch(view: SkydiveCatView, lp: WindowManager.LayoutParams, sizePx: Int) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var prevX = 0f
        var moved = false
        var longPressed = false

        val longPressRunnable = Runnable {
            longPressed = true
            try { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } catch (_: Exception) {}
            showMiniMenu()
        }

        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    cancelRoam()
                    cancelIdleSleep()
                    downX = e.rawX; downY = e.rawY; prevX = e.rawX
                    startX = lp.x; startY = lp.y
                    moved = false; longPressed = false
                    main.postDelayed(longPressRunnable, 460L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dxTotal = e.rawX - downX
                    val dyTotal = e.rawY - downY
                    if (abs(dxTotal) + abs(dyTotal) > dp(8)) {
                        moved = true
                        main.removeCallbacks(longPressRunnable)
                        hideMiniMenuNow()
                    }
                    val dm = appCtx.resources.displayMetrics
                    lp.x = (startX + dxTotal.toInt()).coerceIn(0, (dm.widthPixels - sizePx).coerceAtLeast(0))
                    lp.y = (startY + dyTotal.toInt()).coerceIn(dp(24), (dm.heightPixels - sizePx - dp(24)).coerceAtLeast(dp(24)))
                    view.setDragImpulse(e.rawX - prevX, active = true)
                    prevX = e.rawX
                    try { wm.updateViewLayout(view, lp) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPressRunnable)
                    view.setDragImpulse(0f, active = false)
                    if (moved) {
                        snapToNearestEdge(view, lp, sizePx)
                    } else if (!longPressed && e.action == MotionEvent.ACTION_UP) {
                        view.performClick()
                        val now = System.currentTimeMillis()
                        if (now - lastTapMs < 320L) {
                            lastTapMs = 0L
                            try { view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) } catch (_: Exception) {}
                            onTalkRequested?.invoke()
                        } else {
                            lastTapMs = now
                            try { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) } catch (_: Exception) {}
                            perform(CompanionAction.Pet)
                        }
                    }
                    scheduleIdleSleep()
                    scheduleRoamIfEnabled()
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToNearestEdge(view: View, lp: WindowManager.LayoutParams, sizePx: Int) {
        val dm = appCtx.resources.displayMetrics
        val targetX = if (lp.x + sizePx / 2 < dm.widthPixels / 2) dp(4)
        else (dm.widthPixels - sizePx - dp(4)).coerceAtLeast(dp(4))
        roamAnimator?.cancel()
        roamAnimator = ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = 280L
            interpolator = OvershootInterpolator(1.05f)
            addUpdateListener { anim ->
                lp.x = anim.animatedValue as Int
                try { wm.updateViewLayout(view, lp) } catch (_: Exception) {}
            }
            start()
        }
    }

    private fun showMiniMenu() {
        hideMiniMenuNow()
        val lp = catParams ?: return
        val dm = appCtx.resources.displayMetrics
        val row = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#F20B1628"))
                setStroke(dp(1), Color.parseColor("#7722D3EE"))
            }
        }
        fun item(label: String, desc: String, onClick: () -> Unit): TextView = TextView(appCtx).apply {
            text = label
            textSize = 18f
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            contentDescription = desc
            setOnClickListener {
                try { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) } catch (_: Exception) {}
                hideMiniMenuNow()
                onClick()
            }
        }
        row.addView(item("❤️", "লাভ আঁকো") { perform(CompanionAction.DrawArt(ArtPreset.HEART, colorHex = "#FFFB7185")) })
        row.addView(item("⭐", "তারা আঁকো") { perform(CompanionAction.DrawArt(ArtPreset.STAR, colorHex = "#FFFBBF24")) })
        row.addView(item("💃", "নাচো") { perform(CompanionAction.Dance(DanceStyle.entries.random())) })
        row.addView(item("🎵", "গান গাও") { perform(CompanionAction.Sing(SynthMelody.HAPPY_CHIME)) })
        row.addView(item("🎙", "কথা বলো") { onTalkRequested?.invoke() })
        row.addView(item("×", "মেনু বন্ধ বা লুকাও") { perform(CompanionAction.Hide) })

        val mp = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            touchThrough = false
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val desiredY = if (lp.y > dp(110)) lp.y - dp(62) else lp.y + dp(94)
            x = dp(12).coerceAtMost((dm.widthPixels - dp(300)).coerceAtLeast(0))
            y = desiredY.coerceIn(dp(48), (dm.heightPixels - dp(96)).coerceAtLeast(dp(48)))
        }
        val ownerWm = addWindowSafe(row, mp)
        if (ownerWm != null) {
            miniMenu = row
            miniMenuWmRef = WeakReference(ownerWm)
            val r = Runnable { hideMiniMenuNow() }
            menuDismissRunnable = r
            main.postDelayed(r, 4200L)
        }
    }

    private fun hideMiniMenuNow() {
        menuDismissRunnable?.let { main.removeCallbacks(it) }
        menuDismissRunnable = null
        miniMenu?.let {
            val owner = miniMenuWmRef?.get() ?: wm
            try { owner.removeView(it) } catch (_: Exception) {}
        }
        miniMenu = null
        miniMenuWmRef = null
    }

    private fun schedulePerfReset(delayMs: Long) {
        perfClearRunnable?.let { main.removeCallbacks(it) }
        val r = Runnable {
            brain.finishPerformance()
            catView?.setMood(brain.mood)
            scheduleIdleSleep()
        }
        perfClearRunnable = r
        main.postDelayed(r, delayMs)
    }

    private fun scheduleIdleSleep() {
        cancelIdleSleep()
        val r = Runnable {
            if (brain.mood == CompanionMood.IDLE && !brain.isHidden()) {
                brain.setSleeping(true)
                catView?.setMood(CompanionMood.SLEEPING)
            }
        }
        sleepIdleRunnable = r
        main.postDelayed(r, 38_000L)
    }

    private fun cancelIdleSleep() {
        sleepIdleRunnable?.let { main.removeCallbacks(it) }
        sleepIdleRunnable = null
    }

    private fun cancelPerfTimers() {
        perfClearRunnable?.let { main.removeCallbacks(it) }
        perfClearRunnable = null
        cancelIdleSleep()
    }

    private fun scheduleRoamIfEnabled() {
        cancelRoam()
        if (!settings.companionRoamingEnabled || !isShowing() || reduceMotionEnabled()) return
        val pm = appCtx.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) return
        val r = object : Runnable {
            override fun run() {
                val view = catView ?: return
                val lp = catParams ?: return
                if (!settings.companionRoamingEnabled || brain.isHidden() || brain.mood != CompanionMood.IDLE) {
                    main.postDelayed(this, 10_000L)
                    return
                }
                val dm = appCtx.resources.displayMetrics
                val maxY = (dm.heightPixels - dp(210)).coerceAtLeast(dp(140))
                val nextY = (dp(120) + ((System.nanoTime() and 0x7FFF) % (maxY - dp(120)).coerceAtLeast(1)).toInt())
                roamAnimator?.cancel()
                roamAnimator = ValueAnimator.ofInt(lp.y, nextY).apply {
                    duration = 1600L
                    addUpdateListener { anim ->
                        lp.y = anim.animatedValue as Int
                        try { wm.updateViewLayout(view, lp) } catch (_: Exception) {}
                    }
                    start()
                }
                main.postDelayed(this, 18_000L)
            }
        }
        roamRunnable = r
        main.postDelayed(r, 12_000L)
    }

    private fun cancelRoam() {
        roamRunnable?.let { main.removeCallbacks(it) }
        roamRunnable = null
        roamAnimator?.cancel()
        roamAnimator = null
    }

    private fun ensureReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_CHANGED)
            }
            ContextCompat.registerReceiver(appCtx, systemReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            readBatterySticky()
        } catch (_: Exception) {}
    }

    private fun unregisterReceiverSafe() {
        if (!receiverRegistered) return
        try { appCtx.unregisterReceiver(systemReceiver) } catch (_: Exception) {}
        receiverRegistered = false
    }
}

/**
 * Shared thread-safe bus connecting MainActivity, OverlayController,
 * PilotAccessibilityService, GeminiLiveClient, and McpBridgeToolExecutor
 * to the single Skydive Cat Dual-Overlay.
 */
object SharedCompanionBus {
    @Volatile private var ref: WeakReference<CompanionStageOverlay>? = null

    fun attach(companion: CompanionStageOverlay) {
        ref = WeakReference(companion)
    }

    fun get(): CompanionStageOverlay? = ref?.get()

    fun setCaptureHidden(hidden: Boolean) {
        ref?.get()?.setCaptureHidden(hidden)
    }

    fun updatePrivacy(pkg: String, focusedIsPassword: Boolean = false, hasOtpSignal: Boolean = false) {
        ref?.get()?.updatePrivacyState(pkg, focusedIsPassword, hasOtpSignal)
    }

    fun onAgentState(state: BubbleState) {
        ref?.get()?.onAgentState(state)
    }

    fun setVoiceLevel(level: Float) {
        ref?.get()?.setVoiceLevel(level)
    }

    fun perform(action: CompanionAction, fromMcp: Boolean = false): String? =
        ref?.get()?.perform(action, fromMcp)

    fun tryLocalIntent(text: String): String? {
        val action = CompanionIntentRouter.route(text) ?: return null
        val c = ref?.get() ?: return null
        return c.perform(action, fromMcp = false)
    }
}
