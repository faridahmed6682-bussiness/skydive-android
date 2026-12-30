package com.farid.divepilot

import android.content.Context
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Context-aware pointer visual style shown during automation actions. */
enum class PointerMode {
    ARROW,
    I_BEAM,
    GRAB,
    LONG_PRESS
}

/** Magnetic target-lock highlight bounding box (screen pixel coordinates). */
data class TargetLockRect(
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float,
    val label: String = "",
    val highRisk: Boolean = false
)

/** Pure JVM-testable critically-damped 2D spring state with continuous velocity carry-over. */
data class SpringCursorState(
    var x: Float = 0f,
    var y: Float = 0f,
    var vx: Float = 0f,
    var vy: Float = 0f
) {
    /**
     * Advance the critically-damped spring-damper toward ([targetX], [targetY]) by [dtSec].
     * Preserves velocity when redirected mid-flight (zero robotic stop-and-start jerks).
     * @return true when settled within [epsilonPx] and low velocity.
     */
    fun step(
        targetX: Float,
        targetY: Float,
        dtSec: Float,
        stiffness: Float = 380f,
        epsilonPx: Float = 1.25f
    ): Boolean {
        val dt = dtSec.coerceIn(0.001f, 0.032f)
        val omega = sqrt(stiffness.coerceIn(80f, 900f))
        val damping = 2f * omega // Critically damped: zero sloppy overshoot, silky glide.

        val dx = targetX - x
        val dy = targetY - y
        val ax = stiffness * dx - damping * vx
        val ay = stiffness * dy - damping * vy

        vx += ax * dt
        vy += ay * dt
        x += vx * dt
        y += vy * dt

        val dist = sqrt((targetX - x) * (targetX - x) + (targetY - y) * (targetY - y))
        val speed = sqrt(vx * vx + vy * vy)
        return if (dist <= epsilonPx && speed <= 18f) {
            x = targetX
            y = targetY
            vx = 0f
            vy = 0f
            true
        } else {
            false
        }
    }
}

/**
 * Pure JVM-testable helper for smart cursor ergonomics:
 * Fitts's-law adaptive stiffness, dynamic banking tilt from real spring velocity,
 * non-occluding arc side, and smart edge parking.
 */
object PointerSpringPhysics {
    /**
     * Higher stiffness for tiny nearby targets (crisp magnetic snap),
     * balanced fluid stiffness for cross-screen glides.
     */
    fun adaptiveStiffness(distancePx: Float, density: Float): Float {
        val d = density.coerceAtLeast(1f)
        val distDp = distancePx / d
        return when {
            distDp < 90f -> 560f
            distDp < 240f -> 430f
            distDp < 520f -> 340f
            else -> 290f
        }
    }

    /** Banking tilt derived smoothly from horizontal spring velocity. */
    fun velocityTiltDeg(vxPxPerSec: Float, vyPxPerSec: Float, density: Float): Float {
        val d = density.coerceAtLeast(1f)
        val speedDp = sqrt(vxPxPerSec * vxPxPerSec + vyPxPerSec * vyPxPerSec) / d
        if (speedDp < 120f) return 0f
        val norm = (vxPxPerSec / d) / 1900f
        return (norm * 13f).coerceIn(-12f, 12f)
    }

    /** Choose edge park position on the nearest side so the parked cursor never blocks center text. */
    fun edgeParkPosition(
        currentX: Float,
        currentY: Float,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float
    ): Pair<Float, Float> {
        val d = density.coerceAtLeast(1f)
        val margin = 10f * d
        val targetX = if (currentX < screenWidthPx * 0.5f) margin else max(margin, screenWidthPx - 20f * d)
        val targetY = currentY.coerceIn(72f * d, max(72f * d, screenHeightPx - 96f * d))
        return targetX to targetY
    }

    /**
     * Decide whether the floating label pill should render above or below the target lock box
     * so it stays inside the viewport and never covers the button itself.
     */
    fun labelAboveTarget(topPx: Float, density: Float): Boolean =
        topPx > 42f * density.coerceAtLeast(1f)

    /** Pure check: risky confirm/submit/send/pay button labels eligible for 1.5s abort countdown. */
    fun isHighRiskConfirmLabel(rawLabel: String): Boolean {
        val low = rawLabel.trim().lowercase()
        if (low.length < 2) return false
        val tokens = listOf(
            "pay", "payment", "confirm order", "place order", "checkout", "transfer",
            "send money", "cash out", "make payment", "delete account", "remove permanently",
            "uninstall", "factory reset", "submit", "পেমেন্ট", "টাকা পাঠা", "কনফার্ম অর্ডার",
            "ক্যাশ আউট", "সেন্ড মানি", "মুছে ফেল", "আনইনস্টল", "সাবমিট"
        )
        return tokens.any { it in low }
    }

