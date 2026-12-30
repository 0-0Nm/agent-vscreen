package com.kilon.agentvscreen.core

internal object LitNav {
    enum class Step(val body: String) {
        SEARCH("tap 搜索聊天记录"), CLOSE("tap 关闭"), DOWN("scroll down"), UP("scroll up")
    }
    fun next(step: Step, accepted: Boolean): Step? = if (!accepted) null else when (step) {
        Step.SEARCH -> Step.CLOSE
        Step.CLOSE -> Step.DOWN
        Step.DOWN, Step.UP -> null
    }
    fun explicit(a: List<String>) = a.firstOrNull() == "act" && a.any { it.contains("--lit") }
    fun parse(a: List<String>, id: Int, gen: Long): Step? {
        if (id <= 0 || gen <= 0) return null
        return Step.values().singleOrNull {
            a == listOf("act", it.body, "--lit-only", id.toString(), gen.toString(), "--confirmed")
        }
    }
    fun accepts(expected: Step, actual: Step) = expected == actual || (expected == Step.DOWN && actual == Step.UP)
    data class Edges(val forward: Boolean, val backward: Boolean)

    // Directional action availability, not a distance or a row identity.
    fun edgeChanged(step: Step, before: Edges, after: Edges): Boolean = before != after && when (step) {
        Step.UP -> before.backward && after.forward
        Step.DOWN -> before.forward && after.backward
        else -> false
    }

    class ReturnEdge private constructor(val direction: Step, val origin: Edges, val away: Edges) {
        fun permits(step: Step, current: Edges) = step == direction && current == away
        fun restored(step: Step, before: Edges, after: Edges) =
            permits(step, before) && edgeChanged(step, before, after) && after == origin

        companion object {
            fun offer(step: Step, before: Edges, after: Edges, returning: Boolean): ReturnEdge? {
                if (returning || !edgeChanged(step, before, after) || before.forward == before.backward) return null
                return ReturnEdge(if (step == Step.UP) Step.DOWN else Step.UP, before, after)
            }
        }
    }

    fun moved(delta: List<Int>, up: Boolean): Boolean {
        val signed = delta.map { if (up) it.toLong() else -it.toLong() }
        return signed.none { it < -8 } && signed.any { a -> a >= 24 && signed.count { kotlin.math.abs(it-a) <= 5 } >= 3 }
    }
    fun tabs(labels: Set<String>) = labels.containsAll(listOf("文件", "图片", "链接"))
    fun chat(label: String?, scrollable: Boolean, forward: Boolean, searchVisible: Boolean,
             editable: Boolean, closeVisible: Boolean) = label == "聊天列表" && scrollable && forward &&
        searchVisible && !editable && !closeVisible
}
