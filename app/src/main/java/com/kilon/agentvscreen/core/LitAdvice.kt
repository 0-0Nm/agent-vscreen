package com.kilon.agentvscreen.core

/** Presentation only. Never issues a ticket or selects an app for dispatch. */
internal object LitAdvice {
    const val notice = "兼容、预检、候选和 --confirmed 均不等于授权。仅按用户明确同意的范围逐步执行；缺项先问。"
    const val guide = "strict 普通操作须独立显示组并通过运行时检查；同组或未知即停，不自动降级。lit 仅双组 0 的 Today 亮屏搜索自测，非通用控制。apps Today 仅按包名标记，勿凭名称选择。获准预检后，同会话 display-diagnostics 看 lit_environment.candidate_reason 和 launch_candidate；无候选即停，不补模板。勿共享应用列表或日志。" + notice
    const val stale = "立即停，不重试、不降级。旧票据与命令勿复用；核对 status / queue status，获准重新预检后同会话 display-diagnostics。"
    const val session = "使用独立命名会话（非 default，1..64 位 A-Z a-z 0-9 _ . : -），全程保持一致。"
    fun done(hasDisplay: Boolean, owned: Boolean) = when {
        !hasDisplay -> "本轮已结束，当前无副屏，没有保留页面。"
        !owned -> "本轮已结束，未更改其他会话的副屏。"
        else -> "本轮已结束，已让出控制权。页面是否仍保留请查 queue status 和 connection-status。"
    }
    fun label(compatible: Boolean) = if (compatible) "lit 测试兼容（非授权）" else "其他项（不兼容 lit）"
    fun hint(code: String) = when (code) {
        "CANDIDATE_ONLY" -> "核对包名、屏号和代次；仅限本次 Today 搜索自测，执行时重新检查。"
        "NAMED_SESSION_REQUIRED" -> session
        "NO_DISPLAY", "PREFLIGHT_REQUIRED" -> "先查 connection-status；获准后 screen-preflight 仅建屏，再 display-diagnostics。"
        "NOT_CONNECTED" -> "先查 connection-status；仅空闲且获准后 connect。"
        "TARGET_UNKNOWN", "CANDIDATE_CHECK_UNKNOWN" -> "无法确认安装状态或测试条件，停止；不要共享应用列表和日志。"
        "ROUTE_UNKNOWN", "FOCUS_UNKNOWN", "MAIN_UNKNOWN" -> "无法确认任务路由或主屏焦点，停止。"
        "TARGET_MISSING" -> "没有可见的已安装兼容包；请本机核对 apps Today，勿按名称猜测。"
        "TARGET_DISABLED" -> "兼容包已禁用或暂停，停止。"
        "APP_BLOCKED" -> "应用受保护或规则禁止测试，停止。"
        "NO_LAUNCHER" -> "无可用桌面入口，停止。"
        "TARGET_AMBIGUOUS", "NOT_TEST_TARGET" -> "目标不唯一或不兼容；停止，按 apps Today 核对包名。"
        "NOT_LIT_PROFILE" -> "非双组 0，不能使用 lit；strict 须独立核验。"
        "LOCAL_LOG_REQUIRED" -> "本机详细日志未开启，停止；不要共享日志。"
        "ACCESSIBILITY_REQUIRED" -> "无障碍服务不可用，停止。"
        "LIGHT_OR_UNLOCK_UNCONFIRMED" -> "未确认两屏亮起且已解锁，停止，勿唤醒。"
        "GROUP_UNKNOWN" -> "显示组未知，strict 和 lit 均停止。"
        "DISPLAY_NOT_EMPTY", "TARGET_ON_MAIN" -> "副屏非空或目标在主屏，停止，勿迁移任务。"
        "CHECK_FAILED" -> "核验失败或票据过期（每步限 30 秒）。" + stale
        "INVALID_ARGS", "LIT_ONLY_AND_CONFIRMATION_REQUIRED" -> "停止，按 help lit 核对完整格式与授权，不自动补参。"
        else -> if (listOf("STALE", "EXPIRED", "GRANT", "MISMATCH", "CHANGED", "ALREADY_ATTEMPTED", "INVALID_REQUEST", "EXPECTED_EXACT").any { code.contains(it) }) stale
            else "条件不足或结果未确认，停止并人工核对；不重试、不降级。见 help lit / help preflight。"
    }

    data class Proposal(val reason: String, val command: String? = null) {
        val grantsAuthorization get() = false
    }
    fun installedMatches(names: Sequence<String>) = names.filter { LitPolicy.matches(it) }.distinct().toList()

    // Input is already filtered by LitPolicy.matches, never by a launcher label.
    fun propose(reason: String, current: Boolean, id: Int, generation: Long,
                compatible: () -> List<String>?, problem: (String) -> String?): Proposal {
        if (!current || id <= 0 || generation <= 0) return Proposal("STALE_SCREEN")
        if (reason != "CHECK_AT_DISPATCH") return Proposal(reason)
        val packages = compatible()?.distinct() ?: return Proposal("TARGET_UNKNOWN")
        if (packages.isEmpty()) return Proposal("TARGET_MISSING")
        val pkg = packages.singleOrNull() ?: return Proposal("TARGET_AMBIGUOUS")
        val args = listOf("launch", pkg, "--lit-only", id.toString(), generation.toString(), "--confirmed")
        if (LitPolicy.normalize(args).isEmpty()) return Proposal("INVALID_ARGS")
        problem(pkg)?.let { return Proposal(it) }
        return Proposal("CANDIDATE_ONLY", args.joinToString(" "))
    }
}
