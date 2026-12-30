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
    private fun window(): Window {
        check(display > 0 && VScreenAccessibilityService.getInstance() === service)
        val w = checkNotNull(service.windowsOnAllDisplays.get(display)?.singleOrNull())
        check(w.type == Window.TYPE_APPLICATION && w.id >= 0 && (windowId == -1 || windowId == w.id))
        if (android.os.Build.VERSION.SDK_INT >= 33) check(w.displayId == display)
        windowId = w.id
        return w
    }
    private fun belongs(n: Node) = n.windowId == windowId && n.packageName?.toString() == pkg
    fun find(): Node {
        val root = checkNotNull(window().root)
        stage = "TREE"
        check(root.refresh() && belongs(root))
        val hits = LitSearchPolicy.Unique<Node>()
        var budget = 1024
        fun visit(n: Node, depth: Int) {
            check(depth <= 48 && --budget >= 0 && belongs(n))
            if (matches(n)) hits.record(n)
            val size = n.childCount
            check(size in 0..budget)
            for (i in 0 until size) visit(checkNotNull(n.getChild(i)), depth + 1)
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
}
