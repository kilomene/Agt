package com.novainc.agt.ram

/**
 * Guardrails that keep the reliever from ever harming AGT
 * itself. The owner law behind this file is plain. The
 * reliever never kills AGT, never touches the app process,
 * the foreground service, the tunnel, the dashboard, the
 * intake, the desk, Firebase, or the service shell. It
 * never ends its own process and never force stops
 * anything. When a target is doubtful, the reliever skips
 * it and logs why. Doubt always spares the target.
 *
 * Four guardrails live here. Core health is checked before
 * a run and after every shed, and any worsening aborts the
 * run at once. Shedding goes one load at a time with a
 * fresh pressure reading between sheds, and stops as soon
 * as pressure has eased. An aborted run trips a circuit
 * breaker that holds automatic relief until a clean manual
 * run or a long quiet window. Child cleanup may target
 * only a process tree the supervisor started and recorded,
 * matched by pid plus start identity, never by name alone.
 *
 * This file is pure Kotlin with no Android imports so the
 * whole guardrail surface unit tests on a plain JVM. The
 * coordinator supplies the live readings through the seams
 * named here and persists the breaker through its store.
 */

/** Soundness of one core leg as the coordinator reports it. */
enum class LegHealth {
    HEALTHY,
    UNKNOWN,
    UNHEALTHY
}

/**
 * One reading of every core leg. The coordinator fills
 * every field from a real check. Service alive means the
 * foreground service is up. Tunnel sane means the tunnel
 * state reads connected or cleanly starting with no fault.
 * Dashboard loopback and intake loopback mean a loopback
 * probe answered. Desk healthy means the desk answered its
 * probe. Firebase healthy and service shell alive cover
 * the remaining core legs the reliever must never touch.
 * A leg the coordinator cannot probe reads UNKNOWN, never
 * HEALTHY, because unknown is doubtful and doubt spares.
 */
data class CoreHealthSnapshot(
    val serviceAlive: LegHealth,
    val tunnelSane: LegHealth,
    val dashboardLoopback: LegHealth,
    val intakeLoopback: LegHealth,
    val deskHealthy: LegHealth,
    val firebaseHealthy: LegHealth,
    val serviceShellAlive: LegHealth
) {
    /** Every leg with its owner facing name, in fixed order. */
    fun legs(): List<Pair<String, LegHealth>> = listOf(
        "foreground service" to serviceAlive,
        "tunnel" to tunnelSane,
        "dashboard loopback" to dashboardLoopback,
        "intake loopback" to intakeLoopback,
        "desk" to deskHealthy,
        "firebase" to firebaseHealthy,
        "service shell" to serviceShellAlive
    )

    /** True only when every leg reads HEALTHY. */
    fun allHealthy(): Boolean =
        legs().all { it.second == LegHealth.HEALTHY }

    /**
     * Names of legs that are not sound, each with its state,
     * for example tunnel is UNHEALTHY. Empty when all sound.
     */
    fun unsoundLegs(): List<String> = legs()
        .filter { it.second != LegHealth.HEALTHY }
        .map { "${it.first} is ${it.second}" }

    /**
     * Names of legs that got worse than the baseline, each
     * with the move it made. A fall from HEALTHY to UNKNOWN
     * counts as worsening, because losing sight of a core
     * leg mid run is exactly when shedding must stop.
     */
    fun worsenedLegs(baseline: CoreHealthSnapshot): List<String> {
        val before = baseline.legs()
        val after = legs()
        val worsened = mutableListOf<String>()
        for (index in before.indices) {
            val was = before[index].second
            val now = after[index].second
            if (rank(now) < rank(was)) {
                worsened.add(
                    "${after[index].first} moved from $was to $now"
                )
            }
        }
        return worsened
    }

    private fun rank(health: LegHealth): Int = when (health) {
        LegHealth.HEALTHY -> 2
        LegHealth.UNKNOWN -> 1
        LegHealth.UNHEALTHY -> 0
    }

    companion object {
        /** Snapshot with every leg sound. For tests and wiring checks. */
        fun healthy(): CoreHealthSnapshot = CoreHealthSnapshot(
            serviceAlive = LegHealth.HEALTHY,
            tunnelSane = LegHealth.HEALTHY,
            dashboardLoopback = LegHealth.HEALTHY,
            intakeLoopback = LegHealth.HEALTHY,
            deskHealthy = LegHealth.HEALTHY,
            firebaseHealthy = LegHealth.HEALTHY,
            serviceShellAlive = LegHealth.HEALTHY
        )
    }
}

