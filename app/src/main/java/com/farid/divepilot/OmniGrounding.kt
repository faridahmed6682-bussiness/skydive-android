package com.farid.divepilot

/**
 * OmniParser-style grounding validation (pure Kotlin).
 *
 * OmniParser's value is turning a screenshot into a discrete set of labeled
 * boxes so the planner picks an element instead of guessing pixels. This
 * validator is the deterministic guard on the other side of that contract:
 *  - normalized 0..1000 coordinates outside the range are REJECTED, never
 *    clamped (a clamped 1400 -> 1000 silently taps the wrong edge control);
 *  - a point inside exactly one clickable box snaps to that box's centre;
 *  - nested boxes resolve to the smallest containing box, unless two
 *    same-size boxes overlap ambiguously, which is rejected;
 *  - a near miss snaps to the nearest clickable box only when it is
 *    unambiguously nearest;
 *  - element lists are de-duplicated (IoU / same label+centre) and capped.
 */

sealed class GroundingVerdict {
    data class Accepted(
        val x: Int,
        val y: Int,
        val element: ScreenElement?,
        val snapped: Boolean,
        val reason: String
    ) : GroundingVerdict()

    data class Rejected(val reason: String) : GroundingVerdict()
}

object OmniGroundingValidator {
    const val COORD_MIN = 0
    const val COORD_MAX = 1000

    fun isValidPoint(x: Int, y: Int): Boolean = x in COORD_MIN..COORD_MAX && y in COORD_MIN..COORD_MAX

    private fun isInteractive(el: ScreenElement): Boolean =
        (el.kind == "button" || el.kind == "input") && !el.state.contains("disabled") &&
            el.right > el.left && el.bottom > el.top &&
            // Partially offscreen boxes (scrollable lists, Omni boxes at
            // the edge) still count when they overlap the screen; only
            // fully-offscreen boxes are unusable.
            el.right > COORD_MIN && el.bottom > COORD_MIN &&
            el.left < COORD_MAX && el.top < COORD_MAX

    /** Intersect a box with the screen; null when fully offscreen. */
    fun clipToScreen(el: ScreenElement): ScreenElement? {
        val l = el.left.coerceIn(COORD_MIN, COORD_MAX)
        val t = el.top.coerceIn(COORD_MIN, COORD_MAX)
        val r = el.right.coerceIn(COORD_MIN, COORD_MAX)
        val b = el.bottom.coerceIn(COORD_MIN, COORD_MAX)
        if (r <= l || b <= t) return null
        if (l == el.left && t == el.top && r == el.right && b == el.bottom) return el
        return el.copy(
            left = l, top = t, right = r, bottom = b,
            cx = ((l + r) / 2).coerceIn(l, r),
            cy = ((t + b) / 2).coerceIn(t, b)
        )
    }

    private fun area(el: ScreenElement): Long =
        (el.right - el.left).toLong().coerceAtLeast(1L) *
            (el.bottom - el.top).toLong().coerceAtLeast(1L)

    private fun distSqToBox(x: Int, y: Int, el: ScreenElement): Int {
        val dx = when {
            x < el.left -> el.left - x
            x > el.right -> x - el.right
            else -> 0
        }
        val dy = when {
            y < el.top -> el.top - y
            y > el.bottom -> y - el.bottom
            else -> 0
        }
        return dx * dx + dy * dy
    }

    /**
     * Validate (and where safe, snap) a grounded point against known boxes.
     * [allowRawPoint] keeps canvas/game taps working when no box is near;
     * set it false for strict element-only grounding.
     */
    fun validateAndSnap(
        x: Int,
        y: Int,
        elements: List<ScreenElement>,
        maxSnapGap: Int = 35,
        allowRawPoint: Boolean = true
    ): GroundingVerdict {
        if (!isValidPoint(x, y)) {
            return GroundingVerdict.Rejected("coordinate_out_of_range:$x,$y")
        }
        val interactive = elements.filter { isInteractive(it) }
            .mapNotNull { clipToScreen(it) }
        if (interactive.isEmpty()) {
            return if (allowRawPoint) {
                GroundingVerdict.Accepted(x, y, null, snapped = false, reason = "raw_no_elements")
            } else {
                GroundingVerdict.Rejected("no_interactive_elements")
            }
        }

        val containing = interactive
            .filter { x in it.left..it.right && y in it.top..it.bottom }
            .sortedBy { area(it) }
        if (containing.isNotEmpty()) {
            val best = containing[0]
            val rival = containing.getOrNull(1)
            if (rival != null) {
                val bestArea = area(best).toDouble()
                val rivalArea = area(rival).toDouble()
                val similarSize = rivalArea <= bestArea * 1.25
                val centreGap = kotlin.math.abs(best.cx - rival.cx) +
                    kotlin.math.abs(best.cy - rival.cy)
                // Two same-size overlapping boxes with different centres:
                // guessing would tap the wrong control half the time.
                if (similarSize && centreGap > 40) {
                    return GroundingVerdict.Rejected(
                        "ambiguous_overlap:${best.id}/${rival.id}"
                    )
                }
            }
            return GroundingVerdict.Accepted(
                x = best.cx.coerceIn(best.left, best.right),
                y = best.cy.coerceIn(best.top, best.bottom),
                element = best,
                snapped = best.cx != x || best.cy != y,
                reason = "inside:${best.id}"
            )
        }

        val gap = maxSnapGap.coerceIn(0, 120)
        val ranked = interactive
            .map { it to distSqToBox(x, y, it) }
            .filter { (_, dSq) -> dSq in 1..(gap * gap) }
            .sortedBy { it.second }
        if (ranked.isNotEmpty()) {
            val (best, bestDist) = ranked[0]
            val rivalDist = ranked.getOrNull(1)?.second
            if (rivalDist != null && rivalDist <= bestDist + 144) {
                return GroundingVerdict.Rejected("ambiguous_nearest:${best.id}")
            }
            return GroundingVerdict.Accepted(
                x = best.cx.coerceIn(best.left, best.right),
                y = best.cy.coerceIn(best.top, best.bottom),
                element = best,
                snapped = true,
                reason = "nearest:${best.id}"
            )
        }

        return if (allowRawPoint) {
            GroundingVerdict.Accepted(x, y, null, snapped = false, reason = "raw_no_near_box")
        } else {
            GroundingVerdict.Rejected("no_box_within_snap_gap")
        }
    }

