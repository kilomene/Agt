package com.novainc.agt.ram

/**
 * Execution seams and state tracking for the RAM reliever.
 * The engine decides. This file carries a plan out through
 * an executor the integrator supplies, records what really
 * happened, and owns the resting and waking transitions.
 *
 * Measured truth rule. A saving is reported only as the
 * diff of a before reading and an after reading taken
 * through the executor. When either reading is missing the
 * diff is null. Nothing here estimates a saving from a
 * load size, because a stopped child does not always hand
 * every byte back at once.
 */

/** Outcome of asking the executor to stop one load. */
sealed class StopOutcome {
    /** The load stopped and now rests. Its record remains. */
    object Stopped : StopOutcome()

    /** The load refused to stop, for example busy work. */
    data class Refused(val reason: String) : StopOutcome()

    /** The stop attempt failed. The reason names the fault. */
    data class Failed(val reason: String) : StopOutcome()
}

/** Outcome of one own memory action such as a cache trim. */
data class ActionOutcome(
    val success: Boolean,
    val detail: String
)

/**
 * Seam the integrator backs with real host operations.
 * Stopping a deployment means stopping its process tree and
 * marking it resting in the deployment store. It must
 * never delete the deployment record. Cache trim and
 * buffer release cover only memory and files AGT owns.
 * The gc request is a request. The platform may ignore it,
 * and the measured diff is where any effect shows up.
 */
interface ReliefExecutor {
    fun stopDeployment(loadId: String): StopOutcome
    fun trimOwnCaches(): ActionOutcome
    fun releaseOwnBuffers(): ActionOutcome
    fun requestGc(): ActionOutcome

    /**
     * Current memory reading in bytes for the scope the
     * integrator chooses, such as the AGT process tree.
     * Null means no trustworthy reading is available.
     */
    fun measureMemoryBytes(): Long?
}

/** Guard verdict checked right before each stop. */
enum class GuardDecision {
    ALLOW,
    CANCEL_REQUEST_ARRIVED,
    CANCEL_NOW_PROTECTED
}

/**
 * Seam checked immediately before every stop, so a request
 * that arrives mid pass, or a protected marking the owner
 * sets mid pass, saves that load even though the plan
 * picked it earlier. Cancelling one load does not abort
 * the rest of the pass.
 */
fun interface ShedGuard {
    fun check(loadId: String): GuardDecision
}

/** What one log entry records. */
enum class ReliefAction {
    SHED,
    SHED_FAILED,
    SHED_REFUSED,
    SHED_CANCELLED_REQUEST,
    SHED_CANCELLED_PROTECTED,
    SHED_SKIPPED_DOUBTFUL,
    RUN_ABORTED,
    BREAKER_HELD,
    PRESSURE_EASED_STOP,
    TRIM_CACHES,
    RELEASE_BUFFERS,
    GC_REQUEST,
    WAKE_QUEUED,
    PASS_SUMMARY
}

/**
 * One relief log entry. Unused duration rides along for
 * shed entries so the owner can see why a load rested.
 * Memory fields appear on the summary entry and carry
 * measured values only.
 */
data class ReliefLogEntry(
    val atMs: Long,
    val trigger: ReliefTrigger,
    val action: ReliefAction,
    val loadId: String? = null,
    val loadName: String? = null,
    val unusedMs: Long? = null,
    val detail: String = "",
    val memoryBeforeBytes: Long? = null,
    val memoryAfterBytes: Long? = null,
    val measuredDiffBytes: Long? = null
)

/**
 * Result of one carried out pass. The guardrail fields
 * name how a pass ended when a guardrail spoke. Aborted
 * means core health worsened or a guardrail reading failed
 * and nothing further shed. Breaker held means automatic
 * relief was refused before any shed. Pressure eased stop
 * means shedding stopped between loads because fresh
 * pressure readings came back calm. Doubtful skipped ids
 * were spared with the doubt logged. Not attempted ids are
 * plan candidates the pass never reached.
 */