/**
 * Seam the coordinator backs with live core probes. The
 * runner calls it before a run and after every shed. A
 * provider that throws is treated as doubtful core health
 * and aborts the run, so providers may throw on probe
 * faults instead of inventing a sound reading.
 */
interface CoreHealthProvider {
    fun snapshot(): CoreHealthSnapshot
}

/**
 * One fresh pressure reading taken between sheds. Either
 * field may carry the evidence. A sample with neither field
 * carries no evidence and reads as doubtful.
 */
data class PressureSample(
    val usedMemoryPercent: Int? = null,
    val trimLevel: Int? = null
) {
    init {
        require(
            usedMemoryPercent == null ||
                usedMemoryPercent in 0..100
        ) { "usedMemoryPercent must sit within 0 to 100" }
    }

    /** True when the sample carries at least one reading. */
    val hasEvidence: Boolean
        get() = usedMemoryPercent != null || trimLevel != null
}

/**
 * Seam the coordinator backs with a live pressure reading,
 * for example the used memory percent from the platform
 * memory info plus the latest trim level seen. Returning
 * null, or throwing, means no trustworthy reading, and the
 * runner aborts rather than shed further on a guess.
 */
interface PressureProbe {
    fun sample(): PressureSample?
}

/**
 * The pressure eased rule, in one auditable place. Pressure
 * counts as eased only when the sample carries evidence
 * and every reading in it is calm. A used memory percent
 * must sit at or below the pressure threshold less the
 * eased margin, so relief stops with headroom instead of
 * flapping at the threshold line. A trim level must map to
 * no pressure or light pressure. A sample with no evidence
 * never counts as eased.
 */
object PressureEasedCheck {

    fun isEased(
        sample: PressureSample?,
        settings: RamReliefSettings
    ): Boolean {
        if (sample == null || !sample.hasEvidence) return false
        val percent = sample.usedMemoryPercent
        if (percent != null) {
            val calmLimit = maxOf(
                0,
                settings.pressureThresholdPercent -
                    RamDefaults.PRESSURE_EASED_MARGIN_PERCENT
            )
            if (percent > calmLimit) return false
        }
        val trim = sample.trimLevel
        if (trim != null) {
            val level = RamTrimLevels.pressureFor(trim)
            if (level != PressureLevel.NONE &&
                level != PressureLevel.LIGHT
            ) {
                return false
            }
        }
        return true
    }
}

/**
 * Persisted circuit breaker state. A null tripped stamp
 * means the breaker is clear. The reason and trigger name
 * the abort that tripped it, so the owner can see why
 * automatic relief is being held.
 */
data class CircuitBreakerState(
    val trippedAtMs: Long? = null,
    val abortReason: String = "",
    val abortTrigger: ReliefTrigger? = null
) {
    val tripped: Boolean
        get() = trippedAtMs != null
}

/**
 * Seam the coordinator backs with durable storage, so a
 * tripped breaker survives a host restart. A store that
 * cannot be read must not silently clear the breaker. The
 * breaker treats an unreadable store as tripped and held,
 * and only a clean manual run writes it clear again.
 */
interface CircuitBreakerStore {
    fun load(): CircuitBreakerState
    fun save(state: CircuitBreakerState)
}

/**
 * Circuit breaker over automatic relief. An aborted run
 * trips it. While tripped, automatic triggers are held and
 * nothing sheds. The breaker clears in exactly two ways.
 * A clean manual run clears it, where clean means the core
 * health provider proved every leg sound before the run
 * and after every shed. Or the long quiet window named in
 * RamDefaults passes since the trip, after which automatic
 * relief may try again. A manual run that aborts again
 * trips it afresh from that moment. Clock skew that puts
 * now before the trip stamp keeps the breaker held.
 */
