package com.kilon.agentvscreen.core

internal object LitPolicy {
    fun matches(pkg: String): Boolean {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(pkg.toByteArray()).joinToString("") { "%02x".format(it) }
            return digest == "c2a8914ad0dfa7951c7552b659261b3e7bd8d63e4644460f846a7f0944704780"
    }
    fun normalize(a: List<String>): List<String> {
        if (a.size != 6 || a[0] != "launch" || a[2] != "--lit-only") return emptyList()
        return listOf("lit-launch-test", a[1], a[3], a[4], a[5]).filterOrEmpty()
    }
    private fun List<String>.filterOrEmpty() = if (valid(this)) this else emptyList()

    fun valid(a: List<String>) = a.size == 5 && a[0] == "lit-launch-test" && a[4] == "--confirmed" &&
        a[1].matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z0-9_]+)+")) &&
        (a[2].toIntOrNull() ?: 0) > 0 && (a[3].toLongOrNull() ?: 0L) > 0
    fun allowed(group: Int, main: Int, primaryOn: Boolean, sideOn: Boolean, unlocked: Boolean) =
        group == 0 && main == 0 && primaryOn && sideOn && unlocked
}
