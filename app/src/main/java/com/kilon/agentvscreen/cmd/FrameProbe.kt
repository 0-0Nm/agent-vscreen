package com.kilon.agentvscreen.cmd

import android.os.SystemClock
import android.graphics.Bitmap
import com.kilon.agentvscreen.core.VScreenStore
import com.kilon.agentvscreen.core.VScreenPerception
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.core.BackgroundOperation as Op
import com.kilon.agentvscreen.core.VScreenShell
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.Semaphore

internal object FrameProbe {
    private val gate = Semaphore(1)
    fun duration(args: List<String>): Long? = when (args.firstOrNull()) {
        "frame-info" -> if (args.size == 1) 0L else null
        "frame-watch" -> args.singleDuration()
        "frame-peak" -> if (args.size == 2 || (args.size == 3 && cell(args[2]) != null))
            args.take(2).singleDuration() else null
        else -> null
    }
    private fun List<String>.singleDuration() = if (size == 2) get(1).toLongOrNull()?.takeIf { it in 100L..3000L } else null

    fun cell(spec: String): Int? = if (spec.matches(Regex("cell:([0-9]|1[0-5])"))) spec.substringAfter(':').toInt() else null
    fun bounds(index: Int, w: Int, h: Int): IntArray {
        require(index in 0..15 && w >= 4 && h >= 4)
        val x = index % 4; val y = index / 4
        return intArrayOf(x*w/4, y*h/4, (x+1)*w/4, (y+1)*h/4)
    }
    class Samples {
        private var version = 0L
        private var delivered = 0L
        private var last: IntArray? = null
        private val zones = IntArray(16)
        private val timeline = JSONArray()
        private var changedSamples = 0
        var samples = 0; private set
        var duplicates = 0; private set
        var changedPairs = 0; private set
        var peak = 0; private set
        var peakMs = -1L; private set
        fun add(v: Long, stamp: Long, elapsed: Long, read: () -> IntArray) {
            if (v <= version || stamp <= delivered) { duplicates++; return }
            val grid = read()
            require(grid.size == 1024)
            val old = last
            if (old != null) {
                var changes = 0
                val local = IntArray(16)
                for (i in grid.indices) {
                    val a = grid[i]; val b = old[i]
                    val r = ((a shr 16) and 255) - ((b shr 16) and 255)
                    val g = ((a shr 8) and 255) - ((b shr 8) and 255)
                    val bl = (a and 255) - (b and 255)
                    if (r*r + g*g + bl*bl > 1600) {
                        changes++
                        val zone = (i / 256) * 4 + (i % 32) / 8
                        local[zone]++; zones[zone]++
                    }
                }
                if (changes > 0) {
                    changedPairs++
                    changedSamples += changes
                    if (timeline.length() < 32) timeline.put(JSONObject().put("atMs", elapsed)
                        .put("changed", changes).put("mostActiveCell", local.indices.maxByOrNull { local[it] }))
                }
                if (changes > peak) { peak = changes; peakMs = elapsed }
            }
            last = grid; version = v; delivered = stamp; samples++
        }
        fun summary(local: Boolean = false) = JSONObject().put("samples", samples).put("duplicatePolls", duplicates)
            .put("comparedPairs", (samples - 1).coerceAtLeast(0)).put("sampledOnly", true)
            .put("changedPairs", if (samples >= 2) changedPairs else JSONObject.NULL)
            .put("peakChangedOf1024", if (samples >= 2) peak else JSONObject.NULL)
            .put("peakAtMs", if (peakMs >= 0) peakMs else JSONObject.NULL)
            .put("cells4x4", if (samples >= 2) JSONArray(zones.toList()) else JSONObject.NULL)
            .put("gridScope", if (local) "sourceRectLTRB" else "frame")
            .put("cellOrder", "relative to gridScope, top-left row-major 0..15; counts summed across pairs, not tap coordinates")
            .put("totalChangedSamples", if (samples >= 2) changedSamples else JSONObject.NULL)
            .put("timeline", timeline).put("timelineTruncated", changedPairs > timeline.length())
            .put("observation", when { samples == 0 -> "NO_NEW_FRAME"; samples == 1 -> "NO_PAIR"
                changedPairs == 0 -> "NO_SAMPLED_CHANGE"; else -> "SAMPLED_CHANGE" })
    }
    fun readable(pkg: String): Boolean = pkg.isNotBlank() && pkg != BuildConfig.APPLICATION_ID &&
        VScreenStore.ruleFor(pkg) != VScreenStore.Rule.BLOCK

