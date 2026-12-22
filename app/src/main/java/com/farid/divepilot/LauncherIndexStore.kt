package com.farid.divepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class LauncherZone {
    HOME,
    DRAWER
}

data class IndexedAppIcon(
    val label: String,
    val normalizedLabel: String,
    val zone: LauncherZone,
    val page: Int,
    val cx: Int,
    val cy: Int,
    val updatedAtMs: Long = 0L
)

sealed class LauncherStep {
    data object GoHome : LauncherStep()
    data object OpenDrawer : LauncherStep()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : LauncherStep()
    data class Tap(val x: Int, val y: Int, val label: String) : LauncherStep()
}

sealed class VisualOpenResult {
    data class Opened(val appLabel: String, val zone: LauncherZone, val page: Int) : VisualOpenResult()
    data object NotIndexed : VisualOpenResult()
    data class StaleFallback(val reason: String) : VisualOpenResult()
}

/**
 * Pure JVM-testable planner & matcher for zero-API offline Home Screen / App Drawer navigation.
 * Keeps all icon filtering, Bengali/English alias matching, page signature dedupe, and scroll
 * step generation unit-testable without an Android device.
 */
object LauncherNavigationPlanner {
    private val noiseRe = Regex("[^\\p{L}\\p{M}\\p{N}\\s]+")
    private val wsRe = Regex("\\s+")
    private val stopWords = setOf(
        "open", "launch", "start", "app", "the", "my", "to", "in", "on", "go",
        "খুল", "খোল", "খুলো", "খুলে", "ওপেন", "কর", "করো", "করে", "চালু", "যাও", "ঢুক", "ঢোকো", "অ্যাপ", "এ্যাপ"
    )

    fun normalize(raw: String): String =
        wsRe.replace(noiseRe.replace(raw.lowercase().trim(), " "), " ").trim()

    /**
     * Identifies clean launcher app-icon nodes while ignoring full-screen wrappers,
     * widgets, search bars, and system status/navigation bar chrome.
     */
    fun isIconCandidate(el: ScreenElement): Boolean {
        val norm = normalize(el.label)
        if (norm.length < 2 || el.label.trim().length > 28) return false
        if (el.kind != "button" && el.kind != "text") return false
        if (el.cx !in 40..960 || el.cy !in 70..945) return false
        val bw = (el.right - el.left).coerceAtLeast(1)
        val bh = (el.bottom - el.top).coerceAtLeast(1)
        // Skip oversized widgets, search bars, banners, and root containers
        if (bw > 420 || bh > 320 || bw.toLong() * bh.toLong() > 95_000L) return false
        if (el.state.contains("disabled", ignoreCase = true)) return false
        // Skip common launcher chrome words that are not apps
        if (norm in setOf("search", "search apps", "ask anything", "google search", "সার্চ", "ফোল্ডার", "folder")) {
            return false
        }
        return true
    }

    /** Extracts clean icon records for one visible launcher page (deduped by label & proximity). */
    fun extractIcons(
        elems: List<ScreenElement>,
        zone: LauncherZone,
        page: Int,
        nowMs: Long = System.currentTimeMillis()
    ): List<IndexedAppIcon> {
        val out = ArrayList<IndexedAppIcon>()
        val seenKeys = HashSet<String>()
        for (el in elems) {
            if (!isIconCandidate(el)) continue
            val norm = normalize(el.label)
            val key = "${zone.name}|$page|$norm|${el.cx / 90}|${el.cy / 90}"
            if (seenKeys.add(key)) {
                out.add(
                    IndexedAppIcon(
                        label = el.label.trim(),
                        normalizedLabel = norm,
                        zone = zone,
                        page = page,
                        cx = el.cx,
                        cy = el.cy,
                        updatedAtMs = nowMs
                    )
                )
            }
        }
        return out
    }

    /** Deterministic page fingerprint to detect end-of-pages / end-of-drawer cleanly. */
    fun pageSignature(icons: List<IndexedAppIcon>): String =
        icons.map { "${it.normalizedLabel}@${it.cx / 80},${it.cy / 80}" }
            .sorted()
            .joinToString("|")

