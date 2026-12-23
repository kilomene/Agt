package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CadencePolicyTest {
    @Test
    fun screenOffStretchesEveryLoopHard() {
        assertEquals(5_000L, CadencePolicy.heartbeatMs(true))
        assertEquals(600_000L, CadencePolicy.heartbeatMs(false))
        assertEquals(15_000L, CadencePolicy.featurePollMs(true))
        assertEquals(1_800_000L, CadencePolicy.featurePollMs(false))
        assertEquals(30_000L, CadencePolicy.syncMs(true))
        assertEquals(600_000L, CadencePolicy.syncMs(false))
        assertEquals(30_000L, CadencePolicy.watchdogMs(true))
        assertEquals(180_000L, CadencePolicy.watchdogMs(false))
        assertEquals(60_000L, CadencePolicy.tunnelProbeMs(true))
        assertEquals(1_800_000L, CadencePolicy.tunnelProbeMs(false))
        assertEquals(15_000L, CadencePolicy.jobPollMs(true))
        assertEquals(600_000L, CadencePolicy.jobPollMs(false))
        assertEquals(5_000L, CadencePolicy.deskMonitorMs(true))
        assertEquals(180_000L, CadencePolicy.deskMonitorMs(false))
        assertEquals(5_000L, CadencePolicy.deploymentWatchMs(true))
        assertEquals(180_000L, CadencePolicy.deploymentWatchMs(false))
        assertEquals(60_000L, CadencePolicy.gitWatchMs(true))
        assertEquals(1_800_000L, CadencePolicy.gitWatchMs(false))
        assertEquals(60_000L, CadencePolicy.ramCheckMs(true))
        assertEquals(600_000L, CadencePolicy.ramCheckMs(false))
    }

    @Test
    fun firebaseCadenceIsFastLitAndAtLaunchAndSlowInTheDark() {
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(true, 100))
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(false, 0))
        assertEquals(2_000L, CadencePolicy.firebaseCycleMs(false, 4))
        assertEquals(600_000L, CadencePolicy.firebaseCycleMs(false, 5))
        assertEquals(600_000L, CadencePolicy.firebaseCycleMs(false, 100))
        assertEquals(10_000L, CadencePolicy.firebasePresenceMs(true))
        assertEquals(600_000L, CadencePolicy.firebasePresenceMs(false))
        assertEquals(3, CadencePolicy.firebaseReadsPerCycle(true, 100))
        assertEquals(3, CadencePolicy.firebaseReadsPerCycle(false, 0))
        assertEquals(2, CadencePolicy.firebaseReadsPerCycle(false, 100))
        // One dark hour of arithmetic.
        val darkMs = 60L * 60_000L
        assertEquals(6L, darkMs / CadencePolicy.firebaseCycleMs(false, 100))
        assertEquals(
            12L,
            darkMs / CadencePolicy.firebaseCycleMs(false, 100) *
                CadencePolicy.firebaseReadsPerCycle(false, 100)
        )
        assertEquals(6L, darkMs / CadencePolicy.firebasePresenceMs(false))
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
        assertEquals(300_000L, CadencePolicy.repinMs(false))
        assertTrue(CadencePolicy.repinMs(true) < CadencePolicy.syncMs(true))
        assertTrue(
            CadencePolicy.repinMs(false) < CadencePolicy.syncMs(false)
        )
        assertTrue(
            CadencePolicy.watchdogMs(false) <
                CadencePolicy.repinMs(false)
        )
    }

    @Test
    fun darkRepinSkipsOnlyWhileWatchdogPinIsFresh() {
        // Lit always repins. The repin loop is the only
        // frequent pin road while the screen stands lit.
        assertTrue(CadencePolicy.shouldRepin(true, 1_000L, 1_001L))
        // Dark with no pin proven yet repins at once.
        assertTrue(CadencePolicy.shouldRepin(false, 0L, 500_000L))
        // Dark inside one watchdog interval of the last
        // pin skips. The watchdog pins every three dark
        // minutes while the repin loop wakes every five,
        // so the pin pace is unchanged and the duplicate
        // scan wakes fall away.
        assertFalse(
            CadencePolicy.shouldRepin(false, 1_000L, 60_000L)
        )
        assertFalse(
            CadencePolicy.shouldRepin(false, 1_000L, 180_999L)
        )
        // A watchdog tick stalled past one interval hands
        // the pin back to the repin loop.
        assertTrue(
            CadencePolicy.shouldRepin(false, 1_000L, 181_000L)
        )
        assertTrue(
            CadencePolicy.shouldRepin(false, 1_000L, 900_000L)
        )
    }

    @Test
    fun shellSelfTestRetryStretchesInTheDark() {
        assertEquals(
            30_000L, CadencePolicy.shellSelfTestRetryMs(true)
        )
        assertEquals(
            300_000L, CadencePolicy.shellSelfTestRetryMs(false)
        )
        // One dark hour of a broken shell is twelve probe
        // spawns, not one hundred and twenty.
        assertEquals(
            12L,
            3_600_000L / CadencePolicy.shellSelfTestRetryMs(false)
        )
    }

    @Test
    fun alignedDelayLandsOnSharedBoundary() {
        // Minute boundary with a two second slot.
        assertEquals(
            2_000L,
            CadencePolicy.alignedDelayMs(60_000L, 60_000L, 2_000L)
        )
        assertEquals(
            59_000L,
            CadencePolicy.alignedDelayMs(63_000L, 60_000L, 2_000L)
        )
        // On the slot already waits one full interval,
        // never a zero delay spin.
        assertEquals(
            60_000L,
            CadencePolicy.alignedDelayMs(62_000L, 60_000L, 2_000L)
        )
        // Lit pace stays exact. Dark pace lands in the
        // shared cluster slot for its interval.
        assertEquals(
            600_000L,
            CadencePolicy.darkDelayMs(
                true, 600_000L, 10_000L, 123_000L
            )
        )
        assertEquals(
            487_000L,
            CadencePolicy.darkDelayMs(
                false, 600_000L, 10_000L, 123_000L
            )
        )
        // Bad inputs stay safe.
        assertEquals(0L, CadencePolicy.alignedDelayMs(1L, 0L, 5L))
        assertEquals(
            55_000L,
            CadencePolicy.alignedDelayMs(60_000L, 60_000L, -5_000L)
        )
    }

    @Test
    fun darkWakeBudgetStaysLean() {
        // Six running deployments, the measured phone shape.
        // Loop wakes only, one quiet dark hour.
        val wakes = CadencePolicy.darkWakesPerHour(6)
        assertEquals(208L, wakes)
        // The pre diet shape woke several thousand times an
        // hour across the same loops. The budget ceiling
        // keeps future cadence changes honest.
        assertTrue(wakes < 250L)
    }
}
