package com.farid.divepilot

/**
 * Pure Kotlin Avro-style Bangla Phonetic transliterator for DivePilot Keyboard.
 * Supports high-frequency Bangla chat vocabulary + rule-based consonant/vowel/conjunct mapping
 * so users can type naturally in English letters and commit instant Bangla script.
 */
object BanglaPhonetic {
    private val commonWords: Map<String, List<String>> = mapOf(
        "ami" to listOf("আমি"),
        "tumi" to listOf("তুমি"),
        "apni" to listOf("আপনি"),
        "tui" to listOf("তুই"),
        "amra" to listOf("আমরা"),
        "tomra" to listOf("তোমরা"),
        "apnara" to listOf("আপনারা"),
        "amar" to listOf("আমার"),
        "tomar" to listOf("তোমার"),
        "apnar" to listOf("আপনার"),
        "amake" to listOf("আমাকে"),
        "tomake" to listOf("তোমাকে"),
        "apnake" to listOf("আপনাকে"),
        "kemon" to listOf("কেমন"),
        "acho" to listOf("আছো", "আছ"),
        "aso" to listOf("আছো", "আসো"),
        "achen" to listOf("আছেন"),
        "achi" to listOf("আছি"),
        "asi" to listOf("আছি", "আসি"),
        "ache" to listOf("আছে"),
        "ase" to listOf("আছে", "আসে"),
        "valo" to listOf("ভালো", "ভাল"),
        "bhalo" to listOf("ভালো", "ভাল"),
        "kharap" to listOf("খারাপ"),
        "thik" to listOf("ঠিক"),
        "thak" to listOf("থাক"),
        "hobe" to listOf("হবে"),
        "hoyeche" to listOf("হয়েছে"),
        "hoyese" to listOf("হয়েছে"),
        "hoise" to listOf("হয়েছে", "হইছে"),
        "hoye" to listOf("হয়ে"),
        "koro" to listOf("করো", "কর"),
        "korun" to listOf("করুন"),
        "korbo" to listOf("করব", "করবো"),
        "korchi" to listOf("করছি"),
        "korsi" to listOf("করছি"),
        "korechi" to listOf("করেছি"),
        "bolo" to listOf("বলো", "বল"),
        "bolun" to listOf("বলুন"),
        "bolbo" to listOf("বলব", "বলবো"),
        "bolchi" to listOf("বলছি"),
        "bolsi" to listOf("বলছি"),
        "ki" to listOf("কি", "কী"),
        "keno" to listOf("কেন"),
        "kothay" to listOf("কোথায়"),
        "koi" to listOf("কই"),
        "kobe" to listOf("কবে"),
        "kokhon" to listOf("কখন"),
        "ekhon" to listOf("এখন"),
        "ajke" to listOf("আজকে"),
        "aj" to listOf("আজ"),
        "kal" to listOf("কাল"),
        "kalke" to listOf("কালকে"),
        "pore" to listOf("পরে"),
        "age" to listOf("আগে"),
        "ektu" to listOf("একটু"),
        "onek" to listOf("অনেক"),
        "khub" to listOf("খুব"),
        "shob" to listOf("সব"),
        "sob" to listOf("সব"),
        "kichu" to listOf("কিছু"),
        "kicu" to listOf("কিছু"),
        "na" to listOf("না"),
        "nai" to listOf("নাই"),
        "nei" to listOf("নেই"),
        "ha" to listOf("হ্যাঁ", "হা"),
        "hyan" to listOf("হ্যাঁ"),
        "han" to listOf("হ্যাঁ"),
        "ji" to listOf("জি", "জ্বী"),
        "dhonnobad" to listOf("ধন্যবাদ"),
        "assalamu" to listOf("আসসালামু"),
        "alaikum" to listOf("আলাইকুম"),
        "walaikum" to listOf("ওয়ালাইকুম"),
        "salam" to listOf("সালাম"),
        "khobor" to listOf("খবর"),
        "bhai" to listOf("ভাই"),
        "vai" to listOf("ভাই"),
        "bhaiya" to listOf("ভাইয়া"),
        "vaiya" to listOf("ভাইয়া"),
        "apu" to listOf("আপু"),
        "bondhu" to listOf("বন্ধু"),
        "dost" to listOf("দোস্ত"),
        "bari" to listOf("বাড়ি"),
        "basha" to listOf("বাসা"),
        "basa" to listOf("বাসা"),
        "office" to listOf("অফিস"),
        "taka" to listOf("টাকা"),
        "koto" to listOf("কত"),
        "jao" to listOf("যাও"),
        "jan" to listOf("যান"),
        "jabo" to listOf("যাব", "যাবো"),
        "jacchi" to listOf("যাচ্ছি"),
        "asho" to listOf("আসো"),
        "ashen" to listOf("আসেন"),
        "asbo" to listOf("আসব", "আসবো"),
        "aschi" to listOf("আসছি"),
        "khabar" to listOf("খাবার"),
        "khawa" to listOf("খাওয়া"),
        "kheyecho" to listOf("খেয়েছো"),
        "ghum" to listOf("ঘুম"),
        "shokal" to listOf("সকাল"),
        "sokal" to listOf("সকাল"),
        "dupur" to listOf("দুপুর"),
        "bikal" to listOf("বিকাল"),
        "shondha" to listOf("সন্ধ্যা"),
        "rat" to listOf("রাত"),
        "bhalobashi" to listOf("ভালোবাসি"),
        "valobashi" to listOf("ভালোবাসি"),
        "sundor" to listOf("সুন্দর"),
        "shundor" to listOf("সুন্দর"),
        "bangla" to listOf("বাংলা"),
        "bangladesh" to listOf("বাংলাদেশ"),
        "parbo" to listOf("পারব"),
        "paro" to listOf("পারো"),
        "pari" to listOf("পারি"),
        "lagbe" to listOf("লাগবে"),
        "dorkar" to listOf("দরকার"),
        "somoy" to listOf("সময়"),
        "shomoy" to listOf("সময়"),
        "kaj" to listOf("কাজ"),
        "phone" to listOf("ফোন"),
        "call" to listOf("কল"),
        "message" to listOf("মেসেজ"),
        "reply" to listOf("রিপ্লাই"),
        "ok" to listOf("ওকে", "ঠিক আছে"),
        "sorry" to listOf("সরি", "দুঃখিত"),
        "please" to listOf("প্লিজ", "দয়া করে"),
        "plz" to listOf("প্লিজ"),
        "thanks" to listOf("ধন্যবাদ", "থ্যাংকস")
    )

