package com.kilon.agentvscreen.cmd

import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Only metadata is retained. Expiry revokes transfer, not the user's saved file. */
internal class ExportBridge(private val clock: () -> Long) {
    data class Scope(val session: String, val display: Int, val generation: Long, val pkg: String)
    private class Grant(val scope: Scope, val file: File, val size: Int, val hashes: List<String>, val expires: Long)
    private val grants = linkedMapOf<String, Grant>()
    companion object {
        const val BLOCK = 262144
        const val TTL = 60000L
        fun named(s: String) = s != "default" && Regex("[A-Za-z0-9_.:-]{1,64}").matches(s)
    }
    @Synchronized fun clear() = grants.clear()
    @Synchronized fun revoke(key: String, sid: String) {
        if (grants[key]?.scope?.session == sid) grants.remove(key)
    }
    @Synchronized fun issue(scope: Scope, file: File, bytes: ByteArray): String {
        require(named(scope.session) && scope.display > 0 && bytes.size in 1..12582912)
        val hashes = (bytes.indices step BLOCK).map { TextWindow.digest(bytes.copyOfRange(it, minOf(bytes.size, it + BLOCK))) }
        val now = clock()
        grants.entries.removeAll { it.value.expires <= now || it.value.scope.session == scope.session }
        if (grants.size >= 4) grants.remove(grants.keys.first())
        val key = UUID.randomUUID().toString()
        grants[key] = Grant(scope, file.canonicalFile, bytes.size, hashes, now + TTL)
        return key
    }
    fun read(key: String, sid: String, offset: Int, allowed: (Scope) -> Boolean): ByteArray? {
        val g = synchronized(this) { grants[key] } ?: return null
        if (sid != g.scope.session || offset !in 0 until g.size || offset % BLOCK != 0) return null
        fun active() = clock() < g.expires && allowed(g.scope) && synchronized(this) { grants[key] === g && clock() < g.expires }
        try {
            if (active() && g.file.isFile && g.file.canonicalFile == g.file) {
                val data = ByteArray(minOf(BLOCK, g.size - offset))
                RandomAccessFile(g.file, "r").use {
                    check(it.length() == g.size.toLong())
                    it.seek(offset.toLong())
                    it.readFully(data)
                }
                if (TextWindow.digest(data) == g.hashes[offset / BLOCK] && active()) return data
            }
        } catch (_: Exception) { /* fail closed without logging paths */ }
        revoke(key, sid)
        return null
    }
}