class ReliefCircuitBreaker(
    val store: CircuitBreakerStore,
    val quietWindowMs: Long = RamDefaults.BREAKER_QUIET_WINDOW_MS
) {
    init {
        require(quietWindowMs > 0L) {
            "quietWindowMs must be positive"
        }
    }

    /**
     * Current state. An unreadable store reads as tripped
     * with no known trip time, which holds automatic relief
     * until a clean manual run writes a clear state.
     */
    fun state(): CircuitBreakerState = try {
        store.load()
    } catch (fault: Exception) {
        CircuitBreakerState(
            trippedAtMs = Long.MAX_VALUE,
            abortReason = "breaker store unreadable: " +
                fault.javaClass.simpleName
        )
    }

    /**
     * True when automatic relief may run at nowMs. When the
     * quiet window has fully passed, this clears the stored
     * state as a side effect so later reads agree.
     */
    @Synchronized
    fun allowsAutomatic(nowMs: Long): Boolean {
        val current = state()
        val trippedAt = current.trippedAtMs ?: return true
        if (trippedAt == Long.MAX_VALUE) return false
        val quietMs = nowMs - trippedAt
        if (quietMs < quietWindowMs) return false
        saveQuietly(CircuitBreakerState())
        return true
    }

    /** Why automatic relief is held, or null when it may run. */
    fun heldReason(nowMs: Long): String? {
        if (allowsAutomatic(nowMs)) return null
        val current = state()
        val reason = current.abortReason.ifBlank {
            "an earlier run aborted"
        }
        return "circuit breaker holds automatic relief " +
            "because $reason"
    }

    /** Milliseconds of quiet still owed, or null when clear. */
    fun remainingHoldMs(nowMs: Long): Long? {
        val trippedAt = state().trippedAtMs ?: return null
        if (trippedAt == Long.MAX_VALUE) return quietWindowMs
        val quietMs = nowMs - trippedAt
        if (quietMs >= quietWindowMs) return null
        return quietWindowMs - maxOf(0L, quietMs)
    }

    /** Trips the breaker from an aborted run. */
    @Synchronized
    fun trip(nowMs: Long, reason: String, trigger: ReliefTrigger) {
        saveQuietly(
            CircuitBreakerState(
                trippedAtMs = nowMs,
                abortReason = reason,
                abortTrigger = trigger
            )
        )
    }

    /**
     * Clears the breaker after a clean manual run. The
     * runner calls this only when core health was proven
     * sound for the whole manual run.
     */
    @Synchronized
    @Suppress("UNUSED_PARAMETER")
    fun recordCleanManualRun(nowMs: Long) {
        if (state().tripped) {
            saveQuietly(CircuitBreakerState())
        }
    }

    private fun saveQuietly(state: CircuitBreakerState) {
        try {
            store.save(state)
        } catch (fault: Exception) {
            // A store that refuses the write leaves the old
            // state standing. For a trip that means the next
            // read may show clear, which the coordinator
            // surfaces through its own storage health. The
            // run itself has already aborted either way.
        }
    }
}

/**
 * Recorded identity of one process the supervisor started.
 * The pid alone proves nothing, because pids are reused.
 * The start time ticks pin the pid to one process birth,
 * and the deployment id pins that birth to one deployment.
 * All three must match the live process before any cleanup
 * may target it.
 */
data class ProcessIdentity(
    val pid: Int,
    val startTimeTicks: Long,
    val deploymentId: String
)

/**
 * One live process as observed right before cleanup. The
 * process name rides along for logging only. A name match
 * alone never authorizes cleanup, and a lookalike process
 * that shares the name but not the recorded start identity
 * is refused.
 */
data class ObservedProcess(
    val pid: Int,
    val startTimeTicks: Long? = null,
    val deploymentId: String? = null,
    val processName: String? = null
)

/** Why a cleanup target was refused. Every doubt is named. */
enum class IdentityRefusal {
    NO_RECORDED_IDENTITY,
    NO_OBSERVED_PROCESS,
    RECORDED_PID_INVALID,
    OBSERVED_PID_INVALID,
    OWN_PID_UNKNOWN,
    OWN_PID,
    CORE_PID,
    PID_MISMATCH,
    START_TIME_UNKNOWN,
    START_TIME_MISMATCH,
    DEPLOYMENT_UNKNOWN,
    DEPLOYMENT_MISMATCH,
    UNRECORDED_TREE_MEMBER,
    DUPLICATE_TREE_MEMBER,
    EMPTY_TREE
}

