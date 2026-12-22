package com.farid.divepilot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Pure JVM-testable 64-bit difference hash (dHash) and Hamming-distance matcher
 * for compact perceptual matching of unlabeled icon crops across minor brightness/AA jitter.
 */
object IconHash {
    /** Computes a 16-char hex dHash from a 9x8 (72-pixel) grayscale intensity array. */
    fun dHashFromGray9x8(gray: IntArray): String {
        if (gray.size < 72) return ""
        var bits = 0UL
        var bitIdx = 0
        for (row in 0 until 8) {
            val base = row * 9
            for (col in 0 until 8) {
                if (gray[base + col] > gray[base + col + 1]) {
                    bits = bits or (1UL shl bitIdx)
                }
                bitIdx++
            }
        }
        return bits.toString(16).padStart(16, '0')
    }

    /** Returns Hamming distance (0..64) between two 16-char hex dHashes, or 64 on invalid input. */
    fun hammingDistance(hexA: String, hexB: String): Int {
        if (hexA.length != 16 || hexB.length != 16) return 64
        val a = hexA.toULongOrNull(16) ?: return 64
        val b = hexB.toULongOrNull(16) ?: return 64
        return (a xor b).countOneBits()
    }

    /** Android helper: computes a 64-bit dHash directly from a cropped icon bitmap. */
    fun computeFromBitmap(crop: Bitmap): String {
        val scaled = Bitmap.createScaledBitmap(crop, 9, 8, true)
        return try {
            val pixels = IntArray(72)
            scaled.getPixels(pixels, 0, 9, 0, 0, 9, 8)
            val gray = IntArray(72) { i ->
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                (r * 299 + g * 587 + b * 114) / 1000
            }
            dHashFromGray9x8(gray)
        } finally {
            if (scaled !== crop) scaled.recycle()
        }
    }
}

/** Sanitizes model-returned icon labels so cached entries stay short, clean, and safe. */
object IconLabelSanitizer {
    private val badWords = setOf(
        "unknown", "none", "null", "n/a", "icon", "button", "image", "unclear", "?", ""
    )
    private val blockedSafetyWords = setOf(
        "pay", "password", "otp", "pin", "delete", "uninstall"
    )
    private val keepRe = Regex("""[^\p{L}\p{M}\p{N}\s\-_/]+""")
    private val wsRe = Regex("""\s+""")

    fun clean(raw: String): String {
        val trimmed = wsRe.replace(keepRe.replace(raw.lowercase().trim(), " "), " ").trim()
        if (trimmed.length < 2 || trimmed.length > 26) return ""
        if (trimmed in badWords) return ""
        val words = trimmed.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 3) return ""
        // Never allow cached icon hints to pretend to be verified safe labels for sensitive keywords.
        if (words.any { it in blockedSafetyWords }) return ""
        return words.joinToString(" ")
    }
}

/** Pure JVM-testable parser for Sprite Strip vision responses like {"e4":"search","e7":"send"}. */
object IconSpriteParser {
    fun parseLabels(raw: String, allowedIds: Set<String>): Map<String, String> {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start || allowedIds.isEmpty()) return emptyMap()
        val json = raw.substring(start, end + 1)
        val out = LinkedHashMap<String, String>()
        val pairRe = Regex(""""([a-zA-Z0-9]+)"\s*:\s*"([^"]{1,40})"""")
        for (match in pairRe.findAll(json)) {
            val id = match.groupValues[1].trim().lowercase()
            if (id !in allowedIds) continue
            val label = IconLabelSanitizer.clean(match.groupValues[2])
            if (label.isNotEmpty()) out[id] = label
        }
        return out
    }
}

/** Selects text-less clickable icon buttons worthy of Sprite Strip cropping/caching. */
object IconCandidateSelector {
    fun selectUnlabeledIcons(elements: List<ScreenElement>, maxIcons: Int = 10): List<ScreenElement> {
        if (elements.isEmpty()) return emptyList()
        val cap = maxIcons.coerceIn(1, 16)
        return elements
            .asSequence()
            .filter { el ->
                el.kind == "button" &&
                    el.label.isBlank() &&
                    !el.state.contains("disabled", ignoreCase = true) &&
                    !el.context.startsWith("icon:", ignoreCase = true) &&
                    (el.right - el.left) in 18..220 &&
                    (el.bottom - el.top) in 14..150 &&
                    el.cx in 0..1000 && el.cy in 0..1000
            }
            .sortedWith(compareBy<ScreenElement> { it.top / 35 }.thenBy { it.left })
            .take(cap)
            .toList()
    }

