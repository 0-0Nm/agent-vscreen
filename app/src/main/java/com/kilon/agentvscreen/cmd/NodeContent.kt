package com.kilon.agentvscreen.cmd

import android.content.Context
import com.kilon.agentvscreen.host.VScreenAccessibilityService as A11y
import android.view.accessibility.AccessibilityNodeInfo
import com.kilon.agentvscreen.core.BackgroundOperation as Op
import com.kilon.agentvscreen.core.VScreenShell
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** No retained nodes, text or cross-session cursor table. References identify observations, not authority. */
internal object NodeContent {
    val commands = setOf("node-watch", "node-wait", "node-list", "node-text", "node-export")
    private val deltas = TextWindow.Deltas()
    private val gate = java.util.concurrent.Semaphore(1)
    private val sha = Regex("[0-9a-f]{64}")
    private fun fail(code: String): Nothing = throw Op.ActionError(code, code)
    private fun checkArgs(ok: Boolean) { if (!ok) fail("INVALID_ARGS") }

    fun run(ctx: Context, sid: String, args: List<String>, bridge: ExportBridge? = null): NativeOffloadResult {
        fun error(code: String) = NativeOffloadResult(1, JSONObject().put("ok", false).put("code", code).toString())
        if (!gate.tryAcquire()) return error("NODE_BUSY")
        try {
            val cmd = args.firstOrNull() ?: fail("INVALID_ARGS")
            val watch = cmd == "node-watch"
            val waiting = watch || cmd == "node-wait"
            val list = cmd == "node-list"
            val export = cmd == "node-export"
            checkArgs(when (cmd) {
                "node-list" -> args.size == 1 || (args.size == 2 && sha.matches(args[1]))
                "node-watch", "node-wait" -> args.size == 3 && (args[2].toIntOrNull() ?: 0) in 100..5000
                "node-text" -> args.size in 2..4
                "node-export" -> args.size == 2 || (args.size == 3 && sha.matches(args[2]))
                else -> false
            })
            val path = if (list) emptyList() else {
                val token = args[1]
                checkArgs(token.length <= 210 && sha.matches(token.substringAfter(':', "")))
                token.substringBefore(':').split('.').map { it.toIntOrNull() ?: fail("INVALID_ARGS") }
                    .also { checkArgs(it.size in 1..21 && it.all { i -> i in 0..4095 }) }
            }
            val offset = if (!waiting && !export && args.size >= 3) args[2].toIntOrNull() ?: fail("INVALID_ARGS") else 0
            val limit = if (args.size == 4) args[3].toIntOrNull() ?: fail("INVALID_ARGS") else 4096
            checkArgs(offset >= 0 && limit in 2..8192)
            val result = Op.agentAction(sid, null, isRead = true, describe = "读取副屏文本", strictReadOnly = true) { d ->
                val id = d.displayId
                fun guard() {
                    val s = Op.state.value
                    if (id <= 0 || s.userStopped || s.takeoverSessionId != null || s.generation != d.generation ||
                        s.displayId != id || s.ownerSessionId != sid || Op.acquireExistingOwned(sid) !== d) fail("STALE_SCREEN")
                }
                guard()
                val pkg = VScreenShell.topPackage(id) ?: fail("NO_TARGET")
                if (pkg == ctx.packageName || !FrameProbe.readable(pkg)) fail("APP_BLOCKED")
                fun recheck() {
                    if (!FrameProbe.readable(pkg)) fail("APP_BLOCKED")
                    if (VScreenShell.topPackage(id) != pkg) fail("TARGET_CHANGED")
                    guard()
                }
                val roots = Op.nodeRoots(id).filter { it.packageName?.toString() == pkg && it.window?.displayId == id }
                if (roots.isEmpty()) fail("NO_TARGET_TREE")
                val scope = "$sid/${d.generation}/$id/$pkg"
                fun allowed(n: AccessibilityNodeInfo, window: Int) = n.windowId == window &&
                    n.packageName?.toString() == pkg && !n.isPassword
                fun key(n: AccessibilityNodeInfo, route: String, digest: String) =
                    TextWindow.reference(scope, n.windowId, route, n.viewIdResourceName, n.className?.toString(), digest)
                val out = JSONObject().put("targetPackage", pkg).put("sourceComplete", JSONObject.NULL)
                if (list) {
                    val items = JSONArray()
                    var visited = 0
                    var chars = 0
                    var cut = false
                    val start = System.nanoTime()
                    fun visit(n: AccessibilityNodeInfo, window: Int, route: String, depth: Int) {
                        guard()
                        if (++visited > 200 || System.nanoTime() - start > 4_000_000_000L) { cut = true; return }
                        if (!allowed(n, window)) return
                        val t = n.text
                        if (!t.isNullOrEmpty()) {
                            if (t.length > 4_194_304 - chars) { cut = true; return }
                            chars += t.length
                            val text = t.toString()
                            val digest = TextWindow.stamp(text, ::guard).sha256
                            items.put(JSONObject().put("ref", key(n, route, digest)).put("lengthUtf16", text.length)
                                .put("preview", TextWindow.read(text, 0, 32).text))
                        }
                        if (depth == 20) { if (n.childCount > 0) cut = true; return }
                        for (i in 0 until n.childCount) {
                            if (cut || i >= 200 || visited >= 200 || System.nanoTime() - start > 4_000_000_000L) { cut = true; break }
                            val child = n.getChild(i)
                            if (child == null) { cut = true; break }
                            visit(child, window, "$route.$i", depth + 1)
                        }
                    }
                    for ((index, root) in roots.withIndex()) {
                        if (cut) break
                        visit(root, root.windowId, index.toString(), 0)
                    }
                    recheck()
                    out.put("truncated", cut)
                    if (cut) out.put("nodes", items).put("mode", "partial")
                    else {
                        val refs = (0 until items.length()).map { items.getJSONObject(it).getString("ref") }
                        val diff = deltas.compare(scope, refs.toSet(), args.getOrNull(1), android.os.SystemClock.elapsedRealtime())
                        val prior = diff.previous
                        val changed = JSONArray()
                        refs.forEachIndexed { i, ref -> if (prior == null || ref !in prior) changed.put(items.getJSONObject(i)) }
                        out.put("snapshot", diff.snapshot).put("mode", if (prior == null) "full" else "delta")
                            .put("nodes", changed).put("removed", JSONArray(diff.removed.toList()))
                    }
                } else {
                    var node = roots.getOrNull(path.first()) ?: fail("STALE_NODE")
                    val window = node.windowId
                    if (!allowed(node, window)) fail("STALE_NODE")
                    for (index in path.drop(1)) {
                        guard()
                        if (index >= node.childCount) fail("STALE_NODE")
                        node = node.getChild(index) ?: fail("STALE_NODE")
                        if (!allowed(node, window)) fail("STALE_NODE")
                    }
                    if (!node.refresh() || !allowed(node, window) || node.window?.displayId != id) fail("STALE_NODE")
                    if (waiting) {
                        val signal = A11y.Companion.Signal(pkg, window)
                        val start = android.os.SystemClock.elapsedRealtime()
                        val end = start + args[2].toLong()
                        val resource = node.viewIdResourceName
                        val kind = node.className?.toString()
                        val history = if (watch) TextWindow.Transitions() else null
                        var probes = 0
                        var wakeups = 0
                        var changed = false
                        if (!A11y.listener.compareAndSet(null, signal)) fail("NODE_BUSY")
                        try {
                            A11y.syncSubscription()
                            while (true) {
                                guard()
                                if (!FrameProbe.readable(pkg)) fail("APP_BLOCKED")
                                if (!node.refresh() || !allowed(node, window) || node.window?.displayId != id) fail("STALE_NODE")
                                val replaced = node.viewIdResourceName != resource || node.className?.toString() != kind
                                if (replaced) fail("STALE_NODE")
                                val value = node.text ?: fail("STALE_NODE")
                                if (value.length > (if (watch) 131072 else 4194304)) fail("TEXT_TOO_LARGE")
                                probes++
                                val observed = TextWindow.stamp(value.toString(), ::guard).sha256
                                val different = key(node, path.joinToString("."), observed) != args[1]
                                if (TextWindow.staleWait(probes, different, replaced)) fail("STALE_NODE")
                                if (history == null) {
                                    if (different) { changed = true; break }
                                } else {
                                    history.add(android.os.SystemClock.elapsedRealtime() - start, observed, different)
                                    changed = changed || different
                                }
                                val left = end - android.os.SystemClock.elapsedRealtime()
                                if (left <= 0) break
                                val pulse = signal.pulse.poll(minOf(if (watch) 100L else 250L, left), java.util.concurrent.TimeUnit.MILLISECONDS)
                                if (pulse != null) {
                                    wakeups++
                                    val remaining = end - android.os.SystemClock.elapsedRealtime()
                                    if (!watch && remaining > 0) Thread.sleep(minOf(remaining, 50L))
                                    if (watch) {
                                        val delay = minOf(remaining, 50L - (android.os.SystemClock.elapsedRealtime() - (end - left)))
                                        if (delay > 0) Thread.sleep(delay)
                                    }
                                    signal.pulse.clear()
                                }
                            }
                        } finally {
                            A11y.listener.compareAndSet(signal, null)
                            A11y.syncSubscription()
                        }
                        recheck()
                        if (history != null) out.put("transitionMs", JSONArray(history.times))
                            .put("returnedToBaseline", history.returned).put("historyTruncated", history.cut)
                            .put("transitionCount", history.count).put("sampledOnly", true)
                        return@agentAction out.put("changed", changed).put("timedOut", !changed).put("probes", probes).put("eventWakeups", wakeups)
                    }
                    val raw = node.text ?: fail("STALE_NODE")
                    if (raw.length > 4_194_304) fail("TEXT_TOO_LARGE")
                    guard()
                    val text = raw.toString()
                    val exportBytes = if (export) TextWindow.bytes(text) else null
                    guard()
                    val stamp = if (exportBytes == null) TextWindow.stamp(text, ::guard)
                        else TextWindow.Stamp(TextWindow.digest(exportBytes), exportBytes.size)
                    val digest = stamp.sha256
                    guard()
                    if (key(node, path.joinToString("."), digest) != args[1]) fail("STALE_NODE")
                    out.put("sha256", digest).put("bytes", stamp.size).put("lengthUtf16", text.length)
                    if (exportBytes != null) {
                        val bytes = exportBytes
                        val expected = args.getOrNull(2)
                        if (expected != null && expected != digest) fail("HASH_MISMATCH")
                        recheck()
                        val dir = ctx.getExternalFilesDir(null) ?: fail("NO_STORAGE")
                        val dest = TextWindow.store(File(dir, "node-exports"), bytes, digest, ::guard, ::recheck)
                        if (bridge != null) {
                            val ticket = bridge.issue(ExportBridge.Scope(sid, id, d.generation, pkg), dest, bytes)
                            try { recheck() } catch (e: Exception) { bridge.revoke(ticket, sid); throw e }
                            out.put("ticket", ticket).put("block", ExportBridge.BLOCK).put("ttlMs", ExportBridge.TTL)
                        }
                        out.put("file", dest.absolutePath).put("verifiedAgainstExpected", expected != null)
                    } else {
                        val page = TextWindow.read(text, offset, limit)
                        recheck()
                        out.put("text", page.text).put("offset", offset).put("next", page.next ?: JSONObject.NULL)
                    }
                }
            }
            return NativeOffloadResult(0, JSONObject().put("ok", true).put("data", result).toString())
        } catch (e: Op.ActionError) { return error(e.code) }
        catch (_: IllegalArgumentException) { return error("INVALID_RANGE_OR_ENCODING") }
        catch (_: java.io.IOException) { return error("EXPORT_IO_OR_VERIFY_FAILED") }
        catch (_: Exception) { return error("NODE_ACCESS_OR_STORAGE_FAILED") }
        finally { gate.release() }
    }
}
