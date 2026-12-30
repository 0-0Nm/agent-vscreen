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
        check(LitNav.next(LitNav.Step.SEARCH, true) == LitNav.Step.CLOSE)
        check(LitNav.next(LitNav.Step.CLOSE, true) == LitNav.Step.DOWN)
        check(LitNav.next(LitNav.Step.DOWN, true) == null)
    }
    @Test fun scopedDirection() {
        check(LitNav.accepts(LitNav.Step.DOWN,LitNav.Step.UP))
        check(!LitNav.accepts(LitNav.Step.CLOSE,LitNav.Step.UP))
        check(LitNav.moved(listOf(120,122,119),true))
        check(!LitNav.moved(listOf(120,122,119),false))
        check(!LitNav.moved(listOf(0,1,1),true))
        check(!LitNav.moved(listOf(50,51),true))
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