    /** True if the user's goal likely targets a common icon-only button (search, send, back, menu, etc.). */
    fun goalMentionsIconTarget(goal: String): Boolean {
        val g = goal.lowercase()
        val keywords = listOf(
            "icon", "আইকন", "search", "সার্চ", "খুঁজ", "send", "পাঠা", "সেন্ড",
            "menu", "মেনু", "more", "আরও", "three dot", "তিন ডট", "settings", "সেটিং",
            "back", "পিছনে", "পেছনে", "close", "বন্ধ", "share", "শেয়ার", "শেয়ার",
            "like", "লাইক", "camera", "ক্যামেরা", "mic", "মাইক", "call", "কল",
            "bookmark", "সেভ", "save", "add", "যোগ", "plus", "প্লাস", "notification", "নোটিফিকেশন"
        )
        return keywords.any { it in g }
    }

    /**
     * True when the tree already exposes a clearly matching labeled button/input for [goal],
     * meaning we should NOT waste ~1.5s probing unrelated unlabeled icons via a Sprite Strip LLM call.
     */
    fun hasStrongLabeledMatch(goal: String, elements: List<ScreenElement>, minScore: Int = 48): Boolean {
        if (goal.isBlank() || elements.isEmpty()) return false
        val labeledActionable = elements.filter {
            (it.kind == "button" || it.kind == "input") &&
                it.label.isNotBlank() &&
                !it.state.contains("disabled", ignoreCase = true)
        }
        if (labeledActionable.isEmpty()) return false
        val best = CandidateRanker.rank(labeledActionable, goal).firstOrNull() ?: return false
        return best.score >= minScore
    }

    /** Decides whether running a Sprite Strip vision probe is worth the latency on this step. */
    fun shouldRunSpriteProbe(
        goal: String,
        elements: List<ScreenElement>,
        remainingIcons: List<ScreenElement>,
        alreadyTriedThisScreen: Boolean
    ): Boolean {
        if (alreadyTriedThisScreen || remainingIcons.isEmpty()) return false
        if (hasStrongLabeledMatch(goal, elements)) return false
        return goalMentionsIconTarget(goal) || remainingIcons.size >= 3
    }
}

/**
 * Persistent local cache mapping `(pkg, resId, dHash)` -> concise icon label (e.g. "search", "send").
 * Thread-safe, bounded (max 400 entries), zero network cost on cache hits.
 */
object IconLabelCache {
    data class Entry(
        val pkg: String,
        val resId: String,
        val dHash: String,
        val label: String,
        @Volatile var lastUsedMs: Long
    )

    private const val MAX_ENTRIES = 400
    private const val MAX_HAMMING_DIST = 4
    private val byExact = ConcurrentHashMap<String, Entry>()
    @Volatile private var loaded = false
    @Volatile private var dirty = false

    private fun exactKey(pkg: String, resId: String, dHash: String): String =
        "${pkg.trim().lowercase()}|${resId.trim().lowercase()}|${dHash.trim().lowercase()}"