    /** Format compact one-line speed pill label (e.g. `⚡ 0.8s • Tree` or `⚡ 1.1s • Cache`). */
    fun formatHudPill(elapsedMs: Long, tierLabel: String, actionLabel: String = ""): String {
        val secs = "%.1fs".format((elapsedMs.coerceAtLeast(1L)) / 1000.0)
        val cleanAction = actionLabel.trim().replace(Regex("\\s+"), " ").take(16)
        return buildString {
            append("⚡ ").append(secs)
            if (tierLabel.isNotBlank()) append(" • ").append(tierLabel)
            if (cleanAction.isNotBlank()) append(" • ").append(cleanAction)
        }
    }

    /** Clamp magnetic box dimensions cleanly within screen bounds with subtle breathing margin. */
    fun inflateBox(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        screenW: Int,
        screenH: Int,
        padPx: Float
    ): TargetLockRect {
        val l = min(left, right).toFloat() - padPx
        val t = min(top, bottom).toFloat() - padPx
        val r = max(left, right).toFloat() + padPx
        val b = max(top, bottom).toFloat() + padPx
        return TargetLockRect(
            leftPx = l.coerceIn(0f, screenW.toFloat()),
            topPx = t.coerceIn(0f, screenH.toFloat()),
            rightPx = r.coerceIn(0f, screenW.toFloat()),
            bottomPx = b.coerceIn(0f, screenH.toFloat())
        )
    }

    /** Simple velocity decay for safe pointer transition checks. */
    fun isMovingFast(vx: Float, vy: Float, density: Float): Boolean {
        val speedDp = sqrt(vx * vx + vy * vy) / density.coerceAtLeast(1f)
        return abs(speedDp) > 450f
    }
}

/**
 * Shared thread-safe bus so AgentEngine, McpBridgeToolExecutor, McpActionCache,
 * and MuseHandoff all drive the exact same OverlayController cursor, Target-Lock,
 * Micro-HUD pill, Abort Countdown, and Top-Docked PiP Bar.
 */
object SharedPointerHud {
    @Volatile private var ref: WeakReference<OverlayController>? = null

    fun attach(overlay: OverlayController) {
        ref = WeakReference(overlay)
    }

    fun get(context: Context? = null): OverlayController? {
        val existing = ref?.get()
        if (existing != null) return existing
        if (context == null) return null
        return try {
            OverlayController(context.applicationContext).also { attach(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun shouldShowMcpVisuals(context: Context): Boolean {
        val s = Settings(context.applicationContext)
        return s.mcpVisualOverlayEnabled && !s.stealthExecution
    }

    fun showMcpTargetAndGlide(
        context: Context,
        px: Int,
        py: Int,
        label: String,
        leftPx: Int = -1,
        topPx: Int = -1,
        rightPx: Int = -1,
        bottomPx: Int = -1,
        mode: PointerMode = PointerMode.ARROW,
        highRisk: Boolean = false
    ): Long {
        if (!shouldShowMcpVisuals(context)) return 0L
        val ov = get(context) ?: return 0L
        if (!ov.canDraw()) return 0L
        ov.setPointerMode(mode)
        if (leftPx >= 0 && topPx >= 0 && rightPx > leftPx && bottomPx > topPx) {
            ov.showTargetLock(leftPx, topPx, rightPx, bottomPx, label, highRisk)
        }
        return ov.animatePointer(px, py, label = "", fastPath = true, isDrag = mode == PointerMode.GRAB)
    }

    fun clickPulse(context: Context, px: Int, py: Int, clearLockAfterMs: Long = 260L) {
        if (!shouldShowMcpVisuals(context)) return
        val ov = get(context) ?: return
        if (!ov.canDraw()) return
        ov.pointerClick(px, py)
        if (clearLockAfterMs >= 0L) ov.clearTargetLock(clearLockAfterMs)
    }

    fun showStatusPill(context: Context, text: String, showStop: Boolean = true) {
        val s = Settings(context.applicationContext)
        if (s.stealthExecution || !s.mcpVisualOverlayEnabled) return
        val ov = get(context) ?: return
        if (!ov.canDraw()) return
        ov.showStatus(text, showStop = showStop)
        ov.updateTopPipStatus(text)
    }

    fun showAbortCountdownIfRisky(context: Context, label: String, durationMs: Long = 1500L): Boolean {
        val s = Settings(context.applicationContext)
        if (!s.confirmCountdownEnabled || s.stealthExecution || !s.mcpVisualOverlayEnabled) return true
        if (!PointerSpringPhysics.isHighRiskConfirmLabel(label)) return true
        val ov = get(context) ?: return true
        if (!ov.canDraw()) return true
        return ov.showAbortCountdownBlocking(label, durationMs)
    }

    fun setMode(context: Context, mode: PointerMode) {
        if (!shouldShowMcpVisuals(context)) return
        get(context)?.setPointerMode(mode)
    }
}
