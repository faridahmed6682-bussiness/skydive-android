package com.farid.divepilot

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings as AndroidSettings

/** Parsed direct Android Intent commands (pure + unit-testable). */
sealed class DirectCommand {
    data class YouTubeSearch(val query: String) : DirectCommand()
    data class MapsSearch(val query: String) : DirectCommand()
    data class WebSearch(val query: String) : DirectCommand()
    data class SettingsPage(val section: String) : DirectCommand()
    data class SetAlarm(val hour: Int, val minute: Int, val label: String = "") : DirectCommand()
    data class DialNumber(val digits: String) : DirectCommand()
}

object IntentCommandParser {
    private val trailingNoise = Regex(
        "(?i)\\s*(লিখে\\s*সার্চ\\s*করো|লিখে\\s*search\\s*করো|সার্চ\\s*করো|সার্চ\\s*কর|search\\s*করো|search\\s*কর|খোঁজো|খোঁজ|খুজো|দেখাও|search|find)\\s*$"
    )
    private val leadingAction = Regex("(?i)^\\s*(search\\s+for|search|find|সার্চ|খোঁজো)\\s+")

    private fun cleanQuery(raw: String): String = raw
        .replace(trailingNoise, "")
        .replace(leadingAction, "")
        .replace(Regex("^(?:for|on|in|এ|তে|-এ|-তে)\\s+", RegexOption.IGNORE_CASE), "")
        .trim(' ', '-', '—', ',', '.', '।', '"', '\'')

    fun parse(goal: String): DirectCommand? {
        val g = goal.trim()
        val low = g.lowercase()

        // 1) Settings sub-pages (only short unambiguous commands)
        if ("setting" in low || "সেটিং" in low) {
            if (low.split(Regex("\\s+")).size <= 5) {
                when {
                    "wifi" in low || "wi-fi" in low || "ওয়াইফাই" in low || "ওয়াইফাই" in low ->
                        return DirectCommand.SettingsPage("wifi")
                    "bluetooth" in low || "ব্লুটুথ" in low ->
                        return DirectCommand.SettingsPage("bluetooth")
                    "battery" in low || "ব্যাটারি" in low ->
                        return DirectCommand.SettingsPage("battery")
                    "display" in low || "brightness" in low || "ডিসপ্লে" in low ->
                        return DirectCommand.SettingsPage("display")
                    "sound" in low || "volume" in low || "সাউন্ড" in low ->
                        return DirectCommand.SettingsPage("sound")
                }
            }
        }

        // 2) Alarm (24h/12h HH:MM)
        if ("alarm" in low || "অ্যালার্ম" in low) {
            val m = Regex("(\\d{1,2})[:.](\\d{2})").find(low)
            if (m != null) {
                var hour = m.groupValues[1].toIntOrNull() ?: -1
                val minute = m.groupValues[2].toIntOrNull() ?: -1
                if (("pm" in low || "রাত" in low || "বিকাল" in low || "দুপুর" in low) && hour in 1..11) {
                    hour += 12
                } else if (("am" in low || "ভোর" in low || "সকাল" in low) && hour == 12) {
                    hour = 0
                }
                if (hour in 0..23 && minute in 0..59) {
                    return DirectCommand.SetAlarm(hour, minute, "DivePilot alarm")
                }
            }
        }

        // 3) Dial (opens dialer prefilled; never auto-places the call)
        if ("dial" in low || "ডায়াল" in low || "কল দাও" in low || "call " in low) {
            val digits = Regex("[+]?\\d{6,15}").find(g)?.value
            if (!digits.isNullOrBlank()) return DirectCommand.DialNumber(digits)
        }

        // 4) YouTube search
        val ytMatch = Regex(
            "(?i)(?:youtube|ইউটিউবে|ইউটিউব)(?:\\s*(?:খুলে|ওপেন করে|open করে|-এ|এ|তে|on|in|and))?\\s+(.+)"
        ).find(g)
        if (ytMatch != null && (listOf("search", "সার্চ", "লিখে", "খোঁজ", "খুজ").any { it in low })) {
            val q = cleanQuery(ytMatch.groupValues[1])
            if (q.length >= 2) return DirectCommand.YouTubeSearch(q)
        }
        val ytReverse = Regex("(?i)^(?:search|find)\\s+(.+?)\\s+(?:on|in)\\s+youtube$").find(g)
        if (ytReverse != null) {
            val q = cleanQuery(ytReverse.groupValues[1])
            if (q.length >= 2) return DirectCommand.YouTubeSearch(q)
        }

        // 5) Maps search
        val mapsMatch = Regex(
            "(?i)(?:google\\s*maps|maps|ম্যাপে|ম্যাপ)(?:\\s*(?:খুলে|-এ|এ|তে|on|in))?\\s+(.+)"
        ).find(g)
        if (mapsMatch != null && (listOf("search", "সার্চ", "খোঁজ", "খুজ", "location", "রাস্তা", "কোথায়").any { it in low })) {
            val q = cleanQuery(mapsMatch.groupValues[1])
            if (q.length >= 2) return DirectCommand.MapsSearch(q)
        }

        // 6) Google / Web search
        val webMatch = Regex(
            "(?i)(?:google|গুগলে|গুগল)(?:\\s*(?:খুলে|-এ|এ|তে|on|in))?\\s+(.+)"
        ).find(g)
        if (webMatch != null && (listOf("search", "সার্চ", "লিখে", "খোঁজ", "খুজ").any { it in low })) {
            val q = cleanQuery(webMatch.groupValues[1])
            if (q.length >= 2) return DirectCommand.WebSearch(q)
        }

        return null
    }
}

