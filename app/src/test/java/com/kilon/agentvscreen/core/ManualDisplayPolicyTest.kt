package com.kilon.agentvscreen.core

import org.junit.Assert.*
import org.junit.Test

class ManualDisplayPolicyTest {
    @Test fun fifoDedupExpiryCancelAndGeneration() {
        var now=0L
        val q=DisplayRelay { now }
        q.sync(1,2,false);q.request("B","first");q.request("B","duplicate");q.request("C","third")
        assertEquals(2,q.count());q.eta(10,"later");now=11000;q.sync(1,2,false)
        assertNull(q.reserved());q.sync(1,2,true);assertEquals("B",q.reserved())
        now+=45001;q.sync(1,2,true);assertEquals("C",q.reserved());q.cancel("C");assertNull(q.reserved())
        q.request("B","");q.sync(1,3,true);assertEquals(0,q.count())
        q.request("B","");now+=900001;q.sync(1,3,false);assertEquals(0,q.count())
    }
    @Test fun onlyQuietCurrentOwnerCanOffer() {
        assertTrue(ManualDisplayPolicy.canOffer(true,false,false,false,false,true))
        assertFalse(ManualDisplayPolicy.canOffer(false,false,false,false,false,true))
        assertFalse(ManualDisplayPolicy.canOffer(true,true,false,false,false,true))
        assertFalse(ManualDisplayPolicy.canOffer(true,false,true,false,false,true))
        assertFalse(ManualDisplayPolicy.canOffer(true,false,false,true,false,true))
        assertFalse(ManualDisplayPolicy.canOffer(true,false,false,false,true,true))
        assertFalse(ManualDisplayPolicy.canOffer(true,false,false,false,false,false))
    }
    @Test fun disconnectedDoesNotCreateOrEnableService() {
        assertEquals(ManualDisplayPolicy.Decision.SERVICE_OFF,ManualDisplayPolicy.open(false,true,false))
        assertEquals(ManualDisplayPolicy.Decision.NOT_CONNECTED,ManualDisplayPolicy.open(true,false,false))
    }
    @Test fun existingDisplayIsReusedNotReassignedOrRecreated() {
        assertEquals(ManualDisplayPolicy.Decision.REUSE,ManualDisplayPolicy.open(true,true,true))
        assertTrue(ManualDisplayPolicy.showExisting(true,false))
    }
    @Test fun noDisplayCanBeCreatedWithoutAnyAiTask() {
        assertEquals(ManualDisplayPolicy.Decision.CREATE,ManualDisplayPolicy.open(true,true,false))
    }
    @Test fun manualManagementRequiresItsCurrentGeneration() {
        assertTrue(ManualDisplayPolicy.mayManage(true,true,false,false))
        assertFalse(ManualDisplayPolicy.mayManage(true,false,false,false))
    }
    @Test fun agentDisplayCannotBeClosedOrChangedByManualManager() {
        assertFalse(ManualDisplayPolicy.mayManage(false,true,false,false))
        assertFalse(ManualDisplayPolicy.mayManage(true,true,true,false))
    }
    @Test fun takeoverCannotBeStolen() { assertFalse(ManualDisplayPolicy.mayManage(true,true,false,true)) }
    @Test fun changedOrReleasedScreenCannotBeReportedAsShown() {
        assertFalse(ManualDisplayPolicy.showExisting(false,false));assertFalse(ManualDisplayPolicy.showExisting(true,true))
    }
}
