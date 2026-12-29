package com.kilon.agentvscreen.cmd

import org.junit.Assert.*
import org.junit.Test

class SegmentGuardTest {
    @Test fun observationsMustBeConsecutiveAndScoped() {
        val g = SegmentGuard.GoalStreak("p")
        assertFalse(g.observe("p", true))
        assertFalse(g.observe("q", true))
        assertFalse(g.observe("p", true))
        assertFalse(g.observe(null, false))
        assertFalse(g.observe("p", true))
        assertFalse(g.observe("p", false))
        assertFalse(g.observe("p", true))
        assertTrue(g.observe("p", true))
    }
    @Test fun terminalGoalIsExplicit() {
        val goal = Steps.parseAll("tap 1 2; wait-new text:详情 2s").last()
        assertTrue(goal.waitNew)
        assertEquals(2000L, goal.untilMs!!)
        assertFalse(Steps.parseAll("tap 1 2; wait text:详情").last().waitNew)
    }
    @Test fun rejectUnsafeGoalShapes() {
        for (s in listOf("wait-new text:a", "tap 1 2; wait-new text:a; back", "type abc; wait-new text:a",
            "tap 1 2 until change; wait-new text:a", "back; wait-new still", "back; wait-new text:a or text:b")) {
            assertTrue(s, runCatching { Steps.parseAll(s) }.isFailure)
        }
    }
    @Test fun ownershipAndGenerationAreBothRequired() {
        assertNull(SegmentGuard.block(false, false, true, true))
        assertEquals("USER_STOPPED", SegmentGuard.block(true, true, false, false))
        assertEquals("USER_TAKEOVER", SegmentGuard.block(false, true, false, false))
        assertEquals("SESSION_CHANGED", SegmentGuard.block(false, false, false, true))
        assertEquals("STALE_SCREEN", SegmentGuard.block(false, false, true, false))
    }
    @Test fun pollBudgetPaysForProbeWorkAndDoesNotSpin() {
        assertEquals(100L, SegmentGuard.delay(300, 0))
        assertEquals(25L, SegmentGuard.delay(300, 75))
        assertEquals(16L, SegmentGuard.delay(300, 900))
        assertEquals(8L, SegmentGuard.delay(8, 0))
        assertEquals(0L, SegmentGuard.delay(-1, 40))
    }
}
