package com.farid.divepilot

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Unified visual mood for the cute Skydive Cat AI Screen Companion. */
enum class CompanionMood {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    CONFIRM,
    DONE,
    ERROR,
    DRAWING,
    DANCING,
    SINGING,
    PETTED,
    SLEEPING,
    CHARGING,
    SHY_HIDDEN
}

enum class ArtPreset(val id: String, val labelBn: String) {
    HEART("heart", "লাভ হার্ট"),
    STAR("star", "তারা"),
    SMILEY("smiley", "স্মাইলি"),
    FLOWER("flower", "ফুল"),
    BUTTERFLY("butterfly", "প্রজাপতি"),
    MUSIC_NOTES("notes", "মিউজিক নোট"),
    TEXT("text", "নাম/টেক্সট"),
    CUSTOM("custom", "কাস্টম আর্ট")
}

enum class DanceStyle(val id: String) {
    BOUNCE("bounce"),
    SPIN_HOP("spin_hop"),
    WAVE("wave"),
    MOONWALK("moonwalk")
}

enum class SynthMelody(val id: String, val labelBn: String) {
    HAPPY_CHIME("happy", "খুশির সুর"),
    MEOW_TRILL("meow", "মিউ"),
    LULLABY("lullaby", "ঘুমপাড়ানি সুর")
}

enum class CompanionSkin(val id: String, val labelBn: String, val emoji: String) {
    CAT("cat", "বিড়াল", "🐱"),
    PILOT("pilot", "পাইলট", "🪂"),
    BOT("bot", "সাইবার-বট", "🤖");

    companion object {
        fun fromId(raw: String?): CompanionSkin =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: CAT
    }
}

enum class FestiveKind(val id: String, val labelBn: String) {
    SPARKLE_RAIN("sparkles", "তারা ঝরা ✨"),
    PETAL_SHOWER("petals", "গোলাপ পাপড়ি 🌸")
}

enum class ChaseKind(val id: String, val labelBn: String) {
    LASER_DOT("laser", "লেজার ডট"),
    BUTTERFLY("butterfly", "প্রজাপতি")
}

/** High-level actions routed locally in <100ms or triggered by MCP / mini-menu / widgets. */
sealed class CompanionAction {
    data class DrawArt(
        val preset: ArtPreset,
        val text: String = "",
        val colorHex: String = "",
        val durationMs: Long = 3800L,
        val customStrokes: List<List<Int>> = emptyList()
    ) : CompanionAction()

    data class Dance(val style: DanceStyle = DanceStyle.BOUNCE, val durationMs: Long = 4500L) : CompanionAction()
    data class Sing(val melody: SynthMelody = SynthMelody.HAPPY_CHIME, val speakRhyme: Boolean = false) : CompanionAction()
    data class FestiveFx(val kind: FestiveKind = FestiveKind.SPARKLE_RAIN, val durationMs: Long = 4800L) : CompanionAction()
    data class PlayChase(val kind: ChaseKind = ChaseKind.LASER_DOT, val durationMs: Long = 6500L) : CompanionAction()
    data class SwitchSkin(val skin: CompanionSkin) : CompanionAction()
    data class SpeakText(val textBn: String) : CompanionAction()
    data object Pet : CompanionAction()
    data object Feed : CompanionAction()
    data object Sleep : CompanionAction()
    data object Wake : CompanionAction()
    data object Hide : CompanionAction()
    data object Show : CompanionAction()
    data object StopPerform : CompanionAction()
    data class ReplyStatus(val textBn: String) : CompanionAction()
}

/**
 * Pure JVM-testable priority state machine for the Skydive Cat.
 * Priority rule: PRIVACY_HIDE > CONFIRM / STOP > WORKING / LISTENING > PERFORMING > IDLE / SLEEP.
 */
class CompanionStateMachine(initial: CompanionMood = CompanionMood.IDLE) {
    var mood: CompanionMood = initial
        private set
    private var privacyHidden = false
    private var userHidden = false
    private var agentState = BubbleState.IDLE

    fun isHidden(): Boolean = privacyHidden || userHidden
    fun isPrivacyHidden(): Boolean = privacyHidden

