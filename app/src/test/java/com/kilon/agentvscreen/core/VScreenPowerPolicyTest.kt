package com.kilon.agentvscreen.core

import org.junit.Assert.*
import org.junit.Test

class VScreenPowerPolicyTest {
    @Test fun requestedGroupIsNotProof() {
        val o = org.json.JSONObject().put("flags_pass", true)
        GroupEvidence(0,0,123).appendTo(o)
        assertTrue(o.getBoolean("flags_pass"));assertFalse(o.getBoolean("independent_display_group"))
        assertFalse(o.getBoolean("strict_background_ready"));assertTrue(o.isNull("runs_when_locked"))
    }
    @Test fun unknownDoesNotAuthorize() {
        for (g in listOf(GroupEvidence(),GroupEvidence(2,-1),GroupEvidence(0,3),GroupEvidence(3,3))) assertFalse(g.isolated)
    }
    @Test fun distinctGroupIsNotPowerOrRuntimeProof() {
        val o = org.json.JSONObject(); GroupEvidence(4,0).appendTo(o)
        assertTrue(o.getBoolean("independent_display_group"));assertTrue(o.isNull("actual_power_group"))
        assertTrue(o.isNull("own_power_group"));assertFalse(o.getBoolean("runtime_verified"))
    }
    @Test fun rejectsDefaultDisplay() {
        assertFalse(VScreenPowerPolicy.evaluate(36, 0, 1 shl 11, 0).allowed)
    }
    @Test fun rejectsUnownedDisplay() {
        assertFalse(VScreenPowerPolicy.evaluate(36, 22, 1 shl 11, 21).allowed)
    }
    @Test fun rejectsMissingOwnGroup() {
        assertFalse(VScreenPowerPolicy.evaluate(36, 22, 0, 22).allowed)
    }
    @Test fun rejectsOldApi() {
        assertFalse(VScreenPowerPolicy.evaluate(32, 22, 1 shl 11, 22).allowed)
    }
    @Test fun permitsOnlyOwnedNonDefaultOwnGroup() {
        val d = VScreenPowerPolicy.evaluate(36, 22, 1 shl 11, 22)
        assertTrue(d.allowed)
        assertTrue(d.reason.contains("userActivity"))
    }
}
