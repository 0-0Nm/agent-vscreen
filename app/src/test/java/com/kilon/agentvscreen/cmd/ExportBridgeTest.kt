package com.kilon.agentvscreen.cmd

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ExportBridgeTest {
    private val scope = ExportBridge.Scope("one", 2, 3, "p")
    private var now = 0L
    private val bridge = ExportBridge { now }
    private fun sample(test: (File, ByteArray, String) -> Unit) {
        val f = File.createTempFile("sample", ".txt")
        try {
            val bytes = TextWindow.bytes("中文🚀\r\n".repeat(25000))
            f.writeBytes(bytes)
            test(f, bytes, bridge.issue(scope, f, bytes))
        } finally { f.delete() }
    }
    @Test fun exactAndResumable() = sample { _, bytes, key ->
        fun part(i: Int) = bridge.read(key, "one", i) { it == scope }!!
        assertNull(bridge.read(key, "two", 0) { true })
        assertNull(bridge.read(key, "one", 1) { true })
        assertArrayEquals(bytes, part(0) + part(ExportBridge.BLOCK))
        assertArrayEquals(part(0), part(0))
    }
    @Test fun changedFileIsRevoked() = sample { file, bytes, key ->
        file.writeBytes(bytes.reversedArray())
        assertNull(bridge.read(key, "one", 0) { true })
        file.writeBytes(bytes)
        assertNull(bridge.read(key, "one", 0) { true })
    }
    @Test fun expiryAndHandoff() = sample { f, data, key ->
        var calls = 0
        assertNull(bridge.read(key, "one", 0) { ++calls == 1 })
        assertNull(bridge.read(key, "one", 0) { true })
        val id = bridge.issue(scope, f, data)
        now = ExportBridge.TTL
        assertNull(bridge.read(id, "one", 0) { true })
    }
    @Test fun onlyLatestNamedGrant() = sample { f, data, key ->
        assertFalse(ExportBridge.named("default"))
        assertFalse(ExportBridge.named("a/b"))
        val id = bridge.issue(scope, f, data)
        assertNull(bridge.read(key, "one", 0) { true })
        bridge.revoke(id, "one")
        assertNull(bridge.read(id, "one", 0) { true })
    }
}
