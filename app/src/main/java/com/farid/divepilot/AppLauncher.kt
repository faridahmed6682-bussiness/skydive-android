package com.farid.divepilot

import android.app.ActivityOptions
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings as AndroidSettings
import android.view.Display
import android.view.KeyEvent

/** Parsed direct Android Intent commands (pure + unit-testable). */
sealed class DirectCommand {
    data class YouTubeSearch(val query: String) : DirectCommand()
    data class MapsSearch(val query: String) : DirectCommand()
    data class WebSearch(val query: String) : DirectCommand()
    data class SettingsPage(val section: String) : DirectCommand()
    data class SetAlarm(val hour: Int, val minute: Int, val label: String = "") : DirectCommand()
    data class SetTimer(val seconds: Int, val label: String = "") : DirectCommand()
    data class DialNumber(val digits: String) : DirectCommand()
    data class Flashlight(val on: Boolean) : DirectCommand()
    data class VolumeAdjust(val mode: String) : DirectCommand()
    data class MediaControl(val action: String) : DirectCommand()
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

    fun normalizeDigits(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            if (ch in '০'..'৯') append(('0'.code + (ch.code - '০'.code)).toChar())
            else append(ch)
        }
    }

    fun parse(goal: String): DirectCommand? {
        val g = normalizeDigits(goal.trim())
        val low = g.lowercase()

        // 0) Flashlight / torch toggle (zero LLM)
        if (listOf("torch", "flashlight", "টর্চ", "ফ্ল্যাশলাইট", "ফ্ল্যাশ লাইট").any { it in low }) {
            val turnOff = listOf("off", "বন্ধ", "অফ", "নেভা", "নিভা").any { it in low }
            val turnOn = listOf("on", "চালু", "জ্বালা", "অন", "খোল", "open").any { it in low }
            if (turnOff && !turnOn) return DirectCommand.Flashlight(false)
            if (turnOn && !turnOff) return DirectCommand.Flashlight(true)
        }

        // 0b) Volume control
        if (listOf("volume", "sound", "ভলিউম", "সাউন্ড", "আওয়াজ", "আওয়াজ").any { it in low } &&
            "setting" !in low && "সেটিং" !in low
        ) {
            when {
                listOf("mute", "silent", "মিউট", "সাইলেন্ট", "বন্ধ").any { it in low } ->
                    return DirectCommand.VolumeAdjust("mute")
                listOf("max", "full", "সর্বোচ্চ", "ফুল").any { it in low } ->
                    return DirectCommand.VolumeAdjust("max")
                listOf("up", "increase", "বাড়া", "বাড়া", "বেশি").any { it in low } ->
                    return DirectCommand.VolumeAdjust("up")
                listOf("down", "decrease", "lower", "কমা", "কম").any { it in low } ->
                    return DirectCommand.VolumeAdjust("down")
            }
        }

        // 0c) Media playback control
        if (low.split(Regex("\\s+")).size <= 5) {
            when {
                listOf("next song", "next track", "পরের গান", "next music").any { it in low } ->
                    return DirectCommand.MediaControl("next")
                listOf("previous song", "prev track", "আগের গান", "previous music").any { it in low } ->
                    return DirectCommand.MediaControl("previous")
                listOf("pause music", "pause song", "গান থামাও", "মিউজিক পজ", "play music", "resume music").any { it in low } ->
                    return DirectCommand.MediaControl("play_pause")
            }
        }

        // 0d) Timer (e.g. "5 মিনিট timer", "set timer 10 min", "30 seconds timer")
        if ("timer" in low || "টাইমার" in low) {
            val m = Regex("(\\d+)\\s*(hour|hr|ঘণ্টা|ঘন্টা|min|minute|মিনিট|sec|second|সেকেন্ড)", RegexOption.IGNORE_CASE).find(low)
            if (m != null) {
                val n = m.groupValues[1].toLongOrNull() ?: 0L
                val unit = m.groupValues[2].lowercase()
                val seconds = when {
                    unit.startsWith("hour") || unit == "hr" || "ঘ" in unit ->
                        if (n > 24L) -1L else n * 3600L
                    unit.startsWith("min") || "মি" in unit ->
                        if (n > 1440L) -1L else n * 60L
                    else -> n
                }
                if (seconds in 1L..86_400L) return DirectCommand.SetTimer(seconds.toInt(), "DivePilot timer")
            }
        }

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
                    "airplane" in low || "flight" in low || "এয়ারপ্লেন" in low ->
                        return DirectCommand.SettingsPage("airplane")
                    "location" in low || "gps" in low || "লোকেশন" in low ->
                        return DirectCommand.SettingsPage("location")
                    "notification" in low || "নোটিফিকেশন" in low ->
                        return DirectCommand.SettingsPage("notifications")
                    "apps" in low || "application" in low || "অ্যাপস" in low ->
                        return DirectCommand.SettingsPage("apps")
                }
            }
        }

        // 2) Alarm (24h/12h HH:MM or hour-only like "সকাল ৭টায় অ্যালার্ম" / "7 pm alarm")
        if ("alarm" in low || "অ্যালার্ম" in low) {
            val hm = Regex("(\\d{1,2})[:.](\\d{2})").find(low)
            val hourOnly = if (hm == null) {
                Regex("(\\d{1,2})\\s*(?:am|pm|টায়|টায়|টা|o'?clock)(?=\\s|$|[.,।])", RegexOption.IGNORE_CASE).find(low)
            } else null
            if (hm != null || hourOnly != null) {
                var hour = (hm ?: hourOnly)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val minute = hm?.groupValues?.get(2)?.toIntOrNull() ?: 0
                if (("am" in low || "ভোর" in low || "সকাল" in low || "রাত" in low || "midnight" in low) && hour == 12) {
                    hour = 0
                } else if (("pm" in low || "রাত" in low || "বিকাল" in low || "বিকেল" in low || "দুপুর" in low) && hour in 1..11) {
                    hour += 12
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
    internal val aliases: List<Pair<List<String>, String>> = listOf(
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

    fun isShizukuInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        true
    } catch (_: Exception) {
        false
    }

    data class LaunchResult(
        val label: String?,
        val launchedOnDisplayId: Int = Display.DEFAULT_DISPLAY,
        val secondaryFailed: Boolean = false
    )

    /**
     * Build ActivityOptions bundle targeting [displayId] (API 26+) when valid and present.
     * Returns null when targeting the default display or if the secondary display is missing/unsupported.
     */
    fun buildLaunchOptions(context: Context, displayId: Int): Bundle? {
        if (!DisplayModePolicy.shouldAttachLaunchDisplayId(displayId, Build.VERSION.SDK_INT)) return null
        val dm = context.getSystemService(DisplayManager::class.java) ?: return null
        val target = try { dm.getDisplay(displayId) } catch (_: Exception) { null } ?: return null
        if (DisplayModePolicy.looksLikeDexDisplayName(target.name.orEmpty())) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Start an Activity on [displayId]. When [displayId] != DEFAULT_DISPLAY, refuses to silently
     * fall back to the default display and returns false so callers can fall back to PiP.
     */
    fun startActivityOnDisplay(
        context: Context,
        intent: Intent,
        displayId: Int = Display.DEFAULT_DISPLAY
    ): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (displayId != Display.DEFAULT_DISPLAY) {
            val opts = buildLaunchOptions(context, displayId) ?: return false
            return try {
                context.startActivity(intent, opts)
                true
            } catch (_: Exception) {
                false
            }
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Executes a direct Android Intent shortcut when unambiguous. Returns human description or null. */
    fun tryDirectIntent(
        context: Context,
        goal: String,
        launchDisplayId: Int = Display.DEFAULT_DISPLAY
    ): String? {
        val cmd = IntentCommandParser.parse(goal) ?: return null
        return try {
            when (cmd) {
                is DirectCommand.Flashlight -> {
                    val cm = context.getSystemService(CameraManager::class.java) ?: return null
                    val id = cm.cameraIdList.firstOrNull { cid ->
                        cm.getCameraCharacteristics(cid)
                            .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    } ?: return null
                    cm.setTorchMode(id, cmd.on)
                    if (cmd.on) "টর্চ চালু করেছি" else "টর্চ বন্ধ করেছি"
                }
                is DirectCommand.VolumeAdjust -> {
                    val am = context.getSystemService(AudioManager::class.java) ?: return null
                    when (cmd.mode) {
                        "up" -> {
                            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                            "ভলিউম বাড়িয়েছি"
                        }
                        "down" -> {
                            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                            "ভলিউম কমিয়েছি"
                        }
                        "mute" -> {
                            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                            "সাউন্ড মিউট করেছি"
                        }
                        "max" -> {
                            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                            "ভলিউম সর্বোচ্চ করেছি"
                        }
                        else -> null
                    }
                }
                is DirectCommand.MediaControl -> {
                    val am = context.getSystemService(AudioManager::class.java) ?: return null
                    val keyCode = when (cmd.action) {
                        "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                        "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    }
                    val now = SystemClock.uptimeMillis()
                    am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                    am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                    when (cmd.action) {
                        "next" -> "পরের গান"
                        "previous" -> "আগের গান"
                        else -> "মিউজিক প্লে/পজ"
                    }
                }
                is DirectCommand.SetTimer -> {
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, cmd.seconds)
                        putExtra(AlarmClock.EXTRA_MESSAGE, cmd.label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    }
                    if (!startActivityOnDisplay(context, intent, launchDisplayId)) return null
                    "Timer সেট: ${cmd.seconds}s"
                }
                is DirectCommand.YouTubeSearch -> {
                    val intent = Intent(Intent.ACTION_SEARCH).apply {
                        setPackage("com.google.android.youtube")
                        putExtra(SearchManager.QUERY, cmd.query)
                    }
                    val target = if (intent.resolveActivity(context.packageManager) != null) {
                        intent
                    } else {
                        val url = "https://www.youtube.com/results?search_query=${Uri.encode(cmd.query)}"
                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    }
                    if (!startActivityOnDisplay(context, target, launchDisplayId)) return null
                    "YouTube search: ${cmd.query}"
                }
                is DirectCommand.MapsSearch -> {
                    val uri = Uri.parse("geo:0,0?q=${Uri.encode(cmd.query)}")
                    if (!startActivityOnDisplay(context, Intent(Intent.ACTION_VIEW, uri), launchDisplayId)) return null
                    "Maps search: ${cmd.query}"
                }
                is DirectCommand.WebSearch -> {
                    val searchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                        putExtra(SearchManager.QUERY, cmd.query)
                    }
                    val target = if (searchIntent.resolveActivity(context.packageManager) != null) {
                        searchIntent
                    } else {
                        val url = "https://www.google.com/search?q=${Uri.encode(cmd.query)}"
                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    }
                    if (!startActivityOnDisplay(context, target, launchDisplayId)) return null
                    "Web search: ${cmd.query}"
                }
                is DirectCommand.SettingsPage -> {
                    val action = when (cmd.section) {
                        "wifi" -> AndroidSettings.ACTION_WIFI_SETTINGS
                        "bluetooth" -> AndroidSettings.ACTION_BLUETOOTH_SETTINGS
                        "battery" -> AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                        "display" -> AndroidSettings.ACTION_DISPLAY_SETTINGS
                        "sound" -> AndroidSettings.ACTION_SOUND_SETTINGS
                        "airplane" -> AndroidSettings.ACTION_AIRPLANE_MODE_SETTINGS
                        "location" -> AndroidSettings.ACTION_LOCATION_SOURCE_SETTINGS
                        "notifications" -> if (android.os.Build.VERSION.SDK_INT >= 33) {
                            AndroidSettings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
                        } else {
                            AndroidSettings.ACTION_SETTINGS
                        }
                        "apps" -> AndroidSettings.ACTION_APPLICATION_SETTINGS
                        else -> AndroidSettings.ACTION_SETTINGS
                    }
                    if (!startActivityOnDisplay(context, Intent(action), launchDisplayId)) return null
                    "${cmd.section} settings খুলেছি"
                }
                is DirectCommand.SetAlarm -> {
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, cmd.hour)
                        putExtra(AlarmClock.EXTRA_MINUTES, cmd.minute)
                        putExtra(AlarmClock.EXTRA_MESSAGE, cmd.label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    }
                    if (!startActivityOnDisplay(context, intent, launchDisplayId)) return null
                    "Alarm %02d:%02d".format(cmd.hour, cmd.minute)
                }
                is DirectCommand.DialNumber -> {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${cmd.digits}"))
                    if (!startActivityOnDisplay(context, intent, launchDisplayId)) return null
                    "Dialer খোলা হয়েছে: ${cmd.digits}"
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Returns launched app label, or null. Only when goal asks to open/go to an app. */
    fun tryLaunch(
        context: Context,
        goal: String,
        launchDisplayId: Int = Display.DEFAULT_DISPLAY
    ): String? = tryLaunchWithResult(context, goal, launchDisplayId).label

    /**
     * Launch an app mentioned in [goal] targeting [launchDisplayId].
     * Sets [LaunchResult.secondaryFailed] = true if a non-default display was requested and launch failed,
     * so callers fall back to PiP instead of silently opening on the main display.
     */
    fun tryLaunchWithResult(
        context: Context,
        goal: String,
        launchDisplayId: Int = Display.DEFAULT_DISPLAY
    ): LaunchResult {
        val g = goal.lowercase()
        val wantSecondary = launchDisplayId != Display.DEFAULT_DISPLAY
        // Mentioning a known app is enough ("Facebook-এ পোস্ট দেখো") — launch by
        // package intent instead of hunting icons/tapping wrong coordinates.
        val mentioned = aliases.any { (names, _) -> names.any { it in g } }
        if (!mentioned && openWords.none { it in g }) return LaunchResult(null)
        val pm = context.packageManager
        for ((names, pkg) in aliases) {
            if (names.none { it in g }) continue
            val intent = pm.getLaunchIntentForPackage(pkg) ?: continue
            return if (startActivityOnDisplay(context, intent, launchDisplayId)) {
                LaunchResult(names.first(), launchedOnDisplayId = launchDisplayId)
            } else {
                LaunchResult(null, secondaryFailed = wantSecondary)
            }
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
                    return if (startActivityOnDisplay(context, intent, launchDisplayId)) {
                        LaunchResult(label, launchedOnDisplayId = launchDisplayId)
                    } else {
                        LaunchResult(null, secondaryFailed = wantSecondary)
                    }
                }
            }
            LaunchResult(null)
        } catch (_: Exception) {
            LaunchResult(null, secondaryFailed = wantSecondary)
        }
    }
}
