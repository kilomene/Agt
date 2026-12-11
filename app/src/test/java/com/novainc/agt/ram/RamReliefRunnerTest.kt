package com.novainc.agt.ram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RamReliefRunnerTest {

    private val minute = 60_000L
    private val now = 1_000_000_000L

    private fun load(
        id: String,
        unusedMinutes: Long = 60L,
        kind: LoadKind = LoadKind.DEPLOYMENT,
        state: LoadState = LoadState.RUNNING
    ) = DeploymentLoad(
        id = id,
        name = id,
        memoryBytes = 100L * 1024L * 1024L,
        lastActivityMs = now - unusedMinutes * minute,
        kind = kind,
        state = state
    )

    private class FakeExecutor : ReliefExecutor {
        val stopped = mutableListOf<String>()
        val outcomes = mutableMapOf<String, StopOutcome>()
        var throwOnStop: String? = null
        var readings = mutableListOf<Long?>()
        var cacheCalls = 0
        var bufferCalls = 0
        var gcCalls = 0
        var throwOnCache = false

        override fun stopDeployment(loadId: String): StopOutcome {
            if (loadId == throwOnStop) {
                throw IllegalStateException("stop exploded")
            }
            stopped.add(loadId)
            return outcomes[loadId] ?: StopOutcome.Stopped
        }

        override fun trimOwnCaches(): ActionOutcome {
            cacheCalls += 1
            if (throwOnCache) throw IllegalStateException("cache fault")
            return ActionOutcome(true, "caches trimmed")
        }

        override fun releaseOwnBuffers(): ActionOutcome {
            bufferCalls += 1
            return ActionOutcome(true, "buffers released")
        }

        override fun requestGc(): ActionOutcome {
            gcCalls += 1
            return ActionOutcome(true, "gc requested")
        }

        override fun measureMemoryBytes(): Long? =
            if (readings.isEmpty()) null else readings.removeAt(0)
    }

    private fun runner(
        executor: FakeExecutor,
        tracker: LoadStateTracker = LoadStateTracker(),
        logStore: ReliefLogStore? = null,
        protectedStore: ProtectedMarkStore? = null
    ) = ReliefRunner(
        RamRelieverEngine(), executor, tracker, logStore, protectedStore
    )

    @Test
    fun passShedsInPlanOrderAndRestsLoads() {
        val executor = FakeExecutor()
        val tracker = LoadStateTracker()
        val result = runner(executor, tracker).run(
            listOf(
                load("plain"),
                load("web", kind = LoadKind.BROWSER)
            ),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now)
        )
        assertEquals(listOf("web", "plain"), executor.stopped)
        assertEquals(listOf("web", "plain"), result.shedIds)
        assertEquals(LoadState.RESTING, tracker.stateOf("web"))
        assertEquals(LoadState.RESTING, tracker.stateOf("plain"))
    }

    @Test
    fun sheddingNeverDestroysTheRecord() {
        val tracker = LoadStateTracker()
        runner(FakeExecutor(), tracker).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        val record = tracker.record("app")
        assertNotNull(record)
        assertEquals("app", record?.name)
        assertEquals(LoadState.RESTING, record?.state)
        assertEquals(1, tracker.allRecords().size)
    }

    @Test
    fun measuredDiffComesOnlyFromBeforeAndAfterReadings() {
        val executor = FakeExecutor()
        executor.readings = mutableListOf(1_000L, 400L)
        val result = runner(executor).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(1_000L, result.memoryBeforeBytes)
        assertEquals(400L, result.memoryAfterBytes)
        assertEquals(600L, result.measuredDiffBytes)
        val summary = result.entries.last()
        assertEquals(ReliefAction.PASS_SUMMARY, summary.action)
        assertEquals(600L, summary.measuredDiffBytes)
    }

    @Test
    fun missingReadingMeansNoClaimedDiff() {
        val executor = FakeExecutor()
        executor.readings = mutableListOf(1_000L, null)
        val result = runner(executor).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("app"), result.shedIds)
        assertNull(result.measuredDiffBytes)
    }

    @Test
    fun negativeDiffIsReportedHonestly() {
        val executor = FakeExecutor()
        executor.readings = mutableListOf(400L, 900L)
        val result = runner(executor).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(0L - 500L, result.measuredDiffBytes)
    }

    @Test
    fun refusedAndFailedStopsLandInNamedStates() {
        val executor = FakeExecutor()
        executor.outcomes["busy"] =
            StopOutcome.Refused("job still running")
        executor.outcomes["stuck"] =
            StopOutcome.Failed("signal not delivered")
        val tracker = LoadStateTracker()
        val result = runner(executor, tracker).run(
            listOf(load("busy"), load("stuck"), load("fine")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("fine"), result.shedIds)
        assertEquals(listOf("busy"), result.refusedIds)
        assertEquals(listOf("stuck"), result.failedIds)
        assertEquals(LoadState.SHED_REFUSED, tracker.stateOf("busy"))
        assertEquals(LoadState.SHED_FAILED, tracker.stateOf("stuck"))
        val refusedEntry = result.entries.first {
            it.action == ReliefAction.SHED_REFUSED
        }
        assertEquals("job still running", refusedEntry.detail)
        assertEquals(60L * minute, refusedEntry.unusedMs)
    }

    @Test
    fun executorThrowingOnStopFailsThatLoadOnly() {
        val executor = FakeExecutor()
        executor.throwOnStop = "boom"
        val tracker = LoadStateTracker()
        val result = runner(executor, tracker).run(
            listOf(load("boom"), load("fine")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("boom"), result.failedIds)
        assertEquals(listOf("fine"), result.shedIds)
        assertEquals(LoadState.SHED_FAILED, tracker.stateOf("boom"))
        assertTrue(
            result.entries.any {
                it.action == ReliefAction.SHED_FAILED &&
                    it.detail.contains("IllegalStateException")
            }
        )
    }

    @Test
    fun requestArrivingMidPassCancelsThatLoadOnly() {
        val executor = FakeExecutor()
        val tracker = LoadStateTracker()
        val result = runner(executor, tracker).run(
            listOf(load("first"), load("second")),
            ReliefRequest(ReliefTrigger.MANUAL, now),
            guard = ShedGuard { id ->
                if (id == "second") {
                    GuardDecision.CANCEL_REQUEST_ARRIVED
                } else {
                    GuardDecision.ALLOW
                }
            }
        )
        assertEquals(listOf("first"), result.shedIds)
        assertEquals(listOf("second"), result.cancelledIds)
        assertEquals(LoadState.RUNNING, tracker.stateOf("second"))
        assertTrue(
            result.entries.any {
                it.action == ReliefAction.SHED_CANCELLED_REQUEST &&
                    it.loadId == "second"
            }
        )
    }

    @Test
    fun protectedMarkingMidPassCancelsThatLoad() {
        val executor = FakeExecutor()
        val tracker = LoadStateTracker()
        val store = InMemoryProtectedMarkStore()
        val result = runner(
            executor, tracker, protectedStore = store
        ).run(
            listOf(load("first"), load("second")),
            ReliefRequest(ReliefTrigger.MANUAL, now),
            guard = ShedGuard { id ->
                // The owner protects the second load while the
                // pass is between candidates.
                if (id == "first") store.setProtected("second", true)
                GuardDecision.ALLOW
            }
        )
        assertEquals(listOf("first"), result.shedIds)
        assertEquals(listOf("second"), result.cancelledIds)
        assertEquals(LoadState.RUNNING, tracker.stateOf("second"))
        assertTrue(
            result.entries.any {
                it.action == ReliefAction.SHED_CANCELLED_PROTECTED &&
                    it.loadId == "second"
            }
        )
    }

    @Test
    fun trackerProtectedMarkingMidPassAlsoCancels() {
        val tracker = LoadStateTracker()
        val result = runner(FakeExecutor(), tracker).run(
            listOf(load("first"), load("second")),
            ReliefRequest(ReliefTrigger.MANUAL, now),
            guard = ShedGuard { id ->
                if (id == "first") tracker.setProtected("second", true)
                GuardDecision.ALLOW
            }
        )
        assertEquals(listOf("second"), result.cancelledIds)
        assertTrue(tracker.isProtected("second"))
    }

    @Test
    fun brokenGuardSparesTheLoad() {
        val result = runner(FakeExecutor()).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now),
            guard = ShedGuard { throw RuntimeException("guard fault") }
        )
        assertTrue(result.shedIds.isEmpty())
        assertEquals(listOf("app"), result.cancelledIds)
    }

    @Test
    fun wakeOnDemandMovesRestingToWakingToRunning() {
        val tracker = LoadStateTracker()
        tracker.register(load("app", state = LoadState.RESTING))
        assertEquals(WakeDecision.START_NOW, tracker.wake("app"))
        assertEquals(LoadState.WAKING, tracker.stateOf("app"))
        assertEquals(WakeDecision.ALREADY_WAKING, tracker.wake("app"))
        assertEquals(
            LoadState.RUNNING, tracker.completeWake("app", true)
        )
        assertEquals(WakeDecision.ALREADY_RUNNING, tracker.wake("app"))
    }

    @Test
    fun failedWakeReturnsToRestingWithRecordIntact() {
        val tracker = LoadStateTracker()
        tracker.register(load("app", state = LoadState.RESTING))
        tracker.wake("app")
        assertEquals(
            LoadState.RESTING, tracker.completeWake("app", false)
        )
        assertNotNull(tracker.record("app"))
        assertEquals(WakeDecision.START_NOW, tracker.wake("app"))
    }

    @Test
    fun wakeOfUnknownLoadIsNamed() {
        val tracker = LoadStateTracker()
        assertEquals(WakeDecision.UNKNOWN_LOAD, tracker.wake("ghost"))
        assertEquals(
            WakeDecision.UNKNOWN_LOAD, tracker.noteRequest("ghost", now)
        )
        assertNull(tracker.completeWake("ghost", true))
        assertNull(tracker.stateOf("ghost"))
    }

    @Test
    fun requestMidShedQueuesWakeBehindTheShed() {
        val tracker = LoadStateTracker()
        tracker.register(load("app"))
        assertTrue(tracker.beginShed("app"))
        assertEquals(
            WakeDecision.QUEUED_AFTER_SHED,
            tracker.noteRequest("app", now)
        )
        assertTrue(tracker.hasPendingWake("app"))
        assertEquals(
            LoadState.WAKING,
            tracker.finishShed("app", StopOutcome.Stopped)
        )
        assertFalse(tracker.hasPendingWake("app"))
        assertEquals(
            LoadState.RUNNING, tracker.completeWake("app", true)
        )
    }

    @Test
    fun queuedWakeSurfacesInThePassResult() {
        val tracker = LoadStateTracker()
        val executor = object : ReliefExecutor {
            override fun stopDeployment(loadId: String): StopOutcome {
                // A request lands while the stop is running.
                tracker.noteRequest(loadId, now)
                return StopOutcome.Stopped
            }
            override fun trimOwnCaches() =
                ActionOutcome(true, "trimmed")
            override fun releaseOwnBuffers() =
                ActionOutcome(true, "released")
            override fun requestGc() = ActionOutcome(true, "asked")
            override fun measureMemoryBytes(): Long? = null
        }
        val result = ReliefRunner(
            RamRelieverEngine(), executor, tracker
        ).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("app"), result.shedIds)
        assertEquals(listOf("app"), result.wakeQueuedIds)
        assertEquals(LoadState.WAKING, tracker.stateOf("app"))
        assertTrue(
            result.entries.any { it.action == ReliefAction.WAKE_QUEUED }
        )
    }

    @Test
    fun wakeAfterFailedStopReportsAlreadyRunning() {
        val tracker = LoadStateTracker()
        tracker.register(load("app"))
        tracker.beginShed("app")
        tracker.finishShed("app", StopOutcome.Failed("nope"))
        assertEquals(LoadState.SHED_FAILED, tracker.stateOf("app"))
        assertEquals(WakeDecision.ALREADY_RUNNING, tracker.wake("app"))
        assertEquals(LoadState.RUNNING, tracker.stateOf("app"))
    }

    @Test
    fun protectedMarkingDuringShedIsRemembered() {
        val tracker = LoadStateTracker()
        tracker.register(load("app"))
        tracker.beginShed("app")
        tracker.setProtected("app", true)
        assertTrue(tracker.isProtected("app"))
        tracker.finishShed("app", StopOutcome.Stopped)
        assertEquals(LoadState.RESTING, tracker.stateOf("app"))
        assertTrue(tracker.record("app")?.protectedByOwner == true)
        // The next pass leaves it alone even after it wakes.
        tracker.wake("app")
        tracker.completeWake("app", true)
        val plan = RamRelieverEngine().plan(
            tracker.allRecords(),
            ReliefRequest(ReliefTrigger.MANUAL, now),
            tracker.protectedIds()
        )
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun ownMemoryActionsRunPerPlanAndFaultsAreNamed() {
        val executor = FakeExecutor()
        executor.throwOnCache = true
        val result = runner(executor).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(1, executor.cacheCalls)
        assertEquals(1, executor.bufferCalls)
        assertEquals(1, executor.gcCalls)
        val cacheEntry = result.entries.first {
            it.action == ReliefAction.TRIM_CACHES
        }
        assertTrue(cacheEntry.detail.startsWith("failed:"))
        assertEquals(listOf("app"), result.shedIds)
    }

    @Test
    fun periodicPassSkipsOwnMemoryWork() {
        val executor = FakeExecutor()
        runner(executor).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now)
        )
        assertEquals(0, executor.cacheCalls)
        assertEquals(0, executor.gcCalls)
    }

    @Test
    fun blockedPassStopsNothingAndLogsTheReason() {
        val executor = FakeExecutor()
        val log = InMemoryReliefLogStore()
        val engine = RamRelieverEngine(
            RamReliefSettings(autoEnabled = false)
        )
        val result = ReliefRunner(
            engine, executor, LoadStateTracker(), log
        ).run(
            listOf(load("app")),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now)
        )
        assertTrue(executor.stopped.isEmpty())
        assertEquals(SkipReason.AUTO_DISABLED, result.plan.blockedReason)
        assertTrue(
            result.entries.last().detail.contains("AUTO_DISABLED")
        )
        assertEquals(result.entries, log.entries())
    }

    @Test
    fun storedProtectedMarksFeedThePlan() {
        val store = InMemoryProtectedMarkStore(setOf("kept"))
        val result = runner(
            FakeExecutor(), protectedStore = store
        ).run(
            listOf(load("kept"), load("free")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("free"), result.shedIds)
    }

    @Test
    fun noteRequestRefreshesActivityStamp() {
        val tracker = LoadStateTracker()
        tracker.register(load("app", unusedMinutes = 90))
        tracker.noteRequest("app", now)
        assertEquals(now, tracker.record("app")?.lastActivityMs)
        val plan = RamRelieverEngine().plan(
            tracker.allRecords(),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now)
        )
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun beginShedRefusesLoadsThatAreNotUp() {
        val tracker = LoadStateTracker()
        tracker.register(load("resting", state = LoadState.RESTING))
        assertFalse(tracker.beginShed("resting"))
        assertFalse(tracker.beginShed("ghost"))
        tracker.register(load("up"))
        assertTrue(tracker.beginShed("up"))
        assertFalse(tracker.beginShed("up"))
    }
}
