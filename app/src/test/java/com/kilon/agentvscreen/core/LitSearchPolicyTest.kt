package com.kilon.agentvscreen.core

import org.junit.Test

class LitSearchPolicyTest {
    @Test fun exactCommand() {
        val good = listOf("lit-search-click-test", "41", "5", "--confirmed")
        check(LitSearchPolicy.confirmed(good, 41, 5L))
        for (bad in listOf(good.dropLast(1), good + "--confirmed", good + "text", good.reversed(),
                good.map { if (it == "41") "041" else it }, good.map { if (it == "5") "6" else it }))
            check(!LitSearchPolicy.confirmed(bad, 41, 5L))
        check(!LitSearchPolicy.confirmed(good, 42, 5L))
        check(!LitSearchPolicy.confirmed(good.map { if (it == "41") "0" else it }, 0, 5L))
    }
    @Test fun sessionExpiryAndTask() {
        fun allowed(age: Long, caller: String = "a", id: Int? = 7) = LitSearchPolicy.current(age, "a", caller, 7, id)
        check(allowed(0) && allowed(30000) && !allowed(-1) && !allowed(30001))
        check(!allowed(1, "A") && !allowed(1, id = null) && !allowed(1, id = 8))
        check(!LitSearchPolicy.current(1, "a", "a", 0, 0))
    }
    @Test fun visibleExactAndUnique() {
        val text = "搜索聊天记录"
        check(LitSearchPolicy.matches(true, StringBuilder(text)))
        check(!LitSearchPolicy.matches(false, text))
        for (bad in listOf(null, "搜索", " $text", "$text ", "${text}更多")) check(!LitSearchPolicy.matches(true, bad))
        val hits = LitSearchPolicy.Unique<Int>()
        check(hits.result() == null)
        hits.record(1); check(hits.result() == 1)
        hits.record(2); check(hits.result() == null)
        hits.record(3); check(hits.result() == null)
    }
}
