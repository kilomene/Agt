package com.novainc.agt.ram

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RamGuardrailsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val minute = 60_000L
    private val now = 1_000_000_000L

    private fun load(
        id: String,
        unusedMinutes: Long = 60L,
        name: String = id,
        coreLeg: CoreLeg? = null,
        state: LoadState = LoadState.RUNNING
    ) = DeploymentLoad(
        id = id,
        name = name,
        memoryBytes = 100L * 1024L * 1024L,
        lastActivityMs = now - unusedMinutes * minute,
        state = state,
        coreLeg = coreLeg
    )

    private class FakeExecutor(
        val events: MutableList<String> = mutableListOf()
    ) : ReliefExecutor {
        val stopped = mutableListOf<String>()
        var cacheCalls = 0

        override fun stopDeployment(loadId: String): StopOutcome {
            events.add("stop $loadId")
            stopped.add(loadId)
            return StopOutcome.Stopped
        }

        override fun trimOwnCaches(): ActionOutcome {
            cacheCalls += 1
            events.add("trim caches")
            return ActionOutcome(true, "caches trimmed")
        }

        override fun releaseOwnBuffers(): ActionOutcome =
            ActionOutcome(true, "buffers released")

        override fun requestGc(): ActionOutcome =
            ActionOutcome(true, "gc requested")

        override fun measureMemoryBytes(): Long? = null
    }

    private class FakeHealth(
        val events: MutableList<String> = mutableListOf(),
        snapshots: List<CoreHealthSnapshot>
    ) : CoreHealthProvider {
        private val queue = snapshots.toMutableList()
        var calls = 0

        override fun snapshot(): CoreHealthSnapshot {
            calls += 1
            events.add("health")
            return if (queue.size > 1) {
                queue.removeAt(0)
            } else {
                queue.first()
            }
        }
    }

    private class FakeProbe(
        val events: MutableList<String> = mutableListOf(),
        samples: List<PressureSample?>
    ) : PressureProbe {
        private val queue = samples.toMutableList()
        var calls = 0

        override fun sample(): PressureSample? {
            calls += 1
            events.add("pressure")
            return if (queue.isEmpty()) null else queue.removeAt(0)
        }
    }

    private fun healthy() = CoreHealthSnapshot.healthy()

    private fun runner(
        executor: FakeExecutor,
        health: CoreHealthProvider? = null,
        probe: PressureProbe? = null,
        breaker: ReliefCircuitBreaker? = null,
        doubt: ShedDoubtCheck? = null
    ) = ReliefRunner(
        engine = RamRelieverEngine(),
        executor = executor,
        coreHealthProvider = health,
        pressureProbe = probe,
        circuitBreaker = breaker,
        doubtCheck = doubt
    )

    @Test
    fun coreLegsNeverInPlanUnderAnyPressure() {
        val engine = RamRelieverEngine()
        val displayNames = mapOf(
            CoreLeg.APP_PROCESS to "app process",
            CoreLeg.TUNNEL to "tunnel",
            CoreLeg.DASHBOARD to "dashboard",
            CoreLeg.INTAKE to "intake",
            CoreLeg.DESK to "desk",
            CoreLeg.FIREBASE to "firebase",
            CoreLeg.FOREGROUND_SERVICE to "foreground service",
            CoreLeg.SERVICE_SHELL to "service shell"
        )
        val coreLoads = mutableListOf<DeploymentLoad>()
        for ((index, leg) in CoreLeg.values().withIndex()) {
            coreLoads.add(
                load(
                    id = "plain$index",
                    name = "plain load $index",
                    coreLeg = leg
                )
            )
            coreLoads.add(
                load(
                    id = CoreLegs.ids.elementAt(index),
                    name = "wiring slip $index"
                )
            )
            coreLoads.add(
                load(
                    id = "named$index",
                    name = displayNames.getValue(leg)
                )
            )
        }
        val worker = load("worker")
        val requests = listOf(
            ReliefRequest(ReliefTrigger.MANUAL, now),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now),
            ReliefRequest(
                ReliefTrigger.SCREEN_OFF, now,
                screenOffSinceMs = now - 30L * minute
            ),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE,
                usedMemoryPercent = 100
            ),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.MODERATE,
                usedMemoryPercent = 90
            )
        )
        for (request in requests) {
            val plan = engine.plan(coreLoads + worker, request)
            assertEquals(
                "trigger ${request.trigger} planned a core leg",
                listOf("worker"), plan.candidateIds
            )
            val coreSkips = plan.skipped.filter {
                it.reason == SkipReason.CORE_LEG
            }
            assertEquals(coreLoads.size, coreSkips.size)
        }
        val activeCore = coreLoads.map {
            it.copy(lastActivityMs = now)
        }
        val critical = engine.plan(
            activeCore + load("worker", unusedMinutes = 0L),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE,
                usedMemoryPercent = 100
            )
        )
        assertEquals(listOf("worker"), critical.candidateIds)
        val forced = engine.plan(
            activeCore,
            ReliefRequest(ReliefTrigger.MANUAL, now, force = true)
        )
        assertTrue(forced.candidates.isEmpty())
    }

    @Test
    fun worseningCoreAbortsMidRunAndTripsBreaker() {
        val executor = FakeExecutor()
        val store = InMemoryCircuitBreakerStore()
        val breaker = ReliefCircuitBreaker(store)
        val health = FakeHealth(
            snapshots = listOf(
                healthy(),
                healthy().copy(tunnelSane = LegHealth.UNHEALTHY)
            )
        )
        val result = runner(executor, health, breaker = breaker).run(
            listOf(load("a"), load("b"), load("c")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("a"), executor.stopped)
        assertEquals(listOf("a"), result.shedIds)
        assertTrue(result.aborted)
        assertTrue(result.abortReason!!.contains("aborted"))
        assertTrue(result.abortReason.contains("tunnel"))
        assertEquals(listOf("b", "c"), result.notAttemptedIds)
        assertEquals(0, executor.cacheCalls)
        val abortEntry = result.entries.first {
            it.action == ReliefAction.RUN_ABORTED
        }
        assertTrue(abortEntry.detail.contains("aborted"))
        assertTrue(abortEntry.detail.contains("tunnel"))
        assertTrue(store.load().tripped)
        assertEquals(now, store.load().trippedAtMs)
    }

    @Test
    fun unsoundCoreBeforeRunAbortsWithNoShed() {
        val executor = FakeExecutor()
        val store = InMemoryCircuitBreakerStore()
        val health = FakeHealth(
            snapshots = listOf(
                healthy().copy(
                    dashboardLoopback = LegHealth.UNKNOWN
                )
            )
        )
        val result = runner(
            executor, health,
            breaker = ReliefCircuitBreaker(store)
        ).run(
            listOf(load("a"), load("b")),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now)
        )
        assertTrue(executor.stopped.isEmpty())
        assertTrue(result.aborted)
        assertTrue(result.abortReason!!.contains("dashboard"))
        assertEquals(listOf("a", "b"), result.notAttemptedIds)
        assertTrue(store.load().tripped)
    }

    @Test
    fun healthCheckThrowingAbortsBeforeAnyShed() {
        val executor = FakeExecutor()
        val broken = object : CoreHealthProvider {
            override fun snapshot(): CoreHealthSnapshot {
                throw IllegalStateException("probe exploded")
            }
        }
        val result = runner(executor, broken).run(
            listOf(load("a")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertTrue(executor.stopped.isEmpty())
        assertTrue(result.aborted)
        assertTrue(result.abortReason!!.contains("aborted"))
    }

    @Test
    fun worseningAfterOwnWorkAbortsAndTripsBreaker() {
        val executor = FakeExecutor()
        val store = InMemoryCircuitBreakerStore()
        val health = FakeHealth(
            snapshots = listOf(
                healthy(),
                healthy().copy(deskHealthy = LegHealth.UNHEALTHY)
            )
        )
        val result = runner(
            executor, health,
            breaker = ReliefCircuitBreaker(store)
        ).run(
            listOf(load("resting", state = LoadState.RESTING)),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(1, executor.cacheCalls)
        assertTrue(result.aborted)
        assertTrue(result.abortReason!!.contains("desk"))
        assertTrue(store.load().tripped)
    }

    @Test
    fun breakerHoldsAutomaticUntilCleanManualRun() {
        val store = InMemoryCircuitBreakerStore()
        val breaker = ReliefCircuitBreaker(store)
        breaker.trip(now, "run aborted in a drill",
            ReliefTrigger.MEMORY_PRESSURE)

        val heldExecutor = FakeExecutor()
        val held = runner(
            heldExecutor,
            FakeHealth(snapshots = listOf(healthy())),
            breaker = breaker
        ).run(
            listOf(load("a")),
            ReliefRequest(ReliefTrigger.PERIODIC_IDLE, now + minute)
        )
        assertTrue(heldExecutor.stopped.isEmpty())
        assertTrue(held.breakerHeld)
        assertFalse(held.aborted)
        assertEquals(listOf("a"), held.notAttemptedIds)
        assertTrue(
            held.entries.any {
                it.action == ReliefAction.BREAKER_HELD
            }
        )
        assertTrue(store.load().tripped)

        val manualExecutor = FakeExecutor()
        val manual = runner(
            manualExecutor,
            FakeHealth(snapshots = listOf(healthy())),
            breaker = breaker
        ).run(
            listOf(load("a")),
            ReliefRequest(ReliefTrigger.MANUAL, now + 2L * minute)
        )
        assertEquals(listOf("a"), manual.shedIds)
        assertFalse(manual.aborted)
        assertFalse(store.load().tripped)

        val autoExecutor = FakeExecutor()
        val auto = runner(
            autoExecutor,
            FakeHealth(snapshots = listOf(healthy())),
            breaker = breaker
        ).run(
            listOf(load("a")),
            ReliefRequest(
                ReliefTrigger.PERIODIC_IDLE, now + 3L * minute
            )
        )
        assertEquals(listOf("a"), auto.shedIds)
        assertFalse(auto.breakerHeld)
    }

    @Test
    fun breakerResetsOnlyAfterLongQuietWindow() {
        val store = InMemoryCircuitBreakerStore()
        val breaker = ReliefCircuitBreaker(store)
        val window = RamDefaults.BREAKER_QUIET_WINDOW_MS
        assertEquals(12L * 60L * 60L * 1000L, window)
        breaker.trip(now, "run aborted in a drill",
            ReliefTrigger.MEMORY_PRESSURE)
        assertFalse(breaker.allowsAutomatic(now - minute))
        assertFalse(breaker.allowsAutomatic(now + window - 1L))
        assertTrue(store.load().tripped)
        assertTrue(breaker.allowsAutomatic(now + window))
        assertFalse(store.load().tripped)

        breaker.trip(now, "run aborted again",
            ReliefTrigger.MEMORY_PRESSURE)
        val executor = FakeExecutor()
        val result = runner(
            executor,
            FakeHealth(snapshots = listOf(healthy())),
            breaker = breaker
        ).run(
            listOf(load("a")),
            ReliefRequest(
                ReliefTrigger.PERIODIC_IDLE, now + window
            )
        )
        assertEquals(listOf("a"), result.shedIds)
        assertFalse(result.breakerHeld)
    }

    @Test
    fun manualRunWithoutHealthProofDoesNotResetBreaker() {
        val store = InMemoryCircuitBreakerStore()
        val breaker = ReliefCircuitBreaker(store)
        breaker.trip(now, "run aborted in a drill",
            ReliefTrigger.MEMORY_PRESSURE)
        val executor = FakeExecutor()
        val result = runner(executor, breaker = breaker).run(
            listOf(load("a")),
            ReliefRequest(ReliefTrigger.MANUAL, now + minute)
        )
        assertEquals(listOf("a"), result.shedIds)
        assertTrue(store.load().tripped)
    }

    @Test
    fun manualRunThatAbortsAgainRetripsBreaker() {
        val store = InMemoryCircuitBreakerStore()
        val breaker = ReliefCircuitBreaker(store)
        breaker.trip(now, "first abort", ReliefTrigger.MEMORY_PRESSURE)
        val executor = FakeExecutor()
        val health = FakeHealth(
            snapshots = listOf(
                healthy(),
                healthy().copy(intakeLoopback = LegHealth.UNHEALTHY)
            )
        )
        val later = now + 60L * minute
        val result = runner(executor, health, breaker = breaker).run(
            listOf(load("a"), load("b")),
            ReliefRequest(ReliefTrigger.MANUAL, later)
        )
        assertTrue(result.aborted)
        assertEquals(listOf("a"), result.shedIds)
        assertEquals(later, store.load().trippedAtMs)
        assertFalse(breaker.allowsAutomatic(later + minute))
    }

    @Test
    fun lookalikeAndDoubtfulIdentitiesAreRefused() {
        val recorded = ProcessIdentity(
            pid = 4242, startTimeTicks = 98765L, deploymentId = "web"
        )
        val exact = ObservedProcess(
            pid = 4242, startTimeTicks = 98765L,
            deploymentId = "web", processName = "chromium"
        )
        assertEquals(
            IdentityVerdict.Allowed,
            ProcessIdentityValidator.validate(recorded, exact, 111)
        )

        val lookalike = exact.copy(startTimeTicks = 55555L)
        val lookalikeVerdict = ProcessIdentityValidator.validate(
            recorded, lookalike, 111
        ) as IdentityVerdict.Refused
        assertEquals(
            IdentityRefusal.START_TIME_MISMATCH,
            lookalikeVerdict.reason
        )
        assertTrue(lookalikeVerdict.detail.contains("lookalike"))

        val nameOnly = ProcessIdentityValidator.validate(
            null, exact, 111
        ) as IdentityVerdict.Refused
        assertEquals(
            IdentityRefusal.NO_RECORDED_IDENTITY, nameOnly.reason
        )

        val cases = listOf(
            recorded to exact.copy(pid = 4243),
            recorded to exact.copy(deploymentId = "other"),
            recorded to exact.copy(startTimeTicks = null),
            recorded to exact.copy(deploymentId = null),
            recorded to null
        )
        for ((record, observed) in cases) {
            val verdict = ProcessIdentityValidator.validate(
                record, observed, 111
            )
            assertTrue(
                "expected refusal for $observed",
                verdict is IdentityVerdict.Refused
            )
        }

        val own = ProcessIdentityValidator.validate(
            recorded.copy(pid = 111), exact.copy(pid = 111), 111
        ) as IdentityVerdict.Refused
        assertEquals(IdentityRefusal.OWN_PID, own.reason)

        val core = ProcessIdentityValidator.validate(
            recorded, exact, 111, corePids = setOf(4242)
        ) as IdentityVerdict.Refused
        assertEquals(IdentityRefusal.CORE_PID, core.reason)

        val unknownOwn = ProcessIdentityValidator.validate(
            recorded, exact, 0
        ) as IdentityVerdict.Refused
        assertEquals(
            IdentityRefusal.OWN_PID_UNKNOWN, unknownOwn.reason
        )
    }

    @Test
    fun processTreeValidationRefusesUnrecordedMembers() {
        val root = ProcessIdentity(100, 10L, "web")
        val child = ProcessIdentity(101, 11L, "web")
        val observed = listOf(
            ObservedProcess(100, 10L, "web", "chromium"),
            ObservedProcess(101, 11L, "web", "chromium")
        )
        assertEquals(
            IdentityVerdict.Allowed,
            ProcessIdentityValidator.validateTree(
                listOf(root, child), observed, 111
            )
        )
        val withStranger = observed +
            ObservedProcess(102, 12L, "web", "chromium")
        val verdict = ProcessIdentityValidator.validateTree(
            listOf(root, child), withStranger, 111
        ) as IdentityVerdict.Refused
        assertEquals(
            IdentityRefusal.UNRECORDED_TREE_MEMBER, verdict.reason
        )
        val empty = ProcessIdentityValidator.validateTree(
            emptyList(), observed, 111
        ) as IdentityVerdict.Refused
        assertEquals(IdentityRefusal.EMPTY_TREE, empty.reason)
        val duplicate = ProcessIdentityValidator.validateTree(
            listOf(root, root), observed, 111
        ) as IdentityVerdict.Refused
        assertEquals(
            IdentityRefusal.DUPLICATE_TREE_MEMBER, duplicate.reason
        )
    }

    @Test
    fun oneAtATimeRemeasureStopsWhenPressureEases() {
        val events = mutableListOf<String>()
        val executor = FakeExecutor(events)
        val health = FakeHealth(
            events, listOf(healthy(), healthy(), healthy())
        )
        val probe = FakeProbe(
            events,
            listOf(
                PressureSample(usedMemoryPercent = 96),
                PressureSample(usedMemoryPercent = 70)
            )
        )
        val result = runner(executor, health, probe).run(
            listOf(load("a"), load("b"), load("c")),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE,
                usedMemoryPercent = 96
            )
        )
        assertEquals(
            listOf(
                "health", "stop a", "health", "pressure",
                "stop b", "health", "pressure"
            ),
            events
        )
        assertEquals(listOf("a", "b"), result.shedIds)
        assertTrue(result.pressureEasedStop)
        assertFalse(result.aborted)
        assertEquals(listOf("c"), result.notAttemptedIds)
        assertEquals(0, executor.cacheCalls)
        assertTrue(
            result.entries.any {
                it.action == ReliefAction.PRESSURE_EASED_STOP
            }
        )
    }

    @Test
    fun pressureEasedRuleNeedsCalmEvidence() {
        val settings = RamReliefSettings()
        assertTrue(
            PressureEasedCheck.isEased(
                PressureSample(usedMemoryPercent = 80), settings
            )
        )
        assertFalse(
            PressureEasedCheck.isEased(
                PressureSample(usedMemoryPercent = 81), settings
            )
        )
        assertFalse(
            PressureEasedCheck.isEased(
                PressureSample(
                    usedMemoryPercent = 40,
                    trimLevel = RamTrimLevels.MODERATE
                ),
                settings
            )
        )
        assertTrue(
            PressureEasedCheck.isEased(
                PressureSample(trimLevel = RamTrimLevels.UI_HIDDEN),
                settings
            )
        )
        assertFalse(
            PressureEasedCheck.isEased(PressureSample(), settings)
        )
        assertFalse(PressureEasedCheck.isEased(null, settings))
    }

    @Test
    fun missingPressureReadingBetweenShedsAborts() {
        val executor = FakeExecutor()
        val store = InMemoryCircuitBreakerStore()
        val probe = FakeProbe(samples = listOf(null))
        val result = runner(
            executor,
            FakeHealth(snapshots = listOf(healthy())),
            probe,
            ReliefCircuitBreaker(store)
        ).run(
            listOf(load("a"), load("b")),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE,
                usedMemoryPercent = 96
            )
        )
        assertEquals(listOf("a"), result.shedIds)
        assertTrue(result.aborted)
        assertTrue(result.abortReason!!.contains("aborted"))
        assertEquals(listOf("b"), result.notAttemptedIds)
        assertTrue(store.load().tripped)
    }

    @Test
    fun doubtfulCandidatesAreSkippedAndLogged() {
        val recorded = mapOf(
            "a" to ProcessIdentity(200, 20L, "a"),
            "b" to ProcessIdentity(201, 21L, "b")
        )
        val observed = mapOf(
            "a" to ObservedProcess(200, 20L, "a", "worker"),
            "b" to ObservedProcess(201, 99L, "b", "worker")
        )
        val registry = object : SupervisorProcessRegistry {
            override fun recordedIdentity(
                deploymentId: String
            ): ProcessIdentity? = recorded[deploymentId]

            override fun observedProcess(
                deploymentId: String
            ): ObservedProcess? = observed[deploymentId]

            override fun ownPid(): Int = 111
            override fun corePids(): Set<Int> = setOf(112)
        }
        val executor = FakeExecutor()
        val result = runner(
            executor,
            FakeHealth(snapshots = listOf(healthy())),
            doubt = ProcessIdentityDoubtCheck(registry)
        ).run(
            listOf(load("a"), load("b"), load("c")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("a"), result.shedIds)
        assertEquals(listOf("b", "c"), result.doubtfulSkippedIds)
        assertFalse(result.aborted)
        val doubtEntries = result.entries.filter {
            it.action == ReliefAction.SHED_SKIPPED_DOUBTFUL
        }
        assertEquals(2, doubtEntries.size)
        assertTrue(
            doubtEntries[0].detail.contains("lookalike")
        )
        assertTrue(
            doubtEntries[1].detail.contains("no supervisor record")
        )

        val mismatchedRecord = ProcessIdentityDoubtCheck(
            recordedFor = { ProcessIdentity(200, 20L, "other") },
            observedFor = {
                ObservedProcess(200, 20L, "other", "worker")
            },
            ownPid = { 111 }
        )
        val doubt = mismatchedRecord.doubtFor(load("a"))
        assertTrue(doubt!!.contains("names deployment other"))
    }

    @Test
    fun brokenDoubtCheckSparesTheLoad() {
        val executor = FakeExecutor()
        val doubt = ShedDoubtCheck { load ->
            if (load.id == "b") {
                throw IllegalStateException("registry down")
            }
            null
        }
        val result = runner(
            executor,
            FakeHealth(snapshots = listOf(healthy())),
            doubt = doubt
        ).run(
            listOf(load("a"), load("b")),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("a"), result.shedIds)
        assertEquals(listOf("b"), result.doubtfulSkippedIds)
        assertTrue(
            result.entries.any {
                it.action == ReliefAction.SHED_SKIPPED_DOUBTFUL &&
                    it.detail.contains("doubtful")
            }
        )
    }

    @Test
    fun breakerFileStoreRoundTripsAndCorruptFileHolds() {
        val file = File(folder.root, "breaker.txt")
        val store = FileCircuitBreakerStore(file)
        assertFalse(store.load().tripped)
        val tripped = CircuitBreakerState(
            trippedAtMs = now,
            abortReason = "run aborted\twith a tab",
            abortTrigger = ReliefTrigger.MEMORY_PRESSURE
        )
        store.save(tripped)
        assertEquals(tripped, FileCircuitBreakerStore(file).load())
        store.save(CircuitBreakerState())
        assertFalse(FileCircuitBreakerStore(file).load().tripped)

        file.writeText("garbage with no shape\n")
        val corrupt = FileCircuitBreakerStore(file).load()
        assertTrue(corrupt.tripped)
        val breaker = ReliefCircuitBreaker(
            FileCircuitBreakerStore(file)
        )
        assertFalse(
            breaker.allowsAutomatic(
                now + RamDefaults.BREAKER_QUIET_WINDOW_MS * 4L
            )
        )
        breaker.recordCleanManualRun(now)
        assertFalse(FileCircuitBreakerStore(file).load().tripped)
        assertTrue(breaker.allowsAutomatic(now))
    }
}
