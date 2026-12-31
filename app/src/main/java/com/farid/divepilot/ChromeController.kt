package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Browser
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

enum class ChromeTabMode { REUSE, NEW_TAB }

data class ChromeOpenPlan(
    val allowed: Boolean,
    val url: String,
    val mode: ChromeTabMode,
    val preferChrome: Boolean,
    val tabGroupKey: String,
    val reason: String
)

data class ChromeTabEntry(
    val id: String,
    val label: String,
    val url: String,
    val domain: String,
    val group: String,
    val lastUsedMs: Long
)

sealed interface ChromeVoiceCommand {
    data class Open(val target: String, val mode: ChromeTabMode) : ChromeVoiceCommand
    data class TabAction(val action: String, val query: String = "") : ChromeVoiceCommand
    data class FindInPage(val query: String) : ChromeVoiceCommand
    data object ReadPage : ChromeVoiceCommand
}

/**
 * Pure JVM-testable smart URL/query planner, sensitive-site guard,
 * and zero-LLM Bangla/English Chrome command router.
 */
object ChromeIntentPlanner {
    private val sensitiveDomainTokens = listOf(
        "bkash", "nagad", "rocket", "upay", "dbbl", "dutchbangla", "bracbank",
        "citybank", "islami", "sslcommerz", "aamarpay", "shurjopay", "paypal",
        "stripe.com/pay", "payoneer", "paytm", "razorpay", "visa", "mastercard",
        "checkout", "payment", "banking", "netbanking", "bank.", "/bank",
        "accounts.google", "oauth", "login", "signin", "password", "otp",
        "2fa", "mfa", "wallet", "crypto"
    )
    private val bareDomainRegex = Regex("""^[a-zA-Z0-9-]+(\.[a-zA-Z0-9-]+)+(/.*)?$""")

    fun isSensitiveWebUrl(rawUrl: String): Boolean {
        val low = rawUrl.trim().lowercase(Locale.US)
        if (low.isBlank()) return false
        return sensitiveDomainTokens.any { it in low }
    }

    fun extractDomain(rawUrl: String): String {
        val noScheme = rawUrl.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .lowercase(Locale.US)
            .removePrefix("www.")
        return noScheme.take(64)
    }

    fun normalizeUrlOrQuery(rawInput: String): Pair<Boolean, String> {
        val s = rawInput.trim()
        if (s.isBlank()) return false to "empty_input"
        val low = s.lowercase(Locale.US)
        if (low.startsWith("javascript:") || low.startsWith("file:") ||
            low.startsWith("content:") || low.startsWith("data:") ||
            low.startsWith("intent:") || low.startsWith("http://") ||
            low.startsWith("ftp:") || low.startsWith("vbscript:") ||
            low.startsWith("blob:") || low.startsWith("about:") ||
            low.startsWith("chrome:")
        ) {
            return false to "blocked_scheme"
        }
        val candidate = when {
            low.startsWith("https://") -> s
            !s.contains(' ') && bareDomainRegex.matches(s) -> "https://$s"
            else -> {
                val q = URLEncoder.encode(s, "UTF-8")
                return true to "https://www.google.com/search?q=$q"
            }
        }
        val check = OpenUrlPolicy.validate(candidate)
        return if (check.allowed) true to check.normalizedUrl else false to check.reason
    }

