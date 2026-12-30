package com.farid.divepilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveSafetyGuardsTest {

    @Test
    fun screenVersionGuard_rejectsStaleVersionAndAllowsMatchingOrOmitted() {
        assertTrue(ScreenVersionGuard.checkFreshness(null, 5L, "tap_id").ok)
        assertTrue(ScreenVersionGuard.checkFreshness(0L, 5L, "tap_id").ok)
        assertTrue(ScreenVersionGuard.checkFreshness(5L, 5L, "tap_id").ok)

        val stale = ScreenVersionGuard.checkFreshness(4L, 5L, "tap_id")
        assertFalse(stale.ok)
        assertTrue(stale.stale)
        assertTrue(stale.message.contains("expected screenVersion=4"))
        assertTrue(stale.message.contains("current=5"))
    }

    @Test
    fun stuckLoopBrake_tripsOnlyAfterThreeIdenticalConsecutiveStates() {
        val brake = StuckLoopBrake(threshold = 3)
        assertFalse(brake.recordAndCheck("com.youtube", "home_feed_hash_1"))
        assertFalse(brake.recordAndCheck("com.youtube", "home_feed_hash_1"))
        assertTrue(brake.recordAndCheck("com.youtube", "home_feed_hash_1"))

        // Changing screen resets the consecutive streak.
        assertFalse(brake.recordAndCheck("com.youtube", "search_results_2"))
        assertFalse(brake.recordAndCheck("com.youtube", "search_results_2"))
        assertTrue(brake.recordAndCheck("com.youtube", "search_results_2"))

        brake.reset()
        assertEquals(0, brake.currentCount())
    }

    @Test
    fun openUrlPolicy_allowsHttpsOnlyAndRejectsUnsafeSchemesOrCredentials() {
        val ok = OpenUrlPolicy.validate("https://www.youtube.com/results?search_query=news")
        assertTrue(ok.allowed)

        assertFalse(OpenUrlPolicy.validate("http://example.com").allowed)
        assertFalse(OpenUrlPolicy.validate("javascript:alert(1)").allowed)
        assertFalse(OpenUrlPolicy.validate("file:///etc/passwd").allowed)
        assertFalse(OpenUrlPolicy.validate("content://contacts/people").allowed)
        assertFalse(OpenUrlPolicy.validate("https://user:pass@example.com").allowed)
        assertFalse(OpenUrlPolicy.validate("   ").allowed)
    }
}
