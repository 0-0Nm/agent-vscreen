package com.kilon.agentvscreen.api
import org.junit.Assert.*
import org.junit.Test
class RenderPolicyTest {
    @Test fun domArgumentBounds() {
        assertTrue(RenderDom.valid(listOf("tree")))
        assertTrue(RenderDom.valid(listOf("tree","100")))
        assertFalse(RenderDom.valid(listOf("tree","101")))
        assertTrue(RenderDom.valid(listOf("tap","#apply")))
        assertFalse(RenderDom.valid(listOf("tap","-1","200")))
        assertFalse(RenderDom.valid(listOf("tap","1","2","3")))
        assertTrue(RenderDom.valid(listOf("input","#entry","")))
        assertFalse(RenderDom.valid(listOf("input","#entry","X".repeat(1001))))
        assertTrue(RenderDom.valid(listOf("swipe","1","350","1","20")))
        assertFalse(RenderDom.valid(listOf("wait","div","5001")))
        assertTrue(RenderDom.valid(listOf("wait","#result","50")))
        assertFalse(RenderDom.valid(listOf("eval","1")))
    }
    @Test fun boundedViewport() {
        assertTrue(RenderPolicy.validSize(360,800))
        assertFalse(RenderPolicy.validSize(-1,1000))
        assertFalse(RenderPolicy.validSize(1600,2400))
    }
    @Test fun policyPrecedesMarkup() {
        val s=RenderPolicy.page("<!doctype html><h1>测试</h1>")
        assertTrue(s.substringBefore("<h1>").contains("connect-src 'none'"))
        assertFalse(s.contains("unsafe-eval"))
        assertTrue(s.endsWith("<h1>测试</h1>"))
    }
    @Test(expected=IllegalArgumentException::class) fun rejectEmpty(){RenderPolicy.page("  ")}
}
