package com.kilon.agentvscreen.cmd

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.os.SystemClock
import android.view.Display
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.VScreenAwake
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.core.VScreenStore
import com.kilon.agentvscreen.core.VScreenDisplay
import com.kilon.agentvscreen.core.InspectorViewTicket
import org.json.JSONObject
import java.util.UUID

/** A detached, bounded snapshot. Bitmap is never persisted by this collector. */
internal data class LayoutSnapshot(val data: JSONObject, val bitmap: Bitmap?) {
    fun boxes(): List<LayoutInspectorPolicy.Box> {
        val a = data.optJSONArray("nodes") ?: return emptyList()
        return (0 until a.length()).map { i ->
            val n = a.getJSONObject(i); val r = n.getJSONObject("bounds")
            LayoutInspectorPolicy.Box(n.getInt("id"), if (n.isNull("parentId")) null else n.getInt("parentId"),
                n.getInt("depth"), r.getInt("left"), r.getInt("top"), r.getInt("right"), r.getInt("bottom"),
                n.optBoolean("visible"), listOf("text", "contentDescription", "resourceId", "class").joinToString(" ") {
                    if (n.isNull(it)) "" else n.optString(it)
                })
        }
    }
}

internal object LayoutInspector {
    private val retained = LinkedHashMap<String, Pair<Long, LayoutSnapshot>>()
    private fun rememberSnapshot(snapshot: LayoutSnapshot) = synchronized(retained) {
        retained[snapshot.data.getString("human_ref")] = SystemClock.elapsedRealtime() to LayoutSnapshot(JSONObject(snapshot.data.toString()), null)
        while (retained.size > 4) retained.remove(retained.keys.first())
    }
    private fun limits(maxNodes: Int, maxDepth: Int) {
        if (maxNodes !in 1..200 || maxDepth !in 0..20) throw ActionError("INVALID_ARGS", "节点上限1..200，深度0..20")
    }
    /** AI entry remains session-gated. A local inspector never grants it a capability. */
    fun capture(session: String, maxNodes: Int = 200, maxDepth: Int = 20): LayoutSnapshot {
        limits(maxNodes, maxDepth)
        if (BackgroundOperation.state.value.takeoverSessionId != null) throw ActionError("USER_TAKEOVER", "接管期间不采集布局；交还后重试")
        return BackgroundOperation.agentAction(session, null, isRead = true, describe = "读取副屏布局快照", strictReadOnly = true) { d ->
            captureExisting(d, maxNodes, maxDepth) {
                val st = BackgroundOperation.state.value
                BackgroundOperation.previewDisplayFor(session) === d && st.ownerSessionId == session && !st.userStopped && st.takeoverSessionId == null
            }
        }
    }
    /** Design only: bound recovery to this session, display and page; do not inject input. */
    fun captureForDesign(session: String): LayoutSnapshot {
        if (BackgroundOperation.state.value.takeoverSessionId != null) throw ActionError("USER_TAKEOVER", "接管期间不采集布局；交还后重试")
        return BackgroundOperation.agentAction(session, null, isRead = true, describe = "采集设计底图", strictReadOnly = true) { d ->
            val pkg = VScreenShell.topPackage(d.displayId)
            val activity = VScreenShell.topActivity(d.displayId)
            val geometry = listOf(d.width, d.height, d.inputWidth, d.inputHeight, d.rotation, d.bufferTurn)
            fun sameScope(): Boolean {
                val st = BackgroundOperation.state.value
                return pkg != null && BackgroundOperation.previewDisplayFor(session) === d &&
                    st.ownerSessionId == session && !st.userStopped && st.takeoverSessionId == null && !d.released &&
                    VScreenStore.ruleFor(pkg) != VScreenStore.Rule.BLOCK && VScreenShell.topPackage(d.displayId) == pkg &&
                    VScreenShell.topActivity(d.displayId) == activity &&
                    geometry == listOf(d.width, d.height, d.inputWidth, d.inputHeight, d.rotation, d.bufferTurn)
            }
            if (pkg == null) throw ActionError("TARGET_UNAVAILABLE", "未找到副屏应用")
            if (VScreenStore.ruleFor(pkg) == VScreenStore.Rule.BLOCK) throw ActionError("APP_BLOCKED", "用户禁止读取此副屏应用")
            val cached = LayoutInspectorPolicy.retryDesignCapture(
                now = SystemClock::elapsedRealtime,
                attempt = {
                    if (sameScope()) captureExisting(d, 200, 20, ::sameScope)
                    else LayoutSnapshot(JSONObject().put("available", false).put("reason", "PAGE_CHANGED"), null)
                },
                retryReason = { snapshot -> snapshot.data.takeIf {
                    it.optBoolean("available") && !it.optBoolean("contains_password", true) && !it.optBoolean("truncated", true)
                }?.optString("alignment") },
                prepareRetry = { reason, remainingMs ->
                    if (!sameScope()) true // Let the next attempt return PAGE_CHANGED without reading pixels.
                    else if (VScreenAwake.stateOf(d) != Display.STATE_ON || d.parked) false
                    else if (reason == "FRAME_CHANGED_DURING_CAPTURE") true
                    else {
                        val after = SystemClock.elapsedRealtime()
                        val fresh = d.awaitFrameAfterInfo(after + 1L, minOf(remainingMs, 400L))
                        fresh?.fresh == true && fresh.receivedAtMs >= after || !sameScope()
                    }
                },
                discard = { it.bitmap?.recycle() },
            )
            if (cached.data.optString("alignment") !in transientFrameReasons || !safeTree(cached.data)) cached
            else captureOnDemand(d, cached, ::sameScope)
        }
    }
    private val transientFrameReasons = setOf("CACHED_FRAME", "NO_FRAME", "FRAME_CHANGED_DURING_CAPTURE")

