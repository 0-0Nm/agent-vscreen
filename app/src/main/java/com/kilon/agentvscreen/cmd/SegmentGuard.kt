package com.kilon.agentvscreen.cmd

internal object SegmentGuard {
    fun block(stopped: Boolean, taken: Boolean, ownerMatches: Boolean, sameDisplay: Boolean): String? = when {
        stopped -> "USER_STOPPED"
        taken -> "USER_TAKEOVER"
        !ownerMatches -> "SESSION_CHANGED"
        !sameDisplay -> "STALE_SCREEN"
        else -> null
    }
    // A blank transition frame breaks the streak. Never count hits across apps.
    class GoalStreak(private val pkg: String) {
        private var consecutive = 0
        fun observe(current: String?, hit: Boolean): Boolean {
            consecutive = if (pkg == current && hit) consecutive + 1 else 0
            return consecutive >= 2
        }
    }
    fun delay(leftMs: Long, workMs: Long): Long = minOf(leftMs.coerceAtLeast(0L),
        (100L - workMs.coerceIn(0L, 100L)).coerceAtLeast(16L))
}