    fun plan(
        input: String,
        mode: ChromeTabMode = ChromeTabMode.REUSE,
        preferChrome: Boolean = true,
        group: String = "default"
    ): ChromeOpenPlan {
        val (ok, value) = normalizeUrlOrQuery(input)
        val safeGroup = group.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "").ifBlank { "default" }
        return if (ok) {
            ChromeOpenPlan(true, value, mode, preferChrome, safeGroup, "ok")
        } else {
            ChromeOpenPlan(false, "", mode, preferChrome, safeGroup, value)
        }
    }

    /** Zero-LLM router for explicit Chrome commands (never steals unrelated app commands). */
    fun tryParseVoiceCommand(rawText: String): ChromeVoiceCommand? {
        val text = rawText.trim()
        if (text.length < 3 || text.length > 140) return null
        val low = text.lowercase(Locale.US)

        // Do not hijack other explicit app commands.
        val otherApps = listOf("youtube", "ইউটিউব", "whatsapp", "হোয়াটসঅ্যাপ", "facebook", "ফেসবুক", "maps", "ম্যাপ", "spotify", "telegram", "বিকাশ", "bkash", "nagad", "নগদ")
        if (otherApps.any { it in low } && "ক্রোম" !in text && "chrome" !in low && "ট্যাব" !in text && "tab" !in low) {
            return null
        }

        // Reload / Desktop site / Close / Read / Find in page
        if (Regex("(ট্যাব রিলোড|পেজ রিলোড|রিফ্রেশ|reload page|refresh chrome|reload tab)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return ChromeVoiceCommand.TabAction("reload")
        }
        if (Regex("(ডেস্কটপ সাইট|desktop site|desktop mode)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return ChromeVoiceCommand.TabAction("desktop_site")
        }
        if (Regex("(ট্যাব বন্ধ|close tab|close current tab)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return ChromeVoiceCommand.TabAction("close")
        }
        if (Regex("""^(?:ক্রোমে\s+)?(?:নতুন ট্যাব খোলো|নতুন ট্যাব|open new tab|new tab)(?:\s+করো)?$""", RegexOption.IGNORE_CASE).matches(text)) {
            return ChromeVoiceCommand.TabAction("new")
        }
        if (Regex("(এই পেজ পড়ো|এই পেজ পড়ো|পেজের সারসংক্ষেপ|read page|read this page|what page is this)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return ChromeVoiceCommand.ReadPage
        }
        Regex("""(?:পেজে খুঁজে বের করো|পেজে খোঁজো|পেজে খুঁজো|find in page)\s+(.+)""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
                return ChromeVoiceCommand.FindInPage(q)
            }
        Regex("""(?:আগের|স্বিচ|সুইচ|যাও)\s+(.+?)\s*(?:ট্যাবে|ট্যাব|tab)""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
                return ChromeVoiceCommand.TabAction("switch", q)
            }

        // Open URL or search inside Chrome (new tab vs reuse)
        val wantsNewTab = "নতুন ট্যাবে" in text || "আরেকটা ট্যাবে" in text || "new tab" in low
        val explicitChrome = "ক্রোমে" in text || "ক্রোম" in text || "chrome" in low || wantsNewTab
        if (explicitChrome) {
            val cleaned = text
                .replace(Regex("""(?:ক্রোমে|ক্রোম|নতুন ট্যাবে|আরেকটা ট্যাবে|খোলো|খুলো|দেখো|সার্চ করো|\bin new tab\b|\bon chrome\b|\bin chrome\b|\bnew tab\b|\bchrome\b|\bsearch\b|\bopen\b)""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (cleaned.isNotEmpty()) {
                return ChromeVoiceCommand.Open(
                    target = cleaned,
                    mode = if (wantsNewTab) ChromeTabMode.NEW_TAB else ChromeTabMode.REUSE
                )
            }
        }
        return null
    }
}

/** Pure JVM-testable bounded LRU memory of tabs DivePilot opened or visited. */
class ChromeTabMemory(private val maxEntries: Int = 24) {
    private val entries = ArrayList<ChromeTabEntry>()

    @Synchronized
    fun upsert(url: String, label: String = "", group: String = "default", nowMs: Long = System.currentTimeMillis()): ChromeTabEntry {
        val domain = ChromeIntentPlanner.extractDomain(url)
        val cleanLabel = label.trim().ifBlank { domain }.take(48)
        val existingIdx = entries.indexOfFirst { it.url.equals(url, ignoreCase = true) || (domain.isNotBlank() && it.domain == domain && it.group == group) }
        val entry = ChromeTabEntry(
            id = "tab_${(domain + "|" + group).hashCode().toUInt().toString(16)}",
            label = cleanLabel,
            url = url,
            domain = domain,
            group = group,
            lastUsedMs = nowMs
        )
        if (existingIdx >= 0) entries.removeAt(existingIdx)
        entries.add(0, entry)
        while (entries.size > maxEntries) entries.removeAt(entries.lastIndex)
        return entry
    }

    @Synchronized
    fun findByQuery(query: String): ChromeTabEntry? {
        val q = query.trim().lowercase(Locale.US)
        if (q.isBlank()) return entries.firstOrNull()
        return entries.firstOrNull {
            q in it.label.lowercase(Locale.US) ||
                q in it.domain.lowercase(Locale.US) ||
                q in it.url.lowercase(Locale.US) ||
                q in it.group.lowercase(Locale.US)
        }
    }

    @Synchronized
    fun removeByDomainOrId(key: String): Boolean {
        val k = key.trim().lowercase(Locale.US)
        return entries.removeAll { it.id.lowercase(Locale.US) == k || it.domain == k }
    }

    @Synchronized
    fun all(): List<ChromeTabEntry> = entries.toList()

    @Synchronized
    fun encode(): String = buildString {
        append('[')
        entries.forEachIndexed { idx, e ->
            if (idx > 0) append(',')
            append("""{"id":"""")
            append(esc(e.id)).append("""","label":"""").append(esc(e.label))
            append("""","url":"""").append(esc(e.url))
            append("""","domain":"""").append(esc(e.domain))
            append("""","group":"""").append(esc(e.group))
            append("""","t":""" ).append(e.lastUsedMs).append('}')
        }
        append(']')
    }

    @Synchronized
    fun loadEncoded(raw: String?) {
        if (raw.isNullOrBlank()) return
        entries.clear()
        var i = 0
        while (i < raw.length && entries.size < maxEntries) {
            val start = raw.indexOf('{', i)
            if (start < 0) break
            var depth = 0
            var inStr = false
            var escaped = false
            var end = -1
            for (j in start until raw.length) {
                val c = raw[j]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (c == '\\' && inStr) {
                    escaped = true
                    continue
                }
                if (c == '"') {
                    inStr = !inStr
                    continue
                }
                if (!inStr) {
                    if (c == '{') depth++
                    else if (c == '}') {
                        depth--
                        if (depth == 0) {
                            end = j
                            break
                        }
                    }
                }
            }
            if (end < 0) break
            val o = raw.substring(start, end + 1)
            i = end + 1
            val url = ActionParser.stringField(o, "url")?.takeIf { OpenUrlPolicy.validate(it).allowed } ?: continue
            val id = ActionParser.stringField(o, "id").orEmpty().ifBlank { "tab_${url.hashCode().toUInt().toString(16)}" }
            val label = ActionParser.stringField(o, "label").orEmpty()
            val domain = ActionParser.stringField(o, "domain").orEmpty().ifBlank { ChromeIntentPlanner.extractDomain(url) }
            val group = ActionParser.stringField(o, "group").orEmpty().ifBlank { "default" }
            val t = ActionParser.doubleField(o, "t")?.toLong() ?: 0L
            entries.add(ChromeTabEntry(id, label, url, domain, group, t))
        }
    }

    private fun esc(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")
        .replace("\r", " ")
        .replace("\t", " ")
}

/**
 * Smart Android Chrome Automation Specialist:
 * - Level 1: Tab-reuse / new-tab intent routing + Chrome lock (prevents App Link hijacking)
 * - Level 2: Chrome Accessibility controls (new/close/switch/reload/desktop/find-in-page/read-page,
 *            progress-bar wait, null-node IPC retry, safe popup dismissal)
 * - Optional Level 3: Delegates tab listing/opening to ChromeCdpBridge when enabled & ready.
 */
object ChromeController {
    const val CHROME_PKG = "com.android.chrome"
    private const val PREFS = "divepilot_chrome_tabs"
    private const val KEY_TABS = "tabs_json"

    private val memory = ChromeTabMemory(24)
    @Volatile private var memoryLoaded = false

    private val safeDismissLabels = listOf(
        "not now", "no thanks", "dismiss", "close", "skip", "maybe later",
        "reject all", "decline", "later", "পরে", "এখন নয়", "এখন নয়", "বন্ধ করুন", "না"
    )

    private fun ensureMemory(context: Context) {
        if (memoryLoaded) return
        synchronized(this) {
            if (memoryLoaded) return
            try {
                val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_TABS, null)
                memory.loadEncoded(raw)
            } catch (_: Exception) {}
            memoryLoaded = true
        }
    }

    private fun saveMemory(context: Context) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_TABS, memory.encode()).apply()
        } catch (_: Exception) {}
    }

    fun isChromeInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(CHROME_PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun isChromeForeground(): Boolean {
        val pkg = PilotAccessibilityService.currentPackage
        return pkg == CHROME_PKG || pkg.startsWith("com.chrome.")
    }

    fun trackedTabs(context: Context): List<ChromeTabEntry> {
        ensureMemory(context)
        return memory.all()
    }

    fun openSmart(
        context: Context,
        input: String,
        mode: ChromeTabMode = ChromeTabMode.REUSE,
        preferChrome: Boolean = true,
        group: String = "default",
        a11y: PilotAccessibilityService? = PilotAccessibilityService.instance
    ): JSONObject {
        ensureMemory(context)
        val plan = ChromeIntentPlanner.plan(input, mode, preferChrome, group)
        if (!plan.allowed) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "chrome_open")
                .put("blocked", true)
                .put("reason", plan.reason)
                .put("error", "Blocked unsafe URL (${plan.reason}). Only safe https:// URLs or search queries are allowed.")
        }
        val appCtx = context.applicationContext
        val settings = Settings(appCtx)

        // Optional Level 3 Turbo Lane: use local CDP ONLY if user opted in, Shizuku ready, and URL is non-sensitive.
        if (settings.chromeCdpEnabled && mode == ChromeTabMode.NEW_TAB &&
            ChromeCdpProtocol.canAutomateUrl(plan.url) &&
            ChromeCdpBridge.openTabIfAvailable(appCtx, true, plan.url)
        ) {
            val entry = memory.upsert(plan.url, label = input.take(40), group = plan.tabGroupKey)
            saveMemory(appCtx)
            return JSONObject()
                .put("status", "success")
                .put("tool", "chrome_open")
                .put("lane", "cdp")
                .put("url", plan.url)
                .put("tabMode", mode.name.lowercase(Locale.US))
                .put("tabId", entry.id)
                .put("message", "Opened new tab via CDP Turbo Lane")
        }

        val beforeSeq = a11y?.currentUiSeq() ?: 0L
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(plan.url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (plan.preferChrome && isChromeInstalled(appCtx)) {
                    setPackage(CHROME_PKG)
                }
                // Reuse the same Chrome tab for the same group, or force a fresh tab id when NEW_TAB is requested.
                val appIdTag = if (plan.mode == ChromeTabMode.REUSE) {
                    "${appCtx.packageName}.grp.${plan.tabGroupKey}"
                } else {
                    "${appCtx.packageName}.tab.${System.currentTimeMillis()}"
                }
                putExtra(Browser.EXTRA_APPLICATION_ID, appIdTag)
            }
            appCtx.startActivity(intent)
            val loaded = if (a11y != null) waitForChromeReady(a11y, beforeSeq) else false
            val entry = memory.upsert(plan.url, label = input.take(40), group = plan.tabGroupKey)
            saveMemory(appCtx)
            JSONObject()
                .put("status", "success")
                .put("tool", "chrome_open")
                .put("lane", "intent")
                .put("url", plan.url)
                .put("domain", entry.domain)
                .put("tabMode", mode.name.lowercase(Locale.US))
                .put("tabId", entry.id)
                .put("chromeLocked", intent.`package` == CHROME_PKG)
                .put("pageReady", loaded)
                .put("sensitive", ChromeIntentPlanner.isSensitiveWebUrl(plan.url))
                .put("message", if (mode == ChromeTabMode.NEW_TAB) "নতুন ট্যাবে খোলা হয়েছে" else "ক্রোম ট্যাবে খোলা হয়েছে")
        } catch (e: Exception) {
            JSONObject()
                .put("status", "failed")
                .put("tool", "chrome_open")
                .put("error", e.message ?: "Could not open Chrome URL")
        }
    }

    fun performTabAction(
        context: Context,
        a11y: PilotAccessibilityService?,
        action: String,
        query: String = ""
    ): JSONObject {
        ensureMemory(context)
        val act = action.trim().lowercase(Locale.US)
        if (act == "list_tabs") {
            val arr = JSONArray()
            for (t in memory.all()) {
                arr.put(JSONObject().put("id", t.id).put("label", t.label).put("url", t.url).put("domain", t.domain).put("group", t.group))
            }
            val cdpTabs = if (Settings(context.applicationContext).chromeCdpEnabled) {
                ChromeCdpBridge.listTabsIfAvailable(context.applicationContext, true)
            } else emptyList()
            val cdpArr = JSONArray()
            for (ct in cdpTabs) {
                cdpArr.put(JSONObject().put("id", ct.id).put("title", ct.title).put("url", ct.url))
            }
            return JSONObject()
                .put("status", "success")
                .put("tool", "chrome_tab_action")
                .put("action", act)
                .put("trackedTabs", arr)
                .put("cdpTabs", cdpArr)
                .put("message", "${memory.all().size}টি ট্যাব ট্র্যাক করা আছে")
        }
        if (act == "switch" && query.isNotBlank()) {
            val hit = memory.findByQuery(query)
            if (hit != null) {
                val res = openSmart(context, hit.url, ChromeTabMode.REUSE, preferChrome = true, group = hit.group, a11y = a11y)
                    .put("action", "switch")
                if (res.optString("status") == "success") {
                    res.put("message", "ট্যাবে সুইচ করা হয়েছে: ${hit.label}")
                }
                return res
            }
        }
        if (a11y == null) {
            return JSONObject()
                .put("status", "failed")
                .put("tool", "chrome_tab_action")
                .put("error", "Accessibility Service is not connected")
        }
        val beforeSeq = a11y.currentUiSeq()
        val ok = when (act) {
            "new" -> clickByResIdSuffix(a11y, listOf("new_tab_button", "home_button_new_tab")) ||
                (clickByResIdSuffix(a11y, listOf("tab_switcher_button")) &&
                    waitAndClick(a11y, listOf("new_tab_button", "tab_switcher_new_tab_button"), listOf("new tab", "নতুন ট্যাব")))
            "close" -> {
                if (clickByResIdSuffix(a11y, listOf("close_tab_button"))) true
                else {
                    clickByResIdSuffix(a11y, listOf("tab_switcher_button")) &&
                        waitAndClick(a11y, listOf("action_button", "close_tab_button"), listOf("close tab", "বন্ধ"))
                }
            }
            "reload" -> {
                clickByResIdSuffix(a11y, listOf("refresh_button")) ||
                    (clickByResIdSuffix(a11y, listOf("menu_button")) &&
                        waitAndClick(a11y, listOf("button_three", "menu_item_refresh"), listOf("reload", "refresh", "পুনরায় লোড")))
            }
            "desktop_site" -> {
                clickByResIdSuffix(a11y, listOf("menu_button")) &&
                    waitAndClick(a11y, listOf("btn_desktop_site", "request_desktop_site_id"), listOf("desktop site", "ডেস্কটপ সাইট"))
            }
            "back" -> a11y.back()
            "dismiss_popup" -> dismissSafePopup(a11y)
            else -> return JSONObject()
                .put("status", "failed")
                .put("tool", "chrome_tab_action")
                .put("error", "Unsupported chrome tab action '$act'. Use new/close/switch/reload/desktop_site/list_tabs/back/dismiss_popup.")
        }
        if (ok) waitForChromeReady(a11y, beforeSeq, capMs = 1500L)
        return JSONObject()
            .put("status", if (ok) "success" else "failed")
            .put("tool", "chrome_tab_action")
            .put("action", act)
            .put("message", if (ok) "ক্রোম অ্যাকশন সম্পন্ন ($act)" else "ক্রোম বাটন পাওয়া যায়নি ($act)")
    }

    fun findInPage(a11y: PilotAccessibilityService?, query: String): JSONObject {
        val q = query.trim().take(80)
        if (q.isBlank()) {
            return JSONObject().put("status", "failed").put("tool", "chrome_find_in_page").put("error", "query is empty")
        }
        if (a11y == null) {
            return JSONObject().put("status", "failed").put("tool", "chrome_find_in_page").put("error", "Accessibility Service is not connected")
        }
        val opened = clickByResIdSuffix(a11y, listOf("menu_button")) &&
            waitAndClick(a11y, listOf("find_in_page_id"), listOf("find in page", "পৃষ্ঠায় খুঁজুন", "পৃষ্ঠায় খুঁজুন"))
        if (!opened) {
            return JSONObject().put("status", "failed").put("tool", "chrome_find_in_page").put("error", "Could not open Chrome 'Find in page' menu")
        }
        try { Thread.sleep(220L) } catch (_: InterruptedException) {}
        val typed = setTextByResIdSuffix(a11y, listOf("find_query"), q)
        return JSONObject()
            .put("status", if (typed) "success" else "failed")
            .put("tool", "chrome_find_in_page")
            .put("query", q)
            .put("message", if (typed) "পেজে '$q' খোঁজা হচ্ছে" else "Find input পাওয়া যায়নি")
    }

    fun readPageInfo(context: Context, a11y: PilotAccessibilityService?): JSONObject {
        ensureMemory(context)
        if (a11y == null) {
            return JSONObject().put("status", "failed").put("tool", "chrome_read_page").put("error", "Accessibility Service is not connected")
        }
        val root = try { a11y.rootInActiveWindow } catch (_: Exception) { null }
            ?: return JSONObject().put("status", "failed").put("tool", "chrome_read_page").put("error", "No active window (loading)")
        var urlText = ""
        var loading = false
        val snippets = ArrayList<String>(10)
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 14 || snippets.size >= 10) return
            try {
                val res = n.viewIdResourceName.orEmpty().lowercase(Locale.US)
                val txt = n.text?.toString()?.trim().orEmpty()
                if (urlText.isEmpty() && ("url_bar" in res || "location_bar" in res) && txt.isNotBlank()) {
                    urlText = txt
                }
                if ("progress_bar" in res && n.isVisibleToUser) loading = true
                if (txt.length in 10..120 && "url_bar" !in res && snippets.none { it == txt }) {
                    snippets.add(SecretMasker.maskShort(txt, 100))
                }
            } catch (_: Exception) {}
            val cc = try { n.childCount } catch (_: Exception) { 0 }
            for (i in 0 until cc) {
                val child = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        val domain = ChromeIntentPlanner.extractDomain(urlText)
        val sensitive = ChromeIntentPlanner.isSensitiveWebUrl(urlText)
        val normalizedMemoryUrl = when {
            urlText.startsWith("https://", ignoreCase = true) -> urlText
            urlText.isNotBlank() && !urlText.contains(' ') && !urlText.contains("://") && domain.contains('.') -> "https://$urlText"
            else -> ""
        }
        if (normalizedMemoryUrl.isNotBlank() && OpenUrlPolicy.validate(normalizedMemoryUrl).allowed && !sensitive) {
            memory.upsert(normalizedMemoryUrl, label = snippets.firstOrNull().orEmpty().take(36))
            saveMemory(context)
        }
        return JSONObject()
            .put("status", "success")
            .put("tool", "chrome_read_page")
            .put("url", if (sensitive) "[protected-url]" else urlText)
            .put("domain", domain)
            .put("loading", loading)
            .put("sensitive", sensitive)
            .put("snippets", JSONArray(if (sensitive) emptyList<String>() else snippets))
            .put("message", if (sensitive) "নিরাপদ/ব্যাংকিং পেজ — তথ্য লুকানো হয়েছে" else if (urlText.isNotBlank()) "বর্তমান পেজ: $domain" else "পেজ তথ্য পড়া হয়েছে")
    }

    /** Wait for Chrome's IPC virtual tree & #progress_bar to settle cleanly (max ~2.4s). */
    fun waitForChromeReady(a11y: PilotAccessibilityService, beforeSeq: Long, capMs: Long = 2400L): Boolean {
        val start = System.currentTimeMillis()
        a11y.awaitQuietSettle(beforeSeq, SettlePolicy(quietMs = 140L, capMs = capMs.coerceAtMost(1800L)))
        while (System.currentTimeMillis() - start < capMs) {
            val root = try { a11y.rootInActiveWindow } catch (_: Exception) { null }
            if (root != null && !hasVisibleProgressBar(root, 0)) return true
            try { Thread.sleep(160L) } catch (_: InterruptedException) { break }
        }
        return false
    }

    /** Safely dismiss benign cookie/app-prompt banners (NEVER clicks Allow/Install/Pay/Accept). */
    fun dismissSafePopup(a11y: PilotAccessibilityService): Boolean {
        val root = try { a11y.rootInActiveWindow } catch (_: Exception) { null } ?: return false
        return findAndClickNode(root, emptyList(), safeDismissLabels, depth = 0)
    }

    private fun hasVisibleProgressBar(n: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (n == null || depth > 8) return false
        val hit = try {
            val res = n.viewIdResourceName.orEmpty().lowercase(Locale.US)
            "progress_bar" in res && n.isVisibleToUser
        } catch (_: Exception) {
            false
        }
        if (hit) return true
        val cc = try { n.childCount } catch (_: Exception) { 0 }
        for (i in 0 until cc) {
            val c = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
            if (hasVisibleProgressBar(c, depth + 1)) return true
        }
        return false
    }

    private fun clickByResIdSuffix(a11y: PilotAccessibilityService, suffixes: List<String>): Boolean {
        for (attempt in 0..1) {
            val root = try { a11y.rootInActiveWindow } catch (_: Exception) { null }
            if (root != null && findAndClickNode(root, suffixes, emptyList(), 0)) return true
            if (attempt == 0) try { Thread.sleep(160L) } catch (_: InterruptedException) { break }
        }
        return false
    }

    private fun waitAndClick(a11y: PilotAccessibilityService, suffixes: List<String>, labels: List<String>): Boolean {
        for (i in 0..3) {
            val root = try { a11y.rootInActiveWindow } catch (_: Exception) { null }
            if (root != null && findAndClickNode(root, suffixes, labels, 0)) return true
            try { Thread.sleep(170L) } catch (_: InterruptedException) { break }
        }
        return false
    }

    private fun findAndClickNode(
        n: AccessibilityNodeInfo?,
        resSuffixes: List<String>,
        exactOrContainsLabels: List<String>,
        depth: Int
    ): Boolean {
        if (n == null || depth > 14) return false
        try {
            val res = n.viewIdResourceName.orEmpty().lowercase(Locale.US)
            val txt = n.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val desc = n.contentDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val resHit = resSuffixes.any { res.endsWith(it) || res.contains(":id/$it") }
            val lblHit = exactOrContainsLabels.any { lbl ->
                txt == lbl || desc == lbl || (lbl.length >= 5 && (lbl in txt || lbl in desc))
            }
            if ((resHit || lblHit) && n.isVisibleToUser) {
                var target: AccessibilityNodeInfo? = n
                var hops = 0
                while (target != null && !target.isClickable && hops < 3) {
                    target = target.parent; hops++
                }
                if (target != null && target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            val cc = n.childCount
            for (i in 0 until cc) {
                val c = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                if (findAndClickNode(c, resSuffixes, exactOrContainsLabels, depth + 1)) return true
            }
        } catch (_: Exception) {}
        return false
    }

    private fun setTextByResIdSuffix(a11y: PilotAccessibilityService, suffixes: List<String>, text: String): Boolean {
        val root = try { a11y.rootInActiveWindow } catch (_: Exception) { null } ?: return false
        fun walk(n: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (n == null || depth > 12) return false
            try {
                val res = n.viewIdResourceName.orEmpty().lowercase(Locale.US)
                if (suffixes.any { res.endsWith(it) || res.contains(":id/$it") } && n.isEditable) {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
                val cc = n.childCount
                for (i in 0 until cc) {
                    val c = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                    if (walk(c, depth + 1)) return true
                }
            } catch (_: Exception) {}
            return false
        }
        return walk(root, 0)
    }
}
