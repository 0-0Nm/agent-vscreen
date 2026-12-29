package com.kilon.agentvscreen.cmd
import java.io.File
import java.security.MessageDigest

/** Pure slicer. Input must already be scoped, non-password and authorized for this read.
 * Offsets and limits are UTF-16 units; the caller must bind all pages to one snapshot.
 * A final page only means end of observed text, not end of the original file. */
internal object TextWindow {
    // Per-command only. No node objects, source text or digests returned to caller.
    fun staleWait(probe: Int, different: Boolean, identityChanged: Boolean): Boolean =
        identityChanged || (probe == 1 && different)
    class Transitions {
        private var previous: String? = null
        private var away = false
        val times = mutableListOf<Long>()
        var count = 0; private set
        var returned = false; private set
        val cut get() = count > times.size
        fun add(elapsed: Long, current: String, different: Boolean) {
            if (previous != null && previous != current) {
                count++
                if (times.size < 16) times.add(elapsed)
            }
            if (away && !different) returned = true
            away = different
            previous = current
        }
    }
    data class Page(val text: String, val next: Int?, val observedLength: Int)

    fun read(source: String, offset: Int, limit: Int): Page {
        require(offset in 0..source.length && limit in 2..8192)
        fun splitsPair(i: Int) = i > 0 && i < source.length &&
            Character.isSurrogatePair(source[i - 1], source[i])
        require(!splitsPair(offset))
        var end = offset + minOf(limit, source.length - offset)
        if (splitsPair(end)) end--
        return Page(source.substring(offset, end), end.takeIf { it < source.length }, source.length)
    }
    fun bytes(text: String): ByteArray = text.toByteArray(Charsets.UTF_8).also {
        require(String(it, Charsets.UTF_8) == text)
    }
    data class Stamp(val sha256: String, val size: Int)
    // Revalidate the whole observation without retaining its contents across calls.
    fun stamp(text: String, guard: () -> Unit): Stamp {
        guard()
        if (text.length <= 16384) {
            val data = bytes(text)
            return Stamp(digest(data), data.size)
        }
        val md = MessageDigest.getInstance("SHA-256")
        val encoder = Charsets.UTF_8.newEncoder()
        val source = java.nio.CharBuffer.wrap(text)
        val buffer = java.nio.ByteBuffer.allocate(65536)
        var size = 0
        do {
            guard()
            buffer.clear()
            val state = encoder.encode(source, buffer, true)
            require(!state.isError)
            size += buffer.position()
            md.update(buffer.array(), 0, buffer.position())
        } while (state.isOverflow)
        guard()
        return Stamp(md.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }, size)
    }
    fun digest(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun reference(scope: String, window: Int, path: String, resource: String?, type: String?, hash: String): String {
        val identity = listOf(scope, window.toString(), path, resource, type, hash)
            .joinToString("") { "${it?.length ?: -1}:$it" }
        return path + ":" + digest(bytes(identity))
    }

    fun store(dir: File, data: ByteArray, expected: String, tick: () -> Unit = {}, guard: () -> Unit): File {
        guard()
        check(dir.mkdirs() || dir.isDirectory)
        val temp = File.createTempFile("node-", ".part", dir)
        val file = File(dir, temp.nameWithoutExtension + ".txt")
        try {
            temp.outputStream().use { stream ->
                var offset = 0
                while (offset < data.size) {
                    if (offset % 262144 == 0) tick()
                    val length = minOf(65536, data.size - offset)
                    stream.write(data, offset, length)
                    offset += length
                }
            }
            val md = MessageDigest.getInstance("SHA-256")
            temp.inputStream().buffered().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    tick()
                    val count = input.read(buf)
                    if (count < 0) break
                    md.update(buf, 0, count)
                }
            }
            val actual = md.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            if (actual != expected) throw java.io.IOException("EXPORT_VERIFY_FAILED")
            guard()
            check(!file.exists() && temp.renameTo(file))
            return file
        } finally { temp.delete() }
    }
    // Only fingerprints, never node text. Missing baselines require a full observation.
    internal class Deltas {
        private val history = linkedMapOf<String, Pair<Long, Set<String>>>()
        data class Change(val snapshot: String, val previous: Set<String>?, val removed: Set<String>)
        @Synchronized fun compare(scope: String, refs: Set<String>, base: String?, now: Long): Change {
            history.entries.removeAll { now - it.value.first !in 0L..60000L }
            val prefix = digest(bytes(scope)) + ":"
            val prior = base?.let { history[prefix + it]?.second }
            val id = digest(bytes(prefix + refs.sorted().joinToString(";")))
            history.remove(prefix + id)
            history[prefix + id] = now to refs.toSet()
            if (history.size > 16) history.remove(history.keys.first())
            return Change(id, prior, prior.orEmpty() - refs)
        }
    }
}
