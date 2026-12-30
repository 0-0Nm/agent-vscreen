package com.kilon.agentvscreen.core
import org.junit.Assert.*
import org.junit.Test
class DisplayGuardTest {
    @org.junit.Test fun litGuidanceNeverOverridesGuards() {
        for (mask in 0..127) {
            fun bit(i:Int) = mask and (1 shl i) != 0
            val r = LitPolicy.reason(bit(0),!bit(1),0,0,bit(2),bit(3),bit(4),bit(5),bit(6))
            check((r == "CHECK_AT_DISPATCH") == (mask == 127))
        }
        check(LitPolicy.reason(true,false,-1,0,true,true,true,true,true)=="GROUP_UNKNOWN")
    }
    @org.junit.Test fun litLaunchSyntax() {
        val a = listOf("launch","example.app","--lit-only","401","1","--confirmed")
        check(LitPolicy.valid(LitPolicy.normalize(a)))
        check(!LitPolicy.matches(a[1]))
        for (bad in listOf(a.dropLast(1), a+"--restart", a.reversed(), a.map { if(it=="401") "0" else it }))
            check(LitPolicy.normalize(bad).isEmpty())
    }
    @org.junit.Test fun litConditions() {
        for (i in 0..7) check(LitPolicy.allowed(0,0,i and 1 != 0,i and 2 != 0,i and 4 != 0) == (i==7))
        check(!LitPolicy.allowed(-1,0,true,true,true))
        check(!LitPolicy.allowed(1,0,true,true,true))
    }
    @org.junit.Test fun litArguments() {
        val a = listOf("lit-launch-test","example.app","2","1","--confirmed")
        check(LitPolicy.valid(a) && !LitPolicy.valid(a.dropLast(1)) && !LitPolicy.valid(a + "--restart"))
        check(!LitPolicy.valid(a.map { if (it == "2") "0" else it }))
        check(!DisplayGuard.sessionValid(a.first(),"default"))
    }
    @Test fun guardedSessionsDoNotNormalize() {
        for (verb in listOf("connection-status", "connect", "reconnect", "screen-preflight", "launch", "handoff")) {
            for (raw in listOf(null, "", "default", "a/b", " name", "a".repeat(65))) assertFalse(DisplayGuard.sessionValid(verb, raw))
            assertTrue(DisplayGuard.sessionValid(verb, "qa-user.1:test"))
        }
    }
    @Test fun helpAndStatusRemainDiscoverable() {
        assertTrue(DisplayGuard.sessionValid("help", null))
        assertTrue(DisplayGuard.sessionValid("status", "default"))
        assertTrue(DisplayGuard.sessionValid("capabilities", null))
    }
    @Test fun checkOnlyCannotMixWithCreationFlags() {
        assertTrue(DisplayGuard.valid(listOf("--check-only")))
        for (flag in listOf("--check-only", "--portrait", "--require-shell", "--no-fallback", "app.name"))
            assertFalse(DisplayGuard.valid(listOf("--check-only", flag)))
    }
    @Test fun disconnectedIsNotInvisibleOrReady() {
        assertEquals("CONNECT_WITH_CONSENT", DisplayGuard.next(true,false,true,"DISCONNECTED",false,false))
        assertEquals("LOCAL_RECONNECT_REQUIRED", DisplayGuard.next(true,false,true,"DISCONNECTED",false,true))
        assertEquals("WAIT", DisplayGuard.next(true,false,true,"CONNECTING",false,false))
        assertEquals("PREFLIGHT_WITH_CONSENT", DisplayGuard.next(true,false,true,"READY",false,false))
    }
    @Test fun cannotSuggestConnectingOverUserOrScreen() {
        assertEquals("USER_CONTROL", DisplayGuard.next(true,true,true,"READY",false,false))
        assertEquals("CHECK_EXISTING_ONLY", DisplayGuard.next(true,false,true,"READY",true,false))
        assertEquals("CHECK_SHIZUKU", DisplayGuard.next(true,false,false,"READY",false,false))
        assertEquals("SERVICE_DISABLED", DisplayGuard.next(false,false,true,"READY",false,false))
    }
    @Test fun verifyShellIdentity() {
        assertTrue(DisplayGuard.privilegedUid("2000\n"));assertTrue(DisplayGuard.privilegedUid("0"))
        for (s in listOf("", "10000", "2000 extra", "uid=2000")) assertFalse(DisplayGuard.privilegedUid(s))
    }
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
