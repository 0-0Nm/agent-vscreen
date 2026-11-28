package com.kilon.agentvscreen.api

/** Shared by native input and configuration writes; never silently clamp an invalid port. */
internal object PortSettingsPolicy {
    fun parse(input: String): Int? {
        val text = input.trim()
        if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
        return text.toIntOrNull()?.takeIf { it in 1024..65535 }
    }
    enum class Change { UNCHANGED, SAVE_ONLY, RESTART_LOCAL, STOP_BUILTIN_FIRST }
    fun change(current: Int, requested: Int, serviceRequested: Boolean, alive: Boolean, hasServer: Boolean, builtin: Boolean): Change {
        requireValid(requested)
        if (current == requested) return Change.UNCHANGED
        if (!serviceRequested || !alive || !hasServer) return Change.SAVE_ONLY
        return if (builtin) Change.STOP_BUILTIN_FIRST else Change.RESTART_LOCAL
    }
    fun requireValid(port: Int): Int {
        require(port in 1024..65535) { "Port must be in 1024..65535" }
        return port
    }
}

/** Listener lifecycle identity; combined with the server monitor when checking and publishing sockets. */
internal class ListenerGeneration {
    @Volatile private var generation = 0L
    fun invalidate(): Long = (++generation)
    fun isCurrent(value: Long): Boolean = value == generation
    fun current(): Long = generation
}
