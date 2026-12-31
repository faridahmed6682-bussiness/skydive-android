package com.farid.divepilot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.view.Choreographer
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * Click-through full-screen Stage Art layer powered by PathMeasure progressive
 * stroke reveal, glowing sparkle pen nib, micro-particle burst, and soft fade-out.
 * Runs Choreographer only while an artwork is animating (0% idle CPU).
 */
class StageArtView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density.coerceAtLeast(1f)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 11f * d
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.8f * d
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val nibGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val nibCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = Color.WHITE
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val captionBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0B1628"); style = Paint.Style.FILL
    }
    private val captionBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f * d
    }

    private data class Sparkle(
        var x: Float, var y: Float,
        var vx: Float, var vy: Float,
        var life: Float, var maxLife: Float,
        var size: Float, var color: Int
    )

    private val sourcePaths = ArrayList<Path>(CompanionArtGenerator.MAX_STROKES)
    private val pathLengths = ArrayList<Float>(CompanionArtGenerator.MAX_STROKES)
    private val drawPath = Path()
    private val measure = PathMeasure()
    private val tipPos = FloatArray(2)
    private val sparkles = ArrayList<Sparkle>(48)
    private val sparklePool = ArrayList<Sparkle>(48)

    private fun spawnSparkle(
        x: Float,
        y: Float,
        vx: Float,
        vy: Float,
        maxLife: Float,
        size: Float,
        color: Int
    ) {
        val reused = if (sparklePool.isNotEmpty()) sparklePool.removeAt(sparklePool.lastIndex) else null
        if (reused != null) {
            reused.x = x
            reused.y = y
            reused.vx = vx
            reused.vy = vy
            reused.life = 0f
            reused.maxLife = maxLife
            reused.size = size
            reused.color = color
            sparkles.add(reused)
        } else {
            sparkles.add(Sparkle(x, y, vx, vy, 0f, maxLife, size, color))
        }
    }

    private var strokePointsList: List<List<Int>> = emptyList()
    private var primaryColor = Color.parseColor("#FFFB7185")
    private var captionText = ""
    private var isTextOnlyArt = false
    private var totalLength = 0f
    private var drawDurationSec = 1.55f
    private var totalDurationSec = 4.0f
    private var elapsedSec = 0f
    private var lastNanos = 0L
    private var running = false
    private var builtForW = 0
    private var builtForH = 0
    private var onCompleteCallback: (() -> Unit)? = null
    private var activeFestive: FestiveKind? = null
    private var activeChase: ChaseKind? = null
    private var chaseCallback: ((Float, Float) -> Unit)? = null
    private var chaseX = 0f
    private var chaseY = 0f
    private val rainPalette = intArrayOf(
        Color.parseColor("#FFFDE047"),
        Color.parseColor("#FF22D3EE"),
        Color.parseColor("#FFF472B6"),
        Color.parseColor("#FF34D399")
    )
    private val petalPalette = intArrayOf(
        Color.parseColor("#FFFB7185"),
        Color.parseColor("#FFF472B6"),
        Color.parseColor("#FFFDA4AF"),
        Color.parseColor("#FFFECDD3")
    )
    private val colLaserGlow = 0xFFEF4444.toInt()
    private val colLaserCore = 0xFFFEE2E2.toInt()
    private val colWingCyan = 0xFF22D3EE.toInt()
    private val colWingPink = 0xFFF472B6.toInt()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastNanos == 0L) 0.016f
            else ((frameTimeNanos - lastNanos) / 1_000_000_000f).coerceIn(0.004f, 0.032f)
            lastNanos = frameTimeNanos
            elapsedSec += dt

            // Festive falling particles (Sparkle Rain / Petal Shower)
            val fest = activeFestive
            if (fest != null && width > 0 && sparkles.size < 42 && elapsedSec < totalDurationSec - 0.9f) {
                val palette = if (fest == FestiveKind.PETAL_SHOWER) petalPalette else rainPalette
                val xSpawn = ((elapsedSec * 1337f + sparkles.size * 97f) % width.toFloat())
                spawnSparkle(
                    x = xSpawn,
                    y = -12f * d,
                    vx = sin(elapsedSec * 4.5f + sparkles.size) * 28f * d,
                    vy = (if (fest == FestiveKind.PETAL_SHOWER) 95f else 155f) * d,
                    maxLife = 2.6f,
                    size = (if (fest == FestiveKind.PETAL_SHOWER) 6.5f else 4.2f) * d,
                    color = palette[sparkles.size % palette.size]
                )
            }

            // Interactive Laser Dot / Butterfly Chase path
            if (activeChase != null && width > 0 && height > 0) {
                val t = elapsedSec
                chaseX = width * (0.5f + 0.36f * sin(t * 2.1f))
                chaseY = height * (0.46f + 0.25f * sin(t * 3.1f + 0.7f))
                chaseCallback?.invoke(chaseX, chaseY)
            }

            // Advance fading sparkles.
            var i = sparkles.size - 1
            while (i >= 0) {
                val s = sparkles[i]
                s.life += dt
                if (s.life >= s.maxLife) {
                    sparkles.removeAt(i)
                    if (sparklePool.size < 48) sparklePool.add(s)
                } else {
                    s.x += s.vx * dt
                    s.y += s.vy * dt
                    if (activeFestive == null) s.vy += 40f * d * dt
                }
                i--
            }

            invalidate()
            if (elapsedSec >= totalDurationSec) {
                running = false
                lastNanos = 0L
                val cb = onCompleteCallback
                onCompleteCallback = null
                cb?.invoke()
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    fun startArtwork(
        strokes: List<List<Int>>,
        color: Int,
        caption: String,
        textOnly: Boolean,
        durationMs: Long,
        onComplete: () -> Unit
    ) {
        stop()
        strokePointsList = strokes.take(CompanionArtGenerator.MAX_STROKES)
        primaryColor = color
        captionText = SecretMasker.maskShort(caption, 28)
        isTextOnlyArt = textOnly
        val safeDur = durationMs.coerceIn(1800L, 6000L)
        totalDurationSec = safeDur / 1000f
        drawDurationSec = if (textOnly) 0.7f else (totalDurationSec * 0.44f).coerceIn(0.95f, 2.0f)
        elapsedSec = 0f
        builtForW = 0
        builtForH = 0
        sparkles.clear()
        onCompleteCallback = onComplete
        running = true
        lastNanos = 0L
        if (isAttachedToWindow) {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
        invalidate()
    }

    fun spawnAmbientNotes(cx: Float, cy: Float, color: Int) {
        val count = 8
        for (i in 0 until count) {
            if (sparkles.size >= 48) break
            val angle = (i.toDouble() / count) * Math.PI * 2.0
            val speed = (36f + (i % 3) * 18f) * d
            sparkles.add(
                Sparkle(
                    x = cx,
                    y = cy,
                    vx = (cos(angle) * speed).toFloat(),
                    vy = (sin(angle) * speed - 35f * d).toFloat(),
                    life = 0f,
                    maxLife = 0.85f + (i % 2) * 0.2f,
                    size = (3.2f + (i % 3) * 1.1f) * d,
                    color = color
                )
            )
        }
        if (!running && isAttachedToWindow) {
            running = true
            totalDurationSec = 1.2f
            elapsedSec = 0f
            lastNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun startFestiveRain(kind: FestiveKind, durationMs: Long, onComplete: () -> Unit) {
        stop()
        activeFestive = kind
        isTextOnlyArt = false
        strokePointsList = emptyList()
        captionText = ""
        totalDurationSec = durationMs.coerceIn(2500L, 6500L) / 1000f
        elapsedSec = 0f
        onCompleteCallback = onComplete
        running = true
        lastNanos = 0L
        if (isAttachedToWindow) Choreographer.getInstance().postFrameCallback(frameCallback)
        invalidate()
    }

    fun startChaseTarget(
        kind: ChaseKind,
        durationMs: Long,
        onTargetPos: (Float, Float) -> Unit,
        onComplete: () -> Unit
    ) {
        stop()
        activeChase = kind
        chaseCallback = onTargetPos
        isTextOnlyArt = false
        strokePointsList = emptyList()
        captionText = ""
        totalDurationSec = durationMs.coerceIn(3000L, 8000L) / 1000f
        elapsedSec = 0f
        onCompleteCallback = onComplete
        running = true
        lastNanos = 0L
        if (isAttachedToWindow) Choreographer.getInstance().postFrameCallback(frameCallback)
        invalidate()
    }

    fun stop() {
        running = false
        lastNanos = 0L
        activeFestive = null
        activeChase = null
        chaseCallback = null
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        sparkles.clear()
        sourcePaths.clear()
        pathLengths.clear()
        onCompleteCallback = null
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running) {
            lastNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun ensurePaths(w: Int, h: Int) {
        if (builtForW == w && builtForH == h) return
        builtForW = w
        builtForH = h
        sourcePaths.clear()
        pathLengths.clear()
        totalLength = 0f
        for (pts in strokePointsList) {
            if (pts.size < 4 || pts.size % 2 != 0) continue
            val p = Path()
            fun px(i: Int) = pts[i] * w / 1000f
            fun py(i: Int) = pts[i + 1] * h / 1000f
            p.moveTo(px(0), py(0))
            var i = 2
            while (i + 3 < pts.size) {
                val mx = (px(i) + px(i + 2)) / 2f
                val my = (py(i) + py(i + 2)) / 2f
                p.quadTo(px(i), py(i), mx, my)
                i += 2
            }
            p.lineTo(px(pts.size - 2), py(pts.size - 2))
            measure.setPath(p, false)
            val len = measure.length
            if (len > 2f) {
                sourcePaths.add(p)
                pathLengths.add(len)
                totalLength += len
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val fadeAlpha = when {
            elapsedSec > totalDurationSec - 0.65f ->
                ((totalDurationSec - elapsedSec) / 0.65f).coerceIn(0f, 1f)
            else -> 1f
        }
        val a255 = (fadeAlpha * 255).toInt().coerceIn(0, 255)

        if (isTextOnlyArt && captionText.isNotBlank()) {
            val reveal = (elapsedSec / drawDurationSec).coerceIn(0f, 1f)
            var visibleLen = (captionText.length * reveal).toInt().coerceIn(1, captionText.length)
            if (visibleLen < captionText.length && Character.isLowSurrogate(captionText[visibleLen])) {
                visibleLen++
            }
            val shown = captionText.substring(0, visibleLen)
            captionPaint.textSize = 30f * d
            val tw = captionPaint.measureText(captionText)
            val padH = 22f * d
            val padV = 16f * d
            val cx = w * 0.5f
            val cy = h * 0.44f
            val rectL = (cx - tw / 2f - padH).coerceAtLeast(16f * d)
            val rectR = (cx + tw / 2f + padH).coerceAtMost(w - 16f * d)
            val rectT = cy - captionPaint.textSize - padV * 0.6f
            val rectB = cy + padV
            captionBgPaint.alpha = (fadeAlpha * 210).toInt()
            captionBorderPaint.color = primaryColor
            captionBorderPaint.alpha = a255
            captionPaint.color = Color.WHITE
            captionPaint.alpha = a255
            canvas.drawRoundRect(rectL, rectT, rectR, rectB, 24f * d, 24f * d, captionBgPaint)
            canvas.drawRoundRect(rectL, rectT, rectR, rectB, 24f * d, 24f * d, captionBorderPaint)
            canvas.drawText(shown, cx, cy, captionPaint)
        } else if (strokePointsList.isNotEmpty()) {
            ensurePaths(w, h)
            val progress = (elapsedSec / drawDurationSec).coerceIn(0f, 1f)
            var remaining = totalLength * progress

            glowPaint.color = primaryColor
            glowPaint.alpha = (fadeAlpha * 98).toInt()
            inkPaint.color = primaryColor
            inkPaint.alpha = a255

            var tipDrawn = false
            for (idx in sourcePaths.indices) {
                if (remaining <= 0f) break
                val p = sourcePaths[idx]
                val len = pathLengths[idx]
                val seg = remaining.coerceAtMost(len)
                drawPath.reset()
                measure.setPath(p, false)
                measure.getSegment(0f, seg, drawPath, true)
                canvas.drawPath(drawPath, glowPaint)
                canvas.drawPath(drawPath, inkPaint)

                if (progress < 0.995f && remaining <= len && !tipDrawn) {
                    if (measure.getPosTan(seg, tipPos, null)) {
                        tipDrawn = true
                        nibGlowPaint.color = primaryColor
                        nibGlowPaint.alpha = 190
                        canvas.drawCircle(tipPos[0], tipPos[1], 11f * d, nibGlowPaint)
                        canvas.drawCircle(tipPos[0], tipPos[1], 4.8f * d, nibCorePaint)
                        if (sparkles.size < 36) {
                            val ang = (elapsedSec * 19f)
                            spawnSparkle(
                                x = tipPos[0],
                                y = tipPos[1],
                                vx = cos(ang) * 28f * d,
                                vy = sin(ang) * 28f * d - 16f * d,
                                maxLife = 0.48f,
                                size = 3.0f * d,
                                color = primaryColor
                            )
                        }
                    }
                }
                remaining -= len
            }

            if (captionText.isNotBlank() && progress > 0.35f) {
                val capFade = (((progress - 0.35f) / 0.65f).coerceIn(0f, 1f)) * fadeAlpha
                captionPaint.textSize = 15f * d
                val tw = captionPaint.measureText(captionText)
                val cx = w * 0.5f
                val cy = h * 0.68f
                captionBgPaint.alpha = (capFade * 215).toInt()
                captionBorderPaint.color = primaryColor
                captionBorderPaint.alpha = (capFade * 220).toInt()
                captionPaint.alpha = (capFade * 255).toInt()
                canvas.drawRoundRect(cx - tw / 2f - 14f * d, cy - 20f * d, cx + tw / 2f + 14f * d, cy + 10f * d, 16f * d, 16f * d, captionBgPaint)
                canvas.drawRoundRect(cx - tw / 2f - 14f * d, cy - 20f * d, cx + tw / 2f + 14f * d, cy + 10f * d, 16f * d, 16f * d, captionBorderPaint)
                canvas.drawText(captionText, cx, cy, captionPaint)
            }
        }

        // Draw laser dot or fluttering butterfly target during chase play.
        val ch = activeChase
        if (ch != null && chaseX > 0f && chaseY > 0f) {
            if (ch == ChaseKind.LASER_DOT) {
                nibGlowPaint.color = colLaserGlow
                nibGlowPaint.alpha = (fadeAlpha * 135).toInt()
                canvas.drawCircle(chaseX, chaseY, 16f * d, nibGlowPaint)
                nibCorePaint.color = colLaserCore
                nibCorePaint.alpha = a255
                canvas.drawCircle(chaseX, chaseY, 5.5f * d, nibCorePaint)
                nibCorePaint.color = Color.WHITE
                nibCorePaint.alpha = 255
            } else {
                val flap = (0.55f + 0.45f * kotlin.math.abs(sin(elapsedSec * 14f)))
                particlePaint.color = colWingCyan
                particlePaint.alpha = a255
                canvas.drawOval(chaseX - 13f * d * flap, chaseY - 9f * d, chaseX, chaseY + 9f * d, particlePaint)
                particlePaint.color = colWingPink
                canvas.drawOval(chaseX, chaseY - 9f * d, chaseX + 13f * d * flap, chaseY + 9f * d, particlePaint)
            }
        }

        // Draw sparkles / petals / ambient particles.
        for (s in sparkles) {
            val k = (1f - s.life / s.maxLife).coerceIn(0f, 1f) * fadeAlpha
            particlePaint.color = s.color
            particlePaint.alpha = (k * 235).toInt()
            if (activeFestive == FestiveKind.PETAL_SHOWER) {
                canvas.drawOval(s.x - s.size, s.y - s.size * 0.55f, s.x + s.size, s.y + s.size * 0.55f, particlePaint)
            } else {
                canvas.drawCircle(s.x, s.y, s.size * k.coerceAtLeast(0.35f), particlePaint)
            }
        }
    }
}
