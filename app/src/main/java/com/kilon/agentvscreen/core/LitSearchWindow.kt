package com.kilon.agentvscreen.core

import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.kilon.agentvscreen.host.VScreenAccessibilityService

/** No active-window lookup. Reject extra windows, partial walks and stale nodes. */
internal class LitSearchWindow(private val service: VScreenAccessibilityService, private val display: Int,
                              private val pkg: String) {
    var stage = "WINDOW"
        private set
    private fun matches(n: Node) = LitSearchPolicy.matches(n.isVisibleToUser, n.text) ||
        LitSearchPolicy.matches(n.isVisibleToUser, n.contentDescription)
    private var windowId = -1
    // Scoped to the same window reader; never rebind when a partial walk is discarded.
    private var clearPin: Node? = null
    private var emptySeen = false
    fun pinClear(n: Node) {
        LitSearchQa.requireIdentity(identity != null && belongs(n) && (clearPin == null || clearPin == n))
        clearPin = n
    }
    // Refresh a copy of the pinned witness, never a replacement field or a dispatch target.
    @Suppress("DEPRECATION")
    fun checkClearWitness() {
        stage = "WINDOW"
        window()
        stage = "FIELD_IDENTITY"
        val pin = checkNotNull(clearPin)
        val copy = checkNotNull(Node.obtain(pin))
        try {
            if (!copy.refresh()) throw LitSearchQa.Incomplete(LitSearchQa.Gap.FIELD_REFRESH)
            LitSearchQa.requireIdentity(copy == pin)
            checkPinned(copy, pin)
        } finally { copy.recycle() }
    }
    private fun window(): Window {
        LitSearchQa.uninterrupted()
        check(display > 0 && VScreenAccessibilityService.getInstance() === service)
        val w = service.windowsOnAllDisplays.get(display)?.singleOrNull() ?: throw LitSearchQa.Conflict()
        LitSearchQa.requireIdentity(w.type == Window.TYPE_APPLICATION && w.id >= 0 && (windowId == -1 || windowId == w.id))
        if (android.os.Build.VERSION.SDK_INT >= 33) LitSearchQa.requireIdentity(w.displayId == display)
        windowId = w.id
        return w
    }
    private fun belongs(n: Node) = n.windowId == windowId && n.packageName?.toString() == pkg
    fun find(): Node = unique(::matches)

    fun field(): Node = unique(::isField)
    private fun isField(it: Node) = it.isEditable || it.className?.toString() == "android.widget.EditText" ||
        it.actionList.any { a -> a.id == Node.ACTION_SET_TEXT }

    private data class Identity(val id: String?, val hint: String?, val input: Int)
    private var identity: Identity? = null
    fun verifyField(n: Node, marked: Boolean) = check(fieldEcho(n, marked))

    fun fieldEcho(n: Node, marked: Boolean): Boolean {
        stage = "WINDOW"
        window()
        stage = "FIELD_TYPE"
        LitSearchQa.requireIdentity(belongs(n) && (clearPin == null || clearPin == n))
        if (!n.refresh()) throw LitSearchQa.Incomplete(LitSearchQa.Gap.FIELD_REFRESH)
        val direct = checkShape(n)
        val hint = n.hintText?.toString()
        val now = Identity(n.viewIdResourceName, hint, n.inputType)
        LitSearchQa.requireIdentity(identity == null || identity == now)
        val ready = readValue(n, marked)
        if (!direct) {
            val labels = mutableSetOf<String>()
            unique { node ->
                if (node.isVisibleToUser) for (text in listOf(node.text,node.contentDescription)) {
                    val v = text?.toString()
                    if (v != null && v in setOf("文件","链接","图片","关闭","搜索")) labels.add(v)
                }
                node == n
            }
            check(labels.containsAll(listOf("文件","链接","图片","关闭")))
            check(identity != null || "搜索" in labels || hint == "搜索")
        }
        identity = now
        stage = "FIELD_VALUE"
        return ready
    }

    private fun readValue(n: Node, marked: Boolean): Boolean {
        stage = "FIELD_VALUE"
        val ready = LitSearchQa.echo(marked, n.isShowingHintText, n.hintText?.toString(), n.text?.toString().orEmpty())
        if (clearPin != null) {
            check(!marked && (!emptySeen || ready))
            if (ready) emptySeen = true
        }
        return ready
    }

    private fun checkShape(n: Node): Boolean {
        stage = "FIELD_TYPE"
        LitSearchQa.requireIdentity(belongs(n))
        check(n.isVisibleToUser && n.isEnabled && n.isEditable && n.isFocused &&
            !n.isPassword && !n.isMultiLine && n.className?.toString() == "android.widget.EditText" &&
            n.actionList.any { it.id == Node.ACTION_SET_TEXT })
        val hint = n.hintText?.toString()
        val id = n.viewIdResourceName
        stage = "FIELD_SEMANTICS"
        val desc = n.contentDescription?.toString()
        val direct = LitSearchQa.semantic(hint, desc, id?.substringAfterLast('/'), n.inputType)
        if (!direct) {
            // Some accessibility providers expose the search placeholder as a sibling.
            check(n.inputType == 0 || n.inputType and 0x60fff == 1)
            check(hint.isNullOrBlank() || hint == "搜索")
            check(desc.isNullOrBlank() || desc == "搜索")
            check(id.isNullOrEmpty() || id.substringAfterLast('/') in setOf("search", "search_input", "search_src_text", "et_search", "search_edit_text"))
        }
        return direct
    }

    // Reject contradictory evidence even if a later sibling is missing.
    private fun checkPinned(n: Node, pin: Node) {
        if (n != pin && !isField(n)) return
        stage = "FIELD_IDENTITY"
        LitSearchQa.requireIdentity(n == pin && identity == Identity(n.viewIdResourceName, n.hintText?.toString(), n.inputType))
        checkShape(n)
        readValue(n, false)
        stage = "TREE"
    }

    private fun unique(predicate: (Node) -> Boolean): Node {
        stage = "WINDOW"
        val root = checkNotNull(window().root)
        stage = "TREE"
        clearPin?.let { pin ->
            LitSearchQa.requireIdentity(belongs(root))
            checkPinned(root, pin)
        }
        if (!root.refresh()) throw LitSearchQa.Incomplete(LitSearchQa.Gap.ROOT_REFRESH)
        val hits = LitSearchPolicy.Unique<Node>()
        var sawPin = false
        var budget = 1024
        fun visit(n: Node, depth: Int) {
            LitSearchQa.uninterrupted()
            check(depth <= 48 && --budget >= 0)
            LitSearchQa.requireIdentity(belongs(n))
            clearPin?.let { pin ->
                if (n == pin) {
                    LitSearchQa.requireIdentity(!sawPin)
                    sawPin = true
                }
                checkPinned(n, pin)
            }
            if (predicate(n)) hits.record(n)
            val size = n.childCount
            check(size in 0..budget)
            for (i in 0 until size) {
                val child = n.getChild(i) ?: throw LitSearchQa.Incomplete(LitSearchQa.Gap.MISSING_CHILD)
                visit(child, depth + 1)
            }
            check(n.childCount == size)
        }
        visit(root, 0)
        stage = "UNIQUE_LABEL"
        return checkNotNull(hits.result())
    }
    fun validate(n: Node) {
        window()
        stage = "ACTIONABLE"
        check(n.refresh() && belongs(n) && matches(n))
        check(n.isEnabled && n.isClickable && !n.isPassword && n.actionList.any { it.id == Node.ACTION_CLICK })
    }

    private fun closeLabel(n: Node) = n.isVisibleToUser &&
        (n.text?.toString() == "关闭" || n.contentDescription?.toString() == "关闭")

    fun closeTarget(): Pair<Node, Node> {
        val input = field()
        verifyField(input, false)
        val tabs = mutableSetOf<String>()
        val button = unique { n ->
            if (n.isVisibleToUser && n != input) for (value in listOf(n.text, n.contentDescription)) {
                when (val label = value?.toString()) {
                    "文件", "图片", "链接" -> tabs.add(checkNotNull(label))
                }
            }
            closeLabel(n)
        }
        stage = "SEARCH_TABS_REQUIRED"
        check(LitNav.tabs(tabs) && button != input)
        verifyField(input, false)
        stage = "CLOSE_NOT_ACTIONABLE"
        check(button.refresh() && belongs(button) && closeLabel(button) && button.isClickable &&
            button.isEnabled && !button.isPassword && !button.isEditable &&
            button.actionList.any { it.id == Node.ACTION_CLICK })
        return button to input
    }

    fun edges(list: Node, viewport: android.graphics.Rect): LitNav.Edges {
        window()
        check(list.refresh() && belongs(list) && list.isVisibleToUser && list.isEnabled &&
            list.isScrollable && !list.isEditable && !list.isPassword)
        check(!viewport.isEmpty && viewport == android.graphics.Rect().also { list.getBoundsInScreen(it) })
        val actions = list.actionList.map { it.id }
        return LitNav.Edges(Node.ACTION_SCROLL_FORWARD in actions, Node.ACTION_SCROLL_BACKWARD in actions)
            .also { check(it.forward || it.backward) }
    }

    // Ephemeral leaf geometry only. No text, screen capture or persisted node IDs.
    fun anchors(list: Node): Pair<android.graphics.Rect,Map<Node,android.graphics.Rect>> {
        val viewport = android.graphics.Rect().also { list.getBoundsInScreen(it) }
        val rows = mutableMapOf<Node,android.graphics.Rect>()
        var remaining = 512
        fun visit(n: Node, depth: Int) {
            check(belongs(n) && depth <= 40 && --remaining >= 0)
            if (n.childCount == 0 && n.isVisibleToUser && !n.isEditable && !n.isPassword) {
                val r = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty && viewport.contains(r)) rows[n] = r
            } else for (i in 0 until n.childCount) visit(checkNotNull(n.getChild(i)),depth+1)
        }
        visit(list,0)
        return viewport to rows
    }
    fun chatTarget(): Pair<Node, Node> {
        val search = find()
        validate(search)
        val labels = mutableSetOf<String>()
        var close = false
        val list = unique { n ->
            if (closeLabel(n)) close = true
            if (n.isVisibleToUser) for (text in listOf(n.text,n.contentDescription)) {
                val v = text?.toString()
                if (v != null && v in setOf("添加附件","切换语音输入","打开设置")) labels.add(v)
            }
            n.isVisibleToUser && n.isScrollable && !n.isEditable && !n.isPassword &&
                n.actionList.any { it.id == Node.ACTION_SCROLL_FORWARD || it.id == Node.ACTION_SCROLL_BACKWARD }
        }
        stage = "CHAT_LIST_NOT_PROVEN"
        val rect = android.graphics.Rect().also { list.getBoundsInScreen(it) }
        val icon = android.graphics.Rect().also { search.getBoundsInScreen(it) }
        val editor = android.graphics.Rect().also { field().getBoundsInScreen(it) }
        check(list != search && list.refresh() && belongs(list) && list.isVisibleToUser &&
            list.isEnabled && !list.isPassword && !list.isEditable && matches(search) && !close &&
            labels.size == 3 && rect.height() > 0 && rect.width()>0 && rect.centerY() > icon.centerY() &&
            rect.centerY() < editor.centerY() && rect.height() > (editor.centerY()-icon.centerY())/3)
        return list to search
    }
}
