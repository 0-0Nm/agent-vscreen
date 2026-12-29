package com.kilon.agentvscreen.cmd

import org.junit.Assert.*
import org.junit.Test

class FrameProbeTest {
    @Test fun boundedCommands() {
        assertEquals(0L, FrameProbe.duration(listOf("frame-info"))!!)
        for (t in listOf("99", "3001", "-1", "x")) assertNull(FrameProbe.duration(listOf("frame-watch", t)))
        assertEquals(3000L, FrameProbe.duration(listOf("frame-watch", "3000"))!!)
    }
    @Test fun noEvidenceIsNotStillness() {
        val s = FrameProbe.Samples()
        assertEquals("NO_NEW_FRAME", s.summary().getString("observation"))
        s.add(1, 10, 1) { IntArray(1024) }
        s.add(1, 11, 2) { error("duplicate") }
        s.add(2, 10, 3) { error("same delivery") }
        assertEquals(2, s.duplicates)
        assertEquals("NO_PAIR", s.summary().getString("observation"))
        assertTrue(s.summary().isNull("changedPairs"))
    }
    @Test fun countsSampledMotionNotVersions() {
        val s = FrameProbe.Samples()
        s.add(1, 10, 1) { IntArray(1024) }
        s.add(2, 20, 2) { IntArray(1024) { 40 } }
        assertEquals("NO_SAMPLED_CHANGE", s.summary().getString("observation"))
        s.add(3, 30, 3) { IntArray(1024) { if (it < 2) 255 else 40 } }
        assertEquals(2, s.peak); assertEquals(3L, s.peakMs); assertEquals(1, s.changedPairs)
    }
}
