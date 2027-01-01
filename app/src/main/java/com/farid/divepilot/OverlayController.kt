package com.farid.divepilot

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** Pure JVM-testable helper to keep the floating AI reply strip visible on screen above or below the cursor bar. */
object FloatingStripPositioner {
    fun computeReplyStripY(
        screenHeightPx: Int,
        barBottomMarginPx: Int,
        barHeightPx: Int,
        stripHeightPx: Int,
        gapPx: Int,
        marginPx: Int
    ): Int {
        val maxY = (screenHeightPx - stripHeightPx - marginPx).coerceAtLeast(marginPx)
        val aboveY = barBottomMarginPx + barHeightPx + gapPx
        if (aboveY <= maxY) return aboveY.coerceAtLeast(marginPx)
        val belowY = barBottomMarginPx - stripHeightPx - gapPx
        return belowY.coerceIn(marginPx, maxY)
    }
}

/** Pure JVM-testable mouse glide timing & subtle quadratic arc helper for smooth cursor motion. */
object PointerMotion {
    fun distance(sx: Float, sy: Float, ex: Float, ey: Float): Float {
        val dx = ex - sx
        val dy = ey - sy
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    fun durationMs(distancePx: Float, density: Float): Long {
        val d = density.coerceAtLeast(1f)
        val distDp = distancePx / d
        return (150f + distDp * 0.28f).toLong().coerceIn(150L, 300L)
    }

    fun easeOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val inv = 1f - c
        return 1f - inv * inv * inv
    }

    /** Subtle perpendicular control point so glides curve naturally instead of teleporting linearly. */
    fun controlPoint(sx: Float, sy: Float, ex: Float, ey: Float, density: Float): Pair<Float, Float> {
        val dx = ex - sx
        val dy = ey - sy
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        if (dist < 1f) return sx to sy
        val maxOffset = 32f * density.coerceAtLeast(1f)
        val offset = (dist * 0.08f).coerceAtMost(maxOffset)
        val nx = -dy / dist
        val ny = dx / dist
        val sign = if (dx >= 0f) 1f else -1f
        return ((sx + ex) * 0.5f + nx * offset * sign) to ((sy + ey) * 0.5f + ny * offset * sign)
    }

    fun quadBezier(
        sx: Float, sy: Float, cx: Float, cy: Float, ex: Float, ey: Float, t: Float
    ): Pair<Float, Float> {
        val u = 1f - t.coerceIn(0f, 1f)
        val x = u * u * sx + 2f * u * t * cx + t * t * ex
        val y = u * u * sy + 2f * u * t * cy + t * t * ey
        return x to y
    }

    /**
     * Human/Skydive minimum-jerk S-curve easing (quintic Hermite 6t^5 - 15t^4 + 10t^3):
     * soft start without robotic jump, decisive mid-flight cruise, silky damped landing.
     */
    fun easeMinimumJerk(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val c3 = c * c * c
        return c3 * (c * (c * 6f - 15f) + 10f)
    }

    /**
     * Slightly asymmetric natural cubic Bézier control points:
     * gentle departure bow around 28% and crisp straight-in alignment at 74% into the target.
     */
    fun cubicControlPoints(
        sx: Float, sy: Float, ex: Float, ey: Float, density: Float
    ): Pair<Pair<Float, Float>, Pair<Float, Float>> {
        val dx = ex - sx
        val dy = ey - sy
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        if (dist < 1f) return (sx to sy) to (ex to ey)
        val d = density.coerceAtLeast(1f)
        val maxBow = 34f * d
        val bow1 = (dist * 0.11f).coerceAtMost(maxBow)
        val bow2 = (dist * 0.035f).coerceAtMost(maxBow * 0.4f)
        val nx = -dy / dist
        val ny = dx / dist
        val sign = if (dx >= 0f) 1f else -1f
        val c1 = (sx + dx * 0.28f + nx * bow1 * sign) to (sy + dy * 0.28f + ny * bow1 * sign)
        val c2 = (sx + dx * 0.74f + nx * bow2 * sign) to (sy + dy * 0.74f + ny * bow2 * sign)
        return c1 to c2
    }

    fun cubicBezier(
        sx: Float, sy: Float,
        c1x: Float, c1y: Float,
        c2x: Float, c2y: Float,
        ex: Float, ey: Float,
        t: Float
    ): Pair<Float, Float> {
        val c = t.coerceIn(0f, 1f)
        val u = 1f - c
        val u2 = u * u
        val c2 = c * c
        val w0 = u2 * u
        val w1 = 3f * u2 * c
        val w2 = 3f * u * c2
        val w3 = c2 * c
        val x = w0 * sx + w1 * c1x + w2 * c2x + w3 * ex
        val y = w0 * sy + w1 * c1y + w2 * c2y + w3 * ey
        return x to y
    }

    /** Tactile click press-and-rebound scale curve anchored at tip (1.0 -> 0.85 -> 1.04 -> 1.0). */
    fun clickScale(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return when {
            c < 0.24f -> {
                val p = c / 0.24f
                1f - 0.15f * easeOutCubic(p)
            }
            c < 0.65f -> {
                val p = (c - 0.24f) / 0.41f
                0.85f + 0.19f * easeMinimumJerk(p)
            }
            else -> {
                val p = (c - 0.65f) / 0.35f
                1.04f - 0.04f * easeOutCubic(p)
            }
        }
    }

    /**
     * Subtle dynamic banking tilt (degrees) from instantaneous step velocity during sweeps,
     * smoothly fading to 0° as the pointer lands so clicks are always dead-upright.
     */
    fun pointerTiltDeg(dxPx: Float, dyPx: Float, progress: Float, density: Float): Float {
        val d = density.coerceAtLeast(1f)
        val p = progress.coerceIn(0f, 1f)
        val settle = (1f - easeOutCubic(((p - 0.55f) / 0.45f).coerceIn(0f, 1f)))
        val normVx = (dxPx / d) / 14f
        val verticalFactor = (kotlin.math.abs(dyPx) / (kotlin.math.abs(dxPx) + kotlin.math.abs(dyPx) + 1f))
        val raw = normVx * (4.5f - verticalFactor * 1.4f) * settle
        return raw.coerceIn(-6f, 6f)
    }

    /** Calm micro-sway angle while hovering in ambient thinking mode. */
    fun ambientTiltDeg(elapsedMs: Long): Float {
        val t = (elapsedMs.coerceAtLeast(0L) % 60_000L) / 1000.0
        return (kotlin.math.sin(t * 2.1) * 2.2).toFloat().coerceIn(-3f, 3f)
    }

    /** Crisp glide timing tailored for minimal latency while keeping motion smooth and complete. */
    fun adaptiveDurationMs(distancePx: Float, density: Float, fastPath: Boolean = false): Long {
        if (distancePx <= 4f) return 0L
        val d = density.coerceAtLeast(1f)
        val distDp = distancePx / d
        return if (fastPath) {
            (48f + distDp * 0.14f).toLong().coerceIn(48L, 95L)
        } else {
            (85f + distDp * 0.18f).toLong().coerceIn(85L, 145L)
        }
    }

