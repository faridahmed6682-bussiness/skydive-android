package com.farid.divepilot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Floating bubble (drag, tap = talk, long-press = STOP), status pill,
 * target annotation ring, and the approval card. All main-thread.
 */
class OverlayController(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var bubble: TextView? = null
    private var status: TextView? = null
    private var marker: View? = null
    private var pointer: PointerView? = null
    private var pointerParams: WindowManager.LayoutParams? = null
    private var pointerAnimator: ValueAnimator? = null
    private var pointerX = -1
    private var pointerY = -1
    private var approvalCard: LinearLayout? = null

    var onBubbleTap: (() -> Unit)? = null
    var onStop: (() -> Unit)? = null

    fun canDraw(): Boolean = AndroidSettings.canDrawOverlays(context)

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
        )
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    fun showBubble() {
        if (bubble != null || !canDraw()) return
        val tv = TextView(context).apply {
            text = "🪂"
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0EA5E9"))
                setStroke(dp(2), Color.WHITE)
            }
            contentDescription = "DivePilot bubble: tap to talk, long press to stop"
        }
        val p = params(dp(58), dp(58)).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12); y = dp(160)
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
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
                    p.x = (startX + dx).coerceIn(0, dm.widthPixels - dp(58))
                    p.y = (startY + dy).coerceIn(0, dm.heightPixels - dp(58))
                    try { wm.updateViewLayout(v, p) } catch (ex: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed && e.action == MotionEvent.ACTION_UP) {
                        onBubbleTap?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
        try { wm.addView(tv, p); bubble = tv } catch (e: Exception) {}
    }

    fun setBubbleVisible(visible: Boolean) {
        main.post { bubble?.visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE }
    }

    fun hideBubble() {
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        bubble = null
        hideStatus(); hideMarker(); hidePointer(); hideApproval()
    }

    fun showStatus(text: String) {
        main.post {
            if (!canDraw()) return@post
            if (status == null) {
                val tv = TextView(context).apply {
                    setTextColor(Color.WHITE); textSize = 13f
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(Color.parseColor("#E60B1220"))
                        setStroke(dp(1), Color.parseColor("#22D3EE"))
                    }
                }
                val p = params(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(36) }
                p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                try { wm.addView(tv, p); status = tv } catch (e: Exception) {}
            }
            status?.text = text
        }
    }

    fun hideStatus() {
        main.post {
            status?.let { try { wm.removeView(it) } catch (e: Exception) {} }
            status = null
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

    fun hideMarker() = main.post { hideMarkerNow() }


    /** Animated mouse-pointer cursor: glides to the target, then click-ripples. */
    fun animatePointer(px: Int, py: Int, label: String = "") {
        main.post {
            if (!canDraw()) return@post
            val view = ensurePointer() ?: return@post
            showMarker(px, py, label)
            val startX = if (pointerX >= 0) pointerX else px
            val startY = if (pointerY >= 0) pointerY else py
            pointerAnimator?.cancel()
            pointerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 520
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    // ease-out cubic for a natural mouse glide
                    val e = 1f - (1f - t) * (1f - t) * (1f - t)
                    val cx = (startX + (px - startX) * e).toInt()
                    val cy = (startY + (py - startY) * e).toInt()
                    movePointerWindow(view, cx, cy)
                }
                start()
            }
            pointerX = px; pointerY = py
        }
    }

    /** Click ripple at the pointer tip. */
    fun pointerClick(px: Int, py: Int) {
        main.post {
            val view = ensurePointer() ?: return@post
            movePointerWindow(view, px, py)
            pointerX = px; pointerY = py
            view.ripple()
        }
    }

    private fun ensurePointer(): PointerView? {
        pointer?.let { return it }
        val view = PointerView(context)
        val p = params(dp(64), dp(64)).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (pointerX >= 0) pointerX else dp(120)
            y = if (pointerY >= 0) pointerY else dp(240)
        }
        p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return try {
            wm.addView(view, p)
            pointer = view; pointerParams = p
            view
        } catch (e: Exception) { null }
    }

    private fun movePointerWindow(view: PointerView, px: Int, py: Int) {
        val p = pointerParams ?: return
        // Window top-left = tip position; the arrow tip is drawn at (6,4) inside.
        p.x = (px - dp(6)).coerceAtLeast(0)
        p.y = (py - dp(4)).coerceAtLeast(0)
        try { wm.updateViewLayout(view, p) } catch (e: Exception) {}
    }

    fun hidePointer() {
        main.post {
            pointerAnimator?.cancel(); pointerAnimator = null
            pointer?.let { try { wm.removeView(it) } catch (e: Exception) {} }
            pointer = null; pointerParams = null
        }
    }

    /** Arrow cursor with click ripple, drawn in a 64dp overlay window. */
    private class PointerView(context: Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.FILL
            setShadowLayer(6f, 2f, 3f, Color.argb(160, 0, 0, 0))
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3.5f
            strokeJoin = Paint.Join.ROUND
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE"); style = Paint.Style.STROKE; strokeWidth = 5f
        }
        private var rippleT = 1f
        private var rippleAnimator: ValueAnimator? = null

        fun ripple() {
            rippleAnimator?.cancel()
            rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 420
                addUpdateListener { rippleT = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            if (rippleT < 1f) {
                ripplePaint.alpha = ((1f - rippleT) * 220).toInt()
                canvas.drawCircle(6f * d, 4f * d, (6f + rippleT * 26f) * d, ripplePaint)
            }
            // Classic mouse arrow, tip at (6,4)dp.
            val path = Path().apply {
                moveTo(6f * d, 4f * d)
                lineTo(6f * d, 34f * d)
                lineTo(14.5f * d, 26.5f * d)
                lineTo(19.5f * d, 40f * d)
                lineTo(25f * d, 37.5f * d)
                lineTo(20f * d, 24f * d)
                lineTo(30f * d, 24f * d)
                close()
            }
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
        }
    }

    /** Approval gate card. Callback on main thread. */
    fun askApproval(title: String, detail: String, onResult: (Boolean) -> Unit) {
        main.post {
            hideApprovalNow()
            if (!canDraw()) { onResult(false); return@post }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.parseColor("#111827"))
                    setStroke(dp(2), Color.parseColor("#F59E0B"))
                }
            }
            card.addView(TextView(context).apply {
                text = "⚠️ অনুমতি লাগবে"; setTextColor(Color.parseColor("#F59E0B")); textSize = 17f
            })
            card.addView(TextView(context).apply {
                text = title.take(200); setTextColor(Color.WHITE); textSize = 16f; maxLines = 4
                setPadding(0, dp(8), 0, 0)
            })
            if (detail.isNotBlank()) card.addView(TextView(context).apply {
                text = detail.take(300); setTextColor(Color.parseColor("#CBD5E1")); textSize = 14f; maxLines = 5
                setPadding(0, dp(6), 0, 0)
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(14), 0, 0)
            }
            row.addView(Button(context).apply {
                text = "✅ হ্যাঁ, করো"
                setOnClickListener { hideApprovalNow(); onResult(true) }
            })
            row.addView(Button(context).apply {
                text = "🛑 না, থামো"
                setOnClickListener { hideApprovalNow(); onResult(false) }
            })
            card.addView(row)
            val cardW = minOf(dp(320), context.resources.displayMetrics.widthPixels - dp(32))
            val p = params(cardW, WindowManager.LayoutParams.WRAP_CONTENT, focusable = true)
                .apply { gravity = Gravity.CENTER }
            try { wm.addView(card, p); approvalCard = card } catch (e: Exception) { onResult(false) }
        }
    }

    private fun hideApprovalNow() {
        approvalCard?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        approvalCard = null
    }

    fun hideApproval() = main.post { hideApprovalNow() }
}