    private fun safeTree(data: JSONObject): Boolean = data.optBoolean("available") &&
        !data.optBoolean("contains_password", true) && !data.optBoolean("truncated", true) &&
        data.optString("alignment") in transientFrameReasons + "BEST_EFFORT"

    // Report only: never evict a user's saved layout or promote a cached image.
    internal fun refreshReport(session:String,d:VScreenDisplay): Bitmap? {
        val pkg=VScreenShell.topPackage(d.displayId) ?: return null
        val act=VScreenShell.topActivity(d.displayId) ?: return null
        val rot=d.rotation; val turn=d.bufferTurn
        fun allowed():Boolean {
            val s=BackgroundOperation.state.value
            return s.ownerSessionId==session && s.generation==d.generation && s.displayId==d.displayId &&
                !s.userStopped && s.takeoverSessionId==null && !d.parked && !d.released &&
                BackgroundOperation.previewDisplayFor(session)===d && d.rotation==rot && d.bufferTurn==turn &&
                VScreenStore.ruleFor(pkg)!=VScreenStore.Rule.BLOCK && VScreenShell.topPackage(d.displayId)==pkg &&
                VScreenShell.topActivity(d.displayId)==act
        }
        if(!allowed())return null
        val tree=captureExisting(d,200,20,::allowed,false)
        if (!safeTree(tree.data) || tree.data.optString("alignment") !in setOf("CACHED_FRAME","NO_FRAME")) return null
        return captureOnDemand(d,tree,::allowed,false).bitmap
    }
    private fun captureOnDemand(d: VScreenDisplay, before: LayoutSnapshot, sameScope: () -> Boolean, retain:Boolean=true): LayoutSnapshot {
        val old = before.data
        val w = old.optInt("width"); val h = old.optInt("height")
        if (w !in 100..4096 || h !in 100..4096 || w != d.inputWidth || h != d.inputHeight || !sameScope()) return before
        val name = d.virtualCaptureName() ?: return before
        fun lookup(): String? {
            val r = runCatching { VScreenShell.run(arrayOf("/system/bin/dumpsys", "SurfaceFlinger", "--display-id"), 600L) }.getOrNull() ?: return null
            return if (r.exitCode == 0) LayoutInspectorPolicy.compositorId(r.stdout, name) else null
        }
        val id = lookup() ?: return before
        if (!sameScope() || d.virtualCaptureName() != name) return before
        // The only variable passed to the shell is a normalized unsigned numeric compositor ID.
        // Capture to bounded stdout; no files, main-screen fallback, input or surface reset.
        val start = SystemClock.elapsedRealtime()
        val cmd = "set -o pipefail; /system/bin/screencap -d $id -p | /system/bin/base64 | /system/bin/head -c 4194305"
        val r = runCatching { VScreenShell.run(arrayOf("/system/bin/sh", "-c", cmd), 1400L) }.getOrNull() ?: return before
        val capturedAt = SystemClock.elapsedRealtime()
        if (r.exitCode != 0 || r.stdout.length !in 1..4194304) return before
        val png = try { Base64.decode(r.stdout, Base64.DEFAULT) } catch (_: IllegalArgumentException) { return before }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
        if (bounds.outMimeType != "image/png" || bounds.outWidth != w || bounds.outHeight != h) return before
        if (!sameScope() || d.virtualCaptureName() != name || lookup() != id) return before
        // Re-read the scoped tree after the new frame; never attach a different page or window tree.
        val after = captureExisting(d, 200, 20, sameScope,retain)
        try {
            val data = after.data
            if (!safeTree(data) || data.optString("targetPackage") != old.optString("targetPackage") ||
                data.optJSONArray("nodes")?.toString() != old.optJSONArray("nodes")?.toString() ||
                !sameScope() || d.virtualCaptureName() != name ||
                SystemClock.elapsedRealtime() - start > LayoutInspectorPolicy.MAX_FRAME_AGE_MS) return before
            val picture = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return before
            if (!sameScope() || d.virtualCaptureName() != name ||
                SystemClock.elapsedRealtime() - start > LayoutInspectorPolicy.MAX_FRAME_AGE_MS) {
                picture.recycle(); return before
            }
            before.bitmap?.recycle()
            data.put("alignment", "BEST_EFFORT").put("boxes_enabled", true).put("screenshot_suppressed", false)
                .put("frame_source", "scoped_compositor").put("frame_version", JSONObject.NULL)
                .put("frame_received_at_ms", capturedAt).put("frame_converted_at_ms", capturedAt)
                .put("frame_age_ms", SystemClock.elapsedRealtime() - capturedAt).put("frame_width", w).put("frame_height", h)
            com.kilon.agentvscreen.host.DevilLog.layout(d.displayId, data.optJSONArray("nodes")?.length() ?: 0, false, "BEST_EFFORT")
            return LayoutSnapshot(data, picture).also { if(retain) rememberSnapshot(it) }
        } finally { after.bitmap?.recycle() }
    }

