package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Desired state heartbeat proof. Socket free. */
class WatchdogReconcilerTest {

    private fun load(
        name: String = "xfce phoenix",
        status: String = "running",
        desiredRunning: Boolean = true,
        autoRestart: Boolean = true,
        running: Boolean = false,
        watcherActive: Boolean = false,
        protectedByOwner: Boolean = true,
        heavy: Boolean = true,
        screenOn: Boolean = false,
        charging: Boolean = false,
        batteryGuard: Boolean = false,
        batteryGuardHolds: Boolean = false,
        fastExits: Int = 0,
        ownerAdmitted: Boolean = true,
        deleted: Boolean = false
    ) = WatchdogLoad(
        id = name, name = name, status = status,
        desiredRunning = desiredRunning,
        autoRestart = autoRestart, deleted = deleted,
        ownerAdmitted = ownerAdmitted,
        protectedByOwner = protectedByOwner, heavy = heavy,
        running = running, watcherActive = watcherActive,
        fastExits = fastExits, batteryGuard = batteryGuard,
        batteryGuardHolds = batteryGuardHolds,
        screenOn = screenOn, charging = charging
    )

    @Test
    fun watcherMissedDeathHealsAfterGrace() {
        val r = WatchdogReconciler()
        val dead = load(watcherActive = true)
        assertEquals(
            WatchdogDecision.WAIT_WATCHER,
            r.tick(listOf(dead), 1_000).single().decision
        )
        val verdict = r.tick(listOf(dead), 60_000).single()
        assertEquals(WatchdogDecision.HEAL, verdict.decision)
        assertTrue(verdict.reason.contains("missed"))
    }

    @Test
    fun noWatcherHealsAtOnceEvenInTheDarkWhenProtected() {
        val r = WatchdogReconciler()
        val verdict = r.tick(listOf(load()), 1_000).single()
        assertEquals(WatchdogDecision.HEAL, verdict.decision)
        assertEquals(1, r.state.desiredCount)
        assertEquals(0, r.state.runningCount)
        assertEquals(listOf("xfce phoenix"), r.state.missingNames)
    }

    @Test
    fun deliberateStopAndRestingAndAutoRestartOffAreRespected() {
        val r = WatchdogReconciler()
        val verdicts = r.tick(
            listOf(
                load(
                    name = "stopped one", status = "stopped",
                    desiredRunning = false
                ),
                load(
                    name = "resting one", status = "stopped",
                    desiredRunning = false
                ),
                load(name = "manual one", autoRestart = false),
                load(name = "revoked one", ownerAdmitted = false),
                load(name = "deleted one", deleted = true)
            ),
            1_000
        )
        assertTrue(
            verdicts.all {
                it.decision == WatchdogDecision.NOT_DESIRED
            }
        )
        assertEquals(0, r.state.desiredCount)
    }

    @Test
    fun failedStartWithStoppedStatusStillHeals() {
        // The 2026-12-21 field failure: a start that failed
        // after its internal stop left status stopped, and
        // status alone read as a deliberate stop forever.
        // Desire stands apart now, so this heals.
        val r = WatchdogReconciler()
        val verdict = r.tick(
            listOf(
                load(
                    name = "novabase", status = "stopped",
                    desiredRunning = true, heavy = false,
                    protectedByOwner = false
                )
            ),
            1_000
        ).single()
        assertEquals(WatchdogDecision.HEAL, verdict.decision)
        assertEquals(1, r.state.desiredCount)
    }

