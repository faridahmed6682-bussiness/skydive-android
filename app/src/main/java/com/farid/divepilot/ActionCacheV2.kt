package com.farid.divepilot

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure JVM-testable universal screen fingerprinting & device-independent zone helper
 * for SkydiveActionCache v2. Works cleanly across any Android screen size, notch,
 * aspect ratio, foldable, or OEM skin.
 */
object ActionCacheScreenFingerprint {
    private val digitsRunRe = Regex("""\d{3,}""")

    /** Maps normalized 0..1000 coordinates into a 3x3 universal zone (TL..BR). */
    fun zoneOf(x: Int, y: Int): String {
        if (x !in 0..1000 || y !in 0..1000) return ""
        val col = when {
            x < 333 -> 'L'
            x > 666 -> 'R'
            else -> 'C'
        }
        val row = when {
            y < 300 -> 'T'
            y > 720 -> 'B'
            else -> 'M'
        }
        return "$row$col"
    }

    /**
     * Builds a collision-resistant screen fingerprint distinguishing screens that share
     * the same top bar (e.g. Facebook Feed vs Search vs Profile vs Settings).
     */
    fun build(
        pkg: String,
        activityName: String,
        elements: List<ScreenElement>,
        kbOpen: Boolean = false
    ): String {
        val parts = ArrayList<String>(12)
        val cleanAct = activityName.trim().substringAfterLast('.')
            .replace(Regex("""[^A-Za-z0-9_]"""), "")
            .lowercase()
            .take(32)
        if (cleanAct.length >= 3) parts.add("act=$cleanAct")

        // Capture active/selected tabs so Feed vs Reels vs Profile produce distinct keys.
        val selected = elements.asSequence()
            .filter {
                it.state.contains("selected", ignoreCase = true) ||
                    it.state.contains("checked", ignoreCase = true)
            }
            .mapNotNull { el ->
                val raw = el.resId.ifBlank { el.label }.trim().lowercase()
                    .replace('|', ' ')
                if (raw.length in 2..24 && !digitsRunRe.containsMatchIn(raw) &&
                    TrainingPrivacy.isSafeLabel(raw)
                ) raw else null
            }
            .distinct()
            .take(2)
            .toList()
        for (s in selected) parts.add("sel=$s")

        if (kbOpen) parts.add("kb=1")
        if (ZeroLlmAntiLoop.hasOpenSearchInput(elements)) parts.add("srch=1")

        // Up to 8 stable structural anchors (resIds first, then top/bottom chrome & buttons).
        val anchors = elements.sortedBy { el ->
            when {
                el.resId.isNotBlank() && (el.cy <= 180 || el.cy >= 820) -> 0
                el.resId.isNotBlank() -> 1
                el.kind == "button" || el.kind == "input" -> 2
                else -> 3
            }
        }.asSequence()
            .mapNotNull { el ->
                val raw = el.resId.ifBlank { el.label }.trim().lowercase()
                    .replace('|', ' ')
                if (raw.length in 2..28 && !digitsRunRe.containsMatchIn(raw) &&
                    TrainingPrivacy.isSafeLabel(raw)
                ) raw else null
            }
            .distinct()
            .take(8)
            .toList()
        parts.addAll(anchors)
        return parts.joinToString("|").take(240)
    }

    /**
     * Structural chrome-only fingerprint (immune to dynamic feed posts, unread counts, timestamps).
     * Combines Activity + selected tab + keyboard/search flags + top/bottom stable resource-IDs only.
     */
    fun buildStable(
        pkg: String,
        activityName: String,
        elements: List<ScreenElement>,
        kbOpen: Boolean = false
    ): String {
        val parts = ArrayList<String>(10)
        val cleanAct = activityName.trim().substringAfterLast('.')
            .replace(Regex("""[^A-Za-z0-9_]"""), "")
            .lowercase()
            .take(32)
        if (cleanAct.length >= 3) parts.add("act=$cleanAct")

        val selected = elements.asSequence()
            .filter {
                it.state.contains("selected", ignoreCase = true) ||
                    it.state.contains("checked", ignoreCase = true)
            }
            .mapNotNull { el ->
                val raw = el.resId.trim().lowercase().replace('|', ' ')
                if (raw.length in 2..28 && !digitsRunRe.containsMatchIn(raw)) raw else null
            }
            .distinct()
            .take(2)
            .toList()
        for (s in selected) parts.add("sel=$s")

        if (kbOpen) parts.add("kb=1")
        if (ZeroLlmAntiLoop.hasOpenSearchInput(elements)) parts.add("srch=1")

        // Only top/bottom structural resource-IDs (never volatile middle-screen feed text).
        val chromeRes = elements.asSequence()
            .filter { it.resId.isNotBlank() && (it.cy <= 220 || it.cy >= 780) }
            .map { el ->
                val z = zoneOf(el.cx, el.cy)
                val clean = el.resId.trim().substringAfterLast('/').lowercase().replace('|', ' ')
                if (clean.length in 2..28 && !digitsRunRe.containsMatchIn(clean)) "$z:$clean" else ""
            }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .take(6)
            .toList()
        parts.addAll(chromeRes)
        return parts.joinToString("|").take(200)
    }

