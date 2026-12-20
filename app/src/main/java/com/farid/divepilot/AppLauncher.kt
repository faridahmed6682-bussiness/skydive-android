package com.farid.divepilot

import android.content.Context
import android.content.Intent

/** Direct app opening so "YouTube খুলো" never depends on finding an icon. */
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
