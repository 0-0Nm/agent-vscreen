package com.kilon.agentvscreen.cmd

import org.junit.Assert.*
import org.junit.Test

class TextWindowTest {
    @Test fun transientReturnIsNotLost() {
        val t = TextWindow.Transitions()
        t.add(0, "a", false); t.add(50, "a", false); t.add(100, "b", true); t.add(190, "a", false)
        assertTrue(t.returned)
        assertEquals(listOf(100L, 190L), t.times)
        assertFalse(t.cut)
    }
    @Test fun historyIsBounded() {
        val t = TextWindow.Transitions()
        repeat(34) { t.add(it.toLong(), it.toString(), it > 0) }
        assertEquals(33, t.count)
        assertEquals(16, t.times.size)
        assertTrue(t.cut)
        assertFalse(t.returned)
    }
    @Test fun mixedTextRoundTrips() {
        for (limit in listOf(2, 3, 2047, 2048, 2049, 8192)) {
            val input = "中🚀\r\n\t…".repeat(12000)
            val out = StringBuilder()
            var offset = 0
            while (true) {
                val page = TextWindow.read(input, offset, limit)
                assertTrue(page.text.length in 1..limit)
                assertFalse(Character.isHighSurrogate(page.text.last()))
                out.append(page.text)
                offset = page.next ?: break
                assertEquals(out.length, offset)
            }
            assertEquals(input, out.toString())
        }
    }
    @Test fun rejectsMidPairAndInvalidRanges() {
        for ((offset, limit) in listOf(1 to 2, -1 to 3, 3 to 2, 0 to 1, 0 to 8193)) {
            assertTrue(runCatching { TextWindow.read("🚀", offset, limit) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertNull(TextWindow.read("", 0, 2).next)
    }
    @Test fun changedSourceAndScopeInvalidateReference() {
        fun ref(scope: String, text: String) = TextWindow.reference(scope, 3, "0.1", null, "TextView", TextWindow.digest(TextWindow.bytes(text)))
        assertNotEquals(ref("a", "alpha"), ref("b", "alpha"))
        assertNotEquals(ref("a", "alpha"), ref("a", "alpha!"))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", TextWindow.digest(TextWindow.bytes("abc")))
        assertTrue(runCatching { TextWindow.bytes("\uD800") }.isFailure)
    }
    @Test fun deltasRequireFreshScopedBaseline() {
        val d = TextWindow.Deltas()
        val a = d.compare("s1", setOf("a", "b"), null, 100)
        assertNull(d.compare("s2", emptySet(), a.snapshot, 101).previous)
        val b = d.compare("s1", setOf("b", "c"), a.snapshot, 102)
        assertEquals(setOf("a"), b.removed)
        assertEquals(setOf("a", "b"), b.previous)
        assertNull(d.compare("s1", emptySet(), a.snapshot, 60101).previous)
    }
    @Test fun cancellationDuringWriteLeavesNoPartialFile() {
        val dir = java.nio.file.Files.createTempDirectory("atvsx-cancel").toFile()
        try {
            val data = ByteArray(600000)
            var ticks = 0
            assertTrue(runCatching { TextWindow.store(dir, data, TextWindow.digest(data), { check(++ticks < 2) }) {} }.isFailure)
            assertEquals(2, ticks)
            assertEquals(0, dir.listFiles()!!.size)
        } finally { dir.deleteRecursively() }
    }
    @Test fun wakeupRequiresBothPackageAndWindow() {
        val s = com.kilon.agentvscreen.host.VScreenAccessibilityService.Companion.Signal("app", 5)
        assertTrue(s.matches("app", 5))
        assertFalse(s.matches("other", 5))
        assertFalse(s.matches(null, 5))
        assertFalse(s.matches("app", 6))
        assertTrue(s.pulse.offer(true))
        assertFalse(s.pulse.offer(true))
    }
    @Test fun boundedUtf8MatchesWholeTextAcrossBufferEdges() {
        for (len in listOf(0, 16384, 16385, 65533, 65534, 65535, 65536, 65537)) {
            val text = "a".repeat(len) + "🚀文\r\n".repeat(20000)
            val data = TextWindow.bytes(text)
            val stamp = TextWindow.stamp(text) {}
            assertEquals(TextWindow.digest(data), stamp.sha256)
            assertEquals(data.size, stamp.size)
        }
        val bad = "a".repeat(65535) + 0xD800.toChar()
        assertTrue(runCatching { TextWindow.stamp(bad) {} }.isFailure)
    }
    @Test fun stampCanStopBetweenBuffers() {
        var checks = 0
        assertTrue(runCatching { TextWindow.stamp("x".repeat(500000)) { check(++checks < 3) } }.isFailure)
        assertEquals(3, checks)
    }
    @Test fun exactExportAndCancellation() {
        val dir = java.nio.file.Files.createTempDirectory("atvsx-test").toFile()
        try {
            val bytes = TextWindow.bytes("源码🪐\r\n".repeat(100000))
            val hash = TextWindow.digest(bytes)
            var calls = 0
            assertTrue(runCatching { TextWindow.store(dir, bytes, hash) { check(++calls < 2) } }.isFailure)
            assertTrue(runCatching { TextWindow.store(dir, bytes, "mismatch") {} }.isFailure)
            assertEquals(0, dir.listFiles()!!.size)
            val file = TextWindow.store(dir, bytes, hash) {}
            assertArrayEquals(bytes, file.readBytes())
        } finally { dir.deleteRecursively() }
    }
}
