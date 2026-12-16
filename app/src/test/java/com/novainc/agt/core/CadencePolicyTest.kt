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
    fun firebaseCadenceIsFastLitAndAtLaunchAndSlowInTheDark() {
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(true, 100))
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(false, 0))
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(false, 4))
        assertEquals(30_000L, CadencePolicy.firebaseCycleMs(false, 5))
        assertEquals(30_000L, CadencePolicy.firebaseCycleMs(false, 100))
        assertEquals(10_000L, CadencePolicy.firebasePresenceMs(true))
        assertEquals(60_000L, CadencePolicy.firebasePresenceMs(false))
        assertEquals(3, CadencePolicy.firebaseReadsPerCycle(true, 100))
        assertEquals(3, CadencePolicy.firebaseReadsPerCycle(false, 0))
        assertEquals(1, CadencePolicy.firebaseReadsPerCycle(false, 100))
        // Twenty five dark minutes of arithmetic.
        val darkMs = 25L * 60_000L
        assertEquals(750L, darkMs / 2_000L)
        assertEquals(2_250L, darkMs / 2_000L * 3L)
        assertEquals(50L, darkMs / CadencePolicy.firebaseCycleMs(false, 100))
        assertEquals(
            50L,
            darkMs / CadencePolicy.firebaseCycleMs(false, 100) *
                CadencePolicy.firebaseReadsPerCycle(false, 100)
        )
        assertEquals(25L, darkMs / CadencePolicy.firebasePresenceMs(false))
        assertEquals(60_000L, CadencePolicy.dashboardPollMs(false, 3_000L))
        assertEquals(3_000L, CadencePolicy.dashboardPollMs(true, 3_000L))
    }

    @Test
    fun instrumentsRefreshRarelyInTheDark() {
        assertTrue(CadencePolicy.refreshInstruments(true, 1))
        assertFalse(CadencePolicy.refreshInstruments(false, 1))
        assertFalse(CadencePolicy.refreshInstruments(false, 9))
        assertTrue(CadencePolicy.refreshInstruments(false, 10))
    }

    @Test
    fun repinGuardRunsShortAgainstScoreRewrite() {
        assertEquals(5_000L, CadencePolicy.repinMs(true))
        assertEquals(15_000L, CadencePolicy.repinMs(false))
        // Always far inside the sync cadence the watchdog
        // tick rides, or Android wins the rewrite race.
        assertTrue(CadencePolicy.repinMs(true) < CadencePolicy.syncMs(true))
        assertTrue(
            CadencePolicy.repinMs(false) < CadencePolicy.syncMs(false)
        )
    }
}
