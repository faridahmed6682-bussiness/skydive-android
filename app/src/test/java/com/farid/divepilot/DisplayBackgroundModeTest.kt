package com.farid.divepilot

import android.os.Build
import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayBackgroundModeTest {

    @Test
    fun overlayDisplayIsClassifiedAsSimulatedOverlayNotDex() {
        assertTrue(DisplayModePolicy.isSimulatedOverlayDisplayName("Overlay #1: 1280x720"))
        assertTrue(DisplayModePolicy.isSimulatedOverlayDisplayName("Simulated Display 720p"))
        assertFalse(DisplayModePolicy.looksLikeDexDisplayName("Overlay #1: 1280x720"))
        assertEquals(
            SecondaryDisplayKind.SIMULATED_OVERLAY,
            DisplayModePolicy.classifySecondaryDisplay("Overlay #1: 1280x720")
        )
    }

    @Test
    fun dexAndWirelessDisplaysNeverSelectBackgroundMode() {
        val dexNames = listOf("Samsung DeX", "Wireless Desktop", "Smart View", "DeX Monitor", "Overlay DeX")
        for (name in dexNames) {
            assertEquals(
                "Expected DEX_OR_DESKTOP for $name",
                SecondaryDisplayKind.DEX_OR_DESKTOP,
                DisplayModePolicy.classifySecondaryDisplay(name)
            )
            assertFalse(DisplayModePolicy.isSimulatedOverlayDisplayName(name))
        }

        val displays = listOf(
            DisplayInfoSpec(Display.DEFAULT_DISPLAY, "Built-in Screen", 720, 1600),
            DisplayInfoSpec(2, "Samsung DeX", 1920, 1080)
        )
        assertNull(
            DisplayModePolicy.selectLaunchDisplayId(
                displays = displays,
                isDexActive = true,
                requested = WorkDisplayMode.BACKGROUND,
                sdkInt = Build.VERSION_CODES.R
            )
        )
        assertNull(
            DisplayModePolicy.selectLaunchDisplayId(
                displays = displays,
                isDexActive = false,
                requested = WorkDisplayMode.BACKGROUND,
                sdkInt = Build.VERSION_CODES.R
            )
        )

        val resolution = DisplayModePolicy.resolve(
            requested = WorkDisplayMode.BACKGROUND,
            isDexActive = true,
            hasSecondaryDisplay = true
        )
        assertEquals(WorkDisplayMode.PIP, resolution.effectiveMode)
        assertTrue(resolution.fellBackFromBackground)
        assertEquals(DisplayModePolicy.DEX_FALLBACK_MESSAGE_BN, resolution.noticeBn)
    }

    @Test
    fun secondaryLaunchSelectsOverlayDisplayAndChecksApiGuards() {
        val displays = listOf(
            DisplayInfoSpec(Display.DEFAULT_DISPLAY, "Built-in Screen", 720, 1600),
            DisplayInfoSpec(3, "HDMI Monitor", 1920, 1080),
            DisplayInfoSpec(5, "Overlay #1: 1280x720", 1280, 720)
        )
        // Prefers simulated overlay on API 30+
        assertEquals(
            5,
            DisplayModePolicy.selectLaunchDisplayId(
                displays = displays,
                isDexActive = false,
                requested = WorkDisplayMode.BACKGROUND,
                sdkInt = Build.VERSION_CODES.R
            )
        )
        // Rejects Background mode below API 30 because isolated Accessibility capture/gestures require API 30+
        assertNull(
            DisplayModePolicy.selectLaunchDisplayId(
                displays = displays,
                isDexActive = false,
                requested = WorkDisplayMode.BACKGROUND,
                sdkInt = Build.VERSION_CODES.Q
            )
        )
        assertTrue(DisplayModePolicy.shouldAttachLaunchDisplayId(5, Build.VERSION_CODES.O))
        assertFalse(DisplayModePolicy.shouldAttachLaunchDisplayId(Display.DEFAULT_DISPLAY, Build.VERSION_CODES.R))
        assertFalse(DisplayModePolicy.shouldAttachLaunchDisplayId(5, Build.VERSION_CODES.N))
    }

    @Test
    fun displayRemovedDuringBackgroundFallsBackToPipAndStopsTask() {
        val remaining = listOf(
            DisplayInfoSpec(Display.DEFAULT_DISPLAY, "Built-in Screen", 720, 1600)
        )
        val decision = DisplayModePolicy.evaluateRuntimeChange(
            previousMode = WorkDisplayMode.BACKGROUND,
            activeDisplayId = 5,
            displays = remaining,
            isDexActive = false,
            taskRunning = true,
            sdkInt = Build.VERSION_CODES.R
        )
        assertEquals(WorkDisplayMode.PIP, decision.effectiveMode)
        assertEquals(Display.DEFAULT_DISPLAY, decision.activeSecondaryDisplayId)
        assertTrue(decision.fellBackFromBackground)
        assertTrue(decision.shouldStopTask)
        assertTrue(decision.shouldEnterPip)
        assertEquals(DisplayModePolicy.DISPLAY_REMOVED_FALLBACK_BN, decision.noticeBn)
    }

    @Test
    fun dexAppearingDuringBackgroundFallsBackToPipAndStopsTask() {
        val displays = listOf(
            DisplayInfoSpec(Display.DEFAULT_DISPLAY, "Built-in Screen", 720, 1600),
            DisplayInfoSpec(5, "Overlay #1: 1280x720", 1280, 720),
            DisplayInfoSpec(6, "Smart View", 1920, 1080)
        )
        val decision = DisplayModePolicy.evaluateRuntimeChange(
            previousMode = WorkDisplayMode.BACKGROUND,
            activeDisplayId = 5,
            displays = displays,
            isDexActive = true,
            taskRunning = true,
            sdkInt = Build.VERSION_CODES.R
        )
        assertEquals(WorkDisplayMode.PIP, decision.effectiveMode)
        assertEquals(Display.DEFAULT_DISPLAY, decision.activeSecondaryDisplayId)
        assertTrue(decision.fellBackFromBackground)
        assertTrue(decision.shouldStopTask)
        assertTrue(decision.shouldEnterPip)
        assertEquals(DisplayModePolicy.DEX_FALLBACK_MESSAGE_BN, decision.noticeBn)
    }

    @Test
    fun activeSecondaryDisplayStaysInBackgroundWhenStillPresent() {
        val displays = listOf(
            DisplayInfoSpec(Display.DEFAULT_DISPLAY, "Built-in Screen", 720, 1600),
            DisplayInfoSpec(5, "Overlay #1: 1280x720", 1280, 720)
        )
        val decision = DisplayModePolicy.evaluateRuntimeChange(
            previousMode = WorkDisplayMode.BACKGROUND,
            activeDisplayId = 5,
            displays = displays,
            isDexActive = false,
            taskRunning = true,
            sdkInt = Build.VERSION_CODES.R
        )
        assertEquals(WorkDisplayMode.BACKGROUND, decision.effectiveMode)
        assertEquals(5, decision.activeSecondaryDisplayId)
        assertFalse(decision.fellBackFromBackground)
        assertFalse(decision.shouldStopTask)
        assertFalse(decision.shouldEnterPip)
        assertNull(decision.noticeBn)
    }

    @Test
    fun pipActionsAlwaysIncludePauseAndStop() {
        assertEquals(
            listOf(PipActionKind.VOICE, PipActionKind.CHAT, PipActionKind.PAUSE, PipActionKind.STOP),
            PipActionPolicy.buildActionOrder(4)
        )
        assertEquals(
            listOf(PipActionKind.VOICE, PipActionKind.PAUSE, PipActionKind.STOP),
            PipActionPolicy.buildActionOrder(3)
        )
        assertEquals(
            listOf(PipActionKind.PAUSE, PipActionKind.STOP),
            PipActionPolicy.buildActionOrder(2)
        )
        assertEquals("Pause", PipActionPolicy.pauseLabel(false))
        assertEquals("Resume", PipActionPolicy.pauseLabel(true))
        assertNotNull(PipActionPolicy.pauseDescription(false))
        assertNotNull(PipActionPolicy.pauseDescription(true))
    }

    @Test
    fun backgroundStopOverlayAlwaysVisibleEvenInStealth() {
        assertTrue(
            BackgroundStopOverlayPolicy.shouldShowMainScreenStopOverlay(
                taskRunning = true,
                targetDisplayId = 5,
                stealthExecution = true
            )
        )
        assertFalse(
            BackgroundStopOverlayPolicy.shouldShowMainScreenStopOverlay(
                taskRunning = true,
                targetDisplayId = Display.DEFAULT_DISPLAY,
                stealthExecution = false
            )
        )
        assertFalse(
            BackgroundStopOverlayPolicy.shouldShowMainScreenStopOverlay(
                taskRunning = false,
                targetDisplayId = 5,
                stealthExecution = false
            )
        )
    }
}
