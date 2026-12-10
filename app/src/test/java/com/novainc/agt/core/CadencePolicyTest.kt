package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CadencePolicyTest {
    @Test
    fun screenOffStretchesEveryLoop() {
        assertEquals(5_000L, CadencePolicy.heartbeatMs(true))
        assertEquals(30_000L, CadencePolicy.heartbeatMs(false))
        assertEquals(15_000L, CadencePolicy.featurePollMs(true))
        assertEquals(120_000L, CadencePolicy.featurePollMs(false))
        assertEquals(30_000L, CadencePolicy.syncMs(true))
        assertEquals(120_000L, CadencePolicy.syncMs(false))
        assertEquals(30_000L, CadencePolicy.tunnelProbeMs(true))
        assertEquals(120_000L, CadencePolicy.tunnelProbeMs(false))
    }

    @Test
    fun instrumentsRefreshRarelyInTheDark() {
        assertTrue(CadencePolicy.refreshInstruments(true, 1))
        assertFalse(CadencePolicy.refreshInstruments(false, 1))
        assertFalse(CadencePolicy.refreshInstruments(false, 9))
        assertTrue(CadencePolicy.refreshInstruments(false, 10))
    }
}
