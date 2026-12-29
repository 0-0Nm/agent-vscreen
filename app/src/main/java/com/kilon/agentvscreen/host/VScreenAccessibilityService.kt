package com.kilon.agentvscreen.host

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Read-only window-content access for the virtual display: the element list (text, ids, bounds, editable) and
 * SET_TEXT for typing Chinese. It never performs gestures and never turns on touch exploration, so it coexists with
 * any other accessibility service (an agent's own one included). Optional: without it the tool still works on OCR.
 */
class VScreenAccessibilityService : AccessibilityService() {
    companion object {
        // Wake only the currently registered window. Never retain event text or nodes.
        internal class Signal(val pkg: String, val windowId: Int) {
            fun matches(name: String?, id: Int) = windowId >= 0 && windowId == id && name == pkg
            val pulse = java.util.concurrent.ArrayBlockingQueue<Boolean>(1)
        }
        internal val listener = java.util.concurrent.atomic.AtomicReference<Signal?>()
        internal fun syncSubscription() {
            val service = instance ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (instance === service) service.updateMask()
            }
        }
        @Volatile private var instance: VScreenAccessibilityService? = null
        fun getInstance(): VScreenAccessibilityService? = instance
    }

    // Content notifications are only needed during a bounded wait. The event
    // is a hint: no event text or source is read; the worker refreshes the node.
    private var added = 0
    private fun updateMask() {
        runCatching {
            val info = serviceInfo ?: return
            val wanted = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            if (listener.get() != null) {
                val extra = wanted and info.eventTypes.inv()
                if (extra == 0) return
                info.eventTypes = info.eventTypes or extra
                serviceInfo = info
                added = added or extra
            } else if (added != 0) {
                info.eventTypes = info.eventTypes and added.inv()
                serviceInfo = info
                added = 0
            }
        }
    }
    override fun onServiceConnected() { instance = this; updateMask(); AppLogger.info("A11y", "connected"); com.kilon.agentvscreen.ui.Overlay.rehost() }
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; A11yHeal.onLost(applicationContext); com.kilon.agentvscreen.ui.Overlay.rehost(); return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val target = listener.get() ?: return
        if (event != null && target.matches(event.packageName?.toString(), event.windowId))
            target.pulse.offer(true)
    }
    override fun onInterrupt() {}

    fun rootNodesForDisplay(displayId: Int): List<AccessibilityNodeInfo> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            val windows = windowsOnAllDisplays.get(displayId) ?: return emptyList()
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                w.root?.let { out.add(it) }
            }
        } catch (_: Throwable) {}
        return out
    }

    fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
