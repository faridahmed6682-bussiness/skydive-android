package com.farid.divepilot

enum class ChatLang {
    BANGLA,
    ENGLISH
}

enum class ChatTone {
    FORMAL,
    CASUAL,
    QUESTION
}

data class ChatMessageLine(
    val sender: String, // "other" or "me"
    val text: String,
    val cy: Int
)

data class ChatThreadDigest(
    val language: ChatLang,
    val usesBanglaScript: Boolean,
    val usesBanglish: Boolean,
    val tone: ChatTone,
    val previousMessages: List<ChatMessageLine>,
    val runningIncoming: List<ChatMessageLine>,
    val draftText: String = ""
)

/**
 * Pure JVM-testable conversation thread analyzer for DivePilot Keyboard & AgentEngine.
 * Inspects screen elements ordered top-to-bottom, separates previous turns from the
 * other party's latest running incoming messages, detects language (Bangla/Banglish vs English)
 * and tone (formal vs casual vs question), and formats concise prompts or offline fallbacks.
 */
object ChatContextAnalyzer {
    private val chatPackages = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.facebook.orca",
        "com.facebook.mlite",
        "org.telegram.messenger",
        "org.telegram.plus",
        "com.instagram.android",
        "com.google.android.apps.messaging",
        "com.viber.voip",
        "com.imo.android.imoim",
        "org.thoughtcrime.securesms",
        "com.discord",
        "com.snapchat.android"
    )

    private val chatGoalMarkers = listOf(
        "চ্যাট", "রিপ্লাই", "উত্তর", "মেসেজ", "কথা বল",
        "chat", "reply", "respond", "message", "text back", "inbox", "dm"
    )

    private val chromeNoise = setOf(
        "type a message", "message", "send", "voice message", "camera", "attach",
        "emoji", "online", "typing...", "recording audio...", "today", "yesterday",
        "delivered", "seen", "read", "call", "video call", "back", "more options",
        "মেসেজ লিখুন", "মেসেজ", "লিখুন", "পাঠান", "সেন্ড", "অনলাইন", "আজ", "গতকাল"
    )

    private val timeRegex = Regex("^\\d{1,2}:\\d{2}(\\s*[APap][Mm])?$")

    private val banglishTokens = setOf(
        "ami", "tumi", "apni", "tui", "kemon", "achi", "acho", "achen", "ache", "ase",
        "valo", "bhalo", "kharap", "thik", "kothay", "koi", "khobor", "bhai", "vai",
        "vaiya", "bhaiya", "apu", "bondhu", "dost", "taka", "koto", "keno", "kobe",
        "ajke", "ekhon", "pore", "hyan", "han", "na", "nai", "korbo", "koro", "korchi",
        "korsi", "bolbo", "bolo", "bolun", "bolchi", "asho", "ashen", "jao", "lagbe",
        "dorkar", "dhonnobad", "assalamu", "alaikum", "salam", "ki", "kicu", "kichu",
        "onek", "ektu", "parbo", "paro", "hoyeche", "hoise", "tomar", "amar", "apnar"
    )

    private val formalCues = listOf(
        "আপনি", "আপনার", "আপনাকে", "আছেন", "করুন", "বলুন", "দয়া করে", "ধন্যবাদ", "স্যার", "ম্যাডাম",
        "আসসালামু", "ওয়ালাইকুম", "ভাইয়া", "আপু", "sir", "madam", "mr.", "ms.", "please", "kindly",
        "regards", "thank you", "meeting", "schedule", "office", "confirm", "apni", "apnar", "achen"
    )

    fun isChatApp(pkg: String): Boolean = pkg.trim().lowercase() in chatPackages

    fun isChatGoal(goal: String, pkg: String, elements: List<ScreenElement>): Boolean {
        val low = goal.lowercase()
        if (chatGoalMarkers.any { it in low }) return true
        if (isChatApp(pkg)) {
            val hasInput = elements.any { it.kind == "input" }
            val textCount = elements.count { it.kind == "text" && it.cy in 120..850 }
            return hasInput && textCount >= 2
        }
        return false
    }

    private fun isNoise(el: ScreenElement): Boolean {
        val t = el.label.trim()
        if (t.isEmpty()) return true
        val low = t.lowercase()
        if (low in chromeNoise) return true
        if (timeRegex.matches(t)) return true
        if (t.length == 1 && !t[0].isLetterOrDigit()) return true
        return false
    }

    fun extractThread(
        elements: List<ScreenElement>,
        draftText: String = "",
        ignoreTexts: Set<String> = emptySet()
    ): ChatThreadDigest {
        val messages = elements
            .asSequence()
            .filter { el ->
                el.kind != "input" &&
                    el.cy in 125..845 &&
                    !el.state.contains("password", ignoreCase = true) &&
                    !isNoise(el) &&
                    el.label.trim() !in ignoreTexts
            }
            .sortedWith(compareBy<ScreenElement> { it.top }.thenBy { it.left })
            .map { el ->
                // Right-aligned message bubbles on standard Android chat apps sit on the right half.
                val isMine = (el.left >= 260 && el.right >= 780) || el.cx >= 680
                ChatMessageLine(
                    sender = if (isMine) "me" else "other",
                    text = el.label.trim().take(240),
                    cy = el.cy
                )
            }
            .distinctBy { "${it.sender}|${it.text}" }
            .toList()

        val recent = messages.takeLast(12)
        val trailingOther = ArrayList<ChatMessageLine>()
        for (i in recent.indices.reversed()) {
            if (recent[i].sender == "other") {
                trailingOther.add(0, recent[i])
            } else {
                break
            }
        }
        val running = if (trailingOther.isNotEmpty()) trailingOther else recent.takeLast(2)
        val runningSet = running.toSet()
        val previous = recent.filter { it !in runningSet }.takeLast(8)

        val signalTexts = (running.map { it.text } + previous.takeLast(4).map { it.text })
            .ifEmpty { recent.map { it.text } }

        val (lang, hasBanglaScript, hasBanglish) = detectLanguage(signalTexts, draftText)
        val tone = detectTone(signalTexts)
        return ChatThreadDigest(
            language = lang,
            usesBanglaScript = hasBanglaScript,
            usesBanglish = hasBanglish,
            tone = tone,
            previousMessages = previous,
            runningIncoming = running,
            draftText = draftText.trim()
        )
    }

    data class LangProfile(
        val lang: ChatLang,
        val hasBanglaScript: Boolean,
        val hasBanglish: Boolean
    )

    fun detectLanguage(texts: List<String>, draftText: String = ""): LangProfile {
        val combined = buildString {
            texts.forEach { append(it).append(' ') }
            if (draftText.isNotBlank()) append(draftText)
        }
        var banglaChars = 0
        var latinChars = 0
        for (ch in combined) {
            when {
                ch in '\u0980'..'\u09FF' -> banglaChars++
                ch in 'A'..'Z' || ch in 'a'..'z' -> latinChars++
            }
        }
        val words = combined.lowercase()
            .split(Regex("[^a-z]+"))
            .filter { it.isNotEmpty() }
        val banglishHits = words.count { it in banglishTokens }
        val hasBanglaScript = banglaChars >= 2
        val hasBanglish = banglishHits >= 2 || (words.isNotEmpty() && banglishHits * 3 >= words.size && banglishHits >= 1)

        val lang = when {
            hasBanglaScript -> ChatLang.BANGLA
            hasBanglish -> ChatLang.BANGLA
            latinChars > 0 -> ChatLang.ENGLISH
            else -> ChatLang.BANGLA
        }
        return LangProfile(lang, hasBanglaScript, hasBanglish)
    }

    fun detectTone(texts: List<String>): ChatTone {
        val joined = texts.joinToString(" ").lowercase()
        if (formalCues.any { it in joined }) return ChatTone.FORMAL
        if ('?' in joined || listOf("কি", "কী", "কেমন", "কোথায়", "কখন", "কেন", "কত", "what", "how", "where", "when", "why").any { it in joined }) {
            return ChatTone.QUESTION
        }
        return ChatTone.CASUAL
    }

    fun toPromptBlock(digest: ChatThreadDigest): String {
        val langRule = when {
            digest.language == ChatLang.ENGLISH ->
                "Reply in NATURAL ENGLISH matching the other person's tone (${digest.tone.name.lowercase()})."
            digest.usesBanglaScript ->
                "Reply in NATURAL BANGLA (বাংলা হরফে) matching the conversation formality (${digest.tone.name.lowercase()})."
            digest.usesBanglish ->
                "Conversation uses Bangla/Banglish; reply in natural BANGLA script (বাংলা হরফে) or clean Banglish matching the sender's style (${digest.tone.name.lowercase()})."
            else ->
                "Reply in NATURAL BANGLA or ENGLISH matching the other person's latest message."
        }
        return buildString {
            append("[Chat Context]\n")
            append("Language & Style Rule: ").append(langRule).append('\n')
            if (digest.previousMessages.isNotEmpty()) {
                append("Previous messages:\n")
                digest.previousMessages.forEach { m ->
                    val who = if (m.sender == "me") "Me(prev)" else "Other(prev)"
                    append("  - ").append(who).append(": ").append(m.text).append('\n')
                }
            }
            if (digest.runningIncoming.isNotEmpty()) {
                append("Other party's running/latest messages:\n")
                digest.runningIncoming.forEach { m ->
                    append("  - Other(now): ").append(m.text).append('\n')
                }
            }
            if (digest.draftText.isNotBlank()) {
                append("User's current draft: ").append(digest.draftText).append('\n')
            }
        }
    }

    fun parseRepliesResponse(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return emptyList()
        // 1) Try JSON array: ["...", "..."]
        val arrStart = trimmed.indexOf('[')
        val arrEnd = trimmed.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) {
            val inner = trimmed.substring(arrStart + 1, arrEnd)
            val quoted = Regex("\"((?:\\\\.|[^\"\\\\])*)\"").findAll(inner)
                .map { m ->
                    m.groupValues[1]
                        .replace("\\\"", "\"")
                        .replace("\\n", " ")
                        .trim()
                }
                .filter { it.isNotBlank() }
                .distinct()
                .take(3)
                .toList()
            if (quoted.isNotEmpty()) return quoted
        }
        // 2) Fallback: numbered / bullet lines
        return trimmed.lineSequence()
            .map { line ->
                line.trim()
                    .removePrefix("-").removePrefix("*").removePrefix("•")
                    .replace(Regex("^\\d+[.)]\\s*"), "")
                    .trim().trim('"', '\'')
            }
            .filter { it.length in 2..160 && !it.startsWith("{") && !it.startsWith("[") }
            .distinct()
            .take(3)
            .toList()
    }

    fun offlineFallbackReplies(digest: ChatThreadDigest): List<String> {
        val latest = digest.runningIncoming.lastOrNull()?.text?.lowercase().orEmpty()
        return if (digest.language == ChatLang.ENGLISH) {
            when {
                "how are you" in latest || "kemon" in latest ->
                    listOf("I'm doing great, thanks! How about you?", "All good here! What's up?")
                digest.tone == ChatTone.FORMAL ->
                    listOf("Sure, noted. Thank you!", "Yes, I will get back to you shortly.")
                digest.tone == ChatTone.QUESTION ->
                    listOf("Yes, sure!", "Let me check and let you know.", "Could you share a bit more detail?")
                else ->
                    listOf("Sounds good!", "Okay, got it 👍", "Wait a bit, texting you shortly.")
            }
        } else {
            when {
                "কেমন" in latest || "kemon" in latest || "khobor" in latest || "খবর" in latest ->
                    if (digest.tone == ChatTone.FORMAL) {
                        listOf("আলহামদুলিল্লাহ ভালো আছি, আপনি কেমন আছেন?", "জি ভালো, আপনার কী খবর?")
                    } else {
                        listOf("ভালো আছি, তুমি কেমন আছো?", "এইতো ভালো, তোমার কী খবর?")
                    }
                "সালাম" in latest || "assalamu" in latest || "সলাম" in latest ->
                    listOf("ওয়ালাইকুমুস সালাম, কেমন আছেন?", "ওয়ালাইকুম সালাম, ভালো আছি।")
                digest.tone == ChatTone.FORMAL ->
                    listOf("জি, ঠিক আছে।", "বুঝেছি, একটু পরেই জানাচ্ছি।", "জি অবশ্যই, ধন্যবাদ।")
                digest.tone == ChatTone.QUESTION ->
                    listOf("জি হ্যাঁ।", "দেখে একটু পরে জানাচ্ছি।", "আরেকটু বিস্তারিত বলবেন?")
                else ->
                    listOf("ঠিক আছে 👍", "হ্যাঁ, বুঝেছি।", "একটু ব্যস্ত আছি, পরে কথা বলছি।")
            }
        }
    }
}

