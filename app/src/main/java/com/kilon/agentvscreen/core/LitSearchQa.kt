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

    // Only a proven previous state may lag. Unknown or foreign content aborts.
    fun echo(marked: Boolean, showingHint: Boolean, hint: String?, value: String?): Boolean {
        if (exact(marked, showingHint, hint, value)) return true
        check(exact(!marked, showingHint, hint, value))
        return false
    }

    enum class Phase { PRECHECK, WRITE_ATTEMPT, WRITE_CONFIRM, CLEAR_ATTEMPT, CLEAR_CONFIRM, DONE }
    class Trial(private val now: () -> Long, private val pause: (Long) -> Unit) {
        var phase = Phase.PRECHECK
            private set
        var attempted = false
            private set
        var writeConfirmed = false
            private set
        var clearAttempted = false
            private set
        var timedOut = false
            private set
        private var used = false

        private fun await(marked: Boolean, verify: (Boolean) -> Boolean) {
            val start = now()
            for (index in 0 until 6) {
                if (now() - start !in 0L until 1500L) break
                val ready = verify(marked)
                val elapsed = now() - start
                if (elapsed !in 0L until 1500L) break
                if (ready) return
                if (index == 5 || elapsed >= 1420L) break
                pause(80L)
            }
            timedOut = true
            error("ECHO_TIMEOUT")
        }

        fun run(verify: (Boolean) -> Boolean, writeMark: () -> Boolean, clear: () -> Boolean) {
            check(!used)
            used = true
            check(verify(false))
            phase = Phase.WRITE_ATTEMPT
            attempted = true
            check(writeMark())
            phase = Phase.WRITE_CONFIRM
            await(true, verify)
            writeConfirmed = true
            phase = Phase.CLEAR_ATTEMPT
            clearAttempted = true
            check(clear())
            phase = Phase.CLEAR_CONFIRM
            await(false, verify)
            phase = Phase.DONE
        }
    }
}
