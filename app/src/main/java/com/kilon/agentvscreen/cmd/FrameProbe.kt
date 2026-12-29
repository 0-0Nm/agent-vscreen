package com.kilon.agentvscreen.cmd

import android.os.SystemClock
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
        else -> null
    }
    private fun List<String>.singleDuration() = if (size == 2) get(1).toLongOrNull()?.takeIf { it in 100L..3000L } else null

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
        fun summary() = JSONObject().put("samples", samples).put("duplicatePolls", duplicates)
            .put("comparedPairs", (samples - 1).coerceAtLeast(0)).put("sampledOnly", true)
            .put("changedPairs", if (samples >= 2) changedPairs else JSONObject.NULL)
            .put("peakChangedOf1024", if (samples >= 2) peak else JSONObject.NULL)
            .put("peakAtMs", if (peakMs >= 0) peakMs else JSONObject.NULL)
            .put("cells4x4", if (samples >= 2) JSONArray(zones.toList()) else JSONObject.NULL)
            .put("cellOrder", "frame top-left, row-major 0..15; counts summed across pairs, not tap coordinates")
            .put("totalChangedSamples", if (samples >= 2) changedSamples else JSONObject.NULL)
            .put("timeline", timeline).put("timelineTruncated", changedPairs > timeline.length())
            .put("observation", when { samples == 0 -> "NO_NEW_FRAME"; samples == 1 -> "NO_PAIR"
                changedPairs == 0 -> "NO_SAMPLED_CHANGE"; else -> "SAMPLED_CHANGE" })
    }
    fun run(sid: String, args: List<String>): NativeOffloadResult {
        fun error(code: String) = NativeOffloadResult(1, JSONObject().put("ok", false).put("code", code).toString())
        val ms = duration(args) ?: return error("INVALID_ARGS")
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
                if (ms == 0L) {
                    val sample = d.cachedFrameInfo()
                    guard()
                    out.put("available", sample != null)
                    if (sample != null) out.put("version", sample.version).put("ageMs", sample.ageMs)
                        .put("receivedAtMs", sample.receivedAtMs).put("convertedAtMs", sample.convertedAtMs)
                        .put("clock", "elapsedRealtime")
                    return@agentAction out
                }
                val pkg = VScreenShell.topPackage(id) ?: throw Op.ActionError("NO_TARGET", "无法确认目标")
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
                        stats.add(frame.version, frame.receivedAtMs, frame.receivedAtMs - start) {
                            if (VScreenShell.topPackage(id) != pkg) throw Op.ActionError("TARGET_CHANGED", "应用变化")
                            guard()
                            IntArray(1024) { i -> b.getPixel((2*(i%32)+1)*width/64, (2*(i/32)+1)*height/64) }
                        }
                    }
                    val left = ms - (SystemClock.elapsedRealtime() - start)
                    if (left <= 0 || elapsed >= ms) break
                    Thread.sleep(minOf(100L, left))
                }
                if (VScreenShell.topPackage(id) != pkg) throw Op.ActionError("TARGET_CHANGED", "应用变化")
                guard()
                out.put("windowMs", ms).put("motion", stats.summary())
            }
            return NativeOffloadResult(0, JSONObject().put("ok", true).put("data", result).toString())
        } catch (e: Op.ActionError) { return error(e.code) }
        catch (_: Exception) { return error("FRAME_UNAVAILABLE") }
        finally { gate.release() }
    }
}
