package com.kilon.agentvscreen.core

internal object LitPolicy {
    fun matches(pkg: String): Boolean {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(pkg.toByteArray()).joinToString("") { "%02x".format(it) }
            return digest == "c2a8914ad0dfa7951c7552b659261b3e7bd8d63e4644460f846a7f0944704780"
    }
    fun workArgs(a: List<String>, verb: String) = a.size == 6 && a[0] == verb && a[2] == "--work" &&
        a[5] == "--confirmed" && a[1].isNotBlank() && ';' !in a[1] && a[1].none { it.isISOControl() } &&
        a[3].matches(Regex("[1-9][0-9]{0,8}")) && a[4].matches(Regex("[1-9][0-9]{0,17}"))
    fun workValid(age: Long, current: Boolean, pending: Boolean, body: String) = age in 0L until 120000L &&
        current && (!pending || body == "clear")
    fun normalize(a: List<String>): List<String> {
        if (a.size != 6 || a[0] != "launch" || a[2] != "--lit-only") return emptyList()
        return listOf("lit-launch-test", a[1], a[3], a[4], a[5]).filterOrEmpty()
    }
    private fun List<String>.filterOrEmpty() = if (valid(this)) this else emptyList()

    fun valid(a: List<String>) = a.size == 5 && a[0] == "lit-launch-test" && a[4] == "--confirmed" &&
        a[1].matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z0-9_]+)+")) &&
        (a[2].toIntOrNull() ?: 0) > 0 && (a[3].toLongOrNull() ?: 0L) > 0
    fun reason(empty: Boolean, used: Boolean, group: Int, main: Int, primaryOn: Boolean, sideOn: Boolean, unlocked: Boolean, log: Boolean, accessibility: Boolean) = when {
        !empty -> "DISPLAY_NOT_EMPTY"
        used -> "ALREADY_ATTEMPTED"
        group < 0 || main < 0 -> "GROUP_UNKNOWN"
        group != 0 || main != 0 -> "NOT_LIT_PROFILE"
        !primaryOn || !sideOn || !unlocked -> "LIGHT_OR_UNLOCK_UNCONFIRMED"
        !log -> "LOCAL_LOG_REQUIRED"
        !accessibility -> "ACCESSIBILITY_REQUIRED"
        else -> "CHECK_AT_DISPATCH"
    }
    fun allowed(group: Int, main: Int, primaryOn: Boolean, sideOn: Boolean, unlocked: Boolean) =
        group == 0 && main == 0 && primaryOn && sideOn && unlocked
}