    /** Intersection-over-union of two normalized boxes, 0.0..1.0. */
    fun iou(a: ScreenElement, b: ScreenElement): Double {
        val ix = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
        val iy = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
        val inter = ix.toDouble() * iy.toDouble()
        if (inter <= 0.0) return 0.0
        val union = area(a).toDouble() + area(b).toDouble() - inter
        return if (union <= 0.0) 0.0 else inter / union
    }

    private fun normalizeLabel(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * De-duplicate parsed elements (OmniParser/OCR often emit the icon box and
     * its text box for the same control) and cap the list. Empty or
     * fully-offscreen boxes are dropped; partially-offscreen boxes are
     * clipped to their visible part. The labeled / interactive copy wins
     * over an unlabeled duplicate, and cap admission is by quality.
     */
    fun dedupeAndCap(elements: List<ScreenElement>, cap: Int = 50): List<ScreenElement> {
        // Ceiling matches the largest caller (AgentEngine combined
        // a11y+visual list, cap = 220): a lower ceiling silently dropped
        // 20 elements the caller explicitly asked to keep.
        val limit = cap.coerceIn(1, 220)
        // Clip partially-offscreen boxes to the screen (a half-visible list
        // row is still tappable at its visible centre); drop only boxes
        // that are empty or fully offscreen. Never invent a box.
        val clipped = elements.mapNotNull { el ->
            if (el.right <= el.left || el.bottom <= el.top) null
            else clipToScreen(el)?.let { c ->
                if (c.cx in c.left..c.right && c.cy in c.top..c.bottom) c
                else c.copy(cx = (c.left + c.right) / 2, cy = (c.top + c.bottom) / 2)
            }
        }
        // Interactive kind outranks label: the icon-button + text-label
        // duplicate pair must keep the BUTTON (validateAndSnap only taps
        // button/input), with the label merged in below. Generic source
        // tags (omniparser/ocr) are not a real resId identity.
        fun score(el: ScreenElement): Int =
            (if (el.kind == "button" || el.kind == "input") 8 else 0) +
                (if (el.label.isNotBlank()) 4 else 0) +
                (if (el.resId.isNotBlank() &&
                    el.resId != "omniparser" && el.resId != "ocr") 1 else 0)
        // Admission by quality, not arrival order: when the cap binds, a
        // labeled interactive control late in the list must not lose its
        // slot to unlabeled junk that arrived first. Kept elements are
        // returned in original order so prompt ids/order stay stable.
        val ranked = clipped.withIndex()
            .sortedWith(compareByDescending<IndexedValue<ScreenElement>> { score(it.value) }
                .thenBy { it.index })
        val kept = ArrayList<IndexedValue<ScreenElement>>()
        for (candidate in ranked) {
            val el = candidate.value
            val dupIndex = kept.indexOfFirst { existing ->
                iou(existing.value, el) >= 0.85 ||
                    (normalizeLabel(existing.value.label).isNotEmpty() &&
                        normalizeLabel(existing.value.label) == normalizeLabel(el.label) &&
                        kotlin.math.abs(existing.value.cx - el.cx) <= 12 &&
                        kotlin.math.abs(existing.value.cy - el.cy) <= 12)
            }
            if (dupIndex < 0) {
                if (kept.size < limit) kept.add(candidate)
            } else {
                // Merge duplicates: winner keeps its kind/bounds/id slot,
                // but inherits a label/resId it lacks from the loser, so a
                // kept unlabeled button gains its text twin's label.
                val existing = kept[dupIndex].value
                val winner = if (score(el) > score(existing)) el else existing
                val loser = if (winner === el) existing else el
                kept[dupIndex] = IndexedValue(
                    kept[dupIndex].index,
                    winner.copy(
                        id = existing.id,
                        label = winner.label.ifBlank { loser.label },
                        resId = if (winner.resId.isBlank() ||
                            winner.resId == "omniparser" || winner.resId == "ocr"
                        ) loser.resId else winner.resId
                    )
                )
            }
        }
        return kept.sortedBy { it.index }.map { it.value }.take(limit)
    }
}
