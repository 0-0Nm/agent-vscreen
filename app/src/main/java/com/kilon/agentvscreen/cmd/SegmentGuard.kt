package com.kilon.agentvscreen.cmd

internal object SegmentGuard {
    fun block(stopped: Boolean, taken: Boolean, ownerMatches: Boolean, sameDisplay: Boolean): String? = when {
        stopped -> "USER_STOPPED"
        taken -> "USER_TAKEOVER"
        !ownerMatches -> "SESSION_CHANGED"
        !sameDisplay -> "STALE_SCREEN"
        else -> null
    }
    fun delay(leftMs: Long, workMs: Long): Long = minOf(leftMs.coerceAtLeast(0L),
        (100L - workMs.coerceIn(0L, 100L)).coerceAtLeast(16L))
}