/** Direct app opening and Intent shortcuts so common tasks execute in ~0.2s with 0 LLM calls. */
object AppLauncher {
    private val aliases: List<Pair<List<String>, String>> = listOf(
        listOf("youtube", "ইউটিউব") to "com.google.android.youtube",
        listOf("facebook", "ফেসবুক") to "com.facebook.katana",
        listOf("messenger", "মেসেঞ্জার") to "com.facebook.orca",
        listOf("whatsapp", "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ") to "com.whatsapp",
        listOf("chrome", "ক্রোম") to "com.android.chrome",
        listOf("gmail", "জিমেইল") to "com.google.android.gm",
        listOf("play store", "প্লে স্টোর", "playstore") to "com.android.vending",
        listOf("maps", "ম্যাপ") to "com.google.android.apps.maps",
        listOf("telegram", "টেলিগ্রাম") to "org.telegram.messenger",
        listOf("tiktok", "টিকটক") to "com.zhiliaoapp.musically",
        listOf("instagram", "ইনস্টাগ্রাম") to "com.instagram.android",
        listOf("bkash", "বিকাশ") to "com.bKash.customerapp",
        listOf("nagad", "নগদ") to "com.konasl.nagad",
        listOf("settings", "সেটিংস", "সেটিং") to "com.android.settings",
        listOf("camera", "ক্যামেরা") to "com.android.camera2",
        listOf("photos", "gallery", "গ্যালারি", "ছবি") to "com.google.android.apps.photos",
        listOf("clock", "ঘড়ি", "অ্যালার্ম") to "com.google.android.deskclock",
        listOf("calculator", "ক্যালকুলেটর") to "com.google.android.calculator",
        listOf("files", "ফাইল") to "com.google.android.documentsui"
    )
    private val openWords = listOf(
        "খুল", "open", "launch", "চালু কর", "যাও", "ঢুক", "start"
    )

    /** Executes a direct Android Intent shortcut when unambiguous. Returns human description or null. */
    fun tryDirectIntent(context: Context, goal: String): String? {
        val cmd = IntentCommandParser.parse(goal) ?: return null
        return try {
            when (cmd) {
                is DirectCommand.YouTubeSearch -> {
                    val intent = Intent(Intent.ACTION_SEARCH).apply {
                        setPackage("com.google.android.youtube")
                        putExtra(SearchManager.QUERY, cmd.query)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (intent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(intent)
                    } else {
                        val url = "https://www.youtube.com/results?search_query=${Uri.encode(cmd.query)}"
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    "YouTube search: ${cmd.query}"
                }
                is DirectCommand.MapsSearch -> {
                    val uri = Uri.parse("geo:0,0?q=${Uri.encode(cmd.query)}")
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Maps search: ${cmd.query}"
                }
                is DirectCommand.WebSearch -> {
                    val searchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                        putExtra(SearchManager.QUERY, cmd.query)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (searchIntent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(searchIntent)
                    } else {
                        val url = "https://www.google.com/search?q=${Uri.encode(cmd.query)}"
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    "Web search: ${cmd.query}"
                }
                is DirectCommand.SettingsPage -> {
                    val action = when (cmd.section) {
                        "wifi" -> AndroidSettings.ACTION_WIFI_SETTINGS
                        "bluetooth" -> AndroidSettings.ACTION_BLUETOOTH_SETTINGS
                        "battery" -> AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                        "display" -> AndroidSettings.ACTION_DISPLAY_SETTINGS
                        "sound" -> AndroidSettings.ACTION_SOUND_SETTINGS
                        else -> AndroidSettings.ACTION_SETTINGS
                    }
                    context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "${cmd.section} settings খুলেছি"
                }
                is DirectCommand.SetAlarm -> {
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, cmd.hour)
                        putExtra(AlarmClock.EXTRA_MINUTES, cmd.minute)
                        putExtra(AlarmClock.EXTRA_MESSAGE, cmd.label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    "Alarm %02d:%02d".format(cmd.hour, cmd.minute)
                }
                is DirectCommand.DialNumber -> {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${cmd.digits}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    "Dialer খোলা হয়েছে: ${cmd.digits}"
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Returns launched app label, or null. Only when goal asks to open/go to an app. */
    fun tryLaunch(context: Context, goal: String): String? {
        val g = goal.lowercase()
        // Mentioning a known app is enough ("Facebook-এ পোস্ট দেখো") — launch by
        // package intent instead of hunting icons/tapping wrong coordinates.
        val mentioned = aliases.any { (names, _) -> names.any { it in g } }
        if (!mentioned && openWords.none { it in g }) return null
        val pm = context.packageManager
        for ((names, pkg) in aliases) {
            if (names.none { it in g }) continue
            val intent = pm.getLaunchIntentForPackage(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(intent)
                names.first()
            } catch (_: Exception) { null }
        }
        // Generic: match any installed launchable app label inside the goal.
        return try {
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(main, 0)
            for (info in apps) {
                val label = info.loadLabel(pm).toString()
                if (label.length >= 3 && label.lowercase() in g &&
                    info.activityInfo.packageName != context.packageName
                ) {
                    val intent = pm.getLaunchIntentForPackage(info.activityInfo.packageName)
                        ?: continue
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return label
                }
            }
            null
        } catch (_: Exception) { null }
    }
}
