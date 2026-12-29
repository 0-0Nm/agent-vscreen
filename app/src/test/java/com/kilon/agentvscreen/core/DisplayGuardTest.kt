package com.kilon.agentvscreen.core
import org.junit.Assert.*
import org.junit.Test
class DisplayGuardTest {
    @Test fun neverAcceptMainDisplay() {
        for (i in listOf(-1,0)) assertFalse(DisplayGuard.eligible(i,true,true,true,true,true,true))
    }
    @Test fun noPartialProfiles() {
        for (bits in 0..63) {
            fun has(n:Int) = (bits and (1 shl n)) != 0
            assertEquals(bits == 63, DisplayGuard.eligible(395,has(0),has(1),has(2),has(3),has(4),has(5)))
        }
    }
    @Test fun preflightDoesNotAcceptAppOrWeakeningOptions() {
        assertTrue(DisplayGuard.valid(emptyList()))
        assertTrue(DisplayGuard.valid(listOf("--require-shell","--no-fallback","--portrait")))
        for (arg in listOf("app.name","--fallback","--restart","--open")) assertFalse(DisplayGuard.valid(listOf(arg)))
        assertFalse(DisplayGuard.valid(listOf("--landscape","--portrait")))
    }
    @Test fun redactedReasons() {
        assertEquals("NONE",DisplayGuard.errorStage(null))
        assertEquals("BIND_TIMEOUT",DisplayGuard.errorStage("等待服务超时"))
        assertEquals("REMOTE_CREATE_FAILED",DisplayGuard.errorStage("private data"))
    }
}