/**
 * Pure JVM-testable helper to locate the active chat composer's Send button
 * (used by "📤 পাঠান" one-tap send when IME_ACTION_ENTER only inserts a newline).
 */
object SendButtonMatcher {
    private val exactSendLabels = setOf(
        "send", "send message", "পাঠান", "সেন্ড", "মেসেজ পাঠান", "submit", "reply", "উত্তর দিন"
    )
    private val sendWords = listOf("send", "পাঠান", "সেন্ড")
    private val blockedWords = listOf(
        "voice", "audio", "mic", "record", "ভয়েস", "অডিও",
        "attach", "camera", "gallery", "emoji", "sticker", "gif",
        "money", "pay", "payment", "transfer", "টাকা", "পেমেন্ট",
        "delete", "remove", "মুছে"
    )

    fun findSendButton(elements: List<ScreenElement>): ScreenElement? {
        return elements
            .asSequence()
            .filter { el ->
                el.kind == "button" &&
                    el.cy in 350..975 &&
                    !"disabled".let { it in el.state.lowercase() }
            }
            .mapNotNull { el ->
                val labelLow = el.label.trim().lowercase()
                val resLow = el.resId.trim().lowercase()
                val combined = "$labelLow $resLow"
                if (blockedWords.any { it in combined }) return@mapNotNull null

                val score = when {
                    labelLow in exactSendLabels -> 100
                    sendWords.any { Regex("(?<![a-z])$it(?![a-z])").containsMatchIn(labelLow) || (it.any { c -> c.code > 127 } && it in labelLow) } -> 80
                    "send" in resLow -> 70
                    else -> 0
                }
                if (score <= 0) null else (el to (score * 1000 + el.cx))
            }
            .maxByOrNull { it.second }
            ?.first
    }
}
