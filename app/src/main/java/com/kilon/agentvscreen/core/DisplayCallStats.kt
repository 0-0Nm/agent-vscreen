package com.kilon.agentvscreen.core

/** Completed client calls only. No lock spans the call, clock or JSON encoding. */
internal class DisplayCallStats(private val nowNs: () -> Long = System::nanoTime) {
    internal data class Totals(val count: Long, val failures: Long, val totalNs: Long)

    private val lock = Any()
    private var count = 0L
    private var failures = 0L
    private var totalNs = 0L

    fun snapshot(): Totals = synchronized(lock) { Totals(count, failures, totalNs) }

    fun <T> measure(call: () -> T): T {
        val start = nowNs()
        var completed = false
        try {
            val value = call()
            completed = true
            return value
        } finally {
            val elapsed = (nowNs() - start).coerceAtLeast(0L)
            synchronized(lock) {
                count++
                if (!completed) failures++
                totalNs += elapsed.coerceAtMost(Long.MAX_VALUE - totalNs)
            }
        }
    }
}

internal object DisplayCallMetrics {
    val group = DisplayCallStats()
    val route = DisplayCallStats()
}
