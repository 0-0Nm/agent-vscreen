package com.kilon.agentvscreen.core

internal object LitPolicy {
    fun valid(a: List<String>) = a.size == 5 && a[0] == "lit-launch-test" && a[4] == "--confirmed" &&
        a[1].matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z0-9_]+)+")) &&
        (a[2].toIntOrNull() ?: 0) > 0 && (a[3].toLongOrNull() ?: 0L) > 0
    fun allowed(group: Int, main: Int, primaryOn: Boolean, sideOn: Boolean, unlocked: Boolean) =
        group == 0 && main == 0 && primaryOn && sideOn && unlocked
}
