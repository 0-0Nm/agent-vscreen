package com.kilon.agentvscreen.cmd

/** Visual observation only. Does not imply readiness, success or lack of loading. */
internal class CalmWindow {
    enum class Result { RESET, IGNORE, START, MORE, MET }
    private var lastVersion = -1L
    private var started = -1L
    private var last = -1L
    private var samples = 0
    fun reset() { lastVersion = -1; started = -1; last = -1; samples = 0 }
    fun add(version: Long, received: Long, now: Long, adjacent: Double, drift: Double): Result {
        if (version <= 0 || received <= 0 || now - received !in 0L..350L) {
            reset(); return Result.RESET
        }
        if (version == lastVersion || received == last) return Result.IGNORE
        val restart = started < 0 || version < lastVersion || received - last !in 1L..400L ||
            adjacent !in 0.0..0.025 || drift !in 0.0..0.04
        last = received
        lastVersion = version
        if (restart) { started = received; samples = 1; return Result.START }
        samples++
        return if (samples >= 6 && received - started >= 1200) Result.MET else Result.MORE
    }
}
