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

    // ---- WebRtcPolicy tests (Render MCP bridge removed, free STUN only) ----

    @Test
    fun webrtcAllowlist_rejectsDefaultRenderHostAndAllowsConfiguredOrLocal() {
        // Hardcoded Render MCP bridge host must NOT be trusted without explicit user config.
        assertFalse(
            WebRtcPolicy.isAllowedSignalingEndpoint("https://website-builder-agent-1vp3.onrender.com")
        )
        assertTrue(
            WebRtcPolicy.isAllowedSignalingEndpoint(
                "wss://my-own-signaling.example.com/ws",
                configuredOwnHosts = setOf("my-own-signaling.example.com")
            )
        )
        assertTrue(WebRtcPolicy.isAllowedSignalingEndpoint("ws://127.0.0.1:8080/ws"))
        assertTrue(WebRtcPolicy.isAllowedSignalingEndpoint("ws://192.168.1.15:8080/ws"))
        assertFalse(WebRtcPolicy.isAllowedSignalingEndpoint("wss://evil.example.com/ws"))
        assertFalse(WebRtcPolicy.isAllowedSignalingEndpoint("ws://my-own-signaling.example.com/ws", setOf("my-own-signaling.example.com")))
        assertFalse(WebRtcPolicy.isAllowedSignalingEndpoint("http://my-own-signaling.example.com", setOf("my-own-signaling.example.com")))
    }

    @Test
    fun webrtcStunServers_useFreePublicStunOnlyNoTurn() {
        assertTrue(WebRtcPolicy.PUBLIC_STUN_SERVERS.isNotEmpty())
        assertTrue(WebRtcPolicy.PUBLIC_STUN_SERVERS.all { it.startsWith("stun:") })
        assertTrue(WebRtcPolicy.PUBLIC_STUN_SERVERS.none { it.startsWith("turn:") || it.startsWith("turns:") })
    }

    @Test
    fun webrtcToWebSocketUrl_convertsHttpAndHttpsProperly() {
        assertEquals("wss://example.com/ws", WebRtcPolicy.toWebSocketUrl("https://example.com/ws"))
        assertEquals("ws://127.0.0.1:8080/ws", WebRtcPolicy.toWebSocketUrl("http://127.0.0.1:8080/ws"))
        assertEquals("wss://example.com/sig", WebRtcPolicy.toWebSocketUrl("wss://example.com/sig"))
    }

    @Test
    fun webrtcNv21Converter_encodesValidPixelsAndClampsOddDimensions() {
        val pixels = IntArray(5 * 5) { 0xFFFFFFFF.toInt() }
        val frame = WebRtcFrameConverter.argbToNv21(pixels, 5, 5)
        assertNotNull(frame)
        assertEquals(4, frame!!.width)
        assertEquals(4, frame.height)
        assertEquals(4 * 4 * 3 / 2, frame.data.size)

        assertNull(WebRtcFrameConverter.argbToNv21(IntArray(1), 1, 1))
        assertNull(WebRtcFrameConverter.argbToNv21(IntArray(2), 4, 4))
    }

    @Test
    fun webrtcTelemetryPolicy_neverCountsFakeFrames() {
        assertTrue(
            WebRtcTelemetryPolicy.shouldCountFrameSent(
                peerConnected = true,
                paused = false,
                blocked = false,
                frameEmittedToSource = true
            )
        )
        assertFalse(
            WebRtcTelemetryPolicy.shouldCountFrameSent(
                peerConnected = false,
                paused = false,
                blocked = false,
                frameEmittedToSource = true
            )
        )
        assertFalse(
            WebRtcTelemetryPolicy.shouldCountFrameSent(
                peerConnected = true,
                paused = true,
                blocked = false,
                frameEmittedToSource = true
            )
        )
        assertFalse(
            WebRtcTelemetryPolicy.shouldCountFrameSent(
                peerConnected = true,
                paused = false,
                blocked = true,
                frameEmittedToSource = true
            )
        )
        assertFalse(
            WebRtcTelemetryPolicy.shouldCountFrameSent(
                peerConnected = true,
                paused = false,
                blocked = false,
                frameEmittedToSource = false
            )
        )
    }

    @Test
    fun webrtcScreenFrame_blocksPasswordOtpBkashNagadRocketUpayAndAllowsNormalApp() {
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.bKash.customerapp", false, false))
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.konasl.nagad", false, false))
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("com.dbbl.rocket", false, false))
        assertNotNull(WebRtcPolicy.shouldBlockStreamFrame("bd.com.upay.customer", false, false))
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
