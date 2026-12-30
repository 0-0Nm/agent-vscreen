package com.kilon.agentvscreen.core

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class DisplayCallStatsTest {
    @Test fun totalsAreIndependentAndReadsDoNotReset() {
        var tick = 10L
        val group = DisplayCallStats { tick }
        val route = DisplayCallStats { tick }
        val marker = Any()
        assertSame(marker, group.measure { tick += 7; marker })
        group.measure { tick += 4 }
        val expected = DisplayCallStats.Totals(2, 0, 11)
        assertEquals(expected, group.snapshot())
        assertEquals(expected, group.snapshot())
        assertEquals(DisplayCallStats.Totals(0, 0, 0), route.snapshot())
    }

    @Test fun countsFailureOnceAndPropagatesOriginalThrowable() {
        var tick = -10L
        val stats = DisplayCallStats { tick }
        val sentinel = Exception()
        val failure = runCatching { stats.measure<Unit> { tick += 9; throw sentinel } }
        assertSame(sentinel, failure.exceptionOrNull())
        stats.measure { tick += 2 }
        assertEquals(DisplayCallStats.Totals(2, 1, 11), stats.snapshot())
    }

    @Test fun clockWrapAndSaturation() {
        var tick = Long.MAX_VALUE
        val stats = DisplayCallStats { tick }
        stats.measure { tick = Long.MIN_VALUE }
        assertEquals(1L, stats.snapshot().totalNs)
        stats.measure { tick = -1L }
        assertEquals(Long.MAX_VALUE, stats.snapshot().totalNs)
    }

    @Test fun concurrentCompletionsAreNotLost() {
        val tick = AtomicLong()
        val stats = DisplayCallStats { tick.getAndIncrement() }
        val workers = List(4) { thread { repeat(250) { stats.measure { Unit } } } }
        workers.forEach { it.join() }
        val totals = stats.snapshot()
        assertEquals(1000L, totals.count)
        assertEquals(0L, totals.failures)
        assertTrue(totals.totalNs >= totals.count)
    }
}
