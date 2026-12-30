package com.kilon.agentvscreen.core

import org.junit.Test

class LitAdviceTest {
    @Test fun bothDirectionsHaveEvidence() {
        val end = LitNav.Edges(false,true)
        val mid = LitNav.Edges(true,true)
        check(LitNav.edgeChanged(LitNav.Step.UP,end,mid))
        check(LitNav.edgeChanged(LitNav.Step.DOWN,mid,end))
        check(!LitNav.edgeChanged(LitNav.Step.UP,mid,mid))
    }
    @Test fun workCommandIsBound() {
        val a=listOf("act","tap 搜索","--work","41","2","--confirmed")
        check(LitPolicy.workArgs(a,"act"))
        check(!LitPolicy.workArgs(a.dropLast(1),"act"))
        check(!LitPolicy.workArgs(a,"launch"))
        check(!LitPolicy.workArgs(a.map { if (it=="41") "0" else it },"act"))
        check(!LitPolicy.workArgs(a.map { if (it.startsWith("tap")) "tap 搜索; type x" else it },"act"))
    }
    @Test fun workExpiryAndClearOnly() {
        check(LitPolicy.workValid(119999L,true,true,"clear"))
        check(!LitPolicy.workValid(120000L,true,true,"clear"))
        check(!LitPolicy.workValid(1L,false,false,"tap 搜索"))
        check(!LitPolicy.workValid(1L,true,true,"tap 搜索"))
    }
    @Test fun doneReflectsActualState() {
        check(LitAdvice.done(false,false).contains("无副屏"))
        check(LitAdvice.done(true,false).contains("其他会话"))
        check(!LitAdvice.done(true,true).contains("10 分钟"))
    }
    @Test fun duplicateLaunchersDoNotMakeASecondPackage() {
        check(candidate(listOf(pkg,pkg)).reason == "CANDIDATE_ONLY")
        check(candidate(listOf(pkg,pkg),"TARGET_DISABLED").command == null)
        check(candidate(listOf(pkg,pkg),"APP_BLOCKED").command == null)
    }
    private val pkg = "example.fixture"
    private fun candidate(targets: List<String>? = listOf(pkg), issue: String? = null) =
        LitAdvice.propose("CHECK_AT_DISPATCH", true, 7, 28L, { targets }, { issue })

    @Test fun adviceNeverAuthorizes() {
        val result = candidate(listOf(pkg, pkg))
        check(!result.grantsAuthorization && result.reason == "CANDIDATE_ONLY")
        check(result.command == "launch example.fixture --lit-only 7 28 --confirmed")
        check(!LitPolicy.matches(pkg) && !LitPolicy.matches("Today"))
        check(LitAdvice.label(false) != LitAdvice.label(true))
        check(LitAdvice.notice.contains("不等于授权"))
    }
    @Test fun nameAndPreflightAreNotProof() {
        val names = LitAdvice.installedMatches(sequenceOf("Today", "today", pkg, "other.fixture"))
        check(candidate(names).command == null)
        val unknown = LitPolicy.reason(true, false, -1, 0, true, true, true, true, true)
        check(unknown == "GROUP_UNKNOWN")
        check(!LitSearchPolicy.current(30001L, "owner", "owner", 1, 1))
        check(!LitSearchPolicy.current(5L, "owner", "other", 1, 1))
        check(!LitSearchPolicy.confirmed(listOf("screen-preflight", "--check-only"), 7, 28L))
    }
    @Test fun failClosed() {
        check(candidate(null).reason == "TARGET_UNKNOWN")
        check(candidate(emptyList()).reason == "TARGET_MISSING")
        check(candidate(listOf(pkg, "other.fixture")).reason == "TARGET_AMBIGUOUS")
        check(candidate(listOf("Today")).command == null)
        check(candidate(listOf("example.fixture --restart")).command == null)
        for (issue in listOf("APP_BLOCKED", "TARGET_DISABLED", "NO_LAUNCHER", "ROUTE_UNKNOWN", "TARGET_ON_MAIN")) {
            check(candidate(issue = issue) == LitAdvice.Proposal(issue))
        }
    }
    @Test fun preflightAloneDoesNotEnumerateOrGrant() {
        fun denied(reason: String, current: Boolean, id: Int = 7, gen: Long = 1L) {
            val a = LitAdvice.propose(reason, current, id, gen, { error("unexpected query") }, { error("unexpected probe") })
            check(a.command == null && !a.grantsAuthorization)
        }
        denied("CHECK_AT_DISPATCH", false)
        denied("CHECK_AT_DISPATCH", true, 0)
        denied("CHECK_AT_DISPATCH", true, gen = 0L)
        for (reason in listOf("UNKNOWN", "GROUP_UNKNOWN", "DISPLAY_NOT_EMPTY", "ALREADY_ATTEMPTED", "NOT_LIT_PROFILE", "ACCESSIBILITY_REQUIRED", "LOCAL_LOG_REQUIRED", "LIGHT_OR_UNLOCK_UNCONFIRMED")) denied(reason, true)
        check(LitAdvice.hint("NO_ACTIVE_NAV_GRANT") == LitAdvice.hint("STALE_OR_USED"))
    }
}
