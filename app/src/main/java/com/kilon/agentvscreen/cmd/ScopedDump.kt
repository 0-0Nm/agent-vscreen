package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/** Small, deterministic JSON dump model; no Android tree access is needed by the serializer tests. */
internal interface ScopedDumpNode {
    val packageName: String?
    val text: CharSequence?
    val contentDescription: CharSequence?
    val resourceId: String?
    val className: String?
    val bounds: Rect
    val clickable: Boolean
    val enabled: Boolean
    val editable: Boolean
    val visible: Boolean
    val password: Boolean
    val children: List<ScopedDumpNode>
}

internal object ScopedDump {
    const val DEFAULT_MAX_NODES = 200
    const val DEFAULT_MAX_DEPTH = 20
    const val MAX_JSON_CHARS = 64 * 1024
    private const val MAX_FIELD_CHARS = 2048

    fun fromAndroid(n: AccessibilityNodeInfo): ScopedDumpNode = object : ScopedDumpNode {
        override val packageName = n.packageName?.toString()
        override val text = n.text
        override val contentDescription = n.contentDescription
        override val resourceId = n.viewIdResourceName
        override val className = n.className?.toString()
        override val bounds: Rect get() = Rect().also { n.getBoundsInScreen(it) }
        override val clickable = n.isClickable
        override val enabled = n.isEnabled
        override val editable = n.isEditable
        override val visible = n.isVisibleToUser
        override val password = n.isPassword
        // Do not materialize descendants until the parent has passed the output budget.
        override val children: List<ScopedDumpNode>
            get() = (0 until n.childCount).mapNotNull { runCatching { n.getChild(it) }.getOrNull()?.let(ScopedDump::fromAndroid) }
    }

    fun capabilities(): JSONObject = JSONObject()
        .put("help", "help topics").put("schema", 1).put("runtimeChecked", false)
        .put("native", JSONObject().put("command", "dump").put("source", "target_accessibility")
            .put("maxNodes", DEFAULT_MAX_NODES).put("maxDepth", DEFAULT_MAX_DEPTH)
            .put("fieldUtf16", MAX_FIELD_CHARS).put("treeJsonUtf16", MAX_JSON_CHARS)
            .put("fieldFlags", "textTruncated/contentDescriptionTruncated").put("nodeExport", true).put("localTransfer", "POST /v1/node-transfer; named session; tools/receive_node.py")
                .put("textCommands", "node-watch REF ms | node-wait REF ms | node-list [snapshot] | node-text REF [offset [limit]] | node-export REF [expectedSha256]")
                .put("offsetUnit", "UTF-16").put("maxPage", 8192).put("maxObservedUtf16", 4194304))
        .put("frames", "frame-info | frame-watch ms | MCP frame-peak ms [cell:0..15] (100..3000); cached observations only")
        .put("dom", "render tree/inspect: ATVSX preview only, not third-party WebViews")
        .put("connectionCommands", "connection-status | connect | reconnect; named session; help connect")
        .put("preflight", "screen-preflight --check-only | screen-preflight --require-shell --no-fallback; help preflight")
        .put("actions", "act: steps separated by ; with until conditions")
        .put("queue", "queue status")

    private fun putPreview(item: JSONObject, key: String, value: CharSequence?) {
        val s = value?.toString()?.takeIf { it.isNotEmpty() } ?: return
        if (s.length <= MAX_FIELD_CHARS) {
            item.put(key, s)
            return
        }
        var end = MAX_FIELD_CHARS - 1
        if (Character.isSurrogatePair(s[end - 1], s[end])) end--
        item.put(key, s.substring(0, end) + "…")
            .put(key + "Truncated", true).put(key + "LengthUtf16", s.length)
    }

    fun dump(roots: List<ScopedDumpNode>, targetPackage: String, maxNodes: Int, maxDepth: Int, maxChars: Int = MAX_JSON_CHARS): JSONObject {
        val nodes = JSONArray()
        var truncated = false
        fun envelope(): JSONObject = JSONObject().put("available", true).put("targetPackage", targetPackage)
            .put("nodes", nodes).put("nodeCount", nodes.length()).put("maxNodes", maxNodes)
            .put("maxDepth", maxDepth).put("truncated", truncated)
        // Measure the first two candidates directly: JVM org.json may compact a singleton
        // array, while Android need not. From the third entry on, the layout is stable.
        var acceptedChars = 0L
        // Keep the same nesting and a multi-key object, even on JVM. The difference
        // between two and three entries includes the separator and all indentation.
        val probe = JSONArray().put(JSONObject.NULL).put(JSONObject.NULL)
        val wrapper = JSONObject().put("nodes", probe).put("pad", 0)
        var baseChars = -1
        fun candidateChars(item: JSONObject): Long {
            val count = nodes.length() // item already appended; truncated is still false
            if (count <= 2) return envelope().toString(2).length.toLong()
            if (baseChars < 0) baseChars = wrapper.toString(2).length
            probe.put(item)
            val added = wrapper.toString(2).length - baseChars
            probe.remove(2)
            val countGrowth = count.toString().length - (count - 1).toString().length
            return acceptedChars + added + countGrowth
        }
        fun walk(n: ScopedDumpNode, parentId: Int?, depth: Int) {
            if (truncated || n.packageName != targetPackage) return
            if (nodes.length() >= maxNodes || depth > maxDepth) { truncated = true; return }
            val id = nodes.length()
            val rect = n.bounds
            val item = JSONObject()
                .put("id", id).put("parentId", parentId ?: JSONObject.NULL).put("depth", depth)
                .put("resourceId", n.resourceId ?: JSONObject.NULL).put("class", n.className ?: JSONObject.NULL)
                .put("bounds", JSONObject().put("left", rect.left).put("top", rect.top).put("right", rect.right).put("bottom", rect.bottom))
                .put("clickable", n.clickable).put("enabled", n.enabled).put("editable", n.editable).put("visible", n.visible)
            if (n.password) item.put("password", true).put("text", JSONObject.NULL).put("contentDescription", JSONObject.NULL)
            else {
                putPreview(item, "text", n.text)
                putPreview(item, "contentDescription", n.contentDescription)
            }
            nodes.put(item)
            val chars = candidateChars(item)
            if (chars > maxChars) {
                nodes.remove(nodes.length() - 1)
                truncated = true
                return
            }
            acceptedChars = chars
            if (depth >= maxDepth) { if (n.children.isNotEmpty()) truncated = true; return }
            // Budget is established before asking Android for children.
            for (child in n.children) walk(child, id, depth + 1)
        }
        roots.forEach { walk(it, null, 0) }
        return envelope()
    }
}
