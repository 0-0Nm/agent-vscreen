package com.kilon.agentvscreen.api
import org.junit.Assert.*
import org.junit.Test
class RenderPolicyTest {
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
