package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for pen annotation + tile/widget quick-start status. */
class PenAnnotationTest {

    @Test fun sanitizeAcceptsValidStroke() {
        val pts = PenAnnotation.sanitize(listOf(100, 200, 300, 400, 500, 600))
        assertEquals(listOf(100, 200, 300, 400, 500, 600), pts)
    }

    @Test fun sanitizeRejectsTooFewPoints() {
        assertNull(PenAnnotation.sanitize(emptyList()))
        assertNull(PenAnnotation.sanitize(listOf(100, 200)))
        assertNull(PenAnnotation.sanitize(listOf(100, 200, 100, 200)))
    }

    @Test fun sanitizeRejectsOutOfRange() {
        assertNull(PenAnnotation.sanitize(listOf(0, 0, 1001, 500)))
        assertNull(PenAnnotation.sanitize(listOf(0, 0, -1, 500)))
    }

    @Test fun sanitizeDropsDuplicatesAndRejectsOverCap() {
        val pts = PenAnnotation.sanitize(
            listOf(10, 10, 10, 10, 20, 20, 30, 30)
        )
        assertEquals(listOf(10, 10, 20, 20, 30, 30), pts)
        val raw = ArrayList<Int>()
        repeat(PenAnnotation.MAX_POINTS + 1) { raw.add(it % 1000); raw.add((it * 3) % 1000) }
        assertNull(PenAnnotation.sanitize(raw))
    }

    @Test fun sanitizeRejectsOddLength() {
        assertNull(PenAnnotation.sanitize(listOf(0, 0, 100, 100, 200)))
    }

    @Test fun setupJsonDeclaresPenPointsOnlyInFullMode() {
        val full = LiveProtocol.setupJson("gemini-4-live", minimal = false)
        assertTrue(full.contains("\"points\":{\"type\":\"ARRAY\""))
        assertTrue(full.contains("pen"))
        val minimal = LiveProtocol.setupJson("gemini-4-live", minimal = true)
        assertTrue(!minimal.contains("annotate_screen"))
        assertTrue(!minimal.contains("\"points\""))
    }

    @Test fun ellipseIsClosedAndInRange() {
        val pts = PenAnnotation.ellipsePoints(500, 500, 90, 60)
        assertTrue(pts.size >= 26)
        assertTrue(pts.all { it in 0..1000 })
        // Closed stroke: first and last point are near each other.
        val dx = pts[0] - pts[pts.size - 2]
        val dy = pts[1] - pts[pts.size - 1]
        assertTrue(dx * dx + dy * dy <= 25)
    }

    @Test fun ellipseAtCornerStaysInRange() {
        val pts = PenAnnotation.ellipsePoints(5, 5, 120, 120)
        assertTrue(pts.all { it in 0..1000 })
        assertNotNull(PenAnnotation.sanitize(pts))
    }

    @Test fun penSpecParsesAndDerivesEndpoints() {
        val spec = LiveAnnotationSpec.parse(
            kind = "pen", x = -1, y = -1, label = "এখানে চাপুন",
            points = listOf(100, 100, 200, 150, 300, 100)
        )
        assertNotNull(spec)
        assertEquals("pen", spec!!.kind)
        assertEquals(100, spec.x)
        assertEquals(300, spec.x2)
        assertEquals(6, spec.points.size)
    }

    @Test fun penSpecRejectsBadPoints() {
        assertNull(
            LiveAnnotationSpec.parse(
                kind = "pen", x = 500, y = 500, points = listOf(500, 500)
            )
        )
        assertNull(
            LiveAnnotationSpec.parse(
                kind = "pen", x = 500, y = 500, points = emptyList()
            )
        )
    }

    @Test fun quickStartStatusPriority() {
        assertEquals(
            QuickStartStatus.RUNNING,
            QuickStartPolicy.status(agentRunning = true, accessibilityReady = false)
        )
        assertEquals(
            QuickStartStatus.READY,
            QuickStartPolicy.status(agentRunning = false, accessibilityReady = true)
        )
        assertEquals(
            QuickStartStatus.SETUP_NEEDED,
            QuickStartPolicy.status(agentRunning = false, accessibilityReady = false)
        )
    }
}