    /** Local human-only entry; the ticket cannot be supplied through an MCP command. */
    fun captureLocal(ticket: InspectorViewTicket, maxNodes: Int = 200, maxDepth: Int = 20): LayoutSnapshot {
        limits(maxNodes, maxDepth)
        if (!BackgroundOperation.isInspectorViewValid(ticket)) throw ActionError("STALE_SCREEN", "副屏已变化，请重新打开布局")
        return BackgroundOperation.withInspectorDisplay(ticket) { d ->
            captureExisting(d, maxNodes, maxDepth) { BackgroundOperation.isInspectorViewValid(ticket) && BackgroundOperation.currentDisplay() === d }
        }
    }
    fun referenced(session: String, reference: String): LayoutSnapshot {
        val key = reference.trim().uppercase()
        if (!Regex("L-[0-9A-F]{8}").matches(key)) throw ActionError("INVALID_ARGS", "快照号格式例如 L-1234ABCD")
        return BackgroundOperation.agentAction(session, null, isRead = true, describe = "读取指定布局快照", strictReadOnly = true) { d ->
            val pair = synchronized(retained) { retained[key] } ?: throw ActionError("SNAPSHOT_EXPIRED", "快照已过期，请用户刷新后提供新编号")
            val result = pair.second; val data = result.data
            if (SystemClock.elapsedRealtime() - pair.first > 10 * 60_000L) {
                synchronized(retained) { retained.remove(key) }
                throw ActionError("SNAPSHOT_EXPIRED", "快照已过期，请刷新")
            }
            val pkg = data.getString("targetPackage")
            if (data.getInt("display_id") != d.displayId || data.getLong("generation") != d.generation ||
                VScreenShell.topPackage(d.displayId) != pkg || VScreenStore.ruleFor(pkg) == VScreenStore.Rule.BLOCK)
                throw ActionError("STALE_SCREEN", "该编号来自其他副屏或应用，不能套用")
            // A referenced snapshot is intentionally historical; never use it to inject.
            LayoutSnapshot(JSONObject(data.toString()).put("referenced_snapshot", true).put("historical", true), null)
        }
    }
    /** For local review only: matching scoped tree, no cached picture or pixel claim. */
    fun openProposalForLocal(reference: String, ticket: InspectorViewTicket): LayoutSnapshot? =
        runCatching { BackgroundOperation.withInspectorDisplay(ticket) { d ->
            val pair = synchronized(retained) { retained[reference] } ?: return@withInspectorDisplay null
            if (!ReviewGate.within(pair.first, SystemClock.elapsedRealtime(), 10 * 60_000L)) return@withInspectorDisplay null
            val data = pair.second.data
            val pkg = data.getString("targetPackage")
            if (data.getInt("display_id") != d.displayId || data.getLong("generation") != d.generation ||
                data.optBoolean("contains_password") || VScreenStore.ruleFor(pkg) == VScreenStore.Rule.BLOCK ||
                VScreenShell.topPackage(d.displayId) != pkg || VScreenShell.topActivity(d.displayId) != data.optString("activity") ||
                d.inputWidth != data.optInt("input_width") || d.inputHeight != data.optInt("input_height") ||
                d.rotation * 90 != data.optInt("rotation") || d.bufferTurn != data.optInt("frame_turn") ||
                !BackgroundOperation.isInspectorViewValid(ticket)) return@withInspectorDisplay null
            LayoutSnapshot(JSONObject(data.toString()).put("historical",true).put("boxes_enabled",false)
                .put("screenshot_suppressed",true).put("alignment","NO_FRAME"), null)
        } }.getOrNull()

