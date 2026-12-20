package com.farid.divepilot

import android.content.Context
import android.graphics.Color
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
    private var approvalCard: LinearLayout? = null

    var onBubbleTap: (() -> Unit)? = null
    var onStop: (() -> Unit)? = null

    fun canDraw(): Boolean = AndroidSettings.canDrawOverlays(context)

    private fun params(w: Int, h: Int, focusable: Boolean = false): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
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
        tv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > dp(8)) moved = true
                    p.x = startX + dx; p.y = startY + dy
                    try { wm.updateViewLayout(v, p) } catch (ex: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onBubbleTap?.invoke()
                    true
                }
                else -> false
            }
        }
        tv.setOnLongClickListener { onStop?.invoke(); true }
        try { wm.addView(tv, p); bubble = tv } catch (e: Exception) {}
    }

    fun hideBubble() {
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        bubble = null
        hideStatus(); hideMarker(); hideApproval()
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
                text = title; setTextColor(Color.WHITE); textSize = 16f
                setPadding(0, dp(8), 0, 0)
            })
            if (detail.isNotBlank()) card.addView(TextView(context).apply {
                text = detail; setTextColor(Color.parseColor("#CBD5E1")); textSize = 14f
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
            val p = params(dp(320), WindowManager.LayoutParams.WRAP_CONTENT, focusable = true)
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
