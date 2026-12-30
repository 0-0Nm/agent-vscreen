package com.kilon.agentvscreen.core

import org.json.JSONObject

/** Requested service flags are not proof of OEM focus or screen-off behaviour. */
internal object DisplayGuard {
    private val options = setOf("--require-shell", "--no-fallback", "--landscape", "--portrait")
    private val guarded = setOf("connect", "reconnect", "connection-status", "display-diagnostics", "screen-preflight", "launch", "handoff", "lit-launch-test")
    fun sessionValid(verb: String?, raw: String?) = verb !in guarded ||
        (raw != null && raw != "default" && raw.matches(Regex("[A-Za-z0-9_.:-]{1,64}")))
    fun privilegedUid(output: String) = output.trim() in setOf("0", "2000")
    fun next(enabled: Boolean, stopped: Boolean, privileged: Boolean, connection: String, hasDisplay: Boolean, explicit: Boolean): String = when {
        stopped -> "USER_CONTROL"
        !enabled -> "SERVICE_DISABLED"
        hasDisplay -> "CHECK_EXISTING_ONLY"
        !privileged -> "CHECK_SHIZUKU"
        connection == "CONNECTING" -> "WAIT"
        explicit -> "LOCAL_RECONNECT_REQUIRED"
        connection == "DISCONNECTED" -> "CONNECT_WITH_CONSENT"
        connection == "READY" -> "PREFLIGHT_WITH_CONSENT"
        else -> "CHECK_CONNECTION"
    }
    fun valid(args: List<String>) = args == listOf("--check-only") || args.distinct().size == args.size && args.all { it in options } &&
        !("--landscape" in args && "--portrait" in args)
    fun eligible(id: Int, shell: Boolean, trusted: Boolean, focus: Boolean, keeps: Boolean, power: Boolean, locked: Boolean) =
        id > 0 && shell && trusted && focus && keeps && power && locked
    fun capable(d: VScreenDisplay) = eligible(d.displayId, d.shellOwned, d.trusted, d.ownFocus,
        VScreenDisplayService.keepsMainFocus(d.flags), VScreenAwake.requestedOwnGroup(d), (d.flags and (1 shl 12)) != 0)
    fun verifyRemote(d: VScreenDisplay): android.os.IBinder {
        if (!capable(d) || d.released || d.parked) throw BackgroundOperation.ActionError("ISOLATION_REQUIRED", "副屏隔离条件不足，未启动应用")
        val b = VScreenRemoteDisplay.liveBinder() ?: throw BackgroundOperation.ActionError("SERVICE_UNBOUND", "副屏服务未连接")
        val entry = VScreenRemoteDisplay.listIfConnected(b)?.singleOrNull { it.displayId == d.displayId }
        if (entry == null || entry.flags != d.flags || entry.width != d.physWidth || entry.height != d.physHeight || entry.dpi != d.dpi)
            throw BackgroundOperation.ActionError("REMOTE_MISMATCH", "无法核对远端副屏实例")
        return b
    }
    fun report(d: VScreenDisplay) = JSONObject().put("display_id",d.displayId).put("generation",d.generation)
        .put("shell_owned",d.shellOwned).put("trusted",d.trusted).put("display_has_own_focus",d.ownFocus)
        .put("keeps_main_focus", VScreenDisplayService.keepsMainFocus(d.flags))
        .put("requested_flags", org.json.JSONArray(VScreenDisplayService.flagNames(d.flags)))
        .put("requested_own_display_group",VScreenAwake.requestedOwnGroup(d))
        .put("requested_always_unlocked",(d.flags and (1 shl 12)) != 0)
        .put("flags_pass",capable(d)).put("evidence","service_list_and_creation_flags")
        .put("runtime_verified",false).put("app_launched",false).put("fallback_allowed",false)
        .also { GroupEvidence.inspect(d).appendTo(it) }
    fun errorStage(reason: String?): String = when {
        reason == null -> "NONE"
        reason.contains("超时") -> "BIND_TIMEOUT"
        reason.contains("未就绪") -> "NOT_READY"
        reason.contains("UserService") || reason.contains("连接失败") -> "BIND_FAILED"
        else -> "REMOTE_CREATE_FAILED"
    }
}