data class ReliefResult(
    val plan: ReliefPlan,
    val entries: List<ReliefLogEntry>,
    val shedIds: List<String>,
    val failedIds: List<String>,
    val refusedIds: List<String>,
    val cancelledIds: List<String>,
    val wakeQueuedIds: List<String>,
    val memoryBeforeBytes: Long?,
    val memoryAfterBytes: Long?,
    val measuredDiffBytes: Long?,
    val aborted: Boolean = false,
    val abortReason: String? = null,
    val breakerHeld: Boolean = false,
    val pressureEasedStop: Boolean = false,
    val doubtfulSkippedIds: List<String> = emptyList(),
    val notAttemptedIds: List<String> = emptyList()
)

/** Answer to a wake on demand request. */
enum class WakeDecision {
    START_NOW,
    ALREADY_RUNNING,
    ALREADY_WAKING,
    QUEUED_AFTER_SHED,
    UNKNOWN_LOAD
}

/**
 * Owns load records and their reliever state. Records are
 * kept through every transition, including a shed, which
 * is the concrete form of the rule that resting never
 * destroys a deployment. The integrator mirrors state
 * changes into the real deployment store.
 *
 * Mid shed handling lives here. A request that arrives
 * while a load is shedding sets a pending wake, and the
 * moment the shed lands the load moves to waking instead
 * of resting, so the request is served by a fresh start.
 * A protected marking set mid shed is remembered at once,
 * so the runner guard can cancel the stop before it runs,
 * and so later passes leave the load alone either way.
 */
class LoadStateTracker {

    private val records = LinkedHashMap<String, DeploymentLoad>()
    private val pendingWake = mutableSetOf<String>()
    private val protectedMarks = mutableSetOf<String>()

    /** Registers or refreshes a record, keeping known state. */
    @Synchronized
    fun register(load: DeploymentLoad) {
        val existing = records[load.id]
        records[load.id] = if (existing == null) {
            load
        } else {
            load.copy(state = existing.state)
        }
        if (load.protectedByOwner) protectedMarks.add(load.id)
    }

    @Synchronized
    fun registerAll(loads: List<DeploymentLoad>) {
        loads.forEach { register(it) }
    }

    /** The kept record, present even while the load rests. */
    @Synchronized
    fun record(loadId: String): DeploymentLoad? = records[loadId]

    @Synchronized
    fun allRecords(): List<DeploymentLoad> = records.values.toList()

    @Synchronized
    fun stateOf(loadId: String): LoadState? = records[loadId]?.state

    @Synchronized
    fun isProtected(loadId: String): Boolean =
        loadId in protectedMarks ||
            records[loadId]?.protectedByOwner == true

    @Synchronized
    fun protectedIds(): Set<String> = protectedMarks.toSet()

    /**
     * Marks or clears owner protection. Marking a load that
     * is shedding right now is recorded immediately. The
     * runner guard reads it before the stop call, and when
     * the stop is already inside the executor the load
     * rests protected and wakes on demand as usual.
     */
    @Synchronized
    fun setProtected(loadId: String, protected: Boolean) {
        if (protected) {
            protectedMarks.add(loadId)
        } else {
            protectedMarks.remove(loadId)
        }
        records[loadId]?.let {
            records[loadId] = it.copy(protectedByOwner = protected)
        }
    }

    /**
     * Notes fresh activity. A request for a shedding load
     * queues a wake behind the shed. A request for a
     * resting load is the wake on demand path and moves it
     * to waking. Returns the wake decision so the caller
     * knows whether to start the load now.
     */
    @Synchronized
    fun noteRequest(loadId: String, atMs: Long): WakeDecision {
        val current = records[loadId] ?: return WakeDecision.UNKNOWN_LOAD
        records[loadId] = current.copy(
            lastActivityMs = maxOf(current.lastActivityMs, atMs)
        )
        return wakeLocked(loadId)
    }

