package com.kilon.agentvscreen.cmd
import java.io.File
import java.security.MessageDigest

/** Pure slicer. Input must already be scoped, non-password and authorized for this read.
 * Offsets and limits are UTF-16 units; the caller must bind all pages to one snapshot.
 * A final page only means end of observed text, not end of the original file. */
internal object TextWindow {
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
    fun digest(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun reference(scope: String, window: Int, path: String, resource: String?, type: String?, hash: String): String {
        val identity = listOf(scope, window.toString(), path, resource, type, hash)
            .joinToString("") { "${it?.length ?: -1}:$it" }
        return path + ":" + digest(bytes(identity))
    }

    fun store(dir: File, data: ByteArray, expected: String, guard: () -> Unit): File {
        guard()
        check(dir.mkdirs() || dir.isDirectory)
        val temp = File.createTempFile("node-", ".part", dir)
        val file = File(dir, temp.nameWithoutExtension + ".txt")
        try {
            temp.outputStream().use { stream ->
                var offset = 0
                while (offset < data.size) {
                    guardIfNeeded(offset, guard)
                    val length = minOf(65536, data.size - offset)
                    stream.write(data, offset, length)
                    offset += length
                }
            }
            check(digest(temp.readBytes()) == expected)
            guard()
            check(!file.exists() && temp.renameTo(file))
            return file
        } finally { temp.delete() }
    }
    private fun guardIfNeeded(offset: Int, guard: () -> Unit) {
        if (offset > 0 && offset % 4194304 == 0) guard()
    }
}