    fun loadOnce(file: File) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            loaded = true
            if (!file.exists()) return
            try {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val pkg = obj.optString("pkg").trim().lowercase()
                    val resId = obj.optString("resId").trim().lowercase()
                    val dHash = obj.optString("dHash").trim().lowercase()
                    val label = IconLabelSanitizer.clean(obj.optString("label"))
                    val ts = obj.optLong("ts", System.currentTimeMillis())
                    if (pkg.isNotEmpty() && label.isNotEmpty() && (dHash.length == 16 || resId.isNotEmpty())) {
                        byExact[exactKey(pkg, resId, dHash)] = Entry(pkg, resId, dHash, label, ts)
                    }
                }
            } catch (_: Exception) {
                // Corrupt cache file is safely ignored and rebuilt naturally.
            }
        }
    }

    fun saveIfDirty(file: File) {
        if (!dirty) return
        synchronized(this) {
            if (!dirty) return
            try {
                val arr = JSONArray()
                val sorted = byExact.values.sortedByDescending { it.lastUsedMs }.take(MAX_ENTRIES)
                for (e in sorted) {
                    arr.put(
                        JSONObject().apply {
                            put("pkg", e.pkg)
                            put("resId", e.resId)
                            put("dHash", e.dHash)
                            put("label", e.label)
                            put("ts", e.lastUsedMs)
                        }
                    )
                }
                file.writeText(arr.toString(), Charsets.UTF_8)
                dirty = false
            } catch (_: Exception) {}
        }
    }

    fun put(pkg: String, resId: String, dHash: String, rawLabel: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val cleanPkg = pkg.trim().lowercase()
        val cleanRes = resId.trim().lowercase()
        val cleanHash = dHash.trim().lowercase()
        val cleanLabel = IconLabelSanitizer.clean(rawLabel)
        if (cleanPkg.isEmpty() || cleanLabel.isEmpty()) return false
        if (cleanHash.length != 16 && cleanRes.isEmpty()) return false
        byExact[exactKey(cleanPkg, cleanRes, cleanHash)] = Entry(cleanPkg, cleanRes, cleanHash, cleanLabel, nowMs)
        dirty = true
        if (byExact.size > MAX_ENTRIES + 40) {
            val dropKeys = byExact.entries
                .sortedBy { it.value.lastUsedMs }
                .take(byExact.size - MAX_ENTRIES)
                .map { it.key }
            dropKeys.forEach { byExact.remove(it) }
        }
        return true
    }

    /** Looks up a learned label by exact key, then near dHash (<= 4 bits), then non-blank resId fallback. */
    fun lookup(pkg: String, resId: String, dHash: String, nowMs: Long = System.currentTimeMillis()): String? {
        val cleanPkg = pkg.trim().lowercase()
        val cleanRes = resId.trim().lowercase()
        val cleanHash = dHash.trim().lowercase()
        if (cleanPkg.isEmpty()) return null

        byExact[exactKey(cleanPkg, cleanRes, cleanHash)]?.let { hit ->
            hit.lastUsedMs = nowMs
            return hit.label
        }
        if (cleanHash.length == 16) {
            var best: Entry? = null
            var bestDist = MAX_HAMMING_DIST + 1
            for (e in byExact.values) {
                if (e.pkg != cleanPkg || e.dHash.length != 16) continue
                val d = IconHash.hammingDistance(cleanHash, e.dHash)
                if (d < bestDist) {
                    bestDist = d
                    best = e
                }
            }
            if (best != null) {
                best.lastUsedMs = nowMs
                return best.label
            }
        }
        if (cleanRes.length >= 4) {
            val resHit = byExact.values.firstOrNull { it.pkg == cleanPkg && it.resId == cleanRes }
            if (resHit != null) {
                resHit.lastUsedMs = nowMs
                return resHit.label
            }
        }
        return null
    }

    /** Cache-only fast path when no bitmap is available (matches by pkg + non-blank resId). */
    fun lookupByResIdOnly(pkg: String, resId: String): String? {
        val cleanPkg = pkg.trim().lowercase()
        val cleanRes = resId.trim().lowercase()
        if (cleanPkg.isEmpty() || cleanRes.length < 4) return null
        val hit = byExact.values.firstOrNull { it.pkg == cleanPkg && it.resId == cleanRes } ?: return null
        hit.lastUsedMs = System.currentTimeMillis()
        return hit.label
    }

    /** Clears in-memory cache (for deterministic unit tests). */
    fun clearForTest() {
        byExact.clear()
        dirty = false
        loaded = false
    }
}

/**
 * Builds a single tiny labeled Sprite Strip JPEG containing ONLY unknown text-less icon buttons,
 * saving ~75-85% tokens vs sending a full screenshot just to recognize icons.
 */
object IconSpriteBuilder {
    data class SpriteEntry(
        val id: String,
        val resId: String,
        val dHash: String,
        val hint: String
    )

    data class BuildResult(
        val cachedLabels: Map<String, String>,
        val unknownEntries: List<SpriteEntry>,
        val stripJpegBase64: String?
    )

