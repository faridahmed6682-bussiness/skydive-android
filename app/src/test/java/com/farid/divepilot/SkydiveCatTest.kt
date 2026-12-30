package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SkydiveCatTest {

    @Test
    fun intentRouter_handlesBanglaAndEnglishCommands() {
        val heart = CompanionIntentRouter.route("লাভ আঁকো")
        assertTrue(heart is CompanionAction.DrawArt && heart.preset == ArtPreset.HEART)

        val star = CompanionIntentRouter.route("draw a star")
        assertTrue(star is CompanionAction.DrawArt && star.preset == ArtPreset.STAR)

        val flower = CompanionIntentRouter.route("একটা ফুল আঁকো")
        assertTrue(flower is CompanionAction.DrawArt && flower.preset == ArtPreset.FLOWER)

        val name = CompanionIntentRouter.route("নাম লেখো ফারিদ")
        assertTrue(name is CompanionAction.DrawArt && name.preset == ArtPreset.TEXT && name.text == "ফারিদ")

        val dance = CompanionIntentRouter.route("নাচো")
        assertTrue(dance is CompanionAction.Dance)

        val spinDance = CompanionIntentRouter.route("spin dance")
        assertTrue(spinDance is CompanionAction.Dance && spinDance.style == DanceStyle.SPIN_HOP)

        val sing = CompanionIntentRouter.route("গান গাও")
        assertTrue(sing is CompanionAction.Sing && sing.melody == SynthMelody.HAPPY_CHIME)

        val lullaby = CompanionIntentRouter.route("ঘুমপাড়ানি গান")
        assertTrue(lullaby is CompanionAction.Sing && lullaby.melody == SynthMelody.LULLABY)

        assertTrue(CompanionIntentRouter.route("লুকাও") is CompanionAction.Hide)
        assertTrue(CompanionIntentRouter.route("বিড়াল দেখাও") is CompanionAction.Show)
        assertTrue(CompanionIntentRouter.route("ঘুমাও") is CompanionAction.Sleep)
        assertTrue(CompanionIntentRouter.route("চুপ") is CompanionAction.StopPerform)
    }

    @Test
    fun intentRouter_doesNotHijackRealAppAutomationCommands() {
        assertNull(CompanionIntentRouter.route("open youtube and search love song"))
        assertNull(CompanionIntentRouter.route("ইউটিউবে বাংলা গান খোলো"))
        assertNull(CompanionIntentRouter.route("send heart message on whatsapp"))
    }

    @Test
    fun artGenerator_producesValidNormalizedStrokesAndSanitizesCustomPoints() {
        for (preset in listOf(ArtPreset.HEART, ArtPreset.STAR, ArtPreset.SMILEY, ArtPreset.FLOWER, ArtPreset.BUTTERFLY, ArtPreset.MUSIC_NOTES)) {
            val strokes = CompanionArtGenerator.generate(preset)
            assertTrue("Expected strokes for $preset", strokes.isNotEmpty())
            assertTrue(strokes.size <= CompanionArtGenerator.MAX_STROKES)
            for (s in strokes) {
                assertTrue(s.size >= 4 && s.size % 2 == 0)
                assertTrue(s.all { it in 0..1000 })
            }
        }
        assertNull(CompanionArtGenerator.sanitizeCustomPoints(listOf(10, 20, 30)))
        assertNull(CompanionArtGenerator.sanitizeCustomPoints(listOf(10, 20, 1200, 300)))
        assertNotNull(CompanionArtGenerator.sanitizeCustomPoints(listOf(100, 200, 300, 400, 300, 400, 500, 600)))
        assertEquals(0xFF22D3EE.toInt(), CompanionArtGenerator.parseColorSafe("#22D3EE", 0))
        assertEquals(0x12345678, CompanionArtGenerator.parseColorSafe("invalid", 0x12345678))
    }

    @Test
    fun stateMachine_enforcesPriorityAndIdleZeroCpu() {
        val sm = CompanionStateMachine()
        assertEquals(CompanionMood.IDLE, sm.mood)
        assertFalse(sm.needsContinuousFrames())

        sm.startPerformance(CompanionMood.DANCING)
        assertEquals(CompanionMood.DANCING, sm.mood)
        assertTrue(sm.needsContinuousFrames())

        // CONFIRM always overrides dance.
        sm.onAgentState(BubbleState.CONFIRM)
        assertEquals(CompanionMood.CONFIRM, sm.mood)

        // Privacy hide overrides everything.
        sm.setPrivacyHidden(true)
        assertEquals(CompanionMood.SHY_HIDDEN, sm.mood)
        assertFalse(sm.needsContinuousFrames())

        sm.setPrivacyHidden(false)
        assertEquals(CompanionMood.CONFIRM, sm.mood)

        sm.onAgentState(BubbleState.IDLE)
        sm.setSleeping(true)
        assertEquals(CompanionMood.SLEEPING, sm.mood)
        assertFalse(sm.needsContinuousFrames())
    }

    @Test
    fun privacyGuard_blocksPaymentPasswordOtpAndSystemPermissionDialogs() {
        assertTrue(CompanionPrivacyGuard.shouldAutoHide("com.bKash.customerapp"))
        assertTrue(CompanionPrivacyGuard.shouldAutoHide("com.konasl.nagad"))
        assertTrue(CompanionPrivacyGuard.shouldAutoHide("com.google.android.permissioncontroller"))
        assertTrue(CompanionPrivacyGuard.shouldAutoHide("com.android.packageinstaller"))
        assertTrue(CompanionPrivacyGuard.shouldAutoHide("com.whatsapp", focusedIsPassword = true))
        assertTrue(CompanionPrivacyGuard.shouldAutoHide("com.google.android.apps.messaging", hasOtpSignal = true))
        assertFalse(CompanionPrivacyGuard.shouldAutoHide("com.google.android.youtube"))
    }

    @Test
    fun rmsAnalyzer_computesEnvelopeForSilenceAndSineWave() {
        assertEquals(0f, CompanionRmsAnalyzer.rms16BitPcm(ByteArray(0)), 0.001f)
        assertEquals(0f, CompanionRmsAnalyzer.rms16BitPcm(ByteArray(200)), 0.001f)

        val pcm = ByteArray(1600)
        for (i in 0 until 800) {
            val s = (sin(2.0 * PI * i / 32.0) * 16000.0).toInt().toShort()
            pcm[i * 2] = (s.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        val rms = CompanionRmsAnalyzer.rms16BitPcm(pcm)
        assertTrue("Expected positive RMS for sine wave, got $rms", rms > 0.7f)
    }

    @Test
    fun petMath_handlesDecayFeedTaskAndDayRollover() {
        val t0 = java.util.Calendar.getInstance().apply {
            set(2025, java.util.Calendar.JUNE, 15, 8, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val today = PetMath.dayKey(t0)
        val initial = PetStatus(happiness = 70, energy = 80, tasksDoneToday = 2, petsToday = 1, lastFeedMs = t0, lastActiveDayKey = today)

        // 10 hours idle decay drops happiness by 5, energy by 2
        val decayed = PetMath.applyIdleDecay(initial, t0 + 10L * 3_600_000L)
        assertEquals(65, decayed.happiness)
        assertEquals(78, decayed.energy)

        // Feed from raw 10h-old state decays ONCE (-5 / -2) then adds (+12 / +10) => 77 / 88
        val fed = PetMath.feedOrPet(initial, t0 + 10L * 3_600_000L)
        assertEquals(77, fed.happiness)
        assertEquals(88, fed.energy)
        assertEquals(2, fed.petsToday)

        // Task done boosts happiness, costs 2 energy, increments tasksDoneToday
        val worked = PetMath.recordTaskDone(fed, t0 + 10L * 3_600_000L)
        assertEquals(83, worked.happiness)
        assertEquals(86, worked.energy)
        assertEquals(3, worked.tasksDoneToday)

        // Next day resets daily counters cleanly while keeping bounded stats
        val nextDay = PetMath.applyIdleDecay(worked, t0 + 48L * 3_600_000L)
        assertEquals(0, nextDay.tasksDoneToday)
        assertEquals(0, nextDay.petsToday)
        assertTrue(nextDay.happiness in 15..100)
        assertTrue(nextDay.energy in 20..100)
    }

    @Test
    fun localQaAndSkins_workDeterministically() {
        assertTrue(CompanionLocalQa.isNightSleepHour(23))
        assertTrue(CompanionLocalQa.isNightSleepHour(3))
        assertFalse(CompanionLocalQa.isNightSleepHour(14))

        assertTrue(CompanionLocalQa.isTimeQuery("কয়টা বাজে"))
        assertTrue(CompanionLocalQa.isBatteryQuery("ব্যাটারি কত"))
        assertTrue(CompanionLocalQa.isJokeQuery("একটা জোকস বলো"))

        assertTrue(CompanionLocalQa.batteryReply(15, false).contains("15%"))
        assertTrue(CompanionLocalQa.batteryReply(80, true).contains("চার্জে"))
        assertTrue(CompanionLocalQa.randomJoke(0).isNotBlank())

        assertEquals(CompanionSkin.CAT, CompanionSkin.fromId("unknown"))
        assertEquals(CompanionSkin.PILOT, CompanionSkin.fromId("pilot"))
        assertEquals(CompanionSkin.BOT, CompanionSkin.fromId("BOT"))
    }

    @Test
    fun intentRouter_handlesFestiveLaserFeedSkinAndLocalQa() {
        val sparkle = CompanionIntentRouter.route("তারা ঝরা বৃষ্টি")
        assertTrue(sparkle is CompanionAction.FestiveFx && sparkle.kind == FestiveKind.SPARKLE_RAIN)

        val petals = CompanionIntentRouter.route("গোলাপ পাপড়ি")
        assertTrue(petals is CompanionAction.FestiveFx && petals.kind == FestiveKind.PETAL_SHOWER)

        val laser = CompanionIntentRouter.route("লেজার খেলা করো")
        assertTrue(laser is CompanionAction.PlayChase && laser.kind == ChaseKind.LASER_DOT)

        val butterfly = CompanionIntentRouter.route("প্রজাপতি ধাওয়া")
        assertTrue(butterfly is CompanionAction.PlayChase && butterfly.kind == ChaseKind.BUTTERFLY)

        assertTrue(CompanionIntentRouter.route("মাছ দাও") is CompanionAction.Feed)
        val pilot = CompanionIntentRouter.route("pilot skin")
        assertTrue(pilot is CompanionAction.SwitchSkin && pilot.skin == CompanionSkin.PILOT)
        val bot = CompanionIntentRouter.route("রোবট স্কিন")
        assertTrue(bot is CompanionAction.SwitchSkin && bot.skin == CompanionSkin.BOT)

        assertTrue(CompanionIntentRouter.route("কয়টা বাজে") is CompanionAction.SpeakText)
        assertTrue(CompanionIntentRouter.route("একটা কৌতুক বলো") is CompanionAction.SpeakText)
    }
}
