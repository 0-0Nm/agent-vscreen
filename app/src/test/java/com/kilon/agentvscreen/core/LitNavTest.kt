package com.kilon.agentvscreen.core

import org.junit.Test

class LitNavTest {
    @Test fun exactOnly() {
        fun args(body: String) = listOf("act", body, "--lit-only", "42", "7", "--confirmed")
        for (step in LitNav.Step.values()) {
            val a = args(step.body)
            check(LitNav.explicit(a) && LitNav.parse(a,42,7L) == step)
            for (bad in listOf(a.dropLast(1), a + "--confirmed", a.take(2), args(step.body + " "),
                args(step.body + "; key back"), a.reversed(), a.map { if (it == "42") "042" else it }))
                check(LitNav.parse(bad,42,7L) == null)
            check(LitNav.parse(a,42,8L) == null && LitNav.parse(a,43,7L) == null)
        }
        for (s in listOf("tap 搜索", "type 关闭", "tap 1 2", "scroll up 2", "scroll down 2", "tap  关闭"))
            check(LitNav.parse(args(s),42,7L) == null)
    }
    @Test fun terminalAndFailedSteps() {
        for (step in LitNav.Step.values()) check(LitNav.next(step, false) == null)
        check(LitNav.next(LitNav.Step.SEARCH, true) == LitNav.Step.CHECK)
        check(LitNav.next(LitNav.Step.CHECK, true) == LitNav.Step.CLOSE)
        check(LitNav.next(LitNav.Step.CLOSE, true) == LitNav.Step.DOWN)
        check(LitNav.next(LitNav.Step.DOWN, true) == null)
    }
    @Test fun singleChoiceOnlyAfterSearch() {
        val choice = checkNotNull(LitNav.next(LitNav.Step.SEARCH, true))
        check(LitNav.options(choice) == listOf(LitNav.Step.CHECK, LitNav.Step.CLOSE))
        for (expected in LitNav.Step.values()) {
            check(LitNav.accepts(expected, LitNav.Step.CHECK) == (expected == choice))
            check(!LitNav.accepts(expected, LitNav.Step.CHECK, LitNav.Step.DOWN))
        }
        check(LitNav.options(LitNav.Step.DOWN, LitNav.Step.DOWN) == listOf(LitNav.Step.DOWN))
        check(!LitNav.accepts(LitNav.Step.DOWN, LitNav.Step.UP, LitNav.Step.DOWN))
        check(LitNav.command(choice, 42, 7L) == "act \"search-check\" --lit-only 42 7 --confirmed")
    }
    @Test fun noGenericFallbackOrPayload() {
        for (body in listOf("search-check", "search-check foo", "tap x; search-check", "SEARCH-CHECK")) {
            val bare = listOf("act", body)
            check(LitNav.explicit(bare) && LitNav.parse(bare, 42, 7L) == null)
            val a = bare + listOf("--lit-only", "42", "7", "--confirmed")
            check((LitNav.parse(a, 42, 7L) == LitNav.Step.CHECK) == (body == "search-check"))
            check(LitNav.parse(a + "--wake", 42, 7L) == null)
        }
        check(!LitNav.explicit(listOf("act", "type search-check")))
    }
    @Test fun scopedDirection() {
        check(LitNav.accepts(LitNav.Step.DOWN,LitNav.Step.UP))
        check(!LitNav.accepts(LitNav.Step.CLOSE,LitNav.Step.UP))
        check(LitNav.moved(listOf(120,122,119),true))
        check(!LitNav.moved(listOf(120,122,119),false))
        check(!LitNav.moved(listOf(0,1,1),true))
        check(!LitNav.moved(listOf(50,51),true))
    }
    private val bottom = LitNav.Edges(false, true)
    private val middle = LitNav.Edges(true, true)
    private val top = LitNav.Edges(true, false)

    @Test fun zeroAnchorsNeverProveGeometry() {
        check(!LitNav.moved(emptyList(), true))
        check(LitNav.edgeChanged(LitNav.Step.UP, bottom, middle))
        check(LitNav.edgeChanged(LitNav.Step.DOWN, middle, bottom))
        check(LitNav.edgeChanged(LitNav.Step.UP, bottom, top))
    }
    @Test fun noEvidenceFromAfterAlone() {
        for (step in LitNav.Step.values()) {
            check(!LitNav.edgeChanged(step, middle, middle))
            check(!LitNav.edgeChanged(step, bottom, LitNav.Edges(false, false)))
            check(LitNav.ReturnEdge.offer(step, middle, bottom, false) == null)
        }
        check(!LitNav.edgeChanged(LitNav.Step.DOWN, bottom, middle))
        check(!LitNav.edgeChanged(LitNav.Step.UP, middle, bottom))
        check(!LitNav.edgeChanged(LitNav.Step.CLOSE, top, middle))
    }
    @Test fun reverseOnlyFromExpectedStateAndTerminal() {
        for ((first, origin) in listOf(LitNav.Step.UP to bottom, LitNav.Step.DOWN to top)) {
            val back = if (first == LitNav.Step.UP) LitNav.Step.DOWN else LitNav.Step.UP
            val pin = checkNotNull(LitNav.ReturnEdge.offer(first, origin, middle, false))
            check(!pin.permits(first, middle) && !pin.permits(back, origin))
            check(!pin.restored(back, middle, middle) && !pin.restored(first, middle, origin))
            check(pin.restored(back, middle, origin))
            check(LitNav.next(back, true) == null)
        }
        check(LitNav.ReturnEdge.offer(LitNav.Step.DOWN, top, bottom, true) == null)
        val pin = checkNotNull(LitNav.ReturnEdge.offer(LitNav.Step.UP, bottom, top, false))
        check(!pin.restored(LitNav.Step.DOWN, top, middle))
    }
    @Test fun pageEvidence() {
        val labels = setOf("图片", "文件", "链接")
        check(LitNav.tabs(labels) && labels.none { LitNav.tabs(labels - it) })
        for (mask in 0..31) {
            fun flag(bit: Int) = (mask and bit) != 0
            for (name in listOf(null, "列表", "聊天列表", "聊天列表 "))
                check(LitNav.chat(name,flag(1),flag(2),flag(4),flag(8),flag(16)) ==
                    (mask == 7 && name == "聊天列表"))
        }
        val hits = LitSearchPolicy.Unique<Int>()
        check(hits.result() == null); hits.record(1); check(hits.result() == 1)
        hits.record(1); check(hits.result() == null)
    }
}