    fun build(
        pkg: String,
        screenshot: Bitmap,
        elements: List<ScreenElement>,
        maxIcons: Int = 10
    ): BuildResult {
        val candidates = IconCandidateSelector.selectUnlabeledIcons(elements, maxIcons)
        if (candidates.isEmpty()) return BuildResult(emptyMap(), emptyList(), null)

        val imgW = screenshot.width
        val imgH = screenshot.height
        val cached = LinkedHashMap<String, String>()
        val unknownCrops = ArrayList<Pair<SpriteEntry, Bitmap>>()

        try {
            for (el in candidates) {
                val pxL = (el.left * imgW / 1000).coerceIn(0, (imgW - 2).coerceAtLeast(0))
                val pxT = (el.top * imgH / 1000).coerceIn(0, (imgH - 2).coerceAtLeast(0))
                val pxR = (el.right * imgW / 1000).coerceIn(pxL + 1, imgW)
                val pxB = (el.bottom * imgH / 1000).coerceIn(pxT + 1, imgH)
                val pad = 4
                val cl = (pxL - pad).coerceAtLeast(0)
                val ct = (pxT - pad).coerceAtLeast(0)
                val cw = (pxR + pad).coerceAtMost(imgW) - cl
                val ch = (pxB + pad).coerceAtMost(imgH) - ct
                if (cw < 8 || ch < 8) continue

                val crop = Bitmap.createBitmap(screenshot, cl, ct, cw, ch)
                val hash = IconHash.computeFromBitmap(crop)
                val hit = IconLabelCache.lookup(pkg, el.resId, hash)
                if (hit != null) {
                    cached[el.id] = hit
                    crop.recycle()
                } else {
                    unknownCrops.add(SpriteEntry(el.id, el.resId, hash, el.context) to crop)
                }
            }

            if (unknownCrops.isEmpty()) {
                return BuildResult(cached, emptyList(), null)
            }

            val cellSize = 68
            val labelBar = 20
            val gap = 6
            val cols = minOf(unknownCrops.size, 5)
            val rows = (unknownCrops.size + cols - 1) / cols
            val outW = cols * (cellSize + gap) + gap
            val outH = rows * (cellSize + labelBar + gap) + gap
            val sheet = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sheet)
            canvas.drawColor(Color.rgb(245, 245, 245))

            val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 214, 0) }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 14f
                isFakeBoldText = true
                textAlign = Paint.Align.CENTER
            }
            val borderPaint = Paint().apply {
                color = Color.rgb(90, 90, 90)
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
            }

            for ((idx, pair) in unknownCrops.withIndex()) {
                val (entry, crop) = pair
                val col = idx % cols
                val row = idx / cols
                val x = gap + col * (cellSize + gap)
                val y = gap + row * (cellSize + labelBar + gap)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + cellSize).toFloat(), (y + labelBar).toFloat(), headerPaint)
                canvas.drawText(entry.id, x + cellSize / 2f, y + labelBar - 5f, textPaint)
                val dst = Rect(x + 2, y + labelBar + 2, x + cellSize - 2, y + labelBar + cellSize - 2)
                canvas.drawBitmap(crop, null, dst, null)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + cellSize).toFloat(), (y + labelBar + cellSize).toFloat(), borderPaint)
            }

            val baos = ByteArrayOutputStream()
            sheet.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            sheet.recycle()
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            return BuildResult(cached, unknownCrops.map { it.first }, b64)
        } catch (_: Exception) {
            return BuildResult(cached, emptyList(), null)
        } finally {
            for ((_, crop) in unknownCrops) {
                if (!crop.isRecycled) crop.recycle()
            }
        }
    }

    /** Injects learned `icon:<label>` context hints without overwriting verified OS labels. */
    fun applyHints(elements: List<ScreenElement>, resolvedLabels: Map<String, String>): List<ScreenElement> {
        if (resolvedLabels.isEmpty()) return elements
        return elements.map { el ->
            val hint = resolvedLabels[el.id]
            if (hint.isNullOrBlank() || el.label.isNotBlank()) el
            else el.copy(context = "icon:$hint")
        }
    }
}