/** Verdict on one cleanup target. Refusal always spares it. */
sealed class IdentityVerdict {
    object Allowed : IdentityVerdict()
    data class Refused(
        val reason: IdentityRefusal,
        val detail: String
    ) : IdentityVerdict()
}

/**
 * Validates cleanup targets against recorded supervisor
 * identities. Allowed means the observed process is the
 * exact process the supervisor started for that deployment,
 * proven by pid plus start time ticks plus deployment id,
 * and it is neither the app process itself nor a known
 * core pid. Anything less is refused with the doubt named.
 */
object ProcessIdentityValidator {

    fun validate(
        recorded: ProcessIdentity?,
        observed: ObservedProcess?,
        ownPid: Int,
        corePids: Set<Int> = emptySet()
    ): IdentityVerdict {
        if (recorded == null) {
            val nameNote = observed?.processName?.let {
                " a process named $it is not proof of ownership"
            } ?: ""
            return refused(
                IdentityRefusal.NO_RECORDED_IDENTITY,
                "no supervisor record for this target," +
                    " so it is skipped.$nameNote"
            )
        }
        if (ownPid <= 0) {
            return refused(
                IdentityRefusal.OWN_PID_UNKNOWN,
                "own app pid is unknown, so no target can be" +
                    " proven separate from AGT itself"
            )
        }
        if (recorded.pid <= 0) {
            return refused(
                IdentityRefusal.RECORDED_PID_INVALID,
                "recorded pid ${recorded.pid} is not a real pid"
            )
        }
        if (observed == null) {
            return refused(
                IdentityRefusal.NO_OBSERVED_PROCESS,
                "recorded pid ${recorded.pid} was not observed" +
                    " live, so there is nothing proven to clean"
            )
        }
        if (observed.pid <= 0) {
            return refused(
                IdentityRefusal.OBSERVED_PID_INVALID,
                "observed pid ${observed.pid} is not a real pid"
            )
        }
        if (recorded.pid == ownPid || observed.pid == ownPid) {
            return refused(
                IdentityRefusal.OWN_PID,
                "target pid ${observed.pid} is the AGT app" +
                    " process itself and is never touched"
            )
        }
        if (recorded.pid in corePids || observed.pid in corePids) {
            return refused(
                IdentityRefusal.CORE_PID,
                "target pid ${observed.pid} belongs to a core" +
                    " leg and is never touched"
            )
        }
        if (observed.pid != recorded.pid) {
            return refused(
                IdentityRefusal.PID_MISMATCH,
                "observed pid ${observed.pid} does not match" +
                    " recorded pid ${recorded.pid}"
            )
        }
        if (recorded.startTimeTicks <= 0L ||
            observed.startTimeTicks == null ||
            observed.startTimeTicks <= 0L
        ) {
            return refused(
                IdentityRefusal.START_TIME_UNKNOWN,
                "start identity for pid ${recorded.pid} is" +
                    " unknown, so a reused pid cannot be ruled out"
            )
        }
        if (observed.startTimeTicks != recorded.startTimeTicks) {
            return refused(
                IdentityRefusal.START_TIME_MISMATCH,
                "pid ${recorded.pid} start identity does not" +
                    " match the supervisor record, so this is a" +
                    " lookalike or a reused pid and is refused"
            )
        }
        if (recorded.deploymentId.isBlank() ||
            observed.deploymentId.isNullOrBlank()
        ) {
            return refused(
                IdentityRefusal.DEPLOYMENT_UNKNOWN,
                "deployment ownership for pid ${recorded.pid}" +
                    " is unknown"
            )
        }
        if (observed.deploymentId != recorded.deploymentId) {
            return refused(
                IdentityRefusal.DEPLOYMENT_MISMATCH,
                "pid ${recorded.pid} belongs to deployment" +
                    " ${observed.deploymentId}, not" +
                    " ${recorded.deploymentId}"
            )
        }
        return IdentityVerdict.Allowed
    }

