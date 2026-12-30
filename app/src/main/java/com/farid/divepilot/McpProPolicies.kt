package com.farid.divepilot

/**
 * Pure JVM-testable policies for DivePilot's professional MCP tools:
 * - Bilingual Bengali/Banglish <-> English UI synonym matching
 * - Strict allowlists for `press_key` and `open_settings_panel`
 * - Safe validation for `run_skill`
 */
object McpBilingualMatcher {
    private val synonymGroups: List<Set<String>> = listOf(
        setOf("search", "find", "lookup", "সার্চ", "খুঁজো", "খুজো", "খুঁজুন", "অনুসন্ধান"),
        setOf("settings", "setting", "সেটিংস", "সেটিং"),
        setOf("send", "submit", "পাঠাও", "পাঠান", "সেন্ড"),
        setOf("close", "dismiss", "বন্ধ", "বন্ধ করুন", "ক্লোজ"),
        setOf("cancel", "বাতিল", "বাদ দাও", "ক্যানসেল"),
        setOf("home", "হোম"),
        setOf("back", "previous", "ফিরে", "পিছনে", "ব্যাক"),
        setOf("next", "continue", "পরবর্তী", "এগিয়ে", "চালিয়ে যাও", "নেক্সট"),
        setOf("allow", "accept", "agree", "অনুমতি", "এলাউ", "মঞ্জুর"),
        setOf("ok", "okay", "confirm", "done", "ঠিক আছে", "হ্যাঁ", "নিশ্চিত", "সম্পন্ন", "ওকে"),
        setOf("deny", "reject", "decline", "না", "প্রত্যাখ্যান", "ডিনাই"),
        setOf("share", "শেয়ার", "শেয়ার"),
        setOf("copy", "কপি"),
        setOf("paste", "পেস্ট"),
        setOf("play", "watch", "চালাও", "চালান", "প্লে", "দেখো"),
        setOf("pause", "বিরতি", "পজ"),
        setOf("stop", "থামাও", "থামান", "স্টপ"),
        setOf("delete", "remove", "মুছে", "মুছুন", "ডিলিট"),
        setOf("save", "keep", "সেভ", "সংরক্ষণ"),
        setOf("open", "launch", "খোলো", "খুলুন", "ওপেন"),
        setOf("skip", "later", "not now", "এড়িয়ে যাও", "পরে", "এখন নয়"),
        setOf("menu", "more", "options", "মেনু", "আরও"),
        setOf("profile", "account", "প্রোফাইল", "অ্যাকাউন্ট"),
        setOf("notifications", "notification", "নোটিফিকেশন", "বিজ্ঞপ্তি"),
        setOf("download", "ডাউনলোড"),
        setOf("update", "আপডেট"),
        setOf("refresh", "reload", "রিফ্রেশ", "রিলোড"),
        setOf("camera", "ক্যামেরা"),
        setOf("photo", "photos", "gallery", "ছবি", "গ্যালারি"),
        setOf("call", "কল", "ফোন"),
        setOf("message", "messages", "chat", "মেসেজ", "বার্তা", "চ্যাট"),
        setOf("video", "videos", "ভিডিও"),
        setOf("music", "song", "audio", "গান", "মিউজিক", "অডিও"),
        setOf("battery", "ব্যাটারি"),
        setOf("wifi", "wi-fi", "ওয়াইফাই", "ওয়াইফাই"),
        setOf("bluetooth", "ব্লুটুথ")
    )

    private val termToGroup: Map<String, Set<String>> = buildMap {
        for (group in synonymGroups) {
            for (term in group) {
                put(term, group)
            }
        }
    }

    /** Return lowercased query plus any direct bilingual synonyms from the same concept group. */
    fun expandTerms(rawQuery: String): Set<String> {
        val needle = rawQuery.trim().lowercase()
        if (needle.isEmpty()) return emptySet()
        val group = termToGroup[needle] ?: return setOf(needle)
        return group
    }

    /**
     * Match quality score (higher is better, 0 = no match):
     * 4 = exact literal match
     * 3 = literal substring match
     * 2 = exact bilingual synonym match
     * 1 = bilingual synonym substring match
     */
    fun matchScore(label: String, query: String, exact: Boolean = false): Int {
        val lbl = label.trim().lowercase()
        val q = query.trim().lowercase()
        if (lbl.isEmpty() || q.isEmpty() || lbl.startsWith("[redacted]")) return 0
        if (lbl == q) return 4
        if (!exact && q in lbl) return 3

        val synonyms = termToGroup[q] ?: return 0
        for (syn in synonyms) {
            if (syn == q) continue
            if (lbl == syn) return 2
        }
        if (!exact) {
            for (syn in synonyms) {
                if (syn == q || syn.length < 2) continue
                if (syn in lbl) return 1
            }
        }
        return 0
    }
}

object PressKeyPolicy {
    private val allowed = mapOf(
        "enter" to "enter",
        "return" to "enter",
        "search" to "search",
        "go" to "search",
        "delete" to "delete",
        "backspace" to "delete",
        "del" to "delete",
        "back" to "back",
        "home" to "home",
        "recents" to "recents",
        "overview" to "recents"
    )

    fun normalize(rawKey: String): String? = allowed[rawKey.trim().lowercase()]

    fun supportedKeys(): List<String> = listOf("enter", "search", "delete", "back", "home", "recents")
}

object OpenSettingsPanelPolicy {
    private val panelActions = mapOf(
        "main" to "android.settings.SETTINGS",
        "settings" to "android.settings.SETTINGS",
        "wifi" to "android.settings.WIFI_SETTINGS",
        "wi-fi" to "android.settings.WIFI_SETTINGS",
        "network" to "android.settings.WIRELESS_SETTINGS",
        "bluetooth" to "android.settings.BLUETOOTH_SETTINGS",
        "display" to "android.settings.DISPLAY_SETTINGS",
        "sound" to "android.settings.SOUND_SETTINGS",
        "battery" to "android.intent.action.POWER_USAGE_SUMMARY",
        "battery_optimization" to "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS",
        "app_info" to "android.settings.APPLICATION_DETAILS_SETTINGS",
        "apps" to "android.settings.APPLICATION_SETTINGS",
        "accessibility" to "android.settings.ACCESSIBILITY_SETTINGS",
        "developer" to "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
        "storage" to "android.settings.INTERNAL_STORAGE_SETTINGS",
        "date" to "android.settings.DATE_SETTINGS",
        "locale" to "android.settings.LOCALE_SETTINGS",
        "language" to "android.settings.LOCALE_SETTINGS"
    )

    data class Resolution(val panel: String, val action: String, val requiresAppUri: Boolean)

    fun resolve(rawPanel: String): Resolution? {
        val key = rawPanel.trim().lowercase().replace(' ', '_').replace('-', '_')
            .let { if (it == "wi_fi") "wifi" else it }
        val action = panelActions[key] ?: return null
        return Resolution(
            panel = key,
            action = action,
            requiresAppUri = key == "app_info"
        )
    }

    fun supportedPanels(): List<String> = panelActions.keys.sorted()
}

object SkillMatchPolicy {
    const val MAX_SKILLS_RETURNED = 30

    fun validateRunSkill(keyOrPrompt: String, slotValue: String): Pair<Boolean, String> {
        val target = keyOrPrompt.trim()
        if (target.isEmpty()) return false to "skill_key or prompt is required"
        if (slotValue.isNotBlank() && !McpActionCachePolicy.isSafeSlotValue(slotValue)) {
            return false to "query slot blocked by safety policy (OTP/PIN/password/banking terms)"
        }
        return true to "ok"
    }
}