    private val independentVowels = listOf(
        "oi" to "ঐ",
        "ou" to "ঔ",
        "ri" to "ঋ",
        "ee" to "ঈ",
        "oo" to "ঊ",
        "o" to "অ",
        "a" to "আ",
        "i" to "ই",
        "I" to "ঈ",
        "u" to "উ",
        "U" to "ঊ",
        "e" to "এ",
        "O" to "ও"
    )

    private val karVowels = listOf(
        "oi" to "ৈ",
        "ou" to "ৌ",
        "ri" to "ৃ",
        "ee" to "ী",
        "oo" to "ূ",
        "a" to "া",
        "i" to "ি",
        "I" to "ী",
        "u" to "ু",
        "U" to "ূ",
        "e" to "ে",
        "O" to "ো",
        "o" to "" // inherent 'o' or handled contextually
    )

    private val consonants = listOf(
        "ksh" to "ক্ষ",
        "chh" to "ছ",
        "kh" to "খ",
        "gh" to "ঘ",
        "ng" to "ং",
        "Ng" to "ঙ",
        "ch" to "চ",
        "jh" to "ঝ",
        "Th" to "ঠ",
        "Dh" to "ঢ",
        "th" to "থ",
        "dh" to "ধ",
        "ph" to "ফ",
        "bh" to "ভ",
        "sh" to "শ",
        "Sh" to "ষ",
        "Rh" to "ঢ়",
        "gy" to "জ্ঞ",
        "k" to "ক",
        "g" to "গ",
        "c" to "চ",
        "j" to "জ",
        "T" to "ট",
        "D" to "ড",
        "N" to "ণ",
        "t" to "ত",
        "d" to "দ",
        "n" to "ন",
        "p" to "প",
        "f" to "ফ",
        "b" to "ব",
        "v" to "ভ",
        "m" to "ম",
        "z" to "য",
        "y" to "য়",
        "Y" to "য",
        "r" to "র",
        "l" to "ল",
        "S" to "ষ",
        "s" to "স",
        "h" to "হ",
        "R" to "ড়",
        "w" to "ও",
        "x" to "ক্স"
    )