    /**
     * Validates a whole recorded process tree at once. Every
     * recorded member must validate against its observed
     * twin, and the observed tree must hold no member the
     * supervisor never recorded. One doubt refuses the whole
     * tree, so cleanup never takes half a tree on a guess.
     */
    fun validateTree(
        recorded: List<ProcessIdentity>,
        observed: List<ObservedProcess>,
        ownPid: Int,
        corePids: Set<Int> = emptySet()
    ): IdentityVerdict {
        if (recorded.isEmpty()) {
            return refused(
                IdentityRefusal.EMPTY_TREE,
                "no recorded process tree exists for this" +
                    " deployment, so nothing is cleaned"
            )
        }
        val recordedPids = recorded.map { it.pid }.toSet()
        val observedPids = observed.map { it.pid }.toSet()
        if (recordedPids.size != recorded.size ||
            observedPids.size != observed.size
        ) {
            return refused(
                IdentityRefusal.DUPLICATE_TREE_MEMBER,
                "the process tree lists a pid more than once," +
                    " so its shape is doubtful and it is spared"
            )
        }
        for (member in observed) {
            if (member.pid !in recordedPids) {
                return refused(
                    IdentityRefusal.UNRECORDED_TREE_MEMBER,
                    "observed pid ${member.pid} sits in the tree" +
                        " but the supervisor never recorded it," +
                        " so the whole tree is spared"
                )
            }
        }
        for (identity in recorded) {
            val twin = observed.firstOrNull { it.pid == identity.pid }
            val verdict = validate(identity, twin, ownPid, corePids)
            if (verdict is IdentityVerdict.Refused) return verdict
        }
        return IdentityVerdict.Allowed
    }

    private fun refused(
        reason: IdentityRefusal,
        detail: String
    ): IdentityVerdict.Refused = IdentityVerdict.Refused(reason, detail)
}

/**
 * Seam the coordinator backs with the supervisor registry.
 * Recorded identities come from supervisor start records.
 * Observed processes come from a live read taken right
 * before cleanup. Own pid is the AGT app pid. Core pids
 * name every process that serves a core leg.
 */
interface SupervisorProcessRegistry {
    fun recordedIdentity(deploymentId: String): ProcessIdentity?
    fun observedProcess(deploymentId: String): ObservedProcess?
    fun ownPid(): Int
    fun corePids(): Set<Int>
}

/**
 * Doubt seam checked right before each stop. Returning a
 * string names the doubt and the runner skips that load
 * and logs the reason. Returning null means no doubt. A
 * check that throws is treated as doubt by the runner.
 */
fun interface ShedDoubtCheck {
    fun doubtFor(load: DeploymentLoad): String?
}

/**
 * Doubt check backed by supervisor process identity. A
 * load is clear to shed only when its recorded identity
 * validates against the live process. Core legs are doubt
 * by definition here as a second wall behind the engine.
 */
class ProcessIdentityDoubtCheck(
    private val recordedFor: (String) -> ProcessIdentity?,
    private val observedFor: (String) -> ObservedProcess?,
    private val ownPid: () -> Int,
    private val corePids: () -> Set<Int> = { emptySet() }
) : ShedDoubtCheck {

    constructor(registry: SupervisorProcessRegistry) : this(
        recordedFor = { registry.recordedIdentity(it) },
        observedFor = { registry.observedProcess(it) },
        ownPid = { registry.ownPid() },
        corePids = { registry.corePids() }
    )

    override fun doubtFor(load: DeploymentLoad): String? {
        if (load.isCoreLeg) {
            return "load ${load.id} serves a core leg and" +
                " is never shed"
        }
        val recorded = recordedFor(load.id)
        if (recorded != null && recorded.deploymentId != load.id) {
            return "doubtful target skipped: the supervisor" +
                " record for load ${load.id} names deployment" +
                " ${recorded.deploymentId}, so it is spared"
        }
        val verdict = ProcessIdentityValidator.validate(
            recorded = recorded,
            observed = observedFor(load.id),
            ownPid = ownPid(),
            corePids = corePids()
        )
        return when (verdict) {
            is IdentityVerdict.Allowed -> null
            is IdentityVerdict.Refused ->
                "doubtful target skipped: ${verdict.detail}"
        }
    }
}