    /** Classifies the real post-action state transition for self-verifying Action Cache replay. */
    fun classifyOutcome(
        beforePkg: String,
        afterPkg: String,
        beforeElems: List<ScreenElement>,
        afterElems: List<ScreenElement>,
        beforeKb: Boolean,
        afterKb: Boolean
    ): String {
        if (beforePkg.isNotBlank() && afterPkg.isNotBlank() && !beforePkg.equals(afterPkg, ignoreCase = true)) {
            return "pkg_changed"
        }
        val beforeSearch = ZeroLlmAntiLoop.hasOpenSearchInput(beforeElems)
        val afterSearch = ZeroLlmAntiLoop.hasOpenSearchInput(afterElems)
        if (!beforeSearch && afterSearch) return "search_opened"
        if (!beforeKb && afterKb) return "kb_opened"

        val beforeSel = selectedTokens(beforeElems)
        val afterSel = selectedTokens(afterElems)
        if (afterSel.isNotEmpty() && beforeSel != afterSel) return "tab_changed"
        return "ui_changed"
    }

    /** Checks whether the observed post-tap outcome satisfies what the cached action promised. */
    fun outcomeMatches(expectedOutcome: String, actualOutcome: String, uiChanged: Boolean): Boolean {
        val exp = expectedOutcome.trim().lowercase()
        if (exp.isBlank() || exp == "ui_changed") return uiChanged
        if (exp == actualOutcome) return true
        // Opening search naturally implies keyboard/ui change in some apps; accept pkg_changed as higher transition
        if (exp == "search_opened" && actualOutcome in setOf("search_opened", "kb_opened", "pkg_changed")) return true
        if (exp == "kb_opened" && actualOutcome in setOf("kb_opened", "search_opened")) return true
        if (exp == "tab_changed" && actualOutcome in setOf("tab_changed", "pkg_changed")) return true
        return false
    }

    private fun selectedTokens(elems: List<ScreenElement>): Set<String> =
        elems.asSequence()
            .filter {
                it.state.contains("selected", ignoreCase = true) ||
                    it.state.contains("checked", ignoreCase = true)
            }
            .mapNotNull { el ->
                val raw = el.resId.ifBlank { el.label }.trim().lowercase()
                if (raw.length >= 2) raw else null
            }
            .toSet()
}

