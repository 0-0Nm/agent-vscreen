package com.kilon.agentvscreen.core

import org.json.JSONObject

/** Requested service flags are not proof of OEM focus or screen-off behaviour. */
internal object DisplayGuard {
    private val options = setOf("--require-shell", "--no-fallback", "--landscape", "--portrait")
    fun valid(args: List<String>) = args.distinct().size == args.size && args.all { it in options } &&
        !("--landscape" in args && "--portrait" in args)
    fun eligible(id: Int, shell: Boolean, trusted: Boolean, focus: Boolean, keeps: Boolean, power: Boolean, locked: Boolean) =
        id > 0 && shell && trusted && focus && keeps && power && locked
    fun capable(d: VScreenDisplay) = eligible(d.displayId, d.shellOwned, d.trusted, d.ownFocus,
        VScreenDisplayService.keepsMainFocus(d.flags), VScreenAwake.canWakeAlone(d), (d.flags and (1 shl 12)) != 0)
    fun verifyRemote(d: VScreenDisplay) {
        if (!capable(d) || d.released || d.parked) throw BackgroundOperation.ActionError("ISOLATION_REQUIRED", "副屏隔离条件不足，未启动应用")
        val remote = if (VScreenRemoteDisplay.isConnected()) VScreenRemoteDisplay.list().getOrNull() else null
        if (remote?.singleOrNull { it.displayId == d.displayId }?.flags != d.flags)
            throw BackgroundOperation.ActionError("REMOTE_MISMATCH", "无法核对远端副屏实例")
    }
    fun report(d: VScreenDisplay) = JSONObject().put("display_id",d.displayId).put("generation",d.generation)
        .put("shell_owned",d.shellOwned).put("trusted",d.trusted).put("display_has_own_focus",d.ownFocus)
        .put("keeps_main_focus", VScreenDisplayService.keepsMainFocus(d.flags))
        .put("own_power_group",VScreenAwake.canWakeAlone(d)).put("runs_when_locked",(d.flags and (1 shl 12)) != 0)
        .put("flags_pass",capable(d)).put("evidence","service_list_and_creation_flags")
        .put("runtime_verified",false).put("app_launched",false).put("fallback_allowed",false)
    fun errorStage(reason: String?): String = when {
        reason == null -> "NONE"
        reason.contains("超时") -> "BIND_TIMEOUT"
        reason.contains("未就绪") -> "NOT_READY"
        reason.contains("UserService") || reason.contains("连接失败") -> "BIND_FAILED"
        else -> "REMOTE_CREATE_FAILED"
    }
}