    /** Includes screen geometry and the entire bounded tree. Never prints or persists this identity. */
    fun reviewFingerprint(data: JSONObject, number: Int): String? {
        if (!data.optBoolean("available") || data.optBoolean("truncated") || data.optBoolean("contains_password") ||
            !data.optBoolean("wireframe_enabled") || data.isNull("activity")) return null
        val nodes = data.optJSONArray("nodes") ?: return null
        val node = (0 until nodes.length()).asSequence().map { nodes.getJSONObject(it) }
            .firstOrNull { it.optInt("number") == number && it.optBoolean("visible") && !it.optBoolean("password") } ?: return null
        val bounds = node.optJSONObject("bounds") ?: return null
        if (bounds.optInt("right") <= bounds.optInt("left") || bounds.optInt("bottom") <= bounds.optInt("top")) return null
        val ids = listOf("display_id","generation","targetPackage","activity","width","height","input_width","input_height","rotation","frame_turn")
        val payload = org.json.JSONArray().apply { ids.forEach { put(data.opt(it)) }; put(number); put(nodes) }.toString()
        // Digest uses process-local comparisons only; no node content goes into a receipt.
        return java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun captureExisting(d:VScreenDisplay,maxNodes:Int,maxDepth:Int,stillAllowed:()->Boolean):LayoutSnapshot =
        captureExisting(d,maxNodes,maxDepth,stillAllowed,true)
    private fun captureExisting(d: VScreenDisplay, maxNodes: Int, maxDepth: Int, stillAllowed: () -> Boolean, retain:Boolean): LayoutSnapshot {
            if (d.displayId <= 0) throw ActionError("INVALID_DISPLAY", "布局检查器只允许自有副屏")
            val start = SystemClock.elapsedRealtime()
            val pkg = VScreenShell.topPackage(d.displayId)
            fun unavailable(reason: String): LayoutSnapshot = LayoutSnapshot(JSONObject()
                .put("available", false).put("reason", reason).put("display_id", d.displayId).put("generation", d.generation)
                .put("captured_at_ms", SystemClock.elapsedRealtime()).put("read_only", true), null)
            if (pkg == null) return unavailable("TARGET_UNAVAILABLE")
            if (VScreenStore.ruleFor(pkg) == VScreenStore.Rule.BLOCK) throw ActionError("APP_BLOCKED", "用户禁止读取此副屏应用")
            val activityBefore = VScreenShell.topActivity(d.displayId)
            val frame = d.cachedFrameInfo()
            val w = d.width; val h = d.height; val iw = d.inputWidth; val ih = d.inputHeight; val rotation = d.rotation; val turn = d.bufferTurn
            val roots = BackgroundOperation.nodeRoots(d.displayId)
            if (roots.isEmpty()) return unavailable("ACCESSIBILITY_UNAVAILABLE")
            val exclusivelyTargetOwned = roots.all { runCatching { it.packageName?.toString() == pkg }.getOrDefault(false) }
            val tree = try {
                val scoped = roots.map(ScopedDump::fromAndroid).filter { it.packageName == pkg }
                if (scoped.isEmpty()) return unavailable("TARGET_TREE_UNAVAILABLE")
                ScopedDump.dump(scoped, pkg, maxNodes, maxDepth, maxChars = 56 * 1024)
            } finally {
                @Suppress("DEPRECATION")
                roots.forEach { runCatching { it.recycle() } }
            }
            val pageSame = stillAllowed() && !d.released &&
                VScreenStore.ruleFor(pkg) != VScreenStore.Rule.BLOCK && VScreenShell.topPackage(d.displayId) == pkg && VScreenShell.topActivity(d.displayId) == activityBefore &&
                d.width == w && d.height == h && d.inputWidth == iw && d.inputHeight == ih && d.rotation == rotation && d.bufferTurn == turn
            if (!pageSame) return unavailable("PAGE_CHANGED")
            val end = SystemClock.elapsedRealtime()
            val a = tree.getJSONArray("nodes")
            val sensitive = (0 until a.length()).any { a.getJSONObject(it).optBoolean("password") }
            val truncated = tree.optBoolean("truncated")
            val age = frame?.let { (end - it.convertedAtMs).coerceAtLeast(0) } ?: -1L
            val frameStable = frame != null && frame.version == d.frameVersion.value
            val dimensionsMatch = frame != null && iw > 0 && ih > 0 && iw == w && ih == h && frame.bitmap.width == iw && frame.bitmap.height == ih
            var alignment = LayoutInspectorPolicy.alignment(true, frame != null, sensitive, truncated, age, frameStable, dimensionsMatch,
                VScreenAwake.stateOf(d) == Display.STATE_ON && !d.parked)
            // Suppress pictures for password nodes or a truncated tree (a password node could be outside the budget).
            // Other apps' windows/keyboard could be visible; only allow a picture for exclusively target-owned roots.
            var picture: Bitmap? = null
            if (retain && LayoutInspectorPolicy.allowScreenshot(sensitive, truncated, exclusivelyTargetOwned) && frame != null) {
                picture = runCatching { frame.bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            }
            // Copying can overlap a publish or target transition. Do not certify old frame coordinates.
            if (!stillAllowed() || d.released ||
                VScreenStore.ruleFor(pkg) == VScreenStore.Rule.BLOCK || VScreenShell.topPackage(d.displayId) != pkg ||
                VScreenShell.topActivity(d.displayId) != activityBefore || d.rotation != rotation || d.bufferTurn != turn ||
                d.width != w || d.height != h || d.inputWidth != iw || d.inputHeight != ih) {
                picture?.recycle()
                return unavailable("PAGE_CHANGED")
            }
            if (frame != null && frame.version != d.frameVersion.value) alignment = "FRAME_CHANGED_DURING_CAPTURE"
            if (frame != null && SystemClock.elapsedRealtime() - frame.convertedAtMs > LayoutInspectorPolicy.MAX_FRAME_AGE_MS && alignment == "BEST_EFFORT") alignment = "CACHED_FRAME"
            if (!exclusivelyTargetOwned) alignment = "MIXED_WINDOWS"
            if (retain && picture == null && alignment == "BEST_EFFORT") alignment = "NO_FRAME_COPY"
            tree.put("snapshot_id", UUID.randomUUID().toString()).put("display_id", d.displayId).put("generation", d.generation)
                .put("read_only", true).put("activity", activityBefore ?: JSONObject.NULL).put("source", "native_accessibility").put("tree_started_at_ms", start).put("tree_finished_at_ms", end)
                .put("width", w).put("height", h).put("input_width", iw).put("input_height", ih).put("rotation", rotation * 90).put("frame_turn", turn)
                .put("frame_version", frame?.version ?: JSONObject.NULL).put("frame_received_at_ms", frame?.receivedAtMs ?: JSONObject.NULL)
                .put("frame_converted_at_ms", frame?.convertedAtMs ?: JSONObject.NULL).put("frame_age_ms", age)
                .put("frame_width", frame?.bitmap?.width ?: 0).put("frame_height", frame?.bitmap?.height ?: 0)
                .put("alignment", alignment).put("boxes_enabled", alignment == "BEST_EFFORT" && picture != null)
                .put("screenshot_suppressed", picture == null).put("contains_password", sensitive)
                .put("non_atomic", true).put("warning", "布局和截图不是原子快照；仅作只读检查。旧图或坐标不符时不叠框，点框不会点击应用。")
            val snapshotId = tree.getString("snapshot_id")
            tree.put("human_ref", "L-" + snapshotId.substring(0, 8).uppercase()).put("numbering", "编号仅属于本次快照，刷新后请同时报告快照号")
            for (i in 0 until a.length()) a.getJSONObject(i).put("number", a.getJSONObject(i).getInt("id") + 1)
            // Coordinates belong to the captured tree even when a picture cannot be trusted.
            tree.put("wireframe_enabled", iw > 0 && ih > 0 && iw == w && ih == h)
            com.kilon.agentvscreen.host.DevilLog.layout(d.displayId, a.length(), truncated, alignment)
            return LayoutSnapshot(tree, picture).also { if(retain) rememberSnapshot(it) }
    }
}