    /** Wake on demand entry point. */
    @Synchronized
    fun wake(loadId: String): WakeDecision {
        if (loadId !in records) return WakeDecision.UNKNOWN_LOAD
        return wakeLocked(loadId)
    }

    private fun wakeLocked(loadId: String): WakeDecision {
        val current = records.getValue(loadId)
        return when (current.state) {
            LoadState.RESTING -> {
                records[loadId] =
                    current.copy(state = LoadState.WAKING)
                WakeDecision.START_NOW
            }
            LoadState.RUNNING -> WakeDecision.ALREADY_RUNNING
            LoadState.WAKING -> WakeDecision.ALREADY_WAKING
            LoadState.SHEDDING -> {
                pendingWake.add(loadId)
                WakeDecision.QUEUED_AFTER_SHED
            }
            LoadState.SHED_FAILED, LoadState.SHED_REFUSED -> {
                // The stop never landed, so the load is in
                // truth still up. Say so and clear the mark.
                records[loadId] =
                    current.copy(state = LoadState.RUNNING)
                WakeDecision.ALREADY_RUNNING
            }
        }
    }

    /**
     * Settles a wake the integrator attempted. Success
     * lands in running. Failure returns the load to
     * resting with its record intact, ready to retry.
     */
    @Synchronized
    fun completeWake(loadId: String, started: Boolean): LoadState? {
        val current = records[loadId] ?: return null
        if (current.state != LoadState.WAKING) return current.state
        val next = if (started) LoadState.RUNNING else LoadState.RESTING
        records[loadId] = current.copy(state = next)
        return next
    }

    /** Moves a running load into shedding. False if not running. */
    @Synchronized
    fun beginShed(loadId: String): Boolean {
        val current = records[loadId] ?: return false
        val retryable = current.state == LoadState.RUNNING ||
            current.state == LoadState.SHED_FAILED ||
            current.state == LoadState.SHED_REFUSED
        if (!retryable) return false
        records[loadId] = current.copy(state = LoadState.SHEDDING)
        return true
    }

    /**
     * Settles a shed with the executor outcome. A stopped
     * load rests, or wakes at once when a request queued
     * behind the shed. A refused or failed stop lands in
     * its named state. The record survives every path.
     * Returns the settled state, or null for unknown ids.
     */
    @Synchronized
    fun finishShed(loadId: String, outcome: StopOutcome): LoadState? {
        val current = records[loadId] ?: return null
        val queued = pendingWake.remove(loadId)
        val next = when (outcome) {
            is StopOutcome.Stopped ->
                if (queued) LoadState.WAKING else LoadState.RESTING
            is StopOutcome.Refused -> LoadState.SHED_REFUSED
            is StopOutcome.Failed -> LoadState.SHED_FAILED
        }
        records[loadId] = current.copy(state = next)
        return next
    }

    /** True while a wake waits behind an in flight shed. */
    @Synchronized
    fun hasPendingWake(loadId: String): Boolean = loadId in pendingWake
}

/**
 * Carries plans out through the executor. One pass reads
 * memory, plans, guards and stops each candidate in plan
 * order, runs the own memory actions the plan asked for,
 * reads memory again, and writes the log. Executor faults
 * are caught per action and named in the log, so one bad
 * stop never aborts the pass or hides behind a summary.
 *
 * Guardrails ride on top of that shape when the coordinator
 * wires them, and the coordinator must wire all four for
 * live use. The core health provider is read before the
 * run and after every shed, and any worsening aborts the
 * run with nothing further shed. The pressure probe is
 * read between sheds, one load at a time, and the pass
 * stops as soon as pressure has eased. The circuit breaker
 * holds automatic relief after an aborted run until a
 * clean manual run or the long quiet window. The doubt
 * check spares any candidate whose target identity is not
 * proven, and the doubt is logged by name. A seam left
 * unwired keeps the older plain behavior for tests and
 * previews, and a manual run with no health provider can
 * never clear a tripped breaker, because clean was not
 * proven.
 */