    fun setPrivacyHidden(hidden: Boolean): CompanionMood {
        privacyHidden = hidden
        return recompute()
    }

    fun setUserHidden(hidden: Boolean): CompanionMood {
        userHidden = hidden
        return recompute()
    }

    fun onAgentState(next: BubbleState): CompanionMood {
        agentState = next
        if (next == BubbleState.CONFIRM || next == BubbleState.LISTENING || next == BubbleState.WORKING) {
            // Priority rule: agent prompts/listening supersede playful performances.
            if (mood in setOf(CompanionMood.DANCING, CompanionMood.SINGING, CompanionMood.SLEEPING, CompanionMood.PETTED)) {
                mood = CompanionMood.IDLE
            }
        }
        return recompute()
    }

    fun startPerformance(target: CompanionMood): CompanionMood {
        if (privacyHidden || agentState == BubbleState.CONFIRM) return recompute()
        userHidden = false
        mood = target
        return mood
    }

    fun finishPerformance(): CompanionMood {
        if (mood in setOf(
                CompanionMood.DRAWING,
                CompanionMood.DANCING,
                CompanionMood.SINGING,
                CompanionMood.PETTED,
                CompanionMood.CHARGING
            )
        ) {
            mood = CompanionMood.IDLE
        }
        return recompute()
    }

    fun setSleeping(sleeping: Boolean): CompanionMood {
        if (privacyHidden || agentState == BubbleState.CONFIRM || agentState == BubbleState.WORKING) {
            return recompute()
        }
        mood = if (sleeping) CompanionMood.SLEEPING else CompanionMood.IDLE
        return recompute()
    }

    private fun recompute(): CompanionMood {
        if (privacyHidden || userHidden) {
            mood = CompanionMood.SHY_HIDDEN
            return mood
        }
        when (agentState) {
            BubbleState.CONFIRM -> {
                mood = CompanionMood.CONFIRM
                return mood
            }
            BubbleState.LISTENING -> {
                mood = CompanionMood.LISTENING
                return mood
            }
            BubbleState.WORKING -> {
                if (mood != CompanionMood.DRAWING) mood = CompanionMood.THINKING
                return mood
            }
            BubbleState.SPEAKING -> {
                if (mood != CompanionMood.SINGING) mood = CompanionMood.SPEAKING
                return mood
            }
            BubbleState.ERROR -> {
                mood = CompanionMood.ERROR
                return mood
            }
            BubbleState.DONE -> {
                if (mood !in setOf(CompanionMood.DRAWING, CompanionMood.DANCING, CompanionMood.SINGING, CompanionMood.PETTED)) {
                    mood = CompanionMood.DONE
                }
                return mood
            }
            BubbleState.IDLE, BubbleState.PAUSED -> {
                if (mood in setOf(
                        CompanionMood.SHY_HIDDEN,
                        CompanionMood.CONFIRM,
                        CompanionMood.LISTENING,
                        CompanionMood.THINKING,
                        CompanionMood.SPEAKING,
                        CompanionMood.ERROR
                    )
                ) {
                    mood = CompanionMood.IDLE
                }
                return mood
            }
        }
    }

    /** True when the cat is idle/sleeping so Choreographer runs at 0% CPU. */
    fun needsContinuousFrames(): Boolean = mood in setOf(
        CompanionMood.LISTENING,
        CompanionMood.THINKING,
        CompanionMood.SPEAKING,
        CompanionMood.CONFIRM,
        CompanionMood.DONE,
        CompanionMood.ERROR,
        CompanionMood.DRAWING,
        CompanionMood.DANCING,
        CompanionMood.SINGING,
        CompanionMood.PETTED,
        CompanionMood.CHARGING
    )
}

/**
 * Pure JVM-testable 0.1s local Bangla/Banglish/English intent router.
 * Handles playful companion requests instantaneously with ZERO LLM calls.
 */