    /** Subtracts work overlapped with the glide (e.g. screenSnapshot) so adding smooth motion adds minimal/zero delay. */
    fun remainingWaitMs(glideMs: Long, elapsedOverlapMs: Long, fastPath: Boolean = false): Long {
        if (glideMs <= 0L) return 0L
        val cap = if (fastPath) 90L else 135L
        return (glideMs.coerceAtMost(cap) - elapsedOverlapMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    /** Gentle figure-8 hover offset shown only while planning/thinking (runs in parallel, 0ms added delay). */
    fun ambientOffset(elapsedMs: Long, density: Float): Pair<Float, Float> {
        val d = density.coerceAtLeast(1f)
        val t = (elapsedMs.coerceAtLeast(0L) % 60_000L) / 1000.0
        val rx = 14f * d
        val ry = 8.5f * d
        return (kotlin.math.sin(t * 2.4) * rx).toFloat() to (kotlin.math.sin(t * 4.8) * ry).toFloat()
    }

    /** Soft breathing pulse (0..1) indicating cursor is waiting and NOT ready to click yet. */
    fun ambientPulse(elapsedMs: Long): Float {
        val t = (elapsedMs.coerceAtLeast(0L) % 60_000L) / 1000.0
        return ((kotlin.math.sin(t * 5.2) + 1.0) * 0.5).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Click-ready drift guard:
     * Abort immediately if stopped or if the app switched mid-glide; if a background UI event
     * fired (e.g. video timer tick), only abort when the pixel under cursor actually changed
     * into a different target (unexpected popup/scroll).
     */
    fun shouldAbortBeforeClick(
        startSeq: Long,
        currentSeq: Long,
        stopRequested: Boolean,
        packageChanged: Boolean = false,
        targetCollision: Boolean = true
    ): Boolean {
        if (stopRequested || packageChanged) return true
        if (startSeq <= 0L || currentSeq == startSeq) return false
        return targetCollision
    }
}

/**
 * Floating bubble (drag, tap = talk, long-press = STOP), slim interactive
 * status pill with inline STOP, target annotation ring, and styled approval card.
 */
class OverlayController(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var bubble: TextView? = null
    private var statusPill: LinearLayout? = null
    private var statusText: TextView? = null
    private var statusStopBtn: TextView? = null
    private var marker: View? = null
    private var pointer: PointerView? = null
    private var pointerAnimator: ValueAnimator? = null
    private var thinkingAnimator: ValueAnimator? = null
    private var pointerX = -1
    private var pointerY = -1
    @Volatile private var livePointerX = -1f
    @Volatile private var livePointerY = -1f
    private var pointerThinking = false
    private var approvalCard: LinearLayout? = null
    private var takeoverCard: LinearLayout? = null
    private var debugOverlayView: DebugElementsView? = null
    private var annotationOverlayView: AnnotationOverlayView? = null
    private var annotationClearRunnable: Runnable? = null
    private var cursorBar: LinearLayout? = null
    private var cursorBarParams: WindowManager.LayoutParams? = null
    private var floatingReplyStrip: android.widget.HorizontalScrollView? = null
    private var backgroundStopView: TextView? = null
    private val topPipOverlay = TopPipOverlay(context)
    private val appSettings = Settings(context.applicationContext)

    // Critically-damped spring cursor state with velocity carry-over (Choreographer-driven).
    private val springState = SpringCursorState()
    private var springTargetX = 0f
    private var springTargetY = 0f
    private var springStiffness = 380f
    private var springClickOnArrive = false
    private var springLastNanos = 0L
    private var springRunning = false
    private var edgeParkRunnable: Runnable? = null
    private var targetLockClearRunnable: Runnable? = null
    private var activePointerMode = PointerMode.ARROW

    private val springCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!springRunning) return
            val view = pointer
            if (view == null) {
                springRunning = false
                return
            }
            val dtSec = if (springLastNanos == 0L) 0.016f
            else ((frameTimeNanos - springLastNanos) / 1_000_000_000f).coerceIn(0.004f, 0.032f)
            springLastNanos = frameTimeNanos
            val settled = springState.step(
                targetX = springTargetX,
                targetY = springTargetY,
                dtSec = dtSec,
                stiffness = springStiffness
            )
            val density = context.resources.displayMetrics.density
            val tilt = PointerSpringPhysics.velocityTiltDeg(springState.vx, springState.vy, density)
            livePointerX = springState.x
            livePointerY = springState.y
            view.pushTrailPoint(springState.x, springState.y)
            view.setCursor(springState.x, springState.y, tiltDeg = if (settled) 0f else tilt, progress = 1f)
            if (settled) {
                springRunning = false
                view.setDragging(false)
                view.fadeOutTrail(160L)
                pointerX = springTargetX.toInt()
                pointerY = springTargetY.toInt()
                if (springClickOnArrive) {
                    springClickOnArrive = false
                    performPointerHaptic(view)
                    view.ripple(springTargetX, springTargetY)
                }
                scheduleEdgePark()
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    var onBubbleTap: (() -> Unit)? = null
    var onStop: (() -> Unit)? = null
        set(value) {
            field = value
            topPipOverlay.onStop = value
        }
    var onVoiceToggle: (() -> Unit)? = null
        set(value) {
            field = value
            topPipOverlay.onVoiceToggle = value
        }
    var onQuickCommand: ((String) -> Unit)? = null
        set(value) {
            field = value
            topPipOverlay.onQuickCommand = value
        }
    var onTopPipClosed: (() -> Unit)? = null
        set(value) {
            field = value
            topPipOverlay.onCloseTopBar = value
        }
    var onCursorLeft: (() -> Unit)? = null
    var onCursorRight: (() -> Unit)? = null
    var onCursorBackspace: (() -> Unit)? = null
    var onCursorEnter: (() -> Unit)? = null
    var onCursorAiReply: (() -> Unit)? = null
    var onCursorAiChipSelected: ((reply: String, autoSend: Boolean, alreadyInserted: Boolean, previousInserted: String) -> Unit)? = null
    var onCursorBarClose: (() -> Unit)? = null

    private fun performPointerHaptic(view: View) {
        if (!appSettings.hapticClickEnabled) return
        try {
            view.performHapticFeedback(
                HapticFeedbackConstants.CLOCK_TICK,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
            )
        } catch (_: Exception) {}
    }

    fun showTopPipBar() = topPipOverlay.showTopBar()
    fun hideTopPipBar() = topPipOverlay.hideTopBar()
    fun openQuickCommandComposer() = topPipOverlay.showComposer()
    fun hideQuickCommandComposer() = topPipOverlay.hideComposer()
    fun updateTopPipStatus(status: String) = topPipOverlay.updateStatus(status)
    fun updateTopPipVoice(active: Boolean) = topPipOverlay.updateVoiceState(active)
    fun showAbortCountdownBlocking(label: String, durationMs: Long = 1500L): Boolean =
        topPipOverlay.showAbortCountdownBlocking(label, durationMs)

    fun setPointerMode(mode: PointerMode) {
        activePointerMode = mode
        main.post { pointer?.setPointerMode(mode) }
    }

    fun showTargetLock(
        leftPx: Int,
        topPx: Int,
        rightPx: Int,
        bottomPx: Int,
        label: String = "",
        highRisk: Boolean = false
    ) {
        main.post {
            if (!canDraw() || appSettings.stealthExecution) return@post
            val view = ensurePointer() ?: return@post
            view.refreshWindowOrigin()
            targetLockClearRunnable?.let { main.removeCallbacks(it) }
            targetLockClearRunnable = null
            val dm = context.resources.displayMetrics
            val box = PointerSpringPhysics.inflateBox(
                left = leftPx,
                top = topPx,
                right = rightPx,
                bottom = bottomPx,
                screenW = dm.widthPixels,
                screenH = dm.heightPixels,
                padPx = 4f * dm.density
            ).copy(label = SecretMasker.maskShort(label, 24), highRisk = highRisk)
            view.setTargetLock(box)
        }
    }

    fun clearTargetLock(delayMs: Long = 0L) {
        main.post {
            targetLockClearRunnable?.let { main.removeCallbacks(it) }
            if (delayMs <= 0L) {
                pointer?.setTargetLock(null)
            } else {
                val r = Runnable { pointer?.setTargetLock(null) }
                targetLockClearRunnable = r
                main.postDelayed(r, delayMs)
            }
        }
    }

    private fun cancelEdgePark() {
        edgeParkRunnable?.let { main.removeCallbacks(it) }
        edgeParkRunnable = null
    }

    private fun scheduleEdgePark(delayMs: Long = 1250L) {
        cancelEdgePark()
        if (!appSettings.smoothCursorEnabled) return
        val r = Runnable {
            val view = pointer ?: return@Runnable
            if (pointerThinking || springRunning) return@Runnable
            val dm = context.resources.displayMetrics
            val (px, py) = PointerSpringPhysics.edgeParkPosition(
                currentX = livePointerX.takeIf { it >= 0f } ?: dm.widthPixels * 0.5f,
                currentY = livePointerY.takeIf { it >= 0f } ?: dm.heightPixels * 0.5f,
                screenWidthPx = dm.widthPixels,
                screenHeightPx = dm.heightPixels,
                density = dm.density
            )
            view.setTargetLock(null)
            view.animateIdleAlpha(0.32f, 280L)
            springTargetX = px
            springTargetY = py
            springStiffness = 220f
            springClickOnArrive = false
            springLastNanos = 0L
            springRunning = true
            Choreographer.getInstance().postFrameCallback(springCallback)
        }
        edgeParkRunnable = r
        main.postDelayed(r, delayMs)
    }

    // Skyfall bubble state: explicit listening/working/speaking/confirm/
    // paused/done/error machine rendered as the bubble glyph + description.
    private val bubbleMachine = BubbleStateMachine()
    val bubbleState: BubbleState get() = bubbleMachine.state

    fun canDraw(): Boolean = AndroidSettings.canDrawOverlays(context)

    /** Drive the bubble through the Skyfall state machine (glyph + a11y label). */
    fun onBubbleEvent(event: BubbleEvent) {
        val next = bubbleMachine.onEvent(event)
        SharedCompanionBus.onAgentState(next)
        main.post {
            bubble?.text = SkyfallBubble.glyph(next)
            bubble?.contentDescription = SkyfallBubble.contentDescriptionBn(next)
        }
    }

    fun setBubbleState(state: BubbleState) {
        bubbleMachine.set(state)
        SharedCompanionBus.onAgentState(state)
        main.post {
            bubble?.text = SkyfallBubble.glyph(state)
            bubble?.contentDescription = SkyfallBubble.contentDescriptionBn(state)
        }
    }

    private fun params(w: Int, h: Int, focusable: Boolean = false): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return WindowManager.LayoutParams(
            w, h, type, flags, PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun confirmHaptic(): Int =
        if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
        else HapticFeedbackConstants.KEYBOARD_TAP

    fun showBubble() {
        if (bubble != null || !canDraw()) return
        val tv = TextView(context).apply {
            text = "🪂"
            textSize = 21f
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#0891B2"), Color.parseColor("#0D9488"))
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(2), Color.parseColor("#A5F3FC"))
            }
            elevation = dp(6).toFloat()
            text = SkyfallBubble.glyph(bubbleMachine.state)
            contentDescription = SkyfallBubble.contentDescriptionBn(bubbleMachine.state)
        }
        val p = params(dp(56), dp(56)).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12); y = dp(160)
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
            tv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onStop?.invoke()
        }
        tv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y
                    moved = false; longPressed = false
                    main.postDelayed(longPressRunnable, 550)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > dp(8)) {
                        moved = true
                        main.removeCallbacks(longPressRunnable)
                    }
                    val dm = context.resources.displayMetrics
                    p.x = (startX + dx).coerceIn(0, (dm.widthPixels - dp(56)).coerceAtLeast(0))
                    p.y = (startY + dy).coerceIn(0, (dm.heightPixels - dp(56)).coerceAtLeast(0))
                    try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed && e.action == MotionEvent.ACTION_UP) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onBubbleTap?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
        try { wm.addView(tv, p); bubble = tv } catch (_: Exception) {}
    }

    fun setBubbleVisible(visible: Boolean) {
        main.post { bubble?.visibility = if (visible) View.VISIBLE else View.INVISIBLE }
    }

    fun hideBubbleOnly() {
        main.post {
            bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            bubble = null
        }
    }

    fun hideBubble() {
        main.post {
            bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            bubble = null
        }
        topPipOverlay.releaseAll()
        hideStatus(); hideMarker(); hidePointer(); hideApproval(); hideTakeover(); hideDebugElements(); hideAnnotations(); hideCursorBar()
    }

    /** Synchronously hide floating chrome so screenshots never capture DivePilot's own UI. */
    fun prepareForCapture() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusPill?.visibility = View.INVISIBLE
            debugOverlayView?.visibility = View.INVISIBLE
            annotationOverlayView?.visibility = View.INVISIBLE
            bubble?.visibility = View.INVISIBLE
            cursorBar?.visibility = View.INVISIBLE
            floatingReplyStrip?.visibility = View.INVISIBLE
            pointer?.visibility = View.INVISIBLE
            topPipOverlay.setVisibleForCapture(false)
            SharedCompanionBus.setCaptureHidden(true)
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            statusPill?.visibility = View.INVISIBLE
            debugOverlayView?.visibility = View.INVISIBLE
            annotationOverlayView?.visibility = View.INVISIBLE
            bubble?.visibility = View.INVISIBLE
            cursorBar?.visibility = View.INVISIBLE
            floatingReplyStrip?.visibility = View.INVISIBLE
            pointer?.visibility = View.INVISIBLE
            topPipOverlay.setVisibleForCapture(false)
            SharedCompanionBus.setCaptureHidden(true)
            latch.countDown()
        }
        try { latch.await(80, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        try { Thread.sleep(24) } catch (_: InterruptedException) {}
    }

    /**
     * Hides only the annotation ink for a Live-vision frame, so the model
     * never sees its own pen stroke, without flickering the bubble/status
     * chrome that [prepareForCapture] hides for agent screenshots.
     */
    fun prepareAnnotationForCapture() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            annotationOverlayView?.visibility = View.INVISIBLE
            SharedCompanionBus.setCaptureHidden(true)
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            annotationOverlayView?.visibility = View.INVISIBLE
            SharedCompanionBus.setCaptureHidden(true)
            latch.countDown()
        }
        try { latch.await(80, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        if (annotationOverlayView != null) {
            try { Thread.sleep(24) } catch (_: InterruptedException) {}
        }
    }

    fun restoreAnnotationAfterCapture() {
        main.post {
            if (annotationOverlayView != null) {
                annotationOverlayView?.visibility = View.VISIBLE
            }
            SharedCompanionBus.setCaptureHidden(false)
        }
    }

    /** Restore floating chrome hidden by [prepareForCapture]. */
    fun restoreAfterCapture() {
        main.post {
            bubble?.visibility = View.VISIBLE
            cursorBar?.visibility = View.VISIBLE
            floatingReplyStrip?.visibility = View.VISIBLE
            debugOverlayView?.visibility = View.VISIBLE
            annotationOverlayView?.visibility = View.VISIBLE
            statusPill?.visibility = View.VISIBLE
            pointer?.visibility = View.VISIBLE
            topPipOverlay.setVisibleForCapture(true)
            SharedCompanionBus.setCaptureHidden(false)
        }
    }

    fun showStatus(text: String, showStop: Boolean = false) {
        main.post {
            if (!canDraw()) return@post
            if (statusPill == null) {
                val pill = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(2), dp(4), dp(2))
                    elevation = dp(6).toFloat()
                    background = GradientDrawable().apply {
                        cornerRadius = dp(20).toFloat()
                        setColor(Color.parseColor("#CC070D18"))
                        setStroke(dp(1), Color.parseColor("#3322D3EE"))
                    }
                }
                val label = TextView(context).apply {
                    setTextColor(Color.WHITE)
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = dp(220)
                }
                val stop = TextView(context).apply {
                    this.text = SkyfallBubble.STOP_LABEL_BN
                    setTextColor(Color.parseColor("#FB7185"))
                    textSize = 10.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    minWidth = dp(48)
                    minHeight = dp(48)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat()
                        setColor(Color.parseColor("#2AFB7185"))
                        setStroke(dp(1), Color.parseColor("#66FB7185"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                    contentDescription = "কাজ থামাও"
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onStop?.invoke()
                    }
                }
                pill.addView(label)
                pill.addView(stop)
                val p = params(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    focusable = false
                ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(4) }
                try {
                    wm.addView(pill, p)
                    statusPill = pill
                    statusText = label
                    statusStopBtn = stop
                } catch (_: Exception) {}
            }
            statusText?.text = text
            statusStopBtn?.visibility = if (showStop) View.VISIBLE else View.GONE
            statusPill?.setPadding(dp(12), dp(if (showStop) 2 else 6), dp(if (showStop) 4 else 12), dp(if (showStop) 2 else 6))
            topPipOverlay.updateStatus(text)
        }
    }

    fun hideStatus() {
        main.post {
            statusPill?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            statusPill = null
            statusText = null
            statusStopBtn = null
        }
    }

    /**
     * Always-visible bright red STOP overlay pinned to the DEFAULT (main) display while
     * Background mode executes on a secondary display — stays visible even in stealth mode
     * and during secondary-display screenshots.
     */
    fun showBackgroundStopOverlay() {
        main.post {
            if (!canDraw() || backgroundStopView != null) return@post
            val stopBtn = TextView(context).apply {
                text = "■ STOP"
                setTextColor(Color.WHITE)
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(148)
                minHeight = dp(56)
                setPadding(dp(24), dp(12), dp(24), dp(12))
                elevation = dp(12).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(28).toFloat()
                    setColor(Color.parseColor("#DC2626"))
                    setStroke(dp(2), Color.parseColor("#FECACA"))
                }
                contentDescription = "সব কাজ থামান"
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onStop?.invoke()
                }
            }
            val p = params(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                focusable = false
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(48)
            }
            var startY = 0
            var touchStartY = 0f
            var moved = false
            stopBtn.setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startY = p.y
                        touchStartY = ev.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (touchStartY - ev.rawY).toInt()
                        if (abs(dy) > dp(6)) moved = true
                        if (moved) {
                            p.y = (startY + dy).coerceAtLeast(dp(16))
                            try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) v.performClick()
                        true
                    }
                    else -> false
                }
            }
            try {
                wm.addView(stopBtn, p)
                backgroundStopView = stopBtn
            } catch (_: Exception) {}
        }
    }

    fun hideBackgroundStopOverlay() {
        main.post {
            backgroundStopView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            backgroundStopView = null
        }
    }

    /** Ring + label at the exact spot about to be tapped (annotation). */
    fun showMarker(px: Int, py: Int, label: String) {
        main.post {
            hideMarkerNow()
            if (!canDraw()) return@post
            val ring = TextView(context).apply {
                text = "◎ $label"
                setTextColor(Color.parseColor("#F59E0B"))
                textSize = 15f
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
            }
            val p = params(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (px - dp(14)).coerceAtLeast(0); y = (py - dp(14)).coerceAtLeast(0)
            }
            // Marker must never eat the tap it annotates.
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            try { wm.addView(ring, p); marker = ring } catch (e: Exception) {}
        }
    }

    private fun hideMarkerNow() {
        marker?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        marker = null
    }

    fun hideMarker() = main.post { hideMarkerNow(); hideAnnotationsNow() }

    /**
     * Pen-circles the exact spot about to be tapped (Joyride-style pen
     * annotation, clean-room): a hand-drawn ellipse stroke plus caption,
     * click-through and auto-clearing via [showAnnotation].
     */
    fun showPenMark(px: Int, py: Int, label: String) {
        val dm = context.resources.displayMetrics
        // Match AnnotationOverlayView's real-screen mapping exactly, or the
        // ellipse lands offset from the tap point (nav bar / landscape).
        val wm = context.getSystemService(WindowManager::class.java)
        val (sw, sh) = if (wm != null && Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
        } else if (wm != null) {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        } else {
            dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
        }
        val cx = (px * 1000 / sw).coerceIn(0, 1000)
        val cy = (py * 1000 / sh).coerceIn(0, 1000)
        // Ellipse radii ~46dp x ~34dp (92x68dp overall) in normalized units.
        val rx = (46f * dm.density * 1000f / sw).toInt()
        val ry = (34f * dm.density * 1000f / sh).toInt()
        val spec = LiveAnnotationSpec.parse(
            kind = "pen", x = cx, y = cy,
            // Long enough to survive an approval decision; hideAnnotations
            // and capture-hiding clear it sooner when work moves on.
            label = label, durationMs = 6000L,
            points = PenAnnotation.ellipsePoints(cx, cy, rx, ry)
        ) ?: return
        showAnnotation(spec)
    }


    /**
     * Non-blocking waiting hover shown while planning/fetching skills/LLM before a click is ready.
     * Runs entirely in parallel with background work so it adds 0ms of wall-clock latency.
     */
    fun startPointerThinking(anchorPx: Int = -1, anchorPy: Int = -1) {
        main.post {
            if (!canDraw()) return@post
            val view = ensurePointer() ?: return@post
            view.refreshWindowOrigin()
            if (pointerThinking && thinkingAnimator?.isRunning == true) return@post
            pointerAnimator?.cancel(); pointerAnimator = null
            val dm = context.resources.displayMetrics
            val baseX = when {
                anchorPx >= 0 -> anchorPx.toFloat()
                livePointerX >= 0f -> livePointerX
                pointerX >= 0 -> pointerX.toFloat()
                else -> dm.widthPixels * 0.5f
            }
            val baseY = when {
                anchorPy >= 0 -> anchorPy.toFloat()
                livePointerY >= 0f -> livePointerY
                pointerY >= 0 -> pointerY.toFloat()
                else -> dm.heightPixels * 0.44f
            }
            val density = dm.density
            val startAt = System.currentTimeMillis()
            pointerThinking = true
            thinkingAnimator?.cancel()
            view.setThinking(true, 0.5f)
            thinkingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    val elapsed = System.currentTimeMillis() - startAt
                    val (dx, dy) = PointerMotion.ambientOffset(elapsed, density)
                    val cx = (baseX + dx).coerceIn(12f * density, (dm.widthPixels - 24f * density).coerceAtLeast(12f * density))
                    val cy = (baseY + dy).coerceIn(24f * density, (dm.heightPixels - 32f * density).coerceAtLeast(24f * density))
                    livePointerX = cx
                    livePointerY = cy
                    view.setThinking(true, PointerMotion.ambientPulse(elapsed), elapsed)
                    view.setCursor(cx, cy, tiltDeg = PointerMotion.ambientTiltDeg(elapsed))
                }
                start()
            }
        }
    }

    /** Stops the ambient hover halo without hiding the cursor. */
    fun stopPointerThinking() {
        main.post {
            pointerThinking = false
            thinkingAnimator?.cancel(); thinkingAnimator = null
            pointer?.setThinking(false, 0f, 0L)
        }
    }

    /**
     * Smooth full-screen mouse-pointer cursor: glides along an asymmetric minimum-jerk
     * cubic Bézier arc from its exact live position with subtle banking tilt, tapered comet
     * ribbon trail, and zero per-frame IPC lag.
     * @return actual glide duration in ms so callers can overlap work and wait minimally.
     */
    fun animatePointer(
        px: Int,
        py: Int,
        label: String = "",
        fastPath: Boolean = false,
        isDrag: Boolean = false
    ): Long {
        val density = context.resources.displayMetrics.density
        val estStartX = if (livePointerX >= 0f) livePointerX else if (pointerX >= 0) pointerX.toFloat() else px.toFloat()
        val estStartY = if (livePointerY >= 0f) livePointerY else if (pointerY >= 0) pointerY.toFloat() else py.toFloat()
        val dist = PointerMotion.distance(estStartX, estStartY, px.toFloat(), py.toFloat())
        val glideMs = PointerMotion.adaptiveDurationMs(dist, density, fastPath = fastPath)
        main.post {
            startPointerGlideOnMain(px, py, label, fastPath, isDrag, clickOnArrive = false)
        }
        return glideMs
    }

    /** Non-blocking Skydive glide + tactile press & shockwave ripple on arrival (for Live 1-hop taps). */
    fun pointerGlideAndClick(px: Int, py: Int, fastPath: Boolean = true) {
        main.post {
            startPointerGlideOnMain(px, py, label = "", fastPath = fastPath, isDrag = false, clickOnArrive = true)
        }
    }

    private fun startPointerGlideOnMain(
        px: Int,
        py: Int,
        label: String,
        fastPath: Boolean,
        isDrag: Boolean,
        clickOnArrive: Boolean
    ) {
        if (!canDraw()) return
        val view = ensurePointer() ?: return
        val density = context.resources.displayMetrics.density
        view.refreshWindowOrigin()
        cancelEdgePark()
        view.animateIdleAlpha(1f, 110L)
        view.setPointerMode(activePointerMode)
        pointerThinking = false
        thinkingAnimator?.cancel(); thinkingAnimator = null
        view.setThinking(false, 0f, 0L)
        view.setDragging(isDrag)
        if (label.isNotBlank()) showPenMark(px, py, label)
        val startX = if (livePointerX >= 0f) livePointerX else if (pointerX >= 0) pointerX.toFloat() else px.toFloat()
        val startY = if (livePointerY >= 0f) livePointerY else if (pointerY >= 0) pointerY.toFloat() else py.toFloat()
        val actualDist = PointerMotion.distance(startX, startY, px.toFloat(), py.toFloat())
        pointerAnimator?.cancel()
        if (actualDist <= 4f || !appSettings.smoothCursorEnabled) {
            springRunning = false
            springState.x = px.toFloat(); springState.y = py.toFloat()
            springState.vx = 0f; springState.vy = 0f
            view.setCursor(px.toFloat(), py.toFloat(), tiltDeg = 0f, progress = 1f)
            view.setDragging(false)
            pointerX = px; pointerY = py
            livePointerX = px.toFloat(); livePointerY = py.toFloat()
            if (clickOnArrive) {
                performPointerHaptic(view)
                view.ripple(px.toFloat(), py.toFloat())
            }
            scheduleEdgePark()
            return
        }
        // Continuous critically-damped spring glide carrying over velocity when redirected mid-flight.
        if (!springRunning) {
            springState.x = startX
            springState.y = startY
        }
        springTargetX = px.toFloat()
        springTargetY = py.toFloat()
        springStiffness = PointerSpringPhysics.adaptiveStiffness(actualDist, density) * (if (fastPath) 1.25f else 1f)
        springClickOnArrive = clickOnArrive
        springLastNanos = 0L
        view.beginTrail(springState.x, springState.y, 260L)
        if (!springRunning) {
            springRunning = true
            Choreographer.getInstance().postFrameCallback(springCallback)
        }
        pointerX = px; pointerY = py
    }

    /** Tactile click press bounce + dual concentric shockwave ripple anchored at the exact pixel tip. */
    fun pointerClick(px: Int, py: Int) {
        main.post {
            val view = ensurePointer() ?: return@post
            view.refreshWindowOrigin()
            cancelEdgePark()
            view.animateIdleAlpha(1f, 80L)
            springRunning = false
            springClickOnArrive = false
            springState.x = px.toFloat(); springState.y = py.toFloat()
            springState.vx = 0f; springState.vy = 0f
            pointerThinking = false
            thinkingAnimator?.cancel(); thinkingAnimator = null
            view.setThinking(false, 0f, 0L)
            view.setDragging(false)
            pointerAnimator?.cancel(); pointerAnimator = null
            pointerX = px; pointerY = py
            livePointerX = px.toFloat(); livePointerY = py.toFloat()
            view.setCursor(px.toFloat(), py.toFloat(), tiltDeg = 0f, progress = 1f)
            view.fadeOutTrail(140L)
            performPointerHaptic(view)
            view.ripple(px.toFloat(), py.toFloat())
            scheduleEdgePark()
        }
    }

    private fun ensurePointer(): PointerView? {
        pointer?.let { return it }
        val view = PointerView(context)
        val p = params(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            focusable = false
        ).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return try {
            wm.addView(view, p)
            pointer = view
            view
        } catch (_: Exception) { null }
    }

    fun hidePointer() {
        main.post {
            cancelEdgePark()
            targetLockClearRunnable?.let { main.removeCallbacks(it) }
            targetLockClearRunnable = null
            springRunning = false
            Choreographer.getInstance().removeFrameCallback(springCallback)
            pointerThinking = false
            thinkingAnimator?.cancel(); thinkingAnimator = null
            pointerAnimator?.cancel(); pointerAnimator = null
            livePointerX = -1f; livePointerY = -1f
            pointer?.cancelAnimations()
            pointer?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            pointer = null
        }
    }

    /**
     * Full-screen non-touchable hardware-accelerated canvas cursor overlay.
     * Renders an executive Skydive-style metallic arrow with layered soft offset shadows,
     * dynamic banking tilt, tactile click press-rebound, tapered comet ribbon trail,
     * rotating dual-arc thinking reticle, and drag hold halo — all 100% GPU accelerated.
     */
    private class PointerView(context: Context) : View(context) {
        private val winLoc = IntArray(2)
        private var originX = 0f
        private var originY = 0f

        private val softShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(42, 15, 23, 42)
            style = Paint.Style.FILL
        }
        private val coreShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(82, 2, 6, 23)
            style = Paint.Style.FILL
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val rimGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(86, 34, 211, 238)
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }
        private val tipGlintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            style = Paint.Style.FILL
        }
        private val trailGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val trailCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E0F2FE")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val rippleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            style = Paint.Style.FILL
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            style = Paint.Style.STROKE
        }
        private val dragHaloFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(58, 34, 211, 238)
            style = Paint.Style.FILL
        }
        private val dragHaloStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 34, 211, 238)
            style = Paint.Style.STROKE
        }
        private val thinkingArcOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val thinkingArcInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#818CF8")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val arrowPath = Path()
        private val glintPath = Path()
        private val reticleRect = RectF()
        private var arrowPathDensity = 0f

        private var tipX = -100f
        private var tipY = -100f
        private var tiltDeg = 0f
        private var isDragging = false

        private val trailCap = 14
        private val trailXs = FloatArray(trailCap)
        private val trailYs = FloatArray(trailCap)
        private var trailCount = 0
        private var trailAlpha = 0f
        private var trailFadeAnimator: ValueAnimator? = null

        private var rippleX = -100f
        private var rippleY = -100f
        private var rippleT = 1f
        private var clickScale = 1f
        private var rippleAnimator: ValueAnimator? = null

        private var isThinking = false
        private var thinkingPulse = 0f
        private var thinkingElapsedMs = 0L
        private var pointerMode = PointerMode.ARROW
        private var targetLock: TargetLockRect? = null
        private val lockFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(34, 34, 211, 238)
            style = Paint.Style.FILL
        }
        private val lockStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            style = Paint.Style.STROKE
        }
        private val lockTagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EB0F172A")
            style = Paint.Style.FILL
        }
        private val lockTagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            isFakeBoldText = true
        }
        private val iBeamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        fun setPointerMode(mode: PointerMode) {
            if (pointerMode != mode) {
                pointerMode = mode
                postInvalidateOnAnimation()
            }
        }

        fun setTargetLock(rect: TargetLockRect?) {
            targetLock = rect
            postInvalidateOnAnimation()
        }

        fun animateIdleAlpha(targetAlpha: Float, durationMs: Long) {
            animate().alpha(targetAlpha.coerceIn(0.2f, 1f)).setDuration(durationMs).start()
        }

        fun setThinking(active: Boolean, pulse: Float, elapsedMs: Long = 0L) {
            isThinking = active
            thinkingPulse = pulse.coerceIn(0f, 1f)
            thinkingElapsedMs = elapsedMs
            if (!active) postInvalidateOnAnimation()
        }

        fun setDragging(active: Boolean) {
            if (isDragging != active) {
                isDragging = active
                postInvalidateOnAnimation()
            }
        }

        fun refreshWindowOrigin() {
            if (isAttachedToWindow) {
                getLocationOnScreen(winLoc)
                originX = winLoc[0].toFloat()
                originY = winLoc[1].toFloat()
            }
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            refreshWindowOrigin()
        }

        fun beginTrail(sx: Float, sy: Float, fadeDurationMs: Long) {
            trailFadeAnimator?.cancel()
            trailXs[0] = sx
            trailYs[0] = sy
            trailCount = 1
            trailAlpha = 1f
            // Safety fade in case glide is superseded mid-flight
            trailFadeAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                startDelay = fadeDurationMs.coerceIn(140L, 420L)
                duration = 180L
                addUpdateListener {
                    trailAlpha = it.animatedValue as Float
                    postInvalidateOnAnimation()
                }
                start()
            }
        }

        fun pushTrailPoint(x: Float, y: Float) {
            if (trailCount > 0) {
                val lx = trailXs[trailCount - 1]
                val ly = trailYs[trailCount - 1]
                if ((x - lx) * (x - lx) + (y - ly) * (y - ly) < 9f) return
            }
            if (trailCount < trailCap) {
                trailXs[trailCount] = x
                trailYs[trailCount] = y
                trailCount++
            } else {
                System.arraycopy(trailXs, 1, trailXs, 0, trailCap - 1)
                System.arraycopy(trailYs, 1, trailYs, 0, trailCap - 1)
                trailXs[trailCap - 1] = x
                trailYs[trailCap - 1] = y
            }
            trailAlpha = 1f
        }

        fun fadeOutTrail(durationMs: Long) {
            if (trailCount < 2 || trailAlpha <= 0.02f) return
            trailFadeAnimator?.cancel()
            val startA = trailAlpha
            trailFadeAnimator = ValueAnimator.ofFloat(startA, 0f).apply {
                duration = durationMs.coerceIn(90L, 260L)
                addUpdateListener {
                    trailAlpha = it.animatedValue as Float
                    if (trailAlpha <= 0.01f) trailCount = 0
                    postInvalidateOnAnimation()
                }
                start()
            }
        }

        fun setCursor(x: Float, y: Float, tiltDeg: Float = 0f, progress: Float? = null) {
            tipX = x
            tipY = y
            this.tiltDeg = tiltDeg
            postInvalidateOnAnimation()
        }

        fun ripple(x: Float, y: Float) {
            rippleX = x
            rippleY = y
            rippleAnimator?.cancel()
            rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 360L
                addUpdateListener {
                    val t = it.animatedValue as Float
                    rippleT = t
                    // Press-rebound completes crisply in the first ~45% of the ripple
                    val pressT = (t / 0.45f).coerceIn(0f, 1f)
                    clickScale = if (t < 0.45f) PointerMotion.clickScale(pressT) else 1f
                    postInvalidateOnAnimation()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        clickScale = 1f
                        postInvalidateOnAnimation()
                    }
                })
                start()
            }
        }

        fun cancelAnimations() {
            trailFadeAnimator?.cancel()
            trailFadeAnimator = null
            rippleAnimator?.cancel()
            rippleAnimator = null
            trailCount = 0
            clickScale = 1f
            isDragging = false
        }

        private fun ensureArrowGeometry(d: Float) {
            if (d == arrowPathDensity) return
            arrowPathDensity = d
            val cornerFx = CornerPathEffect(1.1f * d)
            fill.pathEffect = cornerFx
            stroke.pathEffect = cornerFx
            rimGlow.pathEffect = cornerFx
            softShadowPaint.pathEffect = cornerFx
            coreShadowPaint.pathEffect = cornerFx

            fill.shader = LinearGradient(
                0f, 0f, 12f * d, 27f * d,
                intArrayOf(
                    Color.WHITE,
                    Color.parseColor("#F8FAFC"),
                    Color.parseColor("#E2E8F0")
                ),
                floatArrayOf(0f, 0.62f, 1f),
                Shader.TileMode.CLAMP
            )
            stroke.strokeWidth = 1.65f * d
            rimGlow.strokeWidth = 4.2f * d

            // Sleek executive pointer silhouette anchored with exact precision tip at (0, 0)
            arrowPath.apply {
                reset()
                moveTo(0f, 0f)
                lineTo(0.8f * d, 23.2f * d)
                lineTo(6.4f * d, 17.8f * d)
                lineTo(10.8f * d, 27.2f * d)
                lineTo(14.3f * d, 25.6f * d)
                lineTo(9.9f * d, 16.3f * d)
                lineTo(17.6f * d, 16.0f * d)
                close()
            }
            // Delicate inner specular/cyan tip glint that never obscures the sharp tip
            glintPath.apply {
                reset()
                moveTo(1.7f * d, 2.2f * d)
                lineTo(2.1f * d, 9.2f * d)
                lineTo(6.6f * d, 7.6f * d)
                close()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (tipX < 0f && tipY < 0f && rippleT >= 1f) return
            val d = resources.displayMetrics.density
            val ox = originX
            val oy = originY

            // Tapered comet motion ribbon (thin transparent tail -> bright sleek head)
            if (trailAlpha > 0.02f && trailCount >= 2) {
                val n = trailCount
                val denom = (n - 1).coerceAtLeast(1).toFloat()
                for (i in 0 until n - 1) {
                    val frac = (i + 1) / denom // 0..1 toward tip
                    val x0 = trailXs[i] - ox
                    val y0 = trailYs[i] - oy
                    val x1 = trailXs[i + 1] - ox
                    val y1 = trailYs[i + 1] - oy
                    val fade = frac * frac * trailAlpha
                    trailGlowPaint.strokeWidth = (0.8f + frac * 4.4f) * d
                    trailGlowPaint.alpha = (fade * 88f).toInt().coerceIn(0, 255)
                    canvas.drawLine(x0, y0, x1, y1, trailGlowPaint)

                    if (frac > 0.3f) {
                        trailCorePaint.strokeWidth = (0.5f + frac * 1.9f) * d
                        trailCorePaint.alpha = (fade * 165f).toInt().coerceIn(0, 255)
                        canvas.drawLine(x0, y0, x1, y1, trailCorePaint)
                    }
                }
            }

            // Skydive precision click burst (soft flash disc + primary shockwave + echo ring)
            if (rippleT < 1f && rippleX >= 0f) {
                val rx = rippleX - ox
                val ry = rippleY - oy
                val easeR = PointerMotion.easeOutCubic(rippleT)

                if (rippleT < 0.38f) {
                    val flashT = rippleT / 0.38f
                    val flashR = (3.5f + easeR * 16f) * d
                    rippleFillPaint.alpha = ((1f - flashT) * 72f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(rx, ry, flashR, rippleFillPaint)
                }

                val outerR = (4.5f + easeR * 28f) * d
                ripplePaint.strokeWidth = (2.8f - rippleT * 1.4f).coerceAtLeast(1f) * d
                ripplePaint.alpha = ((1f - rippleT) * 215f).toInt().coerceIn(0, 255)
                canvas.drawCircle(rx, ry, outerR, ripplePaint)

                val innerT = (rippleT - 0.14f).coerceAtLeast(0f) / 0.86f
                if (rippleT > 0.14f && innerT < 1f) {
                    val innerR = (2.5f + PointerMotion.easeOutCubic(innerT) * 19f) * d
                    ripplePaint.strokeWidth = 1.65f * d
                    ripplePaint.alpha = ((1f - innerT) * 165f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(rx, ry, innerR, ripplePaint)
                }
            }

            // Magnetic Target-Lock box + floating label pill matching real button bounds
            targetLock?.let { lock ->
                val l = lock.leftPx - ox
                val t = lock.topPx - oy
                val r = lock.rightPx - ox
                val b = lock.bottomPx - oy
                if (r > l && b > t) {
                    val accent = if (lock.highRisk) Color.parseColor("#FB7185") else Color.parseColor("#22D3EE")
                    lockFillPaint.color = if (lock.highRisk) Color.argb(38, 251, 113, 133) else Color.argb(30, 34, 211, 238)
                    lockStrokePaint.color = accent
                    lockStrokePaint.strokeWidth = 2.0f * d
                    canvas.drawRoundRect(l, t, r, b, 10f * d, 10f * d, lockFillPaint)
                    canvas.drawRoundRect(l, t, r, b, 10f * d, 10f * d, lockStrokePaint)
                    if (lock.label.isNotBlank()) {
                        val tag = if (lock.highRisk) "⚠ ${lock.label}" else "◎ ${lock.label}"
                        lockTagTextPaint.textSize = 10.5f * d
                        val tw = lockTagTextPaint.measureText(tag)
                        val padH = 7f * d
                        val pillH = 18f * d
                        val pillW = tw + padH * 2f
                        val above = PointerSpringPhysics.labelAboveTarget(lock.topPx, d)
                        val pillTop = if (above) (t - pillH - 4f * d) else (b + 4f * d)
                        val pillLeft = ((l + r - pillW) * 0.5f).coerceIn(6f * d, (width - pillW - 6f * d).coerceAtLeast(6f * d))
                        reticleRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
                        lockStrokePaint.strokeWidth = 1.1f * d
                        canvas.drawRoundRect(reticleRect, 9f * d, 9f * d, lockTagBgPaint)
                        canvas.drawRoundRect(reticleRect, 9f * d, 9f * d, lockStrokePaint)
                        val baseline = pillTop + pillH * 0.5f - (lockTagTextPaint.descent() + lockTagTextPaint.ascent()) * 0.5f
                        canvas.drawText(tag, pillLeft + padH, baseline, lockTagTextPaint)
                    }
                }
            }

            // Executive precision pointer anchored with its exact tip at (0, 0)
            if (tipX >= 0f && tipY >= 0f) {
                ensureArrowGeometry(d)
                val dx = tipX - ox
                val dy = tipY - oy

                // Drag/swipe active hold ring under tip
                if (isDragging || pointerMode == PointerMode.GRAB) {
                    dragHaloStroke.strokeWidth = 1.9f * d
                    canvas.drawCircle(dx, dy, 12.5f * d, dragHaloFill)
                    canvas.drawCircle(dx, dy, 12.5f * d, dragHaloStroke)
                }

                // Dual-arc rotating thinking reticle while waiting (calm, zero clutter)
                if (isThinking) {
                    val outerR = (9.5f + thinkingPulse * 4.5f) * d
                    val angle = ((thinkingElapsedMs % 3600L) / 10f)
                    reticleRect.set(dx - outerR, dy - outerR, dx + outerR, dy + outerR)
                    thinkingArcOuter.strokeWidth = 1.7f * d
                    thinkingArcOuter.alpha = (110f + thinkingPulse * 95f).toInt().coerceIn(0, 255)
                    canvas.drawArc(reticleRect, angle, 98f, false, thinkingArcOuter)
                    canvas.drawArc(reticleRect, angle + 180f, 68f, false, thinkingArcOuter)

                    val innerR = (6.0f + (1f - thinkingPulse) * 2.5f) * d
                    reticleRect.set(dx - innerR, dy - innerR, dx + innerR, dy + innerR)
                    thinkingArcInner.strokeWidth = 1.4f * d
                    thinkingArcInner.alpha = (95f + (1f - thinkingPulse) * 90f).toInt().coerceIn(0, 255)
                    canvas.drawArc(reticleRect, -angle * 1.4f, 110f, false, thinkingArcInner)
                }

                if (pointerMode == PointerMode.I_BEAM) {
                    // Crisp typing I-beam cursor
                    iBeamPaint.strokeWidth = 2.2f * d
                    val hh = 11f * d
                    val hw = 4.5f * d
                    canvas.save()
                    canvas.translate(dx, dy)
                    canvas.scale(clickScale, clickScale)
                    canvas.drawLine(0f, -hh, 0f, hh, iBeamPaint)
                    canvas.drawLine(-hw, -hh, hw, -hh, iBeamPaint)
                    canvas.drawLine(-hw, hh, hw, hh, iBeamPaint)
                    canvas.restore()
                } else {
                    if (pointerMode == PointerMode.LONG_PRESS) {
                        reticleRect.set(dx - 16f * d, dy - 16f * d, dx + 16f * d, dy + 16f * d)
                        thinkingArcOuter.strokeWidth = 2.4f * d
                        thinkingArcOuter.alpha = 210
                        canvas.drawArc(reticleRect, -90f, 240f, false, thinkingArcOuter)
                    }
                    // Soft layered ambient shadow (GPU-accelerated, zero blur stall)
                    canvas.save()
                    canvas.translate(dx + 2.2f * d, dy + 4.0f * d)
                    canvas.rotate(tiltDeg)
                    canvas.scale(clickScale * 1.03f, clickScale * 1.03f)
                    canvas.drawPath(arrowPath, softShadowPaint)
                    canvas.restore()

                    canvas.save()
                    canvas.translate(dx + 1.1f * d, dy + 2.1f * d)
                    canvas.rotate(tiltDeg)
                    canvas.scale(clickScale, clickScale)
                    canvas.drawPath(arrowPath, coreShadowPaint)
                    canvas.restore()

                    // Foreground metallic pointer with delicate cyan rim aura & tip glint
                    canvas.save()
                    canvas.translate(dx, dy)
                    canvas.rotate(tiltDeg)
                    canvas.scale(clickScale, clickScale)
                    rimGlow.alpha = if (isDragging || pointerMode == PointerMode.GRAB) 165 else 86
                    canvas.drawPath(arrowPath, rimGlow)
                    canvas.drawPath(arrowPath, fill)
                    canvas.drawPath(glintPath, tipGlintPaint)
                    canvas.drawPath(arrowPath, stroke)
                    canvas.restore()
                }
            }
        }
    }

    /** Approval gate card with optional Buddy-style per-app Change mode toggle. Callback on main thread. */
    fun askApproval(
        title: String,
        detail: String,
        modeBadge: String = "",
        onChangeMode: (() -> String)? = null,
        onResult: (Boolean) -> Unit
    ) {
        main.post {
            hideApprovalNow()
            if (!canDraw()) { onResult(false); return@post }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(18), dp(20), dp(18))
                elevation = dp(12).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.parseColor("#F50E1729"))
                    setStroke(dp(1) + 1, Color.parseColor("#F59E0B"))
                }
            }
            card.addView(TextView(context).apply {
                text = "⚠️ অনুমতি লাগবে"
                setTextColor(Color.parseColor("#FBBF24"))
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(context).apply {
                text = title.take(200)
                setTextColor(Color.WHITE)
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 4
                setPadding(0, dp(8), 0, 0)
            })
            if (detail.isNotBlank()) card.addView(TextView(context).apply {
                text = detail.take(300)
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13.5f
                maxLines = 5
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#1E293B"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            })
            if (onChangeMode != null) {
                card.addView(TextView(context).apply {
                    text = "⚙ অ্যাপ মোড: ${modeBadge.ifBlank { "Smart" }}  •  বদলান"
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#93C5FD"))
                    textSize = 12.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    minHeight = dp(48)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor("#1A3B82F6"))
                        setStroke(dp(1), Color.parseColor("#553B82F6"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(10) }
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val updated = onChangeMode()
                        text = "⚙ অ্যাপ মোড: $updated  •  বদলান"
                    }
                })
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(16) }
            }
            val denyBtn = TextView(context).apply {
                text = "না, থামো"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#FB7185"))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                minHeight = dp(48)
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#1AFB7185"))
                    setStroke(dp(1), Color.parseColor("#66FB7185"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    hideApprovalNow(); onResult(false)
                }
            }
            val approveBtn = TextView(context).apply {
                text = "হ্যাঁ, করো"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#042F2E"))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                minHeight = dp(48)
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#34D399"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
                setOnClickListener {
                    performHapticFeedback(confirmHaptic())
                    hideApprovalNow(); onResult(true)
                }
            }
            row.addView(denyBtn)
            row.addView(approveBtn)
            card.addView(row)
            val cardW = minOf(dp(332), context.resources.displayMetrics.widthPixels - dp(32))
            val p = params(cardW, WindowManager.LayoutParams.WRAP_CONTENT, focusable = true)
                .apply { gravity = Gravity.CENTER }
            try { wm.addView(card, p); approvalCard = card } catch (_: Exception) { onResult(false) }
        }
    }

    private fun hideApprovalNow() {
        approvalCard?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        approvalCard = null
    }

    fun hideApproval() = main.post { hideApprovalNow() }

    /**
     * Open-AutoGLM style Human Takeover card docked at the bottom so the user
     * can freely interact with login/CAPTCHA/OTP screens behind it, then resume.
     */
    fun askTakeover(reason: String, onResult: (resume: Boolean) -> Unit) {
        main.post {
            hideTakeoverNow()
            if (!canDraw()) { onResult(false); return@post }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
                elevation = dp(12).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.parseColor("#F50B1628"))
                    setStroke(dp(1) + 1, Color.parseColor("#22D3EE"))
                }
            }
            card.addView(TextView(context).apply {
                text = "🖐️ আপনার পালা (Human Takeover)"
                setTextColor(Color.parseColor("#22D3EE"))
                textSize = 14.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(context).apply {
                text = reason.ifBlank { "এই ধাপটি নিজে সম্পন্ন করে 'চালিয়ে যাও' চাপুন।" }.take(220)
                setTextColor(Color.WHITE)
                textSize = 13.5f
                maxLines = 4
                setPadding(0, dp(6), 0, 0)
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            val cancelBtn = TextView(context).apply {
                text = SkyfallBubble.CANCEL_LABEL_BN
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#FB7185"))
                textSize = 13.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                minHeight = dp(48)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#1AFB7185"))
                    setStroke(dp(1), Color.parseColor("#66FB7185"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    hideTakeoverNow(); onResult(false)
                }
            }
            val resumeBtn = TextView(context).apply {
                text = "সম্পন্ন — " + SkyfallBubble.RESUME_LABEL_BN
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#042F2E"))
                textSize = 13.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                minHeight = dp(48)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#22D3EE"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f).apply {
                    marginStart = dp(8)
                }
                setOnClickListener {
                    performHapticFeedback(confirmHaptic())
                    hideTakeoverNow(); onResult(true)
                }
            }
            row.addView(cancelBtn)
            row.addView(resumeBtn)
            card.addView(row)
            val cardW = minOf(dp(352), context.resources.displayMetrics.widthPixels - dp(24))
            // Keep non-focusable so user can type/tap freely inside the underlying app!
            val p = params(cardW, WindowManager.LayoutParams.WRAP_CONTENT, focusable = false).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(42)
            }
            try { wm.addView(card, p); takeoverCard = card } catch (_: Exception) { onResult(false) }
        }
    }

    private fun hideTakeoverNow() {
        takeoverCard?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        takeoverCard = null
    }

    fun hideTakeover() = main.post { hideTakeoverNow() }

    /**
     * droidrun/mobilerun-portal style real-time Accessibility / OmniParser
     * bounding box overlay (FLAG_NOT_TOUCHABLE so taps always pass through).
     */
    fun showDebugElements(elements: List<ScreenElement>) {
        main.post {
            if (!canDraw() || elements.isEmpty()) { hideDebugElementsNow(); return@post }
            val existing = debugOverlayView
            if (existing != null) {
                existing.update(elements)
                return@post
            }
            val view = DebugElementsView(context).apply { update(elements) }
            val p = params(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                focusable = false
            )
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            try { wm.addView(view, p); debugOverlayView = view } catch (_: Exception) {}
        }
    }

    private fun hideDebugElementsNow() {
        debugOverlayView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        debugOverlayView = null
    }

    fun hideDebugElements() = main.post { hideDebugElementsNow() }

    /**
     * Skydive-style click-through annotation overlay drawing glowing circles, boxes,
     * arrows, and pill captions above the active app without intercepting user touch.
     */
    @Volatile private var lastAnnotationAtMs = 0L

    fun showAnnotation(spec: LiveAnnotationSpec, fromModel: Boolean = false) {
        // Rate limit model-originated annotations only; the internal
        // approval/debug pen mark must never be silently dropped.
        if (fromModel) {
            val now = System.currentTimeMillis()
            synchronized(this) {
                if (now - lastAnnotationAtMs < 300L) return
                lastAnnotationAtMs = now
            }
        }
        main.post {
            if (!canDraw()) return@post
            annotationClearRunnable?.let { main.removeCallbacks(it) }
            val existing = annotationOverlayView
            if (existing != null) {
                existing.show(spec)
                existing.visibility = View.VISIBLE
            } else {
                val view = AnnotationOverlayView(context).apply { show(spec) }
                val p = params(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    focusable = false
                )
                p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                if (Build.VERSION.SDK_INT >= 31) {
                    val im = context.getSystemService(android.hardware.input.InputManager::class.java)
                    p.alpha = im?.maximumObscuringOpacityForTouch?.coerceIn(0.1f, 0.8f) ?: 0.8f
                }
                try {
                    wm.addView(view, p)
                    annotationOverlayView = view
                } catch (_: Exception) {
                    return@post
                }
            }
            val r = Runnable { hideAnnotationsNow() }
            annotationClearRunnable = r
            main.postDelayed(r, spec.durationMs)
        }
    }

    private fun hideAnnotationsNow() {
        annotationClearRunnable?.let { main.removeCallbacks(it) }
        annotationClearRunnable = null
        annotationOverlayView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        annotationOverlayView = null
    }

    fun hideAnnotations() = main.post { hideAnnotationsNow() }

    /**
     * Compact, draggable Floating Mini Cursor Bar (works with zero IME switching!).
     * Provides arrow cursor keys, backspace, enter/search, voice trigger, and close.
     */
    fun showCursorBar() {
        main.post {
            if (cursorBar != null || !canDraw()) return@post
            val bar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(4), dp(6), dp(4))
                elevation = dp(10).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(26).toFloat()
                    setColor(Color.parseColor("#EB0B1628"))
                    setStroke(dp(1), Color.parseColor("#5522D3EE"))
                }
            }
            val p = params(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                focusable = false
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(96)
            }
            val dragHandle = TextView(context).apply {
                text = "⋮"
                setTextColor(Color.parseColor("#64748B"))
                textSize = 18f
                gravity = Gravity.CENTER
                minWidth = dp(28)
                minHeight = dp(48)
                contentDescription = "কার্সর বার সরান"
            }
            var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
            dragHandle.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        hideFloatingRepliesNow()
                        downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dm = context.resources.displayMetrics
                        val barW = bar.width.takeIf { it > 0 } ?: dp(290)
                        val barH = bar.height.takeIf { it > 0 } ?: dp(56)
                        val maxX = ((dm.widthPixels - barW) / 2).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - barH - dp(24)).coerceAtLeast(dp(16))
                        val dx = (e.rawX - downX).toInt()
                        val dy = (e.rawY - downY).toInt()
                        p.x = (startX + dx).coerceIn(-maxX, maxX)
                        p.y = (startY - dy).coerceIn(dp(16), maxY)
                        try { wm.updateViewLayout(bar, p) } catch (_: Exception) {}
                        true
                    }
                    else -> false
                }
            }
            fun padBtn(
                label: String,
                fgHex: String,
                desc: String,
                repeatable: Boolean = false,
                onClick: () -> Unit
            ): TextView = TextView(context).apply {
                text = label
                setTextColor(Color.parseColor(fgHex))
                textSize = if (label == "←" || label == "→" || label == "⌫" || label == "⏎") 17f else 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(44)
                minHeight = dp(48)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                contentDescription = desc
                if (repeatable) {
                    val repeatRunnable = object : Runnable {
                        override fun run() {
                            onClick()
                            main.postDelayed(this, 85L)
                        }
                    }
                    setOnTouchListener { v, e ->
                        when (e.action) {
                            MotionEvent.ACTION_DOWN -> {
                                v.isPressed = true
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onClick()
                                main.postDelayed(repeatRunnable, 380L)
                                true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                v.isPressed = false
                                main.removeCallbacks(repeatRunnable)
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
            bar.addView(dragHandle)
            bar.addView(padBtn("✨", "#2DD4BF", "চ্যাট দেখে AI রিপ্লাই") { onCursorAiReply?.invoke() })
            bar.addView(padBtn("←", "#E2E8F0", "কার্সর বামে", repeatable = true) { onCursorLeft?.invoke() })
            bar.addView(padBtn("→", "#E2E8F0", "কার্সর ডানে", repeatable = true) { onCursorRight?.invoke() })
            bar.addView(padBtn("⌫", "#FB7185", "মুছুন", repeatable = true) { onCursorBackspace?.invoke() })
            bar.addView(padBtn("⏎", "#34D399", "Enter বা Search") { onCursorEnter?.invoke() })
            bar.addView(padBtn("🎙", "#22D3EE", "ভয়েস কমান্ড") { onBubbleTap?.invoke() })
            bar.addView(padBtn("×", "#94A3B8", "বার বন্ধ করুন") {
                hideCursorBarNow()
                onCursorBarClose?.invoke()
            })
            try {
                wm.addView(bar, p)
                cursorBar = bar
                cursorBarParams = p
            } catch (_: Exception) {}
        }
    }

    /** Show contextual Bangla/English AI reply chips right above the Floating Bar without stealing focus. */
    fun showFloatingReplies(
        replies: List<String>,
        loading: Boolean = false,
        statusNote: String = ""
    ) {
        main.post {
            hideFloatingRepliesNow()
            if (!canDraw()) return@post
            val scroll = android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                elevation = dp(10).toFloat()
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.parseColor("#F20B1628"))
                    setStroke(dp(1), Color.parseColor("#662DD4BF"))
                }
            }
            fun chip(
                label: String,
                bgHex: String,
                fgHex: String,
                onClick: () -> Unit
            ): TextView = TextView(context).apply {
                text = label
                setTextColor(Color.parseColor(fgHex))
                textSize = 12.5f
                setSingleLine(true)
                maxWidth = dp(230)
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(bgHex))
                    setStroke(dp(1), Color.parseColor("#243A59"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginStart = dp(3); marginEnd = dp(3) }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onClick()
                }
            }

            if (loading) {
                row.addView(chip("⏳ চ্যাট পড়ে রিপ্লাই তৈরি হচ্ছে…", "#0F1A2E", "#38BDF8") {})
            } else if (statusNote.isNotBlank()) {
                row.addView(chip(statusNote, "#1E293B", "#FBBF24") { hideFloatingRepliesNow() })
            } else {
                var selectedIdx = 0
                var insertedText = ""
                val chipViews = ArrayList<TextView>(replies.size)
                replies.forEachIndexed { idx, reply ->
                    lateinit var tv: TextView
                    tv = chip(reply, "#112238", "#E2E8F0") {
                        val prev = insertedText
                        val wasInserted = prev == reply
                        if (!wasInserted) {
                            onCursorAiChipSelected?.invoke(reply, false, false, prev)
                            insertedText = reply
                        }
                        selectedIdx = idx
                        chipViews.forEachIndexed { i, v ->
                            val active = i == idx
                            v.text = if (active) "✓ ${replies[i]}" else replies[i]
                            v.setTextColor(Color.parseColor(if (active) "#ECFEFF" else "#E2E8F0"))
                            (v.background as? GradientDrawable)?.setColor(
                                Color.parseColor(if (active) "#0F4C5C" else "#112238")
                            )
                        }
                    }
                    chipViews.add(tv)
                    row.addView(tv)
                }
                if (replies.isNotEmpty()) {
                    row.addView(chip("📤 পাঠান", "#0D9488", "#042F2E") {
                        val chosen = replies.getOrNull(selectedIdx) ?: replies.first()
                        onCursorAiChipSelected?.invoke(chosen, true, insertedText == chosen, insertedText)
                    })
                }
                row.addView(chip("×", "#1E293B", "#94A3B8") { hideFloatingRepliesNow() })
            }

            scroll.addView(row)
            val dm = context.resources.displayMetrics
            val barBottomY = cursorBarParams?.y ?: dp(96)
            val barHeight = cursorBar?.height?.takeIf { it > 0 } ?: dp(56)
            val maxW = (dm.widthPixels - dp(20)).coerceAtLeast(dp(220))
            val stripY = FloatingStripPositioner.computeReplyStripY(
                screenHeightPx = dm.heightPixels,
                barBottomMarginPx = barBottomY,
                barHeightPx = barHeight,
                stripHeightPx = dp(60),
                gapPx = dp(8),
                marginPx = dp(24)
            )
            val rp = params(maxW, WindowManager.LayoutParams.WRAP_CONTENT, focusable = false).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = stripY
            }
            try {
                wm.addView(scroll, rp)
                floatingReplyStrip = scroll
            } catch (_: Exception) {}
        }
    }

    private fun hideFloatingRepliesNow() {
        floatingReplyStrip?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        floatingReplyStrip = null
    }

    fun hideFloatingReplies() = main.post { hideFloatingRepliesNow() }

    private fun hideCursorBarNow() {
        hideFloatingRepliesNow()
        cursorBar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        cursorBar = null
        cursorBarParams = null
    }

    fun hideCursorBar() = main.post { hideCursorBarNow() }

    fun setCursorBarVisible(visible: Boolean) {
        main.post {
            val vis = if (visible) View.VISIBLE else View.INVISIBLE
            cursorBar?.visibility = vis
            floatingReplyStrip?.visibility = vis
        }
    }

    private class DebugElementsView(context: Context) : View(context) {
        private var elements: List<ScreenElement> = emptyList()
        private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#AA22D3EE"); style = Paint.Style.STROKE; strokeWidth = 2.5f
        }
        private val inputPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#AAFBBF24"); style = Paint.Style.STROKE; strokeWidth = 2.5f
        }
        private val visualPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#AA34D399"); style = Paint.Style.STROKE; strokeWidth = 2.5f
        }
        private val ocrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#AAA78BFA"); style = Paint.Style.STROKE; strokeWidth = 2.5f
        }
        private val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC070D18"); style = Paint.Style.FILL
        }
        private val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 24f; isFakeBoldText = true
        }

        fun update(list: List<ScreenElement>) {
            elements = list.filter {
                it.kind == "button" || it.kind == "input" || it.id.startsWith("v") || it.id.startsWith("o")
            }.take(40)
            invalidate()
        }

        private val winLoc = IntArray(2)

        private fun realScreenBounds(): Pair<Float, Float> {
            val wm = context.getSystemService(WindowManager::class.java)
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = wm.maximumWindowMetrics.bounds
                    return b.width().coerceAtLeast(1).toFloat() to b.height().coerceAtLeast(1).toFloat()
                } else {
                    val metrics = android.util.DisplayMetrics()
                    @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
                    return metrics.widthPixels.coerceAtLeast(1).toFloat() to metrics.heightPixels.coerceAtLeast(1).toFloat()
                }
            }
            return width.coerceAtLeast(1).toFloat() to height.coerceAtLeast(1).toFloat()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val vw = width.toFloat()
            val vh = height.toFloat()
            if (vw <= 0f || vh <= 0f) return
            val (sw, sh) = realScreenBounds()
            getLocationOnScreen(winLoc)
            val ox = winLoc[0].toFloat()
            val oy = winLoc[1].toFloat()
            for (el in elements) {
                val l = el.left * sw / 1000f - ox
                val t = el.top * sh / 1000f - oy
                val r = el.right * sw / 1000f - ox
                val b = el.bottom * sh / 1000f - oy
                if (r - l < 8f || b - t < 8f) continue
                val paint = when {
                    el.id.startsWith("v") -> visualPaint
                    el.id.startsWith("o") -> ocrPaint
                    el.kind == "input" -> inputPaint
                    else -> btnPaint
                }
                canvas.drawRect(l, t, r, b, paint)
                val tw = tagText.measureText(el.id)
                val bx = l.coerceIn(0f, (vw - tw - 12f).coerceAtLeast(0f))
                val by = t.coerceIn(0f, (vh - 30f).coerceAtLeast(0f))
                canvas.drawRoundRect(bx, by, bx + tw + 12f, by + 30f, 6f, 6f, tagBg)
                canvas.drawText(el.id, bx + 6f, by + 22f, tagText)
            }
        }
    }

    private class AnnotationOverlayView(context: Context) : View(context) {
        private var current: LiveAnnotationSpec? = null
        private val winLoc = IntArray(2)
        private val d = context.resources.displayMetrics.density.coerceAtLeast(1f)
        private val ringGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#5522D3EE"); style = Paint.Style.STROKE; strokeWidth = 10f * d
        }
        private val ringStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF22D3EE"); style = Paint.Style.STROKE; strokeWidth = 3.2f * d
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2422D3EE"); style = Paint.Style.FILL
        }
        private val arrowHead = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF22D3EE"); style = Paint.Style.FILL
        }
        private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6070D18"); style = Paint.Style.FILL
        }
        private val pillBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#AA22D3EE"); style = Paint.Style.STROKE; strokeWidth = 1.4f * d
        }
        private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 13.5f * d; isFakeBoldText = true
        }
        private val arrowPath = Path()
        private val penPath = Path()

        fun show(spec: LiveAnnotationSpec) {
            current = spec
            invalidate()
        }

        private fun realScreenBounds(): Pair<Float, Float> {
            val wm = context.getSystemService(WindowManager::class.java)
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = wm.maximumWindowMetrics.bounds
                    return b.width().coerceAtLeast(1).toFloat() to b.height().coerceAtLeast(1).toFloat()
                } else {
                    val metrics = android.util.DisplayMetrics()
                    @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
                    return metrics.widthPixels.coerceAtLeast(1).toFloat() to metrics.heightPixels.coerceAtLeast(1).toFloat()
                }
            }
            return width.coerceAtLeast(1).toFloat() to height.coerceAtLeast(1).toFloat()
        }

        private val pillTextPaint = android.text.TextPaint(pillText)

        private fun drawCaption(canvas: Canvas, text: String, anchorX: Float, anchorY: Float) {
            if (text.isBlank()) return
            val padH = 10f * d
            val padV = 6f * d
            val maxW = (width - 24f * d).coerceAtLeast(80f * d)
            val maxTextW = (maxW - padH * 2f).coerceAtLeast(40f * d)
            val displayText = android.text.TextUtils.ellipsize(
                text,
                pillTextPaint,
                maxTextW,
                android.text.TextUtils.TruncateAt.END
            ).toString()
            val measured = pillTextPaint.measureText(displayText).coerceAtMost(maxTextW)
            val w = measured + padH * 2f
            val h = pillTextPaint.textSize + padV * 2f
            val left = (anchorX - w / 2f).coerceIn(10f * d, (width - w - 10f * d).coerceAtLeast(10f * d))
            val top = if (anchorY - h - 12f * d >= 24f * d) anchorY - h - 12f * d
            else (anchorY + 12f * d).coerceAtMost((height - h - 16f * d).coerceAtLeast(24f * d))
            canvas.drawRoundRect(left, top, left + w, top + h, h / 2f, h / 2f, pillBg)
            canvas.drawRoundRect(left, top, left + w, top + h, h / 2f, h / 2f, pillBorder)
            canvas.drawText(displayText, left + padH, top + padV + pillTextPaint.textSize * 0.85f, pillTextPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val spec = current ?: return
            if (width <= 0 || height <= 0) return
            val (sw, sh) = realScreenBounds()
            getLocationOnScreen(winLoc)
            val ox = winLoc[0].toFloat()
            val oy = winLoc[1].toFloat()
            val x1 = spec.x * sw / 1000f - ox
            val y1 = spec.y * sh / 1000f - oy
            val x2 = spec.x2 * sw / 1000f - ox
            val y2 = spec.y2 * sh / 1000f - oy

            when (spec.kind) {
                "circle" -> {
                    val radius = 34f * d
                    canvas.drawCircle(x1, y1, radius, ringGlow)
                    canvas.drawCircle(x1, y1, radius, ringStroke)
                    drawCaption(canvas, spec.label, x1, y1 - radius)
                }
                "box" -> {
                    val l = minOf(x1, x2)
                    val r = maxOf(x1, x2).let { if (it - l < 44f * d) l + 88f * d else it }
                    val t = minOf(y1, y2)
                    val b = maxOf(y1, y2).let { if (it - t < 36f * d) t + 56f * d else it }
                    canvas.drawRoundRect(l, t, r, b, 12f * d, 12f * d, boxFill)
                    canvas.drawRoundRect(l, t, r, b, 12f * d, 12f * d, ringGlow)
                    canvas.drawRoundRect(l, t, r, b, 12f * d, 12f * d, ringStroke)
                    drawCaption(canvas, spec.label, (l + r) / 2f, t)
                }
                "arrow" -> {
                    canvas.drawLine(x1, y1, x2, y2, ringGlow)
                    canvas.drawLine(x1, y1, x2, y2, ringStroke)
                    val angle = kotlin.math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                    val headLen = 16f * d
                    val spread = Math.toRadians(28.0)
                    arrowPath.reset()
                    arrowPath.moveTo(x2, y2)
                    arrowPath.lineTo(
                        x2 - (headLen * kotlin.math.cos(angle - spread)).toFloat(),
                        y2 - (headLen * kotlin.math.sin(angle - spread)).toFloat()
                    )
                    arrowPath.lineTo(
                        x2 - (headLen * kotlin.math.cos(angle + spread)).toFloat(),
                        y2 - (headLen * kotlin.math.sin(angle + spread)).toFloat()
                    )
                    arrowPath.close()
                    canvas.drawPath(arrowPath, arrowHead)
                    drawCaption(canvas, spec.label, x1, y1)
                }
                "label" -> {
                    canvas.drawCircle(x1, y1, 7f * d, arrowHead)
                    drawCaption(canvas, spec.label, x1, y1)
                }
                "pen" -> {
                    // Freehand pen stroke: smooth curve through the points,
                    // click-through like every other annotation kind.
                    val pts = spec.points
                    if (pts.size >= 4 && pts.size % 2 == 0) {
                        penPath.reset()
                        fun px(i: Int) = pts[i] * sw / 1000f - ox
                        fun py(i: Int) = pts[i + 1] * sh / 1000f - oy
                        penPath.moveTo(px(0), py(0))
                        var i = 2
                        while (i + 3 < pts.size) {
                            val midX = (px(i) + px(i + 2)) / 2f
                            val midY = (py(i) + py(i + 2)) / 2f
                            penPath.quadTo(px(i), py(i), midX, midY)
                            i += 2
                        }
                        penPath.lineTo(px(pts.size - 2), py(pts.size - 2))
                        canvas.drawPath(penPath, ringGlow)
                        canvas.drawPath(penPath, ringStroke)
                        canvas.drawCircle(px(pts.size - 2), py(pts.size - 2), 5f * d, arrowHead)
                        var topI = 0
                        var k = 2
                        while (k < pts.size) {
                            if (pts[k + 1] < pts[topI + 1]) topI = k
                            k += 2
                        }
                        drawCaption(canvas, spec.label, px(topI), py(topI))
                    }
                }
            }
        }
    }
}
