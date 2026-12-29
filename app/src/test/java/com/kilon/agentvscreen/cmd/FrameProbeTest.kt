package com.kilon.agentvscreen.cmd

import org.junit.Assert.*
import org.junit.Test

class FrameProbeTest {
    @Test fun invalidCropsNeverFallBackToFullFrame() {
        for (spec in listOf("cell:-1", "cell:16", "cell:", "0", "Cell:0", "cell:01"))
            assertNull(FrameProbe.duration(listOf("frame-peak", "500", spec)))
        assertNull(FrameProbe.duration(listOf("frame-watch", "500", "cell:0")))
        assertEquals(500L, FrameProbe.duration(listOf("frame-peak", "500", "cell:15"))!!)
    }
    @Test fun oddImageIsPartitionedOnce() {
        val covered = IntArray(101*57)
        for (i in 0..15) {
            val a = FrameProbe.bounds(i, 101, 57)
            for (y in a[1] until a[3]) for (x in a[0] until a[2]) covered[y*101+x]++
        }
        assertTrue(covered.all { it == 1 })
        assertArrayEquals(intArrayOf(75,42,101,57), FrameProbe.bounds(15,101,57))
    }
    @Test fun peakRequiresExplicitDurationAndNamedSession() {
        assertNull(FrameProbe.duration(listOf("frame-peak")))
        assertNull(FrameProbe.duration(listOf("frame-peak", "3001")))
        assertEquals(100L, FrameProbe.duration(listOf("frame-peak", "100"))!!)
        assertTrue(FrameProbe.run("default", listOf("frame-peak", "500")) { error("no image") }.exitCode != 0)
    }
    @Test fun peakKeepsFirstTieAndIgnoresDuplicate() {
        val s = FrameProbe.Samples()
        s.add(1, 1, 1) { IntArray(1024) }
        assertEquals(-1L, s.peakMs)
        s.add(2, 2, 50) { IntArray(1024).also { it[0] = 255 } }
        s.add(3, 3, 90) { IntArray(1024) }
        assertEquals(50L, s.peakMs)
        s.add(3, 4, 100) { error("duplicate") }
        s.add(4, 5, 140) { IntArray(1024) { 255 } }
        assertEquals(140L, s.peakMs)
    }
    @Test fun mapsQuadrantsAndSumsRepeatedChanges() {
        val s = FrameProbe.Samples()
        s.add(1, 1, 0) { IntArray(1024) }
        s.add(2, 2, 100) { IntArray(1024).also { a -> for (i in listOf(0, 31, 992, 1023, 1022)) a[i] = 255 } }
        s.add(3, 3, 200) { IntArray(1024) }
        val json = s.summary()
        val cells = json.getJSONArray("cells4x4")
        for (i in 0..15) assertEquals(when (i) { 0,3,12 -> 2; 15 -> 4; else -> 0 }, cells.getInt(i))
        assertEquals(10, json.getInt("totalChangedSamples"))
        assertEquals(15, json.getJSONArray("timeline").getJSONObject(0).getInt("mostActiveCell"))
    }
    @Test fun timelineIsBoundedAndUnavailableIsNotZero() {
        val s = FrameProbe.Samples()
        assertTrue(s.summary().isNull("cells4x4"))
        for (i in 1L..40L) s.add(i, i, i) { IntArray(1024) { if (i % 2 == 0L) 255 else 0 } }
        val json = s.summary()
        assertEquals(32, json.getJSONArray("timeline").length())
        assertTrue(json.getBoolean("timelineTruncated"))
        assertEquals(39*1024, json.getInt("totalChangedSamples"))
    }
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