object CompanionIntentRouter {
    private val loveRegex = Regex("(লাভ|হার্ট|হৃদয়|ভালোবাসা|love|heart)", RegexOption.IGNORE_CASE)
    private val starRegex = Regex("(তারা|নক্ষত্র|স্টার|star)", RegexOption.IGNORE_CASE)
    private val smileyRegex = Regex("(স্মাইলি|হাসি|ইমোজি|smile|smiley)", RegexOption.IGNORE_CASE)
    private val flowerRegex = Regex("(ফুল|গোলাপ|flower|rose)", RegexOption.IGNORE_CASE)
    private val butterflyRegex = Regex("(প্রজাপতি|butterfly)", RegexOption.IGNORE_CASE)
    private val drawVerbRegex = Regex("(আঁকো|আকো|আঁক|আক|আঁকা|draw|sketch)", RegexOption.IGNORE_CASE)
    private val nameWriteRegex = Regex("(নাম লেখো|নাম লিখ|লিখে দাও|write name|write )\\s*[:\\-]?\\s*(.+)", RegexOption.IGNORE_CASE)
    private val danceRegex = Regex("(নাচো|নাচ|ড্যান্স|ডান্স|dance|boogie)", RegexOption.IGNORE_CASE)
    private val lullabyRegex = Regex("(ঘুমপাড়ানি|ঘুমপাড়ানি|লুলাবি|lullaby)", RegexOption.IGNORE_CASE)
    private val singRegex = Regex("(গান গাও|গান শোনাও|গান|সুর|সিংগিং|sing|song|music|hum)", RegexOption.IGNORE_CASE)
    private val meowRegex = Regex("(মিউ|meow|purr)", RegexOption.IGNORE_CASE)
    private val sleepRegex = Regex("(ঘুমাও|ঘুমা|sleep|nap)", RegexOption.IGNORE_CASE)
    private val wakeRegex = Regex("(জাগো|ওঠো|উঠো|wake|wakeup)", RegexOption.IGNORE_CASE)
    private val hideRegex = Regex("(লুকাও|লুকিয়ে|লুকিয়ে|হাইড|বিড়াল বন্ধ|বিড়াল বন্ধ|hide cat|hide mascot)", RegexOption.IGNORE_CASE)
    private val showRegex = Regex("(বিড়াল দেখাও|বিড়াল দেখাও|বিড়াল আনো|বিড়াল আনো|মাসকট দেখাও|show cat|show mascot|summon cat)", RegexOption.IGNORE_CASE)
    private val stopPerfRegex = Regex("(নাচ বন্ধ|গান বন্ধ|আঁকা বন্ধ|চুপ|quiet|stop dance|stop singing)", RegexOption.IGNORE_CASE)