    fun run(sid: String, args: List<String>, image: ((ByteArray) -> Unit)? = null): NativeOffloadResult {
        fun error(code: String) = NativeOffloadResult(1, JSONObject().put("ok", false).put("code", code).toString())
        val ms = duration(args) ?: return error("INVALID_ARGS")
        val capture = args.first() == "frame-peak"
        val cellIndex = args.getOrNull(2)?.let { cell(it) }
        var finalCheck: (() -> Unit)? = null
        if (capture && (image == null || sid == VScreenOffloadHandler.DEFAULT_SESSION)) return error("NAMED_MCP_SESSION_REQUIRED")
        var candidate: Bitmap? = null
        var jpeg: ByteArray? = null
        if (!gate.tryAcquire()) return error("FRAME_BUSY")
        try {
            val result = Op.agentAction(sid, null, isRead = true, describe = "副屏缓存帧诊断", strictReadOnly = true) { d ->
                val id = d.displayId; val turn = d.bufferTurn; val rotation = d.rotation
                val width = d.width; val height = d.height
                fun guard() {
                    val s = Op.state.value
                    if (id <= 0 || s.userStopped || s.takeoverSessionId != null || s.idle || s.displayId != id ||
                        s.generation != d.generation || s.ownerSessionId != sid || Op.acquireExistingOwned(sid) !== d ||
                        turn != d.bufferTurn || d.rotation != rotation || d.width != width || d.height != height)
                        throw Op.ActionError("STALE_SCREEN", "副屏或控制权变化")
                }
                guard()
                val out = JSONObject().put("displayId", id).put("generation", d.generation).put("turnDegrees", turn)
                    .put("width", width).put("height", height).put("cacheOnly", true)
                val pkg = VScreenShell.topPackage(id) ?: throw Op.ActionError("NO_TARGET", "无法确认目标")
                fun verify() {
                    if (!readable(pkg)) throw Op.ActionError("APP_BLOCKED", "应用不可读取")
                    if (VScreenShell.topPackage(id) != pkg) throw Op.ActionError("TARGET_CHANGED", "应用变化")
                    guard()
                }
                if (!readable(pkg)) throw Op.ActionError("APP_BLOCKED", "应用不可读取")
                if (capture) finalCheck = ::verify
                if (ms == 0L) {
                    val sample = d.cachedFrameInfo()
                    verify()
                    out.put("available", sample != null)
                    if (sample != null) out.put("version", sample.version).put("ageMs", sample.ageMs)
                        .put("receivedAtMs", sample.receivedAtMs).put("convertedAtMs", sample.convertedAtMs)
                        .put("clock", "elapsedRealtime")
                    return@agentAction out
                }
                val area = cellIndex?.let { bounds(it, width, height) } ?: intArrayOf(0, 0, width, height)
                val leftPx = area[0]; val topPx = area[1]
                val w = area[2] - leftPx; val h = area[3] - topPx
                if (cellIndex != null) out.put("cell", cellIndex).put("sourceRectLTRB", JSONArray(area.toList()))
                    .put("motionScope", "cell only; right/bottom exclusive; not input coordinates")
                val stats = Samples()
                val start = SystemClock.elapsedRealtime()
                val initial = d.frameVersion.value
                while (true) {
                    guard()
                    val frame = d.cachedFrameInfo()
                    val elapsed = SystemClock.elapsedRealtime() - start
                    if (frame != null && frame.version > initial && frame.receivedAtMs > start && frame.receivedAtMs <= start + ms) {
                        val b = frame.bitmap
                        if (b.width != width || b.height != height || b.isRecycled) throw Op.ActionError("STALE_FRAME", "帧尺寸或状态变化")
                        val priorPeak = stats.peak
                        stats.add(frame.version, frame.receivedAtMs, frame.receivedAtMs - start) {
                            verify()
                            IntArray(1024) { i -> b.getPixel(leftPx + (2*(i%32)+1)*w/64, topPx + (2*(i/32)+1)*h/64) }
                        }
                        if (capture && stats.peak > priorPeak) {
                            verify()
                            candidate?.recycle()
                            candidate = null
                            if (cellIndex == null) candidate = VScreenPerception.small(b, 720)
                            else {
                                val cut = Bitmap.createBitmap(b, leftPx, topPx, w, h)
                                try { candidate = VScreenPerception.small(cut, 720) }
                                finally { if (cut !== b) cut.recycle() }
                            }
                        }
                    }
                    val left = ms - (SystemClock.elapsedRealtime() - start)
                    if (left <= 0 || elapsed >= ms) break
                    Thread.sleep(minOf(100L, left))
                }
                verify()
                candidate?.let { owned ->
                    val stream = java.io.ByteArrayOutputStream()
                    check(owned.compress(Bitmap.CompressFormat.JPEG, 82, stream))
                    check(stream.size() in 1..1048576)
                    jpeg = stream.toByteArray()
                    out.put("previewWidth", owned.width).put("previewHeight", owned.height)
                    verify()
                }
                if (capture) out.put("peakImage", jpeg != null).put("sampleOnly", true)
                out.put("windowMs", ms).put("motion", stats.summary(cellIndex != null))
            }
            jpeg?.let { bytes ->
                val d = Op.acquireExistingOwned(sid)
                val state = Op.state.value
                if (state.takeoverSessionId != null || state.userStopped || state.idle || state.ownerSessionId != sid ||
                    d.generation != result.getLong("generation") || d.displayId != result.getInt("displayId")) return error("STALE_SCREEN")
                checkNotNull(finalCheck).invoke()
                image?.invoke(bytes)
            }
            return NativeOffloadResult(0, JSONObject().put("ok", true).put("data", result).toString())
        } catch (e: Op.ActionError) { return error(e.code) }
        catch (_: Exception) { return error("FRAME_UNAVAILABLE") }
        finally { candidate?.recycle(); gate.release() }
    }
}