/** Zero-network helper to compute perceptual 64-bit dHashes for unlabeled icon buttons from an existing screen bitmap. */
object ActionCacheIconHashHelper {
    fun computeSingleHash(screenBitmap: android.graphics.Bitmap, el: ScreenElement): String {
        return try {
            val bw = screenBitmap.width
            val bh = screenBitmap.height
            if (bw < 32 || bh < 32) return ""
            val left = (el.left * bw / 1000).coerceIn(0, bw - 1)
            val top = (el.top * bh / 1000).coerceIn(0, bh - 1)
            val right = (el.right * bw / 1000).coerceIn(left + 1, bw)
            val bottom = (el.bottom * bh / 1000).coerceIn(top + 1, bh)
            val cw = right - left
            val ch = bottom - top
            if (cw < 10 || ch < 10 || cw > bw / 2 || ch > bh / 3) return ""
            val crop = android.graphics.Bitmap.createBitmap(screenBitmap, left, top, cw, ch)
            try {
                IconHash.computeFromBitmap(crop)
            } finally {
                if (crop !== screenBitmap) crop.recycle()
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun computeElementHashes(
        screenBitmap: android.graphics.Bitmap,
        elements: List<ScreenElement>,
        maxIcons: Int = 12
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val candidates = elements.asSequence()
            .filter { el ->
                (el.kind == "button" || el.kind == "input") &&
                    !el.state.contains("disabled", ignoreCase = true) &&
                    (el.right - el.left) in 18..260 &&
                    (el.bottom - el.top) in 18..180
            }
            .sortedBy { if (it.label.isBlank()) 0 else 1 }
            .take(maxIcons)
        for (el in candidates) {
            val h = computeSingleHash(screenBitmap, el)
            if (h.length == 16) out[el.id] = h
        }
        return out
    }
}

/**
 * Generalizes repeatable navigation/search goals into device-independent intent-template keys
 * so learning once (e.g. "tanvir কে search করো") automatically accelerates future queries
 * (e.g. "rakib কে search করো") with 0 LLM calls.
 * Never merges distinct person/chat names into one template key.
 */
object ActionCacheIntentTemplate {
    private val searchGoalRe = Regex(
        """(?i)(?:\b(?:search|find|look\s*up)\b|সার্চ|খুঁজুন|খুঁজে|খোঁজ)"""
    )
    private val openVerbRe = Regex(
        """(?i)(?:\b(?:open|go\s*to|switch\s*to|tap|click|show|view|check)\b|খোলো|যাও|ট্যাবে|দেখাও|দেখো|চাপো|ক্লিক|ট্যাপ)"""
    )
    private val tabPatterns: List<Pair<String, Regex>> = listOf(
        "intent:open_people_tab" to Regex("""(?i)(?:\bpeople\b|পিপল)"""),
        "intent:open_settings" to Regex("""(?i)(?:\b(?:settings|preferences)\b|সেটিংস)"""),
        "intent:open_reels" to Regex("""(?i)(?:\breels?\b|রিলস)"""),
        "intent:open_shorts" to Regex("""(?i)(?:\bshorts?\b|শর্টস)"""),
        "intent:open_notifications" to Regex("""(?i)(?:\bnotifications?\b|নোটিফিকেশন)"""),
        "intent:open_profile" to Regex("""(?i)(?:\b(?:profile|account)\b|প্রোফাইল|অ্যাকাউন্ট)"""),
        "intent:open_home" to Regex("""(?i)(?:\bhome\b|হোম)"""),
        "intent:open_groups" to Regex("""(?i)(?:\bgroups?\b|গ্রুপ)"""),
        "intent:open_pages" to Regex("""(?i)(?:\bpages?\b|পেজ)"""),
        "intent:open_videos" to Regex("""(?i)(?:\bvideos?\b|ভিডিও)"""),
        "intent:open_photos" to Regex("""(?i)(?:\b(?:photos?|gallery)\b|ছবি|ফটো|গ্যালারি)"""),
        "intent:open_messages" to Regex("""(?i)(?:\b(?:chats?|messages?|inbox)\b|চ্যাট|মেসেজ|ইনবক্স)"""),
        "intent:open_filter" to Regex("""(?i)(?:\bfilter\b|ফিল্টার)"""),
        "intent:open_sort" to Regex("""(?i)(?:\bsort\b|সাজান)"""),
        "intent:open_menu" to Regex("""(?i)(?:\bmenu\b|মেনু)""")
    )

    private val wsRe = Regex("""\s+""")
    private val batchOrCompoundRe = Regex(
        """(?i)(?:\b(?:add\s+friend|follow\s+\d+|send|reply|comment|message|type|write|pay|delete|remove|uninstall|buy|order)\b|ফ্রেন্ড\s*রিকুয়েস্ট|ফ্রেন্ড\s*রিকোয়েস্ট|অ্যাড\s*ফ্রেন্ড|মেসেজ\s*পাঠা|রিপ্লাই|কমেন্ট|পাঠাও|ডিলিট|পেমেন্ট)"""
    )

    /** Returns a reusable intent key (e.g. "intent:search_query") if safe, else null. */
    fun toTemplateKey(goal: String): String? {
        val clean = wsRe.replace(goal.trim().lowercase(), " ")
        if (clean.length < 2 || clean.length > 96) return null
        // Never collapse compound/batch/message/destructive goals into a generic navigation template.
        if (batchOrCompoundRe.containsMatchIn(clean)) return null
        val words = clean.split(' ')
        if (searchGoalRe.containsMatchIn(clean) && words.size <= 8) {
            return "intent:search_query"
        }
        if (words.size <= 5 || openVerbRe.containsMatchIn(clean)) {
            val hits = tabPatterns.filter { (_, re) -> re.containsMatchIn(clean) }
            if (hits.size == 1) return hits[0].first
        }
        return null
    }
}

/** Lightweight cached lookup of target app versionCode so app updates auto-re-verify cached taps. */
object AppVersionHelper {
    private data class CachedVer(val version: Long, val checkedAtMs: Long)
    private val cache = ConcurrentHashMap<String, CachedVer>()
    private const val TTL_MS = 60_000L

    fun getVersionCode(context: Context, pkg: String, nowMs: Long = System.currentTimeMillis()): Long {
        if (pkg.isBlank()) return 0L
        val hit = cache[pkg]
        if (hit != null && nowMs - hit.checkedAtMs < TTL_MS) return hit.version
        val ver = try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
        cache[pkg] = CachedVer(ver, nowMs)
        return ver
    }
}
