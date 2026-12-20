package com.kilon.agentvscreen.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayHealthGuardTest {
    @Test fun oldImageConvertedLateIsNotFresh() {
        assertFalse(VScreenDisplayHealth.freshDelivery(95,120,100))
        assertTrue(VScreenDisplayHealth.freshDelivery(101,120,100))
        assertFalse(VScreenDisplayHealth.freshDelivery(0,120,100))
    }
    @Test fun onlyRefreshStaleOwnedLiveDisplay() {
        assertTrue(VScreenDisplayHealth.mayRefresh(140000,3000,false,false,true))
        assertTrue(VScreenDisplayHealth.mayRefresh(-1,3000,false,false,true))
        assertFalse(VScreenDisplayHealth.mayRefresh(1999,3000,false,false,true))
        assertFalse(VScreenDisplayHealth.mayRefresh(5000,2400,false,false,true))
        assertFalse(VScreenDisplayHealth.mayRefresh(5000,3000,true,false,true))
        assertFalse(VScreenDisplayHealth.mayRefresh(5000,3000,false,true,true))
        assertFalse(VScreenDisplayHealth.mayRefresh(5000,3000,false,false,false))
    }
    @Test fun neverReplaceNewerOrRotatedFrame() {
        assertTrue(VScreenDisplayHealth.mayCommit(7,7,200,300,true))
        assertFalse(VScreenDisplayHealth.mayCommit(7,8,200,300,true))
        assertFalse(VScreenDisplayHealth.mayCommit(7,7,300,300,true))
        assertFalse(VScreenDisplayHealth.mayCommit(7,7,200,300,false))
    }
    @Test fun offDisplayNeverAllowsInjection() {
        assertFalse(VScreenDisplayHealth.actionMayInject(stateKnown = true, displayOn = false))
    }

    @Test fun unknownDisplayStateNeverAllowsInjection() {
        assertFalse(VScreenDisplayHealth.actionMayInject(stateKnown = false, displayOn = true))
    }

    @Test fun onDisplayAllowsInjection() {
        assertTrue(VScreenDisplayHealth.actionMayInject(stateKnown = true, displayOn = true))
    }

    @Test fun freshFrameHasNoStaleWarning() {
        assertNull(VScreenDisplayHealth.cachedFrameNote(hasFrame = true, fresh = true, ageMs = 0))
    }

    @Test fun preActionGateChecksSafetyBeforeWakeGate() {
        assertEquals(VScreenDisplayHealth.PreActionBlock.USER_STOPPED,
            VScreenDisplayHealth.preActionBlock(userStopped = true, takeover = true, generationMatches = false, rereadRequired = true, freshPage = false, isRead = false))
        assertEquals(VScreenDisplayHealth.PreActionBlock.TAKEOVER,
            VScreenDisplayHealth.preActionBlock(userStopped = false, takeover = true, generationMatches = false, rereadRequired = true, freshPage = false, isRead = false))
        assertEquals(VScreenDisplayHealth.PreActionBlock.STALE_GENERATION,
            VScreenDisplayHealth.preActionBlock(userStopped = false, takeover = false, generationMatches = false, rereadRequired = true, freshPage = false, isRead = false))
        assertEquals(VScreenDisplayHealth.PreActionBlock.REREAD,
            VScreenDisplayHealth.preActionBlock(userStopped = false, takeover = false, generationMatches = true, rereadRequired = true, freshPage = false, isRead = false))
    }

    @Test fun freshPageClearsRereadOnlyForTheGate() {
        assertEquals(VScreenDisplayHealth.PreActionBlock.NONE,
            VScreenDisplayHealth.preActionBlock(userStopped = false, takeover = false, generationMatches = true, rereadRequired = true, freshPage = true, isRead = false))
    }

    @Test fun missingFrameIsNotCalledCached() {
        assertEquals(
            "没有实际画面帧：当前不是缓存画面，无法据此判断副屏场景",
            VScreenDisplayHealth.cachedFrameNote(hasFrame = false, fresh = false, ageMs = -1),
        )
    }

    @Test fun timedOutFrameIsExplicitlyCached() {
        assertEquals(
            "取帧未收到新帧（缓存年龄 1200ms）：画面仅作诊断证据，不能证明刚刚响应",
            VScreenDisplayHealth.cachedFrameNote(hasFrame = true, fresh = false, ageMs = 1200),
        )
    }
    @Test fun readObservationMayPassRereadGate() {
        assertEquals(VScreenDisplayHealth.PreActionBlock.NONE,
            VScreenDisplayHealth.preActionBlock(false, false, true, true, false, isRead = true))
    }

    @Test fun readObservationStillHonorsStopTakeoverAndGeneration() {
        assertEquals(VScreenDisplayHealth.PreActionBlock.USER_STOPPED,
            VScreenDisplayHealth.preActionBlock(true, false, true, true, false, isRead = true))
        assertEquals(VScreenDisplayHealth.PreActionBlock.TAKEOVER,
            VScreenDisplayHealth.preActionBlock(false, true, true, true, false, isRead = true))
        assertEquals(VScreenDisplayHealth.PreActionBlock.STALE_GENERATION,
            VScreenDisplayHealth.preActionBlock(false, false, false, true, false, isRead = true))
    }
}
