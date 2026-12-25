package com.farid.divepilot

import kotlin.math.cos
import kotlin.math.sin

/**
 * Clean-room pen (freehand stroke) annotation logic, inspired by the
 * Joyride idea of drawing on screen to show where to tap. No third-party
 * code is used; this is original DivePilot code.
 *
 * Points are a flat list of normalized coordinates: [x0, y0, x1, y1, ...]
 * with every value in 0..1000, matching LiveAnnotationSpec.
 */
object PenAnnotation {
    /** Hard cap so a model can never flood the overlay with a huge stroke. */
    const val MAX_POINTS = 64
    const val MIN_POINTS = 2

    /**
     * Validates and cleans a raw flat point list from the model.
     * Returns null when there are not enough usable points.
     * Out-of-range or odd-length input is rejected, consecutive duplicates dropped,
     * and the stroke is capped at [MAX_POINTS] points.
     */
    fun sanitize(raw: List<Int>): List<Int>? {
        if (raw.size < MIN_POINTS * 2 || raw.size % 2 != 0) return null
        if (raw.size > MAX_POINTS * 2) return null
        val out = ArrayList<Int>(minOf(raw.size, MAX_POINTS * 2))
        var i = 0
        while (i + 1 < raw.size && out.size < MAX_POINTS * 2) {
            val x = raw[i]
            val y = raw[i + 1]
            // Out-of-range model output is an error, not a corner point.
            if (x !in 0..1000 || y !in 0..1000) return null
            val n = out.size
            if (n < 2 || out[n - 2] != x || out[n - 1] != y) {
                out.add(x); out.add(y)
            }
            i += 2
        }
        return if (out.size >= MIN_POINTS * 2) out else null
    }

    /**
     * Hand-drawn style ellipse around a target, as a closed pen stroke.
     * Slight radius wobble keeps it looking like a pen circle instead of
     * a perfect geometric ring. Center/radii are normalized 0..1000.
     */
    fun ellipsePoints(
        cx: Int,
        cy: Int,
        radiusX: Int,
        radiusY: Int,
        segments: Int = 28
    ): List<Int> {
        val seg = segments.coerceIn(12, MAX_POINTS - 1)
        val rx = radiusX.coerceIn(8, 500)
        val ry = radiusY.coerceIn(8, 500)
        val out = ArrayList<Int>((seg + 1) * 2)
        for (s in 0..seg) {
            val t = s.toDouble() / seg.toDouble()
            val angle = t * 2.0 * Math.PI - Math.PI / 2.0
            // Deterministic gentle wobble: same input, same stroke.
            val wobble = 1.0 + 0.05 * sin(angle * 3.0 + 0.7)
            val x = (cx + rx * wobble * cos(angle)).toInt().coerceIn(0, 1000)
            val y = (cy + ry * wobble * sin(angle)).toInt().coerceIn(0, 1000)
            out.add(x); out.add(y)
        }
        return out
    }
}

/** Shared status for the Quick Settings tile and the home-screen widget. */
enum class QuickStartStatus { RUNNING, READY, SETUP_NEEDED }

object QuickStartPolicy {
    fun status(agentRunning: Boolean, accessibilityReady: Boolean): QuickStartStatus = when {
        agentRunning -> QuickStartStatus.RUNNING
        accessibilityReady -> QuickStartStatus.READY
        else -> QuickStartStatus.SETUP_NEEDED
    }
}
