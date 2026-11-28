package com.kilon.agentvscreen.api

import org.junit.Assert.*
import org.junit.Test

class PortSettingsPolicyTest {
    @Test fun acceptsOnlyAllowedIntegerPorts() {
        assertEquals(1024, PortSettingsPolicy.parse("1024"))
        assertEquals(65535, PortSettingsPolicy.parse("65535"))
        assertEquals(18767, PortSettingsPolicy.parse(" 18767 "))
        assertEquals(18766, PortSettingsPolicy.requireValid(18766))
    }
    @Test fun rejectsInvalidInputWithoutSilentClamping() {
        for (value in listOf("", " ", "0", "1023", "65536", "-1", "+18767", "18.7", "1e4", "999999999999999999", "１８７６７")) {
            assertNull(value, PortSettingsPolicy.parse(value))
        }
        for (value in listOf(0, 1023, 65536)) {
            try { PortSettingsPolicy.requireValid(value); fail("invalid port accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun stoppedServiceOnlySavesAndSamePortNeverRestarts() {
        assertEquals(PortSettingsPolicy.Change.UNCHANGED, PortSettingsPolicy.change(18766,18766,true,true,true,false))
        assertEquals(PortSettingsPolicy.Change.SAVE_ONLY, PortSettingsPolicy.change(18766,18767,false,true,true,false))
        assertEquals(PortSettingsPolicy.Change.SAVE_ONLY, PortSettingsPolicy.change(18766,18767,true,false,true,false))
        assertEquals(PortSettingsPolicy.Change.SAVE_ONLY, PortSettingsPolicy.change(18766,18767,true,true,false,false))
    }
    @Test fun localRestartAndBuiltinStopFirstAreDistinct() {
        assertEquals(PortSettingsPolicy.Change.RESTART_LOCAL, PortSettingsPolicy.change(18766,18767,true,true,true,false))
        assertEquals(PortSettingsPolicy.Change.STOP_BUILTIN_FIRST, PortSettingsPolicy.change(18766,18767,true,true,true,true))
        assertEquals(PortSettingsPolicy.Change.SAVE_ONLY, PortSettingsPolicy.change(18766,18767,false,false,false,true))
    }
    @Test fun supersededListenerCannotPublishItsSocket() {
        val generation = ListenerGeneration()
        val old = generation.invalidate()
        val fresh = generation.invalidate()
        assertFalse(generation.isCurrent(old))
        assertTrue(generation.isCurrent(fresh))
        generation.invalidate()
        assertFalse(generation.isCurrent(fresh))
    }
}
