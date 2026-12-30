package com.kilon.agentvscreen.core

import org.json.JSONObject

/** DisplayInfo is topology evidence, not a lock-screen test. */
internal data class GroupEvidence(val group: Int = -1, val main: Int = -1, val deviceFlags: Int? = null) {
    val isolated get() = group > 0 && main >= 0 && group != main
    val reason get() = when {
        group == 0 -> "DEFAULT_DISPLAY_GROUP"
        group < 0 || main < 0 -> "GROUP_UNKNOWN"
        group == main -> "SHARED_DISPLAY_GROUP"
        else -> "DISTINCT_DISPLAY_GROUP"
    }
    fun appendTo(out: JSONObject) {
        out.put("actual_display_group", group.takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("main_display_group", main.takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("observed_device_flags_raw", deviceFlags ?: JSONObject.NULL)
            .put("independent_display_group", if (reason == "GROUP_UNKNOWN") JSONObject.NULL else isolated)
            .put("group_verdict",reason).put("actual_power_group",JSONObject.NULL)
            .put("own_power_group", if (!isolated && reason != "GROUP_UNKNOWN") false else JSONObject.NULL)
            .put("runs_when_locked",JSONObject.NULL).put("runtime_verified",false)
            .put("strict_background_ready",false)
    }
    companion object {
        fun inspect(d: VScreenDisplay): GroupEvidence {
            if (d.displayId <= 0 || d.released || !d.shellOwned || !d.trusted) return GroupEvidence()
            val info = VScreenRemoteDisplay.observeGroups(d.displayId)
            return if (!d.released && BackgroundOperation.currentDisplay() === d) info else GroupEvidence()
        }
        fun permits(id: Int): Boolean {
            val d = BackgroundOperation.currentDisplay() ?: return false
            return d.displayId == id && !d.parked && DisplayGuard.capable(d) && inspect(d).isolated
        }
        fun requireId(id: Int) {
            if (!permits(id)) throw BackgroundOperation.ActionError("POWER_GROUP_UNVERIFIED", "未证实显示组隔离，已停止")
        }
        fun requireIsolated(d: VScreenDisplay) {
            if (!DisplayGuard.capable(d) || !inspect(d).isolated)
                throw BackgroundOperation.ActionError("POWER_GROUP_UNVERIFIED", "实际显示组未隔离或无法确认，请用 display-diagnostics")
        }
    }
}