    @Test
    fun childKillRevivesAndIntentionalStopStaysStopped() {
        val r = WatchdogReconciler()
        val alive = load(
            name = "api", heavy = false, protectedByOwner = false,
            running = true, watcherActive = true
        )
        assertEquals(
            WatchdogDecision.RUNNING,
            r.tick(listOf(alive), 1_000).single().decision
        )
        // Child killed, watcher still standing: grace first,
        // then the reconciler heals what the watcher missed.
        val killed = load(
            name = "api", heavy = false, protectedByOwner = false,
            running = false, watcherActive = true
        )
        assertEquals(
            WatchdogDecision.WAIT_WATCHER,
            r.tick(listOf(killed), 2_000).single().decision
        )
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(killed), 60_000).single().decision
        )
        // Intentional stop clears desire and stays stopped
        // across every later tick.
        val stopped = load(
            name = "api", status = "stopped",
            desiredRunning = false, heavy = false,
            protectedByOwner = false
        )
        for (now in listOf(61_000L, 200_000L, 900_000L)) {
            assertEquals(
                WatchdogDecision.NOT_DESIRED,
                r.tick(listOf(stopped), now).single().decision
            )
        }
    }

    @Test
    fun heavySessionalWaitsDarkAndHealsLitOrProtected() {
        val r = WatchdogReconciler()
        val dark = load(protectedByOwner = false)
        assertEquals(
            WatchdogDecision.HELD_HEAVY_DARK,
            r.tick(listOf(dark), 1_000).single().decision
        )
        val lit = load(protectedByOwner = false, screenOn = true)
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(lit), 2_000).single().decision
        )
        val protectedDark = load(protectedByOwner = true)
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(protectedDark), 3_000).single().decision
        )
    }

    @Test
    fun batteryGuardAndHeavyDarkHoldPlainly() {
        val r = WatchdogReconciler()
        val verdicts = r.tick(
            listOf(
                load(
                    name = "guarded", batteryGuard = true,
                    batteryGuardHolds = true
                ),
                load(name = "heavy", protectedByOwner = false)
            ),
            1_000
        )
        assertEquals(
            WatchdogDecision.HELD_BATTERY, verdicts[0].decision
        )
        assertEquals(
            WatchdogDecision.HELD_HEAVY_DARK, verdicts[1].decision
        )
        assertEquals(2, r.state.heldNames.size)
    }

    @Test
    fun healBackoffAndCrashLoopHold() {
        val r = WatchdogReconciler()
        val crashy = load(fastExits = 3)
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(crashy), 1_000).single().decision
        )
        r.noteHealOutcome(crashy, started = false, nowMs = 1_000)
        assertEquals(
            WatchdogDecision.HELD_CRASH_LOOP,
            r.tick(listOf(crashy), 40_000).single().decision
        )
        val plain = load(name = "plain")
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(plain), 1_000).single().decision
        )
        r.noteHealOutcome(plain, started = true, nowMs = 1_000)
        assertEquals("plain", r.state.lastHealName)
        assertEquals(
            WatchdogDecision.HELD_BACKOFF,
            r.tick(listOf(plain), 10_000).single().decision
        )
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(plain), 40_000).single().decision
        )
    }

    @Test
    fun deliberateStopClearsHealBackoffAndCrashHold() {
        val r = WatchdogReconciler()
        val crashy = load(name = "api", fastExits = 3, heavy = false)
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(crashy), 1_000).single().decision
        )
        r.noteHealOutcome(crashy, started = false, nowMs = 1_000)
        assertEquals(
            WatchdogDecision.HELD_CRASH_LOOP,
            r.tick(listOf(crashy), 2_000).single().decision
        )
        val stopped = load(
            name = "api", status = "stopped",
            desiredRunning = false, fastExits = 3, heavy = false
        )
        assertEquals(
            WatchdogDecision.NOT_DESIRED,
            r.tick(listOf(stopped), 3_000).single().decision
        )
        // A fresh manual start that fails heals at once,
        // never inside the old crash hold.
        assertEquals(
            WatchdogDecision.HEAL,
            r.tick(listOf(crashy), 4_000).single().decision
        )
    }

    @Test
    fun desiredFalseWithRunningStatusIsNotDesired() {
        val r = WatchdogReconciler()
        val verdict = r.tick(
            listOf(load(status = "running", desiredRunning = false)),
            1_000
        ).single()
        assertEquals(WatchdogDecision.NOT_DESIRED, verdict.decision)
    }

    @Test
    fun runningResetsAndHealBudgetBounds() {
        val r = WatchdogReconciler()
        val loads = (1..6).map { load(name = "phone load " + it) }
        val verdicts = r.tick(loads, 1_000)
        assertEquals(
            3, verdicts.count {
                it.decision == WatchdogDecision.HEAL
            }
        )
        val up = load(running = true, watcherActive = true)
        assertEquals(
            WatchdogDecision.RUNNING,
            r.tick(listOf(up), 2_000).single().decision
        )
        assertEquals(1, r.state.runningCount)
        assertTrue(r.state.missingNames.isEmpty())
    }
}
