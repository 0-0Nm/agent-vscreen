package com.kilon.agentvscreen.core

/** No user-supplied payload, retry, or cleanup on an unverified field. */
internal object LitSearchQa {
    const val VERB = "lit-search-field-test"
    const val MARK = "qzvxkptn"
    fun confirmed(args: List<String>, id: Int, generation: Long) = id > 0 && generation > 0 &&
        args == listOf(VERB, id.toString(), generation.toString(), "--confirmed")

    fun semantic(hint: String?, description: String?, viewId: String?, input: Int): Boolean {
        // Android TYPE_CLASS_TEXT, normal variation, no multi-line/IME multi-line flags.
        if (input and 0x60fff != 1 || (!description.isNullOrEmpty() && description != hint)) return false
        val named = viewId in setOf("search", "search_input", "search_src_text", "et_search", "search_edit_text")
        return (viewId == null || named) && (hint == LitSearchPolicy.LABEL || (named && hint == "搜索"))
    }

    fun exact(marked: Boolean, showingHint: Boolean, hint: String?, value: String?) = when {
        marked -> !showingHint && value == MARK
        showingHint -> !hint.isNullOrEmpty() && value == hint
        else -> value == ""
    }

    class Trial {
        var attempted = false
            private set
        private var used = false
        fun run(verify: (Boolean) -> Unit, writeMark: () -> Boolean, clear: () -> Boolean) {
            check(!used)
            used = true
            verify(false)
            attempted = true
            check(writeMark())
            verify(true)
            check(clear())
            verify(false)
        }
    }
}
