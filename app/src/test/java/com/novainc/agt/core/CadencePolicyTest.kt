package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CadencePolicyTest {
    @Test
    fun screenOffStretchesEveryLoopHard() {
        assertEquals(5_000L, CadencePolicy.heartbeatMs(true))
        assertEquals(120_000L, CadencePolicy.heartbeatMs(false))
        assertEquals(15_000L, CadencePolicy.featurePollMs(true))
        assertEquals(600_000L, CadencePolicy.featurePollMs(false))
        assertEquals(30_000L, CadencePolicy.syncMs(true))
        assertEquals(300_000L, CadencePolicy.syncMs(false))
        assertEquals(30_000L, CadencePolicy.watchdogMs(true))
        assertEquals(120_000L, CadencePolicy.watchdogMs(false))
        assertEquals(30_000L, CadencePolicy.tunnelProbeMs(true))
        assertEquals(600_000L, CadencePolicy.tunnelProbeMs(false))
        assertEquals(15_000L, CadencePolicy.jobPollMs(true))
        assertEquals(120_000L, CadencePolicy.jobPollMs(false))
        assertEquals(5_000L, CadencePolicy.deskMonitorMs(true))
        assertEquals(30_000L, CadencePolicy.deskMonitorMs(false))
        assertEquals(5_000L, CadencePolicy.deploymentWatchMs(true))
        assertEquals(30_000L, CadencePolicy.deploymentWatchMs(false))
        assertEquals(60_000L, CadencePolicy.gitWatchMs(true))
        assertEquals(600_000L, CadencePolicy.gitWatchMs(false))
        assertEquals(60_000L, CadencePolicy.ramCheckMs(true))
        assertEquals(300_000L, CadencePolicy.ramCheckMs(false))
    }

    @Test
    fun firebaseCadenceIsFastLitAndAtLaunchAndSlowInTheDark() {
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(true, 100))
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(false, 0))
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(false, 4))
        assertEquals(120_000L, CadencePolicy.firebaseCycleMs(false, 5))
        assertEquals(120_000L, CadencePolicy.firebaseCycleMs(false, 100))
        assertEquals(10_000L, CadencePolicy.firebasePresenceMs(true))
        assertEquals(300_000L, CadencePolicy.firebasePresenceMs(false))
        assertEquals(3, CadencePolicy.firebaseReadsPerCycle(true, 100))
        assertEquals(3, CadencePolicy.firebaseReadsPerCycle(false, 0))
        assertEquals(1, CadencePolicy.firebaseReadsPerCycle(false, 100))
        // One dark hour of arithmetic.
        val darkMs = 60L * 60_000L
        assertEquals(30L, darkMs / CadencePolicy.firebaseCycleMs(false, 100))
        assertEquals(
            30L,
            darkMs / CadencePolicy.firebaseCycleMs(false, 100) *
                CadencePolicy.firebaseReadsPerCycle(false, 100)
        )
        assertEquals(12L, darkMs / CadencePolicy.firebasePresenceMs(false))
        assertEquals(60_000L, CadencePolicy.dashboardPollMs(false, 3_000L))
        assertEquals(3_000L, CadencePolicy.dashboardPollMs(true, 3_000L))
    }

    @Test
    fun instrumentsNeverRefreshOnDarkHeartbeat() {
        assertTrue(CadencePolicy.refreshInstruments(true, 1))
        assertFalse(CadencePolicy.refreshInstruments(false, 1))
        assertFalse(CadencePolicy.refreshInstruments(false, 10))
        assertFalse(CadencePolicy.refreshInstruments(false, 100))
    }

    @Test
    fun repinGuardStretchesInTheDark() {
        assertEquals(5_000L, CadencePolicy.repinMs(true))
        assertEquals(120_000L, CadencePolicy.repinMs(false))
        assertTrue(CadencePolicy.repinMs(true) < CadencePolicy.syncMs(true))
        assertTrue(
            CadencePolicy.repinMs(false) < CadencePolicy.syncMs(false)
        )
    }

    @Test
    fun darkWakeBudgetStaysLean() {
        // Six running deployments, the measured phone shape.
        // Loop wakes only, one quiet dark hour.
        val wakes = CadencePolicy.darkWakesPerHour(6)
        assertEquals(1_032L, wakes)
        // The pre diet shape woke several thousand times an
        // hour across the same loops. The budget ceiling
        // keeps future cadence changes honest.
        assertTrue(wakes < 1_100L)
    }
}