    private val digits = mapOf(
        '0' to '০', '1' to '১', '2' to '২', '3' to '৩', '4' to '৪',
        '5' to '৫', '6' to '৬', '7' to '৭', '8' to '৮', '9' to '৯'
    )

    /** Returns ordered candidate suggestions for a single Latin/phonetic token (including raw English fallback at end). */
    fun candidates(rawToken: String): List<String> {
        if (rawToken.isEmpty()) return emptyList()
        val m = Regex("^([^A-Za-z0-9]*)([A-Za-z0-9]+)([^A-Za-z0-9]*)$").matchEntire(rawToken)
            ?: return listOf(convertRaw(rawToken))
        val prefix = m.groupValues[1]
        val core = m.groupValues[2]
        val suffix = m.groupValues[3]
        val dictHits = commonWords[core.lowercase()].orEmpty()
        val ruleHit = convertRaw(core)
        val out = LinkedHashSet<String>()
        dictHits.forEach { out.add("$prefix$it$suffix") }
        if (ruleHit.isNotBlank()) out.add("$prefix$ruleHit$suffix")
        if (core.any { it.isLetter() } && "$prefix$core$suffix" !in out) {
            out.add("$prefix$core$suffix")
        }
        return out.toList()
    }

    fun transliterate(rawToken: String): String =
        candidates(rawToken).firstOrNull() ?: rawToken

    fun convertDigits(text: String): String =
        buildString(text.length) {
            for (ch in text) append(digits[ch] ?: ch)
        }

    private fun convertRaw(input: String): String {
        val sb = StringBuilder()
        var i = 0
        var lastWasConsonant = false
        val n = input.length

        while (i < n) {
            val ch = input[i]
            digits[ch]?.let {
                sb.append(it)
                lastWasConsonant = false
                i++
                continue
            }
            if (!ch.isLetter()) {
                sb.append(if (ch == '.') '।' else ch)
                lastWasConsonant = false
                i++
                continue
            }
            val rest = input.substring(i)

            // Special end/post-consonant 'o' -> explicit ো at word end when needed or inherent
            if (lastWasConsonant) {
                val karMatch = karVowels.firstOrNull { rest.startsWith(it.first) }
                if (karMatch != null) {
                    sb.append(karMatch.second)
                    lastWasConsonant = false
                    i += karMatch.first.length
                    continue
                }
                val consMatch = consonants.firstOrNull { rest.startsWith(it.first) }
                if (consMatch != null) {
                    // Add hosonto between adjacent consonants (except ং)
                    if (sb.isNotEmpty() && sb.last() != 'ং' && consMatch.second != "ং") {
                        sb.append('্')
                    }
                    sb.append(consMatch.second)
                    lastWasConsonant = consMatch.second != "ং"
                    i += consMatch.first.length
                    continue
                }
            }

            val consMatch = consonants.firstOrNull { rest.startsWith(it.first) }
            if (consMatch != null) {
                sb.append(consMatch.second)
                lastWasConsonant = consMatch.second != "ং"
                i += consMatch.first.length
                continue
            }

            val vowelMatch = independentVowels.firstOrNull { rest.startsWith(it.first) }
            if (vowelMatch != null) {
                sb.append(vowelMatch.second)
                lastWasConsonant = false
                i += vowelMatch.first.length
                continue
            }

            // Fallback lowercase/uppercase retry
            val lowerRest = rest.lowercase()
            val lc = consonants.firstOrNull { lowerRest.startsWith(it.first) }
            if (lc != null) {
                if (lastWasConsonant && sb.isNotEmpty() && sb.last() != 'ং' && lc.second != "ং") {
                    sb.append('্')
                }
                sb.append(lc.second)
                lastWasConsonant = lc.second != "ং"
                i += lc.first.length
                continue
            }
            val lv = if (lastWasConsonant) {
                karVowels.firstOrNull { lowerRest.startsWith(it.first) }
            } else {
                independentVowels.firstOrNull { lowerRest.startsWith(it.first) }
            }
            if (lv != null) {
                sb.append(lv.second)
                lastWasConsonant = false
                i += lv.first.length
                continue
            }
            sb.append(ch)
            lastWasConsonant = false
            i++
        }
        return sb.toString()
    }
}
