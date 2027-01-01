package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreediveAndWebRtcTest {

    // ---- DisplayModePolicy tests ----

    @Test
    fun defaultDisplayMode_isOnScreen() {
        assertEquals(WorkDisplayMode.ON_SCREEN, DisplayModePolicy.defaultMode())
    }

    @Test
    fun onScreenAndPip_neverFallBack() {
        val onScreen = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.ON_SCREEN,
            isDexActive = true,
            hasSecondaryDisplay = false,
            virtualDisplayFailed = true
        )
        assertEquals(WorkDisplayMode.ON_SCREEN, onScreen.effectiveMode)
        assertFalse(onScreen.fellBackFromBackground)
        assertNull(onScreen.noticeBn)

        val pip = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.PIP,
            isDexActive = true,
            hasSecondaryDisplay = false
        )
        assertEquals(WorkDisplayMode.PIP, pip.effectiveMode)
        assertFalse(pip.fellBackFromBackground)
    }

    @Test
    fun background_withDexActive_fallsBackToPipWithBengaliNotice() {
        val res = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.BACKGROUND,
            isDexActive = true,
            hasSecondaryDisplay = true
        )
        assertEquals(WorkDisplayMode.PIP, res.effectiveMode)
        assertTrue(res.fellBackFromBackground)
        assertNotNull(res.noticeBn)
        assertTrue(res.noticeBn!!.contains("DeX"))
        assertTrue(res.noticeBn!!.contains("Developer options"))
    }

    @Test
    fun background_withVirtualDisplayFailure_fallsBackToPip() {
        val res = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.BACKGROUND,
            isDexActive = false,
            hasSecondaryDisplay = true,
            virtualDisplayFailed = true
        )
        assertEquals(WorkDisplayMode.PIP, res.effectiveMode)
        assertTrue(res.fellBackFromBackground)
        assertEquals(DisplayModePolicy.SECONDARY_LAUNCH_FAILED_BN, res.noticeBn)
    }

    @Test
    fun background_withoutSecondaryDisplay_fallsBackToPip() {
        val res = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.BACKGROUND,
            isDexActive = false,
            hasSecondaryDisplay = false
        )
        assertEquals(WorkDisplayMode.PIP, res.effectiveMode)
        assertTrue(res.fellBackFromBackground)
        assertNotNull(res.noticeBn)
        assertTrue(res.noticeBn!!.contains("Simulate secondary displays"))
    }

    @Test
    fun background_withSecondaryDisplayAndNoDex_allowsBackground() {
        val res = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.BACKGROUND,
            isDexActive = false,
            hasSecondaryDisplay = true,
            virtualDisplayFailed = false
        )
        assertEquals(WorkDisplayMode.BACKGROUND, res.effectiveMode)
        assertFalse(res.fellBackFromBackground)
        assertNull(res.noticeBn)
    }

    @Test
    fun looksLikeDexDisplayName_detectsSamsungDexAndDesktop() {
        assertTrue(DisplayModePolicy.looksLikeDexDisplayName("Samsung DeX"))
        assertTrue(DisplayModePolicy.looksLikeDexDisplayName("Wireless Desktop"))
        assertTrue(DisplayModePolicy.looksLikeDexDisplayName("Smart View"))
        assertFalse(DisplayModePolicy.looksLikeDexDisplayName("Simulated Display 720p"))
    }

    // ---- MuseHandoffPolicy tests ----

    @Test
    fun musePromptValidation_rejectsEmptyAndClampsLongPrompt() {
        assertFalse(MuseHandoffPolicy.validatePrompt("   ").ok)
        val long = "a".repeat(MuseHandoffPolicy.MAX_PROMPT_LENGTH + 250)
        val res = MuseHandoffPolicy.validatePrompt(long)
        assertTrue(res.ok)
        assertEquals(MuseHandoffPolicy.MAX_PROMPT_LENGTH, res.prompt.length)
    }

    @Test
    fun museUrlSanitizer_allowsHttpsOnly() {
        assertEquals("https://muse.ai", MuseHandoffPolicy.sanitizeMuseUrl(" https://muse.ai "))
        assertEquals("", MuseHandoffPolicy.sanitizeMuseUrl("http://muse.ai"))
        assertEquals("", MuseHandoffPolicy.sanitizeMuseUrl("javascript:alert(1)"))
        assertEquals("", MuseHandoffPolicy.sanitizeMuseUrl(""))
    }

    // ---- WebRtcPolicy tests ----

    @Test
    fun webrtcAllowlist_allowsOwnServersAndRejectsThirdPartyOrPlainPublicHttp() {
        assertTrue(
            WebRtcPolicy.isAllowedSignalingEndpoint("https://website-builder-agent-1vp3.onrender.com")
        )
        assertTrue(
            WebRtcPolicy.isAllowedSignalingEndpoint(
                "wss://my-divepilot-bridge.onrender.com/ws",
                configuredOwnHosts = setOf("my-divepilot-bridge.onrender.com")
            )
        )
        assertTrue(WebRtcPolicy.isAllowedSignalingEndpoint("ws://127.0.0.1:8080/ws"))
        assertFalse(WebRtcPolicy.isAllowedSignalingEndpoint("wss://evil.example.com/ws"))
        assertFalse(WebRtcPolicy.isAllowedSignalingEndpoint("ws://website-builder-agent-1vp3.onrender.com/ws"))
        assertFalse(WebRtcPolicy.isAllowedSignalingEndpoint("http://my-bridge.onrender.com"))
    }

    @Test
    fun webrtcScreenFrame_blocksPasswordOtpBkashNagadAndAllowsNormalApp() {
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.bKash.customerapp", false, false))
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.konasl.nagad", false, false))
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.example.app", hasPasswordField = true, hasOtpSignal = false))
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.example.app", hasPasswordField = false, hasOtpSignal = true))
        assertNull(
            WebRtcPolicy.shouldBlockStreamFrame(
                "com.google.android.youtube",
                hasPasswordField = false,
                hasOtpSignal = false,
                visibleLabels = listOf("Search", "Home")
            )
        )
    }

    @Test
    fun webrtcVoiceOutput_redactsSensitiveScreensAndMasksSecrets() {
        val blocked = WebRtcPolicy.sanitizeVoiceOutput(
            text = "Your OTP is 482913",
            pkg = "com.bKash.customerapp",
            hasPasswordField = false,
            hasOtpSignal = true
        )
        assertTrue(blocked.contains("Privacy mode active"))
        assertFalse(blocked.contains("482913"))

        val masked = WebRtcPolicy.sanitizeVoiceOutput(
            text = "Opened YouTube successfully",
            pkg = "com.google.android.youtube",
            hasPasswordField = false,
            hasOtpSignal = false
        )
        assertTrue(masked.contains("YouTube"))
    }
}
