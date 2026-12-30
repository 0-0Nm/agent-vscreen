package com.kilon.agentvscreen.core

/** Task order, main foreground component and unrelated task loss are not routing evidence. */
internal data class RouteFacts(val main: Set<Int>, val side: Set<Int>, val focus: Int, val target: Int?) {
    fun problem(previous: RouteFacts? = null, needTarget: Boolean = true): String? = when {
        focus < 0 || main.isEmpty() || (main + side).any { it < 0 } -> "ROUTE_UNKNOWN"
        focus != 0 -> "TOP_FOCUS_OFF_MAIN"
        main.any { it in side } -> "TASK_CONFLICT"
        previous != null && previous.side.any { it in main } -> "TASK_TO_MAIN"
        previous != null && previous.main.any { it in side } -> "TASK_FROM_MAIN"
        needTarget && (target == null || target !in side) -> "TARGET_UNKNOWN"
        needTarget && previous?.target != null && previous.target != target -> "TARGET_CHANGED"
        else -> null
    }
}

internal class RouteHistory {
    private var seen: RouteFacts? = null
    fun accept(now: RouteFacts, needTarget: Boolean = true): String? {
        val old = seen
        now.problem(old, needTarget)?.let { return it }
        seen = now.copy(main = old?.main.orEmpty() + now.main, side = old?.side.orEmpty() + now.side,
            target = if (needTarget) now.target else null)
        return null
    }
}

/** Fixed V1 frame; no strings, root order or focused task id on the wire. */
internal object RouteWire {
    const val TAG = 0x52540101
    const val MAX = 10000
    fun write(id: Int, facts: RouteFacts, put: (Int) -> Unit) {
        require(id > 0 && facts.main.size in 1..MAX && facts.side.size <= MAX)
        put(TAG); put(id); put(facts.focus); put(facts.target ?: -1)
        for (ids in listOf(facts.main, facts.side)) {
            put(ids.size); ids.sorted().forEach(put)
        }
    }
    fun read(id: Int, words: Int, next: () -> Int): RouteFacts {
        require(id > 0 && words in 7..(6 + 2 * MAX))
        var left = words
        fun take(): Int { require(left > 0); left--; return next() }
        require(take() == TAG && take() == id)
        val focus = take()
        val target = take().takeUnless { it == -1 }
        fun ids(): Set<Int> {
            val n = take()
            require(n in 0..MAX && n <= left)
            val result = HashSet<Int>()
            repeat(n) { val v = take(); require(v >= 0 && result.add(v)) }
            return result
        }
        val main = ids(); val side = ids()
        require(left == 0 && main.isNotEmpty() && (target == null || target in side))
        return RouteFacts(main, side, focus, target)
    }
}

internal class ScreenBoundary(private val d: VScreenDisplay, private val sid: String) {
    private val binder = VScreenRemoteDisplay.liveBinder()
    private val generation = d.generation
    private val history = RouteHistory()
    private fun stop(code: String): Nothing = throw BackgroundOperation.ActionError(code,
        "副屏路由异常或无法确认，停止后续动作并告知用户；已发出的动作可能已生效，不要自动重试")
    private fun instance() {
        val s = BackgroundOperation.state.value
        if (s.userStopped || s.takeoverSessionId != null || s.ownerSessionId != sid || s.generation != generation ||
            s.displayId != d.displayId || d.parked || d.released || BackgroundOperation.currentDisplay() !== d ||
            binder == null || VScreenRemoteDisplay.liveBinder() !== binder) stop("ROUTE_INSTANCE_CHANGED")
    }
    fun check(needTarget: Boolean = true) {
        instance()
        if (!GroupEvidence.permits(d.displayId)) stop("POWER_GROUP_UNVERIFIED")
        val facts = try {
            VScreenRemoteDisplay.routeSnapshot(binder ?: stop("ROUTE_INSTANCE_CHANGED"), d.displayId)
        } catch (_: RouteUnsupported) {
            throw BackgroundOperation.ActionError("ROUTE_SNAPSHOT_UNSUPPORTED",
                "服务不支持路由快照，请更新并重启副屏服务；已停止，不回退双查询，不自动重试")
        }
        instance()
        if (facts == null) stop("ROUTE_UNKNOWN")
        history.accept(facts, needTarget)?.let { stop(it) }

    }
}
