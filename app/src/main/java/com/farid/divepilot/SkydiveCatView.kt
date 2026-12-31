package com.farid.divepilot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Allocation-free 60fps procedural 2D vector rigging for the Cute Skydive Cat.
 * Zero JSON/Lottie/GIF overhead (0 KB APK bloat, tiny RAM footprint for Galaxy A07 4GB).
 * Runs at 0% CPU when IDLE/SLEEPING; only schedules Choreographer frames during active moods.
 */
class SkydiveCatView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private val main = Handler(Looper.getMainLooper())

    private var mood: CompanionMood = CompanionMood.IDLE
    private var danceStyle: DanceStyle = DanceStyle.BOUNCE
    private var skin: CompanionSkin = CompanionSkin.CAT
    private var nightCap: Boolean = false
    @Volatile private var targetVoiceLevel = 0f
    private var smoothVoiceLevel = 0f
    @Volatile private var dragTiltDeg = 0f
    @Volatile private var earWobbleTarget = 0f
    private var earWobble = 0f
    private var earWobbleV = 0f
    private var facingLeft = false

    private var animRunning = false
    private var lastFrameNanos = 0L
    private var clockSec = 0f
    private var blinkProgress = 0f
    private var blinkActive = false
    private var reduceMotion = false

    private val colCyan = 0xFF22D3EE.toInt()
    private val colCyanGlow = 0xCC22D3EE.toInt()
    private val colTeal = 0xFF0D9488.toInt()
    private val colMint = 0xFF2DD4BF.toInt()
    private val colGreen = 0xFF34D399.toInt()
    private val colGreenGlow = 0xCC34D399.toInt()
    private val colAmber = 0xFFFBBF24.toInt()
    private val colAmberGlow = 0xDDFBBF24.toInt()
    private val colPink = 0xFFF472B6.toInt()
    private val colPinkGlow = 0xAAF472B6.toInt()
    private val colRose = 0xFFFB7185.toInt()
    private val colSoftCyan = 0xFFA5F3FC.toInt()
    private val colYellow = 0xFFFDE047.toInt()
    private val colFurCat = 0xFFF8FAFC.toInt()
    private val colFurCatShade = 0xFFE2E8F0.toInt()
    private val colPilotSuit = 0xFF1E293B.toInt()
    private val colPilotHead = 0xFFFDE68A.toInt()
    private val colBotBody = 0xFF0F172A.toInt()
    private val colBotShade = 0xFF164E63.toInt()
    private val colNightCap = 0xFF312E81.toInt()

    // Pre-allocated paints & geometry (ZERO allocations in onDraw).
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val auraRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f * d; color = Color.parseColor("#AA22D3EE")
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.4f * d
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#FF0B1628")
    }
    private val furPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFF8FAFC")
    }
    private val furShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFE2E8F0")
    }
    private val earInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFFDA4AF")
    }
    private val scarfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FF0D9488")
    }
    private val scarfAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FF5EEAD4")
    }
    private val goggleFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FF0F172A")
    }
    private val goggleLensPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#CC22D3EE")
    }
    private val goggleGlintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#DDFFFFFF")
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FF0B1628")
    }
    private val eyeArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.6f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FF0B1628")
    }
    private val eyeSparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#88FB7185")
    }
    private val nosePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFFB7185")
    }
    private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.0f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FF0B1628")
    }
    private val mouthFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFFB7185")
    }
    private val whiskerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.4f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#99475569")
    }
    private val fxTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * d; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        color = Color.parseColor("#FFFB7185")
    }
    private val heartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.parseColor("#FFFB7185")
    }
    private val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 7.5f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FFF8FAFC")
    }
    private val tailOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 11.2f * d; strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FF0B1628")
    }

    private val tmpRect = RectF()
    private val tmpPath = Path()
    private val tailPath = Path()
    private val scarfTailPath = Path()
    private var auraShaderW = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animRunning) return
            val dt = if (lastFrameNanos == 0L) 0.016f
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.004f, 0.032f)
            lastFrameNanos = frameTimeNanos
            clockSec += dt

            // Smooth spring follow-through for ears & voice RMS envelope.
            val springAcc = 190f * (earWobbleTarget - earWobble) - 18f * earWobbleV
            earWobbleV += springAcc * dt
            earWobble += earWobbleV * dt
            earWobbleTarget *= 0.88f

            val lerp = if (targetVoiceLevel > smoothVoiceLevel) 0.45f else 0.22f
            smoothVoiceLevel += (targetVoiceLevel - smoothVoiceLevel) * lerp

            if (blinkActive) {
                blinkProgress += dt * 7.2f
                if (blinkProgress >= 1f) {
                    blinkProgress = 0f
                    blinkActive = false
                }
            }

            invalidate()

            val shouldKeepTicking = !reduceMotion && (
                blinkActive ||
                    abs(earWobble) > 0.02f ||
                    abs(earWobbleV) > 0.05f ||
                    smoothVoiceLevel > 0.02f ||
                    abs(dragTiltDeg) > 0.5f ||
                    when (mood) {
                        CompanionMood.LISTENING,
                        CompanionMood.THINKING,
                        CompanionMood.SPEAKING,
                        CompanionMood.CONFIRM,
                        CompanionMood.DONE,
                        CompanionMood.ERROR,
                        CompanionMood.DRAWING,
                        CompanionMood.DANCING,
                        CompanionMood.SINGING,
                        CompanionMood.PETTED,
                        CompanionMood.CHARGING -> true
                        else -> false
                    }
                )
            if (shouldKeepTicking) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                animRunning = false
                lastFrameNanos = 0L
                scheduleNextBlink()
            }
        }
    }

    private val blinkRunnable = Runnable {
        if (!isAttachedToWindow || reduceMotion) return@Runnable
        if (mood == CompanionMood.IDLE || mood == CompanionMood.SLEEPING) {
            if (mood == CompanionMood.IDLE) {
                blinkActive = true
                blinkProgress = 0f
                startFrames()
            }
            scheduleNextBlink()
        }
    }

    fun setReduceMotion(reduce: Boolean) {
        reduceMotion = reduce
        if (reduce) stopFrames()
        invalidate()
    }

    fun setSkin(next: CompanionSkin) {
        if (skin != next) {
            skin = next
            triggerPetBounce()
            invalidate()
        }
    }

    fun setNightCap(enabled: Boolean) {
        if (nightCap != enabled) {
            nightCap = enabled
            invalidate()
        }
    }

    fun setMood(next: CompanionMood, style: DanceStyle = danceStyle) {
        val changed = mood != next || danceStyle != style
        mood = next
        danceStyle = style
        contentDescription = when (next) {
            CompanionMood.LISTENING -> "স্কাইডাইভ বিড়াল শুনছে"
            CompanionMood.THINKING -> "স্কাইডাইভ বিড়াল কাজ করছে"
            CompanionMood.SPEAKING -> "স্কাইডাইভ বিড়াল কথা বলছে"
            CompanionMood.SINGING -> "স্কাইডাইভ বিড়াল গান গাইছে"
            CompanionMood.DANCING -> "স্কাইডাইভ বিড়াল নাচছে"
            CompanionMood.DRAWING -> "স্কাইডাইভ বিড়াল স্ক্রিনে আঁকছে"
            CompanionMood.PETTED -> "স্কাইডাইভ বিড়াল খুশি হয়েছে"
            CompanionMood.SLEEPING -> "স্কাইডাইভ বিড়াল ঘুমাচ্ছে"
            CompanionMood.CONFIRM -> "আপনার অনুমতি দরকার"
            else -> "DivePilot স্কাইডাইভ বিড়াল। আদর করতে ট্যাপ, মেনুর জন্য চেপে ধরুন।"
        }
        if (changed) {
            if (next == CompanionMood.PETTED || next == CompanionMood.DANCING) {
                earWobbleTarget = 1.0f
            }
            if (next == CompanionMood.IDLE || next == CompanionMood.SLEEPING) {
                scheduleNextBlink()
            } else {
                main.removeCallbacks(blinkRunnable)
                startFrames()
            }
            invalidate()
        }
    }

    fun setVoiceLevel(level: Float) {
        val c = level.coerceIn(0f, 1f)
        targetVoiceLevel = c
        if (c > 0.03f && !animRunning && !reduceMotion && isAttachedToWindow) {
            main.post { startFrames() }
        }
    }

    fun setDragImpulse(dxPx: Float, active: Boolean) {
        if (!active) {
            dragTiltDeg = 0f
            return
        }
        dragTiltDeg = (dxPx / (3.2f * d)).coerceIn(-18f, 18f)
        earWobbleTarget = (dxPx / (18f * d)).coerceIn(-1.2f, 1.2f)
        if (abs(dxPx) > 1.5f * d) facingLeft = dxPx < 0f
        startFrames()
    }

    fun setFacingLeft(left: Boolean) {
        if (facingLeft != left) {
            facingLeft = left
            invalidate()
        }
    }

    fun triggerPetBounce() {
        earWobbleTarget = 1.25f
        startFrames()
    }

    fun pauseLoop() {
        stopFrames()
        main.removeCallbacks(blinkRunnable)
    }

    fun resumeLoopIfNeeded() {
        if (mood == CompanionMood.IDLE || mood == CompanionMood.SLEEPING) {
            scheduleNextBlink()
        } else {
            startFrames()
        }
    }

    private fun startFrames() {
        if (reduceMotion || animRunning || !isAttachedToWindow) return
        animRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopFrames() {
        animRunning = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun scheduleNextBlink() {
        main.removeCallbacks(blinkRunnable)
        if (!isAttachedToWindow || reduceMotion) return
        val delay = 3600L + (System.nanoTime() and 0xFFF) % 2400L
        main.postDelayed(blinkRunnable, delay)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resumeLoopIfNeeded()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pauseLoop()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.54f
        val r = minOf(w, h) * 0.29f

        if (auraShaderW != width) {
            auraShaderW = width
            auraPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(Color.parseColor("#3322D3EE"), Color.parseColor("#2A0D9488")),
                null,
                Shader.TileMode.CLAMP
            )
        }

        // Compute dynamic animation transforms.
        var bobY = 0f
        var scaleX = 1f
        var scaleY = 1f
        var rotDeg = dragTiltDeg
        var shiftX = 0f

        when (mood) {
            CompanionMood.DANCING -> {
                val p = clockSec * 7.8f
                when (danceStyle) {
                    DanceStyle.BOUNCE -> {
                        bobY = -abs(sin(p)) * 7f * d
                        val sq = sin(p * 2f) * 0.08f
                        scaleX = 1f + sq; scaleY = 1f - sq
                        rotDeg = sin(p) * 9f
                    }
                    DanceStyle.SPIN_HOP -> {
                        bobY = -abs(sin(p * 1.15f)) * 9f * d
                        rotDeg = sin(p * 0.9f) * 20f
                        scaleX = 0.92f + 0.14f * abs(cos(p * 0.9f))
                    }
                    DanceStyle.WAVE -> {
                        shiftX = sin(p * 0.8f) * 6f * d
                        rotDeg = sin(p * 0.8f) * 14f
                        bobY = -abs(cos(p)) * 4f * d
                    }
                    DanceStyle.MOONWALK -> {
                        shiftX = sin(p * 0.7f) * 8f * d
                        rotDeg = -cos(p * 0.7f) * 8f
                        bobY = -abs(sin(p * 1.4f)) * 3.5f * d
                    }
                }
            }
            CompanionMood.SINGING -> {
                val beat = clockSec * 6.5f
                bobY = -abs(sin(beat)) * 4.2f * d - smoothVoiceLevel * 3.0f * d
                rotDeg = sin(beat * 0.6f) * 7f
                val pulse = 1f + smoothVoiceLevel * 0.06f
                scaleX = pulse; scaleY = pulse
            }
            CompanionMood.PETTED -> {
                bobY = -abs(sin(clockSec * 9.0f)) * 4.5f * d
                scaleX = 1.05f; scaleY = 0.95f
                rotDeg = sin(clockSec * 12f) * 5f
            }
            CompanionMood.LISTENING -> {
                val breath = sin(clockSec * 4.2f)
                bobY = breath * 2.2f * d
                rotDeg = 4f * breath
            }
            CompanionMood.THINKING -> {
                bobY = sin(clockSec * 5.0f) * 2.5f * d
                rotDeg = sin(clockSec * 3.2f) * 5f
            }
            CompanionMood.SPEAKING -> {
                bobY = -smoothVoiceLevel * 2.8f * d
                scaleX = 1f + smoothVoiceLevel * 0.04f
                scaleY = 1f - smoothVoiceLevel * 0.02f
            }
            CompanionMood.DRAWING -> {
                bobY = sin(clockSec * 8f) * 2.5f * d
                rotDeg = -8f + sin(clockSec * 6f) * 5f
            }
            CompanionMood.CHARGING -> {
                bobY = sin(clockSec * 3.6f) * 2.2f * d
            }
            CompanionMood.CONFIRM -> {
                bobY = -abs(sin(clockSec * 6.0f)) * 3f * d
            }
            CompanionMood.ERROR -> {
                shiftX = sin(clockSec * 28f) * 2.5f * d
            }
            else -> {}
        }

        // Soft glowing halo aura under active moods.
        val auraR = r * (1.36f + smoothVoiceLevel * 0.16f)
        canvas.drawCircle(cx, cy + bobY * 0.4f, auraR, auraPaint)
        when (mood) {
            CompanionMood.LISTENING -> {
                auraRingPaint.color = colCyanGlow
                val wave = r * (1.28f + 0.18f * abs(sin(clockSec * 5.0f)))
                canvas.drawCircle(cx, cy + bobY * 0.3f, wave, auraRingPaint)
            }
            CompanionMood.CONFIRM -> {
                auraRingPaint.color = colAmberGlow
                canvas.drawCircle(cx, cy, r * 1.38f, auraRingPaint)
            }
            CompanionMood.CHARGING -> {
                auraRingPaint.color = colGreenGlow
                canvas.drawCircle(cx, cy, r * 1.36f, auraRingPaint)
            }
            CompanionMood.SINGING -> {
                auraRingPaint.color = colPinkGlow
                val wave = r * (1.28f + smoothVoiceLevel * 0.25f)
                canvas.drawCircle(cx, cy + bobY * 0.3f, wave, auraRingPaint)
            }
            else -> {}
        }

        canvas.save()
        canvas.translate(cx + shiftX, cy + bobY)
        canvas.rotate(rotDeg)
        canvas.scale(if (facingLeft) -scaleX else scaleX, scaleY)

        // 1. Wagging Tail (CAT skin only)
        if (skin == CompanionSkin.CAT) {
            val tailWag = sin(clockSec * (if (mood == CompanionMood.DANCING || mood == CompanionMood.PETTED) 9.5f else 3.2f) + earWobble)
            tailPath.reset()
            tailPath.moveTo(r * 0.58f, r * 0.56f)
            tailPath.quadTo(r * 1.05f, r * (0.48f - tailWag * 0.16f), r * 0.94f, r * (0.04f + tailWag * 0.12f))
            canvas.drawPath(tailPath, tailOutlinePaint)
            canvas.drawPath(tailPath, tailPaint)
        }

        // 2. Fluttering Skydive Scarf tail (CAT & PILOT skins)
        if (skin != CompanionSkin.BOT) {
            val flutter = sin(clockSec * 8.5f + earWobble * 2f) * 3.5f * d
            scarfTailPath.reset()
            scarfTailPath.moveTo(-r * 0.45f, r * 0.46f)
            scarfTailPath.quadTo(-r * 0.95f, r * 0.50f + flutter, -r * 1.06f, r * 0.72f + flutter * 0.7f)
            scarfTailPath.lineTo(-r * 0.74f, r * 0.80f + flutter * 0.5f)
            scarfTailPath.quadTo(-r * 0.65f, r * 0.58f, -r * 0.32f, r * 0.55f)
            scarfTailPath.close()
            canvas.drawPath(scarfTailPath, scarfPaint)
            canvas.drawPath(scarfTailPath, outlinePaint)
        }

        // 3. Cute Body (compact chibi proportions)
        furPaint.color = when (skin) {
            CompanionSkin.CAT -> colFurCat
            CompanionSkin.PILOT -> colPilotSuit
            CompanionSkin.BOT -> colBotBody
        }
        furShadePaint.color = when (skin) {
            CompanionSkin.CAT -> colFurCatShade
            CompanionSkin.PILOT -> colTeal
            CompanionSkin.BOT -> colBotShade
        }
        tmpRect.set(-r * 0.66f, r * 0.18f, r * 0.66f, r * 0.96f)
        canvas.drawRoundRect(tmpRect, r * 0.42f, r * 0.42f, furPaint)
        canvas.drawRoundRect(tmpRect, r * 0.42f, r * 0.42f, outlinePaint)

        // Soft tummy / chest badge
        tmpRect.set(-r * 0.34f, r * 0.46f, r * 0.34f, r * 0.86f)
        canvas.drawOval(tmpRect, furShadePaint)

        // 4. Ears (CAT) or Antenna (BOT)
        if (skin == CompanionSkin.CAT) {
            drawEar(canvas, -r * 0.62f, -r * 0.34f, -0.35f + earWobble * 0.25f, r)
            drawEar(canvas, r * 0.62f, -r * 0.34f, 0.35f + earWobble * 0.25f, r, mirror = true)
        } else if (skin == CompanionSkin.BOT) {
            val antTipX = earWobble * 8f * d
            canvas.drawLine(0f, -r * 0.72f, antTipX, -r * 1.12f, outlinePaint)
            canvas.drawCircle(antTipX, -r * 1.14f, r * 0.15f, goggleLensPaint)
            canvas.drawCircle(antTipX, -r * 1.14f, r * 0.15f, outlinePaint)
        }

        // 5. Head
        furPaint.color = when (skin) {
            CompanionSkin.CAT -> colFurCat
            CompanionSkin.PILOT -> colPilotHead
            CompanionSkin.BOT -> colPilotSuit
        }
        tmpRect.set(-r * 0.88f, -r * 0.76f, r * 0.88f, r * 0.56f)
        if (skin == CompanionSkin.BOT) {
            canvas.drawRoundRect(tmpRect, r * 0.42f, r * 0.42f, furPaint)
            canvas.drawRoundRect(tmpRect, r * 0.42f, r * 0.42f, outlinePaint)
            // Glowing visor screen face
            tmpRect.inset(r * 0.16f, r * 0.22f)
            canvas.drawRoundRect(tmpRect, r * 0.26f, r * 0.26f, goggleFramePaint)
        } else {
            canvas.drawOval(tmpRect, furPaint)
            canvas.drawOval(tmpRect, outlinePaint)
        }

        // 6. Teal Skydive Scarf Collar (or Bot Chest Strip)
        tmpRect.set(-r * 0.62f, r * 0.34f, r * 0.62f, r * 0.60f)
        canvas.drawRoundRect(tmpRect, r * 0.15f, r * 0.15f, scarfPaint)
        canvas.drawRoundRect(tmpRect, r * 0.15f, r * 0.15f, outlinePaint)
        canvas.drawLine(-r * 0.36f, r * 0.47f, r * 0.36f, r * 0.47f, scarfAccentPaint)

        // 7. Helmet / Skydive Goggles (or Night Sleep Cap after 11 PM)
        if (skin == CompanionSkin.PILOT) {
            // Aviator helmet dome
            tmpRect.set(-r * 0.90f, -r * 0.84f, r * 0.90f, r * 0.02f)
            canvas.drawArc(tmpRect, 180f, 180f, true, goggleFramePaint)
            canvas.drawArc(tmpRect, 180f, 180f, false, outlinePaint)
        }
        if (skin != CompanionSkin.BOT) {
            drawSkydiveGoggles(canvas, r)
        }
        if (nightCap && mood == CompanionMood.SLEEPING) {
            tmpPath.reset()
            tmpPath.moveTo(-r * 0.66f, -r * 0.46f)
            tmpPath.quadTo(0f, -r * 1.48f, r * 0.82f, -r * 0.82f)
            tmpPath.lineTo(r * 0.66f, -r * 0.46f)
            tmpPath.close()
            scarfPaint.color = colNightCap
            canvas.drawPath(tmpPath, scarfPaint)
            canvas.drawPath(tmpPath, outlinePaint)
            scarfPaint.color = colTeal
            eyeSparklePaint.color = colYellow
            canvas.drawCircle(r * 0.84f, -r * 0.80f, r * 0.16f, eyeSparklePaint)
            eyeSparklePaint.color = Color.WHITE
        }

        // 8. Cheek Blush
        canvas.drawOval(-r * 0.64f, r * 0.01f, -r * 0.36f, r * 0.19f, blushPaint)
        canvas.drawOval(r * 0.36f, r * 0.01f, r * 0.64f, r * 0.19f, blushPaint)

        // 9. Expressive Eyes (bright cyan on BOT skin!)
        val oldEyeColor = eyePaint.color
        val oldArcColor = eyeArcPaint.color
        if (skin == CompanionSkin.BOT) {
            eyePaint.color = colCyan
            eyeArcPaint.color = colCyan
        }
        drawEyes(canvas, r)
        eyePaint.color = oldEyeColor
        eyeArcPaint.color = oldArcColor

        // 10. Nose & Whiskers (CAT skin)
        if (skin == CompanionSkin.CAT) {
            tmpPath.reset()
            tmpPath.moveTo(0f, r * 0.06f)
            tmpPath.lineTo(-r * 0.10f, -r * 0.03f)
            tmpPath.lineTo(r * 0.10f, -r * 0.03f)
            tmpPath.close()
            canvas.drawPath(tmpPath, nosePaint)

            canvas.drawLine(-r * 0.52f, r * 0.03f, -r * 0.90f, -r * 0.03f, whiskerPaint)
            canvas.drawLine(-r * 0.52f, r * 0.12f, -r * 0.88f, r * 0.15f, whiskerPaint)
            canvas.drawLine(r * 0.52f, r * 0.03f, r * 0.90f, -r * 0.03f, whiskerPaint)
            canvas.drawLine(r * 0.52f, r * 0.12f, r * 0.88f, r * 0.15f, whiskerPaint)
        }

        // 11. RMS Lip-Sync Mouth
        val oldMouthColor = mouthPaint.color
        if (skin == CompanionSkin.BOT) mouthPaint.color = colCyan
        drawMouth(canvas, r)
        mouthPaint.color = oldMouthColor

        // 12. Little waving paws during Dance / Pet / Confirm
        furPaint.color = when (skin) {
            CompanionSkin.CAT -> colFurCat
            CompanionSkin.PILOT -> colPilotSuit
            CompanionSkin.BOT -> colMint
        }
        val pawLift = if (mood == CompanionMood.DANCING || mood == CompanionMood.PETTED)
            -abs(sin(clockSec * 9f)) * r * 0.28f else 0f
        canvas.drawCircle(-r * 0.44f, r * 0.72f + pawLift, r * 0.16f, furPaint)
        canvas.drawCircle(-r * 0.44f, r * 0.72f + pawLift, r * 0.16f, outlinePaint)
        canvas.drawCircle(r * 0.44f, r * 0.72f - pawLift * 0.6f, r * 0.16f, furPaint)
        canvas.drawCircle(r * 0.44f, r * 0.72f - pawLift * 0.6f, r * 0.16f, outlinePaint)

        canvas.restore()

        // 13. Floating Mood FX (hearts, notes, Zzz, sparkles, ?)
        drawMoodFx(canvas, cx, cy, r)
    }

    private fun drawEar(canvas: Canvas, x: Float, y: Float, tiltRad: Float, r: Float, mirror: Boolean = false) {
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate((tiltRad * 180f / PI).toFloat())
        val dir = if (mirror) 1f else -1f
        tmpPath.reset()
        tmpPath.moveTo(0f, r * 0.18f)
        tmpPath.quadTo(dir * r * 0.04f, -r * 0.68f, -dir * r * 0.42f, -r * 0.12f)
        tmpPath.close()
        canvas.drawPath(tmpPath, furPaint)
        canvas.drawPath(tmpPath, outlinePaint)

        tmpPath.reset()
        tmpPath.moveTo(-dir * r * 0.06f, r * 0.05f)
        tmpPath.quadTo(-dir * r * 0.05f, -r * 0.36f, -dir * r * 0.27f, -r * 0.08f)
        tmpPath.close()
        canvas.drawPath(tmpPath, earInnerPaint)
        canvas.restore()
    }

    private fun drawSkydiveGoggles(canvas: Canvas, r: Float) {
        // Strap
        canvas.drawLine(-r * 0.76f, -r * 0.50f, r * 0.76f, -r * 0.50f, goggleFramePaint)
        // Left lens
        tmpRect.set(-r * 0.54f, -r * 0.74f, -r * 0.06f, -r * 0.36f)
        canvas.drawRoundRect(tmpRect, r * 0.16f, r * 0.16f, goggleFramePaint)
        tmpRect.inset(2.2f * d, 2.2f * d)
        canvas.drawRoundRect(tmpRect, r * 0.13f, r * 0.13f, goggleLensPaint)
        canvas.drawLine(-r * 0.42f, -r * 0.62f, -r * 0.28f, -r * 0.48f, goggleGlintPaint)
        // Right lens
        tmpRect.set(r * 0.06f, -r * 0.74f, r * 0.54f, -r * 0.36f)
        canvas.drawRoundRect(tmpRect, r * 0.16f, r * 0.16f, goggleFramePaint)
        tmpRect.inset(2.2f * d, 2.2f * d)
        canvas.drawRoundRect(tmpRect, r * 0.13f, r * 0.13f, goggleLensPaint)
        canvas.drawLine(r * 0.18f, -r * 0.62f, r * 0.32f, -r * 0.48f, goggleGlintPaint)
    }

    private fun drawEyes(canvas: Canvas, r: Float) {
        val eyeY = -r * 0.08f
        val eyeX = r * 0.34f
        val blinkClosed = blinkActive && blinkProgress in 0.22f..0.78f
        when {
            mood == CompanionMood.SLEEPING || blinkClosed -> {
                tmpRect.set(-eyeX - r * 0.14f, eyeY - r * 0.06f, -eyeX + r * 0.14f, eyeY + r * 0.10f)
                canvas.drawArc(tmpRect, 15f, 150f, false, eyeArcPaint)
                tmpRect.set(eyeX - r * 0.14f, eyeY - r * 0.06f, eyeX + r * 0.14f, eyeY + r * 0.10f)
                canvas.drawArc(tmpRect, 15f, 150f, false, eyeArcPaint)
            }
            mood == CompanionMood.PETTED || mood == CompanionMood.DANCING ||
                mood == CompanionMood.SINGING || mood == CompanionMood.DONE -> {
                // Happy ^ ^ eyes
                tmpRect.set(-eyeX - r * 0.14f, eyeY - r * 0.10f, -eyeX + r * 0.14f, eyeY + r * 0.12f)
                canvas.drawArc(tmpRect, 195f, 150f, false, eyeArcPaint)
                tmpRect.set(eyeX - r * 0.14f, eyeY - r * 0.10f, eyeX + r * 0.14f, eyeY + r * 0.12f)
                canvas.drawArc(tmpRect, 195f, 150f, false, eyeArcPaint)
            }
            else -> {
                val eyeR = if (mood == CompanionMood.LISTENING || mood == CompanionMood.CONFIRM) r * 0.155f else r * 0.135f
                canvas.drawCircle(-eyeX, eyeY, eyeR, eyePaint)
                canvas.drawCircle(eyeX, eyeY, eyeR, eyePaint)
                // Bright anime sparkle catch-lights
                canvas.drawCircle(-eyeX - eyeR * 0.30f, eyeY - eyeR * 0.32f, eyeR * 0.36f, eyeSparklePaint)
                canvas.drawCircle(eyeX - eyeR * 0.30f, eyeY - eyeR * 0.32f, eyeR * 0.36f, eyeSparklePaint)
            }
        }
    }

    private fun drawMouth(canvas: Canvas, r: Float) {
        val my = r * 0.15f
        val open = if (mood == CompanionMood.SINGING || mood == CompanionMood.SPEAKING) {
            smoothVoiceLevel.coerceIn(0f, 1f)
        } else 0f
        if (open > 0.16f) {
            val mw = r * (0.14f + open * 0.08f)
            val mh = r * (0.10f + open * 0.18f)
            tmpRect.set(-mw, my - mh * 0.35f, mw, my + mh * 0.75f)
            canvas.drawOval(tmpRect, mouthFillPaint)
            canvas.drawOval(tmpRect, mouthPaint)
        } else {
            // Classic cute :3 cat smile
            tmpRect.set(-r * 0.19f, my - r * 0.08f, 0f, my + r * 0.08f)
            canvas.drawArc(tmpRect, 10f, 160f, false, mouthPaint)
            tmpRect.set(0f, my - r * 0.08f, r * 0.19f, my + r * 0.08f)
            canvas.drawArc(tmpRect, 10f, 160f, false, mouthPaint)
        }
    }

    private fun drawMoodFx(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        when (mood) {
            CompanionMood.PETTED -> {
                val lift = (clockSec * 24f) % 18f
                heartPaint.alpha = ((1f - lift / 18f) * 255).toInt().coerceIn(0, 255)
                fxTextPaint.color = colRose
                fxTextPaint.alpha = heartPaint.alpha
                canvas.drawText("♥", cx + r * 0.78f, cy - r * 0.65f - lift * d * 0.5f, fxTextPaint)
                canvas.drawText("♥", cx - r * 0.85f, cy - r * 0.45f - lift * d * 0.35f, fxTextPaint)
            }
            CompanionMood.SINGING -> {
                val rise = (clockSec * 20f) % 18f
                fxTextPaint.color = colCyan
                fxTextPaint.alpha = 235
                canvas.drawText("♪", cx + r * 0.85f, cy - r * 0.55f - rise * d * 0.5f, fxTextPaint)
                fxTextPaint.color = colPink
                canvas.drawText("♫", cx - r * 0.86f, cy - r * 0.72f - ((rise + 9f) % 18f) * d * 0.4f, fxTextPaint)
            }
            CompanionMood.SLEEPING -> {
                fxTextPaint.color = colSoftCyan
                fxTextPaint.alpha = 210
                canvas.drawText("Zzz", cx + r * 0.78f, cy - r * 0.76f, fxTextPaint)
            }
            CompanionMood.CHARGING -> {
                fxTextPaint.color = colGreen
                fxTextPaint.alpha = 240
                canvas.drawText("⚡", cx + r * 0.80f, cy - r * 0.70f, fxTextPaint)
            }
            CompanionMood.CONFIRM -> {
                fxTextPaint.color = colAmber
                fxTextPaint.alpha = 255
                canvas.drawText("?", cx + r * 0.82f, cy - r * 0.68f, fxTextPaint)
            }
            CompanionMood.DRAWING -> {
                fxTextPaint.color = colMint
                fxTextPaint.alpha = 245
                canvas.drawText("✨", cx + r * 0.82f, cy - r * 0.68f, fxTextPaint)
            }
            CompanionMood.DONE -> {
                fxTextPaint.color = colGreen
                fxTextPaint.alpha = 245
                canvas.drawText("✦", cx + r * 0.80f, cy - r * 0.68f, fxTextPaint)
            }
            else -> {}
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