class ReliefRunner(
    val engine: RamRelieverEngine,
    val executor: ReliefExecutor,
    val tracker: LoadStateTracker = LoadStateTracker(),
    val logStore: ReliefLogStore? = null,
    val protectedStore: ProtectedMarkStore? = null,
    val coreHealthProvider: CoreHealthProvider? = null,
    val pressureProbe: PressureProbe? = null,
    val circuitBreaker: ReliefCircuitBreaker? = null,
    val doubtCheck: ShedDoubtCheck? = null
) {

    fun run(
        loads: List<DeploymentLoad>,
        request: ReliefRequest,
        guard: ShedGuard = ShedGuard { GuardDecision.ALLOW }
    ): ReliefResult {
        tracker.registerAll(loads)
        val storedProtected = protectedStore?.protectedIds().orEmpty()
        val protectedIds = storedProtected + tracker.protectedIds()
        val before = safeMeasure()
        val plan = engine.plan(loads, request, protectedIds)

        val entries = mutableListOf<ReliefLogEntry>()
        val shed = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val refused = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val wakeQueued = mutableListOf<String>()
        val doubtful = mutableListOf<String>()
        val notAttempted = mutableListOf<String>()
        var aborted = false
        var abortReason: String? = null
        var breakerHeld = false
        var pressureEasedStop = false
        var baselineHealth: CoreHealthSnapshot? = null
        var healthProvenClean = false

        fun abortRun(reason: String, candidate: ShedCandidate?) {
            aborted = true
            abortReason = reason
            entries.add(
                if (candidate == null) {
                    ReliefLogEntry(
                        atMs = request.nowMs,
                        trigger = request.trigger,
                        action = ReliefAction.RUN_ABORTED,
                        detail = reason
                    )
                } else {
                    entry(
                        request, candidate,
                        ReliefAction.RUN_ABORTED, reason
                    )
                }
            )
        }

        fun markNotAttempted(fromIndex: Int) {
            for (rest in plan.candidates.drop(fromIndex)) {
                if (rest.load.id !in notAttempted) {
                    notAttempted.add(rest.load.id)
                }
            }
        }

        if (plan.blockedReason == null) {
            val breaker = circuitBreaker
            if (breaker != null &&
                request.trigger != ReliefTrigger.MANUAL
            ) {
                val held = breaker.heldReason(request.nowMs)
                if (held != null) {
                    breakerHeld = true
                    entries.add(
                        ReliefLogEntry(
                            atMs = request.nowMs,
                            trigger = request.trigger,
                            action = ReliefAction.BREAKER_HELD,
                            detail = held
                        )
                    )
                    markNotAttempted(0)
                }
            }
            val provider = coreHealthProvider
            if (!breakerHeld && provider != null) {
                try {
                    val snapshot = provider.snapshot()
                    if (snapshot.allHealthy()) {
                        baselineHealth = snapshot
                        healthProvenClean = true
                    } else {
                        abortRun(
                            "run aborted before any shed because" +
                                " core health is not sound: " +
                                snapshot.unsoundLegs()
                                    .joinToString(", "),
                            null
                        )
                        markNotAttempted(0)
                    }
                } catch (fault: Exception) {
                    abortRun(
                        "run aborted before any shed because" +
                            " the core health check failed: " +
                            fault.javaClass.simpleName,
                        null
                    )
                    markNotAttempted(0)
                }
            }
        }

        for ((index, candidate) in plan.candidates.withIndex()) {
            if (aborted || breakerHeld || pressureEasedStop) break
            val load = candidate.load
            val doubt = doubtFor(load)
            if (doubt != null) {
                doubtful.add(load.id)
                entries.add(
                    entry(
                        request, candidate,
                        ReliefAction.SHED_SKIPPED_DOUBTFUL, doubt
                    )
                )
                continue
            }
            val decision = guardDecisionFor(load.id, guard)
            if (decision != GuardDecision.ALLOW) {
                cancelled.add(load.id)
                entries.add(
                    entry(
                        request, candidate,
                        if (decision ==
                            GuardDecision.CANCEL_NOW_PROTECTED
                        ) {
                            ReliefAction.SHED_CANCELLED_PROTECTED
                        } else {
                            ReliefAction.SHED_CANCELLED_REQUEST
                        },
                        if (decision ==
                            GuardDecision.CANCEL_NOW_PROTECTED
                        ) {
                            "owner protected this load mid pass"
                        } else {
                            "request arrived mid pass"
                        }
                    )
                )
                continue
            }
            if (!tracker.beginShed(load.id)) {
                cancelled.add(load.id)
                entries.add(
                    entry(
                        request, candidate,
                        ReliefAction.SHED_CANCELLED_REQUEST,
                        "load state changed before the stop ran"
                    )
                )
                continue
            }
            val outcome = try {
                executor.stopDeployment(load.id)
            } catch (fault: Exception) {
                StopOutcome.Failed(
                    "stop threw ${fault.javaClass.simpleName}: " +
                        (fault.message ?: "no message")
                )
            }
            val settled = tracker.finishShed(load.id, outcome)
            when (outcome) {
                is StopOutcome.Stopped -> {
                    shed.add(load.id)
                    entries.add(
                        entry(
                            request, candidate, ReliefAction.SHED,
                            candidate.reason
                        )
                    )
                    if (settled == LoadState.WAKING) {
                        wakeQueued.add(load.id)
                        entries.add(
                            entry(
                                request, candidate,
                                ReliefAction.WAKE_QUEUED,
                                "request queued behind the shed, " +
                                    "load is waking"
                            )
                        )
                    }
                }
                is StopOutcome.Refused -> {
                    refused.add(load.id)
                    entries.add(
                        entry(
                            request, candidate,
                            ReliefAction.SHED_REFUSED, outcome.reason
                        )
                    )
                }
                is StopOutcome.Failed -> {
                    failed.add(load.id)
                    entries.add(
                        entry(
                            request, candidate,
                            ReliefAction.SHED_FAILED, outcome.reason
                        )
                    )
                }
            }

            val provider = coreHealthProvider
            val baseline = baselineHealth
            if (provider != null && baseline != null) {
                var snapshot: CoreHealthSnapshot? = null
                var healthFault: Exception? = null
                try {
                    snapshot = provider.snapshot()
                } catch (fault: Exception) {
                    healthFault = fault
                }
                val fault = healthFault
                val current = snapshot
                if (fault != null || current == null) {
                    abortRun(
                        "run aborted after shedding ${load.id}" +
                            " because the core health check" +
                            " failed: " +
                            (fault?.javaClass?.simpleName
                                ?: "no reading"),
                        candidate
                    )
                    markNotAttempted(index + 1)
                    break
                }
                val worsened = current.worsenedLegs(baseline)
                if (worsened.isNotEmpty() || !current.allHealthy()) {
                    val named = worsened.ifEmpty {
                        current.unsoundLegs()
                    }
                    abortRun(
                        "run aborted after shedding ${load.id}" +
                            " because core health worsened: " +
                            named.joinToString(", ") +
                            ". Nothing further will shed.",
                        candidate
                    )
                    markNotAttempted(index + 1)
                    break
                }
                baselineHealth = current
            }

            val probe = pressureProbe
            if (probe != null && index < plan.candidates.lastIndex) {
                var sample: PressureSample? = null
                var probeFault: Exception? = null
                try {
                    sample = probe.sample()
                } catch (fault: Exception) {
                    probeFault = fault
                }
                val fault = probeFault
                val reading = sample
                if (fault != null || reading == null ||
                    !reading.hasEvidence
                ) {
                    abortRun(
                        "run aborted after shedding ${load.id}" +
                            " because the pressure reading" +
                            " between sheds was missing, so" +
                            " further shedding would be a guess",
                        candidate
                    )
                    markNotAttempted(index + 1)
                    break
                }
                if (PressureEasedCheck.isEased(
                        reading, engine.settings
                    )
                ) {
                    pressureEasedStop = true
                    entries.add(
                        entry(
                            request, candidate,
                            ReliefAction.PRESSURE_EASED_STOP,
                            "pressure eased after shedding" +
                                " ${load.id}, so the pass stops" +
                                " here and sheds nothing further"
                        )
                    )
                    markNotAttempted(index + 1)
                    break
                }
            }
        }

        val ownWorkPlanned = plan.trimOwnCaches ||
            plan.releaseOwnBuffers || plan.requestGc
        val ownWorkAllowed = !aborted && !breakerHeld &&
            !pressureEasedStop
        if (ownWorkAllowed && plan.trimOwnCaches) {
            entries.add(
                ownActionEntry(request, ReliefAction.TRIM_CACHES) {
                    executor.trimOwnCaches()
                }
            )
        }
        if (ownWorkAllowed && plan.releaseOwnBuffers) {
            entries.add(
                ownActionEntry(request, ReliefAction.RELEASE_BUFFERS) {
                    executor.releaseOwnBuffers()
                }
            )
        }
        if (ownWorkAllowed && plan.requestGc) {
            entries.add(
                ownActionEntry(request, ReliefAction.GC_REQUEST) {
                    executor.requestGc()
                }
            )
        }

        val finalProvider = coreHealthProvider
        val finalBaseline = baselineHealth
        if (ownWorkAllowed && ownWorkPlanned &&
            finalProvider != null && finalBaseline != null
        ) {
            var snapshot: CoreHealthSnapshot? = null
            var healthFault: Exception? = null
            try {
                snapshot = finalProvider.snapshot()
            } catch (fault: Exception) {
                healthFault = fault
            }
            val fault = healthFault
            val current = snapshot
            if (fault != null || current == null) {
                abortRun(
                    "run aborted after own memory work because" +
                        " the core health check failed: " +
                        (fault?.javaClass?.simpleName
                            ?: "no reading"),
                    null
                )
            } else {
                val worsened = current.worsenedLegs(finalBaseline)
                if (worsened.isNotEmpty() || !current.allHealthy()) {
                    val named = worsened.ifEmpty {
                        current.unsoundLegs()
                    }
                    abortRun(
                        "run aborted after own memory work" +
                            " because core health worsened: " +
                            named.joinToString(", "),
                        null
                    )
                }
            }
        }

        if (aborted) {
            circuitBreaker?.trip(
                request.nowMs,
                abortReason ?: "run aborted",
                request.trigger
            )
        } else if (request.trigger == ReliefTrigger.MANUAL &&
            healthProvenClean && plan.blockedReason == null &&
            !breakerHeld
        ) {
            circuitBreaker?.recordCleanManualRun(request.nowMs)
        }

        val after = safeMeasure()
        val diff = if (before != null && after != null) {
            before - after
        } else {
            null
        }
        entries.add(
            ReliefLogEntry(
                atMs = request.nowMs,
                trigger = request.trigger,
                action = ReliefAction.PASS_SUMMARY,
                detail = summaryDetail(
                    plan, shed, failed, refused, cancelled,
                    doubtful, notAttempted, abortReason,
                    breakerHeld, pressureEasedStop
                ),
                memoryBeforeBytes = before,
                memoryAfterBytes = after,
                measuredDiffBytes = diff
            )
        )
        logStore?.appendAll(entries)

        return ReliefResult(
            plan = plan,
            entries = entries,
            shedIds = shed,
            failedIds = failed,
            refusedIds = refused,
            cancelledIds = cancelled,
            wakeQueuedIds = wakeQueued,
            memoryBeforeBytes = before,
            memoryAfterBytes = after,
            measuredDiffBytes = diff,
            aborted = aborted,
            abortReason = abortReason,
            breakerHeld = breakerHeld,
            pressureEasedStop = pressureEasedStop,
            doubtfulSkippedIds = doubtful,
            notAttemptedIds = notAttempted
        )
    }

    /**
     * Doubt wall checked before every stop. A core leg is
     * doubt by definition even if a plan somehow named it,
     * which is a second wall behind the engine. A wired
     * doubt check names its own doubt. A doubt check that
     * throws spares the load, because a broken check proves
     * nothing about the target.
     */
    private fun doubtFor(load: DeploymentLoad): String? {
        if (load.isCoreLeg) {
            return "doubtful target skipped: load ${load.id}" +
                " serves a core leg and is never shed"
        }
        val check = doubtCheck ?: return null
        return try {
            check.doubtFor(load)
        } catch (fault: Exception) {
            "doubtful target skipped: the doubt check failed" +
                " with ${fault.javaClass.simpleName}, so" +
                " load ${load.id} is spared"
        }
    }

    /**
     * Guard order matters. A protected marking set mid pass
     * is read from the tracker and the store on every
     * candidate, so it wins even when the caller guard
     * knows nothing about it.
     */
    private fun guardDecisionFor(
        loadId: String,
        guard: ShedGuard
    ): GuardDecision {
        if (tracker.isProtected(loadId)) {
            return GuardDecision.CANCEL_NOW_PROTECTED
        }
        if (protectedStore?.isProtected(loadId) == true) {
            return GuardDecision.CANCEL_NOW_PROTECTED
        }
        return try {
            guard.check(loadId)
        } catch (fault: Exception) {
            // A broken guard must fail safe and spare the load.
            GuardDecision.CANCEL_REQUEST_ARRIVED
        }
    }

    private fun safeMeasure(): Long? = try {
        executor.measureMemoryBytes()?.takeIf { it >= 0L }
    } catch (fault: Exception) {
        null
    }

    private fun ownActionEntry(
        request: ReliefRequest,
        action: ReliefAction,
        call: () -> ActionOutcome
    ): ReliefLogEntry {
        val outcome = try {
            call()
        } catch (fault: Exception) {
            ActionOutcome(
                false,
                "threw ${fault.javaClass.simpleName}: " +
                    (fault.message ?: "no message")
            )
        }
        return ReliefLogEntry(
            atMs = request.nowMs,
            trigger = request.trigger,
            action = action,
            detail = if (outcome.success) {
                outcome.detail
            } else {
                "failed: ${outcome.detail}"
            }
        )
    }

    private fun entry(
        request: ReliefRequest,
        candidate: ShedCandidate,
        action: ReliefAction,
        detail: String
    ): ReliefLogEntry = ReliefLogEntry(
        atMs = request.nowMs,
        trigger = request.trigger,
        action = action,
        loadId = candidate.load.id,
        loadName = candidate.load.name,
        unusedMs = candidate.unusedMs,
        detail = detail
    )

    private fun summaryDetail(
        plan: ReliefPlan,
        shed: List<String>,
        failed: List<String>,
        refused: List<String>,
        cancelled: List<String>,
        doubtful: List<String>,
        notAttempted: List<String>,
        abortReason: String?,
        breakerHeld: Boolean,
        pressureEasedStop: Boolean
    ): String {
        val blocked = plan.blockedReason
        if (blocked != null) {
            return "pass blocked: $blocked"
        }
        val counts = "rested ${shed.size}, " +
            "failed ${failed.size}, refused ${refused.size}, " +
            "cancelled ${cancelled.size}, " +
            "doubtful skipped ${doubtful.size}, " +
            "not attempted ${notAttempted.size}, " +
            "skipped ${plan.skipped.size}"
        return when {
            abortReason != null -> "$abortReason. $counts"
            breakerHeld ->
                "circuit breaker held automatic relief. $counts"
            pressureEasedStop ->
                "pressure eased, pass stopped early. $counts"
            else -> counts
        }
    }
}
