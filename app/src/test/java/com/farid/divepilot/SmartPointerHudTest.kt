package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartPointerHudTest {
    @Test
    fun springCursorConvergesCleanlyAndCarriesVelocity() {
        val state = SpringCursorState(x = 0f, y = 0f)
        val firstSettled = state.step(targetX = 400f, targetY = 300f, dtSec = 0.016f, stiffness = 420f)
        assertFalse(firstSettled)
        assertTrue("Expected positive velocity carry-over on X", state.vx > 0f)
        assertTrue("Expected positive velocity carry-over on Y", state.vy > 0f)

        // Redirect mid-flight: velocity should start from carried value, not zero.
        val vxBeforeRedirect = state.vx
        state.step(targetX = 500f, targetY = 200f, dtSec = 0.016f, stiffness = 420f)
        assertTrue(state.vx > vxBeforeRedirect * 0.5f)

        var settled = false
        for (i in 0 until 120) {
            if (state.step(targetX = 500f, targetY = 200f, dtSec = 0.016f, stiffness = 420f)) {
                settled = true
                break
            }
        }
        assertTrue("Spring should settle cleanly", settled)
        assertEquals(500f, state.x, 0.01f)
        assertEquals(200f, state.y, 0.01f)
        assertEquals(0f, state.vx, 0.01f)
    }

    @Test
    fun adaptiveStiffnessAndEdgeParkBehaveErgonomically() {
        val near = PointerSpringPhysics.adaptiveStiffness(distancePx = 80f, density = 2f)
        val far = PointerSpringPhysics.adaptiveStiffness(distancePx = 1200f, density = 2f)
        assertTrue("Short precision hops should be stiffer/snappier", near > far)

        val (parkLeftX, _) = PointerSpringPhysics.edgeParkPosition(100f, 500f, 720, 1600, 2f)
        val (parkRightX, _) = PointerSpringPhysics.edgeParkPosition(600f, 500f, 720, 1600, 2f)
        assertTrue(parkLeftX < 100f)
        assertTrue(parkRightX > 600f)

        assertFalse(PointerSpringPhysics.labelAboveTarget(topPx = 10f, density = 2f))
        assertTrue(PointerSpringPhysics.labelAboveTarget(topPx = 220f, density = 2f))
    }

    @Test
    fun highRiskConfirmAndHudPillFormat() {
        assertTrue(PointerSpringPhysics.isHighRiskConfirmLabel("Confirm Order"))
        assertTrue(PointerSpringPhysics.isHighRiskConfirmLabel("পেমেন্ট করুন"))
        assertFalse(PointerSpringPhysics.isHighRiskConfirmLabel("Search"))

        val pill = PointerSpringPhysics.formatHudPill(850L, "Tree", "Search")
        assertTrue(pill.contains("0.9s") || pill.contains("0.8s"))
        assertTrue(pill.contains("Tree"))
        assertTrue(pill.contains("Search"))
    }

    @Test
    fun mcpTimingStatsComputesMedianCorrectly() {
        McpTimingStats.reset()
        McpTimingStats.record(1200L, "Tree")
        McpTimingStats.record(400L, "Cache")
        McpTimingStats.record(800L, "Tree")
        val snap = McpTimingStats.snapshot()
        assertEquals(3, snap.count)
        assertEquals(800L, snap.lastMs)
        assertEquals(800L, snap.p50Ms)
        assertEquals("Tree", snap.lastTier)
    }
}
