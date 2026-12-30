package com.kilon.agentvscreen.core

internal object LitSearchPolicy {
    const val VERB = "lit-search-click-test"
    const val LABEL = "搜索聊天记录"
    fun confirmed(args: List<String>, id: Int, generation: Long) = id > 0 && generation > 0 &&
        args == listOf(VERB, id.toString(), generation.toString(), "--confirmed")

    fun current(age: Long, owner: String, caller: String, task: Int, observed: Int?) =
        age in 0L..30000L && owner == caller && task > 0 && task == observed

    fun matches(visible: Boolean, text: CharSequence?) = visible && text?.toString() == LABEL

    // Count matches before checking actionability. Never pick the first of two.
    class Unique<T : Any> {
        private var count = 0
        private var candidate: T? = null
        fun record(node: T) { count++; candidate = node }
        fun result(): T? = candidate?.takeIf { count == 1 }
    }
}