    fun route(rawInput: String): CompanionAction? {
        val text = rawInput.trim()
        if (text.length < 2 || text.length > 90) return null

        // Safety: do not steal real app automation commands that merely mention words like "love song on youtube".
        val lower = text.lowercase()
        val hasAppAutomationVerb = listOf("youtube", "ইউটিউব", "spotify", "স্পটিফাই", "whatsapp", "হোয়াটসঅ্যাপ", "facebook", "ফেসবুক", "search", "সার্চ", "call", "কল", "open ", "খোলো", "খুলো", "send ", "পাঠাও", "message", "মেসেজ", "bKash", "বিকাশ", "nagad", "নগদ")
            .any { it.lowercase() in lower }
        if (hasAppAutomationVerb) return null

        if (stopPerfRegex.containsMatchIn(text)) return CompanionAction.StopPerform
        if (hideRegex.containsMatchIn(text)) return CompanionAction.Hide
        if (showRegex.containsMatchIn(text)) return CompanionAction.Show
        if (wakeRegex.containsMatchIn(text)) return CompanionAction.Wake
        if (sleepRegex.containsMatchIn(text)) return CompanionAction.Sleep

        // Festive effects & interactive chase play
        if (Regex("(তারা ঝরা|স্পার্কেল|sparkle|confetti|বৃষ্টি)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            val petals = "পাপড়ি" in text || "পাপড়ি" in text || "গোলাপ" in text || "petal" in lower
            return CompanionAction.FestiveFx(if (petals) FestiveKind.PETAL_SHOWER else FestiveKind.SPARKLE_RAIN)
        }
        if (Regex("(গোলাপ পাপ|পাপড়ি|পাপড়ি|petal)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return CompanionAction.FestiveFx(FestiveKind.PETAL_SHOWER)
        }
        if (Regex("(লেজার|খেলা করো|খেলো|ধাওয়া|ধাওয়া|laser|chase)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            val bf = "প্রজাপতি" in text || "butterfly" in lower
            return CompanionAction.PlayChase(if (bf) ChaseKind.BUTTERFLY else ChaseKind.LASER_DOT)
        }
        if (Regex("(মাছ দাও|খাবার দাও|খাও|feed|fish)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return CompanionAction.Feed
        }
        // Skin switching
        if (Regex("(পাইলট স্কিন|স্কাইডাইভার হও|pilot skin|pilot mode)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return CompanionAction.SwitchSkin(CompanionSkin.PILOT)
        }
        if (Regex("(রোবট স্কিন|বট হও|সাইবার বট|robot skin|bot mode)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return CompanionAction.SwitchSkin(CompanionSkin.BOT)
        }
        if (Regex("(বিড়াল স্কিন|বিড়াল হও|cat skin|cat mode)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return CompanionAction.SwitchSkin(CompanionSkin.CAT)
        }
        // Local 0-LLM mini Q&A
        if (CompanionLocalQa.isTimeQuery(text)) return CompanionAction.SpeakText(CompanionLocalQa.timeReply())
        if (CompanionLocalQa.isJokeQuery(text)) return CompanionAction.SpeakText(CompanionLocalQa.randomJoke())

        nameWriteRegex.find(text)?.let { match ->
            val label = match.groupValues.getOrNull(2).orEmpty().trim().take(24)
            if (label.isNotEmpty()) {
                return CompanionAction.DrawArt(
                    preset = ArtPreset.TEXT,
                    text = label,
                    colorHex = "#FF22D3EE",
                    durationMs = 4500L
                )
            }
        }

        if (loveRegex.containsMatchIn(text) && (drawVerbRegex.containsMatchIn(text) || text.split(Regex("\\s+")).size <= 3)) {
            return CompanionAction.DrawArt(ArtPreset.HEART, colorHex = "#FFFB7185", durationMs = 4000L)
        }
        if (starRegex.containsMatchIn(text) && (drawVerbRegex.containsMatchIn(text) || text.split(Regex("\\s+")).size <= 3)) {
            return CompanionAction.DrawArt(ArtPreset.STAR, colorHex = "#FFFBBF24", durationMs = 3800L)
        }
        if (flowerRegex.containsMatchIn(text) && (drawVerbRegex.containsMatchIn(text) || text.split(Regex("\\s+")).size <= 3)) {
            return CompanionAction.DrawArt(ArtPreset.FLOWER, colorHex = "#FFF472B6", durationMs = 4200L)
        }
        if (butterflyRegex.containsMatchIn(text) && (drawVerbRegex.containsMatchIn(text) || text.split(Regex("\\s+")).size <= 3)) {
            return CompanionAction.DrawArt(ArtPreset.BUTTERFLY, colorHex = "#FF2DD4BF", durationMs = 4200L)
        }
        if (smileyRegex.containsMatchIn(text) && (drawVerbRegex.containsMatchIn(text) || text.split(Regex("\\s+")).size <= 3)) {
            return CompanionAction.DrawArt(ArtPreset.SMILEY, colorHex = "#FFFDE047", durationMs = 3800L)
        }
        if (danceRegex.containsMatchIn(text)) {
            val style = when {
                "spin" in lower || "ঘোরো" in text -> DanceStyle.SPIN_HOP
                "wave" in lower || "হাত নাড়" in text || "হাত নাড়" in text -> DanceStyle.WAVE
                "moon" in lower || "হাঁটো" in text -> DanceStyle.MOONWALK
                else -> DanceStyle.BOUNCE
            }
            return CompanionAction.Dance(style = style, durationMs = 4800L)
        }
        if (lullabyRegex.containsMatchIn(text)) {
            return CompanionAction.Sing(melody = SynthMelody.LULLABY, speakRhyme = false)
        }
        if (singRegex.containsMatchIn(text)) {
            val wantsRhyme = "ছড়া" in text || "ছড়া" in text || "rhyme" in lower || "বাংলা" in text
            return CompanionAction.Sing(melody = SynthMelody.HAPPY_CHIME, speakRhyme = wantsRhyme)
        }
        if (meowRegex.containsMatchIn(text)) {
            return CompanionAction.Pet
        }
        return null
    }
}

/**
 * Pure JVM-testable normalized (0..1000) multi-stroke vector generator
 * for animated PathMeasure pen art over any screen.
 */
object CompanionArtGenerator {
    const val MAX_STROKES = 4
    const val MAX_POINTS_PER_STROKE = 96

    fun generate(preset: ArtPreset, cx: Int = 500, cy: Int = 460, scale: Float = 1f): List<List<Int>> {
        val sc = scale.coerceIn(0.45f, 1.35f)
        return when (preset) {
            ArtPreset.HEART -> listOf(heartStroke(cx, cy, (230 * sc).toInt()))
            ArtPreset.STAR -> listOf(starStroke(cx, cy, (220 * sc).toInt(), (92 * sc).toInt()))
            ArtPreset.SMILEY -> smileyStrokes(cx, cy, (200 * sc).toInt())
            ArtPreset.FLOWER -> flowerStrokes(cx, cy, (195 * sc).toInt())
            ArtPreset.BUTTERFLY -> butterflyStrokes(cx, cy, (220 * sc).toInt())
            ArtPreset.MUSIC_NOTES -> musicNoteStrokes(cx, cy, (170 * sc).toInt())
            ArtPreset.TEXT, ArtPreset.CUSTOM -> emptyList()
        }
    }

    /** Parametric classic love heart curve normalized to 0..1000. */
    fun heartStroke(cx: Int = 500, cy: Int = 460, size: Int = 220, steps: Int = 64): List<Int> {
        val n = steps.coerceIn(24, MAX_POINTS_PER_STROKE - 1)
        val out = ArrayList<Int>((n + 1) * 2)
        val unit = size / 16.0
        for (i in 0..n) {
            val t = (i.toDouble() / n) * 2.0 * PI
            val hx = 16.0 * sin(t).pow(3)
            val hy = 13.0 * cos(t) - 5.0 * cos(2 * t) - 2.0 * cos(3 * t) - cos(4 * t)
            val x = (cx + hx * unit).toInt().coerceIn(0, 1000)
            val y = (cy - hy * unit * 0.85).toInt().coerceIn(0, 1000)
            out.add(x); out.add(y)
        }
        return out
    }

    fun starStroke(cx: Int = 500, cy: Int = 460, outerR: Int = 220, innerR: Int = 92): List<Int> {
        val out = ArrayList<Int>(22)
        for (i in 0..10) {
            val angle = -PI / 2.0 + i * (PI / 5.0)
            val r = if (i % 2 == 0) outerR else innerR
            out.add((cx + r * cos(angle)).toInt().coerceIn(0, 1000))
            out.add((cy + r * 0.65 * sin(angle)).toInt().coerceIn(0, 1000))
        }
        return out
    }

    fun smileyStrokes(cx: Int = 500, cy: Int = 460, radius: Int = 195): List<List<Int>> {
        val face = PenAnnotation.ellipsePoints(cx, cy, radius, (radius * 0.65f).toInt(), 34)
        val eyeOffX = (radius * 0.36f).toInt()
        val eyeY = (cy - radius * 0.14f).toInt()
        val eyeL = PenAnnotation.ellipsePoints(cx - eyeOffX, eyeY, 16, 12, 12)
        val eyeR = PenAnnotation.ellipsePoints(cx + eyeOffX, eyeY, 16, 12, 12)
        val smile = ArrayList<Int>(34)
        for (i in 0..16) {
            val t = i / 16.0
            val a = PI * 0.16 + t * (PI * 0.68)
            smile.add((cx + radius * 0.56 * cos(a)).toInt().coerceIn(0, 1000))
            smile.add((cy + radius * 0.08 + radius * 0.30 * sin(a)).toInt().coerceIn(0, 1000))
        }
        return listOf(face, eyeL, eyeR, smile)
    }

    fun flowerStrokes(cx: Int = 500, cy: Int = 460, radius: Int = 190): List<List<Int>> {
        val petals = ArrayList<Int>(130)
        val n = 64
        for (i in 0..n) {
            val t = (i.toDouble() / n) * 2.0 * PI
            val r = radius * (0.42 + 0.58 * abs(sin(2.5 * t)))
            petals.add((cx + r * cos(t)).toInt().coerceIn(0, 1000))
            petals.add((cy + r * 0.65 * sin(t)).toInt().coerceIn(0, 1000))
        }
        val center = PenAnnotation.ellipsePoints(cx, cy, (radius * 0.22f).toInt(), (radius * 0.15f).toInt(), 18)
        return listOf(petals, center)
    }

    fun butterflyStrokes(cx: Int = 500, cy: Int = 460, size: Int = 215): List<List<Int>> {
        val left = ArrayList<Int>(52)
        val right = ArrayList<Int>(52)
        for (i in 0..24) {
            val t = (i / 24.0) * PI
            val wing = sin(t) * (0.65 + 0.35 * sin(2.0 * t))
            val dx = (size * 0.95 * wing).toInt()
            val dy = (size * 0.52 * cos(t)).toInt()
            left.add((cx - dx).coerceIn(0, 1000))
            left.add((cy - dy).coerceIn(0, 1000))
            right.add((cx + dx).coerceIn(0, 1000))
            right.add((cy - dy).coerceIn(0, 1000))
        }
        val body = listOf(cx, (cy - size * 0.42).toInt().coerceIn(0, 1000), cx, (cy + size * 0.40).toInt().coerceIn(0, 1000))
        return listOf(left, right, body)
    }

    fun musicNoteStrokes(cx: Int = 500, cy: Int = 460, size: Int = 165): List<List<Int>> {
        val stem = listOf(
            cx - size / 4, cy + size / 5,
            cx - size / 4, cy - size / 3,
            cx + size / 3, cy - size / 2,
            cx + size / 3, cy + size / 10
        ).map { it.coerceIn(0, 1000) }
        val head1 = PenAnnotation.ellipsePoints(cx - size / 4 - 22, cy + size / 5, 34, 22, 16)
        val head2 = PenAnnotation.ellipsePoints(cx + size / 3 - 22, cy + size / 10, 34, 22, 16)
        return listOf(stem, head1, head2)
    }

    /** Strictly sanitize MCP/LLM custom point lists so overlays can never be abused. */
    fun sanitizeCustomPoints(raw: List<Int>): List<Int>? {
        if (raw.size < 4 || raw.size % 2 != 0) return null
        val capped = if (raw.size > MAX_POINTS_PER_STROKE * 2) raw.subList(0, MAX_POINTS_PER_STROKE * 2) else raw
        val out = ArrayList<Int>(capped.size)
        var i = 0
        while (i + 1 < capped.size) {
            val x = capped[i]
            val y = capped[i + 1]
            if (x !in 0..1000 || y !in 0..1000) return null
            val n = out.size
            if (n < 2 || out[n - 2] != x || out[n - 1] != y) {
                out.add(x); out.add(y)
            }
            i += 2
        }
        return if (out.size >= 4) out else null
    }

    fun parseColorSafe(rawHex: String?, fallback: Int): Int {
        val s = rawHex?.trim().orEmpty()
        if (!Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$").matches(s)) return fallback
        val hex = if (s.length == 7) "FF" + s.substring(1) else s.substring(1)
        return try {
            hex.toLong(16).toInt()
        } catch (_: Exception) {
            fallback
        }
    }
}

/**
 * Pure JVM-testable privacy & system-dialog shield.
 * Automatically hides the companion and stage art on banking, OTP, password,
 * and Android permission/installer dialogs.
 */
object CompanionPrivacyGuard {
    private val systemSensitiveMarkers = listOf(
        "permissioncontroller",
        "packageinstaller",
        "com.android.settings.biometrics",
        "fingerprint",
        "credential",
        "keyguard",
        "incallui",
        "telecom"
    )

    fun shouldAutoHide(
        pkg: String,
        focusedIsPassword: Boolean = false,
        hasOtpSignal: Boolean = false
    ): Boolean {
        if (focusedIsPassword || hasOtpSignal) return true
        val low = pkg.trim().lowercase()
        if (low.isBlank()) return false
        if (McpBridgePolicy.isBlockedScreenshotPackage(low)) return true
        if (McpBridgePolicy.isBankingOrPaymentApp(low)) return true
        return systemSensitiveMarkers.any { it in low }
    }
}

/** Pure JVM-testable RMS amplitude extractor for 16-bit little-endian PCM chunks (0f..1f). */
object CompanionRmsAnalyzer {
    fun rms16BitPcm(pcmBytes: ByteArray, length: Int = pcmBytes.size): Float {
        val usable = length.coerceAtMost(pcmBytes.size) and 1.inv()
        if (usable < 2) return 0f
        var sumSq = 0.0
        var samples = 0
        var i = 0
        // Stride by 2 samples on huge buffers for negligible CPU on low-RAM phones.
        val step = if (usable > 1920) 4 else 2
        while (i + 1 < usable) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            samples++
            i += step
        }
        if (samples == 0) return 0f
        val rms = sqrt(sumSq / samples).toFloat()
        // Boost conversational speech envelope naturally into 0..1.
        return (rms * 3.4f).coerceIn(0f, 1f)
    }
}

/** Pure JVM-testable zero-LLM local mini Q&A and night-cap schedule helper. */
object CompanionLocalQa {
    private val jokesBn = listOf(
        "শিক্ষক বললেন: বলতো বিদ্যুৎ না থাকলে কী হতো? ছাত্র: তাহলে আমরা মোমবাতি জ্বালিয়ে মোবাইল চার্জ দিতাম!",
        "এক বিড়াল আরেক বিড়ালকে বলল: মাউস ধরতে চাও? অন্যটা বলল: না রে, আমার এখন টাচস্ক্রিন ফোন আছে!",
        "ডাক্তার: আপনার সমস্যা কী? রোগী: ডাক্তার সাহেব, ঘুমের মধ্যে আমি নিজেকে মোবাইল ফোন ভাবি—খালি ভাইব্রেট করি!",
        "কম্পিউটার কেন ঠাণ্ডা লাগায়? কারণ ওর অনেকগুলো Windows খোলা থাকে!"
    )

    fun isNightSleepHour(hour24: Int): Boolean = hour24 >= 23 || hour24 <= 5

    fun isTimeQuery(raw: String): Boolean =
        Regex("(কয়টা বাজে|কয়টা বাজে|সময় কত|সময় কত|what time|current time)", RegexOption.IGNORE_CASE).containsMatchIn(raw)

    fun isBatteryQuery(raw: String): Boolean =
        Regex("(ব্যাটারি কত|চার্জ কত|battery level|battery percent)", RegexOption.IGNORE_CASE).containsMatchIn(raw)

    fun isJokeQuery(raw: String): Boolean =
        Regex("(জোকস|কৌতুক|হাসাও|tell a joke|joke)", RegexOption.IGNORE_CASE).containsMatchIn(raw)

    fun timeReply(): String {
        val cal = java.util.Calendar.getInstance()
        val hour24 = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val min = cal.get(java.util.Calendar.MINUTE)
        val h12 = when {
            hour24 == 0 -> 12
            hour24 > 12 -> hour24 - 12
            else -> hour24
        }
        val period = when (hour24) {
            in 5..11 -> "সকাল"
            in 12..14 -> "দুপুর"
            in 15..17 -> "বিকাল"
            in 18..20 -> "সন্ধ্যা"
            else -> "রাত"
        }
        val mm = min.toString().padStart(2, '0')
        return "এখন $period $h12:$mm বাজে।"
    }

    fun batteryReply(pct: Int, charging: Boolean): String =
        if (charging) "ব্যাটারি এখন $pct% — চার্জে লাগানো আছে ⚡"
        else if (pct <= 20) "ব্যাটারি মাত্র $pct% — একটু চার্জ দাও প্লিজ 🔋"
        else "ব্যাটারি এখন $pct% আছে।"

    fun randomJoke(seed: Int = (System.nanoTime().toInt() and 0x7FFF)): String =
        jokesBn[seed % jokesBn.size]
}