    /**
     * Matches a user goal (Bengali or English) against saved launcher icons.
     * Prefers HOME screen icons over DRAWER when tied (fewer swipes, faster open),
     * and longest/exact match first to avoid false substring hits.
     */
    fun findMatch(
        goal: String,
        icons: List<IndexedAppIcon>,
        aliases: List<Pair<List<String>, String>> = emptyList()
    ): IndexedAppIcon? {
        if (icons.isEmpty() || goal.isBlank()) return null
        val goalNorm = normalize(goal)
        if (goalNorm.isBlank()) return null

        // Build candidate target phrases: goal tokens + matching known Bengali/English aliases
        val targetPhrases = LinkedHashSet<String>()
        for ((names, _) in aliases) {
            val normNames = names.map { normalize(it) }.filter { it.length >= 2 }
            if (normNames.any { it in goalNorm }) {
                targetPhrases.addAll(normNames)
            }
        }
        val cleanedTokens = goalNorm.split(' ').filter { it.length >= 2 && it !in stopWords }
        if (cleanedTokens.isNotEmpty()) {
            targetPhrases.add(cleanedTokens.joinToString(" "))
            cleanedTokens.forEach { targetPhrases.add(it) }
        }

        // Exact normalized label match first (shortest path: HOME before DRAWER, lowest page)
        val exact = icons.filter { icon ->
            icon.normalizedLabel in targetPhrases || goalNorm == icon.normalizedLabel
        }.minWithOrNull(
            compareByDescending<IndexedAppIcon> { it.normalizedLabel.length }
                .thenBy { if (it.zone == LauncherZone.HOME) 0 else 1 }
                .thenBy { it.page }
        )
        if (exact != null) return exact

        // Whole-word containment match (longest icon label first)
        return icons.filter { icon ->
            val lbl = icon.normalizedLabel
            lbl.length >= 3 && (
                containsWordOrPhrase(goalNorm, lbl) ||
                    targetPhrases.any { p -> p.length >= 3 && containsWordOrPhrase(lbl, p) }
                )
        }.minWithOrNull(
            compareByDescending<IndexedAppIcon> { it.normalizedLabel.length }
                .thenBy { if (it.zone == LauncherZone.HOME) 0 else 1 }
                .thenBy { it.page }
        )
    }

    private fun containsWordOrPhrase(haystack: String, needle: String): Boolean {
        if (haystack == needle) return true
        val padded = " $haystack "
        return padded.contains(" $needle ")
    }

    /** Generates deterministic scroll + tap steps to reach [target] from anywhere on the phone. */
    fun planSteps(target: IndexedAppIcon): List<LauncherStep> {
        val steps = ArrayList<LauncherStep>()
        steps.add(LauncherStep.GoHome)
        val pages = target.page.coerceAtLeast(0)
        when (target.zone) {
            LauncherZone.HOME -> {
                repeat(pages) {
                    steps.add(LauncherStep.Swipe(x1 = 840, y1 = 520, x2 = 160, y2 = 520))
                }
            }
            LauncherZone.DRAWER -> {
                steps.add(LauncherStep.OpenDrawer)
                repeat(pages) {
                    steps.add(LauncherStep.Swipe(x1 = 500, y1 = 790, x2 = 500, y2 = 240))
                }
            }
        }
        steps.add(LauncherStep.Tap(target.cx, target.cy, target.label))
        return steps
    }
}

/**
 * Local SharedPreferences store for the offline Home Screen & App Drawer icon map.
 * Supports one-tap auto-scanning, zero-API visual gliding & clicking, and graceful stale fallback.
 */
class LauncherIndexStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("divepilot_launcher_index", Context.MODE_PRIVATE)

    fun all(): List<IndexedAppIcon> {
        val raw = prefs.getString(KEY_ICONS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val label = o.optString("label").trim()
                    val norm = o.optString("norm").ifBlank { LauncherNavigationPlanner.normalize(label) }
                    if (label.isBlank() || norm.isBlank()) continue
                    val zone = if (o.optString("zone") == LauncherZone.DRAWER.name) LauncherZone.DRAWER else LauncherZone.HOME
                    add(
                        IndexedAppIcon(
                            label = label,
                            normalizedLabel = norm,
                            zone = zone,
                            page = o.optInt("page", 0).coerceAtLeast(0),
                            cx = o.optInt("cx", 500).coerceIn(0, 1000),
                            cy = o.optInt("cy", 500).coerceIn(0, 1000),
                            updatedAtMs = o.optLong("updatedAt", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun count(): Int = all().distinctBy { it.normalizedLabel }.size

    fun lastScannedAtMs(): Long = prefs.getLong(KEY_LAST_SCAN, 0L)

    fun summary(): String {
        val items = all()
        if (items.isEmpty()) return "এখনো স্ক্যান করা হয়নি"
        val homeCount = items.filter { it.zone == LauncherZone.HOME }.distinctBy { it.normalizedLabel }.size
        val drawerCount = items.filter { it.zone == LauncherZone.DRAWER }.distinctBy { it.normalizedLabel }.size
        val total = items.distinctBy { it.normalizedLabel }.size
        return "মোট $total টি অ্যাপ সেভ (হোম $homeCount • ড্রয়ার $drawerCount)"
    }

    fun save(icons: List<IndexedAppIcon>, markScannedAtMs: Long = System.currentTimeMillis()) {
        val arr = JSONArray()
        for (icon in icons) {
            arr.put(
                JSONObject()
                    .put("label", icon.label)
                    .put("norm", icon.normalizedLabel)
                    .put("zone", icon.zone.name)
                    .put("page", icon.page)
                    .put("cx", icon.cx)
                    .put("cy", icon.cy)
                    .put("updatedAt", icon.updatedAtMs)
            )
        }
        prefs.edit()
            .putString(KEY_ICONS, arr.toString())
            .putLong(KEY_LAST_SCAN, markScannedAtMs)
            .apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_ICONS).remove(KEY_LAST_SCAN).apply()
    }

    fun findForGoal(goal: String): IndexedAppIcon? =
        LauncherNavigationPlanner.findMatch(goal, all(), AppLauncher.aliases)

    private fun upsertPage(zone: LauncherZone, page: Int, elems: List<ScreenElement>) {
        val fresh = LauncherNavigationPlanner.extractIcons(elems, zone, page)
        if (fresh.isEmpty()) return
        val kept = all().filterNot { it.zone == zone && it.page == page }
        save(kept + fresh, markScannedAtMs = lastScannedAtMs().takeIf { it > 0L } ?: System.currentTimeMillis())
    }

    /**
     * Walks the phone's Home Screen pages (left→right) and App Drawer (top→bottom) once,
     * saving every discovered app icon locally with zero API calls.
     */
    fun scanLauncher(
        a11y: PilotAccessibilityService,
        overlay: OverlayController,
        stealth: Boolean,
        maxHomePages: Int = 5,
        maxDrawerPages: Int = 6,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): Int {
        val (w, h) = a11y.realScreenSize()
        val collected = ArrayList<IndexedAppIcon>()
        val now = System.currentTimeMillis()

        // 1) Home screen pages (swipe right-to-left)
        onProgress("🏠 হোম স্ক্রিন স্ক্যান হচ্ছে…")
        a11y.home()
        Thread.sleep(650L)
        val seenHomeSigs = HashSet<String>()
        for (page in 0 until maxHomePages) {
            if (isCancelled()) break
            val elems = a11y.screenElements(limit = 220)
            val icons = LauncherNavigationPlanner.extractIcons(elems, LauncherZone.HOME, page, now)
            val sig = LauncherNavigationPlanner.pageSignature(icons)
            if (sig.isNotBlank() && !seenHomeSigs.add(sig)) break
            collected.addAll(icons)
            onProgress("🏠 হোম পেজ ${page + 1}: ${icons.size} টি আইকন")
            if (page + 1 < maxHomePages) {
                performAnimatedSwipe(
                    a11y, overlay, stealth,
                    sx = ClickPrecisionGuard.normToPx(840, w),
                    sy = ClickPrecisionGuard.normToPx(520, h),
                    ex = ClickPrecisionGuard.normToPx(160, w),
                    ey = ClickPrecisionGuard.normToPx(520, h)
                )
                Thread.sleep(520L)
            }
        }

        // 2) Return HOME and swipe up to open App Drawer (scroll down through pages)
        if (!isCancelled()) {
            onProgress("📂 অ্যাপ ড্রয়ার খোলা হচ্ছে…")
            a11y.home()
            Thread.sleep(480L)
            val homeSig = LauncherNavigationPlanner.pageSignature(
                LauncherNavigationPlanner.extractIcons(a11y.screenElements(limit = 220), LauncherZone.HOME, 0, now)
            )
            performAnimatedSwipe(
                a11y, overlay, stealth,
                sx = ClickPrecisionGuard.normToPx(500, w),
                sy = ClickPrecisionGuard.normToPx(820, h),
                ex = ClickPrecisionGuard.normToPx(500, w),
                ey = ClickPrecisionGuard.normToPx(240, h)
            )
            Thread.sleep(650L)
            val seenDrawerSigs = HashSet<String>()
            for (page in 0 until maxDrawerPages) {
                if (isCancelled()) break
                val elems = a11y.screenElements(limit = 240)
                val icons = LauncherNavigationPlanner.extractIcons(elems, LauncherZone.DRAWER, page, now)
                val sig = LauncherNavigationPlanner.pageSignature(icons)
                if (page == 0 && (sig.isBlank() || sig == homeSig)) {
                    // Launcher has no separate app drawer (all apps live on home pages)
                    break
                }
                if (sig.isNotBlank() && !seenDrawerSigs.add(sig)) break
                collected.addAll(icons)
                onProgress("📂 ড্রয়ার পেজ ${page + 1}: ${icons.size} টি আইকন")
                if (page + 1 < maxDrawerPages) {
                    performAnimatedSwipe(
                        a11y, overlay, stealth,
                        sx = ClickPrecisionGuard.normToPx(500, w),
                        sy = ClickPrecisionGuard.normToPx(790, h),
                        ex = ClickPrecisionGuard.normToPx(500, w),
                        ey = ClickPrecisionGuard.normToPx(240, h)
                    )
                    Thread.sleep(520L)
                }
            }
        }

        if (!isCancelled() && collected.isNotEmpty()) {
            save(collected, markScannedAtMs = now)
        }
        return collected.distinctBy { it.normalizedLabel }.size
    }

    /**
     * Scrolls the launcher using the saved offline icon map and clicks the app icon with the
     * Skydive mouse cursor — zero API calls. Falls back cleanly if the icon moved or isn't saved.
     */
    fun tryOpenVisually(
        goal: String,
        a11y: PilotAccessibilityService,
        overlay: OverlayController,
        stealth: Boolean,
        isCancelled: () -> Boolean = { false },
        onLog: (String) -> Unit = {}
    ): VisualOpenResult {
        val target = findForGoal(goal) ?: return VisualOpenResult.NotIndexed
        val (w, h) = a11y.realScreenSize()
        val steps = LauncherNavigationPlanner.planSteps(target)
        val zoneLabel = if (target.zone == LauncherZone.HOME) "হোম" else "ড্রয়ার"
        onLog("🗺️ অফলাইন ম্যাপে '${target.label}' পাওয়া গেছে ($zoneLabel পেজ ${target.page + 1})")

        for (step in steps) {
            if (isCancelled()) return VisualOpenResult.StaleFallback("cancelled")
            when (step) {
                is LauncherStep.GoHome -> {
                    a11y.home()
                    Thread.sleep(460L)
                }
                is LauncherStep.OpenDrawer -> {
                    performAnimatedSwipe(
                        a11y, overlay, stealth,
                        sx = ClickPrecisionGuard.normToPx(500, w),
                        sy = ClickPrecisionGuard.normToPx(820, h),
                        ex = ClickPrecisionGuard.normToPx(500, w),
                        ey = ClickPrecisionGuard.normToPx(240, h)
                    )
                    Thread.sleep(560L)
                }
                is LauncherStep.Swipe -> {
                    performAnimatedSwipe(
                        a11y, overlay, stealth,
                        sx = ClickPrecisionGuard.normToPx(step.x1, w),
                        sy = ClickPrecisionGuard.normToPx(step.y1, h),
                        ex = ClickPrecisionGuard.normToPx(step.x2, w),
                        ey = ClickPrecisionGuard.normToPx(step.y2, h)
                    )
                    Thread.sleep(440L)
                }
                is LauncherStep.Tap -> {
                    val liveElems = a11y.screenElements(limit = 240)
                    upsertPage(target.zone, target.page, liveElems)
                    val matchedLive = liveElems.firstOrNull { el ->
                        LauncherNavigationPlanner.isIconCandidate(el) &&
                            LauncherNavigationPlanner.normalize(el.label) == target.normalizedLabel
                    }
                    val finalNormX = matchedLive?.cx ?: step.x
                    val finalNormY = matchedLive?.cy ?: step.y
                    if (matchedLive == null) {
                        val nodeAtSaved = LauncherNavigationPlanner.normalize(
                            a11y.nodeTextAt(ClickPrecisionGuard.normToPx(step.x, w), ClickPrecisionGuard.normToPx(step.y, h))
                        )
                        if (nodeAtSaved.isNotBlank() && nodeAtSaved != target.normalizedLabel) {
                            return VisualOpenResult.StaleFallback("icon moved: saw '$nodeAtSaved'")
                        }
                    }
                    val px = ClickPrecisionGuard.normToPx(finalNormX, w)
                    val py = ClickPrecisionGuard.normToPx(finalNormY, h)
                    if (!stealth && overlay.canDraw()) {
                        val glideMs = overlay.animatePointer(px, py, fastPath = true)
                        if (glideMs > 0L) Thread.sleep(PointerMotion.remainingWaitMs(glideMs, 0L, fastPath = true))
                        overlay.pointerClick(px, py)
                    }
                    val latch = CountDownLatch(1)
                    var tapped = false
                    a11y.tap(px.toFloat(), py.toFloat(), longPress = false) { ok ->
                        tapped = ok; latch.countDown()
                    }
                    latch.await(900L, TimeUnit.MILLISECONDS)
                    if (!tapped) {
                        tapped = a11y.clickMatchingNode("", step.label, px, py, maxDistPx = 120) ||
                            a11y.clickAt(px, py)
                    }
                    return if (tapped) {
                        VisualOpenResult.Opened(target.label, target.zone, target.page)
                    } else {
                        VisualOpenResult.StaleFallback("tap failed")
                    }
                }
            }
        }
        return VisualOpenResult.StaleFallback("no tap step")
    }

    private fun performAnimatedSwipe(
        a11y: PilotAccessibilityService,
        overlay: OverlayController,
        stealth: Boolean,
        sx: Int,
        sy: Int,
        ex: Int,
        ey: Int
    ) {
        if (!stealth && overlay.canDraw()) {
            val leadMs = overlay.animatePointer(sx, sy, fastPath = true)
            if (leadMs > 0L) Thread.sleep(PointerMotion.remainingWaitMs(leadMs, 0L, fastPath = true))
            overlay.animatePointer(ex, ey, fastPath = true, isDrag = true)
        }
        val latch = CountDownLatch(1)
        a11y.swipe(sx.toFloat(), sy.toFloat(), ex.toFloat(), ey.toFloat()) { latch.countDown() }
        latch.await(950L, TimeUnit.MILLISECONDS)
    }

    companion object {
        private const val KEY_ICONS = "icons_json"
        private const val KEY_LAST_SCAN = "last_scan_ms"
    }
}
