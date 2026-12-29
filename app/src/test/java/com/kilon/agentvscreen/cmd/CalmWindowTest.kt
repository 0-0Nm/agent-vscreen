package com.kilon.agentvscreen.cmd

import org.junit.Assert.*
import org.junit.Test
import com.kilon.agentvscreen.cmd.CalmWindow.Result

class CalmWindowTest {
    private val w = CalmWindow()
    private fun tick(i: Int, diff: Double = 0.01, drift: Double = 0.02) =
        w.add(i.toLong(), 200L*i, 200L*i, diff, drift)
    @Test fun optInOnly() {
        assertEquals("calm", Steps.parseAll("wait calm 3s").single().until!!.single().kind)
        assertEquals("still", Steps.cond("stable").kind)
        assertEquals("still", Steps.cond("still").kind)
        assertTrue(runCatching { Steps.cond("calm:invalid") }.isFailure)
    }
    @Test fun smallMotionNeedsElapsedSourceTime() {
        for (i in 1..6) assertNotEquals(Result.MET, tick(i))
        assertEquals(Result.MET, tick(7))
    }
    @Test fun duplicateOrStaleFramesCannotPass() {
        tick(1)
        repeat(20) { assertEquals(Result.IGNORE, tick(1)) }
        assertEquals(Result.RESET, w.add(2, 200, 1000, 0.0, 0.0))
        assertEquals(Result.START, tick(9))
        assertEquals(Result.START, tick(12))
    }
    @Test fun driftAndSuddenMotionRestart() {
        for (i in 1..6) tick(i)
        assertEquals(Result.START, tick(7, drift = 0.06))
        assertEquals(Result.START, tick(8, diff = 0.1))
        w.reset()
        assertEquals(Result.START, tick(9))
    }
}
