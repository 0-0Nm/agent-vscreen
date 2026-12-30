package com.kilon.agentvscreen.core

import org.junit.Test

class LitSearchQaTest {
    @Test fun strictVerb() {
        val a = listOf("lit-search-field-test", "7", "11", "--confirmed")
        check(LitSearchQa.confirmed(a, 7, 11L))
        for (bad in listOf(a.dropLast(1), a + "text", a + "--confirmed", a.reversed(),
            a.map { if (it == "7") "07" else it }, listOf(LitSearchPolicy.VERB) + a.drop(1)))
            check(!LitSearchQa.confirmed(bad, 7, 11L))
        check(!LitSearchQa.confirmed(a, 7, 12L))
        check(!LitSearchQa.confirmed(a, 8, 11L))
    }

    @Test fun searchHintAndValue() {
        val h = LitSearchPolicy.LABEL
        check(LitSearchQa.semantic(h, null, null, 1))
        check(LitSearchQa.semantic("搜索", "搜索", "et_search", 1))
        for (bad in listOf(null, "", "消息", "搜索或发送消息", "搜索 "))
            check(!LitSearchQa.semantic(bad, null, "search", 1))
        check(!LitSearchQa.semantic("搜索", null, null, 1))
        check(!LitSearchQa.semantic(h, "发送", null, 1))
        check(!LitSearchQa.semantic(h, null, "chat_input", 1))
        for (bad in listOf(0, 2, 0x81, 0x91, 0x20001, 0x40001))
            check(!LitSearchQa.semantic(h, null, null, bad))
        check(LitSearchQa.exact(false, true, h, h))
        check(!LitSearchQa.exact(false, false, h, h))
        check(LitSearchQa.exact(false, false, h, ""))
        check(!LitSearchQa.exact(false, false, h, null))
        check(!LitSearchQa.exact(false, false, h, " "))
        check(LitSearchQa.exact(true, false, h, LitSearchQa.MARK))
        check(!LitSearchQa.exact(true, false, h, LitSearchQa.MARK + " "))
        check(!LitSearchQa.exact(true, true, h, LitSearchQa.MARK))
    }

    @Test fun stopAtEveryFailureAndNeverReplay() {
        val expected = listOf("empty", "write", "match", "clear", "empty")
        for (fail in 0..5) {
            val seen = mutableListOf<String>()
            val trial = LitSearchQa.Trial()
            fun step(name: String): Boolean { seen.add(name); return seen.lastIndex != fail }
            fun execute() = runCatching {
                trial.run({ check(step(if (it) "match" else "empty")) }, { step("write") }, { step("clear") })
            }.isSuccess
            check(execute() == (fail == 5))
            check(trial.attempted == (fail > 0))
            check(!execute())
            check(seen == expected.take(fail + 1))
        }
    }
}
